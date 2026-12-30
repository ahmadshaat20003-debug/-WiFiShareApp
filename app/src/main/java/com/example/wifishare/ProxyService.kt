package com.example.wifishare

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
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
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

class ProxyService : Service() {

    companion object {
        const val CHANNEL_ID = "WiFiShareChannel"
        const val NOTIFICATION_ID = 1
        const val ACTION_STOP = "ACTION_STOP"
        const val BROADCAST_UPDATE = "com.example.wifishare.UPDATE"

        var isServiceRunning = false
        var currentStatusText = "الحالة: متوقف"
        var connectedDevicesCount = 0
        val totalBytesTransferred = AtomicLong(0L)
    }

    private var manager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var serverSocket: ServerSocket? = null
    private val proxyPort = 8080
    private val executor = Executors.newCachedThreadPool()

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var customName: String = ""
    private var customPass: String = ""
    private var maxBytesLimit: Long = 0L

    private val statsHandler = Handler(Looper.getMainLooper())
    private val statsRunnable = object : Runnable {
        override fun run() {
            if (isServiceRunning) {
                checkLimitAndBroadcast()
                statsHandler.postDelayed(this, 1500)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        manager = getSystemService(Context.WIFI_P2P_SERVICE) as WifiP2pManager
        channel = manager?.initialize(this, mainLooper, null)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopEverything()
            return START_NOT_STICKY
        }

        if (!isServiceRunning) {
            customName = intent?.getStringExtra("networkName")?.trim() ?: ""
            customPass = intent?.getStringExtra("password")?.trim() ?: ""
            val limitMb = intent?.getLongExtra("limitMb", 0L) ?: 0L
            maxBytesLimit = if (limitMb > 0) limitMb * 1024L * 1024L else 0L

            totalBytesTransferred.set(0L)
            connectedDevicesCount = 0

            val notification = buildNotification("جاري تشغيل الشبكة ومشاركة الإنترنت...")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }

            acquireLocks()
            startSharing()
        }

        return START_STICKY
    }

