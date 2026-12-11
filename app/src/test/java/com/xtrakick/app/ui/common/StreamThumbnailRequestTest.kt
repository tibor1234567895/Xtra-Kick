package com.xtrakick.app.ui.common

import android.app.Application
import coil3.annotation.ExperimentalCoilApi
import coil3.decode.BlackholeDecoder
import coil3.request.CachePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@Config(application = Application::class)
@RunWith(RobolectricTestRunner::class)
class StreamThumbnailRequestTest {
    @OptIn(ExperimentalCoilApi::class)
    @Test
    fun prefetchWarmsTheSameFreshBytesAsVisibleRowsWithoutDecodingOrRetainingImages() {
        val context = RuntimeEnvironment.getApplication()
        val url = "https://example.com/thumbnail.webp"
        val warm = streamThumbnailPrefetchRequest(context, url, "100")
        val visible = streamThumbnailRequest(context, url, "100").build()
        val refreshed = streamThumbnailRequest(context, url, "105").build()

        assertEquals(visible.diskCacheKey, warm.diskCacheKey)
        assertEquals(CachePolicy.ENABLED, warm.diskCachePolicy)
        assertEquals(CachePolicy.ENABLED, visible.diskCachePolicy)
        assertEquals(CachePolicy.DISABLED, warm.memoryCachePolicy)
        assertTrue(warm.decoderFactory is BlackholeDecoder.Factory)
        assertNull(visible.decoderFactory)
        assertNotEquals(visible.diskCacheKey, refreshed.diskCacheKey)
        assertNotEquals(visible.memoryCacheKeyExtras, refreshed.memoryCacheKeyExtras)
    }
}
