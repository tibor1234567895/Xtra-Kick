package com.xtrakick.app.ui.common

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import android.widget.ImageView
import androidx.fragment.app.FragmentActivity
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.annotation.ExperimentalCoilApi
import coil3.decode.BlackholeDecoder
import coil3.dispose
import coil3.intercept.Interceptor
import coil3.network.HttpException
import coil3.network.NetworkResponse
import coil3.request.CachePolicy
import coil3.request.ErrorResult
import coil3.request.target
import com.xtrakick.app.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@Config(application = Application::class)
@RunWith(RobolectricTestRunner::class)
class StreamThumbnailRequestTest {
    @Before
    fun setUp() {
        clearMissingThumbnailsCache()
    }

    @After
    fun tearDown() {
        clearMissingThumbnailsCache()
    }

    @OptIn(DelicateCoilApi::class)
    @Test
    fun visiblePreviewRetriesOnceButDisposedRowsDoNotRetry() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val activity = controller.get()
        val main = shadowOf(Looper.getMainLooper())
        val calls = mutableListOf<String>()
        val loader = ImageLoader.Builder(activity).components {
            add(Interceptor { chain ->
                calls += chain.request.data.toString()
                ErrorResult(null, chain.request, HttpException(NetworkResponse(code = 404)))
            })
        }.build()
        SingletonImageLoader.setUnsafe(loader)
        try {
            for (id in listOf(101, 102, 103)) {
                val url = "https://web.kick.com/api/v1/channels/$id/thumbnail.jpeg"
                val prefetch = streamThumbnailPrefetchRequest(activity, url, "100")
                val view = ImageView(activity)
                activity.setContentView(view)
                main.idle()
                loader.enqueue(streamThumbnailRequest(activity, url).size(100, 50).target(view).build())
                main.idle()
                assertEquals(1, calls.count { it == url })
                if (id == 102) view.dispose()
                if (id == 103) {
                    main.idleFor(5, TimeUnit.SECONDS)
                    val error = HttpException(NetworkResponse(code = 404))
                    prefetch.listener!!.onError(prefetch, ErrorResult(null, prefetch, error))
                    main.idleFor(26, TimeUnit.SECONDS)
                    assertEquals(1, calls.count { it == url })
                }
                main.idleFor(31, TimeUnit.SECONDS)
                main.idleFor(31, TimeUnit.SECONDS)
                assertEquals(if (id == 102) 1 else 2, calls.count { it == url })
            }
        } finally {
            controller.pause().stop().destroy()
            loader.shutdown()
            SingletonImageLoader.reset()
        }
    }

    @Test
    fun missingKickPreviewBacksOffAcrossPrefetchAndVisibleRowsThenRetries() {
        val context = RuntimeEnvironment.getApplication()
        val url = "https://web.kick.com/api/v1/channels/1844025/thumbnail.jpeg?height=720"
        val bareUrl = "https://web.kick.com/api/v1/channels/1844025/thumbnail.jpeg"
        val warm = streamThumbnailPrefetchRequest(context, url, "100")
        fun fail(code: Int) {
            val error = HttpException(NetworkResponse(code = code))
            warm.listener!!.onError(warm, ErrorResult(image = null, request = warm, throwable = error))
        }
        fail(503)
        assertFalse(isThumbnailBackedOff(url))
        assertEquals(url, streamThumbnailRequest(context, url).build().data)
        fail(404)
        assertTrue(isThumbnailBackedOff(url))
        assertTrue(isThumbnailBackedOff(bareUrl))
        assertEquals(R.drawable.stream_preview_unavailable, streamThumbnailRequest(context, bareUrl).build().data)
        SystemClock.sleep(30_001L)
        assertFalse(isThumbnailBackedOff(url))
        assertEquals(url, streamThumbnailRequest(context, url).build().data)
    }

    @OptIn(DelicateCoilApi::class)
    @Test
    fun reattachedBackedOffViewRetriesImmediatelyAfterBackoffExpires() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val activity = controller.get()
        val main = shadowOf(Looper.getMainLooper())
        val calls = mutableListOf<String>()
        val loader = ImageLoader.Builder(activity).components {
            add(Interceptor { chain ->
                val data = chain.request.data
                if (data is String) {
                    calls += data
                    ErrorResult(null, chain.request, HttpException(NetworkResponse(code = 404)))
                } else {
                    coil3.request.SuccessResult(coil3.ColorImage(0), chain.request, coil3.decode.DataSource.MEMORY)
                }
            })
        }.build()
        SingletonImageLoader.setUnsafe(loader)
        try {
            val url = "https://web.kick.com/api/v1/channels/202/thumbnail.jpeg"
            val warm = streamThumbnailPrefetchRequest(activity, url, "100")
            warm.listener!!.onError(warm, ErrorResult(null, warm, HttpException(NetworkResponse(code = 404))))
            val view = ImageView(activity)
            activity.setContentView(view)
            main.idle()
            val backedOffRequest = streamThumbnailRequest(activity, url).size(100, 50).target(view).build()
            // Simulate backoff expiring before the cached request runs again on re-attach.
            main.idleFor(31, TimeUnit.SECONDS)
            loader.enqueue(backedOffRequest)
            main.idle()
            main.idle()
            assertEquals(1, calls.count { it == url })
        } finally {
            controller.pause().stop().destroy()
            loader.shutdown()
            SingletonImageLoader.reset()
        }
    }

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
