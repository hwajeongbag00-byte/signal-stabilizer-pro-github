package com.signalstabilizer.pro;

import android.app.Activity;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

@CapacitorPlugin(name = "KeepAliveNative")
public class KeepAlivePlugin extends Plugin {
    @Override
    public void load() {
        super.load();
        MainActivity main = getMain();
        if (main != null) {
            main.attachNativeKeepAliveBridgeFromBridge(getBridge());
        }
    }

    private MainActivity getMain() {
        Activity act = getActivity();
        return (act instanceof MainActivity) ? (MainActivity) act : null;
    }

    @PluginMethod
    public void getStatus(PluginCall call) {
        MainActivity main = getMain();
        JSObject ret = new JSObject();
        ret.put("available", true);
        if (main != null) {
            ret.put("notificationsEnabled", main.isNotifEnabledSafe());
            ret.put("hasManifestNotifPerm", KeepAliveForegroundService.hasPostNotificationsInManifest(main));
            ret.put("channelEnabled", KeepAliveForegroundService.isNotificationChannelEnabled(main));
            ret.put("channelImportance", KeepAliveForegroundService.getNotificationChannelImportance(main));
            ret.put("notificationPosted", KeepAliveForegroundService.isNotificationActuallyPosted(main));
            ret.put("foregroundActive", KeepAliveForegroundService.isServiceForegroundActive());
            ret.put("batteryIgnored", main.isBatteryIgnoredSafe());
            ret.put("lastError", KeepAliveForegroundService.lastFgsError);
            ret.put("diagSummary", KeepAliveForegroundService.getNotificationDiagSummary(main));
            ret.put("desiredRunning", KeepAliveForegroundService.isDesiredRunning(main));
        }
        call.resolve(ret);
    }

    @PluginMethod
    public void setCurrentRouteLabel(PluginCall call) {
        String label = call.getString("label", "");
        KeepAliveForegroundService.setCurrentRouteLabel(label);
        call.resolve();
    }

    @PluginMethod
    public void switchRouteNow(PluginCall call) {
        MainActivity main = getMain();
        if (main != null) {
            KeepAliveForegroundService.switchRouteNow(main.getApplicationContext());
        }
        call.resolve();
    }

    @PluginMethod
    public void requestNotificationPermission(PluginCall call) {
        MainActivity main = getMain();
        if (main != null) main.runOnUiThread(main::triggerRequestNotificationPermission);
        call.resolve();
    }

    @PluginMethod
    public void openNotificationSettings(PluginCall call) {
        MainActivity main = getMain();
        if (main != null) main.runOnUiThread(main::triggerOpenNotificationSettings);
        call.resolve();
    }

    @PluginMethod
    public void openAppDetailsSettings(PluginCall call) {
        MainActivity main = getMain();
        if (main != null) main.runOnUiThread(main::triggerOpenAppDetailsSettings);
        call.resolve();
    }

    @PluginMethod
    public void openChannelSettings(PluginCall call) {
        MainActivity main = getMain();
        if (main != null) main.runOnUiThread(main::triggerOpenChannelSettings);
        call.resolve();
    }

    @PluginMethod
    public void refreshNotification(PluginCall call) {
        MainActivity main = getMain();
        if (main != null) main.runOnUiThread(main::triggerRefreshNotification);
        call.resolve();
    }

    @PluginMethod
    public void startKeepAlive(PluginCall call) {
        MainActivity main = getMain();
        if (main != null) main.runOnUiThread(main::triggerStartKeepAlive);
        call.resolve();
    }

    @PluginMethod
    public void stopKeepAlive(PluginCall call) {
        MainActivity main = getMain();
        if (main != null) main.runOnUiThread(main::triggerStopKeepAlive);
        call.resolve();
    }

    @PluginMethod
    public void requestBatteryOptimizationExemption(PluginCall call) {
        MainActivity main = getMain();
        if (main != null) main.runOnUiThread(main::triggerBatteryOptimizationExemption);
        call.resolve();
    }

    @PluginMethod
    public void setKeepAliveProfile(PluginCall call) {
        MainActivity main = getMain();
        if (main != null) {
            String mode = call.getString("mode", "balanced");
            String boostProfile = call.getString("boostProfile", "maximum");
            boolean boostEnabled = Boolean.TRUE.equals(call.getBoolean("boostEnabled", true));
            KeepAliveForegroundService.setKeepAliveProfile(main.getApplicationContext(), mode, boostProfile, boostEnabled);
        }
        call.resolve();
    }

    @PluginMethod
    public void reportEngineHeartbeat(PluginCall call) {
        boolean running = Boolean.TRUE.equals(call.getBoolean("running", true));
        KeepAliveForegroundService.reportJsHeartbeat(running);
        call.resolve();
    }
}
