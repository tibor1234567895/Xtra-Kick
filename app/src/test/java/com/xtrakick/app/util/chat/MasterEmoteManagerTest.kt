package com.xtrakick.app.util.chat

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Rect
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.os.Looper
import android.os.SystemClock
import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class MasterEmoteManagerTest {

    private class FakeAnimatedDrawable(
        private val width: Int = 32,
        private val height: Int = 32,
    ) : Drawable(), Animatable {
        var startCount = 0
        var stopCount = 0
        var running = false
        var drawCount = 0
        var lastDrawnBounds: Rect? = null

        override fun start() {
            startCount++
            running = true
        }

        override fun stop() {
            stopCount++
            running = false
        }

        override fun isRunning(): Boolean = running

        override fun draw(canvas: Canvas) {
            drawCount++
            lastDrawnBounds = Rect(bounds)
        }

        override fun getIntrinsicWidth(): Int = width
        override fun getIntrinsicHeight(): Int = height

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }

    @Before
    fun setUp() {
        MasterEmoteManager.clear()
    }

    @Test
    fun masterCalculatesCorrectBoundsAndDimensions() {
        val fake = FakeAnimatedDrawable(width = 120, height = 60)
        val key = ChatAdapterUtils.ChatImageKey(source = "https://example.com/emote.gif", targetHeight = 30, isEmote = true, isAnimated = true)
        val master = MasterAnimatedEmote(key, fake, targetHeight = 30, framesPerSecond = 15)

        assertEquals(120, master.intrinsicWidth)
        assertEquals(60, master.intrinsicHeight)
        assertEquals(Rect(0, 0, 60, 30), master.bounds)
    }

    @Test
    fun subscribingAndUnsubscribingTracksReferenceCount() {
        val fake = FakeAnimatedDrawable()
        val key = ChatAdapterUtils.ChatImageKey(source = "https://example.com/test.gif", targetHeight = 32, isEmote = true, isAnimated = true)
        val master = MasterAnimatedEmote(key, fake, targetHeight = 32, framesPerSecond = 15)
        val view = View(RuntimeEnvironment.getApplication())

        assertFalse(master.isRunning)
        assertEquals(0, master.activeSubscriberCount)

        master.subscribe(view)
        assertTrue(master.isRunning)
        assertEquals(1, master.activeSubscriberCount)

        // Multiple subscribes for the same view increment ref count
        master.subscribe(view)
        assertEquals(1, master.activeSubscriberCount)

        // First unsubscribe decrements ref count
        master.unsubscribe(view)
        assertEquals(1, master.activeSubscriberCount)

        // Second unsubscribe removes view
        master.unsubscribe(view)
        assertEquals(0, master.activeSubscriberCount)
    }

    @Test
    fun proxyDelegatesLifecycleToMaster() {
        val fake = FakeAnimatedDrawable()
        val key = ChatAdapterUtils.ChatImageKey(source = "https://example.com/proxy.gif", targetHeight = 32, isEmote = true, isAnimated = true)
        val master = MasterAnimatedEmote(key, fake, targetHeight = 32, framesPerSecond = 15)
        val view = View(RuntimeEnvironment.getApplication())
        val proxy = ProxyEmoteDrawable(master, view)

        assertEquals(master.bounds, proxy.bounds)
        assertEquals(master.intrinsicWidth, proxy.intrinsicWidth)
        assertEquals(master.intrinsicHeight, proxy.intrinsicHeight)

        proxy.start()
        assertTrue(master.isRunning)
        assertTrue(proxy.isRunning)
        assertEquals(1, master.activeSubscriberCount)

        proxy.stop()
        assertEquals(0, master.activeSubscriberCount)
    }

    @Test
    fun masterEmoteManagerCachesAndEvictsMasters() {
        val key1 = ChatAdapterUtils.ChatImageKey(source = "https://example.com/1.gif", targetHeight = 32, isEmote = true, isAnimated = true)
        val key2 = ChatAdapterUtils.ChatImageKey(source = "https://example.com/2.gif", targetHeight = 32, isEmote = true, isAnimated = true)

        val fake1 = FakeAnimatedDrawable()
        val fake2 = FakeAnimatedDrawable()

        val master1 = MasterEmoteManager.getOrCreateMaster(key1, fake1, 32, 15)
        val master2 = MasterEmoteManager.getOrCreateMaster(key2, fake2, 32, 15)

        assertSame(master1, MasterEmoteManager.getMaster(key1))
        assertSame(master2, MasterEmoteManager.getMaster(key2))
        assertEquals(2, MasterEmoteManager.activeMasterCount)

        MasterEmoteManager.clear()
        assertEquals(0, MasterEmoteManager.activeMasterCount)
        assertNull(MasterEmoteManager.getMaster(key1))
        assertNull(MasterEmoteManager.getMaster(key2))
    }

    @Test
    fun reattachingEvictedProxyWithNoReplacementRetracksMaster() {
        val idleKey = ChatAdapterUtils.ChatImageKey(source = "https://example.com/idle.gif", targetHeight = 32, isEmote = true, isAnimated = true)
        val activeKey = ChatAdapterUtils.ChatImageKey(source = "https://example.com/active.gif", targetHeight = 32, isEmote = true, isAnimated = true)

        val idleDrawable = FakeAnimatedDrawable()
        val activeDrawable = FakeAnimatedDrawable()
        val idleMaster = MasterEmoteManager.getOrCreateMaster(idleKey, idleDrawable, 32, 15)
        val activeMaster = MasterEmoteManager.getOrCreateMaster(activeKey, activeDrawable, 32, 15)
        val view = View(RuntimeEnvironment.getApplication())
        val proxy = ProxyEmoteDrawable(idleMaster, view)
        // Start and unsubscribe proxy so idleMaster stays running during its 2.5s debounce window.
        proxy.start()
        proxy.stop()
        assertTrue(idleMaster.isRunning)
        activeMaster.subscribe(view)

        val evicted = MasterEmoteManager.trimIdle()

        assertEquals(1, evicted)
        assertEquals(1, idleDrawable.stopCount)
        assertNull(idleDrawable.callback)
        assertNull(MasterEmoteManager.getMaster(idleKey))
        assertFalse(idleMaster.isRunning)
        assertSame(activeMaster, MasterEmoteManager.getMaster(activeKey))
        assertTrue(activeMaster.isRunning)

        // Cached RecyclerView ViewHolder re-attaching must re-track the master and restore callback.
        proxy.start()
        assertSame(idleMaster, MasterEmoteManager.getMaster(idleKey))
        assertSame(idleMaster, idleDrawable.callback)
        assertTrue(idleMaster.isRunning)

        MasterEmoteManager.clear()
        assertEquals(2, idleDrawable.stopCount)
        assertNull(MasterEmoteManager.getMaster(idleKey))
    }

    @Test
    fun reattachingEvictedProxyAdoptsNewerReplacementMaster() {
        val key = ChatAdapterUtils.ChatImageKey(source = "https://example.com/replaced.gif", targetHeight = 32, isEmote = true, isAnimated = true)
        val oldDrawable = FakeAnimatedDrawable()
        val newDrawable = FakeAnimatedDrawable()
        val oldMaster = MasterEmoteManager.getOrCreateMaster(key, oldDrawable, 32, 15)
        val view = View(RuntimeEnvironment.getApplication())
        val proxy = ProxyEmoteDrawable(oldMaster, view)

        proxy.start()
        proxy.stop()
        assertEquals(1, MasterEmoteManager.trimIdle())

        val replacement = MasterEmoteManager.getOrCreateMaster(key, newDrawable, 32, 15)
        proxy.start()

        assertSame(replacement, proxy.master)
        assertEquals(1, oldDrawable.startCount)
        assertTrue(replacement.isRunning)
        assertEquals(1, replacement.activeSubscriberCount)
    }

    @Test
    fun releaseClearsPendingScheduledDrawableCallbacks() {
        val key = ChatAdapterUtils.ChatImageKey(source = "https://example.com/scheduled.gif", targetHeight = 32, isEmote = true, isAnimated = true)
        val drawable = FakeAnimatedDrawable()
        val master = MasterEmoteManager.getOrCreateMaster(key, drawable, 32, 15)
        var ran = false
        master.scheduleDrawable(drawable, { ran = true }, SystemClock.uptimeMillis() + 5_000L)

        master.release()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.SECONDS)

        assertFalse(ran)
    }

    @Test
    fun stopIdleNowHaltsUnsubscribedMastersImmediatelyWithoutStoppingActiveOnes() {
        val idleKey = ChatAdapterUtils.ChatImageKey(source = "https://example.com/idle.webp", targetHeight = 32, isEmote = false, isAnimated = true)
        val activeKey = ChatAdapterUtils.ChatImageKey(source = "https://example.com/active.webp", targetHeight = 32, isEmote = true, isAnimated = true)
        val idleMaster = MasterEmoteManager.getOrCreateMaster(idleKey, FakeAnimatedDrawable(), 32, 15)
        val activeMaster = MasterEmoteManager.getOrCreateMaster(activeKey, FakeAnimatedDrawable(), 32, 15)
        val view = View(RuntimeEnvironment.getApplication())

        idleMaster.subscribe(view)
        activeMaster.subscribe(view)
        idleMaster.unsubscribe(view)
        assertTrue(idleMaster.isRunning)

        MasterEmoteManager.stopIdleNow()

        assertFalse(idleMaster.isRunning)
        assertTrue(activeMaster.isRunning)
    }

    @Test
    fun subscribedProxyRestartsAfterActiveMasterIsEvicted() {
        val key = ChatAdapterUtils.ChatImageKey("first", 24, true, true)
        val drawable = FakeAnimatedDrawable()
        val master = MasterEmoteManager.getOrCreateMaster(key, drawable, 24, 15)
        val proxy = ProxyEmoteDrawable(master, View(RuntimeEnvironment.getApplication()))
        proxy.start()

        repeat(100) { index ->
            MasterEmoteManager.getOrCreateMaster(key.copy(source = "other-$index"), FakeAnimatedDrawable(), 24, 15)
        }
        assertNull(MasterEmoteManager.getMaster(key))
        assertFalse(proxy.isRunning)

        proxy.start()
        proxy.start()
        assertTrue(proxy.isRunning)
        assertSame(master, drawable.callback)
        proxy.stop()
        MasterEmoteManager.stopIdleNow()
        assertEquals(0, master.activeSubscriberCount)
        assertFalse(master.isRunning)
    }

    @Test
    fun staleProxyStopDoesNotUnsubscribeAnotherProxyAfterRelease() {
        val key = ChatAdapterUtils.ChatImageKey("shared", 24, true, true)
        val master = MasterEmoteManager.getOrCreateMaster(key, FakeAnimatedDrawable(), 24, 15)
        val view = View(RuntimeEnvironment.getApplication())
        val staleProxy = ProxyEmoteDrawable(master, view)
        staleProxy.start()
        MasterEmoteManager.clear()

        val currentProxy = ProxyEmoteDrawable(master, view)
        currentProxy.start()
        staleProxy.stop()
        assertEquals(1, master.activeSubscriberCount)
        assertTrue(currentProxy.isRunning)

        staleProxy.start()
        currentProxy.stop()
        assertEquals(1, master.activeSubscriberCount)
        staleProxy.stop()
        MasterEmoteManager.stopIdleNow()
        assertEquals(0, master.activeSubscriberCount)
        assertFalse(master.isRunning)
    }

    @Test
    fun repeatedProxyStartIsIdempotentSoSingleStopAllowsImmediateIdleHalt() {
        val key = ChatAdapterUtils.ChatImageKey(source = "https://example.com/idempotent.webp", targetHeight = 32, isEmote = true, isAnimated = true)
        val master = MasterEmoteManager.getOrCreateMaster(key, FakeAnimatedDrawable(), 32, 15)
        val view = View(RuntimeEnvironment.getApplication())
        val proxy = ProxyEmoteDrawable(master, view)

        // Calling start() multiple times (e.g. attach + onStart unfreeze) must not double-subscribe.
        proxy.start()
        proxy.start()
        proxy.start()
        assertEquals(1, master.activeSubscriberCount)
        assertTrue(master.isRunning)

        // Single stop() (e.g. onStop freeze) drops activeSubscriberCount to 0 and stopIdleNow halts immediately.
        proxy.stop()
        assertEquals(0, master.activeSubscriberCount)
        MasterEmoteManager.stopIdleNow()
        assertFalse(master.isRunning)

        // Redundant stop() is a safe no-op.
        proxy.stop()
        assertEquals(0, master.activeSubscriberCount)
    }

    @Test
    fun idleDecodersAreEvictedAutomaticallyWhileVisibleEmotesKeepAnimating() {
        val idleKey = ChatAdapterUtils.ChatImageKey("idle", 32, true, true)
        val activeKey = idleKey.copy(source = "active")
        val idleDrawable = FakeAnimatedDrawable()
        val idle = MasterEmoteManager.getOrCreateMaster(idleKey, idleDrawable, 32, 15)
        val active = MasterEmoteManager.getOrCreateMaster(activeKey, FakeAnimatedDrawable(), 32, 15)
        val view = View(RuntimeEnvironment.getApplication())
        idle.subscribe(view)
        idle.unsubscribe(view)
        active.subscribe(view)

        Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.SECONDS)

        assertNull(MasterEmoteManager.getMaster(idleKey))
        assertNull(idleDrawable.callback)
        assertSame(active, MasterEmoteManager.getMaster(activeKey))
        assertTrue(active.isRunning)

        active.unsubscribe(view)
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.SECONDS)
        assertNull(MasterEmoteManager.getMaster(activeKey))
    }
}
