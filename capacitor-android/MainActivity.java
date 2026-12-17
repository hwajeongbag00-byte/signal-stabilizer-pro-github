package com.signalstabilizer.pro;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.PowerManager;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    private boolean batteryPromptShown = false;
    private boolean activityResumed = false;
    private boolean bridgeAttached = false;
    private volatile boolean nativeInBackground = false;
    private volatile String nativeNetworkTransport = "unknown";
    private BroadcastReceiver screenStateReceiver = null;
    private ConnectivityManager.NetworkCallback networkCallback = null;
    private boolean serviceBound = false;

    private final ServiceConnection serviceConnection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName n, IBinder s) { serviceBound = true; }
        @Override public void onServiceDisconnected(ComponentName n) { serviceBound = false; }
    };

    public class NativeKeepAliveBridge {
        @JavascriptInterface public boolean isNativeBridgeAvailable() { return true; }
        @JavascriptInterface public boolean isAppInBackground() { return nativeInBackground; }
        @JavascriptInterface public String getNetworkTransport() { return computeNativeNetworkTransport(); }
        @JavascriptInterface public void reportEngineHeartbeat(boolean running) { KeepAliveForegroundService.reportJsHeartbeat(running); }
        @JavascriptInterface public long consumeNativeBackgroundActiveMs() { return KeepAliveForegroundService.consumeNativeTakeoverActiveMs(getApplicationContext()); }
        @JavascriptInterface public boolean isBatteryOptimizationIgnored() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            return pm == null || pm.isIgnoringBatteryOptimizations(getPackageName());
        }
        @JavascriptInterface public void startKeepAlive() { runOnUiThread(() -> startKeepAliveService()); }
        @JavascriptInterface public void stopKeepAlive() { runOnUiThread(() -> stopKeepAliveService()); }
        @JavascriptInterface public void requestBatteryOptimizationExemption() { runOnUiThread(() -> promptIgnoreBatteryOptimizationsIfNeeded(true)); }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        KeepAliveForegroundService.reportJsHeartbeat(KeepAliveForegroundService.isDesiredRunning(this));
        registerScreenStateReceiver();
        registerNetworkTransportCallback();
        attachNativeKeepAliveBridge();
        ensurePermissionsAndKeepAliveChain();
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void attachNativeKeepAliveBridge() {
        if (bridgeAttached || this.bridge == null) return;
        WebView wv = this.bridge.getWebView();
        if (wv == null) return;
        bridgeAttached = true;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, true);
        }
        WebSettings settings = wv.getSettings();
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setDomStorageEnabled(true);
        settings.setGeolocationEnabled(false);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        wv.addJavascriptInterface(new NativeKeepAliveBridge(), "AndroidKeepAliveBridge");
        wv.postDelayed(() -> {
            syncNativeBackgroundState(true);
            syncNativeNetworkTransport(true);
        }, 600L);
    }

    private void ensurePermissionsAndKeepAliveChain() {
        if (KeepAliveForegroundService.isDesiredRunning(this)) {
            startKeepAliveService();
            bindKeepAliveService();
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, new String[]{ Manifest.permission.POST_NOTIFICATIONS }, 1001);
        } else {
            WebView wv = this.bridge != null ? this.bridge.getWebView() : null;
            if (wv != null) wv.postDelayed(() -> promptIgnoreBatteryOptimizationsIfNeeded(false), 600L);
            else promptIgnoreBatteryOptimizationsIfNeeded(false);
        }
    }

    @Override
    public void onStart() {
        super.onStart();
        attachNativeKeepAliveBridge();
        if (KeepAliveForegroundService.isDesiredRunning(this)) {
            startKeepAliveService();
            bindKeepAliveService();
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        activityResumed = true;
        attachNativeKeepAliveBridge();
        if (KeepAliveForegroundService.isDesiredRunning(this)) {
            startKeepAliveService();
            bindKeepAliveService();
        }
        if (this.bridge != null && this.bridge.getWebView() != null) {
            this.bridge.getWebView().onResume();
            this.bridge.getWebView().resumeTimers();
        }
        syncNativeBackgroundState(false);
        syncNativeNetworkTransport(false);
    }

    @Override
    public void onPause() {
        activityResumed = false;
        syncNativeBackgroundState(false);
        super.onPause();
        if (this.bridge != null && this.bridge.getWebView() != null) {
            this.bridge.getWebView().resumeTimers();
        }
    }

    @Override
    public void onStop() {
        activityResumed = false;
        syncNativeBackgroundState(false);
        super.onStop();
        if (this.bridge != null && this.bridge.getWebView() != null) {
            this.bridge.getWebView().resumeTimers();
        }
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        boolean isRealPressure = (level >= TRIM_MEMORY_RUNNING_LOW && level < TRIM_MEMORY_UI_HIDDEN) ||
            level >= TRIM_MEMORY_BACKGROUND;
        if (!isRealPressure || this.bridge == null || this.bridge.getWebView() == null) return;
        WebView wv = this.bridge.getWebView();
        wv.post(() -> {
            if (level >= TRIM_MEMORY_MODERATE || level == TRIM_MEMORY_RUNNING_CRITICAL) {
                try { wv.clearCache(false); } catch (Exception ignored) {}
            }
            wv.evaluateJavascript("window.dispatchEvent(new CustomEvent('androidmemorytrim'))", null);
        });
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 1001) {
            if (KeepAliveForegroundService.isDesiredRunning(this)) {
                startKeepAliveService();
                bindKeepAliveService();
            }
            WebView wv = this.bridge != null ? this.bridge.getWebView() : null;
            if (wv != null) wv.postDelayed(() -> promptIgnoreBatteryOptimizationsIfNeeded(false), 350L);
            else promptIgnoreBatteryOptimizationsIfNeeded(false);
        }
    }

    @Override
    public void onDestroy() {
        try {
            if (networkCallback != null) {
                ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) cm.unregisterNetworkCallback(networkCallback);
            }
        } catch (Exception ignored) {}
        networkCallback = null;
        try { if (screenStateReceiver != null) unregisterReceiver(screenStateReceiver); } catch (Exception ignored) {}
        screenStateReceiver = null;
        if (serviceBound) {
            try { unbindService(serviceConnection); } catch (Exception ignored) {}
            serviceBound = false;
        }
        super.onDestroy();
    }

    private String computeNativeNetworkTransport() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return "unknown";
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Network active = cm.getActiveNetwork();
                if (active == null) return "none";
                NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                if (caps == null) return "unknown";
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return "wifi";
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return "cellular";
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return "ethernet";
                return "unknown";
            } else {
                @SuppressWarnings("deprecation") NetworkInfo info = cm.getActiveNetworkInfo();
                if (info == null || !info.isConnected()) return "none";
                if (info.getType() == ConnectivityManager.TYPE_WIFI) return "wifi";
                if (info.getType() == ConnectivityManager.TYPE_MOBILE) return "cellular";
                if (info.getType() == ConnectivityManager.TYPE_ETHERNET) return "ethernet";
                return "unknown";
            }
        } catch (Exception e) { return "unknown"; }
    }

    private void syncNativeNetworkTransport(boolean forceDispatch) {
        String next = computeNativeNetworkTransport();
        boolean changed = !next.equals(nativeNetworkTransport);
        nativeNetworkTransport = next;
        WebView wv = this.bridge != null ? this.bridge.getWebView() : null;
        if (wv != null && (changed || forceDispatch)) {
            String js = "window.dispatchEvent(new CustomEvent('androidnetworktransport',{detail:{transport:'" + next + "'}}))";
            wv.post(() -> wv.evaluateJavascript(js, null));
        }
    }

    private void registerNetworkTransportCallback() {
        if (networkCallback != null) return;
        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return;
        nativeNetworkTransport = computeNativeNetworkTransport();
        ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network n) { syncNativeNetworkTransport(false); }
            @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities c) { syncNativeNetworkTransport(false); }
            @Override public void onLost(Network n) { syncNativeNetworkTransport(false); }
        };
        networkCallback = cb;
        try { cm.registerDefaultNetworkCallback(cb); } catch (Exception e) { networkCallback = null; }
    }

    private boolean computeNativeInBackground() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        boolean interactive = pm == null || pm.isInteractive();
        boolean locked = km != null && km.isKeyguardLocked();
        return !activityResumed || !interactive || locked;
    }

    private void syncNativeBackgroundState(boolean forceDispatch) {
        boolean next = computeNativeInBackground();
        boolean changed = next != nativeInBackground;
        nativeInBackground = next;
        WebView wv = this.bridge != null ? this.bridge.getWebView() : null;
        if (wv != null && (changed || forceDispatch)) {
            String js = "window.dispatchEvent(new CustomEvent('androidnativebackground',{detail:{hidden:" + next + "}}))";
            wv.post(() -> wv.evaluateJavascript(js, null));
        }
    }

    private void registerScreenStateReceiver() {
        if (screenStateReceiver != null) return;
        BroadcastReceiver r = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) { syncNativeBackgroundState(false); }
        };
        screenStateReceiver = r;
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_USER_PRESENT);
        try { ContextCompat.registerReceiver(this, r, f, ContextCompat.RECEIVER_NOT_EXPORTED); } catch (Exception ignored) {}
    }

    private void startKeepAliveService() {
        KeepAliveForegroundService.setDesiredRunning(this, true);
        Intent i = new Intent(this, KeepAliveForegroundService.class);
        i.setAction(KeepAliveForegroundService.ACTION_START);
        try { ContextCompat.startForegroundService(this, i); } catch (Exception ignored) {}
    }

    private void bindKeepAliveService() {
        if (serviceBound) return;
        try {
            bindService(new Intent(this, KeepAliveForegroundService.class), serviceConnection, Context.BIND_AUTO_CREATE | Context.BIND_IMPORTANT);
        } catch (Exception ignored) {}
    }

    private void stopKeepAliveService() {
        KeepAliveForegroundService.setDesiredRunning(this, false);
        Intent i = new Intent(this, KeepAliveForegroundService.class);
        i.setAction(KeepAliveForegroundService.ACTION_STOP);
        try { startService(i); } catch (Exception ignored) {}
    }

    @SuppressLint("BatteryLife")
    private void promptIgnoreBatteryOptimizationsIfNeeded(boolean force) {
        if ((!force && batteryPromptShown) || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null && !pm.isIgnoringBatteryOptimizations(getPackageName())) {
            try {
                Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                i.setData(Uri.parse("package:" + getPackageName()));
                startActivity(i);
                batteryPromptShown = true;
            } catch (Exception ignored) {}
        }
    }
}
