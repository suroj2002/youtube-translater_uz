package uz.aitarjimon.youtube

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.regex.Pattern

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var overlayScript: String = ""

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        overlayScript = assets.open("yt_uz_overlay.js").bufferedReader().use { it.readText() }

        webView = WebView(this)
        setContentView(webView)

        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        settings.databaseEnabled = true
        settings.setSupportMultipleWindows(false)
        // Standard Chrome Mobile UA so Google Sign-In & m.youtube.com work cleanly
        settings.userAgentString =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return false
                // Keep YouTube and Google Account login inside the app shell
                return !(url.startsWith("http://") || url.startsWith("https://"))
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (url != null && url.contains("youtube.com")) {
                    view?.evaluateJavascript(overlayScript, null)
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack() else finish()
            }
        })

        val sharedUrl = extractSharedUrl(intent)
        webView.loadUrl(sharedUrl ?: "https://m.youtube.com")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val sharedUrl = extractSharedUrl(intent)
        if (sharedUrl != null) {
            webView.loadUrl(sharedUrl)
        }
    }

    override fun onPause() {
        // Do NOT call webView.onPause() so background audio keeps playing with screen off!
        super.onPause()
    }

    private fun extractSharedUrl(intent: Intent?): String? {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return null
            val matcher = Pattern.compile("https?://\\S+").matcher(text)
            if (matcher.find()) return matcher.group(0)
        }
        return null
    }

    inner class AndroidBridge {
        private val prefs = getSharedPreferences("uz_ai_dubbing", Context.MODE_PRIVATE)

        @JavascriptInterface
        fun getConfigJson(): String {
            var deviceId = prefs.getString("device_id", null)
            if (deviceId.isNullOrBlank()) {
                deviceId = UUID.randomUUID().toString()
                prefs.edit().putString("device_id", deviceId).apply()
            }
            val serverUrl = prefs.getString("server_url", "http://10.0.2.2:8000") ?: ""
            val accessKey = prefs.getString("access_key", "ADMIN-2026") ?: "ADMIN-2026"
            val voice = prefs.getString("voice", "madina") ?: "madina"
            val enabled = prefs.getBoolean("enabled", true)
            val origVol = prefs.getInt("orig_vol", 10)
            return """{"serverUrl":"${esc(serverUrl)}","accessKey":"${esc(accessKey)}","deviceId":"${esc(deviceId)}","voice":"${esc(voice)}","enabled":$enabled,"origVol":$origVol}"""
        }

        @JavascriptInterface
        fun saveConfig(serverUrl: String, accessKey: String, voice: String, enabled: Boolean, origVol: Int) {
            prefs.edit()
                .putString("server_url", serverUrl.trim().trimEnd('/'))
                .putString("access_key", accessKey.trim())
                .putString("voice", voice.trim())
                .putBoolean("enabled", enabled)
                .putInt("orig_vol", origVol)
                .apply()
        }

        // Native HTTP request bridge so m.youtube.com never hits CORS/mixed-content blocks
        @JavascriptInterface
        fun apiRequest(method: String, fullUrl: String, bodyJson: String, accessKey: String, deviceId: String): String {
            return try {
                val conn = (URL(fullUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = method
                    connectTimeout = 20_000
                    readTimeout = 90_000
                    setRequestProperty("X-Access-Key", accessKey)
                    setRequestProperty("X-Device-Id", deviceId)
                    setRequestProperty("X-Device-Name", "Android-${Build.MODEL}")
                    if (bodyJson.isNotEmpty()) {
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json")
                        outputStream.use { it.write(bodyJson.toByteArray(Charsets.UTF_8)) }
                    }
                }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val respText = stream?.let {
                    BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() }
                } ?: "{}"
                conn.disconnect()
                """{"ok":${code in 200..299},"status":$code,"body":${if (respText.trim().startsWith("{") || respText.trim().startsWith("[")) respText else "\"${esc(respText)}\""}}"""
            } catch (e: Exception) {
                """{"ok":false,"status":0,"error":"${esc(e.message ?: "Tarmoq xatosi")}"}"""
            }
        }

        @JavascriptInterface
        fun setForegroundPlayback(active: Boolean, title: String, status: String) {
            val intent = Intent(this@MainActivity, MediaPlaybackService::class.java)
            if (active) {
                intent.putExtra(MediaPlaybackService.EXTRA_TITLE, title)
                intent.putExtra(MediaPlaybackService.EXTRA_STATUS, status)
                ContextCompat.startForegroundService(this@MainActivity, intent)
            } else {
                intent.action = MediaPlaybackService.ACTION_STOP
                startService(intent)
            }
        }

        @JavascriptInterface
        fun downloadFile(url: String, filename: String) {
            runOnUiThread {
                try {
                    val req = DownloadManager.Request(Uri.parse(url))
                        .setTitle(filename)
                        .setDescription("YouTube UZ — O'zbekcha dublyaj yuklanmoqda")
                        .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                        .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, filename)
                    val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                    dm.enqueue(req)
                    Toast.makeText(this@MainActivity, "Yuklab olish boshlandi: $filename", Toast.LENGTH_LONG).show()
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "Yuklab olishda xato: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }

        private fun esc(s: String): String =
            s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
    }
}
