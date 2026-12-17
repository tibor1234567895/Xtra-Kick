package com.xtrakick.app.util

import android.net.http.HttpEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
import android.net.http.UrlResponseInfo
import android.os.Build
import android.os.ext.SdkExtensions
import dagger.Lazy
import okhttp3.OkHttpClient
import okhttp3.Request
import androidx.annotation.RequiresApi
import androidx.annotation.RequiresExtension
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.ensureActive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.internal.closeQuietly
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import org.chromium.net.CronetEngine
import org.chromium.net.CronetException
import org.chromium.net.UrlRequest as CronetUrlRequest
import org.chromium.net.UrlResponseInfo as CronetUrlResponseInfo
import java.util.concurrent.ExecutorService
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.WritableByteChannel
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

// Ported from https://github.com/crackededed/Xtra (NetworkUtils.kt), merged with the
// fork's original updater progress callback:
// - inactivity based timeouts for Cronet / Android HttpEngine requests (the deadline
//   resets whenever body bytes arrive, so long transfers are not cut off while stalled
//   connections do not hang forever)
// - progress reporting interceptors / callbacks
// - a coroutine cancellable wrapper around OkHttp Call.execute()
object NetworkUtils {
    internal suspend fun <T> awaitDownloadRequest(
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        start: (Continuation<T>, () -> Unit) -> (() -> Unit),
    ): T = coroutineScope {
        val deferred = CompletableDeferred<T>()
        val deadline = AtomicLong(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs))
        val callback = object : Continuation<T> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(result: Result<T>) {
                val _ = result.fold(deferred::complete, deferred::completeExceptionally)
            }
        }
        ensureActive()
        val cancel = start(callback) {
            deadline.set(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs))
        }
        val timeout = launch {
            while (isActive && !deferred.isCompleted) {
                val remaining = TimeUnit.NANOSECONDS.toMillis(deadline.get() - System.nanoTime())
                if (remaining <= 0L) {
                    cancel()
                    break
                }
                delay(remaining.coerceAtLeast(1L))
            }
        }
        try {
            deferred.await()
        } finally {
            timeout.cancel()
            // Keep the documented TLS cancellation grace, then await the concrete
            // request's terminal callback before a caller can close its output.
            withContext(NonCancellable) {
                if (!deferred.isCompleted) {
                    delay(2_000L)
                    if (!deferred.isCompleted) cancel()
                    deferred.join()
                }
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    @RequiresExtension(extension = Build.VERSION_CODES.S, version = 7)
    suspend fun downloadHttpEngine(
        engine: HttpEngine, url: String, executor: ExecutorService,
        range: String? = null, output: OutputStream? = null,
        onContentLength: ((Long) -> Unit)? = null,
    ): Pair<UrlResponseInfo, ByteArray> = awaitDownloadRequest { continuation, touch ->
        val request = engine.newUrlRequestBuilder(url, executor,
            HttpEngineUtils.byteArrayUrlCallback(continuation, ProgressListener { touch() }, output, onContentLength))
            .apply { if (range != null) addHeader("Range", range) }.build()
        val cancel: () -> Unit = { request.cancel() }
        request.start()
        cancel
    }

    suspend fun downloadCronet(
        engine: CronetEngine, url: String, executor: ExecutorService,
        range: String? = null, output: OutputStream? = null,
        onContentLength: ((Long) -> Unit)? = null,
    ): Pair<CronetUrlResponseInfo, ByteArray> = awaitDownloadRequest { continuation, touch ->
        val request = engine.newUrlRequestBuilder(url,
            ByteArrayCronetUrlCallback(continuation, ProgressListener { touch() }, output, onContentLength), executor)
            .apply { if (range != null) addHeader("Range", range) }.build()
        val cancel: () -> Unit = { request.cancel() }
        request.start()
        cancel
    }

    // With cancelCallOnCancellation = false the HTTP call finishes normally even when
    // the coroutine is cancelled; the caller's result is discarded. Used by downloads
    // whose segment writes are idempotent so that stopping a download does not
    // abruptly tear down many TLS connections at once.
    suspend fun <T> Call.useCancellable(cancelCallOnCancellation: Boolean = true, block: suspend (Response) -> T): T = coroutineScope {
        val call = this@useCancellable
        val cancellationWatcher = if (cancelCallOnCancellation) {
            launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    call.cancel()
                }
            }
        } else null
        try {
            withContext(Dispatchers.IO) { call.execute().use { block(it) } }
        } catch (error: Exception) {
            ensureActive()
            throw error
        } finally {
            cancellationWatcher?.cancel()
        }
    }

    private const val BYTE_BUFFER_CAPACITY = 32 * 1024
    private const val DEFAULT_TIMEOUT_MS = 20_000L
    internal const val DEFAULT_MAX_IN_MEMORY_BYTES = 16 * 1024 * 1024
    internal const val INITIAL_BUFFER_CAP_BYTES = 256 * 1024
    private val CANCELED_OOM_FALLBACK = IOException("The request was canceled!")

    internal fun ResponseBody.boundedBytes(maxBytes: Int = DEFAULT_MAX_IN_MEMORY_BYTES): ByteArray =
        readBounded(maxBytes) { bytes() }

    internal fun ResponseBody.boundedString(maxBytes: Int = DEFAULT_MAX_IN_MEMORY_BYTES): String =
        readBounded(maxBytes) { string() }

    private inline fun <T> ResponseBody.readBounded(maxBytes: Int, read: ResponseBody.() -> T): T = use {
        require(maxBytes >= 0) { "maxBytes must be non-negative: $maxBytes" }
        try {
            // request() buffers without consuming, including decoded gzip and chunked responses.
            if (contentLength() > maxBytes || source().request(maxBytes.toLong() + 1)) {
                throw IOException("Response body exceeds max in-memory size ($maxBytes bytes)")
            }
            read()
        } catch (oom: OutOfMemoryError) {
            throw IOException("Response body exceeded available memory ($maxBytes bytes)", oom)
        }
    }

    internal fun boundedResponseInterceptor(maxBytes: Int): Interceptor {
        require(maxBytes >= 0) { "maxBytes must be non-negative: $maxBytes" }
        return Interceptor { chain ->
            val response = chain.proceed(chain.request())
            val body = response.body
            if (body.contentLength() > maxBytes) {
                response.close()
                throw IOException("Response body exceeds max in-memory size ($maxBytes bytes)")
            }
            val limitedSource = object : ForwardingSource(body.source()) {
                private var totalRead = 0L

                override fun read(sink: Buffer, byteCount: Long): Long {
                    val read = super.read(sink, byteCount)
                    if (read > 0L) {
                        totalRead += read
                        if (totalRead > maxBytes) {
                            throw IOException("Response body exceeds max in-memory size ($maxBytes bytes)")
                        }
                    }
                    return read
                }
            }.buffer()
            val boundedBody = object : ResponseBody() {
                override fun contentType(): MediaType? = body.contentType()
                override fun contentLength(): Long = body.contentLength()
                override fun source(): BufferedSource = limitedSource
            }
            response.newBuilder().body(boundedBody).build()
        }
    }

    private class ExposedByteArrayOutputStream(initialCapacity: Int) : ByteArrayOutputStream(initialCapacity) {
        fun toByteArrayNoCopyIfExact(): ByteArray = when {
            count == 0 -> ByteArray(0)
            count == buf.size -> buf
            else -> toByteArray()
        }
    }

    internal fun resolveInitialHttpBufferCapacity(
        contentLength: Long,
        maxInMemoryBytes: Int = DEFAULT_MAX_IN_MEMORY_BYTES,
    ): Int {
        if (contentLength <= 0L) return 32
        val cap = minOf(maxInMemoryBytes.coerceAtLeast(32), INITIAL_BUFFER_CAP_BYTES).toLong()
        return contentLength.coerceAtMost(cap).toInt()
    }

    internal class BoundedResponseBodyAccumulator<Info>(
        private val continuation: Continuation<Pair<Info, ByteArray>>,
        private val progressListener: ProgressListener? = null,
        private val output: OutputStream? = null,
        private val onContentLength: ((Long) -> Unit)? = null,
        private val shouldFollowRedirect: (String?) -> Boolean = { true },
        private val maxInMemoryBytes: Int = DEFAULT_MAX_IN_MEMORY_BYTES,
    ) {
        private var buffer: ExposedByteArrayOutputStream? = null
        private var channel: WritableByteChannel? = null
        private var bytesRead = 0L
        private val resumed = AtomicBoolean(false)
        private val failureCause = AtomicReference<Throwable?>(null)

        private fun releaseBuffers() {
            // Release channel before buffer so WritableByteChannelImpl does not pin the byte array;
            // never close channel because it may wrap a caller-supplied OutputStream.
            channel = null
            buffer = null
        }

        private fun wrapOom(message: String, oom: OutOfMemoryError): Throwable =
            try {
                IOException(message, oom)
            } catch (_: OutOfMemoryError) {
                oom
            }

        private fun resumeFailure(error: Throwable) {
            releaseBuffers()
            if (resumed.compareAndSet(false, true)) {
                try {
                    continuation.resumeWithException(error)
                } catch (_: OutOfMemoryError) {
                    // Last-resort guard: never allow OOM to unwind back into JNI callbacks.
                }
            }
        }

        private fun abort(cancelRequest: () -> Unit, error: Throwable) {
            releaseBuffers()
            failureCause.compareAndSet(null, error)
            cancelRequest()
        }

        fun onRedirect(newLocationUrl: String?, follow: () -> Unit, cancel: () -> Unit) {
            try {
                if (shouldFollowRedirect(newLocationUrl)) {
                    follow()
                } else {
                    cancel()
                }
            } catch (oom: OutOfMemoryError) {
                releaseBuffers()
                abort(cancel, wrapOom("Out of memory evaluating redirect", oom))
            }
        }

        fun onResponseStarted(
            readContentLength: () -> Long,
            startRead: (ByteBuffer) -> Unit,
            cancel: () -> Unit,
        ) {
            try {
                val contentLength = readContentLength()
                onContentLength?.invoke(contentLength)
                if (output == null && contentLength > maxInMemoryBytes) {
                    abort(cancel, IOException("Response body exceeds max in-memory size ($maxInMemoryBytes bytes)"))
                    return
                }
                val target: OutputStream = output ?: ExposedByteArrayOutputStream(
                    resolveInitialHttpBufferCapacity(contentLength, maxInMemoryBytes)
                ).also { buffer = it }
                channel = Channels.newChannel(target)
                startRead(ByteBuffer.allocateDirect(BYTE_BUFFER_CAPACITY))
            } catch (oom: OutOfMemoryError) {
                releaseBuffers()
                abort(cancel, wrapOom("Out of memory starting HTTP response", oom))
            }
        }

        fun onReadCompleted(
            byteBuffer: ByteBuffer,
            continueRead: (ByteBuffer) -> Unit,
            cancel: () -> Unit,
        ) {
            try {
                byteBuffer.flip()
                val count = byteBuffer.remaining()
                if (output == null && bytesRead + count > maxInMemoryBytes) {
                    abort(cancel, IOException("Response body exceeds max in-memory size ($maxInMemoryBytes bytes)"))
                    return
                }
                channel?.write(byteBuffer)
                bytesRead += count
                byteBuffer.clear()
                progressListener?.update(bytesRead.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                continueRead(byteBuffer)
            } catch (error: IOException) {
                abort(cancel, error)
            } catch (oom: OutOfMemoryError) {
                releaseBuffers()
                abort(cancel, wrapOom("Out of memory reading HTTP response", oom))
            }
        }

        fun onSucceeded(info: Info) {
            try {
                val body = if (output != null) ByteArray(0) else buffer?.toByteArrayNoCopyIfExact() ?: ByteArray(0)
                releaseBuffers()
                val result = Pair(info, body)
                if (resumed.compareAndSet(false, true)) {
                    continuation.resume(result)
                }
            } catch (oom: OutOfMemoryError) {
                releaseBuffers()
                resumeFailure(wrapOom("Out of memory finalizing HTTP response", oom))
            }
        }

        fun onFailed(error: Throwable) {
            resumeFailure(failureCause.get() ?: error)
        }

        fun onCanceled() {
            releaseBuffers()
            val cause = failureCause.get() ?: try {
                IOException("The request was canceled!")
            } catch (_: OutOfMemoryError) {
                CANCELED_OOM_FALLBACK
            }
            resumeFailure(cause)
        }
    }

    fun interface ProgressListener {
        fun update(bytesRead: Int)
    }

    // Byte-array Cronet callback with redirect following and optional progress
    // reporting. Unlike the apihelpers ByteArrayCronetCallback, this exposes the
    // bytes read so far so callers can show download progress.
    class ByteArrayCronetUrlCallback(
        continuation: Continuation<Pair<CronetUrlResponseInfo, ByteArray>>,
        progressListener: ProgressListener? = null,
        output: OutputStream? = null,
        onContentLength: ((Long) -> Unit)? = null,
        shouldFollowRedirect: (String?) -> Boolean = { true },
        maxInMemoryBytes: Int = DEFAULT_MAX_IN_MEMORY_BYTES,
    ) : CronetUrlRequest.Callback() {
        private val accumulator = BoundedResponseBodyAccumulator(
            continuation = continuation,
            progressListener = progressListener,
            output = output,
            onContentLength = onContentLength,
            shouldFollowRedirect = shouldFollowRedirect,
            maxInMemoryBytes = maxInMemoryBytes,
        )

        override fun onRedirectReceived(request: CronetUrlRequest, info: CronetUrlResponseInfo, newLocationUrl: String) {
            accumulator.onRedirect(newLocationUrl, follow = request::followRedirect, cancel = request::cancel)
        }

        override fun onResponseStarted(request: CronetUrlRequest, info: CronetUrlResponseInfo) {
            accumulator.onResponseStarted(
                readContentLength = {
                    info.allHeaders.entries.firstOrNull { it.key.equals("Content-Length", true) }
                        ?.value?.firstOrNull()?.toLongOrNull() ?: -1L
                },
                startRead = request::read,
                cancel = request::cancel,
            )
        }

        override fun onReadCompleted(request: CronetUrlRequest, info: CronetUrlResponseInfo, byteBuffer: ByteBuffer) {
            accumulator.onReadCompleted(byteBuffer, continueRead = request::read, cancel = request::cancel)
        }

        override fun onSucceeded(request: CronetUrlRequest, info: CronetUrlResponseInfo) {
            accumulator.onSucceeded(info)
        }

        override fun onFailed(request: CronetUrlRequest, info: CronetUrlResponseInfo?, error: CronetException) {
            accumulator.onFailed(error)
        }

        override fun onCanceled(request: CronetUrlRequest, info: CronetUrlResponseInfo?) {
            accumulator.onCanceled()
        }
    }

    suspend fun Call.executeAsync(): Response =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation {
                this.cancel()
            }
            this.enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: okio.IOException,
                    ) {
                        continuation.resumeWithException(e)
                    }

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        continuation.resume(response) { _, value, _ ->
                            value.closeQuietly()
                        }
                    }
                },
            )
        }

    /**
     * Typed [Any] on purpose; guard use sites with `http is HttpEngine`. A suspend function keeps
     * locals across suspension points and restores them with a cast to their declared type on every
     * resume. A local declared as [HttpEngine] therefore throws NoClassDefFoundError after an OkHttp
     * or Cronet suspension on devices without the class (b223, Android 10-13).
     */
    fun resolveHttpEngine(networkLibrary: String?, httpEngine: Lazy<HttpEngine>?): Any? {
        if (networkLibrary != "HttpEngine" || !HttpEngineAvailability.isAvailable) return null
        return runCatching { httpEngine?.get() }.getOrNull()
    }

    fun resolveCronetEngine(networkLibrary: String?, cronetEngine: Lazy<CronetEngine>?): CronetEngine? {
        if (networkLibrary != "Cronet") return null
        return runCatching { cronetEngine?.get() }.getOrNull()
    }

    /**
     * Small-file GET across the three engines with a 20s timeout, redirect following,
     * and OkHttp fallback. Cancellable.
     */
    suspend fun fetchBytesRaw(
        httpEngine: Lazy<HttpEngine>?,
        cronetEngine: Lazy<CronetEngine>?,
        executor: ExecutorService,
        okHttp: OkHttpClient,
        networkLibrary: String?,
        url: String,
    ): Pair<Int, ByteArray> {
        val http = resolveHttpEngine(networkLibrary, httpEngine)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= 7 &&
            http is HttpEngine) {
            val response = withTimeout(DEFAULT_TIMEOUT_MS) {
                suspendCancellableCoroutine { continuation ->
                    val request = http.newUrlRequestBuilder(
                        url,
                        executor,
                        HttpEngineUtils.byteArrayUrlCallback(continuation)
                    ).build()
                    continuation.invokeOnCancellation { request.cancel() }
                    request.start()
                }
            }
            return response.first.httpStatusCode to response.second
        }
        val cronet = resolveCronetEngine(networkLibrary, cronetEngine)
        if (cronet != null) {
            val response = withTimeout(DEFAULT_TIMEOUT_MS) {
                suspendCancellableCoroutine { continuation ->
                    val request = cronet.newUrlRequestBuilder(
                        url,
                        getByteArrayCronetCallback(continuation),
                        executor
                    ).build()
                    continuation.invokeOnCancellation { request.cancel() }
                    request.start()
                }
            }
            return response.first.httpStatusCode to response.second
        }
        return withTimeout(DEFAULT_TIMEOUT_MS) {
            okHttp.newCall(Request.Builder().url(url).build()).useCancellable { response ->
                response.code to response.body.boundedBytes()
            }
        }
    }
}
