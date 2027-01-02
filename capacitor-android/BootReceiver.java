package com.signalstabilizer.pro;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent != null ? intent.getAction() : null;
        if (!KeepAliveForegroundService.isDesiredRunning(context)) return;
        if (KeepAliveForegroundService.ACTION_REPOST.equals(action)) {
            KeepAliveForegroundService.forceRepostNotification(context);
            return;
        }
        boolean restartAction = Intent.ACTION_BOOT_COMPLETED.equals(action)
            || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
            || "android.intent.action.QUICKBOOT_POWERON".equals(action)
            || "com.htc.intent.action.QUICKBOOT_POWERON".equals(action)
            || KeepAliveForegroundService.ACTION_RESTART.equals(action);
        if (!restartAction) return;
        KeepAliveForegroundService.loadKeepAliveProfile(context);
        try {
            Intent start = new Intent(context, KeepAliveForegroundService.class);
            start.setAction(KeepAliveForegroundService.ACTION_START);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(start);
            } else {
                context.startService(start);
            }
        } catch (Exception e) {
            KeepAliveForegroundService.scheduleRestart(context, 30000L);
        }
    }
}
