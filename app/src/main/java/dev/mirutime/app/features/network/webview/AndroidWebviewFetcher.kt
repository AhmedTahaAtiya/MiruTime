package dev.mirutime.app.features.network.webview

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import dev.mirutime.app.di.host.AppCookieStore
import dev.mirutime.app.di.host.MiruCoreLogger
import dev.mirutime.app.di.host.parseCookieHeader
import dev.mirutime.core.host.WebviewClickSelector
import dev.mirutime.core.host.WebviewScripts
import dev.mirutime.core.host.WebviewFetcher
import dev.mirutime.core.host.WebviewFetchLimit
import dev.mirutime.core.log.MiruLog
import dev.mirutime.core.host.CaptureStep
import dev.mirutime.core.host.CapturedRequest
import dev.mirutime.core.host.WebviewCaptureOptions
import dev.mirutime.core.host.WebviewCaptureResult
import dev.mirutime.core.media.MediaSniffer
import dev.mirutime.core.network.PluginUserAgentRegistry
import dev.mirutime.core.network.cf.CfChallengeRequiredException
import dev.mirutime.core.network.cf.CfGate
import dev.mirutime.core.network.cf.CloudflareDetector
import dev.mirutime.core.network.security.SsrfGuard
import dev.mirutime.core.network.security.SsrfVerdict
import java.io.ByteArrayInputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener

