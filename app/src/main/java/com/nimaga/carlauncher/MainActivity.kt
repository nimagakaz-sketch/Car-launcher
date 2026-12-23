package com.nimaga.carlauncher

import android.Manifest
import android.annotation.SuppressLint
import android.app.UiModeManager
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var obdManager: ObdManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var locationManager: LocationManager? = null
    private var lastLocation: Location? = null
    private var pageReady = false
    private var fellBackToLocal = false
    private var remoteLoadCompleted = false

    private val remoteTimeoutRunnable = Runnable {
        if (!remoteLoadCompleted && !fellBackToLocal) {
            fallbackToLocal()
        }
    }

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            lastLocation = location
            pushLocationToWeb(location)
        }

        @Deprecated("Deprecated in API 29")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Disabled for car launcher home screen
            }
        })

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#050507"))
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = true
                allowContentAccess = true
                useWideViewPort = true
                loadWithOverviewMode = true
                mediaPlaybackRequiresUserGesture = false
                cacheMode = WebSettings.LOAD_DEFAULT
            }

            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (url != null && url.startsWith(REMOTE_URL) && !fellBackToLocal) {
                        remoteLoadCompleted = true
                        mainHandler.removeCallbacks(remoteTimeoutRunnable)
                    }
                    pageReady = true
                    MediaListenerService.instance?.let {
                        pushMediaToWeb(it.getCurrentMediaJson())
                    }
                    lastLocation?.let { pushLocationToWeb(it) }
                    pushObdToWeb(obdManager.getStatusJson())
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                    if (request?.isForMainFrame == true && !fellBackToLocal) {
                        fallbackToLocal()
                    }
                }

                override fun onReceivedHttpError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    errorResponse: WebResourceResponse?
                ) {
                    super.onReceivedHttpError(view, request, errorResponse)
                    val code = errorResponse?.statusCode ?: 0
                    if (request?.isForMainFrame == true && code >= 400 && !fellBackToLocal) {
                        fallbackToLocal()
                    }
                }
            }
            webChromeClient = WebChromeClient()
            addJavascriptInterface(LauncherBridge(), "AndroidLauncher")
        }

        setContentView(webView)
        hideSystemBars()

        obdManager = ObdManager(this)
        obdManager.onUpdate = { json ->
            pushObdToWeb(json)
        }

        MediaListenerService.onMediaChanged = { json ->
            pushMediaToWeb(json)
        }

        mainHandler.postDelayed(remoteTimeoutRunnable, REMOTE_TIMEOUT_MS)
        webView.loadUrl(REMOTE_URL)

        ensurePermissions()
        obdManager.startAutoConnect()
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        MediaListenerService.instance?.let {
            pushMediaToWeb(it.getCurrentMediaJson())
        }
        if (obdManager.hasBluetoothPermission()) {
            obdManager.startAutoConnect()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacks(remoteTimeoutRunnable)
        MediaListenerService.onMediaChanged = null
        obdManager.destroy()
        try {
            locationManager?.removeUpdates(locationListener)
        } catch (_: Exception) {
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemBars()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMISSIONS) {
            val fineGranted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            val coarseGranted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            if (fineGranted || coarseGranted) {
                startLocationListening()
            }
            if (obdManager.hasBluetoothPermission()) {
                obdManager.startAutoConnect()
            }
        }
    }

    private fun fallbackToLocal() {
        if (fellBackToLocal) return
        fellBackToLocal = true
        mainHandler.removeCallbacks(remoteTimeoutRunnable)
        mainHandler.post {
            webView.stopLoading()
            webView.loadUrl(LOCAL_URL)
        }
    }

    private fun pushMediaToWeb(json: String) {
        if (!pageReady) return
        val escaped = JSONObject.quote(json)
        mainHandler.post {
            webView.evaluateJavascript(
                "if(window.onMediaUpdate){window.onMediaUpdate(JSON.parse($escaped));}",
                null
            )
        }
    }

    private fun pushLocationToWeb(loc: Location) {
        if (!pageReady) return
        val lat = loc.latitude
        val lon = loc.longitude
        val speedKmh = loc.speed * 3.6f
        val bearing = loc.bearing
        mainHandler.post {
            webView.evaluateJavascript(
                "if(window.onLocationUpdate){window.onLocationUpdate($lat,$lon,$speedKmh,$bearing);}",
                null
            )
        }
    }

    private fun pushObdToWeb(json: String) {
        if (!pageReady) return
        val escaped = JSONObject.quote(json)
        mainHandler.post {
            webView.evaluateJavascript(
                "if(window.onObdUpdate){window.onObdUpdate(JSON.parse($escaped));}",
                null
            )
        }
    }

    private fun ensurePermissions() {
        val needed = mutableListOf<String>()
        val fineGranted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarseGranted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        if (!fineGranted && !coarseGranted) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
            needed.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        } else {
            startLocationListening()
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(
                this, Manifest.permission.BLUETOOTH_CONNECT
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.BLUETOOTH_CONNECT)
        }

        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), REQ_PERMISSIONS)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startLocationListening() {
        try {
            val lm = locationManager ?: (getSystemService(Context.LOCATION_SERVICE) as LocationManager)
                .also { locationManager = it }

            val lastGps = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)
            val lastNet = lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            val best = listOfNotNull(lastGps, lastNet).maxByOrNull { it.time }
            if (best != null) {
                lastLocation = best
                pushLocationToWeb(best)
            }

            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 2000L, 5f, locationListener)
            }
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 5000L, 15f, locationListener)
            }
        } catch (_: Exception) {
        }
    }

    private fun hideSystemBars() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun isNotificationAccessEnabled(): Boolean {
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
            ?: return false
        val expected = ComponentName(this, MediaListenerService::class.java).flattenToString()
        return flat.split(":").any { it.equals(expected, ignoreCase = true) }
    }

    private fun dispatchMediaKeyFallback(keyCode: Int) {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val eventTime = SystemClock.uptimeMillis()
        audioManager.dispatchMediaKeyEvent(
            KeyEvent(eventTime, eventTime, KeyEvent.ACTION_DOWN, keyCode, 0)
        )
        audioManager.dispatchMediaKeyEvent(
            KeyEvent(eventTime, eventTime, KeyEvent.ACTION_UP, keyCode, 0)
        )
    }

    private inner class LauncherBridge {

        private val knownAliases: Map<String, List<String>> = mapOf(
            "яндекс музыка" to listOf("ru.yandex.music", "com.yandex.music"),
            "я.музыка" to listOf("ru.yandex.music", "com.yandex.music"),
            "навигатор" to listOf(
                "ru.yandex.yandexnavi",
                "ru.yandex.yandexmaps",
                "ru.dublgis.dgismobile",
                "com.google.android.apps.maps",
                "com.navitel",
                "com.waze"
            ),
            "spotify" to listOf("com.spotify.music", "com.spotify.lite"),
            "youtube" to listOf("com.google.android.youtube", "app.revanced.android.youtube"),
            "радио" to listOf(
                "com.ts.main.radio",
                "com.tw.radio",
                "com.xyauto.radio",
                "com.navradio.free",
                "com.navradio.pro",
                "com.android.fmradio"
            ),
            "bluetooth" to listOf(
                "com.ts.main.bt",
                "com.tw.bt",
                "com.xyauto.bt",
                "com.android.bluetooth"
            ),
            "музыка" to listOf(
                "com.ts.main.media",
                "com.aimp.player",
                "com.maxmpz.audioplayer",
                "ru.yandex.music",
                "com.yandex.music",
                "ru.vk.music",
                "com.google.android.music"
            ),
            "torque" to listOf("org.prowl.torque", "org.prowl.torquefree"),
            "настройки" to listOf("com.android.settings"),
            "кнопки руля" to listOf(
                "com.ts.main.swc",
                "com.tw.swc",
                "com.xyauto.swc",
                "com.android.settings"
            ),
            "эквалайзер" to listOf(
                "com.ts.main.eq",
                "com.tw.eq",
                "com.xyauto.eq",
                "com.android.musicfx"
            ),
            "hud speed" to listOf("com.hudspeed.app", "ru.hudspeed"),
            "rutube" to listOf("ru.rutube.app"),
            "chrome" to listOf("com.android.chrome"),
            "проводник" to listOf(
                "com.google.android.documentsui",
                "com.android.documentsui",
                "com.estrongs.android.pop",
                "pl.solidexplorer2",
                "com.ts.main.file"
            ),
            "carmate" to listOf("com.carmate.app"),
            "agama" to listOf("com.agama.launcher", "altergames.carlauncher")
        )

        @JavascriptInterface
        fun launch(appNameOrPackage: String): Boolean {
            val query = appNameOrPackage.trim()
            if (query.isEmpty()) return false

            val pm = packageManager

            pm.getLaunchIntentForPackage(query)?.let { intent ->
                return startSafely(intent)
            }

            val lower = query.lowercase(Locale.getDefault())

            for ((key, packages) in knownAliases) {
                if (lower == key || lower.contains(key)) {
                    for (pkg in packages) {
                        pm.getLaunchIntentForPackage(pkg)?.let { intent ->
                            return startSafely(intent)
                        }
                    }
                }
            }

            val apps = queryLaunchableApps(pm)
            val exactMatch = apps.firstOrNull {
                it.label.equals(query, ignoreCase = true) ||
                    it.packageName.equals(query, ignoreCase = true)
            }
            if (exactMatch != null) {
                pm.getLaunchIntentForPackage(exactMatch.packageName)?.let {
                    return startSafely(it)
                }
            }

            val partialMatch = apps.firstOrNull {
                it.label.lowercase(Locale.getDefault()).contains(lower) ||
                    it.packageName.lowercase(Locale.getDefault()).contains(lower)
            }
            if (partialMatch != null) {
                pm.getLaunchIntentForPackage(partialMatch.packageName)?.let {
                    return startSafely(it)
                }
            }

            if (lower.contains("настрой") || lower.contains("setting")) {
                return startSafely(Intent(Settings.ACTION_SETTINGS))
            }

            return false
        }

        @JavascriptInterface
        fun getInstalledApps(): String {
            val array = JSONArray()
            val apps = queryLaunchableApps(packageManager)
            for (app in apps) {
                val obj = JSONObject()
                obj.put("name", app.label)
                obj.put("package", app.packageName)
                array.put(obj)
            }
            return array.toString()
        }

        @JavascriptInterface
        fun mediaPlayPause() {
            val service = MediaListenerService.instance
            if (service != null) {
                service.playPause()
            } else {
                dispatchMediaKeyFallback(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            }
        }

        @JavascriptInterface
        fun mediaNext() {
            val service = MediaListenerService.instance
            if (service != null) {
                service.next()
            } else {
                dispatchMediaKeyFallback(KeyEvent.KEYCODE_MEDIA_NEXT)
            }
        }

        @JavascriptInterface
        fun mediaPrev() {
            val service = MediaListenerService.instance
            if (service != null) {
                service.prev()
            } else {
                dispatchMediaKeyFallback(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            }
        }

        @JavascriptInterface
        fun hasNotificationAccess(): Boolean = isNotificationAccessEnabled()

        @JavascriptInterface
        fun openNotificationAccessSettings() {
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startSafely(intent)
        }

        @JavascriptInterface
        fun getPairedBluetoothDevices(): String = obdManager.getPairedDevicesJson()

        @JavascriptInterface
        fun connectObd(macAddress: String) {
            obdManager.connect(macAddress)
        }

        @JavascriptInterface
        fun disconnectObd() {
            obdManager.disconnect()
        }

        @JavascriptInterface
        fun getObdStatus(): String = obdManager.getStatusJson()

        @JavascriptInterface
        fun isWifiConnected(): Boolean {
            return try {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    val network = cm.activeNetwork ?: return false
                    val caps = cm.getNetworkCapabilities(network) ?: return false
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                } else {
                    @Suppress("DEPRECATION")
                    cm.activeNetworkInfo?.let {
                        it.isConnected && it.type == ConnectivityManager.TYPE_WIFI
                    } ?: false
                }
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        @SuppressLint("MissingPermission")
        fun isBluetoothConnected(): Boolean {
            if (obdManager.isConnected()) return true
            return try {
                val bm = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
                val adapter = bm?.adapter ?: return false
                if (!adapter.isEnabled) return false
                if (!obdManager.hasBluetoothPermission()) return true
                adapter.getProfileConnectionState(BluetoothProfile.A2DP) ==
                    BluetoothProfile.STATE_CONNECTED ||
                    adapter.getProfileConnectionState(BluetoothProfile.HEADSET) ==
                    BluetoothProfile.STATE_CONNECTED
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun isGpsEnabled(): Boolean {
            return try {
                val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
                lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun isSystemNightMode(): Boolean {
            val uiModeManager = getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
            if (uiModeManager?.nightMode == UiModeManager.MODE_NIGHT_YES) {
                return true
            }
            val nightFlag = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            return nightFlag == Configuration.UI_MODE_NIGHT_YES
        }

        private fun startSafely(intent: Intent): Boolean {
            return try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
                true
            } catch (_: Exception) {
                false
            }
        }

        private fun queryLaunchableApps(pm: PackageManager): List<AppEntry> {
            val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val resolveInfos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(
                    mainIntent,
                    PackageManager.ResolveInfoFlags.of(0L)
                )
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(mainIntent, 0)
            }

            return resolveInfos
                .filter { it.activityInfo.packageName != packageName }
                .map {
                    AppEntry(
                        label = it.loadLabel(pm).toString(),
                        packageName = it.activityInfo.packageName
                    )
                }
                .distinctBy { it.packageName }
                .sortedBy { it.label.lowercase(Locale.getDefault()) }
        }
    }

    private data class AppEntry(
        val label: String,
        val packageName: String
    )

    companion object {
        private const val REMOTE_URL =
            "https://nimagakaz-sketch.github.io/Car-launcher/car_launcher.html"
        private const val LOCAL_URL = "file:///android_asset/car_launcher.html"
        private const val REMOTE_TIMEOUT_MS = 3500L
        private const val REQ_PERMISSIONS = 1001
    }
}
