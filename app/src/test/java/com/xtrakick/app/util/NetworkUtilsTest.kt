package com.xtrakick.app.util

import android.app.Application
import android.net.http.HeaderBlock
import android.net.http.UrlResponseInfo as HttpEngineUrlResponseInfo
import android.os.Build
import com.xtrakick.app.di.AppModule
import com.xtrakick.app.util.NetworkUtils.boundedBytes
import com.xtrakick.app.util.NetworkUtils.boundedString
import com.xtrakick.app.util.NetworkUtils.useCancellable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.buffer
import org.chromium.net.UrlRequest as CronetUrlRequest
import org.chromium.net.UrlResponseInfo as CronetUrlResponseInfo
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.util.AbstractMap
import java.util.concurrent.ThreadPoolExecutor
import kotlin.concurrent.thread
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@Config(application = Application::class)
@RunWith(RobolectricTestRunner::class)
class NetworkUtilsTest {
    @Test
    fun okHttpBoundsDecodedResponsesEvenWithoutContentLength() {
        val exact = Buffer().writeUtf8("abcd").asResponseBody()
        assertArrayEquals("abcd".toByteArray(), exact.boundedBytes(4))
        val chunked = Buffer().writeUtf8("abcde").asResponseBody()
        org.junit.Assert.assertThrows(IOException::class.java) { chunked.boundedString(4) }
        val oversized = Buffer().asResponseBody(contentLength = 100L)
        org.junit.Assert.assertThrows(IOException::class.java) { oversized.boundedBytes(4) }
        assertEquals("abcd", Buffer().writeUtf8("\uFEFFabcd").asResponseBody().boundedString(7))
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            Buffer().writeUtf8("a").asResponseBody().boundedBytes(-1)
        }
    }

    @Test
    fun boundedResponseInterceptorRejectsOversizedHeaderAndStream() {
        val client = OkHttpClient.Builder()
            .addInterceptor(NetworkUtils.boundedResponseInterceptor(4))
            .addInterceptor { chain ->
                val body = when (chain.request().url.encodedPath) {
                    "/header" -> Buffer().writeUtf8("ab").asResponseBody(contentLength = 10L)
                    "/stream" -> Buffer().writeUtf8("abcde").asResponseBody(contentLength = -1L)
                    else -> Buffer().writeUtf8("abcd").asResponseBody(contentLength = -1L)
                }
                okhttp3.Response.Builder()
                    .request(chain.request())
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body)
                    .build()
            }
            .build()

        client.newCall(Request.Builder().url("https://example.invalid/ok").build()).execute().use {
            assertEquals("abcd", it.body.string())
        }
        org.junit.Assert.assertThrows(IOException::class.java) {
            client.newCall(Request.Builder().url("https://example.invalid/header").build()).execute().close()
        }
        client.newCall(Request.Builder().url("https://example.invalid/stream").build()).execute().use { resp ->
            org.junit.Assert.assertThrows(IOException::class.java) { resp.body.string() }
        }
    }

    @Test
    fun gzipExpandedResponsesAreRejectedAndClosedByBoundedReadsAndInterceptor() {
        val expanded = "a".repeat(256)
        val compressed = java.io.ByteArrayOutputStream().apply {
            java.util.zip.GZIPOutputStream(this).use { it.write(expanded.toByteArray()) }
        }.toByteArray()
        assertTrue(compressed.size < 64)

        var closed = false
        val trackedGzipBody = object : okhttp3.ResponseBody() {
            private val gzipSource = okio.GzipSource(Buffer().write(compressed)).buffer()
            override fun contentType() = null
            override fun contentLength(): Long = -1L
            override fun source(): okio.BufferedSource = gzipSource
            override fun close() {
                closed = true
                super.close()
            }
        }
        org.junit.Assert.assertThrows(IOException::class.java) { trackedGzipBody.boundedString(64) }
        assertTrue(closed)

        ServerSocket(0).use { server ->
            val peer = thread(isDaemon = true) {
                server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    while (!reader.readLine().isNullOrEmpty()) { }
                    val out = socket.getOutputStream()
                    out.write(
                        (
                            "HTTP/1.1 200 OK\r\n" +
                                "Content-Encoding: gzip\r\n" +
                                "Content-Length: ${compressed.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            ).toByteArray()
                    )
                    out.write(compressed)
                    out.flush()
                }
            }
            val client = OkHttpClient.Builder()
                .addInterceptor(NetworkUtils.boundedResponseInterceptor(64))
                .build()
            try {
                client.newCall(Request.Builder().url("http://127.0.0.1:${server.localPort}/gzip").build()).execute().use { resp ->
                    org.junit.Assert.assertThrows(IOException::class.java) { resp.body.string() }
                }
            } finally {
                client.dispatcher.executorService.shutdownNow()
                client.connectionPool.evictAll()
                peer.join(2_000)
            }
        }
    }

    @Test
    fun downloadDeadlineCancelsTheConcreteRequest() = runBlocking {
        var cancellations = 0
        val error = runCatching {
            NetworkUtils.awaitDownloadRequest<Unit>(timeoutMs = 10) { continuation, _ ->
                val cancel: () -> Unit = {
                    cancellations++
                    continuation.resumeWithException(IOException("Timed out"))
                }
                cancel
            }
        }.exceptionOrNull()
        assertTrue(error is IOException)
        assertEquals(1, cancellations)
    }

    @Test
    fun cancelledDownloadWaitsForTerminalCallbackBeforeReturning() = runBlocking {
        val started = CompletableDeferred<Continuation<Unit>>()
        val cancellationRequested = CompletableDeferred<Unit>()
        val transfer = launch {
            NetworkUtils.awaitDownloadRequest<Unit> { continuation, _ ->
                started.complete(continuation)
                val cancel: () -> Unit = { cancellationRequested.complete(Unit) }
                cancel
            }
        }
        withTimeout(5_000L) {
            val terminal = started.await()
            transfer.cancel()
            cancellationRequested.await()
            assertFalse(transfer.isCompleted)
            terminal.resume(Unit)
            transfer.join()
        }
    }

    @Test
    fun cancellationClosesSocketWhileReadingBody() = runBlocking {
        ServerSocket(0).use { server ->
            val bodyStarted = CompletableDeferred<Unit>()
            val disconnected = CompletableDeferred<Int>()
            val peer = thread(isDaemon = true) {
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    val input = socket.getInputStream().bufferedReader()
                    while (!input.readLine().isNullOrEmpty()) { }
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\nx".toByteArray())
                        flush()
                    }
                    disconnected.complete(input.read())
                }
            }
            val client = OkHttpClient()
            try {
                val transfer = async(Dispatchers.IO) {
                    client.newCall(Request.Builder().url("http://127.0.0.1:${server.localPort}").build())
                        .useCancellable {
                            bodyStarted.complete(Unit)
                            it.body.string()
                        }
                }
                withTimeout(5000) {
                    bodyStarted.await()
                    transfer.cancelAndJoin()
                    assertEquals(-1, disconnected.await())
                }
            } finally {
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdownNow()
                peer.join(1000)
            }
        }
    }

    @Test
    fun byteArrayCronetCallbackRejectsOversizedContentLengthWithoutThrowing() {
        val result = runCronetCallback(
            headers = mapOf("Content-Length" to listOf("128")),
            chunks = emptyList(),
            maxInMemoryBytes = 64,
        )
        assertTrue(result.exceptionOrNull() is IOException)
    }

    @Test
    fun byteArrayCronetCallbackRejectsOversizedStreamedBodyWithoutThrowing() {
        val result = runCronetCallback(
            headers = emptyMap(),
            chunks = listOf(ByteArray(40) { 1 }, ByteArray(40) { 2 }),
            maxInMemoryBytes = 64,
        )
        assertTrue(result.exceptionOrNull() is IOException)
    }

    @Test
    fun byteArrayCronetCallbackAllowsLargeBodyWhenStreamingToOutput() {
        val buffer = ByteArrayOutputStream()
        var closed = false
        val output = object : OutputStream() {
            override fun write(b: Int) = buffer.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) = buffer.write(b, off, len)
            override fun close() {
                closed = true
                buffer.close()
            }
        }
        val payload = ByteArray(100) { it.toByte() }
        val result = runCronetCallback(
            headers = mapOf("Content-Length" to listOf("100")),
            chunks = listOf(payload),
            output = output,
            maxInMemoryBytes = 64,
        )
        assertTrue(result.isSuccess)
        assertEquals(0, result.getOrThrow().second.size)
        assertArrayEquals(payload, buffer.toByteArray())
        assertFalse(closed)
    }

    private fun runCronetCallback(
        headers: Map<String, List<String>>,
        chunks: List<ByteArray>,
        output: OutputStream? = null,
        maxInMemoryBytes: Int = 64,
    ): Result<Pair<CronetUrlResponseInfo, ByteArray>> {
        var outcome: Result<Pair<CronetUrlResponseInfo, ByteArray>>? = null
        val continuation = object : Continuation<Pair<CronetUrlResponseInfo, ByteArray>> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(result: Result<Pair<CronetUrlResponseInfo, ByteArray>>) {
                outcome = result
            }
        }
        val callback = NetworkUtils.ByteArrayCronetUrlCallback(
            continuation = continuation,
            output = output,
            maxInMemoryBytes = maxInMemoryBytes,
        )
        val info = fakeCronetResponseInfo(headers)
        var canceled = false
        var pendingBuffer: ByteBuffer? = null
        val request = fakeCronetRequest(
            onCancel = { canceled = true },
            onRead = { pendingBuffer = it },
            isDoneCheck = { canceled },
        )

        callback.onResponseStarted(request, info)
        if (canceled) {
            callback.onCanceled(request, info)
            return outcome!!
        }
        for (chunk in chunks) {
            val buf = pendingBuffer!!
            buf.put(chunk)
            callback.onReadCompleted(request, info, buf)
            if (canceled) {
                callback.onCanceled(request, info)
                return outcome!!
            }
        }
        callback.onSucceeded(request, info)
        return outcome!!
    }

    @Test
    fun cronetStreamsBeyondDefaultLimitWithKnownAndUnknownContentLength() {
        val chunk = ByteArray(32 * 1024) { 7 }
        val chunks = List(544) { chunk }
        val expectedBytes = chunk.size.toLong() * chunks.size
        for (headers in listOf(emptyMap(), mapOf("Content-Length" to listOf(expectedBytes.toString())))) {
            var written = 0L
            val output = object : OutputStream() {
                override fun write(value: Int) { written++ }
                override fun write(bytes: ByteArray, offset: Int, length: Int) { written += length }
            }
            val result = runCronetCallback(headers, chunks, output, NetworkUtils.DEFAULT_MAX_IN_MEMORY_BYTES)
            assertTrue(result.isSuccess)
            assertEquals(0, result.getOrThrow().second.size)
            assertEquals(expectedBytes, written)
        }
    }

    private fun fakeCronetResponseInfo(headers: Map<String, List<String>>): CronetUrlResponseInfo =
        object : CronetUrlResponseInfo() {
            override fun getHttpStatusCode(): Int = 200
            override fun getReceivedByteCount(): Long = 0L
            override fun getHttpStatusText(): String = "OK"
            override fun getNegotiatedProtocol(): String = "h2"
            override fun getProxyServer(): String = ""
            override fun getUrl(): String = "https://example.com"
            override fun getAllHeadersAsList(): List<Map.Entry<String, String>> =
                headers.flatMap { (k, values) -> values.map { AbstractMap.SimpleEntry(k, it) } }
            override fun getUrlChain(): List<String> = listOf("https://example.com")
            override fun getAllHeaders(): Map<String, List<String>> = headers
            override fun wasCached(): Boolean = false
        }

    @Test
    fun resolveInitialHttpBufferCapacityClampsAndHandlesNonPositiveBounds() {
        assertEquals(32, NetworkUtils.resolveInitialHttpBufferCapacity(-1L))
        assertEquals(32, NetworkUtils.resolveInitialHttpBufferCapacity(0L))
        assertEquals(1024, NetworkUtils.resolveInitialHttpBufferCapacity(1024L))
        assertEquals(
            NetworkUtils.INITIAL_BUFFER_CAP_BYTES,
            NetworkUtils.resolveInitialHttpBufferCapacity(50L * 1024 * 1024),
        )
        assertEquals(32, NetworkUtils.resolveInitialHttpBufferCapacity(1024L, maxInMemoryBytes = 0))
    }

    @Test
    fun byteArrayCronetCallbackCatchesOutOfMemoryErrorDuringStreamWrite() {
        val oomStream = object : OutputStream() {
            override fun write(b: Int) {
                throw OutOfMemoryError("simulated heap exhaustion")
            }
            override fun write(b: ByteArray, off: Int, len: Int) {
                throw OutOfMemoryError("simulated heap exhaustion")
            }
        }
        val result = runCronetCallback(
            headers = emptyMap(),
            chunks = listOf(ByteArray(16) { 7 }),
            output = oomStream,
            maxInMemoryBytes = 64,
        )
        val error = result.exceptionOrNull()
        assertTrue(error is IOException)
        assertTrue(error?.cause is OutOfMemoryError)
    }

    @Test
    fun accumulatorCatchesOutOfMemoryErrorInRedirectAndHeaderRead() {
        var redirectOutcome: Result<Pair<String, ByteArray>>? = null
        val redirectAccumulator = NetworkUtils.BoundedResponseBodyAccumulator<String>(
            continuation = object : Continuation<Pair<String, ByteArray>> {
                override val context = EmptyCoroutineContext
                override fun resumeWith(result: Result<Pair<String, ByteArray>>) {
                    redirectOutcome = result
                }
            },
            shouldFollowRedirect = { throw OutOfMemoryError("redirect oom") },
        )
        var redirectCanceled = false
        redirectAccumulator.onRedirect(
            newLocationUrl = "https://example.com/next",
            follow = { error("unexpected follow") },
            cancel = { redirectCanceled = true },
        )
        assertTrue(redirectCanceled)
        redirectAccumulator.onCanceled()
        assertTrue(redirectOutcome?.exceptionOrNull() is IOException)
        assertTrue(redirectOutcome?.exceptionOrNull()?.cause is OutOfMemoryError)

        var headerOutcome: Result<Pair<String, ByteArray>>? = null
        val headerAccumulator = NetworkUtils.BoundedResponseBodyAccumulator<String>(
            continuation = object : Continuation<Pair<String, ByteArray>> {
                override val context = EmptyCoroutineContext
                override fun resumeWith(result: Result<Pair<String, ByteArray>>) {
                    headerOutcome = result
                }
            },
        )
        var headerCanceled = false
        headerAccumulator.onResponseStarted(
            readContentLength = { throw OutOfMemoryError("headers oom") },
            startRead = { error("unexpected startRead") },
            cancel = { headerCanceled = true },
        )
        assertTrue(headerCanceled)
        headerAccumulator.onCanceled()
        assertTrue(headerOutcome?.exceptionOrNull() is IOException)
        assertTrue(headerOutcome?.exceptionOrNull()?.cause is OutOfMemoryError)
    }

    @Test
    fun getByteArrayCronetCallbackRejectsOversizedAndBlockedRedirect() {
        var oversizedOutcome: Result<Pair<CronetUrlResponseInfo, ByteArray>>? = null
        val oversizedCallback = getByteArrayCronetCallback(
            continuation = object : Continuation<Pair<CronetUrlResponseInfo, ByteArray>> {
                override val context = EmptyCoroutineContext
                override fun resumeWith(result: Result<Pair<CronetUrlResponseInfo, ByteArray>>) {
                    oversizedOutcome = result
                }
            },
        )
        val oversizedInfo = fakeCronetResponseInfo(mapOf("Content-Length" to listOf((32L * 1024 * 1024).toString())))
        var oversizedCanceled = false
        val oversizedRequest = fakeCronetRequest(
            onCancel = { oversizedCanceled = true },
            isDoneCheck = { oversizedCanceled },
        )
        oversizedCallback.onResponseStarted(oversizedRequest, oversizedInfo)
        assertTrue(oversizedCanceled)
        oversizedCallback.onCanceled(oversizedRequest, oversizedInfo)
        assertTrue(oversizedOutcome?.exceptionOrNull() is IOException)

        var redirectFollowed = false
        var redirectCanceled = false
        val redirectCallback = getByteArrayCronetCallback(
            continuation = object : Continuation<Pair<CronetUrlResponseInfo, ByteArray>> {
                override val context = EmptyCoroutineContext
                override fun resumeWith(result: Result<Pair<CronetUrlResponseInfo, ByteArray>>) = Unit
            },
            shouldFollowRedirect = { false },
        )
        val redirectRequest = fakeCronetRequest(
            onCancel = { redirectCanceled = true },
            onFollowRedirect = { redirectFollowed = true },
            isDoneCheck = { redirectCanceled },
        )
        redirectCallback.onRedirectReceived(redirectRequest, fakeCronetResponseInfo(emptyMap()), "https://evil.example/")
        assertFalse(redirectFollowed)
        assertTrue(redirectCanceled)
    }

    private fun fakeCronetRequest(
        onCancel: () -> Unit = {},
        onFollowRedirect: () -> Unit = {},
        onRead: (ByteBuffer) -> Unit = {},
        isDoneCheck: () -> Boolean = { false },
    ): CronetUrlRequest = object : CronetUrlRequest() {
        override fun cancel() = onCancel()
        override fun followRedirect() = onFollowRedirect()
        override fun getStatus(listener: StatusListener?) = Unit
        override fun read(buffer: ByteBuffer) = onRead(buffer)
        override fun start() = Unit
        override fun isDone(): Boolean = isDoneCheck()
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
    fun httpEngineByteArrayAccumulatorEnforcesSizeLimitAndParsesHeaders() {
        var outcome: Result<Pair<HttpEngineUrlResponseInfo, ByteArray>>? = null
        val continuation = object : Continuation<Pair<HttpEngineUrlResponseInfo, ByteArray>> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(result: Result<Pair<HttpEngineUrlResponseInfo, ByteArray>>) {
                outcome = result
            }
        }
        assertNotNull(HttpEngineUtils.byteArrayUrlCallback(continuation))
        val accumulator = HttpEngineUtils.createByteArrayAccumulator(
            continuation = continuation,
            shouldFollowRedirect = { it.startsWith("https://allowed.example") },
            maxInMemoryBytes = 32,
        )
        val info = object : HttpEngineUrlResponseInfo() {
            override fun getHttpStatusCode(): Int = 200
            override fun getHttpStatusText(): String = "OK"
            override fun getNegotiatedProtocol(): String = "h2"
            override fun getReceivedByteCount(): Long = 0L
            override fun getUrl(): String = "https://example.com"
            override fun getUrlChain(): List<String> = listOf("https://example.com")
            override fun wasCached(): Boolean = false
            override fun getHeaders(): HeaderBlock = object : HeaderBlock() {
                override fun getAsList(): List<Map.Entry<String, String>> =
                    listOf(AbstractMap.SimpleEntry("content-length", "128"))
                override fun getAsMap(): Map<String, List<String>> =
                    mapOf("content-length" to listOf("128"))
            }
        }
        assertEquals(128L, HttpEngineUtils.extractContentLength(info))

        var redirectCanceled = false
        accumulator.onRedirect(
            newLocationUrl = "https://blocked.example",
            follow = { error("unexpected follow") },
            cancel = { redirectCanceled = true },
        )
        assertTrue(redirectCanceled)

        var canceled = false
        accumulator.onResponseStarted(
            readContentLength = { HttpEngineUtils.extractContentLength(info) },
            startRead = { error("unexpected startRead") },
            cancel = { canceled = true },
        )
        assertTrue(canceled)
        accumulator.onCanceled()
        assertTrue(outcome?.exceptionOrNull() is IOException)
    }

    @Test
    fun accumulatorExactBufferTerminalGuardsAndOomOnTerminalCallbacks() {
        val results = mutableListOf<Result<Pair<String, ByteArray>>>()
        val exactAccumulator = NetworkUtils.BoundedResponseBodyAccumulator<String>(
            continuation = object : Continuation<Pair<String, ByteArray>> {
                override val context = EmptyCoroutineContext
                override fun resumeWith(result: Result<Pair<String, ByteArray>>) {
                    results.add(result)
                }
            },
        )
        var readBuf: ByteBuffer? = null
        exactAccumulator.onResponseStarted(
            readContentLength = { 16L },
            startRead = { readBuf = it },
            cancel = { error("unexpected cancel") },
        )
        val buf = readBuf!!
        val payload = ByteArray(16) { (it + 1).toByte() }
        buf.put(payload)
        exactAccumulator.onReadCompleted(buf, continueRead = { readBuf = it }, cancel = { error("unexpected cancel") })
        exactAccumulator.onSucceeded("ok")
        // Duplicate terminal signals must be ignored.
        exactAccumulator.onCanceled()
        exactAccumulator.onFailed(IOException("late error"))

        assertEquals(1, results.size)
        assertArrayEquals(payload, results[0].getOrThrow().second)

        // Unknown Content-Length with fewer bytes than the 32-byte initial buffer must trim cleanly.
        var shortOutcome: Result<Pair<String, ByteArray>>? = null
        val shortAccumulator = NetworkUtils.BoundedResponseBodyAccumulator<String>(
            continuation = object : Continuation<Pair<String, ByteArray>> {
                override val context = EmptyCoroutineContext
                override fun resumeWith(result: Result<Pair<String, ByteArray>>) {
                    shortOutcome = result
                }
            },
        )
        var shortBuf: ByteBuffer? = null
        shortAccumulator.onResponseStarted(
            readContentLength = { -1L },
            startRead = { shortBuf = it },
            cancel = { error("unexpected cancel") },
        )
        val shortPayload = ByteArray(10) { (it + 10).toByte() }
        shortBuf!!.put(shortPayload)
        shortAccumulator.onReadCompleted(shortBuf!!, continueRead = { shortBuf = it }, cancel = { error("unexpected cancel") })
        shortAccumulator.onSucceeded("short")
        val shortBytes = shortOutcome!!.getOrThrow().second
        assertEquals(10, shortBytes.size)
        assertArrayEquals(shortPayload, shortBytes)

        // Throwing OutOfMemoryError inside continuation.resume / resumeWithException must not escape.
        val oomOnSucceeded = NetworkUtils.BoundedResponseBodyAccumulator<String>(
            continuation = object : Continuation<Pair<String, ByteArray>> {
                override val context = EmptyCoroutineContext
                override fun resumeWith(result: Result<Pair<String, ByteArray>>) {
                    throw OutOfMemoryError("resume oom")
                }
            },
        )
        oomOnSucceeded.onResponseStarted(
            readContentLength = { 0L },
            startRead = { _ -> },
            cancel = { error("unexpected cancel") },
        )
        oomOnSucceeded.onSucceeded("ok")

        val oomOnFailedAndCanceled = NetworkUtils.BoundedResponseBodyAccumulator<String>(
            continuation = object : Continuation<Pair<String, ByteArray>> {
                override val context = EmptyCoroutineContext
                override fun resumeWith(result: Result<Pair<String, ByteArray>>) {
                    throw OutOfMemoryError("terminal failure oom")
                }
            },
        )
        oomOnFailedAndCanceled.onFailed(IOException("net error"))
        oomOnFailedAndCanceled.onCanceled()
    }

    @Test
    fun appModuleCronetExecutorIsBounded() {
        val executor = AppModule().providesCronetExecutor()
        try {
            assertTrue(executor is ThreadPoolExecutor)
            val pool = executor as ThreadPoolExecutor
            assertEquals(AppModule.CRONET_EXECUTOR_MAX_THREADS, pool.maximumPoolSize)
            assertTrue(pool.allowsCoreThreadTimeOut())
        } finally {
            executor.shutdownNow()
        }
    }
}
