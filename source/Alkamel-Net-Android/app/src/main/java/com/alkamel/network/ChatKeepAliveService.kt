package com.alkamel.network

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ChatKeepAliveService : Service() {
    private val adsChecker = Executors.newScheduledThreadPool(2)
    @Volatile private var adsCheckStarted = false
    @Volatile private var competitionCheckStarted = false
    @Volatile private var networkFailureCount = 0
    @Volatile private var stoppedExplicitly = false

    companion object {
        const val ACTION_START = "com.alkamel.network.action.START_CHAT"
        const val ACTION_STOP = "com.alkamel.network.action.STOP_CHAT"
        const val ACTION_RESTART = "com.alkamel.network.action.RESTART_BACKGROUND_SERVICE"
        const val EXTRA_SHOW_ACTIVATION_NOTICE = "show_activation_notice"
        private const val CHANNEL_ID = "alkamel_chat_connection"
        private const val NOTIFICATION_ID = 39127
        private const val EVENTS_CHANNEL_ID = "alkamel_events"
        private const val ADS_NOTIFICATION_ID = 48120

        @Volatile
        var isServiceRunning: Boolean = false
    }

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "اتصال شبكة الكامل",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "إشعار دائم أثناء استمرار خدمات شبكة الكامل والدردشة في الخلفية"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
            val events = NotificationChannel(
                EVENTS_CHANNEL_ID,
                "تنبيهات شبكة الكامل",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "إشعارات الإعلانات والعروض وتأكيد العمل في الخلفية"
                enableVibration(true)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(events)
        }
        CompetitionNotificationManager.ensureNotificationChannel(this)
        startAdsUpdateMonitor()
        startPrivateNetworkMonitor()
        startCompetitionMonitor()
    }

    private fun startPrivateNetworkMonitor() {
        adsChecker.scheduleWithFixedDelay({
            val reachable = listOf("k.com", "k.net").any { host ->
                val connection = try {
                    (URL("http://$host/").openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 4000
                        readTimeout = 4000
                        instanceFollowRedirects = false
                        useCaches = false
                        setRequestProperty("Cache-Control", "no-cache, no-store")
                        setRequestProperty("Connection", "close")
                    }
                } catch (e: Exception) {
                    Log.d("AlkamelNet-Service", "Private network check failed for $host", e)
                    null
                }
                if (connection == null) false else try {
                    val status = connection.responseCode
                    status in 200..399 && connection.url.host.equals(host, ignoreCase = true)
                } catch (e: Exception) {
                    false
                } finally {
                    connection.disconnect()
                }
            }
            if (reachable) {
                networkFailureCount = 0
            } else {
                networkFailureCount++
                if (networkFailureCount >= 4) {
                    if (BackgroundActivationHelper.isForcedBackgroundEnabled(this)) {
                        // Keep persistent background service alive during brief Wi-Fi/Doze interruptions.
                        if (networkFailureCount == 4) {
                            Log.i("AlkamelNet-Service", "Private network temporarily unavailable; keeping forced background service active")
                        }
                    } else {
                        Log.w("AlkamelNet-Service", "Private network lost; stopping background service")
                        stoppedExplicitly = true
                        stopForegroundCompat()
                        stopSelf()
                    }
                }
            }
        }, 15, 15, TimeUnit.SECONDS)
    }

    private fun startAdsUpdateMonitor() {
        if (adsCheckStarted) return
        adsCheckStarted = true
        adsChecker.scheduleWithFixedDelay({
            try { checkForNewAds() } catch (e: Exception) { Log.w("AlkamelNet", "Advertisement update check failed", e) }
        }, 30, 300, TimeUnit.SECONDS)
    }

    private fun startCompetitionMonitor() {
        if (competitionCheckStarted) return
        competitionCheckStarted = true
        adsChecker.scheduleWithFixedDelay({
            try {
                CompetitionNotificationManager.syncAndCheckNotifications(this)
            } catch (e: Exception) {
                Log.w("AlkamelNet", "Competition notification check failed", e)
            }
        }, 10, 20, TimeUnit.SECONDS)
    }

    private fun checkForNewAds() {
        val connection = (URL("http://k.com/config.js").openConnection() as HttpURLConnection).apply {
            connectTimeout = 7000
            readTimeout = 7000
            requestMethod = "GET"
            setRequestProperty("Cache-Control", "no-cache, no-store")
            setRequestProperty("Pragma", "no-cache")
        }
        val body = try {
            if (connection.responseCode !in 200..299) return
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally { connection.disconnect() }
        val count = Regex("""imageCount\s*[:=]\s*(\d+)""").find(body)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: return
        val enabled = !Regex("""imageV\s*[:=]\s*false""", RegexOption.IGNORE_CASE).containsMatchIn(body)
        if (!enabled || count <= 0) return
        val prefs = getSharedPreferences("alkamel_ads_monitor", MODE_PRIVATE)
        val previous = prefs.getInt("last_image_count", -1)
        prefs.edit().putInt("last_image_count", count).apply()
        if (previous >= 0 && count > previous) {
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
            val openApp = PendingIntent.getActivity(
                this, ADS_NOTIFICATION_ID,
                Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
            )
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, EVENTS_CHANNEL_ID) else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
                    .setPriority(Notification.PRIORITY_HIGH)
                    .setDefaults(Notification.DEFAULT_ALL)
            }
            val notification = builder.setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle("إعلان جديد في شبكة الكامل")
                .setContentText("تمت إضافة ${count - previous} صورة جديدة إلى قسم الإعلانات والعروض.")
                .setAutoCancel(true).setContentIntent(openApp).build()
            getSystemService(NotificationManager::class.java).notify(ADS_NOTIFICATION_ID, notification)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stoppedExplicitly = true
            BackgroundActivationHelper.cancelServiceRestart(this)
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }
        stoppedExplicitly = false
        BackgroundActivationHelper.cancelServiceRestart(this)

        val openApp = PendingIntent.getActivity(
            this, NOTIFICATION_ID,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
        )
        val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }.setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle("شبكة الكامل تعمل في الخلفية")
            .setContentText("العمل المستمر في الخلفية مفعّل لخدمات الشبكة والدردشة والإشعارات")
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .setContentIntent(openApp)
            .build()

        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isServiceRunning = true
            if (intent?.getBooleanExtra(EXTRA_SHOW_ACTIVATION_NOTICE, false) == true) {
                BackgroundActivationHelper.postBackgroundActivatedNotification(this)
            }
        } catch (e: Exception) {
            Log.e("AlkamelNet-Service", "Unable to start foreground service", e)
            isServiceRunning = false
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Schedule automatic service restart if the OS terminates the task after swiping it away.
        if (!stoppedExplicitly && BackgroundActivationHelper.isForcedBackgroundEnabled(this)) {
            BackgroundActivationHelper.scheduleServiceRestart(applicationContext, 1500L)
        }
        super.onTaskRemoved(rootIntent)
    }

    private fun stopForegroundCompat() {
        isServiceRunning = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE)
        else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    override fun onDestroy() {
        isServiceRunning = false
        adsChecker.shutdownNow()
        if (!stoppedExplicitly && BackgroundActivationHelper.isForcedBackgroundEnabled(this)) {
            BackgroundActivationHelper.scheduleServiceRestart(applicationContext, 2000L)
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
