package com.signalstabilizer.pro;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.Manifest;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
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
import androidx.core.app.NotificationManagerCompat;
import androidx.core.app.ServiceCompat;
import androidx.core.content.ContextCompat;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

public class KeepAliveForegroundService extends Service {
    public static final String ACTION_START = "com.signalstabilizer.pro.action.START_KEEP_ALIVE";
    public static final String ACTION_STOP = "com.signalstabilizer.pro.action.STOP_KEEP_ALIVE";
    public static final String ACTION_REPOST = "com.signalstabilizer.pro.ACTION_REPOST_NOTIFICATION";
    public static final String ACTION_REFRESH_NOTIFICATION = "com.signalstabilizer.pro.action.REFRESH_NOTIFICATION";
    public static final String ACTION_SWITCH_ROUTE = "com.signalstabilizer.pro.action.SWITCH_ROUTE";
    public static final String EXTRA_EXPLICIT_DETACH = "explicit_detach";
    public static final String ACTION_RESTART = "com.signalstabilizer.pro.ACTION_RESTART_KEEPALIVE";
    public static final String CHANNEL_ID = "signal_stabilizer_keepalive_v7";
    private static final String OLD_CHANNEL_ID_V4 = "signal_stabilizer_keepalive_v4";
    private static final String OLD_CHANNEL_ID_V5 = "signal_stabilizer_keepalive_v5";
    private static final String OLD_CHANNEL_ID_V6 = "signal_stabilizer_keepalive_v6";
    private static final int SERVICE_ID = 7001;
    private static final String PREFS_NAME = "signal_stabilizer_native_prefs";
    private static final String KEY_SHOULD_RUN = "should_run";
    private static final String KEY_NOTIF_PERM_REQUESTED = "notif_perm_requested";
    private static final String KEY_NATIVE_BG_MS = "native_bg_ms";
    private static final String KEY_MODE = "keepalive_mode";
    private static final String KEY_BOOST_PROFILE = "boost_profile";
    private static final String KEY_BOOST_ENABLED = "boost_enabled";
    private static final long MAX_NATIVE_BG_MS = 6L * 60L * 60L * 1000L;

    private static final String[] NATIVE_EDGE_NAMES = new String[] {
        "Google Edge",
        "Cloudflare",
        "Google Check",
        "Microsoft 204",
        "Android Check",
        "Apple Captive",
        "Mozilla Fastly"
    };

    public static volatile boolean shouldRun = true;
    public static volatile long lastJsHeartbeatElapsedMs = 0L;
    public static volatile boolean nativeTakeoverActive = false;
    public static volatile boolean appInBackground = false;
    public static volatile boolean ownSilentTrackPlaying = false;
    public static volatile String lastFgsError = "";
    public static volatile String currentRouteLabel = "";
    private static volatile Boolean cachedHasManifestNotifPerm = null;
    private static volatile long lastNotifPostedCheckMs = -10000L;
    private static volatile boolean cachedNotifPosted = false;
    private static volatile int cachedActiveNotifCount = -1;
    private static volatile boolean lastIconFallbackUsed = false;

    public static void invalidateNotifPostedCache() {
        lastNotifPostedCheckMs = -10000L;
    }

