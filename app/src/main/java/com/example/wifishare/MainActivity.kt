package com.example.wifishare

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var etNetworkName: EditText
    private lateinit var etPassword: EditText
    private lateinit var etDataLimit: EditText
    private lateinit var btnToggle: Button
    private lateinit var btnBattery: Button
    private lateinit var tvStats: TextView
    private lateinit var tvStatus: TextView

    private val updateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val status = intent?.getStringExtra("status") ?: return
            val bytes = intent.getLongExtra("bytes", 0L)
            val clients = intent.getIntExtra("clients", 0)

            tvStatus.text = status
            tvStats.text = "الاستهلاك: ${formatBytes(bytes)} | الأجهزة المتصلة: $clients"
            updateUIState()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etNetworkName = findViewById(R.id.etNetworkName)
        etPassword = findViewById(R.id.etPassword)
        etDataLimit = findViewById(R.id.etDataLimit)
        btnToggle = findViewById(R.id.btnToggle)
        btnBattery = findViewById(R.id.btnBattery)
        tvStats = findViewById(R.id.tvStats)
        tvStatus = findViewById(R.id.tvStatus)

        btnToggle.setOnClickListener {
            if (!ProxyService.isServiceRunning) {
                checkPermissionsAndStart()
            } else {
                stopProxyService()
            }
        }

        btnBattery.setOnClickListener {
            requestIgnoreBatteryOptimizations()
        }
    }

    override fun onResume() {
        super.onResume()
        tvStatus.text = ProxyService.currentStatusText
        tvStats.text = "الاستهلاك: ${formatBytes(ProxyService.totalBytesTransferred.get())} | الأجهزة المتصلة: ${ProxyService.connectedDevicesCount}"
        updateUIState()
        checkBatteryButtonVisibility()

        val filter = IntentFilter(ProxyService.BROADCAST_UPDATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(updateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(updateReceiver, filter)
        }
    }

    override fun onPause() {
        super.onPause()
        unregisterReceiver(updateReceiver)
    }

    private fun updateUIState() {
        val running = ProxyService.isServiceRunning
        btnToggle.text = if (running) "إيقاف البث" else "بدء البث ومشاركة الإنترنت"
        etNetworkName.isEnabled = !running
        etPassword.isEnabled = !running
        etDataLimit.isEnabled = !running
    }

    private fun checkBatteryButtonVisibility() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName)) {
                btnBattery.text = "تم تفعيل استثناء البطارية ✅"
                btnBattery.isEnabled = false
            }
        }
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizations() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            }
        }
    }

    private fun checkPermissionsAndStart() {
        val pass = etPassword.text.toString().trim()
        if (pass.isNotEmpty() && pass.length < 8) {
            Toast.makeText(this, "كلمة المرور يجب أن تكون 8 أحرف على الأقل", Toast.LENGTH_SHORT).show()
            return
        }

        val permissions = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        val missing = permissions.filter {
            ActivityCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 100)
        } else {
            startProxyService()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 100 && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
            startProxyService()
        } else {
            Toast.makeText(this, "يجب منح كافة الصلاحيات لعمل التطبيق", Toast.LENGTH_LONG).show()
        }
    }

    private fun startProxyService() {
        val limitMb = etDataLimit.text.toString().trim().toLongOrNull() ?: 0L
        val intent = Intent(this, ProxyService::class.java).apply {
            putExtra("networkName", etNetworkName.text.toString())
            putExtra("password", etPassword.text.toString())
            putExtra("limitMb", limitMb)
        }
        ContextCompat.startForegroundService(this, intent)
        tvStatus.text = "جاري إنشاء الشبكة..."
    }

    private fun stopProxyService() {
        ProxyService.currentStatusText = "الحالة: متوقف"
        val intent = Intent(this, ProxyService::class.java).apply {
            action = ProxyService.ACTION_STOP
        }
        startService(intent)
        updateUIState()
    }
}
