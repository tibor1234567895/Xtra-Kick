package com.xtrakick.app.util

import android.net.http.HttpException
import android.net.http.UploadDataProvider
import android.net.http.UploadDataSink
import android.net.http.UrlRequest
import android.net.http.UrlResponseInfo
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.annotation.RequiresExtension
import java.io.OutputStream
import java.nio.ByteBuffer
import kotlin.coroutines.Continuation

@RequiresApi(Build.VERSION_CODES.S)
@RequiresExtension(extension = Build.VERSION_CODES.S, version = 7)
object HttpEngineUtils {
    private const val CONTENT_LENGTH_HEADER_NAME = "Content-Length"

    internal fun extractContentLength(info: UrlResponseInfo): Long =
        info.headers.asMap.entries
            .firstOrNull { it.key.equals(CONTENT_LENGTH_HEADER_NAME, true) }
            ?.value?.firstOrNull()?.toLongOrNull() ?: -1L

    internal fun createByteArrayAccumulator(
        continuation: Continuation<Pair<UrlResponseInfo, ByteArray>>,
        progressListener: NetworkUtils.ProgressListener? = null,
        output: OutputStream? = null,
        onContentLength: ((Long) -> Unit)? = null,
        shouldFollowRedirect: (String) -> Boolean = { true },
        maxInMemoryBytes: Int = NetworkUtils.DEFAULT_MAX_IN_MEMORY_BYTES,
    ): NetworkUtils.BoundedResponseBodyAccumulator<UrlResponseInfo> =
        NetworkUtils.BoundedResponseBodyAccumulator(
            continuation = continuation,
            progressListener = progressListener,
            output = output,
            onContentLength = onContentLength,
            shouldFollowRedirect = { url -> url != null && shouldFollowRedirect(url) },
            maxInMemoryBytes = maxInMemoryBytes,
        )

    fun byteArrayUrlCallback(
        continuation: Continuation<Pair<UrlResponseInfo, ByteArray>>,
        progressListener: NetworkUtils.ProgressListener? = null,
        output: OutputStream? = null,
        onContentLength: ((Long) -> Unit)? = null,
        shouldFollowRedirect: (String) -> Boolean = { true },
        maxInMemoryBytes: Int = NetworkUtils.DEFAULT_MAX_IN_MEMORY_BYTES,
    ): UrlRequest.Callback {
        val accumulator = createByteArrayAccumulator(
            continuation = continuation,
            progressListener = progressListener,
            output = output,
            onContentLength = onContentLength,
            shouldFollowRedirect = shouldFollowRedirect,
            maxInMemoryBytes = maxInMemoryBytes,
        )
        return object : UrlRequest.Callback {
            override fun onRedirectReceived(request: UrlRequest, info: UrlResponseInfo, newLocationUrl: String) {
                accumulator.onRedirect(newLocationUrl, follow = request::followRedirect, cancel = request::cancel)
            }

            override fun onResponseStarted(request: UrlRequest, info: UrlResponseInfo) {
                accumulator.onResponseStarted(
                    readContentLength = { extractContentLength(info) },
                    startRead = request::read,
                    cancel = request::cancel,
                )
            }

            override fun onReadCompleted(request: UrlRequest, info: UrlResponseInfo, byteBuffer: ByteBuffer) {
                accumulator.onReadCompleted(byteBuffer, continueRead = request::read, cancel = request::cancel)
            }

            override fun onSucceeded(request: UrlRequest, info: UrlResponseInfo) {
                accumulator.onSucceeded(info)
            }

            override fun onFailed(request: UrlRequest, info: UrlResponseInfo?, error: HttpException) {
                accumulator.onFailed(error)
            }

            override fun onCanceled(request: UrlRequest, info: UrlResponseInfo?) {
                accumulator.onCanceled()
            }
        }
    }

    fun byteArrayUploadProvider(data: ByteArray, offset: Int = 0, length: Int = data.size): UploadDataProvider {
        return object : UploadDataProvider() {
            private val mUploadBuffer = ByteBuffer.wrap(data, offset, length).slice()

            override fun getLength(): Long {
                return mUploadBuffer.limit().toLong()
            }

            override fun read(uploadDataSink: UploadDataSink, byteBuffer: ByteBuffer) {
                check(byteBuffer.hasRemaining())
                if (byteBuffer.remaining() >= mUploadBuffer.remaining()) {
                    byteBuffer.put(mUploadBuffer)
                } else {
                    val oldLimit = mUploadBuffer.limit()
                    mUploadBuffer.limit(mUploadBuffer.position() + byteBuffer.remaining())
                    byteBuffer.put(mUploadBuffer)
                    mUploadBuffer.limit(oldLimit)
                }
                uploadDataSink.onReadSucceeded(false)
            }

            override fun rewind(uploadDataSink: UploadDataSink) {
                mUploadBuffer.position(0)
                uploadDataSink.onRewindSucceeded()
            }
        }
    }
}
