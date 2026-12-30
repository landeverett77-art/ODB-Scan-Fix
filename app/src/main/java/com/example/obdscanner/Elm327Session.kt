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
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID

/**
 * Classic Bluetooth SPP ELM327 session. Call all I/O methods from a worker thread.
 * Supports a strict allowlist of standard read-only diagnostics and an explicitly confirmed
 * Mode 04 DTC clear. No arbitrary raw command entry, actuator tests, ECU coding or controls.
 */
class Elm327Session(context: Context) : AutoCloseable {
    data class Metric(val value: Double, val unit: String)
    enum class DiagnosticCommand(val request: String, val description: String) {
        SUPPORTED_PIDS("0100", "Supported live data PIDs"),
        READINESS("0101", "Monitor status and readiness"),
        FUEL_SYSTEM("0103", "Fuel system status"),
        ENGINE_LOAD("0104", "Calculated engine load"),
        COOLANT_TEMPERATURE("0105", "Coolant temperature"),
        ENGINE_RPM("010C", "Engine speed"),
        VEHICLE_SPEED("010D", "Vehicle speed"),
        THROTTLE_POSITION("0111", "Throttle position"),
        CONTROL_MODULE_VOLTAGE("0142", "Control module voltage"),
        STORED_TROUBLE_CODES("03", "Stored diagnostic trouble codes"),
        PENDING_TROUBLE_CODES("07", "Pending diagnostic trouble codes"),
        PERMANENT_TROUBLE_CODES("0A", "Permanent diagnostic trouble codes"),
        VEHICLE_IDENTIFICATION_NUMBER("0902", "Vehicle identification number"),
        CALIBRATION_IDENTIFICATION("0904", "Calibration identification"),
        ON_BOARD_MONITOR_RESULTS("0600", "On-board monitor test support"),
        FREEZE_FRAME_DTC("020200", "Freeze-frame trigger trouble code"),
        FREEZE_FRAME_RPM("020C00", "Freeze-frame engine speed"),
        FREEZE_FRAME_SPEED("020D00", "Freeze-frame vehicle speed"),
        FREEZE_FRAME_COOLANT("020500", "Freeze-frame coolant temperature")
    }
    data class CommandResult(val command: DiagnosticCommand, val response: String)
    data class ParameterTestResult(
        val pid: Int,
        val rawResponse: String?,
        val decoded: Metric?,
        val status: String
    )
    data class ClearResult(val cleared: Boolean, val message: String, val remainingCodes: List<String>)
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
    private var transportCloser: (() -> Unit)? = null
    private var transportConnected = false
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

