package com.ironlog.scale

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.edit
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebViewAssetLoader
import com.google.android.gms.auth.api.identity.Identity
import com.ironlog.scale.data.Store
import com.ironlog.scale.drive.IronLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Iron Log itself: the web app from the repository root, bundled into the APK and shown in a WebView.
 * The page talks to Android through window.Android (backups, files, Drive sign-in, the scale), and the
 * app hands scale weigh-ins to the page through window.__scale.
 */
class MainActivity : ComponentActivity() {
    private lateinit var web: WebView
    private lateinit var store: Store
    private var pageReady = false
    private val prefs by lazy { getSharedPreferences("ironlog-app", MODE_PRIVATE) }

    private val loader by lazy {
        WebViewAssetLoader.Builder().addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this)).build()
    }

    // ---------------------------------------------------------------- activity results

    private var pendingSave: String? = null
    private val saveFile = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val text = pendingSave
        pendingSave = null
        val ok = uri != null && text != null && write(uri, text)
        js("window.__saved&&window.__saved($ok)")
    }

    private val pickBackup = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
            prefs.edit { putString("autoBackup", uri.toString()) }
        }
        js("window.__linked&&window.__linked(${uri != null})")
    }

    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private val chooseFile = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        fileCallback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(r.resultCode, r.data))
        fileCallback = null
    }

    private val driveConsent = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        val token = runCatching {
            Identity.getAuthorizationClient(this).getAuthorizationResultFromIntent(r.data).accessToken
        }.getOrNull()
        giveToken(token)
    }

    // ---------------------------------------------------------------- setup

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        store = Store(this)
        web = WebView(this).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundColor(android.graphics.Color.BLACK)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            addJavascriptInterface(Bridge(), "Android")
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                    loader.shouldInterceptRequest(request.url)

                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val url = request.url
                    if (url.host == HOST) return false
                    // Links to other sites open in the browser.
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, url)) }
                    return true
                }

                override fun onPageFinished(view: WebView, url: String) {
                    pageReady = true
                    deliverScale()
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                    fileCallback?.onReceiveValue(null)
                    fileCallback = callback
                    return try {
                        chooseFile.launch(params.createIntent())
                        true
                    } catch (e: ActivityNotFoundException) {
                        fileCallback = null
                        false
                    }
                }
            }
        }
        // Keep the page clear of the status and navigation bars.
        ViewCompat.setOnApplyWindowInsetsListener(web) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.updatePadding(top = bars.top, bottom = bars.bottom)
            insets
        }
        setContentView(web)
        if (savedInstanceState != null) web.restoreState(savedInstanceState)
        if (web.url == null) web.loadUrl(START)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("!!(window.__back&&window.__back())") { handled ->
                    if (handled != "true") finish()
                }
            }
        })
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    override fun onResume() {
        super.onResume()
        deliverScale()
    }

    private fun js(code: String) = runOnUiThread { web.evaluateJavascript(code, null) }

    private fun write(uri: Uri, text: String): Boolean = runCatching {
        contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.toByteArray()) }
    }.isSuccess

    /** Hands finished scale weigh-ins to Iron Log. They stay queued until Iron Log says it saved them. */
    private var delivering = false
    private fun deliverScale(attempt: Int = 0) {
        if (!pageReady || delivering) return
        val queue = store.webQueue()
        if (queue.isEmpty()) return
        delivering = true
        val arr = JSONArray().also { a -> queue.forEach { a.put(it) } }
        web.evaluateJavascript("window.__scale?window.__scale($arr):-1") { result ->
            delivering = false
            val n = result?.toIntOrNull() ?: -1
            if (n > 0) store.dropWeb(n)
            // The page loads its data a moment after it appears; try again shortly.
            else if (attempt < 20) web.postDelayed({ deliverScale(attempt + 1) }, 500)
        }
    }

    // ---------------------------------------------------------------- Drive token

    private var lastToken: String? = null
    private var lastTokenAt = 0L

    private fun giveToken(token: String?) {
        if (token != null) {
            lastToken = token
            lastTokenAt = System.currentTimeMillis()
        }
        val t = token?.let { JSONObject.quote(it) } ?: "null"
        js("window.__gtok&&window.__gtok($t,3300)")
    }

    private fun driveToken(interactive: Boolean) = lifecycleScope.launch {
        try {
            // Iron Log only asks again inside the hour when Google turned the last token down, so drop it.
            val stale = lastToken
            if (stale != null && System.currentTimeMillis() - lastTokenAt < 50 * 60_000L) {
                withContext(Dispatchers.IO) { IronLog.clearToken(this@MainActivity, stale) }
                lastToken = null
            }
            when (val a = IronLog.authorize(this@MainActivity)) {
                is IronLog.Auth.Token -> giveToken(a.token)
                is IronLog.Auth.NeedsConsent ->
                    if (interactive) driveConsent.launch(IntentSenderRequest.Builder(a.intent.intentSender).build())
                    else giveToken(null)
            }
        } catch (e: Exception) {
            giveToken(null)
        }
    }

    // ---------------------------------------------------------------- window.Android

    inner class Bridge {
        /** Data from an older copy of the app to migrate. This app starts fresh, so there is none. */
        @JavascriptInterface fun old(): String? = null

        @JavascriptInterface fun save(filename: String, data: String) = runOnUiThread {
            pendingSave = data
            saveFile.launch(filename)
        }

        @JavascriptInterface fun hasAuto(): Boolean = prefs.getString("autoBackup", null) != null

        @JavascriptInterface fun pickBackup(name: String) = runOnUiThread { pickBackup.launch(name) }

        @JavascriptInterface fun stopAuto() {
            prefs.getString("autoBackup", null)?.let { u ->
                runCatching {
                    contentResolver.releasePersistableUriPermission(Uri.parse(u),
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                }
            }
            prefs.edit { remove("autoBackup") }
        }

        @JavascriptInterface fun autoBackup(text: String) {
            val u = prefs.getString("autoBackup", null) ?: return
            lifecycleScope.launch {
                val ok = withContext(Dispatchers.IO) { write(Uri.parse(u), text) }
                js("window.__backup&&window.__backup($ok)")
            }
        }

        @JavascriptInterface fun driveToken(interactive: Boolean) = runOnUiThread { this@MainActivity.driveToken(interactive) }

        @JavascriptInterface fun openScale() = runOnUiThread {
            startActivity(Intent(this@MainActivity, ScaleActivity::class.java))
        }
    }

    companion object {
        const val HOST = "appassets.androidplatform.net"
        const val START = "https://$HOST/assets/web/index.html"
    }
}
