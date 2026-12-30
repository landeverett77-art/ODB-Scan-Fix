package com.example.obdscanner

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * BLE ELM327 byte-stream transport for Nordic UART Service and HM-10 UART.
 * It is ready only after GATT connect, service/characteristic discovery and RX notifications.
 * Commands are carried by the shared ELM327 session; this class contains no ECU command logic.
 */
class BleElm327Transport private constructor(
    private val gatt: BluetoothGatt,
    private val tx: BluetoothGattCharacteristic,
    private val rx: BluetoothGattCharacteristic,
    private val mtuPayload: Int
) : Closeable {
    private val closed = AtomicBoolean(false)
    private val incoming = ArrayBlockingQueue<Byte>(8192)
    @Volatile private var streamFailure: IOException? = null
    private val writeLock = Any()
    @Volatile private var writeStatus: Int? = null
    @Volatile private var pendingWrite = false

    val input: InputStream = object : InputStream() {
        override fun available(): Int = incoming.size + if (streamFailure != null) 1 else 0
        override fun read(): Int {
            val value = incoming.poll()
            if (value != null) return value.toInt() and 0xff
            streamFailure?.let { throw it }
            if (closed.get()) return -1
            return incoming.poll(100, TimeUnit.MILLISECONDS)?.toInt()?.and(0xff) ?: 0
        }
        override fun close() = this@BleElm327Transport.close()
    }

    val output: OutputStream = object : OutputStream() {
        override fun write(value: Int) = write(byteArrayOf(value.toByte()))
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            if (closed.get()) throw IOException("BLE transport is closed.")
            require(offset >= 0 && length >= 0 && offset + length <= bytes.size)
            var position = offset
            while (position < offset + length) {
                val count = minOf(mtuPayload, offset + length - position)
                writeChunk(bytes.copyOfRange(position, position + count))
                position += count
            }
        }
        override fun close() = this@BleElm327Transport.close()
    }

    @SuppressLint("MissingPermission")
    private fun writeChunk(data: ByteArray) {
        synchronized(writeLock) {
            if (closed.get()) throw IOException("BLE transport is closed.")
            streamFailure?.let { throw it }
            pendingWrite = true
            writeStatus = null
            val accepted = if (Build.VERSION.SDK_INT >= 33) {
                gatt.writeCharacteristic(tx, data, writeType(tx)) == BluetoothStatusCodes.SUCCESS
            } else {
                tx.writeType = writeType(tx)
                tx.value = data
                gatt.writeCharacteristic(tx)
            }
            if (!accepted) {
                pendingWrite = false
                throw IOException("Android BLE stack rejected the UART write.")
            }
            val deadline = System.currentTimeMillis() + 2500L
            while (pendingWrite && System.currentTimeMillis() < deadline && !closed.get()) {
                (writeLock as java.lang.Object).wait(50L)
            }
            if (closed.get()) throw IOException("BLE link closed during write.")
            val status = writeStatus
            if (pendingWrite || status != BluetoothGatt.GATT_SUCCESS) {
                pendingWrite = false
                throw IOException("BLE UART write timed out or failed (status=$status).")
            }
        }
    }

    private fun writeType(characteristic: BluetoothGattCharacteristic): Int =
        if (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0)
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE

    @SuppressLint("MissingPermission")
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        incoming.clear()
        runCatching { gatt.disconnect() }
        runCatching { gatt.close() }
        synchronized(writeLock) {
            pendingWrite = false
            (writeLock as java.lang.Object).notifyAll()
        }
    }

    private fun accept(data: ByteArray) {
        data.forEach {
            if (!incoming.offer(it)) throw IOException("BLE notification buffer overflow.")
        }
    }

    private fun fail(message: String) {
        streamFailure = IOException(message)
        synchronized(writeLock) {
            pendingWrite = false
            writeStatus = BluetoothGatt.GATT_FAILURE
            (writeLock as java.lang.Object).notifyAll()
        }
    }

    companion object {
        private val NUS_SERVICE = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        private val NUS_TX = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
        private val NUS_RX = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
        private val HM10_SERVICE = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb")
        private val HM10_UART = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb")
        private val FFF0_SERVICE = UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb")
        private val FFF1_TX = UUID.fromString("0000fff1-0000-1000-8000-00805f9b34fb")
        private val FFF2_RX = UUID.fromString("0000fff2-0000-1000-8000-00805f9b34fb")
        private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        @SuppressLint("MissingPermission")
        fun connect(context: Context, address: String, timeoutMs: Long = 12000L): BleElm327Transport {
            val app = context.applicationContext
            if (!app.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE))
                throw IOException("UNAVAILABLE • BLE hardware is not supported.")
            if (Build.VERSION.SDK_INT >= 31 &&
                app.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
                throw SecurityException("BLUETOOTH_CONNECT permission is required.")
            val manager = app.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
                ?: throw IOException("Bluetooth service is unavailable.")
            val adapter = manager.adapter ?: throw IOException("Bluetooth adapter is unavailable.")
            if (!adapter.isEnabled) throw IOException("Bluetooth is disabled.")
            val device = try { adapter.getRemoteDevice(address) }
                catch (_: IllegalArgumentException) { throw IOException("Invalid BLE device address.") }

            val ready = java.util.concurrent.CountDownLatch(1)
            val failure = java.util.concurrent.atomic.AtomicReference<String?>()
            val result = java.util.concurrent.atomic.AtomicReference<BleElm327Transport?>()
            val callback = object : BluetoothGattCallback() {
                override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        failure.set("BLE GATT connection failed (status=$status).")
                        ready.countDown()
                    } else if (newState == BluetoothProfile.STATE_CONNECTED) {
                        if (!g.discoverServices()) {
                            failure.set("BLE GATT service discovery could not start.")
                            ready.countDown()
                        }
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        val message = "BLE device disconnected."
                        failure.set(message)
                        result.get()?.fail(message)
                        ready.countDown()
                    }
                }

                override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        failure.set("BLE service discovery failed (status=$status).")
                        ready.countDown()
                        return
                    }
                    val nus = g.getService(NUS_SERVICE)
                    val hm = g.getService(HM10_SERVICE)
                    val fff0 = g.getService(FFF0_SERVICE)
                    val nusTx = nus?.getCharacteristic(NUS_TX)
                    val nusRx = nus?.getCharacteristic(NUS_RX)
                    val hmUart = hm?.getCharacteristic(HM10_UART)
                    val fffTx = fff0?.getCharacteristic(FFF1_TX)
                    val fffRx = fff0?.getCharacteristic(FFF2_RX)
                    val profile = when {
                        nusTx != null && nusRx != null -> nusTx to nusRx
                        hmUart != null -> hmUart to hmUart
                        fffTx != null && fffRx != null -> fffTx to fffRx
                        fffTx != null -> fffTx to fffTx
                        else -> null
                    }
                    if (profile == null) {
                        failure.set("Incompatible BLE adapter: no complete Nordic UART, HM-10 or FFF0 UART profile.")
                        ready.countDown()
                        return
                    }
                    val txChar = profile.first
                    val rxChar = profile.second
                    if (txChar.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or
                                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) == 0 ||
                        rxChar.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or
                                BluetoothGattCharacteristic.PROPERTY_INDICATE) == 0) {
                        failure.set("BLE UART characteristics lack write or notification capability.")
                        ready.countDown()
                        return
                    }
                    if (!g.setCharacteristicNotification(rxChar, true)) {
                        failure.set("Could not enable BLE UART notifications.")
                        ready.countDown()
                        return
                    }
                    val descriptor = rxChar.getDescriptor(CCCD)
                    if (descriptor == null) {
                        failure.set("BLE UART receive characteristic has no CCCD descriptor.")
                        ready.countDown()
                        return
                    }
                    val value = if (rxChar.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0)
                        BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                    val accepted = if (Build.VERSION.SDK_INT >= 33)
                        g.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
                    else {
                        descriptor.value = value
                        g.writeDescriptor(descriptor)
                    }
                    if (!accepted) {
                        failure.set("Could not subscribe to BLE UART notifications.")
                        ready.countDown()
                    }
                }

                override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                    if (descriptor.uuid != CCCD) return
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        failure.set("BLE notification subscription failed (status=$status).")
                        ready.countDown()
                        return
                    }
                    val txChar = descriptor.characteristic.service.getCharacteristic(
                        when (descriptor.characteristic.service.uuid) {
                            NUS_SERVICE -> NUS_TX
                            FFF0_SERVICE -> FFF1_TX
                            else -> HM10_UART
                        }
                    ) ?: descriptor.characteristic
                    val transport = BleElm327Transport(g, txChar, descriptor.characteristic, 20)
                    result.set(transport)
                    ready.countDown()
                }

                override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                    val target = result.get() ?: return
                    if (Build.VERSION.SDK_INT < 33) {
                        runCatching { target.accept(characteristic.value ?: byteArrayOf()) }
                            .onFailure { target.fail(it.message ?: "BLE notification receive failed.") }
                    }
                }

                override fun onCharacteristicChanged(
                    g: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    value: ByteArray
                ) {
                    val target = result.get() ?: return
                    runCatching { target.accept(value) }.onFailure { target.fail(it.message ?: "BLE notification receive failed.") }
                }

                override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                    val target = result.get() ?: return
                    synchronized(target.writeLock) {
                        target.writeStatus = status
                        target.pendingWrite = false
                        (target.writeLock as java.lang.Object).notifyAll()
                    }
                }
            }
            val gatt = device.connectGatt(app, false, callback, BluetoothDevice.TRANSPORT_LE)
                ?: throw IOException("Android could not create a BLE GATT client.")
            if (!ready.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                gatt.disconnect()
                gatt.close()
                throw IOException("Timed out establishing BLE UART connection and notifications.")
            }
            val connected = result.get()
            if (connected == null) {
                gatt.disconnect()
                gatt.close()
                throw IOException(failure.get() ?: "BLE UART setup failed.")
            }
            return connected
        }
    }
}
