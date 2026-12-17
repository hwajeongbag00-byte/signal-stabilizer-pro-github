package com.signalstabilizer.pro;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.NetworkRequest;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.atomic.AtomicBoolean;

public class KeepAliveForegroundService extends Service {
    public static final String ACTION_START = "com.signalstabilizer.pro.action.START_KEEP_ALIVE";
    public static final String ACTION_STOP = "com.signalstabilizer.pro.action.STOP_KEEP_ALIVE";
    private static final String CHANNEL_ID = "signal_stabilizer_keepalive";
    private static final int SERVICE_ID = 7001;
    private static final String PREFS_NAME = "signal_stabilizer_native_prefs";
    private static final String KEY_SHOULD_RUN = "should_run";
    private static final String KEY_NATIVE_BG_MS = "native_bg_ms";
    private static final long MAX_NATIVE_BG_MS = 6L * 60L * 60L * 1000L;

    public static volatile boolean shouldRun = true;
    public static volatile long lastJsHeartbeatElapsedMs = 0L;
    public static volatile boolean nativeTakeoverActive = false;
    private static volatile KeepAliveForegroundService activeInstance = null;

    public static boolean isDesiredRunning(Context ctx) {
        try {
            SharedPreferences p = ctx.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            return p.getBoolean(KEY_SHOULD_RUN, true);
        } catch (Exception e) {
            return shouldRun;
        }
    }