    private fun acquireLocks() {
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WiFiShare::WakeLock")
        wakeLock?.acquire(12 * 60 * 60 * 1000L)

        val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wifiLock = wifiManager.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "WiFiShare::WifiLock")
        wifiLock?.acquire()
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {}
    }

    @SuppressLint("MissingPermission")
    private fun startSharing() {
        val listener = object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                isServiceRunning = true
                startProxyServer()
                statsHandler.post(statsRunnable)
                fetchGroupInfoWithRetry()
            }

            override fun onFailure(reason: Int) {
                currentStatusText = "فشل إنشاء الشبكة (رمز الخطأ: $reason).\nتأكد من تفعيل الواي فاي والموقع (GPS) وأن كلمة المرور 8 أحرف على الأقل."
                broadcastUpdate()
                stopEverything()
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            customName.isNotEmpty() && customPass.length >= 8
        ) {
            val formattedName = if (customName.startsWith("DIRECT-")) customName else "DIRECT-XY-$customName"
            val config = WifiP2pConfig.Builder()
                .setNetworkName(formattedName)
                .setPassphrase(customPass)
                .build()
            manager?.createGroup(channel, config, listener)
        } else {
            manager?.createGroup(channel, listener)
        }
    }

    @SuppressLint("MissingPermission")
    private fun fetchGroupInfoWithRetry() {
        Handler(Looper.getMainLooper()).postDelayed({
            manager?.requestGroupInfo(channel) { group ->
                if (group != null) {
                    connectedDevicesCount = group.clientList?.size ?: 0
                    val limitText = if (maxBytesLimit > 0) "${maxBytesLimit / (1024 * 1024)} MB" else "بلا حد"
                    currentStatusText = """
                        الحالة: يعمل في الخلفية ✅ (الحد: $limitText)
                        
                        1. اتصل من الهاتف الآخر بشبكة الواي فاي:
                        اسم الشبكة: ${group.networkName}
                        كلمة المرور: ${group.passphrase}
                        
                        2. عدّل إعدادات الواي فاي (Proxy يدوي):
                        المضيف (Host): 192.168.49.1
                        المنفذ (Port): $proxyPort
                    """.trimIndent()
                    broadcastUpdate()
                    updateNotification("البث نشط: ${group.networkName} | الأجهزة: $connectedDevicesCount")
                } else if (isServiceRunning) {
                    fetchGroupInfoWithRetry()
                }
            }
        }, 1000)
    }

    @SuppressLint("MissingPermission")
    private fun checkLimitAndBroadcast() {
        val usedBytes = totalBytesTransferred.get()
        if (maxBytesLimit > 0 && usedBytes >= maxBytesLimit) {
            currentStatusText = "تم إيقاف البث تلقائياً للوصول إلى الحد الأقصى للاستهلاك ✅"
            broadcastUpdate()
            stopEverything()
            return
        }

        manager?.requestGroupInfo(channel) { group ->
            if (group != null) {
                connectedDevicesCount = group.clientList?.size ?: 0
                val formattedData = formatBytes(usedBytes)
                updateNotification("الاستهلاك: $formattedData | الأجهزة المتصلة: $connectedDevicesCount")
                broadcastUpdate()
            }
        }
    }

    private fun broadcastUpdate() {
        val intent = Intent(BROADCAST_UPDATE).apply {
            putExtra("status", currentStatusText)
            putExtra("bytes", totalBytesTransferred.get())
            putExtra("clients", connectedDevicesCount)
            setPackage(packageName)
        }
        sendBroadcast(intent)
    }

    private fun startProxyServer() {
        executor.execute {
            try {
                serverSocket = ServerSocket(proxyPort)
                while (isServiceRunning) {
                    val clientSocket = serverSocket?.accept() ?: break
                    executor.execute { handleClient(clientSocket) }
                }
            } catch (_: Exception) {}
        }
    }

    private fun handleClient(client: Socket) {
        try {
            val clientIn = client.getInputStream()
            val clientOut = client.getOutputStream()

            val headerBytes = readHeaders(clientIn)
            if (headerBytes.isEmpty()) {
                client.close()
                return
            }

            val headerText = String(headerBytes, Charsets.ISO_8859_1)
            val lines = headerText.split("\r\n")
            val requestLine = lines.firstOrNull() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 3) return

            val method = parts[0]
            val target = parts[1]

            if (method.equals("CONNECT", ignoreCase = true)) {
                val hostPort = target.split(":")
                val host = hostPort[0]
                val port = if (hostPort.size > 1) hostPort[1].toInt() else 443

                val remoteSocket = Socket(host, port)
                clientOut.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                clientOut.flush()

                relayTraffic(client, remoteSocket)
            } else {
                val hostHeader = lines.find { it.startsWith("Host:", ignoreCase = true) }
                    ?.substringAfter(":")?.trim() ?: return
                val hostPort = hostHeader.split(":")
                val host = hostPort[0]
                val port = if (hostPort.size > 1) hostPort[1].toInt() else 80

                val remoteSocket = Socket(host, port)
                val remoteOut = remoteSocket.getOutputStream()
                remoteOut.write(headerBytes)
                remoteOut.flush()
                totalBytesTransferred.addAndGet(headerBytes.size.toLong())

                relayTraffic(client, remoteSocket)
            }
        } catch (_: Exception) {
try { client.close() } catch (_: Exception) {}
}
}
private fun readHeaders(input: InputStream): ByteArray {
val buffer = ArrayList()
var b: Int
while (input.read().also { b = it } != -1) {
buffer.add(b.toByte())
val size = buffer.size
if (size >= 4 &&
buffer[size - 4] == '\r'.code.toByte() &&
buffer[size - 3] == '\n'.code.toByte() &&
buffer[size - 2] == '\r'.code.toByte() &&
buffer[size - 1] == '\n'.code.toByte()
) {
break
}
}
return buffer.toByteArray()
}
private fun relayTraffic(client: Socket, remote: Socket) {
val t1 = Thread { copyStream(client.getInputStream(), remote.getOutputStream()) }
val t2 = Thread { copyStream(remote.getInputStream(), client.getOutputStream()) }
t1.start()
t2.start()
t1.join()
t2.join()
try { client.close() } catch (: Exception) {}
try { remote.close() } catch (: Exception) {}
}
private fun copyStream(input: InputStream, output: OutputStream) {
try {
val buf = ByteArray(8192)
var len: Int
while (input.read(buf).also { len = it } != -1) {
output.write(buf, 0, len)
output.flush()
totalBytesTransferred.addAndGet(len.toLong())
}
} catch (_: Exception) {}
}
private fun stopEverything() {
isServiceRunning = false
statsHandler.removeCallbacks(statsRunnable)
releaseLocks()
try { serverSocket?.close() } catch (_: Exception) {}
manager?.removeGroup(channel, null)
broadcastUpdate()
stopForeground(STOP_FOREGROUND_REMOVE)
stopSelf()
}
private fun createNotificationChannel() {
if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
val channel = NotificationChannel(
CHANNEL_ID,
"خدمة مشاركة الإنترنت",
NotificationManager.IMPORTANCE_LOW
)
val manager = getSystemService(NotificationManager::class.java)
manager.createNotificationChannel(channel)
}
}
private fun buildNotification(contentText: String): Notification {
val openAppIntent = Intent(this, MainActivity::class.java)
val pendingOpenIntent = PendingIntent.getActivity(
this, 0, openAppIntent, PendingIntent.FLAG_IMMUTABLE
)
val stopIntent = Intent(this, ProxyService::class.java).apply { action = ACTION_STOP }
val pendingStopIntent = PendingIntent.getService(
this, 1, stopIntent, PendingIntent.FLAG_IMMUTABLE
)
return NotificationCompat.Builder(this, CHANNEL_ID)
.setContentTitle("مشاركة إنترنت البطاقة")
.setContentText(contentText)
.setSmallIcon(android.R.drawable.ic_dialog_info)
.setContentIntent(pendingOpenIntent)
.addAction(android.R.drawable.ic_menu_close_clear_cancel, "إيقاف البث", pendingStopIntent)
.setOngoing(true)
.build()
}
private fun updateNotification(contentText: String) {
val manager = getSystemService(NotificationManager::class.java)
manager.notify(NOTIFICATION_ID, buildNotification(contentText))
}
override fun onDestroy() {
stopEverything()
executor.shutdownNow()
super.onDestroy()
}
override fun onBind(intent: Intent?): IBinder? = null
}
fun formatBytes(bytes: Long): String {
val mb = bytes / (1024.0 * 1024.0)
return if (mb >= 1024.0) {
String.format(Locale.US, "%.2f GB", mb / 1024.0)
} else {
String.format(Locale.US, "%.2f MB", mb)
}
}
