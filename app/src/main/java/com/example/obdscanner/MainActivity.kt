package com.example.obdscanner

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.app.AlertDialog
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var details: TextView
    private val worker: ExecutorService = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var session: Elm327Session? = null
    private var bleScannerCallback: ScanCallback? = null
    private val bleResults = linkedMapOf<String, String>()
    private var pendingUsbDeviceId: Int? = null
    private var usbReceiverRegistered = false

    private val usbPermissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_USB_PERMISSION) return
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            @Suppress("DEPRECATION")
            val device = if (Build.VERSION.SDK_INT >= 33)
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, android.hardware.usb.UsbDevice::class.java)
            else intent.getParcelableExtra(UsbManager.EXTRA_DEVICE) as? android.hardware.usb.UsbDevice
            val id = device?.deviceId ?: pendingUsbDeviceId
            if (granted && id != null) connectUsb(id)
            else setStatus("USB PERMISSION DENIED • Android did not grant access to the selected adapter.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(28, 24, 28, 24)
        }
        root.addView(TextView(this).apply {
            text = "OBD Android Scanner"
            textSize = 26f
            gravity = Gravity.CENTER
        })
        status = TextView(this).apply {
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, 18, 0, 12)
            text = "No adapter connected. Choose a transport."
        }
        root.addView(status)
        root.addView(actionButton("Grant Bluetooth permissions") { requestBluetoothPermissions() })
        root.addView(actionButton("Connect Classic Bluetooth SPP") { showClassicDevices() })
        root.addView(actionButton("Scan BLE ELM327 adapters") { scanBleAdapters() })
        root.addView(actionButton("Find and connect USB serial ELM327") { chooseUsbAdapter() })
        root.addView(actionButton("Run full ECU parameter test") { runFullParameterTest() })
        root.addView(actionButton("Read live data and stored codes") { readSnapshot() })
        root.addView(actionButton("Clear stored diagnostic codes (Mode 04)") { confirmClearCodes() })
        root.addView(actionButton("Disconnect adapter") {
            worker.execute {
                runCatching { session?.close() }
                session = null
                setStatus("NOT CONNECTED • Adapter session closed.")
            }
        })
        details = TextView(this).apply {
            textSize = 13f
            setPadding(0, 18, 0, 24)
            text = "Transport support: Classic Bluetooth SPP, BLE Nordic UART / HM-10 UART, and USB serial (CDC-ACM, FTDI, CP210x, CH34x, Prolific where supported by the USB driver).\n\nThe ECU must advertise each PID before it is queried. Unsupported or unanswered parameters are shown explicitly, never as fabricated zero values."
        }
        root.addView(details)
        val scroll = ScrollView(this).apply { addView(root) }
        setContentView(scroll)
        registerUsbPermissionReceiver()
    }

    private fun actionButton(label: String, action: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { action() }
    }

    private fun setStatus(message: String) {
        runOnUiThread {
            if (!isFinishing && ::status.isInitialized) status.text = message
        }
    }

    private fun setDetails(message: String) {
        runOnUiThread {
            if (!isFinishing && ::details.isInitialized) details.text = message
        }
    }

    private fun requestBluetoothPermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            requestPermissions(
                arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT),
                REQUEST_BLUETOOTH
            )
        } else if (Build.VERSION.SDK_INT >= 23 &&
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), REQUEST_BLUETOOTH)
        } else setStatus("Bluetooth permissions are available.")
    }

    private fun hasBluetoothPermissions(): Boolean =
        if (Build.VERSION.SDK_INT >= 31)
            checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        else Build.VERSION.SDK_INT < 23 ||
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun showClassicDevices() {
        if (!hasBluetoothPermissions()) {
            setStatus("PERMISSION REQUIRED • Grant Bluetooth permissions first.")
            requestBluetoothPermissions()
            return
        }
        worker.execute {
            try {
                val probe = Elm327Session(this)
                val devices = probe.pairedObdCandidates()
                if (devices.isEmpty()) {
                    setStatus("NOT CONNECTED • No paired Bluetooth devices. Pair the ELM327 in Android Settings first.")
                    return@execute
                }
                runOnUiThread {
                    AlertDialog.Builder(this)
                        .setTitle("Paired Bluetooth devices")
                        .setItems(devices.map { "${it.first} • ${it.second}" }.toTypedArray()) { _, which ->
                            connectClassic(devices[which].second)
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            } catch (error: Exception) {
                setStatus("CLASSIC BLUETOOTH • ${error.message}")
            }
        }
    }

    private fun connectClassic(address: String) {
        setStatus("CONNECTING • Classic Bluetooth SPP ELM327…")
        worker.execute {
            try {
                session?.close()
                session = null
                val next = Elm327Session(this)
                next.connect(address)
                session = next
                setStatus("CONNECTED • Classic Bluetooth SPP; starting full ECU parameter test…")
                val test = next.runFullParameterTest()
                val probes = next.runFullDiagnosticTest()
                setDetails(renderTestResults(test) + renderDiagnosticProbes(probes))
                setStatus("CLASSIC SPP TEST COMPLETE • ${test.size} ECU-advertised PIDs and ${probes.size} additional diagnostic probes checked.")
            } catch (error: Exception) {
                runCatching { session?.close() }
                session = null
                setStatus("CONNECTION FAILED • ${error.message}")
            }
        }
    }

    private fun scanBleAdapters() {
        if (!hasBluetoothPermissions()) {
            setStatus("PERMISSION REQUIRED • Grant Bluetooth scan and connect permissions.")
            requestBluetoothPermissions()
            return
        }
        val manager = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = manager?.adapter
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) || adapter == null) {
            setStatus("UNAVAILABLE • Bluetooth LE hardware is not exposed.")
            return
        }
        if (!adapter.isEnabled) {
            setStatus("NOT CONNECTED • Turn Bluetooth on.")
            return
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            setStatus("UNAVAILABLE • Android BLE scanner is not available.")
            return
        }
        bleResults.clear()
        runCatching { bleScannerCallback?.let { scanner.stopScan(it) } }
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val address = result.device.address ?: return
                val name = result.scanRecord?.deviceName ?: runCatching { result.device.name }.getOrNull() ?: "BLE device"
                bleResults[address] = name
                setStatus("SCANNING BLE • Found ${bleResults.size} device(s). Select after scan completes.")
            }
            override fun onScanFailed(errorCode: Int) {
                setStatus("BLE SCAN FAILED • Android error $errorCode")
            }
        }
        bleScannerCallback = callback
        try {
            scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
            setStatus("SCANNING BLE • 12-second bounded scan.")
            main.postDelayed({
                runCatching { scanner.stopScan(callback) }
                if (bleResults.isEmpty()) setStatus("NOT CONNECTED • No BLE devices found. Check adapter power and range.")
                else showBleResults()
            }, 12_000L)
        } catch (error: SecurityException) {
            setStatus("PERMISSION REQUIRED • BLE scan access was denied.")
        }
    }

    private fun showBleResults() {
        val items = bleResults.entries.toList()
        runOnUiThread {
            AlertDialog.Builder(this)
                .setTitle("BLE devices • UART checked after connect")
                .setItems(items.map { "${it.value} • ${it.key}" }.toTypedArray()) { _, which ->
                    connectBle(items[which].key)
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun connectBle(address: String) {
        setStatus("CONNECTING • BLE GATT and UART service discovery…")
        worker.execute {
            var transport: BleElm327Transport? = null
            try {
                session?.close()
                session = null
                val opened = BleElm327Transport.connect(this, address)
                transport = opened
                val next = Elm327Session(this)
                next.connectWithStreams(opened.input, opened.output) { opened.close() }
                session = next
                setStatus("CONNECTED • BLE UART and ECU protocol verified.")
                val test = next.runFullParameterTest()
                val probes = next.runFullDiagnosticTest()
                setDetails(renderTestResults(test) + renderDiagnosticProbes(probes))
            } catch (error: Exception) {
                runCatching { session?.close() }
                session = null
                runCatching { transport?.close() }
                setStatus("BLE CONNECTION FAILED • ${error.message}")
            }
        }
    }

    private fun chooseUsbAdapter() {
        worker.execute {
            try {
                val candidates = UsbElm327Transport.candidates(this)
                if (candidates.isEmpty()) {
                    setStatus("NOT CONNECTED • No supported USB serial adapter detected. Check OTG cable and adapter.")
                    return@execute
                }
                runOnUiThread {
                    val labels = candidates.map {
                        "Device ${it.deviceId} • VID ${it.vendorId.toString(16)} PID ${it.productId.toString(16)} • ${it.driver} • ${it.portCount} port(s)"
                    }.toTypedArray()
                    AlertDialog.Builder(this)
                        .setTitle("USB serial adapters")
                        .setItems(labels) { _, which -> requestUsbPermission(candidates[which].deviceId) }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            } catch (error: Exception) {
                setStatus("USB UNAVAILABLE • ${error.message}")
            }
        }
    }

    private fun requestUsbPermission(deviceId: Int) {
        val manager = getSystemService(Context.USB_SERVICE) as UsbManager
        val device = manager.deviceList.values.firstOrNull { it.deviceId == deviceId }
        if (device == null) {
            setStatus("USB DEVICE DISCONNECTED • Reattach the adapter and retry.")
            return
        }
        pendingUsbDeviceId = deviceId
        if (manager.hasPermission(device)) {
            connectUsb(deviceId)
            return
        }
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(packageName)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val permissionIntent = PendingIntent.getBroadcast(this, deviceId, intent, flags)
        manager.requestPermission(device, permissionIntent)
        setStatus("USB PERMISSION • Approve Android's USB access prompt.")
    }

    private fun connectUsb(deviceId: Int) {
        setStatus("CONNECTING • USB serial ELM327 at 38400 baud…")
        worker.execute {
            session?.close()
            session = null
            var lastError: Exception? = null
            for (baud in listOf(38400, 9600, 115200, 19200, 57600, 10400)) {
                var transport: UsbElm327Transport? = null
                try {
                    setStatus("CONNECTING • USB serial ELM327 at $baud baud…")
                    val opened = UsbElm327Transport.open(this, deviceId, baud)
                    transport = opened
                    val next = Elm327Session(this)
                    next.connectWithStreams(opened.input, opened.output) { opened.close() }
                    session = next
                    setStatus("CONNECTED • USB serial and ECU protocol verified at $baud baud.")
                    val test = next.runFullParameterTest()
                    val probes = next.runFullDiagnosticTest()
                    setDetails("USB baud rate: $baud\n" + renderTestResults(test) + renderDiagnosticProbes(probes))
                    return@execute
                } catch (error: Exception) {
                    lastError = error
                    runCatching { session?.close() }
                    session = null
                    runCatching { transport?.close() }
                }
            }
            setStatus("USB CONNECTION FAILED • Tried common ELM327 serial rates (38400, 9600, 115200, 19200, 57600, 10400). ${lastError?.message}")
        }
    }

    private fun runFullParameterTest() {
        val active = session
        if (active == null) {
            setStatus("NOT CONNECTED • Connect an ELM327 adapter first.")
            return
        }
        setStatus("TESTING • Querying every ECU-advertised Mode 01 PID…")
        worker.execute {
            try {
                val results = active.runFullParameterTest()
                val probes = active.runFullDiagnosticTest()
                val valid = results.count { it.status.startsWith("VALID") }
                val failed = results.size - valid
                setDetails(renderTestResults(results) + renderDiagnosticProbes(probes))
                setStatus("PARAMETER TEST COMPLETE • $valid valid PID response(s), $failed unavailable/unsupported response(s), ${results.size} advertised PIDs plus ${probes.size} diagnostic probes tested.")
            } catch (error: Exception) {
                setStatus("PARAMETER TEST FAILED • ${error.message}")
            }
        }
    }

    private fun renderTestResults(results: List<Elm327Session.ParameterTestResult>): String {
        if (results.isEmpty()) return "The ECU did not advertise any readable Mode 01 PIDs."
        return results.joinToString("\n") { result ->
            val pid = result.pid.toString(16).uppercase().padStart(2, '0')
            val value = result.decoded?.let { " • ${"%.2f".format(it.value)} ${it.unit}" } ?: ""
            "PID $pid • ${result.status}$value" +
                (if (result.rawResponse.isNullOrBlank()) "" else "\n  ${result.rawResponse.take(100)}")
        }
    }

    private fun renderDiagnosticProbes(probes: List<Elm327Session.DiagnosticProbeResult>): String =
        "\n\nADDITIONAL READ-ONLY DIAGNOSTIC SERVICES\n" +
            probes.joinToString("\n") { probe ->
                "${probe.label} • ${probe.status}" +
                    (probe.response?.takeIf { it.isNotBlank() }?.let { "\n  ${it.take(180)}" } ?: "")
            }

    private fun readSnapshot() {
        val active = session
        if (active == null) {
            setStatus("NOT CONNECTED • Connect an ELM327 adapter first.")
            return
        }
        worker.execute {
            try {
                val snapshot = active.readSnapshot()
                val text = buildString {
                    appendLine("LIVE ECU DATA")
                    appendLine("Protocol: ${snapshot.adapterProtocol ?: "not reported"}")
                    appendLine("Supported PIDs: ${snapshot.supportedPids.size}")
                    appendLine("RPM: ${snapshot.rpm?.let { "${it.value} ${it.unit}" } ?: "UNAVAILABLE"}")
                    appendLine("Speed: ${snapshot.speed?.let { "${it.value} ${it.unit}" } ?: "UNAVAILABLE"}")
                    appendLine("Coolant: ${snapshot.coolant?.let { "${it.value} ${it.unit}" } ?: "UNAVAILABLE"}")
                    appendLine("Throttle: ${snapshot.throttle?.let { "${it.value} ${it.unit}" } ?: "UNAVAILABLE"}")
                    appendLine("Adapter voltage: ${snapshot.adapterVoltage?.let { "${it.value} ${it.unit}" } ?: "UNAVAILABLE"}")
                    appendLine("Stored DTCs: ${snapshot.troubleCodes.ifEmpty { listOf("None returned") }.joinToString()}")
                    if (snapshot.unsupportedOrUnavailable.isNotEmpty()) {
                        appendLine("Unavailable: ")
                        snapshot.unsupportedOrUnavailable.forEach { appendLine("• $it") }
                    }
                }
                setDetails(text)
                setStatus("READ COMPLETE • ECU response parsed; values reflect the current vehicle state.")
            } catch (error: Exception) {
                setStatus("READ FAILED • ${error.message}")
            }
        }
    }

    private fun confirmClearCodes() {
        if (session == null) {
            setStatus("NOT CONNECTED • Connect an ELM327 adapter first.")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Clear stored diagnostic codes?")
            .setMessage("This sends OBD service 04 to the ECU. It may erase freeze-frame diagnostic evidence and reset emissions-readiness monitors. It does not fix the fault; permanent DTCs may remain until the ECU verifies a repair. The app will refuse if it cannot verify engine RPM is at or below 50 RPM. Continue only with the vehicle safely stationary and ignition on, engine stopped.")
            .setPositiveButton("Clear codes") { _, _ ->
                val active = session ?: return@setPositiveButton
                setStatus("CLEARING • Verifying engine-off state and ECU acknowledgement…")
                worker.execute {
                    try {
                        val result = active.clearTroubleCodes(true)
                        setDetails(result.message + "\nRemaining codes: " + result.remainingCodes.ifEmpty { listOf("None returned") }.joinToString())
                        setStatus(if (result.cleared) "MODE 04 ACCEPTED • ${result.message}" else "CLEAR NOT CONFIRMED • ${result.message}")
                    } catch (error: Exception) {
                        setStatus("CLEAR REFUSED OR FAILED • ${error.message}")
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    @Suppress("DEPRECATION")
    private fun registerUsbPermissionReceiver() {
        val filter = IntentFilter(ACTION_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(usbPermissionReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(usbPermissionReceiver, filter)
        }
        usbReceiverRegistered = true
    }

    override fun onDestroy() {
        runCatching { bleScannerCallback?.let { (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter?.bluetoothLeScanner?.stopScan(it) } }
        worker.execute { runCatching { session?.close() }; session = null }
        worker.shutdown()
        if (usbReceiverRegistered) runCatching { unregisterReceiver(usbPermissionReceiver) }
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_BLUETOOTH = 5012
        private const val ACTION_USB_PERMISSION = "com.example.obdscanner.USB_PERMISSION"
    }
}