    public static void setDesiredRunning(Context ctx, boolean running) {
        shouldRun = running;
        try {
            ctx.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_SHOULD_RUN, running).apply();
        } catch (Exception ignored) {}
    }

    public static void reportJsHeartbeat(boolean running) {
        if (running) {
            lastJsHeartbeatElapsedMs = SystemClock.elapsedRealtime();
            boolean wasTakeover = nativeTakeoverActive;
            nativeTakeoverActive = false;
            if (wasTakeover) {
                KeepAliveForegroundService inst = activeInstance;
                if (inst != null) inst.refreshNotificationTakeoverState(false);
            }
        }
    }

    public static long consumeNativeTakeoverActiveMs(Context ctx) {
        try {
            SharedPreferences p = ctx.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            long accrued = Math.max(0L, Math.min(MAX_NATIVE_BG_MS, p.getLong(KEY_NATIVE_BG_MS, 0L)));
            if (accrued > 0L) p.edit().putLong(KEY_NATIVE_BG_MS, 0L).apply();
            return accrued;
        } catch (Exception e) {
            return 0L;
        }
    }

    private static void addNativeTakeoverActiveMs(Context ctx, long deltaMs) {
        if (deltaMs <= 0L) return;
        try {
            SharedPreferences p = ctx.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            long next = Math.min(MAX_NATIVE_BG_MS, p.getLong(KEY_NATIVE_BG_MS, 0L) + deltaMs);
            p.edit().putLong(KEY_NATIVE_BG_MS, next).apply();
        } catch (Exception ignored) {}
    }

    public class LocalBinder extends Binder {
        public KeepAliveForegroundService getService() { return KeepAliveForegroundService.this; }
    }

    private final IBinder binder = new LocalBinder();
    private PowerManager.WakeLock cpuWakeLock = null;
    private WifiManager.WifiLock wifiLock = null;
    private AudioTrack silentAudioTrack = null;
    private ConnectivityManager.NetworkCallback wifiNetworkCallback = null;
    private final Object wifiLockGuard = new Object();
    private final AtomicBoolean nativeLoopRunning = new AtomicBoolean(false);
    private Thread nativeLoopThread = null;
    private static final String[] NATIVE_EDGE_URLS = new String[] {
        "https://www.gstatic.com/generate_204",
        "https://cp.cloudflare.com/generate_204",
        "https://connectivitycheck.gstatic.com/generate_204"
    };
    private final long[] nativeEdgeEwmaMs = new long[] { 0L, 0L, 0L };
    private volatile int activeNativeEdgeIdx = 0;
    private volatile boolean isForegroundPromoted = false;
    private volatile boolean lastPromotedTakeoverMode = false;
    private Bitmap cachedLargeIcon = null;

    @Override public IBinder onBind(Intent intent) { return binder; }

    @Override
    public void onCreate() {
        super.onCreate();
        activeInstance = this;
        shouldRun = isDesiredRunning(this);
        ensureChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP.equals(action)) {
            setDesiredRunning(this, false);
            isForegroundPromoted = false;
            releaseLocks();
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(action)) {
            setDesiredRunning(this, true);
        } else {
            shouldRun = isDesiredRunning(this);
            if (!shouldRun) {
                isForegroundPromoted = false;
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
                stopSelf();
                return START_NOT_STICKY;
            }
        }
        if (!isForegroundPromoted || lastPromotedTakeoverMode != nativeTakeoverActive) {
            promoteToForeground(nativeTakeoverActive);
        }
        acquireLocks();
        startNativeKeepAliveLoop();
        return START_STICKY;
    }

    @Override
    public void onTimeout(int startId) {
        if (isDesiredRunning(this)) {
            try {
                promoteToForeground(nativeTakeoverActive);
                acquireLocks();
                startNativeKeepAliveLoop();
            } catch (Exception e) { stopSelf(startId); }
        } else {
            stopSelf(startId);
        }
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        if (isDesiredRunning(this)) {
            Intent restart = new Intent(getApplicationContext(), KeepAliveForegroundService.class);
            restart.setAction(ACTION_START);
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) getApplicationContext().startForegroundService(restart);
                else getApplicationContext().startService(restart);
            } catch (Exception ignored) {}
        }
    }

    @Override
    public void onDestroy() {
        if (activeInstance == this) activeInstance = null;
        releaseLocks();
        cachedLargeIcon = null;
        super.onDestroy();
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager mgr = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (mgr != null && mgr.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "신호 안정화 백그라운드 엔진", NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("화면이 꺼지거나 다른 앱을 사용 중일 때도 네트워크 유지 엔진이 중단되지 않도록 보호합니다.");
                ch.setSound(null, null);
                ch.enableVibration(false);
                ch.setShowBadge(false);
                mgr.createNotificationChannel(ch);
            }
        }
    }

    private int resolveSmallIconResId() {
        int statIconId = getResources().getIdentifier("ic_stat_signal_stabilizer", "drawable", getPackageName());
        if (statIconId != 0) return statIconId;
        int appIconId = getApplicationInfo() != null ? getApplicationInfo().icon : 0;
        if (appIconId != 0) return appIconId;
        return android.R.drawable.stat_notify_sync;
    }

    private Bitmap resolveLargeIconBitmap() {
        if (cachedLargeIcon != null && !cachedLargeIcon.isRecycled()) return cachedLargeIcon;
        int[] candidates = new int[] {
            getResources().getIdentifier("ic_signal_stabilizer_large", "drawable", getPackageName()),
            getApplicationInfo() != null ? getApplicationInfo().icon : 0
        };
        for (int resId : candidates) {
            if (resId == 0) continue;
            try {
                Bitmap raw = BitmapFactory.decodeResource(getResources(), resId);
                if (raw != null) {
                    Bitmap scaled = (raw.getWidth() > 192 || raw.getHeight() > 192)
                        ? Bitmap.createScaledBitmap(raw, 192, 192, true)
                        : raw;
                    if (scaled != raw) raw.recycle();
                    cachedLargeIcon = scaled;
                    return scaled;
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    public void refreshNotificationTakeoverState(boolean takeoverMode) {
        if (!isForegroundPromoted) return;
        lastPromotedTakeoverMode = takeoverMode;
        try {
            NotificationManager mgr = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (mgr != null) mgr.notify(SERVICE_ID, buildServiceNotification(takeoverMode));
        } catch (Exception ignored) {}
    }

    private Notification buildServiceNotification(boolean takeoverMode) {
        Intent launchIntent = new Intent(this, MainActivity.class);
        launchIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent pi = PendingIntent.getActivity(this, 0, launchIntent, piFlags);
        String msg = takeoverMode ? "타 앱 사용 중 네이티브 백그라운드 유지 가동됨" : "화면 꺼짐·타 앱 전환 무중단 유지 활성화됨";
        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(resolveSmallIconResId())
            .setColor(0xFF2563EB)
            .setContentTitle("신호 안정화기 Pro")
            .setContentText(msg)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(pi);
        Bitmap largeIcon = resolveLargeIconBitmap();
        if (largeIcon != null) builder.setLargeIcon(largeIcon);
        return builder.build();
    }

    private void promoteToForeground(boolean takeoverMode) {
        Notification n = buildServiceNotification(takeoverMode);
        int fgsType = 0;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE | ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK;
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC | ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK;
        }
        try {
            ServiceCompat.startForeground(this, SERVICE_ID, n, fgsType);
            isForegroundPromoted = true;
            lastPromotedTakeoverMode = takeoverMode;
        } catch (Exception e) {
            int fb = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ? ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE : (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ? ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC : 0);
            try {
                ServiceCompat.startForeground(this, SERVICE_ID, n, fb);
                isForegroundPromoted = true;
                lastPromotedTakeoverMode = takeoverMode;
            } catch (Exception e2) {
                try {
                    startForeground(SERVICE_ID, n);
                    isForegroundPromoted = true;
                    lastPromotedTakeoverMode = takeoverMode;
                } catch (Exception ignored) {}
            }
        }
    }

    private long probeEndpointMeasuredMs(String urlStr) {
        HttpURLConnection conn = null;
        try {
            long startNs = SystemClock.elapsedRealtimeNanos();
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(1800);
            conn.setReadTimeout(1800);
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setRequestProperty("Connection", "keep-alive");
            conn.setRequestProperty("Accept-Encoding", "identity");
            conn.setRequestMethod("GET");
            int code = conn.getResponseCode();
            try {
                java.io.InputStream s = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
                if (s != null) {
                    byte[] buf = new byte[256];
                    while (s.read(buf) != -1) {
                        // Drain small response so persistent keep-alive socket pools cleanly
                    }
                    s.close();
                }
            } catch (Exception ignored) {}
            if (code >= 200 && code < 300) {
                return Math.max(1L, (SystemClock.elapsedRealtimeNanos() - startNs) / 1000000L);
            }
            conn.disconnect();
            return -1L;
        } catch (Exception e) {
            if (conn != null) { try { conn.disconnect(); } catch (Exception ignored) {} }
            return -1L;
        }
    }

    private void updateNativeEdgeEwma(int idx, long measuredMs) {
        if (idx < 0 || idx >= nativeEdgeEwmaMs.length || measuredMs <= 0L) return;
        long prev = nativeEdgeEwmaMs[idx];
        nativeEdgeEwmaMs[idx] = prev <= 0L ? measuredMs : ((prev * 65L + measuredMs * 35L) / 100L);
    }

    private int selectFastestBackupEdgeIdx(int excludeIdx) {
        int bestIdx = (excludeIdx + 1) % NATIVE_EDGE_URLS.length;
        long bestScore = Long.MAX_VALUE;
        for (int i = 0; i < NATIVE_EDGE_URLS.length; i++) {
            if (i == excludeIdx) continue;
            long ewma = nativeEdgeEwmaMs[i];
            long score = ewma > 0L ? ewma : 180L;
            if (score < bestScore) {
                bestScore = score;
                bestIdx = i;
            }
        }
        return bestIdx;
    }

    private void startNativeKeepAliveLoop() {
        if (nativeLoopRunning.getAndSet(true)) return;
        Thread t = new Thread(() -> {
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); } catch (Exception ignored) {}
            while (nativeLoopRunning.get() && shouldRun) {
                boolean wifiActive = isWifiActiveTransport();
                long sleepMs = wifiActive ? 3500L : 7500L;
                long tickStart = SystemClock.elapsedRealtime();
                try { Thread.sleep(sleepMs); } catch (InterruptedException ie) { break; }
                if (!nativeLoopRunning.get() || !shouldRun) break;
                long nowElapsed = SystemClock.elapsedRealtime();
                long jsHb = lastJsHeartbeatElapsedMs;
                if (jsHb == 0L || (nowElapsed - jsHb >= 20000L)) {
                    boolean was = nativeTakeoverActive;
                    nativeTakeoverActive = true;
                    if (!was) {
                        lastPromotedTakeoverMode = true;
                        try {
                            NotificationManager mgr = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                            if (mgr != null) mgr.notify(SERVICE_ID, buildServiceNotification(true));
                        } catch (Exception ignored) {}
                    }
                    int primaryIdx = Math.max(0, Math.min(NATIVE_EDGE_URLS.length - 1, activeNativeEdgeIdx));
                    long primaryMs = probeEndpointMeasuredMs(NATIVE_EDGE_URLS[primaryIdx]);
                    if (primaryMs > 0L) {
                        updateNativeEdgeEwma(primaryIdx, primaryMs);
                    }
                    if (primaryMs <= 0L || primaryMs > 450L) {
                        int backupIdx = selectFastestBackupEdgeIdx(primaryIdx);
                        long backupMs = probeEndpointMeasuredMs(NATIVE_EDGE_URLS[backupIdx]);
                        if (backupMs > 0L) {
                            updateNativeEdgeEwma(backupIdx, backupMs);
                            if (primaryMs <= 0L || backupMs + 15L < primaryMs) {
                                activeNativeEdgeIdx = backupIdx;
                            }
                        } else if (primaryMs <= 0L && wifiActive) {
                            int thirdIdx = backupIdx;
                            for (int i = 0; i < NATIVE_EDGE_URLS.length; i++) {
                                if (i != primaryIdx && i != backupIdx) { thirdIdx = i; break; }
                            }
                            long thirdMs = probeEndpointMeasuredMs(NATIVE_EDGE_URLS[thirdIdx]);
                            if (thirdMs > 0L) {
                                updateNativeEdgeEwma(thirdIdx, thirdMs);
                                activeNativeEdgeIdx = thirdIdx;
                            }
                        }
                    }
                    long actualDelta = Math.max(1000L, Math.min(20000L, SystemClock.elapsedRealtime() - tickStart));
                    addNativeTakeoverActiveMs(getApplicationContext(), actualDelta);
                }
            }
            nativeLoopRunning.set(false);
        }, "SignalKeepAliveNativeLoop");
        t.setDaemon(true);
        nativeLoopThread = t;
        t.start();
    }

    private void stopNativeKeepAliveLoop() {
        nativeLoopRunning.set(false);
        if (nativeLoopThread != null) {
            try { nativeLoopThread.interrupt(); } catch (Exception ignored) {}
            nativeLoopThread = null;
        }
    }

    private void startSilentAudioCarrier() {
        try {
            if (silentAudioTrack != null && silentAudioTrack.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) return;
            stopSilentAudioCarrier();
            int sampleCount = 4000;
            short[] zeros = new short[sampleCount];
            int bufBytes = sampleCount * 2;
            AudioTrack track;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                    .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(8000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setBufferSizeInBytes(bufBytes)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build();
            } else {
                track = new AudioTrack(AudioManager.STREAM_MUSIC, 8000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes, AudioTrack.MODE_STATIC);
            }
            if (track.getState() == AudioTrack.STATE_INITIALIZED) {
                track.write(zeros, 0, zeros.length);
                track.setLoopPoints(0, sampleCount, -1);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) track.setVolume(0f);
                track.play();
                silentAudioTrack = track;
            } else {
                track.release();
            }
        } catch (Exception ignored) {}
    }

    private void stopSilentAudioCarrier() {
        try {
            if (silentAudioTrack != null) {
                try { silentAudioTrack.pause(); } catch (Exception ignored) {}
                try { silentAudioTrack.flush(); } catch (Exception ignored) {}
                try { silentAudioTrack.release(); } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
        silentAudioTrack = null;
    }

    private boolean isWifiActiveTransport() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Network active = cm.getActiveNetwork();
                if (active == null) return false;
                NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                return caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
            } else {
                @SuppressWarnings("deprecation") NetworkInfo info = cm.getActiveNetworkInfo();
                return info != null && info.isConnected() && info.getType() == ConnectivityManager.TYPE_WIFI;
            }
        } catch (Exception e) { return false; }
    }

    private void acquireWifiLockIfNeeded() {
        synchronized (wifiLockGuard) {
            if (!shouldRun || !isWifiActiveTransport()) { releaseWifiLockOnly(); return; }
            try {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null && wifiLock == null) {
                    @SuppressWarnings("deprecation") int mode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                    wifiLock = wm.createWifiLock(mode, "SignalStabilizerPro::WifiKeepAliveLock");
                    wifiLock.setReferenceCounted(false);
                    wifiLock.acquire();
                } else if (wifiLock != null && !wifiLock.isHeld()) {
                    wifiLock.acquire();
                }
            } catch (Exception ignored) {}
        }
    }

    private void releaseWifiLockOnly() {
        synchronized (wifiLockGuard) {
            try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Exception ignored) {}
            wifiLock = null;
        }
    }

    private void registerWifiStateCallback() {
        if (wifiNetworkCallback != null) return;
        ConnectivityManager cm = (ConnectivityManager) getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return;
        ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network n) { acquireWifiLockIfNeeded(); }
            @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities c) { acquireWifiLockIfNeeded(); }
            @Override public void onLost(Network n) { acquireWifiLockIfNeeded(); }
        };
        wifiNetworkCallback = cb;
        try {
            cm.registerNetworkCallback(new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), cb);
        } catch (Exception e) { wifiNetworkCallback = null; }
    }

    private void unregisterWifiStateCallback() {
        ConnectivityManager.NetworkCallback cb = wifiNetworkCallback;
        if (cb == null) return;
        wifiNetworkCallback = null;
        try {
            ConnectivityManager cm = (ConnectivityManager) getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) cm.unregisterNetworkCallback(cb);
        } catch (Exception ignored) {}
    }

    private void acquireLocks() {
        try {
            PowerManager pm = (PowerManager) getApplicationContext().getSystemService(Context.POWER_SERVICE);
            if (pm != null && cpuWakeLock == null) {
                cpuWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SignalStabilizerPro::CpuKeepAliveLock");
                cpuWakeLock.setReferenceCounted(false);
                cpuWakeLock.acquire();
            } else if (cpuWakeLock != null && !cpuWakeLock.isHeld()) {
                cpuWakeLock.acquire();
            }
        } catch (Exception ignored) {}
        registerWifiStateCallback();
        acquireWifiLockIfNeeded();
        startSilentAudioCarrier();
    }

    private void releaseLocks() {
        stopNativeKeepAliveLoop();
        stopSilentAudioCarrier();
        unregisterWifiStateCallback();
        try { if (cpuWakeLock != null && cpuWakeLock.isHeld()) cpuWakeLock.release(); } catch (Exception ignored) {}
        cpuWakeLock = null;
        releaseWifiLockOnly();
    }
}
