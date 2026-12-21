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
import androidx.activity.viewModels
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.ironlog.scale.ble.Phase
import com.ironlog.scale.ui.MainViewModel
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
    private val vm: MainViewModel by viewModels()

    private val blePermissions: Array<String>
        get() = if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun hasBle() = blePermissions.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }

    private val bleLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (hasBle()) vm.scale.start()
        pushScale()
    }

    private val enableBluetooth = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (hasBle()) vm.scale.start()
    }

    private val hcLauncher = registerForActivityResult(PermissionController.createRequestPermissionResultContract()) {
        lifecycleScope.launch { vm.refreshHealth(); vm.syncAll(); pushScale() }
    }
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
        val result = runCatching { Identity.getAuthorizationClient(this).getAuthorizationResultFromIntent(r.data) }
        val token = result.getOrNull()?.accessToken
        if (token != null) giveToken(token)
        else giveToken(null, result.exceptionOrNull()?.let(::reason) ?: "Google sign-in was cancelled. Tap the button to try again.")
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
                    lastPushed = ""
                    pushScale()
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
        // A WebView ignores its own padding, so it sits in a frame that keeps it clear of the
        // status bar, the camera cut-out, the navigation bar and the keyboard.
        val frame = android.widget.FrameLayout(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            addView(web, android.widget.FrameLayout.LayoutParams(-1, -1))
        }
        ViewCompat.setOnApplyWindowInsetsListener(frame) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            v.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        setContentView(frame)
        if (savedInstanceState != null) web.restoreState(savedInstanceState)
        if (web.url == null) web.loadUrl(START)

        // Live scale state goes to the Weight tab; finished weigh-ins go into Iron Log.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { vm.scale.state.collect { pushScale() } }
                launch { vm.ui.collect { pushScale(); deliverScale() } }
            }
        }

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
        // The scale is listened for whenever Iron Log is open, so stepping on it is all it takes.
        if (hasBle() && !store.scalePaused) vm.scale.start()
        vm.refresh()
        lifecycleScope.launch { vm.refreshHealth() }
        deliverScale()
    }

    override fun onPause() {
        super.onPause()
        vm.scale.stop()
    }

    private fun scaleJson(): String {
        val st = vm.scale.state.value
        val ui = vm.ui.value
        val live = st.live?.takeIf { it.weightKg > 0 }
        val on = hasBle() && st.error == null && !store.scalePaused
        val status = when {
            !hasBle() -> "Weigh in right here: turn on the scale and allow Nearby devices."
            st.error != null -> st.error
            st.phase == Phase.CONNECTING -> "Connecting to the scale…"
            st.phase == Phase.CONNECTED && live?.stable != true -> "Connected. Stay on the scale until it finishes."
            ui.boundMac == null -> "Step on the scale to pair it."
            live != null && !live.stable -> "Measuring… stand still, barefoot for body fat."
            live != null && live.stable && ui.latest != null && System.currentTimeMillis() - ui.latest.timeMs < 60_000 ->
                "Saved." + if (ui.latest.fatPct != null) " Body fat ${"%.1f".format(ui.latest.fatPct)} %." else
                    if (ui.heightCm > 0) " No body fat this time: stand barefoot on the metal pads." else ""
            st.phase == Phase.SCANNING -> "Step on the scale."
            store.scalePaused -> "Bluetooth is off for the scale. Tap Connect to weigh in."
            else -> "The scale is paused."
        }
        val hc = when {
            ui.hcStatus != HealthConnectClient.SDK_AVAILABLE -> "none"
            !ui.hcGranted -> "ask"
            else -> "ok"
        }
        return JSONObject()
            .put("on", on)
            .put("paired", ui.boundMac != null)
            .put("kg", live?.weightKg ?: 0.0)
            .put("stable", live?.stable == true)
            .put("status", status)
            .put("profile", if (ui.heightCm > 0) JSONObject().put("h", ui.heightCm).put("y", ui.birthYear).put("male", ui.male) else JSONObject.NULL)
            .put("hc", hc)
            .put("hcMsg", if (ui.saveToHc && hc == "ok") ui.hcMsg else "")
            .put("ask", st.error?.contains("off") == true)
            .put("mac", ui.boundMac ?: "")
            .put("saveHc", ui.saveToHc)
            .put("bt", JSONObject()
                .put("perm", hasBle())
                .put("radio", adapterOn())
                .put("paused", store.scalePaused)
                .put("phase", st.phase.name.lowercase())
                .put("seen", st.lastSeenMs / 5000 * 5000)
                .put("type", (st.live?.family?.name ?: store.boundFamily)?.let(::familyName) ?: "")
                .put("others", JSONArray(st.otherScales.toList())))
            .toString()
    }

    private fun adapterOn() = runCatching {
        (getSystemService(BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager).adapter?.isEnabled == true
    }.getOrDefault(false)

    private fun familyName(f: String) = when (f) {
        "BROADCAST_V1", "BROADCAST_V2" -> "Broadcast (no pairing needed)"
        "OKOK_V10", "OKOK_V11" -> "OKOK, connects"
        "OKOK_CLOUD" -> "OKOK Cloud scale"
        else -> f
    }

    private var lastPushed = ""
    private fun pushScale() {
        if (!pageReady) return
        val j = scaleJson()
        if (j == lastPushed) return
        lastPushed = j
        web.evaluateJavascript("window.__scaleLive&&window.__scaleLive($j)", null)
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

    private fun giveToken(token: String?, why: String = "") {
        if (token != null) {
            lastToken = token
            lastTokenAt = System.currentTimeMillis()
        }
        val t = token?.let { JSONObject.quote(it) } ?: "null"
        js("window.__gtok&&window.__gtok($t,3300,${JSONObject.quote(why)})")
    }

    /** Turns Google's error into something Iron Log can show. */
    private fun reason(e: Throwable): String {
        val code = (e as? com.google.android.gms.common.api.ApiException)?.statusCode
        return when (code) {
            // DEVELOPER_ERROR: no Android OAuth client matches this app's package and signing key.
            10 -> "Google doesn't know this app yet. In Google Cloud, open the project of your client ID, add an " +
                "OAuth client of type Android with package com.ironlog.scale and SHA-1 $SHA1, then try again in a few minutes."
            7 -> "No internet connection. Try again when you're online."
            16, 12501 -> "Google sign-in was cancelled. Tap the button to try again."
            else -> "Google sign-in failed" + (code?.let { " (code $it)" } ?: "") + ": " + (e.message ?: "unknown error")
        }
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
                    else giveToken(null, "Google sign-in expired. Tap Sync now to sign in again.")
            }
        } catch (e: Exception) {
            giveToken(null, reason(e))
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

        @JavascriptInterface fun scaleLog(): String = vm.scale.state.value.let { st ->
            (listOfNotNull(st.lastRaw.takeIf { it.isNotEmpty() }?.let { "Last ad: $it" }) + st.log).joinToString("\n")
        }

        @JavascriptInterface fun forgetScale() = runOnUiThread { vm.forgetScale() }

        /** Stop listening and drop any connection to the scale until the user turns it back on. */
        @JavascriptInterface fun scalePause() = runOnUiThread {
            store.scalePaused = true
            vm.scale.stop()
            vm.refresh()
        }

        @JavascriptInterface fun useScale(mac: String) = runOnUiThread {
            if (android.bluetooth.BluetoothAdapter.checkBluetoothAddress(mac)) vm.useScale(mac)
        }

        @JavascriptInterface fun btSettings() = runOnUiThread {
            runCatching { startActivity(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)) }
        }

        @JavascriptInterface fun setSaveToHc(on: Boolean) = runOnUiThread {
            vm.setSaveToHc(on)
            if (on && !vm.ui.value.hcGranted) hcLauncher.launch(vm.health.permissions)
        }

        @JavascriptInterface fun scaleState(): String = scaleJson()

        @JavascriptInterface fun scaleStart() = runOnUiThread {
            store.scalePaused = false
            when {
                !hasBle() -> bleLauncher.launch(blePermissions)
                vm.scale.state.value.error?.contains("off") == true ->
                    runCatching { enableBluetooth.launch(Intent(android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE)) }
                else -> { vm.scale.stop(); vm.scale.start(); pushScale() }
            }
        }

        @JavascriptInterface fun setScaleProfile(heightCm: Int, birthYear: Int, male: Boolean) = runOnUiThread {
            vm.saveProfile(heightCm, birthYear, male)
        }

        @JavascriptInterface fun healthConnect() = runOnUiThread { hcLauncher.launch(vm.health.permissions) }
    }

    companion object {
        const val HOST = "appassets.androidplatform.net"
        const val START = "https://$HOST/assets/web/index.html"
        const val SHA1 = "EF:76:C3:92:D4:87:80:83:DE:59:43:28:C5:52:94:B0:98:79:AC:4C"
    }
}