        try {
            val secure = device.createRfcommSocketToServiceRecord(SPP_UUID)
            val active = try {
                secure.connect()
                secure
            } catch (secureFailure: Exception) {
                runCatching { secure.close() }
                val insecure = device.createInsecureRfcommSocketToServiceRecord(SPP_UUID)
                try {
                    insecure.connect()
                    insecure
                } catch (insecureFailure: Exception) {
                    runCatching { insecure.close() }
                    throw IOException("Secure and insecure Bluetooth SPP connection attempts failed.", insecureFailure)
                }
            }
            socket = active
            input = active.inputStream
            output = active.outputStream
            transportConnected = true
            initializeAdapter()
        } catch (failure: Exception) {
            closeInternal()
            if (failure is IOException) throw failure
            throw IOException("ELM327 initialization failed: ${failure.message ?: failure.javaClass.simpleName}", failure)
        }
    }

    /** Attach an already-open byte-stream transport (BLE UART or USB serial). */
    @Synchronized
    fun connectWithStreams(
        source: java.io.InputStream,
        sink: java.io.OutputStream,
        closeTransport: () -> Unit
    ) {
        checkWorkerThread()
        closeInternal()
        input = source
        output = sink
        transportCloser = closeTransport
        transportConnected = true
        try {
            initializeAdapter()
        } catch (failure: Exception) {
            closeInternal()
            if (failure is IOException) throw failure
            throw IOException("ELM327 initialization over external transport failed: ${failure.message}", failure)
        }
    }

    private fun initializeAdapter() {
        exchange("ATZ", 6_000)
        requireOk("ATE0")
        requireOk("ATL0")
        requireOk("ATS0")
        requireOk("ATH0")
        requireOk("ATSP0", 5_000)
        protocolName = exchange("ATDPN")
            .lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("ATDPN") }
        val discovered = linkedSetOf<Int>()
        var base = 0x00
        while (base <= 0xE0) {
            val response = exchange("01" + base.toString(16).uppercase().padStart(2, '0'), 4_000)
            val range = Elm327Protocol.supportedPids(response, base)
            if (range.isEmpty()) {
                if (base == 0x00) throw IOException("Adapter connected, but ECU did not return a valid supported-PID bitmap.")
                break
            }
            discovered += range
            if (base + 0x20 !in range) break
            base += 0x20
        }
        supported = discovered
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

    /**
     * Probe every PID the ECU advertises across standard 0x00-0xE0 support ranges.
     * Each supported PID is queried once; no unsupported PID is guessed or displayed as zero.
     */
    @Synchronized
    fun runFullParameterTest(): List<ParameterTestResult> {
        checkWorkerThread()
        ensureConnected()
        val results = mutableListOf<ParameterTestResult>()
        val bitmapPids = setOf(0x00, 0x20, 0x40, 0x60, 0x80, 0xA0, 0xC0, 0xE0)
        supported.sorted().filterNot { it in bitmapPids }.forEach { pid ->
            val label = pid.toString(16).uppercase().padStart(2, '0')
            try {
                val response = exchange("01$label", 1800)
                val decoded = Elm327Protocol.decodePid(response, pid)
                val normalized = Elm327Protocol.compactHex(response)
                results += ParameterTestResult(
                    pid = pid,
                    rawResponse = response,
                    decoded = decoded?.let { Metric(it.value, it.unit) },
                    status = when {
                        normalized.startsWith("7F01") -> "ECU NEGATIVE RESPONSE"
                        decoded != null -> "VALID • DECODED"
                        normalized.startsWith("41$label") -> "VALID • RAW DATA (decoder not available)"
                        else -> "NO VALID RESPONSE"
                    }
                )
            } catch (error: Exception) {
                results += ParameterTestResult(pid, null, null, "ERROR • ${error.message ?: "read failed"}")
                if (input == null || output == null) throw IOException("Transport lost during PID $label test.", error)
            }
        }
        return results
    }

    /**
     * Execute only an enumerated SAE J1979 read-only request.
     * The caller cannot supply arbitrary ECU/AT command strings.
     */
    @Synchronized
    fun executeDiagnostic(command: DiagnosticCommand): CommandResult {
        checkWorkerThread()
        ensureConnected()
        val timeout = when {
            command.request in setOf("03", "07", "0A") -> 5_000L
            command.request.startsWith("02") || command.request.startsWith("09") -> 5_000L
            command.request.startsWith("06") -> 4_000L
            else -> 3_000L
        }
        val response = exchange(command.request, timeout)
        if (response.isBlank() || response.contains("NO DATA", ignoreCase = true)) {
            throw IOException("ECU returned no data for ${command.description}.")
        }
        val negative = Elm327Protocol.negativeResponseCode(
            response,
            when {
                command.request.startsWith("01") -> 0x01
                command.request == "03" -> 0x03
                command.request == "07" -> 0x07
                command.request == "0A" -> 0x0A
                command.request.startsWith("09") -> 0x09
                command.request.startsWith("02") -> 0x02
                else -> 0x06
            }
        )
        if (negative != null) {
            throw IOException("ECU rejected ${command.description} (negative response 0x${negative.toString(16).uppercase()}).")
        }
        return CommandResult(command, response)
    }

    data class DiagnosticProbeResult(
        val label: String,
        val request: String,
        val response: String?,
        val status: String
    )

    /** Probe common read-only diagnostic services in addition to every supported Mode 01 PID. */
    @Synchronized
    fun runFullDiagnosticTest(): List<DiagnosticProbeResult> {
        checkWorkerThread()
        ensureConnected()
        val probes = listOf(
            Triple("Monitor readiness", "0101", 3000L),
            Triple("Stored DTCs", "03", 5000L),
            Triple("Pending DTCs", "07", 5000L),
            Triple("Permanent DTCs", "0A", 5000L),
            Triple("Vehicle identification", "0902", 5000L),
            Triple("Calibration identification", "0904", 5000L),
            Triple("On-board monitor test support", "0600", 4000L),
            Triple("Freeze-frame trigger DTC", "020200", 4000L),
            Triple("Freeze-frame engine RPM", "020C00", 3000L),
            Triple("Freeze-frame vehicle speed", "020D00", 3000L),
            Triple("Freeze-frame coolant temperature", "020500", 3000L),
            Triple("Adapter identification", "ATI", 2500L),
            Triple("Adapter description", "AT@1", 2500L),
            Triple("Adapter protocol", "ATDP", 2500L),
            Triple("Adapter voltage", "ATRV", 2500L)
        )
        return probes.map { (label, request, timeout) ->
            try {
                val response = exchange(request, timeout)
                val normalized = Elm327Protocol.compactHex(response)
                val detail = when (request) {
                    "03" -> Elm327Protocol.decodeTroubleCodes(response, 0x43).joinToString().takeIf { it.isNotBlank() }?.let { " • $it" }
                    "07" -> Elm327Protocol.decodeTroubleCodes(response, 0x47).joinToString().takeIf { it.isNotBlank() }?.let { " • $it" }
                    "0A" -> Elm327Protocol.decodeTroubleCodes(response, 0x4A).joinToString().takeIf { it.isNotBlank() }?.let { " • $it" }
                    "0902" -> Elm327Protocol.decodeVin(response)?.let { " • VIN $it" }
                    "0101" -> Elm327Protocol.decodeReadiness(response)?.let {
                        " • MIL ${if (it.milOn) "ON" else "OFF"}; stored DTC count ${it.storedDtcCount}"
                    }
                    else -> null
                }
                val status = when {
                    response.isBlank() || response.contains("NO DATA", true) -> "UNAVAILABLE • no response"
                    normalized.startsWith("7F") -> "ECU NEGATIVE RESPONSE"
                    else -> "RESPONSE RECEIVED" + (detail ?: "")
                }
                DiagnosticProbeResult(label, request, response, status)
            } catch (error: Exception) {
                DiagnosticProbeResult(label, request, null, "ERROR • ${error.message ?: "probe failed"}")
            }
        }
    }

    /**
     * Clear stored emission-related DTCs using service 04.
     * Requires explicit UI confirmation and a live RPM response indicating engine stopped.
     * Clearing can erase freeze-frame evidence and reset readiness monitors.
     */
    @Synchronized
    fun clearTroubleCodes(confirmedByUser: Boolean): ClearResult {
        checkWorkerThread()
        ensureConnected()
        if (!confirmedByUser) {
            throw SecurityException("Explicit user confirmation is required before clearing diagnostic codes.")
        }
        if (0x0C !in supported) {
            throw IOException("Cannot verify engine-off state: ECU does not report engine RPM PID 0C. Clear operation refused.")
        }
        val rpmResponse = exchange("010C")
        val rpm = Elm327Protocol.decodePid(rpmResponse, 0x0C)?.value
            ?: throw IOException("Cannot verify engine-off state from a valid RPM response. Clear operation refused.")
        if (rpm > 50.0) {
            throw IOException("Engine speed is ${rpm.toInt()} RPM. Stop the engine and retry with ignition on; no clear command was sent.")
        }
        if (0x0D !in supported) {
            throw IOException("Cannot verify vehicle stationary state: ECU does not report vehicle speed PID 0D. Clear operation refused.")
        }
        val speedResponse = exchange("010D")
        val speed = Elm327Protocol.decodePid(speedResponse, 0x0D)?.value
            ?: throw IOException("Cannot verify vehicle stationary state from a valid speed response. Clear operation refused.")
        if (speed > 0.5) {
            throw IOException("Vehicle speed is ${speed.toInt()} km/h. Stop safely before clearing codes; no clear command was sent.")
        }

        val before = exchange("03", 5_000)
        if (!before.trim().uppercase(Locale.ROOT).startsWith("43")) {
            throw IOException("ECU did not provide a valid pre-clear DTC response. Clear operation refused.")
        }
        val clearResponse = exchange("04", 8_000)
        if (!Elm327Protocol.isClearCodesAccepted(clearResponse)) {
            val nrc = Elm327Protocol.negativeResponseCode(clearResponse, 0x04)
            val detail = nrc?.let { " Negative response 0x${it.toString(16).uppercase()}." } ?: ""
            throw IOException("ECU did not confirm DTC clearing.$detail Response: ${clearResponse.take(100)}")
        }
        val remaining = mutableListOf<String>()
        val verificationNotes = mutableListOf<String>()
        val afterStored = exchange("03", 5_000)
        if (afterStored.trim().uppercase(Locale.ROOT).startsWith("43")) {
            remaining += Elm327Protocol.decodeTroubleCodes(afterStored).map { "Stored: $it" }
        } else verificationNotes += "Stored-code post-check unavailable"
        val afterPending = exchange("07", 5_000)
        if (afterPending.trim().uppercase(Locale.ROOT).startsWith("47")) {
            remaining += Elm327Protocol.decodeTroubleCodes(afterPending, 0x47).map { "Pending: $it" }
        } else verificationNotes += "Pending-code post-check unavailable"
        val afterPermanent = exchange("0A", 5_000)
        if (afterPermanent.trim().uppercase(Locale.ROOT).startsWith("4A")) {
            remaining += Elm327Protocol.decodeTroubleCodes(afterPermanent, 0x4A).map { "Permanent: $it" }
        } else verificationNotes += "Permanent-code post-check unavailable"
        val message = buildString {
            append("ECU accepted Mode 04. Stored, pending and permanent code classes were checked after the request.")
            if (remaining.isEmpty()) append(" No DTCs were returned by the post-checks.")
            else append(" Some codes remain or were immediately reported again.")
            if (verificationNotes.isNotEmpty()) append(" Partial verification: ${verificationNotes.joinToString()}.")
            append(" Permanent DTCs may remain until the ECU confirms the underlying fault is repaired.")
            append(" Emissions-readiness monitors may need drive cycles.")
        }
        return ClearResult(cleared = true, message = message, remainingCodes = remaining)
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
                if (value < 0) throw IOException("ELM327 transport stream closed.")
                if (value == 0) continue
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
        if (!transportConnected || input == null || output == null) {
            throw IOException("ELM327 link is not connected.")
        }
    }

    private fun requireConnectPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) throw SecurityException("BLUETOOTH_CONNECT permission is required.")
    }

    private fun checkWorkerThread() {
        check(Looper.myLooper() != Looper.getMainLooper()) {
            "ELM327 transport I/O must run off the Android main thread."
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
        runCatching { transportCloser?.invoke() }
        input = null
        output = null
        socket = null
        transportCloser = null
        transportConnected = false
        protocolName = null
        supported = emptySet()
    }

    companion object {
        private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        private const val MAX_RESPONSE_CHARS = 8192
    }
}
