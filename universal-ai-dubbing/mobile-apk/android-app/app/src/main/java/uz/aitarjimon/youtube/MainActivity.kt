package uz.aitarjimon.youtube

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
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
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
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
    data class MediaJob(
        val mediaId: String,
        val title: String,
        val isUzbek: Boolean,
        val chunks: List<ChunkMeta>
    )

    private lateinit var webView: WebView
    private lateinit var fabBtn: Button
    private lateinit var drawerCard: ScrollView
    private lateinit var toggleBtn: Button
    private lateinit var madinaBtn: Button
    private lateinit var sardorBtn: Button
    private lateinit var statusTv: TextView
    private lateinit var subtitleTv: TextView
    private lateinit var serverInput: EditText
    private lateinit var keyInput: EditText

    private val uiHandler = Handler(Looper.getMainLooper())
    private val ioPool = Executors.newCachedThreadPool()
    private var sensorScript: String = ""

    // User preferences (pre-configured with live 24/7 Railway server!)
    private var serverUrl: String = DEFAULT_SERVER_URL
    private var accessKey: String = DEFAULT_ACCESS_KEY
    private var deviceId: String = ""
    private var voice: String = "madina"
    private var translateEnabled: Boolean = true
    private var origVolPercent: Int = 10

    // Per-video strict session state (prevents cross-video audio bleed)
    private val sessionGen = AtomicInteger(0)
    @Volatile private var activeVideoId: String = ""
    @Volatile private var activeMedia: MediaJob? = null
    @Volatile private var videoAlreadyUzbek: Boolean = false
    @Volatile private var currentChunkIdx: Int = -1
    @Volatile private var currentSubs: List<SubSeg> = emptyList()
    @Volatile private var initializingMedia: Boolean = false
    @Volatile private var loadingChunk: Boolean = false
    @Volatile private var prefetchedNextIdx: Int = -1
    @Volatile private var playbackSpeed: Float = 1.0f
    @Volatile private var isActivityVisible: Boolean = true
    private val chunkCache = ConcurrentHashMap<String, ChunkResult>()

    private val subtitleTicker = object : Runnable {
        override fun run() {
            updateLiveSubtitleAndPrefetch()
            uiHandler.postDelayed(this, 250L)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        loadPrefs()
        requestNotificationPermissionIfNeeded()

        sensorScript = assets.open("yt_uz_overlay.js").bufferedReader().use { it.readText() }

        val root = FrameLayout(this)
        webView = WebView(this)
        root.addView(
            webView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        buildNativeOverlayUi(root)
        setContentView(root)

        configureWebView()

        // Seamless chunk auto-advance (works even when screen is completely OFF!)
        DubAudioHolder.onTrackEnded = {
            val myGen = sessionGen.get()
            val media = activeMedia
            if (translateEnabled && !videoAlreadyUzbek && media != null) {
                val next = currentChunkIdx + 1
                if (next < media.chunks.size) {
                    loadAndPlayChunk(media, next, 0.0, myGen)
                } else {
                    uiHandler.post {
                        statusTv.text = "✅ Video tarjimasi yakunlandi"
                        subtitleTv.visibility = View.GONE
                        stopForegroundService()
                    }
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (drawerCard.visibility == View.VISIBLE) {
                    drawerCard.visibility = View.GONE
                } else if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    finish()
                }
            }
        })

        uiHandler.post(subtitleTicker)

        val sharedUrl = extractSharedUrl(intent)
        webView.loadUrl(sharedUrl ?: "https://m.youtube.com")
    }

    override fun onStart() {
        super.onStart()
        isActivityVisible = true
        // Re-align video picture to current dubbing timestamp when unlocking the screen
        val media = activeMedia
        val idx = currentChunkIdx
        if (translateEnabled && media != null && idx in media.chunks.indices && DubAudioHolder.isPlaying()) {
            val globalSec = media.chunks[idx].start + (DubAudioHolder.currentPositionMs() / 1000.0)
            controlWebVideo("volume", (origVolPercent / 100.0).toString())
            controlWebVideo("playAt", globalSec.toString())
        }
    }

    override fun onStop() {
        // Mark screen-off/backgrounded BEFORE WebView fires automatic background pause!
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
        s.mediaPlaybackRequiresUserGesture = false
        s.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        s.userAgentString =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(webView, true)

        webView.addJavascriptInterface(JsSensorBridge(), "AndroidBridge")
        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return false
                return !(url.startsWith("http://") || url.startsWith("https://"))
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

    // --- Native Corner Button, Subtitle Pill & Minimal Control Card ---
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

    private fun buildNativeOverlayUi(root: FrameLayout) {
        // 1. Live Uzbek Subtitle Overlay
        subtitleTv = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = roundedBg(Color.parseColor("#D90F172A"), 12)
            visibility = View.GONE
        }
        root.addView(
            subtitleTv,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = dp(170)
                leftMargin = dp(16)
                rightMargin = dp(16)
            }
        )

        // 2. Floating Corner Button
        fabBtn = Button(this).apply {
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(18), dp(10), dp(18), dp(10))
            elevation = dp(8).toFloat()
            setOnClickListener {
                drawerCard.visibility = if (drawerCard.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        }
        root.addView(
            fabBtn,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(44),
                Gravity.BOTTOM or Gravity.END
            ).apply {
                rightMargin = dp(14)
                bottomMargin = dp(64)
            }
        )

        // 3. Minimal Expandable Corner Drawer (Single Play/Pause stays on YouTube video itself!)
        drawerCard = ScrollView(this).apply {
            background = roundedBg(Color.WHITE, 20, Color.parseColor("#E2E8F0"))
            elevation = dp(14).toFloat()
            visibility = View.GONE
        }

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(16))
        }

        // Header row
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleTv = TextView(this).apply {
            text = "🇺🇿 O'zbekcha AI Tarjima"
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = Button(this).apply {
            text = "✕"
            isAllCaps = false
            setTextColor(Color.parseColor("#0F172A"))
            background = roundedBg(Color.parseColor("#F1F5F9"), 99)
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
            setPadding(0, 0, 0, 0)
            setOnClickListener { drawerCard.visibility = View.GONE }
        }
        header.addView(titleTv)
        header.addView(closeBtn)
        box.addView(header)

        // ON / OFF Switch
        toggleBtn = Button(this).apply {
            isAllCaps = false
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)).apply {
                topMargin = dp(10)
            }
            setOnClickListener {
                translateEnabled = !translateEnabled
                savePrefs()
                refreshOverlayButtons()
                if (!translateEnabled) {
                    DubAudioHolder.stop()
                    stopForegroundService()
                    subtitleTv.visibility = View.GONE
                    controlWebVideo("volume", "1.0")
                    statusTv.text = "Tarjima o'chirildi (asl ovoz)"
                } else if (activeVideoId.isNotEmpty() && !videoAlreadyUzbek) {
                    statusTv.text = "Video yoqilganda avtomatik tarjima qiladi"
                    webView.evaluateJavascript(
                        "(function(){var v=document.querySelector('video');if(v&&!v.paused)AndroidBridge.onVideoEvent('play','$activeVideoId',v.currentTime||0,v.playbackRate||1,false);})();",
                        null
                    )
                }
            }
        }
        box.addView(toggleBtn)

        // Female / Male Voice Row
        val voiceRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)).apply {
                topMargin = dp(8)
            }
        }
        madinaBtn = Button(this).apply {
            text = "👩 Ayol (Madina)"
            isAllCaps = false
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                rightMargin = dp(4)
            }
            setOnClickListener { selectVoice("madina") }
        }
        sardorBtn = Button(this).apply {
            text = "👨 Erkak (Sardor)"
            isAllCaps = false
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                leftMargin = dp(4)
            }
            setOnClickListener { selectVoice("sardor") }
        }
        voiceRow.addView(madinaBtn)
        voiceRow.addView(sardorBtn)
        box.addView(voiceRow)

        // Original Video Volume Slider
        val volRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10)
            }
        }
        val volLbl = TextView(this).apply {
            text = "Asl ovoz: $origVolPercent%"
            setTextColor(Color.parseColor("#475569"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val seek = SeekBar(this).apply {
            max = 40
            progress = origVolPercent
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    origVolPercent = p
                    volLbl.text = "Asl ovoz: $p%"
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
        box.addView(volRow)

        // Status Line
        statusTv = TextView(this).apply {
            text = "Video yoqilganda avtomatik tarjima qiladi"
            setTextColor(Color.parseColor("#4F46E5"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }
        box.addView(statusTv)

        // MP4 / MP3 Download Row
        val dlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)).apply {
                topMargin = dp(10)
            }
        }
        val dlMp4Btn = Button(this).apply {
            text = "🎬 Video (MP4)"
            isAllCaps = false
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            background = gradientBg(Color.parseColor("#7C3AED"), Color.parseColor("#EC4899"), 11)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                rightMargin = dp(4)
            }
            setOnClickListener { startExportDownload("mp4") }
        }
        val dlMp3Btn = Button(this).apply {
            text = "🎵 Audio (MP3)"
            isAllCaps = false
            setTextColor(Color.parseColor("#0F172A"))
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            background = roundedBg(Color.parseColor("#F1F5F9"), 11, Color.parseColor("#CBD5E1"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                leftMargin = dp(4)
            }
            setOnClickListener { startExportDownload("mp3") }
        }
        dlRow.addView(dlMp4Btn)
        dlRow.addView(dlMp3Btn)
        box.addView(dlRow)

        // Collapsible Server Settings
        val settingsToggle = TextView(this).apply {
            text = "⚙️ Server va Kalit sozlamalari ▾"
            setTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(10), 0, dp(4))
        }
        val settingsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        settingsToggle.setOnClickListener {
            settingsBox.visibility = if (settingsBox.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        serverInput = EditText(this).apply {
            setText(serverUrl)
            hint = DEFAULT_SERVER_URL
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(Color.parseColor("#0F172A"))
            background = roundedBg(Color.parseColor("#F8FAFC"), 10, Color.parseColor("#CBD5E1"))
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        keyInput = EditText(this).apply {
            setText(accessKey)
            hint = DEFAULT_ACCESS_KEY
            inputType = InputType.TYPE_CLASS_TEXT
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(Color.parseColor("#0F172A"))
            background = roundedBg(Color.parseColor("#F8FAFC"), 10, Color.parseColor("#CBD5E1"))
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
        }
        val saveCfgBtn = Button(this).apply {
            text = "Saqlash"
            isAllCaps = false
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            background = gradientBg(Color.parseColor("#4F46E5"), Color.parseColor("#06B6D4"), 10)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38)).apply {
                topMargin = dp(6)
            }
            setOnClickListener {
                serverUrl = serverInput.text.toString().trim().trimEnd('/').ifBlank { DEFAULT_SERVER_URL }
                accessKey = keyInput.text.toString().trim().ifBlank { DEFAULT_ACCESS_KEY }
                savePrefs()
                Toast.makeText(this@MainActivity, "Saqlandi ✅", Toast.LENGTH_SHORT).show()
                settingsBox.visibility = View.GONE
            }
        }
        settingsBox.addView(serverInput)
        settingsBox.addView(keyInput)
        settingsBox.addView(saveCfgBtn)

        box.addView(settingsToggle)
        box.addView(settingsBox)
        drawerCard.addView(box)

        root.addView(
            drawerCard,
            FrameLayout.LayoutParams(
                dp(310),
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            ).apply {
                rightMargin = dp(14)
                bottomMargin = dp(116)
            }
        )

        refreshOverlayButtons()
    }

    private fun selectVoice(newVoice: String) {
        if (voice == newVoice) return
        voice = newVoice
        savePrefs()
        refreshOverlayButtons()
        val media = activeMedia
        val idx = currentChunkIdx
        if (translateEnabled && !videoAlreadyUzbek && media != null && idx in media.chunks.indices) {
            val curOffset = DubAudioHolder.currentPositionMs() / 1000.0
            loadAndPlayChunk(media, idx, curOffset, sessionGen.get())
        }
    }

    private fun refreshOverlayButtons() {
        if (translateEnabled) {
            fabBtn.text = "🇺🇿 Tarjima: ON"
            fabBtn.background = gradientBg(Color.parseColor("#4F46E5"), Color.parseColor("#06B6D4"), 99)
            toggleBtn.text = "✅ Tarjima: YOQILGAN"
            toggleBtn.background = gradientBg(Color.parseColor("#10B981"), Color.parseColor("#059669"), 12)
        } else {
            fabBtn.text = "🇺🇿 Tarjima: OFF"
            fabBtn.background = roundedBg(Color.parseColor("#334155"), 99)
            toggleBtn.text = "⚪ Tarjima: O'CHIQ"
            toggleBtn.background = gradientBg(Color.parseColor("#FF2442"), Color.parseColor("#FF6B2B"), 12)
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

    // --- Dubbing Core (Non-blocking Background Threads + Native MediaPlayer) ---
    private fun resetSessionForVideo(newVid: String) {
        sessionGen.incrementAndGet()
        activeVideoId = newVid
        activeMedia = null
        videoAlreadyUzbek = false
        currentChunkIdx = -1
        currentSubs = emptyList()
        initializingMedia = false
        loadingChunk = false
        prefetchedNextIdx = -1
        DubAudioHolder.stop()
        stopForegroundService()
        uiHandler.post {
            subtitleTv.visibility = View.GONE
            refreshOverlayButtons()
            if (translateEnabled) {
                statusTv.text = if (newVid.isEmpty()) "Videoni tanlang" else "⏳ Tayyorlanmoqda..."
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

    private fun ensureMediaJob(vid: String, myGen: Int): MediaJob? {
        activeMedia?.let { return it }
        uiHandler.post { statusTv.text = "⏳ Video tahlil qilinmoqda..." }
        val body = JSONObject().put("url", "https://www.youtube.com/watch?v=$vid")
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

        val trArr = res.optJSONArray("transcript") ?: JSONArray()
        val subs = ArrayList<SubSeg>(trArr.length())
        for (i in 0 until trArr.length()) {
            val s = trArr.getJSONObject(i)
            val uz = s.optString("uz", "").trim()
            if (uz.isNotEmpty()) {
                subs.add(SubSeg(s.optDouble("start", 0.0), s.optDouble("end", 0.0), uz))
            }
        }
        val result = ChunkResult(false, fullUrl, subs)
        chunkCache[key] = result
        return result
    }

    private fun handleUzbekSkip() {
        videoAlreadyUzbek = true
        loadingChunk = false
        DubAudioHolder.stop()
        stopForegroundService()
        uiHandler.post {
            subtitleTv.visibility = View.GONE
            statusTv.text = "🇺🇿 Video o'zbek tilida — asl ovozda"
            Toast.makeText(this, "🇺🇿 Bu video o'zbek tilida — tarjima shart emas", Toast.LENGTH_SHORT).show()
        }
        controlWebVideo("volume", "1.0")
        if (isActivityVisible) controlWebVideo("playAt", "-1")
    }

    private fun startOrSyncAtVideoTime(vid: String, videoSec: Double, myGen: Int) {
        if (!translateEnabled || videoAlreadyUzbek || vid.isEmpty()) return
        if (initializingMedia || loadingChunk) return

        // Acquire media job once per video without duplicate parallel /api/init-url requests
        if (activeMedia == null) {
            initializingMedia = true
            if (isActivityVisible) controlWebVideo("pause")
            uiHandler.post {
                fabBtn.text = "⏳ Yuklanmoqda..."
                statusTv.text = "⏳ Video tahlil qilinmoqda..."
            }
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
                        fabBtn.text = "🔊 Dublyaj ${idx + 1}/${job.chunks.size}"
                        statusTv.text = "🎬 Tarjima faol (${idx + 1}/${job.chunks.size})"
                    }
                }
            } catch (e: Exception) {
                initializingMedia = false
                if (myGen == sessionGen.get()) {
                    loadingChunk = false
                    uiHandler.post {
                        fabBtn.text = "⚠️ Xato (bosing)"
                        statusTv.text = "⚠️ ${e.message}"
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
        currentSubs = emptyList()
        prefetchedNextIdx = -1

        if (isActivityVisible) controlWebVideo("pause")
        uiHandler.post {
            subtitleTv.visibility = View.GONE
            fabBtn.text = "⏳ ${chunkIdx + 1}/${job.chunks.size}..."
            statusTv.text = "⏳ ${chunkIdx + 1}/${job.chunks.size}-bo'lak tayyorlanmoqda..."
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

                currentSubs = data.subs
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
                            fabBtn.text = "🔊 Dublyaj ${chunkIdx + 1}/${job.chunks.size}"
                            statusTv.text = "🎬 Tarjima faol (${chunkIdx + 1}/${job.chunks.size})"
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
                            fabBtn.text = "⚠️ Audio xato"
                            statusTv.text = "⚠️ $msg"
                            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                        }
                    }
                )
            } catch (e: Exception) {
                if (myGen == sessionGen.get()) {
                    loadingChunk = false
                    uiHandler.post {
                        fabBtn.text = "⚠️ Xato (bosing)"
                        statusTv.text = "⚠️ ${e.message}"
                        Toast.makeText(this, "Tarjima xatosi: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun updateLiveSubtitleAndPrefetch() {
        if (!translateEnabled || videoAlreadyUzbek || !DubAudioHolder.isPlaying()) {
            subtitleTv.visibility = View.GONE
            return
        }
        val posSec = DubAudioHolder.currentPositionMs() / 1000.0

        // Live Uzbek subtitle display
        val seg = currentSubs.firstOrNull { posSec >= (it.start - 0.15) && posSec <= (it.end + 0.6) }
        if (seg != null && seg.uz.isNotEmpty() && isActivityVisible) {
            subtitleTv.text = seg.uz
            subtitleTv.visibility = View.VISIBLE
        } else {
            subtitleTv.visibility = View.GONE
        }

        // Token-saving lazy prefetch: ONLY chunk + 1 after 20s played
        val media = activeMedia ?: return
        val next = currentChunkIdx + 1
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
        statusTv.text = "⏳ Eksport tayyorlanmoqda..."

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
                    uiHandler.post { statusTv.text = "⬇️ $pct% — $step" }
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
                        statusTv.text = "✅ Yuklanmalar papkasiga tushmoqda!"
                    }
                } else {
                    val err = st.optString("error", "Eksport xatosi")
                    uiHandler.post { statusTv.text = "⚠️ $err" }
                }
            } catch (e: Exception) {
                uiHandler.post { statusTv.text = "⚠️ ${e.message}" }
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
                        uiHandler.post { statusTv.text = "⏸ Pauzada" }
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
