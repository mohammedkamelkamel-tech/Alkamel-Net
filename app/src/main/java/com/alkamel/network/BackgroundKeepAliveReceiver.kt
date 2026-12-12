package com.alkamel.network

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Automatically restarts ChatKeepAliveService after device boot, app update,
 * or unexpected service termination whenever the user enabled forced background operation.
 */
class BackgroundKeepAliveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val allowed = action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == "android.intent.action.QUICKBOOT_POWERON" ||
            action == "com.htc.intent.action.QUICKBOOT_POWERON" ||
            action == ChatKeepAliveService.ACTION_RESTART
        if (!allowed) return

        val appCtx = context.applicationContext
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
