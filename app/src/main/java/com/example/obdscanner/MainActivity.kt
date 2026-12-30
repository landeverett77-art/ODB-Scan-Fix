package com.example.obdscanner

import android.Manifest
import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.bluetooth.BluetoothManager
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(32, 32, 32, 32)
        }
        root.addView(TextView(this).apply {
            text = "OBD Android Scanner"
            textSize = 26f
            gravity = Gravity.CENTER
        })
        status = TextView(this).apply {
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, 20, 0, 12)
        }
        root.addView(status)
        root.addView(Button(this).apply {
            text = "Grant Bluetooth connection permission"
            setOnClickListener {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    requestPermissions(
                        arrayOf(Manifest.permission.BLUETOOTH_CONNECT),
                        REQUEST_BLUETOOTH_CONNECT
                    )
                } else {
                    refreshCapabilities()
                }
            }
        })
        root.addView(Button(this).apply {
            text = "Refresh adapter capabilities"
            setOnClickListener { refreshCapabilities() }
        })
        root.addView(TextView(this).apply {
            text = "The diagnostic engine supports paired Classic Bluetooth SPP ELM327 adapters. Pair the adapter in Android Bluetooth Settings first. BLE-only and USB adapters are not yet connected to the protocol engine. Only read-only live PIDs and Mode 03 DTC retrieval are implemented; no ECU coding, actuator tests, or DTC clearing."
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(0, 18, 0, 0)
        })
        setContentView(root)
        refreshCapabilities()
    }

    override fun onResume() {
        super.onResume()
        if (::status.isInitialized) refreshCapabilities()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_BLUETOOTH_CONNECT) refreshCapabilities()
    }

    private fun refreshCapabilities() {
        val pm = packageManager
        val usbHost = pm.hasSystemFeature(PackageManager.FEATURE_USB_HOST)
        val usb = getSystemService(Context.USB_SERVICE) as? UsbManager
        val usbStatus = when {
            !usbHost -> "UNAVAILABLE • USB host/OTG is not supported"
            usb == null -> "UNAVAILABLE • USB service is not exposed"
            usb.deviceList.isEmpty() -> "NOT CONNECTED • no USB device attached"
            else -> "DEVICE DETECTED • ${usb.deviceList.size} device(s); USB serial/OBD protocol support is not yet integrated"
        }

        val btFeature = pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH)
        val btManager = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val permissionMissing = Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        val btStatus = when {
            !btFeature -> "UNAVAILABLE • no Classic Bluetooth hardware"
            permissionMissing -> "PERMISSION REQUIRED • grant Bluetooth connection access"
            btManager?.adapter == null -> "UNAVAILABLE • Bluetooth adapter is not exposed"
            !btManager.adapter.isEnabled -> "NOT CONNECTED • Bluetooth is disabled"
            else -> {
                val paired = runCatching { btManager.adapter.bondedDevices.orEmpty() }.getOrNull()
                if (paired == null) "AVAILABLE • paired-device list unavailable"
                else "AVAILABLE • ${paired.size} paired device(s); ELM327 compatibility is not yet confirmed"
            }
        }
        status.text = "ADAPTER CAPABILITIES\nBluetooth SPP: $btStatus\nUSB: $usbStatus\n\nNo live vehicle readings are shown until the adapter connects and the ECU returns valid PID responses."
    }

    companion object {
        private const val REQUEST_BLUETOOTH_CONNECT = 5012
    }
}
