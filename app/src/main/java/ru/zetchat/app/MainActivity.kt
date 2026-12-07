package ru.zetchat.app

import android.Manifest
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
import android.view.Gravity
import android.view.View
import android.webkit.CookieManager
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
    private lateinit var browser: WebView
    private lateinit var errorPanel: View
    private var chooser: ValueCallback<Array<Uri>>? = null
    private var lastTarget = Site.home
    private val clock = Handler(Looper.getMainLooper())
    private var started = false
    private var checkInstalled = false
    private var pageFailed = false
    private var previewPrompt: AlertDialog? = null
    private val tick = object : Runnable {
        override fun run() {
            if (started && checkInstalled && Site.url(browser.url) != null) {
                browser.evaluateJavascript("window.__zetCheckVersion?.()", null)
            }
            if (started) clock.postDelayed(this, 30_000)
        }
    }

    private val pickFiles = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        chooser?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data))
        chooser = null
    }
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
            userAgentString = userAgentString + " ZETchatNativePreview/1"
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
            override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                chooser?.onReceiveValue(null)
                chooser = callback
                return try {
                    pickFiles.launch(params.createIntent())
                    true
                } catch (_: ActivityNotFoundException) {
                    chooser?.onReceiveValue(null)
                    chooser = null
                    true
                }
            }
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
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
        lastTarget = trusted.toString()
        errorPanel.visibility = View.GONE
        browser.loadUrl(lastTarget, mapOf("Cache-Control" to "no-cache", "Pragma" to "no-cache"))
    }

    private fun showError() {
        pageFailed = true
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
        clock.removeCallbacks(tick)
        CookieManager.getInstance().flush()
        super.onStop()
    }

    override fun onDestroy() {
        previewPrompt?.dismiss()
        chooser?.onReceiveValue(null)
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
          window.__zetCheckVersion = async () => {
            if (busy || document.visibilityState === 'hidden') return;
            if (document.querySelector('[role="dialog"], [contenteditable="true"], input[type="file"]') &&
                Array.from(document.querySelectorAll('input[type="file"]')).some(el => el.files?.length)) return;
            if (document.querySelector('[aria-modal="true"]') ||
                Array.from(document.querySelectorAll('textarea,input:not([type="hidden"]):not([type="checkbox"]):not([type="radio"]),[contenteditable="true"]'))
                .some(el => (el.value || (el.isContentEditable && el.textContent) || '').trim())) return;
            busy = true;
            try {
              const res = await fetch('/?__zet_version_check=' + Date.now(), {cache: 'no-store', credentials: 'same-origin'});
              if (!res.ok) return;
              const latest = signature(new DOMParser().parseFromString(await res.text(),'text/html'));
              if (latest && latest !== rendered) location.reload();
            } catch (_) {} finally { busy = false; }
          };
        })();
    """.trimIndent()
}
