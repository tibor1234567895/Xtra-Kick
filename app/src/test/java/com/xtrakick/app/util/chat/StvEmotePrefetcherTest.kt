package com.xtrakick.app.util.chat

import android.app.Application
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.widget.ImageView
import coil3.annotation.ExperimentalCoilApi
import coil3.decode.BlackholeDecoder
import coil3.request.CachePolicy
import com.xtrakick.app.model.chat.Chatter
import com.xtrakick.app.ui.chat.ChatViewModel
import com.xtrakick.app.ui.chat.EmoteImageLoader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentHashMap

@Config(application = Application::class)
@RunWith(RobolectricTestRunner::class)
class StvEmotePrefetcherTest {

    @OptIn(ExperimentalCoilApi::class)
    @Test
    fun buildPrefetchRequestSkipsMemoryCacheAndImageDecoding() {
        val context = RuntimeEnvironment.getApplication()
        val request = StvEmotePrefetcher.buildPrefetchRequest(
            context,
            "https://cdn.7tv.app/emote/abc/1x.webp",
        )

        assertEquals(CachePolicy.DISABLED, request.memoryCachePolicy)
        assertTrue(request.decoderFactory is BlackholeDecoder.Factory)
    }

    @OptIn(ExperimentalCoilApi::class)
    @Test
    fun emoteImageLoaderWarmCacheRequestSkipsMemoryCacheAndImageDecoding() {
        val context = RuntimeEnvironment.getApplication()
        val request = EmoteImageLoader.buildWarmCacheRequest(
            context,
            "https://cdn.7tv.app/emote/abc/2x.webp",
            thirdParty = true,
        )

        assertEquals(CachePolicy.DISABLED, request.memoryCachePolicy)
        assertTrue(request.decoderFactory is BlackholeDecoder.Factory)
    }

    @Test
    fun tryAddChatterDeduplicatesAndRespectsCap() {
        val chatters = ConcurrentHashMap<String, Chatter>()
        val autoCompleteList = mutableListOf<Any?>()

        assertFalse(ChatViewModel.tryAddChatter(chatters, autoCompleteList, null, maxChatters = 2))
        assertFalse(ChatViewModel.tryAddChatter(chatters, autoCompleteList, "", maxChatters = 2))
        assertFalse(ChatViewModel.tryAddChatter(chatters, autoCompleteList, "   ", maxChatters = 2))
        assertTrue(ChatViewModel.tryAddChatter(chatters, autoCompleteList, "alice", maxChatters = 2))
        assertFalse(ChatViewModel.tryAddChatter(chatters, autoCompleteList, "alice", maxChatters = 2))
        assertTrue(ChatViewModel.tryAddChatter(chatters, autoCompleteList, "bob", maxChatters = 2))
        assertFalse(ChatViewModel.tryAddChatter(chatters, autoCompleteList, "charlie", maxChatters = 2))

        assertEquals(2, chatters.size)
        assertEquals(2, autoCompleteList.size)
    }

    @Test
    fun emoteImageLoaderClearStopsAnimatableAndClearsDrawable() {
        val context = RuntimeEnvironment.getApplication()
        val imageView = ImageView(context)
        val animatableDrawable = object : Drawable(), Animatable {
            var running = true
            override fun start() { running = true }
            override fun stop() { running = false }
            override fun isRunning(): Boolean = running
            override fun draw(canvas: Canvas) = Unit
            override fun setAlpha(alpha: Int) = Unit
            override fun setColorFilter(colorFilter: ColorFilter?) = Unit
            @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }
        imageView.setImageDrawable(animatableDrawable)
        assertTrue(animatableDrawable.isRunning)

        EmoteImageLoader.clear(imageView)

        assertFalse(animatableDrawable.isRunning)
        assertEquals(null, imageView.drawable)
    }
}
