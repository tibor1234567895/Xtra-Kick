package com.xtrakick.app.ui.common

import android.content.Context
import android.os.SystemClock
import android.util.LruCache
import coil3.annotation.ExperimentalCoilApi
import coil3.decode.BlackholeDecoder
import coil3.imageLoader
import coil3.network.HttpException
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.ImageResult
import coil3.request.crossfade
import coil3.request.error
import coil3.request.placeholder
import coil3.request.target
import coil3.result
import coil3.target.ImageViewTarget
import com.xtrakick.app.R
import com.xtrakick.app.util.KickApiHelper
import java.lang.ref.WeakReference
import java.util.Locale

private const val MISSING_THUMBNAIL_RETRY_DELAY_MS = 30_000L
private val missingThumbnails = LruCache<String, Long>(128)

private fun backoffKey(url: String) =
    url.trim().substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)

private fun retryDelayForKey(key: String) = (missingThumbnails.get(key) ?: 0L) - SystemClock.elapsedRealtime()

private fun retryDelay(url: String) = retryDelayForKey(backoffKey(url))

internal fun isThumbnailBackedOff(url: String): Boolean =
    KickApiHelper.isStaticKickChannelThumbnailUrl(url) && retryDelay(url) > 0

internal fun clearMissingThumbnailsCache() {
    missingThumbnails.evictAll()
}

private fun retryVisiblePreview(result: ImageResult, url: String, delayMs: Long) {
    val target = (result.request.target as? ImageViewTarget)?.view ?: return
    val previous = WeakReference(result)
    target.postDelayed({
        val bound = previous.get() ?: return@postDelayed
        val view = (bound.request.target as? ImageViewTarget)?.view ?: return@postDelayed
        if (!view.isAttachedToWindow || view.result !== bound) return@postDelayed
        val remaining = retryDelay(url)
        if (remaining > 0) {
            retryVisiblePreview(bound, url, remaining)
        } else {
            val retry = streamThumbnailRequest(view.context, url, retryOnce = false)
                .placeholder(R.drawable.stream_preview_unavailable)
                .crossfade(true)
                .target(view)
                .build()
            view.context.imageLoader.enqueue(retry)
        }
    }, delayMs)
}

internal fun streamThumbnailRequest(
    context: Context,
    url: String,
    cacheKey: String = KickApiHelper.getThumbnailCacheKey(),
    retryOnce: Boolean = true,
): ImageRequest.Builder {
    val builder = ImageRequest.Builder(context)
    if (KickApiHelper.isStaticKickChannelThumbnailUrl(url)) {
        val key = backoffKey(url)
        val remaining = retryDelayForKey(key)
        if (remaining > 0) {
            if (retryOnce) {
                builder.listener(onSuccess = { _, result ->
                    retryVisiblePreview(result, url, retryDelayForKey(key).coerceAtLeast(0L))
                })
            }
            return builder.data(R.drawable.stream_preview_unavailable)
        }
        builder.error(R.drawable.stream_preview_unavailable)
            .listener(
                onSuccess = { _, _ -> missingThumbnails.remove(key) },
                onError = { _, result ->
                    if ((result.throwable as? HttpException)?.response?.code == 404) {
                        missingThumbnails.put(key, SystemClock.elapsedRealtime() + MISSING_THUMBNAIL_RETRY_DELAY_MS)
                        if (retryOnce) retryVisiblePreview(result, url, MISSING_THUMBNAIL_RETRY_DELAY_MS)
                    }
                },
            )
    }
    return builder.data(url)
        .memoryCacheKeyExtra("minutes", cacheKey)
        .diskCacheKey("$url#$cacheKey")
        .diskCachePolicy(CachePolicy.ENABLED)
}

@OptIn(ExperimentalCoilApi::class)
internal fun streamThumbnailPrefetchRequest(context: Context, url: String, cacheKey: String): ImageRequest =
    streamThumbnailRequest(context, url, cacheKey, retryOnce = false)
        .memoryCachePolicy(CachePolicy.DISABLED)
        .decoderFactory(BlackholeDecoder.Factory())
        .build()
