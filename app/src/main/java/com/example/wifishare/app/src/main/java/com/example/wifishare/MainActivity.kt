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
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var etNetworkName: EditText
    private lateinit var etPassword: EditText
    private lateinit var tvNetworkInfo: TextView
    private lateinit var tvProxyInfo: TextView
    private lateinit var tvConnectedDevices: TextView
    private lateinit var tvDataUsage: TextView
    private lateinit var etDataLimit: EditText
    private lateinit var btnToggleShare: Button
    private lateinit var btnBatteryOptimization: Button

    private val updateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            updateUI()
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val allGranted = permissions.entries.all { it.value }
        if (allGranted) {
            startProxyService()
        } else {
            Toast.makeText(this, "يجب منح جميع الأذونات لإنشاء الشبكة", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        etNetworkName = findViewById(R.id.etNetworkName)
        etPassword = findViewById(R.id.etPassword)
        tvNetworkInfo = findViewById(R.id.tvNetworkInfo)
        tvProxyInfo = findViewById(R.id.tvProxyInfo)
        tvConnectedDevices = findViewById(R.id.tvConnectedDevices)
        tvDataUsage = findViewById(R.id.tvDataUsage)
        etDataLimit = findViewById(R.id.etDataLimit)
        btnToggleShare = findViewById(R.id.btnToggleShare)
        btnBatteryOptimization = findViewById(R.id.btnBatteryOptimization)

        btnToggleShare.setOnClickListener {
            if (ProxyService.isRunning) {
                stopProxyService()
            } else {
                checkPermissionsAndStart()
            }
        }

        btnBatteryOptimization.setOnClickListener {
            requestBatteryOptimizationExemption()
        }

        updateUI()
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun onResume() {
        super.onResume()
        val filter = IntentFilter(ProxyService.BROADCAST_UPDATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(updateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(updateReceiver, filter)
        }
        updateUI()
    }

    override fun onPause() {
        super.onPause()
        unregisterReceiver(updateReceiver)
    }

    private fun checkPermissionsAndStart() {
        val requiredPermissions = mutableListOf<String>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requiredPermissions.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            requiredPermissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        requiredPermissions.add(Manifest.permission.ACCESS_FINE_LOCATION)
        requiredPermissions.add(Manifest.permission.ACCESS_COARSE_LOCATION)

        val missing = requiredPermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (missing.isEmpty()) {
            startProxyService()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun startProxyService() {
        val ssid = etNetworkName.text.toString().trim()
        val pass = etPassword.text.toString().trim()
        val limitStr = etDataLimit.text.toString().trim()
        val limitMb = limitStr.toLongOrNull() ?: 0L

        if (pass.length < 8) {
            Toast.makeText(this, "كلمة المرور يجب أن تكون 8 أحرف على الأقل", Toast.LENGTH_SHORT).show()
            return
        }

        val intent = Intent(this, ProxyService::class.java).apply {
            action = ProxyService.ACTION_START
            putExtra(ProxyService.EXTRA_SSID, ssid)
            putExtra(ProxyService.EXTRA_PASS, pass)
            putExtra(ProxyService.EXTRA_LIMIT_MB, limitMb)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun stopProxyService() {
        val intent = Intent(this, ProxyService::class.java).apply {
            action = ProxyService.ACTION_STOP
        }
        startService(intent)
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryOptimizationExemption() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!powerManager.isIgnoringBatteryOptimizations(packageName)) {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } else {
                Toast.makeText(this, "التطبيق مستثنى بالفعل من توفير البطارية", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun updateUI() {
        if (ProxyService.isRunning) {
            tvStatus.text = "الحالة: قيد التشغيل"
            tvStatus.setBackgroundColor(0xFFC8E6C9.toInt())
            tvStatus.setTextColor(0xFF2E7D32.toInt())

            btnToggleShare.text = "إيقاف المشاركة"
            btnToggleShare.setBackgroundColor(0xFFD32F2F.toInt())

            etNetworkName.isEnabled = false
            etPassword.isEnabled = false
            etDataLimit.isEnabled = false

            tvNetworkInfo.text = "الشبكة: ${ProxyService.currentSsid}\nكلمة المرور: ${ProxyService.currentPass}"
        } else {
            tvStatus.text = "الحالة: متوقف"
            tvStatus.setBackgroundColor(0xFFE0E0E0.toInt())
            tvStatus.setTextColor(0xFF333333.toInt())

            btnToggleShare.text = "تشغيل المشاركة"
            btnToggleShare.setBackgroundColor(0xFF1976D2.toInt())

            etNetworkName.isEnabled = true
            etPassword.isEnabled = true
            etDataLimit.isEnabled = true

            tvNetworkInfo.text = "اسم الشبكة الفعلي: في انتظار التشغيل..."
        }

        tvConnectedDevices.text = "الأجهزة المتصلة حالياً: ${ProxyService.connectedClientsCount}"

        val bytes = ProxyService.totalBytesTransferred.get()
        val mb = bytes / (1024.0 * 1024.0)
        val formatted = if (mb >= 1024.0) {
            String.format("%.2f GB", mb / 1024.0)
        } else {
            String.format("%.2f MB", mb)
        }
        tvDataUsage.text = "البيانات المستهلكة: $formatted"
    }
}