    public static boolean hasRequestedNotifPermission(Context ctx) {
        return ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_NOTIF_PERM_REQUESTED, false);
    }

    public static void markNotifPermissionRequested(Context ctx) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_NOTIF_PERM_REQUESTED, true).apply();
    }

    public static boolean isNotifPermissionGranted(Context ctx) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                return NotificationManagerCompat.from(ctx).areNotificationsEnabled();
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean hasPostNotificationsInManifest(Context ctx) {
        Boolean cached = cachedHasManifestNotifPerm;
        if (cached != null) return cached;
        boolean result = true;
        try {
            PackageManager pm = ctx.getPackageManager();
            android.content.pm.PackageInfo pkgInfo;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pkgInfo = pm.getPackageInfo(
                    ctx.getPackageName(),
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS)
                );
            } else {
                pkgInfo = pm.getPackageInfo(ctx.getPackageName(), PackageManager.GET_PERMISSIONS);
            }
            boolean found = false;
            if (pkgInfo != null && pkgInfo.requestedPermissions != null) {
                for (String p : pkgInfo.requestedPermissions) {
                    if (Manifest.permission.POST_NOTIFICATIONS.equals(p)) {
                        found = true;
                        break;
                    }
                }
            }
            result = found;
        } catch (Exception e) {
            result = true;
        }
        cachedHasManifestNotifPerm = result;
        return result;
    }

    public static int getNotificationChannelImportance(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return -1;
        try {
            NotificationManager mgr = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (mgr == null) return -1;
            NotificationChannel ch = mgr.getNotificationChannel(CHANNEL_ID);
            if (ch == null) return NotificationManager.IMPORTANCE_HIGH;
            return ch.getImportance();
        } catch (Exception e) {
            return -1;
        }
    }

    public static boolean isNotificationChannelEnabled(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true;
        try {
            NotificationManager mgr = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (mgr == null) return true;
            NotificationChannel ch = mgr.getNotificationChannel(CHANNEL_ID);
            return ch == null || ch.getImportance() != NotificationManager.IMPORTANCE_NONE;
        } catch (Exception e) {
            return true;
        }
    }

    public static boolean isNotificationActuallyPosted(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return isServiceForegroundActive();
        long now = SystemClock.elapsedRealtime();
        if (now - lastNotifPostedCheckMs >= 0L && now - lastNotifPostedCheckMs <= 1500L) {
            return cachedNotifPosted;
        }
        boolean posted = false;
        try {
            NotificationManager mgr = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (mgr == null) {
                cachedActiveNotifCount = -1;
            } else {
                android.service.notification.StatusBarNotification[] list = mgr.getActiveNotifications();
                if (list == null) {
                    cachedActiveNotifCount = -1;
                } else {
                    cachedActiveNotifCount = list.length;
                    for (android.service.notification.StatusBarNotification sbn : list) {
                        if (sbn != null && sbn.getId() == SERVICE_ID) {
                            posted = true;
                            break;
                        }
                    }
                }
            }
        } catch (Exception e) {
            cachedActiveNotifCount = -1;
            posted = false;
        }
        cachedNotifPosted = posted;
        lastNotifPostedCheckMs = now;
        return posted;
    }

    public static String getNotificationDiagSummary(Context ctx) {
        boolean fg = isServiceForegroundActive();
        boolean perm = isNotifPermissionGranted(ctx);
        int chImp = getNotificationChannelImportance(ctx);
        boolean posted = isNotificationActuallyPosted(ctx);
        StringBuilder sb = new StringBuilder();
        sb.append("fg=").append(fg ? "1" : "0");
        sb.append(",perm=").append(perm ? "1" : "0");
        sb.append(",chImp=").append(chImp);
        sb.append(",post=").append(posted ? "1" : "0");
        sb.append(",act=").append(cachedActiveNotifCount);
        if (lastIconFallbackUsed) sb.append(",fb=1");
        if (lastFgsError != null && !lastFgsError.isEmpty()) {
            sb.append(",err=").append(lastFgsError.length() > 36 ? lastFgsError.substring(0, 36) : lastFgsError);
        }
        return sb.toString();
    }

    public static void setCurrentRouteLabel(String label) {
        String clean = label != null ? label.trim() : "";
        if (clean.length() > 48) clean = clean.substring(0, 48);
        if (clean.isEmpty() || clean.equals(currentRouteLabel)) return;
        currentRouteLabel = clean;
        KeepAliveForegroundService inst = activeInstance;
        if (inst != null && inst.isForegroundPromoted) {
            inst.refreshNotificationTakeoverState(nativeTakeoverActive);
        }
    }

    public static void switchRouteNow(Context ctx) {
        KeepAliveForegroundService inst = activeInstance;
        if (inst == null) {
            try {
                Intent i = new Intent(ctx, KeepAliveForegroundService.class);
                i.setAction(ACTION_SWITCH_ROUTE);
                ContextCompat.startForegroundService(ctx, i);
            } catch (Exception ignored) {}
            return;
        }
        inst.performInstantRouteSwitch();
    }

    public static boolean isServiceForegroundActive() {
        KeepAliveForegroundService inst = activeInstance;
        return inst != null && inst.isForegroundPromoted;
    }

    public static boolean wasStartedWithoutNotifPerm() {
        KeepAliveForegroundService inst = activeInstance;
        return inst != null && inst.startedWithoutNotifPerm;
    }

    public static void forceRepostNotification(Context ctx) {
        forceRepostNotification(ctx, false);
    }

    public static void forceRepostNotification(Context ctx, boolean explicitDetach) {
        if (!isDesiredRunning(ctx)) return;
        KeepAliveForegroundService inst = activeInstance;
        if (inst == null) {
            try {
                Intent start = new Intent(ctx, KeepAliveForegroundService.class);
                start.setAction(ACTION_START);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(start);
                else ctx.startService(start);
            } catch (Exception e) {
                lastFgsError = (e.getClass().getSimpleName() + ": " + (e.getMessage() != null ? e.getMessage() : "")).trim();
                scheduleRestart(ctx, 1500L);
            }
            return;
        }
        try {
            inst.ensureChannel();
            boolean permGranted = isNotifPermissionGranted(ctx);
            boolean permJustGranted = permGranted && inst.startedWithoutNotifPerm;
            if (!inst.isForegroundPromoted) {
                inst.promoteToForeground(nativeTakeoverActive);
                return;
            }
            if ((explicitDetach || permJustGranted) && permGranted) {
                inst.repromoteFreshNotification(!appInBackground);
                return;
            }
            NotificationManager mgr = (NotificationManager) inst.getSystemService(Context.NOTIFICATION_SERVICE);
            if (mgr == null) return;
            try {
                mgr.notify(SERVICE_ID, inst.buildServiceNotification(nativeTakeoverActive, false));
                lastIconFallbackUsed = false;
            } catch (Exception inner) {
                mgr.notify(SERVICE_ID, inst.buildServiceNotification(nativeTakeoverActive, true));
                lastIconFallbackUsed = true;
            }
            invalidateNotifPostedCache();
        } catch (Exception e) {
            lastFgsError = (e.getClass().getSimpleName() + ": " + (e.getMessage() != null ? e.getMessage() : "")).trim();
        }
    }

    public static void scheduleRestart(Context ctx, long delayMs) {
        try {
            if (!isDesiredRunning(ctx)) return;
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            Intent i = new Intent(ctx, BootReceiver.class);
            i.setAction(ACTION_RESTART);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getBroadcast(ctx, 9102, i, flags);
            long at = SystemClock.elapsedRealtime() + Math.max(500L, delayMs);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi);
            } else {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi);
            }
        } catch (Exception ignored) {}
    }

    public static void cancelRestart(Context ctx) {
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            Intent i = new Intent(ctx, BootReceiver.class);
            i.setAction(ACTION_RESTART);
            int flags = PendingIntent.FLAG_NO_CREATE;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getBroadcast(ctx, 9102, i, flags);
            if (pi != null) { am.cancel(pi); pi.cancel(); }
        } catch (Exception ignored) {}
    }

    public static void setAppInBackground(boolean bg) {
        boolean changed = bg != appInBackground;
        appInBackground = bg;
        KeepAliveForegroundService inst = activeInstance;
        if (inst != null) {
            inst.acquireWifiLockIfNeeded();
            if (changed) {
                inst.wakeNativeLoop();
            }
        }
    }

    public static boolean isOtherMediaPlaying(Context ctx) {
        try {
            AudioManager am = (AudioManager) ctx.getApplicationContext().getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return false;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                int activeMediaCount = 0;
                for (AudioPlaybackConfiguration cfg : am.getActivePlaybackConfigurations()) {
                    AudioAttributes attrs = cfg.getAudioAttributes();
                    if (attrs == null) continue;
                    int usage = attrs.getUsage();
                    if (usage == AudioAttributes.USAGE_MEDIA || usage == AudioAttributes.USAGE_GAME) {
                        activeMediaCount++;
                    }
                }
                int ownCount = ownSilentTrackPlaying ? 1 : 0;
                return activeMediaCount > ownCount;
            } else {
                return !ownSilentTrackPlaying && am.isMusicActive();
            }
        } catch (Exception e) {
            return false;
        }
    }
    public static volatile String keepAliveMode = "balanced";
    public static volatile String boostProfile = "maximum";
    public static volatile boolean boostEnabled = true;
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
        if (!running) cancelRestart(ctx);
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

    public static void loadKeepAliveProfile(Context ctx) {
        try {
            SharedPreferences p = ctx.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            String m = p.getString(KEY_MODE, "balanced");
            String bp = p.getString(KEY_BOOST_PROFILE, "maximum");
            keepAliveMode = ("eco".equals(m) || "balanced".equals(m) || "turbo".equals(m)) ? m : "balanced";
            boostProfile = ("maximum".equals(bp) || "standard".equals(bp)) ? bp : "maximum";
            boostEnabled = p.getBoolean(KEY_BOOST_ENABLED, true);
        } catch (Exception ignored) {}
    }

    public static void setKeepAliveProfile(Context ctx, String mode, String profile, boolean enabled) {
        String normMode = ("eco".equals(mode) || "balanced".equals(mode) || "turbo".equals(mode)) ? mode : "balanced";
        String normProfile = ("maximum".equals(profile) || "standard".equals(profile)) ? profile : "maximum";
        keepAliveMode = normMode;
        boostProfile = normProfile;
        boostEnabled = enabled;
        try {
            ctx.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_MODE, normMode)
                .putString(KEY_BOOST_PROFILE, normProfile)
                .putBoolean(KEY_BOOST_ENABLED, enabled)
                .apply();
        } catch (Exception ignored) {}
        KeepAliveForegroundService inst = activeInstance;
        if (inst != null) {
            inst.wakeNativeLoop();
            inst.refreshNotificationTakeoverState(nativeTakeoverActive);
        }
    }

    public class LocalBinder extends Binder {
        public KeepAliveForegroundService getService() { return KeepAliveForegroundService.this; }
    }

    private final IBinder binder = new LocalBinder();
    private PowerManager.WakeLock cpuWakeLock = null;
    private WifiManager.WifiLock wifiLock = null;
    private AudioTrack silentAudioTrack = null;
    private Object audioPlaybackCallback = null;
    private ConnectivityManager.NetworkCallback wifiNetworkCallback = null;
    private ConnectivityManager.NetworkCallback internetNetworkCallback = null;
    private final Object wifiLockGuard = new Object();
    private final Object audioLockGuard = new Object();
    private final ReentrantLock sleepLock = new ReentrantLock();
    private final Condition sleepCondition = sleepLock.newCondition();
    private final AtomicBoolean nativeLoopRunning = new AtomicBoolean(false);
    private Thread nativeLoopThread = null;
    private final Object probeExecutorGuard = new Object();
    private volatile ExecutorService probeExecutor = null;
    private final AtomicInteger probeWorkerSeq = new AtomicInteger(0);
    private static final String[] NATIVE_EDGE_URLS = new String[] {
        "https://www.gstatic.com/generate_204",
        "https://cp.cloudflare.com/generate_204",
        "https://connectivitycheck.gstatic.com/generate_204",
        "https://edge.microsoft.com/captiveportal/generate_204",
        "https://connectivitycheck.android.com/generate_204",
        "https://captive.apple.com/hotspot-detect.html",
        "https://detectportal.firefox.com/success.txt"
    };
    private final long[] nativeEdgeEwmaMs = new long[NATIVE_EDGE_URLS.length];
    private final int[] nativeEdgeFailCount = new int[NATIVE_EDGE_URLS.length];
    private final long[] nativeEdgeCooldownUntilMs = new long[NATIVE_EDGE_URLS.length];
    private volatile int activeNativeEdgeIdx = 0;
    private volatile int nativeCalibrationCursor = 0;
    private volatile long lastCapChangeMs = 0L;
    private volatile boolean lastPrimaryOk = true;
    private volatile long lastPrimaryMs = 0L;
    private volatile int consecutiveNativeOk = 0;
    private volatile boolean weakSignalHold = false;
    private volatile boolean isForegroundPromoted = false;
    private volatile boolean startedWithoutNotifPerm = false;
    private volatile boolean lastPromotedTakeoverMode = false;
    private boolean oldChannelsCleaned = false;
    private long lastNotificationWatchdogMs = -20000L;
    private Bitmap cachedLargeIcon = null;
    private volatile String routeSwitchBanner = "";
    private volatile long routeSwitchBannerUntilMs = 0L;
    private final AtomicBoolean routeSwitching = new AtomicBoolean(false);

    @Override public IBinder onBind(Intent intent) { return binder; }

    @Override
    public void onCreate() {
        super.onCreate();
        activeInstance = this;
        shouldRun = isDesiredRunning(this);
        loadKeepAliveProfile(this);
        try {
            System.setProperty("http.keepAlive", "true");
            System.setProperty("http.maxConnections", "10");
            System.setProperty("http.keepAliveDuration", "120000");
        } catch (Exception ignored) {}
        ensureChannel();
        if (shouldRun) {
            promoteToForeground(nativeTakeoverActive);
            acquireLocks();
            startNativeKeepAliveLoop();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP.equals(action)) {
            setDesiredRunning(this, false);
            cancelRestart(this);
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
        if (ACTION_REFRESH_NOTIFICATION.equals(action)) {
            setDesiredRunning(this, true);
            ensureChannel();
            boolean explicitDetach = intent != null && intent.getBooleanExtra(EXTRA_EXPLICIT_DETACH, false);
            boolean permGranted = isNotifPermissionGranted(this);
            if (!isForegroundPromoted) {
                promoteToForeground(nativeTakeoverActive);
            } else if ((explicitDetach || startedWithoutNotifPerm) && permGranted) {
                repromoteFreshNotification(!appInBackground);
            } else {
                refreshNotificationTakeoverState(nativeTakeoverActive);
            }
            acquireLocks();
            startNativeKeepAliveLoop();
            return START_STICKY;
        }
        if (ACTION_SWITCH_ROUTE.equals(action)) {
            setDesiredRunning(this, true);
            ensureChannel();
            if (!isForegroundPromoted) {
                promoteToForeground(nativeTakeoverActive);
            }
            acquireLocks();
            startNativeKeepAliveLoop();
            performInstantRouteSwitch();
            return START_STICKY;
        }
        if (!isForegroundPromoted || lastPromotedTakeoverMode != nativeTakeoverActive) {
            ensureChannel();
            promoteToForeground(nativeTakeoverActive);
        }
        acquireLocks();
        startNativeKeepAliveLoop();
        return START_STICKY;
    }

    @Override
    public void onTimeout(int startId) {
        isForegroundPromoted = false;
        if (isDesiredRunning(this)) {
            scheduleRestart(getApplicationContext(), 3000L);
        }
        stopSelf(startId);
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (isDesiredRunning(this)) {
            shouldRun = true;
            promoteToForeground(nativeTakeoverActive);
            acquireLocks();
            startNativeKeepAliveLoop();
            scheduleRestart(getApplicationContext(), 3000L);
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        boolean restartWanted = isDesiredRunning(this);
        if (activeInstance == this) activeInstance = null;
        releaseLocks();
        shutdownProbeExecutor();
        if (restartWanted) scheduleRestart(getApplicationContext(), 2000L);
        cachedLargeIcon = null;
        super.onDestroy();
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager mgr = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (mgr != null && !oldChannelsCleaned) {
                oldChannelsCleaned = true;
                try { mgr.deleteNotificationChannel(OLD_CHANNEL_ID_V4); } catch (Exception ignored) {}
                try { mgr.deleteNotificationChannel(OLD_CHANNEL_ID_V5); } catch (Exception ignored) {}
                try { mgr.deleteNotificationChannel(OLD_CHANNEL_ID_V6); } catch (Exception ignored) {}
            }
            if (mgr != null && mgr.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "신호 안정화 백그라운드 엔진", NotificationManager.IMPORTANCE_HIGH);
                ch.setDescription("화면이 꺼지거나 다른 앱을 사용 중일 때도 네트워크 유지 엔진이 중단되지 않도록 보호합니다.");
                ch.setSound(null, null);
                ch.enableVibration(false);
                ch.setShowBadge(true);
                ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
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
                    Bitmap argb = raw;
                    if (raw.getConfig() != Bitmap.Config.ARGB_8888) {
                        Bitmap copy = raw.copy(Bitmap.Config.ARGB_8888, false);
                        if (copy != null) {
                            if (copy != raw) raw.recycle();
                            argb = copy;
                        }
                    }
                    Bitmap scaled = (argb.getWidth() > 192 || argb.getHeight() > 192)
                        ? Bitmap.createScaledBitmap(argb, 192, 192, true)
                        : argb;
                    if (scaled != argb) argb.recycle();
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
            ensureChannel();
            NotificationManager mgr = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (mgr == null) return;
            try {
                mgr.notify(SERVICE_ID, buildServiceNotification(takeoverMode, false));
                lastIconFallbackUsed = false;
            } catch (Exception inner) {
                mgr.notify(SERVICE_ID, buildServiceNotification(takeoverMode, true));
                lastIconFallbackUsed = true;
            }
            invalidateNotifPostedCache();
        } catch (Exception e) {
            lastFgsError = (e.getClass().getSimpleName() + ": " + (e.getMessage() != null ? e.getMessage() : "")).trim();
        }
    }

    private String resolveActiveRouteDisplay() {
        long now = SystemClock.elapsedRealtime();
        if (routeSwitchBanner != null && !routeSwitchBanner.isEmpty() && now < routeSwitchBannerUntilMs) {
            return routeSwitchBanner;
        }
        if (currentRouteLabel != null && !currentRouteLabel.isEmpty()) {
            return currentRouteLabel;
        }
        int idx = Math.max(0, Math.min(NATIVE_EDGE_NAMES.length - 1, activeNativeEdgeIdx));
        long ms = nativeEdgeEwmaMs[idx];
        return ms > 0L ? (NATIVE_EDGE_NAMES[idx] + " (" + ms + "ms)") : NATIVE_EDGE_NAMES[idx];
    }

    private void performInstantRouteSwitch() {
        if (!routeSwitching.compareAndSet(false, true)) return;
        long nowElapsed = SystemClock.elapsedRealtime();
        int prevIdx = Math.max(0, Math.min(NATIVE_EDGE_URLS.length - 1, activeNativeEdgeIdx));
        final int targetIdx = selectRotatedBackupEdgeIdx(prevIdx, nowElapsed);
        final String targetName = (targetIdx >= 0 && targetIdx < NATIVE_EDGE_NAMES.length)
            ? NATIVE_EDGE_NAMES[targetIdx]
            : ("Node-" + (targetIdx + 1));
        activeNativeEdgeIdx = targetIdx;
        routeSwitchBanner = "경로 전환 중 → " + targetName + "...";
        routeSwitchBannerUntilMs = nowElapsed + 10000L;
        refreshNotificationTakeoverState(nativeTakeoverActive);
        wakeNativeLoop();
        Thread t = new Thread(() -> {
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); } catch (Exception ignored) {}
            try {
                long measured = probeEndpointMeasuredMs(NATIVE_EDGE_URLS[targetIdx], 2000);
                long doneElapsed = SystemClock.elapsedRealtime();
                if (measured > 0L) {
                    updateNativeEdgeEwma(targetIdx, measured);
                    lastPrimaryOk = true;
                    lastPrimaryMs = measured;
                    String label = targetName + " (" + measured + "ms)";
                    currentRouteLabel = label;
                    routeSwitchBanner = "경로 변경됨 → " + label;
                    routeSwitchBannerUntilMs = doneElapsed + 8000L;
                    MainActivity.notifyRouteSwitchedToWeb(targetIdx, targetName, measured);
                } else {
                    recordNativeEdgeFailure(targetIdx, doneElapsed);
                    currentRouteLabel = targetName;
                    routeSwitchBanner = "경로 변경 시도 → " + targetName + " (지연)";
                    routeSwitchBannerUntilMs = doneElapsed + 6000L;
                    MainActivity.notifyRouteSwitchedToWeb(targetIdx, targetName, -1L);
                }
                refreshNotificationTakeoverState(nativeTakeoverActive);
            } catch (Exception ignored) {
            } finally {
                routeSwitching.set(false);
            }
        }, "SignalRouteSwitchProbe");
        t.setDaemon(true);
        t.start();
    }

    private Notification buildServiceNotification(boolean takeoverMode, boolean useFallbackIcon) {
        Intent launchIntent = new Intent(this, MainActivity.class);
        launchIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent pi = PendingIntent.getActivity(this, 0, launchIntent, piFlags);
        Intent deleteIntent = new Intent(this, BootReceiver.class);
        deleteIntent.setAction(ACTION_REPOST);
        PendingIntent deletePi = PendingIntent.getBroadcast(this, 9103, deleteIntent, piFlags);
        Intent switchIntent = new Intent(this, KeepAliveForegroundService.class);
        switchIntent.setAction(ACTION_SWITCH_ROUTE);
        PendingIntent switchPi = PendingIntent.getService(this, 9105, switchIntent, piFlags);
        Intent stopIntent = new Intent(this, KeepAliveForegroundService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 9104, stopIntent, piFlags);
        String routeText = resolveActiveRouteDisplay();
        long now = SystemClock.elapsedRealtime();
        boolean showingSwitchBanner = routeSwitchBanner != null && !routeSwitchBanner.isEmpty() && now < routeSwitchBannerUntilMs;
        String msg;
        if (showingSwitchBanner) msg = routeSwitchBanner;
        else if (weakSignalHold && takeoverMode) msg = "약한 신호 집중 · 현재: " + routeText;
        else if (weakSignalHold) msg = "약한 신호 우회 · 현재: " + routeText;
        else if (takeoverMode) msg = "현재 경로: " + routeText + " · 백그라운드 보호";
        else msg = "현재 경로: " + routeText + " · 상시 보호 중";
        String expanded = msg + "\n아래 [즉시 경로 변경] 버튼을 누르면 즉시 최적의 우회 노드로 전환합니다.";
        int smallIconRes = useFallbackIcon ? android.R.drawable.stat_notify_sync : resolveSmallIconResId();
        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
            .setChannelId(CHANNEL_ID)
            .setSmallIcon(smallIconRes)
            .setColor(0xFF2563EB)
            .setContentTitle("신호 안정화기 Pro")
            .setContentText(msg)
            .setStyle(new NotificationCompat.BigTextStyle().bigText(expanded))
            .setSubText("상시 실행")
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setShowWhen(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setDeleteIntent(deletePi)
            .addAction(android.R.drawable.ic_popup_sync, "즉시 경로 변경", switchPi)
            .addAction(android.R.drawable.ic_media_pause, "중지", stopPi)
            .setContentIntent(pi);
        if (!useFallbackIcon) {
            Bitmap largeIcon = resolveLargeIconBitmap();
            if (largeIcon != null) builder.setLargeIcon(largeIcon);
        }
        return builder.build();
    }

    private void promoteToForeground(boolean takeoverMode) {
        int[] candidates;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            candidates = new int[] {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            };
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            candidates = new int[] {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            };
        } else {
            candidates = new int[] { 0 };
        }
        boolean promoted = false;
        boolean usedFallback = false;
        String lastErr = "";
        Notification activeNotification = buildServiceNotification(takeoverMode, false);
        for (int attempt = 0; attempt < 2; attempt++) {
            boolean fallback = attempt == 1;
            if (fallback) {
                usedFallback = true;
                activeNotification = buildServiceNotification(takeoverMode, true);
            }
            for (int fgsType : candidates) {
                try {
                    ServiceCompat.startForeground(this, SERVICE_ID, activeNotification, fgsType);
                    promoted = true;
                    lastFgsError = "";
                    break;
                } catch (Exception e) {
                    lastErr = (e.getClass().getSimpleName() + ": " + (e.getMessage() != null ? e.getMessage() : "")).trim();
                }
            }
            if (!promoted) {
                try {
                    startForeground(SERVICE_ID, activeNotification);
                    promoted = true;
                    lastFgsError = "";
                } catch (Exception e) {
                    lastFgsError = (e.getClass().getSimpleName() + ": " + (e.getMessage() != null ? e.getMessage() : lastErr)).trim();
                }
            }
            if (promoted) break;
        }
        if (!promoted) {
            isForegroundPromoted = false;
            return;
        }
        isForegroundPromoted = true;
        lastIconFallbackUsed = usedFallback;
        startedWithoutNotifPerm = !isNotifPermissionGranted(this);
        lastPromotedTakeoverMode = takeoverMode;
        invalidateNotifPostedCache();
    }

    private void repromoteFreshNotification(boolean detachFirst) {
        try {
            ensureChannel();
            if (detachFirst && isForegroundPromoted) {
                try {
                    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
                } catch (Exception ignored) {}
                try {
                    NotificationManager mgr = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                    if (mgr != null) mgr.cancel(SERVICE_ID);
                } catch (Exception ignored) {}
                isForegroundPromoted = false;
                invalidateNotifPostedCache();
            }
            promoteToForeground(nativeTakeoverActive);
        } catch (Exception e) {
            lastFgsError = (e.getClass().getSimpleName() + ": " + (e.getMessage() != null ? e.getMessage() : "")).trim();
        }
    }

    private void ensureForegroundNotificationAlive() {
        if (!shouldRun || !isDesiredRunning(this)) return;
        long now = SystemClock.elapsedRealtime();
        if (now - lastNotificationWatchdogMs < 15000L) return;
        lastNotificationWatchdogMs = now;
        try {
            if (cpuWakeLock != null && !cpuWakeLock.isHeld()) cpuWakeLock.acquire();
        } catch (Exception ignored) {}
        acquireWifiLockIfNeeded();
        boolean notifEnabled = isNotifPermissionGranted(this);
        if (!isForegroundPromoted) {
            promoteToForeground(nativeTakeoverActive);
        } else if (notifEnabled && isNotificationChannelEnabled(this)) {
            if (startedWithoutNotifPerm) {
                repromoteFreshNotification(!appInBackground);
            } else if (!isNotificationActuallyPosted(this)) {
                refreshNotificationTakeoverState(nativeTakeoverActive);
            }
        }
    }

    private long probeEndpointMeasuredMs(String urlStr, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            long startNs = SystemClock.elapsedRealtimeNanos();
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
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
        nativeEdgeFailCount[idx] = 0;
        nativeEdgeCooldownUntilMs[idx] = 0L;
    }

    private void recordNativeEdgeFailure(int idx, long nowElapsed) {
        if (idx < 0 || idx >= nativeEdgeFailCount.length) return;
        int fails = Math.min(10, nativeEdgeFailCount[idx] + 1);
        nativeEdgeFailCount[idx] = fails;
        if (fails >= 2) {
            long backoffMs = fails >= 4 ? 60000L : (fails == 3 ? 30000L : 15000L);
            nativeEdgeCooldownUntilMs[idx] = nowElapsed + backoffMs;
        }
    }

    private long nativeEdgeScore(int idx, long nowElapsed) {
        long cooldownPenalty = nativeEdgeCooldownUntilMs[idx] > nowElapsed ? 10000L : 0L;
        long ewma = nativeEdgeEwmaMs[idx];
        long base = ewma > 0L ? ewma : 180L;
        return cooldownPenalty + base + (nativeEdgeFailCount[idx] * 90L);
    }

    private int selectFastestBackupEdgeIdx(int excludeIdx, long nowElapsed) {
        int bestIdx = (excludeIdx + 1) % NATIVE_EDGE_URLS.length;
        long bestScore = Long.MAX_VALUE;
        for (int i = 0; i < NATIVE_EDGE_URLS.length; i++) {
            if (i == excludeIdx) continue;
            long score = nativeEdgeScore(i, nowElapsed);
            if (score < bestScore) {
                bestScore = score;
                bestIdx = i;
            }
        }
        return bestIdx;
    }

    private int selectRotatedBackupEdgeIdx(int excludeIdx, long nowElapsed) {
        int n = NATIVE_EDGE_URLS.length;
        if (n <= 1) return excludeIdx;
        for (int step = 0; step < n; step++) {
            int cand = (nativeCalibrationCursor + step) % n;
            if (cand != excludeIdx && nativeEdgeCooldownUntilMs[cand] <= nowElapsed) {
                nativeCalibrationCursor = (cand + 1) % n;
                return cand;
            }
        }
        return selectFastestBackupEdgeIdx(excludeIdx, nowElapsed);
    }

    private void wakeNativeLoop() {
        sleepLock.lock();
        try {
            sleepCondition.signalAll();
        } finally {
            sleepLock.unlock();
        }
    }

    private ExecutorService getOrCreateProbeExecutor() {
        ExecutorService existing = probeExecutor;
        if (existing != null && !existing.isShutdown()) return existing;
        synchronized (probeExecutorGuard) {
            ExecutorService again = probeExecutor;
            if (again != null && !again.isShutdown()) return again;
            ExecutorService created = Executors.newFixedThreadPool(2, r -> {
                Thread wt = new Thread(r, "SignalKeepAliveProbeWorker-" + probeWorkerSeq.incrementAndGet());
                wt.setDaemon(true);
                wt.setPriority(Thread.NORM_PRIORITY - 1);
                return wt;
            });
            probeExecutor = created;
            return created;
        }
    }

    private void shutdownProbeExecutor() {
        synchronized (probeExecutorGuard) {
            ExecutorService exec = probeExecutor;
            probeExecutor = null;
            if (exec != null) {
                try { exec.shutdownNow(); } catch (Exception ignored) {}
            }
        }
    }

    private long[] probeBackupPairParallel(int firstIdx, int secondIdx, int timeoutMs) {
        final long[] results = new long[] { -1L, -1L };
        final int[] indices = new int[] { firstIdx, secondIdx };
        final CountDownLatch latch = new CountDownLatch(2);
        ExecutorService exec;
        try {
            exec = getOrCreateProbeExecutor();
        } catch (Exception e) {
            long m1 = probeEndpointMeasuredMs(NATIVE_EDGE_URLS[firstIdx], timeoutMs);
            if (m1 > 0L) return new long[] { firstIdx, m1 };
            return new long[] { secondIdx, probeEndpointMeasuredMs(NATIVE_EDGE_URLS[secondIdx], timeoutMs) };
        }
        for (int s = 0; s < 2; s++) {
            final int slot = s;
            final int edgeIdx = indices[s];
            try {
                exec.execute(() -> {
                    try { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); } catch (Exception ignored) {}
                    try {
                        results[slot] = probeEndpointMeasuredMs(NATIVE_EDGE_URLS[edgeIdx], timeoutMs);
                    } finally {
                        latch.countDown();
                    }
                });
            } catch (Exception ignored) {
                latch.countDown();
            }
        }
        try {
            latch.await(timeoutMs + 450L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        long nowDone = SystemClock.elapsedRealtime();
        int winIdx = -1;
        long winMs = -1L;
        for (int slot = 0; slot < 2; slot++) {
            int edgeIdx = indices[slot];
            long m = results[slot];
            if (m > 0L) {
                updateNativeEdgeEwma(edgeIdx, m);
                if (winMs <= 0L || m < winMs) {
                    winMs = m;
                    winIdx = edgeIdx;
                }
            } else {
                recordNativeEdgeFailure(edgeIdx, nowDone);
            }
        }
        return new long[] { winIdx, winMs };
    }

    private boolean shouldHoldWifiLockNow(boolean inBg, boolean weakNow) {
        if (!shouldRun || !isWifiActiveTransport() || isOtherMediaPlaying(getApplicationContext())) return false;
        if (!inBg || weakNow) return true;
        return boostEnabled && "maximum".equals(boostProfile) && !"eco".equals(keepAliveMode);
    }

    private void startNativeKeepAliveLoop() {
        if (nativeLoopRunning.getAndSet(true)) return;
        Thread t = new Thread(() -> {
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); } catch (Exception ignored) {}
            int cycleCount = 0;
            int[] ordered = new int[Math.max(1, NATIVE_EDGE_URLS.length - 1)];
            while (nativeLoopRunning.get() && shouldRun) {
                ensureForegroundNotificationAlive();
                boolean wifiActive = isWifiActiveTransport();
                boolean mediaActive = isOtherMediaPlaying(getApplicationContext());
                boolean inBg = appInBackground;
                boolean weakNow = isWeakSignalNow();
                if (mediaActive) {
                    stopSilentAudioCarrier();
                    releaseWifiLockOnly();
                } else if (!shouldHoldWifiLockNow(inBg, weakNow)) {
                    releaseWifiLockOnly();
                    startSilentAudioCarrier();
                } else {
                    acquireWifiLockIfNeeded();
                    startSilentAudioCarrier();
                }
                boolean isMax = boostEnabled && "maximum".equals(boostProfile);
                long sleepMs;
                if (mediaActive && !lastPrimaryOk) {
                    sleepMs = wifiActive ? 3500L : 4500L;
                } else if (mediaActive) {
                    sleepMs = wifiActive ? 12000L : 15000L;
                } else if (weakNow) {
                    sleepMs = wifiActive ? 1800L : 2400L;
                } else if (inBg && lastPrimaryOk && isMax && !"eco".equals(keepAliveMode)) {
                    sleepMs = wifiActive ? 4000L : 5500L;
                } else if (inBg && lastPrimaryOk) {
                    sleepMs = wifiActive ? 6000L : 8000L;
                } else if (isMax && "turbo".equals(keepAliveMode)) {
                    sleepMs = wifiActive ? 1500L : 2000L;
                } else if (isMax && "balanced".equals(keepAliveMode)) {
                    sleepMs = wifiActive ? 2000L : 2800L;
                } else if ("turbo".equals(keepAliveMode)) {
                    sleepMs = wifiActive ? 2200L : 3000L;
                } else if ("eco".equals(keepAliveMode)) {
                    sleepMs = wifiActive ? 4500L : 6000L;
                } else {
                    sleepMs = wifiActive ? 3000L : 4200L;
                }
                long tickStart = SystemClock.elapsedRealtime();
                boolean shouldStop = false;
                sleepLock.lock();
                try {
                    if (!nativeLoopRunning.get() || !shouldRun) {
                        shouldStop = true;
                    } else {
                        sleepCondition.await(sleepMs, TimeUnit.MILLISECONDS);
                    }
                } catch (InterruptedException ie) {
                    shouldStop = true;
                } finally {
                    sleepLock.unlock();
                }
                if (shouldStop || !nativeLoopRunning.get() || !shouldRun) break;
                boolean mediaNow = isOtherMediaPlaying(getApplicationContext());
                boolean inBgNow = appInBackground;
                boolean weakBeforeProbe = isWeakSignalNow();
                if (mediaNow) {
                    stopSilentAudioCarrier();
                    releaseWifiLockOnly();
                } else if (!shouldHoldWifiLockNow(inBgNow, weakBeforeProbe)) {
                    releaseWifiLockOnly();
                }
                long nowElapsed = SystemClock.elapsedRealtime();
                long jsHb = lastJsHeartbeatElapsedMs;
                long stallThresholdMs = isMax ? 10000L : 15000L;
                if (inBgNow || jsHb == 0L || (nowElapsed - jsHb >= stallThresholdMs)) {
                    try {
                        if (cpuWakeLock != null && !cpuWakeLock.isHeld()) cpuWakeLock.acquire();
                    } catch (Exception ignored) {}
                    if (!mediaNow && shouldHoldWifiLockNow(inBgNow, weakBeforeProbe)) {
                        acquireWifiLockIfNeeded();
                    }
                    if (!hasActiveInternetTransport()) {
                        continue;
                    }
                    cycleCount++;
                    boolean was = nativeTakeoverActive;
                    nativeTakeoverActive = true;
                    if (!was) {
                        lastPromotedTakeoverMode = true;
                        refreshNotificationTakeoverState(true);
                    }
                    int probeTimeoutMs = weakBeforeProbe ? 3200 : 2200;
                    int primaryIdx = Math.max(0, Math.min(NATIVE_EDGE_URLS.length - 1, activeNativeEdgeIdx));
                    long bestMs = probeEndpointMeasuredMs(NATIVE_EDGE_URLS[primaryIdx], probeTimeoutMs);
                    long primaryMs = bestMs;
                    if (bestMs > 0L) {
                        updateNativeEdgeEwma(primaryIdx, bestMs);
                    } else {
                        recordNativeEdgeFailure(primaryIdx, nowElapsed);
                    }
                    long hedgeThresholdMs = mediaNow ? 900L : (weakBeforeProbe ? 210L : (isMax ? 220L : 400L));
                    if (primaryMs <= 0L || primaryMs > hedgeThresholdMs) {
                        int oc = 0;
                        for (int i = 0; i < NATIVE_EDGE_URLS.length; i++) {
                            if (i != primaryIdx && oc < ordered.length) ordered[oc++] = i;
                        }
                        for (int i = 0; i < oc - 1; i++) {
                            for (int j = i + 1; j < oc; j++) {
                                long si = nativeEdgeScore(ordered[i], nowElapsed);
                                long sj = nativeEdgeScore(ordered[j], nowElapsed);
                                if (sj < si) {
                                    int tmp = ordered[i];
                                    ordered[i] = ordered[j];
                                    ordered[j] = tmp;
                                }
                            }
                        }
                        int maxBackups = primaryMs <= 0L ? Math.min(4, oc) : 1;
                        boolean rescued = false;
                        int cursor = 0;
                        if (primaryMs <= 0L && oc >= 2 && nativeLoopRunning.get() && shouldRun) {
                            long[] pair = probeBackupPairParallel(ordered[0], ordered[1], probeTimeoutMs);
                            cursor = 2;
                            if (pair[0] >= 0L && pair[1] > 0L) {
                                activeNativeEdgeIdx = (int) pair[0];
                                bestMs = pair[1];
                                rescued = true;
                            }
                        }
                        while (!rescued && cursor < maxBackups && nativeLoopRunning.get() && shouldRun) {
                            int bIdx = ordered[cursor++];
                            long bMs = probeEndpointMeasuredMs(NATIVE_EDGE_URLS[bIdx], probeTimeoutMs);
                            if (bMs > 0L) {
                                updateNativeEdgeEwma(bIdx, bMs);
                                if (primaryMs <= 0L || bMs + 12L < primaryMs) {
                                    activeNativeEdgeIdx = bIdx;
                                    bestMs = bMs;
                                }
                                rescued = true;
                                break;
                            } else {
                                recordNativeEdgeFailure(bIdx, SystemClock.elapsedRealtime());
                            }
                        }
                        if (primaryMs <= 0L && !rescued && oc > 0 && nativeLoopRunning.get() && shouldRun) {
                            boolean stopDuringRetry = false;
                            sleepLock.lock();
                            try {
                                if (!nativeLoopRunning.get() || !shouldRun) {
                                    stopDuringRetry = true;
                                } else {
                                    sleepCondition.await(220L, TimeUnit.MILLISECONDS);
                                }
                            } catch (InterruptedException ie) {
                                stopDuringRetry = true;
                            } finally {
                                sleepLock.unlock();
                            }
                            if (stopDuringRetry || !nativeLoopRunning.get() || !shouldRun) break;
                            int retryIdx = ordered[0];
                            long retryMs = probeEndpointMeasuredMs(NATIVE_EDGE_URLS[retryIdx], 3200);
                            if (retryMs > 0L) {
                                updateNativeEdgeEwma(retryIdx, retryMs);
                                activeNativeEdgeIdx = retryIdx;
                                bestMs = retryMs;
                            } else {
                                recordNativeEdgeFailure(retryIdx, SystemClock.elapsedRealtime());
                            }
                        }
                    } else if (!mediaNow && shouldHoldWifiLockNow(inBgNow, weakBeforeProbe) && isMax && cycleCount % 3 == 0) {
                        int backupIdx = selectRotatedBackupEdgeIdx(primaryIdx, nowElapsed);
                        long backupMs = probeEndpointMeasuredMs(NATIVE_EDGE_URLS[backupIdx], probeTimeoutMs);
                        if (backupMs > 0L) {
                            updateNativeEdgeEwma(backupIdx, backupMs);
                        } else {
                            recordNativeEdgeFailure(backupIdx, SystemClock.elapsedRealtime());
                        }
                    }
                    boolean prevWeakHold = weakSignalHold;
                    if (bestMs > 0L) {
                        lastPrimaryOk = true;
                        lastPrimaryMs = bestMs;
                        if (bestMs >= 300L) {
                            consecutiveNativeOk = 0;
                            weakSignalHold = true;
                        } else {
                            consecutiveNativeOk++;
                            if (bestMs < 240L && consecutiveNativeOk >= 2 && !isRssiWeak()) {
                                weakSignalHold = false;
                            }
                        }
                    } else {
                        lastPrimaryOk = false;
                        consecutiveNativeOk = 0;
                        weakSignalHold = true;
                    }
                    if (!mediaNow && shouldHoldWifiLockNow(inBgNow, weakSignalHold)) {
                        acquireWifiLockIfNeeded();
                    } else if (!mediaNow && !shouldHoldWifiLockNow(inBgNow, weakSignalHold)) {
                        releaseWifiLockOnly();
                    }
                    if (prevWeakHold != weakSignalHold) {
                        refreshNotificationTakeoverState(nativeTakeoverActive);
                    }
                    long actualDelta = Math.max(1000L, Math.min(25000L, SystemClock.elapsedRealtime() - tickStart));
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
        wakeNativeLoop();
        if (nativeLoopThread != null) {
            try { nativeLoopThread.interrupt(); } catch (Exception ignored) {}
            nativeLoopThread = null;
        }
        shutdownProbeExecutor();
    }

    private void startSilentAudioCarrier() {
        // Android 12+ keeps foreground services alive cleanly without silent audio mixing overhead.
        // Never run silent USAGE_MEDIA AudioTrack while streaming video/music apps are playing.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S || isOtherMediaPlaying(getApplicationContext())) {
            stopSilentAudioCarrier();
            return;
        }
        synchronized (audioLockGuard) {
            if (isOtherMediaPlaying(getApplicationContext())) {
                stopSilentAudioCarrier();
                return;
            }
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
                    ownSilentTrackPlaying = true;
                } else {
                    track.release();
                }
            } catch (Exception ignored) {}
        }
    }

    private void stopSilentAudioCarrier() {
        synchronized (audioLockGuard) {
            ownSilentTrackPlaying = false;
            try {
                if (silentAudioTrack != null) {
                    try { silentAudioTrack.pause(); } catch (Exception ignored) {}
                    try { silentAudioTrack.flush(); } catch (Exception ignored) {}
                    try { silentAudioTrack.release(); } catch (Exception ignored) {}
                }
            } catch (Exception ignored) {}
            silentAudioTrack = null;
        }
    }

    private boolean hasActiveInternetTransport() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Network active = cm.getActiveNetwork();
                if (active == null) return false;
                NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                return caps != null &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
                        caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN));
            } else {
                @SuppressWarnings("deprecation") NetworkInfo info = cm.getActiveNetworkInfo();
                return info != null && info.isConnected();
            }
        } catch (Exception e) { return false; }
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

    public int getSignalStrengthDbm() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ConnectivityManager cm = (ConnectivityManager) getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) {
                    Network active = cm.getActiveNetwork();
                    NetworkCapabilities caps = active != null ? cm.getNetworkCapabilities(active) : null;
                    if (caps != null) {
                        int s = caps.getSignalStrength();
                        if (s > Integer.MIN_VALUE && s < 0) return s;
                    }
                }
            }
            if (isWifiActiveTransport()) {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    @SuppressWarnings("deprecation") int rssi = wm.getConnectionInfo() != null ? wm.getConnectionInfo().getRssi() : Integer.MIN_VALUE;
                    if (rssi >= -126 && rssi <= -1) return rssi;
                }
            }
        } catch (Exception ignored) {}
        return Integer.MIN_VALUE;
    }

    private boolean isRssiWeak() {
        int dbm = getSignalStrengthDbm();
        return dbm >= -126 && dbm <= -73;
    }

    private boolean isWeakSignalNow() {
        return weakSignalHold || !lastPrimaryOk || lastPrimaryMs >= 300L || isRssiWeak();
    }

    public boolean isWeakSignalHoldActive() {
        return isWeakSignalNow();
    }

    private void acquireWifiLockIfNeeded() {
        synchronized (wifiLockGuard) {
            if (!shouldHoldWifiLockNow(appInBackground, isWeakSignalNow())) { releaseWifiLockOnly(); return; }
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
            @Override public void onAvailable(Network n) { acquireWifiLockIfNeeded(); wakeNativeLoop(); }
            @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities c) {
                long now = SystemClock.elapsedRealtime();
                if (now - lastCapChangeMs < 5000L) return;
                lastCapChangeMs = now;
                acquireWifiLockIfNeeded();
            }
            @Override public void onLost(Network n) { acquireWifiLockIfNeeded(); wakeNativeLoop(); }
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

    private void registerInternetStateCallback() {
        if (internetNetworkCallback != null) return;
        ConnectivityManager cm = (ConnectivityManager) getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return;
        ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network n) { acquireWifiLockIfNeeded(); wakeNativeLoop(); }
            @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities c) {
                long now = SystemClock.elapsedRealtime();
                if (now - lastCapChangeMs < 5000L) return;
                lastCapChangeMs = now;
                acquireWifiLockIfNeeded();
            }
            @Override public void onLost(Network n) { acquireWifiLockIfNeeded(); wakeNativeLoop(); }
        };
        internetNetworkCallback = cb;
        try {
            cm.registerNetworkCallback(new NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), cb);
        } catch (Exception e) { internetNetworkCallback = null; }
    }

    private void unregisterInternetStateCallback() {
        ConnectivityManager.NetworkCallback cb = internetNetworkCallback;
        if (cb == null) return;
        internetNetworkCallback = null;
        try {
            ConnectivityManager cm = (ConnectivityManager) getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) cm.unregisterNetworkCallback(cb);
        } catch (Exception ignored) {}
    }

    private void registerAudioPlaybackCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || audioPlaybackCallback != null) return;
        try {
            AudioManager am = (AudioManager) getApplicationContext().getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            AudioManager.AudioPlaybackCallback cb = new AudioManager.AudioPlaybackCallback() {
                @Override
                public void onPlaybackConfigChanged(java.util.List<AudioPlaybackConfiguration> configs) {
                    int activeMediaCount = 0;
                    for (AudioPlaybackConfiguration cfg : configs) {
                        AudioAttributes attrs = cfg.getAudioAttributes();
                        if (attrs == null) continue;
                        int usage = attrs.getUsage();
                        if (usage == AudioAttributes.USAGE_MEDIA || usage == AudioAttributes.USAGE_GAME) {
                            activeMediaCount++;
                        }
                    }
                    int ownCount = ownSilentTrackPlaying ? 1 : 0;
                    if (activeMediaCount > ownCount) {
                        stopSilentAudioCarrier();
                        releaseWifiLockOnly();
                    }
                }
            };
            am.registerAudioPlaybackCallback(cb, null);
            audioPlaybackCallback = cb;
        } catch (Exception ignored) {
            audioPlaybackCallback = null;
        }
    }

    private void unregisterAudioPlaybackCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        Object cb = audioPlaybackCallback;
        if (cb == null) return;
        audioPlaybackCallback = null;
        try {
            AudioManager am = (AudioManager) getApplicationContext().getSystemService(Context.AUDIO_SERVICE);
            if (am != null) am.unregisterAudioPlaybackCallback((AudioManager.AudioPlaybackCallback) cb);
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
        registerAudioPlaybackCallback();
        registerWifiStateCallback();
        registerInternetStateCallback();
        acquireWifiLockIfNeeded();
        startSilentAudioCarrier();
    }

    private void releaseLocks() {
        stopNativeKeepAliveLoop();
        stopSilentAudioCarrier();
        unregisterAudioPlaybackCallback();
        unregisterInternetStateCallback();
        unregisterWifiStateCallback();
        try { if (cpuWakeLock != null && cpuWakeLock.isHeld()) cpuWakeLock.release(); } catch (Exception ignored) {}
        cpuWakeLock = null;
        releaseWifiLockOnly();
    }
}
