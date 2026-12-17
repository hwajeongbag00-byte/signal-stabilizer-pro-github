package com.signalstabilizer.pro

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewAssetLoader

class MainActivity : AppCompatActivity() {
    private var webView: WebView? = null
    private lateinit var assetLoader: WebViewAssetLoader
    private var batteryPromptShown = false
    private var activityResumed = false
    private var pendingWebViewRestore = false
    @Volatile
    private var nativeInBackground = false
    @Volatile
    private var nativeNetworkTransport = "unknown"
    private var screenStateReceiver: BroadcastReceiver? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var serviceBound = false
    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            serviceBound = true
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceBound = false
        }
    }

    inner class NativeKeepAliveBridge {
        @JavascriptInterface
        fun isNativeBridgeAvailable(): Boolean = true

        @JavascriptInterface
        fun isAppInBackground(): Boolean = nativeInBackground

        @JavascriptInterface
        fun getNetworkTransport(): String = computeNativeNetworkTransport()

        @JavascriptInterface
        fun reportEngineHeartbeat(running: Boolean) {
            KeepAliveForegroundService.reportJsHeartbeat(running)
        }

        @JavascriptInterface
        fun consumeNativeBackgroundActiveMs(): Long =
            KeepAliveForegroundService.consumeNativeTakeoverActiveMs(applicationContext)

        @JavascriptInterface
        fun isBatteryOptimizationIgnored(): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
            return pm.isIgnoringBatteryOptimizations(packageName)
        }

        @JavascriptInterface
        fun startKeepAlive() {
            runOnUiThread { startKeepAliveService() }
        }

        @JavascriptInterface
        fun stopKeepAlive() {
            runOnUiThread { stopKeepAliveService() }
        }

        @JavascriptInterface
        fun requestBatteryOptimizationExemption() {
            runOnUiThread { promptIgnoreBatteryOptimizationsIfNeeded(force = true) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        KeepAliveForegroundService.reportJsHeartbeat(KeepAliveForegroundService.isDesiredRunning(this))
        registerScreenStateReceiver()
        registerNetworkTransportCallback()

        assetLoader = WebViewAssetLoader.Builder()
            .setDomain("appassets.androidplatform.net")
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        createAndLoadWebView()
        ensurePermissionsAndKeepAliveChain()
    }

    private fun ensurePermissionsAndKeepAliveChain() {
        if (KeepAliveForegroundService.isDesiredRunning(this)) {
            startKeepAliveService()
            bindKeepAliveService()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                1001
            )
        } else {
            webView?.postDelayed({ promptIgnoreBatteryOptimizationsIfNeeded(force = false) }, 600L)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createAndLoadWebView() {
        pendingWebViewRestore = false
        val old = webView
        if (old != null) {
            try {
                (old.parent as? ViewGroup)?.removeView(old)
                old.destroy()
            } catch (_: Exception) {
            }
        }

        val wv = WebView(this)
        webView = wv
        setContentView(wv)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            wv.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, true)
        }

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            cacheMode = WebSettings.LOAD_DEFAULT
            setGeolocationEnabled(false)
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            setNeedInitialFocus(false)
        }

        wv.addJavascriptInterface(NativeKeepAliveBridge(), "AndroidKeepAliveBridge")

        wv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                return assetLoader.shouldInterceptRequest(request.url)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                syncNativeBackgroundState(true)
                syncNativeNetworkTransport(true)
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                runOnUiThread {
                    val oldWv = webView
                    webView = null
                    if (oldWv != null) {
                        try {
                            (oldWv.parent as? ViewGroup)?.removeView(oldWv)
                            oldWv.destroy()
                        } catch (_: Exception) {
                        }
                    }
                    if (!isFinishing && !isDestroyed) {
                        if (activityResumed) {
                            createAndLoadWebView()
                        } else {
                            pendingWebViewRestore = true
                        }
                    }
                }
                return true
            }
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                request?.let { it.grant(it.resources) }
            }
        }

        wv.loadUrl("https://appassets.androidplatform.net/assets/www/index.html")
    }

    override fun onStart() {
        super.onStart()
        if (KeepAliveForegroundService.isDesiredRunning(this)) {
            startKeepAliveService()
            bindKeepAliveService()
        }
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        if (KeepAliveForegroundService.isDesiredRunning(this)) {
            startKeepAliveService()
            bindKeepAliveService()
        }
        if (pendingWebViewRestore || webView == null) {
            createAndLoadWebView()
        } else {
            webView?.let {
                it.onResume()
                it.resumeTimers()
            }
            syncNativeBackgroundState(false)
            syncNativeNetworkTransport(false)
        }
    }

    override fun onPause() {
        activityResumed = false
        syncNativeBackgroundState(false)
        webView?.resumeTimers()
        super.onPause()
    }

    override fun onStop() {
        activityResumed = false
        syncNativeBackgroundState(false)
        webView?.resumeTimers()
        super.onStop()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val isRealPressure =
            (level >= TRIM_MEMORY_RUNNING_LOW && level < TRIM_MEMORY_UI_HIDDEN) ||
                level >= TRIM_MEMORY_BACKGROUND
        if (!isRealPressure) return
        webView?.post {
            if (level >= TRIM_MEMORY_MODERATE || level == TRIM_MEMORY_RUNNING_CRITICAL) {
                try {
                    webView?.clearCache(false)
                } catch (_: Exception) {
                }
            }
            webView?.evaluateJavascript(
                "window.dispatchEvent(new CustomEvent('androidmemorytrim'))",
                null
            )
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001) {
            if (KeepAliveForegroundService.isDesiredRunning(this)) {
                startKeepAliveService()
                bindKeepAliveService()
            }
            webView?.postDelayed({ promptIgnoreBatteryOptimizationsIfNeeded(force = false) }, 350L)
        }
    }

    override fun onDestroy() {
        try {
            networkCallback?.let { cb ->
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                cm?.unregisterNetworkCallback(cb)
            }
        } catch (_: Exception) {
        }
        networkCallback = null
        try {
            screenStateReceiver?.let { unregisterReceiver(it) }
        } catch (_: Exception) {
        }
        screenStateReceiver = null
        if (serviceBound) {
            try {
                unbindService(serviceConnection)
            } catch (_: Exception) {
            }
            serviceBound = false
        }
        webView?.let {
            try {
                it.destroy()
            } catch (_: Exception) {
            }
        }
        webView = null
        super.onDestroy()
    }

    private fun computeNativeNetworkTransport(): String {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return "unknown"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val active = cm.activeNetwork ?: return "none"
                val caps = cm.getNetworkCapabilities(active) ?: return "unknown"
                when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                    else -> "unknown"
                }
            } else {
                @Suppress("DEPRECATION")
                val info = cm.activeNetworkInfo ?: return "none"
                @Suppress("DEPRECATION")
                if (!info.isConnected) return "none"
                @Suppress("DEPRECATION")
                when (info.type) {
                    ConnectivityManager.TYPE_WIFI -> "wifi"
                    ConnectivityManager.TYPE_MOBILE -> "cellular"
                    ConnectivityManager.TYPE_ETHERNET -> "ethernet"
                    else -> "unknown"
                }
            }
        } catch (_: Exception) {
            "unknown"
        }
    }

    private fun syncNativeNetworkTransport(forceDispatch: Boolean) {
        val next = computeNativeNetworkTransport()
        val changed = next != nativeNetworkTransport
        nativeNetworkTransport = next
        val wv = webView ?: return
        if (changed || forceDispatch) {
            val js = "window.dispatchEvent(new CustomEvent('androidnetworktransport',{detail:{transport:'" + next + "'}}))"
            wv.post {
                webView?.evaluateJavascript(js, null)
            }
        }
    }

    private fun registerNetworkTransportCallback() {
        if (networkCallback != null) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        nativeNetworkTransport = computeNativeNetworkTransport()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                syncNativeNetworkTransport(false)
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                syncNativeNetworkTransport(false)
            }

            override fun onLost(network: Network) {
                syncNativeNetworkTransport(false)
            }
        }
        networkCallback = cb
        try {
            cm.registerDefaultNetworkCallback(cb)
        } catch (_: Exception) {
            networkCallback = null
        }
    }

    private fun computeNativeInBackground(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val interactive = pm?.isInteractive ?: true
        val locked = km?.isKeyguardLocked ?: false
        return !activityResumed || !interactive || locked
    }

    private fun syncNativeBackgroundState(forceDispatch: Boolean) {
        val next = computeNativeInBackground()
        val changed = next != nativeInBackground
        nativeInBackground = next
        val wv = webView ?: return
        if (changed || forceDispatch) {
            val js = "window.dispatchEvent(new CustomEvent('androidnativebackground',{detail:{hidden:" + next + "}}))"
            wv.post {
                webView?.evaluateJavascript(js, null)
            }
        }
    }

    private fun registerScreenStateReceiver() {
        if (screenStateReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                syncNativeBackgroundState(false)
            }
        }
        screenStateReceiver = receiver
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        try {
            ContextCompat.registerReceiver(
                this,
                receiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (_: Exception) {
        }
    }

    private fun startKeepAliveService() {
        KeepAliveForegroundService.setDesiredRunning(this, true)
        val intent = Intent(this, KeepAliveForegroundService::class.java).apply {
            action = KeepAliveForegroundService.ACTION_START
        }
        try {
            ContextCompat.startForegroundService(this, intent)
        } catch (_: Exception) {
        }
    }

    private fun bindKeepAliveService() {
        if (serviceBound) return
        val intent = Intent(this, KeepAliveForegroundService::class.java)
        try {
            val flags = Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT
            bindService(intent, serviceConnection, flags)
        } catch (_: Exception) {
        }
    }

    private fun stopKeepAliveService() {
        KeepAliveForegroundService.setDesiredRunning(this, false)
        val intent = Intent(this, KeepAliveForegroundService::class.java).apply {
            action = KeepAliveForegroundService.ACTION_STOP
        }
        try {
            startService(intent)
        } catch (_: Exception) {
        }
    }

    @SuppressLint("BatteryLife")
    private fun promptIgnoreBatteryOptimizationsIfNeeded(force: Boolean = false) {
        if ((!force && batteryPromptShown) || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            try {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
                batteryPromptShown = true
            } catch (_: Exception) {
            }
        }
    }
}
