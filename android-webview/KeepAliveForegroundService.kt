package com.signalstabilizer.pro

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Native OS Foreground Service + Persistent Run Intent + PARTIAL_WAKE_LOCK + Wi-Fi-only WifiLock + Silent AudioTrack + Native 204 Takeover Loop.
 * - Uses specialUse|mediaPlayback on Android 14+ with specialUse fallback (avoids 6-hour dataSync timeout kills).
 * - Acquires WifiLock ONLY when TRANSPORT_WIFI is connected so cellular/SNS traffic has zero modem contention.
 * - Runs an ultra-lightweight native HTTP 204 keep-alive loop if WebView JS timers are frozen or reclaimed by Android LMK while using other apps.
 */
class KeepAliveForegroundService : Service() {
    companion object {
        const val ACTION_START = "com.signalstabilizer.pro.action.START_KEEP_ALIVE"
        const val ACTION_STOP = "com.signalstabilizer.pro.action.STOP_KEEP_ALIVE"
        private const val CHANNEL_ID = "signal_stabilizer_keepalive"
        private const val SERVICE_ID = 7001
        private const val PREFS_NAME = "signal_stabilizer_native_prefs"
        private const val KEY_SHOULD_RUN = "should_run"
        private const val KEY_NATIVE_BG_MS = "native_bg_ms"
        private const val MAX_NATIVE_BG_MS = 6L * 60L * 60L * 1000L

        @Volatile
        var shouldRun: Boolean = true

        @Volatile
        var lastJsHeartbeatElapsedMs: Long = 0L

        @Volatile
        var nativeTakeoverActive: Boolean = false

        @Volatile
        private var activeInstance: KeepAliveForegroundService? = null

        fun isDesiredRunning(context: Context): Boolean {
            return try {
                val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                prefs.getBoolean(KEY_SHOULD_RUN, true)
            } catch (_: Exception) {
                shouldRun
            }
        }

        fun setDesiredRunning(context: Context, running: Boolean) {
            shouldRun = running
            try {
                context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_SHOULD_RUN, running)
                    .apply()
            } catch (_: Exception) {
            }
        }

        fun reportJsHeartbeat(running: Boolean) {
            if (running) {
                lastJsHeartbeatElapsedMs = SystemClock.elapsedRealtime()
                val wasTakeover = nativeTakeoverActive
                nativeTakeoverActive = false
                if (wasTakeover) {
                    activeInstance?.refreshNotificationTakeoverState(false)
                }
            }
        }

        fun consumeNativeTakeoverActiveMs(context: Context): Long {
            return try {
                val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val accrued = prefs.getLong(KEY_NATIVE_BG_MS, 0L).coerceIn(0L, MAX_NATIVE_BG_MS)
                if (accrued > 0L) {
                    prefs.edit().putLong(KEY_NATIVE_BG_MS, 0L).apply()
                }
                accrued
            } catch (_: Exception) {
                0L
            }
        }

