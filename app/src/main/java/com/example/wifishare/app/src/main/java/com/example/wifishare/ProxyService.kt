package com.example.wifishare

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class ProxyService : Service() {

    companion object {
        const val ACTION_START = "ACTION_START"
        const val ACTION_STOP = "ACTION_STOP"
        const val BROADCAST_UPDATE = "com.example.wifishare.UPDATE"

        const val EXTRA_SSID = "EXTRA_SSID"
        const val EXTRA_PASS = "EXTRA_PASS"
        const val EXTRA_LIMIT_MB = "EXTRA_LIMIT_MB"

        var isRunning = false
        var currentSsid = ""
        var currentPass = ""
        var connectedClientsCount = 0
        val totalBytesTransferred = AtomicLong(0L)
    }

    private var serverSocket: ServerSocket? = null
    private val isProxyActive = AtomicBoolean(false)
    private val executor = Executors.newCachedThreadPool()

    private var wifiP2pManager: WifiP2pManager? = null
    private var wifiP2pChannel: WifiP2pManager.Channel? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var dataLimitBytes: Long = 0L
    private val statsHandler = Handler(Looper.getMainLooper())
    private val statsRunnable = object : Runnable {
        override fun run() {
            if (isRunning) {
                checkDevicesAndDataLimit()
                sendBroadcastUpdate()
                statsHandler.postDelayed(this, 1500)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        wifiP2pManager = getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        wifiP2pChannel = wifiP2pManager?.initialize(this, mainLooper, null)
        acquireLocks()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val desiredSsid = intent.getStringExtra(EXTRA_SSID) ?: "DIRECT-MyShare"
                val desiredPass = intent.getStringExtra(EXTRA_PASS) ?: "12345678"
                val limitMb = intent.getLongExtra(EXTRA_LIMIT_MB, 0L)
                dataLimitBytes = if (limitMb > 0) limitMb * 1024L * 1024L else 0L

                totalBytesTransferred.set(0L)
                connectedClientsCount = 0
                isRunning = true

                startForeground(1, createNotification("جاري تشغيل الشبكة والبروكسي..."))
                startWifiDirectGroup(desiredSsid, desiredPass)
                startProxyServer()
                statsHandler.post(statsRunnable)
            }
            ACTION_STOP -> {
                stopEverything()
            }
        }
        return START_STICKY
    }

    private fun acquireLocks() {
        try {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WiFiShare::ProxyWakeLock")
            wakeLock?.acquire()

            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val lockType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wifiManager.createWifiLock(lockType, "WiFiShare::ProxyWifiLock")
            wifiLock?.acquire()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startWifiDirectGroup(desiredSsid: String, desiredPass: String) {
        val manager = wifiP2pManager ?: return
        val channel = wifiP2pChannel ?: return

        manager.removeGroup(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                createGroupInternal(manager, channel, desiredSsid, desiredPass)
            }

            override fun onFailure(reason: Int) {
                createGroupInternal(manager, channel, desiredSsid, desiredPass)
            }
        })
    }

    @SuppressLint("MissingPermission")
    private fun createGroupInternal(
        manager: WifiP2pManager,
        channel: WifiP2pManager.Channel,
        desiredSsid: String,
        desiredPass: String
    ) {
        val actionListener = object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                requestGroupDetails()
            }

            override fun onFailure(reason: Int) {
                currentSsid = "فشل إنشاء الشبكة (رمز: $reason)"
                sendBroadcastUpdate()
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val validSsid = if (desiredSsid.startsWith("DIRECT-")) desiredSsid else "DIRECT-$desiredSsid"
            val validPass = if (desiredPass.length >= 8) desiredPass else "12345678"

            val config = WifiP2pConfig.Builder()
                .setNetworkName(validSsid)
                .setPassphrase(validPass)
                .enablePersistentMode(false)
                .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_2GHZ)
                .build()

            manager.createGroup(channel, config, actionListener)
        } else {
            manager.createGroup(channel, actionListener)
        }
    }

    @SuppressLint("MissingPermission")
    private fun requestGroupDetails() {
        val manager = wifiP2pManager ?: return
        val channel = wifiP2pChannel ?: return

        manager.requestGroupInfo(channel) { group ->
            if (group != null) {
                currentSsid = group.networkName ?: "غير معروف"
                currentPass = group.passphrase ?: "غير معروف"
                connectedClientsCount = group.clientList?.size ?: 0
                updateNotification("الشبكة: $currentSsid | المتصلون: $connectedClientsCount")
                sendBroadcastUpdate()
            } else {
                statsHandler.postDelayed({ requestGroupDetails() }, 1000)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun checkDevicesAndDataLimit() {
        val manager = wifiP2pManager
        val channel = wifiP2pChannel
        if (manager != null && channel != null) {
            manager.requestGroupInfo(channel) { group ->
                if (group != null) {
                    connectedClientsCount = group.clientList?.size ?: 0
                    if (group.networkName != null) currentSsid = group.networkName
                    if (group.passphrase != null) currentPass = group.passphrase
                }
            }
        }

        val usedBytes = totalBytesTransferred.get()
        if (dataLimitBytes > 0 && usedBytes >= dataLimitBytes) {
            stopEverything()
            return
        }

        val formattedUsage = formatBytes(usedBytes)
        updateNotification("متصل: $connectedClientsCount | الاستهلاك: $formattedUsage")
    }

    private fun startProxyServer() {
        isProxyActive.set(true)
        executor.execute {
            try {
                serverSocket = ServerSocket()
                serverSocket?.reuseAddress = true
                serverSocket?.bind(InetSocketAddress("0.0.0.0", 8080))

                while (isProxyActive.get()) {
                    val clientSocket = serverSocket?.accept() ?: break
                    executor.execute { handleClient(clientSocket) }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private fun handleClient(clientSocket: Socket) {
        var remoteSocket: Socket? = null
        try {
            clientSocket.soTimeout = 30000
            val clientIn = clientSocket.getInputStream()
            val clientOut = clientSocket.getOutputStream()

            val headerBytes = ByteArray(8192)
            val bytesRead = clientIn.read(headerBytes)
            if (bytesRead <= 0) {
                clientSocket.close()
                return
            }

            totalBytesTransferred.addAndGet(bytesRead.toLong())
            val requestText = String(headerBytes, 0, bytesRead, Charsets.ISO_8859_1)
            val lines = requestText.split("\r\n")
            if (lines.isEmpty()) {
                clientSocket.close()
                return
            }

            val firstLineParts = lines[0].split(" ")
            if (firstLineParts.size < 3) {
                clientSocket.close()
                return
            }

            val method = firstLineParts[0].uppercase()
            val urlOrHost = firstLineParts[1]

            var targetHost = ""
            var targetPort = if (method == "CONNECT") 443 else 80

            if (method == "CONNECT") {
                val hostPort = urlOrHost.split(":")
                targetHost = hostPort[0]
                if (hostPort.size > 1) targetPort = hostPort[1].toIntOrNull() ?: 443
            } else {
                for (line in lines) {
                    if (line.startsWith("Host:", ignoreCase = true)) {
                        val hostVal = line.substring(5).trim().split(":")
                        targetHost = hostVal[0]
if (hostVal.size > 1) targetPort = hostVal[1].toIntOrNull() ?: 80
break
}
}
}
if (targetHost.isEmpty()) {
clientSocket.close()
return
}
remoteSocket = Socket()
remoteSocket.connect(InetSocketAddress(targetHost, targetPort), 15000)
remoteSocket.soTimeout = 30000
val remoteIn = remoteSocket.getInputStream()
val remoteOut = remoteSocket.getOutputStream()
if (method == "CONNECT") {
val okResponse = "HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
clientOut.write(okResponse)
clientOut.flush()
} else {
remoteOut.write(headerBytes, 0, bytesRead)
remoteOut.flush()
}
val t1 = Thread { relayData(clientIn, remoteOut) }
val t2 = Thread { relayData(remoteIn, clientOut) }
t1.start()
t2.start()
t1.join()
t2.join()
} catch (e: Exception) {
// تجاهل أخطاء انقطاع الاتصال الطبيعي
} finally {
try { remoteSocket?.close() } catch (e: Exception) {}
try { clientSocket.close() } catch (e: Exception) {}
}
}
private fun relayData(input: InputStream, output: OutputStream) {
val buffer = ByteArray(16384)
try {
while (isProxyActive.get()) {
val read = input.read(buffer)
if (read == -1) break
output.write(buffer, 0, read)
output.flush()
totalBytesTransferred.addAndGet(read.toLong())
}
} catch (e: Exception) {
}
}
@SuppressLint("MissingPermission")
private fun stopEverything() {
isRunning = false
isProxyActive.set(false)
statsHandler.removeCallbacks(statsRunnable)
try { serverSocket?.close() } catch (e: Exception) {}
try {
val channel = wifiP2pChannel
if (channel != null) {
wifiP2pManager?.removeGroup(channel, null)
}
} catch (e: Exception) {}
try {
if (wakeLock?.isHeld == true) wakeLock?.release()
if (wifiLock?.isHeld == true) wifiLock?.release()
} catch (e: Exception) {}
sendBroadcastUpdate()
if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
stopForeground(STOP_FOREGROUND_REMOVE)
} else {
@Suppress("DEPRECATION")
stopForeground(true)
}
stopSelf()
}
private fun sendBroadcastUpdate() {
val intent = Intent(BROADCAST_UPDATE)
intent.setPackage(packageName)
sendBroadcast(intent)
}
private fun createNotification(contentText: String): Notification {
val channelId = "wifi_share_proxy_channel"
if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
val channel = NotificationChannel(
channelId,
"خدمة مشاركة الواي فاي",
NotificationManager.IMPORTANCE_LOW
)
val manager = getSystemService(NotificationManager::class.java)
manager.createNotificationChannel(channel)
}
val openIntent = Intent(this, MainActivity::class.java)
val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
PendingIntent.FLAG_IMMUTABLE
} else {
0
}
val pendingIntent = PendingIntent.getActivity(this, 0, openIntent, flags)
return NotificationCompat.Builder(this, channelId)
.setContentTitle("WiFi Share Proxy يعمل")
.setContentText(contentText)
.setSmallIcon(android.R.drawable.ic_dialog_info)
.setContentIntent(pendingIntent)
.setOngoing(true)
.build()
}
private fun updateNotification(contentText: String) {
val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
manager.notify(1, createNotification(contentText))
}
private fun formatBytes(bytes: Long): String {
val mb = bytes / (1024.0 * 1024.0)
return if (mb >= 1024.0) {
String.format("%.2f GB", mb / 1024.0)
} else {
String.format("%.2f MB", mb)
}
}
override fun onDestroy() {
stopEverything()
super.onDestroy()
}
override fun onBind(intent: Intent?): IBinder? = null
}
