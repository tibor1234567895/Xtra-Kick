package com.xtrakick.app.repository

import android.net.http.HttpEngine
import android.os.Build
import android.os.ext.SdkExtensions
import androidx.annotation.RequiresApi
import androidx.annotation.RequiresExtension
import com.xtrakick.app.BuildConfig
import com.xtrakick.app.model.kick.auth.KickOAuthTokenResponse
import com.xtrakick.app.model.kick.auth.KickBackendExchangeRequest
import com.xtrakick.app.model.kick.auth.KickBackendIntrospectRequest
import com.xtrakick.app.model.kick.auth.KickBackendRefreshRequest
import com.xtrakick.app.model.kick.auth.KickBackendRevokeRequest
import com.xtrakick.app.model.kick.auth.KickTokenIntrospectResponse
import com.xtrakick.app.model.kick.auth.KickUsersResponse
import com.xtrakick.app.util.BackendRequestSigner
import com.xtrakick.app.util.HttpEngineAvailability
import com.xtrakick.app.util.HttpEngineUtils
import com.xtrakick.app.util.NetworkUtils
import com.xtrakick.app.util.NetworkUtils.boundedString
import com.xtrakick.app.util.NetworkUtils.useCancellable
import com.xtrakick.app.util.getByteArrayCronetCallback
import dagger.Lazy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.chromium.net.CronetEngine
import org.chromium.net.apihelpers.UploadDataProviders
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AuthRepository @Inject constructor(
    private val httpEngine: Lazy<HttpEngine>?,
    private val cronetEngine: Lazy<CronetEngine>?,
    private val cronetExecutor: ExecutorService,
    private val okHttpClient: OkHttpClient,
    private val json: Json,
) {
    companion object {
        internal const val KICK_AUTH_REQUEST_TIMEOUT_MS = 15_000L
    }

    private val kickAuthOkHttpClient: OkHttpClient by lazy {
        okHttpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(KICK_AUTH_REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(KICK_AUTH_REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(KICK_AUTH_REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(KICK_AUTH_REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
    }

    suspend fun exchangeKickAuthorizationCode(
        networkLibrary: String?,
        backendBaseUrl: String,
        request: KickBackendExchangeRequest
    ): KickOAuthTokenResponse = withContext(Dispatchers.IO) {
        executeRequest(isBackendRequest = true) {
            val url = buildBackendUrl(backendBaseUrl, "exchange")
            val body = json.encodeToString(request)
            json.decodeFromString(postJson(networkLibrary, url, body))
        }
    }

    suspend fun refreshKickToken(
        networkLibrary: String?,
        backendBaseUrl: String,
        request: KickBackendRefreshRequest
    ): KickOAuthTokenResponse = withContext(Dispatchers.IO) {
        executeRequest(isBackendRequest = true) {
            val url = buildBackendUrl(backendBaseUrl, "refresh")
            val body = json.encodeToString(request)
            json.decodeFromString(postJson(networkLibrary, url, body))
        }
    }

    suspend fun revokeKickToken(
        networkLibrary: String?,
        backendBaseUrl: String,
        request: KickBackendRevokeRequest
    ) = withContext(Dispatchers.IO) {
        executeRequest(isBackendRequest = true) {
            val url = buildBackendUrl(backendBaseUrl, "revoke")
            val body = json.encodeToString(request)
            postJson(networkLibrary, url, body)
        }
    }

    suspend fun introspectKickToken(
        networkLibrary: String?,
        backendBaseUrl: String,
        request: KickBackendIntrospectRequest
    ): KickTokenIntrospectResponse = withContext(Dispatchers.IO) {
        executeRequest(isBackendRequest = true) {
            val url = buildBackendUrl(backendBaseUrl, "introspect")
            val body = json.encodeToString(request)
            json.decodeFromString(postJson(networkLibrary, url, body))
        }
    }

    suspend fun getKickCurrentUser(networkLibrary: String?, accessToken: String): KickUsersResponse = withContext(Dispatchers.IO) {
        executeRequest(isBackendRequest = false) {
            json.decodeFromString(get(networkLibrary, "https://api.kick.com/public/v1/users", mapOf("Authorization" to "Bearer $accessToken")))
        }
    }

    private suspend fun get(networkLibrary: String?, url: String, headers: Map<String, String>): String = withContext(Dispatchers.IO) {
        val cronet = NetworkUtils.resolveCronetEngine(networkLibrary, cronetEngine)
        when {
            networkLibrary == "HttpEngine" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= 7 && canUseHttpEngine() -> executeHttpEngineGet(url, headers)
            networkLibrary == "Cronet" && cronet != null -> {
                val response = awaitTimedCronetResponse(cronet, url) {
                    headers.forEach { (k, v) -> addHeader(k, v) }
                }
                response.asCronetStringBody()
            }
            else -> {
                executeOkHttp(
                    Request.Builder()
                        .url(url)
                        .apply { headers.forEach { (k, v) -> header(k, v) } }
                        .build()
                )
            }
        }
    }

    private fun buildBackendUrl(baseUrl: String, path: String): String {
        val sanitized = baseUrl.trim().trimEnd('/')
        val parsed = sanitized.toHttpUrlOrNull() ?: throw IllegalArgumentException("Kick OAuth backend URL is invalid")
        // Token exchange and refresh must never run over plaintext. Debug builds
        // may still target a local HTTP backend for development.
        if (!parsed.isHttps && !BuildConfig.DEBUG) {
            throw IllegalArgumentException("Kick OAuth backend URL must use HTTPS")
        }
        return parsed.newBuilder()
            .addPathSegment("v1")
            .addPathSegment("kick")
            .addPathSegment("oauth")
            .addPathSegment(path)
            .build()
            .toString()
    }

    private suspend fun postJson(networkLibrary: String?, url: String, body: String): String = withContext(Dispatchers.IO) {
        val authHeaders = BackendRequestSigner.sign(
            secret = BuildConfig.KICK_OAUTH_BACKEND_HMAC_SECRET,
            method = "POST",
            url = url,
            body = body.toByteArray(),
        )
        val cronet = NetworkUtils.resolveCronetEngine(networkLibrary, cronetEngine)
        when {
            networkLibrary == "HttpEngine" && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= 7 && canUseHttpEngine() ->
                executeHttpEnginePostJson(url, body) {
                    addHeader("Content-Type", "application/json")
                    authHeaders.forEach { (name, value) -> addHeader(name, value) }
                }
            networkLibrary == "Cronet" && cronet != null -> {
                val response = awaitTimedCronetResponse(cronet, url) {
                    addHeader("Content-Type", "application/json")
                    authHeaders.forEach { (name, value) -> addHeader(name, value) }
                    setUploadDataProvider(UploadDataProviders.create(body.toByteArray()), cronetExecutor)
                }
                response.asCronetStringBody()
            }
            else -> {
                executeOkHttp(
                    Request.Builder()
                        .url(url)
                        .apply { authHeaders.forEach { (name, value) -> header(name, value) } }
                        .header("Content-Type", "application/json")
                        .post(body.toRequestBody("application/json".toMediaTypeOrNull()))
                        .build()
                )
            }
        }
    }

    private fun canUseHttpEngine(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            HttpEngineAvailability.isAvailable &&
            runCatching { httpEngine?.get() != null }.getOrDefault(false)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    @RequiresExtension(extension = Build.VERSION_CODES.S, version = 7)
    private suspend fun executeHttpEngineGet(url: String, headers: Map<String, String>): String {
        val response = awaitTimedHttpEngineResponse(url) {
            headers.forEach { (k, v) -> addHeader(k, v) }
        }
        return response.asHttpEngineStringBody()
    }

    @RequiresApi(Build.VERSION_CODES.S)
    @RequiresExtension(extension = Build.VERSION_CODES.S, version = 7)
    private suspend fun executeHttpEnginePostJson(
        url: String,
        body: String,
        configure: android.net.http.UrlRequest.Builder.() -> Unit,
    ): String {
        val response = awaitTimedHttpEngineResponse(url) {
            configure()
            setUploadDataProvider(HttpEngineUtils.byteArrayUploadProvider(body.toByteArray()), cronetExecutor)
        }
        return response.asHttpEngineStringBody()
    }

    private suspend fun <T> executeRequest(isBackendRequest: Boolean, block: suspend () -> T): T {
        return try {
            block()
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (e is CancellationException && e !is TimeoutCancellationException) {
                throw e
            }
            throw KickAuthRequestException.classify(e, isBackendRequest)
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    @RequiresExtension(extension = Build.VERSION_CODES.S, version = 7)
    private suspend fun awaitTimedHttpEngineResponse(
        url: String,
        configure: android.net.http.UrlRequest.Builder.() -> Unit,
    ): Pair<android.net.http.UrlResponseInfo, ByteArray> = withTimeout(KICK_AUTH_REQUEST_TIMEOUT_MS) {
        val engine = runCatching { httpEngine?.get() }.getOrNull() ?: throw IllegalStateException("HttpEngine is not available")
        suspendCancellableCoroutine { continuation ->
            val request = engine.newUrlRequestBuilder(
                url,
                cronetExecutor,
                HttpEngineUtils.byteArrayUrlCallback(
                    continuation = continuation,
                    shouldFollowRedirect = { false },
                ),
            )
                .apply(configure)
                .build()
            continuation.invokeOnCancellation { request.cancel() }
            request.start()
        }
    }

    private suspend fun awaitTimedCronetResponse(
        engine: CronetEngine,
        url: String,
        configure: org.chromium.net.UrlRequest.Builder.() -> Unit,
    ): Pair<org.chromium.net.UrlResponseInfo, ByteArray> = withTimeout(KICK_AUTH_REQUEST_TIMEOUT_MS) {
        suspendCancellableCoroutine { continuation ->
            val request = engine.newUrlRequestBuilder(
                url,
                getByteArrayCronetCallback(
                    continuation = continuation,
                    shouldFollowRedirect = { false },
                ),
                cronetExecutor,
            )
                .apply(configure)
                .build()
            continuation.invokeOnCancellation { request.cancel() }
            request.start()
        }
    }

    private suspend fun executeOkHttp(request: Request): String =
        kickAuthOkHttpClient.newCall(request).useCancellable { response ->
            if (response.isSuccessful) {
                response.body.boundedString(256 * 1024)
            } else {
                // Keep the body so callers can discriminate a real OAuth grant
                // rejection ("invalid_grant") from retryable backend failures
                // ("unauthorized" signature/clock errors).
                throw KickAuthRequestException.HttpFailure(
                    response.code,
                    body = runCatching { response.body.boundedString(64 * 1024) }.getOrNull(),
                )
            }
        }

    @RequiresApi(Build.VERSION_CODES.S)
    @RequiresExtension(extension = Build.VERSION_CODES.S, version = 7)
    private fun Pair<android.net.http.UrlResponseInfo, ByteArray>.asHttpEngineStringBody(): String {
        val statusCode = first.httpStatusCode
        if (statusCode in 200..299) {
            return String(second)
        }
        throw KickAuthRequestException.HttpFailure(statusCode, body = String(second))
    }

    private fun Pair<org.chromium.net.UrlResponseInfo, ByteArray>.asCronetStringBody(): String {
        val statusCode = first.httpStatusCode
        if (statusCode in 200..299) {
            return String(second)
        }
        throw KickAuthRequestException.HttpFailure(statusCode, body = String(second))
    }
}
