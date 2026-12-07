package ru.zetchat.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.view.Gravity
import android.view.View
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import org.json.JSONObject

class MainActivity : ComponentActivity() {
    private data class FileRequest(
        val callback: ValueCallback<Array<Uri>>,
        val multiple: Boolean,
    )

    private data class CaptureRequest(
        val request: PermissionRequest,
        val resources: Array<String>,
        val permissions: Set<String>,
    )

    private lateinit var browser: WebView
    private lateinit var errorPanel: View
    private var chooser: FileRequest? = null
    private var nativeCapture: NativeCaptureBridge? = null
    private var pickerLaunched = false
    private var pendingCapture: CaptureRequest? = null
    // Keep the launcher busy after a canceled WebView request until Android returns its result.
    private var capturePermissionLaunched = false
    private var lastTarget = Site.home
    private val clock = Handler(Looper.getMainLooper())
    private var started = false
    private var checkInstalled = false
    private var pageFailed = false
    private var previewPrompt: AlertDialog? = null
    private val tick = object : Runnable {
        override fun run() {
            if (started && !pickerLaunched && !capturePermissionLaunched && nativeCapture?.busy != true && checkInstalled && Site.url(browser.url) != null) {
                browser.evaluateJavascript("window.__zetCheckVersion?.()", null)
            }
            if (started) clock.postDelayed(this, 30_000)
        }
    }

