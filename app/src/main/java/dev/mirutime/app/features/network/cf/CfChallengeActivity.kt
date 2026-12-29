package dev.mirutime.app.features.network.cf

import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceResponse
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebChromeClient
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import dev.mirutime.app.R
import dev.mirutime.app.features.settings.data.AppLanguage
import dev.mirutime.app.features.settings.data.AppSettings
import dev.mirutime.app.di.host.MiruCoreLogger
import dev.mirutime.app.di.host.parseCookieHeader
import dev.mirutime.app.features.network.webview.WebviewCaptureRecorder
import dev.mirutime.core.host.WebviewCaptureResult
import dev.mirutime.core.host.WebviewScripts
import dev.mirutime.core.media.MediaSniffer

// Visible, non-exported CF challenge screen. Loads only the SSRF-validated URL
// handed over by AndroidCfChallengeSolver; the solver owns the timeout and the
// clearance probe, this Activity only renders the site, keeps the bound UA and
// publishes cookie snapshots.
class CfChallengeActivity : ComponentActivity() {

    // Same per-app language as the rest of the app: these screens are separate
    // activities, so the activity base context has to be wrapped here too.
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(AppLanguage.wrap(newBase, AppSettings.appLanguage))
    }

    private var webView: WebView? = null
    private var pending: PendingChallenge? = null
    private var recorder: WebviewCaptureRecorder? = null
    private val popups = ArrayList<WebView?>()
    private val handler = Handler(Looper.getMainLooper())
    private var lastClearance: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val challenge = CfChallengeBridge.take()
        if (challenge == null) {
            finish()
            return
        }
        pending = challenge
        challenge.onClose = { finish() }
        val capture = challenge.capture
        if (capture != null) recorder = WebviewCaptureRecorder()
        onBackPressedDispatcher.addCallback(this) { finishChallenge() }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        val title = TextView(this).apply {
            text = if (challenge.capture != null) {
                getString(R.string.cf_capture_title)
            } else {
                getString(R.string.cf_challenge_title)
            }
            textSize = 18f
            setTextColor(Color.BLACK)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val host = TextView(this).apply {
            text = getString(R.string.cf_challenge_host_fmt, challenge.host)
            textSize = 14f
            setTextColor(Color.DKGRAY)
        }
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
        }
        val statusView = TextView(this).apply {
            text = if (challenge.capture != null) {
                getString(R.string.cf_capture_hint)
            } else {
                getString(R.string.cf_challenge_status)
            }
            textSize = 14f
            setTextColor(Color.DKGRAY)
        }
        val cancel = Button(this).apply {
            text = getString(R.string.cf_challenge_cancel)
            setOnClickListener { finishChallenge() }
        }
        val done = Button(this).apply {
            text = getString(R.string.cf_capture_done)
            visibility = if (challenge.capture != null) {
                android.view.View.VISIBLE
            } else {
                android.view.View.GONE
            }
            setOnClickListener {
                isEnabled = false
                finishCapture()
            }
        }
        val web = WebView(this).apply {
            setBackgroundColor(Color.WHITE)
            if (challenge.capture != null) {
                // Same media policy as the hidden lane: http media on an https
                // page must reach the recorder, and a player that only attaches
                // its source after an autoplay attempt must still do so.
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                settings.mediaPlaybackRequiresUserGesture = false
            }
            settings.applyChallengeDefaults(this)
        }
        webView = web
        // cf_clearance is bound to the UA fingerprint: the challenge WebView
        // keeps the native default UA (spoofing it breaks Turnstile); capture
        // mode still presents the requested UA.
        if (challenge.capture != null) {
            challenge.requestedUserAgent?.takeIf { it.isNotBlank() }?.let { ua ->
                web.settings.userAgentString = ua
            }
        }
        // The WebView reads the shared WebView-backed store directly, so a
        // session/login cookie obtained by http_get is already presented.
        MiruCoreLogger.d(
            TAG,
            "CF screen host=${challenge.host} " +
                "ua=${if (challenge.requestedUserAgent.isNullOrBlank()) "default" else "bound"}",
        )
        val captureClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?,
            ): Boolean {
                // Only web schemes and Turnstile's about:blank/about:srcdoc
                // widget frames; a challenge page must not open file/content.
                val url = request?.url ?: return false
                val scheme = url.scheme?.lowercase()
                if (scheme == "http" || scheme == "https") return false
                return scheme != "about" ||
                    !(url.toString().startsWith("about:blank", ignoreCase = true) ||
                        url.toString().startsWith("about:srcdoc", ignoreCase = true))
            }

            // Capture mode: the visible page's requests feed the shared
            // recorder; an ordinary CF screen never records them.
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?,
            ): WebResourceResponse? {
                val target = request?.url ?: return null
                recorder?.record(target, request)
                return null
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                if (challenge.capture != null) {
                    view?.evaluateJavascript(WebviewScripts.PROBE, null)
                } else {
                    statusView.text = getString(R.string.cf_challenge_loading)
                }
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                if (challenge.capture != null) {
                    view?.evaluateJavascript(WebviewScripts.PROBE, null)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (challenge.capture != null) return
                val manager = CookieManager.getInstance()
                manager.flush()
                challenge.cookies = parseCookieHeader(manager.getCookie(challenge.cookieUrl))
                challenge.userAgent = view?.settings?.userAgentString
                val clearance = challenge.cookies[CfChallengeCoordinator.CF_CLEARANCE]
                if (clearance != null) lastClearance = clearance
                statusView.text = if (clearance != null) {
                    getString(R.string.cf_challenge_checking)
                } else {
                    getString(R.string.cf_challenge_waiting)
                }
                challenge.events.trySend(CfPageEvent.Loaded)
            }

            // The shared client receives this per WebView. Only the crashed
            // popup is destroyed; a dead main WebView fails the challenge and
            // finishes the screen with no result.
            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?,
            ): Boolean {
                if (view != null && view === web) {
                    MiruCoreLogger.w(
                        TAG,
                        "event=render-process-gone role=main host=${challenge.host} " +
                            "crashed=${detail?.didCrash()}",
                    )
                    failMainRenderer(web)
                } else {
                    val tracked = if (view != null) popups.remove(view) else false
                    MiruCoreLogger.w(
                        TAG,
                        "event=render-process-gone role=popup host=${challenge.host} " +
                            "tracked=$tracked crashed=${detail?.didCrash()}",
                    )
                    if (view != null) {
                        runCatching {
                            (view.parent as? android.view.ViewGroup)?.removeView(view)
                        }
                        runCatching { view.destroy() }
                    }
                }
                return true
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                if (request?.isForMainFrame == false) return
                statusView.text = getString(R.string.cf_challenge_error)
            }
        }

        // Turnstile/CF can set cf_clearance AFTER onPageFinished with no new
        // page load. Poll the cookie jar while the screen is alive and wake the
        // coordinator as soon as a new cf_clearance appears.
        val pollCookies = object : Runnable {
            override fun run() {
                val manager = CookieManager.getInstance()
                manager.flush()
                val snapshot = parseCookieHeader(manager.getCookie(challenge.cookieUrl))
                val changed = snapshot != challenge.cookies
                challenge.cookies = snapshot
                webView?.settings?.userAgentString?.let { challenge.userAgent = it }
                val clearance = snapshot[CfChallengeCoordinator.CF_CLEARANCE]
                if (clearance != null && clearance != lastClearance) {
                    lastClearance = clearance
                    MiruCoreLogger.d(TAG, "CF clearance cookie observed host=${challenge.host}")
                    statusView.text = getString(R.string.cf_challenge_checking)
                }
                // A DDoS-Guard/custom check writes its own cookie instead of
                // cf_clearance. Wake the coordinator on any change: its probe,
                // not the cookie name, decides whether the wall is gone.
                if (changed) challenge.events.trySend(CfPageEvent.Loaded)
                handler.postDelayed(this, COOKIE_POLL_MS)
            }
        }
        handler.postDelayed(pollCookies, COOKIE_POLL_MS)

        root.addView(title, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(host, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(progress, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(statusView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(web, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        root.addView(done, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(cancel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        setContentView(root)

        web.webViewClient = captureClient
        if (challenge.capture != null) {
            // Popup players open a new window on a server/play click. It is
            // hidden (the human already sees the page) but shares the
            // recorder, so its media/requests land in the capture result.
            web.settings.setSupportMultipleWindows(true)
            web.webChromeClient = object : WebChromeClient() {
                override fun onCreateWindow(
                    view: WebView?,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: android.os.Message?,
                ): Boolean {
                    if (challenge.capture == null || popups.size >= 3) return false
                    val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                    val popup = WebView(this@CfChallengeActivity)
                    popup.settings.javaScriptEnabled = true
                    popup.settings.domStorageEnabled = true
                    popup.settings.userAgentString = challenge.requestedUserAgent
                        ?: popup.settings.userAgentString
                    CookieManager.getInstance().setAcceptThirdPartyCookies(popup, true)
                    popup.webViewClient = captureClient
                    popups += popup
                    transport.webView = popup
                    resultMsg.sendToTarget()
                    MiruCoreLogger.d(
                        TAG,
                        "event=popup-window host=${challenge.host} gesture=$isUserGesture popups=${popups.size}",
                    )
                    return true
                }

                override fun onCloseWindow(window: WebView?) {
                    popups.remove(window)
                    runCatching { window?.destroy() }
                }
            }
        }
        val extraHeaders = LinkedHashMap(
            WebviewCaptureRecorder.sanitizeHeaders(challenge.capture?.headers.orEmpty()),
        )
        extraHeaders["Cache-Control"] = "no-store"
        web.loadUrl(challenge.navigateUrl, extraHeaders)
    }

    private fun finishChallenge() {
        pending?.finishCapture(null)
        finish()
    }

    private fun failMainRenderer(web: WebView) {
        handler.removeCallbacksAndMessages(null)
        webView = null
        runCatching { (web.parent as? android.view.ViewGroup)?.removeView(web) }
        runCatching { web.destroy() }
        popups.forEach { popup -> runCatching { popup?.destroy() } }
        popups.clear()
        finishChallenge()
    }

    // Reads the pipeline state only when the human presses Done. JavaScript
    // callbacks are on Main; the first result wins on the bridge.
    private fun finishCapture() {
        val challenge = pending ?: return
        if (challenge.capture == null) return
        val web = webView
        if (web == null) {
            challenge.finishCapture(null)
            finish()
            return
        }
        if (isFinishing || isDestroyed) return
        web.evaluateJavascript(WebviewScripts.HTML) { htmlRaw ->
            if (isFinishing || isDestroyed) return@evaluateJavascript
            val html = WebviewCaptureRecorder.decodeJsString(htmlRaw)
            web.evaluateJavascript(WebviewScripts.PROBE_JSON) { probeRaw ->
                if (isFinishing || isDestroyed) return@evaluateJavascript
                web.evaluateJavascript(WebviewScripts.LOCAL_STORAGE) { storageRaw ->
                    val requests = recorder?.snapshot().orEmpty()
                    // No flush() here: this runs on Main. The in-memory cookie
                    // for the page is what the hidden lane reports too.
                    val cookies = runCatching {
                        CookieManager.getInstance().getCookie(challenge.cookieUrl)
                    }.getOrNull()
                    challenge.finishCapture(
                        WebviewCaptureResult(
                            html = html,
                            finalUrl = web.url,
                            requests = requests,
                            media = MediaSniffer.sniff(requests),
                            cookies = cookies,
                            localStorage = WebviewCaptureRecorder.parseStorage(storageRaw),
                            probeJson = WebviewCaptureRecorder.decodeJsString(probeRaw),
                        ),
                    )
                    finish()
                }
            }
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        popups.forEach { popup -> runCatching { popup?.destroy() } }
        popups.clear()
        pending?.finishCapture(null)
        webView?.let { web ->
            web.stopLoading()
            web.loadUrl("about:blank")
            web.clearHistory()
            (web.parent as? android.view.ViewGroup)?.removeView(web)
            web.destroy()
        }
        webView = null
        CookieManager.getInstance().flush()
        super.onDestroy()
    }

    private fun WebSettings.applyChallengeDefaults(webView: WebView) {
        javaScriptEnabled = true
        domStorageEnabled = true
        javaScriptCanOpenWindowsAutomatically = true
        // Turnstile renders its widget iframe under about:blank/about:srcdoc.
        mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        allowFileAccess = false
        allowContentAccess = false
        // A cached interstitial can carry a stale token: always fetch live.
        cacheMode = WebSettings.LOAD_NO_CACHE
        // UA is bound per challenge in onCreate; keep normal JS/storage defaults.
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val TAG = "CfChallenge"
        const val COOKIE_POLL_MS = 800L
    }
}
