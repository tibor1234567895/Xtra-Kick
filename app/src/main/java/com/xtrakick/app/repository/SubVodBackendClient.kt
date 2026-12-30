package com.xtrakick.app.repository

import android.os.SystemClock
import com.xtrakick.app.BuildConfig
import com.xtrakick.app.util.BackendRequestSigner
import com.xtrakick.app.util.DiagnosticLogger
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SubVodBackendClient internal constructor(
    okHttpClient: OkHttpClient,
    private val baseUrl: String,
    private val hmacSecret: String,
    private val enabled: Boolean,
    private val allowLocalHttp: Boolean,
    private val nowElapsedMs: () -> Long,
) {
    @Inject
    constructor(okHttpClient: OkHttpClient) : this(
        okHttpClient = okHttpClient,
        baseUrl = BuildConfig.KICK_SUBVOD_BACKEND_BASE_URL.ifBlank { BuildConfig.KICK_OAUTH_BACKEND_BASE_URL },
        hmacSecret = BuildConfig.KICK_OAUTH_BACKEND_HMAC_SECRET,
        enabled = BuildConfig.KICK_SUBVOD_LOOKUP_ENABLED,
        allowLocalHttp = BuildConfig.DEBUG,
        nowElapsedMs = SystemClock::elapsedRealtime,
    )

    sealed class LookupResult {
        data class Hit(
            val url: String,
            val expiresAt: Long,
            val expiresInSec: Long,
            val source: String,
        ) : LookupResult()

        data class NotCaptured(val retryAfterSec: Int?) : LookupResult()
        data object Expired : LookupResult()
        data object Invalid : LookupResult()
        data object Timeout : LookupResult()
        data object Offline : LookupResult()
        data object Unavailable : LookupResult()
    }

    private val client: OkHttpClient = okHttpClient.newBuilder()
        .connectTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .writeTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .callTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    private val normalizedBaseUrl = baseUrl.trim().trimEnd('/')
    private val parsedBaseUri: URI? = runCatching { URI(normalizedBaseUrl) }.getOrNull()
    private val authErrorLogged = AtomicBoolean(false)

    private val breakerLock = Any()
    private var consecutiveFailures = 0
    private var pausedUntilElapsedMs = 0L

    fun isConfigured(): Boolean {
        if (!enabled || hmacSecret.isBlank()) return false
        val uri = parsedBaseUri ?: return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        if (host.isBlank() || host == PLACEHOLDER_HOST) return false
        if (uri.scheme.equals("https", ignoreCase = true)) return true
        return allowLocalHttp &&
            uri.scheme.equals("http", ignoreCase = true) &&
            (host == "127.0.0.1" || host == "localhost")
    }

    fun isPaused(): Boolean = synchronized(breakerLock) {
        nowElapsedMs() < pausedUntilElapsedMs
    }

    fun lookup(canonicalVideoId: String): LookupResult {
        if (!isConfigured()) return LookupResult.Unavailable
        if (isPaused()) return LookupResult.Unavailable

        val id = canonicalVideoId.trim().lowercase(Locale.ROOT)
        if (!UUID_V7_REGEX.matches(id)) return LookupResult.Invalid
        val url = "$normalizedBaseUrl/v1/vod/$id"
        val headers = BackendRequestSigner.sign(
            secret = hmacSecret,
            method = "GET",
            url = url,
            body = null,
        )
        val reqBuilder = Request.Builder().url(url).get()
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }

        return try {
            client.newCall(reqBuilder.build()).execute().use { response ->
                val code = response.code
                when {
                    code == 200 -> {
                        val bodyStr = readBoundedBody(response, MAX_RESPONSE_BYTES)
                            ?: return LookupResult.Unavailable
                        val json = runCatching { JSONObject(bodyStr) }.getOrNull()
                            ?: return LookupResult.Unavailable
                        val resolvedUrl = json.optString("url", "").trim()
                        val expiresAt = json.optLong("expires_at", 0L)
                        val expiresIn = json.optLong("expires_in", 0L)
                        val source = json.optString("source", "backend").ifBlank { "backend" }
                        if (!isValidStreamKickMasterUrl(resolvedUrl) || expiresIn <= 0L) {
                            return LookupResult.Unavailable
                        }
                        resetBreaker()
                        LookupResult.Hit(resolvedUrl, expiresAt, expiresIn, source)
                    }
                    code == 400 -> LookupResult.Invalid
                    code == 401 -> {
                        // Use a timed cooldown instead of permanent process kill so transient device clock skew can recover after NTP sync.
                        pauseFor(AUTH_COOLDOWN_MS)
                        if (authErrorLogged.compareAndSet(false, true)) {
                            DiagnosticLogger.w(TAG, "SubVod lookup paused for 10m after 401 unauthorized")
                        }
                        LookupResult.Unavailable
                    }
                    code == 404 -> {
                        resetBreaker()
                        val retryAfter = readBoundedBody(response, MAX_RESPONSE_BYTES)?.let { bodyStr ->
                            runCatching { JSONObject(bodyStr) }
                                .getOrNull()
                                ?.takeIf { it.has("retry_after") && !it.isNull("retry_after") }
                                ?.optInt("retry_after", -1)
                                ?.takeIf { it > 0 }
                        }
                        LookupResult.NotCaptured(retryAfter)
                    }
                    code == 410 -> {
                        resetBreaker()
                        LookupResult.Expired
                    }
                    code == 429 -> {
                        pauseFor(parseRetryAfterSec(response) * 1000L)
                        LookupResult.Unavailable
                    }
                    code >= 500 -> {
                        recordBreakerFailure()
                        LookupResult.Unavailable
                    }
                    else -> LookupResult.Unavailable
                }
            }
        } catch (_: SocketTimeoutException) {
            LookupResult.Timeout
        } catch (_: InterruptedIOException) {
            LookupResult.Timeout
        } catch (_: UnknownHostException) {
            LookupResult.Offline
        } catch (_: IOException) {
            recordBreakerFailure()
            LookupResult.Unavailable
        } catch (_: Exception) {
            LookupResult.Unavailable
        }
    }

    fun reportLiveStream(slug: String, livestreamId: String?): Boolean {
        if (!isConfigured() || isPaused()) return false
        val normalizedSlug = slug.trim().lowercase(Locale.ROOT)
        if (normalizedSlug.isBlank()) return false

        val payloadObj = JSONObject().apply {
            put("slug", normalizedSlug)
            if (!livestreamId.isNullOrBlank()) {
                put("livestream_id", livestreamId.trim().lowercase(Locale.ROOT))
            }
        }
        val bodyBytes = payloadObj.toString().toByteArray(Charsets.UTF_8)
        val url = "$normalizedBaseUrl/v1/vod/report"
        val headers = BackendRequestSigner.sign(
            secret = hmacSecret,
            method = "POST",
            url = url,
            body = bodyBytes,
        )
        val reqBuilder = Request.Builder()
            .url(url)
            .post(bodyBytes.toRequestBody(JSON_MEDIA_TYPE))
        headers.forEach { (k, v) -> reqBuilder.header(k, v) }

        return runCatching {
            client.newCall(reqBuilder.build()).execute().use { response ->
                when (response.code) {
                    in 200..299, 400, 404 -> true
                    401 -> {
                        pauseFor(AUTH_COOLDOWN_MS)
                        false
                    }
                    429 -> {
                        pauseFor(parseRetryAfterSec(response) * 1000L)
                        false
                    }
                    else -> false
                }
            }
        }.getOrDefault(false)
    }

    private fun parseRetryAfterSec(response: Response): Long =
        response.header("Retry-After")
            ?.trim()
            ?.toLongOrNull()
            ?.coerceIn(1L, MAX_RATE_LIMIT_PAUSE_SEC)
            ?: DEFAULT_RATE_LIMIT_PAUSE_SEC

    private fun readBoundedBody(response: Response, maxBytes: Long): String? {
        val contentLength = response.body.contentLength()
        if (contentLength > maxBytes) return null
        val source = response.body.source()
        val buffer = Buffer()
        var total = 0L
        while (true) {
            val read = source.read(buffer, 8_192L)
            if (read == -1L) break
            total += read
            if (total > maxBytes) return null
        }
        return buffer.readUtf8()
    }

    private fun resetBreaker() {
        synchronized(breakerLock) {
            consecutiveFailures = 0
            pausedUntilElapsedMs = 0L
        }
    }

    private fun pauseFor(durationMs: Long) {
        synchronized(breakerLock) {
            val target = nowElapsedMs() + durationMs
            if (target > pausedUntilElapsedMs) {
                pausedUntilElapsedMs = target
            }
        }
    }

    private fun recordBreakerFailure() {
        synchronized(breakerLock) {
            consecutiveFailures += 1
            if (consecutiveFailures >= BREAKER_THRESHOLD) {
                pausedUntilElapsedMs = nowElapsedMs() + BREAKER_PAUSE_MS
                consecutiveFailures = 0
            }
        }
    }

    companion object {
        private val UUID_V7_REGEX =
            Regex("^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
        private const val TAG = "SubVodBackendClient"
        private const val PLACEHOLDER_HOST = "kickauth.example.invalid"
        private const val TIMEOUT_MS = 2_500L
        private const val MAX_RESPONSE_BYTES = 65_536L
        private const val BREAKER_THRESHOLD = 3
        private const val BREAKER_PAUSE_MS = 120_000L
        private const val AUTH_COOLDOWN_MS = 600_000L
        private const val DEFAULT_RATE_LIMIT_PAUSE_SEC = 60L
        private const val MAX_RATE_LIMIT_PAUSE_SEC = 600L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val IVS_MASTER_PATH_REGEX =
            Regex("^/[0-9a-f]+/ivs/v1/\\d+/[A-Za-z0-9]+/\\d{4}/\\d{1,2}/\\d{1,2}/\\d{1,2}/\\d{1,2}/[A-Za-z0-9]+/media/hls/master\\.m3u8$")

        internal fun isValidStreamKickMasterUrl(rawUrl: String): Boolean {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return false
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
            if (!uri.scheme.equals("https", ignoreCase = true)) return false
            if (!uri.host.equals("stream.kick.com", ignoreCase = true)) return false
            if (uri.userInfo != null || uri.port != -1) return false
            if (uri.rawQuery != null || uri.rawFragment != null) return false
            val path = uri.rawPath ?: return false
            return IVS_MASTER_PATH_REGEX.matches(path)
        }
    }
}
