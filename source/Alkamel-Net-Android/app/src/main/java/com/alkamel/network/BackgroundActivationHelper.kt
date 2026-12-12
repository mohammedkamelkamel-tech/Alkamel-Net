package com.alkamel.network

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log

/**
 * Verifies real background execution readiness (notification permission,
 * Unrestricted battery mode via PowerManager.isIgnoringBatteryOptimizations,
 * and active ChatKeepAliveService) and opens the proper Android battery
 * settings screens so users can enable Unrestricted mode reliably.
 */
object BackgroundActivationHelper {

    const val PREFS_NAME = "alkamel_app_setup"
    const val KEY_FIRST_RUN_ASKED = "first_run_setup_asked"
    const val KEY_BACKGROUND_ENABLED = "background_enabled"
    const val KEY_BACKGROUND_VERIFIED = "background_verified"

    data class ActivationStatus(
        val notificationGranted: Boolean,
        val batteryUnrestricted: Boolean,
        val serviceRunning: Boolean
    ) {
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
        val ready = status.notificationGranted && status.batteryUnrestricted
        prefs.edit()
            .putBoolean(KEY_BACKGROUND_ENABLED, ready && status.serviceRunning)
            .putBoolean(KEY_BACKGROUND_VERIFIED, status.isFullyActivated)
            .apply()
    }

    /**
     * Opens the app's Battery / App Details settings screen directly so the user can
     * switch Battery mode from Optimized to Unrestricted, with fallbacks to the system
     * battery optimization dialog/list.
     */
    @SuppressLint("BatteryLife")
    fun requestUnrestrictedBatteryOrOpenSettings(activity: Activity): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false
        if (isBatteryUnrestricted(activity)) return false
        return openBatterySettingsScreen(activity)
    }

    /**
     * Opens the app's Battery / App Details screen (where Battery -> Unrestricted lives on
     * Samsung One UI and Android 12+), with fallbacks to the direct unrestricted request
     * and the system Battery Optimization list.
     */
    @SuppressLint("BatteryLife")
    fun openBatterySettingsScreen(activity: Activity): Boolean {
        val pkgUri = Uri.fromParts("package", activity.packageName, null)
        val candidates = buildList {
            // 1. App Details screen for Alkamel Net (Battery -> Unrestricted)
            add(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri))
            // 2. Direct system prompt ("Allow app to always run in background?")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                add(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:${activity.packageName}")
                })
                // 3. Standard system Battery Optimization settings list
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
