package com.example.obdscanner

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Looper
import androidx.core.content.ContextCompat
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID

/**
 * Classic Bluetooth SPP ELM327 session. Call connect/readSnapshot/close from a worker thread.
 * Only Mode 01 read-only PIDs and Mode 03 read-only DTC retrieval are issued.
 * This class never sends Mode 04 (clear DTCs), actuator tests, coding, or write commands.
 */
class Elm327Session(context: Context) : AutoCloseable {
    data class Metric(val value: Double, val unit: String)
    data class Snapshot(
        val adapterProtocol: String?,
        val supportedPids: Set<Int>,
        val rpm: Metric?,
        val speed: Metric?,
        val coolant: Metric?,
        val throttle: Metric?,
        val adapterVoltage: Metric?,
        val troubleCodes: List<String>,
        val unsupportedOrUnavailable: Set<String>
    )

    private val appContext = context.applicationContext
    private val bluetoothManager =
        appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private var socket: BluetoothSocket? = null
    private var input: java.io.InputStream? = null
    private var output: java.io.OutputStream? = null
    private var protocolName: String? = null
    private var supported = emptySet<Int>()

    @SuppressLint("MissingPermission")
    fun pairedObdCandidates(): List<Pair<String, String>> {
        requireConnectPermission()
        val adapter = bluetoothManager?.adapter ?: throw IOException("Bluetooth adapter is unavailable.")
        if (!adapter.isEnabled) throw IOException("Bluetooth is disabled.")
        return adapter.bondedDevices.orEmpty()
            .map { device -> (device.name ?: "Paired Bluetooth device") to device.address }
            .sortedBy { it.first.lowercase(Locale.ROOT) }
    }

