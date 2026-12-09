package com.xtrakick.app.repository

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.xtrakick.app.util.DiagnosticLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
open class KickFollowWebView @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    private class Session(val token: String, val view: WebView) {
        val bridge = "xtraFollow" + UUID.randomUUID().toString().replace("-", "")
        val ready = CompletableDeferred<Unit>()
        var response: CompletableDeferred<String>? = null
        var requestId: String? = null
    }

    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var session: Session? = null
    private var release: Job? = null

    open suspend fun execute(slug: String, follow: Boolean, token: String): String = mutex.withLock {
        try {
            withContext(Dispatchers.Main.immediate) {
                val current = getSession(token)
                release?.cancel()
                try {
                    withTimeout(20_000L) {
                        current.ready.await()
                        val response = CompletableDeferred<String>()
                        current.response = response
                        current.requestId = UUID.randomUUID().toString()
                        current.view.evaluateJavascript(requestScript(slug, follow, current), null)
                        response.await()
                    }.also { releaseWhenIdle(current) }
                } catch (error: Exception) {
                    close(current)
                    throw error
                } finally {
                    current.response = null
                    current.requestId = null
                }
            }
        } catch (error: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            DiagnosticLogger.w("KickFollowWebView", "Website follow request timed out")
            throw IOException("Kick website follow request timed out", error)
        }
    }

    // Kick's own scripts add per-request security headers; keep the prepared page briefly.
    @SuppressLint("SetJavaScriptEnabled")
    private fun getSession(token: String): Session {
        session?.takeIf { it.token == token && !it.ready.isCancelled }?.let { return it }
        session?.let(::close)
        val current: Session
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            current = Session(token, WebView(context))
            WebViewCompat.addWebMessageListener(current.view, current.bridge, setOf("https://kick.com")) { _, message, _, isMainFrame, _ ->
                if (!isMainFrame || session !== current) return@addWebMessageListener
                receive(current, message.data)
            }
        } else {
            throw IOException("WebView does not support website follow requests")
        }
        session = current
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(current.view, true)
        }
        current.view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            mediaPlaybackRequiresUserGesture = true
        }
        val readiness = readinessScript(current.bridge)
        val earlyReady = if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(current.view, readiness, setOf("https://kick.com"))
            true
        } else false
        current.view.webViewClient = object : WebViewClient() {
            private var started = false

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.isForMainFrame && !isKickOrigin(request.url)

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                if (!request.isForMainFrame && shouldSkipPlayerScript(request.url)) {
                    return WebResourceResponse(
                        "application/javascript",
                        "utf-8",
                        200,
                        "OK",
                        emptyMap(),
                        ByteArrayInputStream(ByteArray(0))
                    )
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (earlyReady || started || session !== current) return
                if (!isKickOrigin(Uri.parse(url))) return
                started = true
                view.evaluateJavascript(readiness, null)
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) fail(current, IOException("Unable to load Kick website"))
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                if (request.isForMainFrame) fail(current, IOException("Kick website failed (${errorResponse.statusCode})"))
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                fail(current, IOException("Kick website renderer stopped"))
                close(current)
                return true
            }
        }
        current.view.loadUrl(FOLLOW_SESSION_URL)
        return current
    }

    private fun fail(current: Session, error: Exception) {
        DiagnosticLogger.w("KickFollowWebView", "Website follow error: ${error.message ?: error.javaClass.simpleName}")
        current.ready.completeExceptionally(error)
        current.response?.completeExceptionally(error)
    }

    private fun receive(current: Session, data: String?) {
        try {
            val result = JSONObject(data.orEmpty())
            if (result.has("ready")) {
                if (result.getBoolean("ready")) {
                    current.ready.complete(Unit)
                    DiagnosticLogger.i("KickFollowWebView", "Website session ready")
                } else {
                    fail(current, IOException("Kick website security is unavailable"))
                }
            } else if (result.optString("id") == current.requestId) {
                val status = result.getInt("status")
                val body = result.optString("body")
                DiagnosticLogger.i("KickFollowWebView", "Website follow request status=$status")
                if (status in 200..299) current.response?.complete(body)
                else fail(current, KickWebResponseException(status, body, "Kick website request failed ($status)"))
            }
        } catch (error: Exception) {
            fail(current, error)
        }
    }

    private fun releaseWhenIdle(current: Session) {
        release?.cancel()
        release = scope.launch {
            delay(IDLE_RELEASE_MS)
            close(current)
        }
    }

    private fun close(current: Session) {
        if (session !== current) return
        session = null
        current.ready.cancel()
        current.response?.cancel()
        current.view.stopLoading()
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.removeWebMessageListener(current.view, current.bridge)
        }
        current.view.destroy()
    }

    private fun isKickOrigin(uri: Uri): Boolean =
        uri.scheme == "https" && uri.host == "kick.com" && (uri.port == -1 || uri.port == 443)

    companion object {
        private const val FOLLOW_SESSION_URL = "https://kick.com/terms-of-service"
        private const val IDLE_RELEASE_MS = 30_000L

        internal fun shouldSkipPlayerScript(uri: Uri): Boolean {
            if (!uri.host.equals("kick.com", ignoreCase = true)) return false
            val path = uri.path?.lowercase(Locale.ROOT).orEmpty()
            return path.startsWith("/ivs/") || path.startsWith("/datazoom/")
        }
    }

    private fun readinessScript(bridge: String): String {
        val callback = JSONObject.quote(bridge)
        return """
            (async function() {
                if (window.top !== window) return;
                try {
                    for (let i = 0; i < 300 && !(window.KPSDK && window.KPSDK.isReady()); i++) {
                        await new Promise(resolve => setTimeout(resolve, 50));
                    }
                    window[$callback].postMessage(JSON.stringify({ready: !!(window.KPSDK && window.KPSDK.isReady())}));
                } catch (_) { window[$callback].postMessage(JSON.stringify({ready: false})); }
            })();
        """.trimIndent()
    }

    private fun requestScript(slug: String, follow: Boolean, current: Session): String {
        val path = JSONObject.quote("/api/v2/channels/${Uri.encode(slug)}/follow")
        val method = JSONObject.quote(if (follow) "POST" else "DELETE")
        val bearer = JSONObject.quote("Bearer ${current.token}")
        val callback = JSONObject.quote(current.bridge)
        val id = JSONObject.quote(current.requestId)
        return """
            (async function() {
                try {
                    const response = await fetch($path, {
                        method: $method,
                        headers: {Accept: 'application/json', Authorization: $bearer, 'x-app-platform': 'web'},
                        credentials: 'include', cache: 'no-store', redirect: 'error'
                    });
                    const body = await response.text();
                    window[$callback].postMessage(JSON.stringify({id: $id, status: response.status, body: body}));
                } catch (_) {
                    window[$callback].postMessage(JSON.stringify({id: $id, status: 0, body: ''}));
                }
            })();
        """.trimIndent()
    }
}