    // The registry belongs to ComponentActivity; there is no Fragment or FragmentActivity.
    @SuppressLint("InvalidFragmentVersionForActivityResult")
    private val pickFiles = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val request = chooser
        chooser = null
        pickerLaunched = false
        if (request != null) {
            val files = if (Site.url(browser.url) != null && result.resultCode == Activity.RESULT_OK)
                selectedFiles(result.data, request.multiple) else null
            request.callback.onReceiveValue(files)
        }
    }
    @SuppressLint("InvalidFragmentVersionForActivityResult")
    private val recordNative = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        nativeCapture?.complete(result.resultCode, result.data)
    }
    @SuppressLint("InvalidFragmentVersionForActivityResult")
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    @SuppressLint("InvalidFragmentVersionForActivityResult")
    private val askCapture = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        capturePermissionLaunched = false
        val capture = pendingCapture ?: return@registerForActivityResult
        pendingCapture = null
        resolveCapture(capture)
    }

    private fun captureOriginAllowed(request: PermissionRequest): Boolean {
        val origin = request.origin
        return started && !isFinishing && !isDestroyed && !pageFailed &&
            Site.trusted(origin) && (origin.encodedPath.isNullOrEmpty() || origin.encodedPath == "/") &&
            origin.encodedQuery == null && origin.encodedFragment == null &&
            Site.url(browser.url) != null
    }

    private fun handleCapture(request: PermissionRequest) {
        if (capturePermissionLaunched || pickerLaunched || nativeCapture?.busy == true || !captureOriginAllowed(request)) {
            request.deny()
            return
        }
        val resources = request.resources.distinct().toTypedArray()
        if (resources.isEmpty() || resources.any { it !in supportedCaptureResources }) {
            request.deny()
            return
        }
        val permissions = resources.mapTo(mutableSetOf()) {
            if (it == PermissionRequest.RESOURCE_AUDIO_CAPTURE) Manifest.permission.RECORD_AUDIO
            else Manifest.permission.CAMERA
        }
        val capture = CaptureRequest(request, resources, permissions)
        val missing = permissions.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) {
            resolveCapture(capture)
            return
        }
        pendingCapture = capture
        capturePermissionLaunched = true
        try {
            askCapture.launch(missing.toTypedArray())
        } catch (_: IllegalStateException) {
            capturePermissionLaunched = false
            denyPendingCapture()
        }
    }

    private fun resolveCapture(capture: CaptureRequest) {
        if (captureOriginAllowed(capture.request) &&
            capture.permissions.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) {
            capture.request.grant(capture.resources)
        } else capture.request.deny()
    }

    private fun denyPendingCapture() {
        val previous = pendingCapture
        pendingCapture = null
        previous?.request?.deny()
    }

    private val supportedCaptureResources = setOf(
        PermissionRequest.RESOURCE_AUDIO_CAPTURE,
        PermissionRequest.RESOURCE_VIDEO_CAPTURE,
    )

    private fun selectedFiles(data: Intent?, multiple: Boolean): Array<Uri>? {
        if (data == null) return null
        // Android pickers may use ClipData even if only one file was selected in multiple mode.
        val limit = if (multiple) 10 else 1
        val selected = LinkedHashSet<Uri>()
        fun add(uri: Uri?) {
            if (uri == null || uri.scheme != "content" || uri.authority.isNullOrEmpty()) return
            if (checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION)
                == PackageManager.PERMISSION_GRANTED) selected.add(uri)
        }
        data.clipData?.let { clip ->
            for (i in 0 until minOf(clip.itemCount, 64)) {
                add(clip.getItemAt(i).uri)
                if (selected.size == limit) break
            }
        }
        if (selected.size < limit) add(data.data)
        return selected.toTypedArray().takeIf { it.isNotEmpty() }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        capturePermissionLaunched = savedInstanceState?.getBoolean("capturePermissionLaunched") == true
        ZetNotifications.channel(this)
        val frame = FrameLayout(this)
        browser = WebView(this)
        frame.addView(browser, FrameLayout.LayoutParams(-1, -1))
        val label = TextView(this).apply {
            text = "Не удалось открыть ZETchat. Проверь подключение к интернету."
            gravity = Gravity.CENTER
        }
        val retry = Button(this).apply {
            text = "Повторить"
            setOnClickListener { open(lastTarget) }
        }
        errorPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(32, 32, 32, 32)
            addView(label)
            addView(retry)
            visibility = View.GONE
            setBackgroundColor(0xFF11121A.toInt())
        }
        frame.addView(errorPanel, FrameLayout.LayoutParams(-1, -1))
        setContentView(frame)
        ViewCompat.setOnApplyWindowInsetsListener(frame) { v, insets ->
            val handled = WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime()
            val padding = insets.getInsets(handled)
            v.setPadding(padding.left, padding.top, padding.right, padding.bottom)
            // Native padding already positions the WebView inside bars and above the keyboard.
            // Forward a zeroed update to prevent CSS safe-area padding from being added twice.
            WindowInsetsCompat.Builder(insets).setInsets(handled, Insets.NONE).build()
        }
        ViewCompat.requestApplyInsets(frame)
        browser.settings.apply {
            javaScriptEnabled = true
            userAgentString += " ZETchatNativePreview/1 ZETchatFileChooser/2 ZETchatMediaCapture/1" +
                " ZETchatAndroidVersion/${BuildConfig.VERSION_NAME}"
            domStorageEnabled = true
            cacheMode = WebSettings.LOAD_NO_CACHE
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            allowFileAccess = false
            allowContentAccess = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
        }
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(browser, false)
        }
        browser.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (!request.isForMainFrame || Site.trusted(request.url)) return false
                if (request.hasGesture() && request.url.scheme in setOf("https", "http", "mailto", "tel")) {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, request.url))
                    } catch (_: ActivityNotFoundException) { }
                }
                return true
            }

            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                denyPendingCapture()
                nativeCapture?.reset()
                chooser?.callback?.onReceiveValue(null)
                chooser = null
                checkInstalled = false
                pageFailed = false
                if (Site.url(url) != null) lastTarget = url
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (Site.url(url) == null || pageFailed) return
                errorPanel.visibility = View.GONE
                checkInstalled = true
                view.evaluateJavascript(versionScript, null)
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) showError()
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: android.webkit.WebResourceResponse) {
                if (request.isForMainFrame && response.statusCode >= 500) showError()
            }
        }
        browser.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                handleCapture(request)
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest) {
                if (pendingCapture?.request === request) pendingCapture = null
            }

            override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                if (pickerLaunched || capturePermissionLaunched || nativeCapture?.busy == true || Site.url(view.url) == null || params.mode !in
                    setOf(FileChooserParams.MODE_OPEN, FileChooserParams.MODE_OPEN_MULTIPLE)) {
                    callback.onReceiveValue(null)
                    return true
                }
                chooser = FileRequest(callback, params.mode == FileChooserParams.MODE_OPEN_MULTIPLE)
                pickerLaunched = true
                return try {
                    pickFiles.launch(params.createIntent().apply {
                        action = Intent.ACTION_OPEN_DOCUMENT
                        addCategory(Intent.CATEGORY_OPENABLE)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    })
                    true
                } catch (_: ActivityNotFoundException) {
                    chooser?.callback?.onReceiveValue(null)
                    chooser = null
                    pickerLaunched = false
                    true
                }
            }
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            if (BuildConfig.APPLICATION_ID == "ru.zetchat.app.preview") {
                val bridge = NativeCaptureBridge(this,
                    canStart = { started && !pickerLaunched && !capturePermissionLaunched },
                    canReply = { !isFinishing && !isDestroyed && checkInstalled && !pageFailed && Site.url(browser.url) != null },
                    launch = {
                        recordNative.launch(it)
                        NativeCaptureSheet.launchedFrom(this)
                    },
                    restoredId = savedInstanceState?.getString(NativeCaptureFiles.ID),
                )
                nativeCapture = bridge
                WebViewCompat.addWebMessageListener(browser, "ZETchatCapture", setOf(Site.origin)) {
                    _, message, sourceOrigin, isMainFrame, reply ->
                    if (isMainFrame && Site.trusted(sourceOrigin)) bridge.handle(message.data.orEmpty(), reply)
                }
                // Do not announce a native capture capability before the bridge actually exists.
                browser.settings.userAgentString += " ZETchatNativeCapture/2"
            }
            WebViewCompat.addWebMessageListener(browser, "ZETchatNative", setOf(Site.origin)) {
                _, message, sourceOrigin, isMainFrame, reply ->
                if (!isMainFrame || !Site.trusted(sourceOrigin)) return@addWebMessageListener
                val raw = message.data.orEmpty()
                if (raw.length > 2000) return@addWebMessageListener
                val data = runCatching { JSONObject(raw) }.getOrNull() ?: return@addWebMessageListener
                when (data.optString("type")) {
                    "setPushAccount" -> {
                        PushPreview.setAccount(this, data.optString("ownerId"))
                        return@addWebMessageListener
                    }
                    "clearPushChats" -> {
                        previewPrompt?.dismiss()
                        PushPreview.clearAccount(this, data.optString("ownerId").takeIf(String::isNotBlank))
                        return@addWebMessageListener
                    }
                    "showPushPreviewSettings" -> {
                        if (started) previewSettings()
                        return@addWebMessageListener
                    }
                    "rememberPushChat" -> {
                        if (!started || Site.url(browser.url) == null) return@addWebMessageListener
                        val account = data.optString("ownerId")
                        val chat = data.optString("chatId")
                        val key = data.optString("key")
                        val peerId = data.optString("peerId")
                        val avatar = data.optString("avatarUrl")
                        if (!PushPreview.isId(account) || !PushPreview.isId(chat) || key.length != 43 || account == chat)
                            return@addWebMessageListener
                        if (!PushPreview.asked(this)) {
                            previewSettings { enable ->
                                if (enable) PushPreview.remember(this, account, chat, key, peerId, avatar)
                            }
                        } else PushPreview.remember(this, account, chat, key, peerId, avatar)
                        return@addWebMessageListener
                    }
                    "getPushToken" -> if (FirebaseApp.getApps(this).isEmpty()) return@addWebMessageListener
                    else -> return@addWebMessageListener
                }
                FirebaseMessaging.getInstance().token.addOnSuccessListener(this) { token ->
                    if (Site.url(browser.url) != null) runCatching {
                        reply.postMessage(JSONObject().put("type", "pushToken").put("token", token).toString())
                    }
                }
            }
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                nativeCapture?.reset()
                if (browser.canGoBack()) browser.goBack() else finish()
            }
        })
        val target = target(intent)
        if (target != null || savedInstanceState == null || browser.restoreState(savedInstanceState) == null) {
            open(target ?: Site.home)
        }
        requestNotificationPermission()
    }

    private fun target(intent: Intent?): String? = Site.url(intent?.getStringExtra("zetchat_url"))?.toString()

    private fun open(url: String) {
        val trusted = Site.url(url) ?: return
        denyPendingCapture()
        nativeCapture?.reset()
        lastTarget = trusted.toString()
        errorPanel.visibility = View.GONE
        browser.loadUrl(lastTarget, mapOf("Cache-Control" to "no-cache", "Pragma" to "no-cache"))
    }

    private fun showError() {
        pageFailed = true
        denyPendingCapture()
        nativeCapture?.reset()
        errorPanel.visibility = View.VISIBLE
    }

    private fun previewSettings(after: (Boolean) -> Unit = {}) {
        val selectedOwner = PushPreview.owner(this)
        if (!PushPreview.isId(selectedOwner) || previewPrompt?.isShowing == true || isFinishing) return
        previewPrompt = AlertDialog.Builder(this)
            .setTitle("Предпросмотр уведомлений")
            .setMessage("Показывать аватар и начало сообщения в пушах? Текст расшифровывается на телефоне. Когда телефон заблокирован, показывается обычное уведомление. Открой чат один раз, чтобы подготовить предпросмотр.")
            .setPositiveButton("Включить") { _, _ ->
                if (PushPreview.owner(this) == selectedOwner) {
                    PushPreview.setEnabled(this, true)
                    after(true)
                }
            }
            .setNegativeButton("Не показывать") { _, _ ->
                if (PushPreview.owner(this) == selectedOwner) {
                    PushPreview.setEnabled(this, false)
                    after(false)
                }
            }
            .setCancelable(false)
            .create().also { dialog ->
                dialog.setOnDismissListener { previewPrompt = null }
                dialog.show()
            }
    }

    private fun requestNotificationPermission() {
        if (FirebaseApp.getApps(this).isEmpty()) return
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            val prefs = getSharedPreferences("permission", Context.MODE_PRIVATE)
            if (!prefs.getBoolean("asked", false)) {
                prefs.edit().putBoolean("asked", true).apply()
                askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        target(intent)?.let(::open)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("capturePermissionLaunched", capturePermissionLaunched)
        nativeCapture?.outstandingId?.let { outState.putString(NativeCaptureFiles.ID, it) }
        browser.saveState(outState)
        super.onSaveInstanceState(outState)
    }

    override fun onStart() {
        super.onStart()
        started = true
        clock.removeCallbacks(tick)
        clock.post(tick)
    }

    override fun onStop() {
        started = false
        denyPendingCapture()
        nativeCapture?.activityStopped()
        clock.removeCallbacks(tick)
        CookieManager.getInstance().flush()
        super.onStop()
    }

    override fun onDestroy() {
        nativeCapture?.destroy()
        nativeCapture = null
        denyPendingCapture()
        previewPrompt?.dismiss()
        chooser?.callback?.onReceiveValue(null)
        chooser = null
        browser.destroy()
        super.onDestroy()
    }

    private val versionScript = """
        (() => {
          if (window.__zetCheckVersion) return;
          const signature = (doc) => Array.from(doc.querySelectorAll('script[src],link[rel="stylesheet"][href]'))
            .map(el => el.getAttribute('src') || el.getAttribute('href'))
            .filter(value => value && value.startsWith('/assets/')).sort().join('|');
          const rendered = signature(document);
          if (!rendered) return;
          let busy = false;
          const editing = () => document.querySelector('dialog[open], [aria-modal="true"], [data-zetchat-hold-reload]') ||
            Array.from(document.querySelectorAll('textarea,input:not([type="hidden"]):not([type="checkbox"]):not([type="radio"]),[contenteditable="true"]'))
              .some(el => (el.value || (el.isContentEditable && el.textContent) || '').trim());
          window.__zetCheckVersion = async () => {
            if (busy || document.visibilityState === 'hidden' || editing()) return;
            busy = true;
            try {
              const res = await fetch('/?__zet_version_check=' + Date.now(), {cache: 'no-store', credentials: 'same-origin'});
              if (!res.ok) return;
              const latest = signature(new DOMParser().parseFromString(await res.text(),'text/html'));
              if (latest && latest !== rendered && document.visibilityState !== 'hidden' && !editing()) location.reload();
            } catch (_) {} finally { busy = false; }
          };
        })();
    """.trimIndent()
}
