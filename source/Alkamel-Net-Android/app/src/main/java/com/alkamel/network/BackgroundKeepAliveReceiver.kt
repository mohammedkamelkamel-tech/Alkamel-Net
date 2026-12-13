package com.alkamel.network

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.util.concurrent.Executors

/**
 * Handles:
 * 1. Exact/Doze-tolerant competition question start alarms scheduled from k.net/competition.html
 *    (even when the optional persistent background service is not running).
 * 2. Re-scheduling cached competition start alarms after boot, app update, or clock/timezone changes.
 * 3. Restarting ChatKeepAliveService after boot, app update, or unexpected termination
 *    whenever the user enabled forced background operation.
 */
class BackgroundKeepAliveReceiver : BroadcastReceiver() {
    companion object {
        private val alarmExecutor = Executors.newSingleThreadExecutor()
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val appCtx = context.applicationContext

        if (action == CompetitionNotificationManager.ACTION_COMPETITION_START_ALARM) {
            Log.i("AlkamelNet-Receiver", "Received competition start alarm broadcast")
            val pendingResult = goAsync()
            val copyIntent = Intent(intent)
            alarmExecutor.execute {
                try {
                    CompetitionNotificationManager.handleStartAlarm(appCtx, copyIntent)
                } catch (e: Exception) {
                    Log.w("AlkamelNet-Receiver", "Failed handling competition start alarm", e)
                } finally {
                    runCatching { pendingResult.finish() }
                }
            }
            return
        }

        val isClockChange = action == Intent.ACTION_TIME_CHANGED ||
            action == Intent.ACTION_TIMEZONE_CHANGED
        val isBootOrUpdate = action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == "android.intent.action.QUICKBOOT_POWERON" ||
            action == "com.htc.intent.action.QUICKBOOT_POWERON"

        if (isClockChange || isBootOrUpdate) {
            alarmExecutor.execute {
                runCatching {
                    CompetitionNotificationManager.rescheduleCachedAlarms(appCtx)
                }.onFailure {
                    Log.w("AlkamelNet-Receiver", "Failed rescheduling competition alarms on $action", it)
                }
            }
            if (isClockChange) return
        }

        val allowed = isBootOrUpdate || action == ChatKeepAliveService.ACTION_RESTART
        if (!allowed) return

        if (!BackgroundActivationHelper.isForcedBackgroundEnabled(appCtx)) {
            Log.d("AlkamelNet-Receiver", "Background mode not enabled; skipping restart for $action")
            return
        }
        if (ChatKeepAliveService.isServiceRunning) {
            Log.d("AlkamelNet-Receiver", "ChatKeepAliveService already running for $action")
            return
        }
        Log.i("AlkamelNet-Receiver", "Restarting persistent background service on $action")
        val started = BackgroundActivationHelper.startKeepAliveService(
            context = appCtx,
            showActivationNotification = false
        )
        if (!started) {
            Log.w("AlkamelNet-Receiver", "Direct foreground service start blocked on $action")
        }
    }
}
