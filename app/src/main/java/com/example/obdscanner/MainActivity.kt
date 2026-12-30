package com.example.obdscanner
import android.app.Activity
import android.Manifest
import android.os.Build
import android.os.Bundle
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.bluetooth.BluetoothManager
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
class MainActivity : Activity() {
 override fun onCreate(savedInstanceState: Bundle?) {
  super.onCreate(savedInstanceState)
  val pm=packageManager
  val usbHost=pm.hasSystemFeature(PackageManager.FEATURE_USB_HOST)
  val usb=getSystemService(Context.USB_SERVICE) as? UsbManager
  val usbDevices=usb?.deviceList?.size ?: 0
  val btFeature=pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH)
  val btManager=getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
  val adapter=btManager?.adapter
  val btPermissionMissing=Build.VERSION.SDK_INT>=31 &&
   checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)!=PackageManager.PERMISSION_GRANTED
  val btStatus=when {
   !btFeature -> "UNAVAILABLE • no Bluetooth hardware"
   adapter==null -> "UNAVAILABLE • Bluetooth adapter not exposed"
   btPermissionMissing -> "PERMISSION REQUIRED • grant Bluetooth connect permission to check radio state"
   !adapter.isEnabled -> "NOT CONNECTED • Bluetooth is disabled"
   else -> "Available • no paired/connected OBD adapter verified"
  }
  val usbStatus=when {
   !usbHost -> "UNAVAILABLE • USB host/OTG is not supported"
   usbDevices==0 -> "NOT CONNECTED • no USB adapter attached"
   else -> "$usbDevices USB device(s) attached • OBD compatibility not yet verified"
  }
  val root=LinearLayout(this).apply { orientation=1; gravity=Gravity.CENTER; setPadding(32,32,32,32) }
  root.addView(TextView(this).apply { text="OBD Android Scanner"; textSize=26f; gravity=Gravity.CENTER })
  root.addView(TextView(this).apply {
   text="ADAPTER CAPABILITIES\nBluetooth: $btStatus\nUSB: $usbStatus\n\nNo live vehicle data is shown until a compatible ELM327 adapter is connected and protocol negotiation succeeds."
   textSize=15f; gravity=Gravity.CENTER; setPadding(0,20,0,0)
  })
  setContentView(root)
 }
}
