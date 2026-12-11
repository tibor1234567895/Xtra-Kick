package com.xtrakick.app.ui.chat

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ImageSpan
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.edit
import com.xtrakick.app.KickApp
import com.xtrakick.app.R
import com.xtrakick.app.databinding.FragmentChatBinding
import com.xtrakick.app.ui.view.NamePaintImageSpan
import com.xtrakick.app.ui.view.NamePaintSpan
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.AuthStateHelper
import com.xtrakick.app.util.tokenPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@Config(application = android.app.Application::class)
@RunWith(RobolectricTestRunner::class)
class ChatPerformanceAndPinnedUiTest {

    @Test
    fun hiddenChatDefersRenderingAndKeepsAnimationsStoppedUntilVisibleAndStarted() {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.DarkTheme)
        val binding = FragmentChatBinding.inflate(LayoutInflater.from(context))
        val fragment = ChatFragment()
        ReflectionHelpers.setField(fragment, "_binding", binding)
        val text = TextView(context)
        val drawable = TrackingAnimDrawable().apply { setBounds(0, 0, 24, 24); start() }
        text.text = SpannableStringBuilder(".").apply {
            setSpan(ImageSpan(drawable), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        binding.root.addView(text)

        fragment.freezeEmoteAnimations()
        assertFalse(drawable.isRunning)
        ReflectionHelpers.callInstanceMethod<Unit>(fragment, "scheduleRenderBufferedMessages")
        assertTrue(ReflectionHelpers.getField(fragment, "hasPendingBufferedRender"))
        assertFalse(ReflectionHelpers.getField(fragment, "renderBufferedScheduled"))
        ReflectionHelpers.setField(fragment, "hasPendingBufferedRender", false)
        ReflectionHelpers.callInstanceMethod<Unit>(fragment, "renderBufferedMessages")
        assertTrue(ReflectionHelpers.getField(fragment, "hasPendingBufferedRender"))

        ReflectionHelpers.setField(fragment, "lifecycleAnimationsFrozen", true)
        fragment.unfreezeEmoteAnimations()
        assertFalse(drawable.isRunning)
        ReflectionHelpers.setField(fragment, "lifecycleAnimationsFrozen", false)
        fragment.unfreezeEmoteAnimations()
        assertTrue(drawable.isRunning)
        fragment.freezeEmoteAnimations()
    }

    private class TrackingAnimDrawable : Drawable(), Animatable {
        private var running = false
        var startCount = 0
        var stopCount = 0

        override fun draw(canvas: Canvas) = Unit
        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(colorFilter: ColorFilter?) = Unit
        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        override fun getIntrinsicWidth(): Int = 32
        override fun getIntrinsicHeight(): Int = 32
        override fun start() {
            running = true
            startCount++
        }
        override fun stop() {
            running = false
            stopCount++
        }
        override fun isRunning(): Boolean = running
    }

    @Test
    fun unfreezeAllSkipsGoneSubtreesAndRespectsAnimationPreferences() {
        val context = RuntimeEnvironment.getApplication()
        val root = FrameLayout(context)

        val visibleImage = ImageView(context)
        val visibleAnim = TrackingAnimDrawable()
        visibleImage.setImageDrawable(visibleAnim)

        val hiddenContainer = FrameLayout(context).apply { visibility = View.GONE }
        val hiddenImage = ImageView(context)
        val hiddenAnim = TrackingAnimDrawable()
        hiddenImage.setImageDrawable(hiddenAnim)
        hiddenContainer.addView(hiddenImage)

        val visibleText = TextView(context)
        val textAnim = TrackingAnimDrawable().apply { setBounds(0, 0, 24, 24) }
        visibleText.text = SpannableStringBuilder(".").apply {
            setSpan(ImageSpan(textAnim), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

        root.addView(visibleImage)
        root.addView(hiddenContainer)
        root.addView(visibleText)

        // When animated emotes are disabled, nothing should start.
        EmoteImageLoader.unfreezeAll(root, animateTextSpans = false, animateImageViews = false)
        assertFalse(visibleAnim.isRunning)
        assertFalse(hiddenAnim.isRunning)
        assertFalse(textAnim.isRunning)

        // When enabled, only visible subtrees start; GONE subtrees stay stopped.
        EmoteImageLoader.unfreezeAll(root, animateTextSpans = true, animateImageViews = true)
        assertTrue(visibleAnim.isRunning)
        assertTrue(textAnim.isRunning)
        assertFalse(hiddenAnim.isRunning)
    }

    @Test
    fun namePaintSpanCachesShaderAndRestoresPreviousPaintShader() {
        val span = NamePaintSpan(
            name = "KickUser",
            type = "LINEAR_GRADIENT",
            colors = intArrayOf(Color.RED, Color.GREEN),
            colorPositions = floatArrayOf(0f, 1f),
            angle = 90,
            repeat = false,
            shadows = null,
        )
        val bitmap = Bitmap.createBitmap(200, 50, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint().apply { textSize = 24f }
        val sentinelShader = android.graphics.LinearGradient(
            0f, 0f, 10f, 10f, Color.BLUE, Color.YELLOW, android.graphics.Shader.TileMode.CLAMP
        )
        paint.shader = sentinelShader

        span.draw(canvas, "KickUser", 0, 8, 10f, 0, 30, 40, paint)
        assertSame(sentinelShader, paint.shader)

        val cachedField = NamePaintSpan::class.java.getDeclaredField("cachedShader").apply { isAccessible = true }
        val firstShader = cachedField.get(span)
        assertNotNull(firstShader)

        // Drawing at identical coordinates reuses the exact same Shader instance.
        span.draw(canvas, "KickUser", 0, 8, 10f, 0, 30, 40, paint)
        assertSame(firstShader, cachedField.get(span))
        assertSame(sentinelShader, paint.shader)
    }

    @Test
    fun namePaintImageSpanReusesMaskAndRedrawsOnBackgroundColorMutation() {
        val span = NamePaintImageSpan(
            name = "User",
            shadows = null,
            backgroundColor = Color.DKGRAY,
            bottomBackgroundColor = Color.BLACK,
            drawable = TrackingAnimDrawable(),
        )
        val canvas = Canvas(Bitmap.createBitmap(200, 60, Bitmap.Config.ARGB_8888))
        val paint = Paint().apply {
            textSize = 24f
            color = Color.WHITE
        }

        // First draw renders mask with Color.DKGRAY.
        span.draw(canvas, "User", 0, 4, 0f, 0, 30, 40, paint)
        val cachedBgField = NamePaintImageSpan::class.java.getDeclaredField("cachedBgColor").apply { isAccessible = true }
        assertEquals(Color.DKGRAY, cachedBgField.get(span))

        // External mutation (as performed by ChatListParityUtils for alternating row shadows) invalidates mask cache.
        span.backgroundColor = Color.LTGRAY
        span.draw(canvas, "User", 0, 4, 0f, 0, 30, 40, paint)
        assertEquals(Color.LTGRAY, cachedBgField.get(span))

        // Toggling paint flags (e.g. FAKE_BOLD_TEXT_FLAG) also invalidates mask cache.
        val cachedFlagsField = NamePaintImageSpan::class.java.getDeclaredField("cachedPaintFlags").apply { isAccessible = true }
        val initialFlags = cachedFlagsField.get(span) as Int
        assertEquals(0, initialFlags and Paint.FAKE_BOLD_TEXT_FLAG)
        paint.flags = paint.flags or Paint.FAKE_BOLD_TEXT_FLAG
        span.draw(canvas, "User", 0, 4, 0f, 0, 30, 40, paint)
        assertTrue(((cachedFlagsField.get(span) as Int) and Paint.FAKE_BOLD_TEXT_FLAG) != 0)
    }

    @Test
    fun kickAppThumbnailHeaderCacheReusesWithinTtlAndInvalidatesOnAuthChange() {
        val app = KickApp().apply {
            val attach = android.content.ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", android.content.Context::class.java)
            attach.isAccessible = true
            attach.invoke(this, RuntimeEnvironment.getApplication())
        }
        KickApp.INSTANCE = app
        app.tokenPrefs().edit(commit = true) {
            putString(AppConstants.KICK_ACCESS_TOKEN, "token-A")
            putLong(AppConstants.KICK_ACCESS_TOKEN_EXPIRES_AT, 0L)
        }

        val h1 = app.kickStreamThumbnailHeaders(nowMs = 1_000L)
        assertEquals("Bearer token-A", h1["Authorization"])

        // Token change without invalidation still returns cached headers inside 15s TTL.
        app.tokenPrefs().edit(commit = true) {
            putString(AppConstants.KICK_ACCESS_TOKEN, "token-B")
        }
        val h2 = app.kickStreamThumbnailHeaders(nowMs = 5_000L)
        assertSame(h1, h2)

        // Auth state change immediately invalidates cached headers.
        AuthStateHelper.notifyAuthStateChanged(true)
        val h3 = app.kickStreamThumbnailHeaders(nowMs = 5_001L)
        assertEquals("Bearer token-B", h3["Authorization"])

        // Clearing token + invalidation removes Authorization header.
        app.tokenPrefs().edit(commit = true) {
            remove(AppConstants.KICK_ACCESS_TOKEN)
        }
        AuthStateHelper.notifyAuthStateChanged(false)
        val h4 = app.kickStreamThumbnailHeaders(nowMs = 5_002L)
        assertNull(h4["Authorization"])
    }

    @Test
    fun disablePinnedMessagesHidesBothBannerAndRestoreChip() {
        val disabledActive = ChatPinnedGiftUiHelper.resolvePinnedBannerVisibility(
            disablePinned = true,
            hasPinned = true,
            dismissed = false,
        )
        assertFalse(disabledActive.showBanner)
        assertFalse(disabledActive.showRestoreChip)

        val disabledDismissed = ChatPinnedGiftUiHelper.resolvePinnedBannerVisibility(
            disablePinned = true,
            hasPinned = true,
            dismissed = true,
        )
        assertFalse(disabledDismissed.showBanner)
        assertFalse(disabledDismissed.showRestoreChip)

        val enabledActive = ChatPinnedGiftUiHelper.resolvePinnedBannerVisibility(
            disablePinned = false,
            hasPinned = true,
            dismissed = false,
        )
        assertTrue(enabledActive.showBanner)
        assertFalse(enabledActive.showRestoreChip)

        val enabledDismissed = ChatPinnedGiftUiHelper.resolvePinnedBannerVisibility(
            disablePinned = false,
            hasPinned = true,
            dismissed = true,
        )
        assertFalse(enabledDismissed.showBanner)
        assertTrue(enabledDismissed.showRestoreChip)
    }

    @Test
    fun animatedBadgeMasterIsFoundEvenWhenIncomingKeyHasIsAnimatedFalse() {
        com.xtrakick.app.util.chat.MasterEmoteManager.clear()
        val animatedKey = com.xtrakick.app.util.chat.ChatAdapterUtils.ChatImageKey(
            source = "https://cdn.7tv.app/badge/animated/4x.webp",
            targetHeight = 24,
            isEmote = false,
            isAnimated = true,
        )
        val master = com.xtrakick.app.util.chat.MasterEmoteManager.getOrCreateMaster(
            animatedKey,
            TrackingAnimDrawable(),
            24,
            15,
        )
        // Incoming lookup with isAnimated = false hits the existing animated master via production helper.
        val unflaggedKey = animatedKey.copy(isAnimated = false)
        assertSame(master, com.xtrakick.app.util.chat.ChatAdapterUtils.findExistingMaster(unflaggedKey))
        assertSame(master, com.xtrakick.app.util.chat.ChatAdapterUtils.findExistingMaster(animatedKey))

        // Stopping span animations on a TextView holding a SpannedString unsubscribes its ProxyEmoteDrawable.
        val context = RuntimeEnvironment.getApplication()
        val pinnedTitle = TextView(context)
        val proxy = com.xtrakick.app.util.chat.ProxyEmoteDrawable(master, pinnedTitle)
        proxy.start()
        assertEquals(1, master.activeSubscriberCount)
        pinnedTitle.text = SpannableStringBuilder(".").apply {
            setSpan(ImageSpan(proxy), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        com.xtrakick.app.util.chat.ChatAdapterUtils.stopSpanAnimations(pinnedTitle.text)
        assertEquals(0, master.activeSubscriberCount)
        com.xtrakick.app.util.chat.MasterEmoteManager.stopIdleNow()
        assertFalse(master.isRunning)
    }
}
