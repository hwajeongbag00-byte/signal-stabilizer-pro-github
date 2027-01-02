package com.signalstabilizer.pro

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action
        if (!KeepAliveForegroundService.isDesiredRunning(context)) return
        if (KeepAliveForegroundService.ACTION_REPOST == action) {
            KeepAliveForegroundService.forceRepostNotification(context)
            return
        }
        val restartAction = Intent.ACTION_BOOT_COMPLETED == action ||
            Intent.ACTION_MY_PACKAGE_REPLACED == action ||
            "android.intent.action.QUICKBOOT_POWERON" == action ||
            "com.htc.intent.action.QUICKBOOT_POWERON" == action ||
            KeepAliveForegroundService.ACTION_RESTART == action
        if (!restartAction) return
        KeepAliveForegroundService.loadKeepAliveProfile(context)
        try {
            val start = Intent(context, KeepAliveForegroundService::class.java).apply {
                this.action = KeepAliveForegroundService.ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(start)
            } else {
                context.startService(start)
            }
        } catch (_: Exception) {
            KeepAliveForegroundService.scheduleRestart(context, 30000L)
        }
    }
}
