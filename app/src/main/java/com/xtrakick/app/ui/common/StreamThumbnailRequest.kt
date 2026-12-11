package com.xtrakick.app.ui.common

import android.content.Context
import coil3.annotation.ExperimentalCoilApi
import coil3.decode.BlackholeDecoder
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import com.xtrakick.app.util.KickApiHelper

internal fun streamThumbnailRequest(
    context: Context,
    url: String,
    cacheKey: String = KickApiHelper.getThumbnailCacheKey(),
): ImageRequest.Builder = ImageRequest.Builder(context)
    .data(url)
    .memoryCacheKeyExtra("minutes", cacheKey)
    .diskCacheKey("$url#$cacheKey")
    .diskCachePolicy(CachePolicy.ENABLED)

@OptIn(ExperimentalCoilApi::class)
internal fun streamThumbnailPrefetchRequest(context: Context, url: String, cacheKey: String): ImageRequest =
    streamThumbnailRequest(context, url, cacheKey)
        .memoryCachePolicy(CachePolicy.DISABLED)
        .decoderFactory(BlackholeDecoder.Factory())
        .build()