    @SuppressLint("MissingPermission")
    @Synchronized
    fun connect(deviceAddress: String) {
        checkWorkerThread()
        requireConnectPermission()
        require(deviceAddress.matches(Regex("(?i)^[0-9a-f]{2}(:[0-9a-f]{2}){5}$"))) {
            "A valid paired Bluetooth MAC address is required."
        }
        closeInternal()
        val adapter = bluetoothManager?.adapter ?: throw IOException("Bluetooth adapter is unavailable.")
        if (!adapter.isEnabled) throw IOException("Bluetooth is disabled.")
        val device: BluetoothDevice = adapter.getRemoteDevice(deviceAddress)
        if (device.bondState != BluetoothDevice.BOND_BONDED) {
            throw IOException("Pair the ELM327 adapter in Android Bluetooth Settings first.")
        }

        val candidate = device.createRfcommSocketToServiceRecord(SPP_UUID)
        try {
            candidate.connect()
            socket = candidate
            input = candidate.inputStream
            output = candidate.outputStream
            exchange("ATZ", 6_000)
            requireOk("ATE0")
            requireOk("ATL0")
            requireOk("ATS0")
            requireOk("ATH0")
            requireOk("ATSP0", 5_000)
            protocolName = exchange("ATDPN")
                .lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("ATDPN") }
            val supportResponse = exchange("0100", 4_000)
            supported = Elm327Protocol.supportedPids(supportResponse)
            if (supported.isEmpty()) {
                throw IOException("Adapter connected, but the vehicle did not return a valid supported-PID bitmap.")
            }
        } catch (failure: Exception) {
            closeInternal()
            if (failure is IOException) throw failure
            throw IOException("ELM327 initialization failed: ${failure.message ?: failure.javaClass.simpleName}", failure)
        }
    }

    @Synchronized
    fun readSnapshot(): Snapshot {
        checkWorkerThread()
        ensureConnected()
        val unavailable = linkedSetOf<String>()
        fun read(pid: Int, label: String): Metric? {
            if (pid !in supported) {
                unavailable += "$label • unsupported by ECU"
                return null
            }
            val response = exchange("01" + pid.toString(16).uppercase(Locale.ROOT).padStart(2, '0'))
            val value = Elm327Protocol.decodePid(response, pid)
            if (value == null) unavailable += "$label • no valid ECU response"
            return value?.let { Metric(it.value, it.unit) }
        }
        val rpm = read(0x0C, "Engine RPM")
        val speed = read(0x0D, "Vehicle speed")
        val coolant = read(0x05, "Coolant temperature")
        val throttle = read(0x11, "Throttle position")
        val voltageText = exchange("AT RV")
        val voltage = Regex("([0-9]+(?:\\.[0-9]+)?)\\s*V", RegexOption.IGNORE_CASE)
            .find(voltageText)?.groupValues?.get(1)?.toDoubleOrNull()
            ?.takeIf { it in 0.0..30.0 }?.let { Metric(it, "V") }
        if (voltage == null) unavailable += "Adapter voltage • unavailable"

        val dtcResponse = exchange("03", 5_000)
        val dtcs = Elm327Protocol.decodeTroubleCodes(dtcResponse)
        if (dtcs.isEmpty() && !dtcResponse.contains("43", ignoreCase = true)) {
            unavailable += "Diagnostic trouble codes • no valid Mode 03 response"
        }
        return Snapshot(protocolName, supported, rpm, speed, coolant, throttle, voltage, dtcs, unavailable)
    }

    private fun requireOk(command: String, timeoutMs: Long = 2_500): String {
        val response = exchange(command, timeoutMs)
        if (!response.contains("OK", ignoreCase = true)) {
            throw IOException("ELM327 rejected $command: ${response.take(120)}")
        }
        return response
    }

    private fun exchange(command: String, timeoutMs: Long = 3_000): String {
        val source = input ?: throw IOException("ELM327 is not connected.")
        val sink = output ?: throw IOException("ELM327 is not connected.")
        while (source.available() > 0) {
            if (source.read() < 0) break
        }
        sink.write((command + "\r").toByteArray(StandardCharsets.US_ASCII))
        sink.flush()

        val response = StringBuilder()
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        var promptSeen = false
        while (android.os.SystemClock.elapsedRealtime() < deadline && !promptSeen) {
            if (source.available() > 0) {
                val value = source.read()
                if (value < 0) throw IOException("Bluetooth stream closed by adapter.")
                val char = value.toChar()
                if (char == '>') promptSeen = true
                else if (response.length < MAX_RESPONSE_CHARS) response.append(char)
                else throw IOException("ELM327 response exceeded the safety limit.")
            } else {
                Thread.sleep(8)
            }
        }
        if (!promptSeen) throw IOException("ELM327 timed out waiting for the command prompt ($command).")
        val raw = response.toString()
        val useful = raw.lineSequence().map { it.trim() }
            .filter { it.isNotEmpty() }
            .filterNot { it.equals(command, ignoreCase = true) }
            .filterNot { it.startsWith("SEARCHING", ignoreCase = true) }
            .toList()
        val result = useful.joinToString("\n")
        if (result.contains("UNABLE TO CONNECT", true) || result.contains("CAN ERROR", true) ||
            result.contains("BUS ERROR", true) || result.contains("BUFFER FULL", true)
        ) throw IOException("ELM327 reported: ${result.take(120)}")
        return result
    }

    private fun ensureConnected() {
        if (socket?.isConnected != true || input == null || output == null) {
            throw IOException("ELM327 link is not connected.")
        }
    }

    private fun requireConnectPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) throw SecurityException("BLUETOOTH_CONNECT permission is required.")
    }

    private fun checkWorkerThread() {
        check(Looper.myLooper() != Looper.getMainLooper()) {
            "Bluetooth connection and OBD commands must run off the Android main thread."
        }
    }

    @Synchronized
    override fun close() {
        closeInternal()
    }

    private fun closeInternal() {
        runCatching { input?.close() }
        runCatching { output?.close() }
        runCatching { socket?.close() }
        input = null
        output = null
        socket = null
        protocolName = null
        supported = emptySet()
    }

    companion object {
        private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        private const val MAX_RESPONSE_CHARS = 8192
    }
}
