package uz.aitarjimon.youtube

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.regex.Pattern

class MainActivity : AppCompatActivity() {

    companion object {
        const val DEFAULT_SERVER_URL = "https://universal-ai-dubbing-production.up.railway.app"
        const val DEFAULT_ACCESS_KEY = "ADMIN-2026"
    }

    data class ChunkMeta(val index: Int, val start: Double, val end: Double)
    data class SubSeg(val start: Double, val end: Double, val uz: String)
    data class ChunkResult(val alreadyUzbek: Boolean, val audioUrl: String, val subs: List<SubSeg>)
    data class ClientTranscript(val title: String, val language: String, val snippetsJson: String)
    data class MediaJob(
        val mediaId: String,
        val title: String,
        val isUzbek: Boolean,
        val chunks: List<ChunkMeta>
    )

    private lateinit var rootContainer: FrameLayout
    private lateinit var mainColumn: LinearLayout
    private lateinit var topBar: LinearLayout
    private lateinit var tabYoutubeBtn: Button
    private lateinit var tabSettingsBtn: Button
    private lateinit var topStatusPill: TextView

    private lateinit var contentFrame: FrameLayout
    private lateinit var webView: WebView
    private lateinit var settingsScroll: ScrollView
    private lateinit var fullscreenContainer: FrameLayout

    private lateinit var toggleBtn: Button
    private lateinit var madinaBtn: Button
    private lateinit var sardorBtn: Button
    private lateinit var statusTv: TextView
    private lateinit var serverInput: EditText
    private lateinit var keyInput: EditText

    private var customVideoView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    private val uiHandler = Handler(Looper.getMainLooper())
    private val ioPool = Executors.newCachedThreadPool()
    private var sensorScript: String = ""

    private var serverUrl: String = DEFAULT_SERVER_URL
    private var accessKey: String = DEFAULT_ACCESS_KEY
    private var deviceId: String = ""
    private var voice: String = "madina"
    private var translateEnabled: Boolean = true
    private var origVolPercent: Int = 10
    private var currentMenu: String = "youtube" // "youtube" | "settings"

    private val sessionGen = AtomicInteger(0)
    @Volatile private var activeVideoId: String = ""
    @Volatile private var activeMedia: MediaJob? = null
    @Volatile private var videoAlreadyUzbek: Boolean = false
    @Volatile private var currentChunkIdx: Int = -1
    @Volatile private var initializingMedia: Boolean = false
    @Volatile private var loadingChunk: Boolean = false
    @Volatile private var prefetchedNextIdx: Int = -1
    @Volatile private var playbackSpeed: Float = 1.0f
    @Volatile private var isActivityVisible: Boolean = true
    private val chunkCache = ConcurrentHashMap<String, ChunkResult>()
    private val transcriptCache = ConcurrentHashMap<String, ClientTranscript>()
    private val transcriptLatches = ConcurrentHashMap<String, CountDownLatch>()

    private val prefetchTicker = object : Runnable {
        override fun run() {
            maybeLazyPrefetchNext()
            uiHandler.postDelayed(this, 1000L)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            loadPrefs()
            requestNotificationPermissionIfNeeded()

            sensorScript = assets.open("yt_uz_overlay.js").bufferedReader().use { it.readText() }

            rootContainer = FrameLayout(this).apply {
                setBackgroundColor(Color.WHITE)
            }

            buildTwoMenuLayout()
            setContentView(rootContainer)

            // Configure status bar & insets strictly AFTER setContentView so AppCompat sub-decor is ready
            runCatching {
                WindowCompat.setDecorFitsSystemWindows(window, false)
                WindowInsetsControllerCompat(window, window.decorView).apply {
                    isAppearanceLightStatusBars = true
                    isAppearanceLightNavigationBars = true
                }
                ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { v, insets ->
                    val bars = insets.getInsets(
                        WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                    )
                    if (customVideoView == null) {
                        v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                    } else {
                        v.setPadding(0, 0, 0, 0)
                    }
                    insets
                }
                ViewCompat.requestApplyInsets(rootContainer)
            }

            configureWebView()
        } catch (e: Throwable) {
            val errTv = TextView(this).apply {
                text = "Ilova ishga tushishida xatolik:\n${e.javaClass.simpleName}: ${e.message}"
                setTextColor(Color.RED)
                setPadding(36, 96, 36, 36)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            }
            setContentView(errTv)
            return
        }

        DubAudioHolder.onTrackEnded = {
            val myGen = sessionGen.get()
            val media = activeMedia
            if (translateEnabled && !videoAlreadyUzbek && media != null) {
                val next = currentChunkIdx + 1
                if (next < media.chunks.size) {
                    loadAndPlayChunk(media, next, 0.0, myGen)
                } else {
                    uiHandler.post {
                        updateStatusTexts("✅ Yakunlandi", "✅ Video tarjimasi yakunlandi")
                        stopForegroundService()
                    }
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (customVideoView != null) {
                    customViewCallback?.onCustomViewHidden()
                } else if (currentMenu == "settings") {
                    switchMenu("youtube")
                } else if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    finish()
                }
            }
        })

        uiHandler.post(prefetchTicker)

