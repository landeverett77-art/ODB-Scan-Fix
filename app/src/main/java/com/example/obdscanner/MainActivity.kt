package com.example.obdscanner
import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
class MainActivity : Activity() { override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState); val root=LinearLayout(this).apply { orientation=1; gravity=Gravity.CENTER; setPadding(32,32,32,32) }; root.addView(TextView(this).apply { text="OBD Android Scanner"; textSize=26f; gravity=Gravity.CENTER }); root.addView(TextView(this).apply { text="Android build baseline for OBD diagnostics. Vehicle connection, protocol support, and live parameter decoding will be integrated and tested separately."; textSize=15f; gravity=Gravity.CENTER }); setContentView(root) } }
