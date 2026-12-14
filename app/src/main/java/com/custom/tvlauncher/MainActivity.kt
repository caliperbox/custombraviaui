package com.custom.tvlauncher

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Base64
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

private const val VERSION_URL = "https://raw.githubusercontent.com/caliperbox/custombraviaui/main/version.json"
private const val UI_URL = "https://raw.githubusercontent.com/caliperbox/custombraviaui/main/app/src/main/assets/index.html"

private const val TAG = "TvLauncher"
private const val PREFS_NAME = "tv_launcher_prefs"
private const val KEY_CACHED_UI_VERSION = "cached_ui_version"
private const val DEFAULT_UI_VERSION = 5
private const val UI_FILE_NAME = "index.html"
private const val UI_TMP_FILE_NAME = "index.html.tmp"
private const val ASSET_UI_URL = "file:///android_asset/index.html"
private const val MIN_UI_BYTES = 1024
private const val MAX_DOWNLOAD_BYTES = 5 * 1024 * 1024
private const val NET_TIMEOUT_MS = 5000
private const val ICON_SIZE_PX = 96
private const val OTA_CHECK_INTERVAL_MS = 5 * 60 * 1000L

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView

    // Written on the UI thread only, read from any thread (JavaBridge, OTA).
    @Volatile
    private var currentUrl: String = ""

    // Captured once on the UI thread so bridge threads never touch WebView.
    @Volatile
    private var chromiumVersion: String = "unknown"

    @Volatile
    private var uiGeneration: Int = 0

    private val fileLock = Any()
    private val otaCheckInProgress = AtomicBoolean(false)
    private val iconCache = ConcurrentHashMap<String, String>()
    private val mainHandler = Handler(Looper.getMainLooper())

    private val prefs by lazy { getSharedPreferences(PREFS_NAME, MODE_PRIVATE) }

    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "tv-launcher-ota").apply { isDaemon = true }
    }

    private val otaPoll = object : Runnable {
        override fun run() {
            startOtaCheck()
            if (!isFinishing && !isDestroyed) {
                mainHandler.postDelayed(this, OTA_CHECK_INTERVAL_MS)
            }
        }
    }

    // ---------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
        applyImmersiveMode()

        // Heal stale prefs: version says "OTA installed" but the file is gone/corrupt.
        if (!hasOtaUi() && prefs.getInt(KEY_CACHED_UI_VERSION, DEFAULT_UI_VERSION) != DEFAULT_UI_VERSION) {
            prefs.edit().putInt(KEY_CACHED_UI_VERSION, DEFAULT_UI_VERSION).apply()
        }

        webView = WebView(this)
        configureWebView(webView)
        setContentView(
            webView,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        chromiumVersion = resolveChromiumVersion()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Launcher must never exit on Back; let the UI decide what to do.
                webView.evaluateJavascript("window.onTvBack && window.onTvBack()", null)
            }
        })

        // 0ms boot: straight from local storage, no network involved.
        webView.loadUrl(localUiUrl())
        webView.requestFocus()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // Physical Home pressed while already inside the launcher.
        webView.evaluateJavascript("window.onTvHome && window.onTvHome()", null)
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveMode()
        webView.onResume()
        startOtaCheck()
        mainHandler.removeCallbacks(otaPoll)
        mainHandler.postDelayed(otaPoll, OTA_CHECK_INTERVAL_MS)
    }

    override fun onPause() {
        mainHandler.removeCallbacks(otaPoll)
        webView.onPause()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveMode()
    }

    override fun onDestroy() {
        ioExecutor.shutdownNow()
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.removeJavascriptInterface("TvBridge")
        webView.stopLoading()
        webView.destroy()
        super.onDestroy()
    }

    // ---------------------------------------------------------------------
    // Immersive mode
    // ---------------------------------------------------------------------

    @Suppress("DEPRECATION")
    private fun applyImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                )
        }
    }

    // ---------------------------------------------------------------------
    // WebView
    // ---------------------------------------------------------------------

    @Suppress("DEPRECATION")
    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    private fun configureWebView(view: WebView) {
        view.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        view.setBackgroundColor(Color.BLACK)
        view.overScrollMode = View.OVER_SCROLL_NEVER
        view.isVerticalScrollBarEnabled = false
        view.isHorizontalScrollBarEnabled = false
        view.isFocusable = true
        view.isFocusableInTouchMode = true

        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            WebView.setWebContentsDebuggingEnabled(true)
        }

        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true

            // Required on targetSdk 33 to load file:// from filesDir.
            allowFileAccess = true
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            allowContentAccess = false

            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false

            javaScriptCanOpenWindowsAutomatically = false
            mediaPlaybackRequiresUserGesture = false
            setGeolocationEnabled(false)
            cacheMode = WebSettings.LOAD_DEFAULT
        }

        view.webViewClient = object : WebViewClient() {

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                currentUrl = url ?: ""
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                startOtaCheck()
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val target = request?.url?.toString() ?: return true
                // Only local launcher pages may be navigated to in this WebView.
                return !isLocalUrl(target)
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true &&
                    request.url.toString().startsWith("file://${filesDir.absolutePath}/")
                ) {
                    Log.w(TAG, "Cached UI failed to load, falling back to bundled asset")
                    resetCachedUiInternal()
                }
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                Log.w(TAG, "Render process gone, recreating activity")
                runOnUiThread { if (!isFinishing && !isDestroyed) recreate() }
                return true
            }
        }

        view.addJavascriptInterface(TvBridge(), "TvBridge")
    }

    private fun resolveChromiumVersion(): String {
        val packageVersion = try {
            WebView.getCurrentWebViewPackage()?.versionName
        } catch (e: Exception) {
            null
        }
        if (!packageVersion.isNullOrBlank()) return packageVersion

        val ua = webView.settings.userAgentString ?: ""
        return Regex("Chrome/([\\d.]+)").find(ua)?.groupValues?.get(1) ?: "unknown"
    }

    // ---------------------------------------------------------------------
    // Local UI helpers
    // ---------------------------------------------------------------------

    private fun hasOtaUi(): Boolean {
        val file = File(filesDir, UI_FILE_NAME)
        return file.isFile && file.length() > MIN_UI_BYTES
    }

    private fun localUiUrl(): String =
        if (hasOtaUi()) "file://${filesDir.absolutePath}/$UI_FILE_NAME" else ASSET_UI_URL

    private fun isLocalUrl(url: String): Boolean =
        url.startsWith("file:///android_asset/") ||
            url.startsWith("file://${filesDir.absolutePath}/")

    /** Deletes cached UI, resets version, loads the bundled asset. Safe from any thread. */
    private fun resetCachedUiInternal() {
        synchronized(fileLock) {
            uiGeneration++
            File(filesDir, UI_FILE_NAME).delete()
            File(filesDir, UI_TMP_FILE_NAME).delete()
            prefs.edit().putInt(KEY_CACHED_UI_VERSION, DEFAULT_UI_VERSION).commit()
        }
        runOnUiThread {
            if (!isFinishing && !isDestroyed) webView.loadUrl(ASSET_UI_URL)
        }
    }

    // ---------------------------------------------------------------------
    // OTA updater
    // ---------------------------------------------------------------------

    private fun startOtaCheck() {
        if (!otaCheckInProgress.compareAndSet(false, true)) return
        try {
            ioExecutor.execute {
                try {
                    runOtaCheck()
                } finally {
                    otaCheckInProgress.set(false)
                }
            }
        } catch (e: RejectedExecutionException) {
            otaCheckInProgress.set(false)
            Log.w(TAG, "OTA executor rejected task", e)
        }
    }

    private fun runOtaCheck() {
        try {
            if (VERSION_URL.contains('<') || UI_URL.contains('<')) {
                Log.i(TAG, "OTA URLs not configured, skipping")
                return
            }

            val generation = uiGeneration

            val versionBytes = httpGetBytes(
                "$VERSION_URL?t=${System.currentTimeMillis()}",
                64 * 1024
            ) ?: return
            val versionJson = JSONObject(String(versionBytes, Charsets.UTF_8))
            val remoteVersion = versionJson.optInt("version", -1)
            if (remoteVersion < 0) return

            val cachedVersion = prefs.getInt(KEY_CACHED_UI_VERSION, DEFAULT_UI_VERSION)
            if (remoteVersion <= cachedVersion) return

            val htmlBytes = httpGetBytes(
                "$UI_URL?t=${System.currentTimeMillis()}",
                MAX_DOWNLOAD_BYTES
            ) ?: return
            val html = String(htmlBytes, Charsets.UTF_8)
            if (htmlBytes.size <= MIN_UI_BYTES || !html.contains("</html>", ignoreCase = true)) {
                Log.w(TAG, "Downloaded UI failed validation, discarding")
                return
            }

            synchronized(fileLock) {
                // A reset happened while we were downloading: drop this update.
                if (generation != uiGeneration || ioExecutor.isShutdown) return

                val tmp = File(filesDir, UI_TMP_FILE_NAME)
                val dest = File(filesDir, UI_FILE_NAME)

                FileOutputStream(tmp).use { out ->
                    out.write(htmlBytes)
                    out.flush()
                    out.fd.sync()
                }

                if (!tmp.renameTo(dest)) {
                    dest.delete()
                    if (!tmp.renameTo(dest)) {
                        tmp.delete()
                        Log.w(TAG, "Failed to install downloaded UI")
                        return
                    }
                }

                prefs.edit().putInt(KEY_CACHED_UI_VERSION, remoteVersion).commit()
            }

            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    Log.i(TAG, "Applying downloaded UI version $remoteVersion")
                    webView.loadUrl(localUiUrl())
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "OTA check failed", e)
        }
    }

    private fun httpGetBytes(urlString: String, maxBytes: Int): ByteArray? {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
                useCaches = false
                connectTimeout = NET_TIMEOUT_MS
                readTimeout = NET_TIMEOUT_MS
                requestMethod = "GET"
                instanceFollowRedirects = true
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("Pragma", "no-cache")
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null

            val out = ByteArrayOutputStream(16 * 1024)
            val buffer = ByteArray(8192)
            var total = 0
            conn.inputStream.use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > maxBytes) return null
                    out.write(buffer, 0, read)
                }
            }
            return out.toByteArray()
        } finally {
            conn?.disconnect()
        }
    }

    // ---------------------------------------------------------------------
    // JavaScript bridge
    // ---------------------------------------------------------------------

    inner class TvBridge {

        private fun isTrustedPage(): Boolean {
            val url = currentUrl
            return url.startsWith("file:///android_asset/") ||
                url.startsWith("file://${filesDir.absolutePath}/")
        }

        @JavascriptInterface
        fun getInstalledApps(): String {
            if (!isTrustedPage()) return "[]"
            return try {
                buildInstalledAppsJson()
            } catch (e: Exception) {
                Log.w(TAG, "getInstalledApps failed", e)
                "[]"
            }
        }

        @JavascriptInterface
        fun launchApp(packageName: String) {
            if (!isTrustedPage()) return
            runOnUiThread {
                try {
                    val intent = packageManager.getLeanbackLaunchIntentForPackage(packageName)
                        ?: packageManager.getLaunchIntentForPackage(packageName)
                    if (intent != null) {
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(intent)
                    } else {
                        Log.w(TAG, "No launch intent for $packageName")
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "launchApp failed for $packageName", e)
                }
            }
        }

        @JavascriptInterface
        fun openSystemSettings() {
            if (!isTrustedPage()) return
            runOnUiThread {
                try {
                    startActivity(
                        Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                } catch (e: ActivityNotFoundException) {
                    Log.w(TAG, "Settings activity not found", e)
                } catch (e: Exception) {
                    Log.w(TAG, "openSystemSettings failed", e)
                }
            }
        }

        @JavascriptInterface
        fun getUiInfo(): String {
            if (!isTrustedPage()) return "{}"
            val usingOta = hasOtaUi()
            val version = if (usingOta) {
                prefs.getInt(KEY_CACHED_UI_VERSION, DEFAULT_UI_VERSION)
            } else {
                DEFAULT_UI_VERSION
            }
            return JSONObject().apply {
                put("version", version)
                put("chromiumVersion", chromiumVersion)
                put("source", if (usingOta) "ota_cache" else "bundled_asset")
            }.toString()
        }

        @JavascriptInterface
        fun reloadLauncher() {
            if (!isTrustedPage()) return
            runOnUiThread {
                if (!isFinishing && !isDestroyed) webView.loadUrl(localUiUrl())
            }
        }

        @JavascriptInterface
        fun resetCachedUi() {
            if (!isTrustedPage()) return
            resetCachedUiInternal()
        }
    }

    private fun buildInstalledAppsJson(): String {
        val pm = packageManager

        val tvIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)

        val tvResults: List<ResolveInfo> = pm.queryIntentActivities(tvIntent, 0)
        val launcherResults: List<ResolveInfo> = pm.queryIntentActivities(launcherIntent, 0)

        val tvPackages = HashSet<String>()
        for (info in tvResults) tvPackages.add(info.activityInfo.packageName)

        class Entry(val label: String, val pkg: String, val info: ResolveInfo)

        val seen = HashSet<String>()
        val entries = ArrayList<Entry>()
        // TV results first so the leanback activity wins when both exist.
        for (info in tvResults + launcherResults) {
            val pkg = info.activityInfo.packageName
            if (pkg == packageName) continue
            if (!seen.add(pkg)) continue
            val label = try {
                info.loadLabel(pm)?.toString()?.takeIf { it.isNotBlank() } ?: pkg
            } catch (e: Exception) {
                pkg
            }
            entries.add(Entry(label, pkg, info))
        }

        entries.sortWith { a, b -> String.CASE_INSENSITIVE_ORDER.compare(a.label, b.label) }

        val array = JSONArray()
        for (entry in entries) {
            val icon = iconCache.getOrPut(entry.pkg) { renderIconBase64(entry.info) }
            array.put(
                JSONObject().apply {
                    put("name", entry.label)
                    put("packageName", entry.pkg)
                    put("icon", icon)
                    put("isTvApp", tvPackages.contains(entry.pkg))
                }
            )
        }
        return array.toString()
    }

    private fun renderIconBase64(info: ResolveInfo): String {
        var bitmap: Bitmap? = null
        return try {
            val drawable = try {
                info.loadIcon(packageManager)
            } catch (e: Exception) {
                packageManager.defaultActivityIcon
            }
            bitmap = Bitmap.createBitmap(ICON_SIZE_PX, ICON_SIZE_PX, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, ICON_SIZE_PX, ICON_SIZE_PX)
            drawable.draw(canvas)

            val stream = ByteArrayOutputStream(8 * 1024)
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
            "data:image/png;base64," + Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)
        } catch (e: Exception) {
            Log.w(TAG, "Icon render failed for ${info.activityInfo.packageName}", e)
            ""
        } finally {
            bitmap?.recycle()
        }
    }
}