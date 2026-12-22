package com.nimaga.carlauncher

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView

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

            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
            addJavascriptInterface(LauncherBridge(), "AndroidLauncher")
            loadUrl("file:///android_asset/car_launcher.html")
        }

        setContentView(webView)
        hideSystemBars()
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemBars()
        }
    }

    private fun hideSystemBars() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private inner class LauncherBridge {

        private val knownAliases: Map<String, List<String>> = mapOf(
            "навигатор" to listOf(
                "ru.yandex.yandexnavi",
                "ru.yandex.yandexmaps",
                "ru.dublgis.dgismobile",
                "com.google.android.apps.maps",
                "com.navitel",
                "com.waze"
            ),
            "яндекс музыка" to listOf("ru.yandex.music", "com.yandex.music"),
            "я.музыка" to listOf("ru.yandex.music", "com.yandex.music"),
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

            // 1. Direct package launch
            pm.getLaunchIntentForPackage(query)?.let { intent ->
                return startSafely(intent)
            }

            val lower = query.lowercase(Locale.getDefault())

            // 2. Known car-head-unit aliases
            for ((key, packages) in knownAliases) {
                if (lower == key || lower.contains(key)) {
                    for (pkg in packages) {
                        pm.getLaunchIntentForPackage(pkg)?.let { intent ->
                            return startSafely(intent)
                        }
                    }
                }
            }

            // 3. Match by installed app label or package name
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

            // 4. Fallback for Settings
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
}