// Hidden WebView for plugins that need the page's own JS to pass a captcha and
// hand back the resulting HTML (dood's Turnstile gate). No Activity, no visible
// UI, no second CF screen: a challenge or timeout ends the fetch with null.
//
// Threading: the calling plugin session worker (NetworkBindings.runBlocking)
// waits on its own thread; the WebView itself is constructed, driven and
// destroyed on Main. Everything that can block — the https + resolved-address
// pre-flight, DNS for subresources, the CF gate and every CookieManager flush/
// get — runs on IO. NEVER call fetch() from Main: the pre-flight can spend the
// whole resolver budget (six DoH providers) and would ANR the UI thread.
//
// Subresources: every request — main frame, iframe, worker, XHR, WebSocket,
// img — is blocked unless it is https AND its resolved address is public. The
// per-host verdict cache keeps a page's repeated subresources from re-resolving
// the same host.
//
// Accepted risks (unchanged): a WebView has no SafeDns hook, so the page's own
// connection re-resolves the host — a DNS-rebinding host can answer the guard
// with a public address and then connect to a private one; and the OS resolver
// used here may differ from the WebView's resolver.
internal class AndroidWebviewFetcher(
    context: Context,
    private val sourceId: String,
    private val ssrfGuard: SsrfGuard,
    private val cfGate: CfGate,
    // Visible capture (manual=true) on the existing CF screen; null in hosts
    // without it, where `manual` falls back to the hidden lane.
    private val manualCapture: (suspend (String, WebviewCaptureOptions) -> WebviewCaptureResult?)? = null,
    // Native WebView UA that solved a CF challenge: the host HTTP lane must
    // present the same fingerprint or cf_clearance is rejected.
    private val onSolvedUserAgent: (host: String, userAgent: String) -> Unit = { _, _ -> },
) : WebviewFetcher {

    private val context = context.applicationContext

    // WebView background threads call shouldInterceptRequest for every
    // subresource; one DNS pass per host per TTL instead of one per request.
    private val verdictCache = ConcurrentHashMap<String, CachedVerdict>()

    // Per-source gate (one fetcher instance is created per plugin source):
    // one fetch in flight and at most WebviewFetchLimit.MAX_PER_WINDOW
    // launches per minute. State is guarded by rateLock; release() runs in a
    // finally so a cancelled fetch cannot wedge the source.
    private val rateLock = Any()
    private var inFlight = 0
    private val fetchStarts = ArrayDeque<Long>()

    override suspend fun fetch(
        url: String,
        click: String?,
        expect: String?,
        timeoutMs: Long,
    ): String? {
        // KDoc contract: never from Main (blocking DNS + a host lock wait).
        if (Looper.myLooper() == Looper.getMainLooper()) return null
        val startedAt = SystemClock.uptimeMillis()
        val host = hostOf(url)
        // Defence in depth: NetworkBindings already extracted the selector, but
        // nothing that is not a selector may ever reach a page.
        val selector = click?.let { WebviewClickSelector.extract(it) }
        if (click != null && selector == null) return null
        // Over the per-source limit: nil immediately, no WebView is created.
        if (!tryAcquire(startedAt)) {
            MiruCoreLogger.d(TAG, "event=webview-fetch host=$host result=rate-limited")
            return null
        }
        try {
            var cookies = 0
            val html = try {
                // One hidden page per host at a time, sharing the process gate with
                // the plugin HTTP lane: a CF cooldown/lock timeout means null
                // instead of a second solver.
                cfGate.withHostLock(normalizeHostKey(host)) {
                    val scheme = url.substringBefore(':', missingDelimiterValue = "")
                    // Blocking: keep the initial https + resolved-address check off
                    // Main, before any WebView exists.
                    val verdict = withContext(Dispatchers.IO) {
                        if (!scheme.equals("https", ignoreCase = true)) {
                            SsrfVerdict.Blocked("scheme")
                        } else {
                            ssrfGuard.isSafeResolved(url)
                        }
                    }
                    // Seed the cache: the initial navigation and its subresources
                    // reuse this verdict instead of resolving again.
                    rememberVerdict(host, verdict)
                    if (webviewRequestDecision(scheme, verdict, isMainFrame = true) != WebviewRequestDecision.Allow) {
                        return@withHostLock null
                    }
                    val cookieManager = withContext(Dispatchers.IO) { prepareCookies() }
                    try {
                        withContext(Dispatchers.Main.immediate) {
                            val session = WebviewSession(cookieManager, url, selector, expect)
                            try {
                                session.run(timeoutMs.coerceIn(1, MAX_FETCH_MS))
                            } finally {
                                session.close()
                            }
                        }
                    } finally {
                        // Cookie store flush is disk I/O: never on Main, and never
                        // allowed to replace the session result.
                        cookies = try {
                            withContext(NonCancellable + Dispatchers.IO) {
                                val manager = CookieManager.getInstance()
                                manager.flush()
                                parseCookieHeader(manager.getCookie(url)).size
                            }
                        } catch (_: Exception) {
                            0
                        }
                    }
                }
            } catch (_: CfChallengeRequiredException) {
                // Cooldown or lock timeout: the host is being solved elsewhere.
                null
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            MiruCoreLogger.d(
                TAG,
                "event=webview-fetch host=$host cookies=$cookies " +
                    "elapsed=${SystemClock.uptimeMillis() - startedAt}ms",
            )
            // Same 25 MB ceiling as PluginHttpClient.maxResponseBytes. Counted in
            // UTF-16 chars so the check never re-encodes the document.
            return html?.takeIf { it.length <= MAX_HTML_CHARS }
        } finally {
            release()
        }
    }

    override suspend fun capture(
        url: String,
        options: WebviewCaptureOptions,
        timeoutMs: Long,
    ): WebviewCaptureResult? {
        // Same threading rule as fetch(): never from Main (blocking DNS).
        if (Looper.myLooper() == Looper.getMainLooper()) return null
        // The human asks for the visible screen explicitly; without a host it
        // stays hidden (documented fallback, never a silent lie). Same
        // https + public-address gate as the hidden lane: the visible screen
        // must not load a private/file URL supplied by a plugin.
        if (options.manual && manualCapture != null) {
            val scheme = url.substringBefore(':', missingDelimiterValue = "")
            val verdict = withContext(Dispatchers.IO) {
                if (!scheme.equals("https", ignoreCase = true)) {
                    SsrfVerdict.Blocked("scheme")
                } else {
                    ssrfGuard.isSafeResolved(url)
                }
            }
            if (webviewRequestDecision(scheme, verdict, isMainFrame = true) !=
                WebviewRequestDecision.Allow
            ) {
                return null
            }
            return manualCapture.invoke(url, options)?.let { result ->
                if ((result.html?.length ?: 0) <= MAX_HTML_CHARS) result else result.copy(html = null)
            }
        }
        val startedAt = SystemClock.uptimeMillis()
        val host = hostOf(url)
        val selector = options.clickSelector?.let { WebviewClickSelector.extract(it) }
        if (options.clickSelector != null && selector == null) return null
        // Multi-click plan: every selector is untrusted plugin text; one bad
        // entry fails the call instead of clicking something unintended.
        val clickPlan = options.clickSelectors.map {
            WebviewClickSelector.extract(it) ?: return null
        }.take(WebviewCaptureOptions.MAX_CLICKS)
        val waitFor = options.waitForSelector?.let { WebviewClickSelector.extract(it) }
        if (options.waitForSelector != null && waitFor == null) return null
        if (!tryAcquire(startedAt)) {
            MiruCoreLogger.d(TAG, "event=webview-capture host=$host result=rate-limited")
            return null
        }
        try {
            var cookies: String? = null
            val result = try {
                cfGate.withHostLock(normalizeHostKey(host)) {
                    val scheme = url.substringBefore(':', missingDelimiterValue = "")
                    val verdict = withContext(Dispatchers.IO) {
                        if (!scheme.equals("https", ignoreCase = true)) {
                            SsrfVerdict.Blocked("scheme")
                        } else {
                            ssrfGuard.isSafeResolved(url)
                        }
                    }
                    rememberVerdict(host, verdict)
                    if (webviewRequestDecision(scheme, verdict, isMainFrame = true) !=
                        WebviewRequestDecision.Allow
                    ) {
                        return@withHostLock null
                    }
                    val cookieManager = withContext(Dispatchers.IO) { prepareCookies() }
                    try {
                        withContext(Dispatchers.Main.immediate) {
                            val session = WebviewSession(
                                cookieManager,
                                url,
                                selector,
                                options.expect,
                                options.copy(
                                    clickSelector = if (clickPlan.isEmpty()) selector else null,
                                    clickSelectors = clickPlan,
                                    waitForSelector = waitFor,
                                ),
                            )
                            try {
                                session.runCapture(timeoutMs.coerceIn(1, MAX_CAPTURE_MS))
                            } finally {
                                session.close()
                            }
                        }
                    } finally {
                        cookies = try {
                            withContext(NonCancellable + Dispatchers.IO) {
                                val manager = CookieManager.getInstance()
                                manager.flush()
                                manager.getCookie(url)
                            }
                        } catch (_: Exception) {
                            null
                        }
                    }
                }
            } catch (_: CfChallengeRequiredException) {
                null
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            val hosts = result?.requests
                ?.mapNotNull { hostOf(it.url) }
                ?.distinct()
                ?.take(6)
                ?.joinToString(",")
            MiruCoreLogger.d(
                TAG,
                "event=webview-capture host=$host media=${result?.media?.size ?: 0} " +
                    "requests=${result?.requests?.size ?: 0} " +
                    "seen=${hosts ?: "-"} " +
                    "elapsed=${SystemClock.uptimeMillis() - startedAt}ms",
            )
            val capped = result?.let {
                if ((it.html?.length ?: 0) <= MAX_HTML_CHARS) it else it.copy(html = null)
            }
            return capped?.copy(cookies = cookies)
        } finally {
            release()
        }
    }

    // Serialized by rateLock: prune the window, consult the pure policy, then
    // take the slot. A rejected call does not consume budget.
    private fun tryAcquire(nowMs: Long): Boolean = synchronized(rateLock) {
        while (fetchStarts.isNotEmpty() && nowMs - fetchStarts.first() >= WebviewFetchLimit.WINDOW_MS) {
            fetchStarts.removeFirst()
        }
        if (!WebviewFetchLimit.allows(inFlight, fetchStarts.toList(), nowMs)) return@synchronized false
        inFlight++
        fetchStarts.addLast(nowMs)
        true
    }

    private fun release() {
        synchronized(rateLock) {
            if (inFlight > 0) inFlight--
        }
    }

    // Shared cookie store (WebViewCookieStore): persist pending writes so the
    // hidden page presents the same session. Disk I/O, never on Main.
    private fun prepareCookies(): CookieManager = CookieManager.getInstance().also {
        it.setAcceptCookie(true)
        it.flush()
    }

    // Runs on a WebView background thread (shouldInterceptRequest), so the DNS
    // it performs cannot block Main.
    private fun addressVerdict(target: Uri): SsrfVerdict {
        val host = normalizeHostKey(target.host)
        if (host.isEmpty()) return SsrfVerdict.Blocked("empty host")
        val now = SystemClock.uptimeMillis()
        verdictCache[host]?.takeIf { now - it.at < VERDICT_TTL_MS }?.let { return it.verdict }
        if (verdictCache.size >= MAX_CACHED_HOSTS) verdictCache.clear()
        return ssrfGuard.isSafeResolved(target.toString()).also {
            verdictCache[host] = CachedVerdict(it, now)
        }
    }

    private fun rememberVerdict(rawHost: String, verdict: SsrfVerdict) {
        val host = normalizeHostKey(rawHost)
        if (host.isNotEmpty()) verdictCache[host] = CachedVerdict(verdict, SystemClock.uptimeMillis())
    }

    private inner class WebviewSession(
        private val cookieManager: CookieManager,
        private val startUrl: String,
        // Validated CSS selector (never plugin JS); the click script is built
        // here, after JSON-escaping.
        private val clickSelector: String?,
        private val expect: String?,
        private val captureOptions: WebviewCaptureOptions? = null,
    ) {
        private val web = WebView(context)
        private var pageFinished = false
        private val closed = AtomicBoolean(false)
        // Filled from shouldInterceptRequest (WebView background thread).
        private val recorder = if (captureOptions?.capture == true) {
            WebviewCaptureRecorder()
        } else {
            null
        }

        // Popup windows opened by the page (window.open/target=_blank).
        private val popups = ArrayList<WebView>()

        // Written from the WebView's interceptor/UI callbacks, read on Main.
        @Volatile
        private var blocked = false
        // Renderer crash: every wait loop exits promptly; close() stays
        // idempotent and the dead WebView is never reloaded.
        @Volatile
        private var failed = false
        private var challenged = false
        private var cfChallengeHeaders = false
        private var cfReloads = 0
        private var solvedUaReported = false
        private var lastHtml: String? = null
        // Platform WebView default UA, captured before the plugin preset
        // override. Turnstile only passes with it, and cf_clearance is bound
        // to that fingerprint.
        private var engineUserAgent = ""

        // Shared with popup windows: every WebView of one capture uses the
        // same SSRF policy and writes into one request queue.
        private val client = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?,
            ): Boolean {
                // Main thread: scheme only. DNS belongs to
                // shouldInterceptRequest, which runs on a background thread.
                val url = request?.url
                // Turnstile renders its widget iframe under about:blank/about:srcdoc.
                if (url != null && isTurnstileFrame(url)) return false
                val block = webviewRequestDecision(
                    url?.scheme,
                    resolvedVerdict = null,
                    isMainFrame = true,
                ) == WebviewRequestDecision.Block
                // Only the top document ending matters for the capture
                // deadline: a popup refused by policy is not the page failing.
                if (block && view === web) blocked = true
                return block
            }

            // Runs before every request on a WebView background thread,
            // including server redirects and subresources. No main-frame
            // filter: an iframe/worker/XHR/img can reach LAN hosts too.
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?,
            ): WebResourceResponse? {
                val target = request?.url ?: return null
                // Turnstile's widget iframe is a local about document: never
                // replace it with the blocked empty response.
                if (isTurnstileFrame(target)) return null
                val scheme = target.scheme
                val verdict = if (scheme.equals("https", ignoreCase = true)) {
                    addressVerdict(target)
                } else {
                    null
                }
                if (webviewRequestDecision(scheme, verdict, request.isForMainFrame) ==
                    WebviewRequestDecision.Allow
                ) {
                    recorder?.record(target, request)
                    return null
                }
                if (request.isForMainFrame && view === web) blocked = true
                return WebResourceResponse(
                    "text/plain",
                    "utf-8",
                    ByteArrayInputStream(ByteArray(0)),
                )
            }

            // Per-WebView callback: remove/destroy only the affected WebView.
            // A dead main WebView fails the session; a popup crash does not.
            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?,
            ): Boolean {
                if (view === web) {
                    failed = true
                    MiruCoreLogger.w(
                        TAG,
                        "event=render-process-gone role=main host=${hostOf(startUrl)} " +
                            "crashed=${detail?.didCrash()}",
                    )
                    close()
                } else {
                    val tracked = if (view != null) popups.remove(view) else false
                    MiruCoreLogger.w(
                        TAG,
                        "event=render-process-gone role=popup host=${hostOf(startUrl)} " +
                            "tracked=$tracked crashed=${detail?.didCrash()}",
                    )
                    if (view != null) {
                        runCatching { (view.parent as? ViewGroup)?.removeView(view) }
                        runCatching { view.destroy() }
                    }
                }
                return true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                // A popup finishing is not the captured document finishing.
                if (view === web) pageFinished = true
            }

            // Probe injection points: onPageStarted is the earliest slot
            // (service-worker registration in the first inline script), and
            // onPageCommitVisible repeats after commit if the first attempt
            // landed in the previous document. The script is idempotent.
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                if (view === web) cfChallengeHeaders = false
                if (captureOptions?.probe == true) {
                    view?.evaluateJavascript(WebviewScripts.PROBE, null)
                }
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                if (captureOptions?.probe == true) {
                    view?.evaluateJavascript(WebviewScripts.PROBE, null)
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?,
            ) {
                if (request?.isForMainFrame != true || errorResponse == null) return
                val headers = errorResponse.responseHeaders.orEmpty()
                val cfMitigated = headers.entries
                    .firstOrNull { it.key.equals("cf-mitigated", ignoreCase = true) }?.value
                val server = headers.entries
                    .firstOrNull { it.key.equals("server", ignoreCase = true) }?.value
                if (CloudflareDetector.isChallengeByHeaders(errorResponse.statusCode, server, cfMitigated)) {
                    if (view === web) cfChallengeHeaders = true else challenged = true
                }
            }
        }

        // Some hosters open the player with window.open / target=_blank. The
        // hidden page otherwise drops the popup and the capture sees nothing;
        // follow up to MAX_POPUPS windows into the same queue.
        private val chrome = object : WebChromeClient() {
            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?,
            ): Boolean {
                if (captureOptions == null || popups.size >= MAX_POPUPS) return false
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                MiruLog.event(
                    "video",
                    "popup-window",
                    "host" to (hostOf(startUrl) ?: "-"),
                    "gesture" to isUserGesture,
                    "popups" to (popups.size + 1),
                )
                val popup = WebView(context)
                cookieManager.setAcceptThirdPartyCookies(popup, true)
                applySettings(popup)
                popup.webViewClient = client
                popup.webChromeClient = this
                popups += popup
                transport.webView = popup
                resultMsg.sendToTarget()
                return true
            }

            override fun onCloseWindow(window: WebView?) {
                if (window == null) return
                popups.remove(window)
                runCatching { window.destroy() }
            }
        }

        private fun applySettings(target: WebView) {
            // Capture the platform default UA before the plugin preset
            // override; popups share the value captured from the main WebView.
            if (engineUserAgent.isEmpty()) {
                engineUserAgent = target.settings.userAgentString.orEmpty()
            }
            target.settings.apply {
                javaScriptEnabled = true
                // Turnstile needs JS, not DOM storage: keep the shared profile
                // free of localStorage/sessionStorage/WebSQL. A capture page
                // (probe/localStorage reporting) opts in explicitly.
                domStorageEnabled = captureOptions != null
                databaseEnabled = false
                // Fetch lane never opens windows. The capture lane follows
                // popup players (see chrome.onCreateWindow); the budget caps
                // ad popups.
                javaScriptCanOpenWindowsAutomatically = captureOptions != null
                allowFileAccessFromFileURLs = false
                allowUniversalAccessFromFileURLs = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                cacheMode = WebSettings.LOAD_NO_CACHE
                allowFileAccess = false
                allowContentAccess = false
                if (captureOptions != null) {
                    // Capture lane: pirate players attach media only after an
                    // autoplay attempt. (Mixed content stays NEVER_ALLOW: the
                    // request policy refuses every non-https request anyway,
                    // so allowing it would only promise what cannot be served.)
                    mediaPlaybackRequiresUserGesture = false
                    setSupportMultipleWindows(true)
                }
                // Same UA as the plugin's HTTP lane: a clearance obtained here
                // is fingerprint-bound and must match the next http_get.
                userAgentString = PluginUserAgentRegistry.resolve(sourceId, hostOf(startUrl))
            }
        }

        // CF interstitial recovery: clear only cf_clearance, present the native
        // WebView UA (Turnstile rejects spoofed UA metadata) and reload, bounded
        // by MAX_CF_RELOADS. Returns false when blocked or still challenged.
        private suspend fun settleChallenge(deadline: Long, html: String? = null): Boolean {
            var candidate = html
            while (true) {
                if (blocked || challenged || failed) return false
                if (candidate == null && !cfChallengeHeaders) {
                    candidate = evaluate(WebviewScripts.HTML)
                }
                val isChallenge = cfChallengeHeaders ||
                    (candidate != null && isCfChallenge(candidate))
                if (!isChallenge) {
                    if (candidate != null) reportSolvedUa()
                    return true
                }
                if (cfReloads >= MAX_CF_RELOADS || SystemClock.uptimeMillis() >= deadline) {
                    challenged = true
                    return false
                }
                cfReloads++
                val host = normalizeHostKey(hostOf(startUrl))
                try {
                    withContext(Dispatchers.IO) {
                        AppCookieStore.get().clearCookies(host, listOf("cf_clearance"))
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    MiruCoreLogger.w(
                        TAG,
                        "event=cf stage=clear-failed host=$host reason=${e::class.simpleName}",
                    )
                }
                if (failed) return false
                web.settings.userAgentString = engineUserAgent
                MiruCoreLogger.d(
                    TAG,
                    "event=cf stage=native-ua-reload host=$host attempt=$cfReloads",
                )
                pageFinished = false
                cfChallengeHeaders = false
                lastHtml = null
                web.reload()
                awaitDocument(deadline)
                candidate = null
            }
        }

        private fun reportSolvedUa() {
            if (cfReloads <= 0 || solvedUaReported || engineUserAgent.isEmpty()) return
            solvedUaReported = true
            onSolvedUserAgent(normalizeHostKey(hostOf(startUrl)), engineUserAgent)
        }

        private fun start() {
            // Third-party cookies come from the same shared store; the setter
            // needs this WebView, so it is the one cookie call that stays on
            // Main (it does not touch disk).
            cookieManager.setAcceptThirdPartyCookies(web, true)
            applySettings(web)
            // Probe before the page's own scripts, when the platform supports
            // it; onPageStarted/commitVisible below stay as the fallback.
            if (captureOptions?.probe == true &&
                WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
            ) {
                runCatching {
                    WebViewCompat.addDocumentStartJavaScript(
                        web,
                        WebviewScripts.PROBE,
                        setOf("*"),
                    )
                }
            }
            recorder?.let {
                // Installed on first capture, not at app start: touching the
                // WebView provider during application startup ANRs the process.
                ServiceWorkerCapture.install()
                ServiceWorkerCapture.register(runCatching { java.net.URI(startUrl).host }.getOrNull(), it)
            }
            web.webViewClient = client
            web.webChromeClient = chrome
            val extra = LinkedHashMap<String, String>()
            // Initial document only (WebView limitation); Cache-Control stays
            // ours. Values are validated-ish: WebView rejects illegal names by
            // ignoring the map, so blank pairs are dropped here.
            captureOptions?.headers?.forEach { (name, value) ->
                // Plugin text: an illegal name/value makes WebView drop the
                // whole header map (or throw), so keep only HTTP-safe pairs.
                if (HEADER_NAME.matches(name) && value.isNotBlank()) {
                    extra[name] = value.replace('\r', ' ').replace('\n', ' ')
                }
            }
            extra["Cache-Control"] = "no-store"
            web.loadUrl(startUrl, extra)
        }

        init {
            try {
                start()
            } catch (e: Exception) {
                // Construction failure must not leak the WebView (same recipe
                // as HiddenCfChallengeUi); we are on Main, destroy synchronously.
                runCatching { web.destroy() }
                throw e
            }
        }

        suspend fun run(timeoutMs: Long): String? {
            val deadline = SystemClock.uptimeMillis() + timeoutMs
            awaitDocument(deadline)
            if (failed) return null
            if (!settleChallenge(deadline)) return null

            clickSelector?.let { selector ->
                // The click navigates: the document on screen is pre-click, so
                // wait for the NEXT document before reading the DOM.
                pageFinished = false
                evaluate(WebviewScripts.click(selector))
                awaitDocument(deadline)
                if (!settleChallenge(deadline)) return null
            }

            while (!failed && SystemClock.uptimeMillis() < deadline) {
                if (blocked || challenged) return null
                val html = evaluate(WebviewScripts.HTML)
                if (html != null) {
                    // A CF interstitial is not a document: recover with the
                    // native UA while the reload budget remains.
                    if (isCfChallenge(html)) {
                        if (!settleChallenge(deadline, html)) return null
                        continue
                    }
                    reportSolvedUa()
                    lastHtml = html
                    // `expect` is the post-click marker: only a document that
                    // contains it can satisfy the call.
                    if (expect.isNullOrBlank() || html.contains(expect)) return html
                }
                delay(POLL_MS)
            }
            if (failed) return null
            // Non-blank expect never matched: null, never the pre-click/last
            // document. A blank expect accepts the last non-CF document.
            return if (expect.isNullOrBlank()) lastHtml else null
        }

        // Capture lane: load, optional waitFor/click, settle, then read the DOM
        // plus every intercepted request. Unlike fetch() a missing `expect`
        // never blocks the result; the HTML is whatever the player shows.
        suspend fun runCapture(timeoutMs: Long): WebviewCaptureResult? {
            val options = captureOptions ?: return null
            val deadline = SystemClock.uptimeMillis() + timeoutMs
            awaitDocument(deadline)
            if (failed) return null
            if (!settleChallenge(deadline)) return null

            // A selector wait/click that never resolves must not eat the whole
            // budget: the intercepted requests are already the answer.
            options.waitForSelector?.let { awaitSelector(it, boundedDeadline(deadline, SELECTOR_WAIT_MS)) }
            if (failed) return null

            val steps = ArrayList<CaptureStep>()
            if (options.clickSelectors.isNotEmpty()) {
                // One page session, ordered clicks, per-step request delta.
                for (selector in options.clickSelectors) {
                    val from = recorder?.size ?: 0
                    pageFinished = false
                    evaluate(WebviewScripts.click(selector))
                    // Inline players start without a navigation: a full 8 s
                    // wait per click would eat the whole embed budget.
                    awaitDocument(boundedDeadline(deadline, MULTI_CLICK_NAVIGATION_MS))
                    if (!settleChallenge(deadline)) return null
                    settleWithin(options.settleMs, deadline)
                    val delta = recorder?.snapshotFrom(from).orEmpty()
                    steps += CaptureStep(requests = delta, media = MediaSniffer.sniff(delta))
                }
            } else if (clickSelector != null) {
                pageFinished = false
                evaluate(WebviewScripts.click(clickSelector))
                // The click usually starts the player inline, so no new
                // document arrives; wait a bounded while, then settle.
                awaitDocument(boundedDeadline(deadline, CLICK_NAVIGATION_MS))
                if (!settleChallenge(deadline)) return null
                settleWithin(options.settleMs, deadline)
            } else {
                settleWithin(options.settleMs, deadline)
            }
            if (failed) return null

            var html: String? = null
            val expectMarker = options.expect
            while (!failed && SystemClock.uptimeMillis() < deadline) {
                if (blocked || challenged) return null
                html = evaluate(WebviewScripts.HTML)
                if (html != null) {
                    if (isCfChallenge(html)) {
                        if (!settleChallenge(deadline, html)) return null
                        html = null
                        continue
                    }
                    reportSolvedUa()
                    lastHtml = html
                    val finalUrl = web.url
                    if (expectMarker.isNullOrBlank() ||
                        html.contains(expectMarker) ||
                        finalUrl?.contains(expectMarker) == true
                    ) {
                        break
                    }
                }
                delay(POLL_MS)
            }
            // A null HTML here means only the DOM read timed out; the capture is
            // still the requests/media the page actually loaded.
            if (failed) return null
            val requests = recorder?.snapshot().orEmpty()
            if (requests.isEmpty() && html == null) return null

            val probeJson = if (options.probe) evaluate(WebviewScripts.PROBE_JSON) else null
            val storage = if (options.probe) WebviewCaptureRecorder.parseStorage(evaluate(WebviewScripts.LOCAL_STORAGE)) else emptyMap()
            return WebviewCaptureResult(
                html = html,
                finalUrl = web.url,
                requests = requests,
                media = MediaSniffer.sniff(requests),
                cookies = null,
                localStorage = storage,
                probeJson = probeJson,
                steps = steps,
            )
        }

        private suspend fun awaitSelector(selector: String, deadline: Long) {
            val script = WebviewScripts.selectorPresent(selector)
            while (SystemClock.uptimeMillis() < deadline && !blocked && !challenged && !failed) {
                if (evaluate(script) == "1") return
                delay(POLL_MS)
            }
        }

        private fun boundedDeadline(overall: Long, waitMs: Long): Long =
            minOf(overall, SystemClock.uptimeMillis() + waitMs)

        // The settle is part of the page budget, not on top of it.
        private suspend fun settleWithin(settleMs: Long, deadline: Long) {
            if (settleMs <= 0) return
            val remaining = (deadline - SystemClock.uptimeMillis()).coerceAtLeast(0)
            if (remaining > 0) delay(minOf(settleMs, remaining))
        }

        // shouldInterceptRequest runs on a WebView background thread; the queue
        // is the only cross-thread state besides the volatile flags.
        private suspend fun awaitDocument(deadline: Long) {
            while (!pageFinished && !blocked && !challenged && !failed &&
                SystemClock.uptimeMillis() < deadline
            ) {
                delay(POLL_MS)
            }
        }

        // Idempotent: a cancelled fetch and its timeout path must not destroy
        // the same WebView twice. Every step is isolated so a throwing call
        // (already-detached WebView) cannot skip destroy().
        fun close() {
            if (!closed.compareAndSet(false, true)) return
            recorder?.let {
                ServiceWorkerCapture.unregister(runCatching { java.net.URI(startUrl).host }.getOrNull(), it)
            }
            popups.toList().forEach { runCatching { it.destroy() } }
            popups.clear()
            if (!failed) {
                runCatching { web.stopLoading() }
                runCatching { web.loadUrl("about:blank") }
                runCatching { web.clearHistory() }
            }
            runCatching { (web.parent as? ViewGroup)?.removeView(web) }
            runCatching { web.destroy() }
        }

        private suspend fun evaluate(script: String): String? {
            if (failed) return null
            return withTimeoutOrNull(EVAL_TIMEOUT_MS) {
                suspendCancellableCoroutine<String?> { cont ->
                    web.evaluateJavascript(script) { value ->
                        if (cont.isActive) cont.resume(WebviewCaptureRecorder.decodeJsString(value))
                    }
                }
            }
        }
    }

    private data class CachedVerdict(val verdict: SsrfVerdict, val at: Long)

    private companion object {
        const val TAG = "webview"
        const val POLL_MS = 500L
        const val MAX_FETCH_MS = 20_000L
        const val MAX_CAPTURE_MS = 30_000L
        // A missing waitFor/click target still leaves time to settle and report
        // the requests the page already made.
        const val SELECTOR_WAIT_MS = 10_000L
        const val CLICK_NAVIGATION_MS = 8_000L
        const val MULTI_CLICK_NAVIGATION_MS = 1_500L
        const val EVAL_TIMEOUT_MS = 2_000L
        // PluginHttpClient.maxResponseBytes parity: over the cap the document
        // is not handed to the plugin at all.
        const val MAX_HTML_CHARS = 25 * 1024 * 1024
        const val VERDICT_TTL_MS = 5 * 60 * 1000L
        const val MAX_CACHED_HOSTS = 128
        const val MAX_POPUPS = 3
        const val MAX_CF_RELOADS = 2
        private val HEADER_NAME = Regex("[A-Za-z0-9-]{1,64}")

        // Turnstile renders its widget iframe under about:blank/about:srcdoc;
        // only those local about documents bypass the https-only rule.
        fun isTurnstileFrame(url: Uri): Boolean =
            url.scheme.equals("about", ignoreCase = true) &&
                (url.toString().startsWith("about:blank", ignoreCase = true) ||
                    url.toString().startsWith("about:srcdoc", ignoreCase = true))
        fun hostOf(url: String): String = runCatching { java.net.URI(url).host }
            .getOrNull()
            ?: url.substringAfter("://").substringBefore('/')

        // Same key PluginHttpClient uses for Cooldown/host locks (core
        // normalizeHost: lowercase, no www, no port). Duplicated because that
        // helper is internal to :mirutime-core.
        fun normalizeHostKey(raw: String?): String =
            raw.orEmpty().trim('[', ']').lowercase().removePrefix("www.")

        // evaluateJavascript delivers a JSON-encoded value; the plugin matches
        // raw HTML patterns, so decode it before returning.
        fun isCfChallenge(html: String): Boolean =
            CloudflareDetector().isChallenge(403, html, null, requestUrl = null)
    }
}
