package dev.mirutime.app.features.network.webview

import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.webkit.ServiceWorkerClientCompat
import androidx.webkit.ServiceWorkerControllerCompat
import androidx.webkit.WebViewFeature
import dev.mirutime.core.log.MiruLog
import java.util.concurrent.ConcurrentHashMap

/**
 * Service-worker requests bypass `shouldInterceptRequest`; the official seam is
 * `ServiceWorkerClientCompat` (feature-gated). It is installed on the first
 * capture (not at app start: that ANR'd the process) and retried if the
 * provider throws. Verified on a warm process (a WebView already existed):
 * the client still routes SW requests into the active capture.
 *
 * Safety: the client is passive. It records ONLY requests whose host matches an
 * active capture session (the page's own host), and returns null otherwise, so
 * the in-app browser keeps loading normally. No global blocking, no DNS here.
 */
internal object ServiceWorkerCapture {

    private val active = ConcurrentHashMap<String, WebviewCaptureRecorder>()

    @Volatile
    private var installed = false

    fun install() {
        if (installed) return
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_SHOULD_INTERCEPT_REQUEST)) {
            installed = true
            return
        }
        val ok = runCatching {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_BASIC_USAGE)) {
                return@runCatching true
            }
            ServiceWorkerControllerCompat.getInstance().setServiceWorkerClient(
                object : ServiceWorkerClientCompat() {
                    override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? {
                        val url = request.url ?: return null
                        val host = normalize(url.host)
                        val recorder = active[host] ?: return null
                        recorder.record(url, request)
                        // Live-routing evidence; no path/query (log rules),
                        // once per capture to keep the log usable.
                        if (recorder.markSwLogged()) {
                            MiruLog.event("video", "sw-capture", "host" to host)
                        }
                        return null
                    }
                },
            )
        }.onFailure { error ->
            MiruLog.event("video", "sw-install-failed", "error" to error::class.simpleName)
        }.isSuccess
        // A throwing provider is retried on the next capture instead of
        // disabling SW capture for the whole process.
        installed = ok
    }

    fun register(host: String?, recorder: WebviewCaptureRecorder) {
        if (host.isNullOrBlank()) return
        active[normalize(host)] = recorder
    }

    fun unregister(host: String?, recorder: WebviewCaptureRecorder) {
        if (host.isNullOrBlank()) return
        active.remove(normalize(host), recorder)
    }

    private fun normalize(host: String?): String =
        host.orEmpty().lowercase().removePrefix("www.")

    // Kept for tests: the routing rule is host-exact after normalization.
    internal fun normalizeForTest(host: String?): String = normalize(host)
}
