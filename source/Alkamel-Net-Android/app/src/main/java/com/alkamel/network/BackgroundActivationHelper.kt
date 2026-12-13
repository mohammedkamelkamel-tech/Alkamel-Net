package com.alkamel.network

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log

/**
 * Manages persistent foreground background service activation, auto-restart scheduling,
 * confirmation notifications, and local activation persistence without forcing navigation
 * to Battery or App info settings.
 */
object BackgroundActivationHelper {

    const val PREFS_NAME = "alkamel_app_setup"
    const val KEY_FIRST_RUN_ASKED = "first_run_setup_asked"
    const val KEY_BACKGROUND_ENABLED = "background_enabled"
    const val KEY_BACKGROUND_VERIFIED = "background_verified"
    const val KEY_BACKGROUND_FORCED = "background_forced"
    const val KEY_BATTERY_UNRESTRICTED = "battery_unrestricted"

    private const val EVENTS_CHANNEL_ID = "alkamel_events"
    private const val ACTIVATION_NOTIFICATION_ID = 39128
    private const val RESTART_REQUEST_CODE = 39129

    data class ActivationStatus(
        val notificationGranted: Boolean,
        val batteryUnrestricted: Boolean,
        val serviceRunning: Boolean
    ) {
        val isServiceActivated: Boolean
            get() = notificationGranted && serviceRunning

        val isFullyActivated: Boolean
            get() = notificationGranted && batteryUnrestricted && serviceRunning
    }

    fun hasNotificationPermission(context: Context): Boolean {
        return Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    fun isBatteryUnrestricted(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        return runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.isIgnoringBatteryOptimizations(context.packageName) == true
        }.getOrDefault(false)
    }

    fun isForcedBackgroundEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_BACKGROUND_ENABLED, false) ||
            prefs.getBoolean(KEY_BACKGROUND_FORCED, false)
    }

    fun markForcedBackgroundEnabled(context: Context, enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean(KEY_FIRST_RUN_ASKED, true)
            .putBoolean(KEY_BACKGROUND_ENABLED, enabled)
            .putBoolean(KEY_BACKGROUND_VERIFIED, enabled)
            .putBoolean(KEY_BACKGROUND_FORCED, enabled)
            .putBoolean(KEY_BATTERY_UNRESTRICTED, isBatteryUnrestricted(context))
            .apply()
    }

    fun getRealStatus(context: Context): ActivationStatus {
        return ActivationStatus(
            notificationGranted = hasNotificationPermission(context),
            batteryUnrestricted = isBatteryUnrestricted(context),
            serviceRunning = ChatKeepAliveService.isServiceRunning
        )
    }

    fun persistRealStatus(context: Context, status: ActivationStatus) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean(KEY_BACKGROUND_ENABLED, status.isServiceActivated)
            .putBoolean(KEY_BACKGROUND_VERIFIED, status.isServiceActivated)
            .putBoolean(KEY_BACKGROUND_FORCED, status.isServiceActivated)
            .putBoolean(KEY_BATTERY_UNRESTRICTED, status.batteryUnrestricted)
            .apply()
    }

    fun startKeepAliveService(context: Context, showActivationNotification: Boolean = false): Boolean {
        val intent = Intent(context, ChatKeepAliveService::class.java).apply {
            action = ChatKeepAliveService.ACTION_START
            putExtra(ChatKeepAliveService.EXTRA_SHOW_ACTIVATION_NOTICE, showActivationNotification)
        }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            true
        } catch (e: Exception) {
            Log.e("AlkamelNet", "Unable to start persistent background service", e)
            false
        }
    }

    fun scheduleServiceRestart(context: Context, delayMs: Long = 2000L) {
        if (!isForcedBackgroundEnabled(context)) return
        runCatching {
            val restartIntent = Intent(context, BackgroundKeepAliveReceiver::class.java).apply {
                action = ChatKeepAliveService.ACTION_RESTART
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                RESTART_REQUEST_CODE,
                restartIntent,
                flags
            )
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val triggerAt = SystemClock.elapsedRealtime() + delayMs.coerceAtLeast(1000L)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pendingIntent)
            } else {
                alarmManager.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pendingIntent)
            }
        }.onFailure {
            Log.w("AlkamelNet", "Unable to schedule background service auto-restart", it)
        }
    }

    fun cancelServiceRestart(context: Context) {
        runCatching {
            val restartIntent = Intent(context, BackgroundKeepAliveReceiver::class.java).apply {
                action = ChatKeepAliveService.ACTION_RESTART
            }
            val flags = PendingIntent.FLAG_NO_CREATE or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
            val existing = PendingIntent.getBroadcast(context, RESTART_REQUEST_CODE, restartIntent, flags)
            if (existing != null) {
                val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
                alarmManager?.cancel(existing)
                existing.cancel()
            }
        }
    }

    /**
     * Posts a clear confirmation notification once the persistent foreground service is
     * genuinely running and notification permission is granted.
     */
    fun postBackgroundActivatedNotification(context: Context) {
        if (!hasNotificationPermission(context)) return
        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    EVENTS_CHANNEL_ID,
                    "تنبيهات شبكة الكامل",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "إشعارات الدردشة والإعلانات وحالة العمل في الخلفية"
                    enableVibration(true)
                }
                manager.createNotificationChannel(channel)
            }
            val openApp = PendingIntent.getActivity(
                context,
                ACTIVATION_NOTIFICATION_ID,
                Intent(context, MainActivity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                ),
                PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
            )
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(context, EVENTS_CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(context)
                    .setPriority(Notification.PRIORITY_HIGH)
                    .setDefaults(Notification.DEFAULT_ALL)
            }
            val notification = builder
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle("تم تفعيل عمل شبكة الكامل في الخلفية")
                .setContentText("الخدمة تعمل الآن بشكل مستمر في الخلفية مع إعادة تشغيل تلقائية.")
                .setAutoCancel(true)
                .setContentIntent(openApp)
                .build()
            manager.notify(ACTIVATION_NOTIFICATION_ID, notification)
        }.onFailure {
            Log.w("AlkamelNet", "Unable to post background activation notification", it)
        }
    }

    /**
     * Optional helper invoked ONLY if the user explicitly taps the optional battery
     * settings button inside «المشاكل والحلول». Never invoked by «تفعيل الآن».
     */
    @SuppressLint("BatteryLife")
    fun openBatterySettingsScreen(activity: Activity): Boolean {
        val pkgUri = Uri.fromParts("package", activity.packageName, null)
        val candidates = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                add(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:${activity.packageName}")
                })
            }
            add(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                add(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
        for (intent in candidates) {
            if (tryStartActivity(activity, intent)) {
                return true
            }
        }
        return false
    }

    private fun tryStartActivity(activity: Activity, intent: Intent): Boolean {
        return try {
            if (intent.resolveActivity(activity.packageManager) != null) {
                activity.startActivity(intent)
                true
            } else {
                false
            }
        } catch (e: Exception) {
            Log.w("AlkamelNet", "Unable to launch battery settings intent: ${intent.action}", e)
            false
        }
    }
}
