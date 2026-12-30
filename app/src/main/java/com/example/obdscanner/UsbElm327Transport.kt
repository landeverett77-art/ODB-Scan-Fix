package com.example.obdscanner

import android.content.Context
import android.hardware.usb.UsbManager
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * USB-host serial transport for common CDC-ACM, FTDI, CP210x, CH34x and Prolific bridges.
 * Android USB permission must be granted before open(). Device presence alone is not proof
 * of ELM327 compatibility; the shared session verifies AT commands and ECU PID responses.
 */
class UsbElm327Transport private constructor(
    private val port: UsbSerialPort,
    private val connection: android.hardware.usb.UsbDeviceConnection
) : Closeable {
    private val closed = AtomicBoolean(false)
    private val incoming = java.util.concurrent.ArrayBlockingQueue<Byte>(8192)
    @Volatile private var readFailure: IOException? = null

    init {
        Thread({
            val buffer = ByteArray(256)
            while (!closed.get()) {
                try {
                    val count = port.read(buffer, 100)
                    if (count > 0) {
                        for (index in 0 until count) {
                            if (!incoming.offer(buffer[index])) {
                                readFailure = IOException("USB serial receive buffer overflow.")
                                break
                            }
                        }
                    }
                } catch (error: Exception) {
                    if (!closed.get()) readFailure = IOException("USB serial read failed: ${error.message}", error)
                    break
                }
            }
        }, "obd-usb-serial-reader").apply { isDaemon = true; start() }
    }

    val input: InputStream = object : InputStream() {
        override fun available(): Int = incoming.size + if (readFailure != null) 1 else 0
        override fun read(): Int {
            val value = incoming.poll()
            if (value != null) return value.toInt() and 0xff
            readFailure?.let { throw it }
            return if (closed.get()) -1 else 0
        }
        override fun close() = this@UsbElm327Transport.close()
    }

    val output: OutputStream = object : OutputStream() {
        override fun write(value: Int) = write(byteArrayOf(value.toByte()))
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            if (closed.get()) throw IOException("USB serial transport is closed.")
            if (offset < 0 || length < 0 || offset + length > bytes.size) throw IndexOutOfBoundsException()
            if (length == 0) return
            try {
                port.write(bytes.copyOfRange(offset, offset + length), WRITE_TIMEOUT_MS)
            } catch (error: Exception) {
                throw IOException("USB serial write failed: ${error.message}", error)
            }
        }
        override fun close() = this@UsbElm327Transport.close()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { port.close() }
        runCatching { connection.close() }
    }

    companion object {
        private const val READ_TIMEOUT_MS = 100
        private const val WRITE_TIMEOUT_MS = 2500

        data class Candidate(
            val deviceId: Int,
            val vendorId: Int,
            val productId: Int,
            val driver: String,
            val portCount: Int
        )

        fun candidates(context: Context): List<Candidate> {
            val manager = context.applicationContext.getSystemService(Context.USB_SERVICE) as? UsbManager
                ?: throw IOException("Android USB host service is unavailable.")
            if (!context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_USB_HOST))
                throw IOException("UNAVAILABLE • This phone does not support USB host/OTG.")
            return UsbSerialProber.getDefaultProber().findAllDrivers(manager).map { driver ->
                val device = driver.device
                Candidate(
                    device.deviceId,
                    device.vendorId,
                    device.productId,
                    driver.javaClass.simpleName,
                    driver.ports.size
                )
            }
        }

        fun open(context: Context, deviceId: Int, baudRate: Int = 38400, portIndex: Int = 0): UsbElm327Transport {
            require(baudRate in setOf(9600, 10400, 19200, 38400, 57600, 115200))
            val app = context.applicationContext
            if (!app.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_USB_HOST))
                throw IOException("UNAVAILABLE • USB host/OTG is not supported.")
            val manager = app.getSystemService(Context.USB_SERVICE) as? UsbManager
                ?: throw IOException("Android USB host service is unavailable.")
            val driver = UsbSerialProber.getDefaultProber().findAllDrivers(manager)
                .firstOrNull { it.device.deviceId == deviceId }
                ?: throw IOException("USB serial device is no longer attached or has no supported serial driver.")
            if (!manager.hasPermission(driver.device))
                throw SecurityException("USB permission is required. Request permission for this adapter first.")
            val connection = manager.openDevice(driver.device)
                ?: throw IOException("Android could not open the USB device.")
            val ports = driver.ports
            if (portIndex !in ports.indices) {
                connection.close()
                throw IOException("USB serial port index is unavailable.")
            }
            val port = ports[portIndex]
            try {
                port.open(connection)
                port.setParameters(baudRate, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
                runCatching { port.setDTR(true) }
                runCatching { port.setRTS(true) }
                return UsbElm327Transport(port, connection)
            } catch (error: Exception) {
                runCatching { port.close() }
                connection.close()
                throw IOException("Could not initialize USB serial port at $baudRate baud: ${error.message}", error)
            }
        }
    }
}