        val sharedUrl = extractSharedUrl(intent)
        webView.loadUrl(sharedUrl ?: "https://m.youtube.com")
    }

    override fun onStart() {
        super.onStart()
        isActivityVisible = true
        val media = activeMedia
        val idx = currentChunkIdx
        if (translateEnabled && media != null && idx in media.chunks.indices && DubAudioHolder.isPlaying()) {
            val globalSec = media.chunks[idx].start + (DubAudioHolder.currentPositionMs() / 1000.0)
            controlWebVideo("volume", (origVolPercent / 100.0).toString())
            controlWebVideo("playAt", globalSec.toString())
        }
    }

    override fun onStop() {
        isActivityVisible = false
        super.onStop()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacksAndMessages(null)
        stopForegroundService()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val sharedUrl = extractSharedUrl(intent)
        if (sharedUrl != null) {
            switchMenu("youtube")
            webView.loadUrl(sharedUrl)
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }
    }

    private fun loadPrefs() {
        val prefs = getSharedPreferences("uz_ai_dubbing_v3", Context.MODE_PRIVATE)
        var savedDev = prefs.getString("device_id", null)
        if (savedDev.isNullOrBlank()) {
            savedDev = UUID.randomUUID().toString()
            prefs.edit().putString("device_id", savedDev).apply()
        }
        deviceId = savedDev
        val rawSrv = (prefs.getString("server_url", DEFAULT_SERVER_URL) ?: DEFAULT_SERVER_URL).trim().trimEnd('/')
        serverUrl = if (rawSrv.isBlank() || rawSrv.contains("10.0.2.2")) DEFAULT_SERVER_URL else rawSrv
        accessKey = (prefs.getString("access_key", DEFAULT_ACCESS_KEY) ?: DEFAULT_ACCESS_KEY).trim()
        voice = prefs.getString("voice", "madina") ?: "madina"
        translateEnabled = prefs.getBoolean("enabled", true)
        origVolPercent = prefs.getInt("orig_vol", 10)
    }

    private fun savePrefs() {
        getSharedPreferences("uz_ai_dubbing_v3", Context.MODE_PRIVATE).edit()
            .putString("server_url", serverUrl)
            .putString("access_key", accessKey)
            .putString("voice", voice)
            .putBoolean("enabled", translateEnabled)
            .putInt("orig_vol", origVolPercent)
            .apply()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        val s = webView.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        s.builtInZoomControls = false
        s.displayZoomControls = false
        s.mediaPlaybackRequiresUserGesture = false
        s.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        s.userAgentString =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(webView, true)

        webView.addJavascriptInterface(JsSensorBridge(), "AndroidBridge")
        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view == null) {
                    callback?.onCustomViewHidden()
                    return
                }
                if (customVideoView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                customVideoView = view
                customViewCallback = callback
                mainColumn.visibility = View.GONE
                fullscreenContainer.addView(
                    view,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
                fullscreenContainer.visibility = View.VISIBLE
                rootContainer.setBackgroundColor(Color.BLACK)
                rootContainer.setPadding(0, 0, 0, 0)
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                WindowInsetsControllerCompat(window, rootContainer).let { ctrl ->
                    ctrl.hide(WindowInsetsCompat.Type.systemBars())
                    ctrl.systemBarsBehavior =
                        WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            }

            override fun onHideCustomView() {
                val view = customVideoView ?: return
                fullscreenContainer.removeView(view)
                fullscreenContainer.visibility = View.GONE
                customVideoView = null
                customViewCallback?.onCustomViewHidden()
                customViewCallback = null
                mainColumn.visibility = View.VISIBLE
                rootContainer.setBackgroundColor(Color.WHITE)
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                WindowInsetsControllerCompat(window, rootContainer).let { ctrl ->
                    ctrl.show(WindowInsetsCompat.Type.systemBars())
                    ctrl.isAppearanceLightStatusBars = true
                    ctrl.isAppearanceLightNavigationBars = true
                }
                ViewCompat.requestApplyInsets(rootContainer)
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return false
                return !(url.startsWith("http://") || url.startsWith("https://"))
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                injectSensorIfNeeded(url)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                injectSensorIfNeeded(url)
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                injectSensorIfNeeded(url)
            }
        }
    }

    private fun injectSensorIfNeeded(url: String?) {
        if (url != null && url.contains("youtube.com")) {
            webView.evaluateJavascript(sensorScript, null)
        }
    }

    private fun controlWebVideo(cmd: String, argExpr: String = "0") {
        uiHandler.post {
            webView.evaluateJavascript(
                "window.__ytUzControlVideo && window.__ytUzControlVideo('$cmd', $argExpr);",
                null
            )
        }
    }

    // --- UI Helpers ---
    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun roundedBg(fillColor: Int, radiusDp: Int, strokeColor: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fillColor)
            if (strokeColor != 0) setStroke(dp(1), strokeColor)
        }

    private fun gradientBg(c1: Int, c2: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(c1, c2)).apply {
            cornerRadius = dp(radiusDp).toFloat()
        }

    private fun buildTwoMenuLayout() {
        mainColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F8FAFC"))
        }

        // 1. Slim Non-Intrusive Top Bar (YouTube | Live Status | Sozlamalar)
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            elevation = dp(3).toFloat()
        }

        tabYoutubeBtn = Button(this).apply {
            text = "▶ YouTube"
            isAllCaps = false
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(dp(12), 0, dp(12), 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34))
            setOnClickListener {
                if (currentMenu == "youtube" && webView.url?.contains("/watch") == true) {
                    webView.loadUrl("https://m.youtube.com")
                } else {
                    switchMenu("youtube")
                }
            }
        }

        topStatusPill = TextView(this).apply {
            text = if (translateEnabled) "🇺🇿 ON" else "⚪ OFF"
            setTextColor(Color.parseColor("#4F46E5"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(0, dp(30), 1f).apply {
                leftMargin = dp(6)
                rightMargin = dp(6)
            }
            setOnClickListener { switchMenu(if (currentMenu == "youtube") "settings" else "youtube") }
        }

        tabSettingsBtn = Button(this).apply {
            text = "⚙️ Sozlamalar"
            isAllCaps = false
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(dp(12), 0, dp(12), 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34))
            setOnClickListener {
                switchMenu(if (currentMenu == "settings") "youtube" else "settings")
            }
        }

        topBar.addView(tabYoutubeBtn)
        topBar.addView(topStatusPill)
        topBar.addView(tabSettingsBtn)

        val divider = View(this).apply {
            setBackgroundColor(Color.parseColor("#E2E8F0"))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
        }

        mainColumn.addView(
            topBar,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        mainColumn.addView(divider)

        // 2. Content Frame holding View 1 (YouTube) & View 2 (Settings Menu)
        contentFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        webView = WebView(this)
        contentFrame.addView(
            webView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        settingsScroll = buildSettingsMenuView()
        settingsScroll.visibility = View.GONE
        contentFrame.addView(
            settingsScroll,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        mainColumn.addView(contentFrame)
        rootContainer.addView(
            mainColumn,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        // 3. Dedicated Fullscreen Video Container (Completely hides Top Bar!)
        fullscreenContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
        }
        rootContainer.addView(
            fullscreenContainer,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        refreshUiControls()
        switchMenu("youtube")
    }

    private fun buildSettingsMenuView(): ScrollView {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#F4F7FB"))
        }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(28))
        }

        // Main Card: Dubbing Controls
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(Color.WHITE, 18, Color.parseColor("#E2E8F0"))
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        val h1 = TextView(this).apply {
            text = "🇺🇿 O'zbekcha Tarjima Sozlamalari"
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val sub = TextView(this).apply {
            text = "Tarjimani yoqib, ovozni tanlang va YouTube tugmasini bosing — istalgan video avtomatik tarjima qilinadi."
            setTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
            }
        }
        card.addView(h1)
        card.addView(sub)

        toggleBtn = Button(this).apply {
            isAllCaps = false
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                topMargin = dp(14)
            }
            setOnClickListener {
                translateEnabled = !translateEnabled
                savePrefs()
                refreshUiControls()
                if (!translateEnabled) {
                    DubAudioHolder.stop()
                    stopForegroundService()
                    controlWebVideo("volume", "1.0")
                    updateStatusTexts("⚪ OFF", "Tarjima o'chirildi (asl ovoz)")
                } else if (activeVideoId.isNotEmpty() && !videoAlreadyUzbek) {
                    updateStatusTexts("🇺🇿 ON", "Video yoqilganda avtomatik tarjima qiladi")
                    webView.evaluateJavascript(
                        "(function(){var v=document.querySelector('video');if(v&&!v.paused)AndroidBridge.onVideoEvent('play','$activeVideoId',v.currentTime||0,v.playbackRate||1,false);})();",
                        null
                    )
                }
            }
        }
        card.addView(toggleBtn)

        val voiceLbl = TextView(this).apply {
            text = "Dublyaj ovozi:"
            setTextColor(Color.parseColor("#475569"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(14)
            }
        }
        card.addView(voiceLbl)

        val voiceRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)).apply {
                topMargin = dp(6)
            }
        }
        madinaBtn = Button(this).apply {
            text = "👩 Ayol (Madina)"
            isAllCaps = false
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                rightMargin = dp(5)
            }
            setOnClickListener { selectVoice("madina") }
        }
        sardorBtn = Button(this).apply {
            text = "👨 Erkak (Sardor)"
            isAllCaps = false
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                leftMargin = dp(5)
            }
            setOnClickListener { selectVoice("sardor") }
        }
        voiceRow.addView(madinaBtn)
        voiceRow.addView(sardorBtn)
        card.addView(voiceRow)

        val volRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(14)
            }
        }
        val volLbl = TextView(this).apply {
            text = "Asl video ovozi: $origVolPercent%"
            setTextColor(Color.parseColor("#475569"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val seek = SeekBar(this).apply {
            max = 40
            progress = origVolPercent
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    origVolPercent = p
                    volLbl.text = "Asl video ovozi: $p%"
                    if (translateEnabled && !videoAlreadyUzbek && DubAudioHolder.isPlaying()) {
                        controlWebVideo("volume", (p / 100.0).toString())
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) { savePrefs() }
            })
        }
        volRow.addView(volLbl)
        volRow.addView(seek)
        card.addView(volRow)

        statusTv = TextView(this).apply {
            text = "Video yoqilganda avtomatik tarjima qiladi"
            setTextColor(Color.parseColor("#4F46E5"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            }
        }
        card.addView(statusTv)

        val goYtBtn = Button(this).apply {
            text = "▶ YouTube'ga o'tish va ko'rish"
            isAllCaps = false
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            background = gradientBg(Color.parseColor("#FF2442"), Color.parseColor("#FF6B2B"), 12)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                topMargin = dp(14)
            }
            setOnClickListener { switchMenu("youtube") }
        }
        card.addView(goYtBtn)
        wrap.addView(card)

        // Second Card: Export & Server Settings
        val dlCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(Color.WHITE, 18, Color.parseColor("#E2E8F0"))
            setPadding(dp(16), dp(16), dp(16), dp(16))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            }
        }
        val dlTitle = TextView(this).apply {
            text = "⬇️ Ochilgan videoni tarjimasi bilan yuklash"
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
        }
        dlCard.addView(dlTitle)

        val dlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)).apply {
                topMargin = dp(10)
            }
        }
        val dlMp4Btn = Button(this).apply {
            text = "🎬 Video (MP4)"
            isAllCaps = false
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            background = gradientBg(Color.parseColor("#7C3AED"), Color.parseColor("#EC4899"), 11)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                rightMargin = dp(5)
            }
            setOnClickListener { startExportDownload("mp4") }
        }
        val dlMp3Btn = Button(this).apply {
            text = "🎵 Audio (MP3)"
            isAllCaps = false
            setTextColor(Color.parseColor("#0F172A"))
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBg(Color.parseColor("#F1F5F9"), 11, Color.parseColor("#CBD5E1"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                leftMargin = dp(5)
            }
            setOnClickListener { startExportDownload("mp3") }
        }
        dlRow.addView(dlMp4Btn)
        dlRow.addView(dlMp3Btn)
        dlCard.addView(dlRow)

        val srvTitle = TextView(this).apply {
            text = "Server va Kirish kaliti"
            setTextColor(Color.parseColor("#475569"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(16)
            }
        }
        serverInput = EditText(this).apply {
            setText(serverUrl)
            hint = DEFAULT_SERVER_URL
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.parseColor("#0F172A"))
            background = roundedBg(Color.parseColor("#F8FAFC"), 10, Color.parseColor("#CBD5E1"))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
        }
        keyInput = EditText(this).apply {
            setText(accessKey)
            hint = DEFAULT_ACCESS_KEY
            inputType = InputType.TYPE_CLASS_TEXT
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.parseColor("#0F172A"))
            background = roundedBg(Color.parseColor("#F8FAFC"), 10, Color.parseColor("#CBD5E1"))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }
        val saveCfgBtn = Button(this).apply {
            text = "Sozlamalarni saqlash"
            isAllCaps = false
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            background = gradientBg(Color.parseColor("#4F46E5"), Color.parseColor("#06B6D4"), 11)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)).apply {
                topMargin = dp(8)
            }
            setOnClickListener {
                serverUrl = serverInput.text.toString().trim().trimEnd('/').ifBlank { DEFAULT_SERVER_URL }
                accessKey = keyInput.text.toString().trim().ifBlank { DEFAULT_ACCESS_KEY }
                savePrefs()
                Toast.makeText(this@MainActivity, "Saqlandi ✅", Toast.LENGTH_SHORT).show()
            }
        }

        dlCard.addView(srvTitle)
        dlCard.addView(serverInput)
        dlCard.addView(keyInput)
        dlCard.addView(saveCfgBtn)
        wrap.addView(dlCard)

        scroll.addView(wrap)
        return scroll
    }

    private fun switchMenu(menu: String) {
        currentMenu = menu
        if (menu == "settings") {
            webView.visibility = View.GONE
            settingsScroll.visibility = View.VISIBLE
            tabSettingsBtn.background = gradientBg(Color.parseColor("#4F46E5"), Color.parseColor("#06B6D4"), 99)
            tabSettingsBtn.setTextColor(Color.WHITE)
            tabYoutubeBtn.background = roundedBg(Color.parseColor("#F1F5F9"), 99)
            tabYoutubeBtn.setTextColor(Color.parseColor("#0F172A"))
        } else {
            settingsScroll.visibility = View.GONE
            webView.visibility = View.VISIBLE
            tabYoutubeBtn.background = gradientBg(Color.parseColor("#FF2442"), Color.parseColor("#FF6B2B"), 99)
            tabYoutubeBtn.setTextColor(Color.WHITE)
            tabSettingsBtn.background = roundedBg(Color.parseColor("#F1F5F9"), 99)
            tabSettingsBtn.setTextColor(Color.parseColor("#0F172A"))
        }
    }

    private fun selectVoice(newVoice: String) {
        if (voice == newVoice) return
        voice = newVoice
        savePrefs()
        refreshUiControls()
        val media = activeMedia
        val idx = currentChunkIdx
        if (translateEnabled && !videoAlreadyUzbek && media != null && idx in media.chunks.indices) {
            val curOffset = DubAudioHolder.currentPositionMs() / 1000.0
            loadAndPlayChunk(media, idx, curOffset, sessionGen.get())
        }
    }

    private fun updateStatusTexts(topShort: String, fullDetail: String) {
        topStatusPill.text = topShort
        statusTv.text = fullDetail
    }

    private fun refreshUiControls() {
        if (translateEnabled) {
            toggleBtn.text = "✅ O'zbekcha tarjima: YOQILGAN"
            toggleBtn.background = gradientBg(Color.parseColor("#10B981"), Color.parseColor("#059669"), 12)
            topStatusPill.setTextColor(Color.parseColor("#4F46E5"))
            if (!initializingMedia && !loadingChunk && !DubAudioHolder.isPlaying()) {
                topStatusPill.text = "🇺🇿 ON"
            }
        } else {
            toggleBtn.text = "⚪ O'zbekcha tarjima: O'CHIQ"
            toggleBtn.background = gradientBg(Color.parseColor("#FF2442"), Color.parseColor("#FF6B2B"), 12)
            topStatusPill.setTextColor(Color.parseColor("#64748B"))
            topStatusPill.text = "⚪ OFF"
        }

        if (voice == "madina") {
            madinaBtn.background = gradientBg(Color.parseColor("#4F46E5"), Color.parseColor("#06B6D4"), 10)
            madinaBtn.setTextColor(Color.WHITE)
            sardorBtn.background = roundedBg(Color.parseColor("#F1F5F9"), 10, Color.parseColor("#CBD5E1"))
            sardorBtn.setTextColor(Color.parseColor("#0F172A"))
        } else {
            sardorBtn.background = gradientBg(Color.parseColor("#4F46E5"), Color.parseColor("#06B6D4"), 10)
            sardorBtn.setTextColor(Color.WHITE)
            madinaBtn.background = roundedBg(Color.parseColor("#F1F5F9"), 10, Color.parseColor("#CBD5E1"))
            madinaBtn.setTextColor(Color.parseColor("#0F172A"))
        }
    }

    // --- Dubbing Core ---
    private fun resetSessionForVideo(newVid: String) {
        sessionGen.incrementAndGet()
        activeVideoId = newVid
        activeMedia = null
        videoAlreadyUzbek = false
        currentChunkIdx = -1
        initializingMedia = false
        loadingChunk = false
        prefetchedNextIdx = -1
        DubAudioHolder.stop()
        stopForegroundService()
        uiHandler.post {
            refreshUiControls()
            if (translateEnabled) {
                if (newVid.isEmpty()) {
                    updateStatusTexts("🇺🇿 ON", "Videoni tanlang")
                } else {
                    updateStatusTexts("⏳ Tayyor...", "⏳ Video tayyorlanmoqda...")
                }
            }
        }
        controlWebVideo("volume", "1.0")
    }

    private fun apiCallJson(method: String, path: String, payload: JSONObject? = null): JSONObject {
        val conn = (URL("$serverUrl$path").openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 20_000
            readTimeout = 95_000
            setRequestProperty("X-Access-Key", accessKey)
            setRequestProperty("X-Device-Id", deviceId)
            setRequestProperty("X-Device-Name", "Android-${Build.MODEL}")
            if (payload != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            }
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.let {
            BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() }
        } ?: "{}"
        conn.disconnect()
        val json = runCatching { JSONObject(text) }.getOrElse { JSONObject().put("detail", text) }
        if (code !in 200..299) {
            throw RuntimeException(json.optString("detail").ifBlank { "Server xatosi ($code)" })
        }
        return json
    }

    private fun decodeXmlEntities(raw: String): String {
        var s = raw
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&#39;", "'")
        s = Regex("&#(\\d+);").replace(s) { m ->
            val code = m.groupValues[1].toIntOrNull()
            if (code != null) code.toChar().toString() else m.value
        }
        s = Regex("&#x([0-9a-fA-F]+);").replace(s) { m ->
            val code = m.groupValues[1].toIntOrNull(16)
            if (code != null) code.toChar().toString() else m.value
        }
        return s
    }

    private fun parseTimedTextToJsonArray(rawText: String): JSONArray? {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return null

        // 1) JSON3 format
        if (trimmed.startsWith("{")) {
            val out = JSONArray()
            runCatching {
                val root = JSONObject(trimmed)
                val events = root.optJSONArray("events") ?: return@runCatching
                for (i in 0 until events.length()) {
                    val ev = events.optJSONObject(i) ?: continue
                    val segs = ev.optJSONArray("segs") ?: continue
                    val sb = StringBuilder()
                    for (j in 0 until segs.length()) {
                        val seg = segs.optJSONObject(j) ?: continue
                        sb.append(seg.optString("utf8", ""))
                    }
                    val txt = sb.toString().replace(Regex("\\s+"), " ").trim()
                    if (txt.isEmpty()) continue
                    val startSec = ev.optLong("tStartMs", 0L) / 1000.0
                    val durSec = (ev.optLong("dDurationMs", 2000L).coerceAtLeast(100L)) / 1000.0
                    out.put(JSONObject().put("start", startSec).put("duration", durSec).put("text", txt))
                }
            }
            if (out.length() > 0) return out
        }

        // 2) XML srv3 (<p t="1234" d="567">...<s>word</s>...</p>)
        if (trimmed.startsWith("<")) {
            val out = JSONArray()
            val pRegex = Regex("<p\\b([^>]*)>([\\s\\S]*?)</p>", RegexOption.IGNORE_CASE)
            val tAttr = Regex("\\bt=\"(\\d+)\"")
            val dAttr = Regex("\\bd=\"(\\d+)\"")
            val tagStrip = Regex("<[^>]+>")
            val wsCollapse = Regex("\\s+")

            for (m in pRegex.findAll(trimmed)) {
                val attrs = m.groupValues[1]
                val tm = tAttr.find(attrs) ?: continue
                val dm = dAttr.find(attrs)
                val txt = decodeXmlEntities(tagStrip.replace(m.groupValues[2], " "))
                    .replace(wsCollapse, " ").trim()
                if (txt.isEmpty()) continue
                val startSec = (tm.groupValues[1].toLongOrNull() ?: 0L) / 1000.0
                val durSec = (dm?.groupValues?.get(1)?.toLongOrNull() ?: 2000L).coerceAtLeast(100L) / 1000.0
                out.put(JSONObject().put("start", startSec).put("duration", durSec).put("text", txt))
            }
            if (out.length() > 0) return out

            // 3) XML srv1 (<text start="1.23" dur="4.56">...</text>)
            val textRegex = Regex("<text\\b([^>]*)>([\\s\\S]*?)</text>", RegexOption.IGNORE_CASE)
            val sAttr = Regex("\\bstart=\"([0-9.]+)\"")
            val durAttr = Regex("\\bdur=\"([0-9.]+)\"")
            for (m in textRegex.findAll(trimmed)) {
                val attrs = m.groupValues[1]
                val sm = sAttr.find(attrs) ?: continue
                val dm = durAttr.find(attrs)
                val txt = decodeXmlEntities(tagStrip.replace(m.groupValues[2], " "))
                    .replace(wsCollapse, " ").trim()
                if (txt.isEmpty()) continue
                val startSec = sm.groupValues[1].toDoubleOrNull() ?: 0.0
                val durSec = (dm?.groupValues?.get(1)?.toDoubleOrNull() ?: 2.0).coerceAtLeast(0.1)
                out.put(JSONObject().put("start", startSec).put("duration", durSec).put("text", txt))
            }
            if (out.length() > 0) return out
        }
        return null
    }

    private fun fetchYouTubeTranscriptOnPhone(vid: String): ClientTranscript? {
        transcriptCache[vid]?.let { if (it.snippetsJson.startsWith("[")) return it }
        return runCatching {
            val cookies = runCatching { CookieManager.getInstance().getCookie("https://m.youtube.com") }.getOrNull()

            // Step 1: Fetch watch HTML directly from the phone's own IP to get INNERTUBE_API_KEY
            val watchConn = (URL("https://www.youtube.com/watch?v=$vid").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 12_000
                readTimeout = 15_000
                setRequestProperty(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
                )
                setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                if (!cookies.isNullOrBlank()) setRequestProperty("Cookie", cookies)
            }
            val html = BufferedReader(InputStreamReader(watchConn.inputStream, Charsets.UTF_8)).use { it.readText() }
            watchConn.disconnect()

            val apiKey = Regex("\"INNERTUBE_API_KEY\":\"([^\"]+)\"").find(html)?.groupValues?.get(1) ?: return null

            // Step 2: Call official Innertube player endpoint directly from the phone's own IP
            val playerBody = JSONObject()
                .put(
                    "context",
                    JSONObject().put(
                        "client",
                        JSONObject()
                            .put("clientName", "ANDROID")
                            .put("clientVersion", "20.10.38")
                    )
                )
                .put("videoId", vid)

            val playerConn = (URL("https://www.youtube.com/youtubei/v1/player?key=$apiKey").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 12_000
                readTimeout = 15_000
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("User-Agent", "com.google.android.youtube/20.10.38 (Linux; U; Android 14)")
                if (!cookies.isNullOrBlank()) setRequestProperty("Cookie", cookies)
                outputStream.use { it.write(playerBody.toString().toByteArray(Charsets.UTF_8)) }
            }
            val playerJsonStr = BufferedReader(InputStreamReader(playerConn.inputStream, Charsets.UTF_8)).use { it.readText() }
            playerConn.disconnect()

            val pr = JSONObject(playerJsonStr)
            val title = pr.optJSONObject("videoDetails")?.optString("title", "") ?: ""
            val tracks = pr.optJSONObject("captions")
                ?.optJSONObject("playerCaptionsTracklistRenderer")
                ?.optJSONArray("captionTracks") ?: return null
            if (tracks.length() == 0) return null

            // Pick best caption track: en/ru manual -> en/ru auto -> any manual -> first
            var chosen: JSONObject? = null
            for (pass in 0..3) {
                for (i in 0 until tracks.length()) {
                    val t = tracks.optJSONObject(i) ?: continue
                    val lc = t.optString("languageCode", "").lowercase()
                    val isAsr = t.optString("kind", "") == "asr"
                    val isEnRu = lc == "en" || lc.startsWith("en-") || lc == "ru" || lc.startsWith("ru-")
                    val match = when (pass) {
                        0 -> isEnRu && !isAsr
                        1 -> isEnRu
                        2 -> !isAsr
                        else -> true
                    }
                    if (match) {
                        chosen = t
                        break
                    }
                }
                if (chosen != null) break
            }
            val track = chosen ?: return null
            val baseUrl = track.optString("baseUrl", "").trim()
            if (baseUrl.isEmpty()) return null
            val lang = track.optString("languageCode", "")

            // Step 3: Fetch caption track directly from the phone's own IP
            val capConn = (URL(baseUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 12_000
                readTimeout = 15_000
                setRequestProperty("User-Agent", "com.google.android.youtube/20.10.38 (Linux; U; Android 14)")
                if (!cookies.isNullOrBlank()) setRequestProperty("Cookie", cookies)
            }
            val rawCap = BufferedReader(InputStreamReader(capConn.inputStream, Charsets.UTF_8)).use { it.readText() }
            capConn.disconnect()

            val parsedArr = parseTimedTextToJsonArray(rawCap) ?: return null
            if (parsedArr.length() == 0) return null

            val result = ClientTranscript(title, lang, parsedArr.toString())
            transcriptCache[vid] = result
            result
        }.getOrNull()
    }

    private fun requestWebViewTranscript(vid: String): ClientTranscript? {
        transcriptCache[vid]?.let { if (it.snippetsJson.startsWith("[")) return it }
        val latch = CountDownLatch(1)
        transcriptLatches[vid] = latch
        val safeVid = vid.replace("'", "")
        uiHandler.post {
            webView.evaluateJavascript(
                "window.__ytUzFetchTranscript && window.__ytUzFetchTranscript('$safeVid');",
                null
            )
        }
        runCatching { latch.await(4500L, TimeUnit.MILLISECONDS) }
        transcriptLatches.remove(vid)
        return transcriptCache[vid]?.takeIf { it.snippetsJson.startsWith("[") }
    }

    private fun ensureMediaJob(vid: String, myGen: Int): MediaJob? {
        activeMedia?.let { return it }
        uiHandler.post { updateStatusTexts("⏳ Subtitr...", "⏳ YouTube subtitri olinmoqda...") }
        val body = JSONObject().put("url", "https://www.youtube.com/watch?v=$vid")
        val clientSub = fetchYouTubeTranscriptOnPhone(vid) ?: requestWebViewTranscript(vid)
        if (myGen != sessionGen.get()) return null
        if (clientSub != null) {
            runCatching {
                val arr = JSONArray(clientSub.snippetsJson)
                if (arr.length() > 0) {
                    body.put("transcript", arr)
                    if (clientSub.title.isNotBlank()) body.put("title", clientSub.title)
                    if (clientSub.language.isNotBlank()) body.put("language", clientSub.language)
                }
            }
        }
        val res = apiCallJson("POST", "/api/init-url", body)
        if (myGen != sessionGen.get()) return null

        val arr = res.optJSONArray("chunks") ?: JSONArray()
        val list = ArrayList<ChunkMeta>(arr.length())
        for (i in 0 until arr.length()) {
            val c = arr.getJSONObject(i)
            list.add(ChunkMeta(c.getInt("index"), c.getDouble("start"), c.getDouble("end")))
        }
        val job = MediaJob(
            mediaId = res.getString("media_id"),
            title = res.optString("title", "YouTube Video"),
            isUzbek = res.optBoolean("is_uzbek", false),
            chunks = list
        )
        activeMedia = job
        return job
    }

    private fun fetchChunkSync(mediaId: String, chunkIdx: Int, voiceKey: String): ChunkResult {
        val key = "$mediaId:$chunkIdx:$voiceKey"
        chunkCache[key]?.let { return it }

        val body = JSONObject()
            .put("media_id", mediaId)
            .put("chunk_index", chunkIdx)
            .put("voice", voiceKey)
        val res = apiCallJson("POST", "/api/chunk", body)
        if (res.optBoolean("already_uzbek", false)) {
            val uzRes = ChunkResult(true, "", emptyList())
            chunkCache[key] = uzRes
            return uzRes
        }
        val respMediaId = res.optString("media_id", mediaId)
        if (respMediaId != mediaId) {
            throw RuntimeException("Audio moslik xatosi")
        }
        val rawUrl = res.getString("audio_url")
        val fullUrl = if (rawUrl.startsWith("http")) rawUrl else "$serverUrl$rawUrl"

        val result = ChunkResult(false, fullUrl, emptyList())
        chunkCache[key] = result
        return result
    }

    private fun handleUzbekSkip() {
        videoAlreadyUzbek = true
        initializingMedia = false
        loadingChunk = false
        DubAudioHolder.stop()
        stopForegroundService()
        uiHandler.post {
            updateStatusTexts("🇺🇿 Asl o'zbek", "🇺🇿 Video o'zbek tilida — asl ovozda")
            Toast.makeText(this, "🇺🇿 Bu video o'zbek tilida — tarjima shart emas", Toast.LENGTH_SHORT).show()
        }
        controlWebVideo("volume", "1.0")
        if (isActivityVisible) controlWebVideo("playAt", "-1")
    }

    private fun startOrSyncAtVideoTime(vid: String, videoSec: Double, myGen: Int) {
        if (!translateEnabled || videoAlreadyUzbek || vid.isEmpty()) return
        if (initializingMedia || loadingChunk) return

        if (activeMedia == null) {
            initializingMedia = true
            if (isActivityVisible) controlWebVideo("pause")
            uiHandler.post { updateStatusTexts("⏳ Tahlil...", "⏳ Video tahlil qilinmoqda...") }
        }

        ioPool.execute {
            try {
                val job = ensureMediaJob(vid, myGen)
                initializingMedia = false
                if (job == null || myGen != sessionGen.get() || !translateEnabled) return@execute
                if (job.isUzbek) {
                    handleUzbekSkip()
                    return@execute
                }
                val idx = job.chunks.indexOfFirst { videoSec >= it.start && videoSec < it.end }
                    .let { if (it >= 0) it else 0 }
                val offsetSec = (videoSec - job.chunks[idx].start).coerceAtLeast(0.0)

                if (idx != currentChunkIdx || !DubAudioHolder.isPrepared) {
                    loadAndPlayChunk(job, idx, offsetSec, myGen)
                } else {
                    DubAudioHolder.resume((offsetSec * 1000).toInt(), playbackSpeed)
                    controlWebVideo("volume", (origVolPercent / 100.0).toString())
                    uiHandler.post {
                        updateStatusTexts("🔊 ${idx + 1}/${job.chunks.size}", "🎬 Tarjima faol (${idx + 1}/${job.chunks.size})")
                    }
                }
            } catch (e: Exception) {
                initializingMedia = false
                if (myGen == sessionGen.get()) {
                    loadingChunk = false
                    uiHandler.post {
                        updateStatusTexts("⚠️ Xato", "⚠️ ${e.message}")
                        Toast.makeText(this, "Tarjima xatosi: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun loadAndPlayChunk(job: MediaJob, chunkIdx: Int, offsetSec: Double, myGen: Int) {
        if (chunkIdx !in job.chunks.indices || myGen != sessionGen.get() || !translateEnabled) return
        loadingChunk = true
        currentChunkIdx = chunkIdx
        prefetchedNextIdx = -1

        if (isActivityVisible) controlWebVideo("pause")
        uiHandler.post {
            updateStatusTexts("⏳ ${chunkIdx + 1}/${job.chunks.size}", "⏳ ${chunkIdx + 1}/${job.chunks.size}-bo'lak tayyorlanmoqda...")
        }

        ioPool.execute {
            try {
                val data = fetchChunkSync(job.mediaId, chunkIdx, voice)
                if (myGen != sessionGen.get() || !translateEnabled || activeMedia?.mediaId != job.mediaId) {
                    loadingChunk = false
                    return@execute
                }
                if (data.alreadyUzbek) {
                    handleUzbekSkip()
                    return@execute
                }

                val startMs = (offsetSec * 1000.0).toInt().coerceAtLeast(0)
                startForegroundPlaybackService(job.title, "Bo'lak ${chunkIdx + 1}/${job.chunks.size}")

                DubAudioHolder.playUrl(
                    url = data.audioUrl,
                    startOffsetMs = startMs,
                    speed = playbackSpeed,
                    onReady = {
                        if (myGen != sessionGen.get() || !translateEnabled) {
                            DubAudioHolder.stop()
                            loadingChunk = false
                            return@playUrl
                        }
                        loadingChunk = false
                        uiHandler.post {
                            updateStatusTexts("🔊 ${chunkIdx + 1}/${job.chunks.size}", "🎬 Tarjima faol (${chunkIdx + 1}/${job.chunks.size})")
                        }
                        if (isActivityVisible) {
                            val globalTarget = job.chunks[chunkIdx].start + offsetSec
                            controlWebVideo("volume", (origVolPercent / 100.0).toString())
                            controlWebVideo("playAt", globalTarget.toString())
                        }
                    },
                    onError = { msg ->
                        loadingChunk = false
                        uiHandler.post {
                            updateStatusTexts("⚠️ Audio xato", "⚠️ $msg")
                            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                        }
                    }
                )
            } catch (e: Exception) {
                if (myGen == sessionGen.get()) {
                    loadingChunk = false
                    uiHandler.post {
                        updateStatusTexts("⚠️ Xato", "⚠️ ${e.message}")
                        Toast.makeText(this, "Tarjima xatosi: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun maybeLazyPrefetchNext() {
        if (!translateEnabled || videoAlreadyUzbek || !DubAudioHolder.isPlaying()) return
        val media = activeMedia ?: return
        val next = currentChunkIdx + 1
        val posSec = DubAudioHolder.currentPositionMs() / 1000.0
        if (next < media.chunks.size && prefetchedNextIdx != next && posSec >= 20.0) {
            prefetchedNextIdx = next
            val mediaId = media.mediaId
            val voiceSnap = voice
            ioPool.execute {
                runCatching { fetchChunkSync(mediaId, next, voiceSnap) }
            }
        }
    }

    private fun startExportDownload(fmt: String) {
        val vid = activeVideoId
        if (vid.isEmpty()) {
            Toast.makeText(this, "Avval YouTube videoni oching", Toast.LENGTH_SHORT).show()
            return
        }
        val myGen = sessionGen.get()
        updateStatusTexts("⬇️ Eksport...", "⏳ Eksport tayyorlanmoqda...")

        ioPool.execute {
            try {
                val job = ensureMediaJob(vid, myGen) ?: return@execute
                if (job.isUzbek) {
                    handleUzbekSkip()
                    return@execute
                }
                val reqBody = JSONObject()
                    .put("media_id", job.mediaId)
                    .put("voice", voice)
                    .put("format", fmt)
                    .put("expected_url", "https://www.youtube.com/watch?v=$vid")
                var st = apiCallJson("POST", "/api/export", reqBody)
                val expId = st.getString("export_id")

                while (st.optString("status") == "running" && myGen == sessionGen.get()) {
                    val pct = st.optInt("progress", 0)
                    val step = st.optString("step", "")
                    uiHandler.post { updateStatusTexts("⬇️ $pct%", "⬇️ $pct% — $step") }
                    Thread.sleep(2000L)
                    st = apiCallJson("GET", "/api/export/$expId")
                }

                if (myGen != sessionGen.get()) return@execute
                if (st.optString("status") == "done") {
                    val dlPath = st.getString("download_url")
                    val fullUrl = if (dlPath.startsWith("http")) dlPath else "$serverUrl$dlPath"
                    val filename = st.optString("filename", "dublyaj.$fmt")
                    uiHandler.post {
                        enqueueSystemDownload(fullUrl, filename)
                        updateStatusTexts("✅ Yuklandi", "✅ Yuklanmalar papkasiga tushmoqda!")
                    }
                } else {
                    val err = st.optString("error", "Eksport xatosi")
                    uiHandler.post { updateStatusTexts("⚠️ Xato", "⚠️ $err") }
                }
            } catch (e: Exception) {
                uiHandler.post { updateStatusTexts("⚠️ Xato", "⚠️ ${e.message}") }
            }
        }
    }

    private fun enqueueSystemDownload(url: String, filename: String) {
        try {
            val req = DownloadManager.Request(Uri.parse(url))
                .setTitle(filename)
                .setDescription("YouTube UZ AI dublyaj yuklanmoqda")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, filename)
            val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            dm.enqueue(req)
            Toast.makeText(this, "Yuklab olish boshlandi: $filename", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Yuklash xatosi: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun startForegroundPlaybackService(title: String, status: String) {
        val intent = Intent(this, MediaPlaybackService::class.java).apply {
            putExtra(MediaPlaybackService.EXTRA_TITLE, title)
            putExtra(MediaPlaybackService.EXTRA_STATUS, status)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopForegroundService() {
        try {
            val intent = Intent(this, MediaPlaybackService::class.java).apply {
                action = MediaPlaybackService.ACTION_STOP
            }
            startService(intent)
        } catch (_: Exception) {
        }
    }

    private fun extractSharedUrl(intent: Intent?): String? {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return null
            val matcher = Pattern.compile("https?://\\S+").matcher(text)
            if (matcher.find()) return matcher.group(0)
        }
        return null
    }

    inner class JsSensorBridge {
        @JavascriptInterface
        fun onTranscriptReady(videoId: String, title: String, lang: String, snippetsJson: String) {
            if (videoId.isNotEmpty() && snippetsJson.startsWith("[")) {
                transcriptCache[videoId] = ClientTranscript(title, lang, snippetsJson)
            }
            transcriptLatches[videoId]?.countDown()
        }

        @JavascriptInterface
        fun onVideoEvent(event: String, videoId: String, currentTime: Double, rate: Double, paused: Boolean) {
            if (rate > 0.2) playbackSpeed = rate.toFloat()

            if (videoId != activeVideoId) {
                resetSessionForVideo(videoId)
                if (videoId.isNotEmpty() && !paused && translateEnabled) {
                    startOrSyncAtVideoTime(videoId, currentTime, sessionGen.get())
                }
                return
            }

            if (!translateEnabled || videoAlreadyUzbek || videoId.isEmpty()) return

            when (event) {
                "play", "seeked" -> {
                    if (!loadingChunk && !initializingMedia) {
                        startOrSyncAtVideoTime(videoId, currentTime, sessionGen.get())
                    } else {
                        controlWebVideo("pause")
                    }
                }
                "pause" -> {
                    if (isActivityVisible && !loadingChunk && !initializingMedia) {
                        DubAudioHolder.pause()
                        uiHandler.post { updateStatusTexts("⏸ Pauza", "⏸ Pauzada") }
                    }
                }
                "ratechange" -> {
                    DubAudioHolder.setSpeed(playbackSpeed)
                }
                "tick" -> {
                    val media = activeMedia
                    if (media == null) {
                        if (!paused && !initializingMedia && !loadingChunk) {
                            startOrSyncAtVideoTime(videoId, currentTime, sessionGen.get())
                        }
                        return
                    }
                    val idx = currentChunkIdx
                    if (!loadingChunk && idx in media.chunks.indices && DubAudioHolder.isPlaying()) {
                        val dubGlobal = media.chunks[idx].start + (DubAudioHolder.currentPositionMs() / 1000.0)
                        if (kotlin.math.abs(currentTime - dubGlobal) > 1.8) {
                            controlWebVideo("seek", dubGlobal.toString())
                        }
                    } else if (!paused && !loadingChunk && !DubAudioHolder.isPrepared) {
                        startOrSyncAtVideoTime(videoId, currentTime, sessionGen.get())
                    }
                }
            }
        }
    }
}
