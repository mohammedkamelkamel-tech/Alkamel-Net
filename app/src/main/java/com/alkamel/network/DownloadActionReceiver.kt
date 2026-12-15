package com.alkamel.network

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

class DownloadActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val taskId = intent.getStringExtra(DirectDownloadHelper.EXTRA_DOWNLOAD_TASK_ID) ?: return
        Log.i("AlkamelDownload", "Notification action received: action=$action taskId=$taskId")
        DirectDownloadHelper.dispatchNotificationAction(context.applicationContext, action, taskId)
    }
}
