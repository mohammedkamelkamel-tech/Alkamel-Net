package com.alkamel.network

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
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
import android.provider.Settings
import android.util.Log

/**
 * Manages real background service activation status (POST_NOTIFICATIONS permission,
 * running ChatKeepAliveService foreground service, and optional battery optimization status)
 * and provides an opt-in helper for users who choose to open Battery settings manually.
 */
object BackgroundActivationHelper {

    const val PREFS_NAME = "alkamel_app_setup"
    const val KEY_FIRST_RUN_ASKED = "first_run_setup_asked"
    const val KEY_BACKGROUND_ENABLED = "background_enabled"
    const val KEY_BACKGROUND_VERIFIED = "background_verified"
    const val KEY_BATTERY_UNRESTRICTED = "battery_unrestricted"

    private const val EVENTS_CHANNEL_ID = "alkamel_events"
    private const val ACTIVATION_NOTIFICATION_ID = 39128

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
            .putBoolean(KEY_BATTERY_UNRESTRICTED, status.batteryUnrestricted)
            .apply()
    }

    /**
     * Posts a clear confirmation notification once the background foreground service is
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
            }
            val notification = builder
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle("تم تفعيل عمل شبكة الكامل في الخلفية")
                .setContentText("خدمات الشبكة والدردشة والإشعارات تعمل الآن في الخلفية بنجاح.")
                .setAutoCancel(true)
                .setContentIntent(openApp)
                .build()
            manager.notify(ACTIVATION_NOTIFICATION_ID, notification)
        }.onFailure {
            Log.w("AlkamelNet", "Unable to post background activation notification", it)
        }
    }

    /**
     * Optional helper invoked ONLY when the user explicitly taps the optional battery
     * settings button to adjust Unrestricted mode manually.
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