        private fun addNativeTakeoverActiveMs(context: Context, deltaMs: Long) {
            if (deltaMs <= 0L) return
            try {
                val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val next = (prefs.getLong(KEY_NATIVE_BG_MS, 0L) + deltaMs).coerceAtMost(MAX_NATIVE_BG_MS)
                prefs.edit().putLong(KEY_NATIVE_BG_MS, next).apply()
            } catch (_: Exception) {
            }
        }
    }

    inner class LocalBinder : Binder() {
        fun getService(): KeepAliveForegroundService = this@KeepAliveForegroundService
    }

    private val binder = LocalBinder()
    private var cpuWakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var silentAudioTrack: AudioTrack? = null
    private var wifiNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private val wifiLockGuard = Any()
    private val nativeLoopRunning = AtomicBoolean(false)
    private var nativeLoopThread: Thread? = null
    private val nativeEdgeUrls = arrayOf(
        "https://www.gstatic.com/generate_204",
        "https://cp.cloudflare.com/generate_204",
        "https://connectivitycheck.gstatic.com/generate_204"
    )
    private val nativeEdgeEwmaMs = longArrayOf(0L, 0L, 0L)
    @Volatile
    private var activeNativeEdgeIdx = 0
    @Volatile
    private var isForegroundPromoted = false
    @Volatile
    private var lastPromotedTakeoverMode = false
    private var cachedLargeIcon: Bitmap? = null

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        shouldRun = isDesiredRunning(this)
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            setDesiredRunning(this, false)
            isForegroundPromoted = false
            releaseLocks()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_START) {
            setDesiredRunning(this, true)
        } else {
            shouldRun = isDesiredRunning(this)
            if (!shouldRun) {
                isForegroundPromoted = false
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
        }

        if (!isForegroundPromoted || lastPromotedTakeoverMode != nativeTakeoverActive) {
            promoteToForeground(nativeTakeoverActive)
        }
        acquireLocks()
        startNativeKeepAliveLoop()
        return START_STICKY
    }

    override fun onTimeout(startId: Int) {
        if (isDesiredRunning(this)) {
            try {
                promoteToForeground(nativeTakeoverActive)
                acquireLocks()
                startNativeKeepAliveLoop()
            } catch (_: Exception) {
                stopSelf(startId)
            }
        } else {
            stopSelf(startId)
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (isDesiredRunning(this)) {
            val restart = Intent(applicationContext, KeepAliveForegroundService::class.java).apply {
                action = ACTION_START
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    applicationContext.startForegroundService(restart)
                } else {
                    applicationContext.startService(restart)
                }
            } catch (_: Exception) {
            }
        }
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
        }
        releaseLocks()
        cachedLargeIcon = null
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "신호 안정화 백그라운드 엔진",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "화면이 꺼지거나 다른 앱을 사용 중일 때도 네트워크 유지 엔진이 중단되지 않도록 보호합니다."
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                }
                mgr.createNotificationChannel(ch)
            }
        }
    }

    private fun resolveSmallIconResId(): Int {
        val statIconId = resources.getIdentifier("ic_stat_signal_stabilizer", "drawable", packageName)
        if (statIconId != 0) return statIconId
        val appIconId = applicationInfo?.icon ?: 0
        if (appIconId != 0) return appIconId
        return android.R.drawable.stat_notify_sync
    }

    private fun resolveLargeIconBitmap(): Bitmap? {
        cachedLargeIcon?.takeIf { !it.isRecycled }?.let { return it }
        val candidates = intArrayOf(
            resources.getIdentifier("ic_signal_stabilizer_large", "drawable", packageName),
            applicationInfo?.icon ?: 0
        )
        for (resId in candidates) {
            if (resId == 0) continue
            try {
                val raw = BitmapFactory.decodeResource(resources, resId) ?: continue
                val scaled = if (raw.width > 192 || raw.height > 192) {
                    Bitmap.createScaledBitmap(raw, 192, 192, true).also {
                        if (it !== raw) raw.recycle()
                    }
                } else {
                    raw
                }
                cachedLargeIcon = scaled
                return scaled
            } catch (_: Exception) {
            }
        }
        return null
    }

    fun refreshNotificationTakeoverState(takeoverMode: Boolean) {
        if (!isForegroundPromoted) return
        lastPromotedTakeoverMode = takeoverMode
        try {
            val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            mgr?.notify(SERVICE_ID, buildServiceNotification(takeoverMode))
        } catch (_: Exception) {
        }
    }

    private fun buildServiceNotification(takeoverMode: Boolean): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        val pendingIntent = PendingIntent.getActivity(this, 0, launchIntent, piFlags)

        val statusText = if (takeoverMode) {
            "타 앱 사용 중 네이티브 백그라운드 유지 가동됨"
        } else {
            "화면 꺼짐·타 앱 전환 무중단 유지 활성화됨"
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(resolveSmallIconResId())
            .setColor(0xFF2563EB.toInt())
            .setContentTitle("신호 안정화기 Pro")
            .setContentText(statusText)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(pendingIntent)

        resolveLargeIconBitmap()?.let { builder.setLargeIcon(it) }
        return builder.build()
    }

    private fun promoteToForeground(takeoverMode: Boolean) {
        val notification = buildServiceNotification(takeoverMode)
        val fgsType = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            else -> 0
        }
        try {
            ServiceCompat.startForeground(this, SERVICE_ID, notification, fgsType)
            isForegroundPromoted = true
            lastPromotedTakeoverMode = takeoverMode
        } catch (_: Exception) {
            val fallbackType = when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                else -> 0
            }
            try {
                ServiceCompat.startForeground(this, SERVICE_ID, notification, fallbackType)
                isForegroundPromoted = true
                lastPromotedTakeoverMode = takeoverMode
            } catch (_: Exception) {
                try {
                    startForeground(SERVICE_ID, notification)
                    isForegroundPromoted = true
                    lastPromotedTakeoverMode = takeoverMode
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun probeEndpointMeasuredMs(urlStr: String): Long {
        var conn: HttpURLConnection? = null
        return try {
            val startNs = SystemClock.elapsedRealtimeNanos()
            val url = URL(urlStr)
            conn = (url.openConnection() as? HttpURLConnection) ?: return -1L
            conn.connectTimeout = 1800
            conn.readTimeout = 1800
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.setRequestProperty("Connection", "keep-alive")
            conn.setRequestProperty("Accept-Encoding", "identity")
            conn.requestMethod = "GET"
            val code = conn.responseCode
            try {
                val stream = if (code >= 400) conn.errorStream else conn.inputStream
                if (stream != null) {
                    val buf = ByteArray(256)
                    while (stream.read(buf) != -1) {
                        // Drain small response body so HTTP keep-alive socket returns cleanly to pool
                    }
                    stream.close()
                }
            } catch (_: Exception) {
            }
            if (code in 200..299) {
                ((SystemClock.elapsedRealtimeNanos() - startNs) / 1_000_000L).coerceAtLeast(1L)
            } else {
                conn.disconnect()
                -1L
            }
        } catch (_: Exception) {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
            -1L
        }
    }

    private fun updateNativeEdgeEwma(idx: Int, measuredMs: Long) {
        if (idx !in nativeEdgeEwmaMs.indices || measuredMs <= 0L) return
        val prev = nativeEdgeEwmaMs[idx]
        nativeEdgeEwmaMs[idx] = if (prev <= 0L) measuredMs else ((prev * 65L + measuredMs * 35L) / 100L)
    }

    private fun selectFastestBackupEdgeIdx(excludeIdx: Int): Int {
        var bestIdx = (excludeIdx + 1) % nativeEdgeUrls.size
        var bestScore = Long.MAX_VALUE
        for (i in nativeEdgeUrls.indices) {
            if (i == excludeIdx) continue
            val ewma = nativeEdgeEwmaMs[i]
            val score = if (ewma > 0L) ewma else 180L
            if (score < bestScore) {
                bestScore = score
                bestIdx = i
            }
        }
        return bestIdx
    }

    private fun startNativeKeepAliveLoop() {
        if (nativeLoopRunning.getAndSet(true)) return
        val thread = Thread {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            } catch (_: Exception) {
            }
            while (nativeLoopRunning.get() && shouldRun) {
                val wifiActive = isWifiActiveTransport()
                val sleepMs = if (wifiActive) 3500L else 7500L
                val tickStart = SystemClock.elapsedRealtime()
                try {
                    Thread.sleep(sleepMs)
                } catch (_: InterruptedException) {
                    break
                }
                if (!nativeLoopRunning.get() || !shouldRun) break

                val nowElapsed = SystemClock.elapsedRealtime()
                val jsHb = lastJsHeartbeatElapsedMs
                val jsSilent = jsHb == 0L || (nowElapsed - jsHb >= 20000L)
                if (jsSilent) {
                    val wasTakeover = nativeTakeoverActive
                    nativeTakeoverActive = true
                    if (!wasTakeover) {
                        lastPromotedTakeoverMode = true
                        try {
                            val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                            mgr?.notify(SERVICE_ID, buildServiceNotification(true))
                        } catch (_: Exception) {
                        }
                    }
                    val primaryIdx = activeNativeEdgeIdx.coerceIn(0, nativeEdgeUrls.lastIndex)
                    val primaryMs = probeEndpointMeasuredMs(nativeEdgeUrls[primaryIdx])
                    if (primaryMs > 0L) {
                        updateNativeEdgeEwma(primaryIdx, primaryMs)
                    }
                    if (primaryMs <= 0L || primaryMs > 450L) {
                        val backupIdx = selectFastestBackupEdgeIdx(primaryIdx)
                        val backupMs = probeEndpointMeasuredMs(nativeEdgeUrls[backupIdx])
                        if (backupMs > 0L) {
                            updateNativeEdgeEwma(backupIdx, backupMs)
                            if (primaryMs <= 0L || backupMs + 15L < primaryMs) {
                                activeNativeEdgeIdx = backupIdx
                            }
                        } else if (primaryMs <= 0L && wifiActive) {
                            val thirdIdx = (0 until nativeEdgeUrls.size).firstOrNull { it != primaryIdx && it != backupIdx } ?: backupIdx
                            val thirdMs = probeEndpointMeasuredMs(nativeEdgeUrls[thirdIdx])
                            if (thirdMs > 0L) {
                                updateNativeEdgeEwma(thirdIdx, thirdMs)
                                activeNativeEdgeIdx = thirdIdx
                            }
                        }
                    }
                    val actualDelta = (SystemClock.elapsedRealtime() - tickStart).coerceIn(1000L, 20000L)
                    addNativeTakeoverActiveMs(applicationContext, actualDelta)
                }
            }
            nativeLoopRunning.set(false)
        }
        thread.name = "SignalKeepAliveNativeLoop"
        thread.isDaemon = true
        nativeLoopThread = thread
        thread.start()
    }

    private fun stopNativeKeepAliveLoop() {
        nativeLoopRunning.set(false)
        try {
            nativeLoopThread?.interrupt()
        } catch (_: Exception) {
        }
        nativeLoopThread = null
    }

    private fun startSilentAudioCarrier() {
        try {
            val existing = silentAudioTrack
            if (existing != null && existing.playState == AudioTrack.PLAYSTATE_PLAYING) return
            stopSilentAudioCarrier()
            val sampleCount = 4000
            val zeros = ShortArray(sampleCount)
            val bufferBytes = sampleCount * 2
            val track = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(8000)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(bufferBytes)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
            } else {
                @Suppress("DEPRECATION")
                AudioTrack(
                    android.media.AudioManager.STREAM_MUSIC,
                    8000,
                    AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferBytes,
                    AudioTrack.MODE_STATIC
                )
            }
            if (track.state == AudioTrack.STATE_INITIALIZED) {
                track.write(zeros, 0, zeros.size)
                track.setLoopPoints(0, sampleCount, -1)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    track.setVolume(0f)
                }
                track.play()
                silentAudioTrack = track
            } else {
                track.release()
            }
        } catch (_: Exception) {
        }
    }

    private fun stopSilentAudioCarrier() {
        try {
            silentAudioTrack?.let {
                try { it.pause() } catch (_: Exception) {}
                try { it.flush() } catch (_: Exception) {}
                try { it.release() } catch (_: Exception) {}
            }
        } catch (_: Exception) {
        }
        silentAudioTrack = null
    }

    private fun isWifiActiveTransport(): Boolean {
        return try {
            val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val active = cm.activeNetwork ?: return false
                val caps = cm.getNetworkCapabilities(active) ?: return false
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            } else {
                @Suppress("DEPRECATION")
                val info = cm.activeNetworkInfo
                @Suppress("DEPRECATION")
                info != null && info.isConnected && info.type == ConnectivityManager.TYPE_WIFI
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun acquireWifiLockIfNeeded() {
        synchronized(wifiLockGuard) {
            if (!shouldRun || !isWifiActiveTransport()) {
                releaseWifiLockOnly()
                return
            }
            try {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                if (wm != null && wifiLock == null) {
                    @Suppress("DEPRECATION")
                    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    wifiLock = wm.createWifiLock(mode, "SignalStabilizerPro::WifiKeepAliveLock").apply {
                        setReferenceCounted(false)
                        acquire()
                    }
                } else if (wifiLock?.isHeld == false) {
                    wifiLock?.acquire()
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun releaseWifiLockOnly() {
        synchronized(wifiLockGuard) {
            try {
                if (wifiLock?.isHeld == true) wifiLock?.release()
            } catch (_: Exception) {
            }
            wifiLock = null
        }
    }

    private fun registerWifiStateCallback() {
        if (wifiNetworkCallback != null) return
        val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                acquireWifiLockIfNeeded()
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                acquireWifiLockIfNeeded()
            }

            override fun onLost(network: Network) {
                acquireWifiLockIfNeeded()
            }
        }
        wifiNetworkCallback = cb
        try {
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            cm.registerNetworkCallback(req, cb)
        } catch (_: Exception) {
            wifiNetworkCallback = null
        }
    }

    private fun unregisterWifiStateCallback() {
        val cb = wifiNetworkCallback ?: return
        wifiNetworkCallback = null
        try {
            val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }

    private fun acquireLocks() {
        try {
            val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm != null && cpuWakeLock == null) {
                cpuWakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "SignalStabilizerPro::CpuKeepAliveLock"
                ).apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } else if (cpuWakeLock?.isHeld == false) {
                cpuWakeLock?.acquire()
            }
        } catch (_: Exception) {
        }

        registerWifiStateCallback()
        acquireWifiLockIfNeeded()
        startSilentAudioCarrier()
    }

    private fun releaseLocks() {
        stopNativeKeepAliveLoop()
        stopSilentAudioCarrier()
        unregisterWifiStateCallback()
        try {
            if (cpuWakeLock?.isHeld == true) cpuWakeLock?.release()
        } catch (_: Exception) {
        }
        cpuWakeLock = null
        releaseWifiLockOnly()
    }
}
