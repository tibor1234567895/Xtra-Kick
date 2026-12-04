package com.xtrakick.app.ui.player

import android.app.Application
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.FragmentHostCallback
import androidx.media3.ui.TimeBar
import com.xtrakick.app.R
import com.xtrakick.app.databinding.FragmentPlayerBinding
import com.xtrakick.app.util.prefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [33])
class PlayerTvKeyEventTest {
    private lateinit var controller: ActivityController<AppCompatActivity>
    private lateinit var activity: AppCompatActivity
    private lateinit var binding: FragmentPlayerBinding
    private lateinit var fragment: TestPlayerFragment

    @Before
    fun setUp() {
        controller = Robolectric.buildActivity(AppCompatActivity::class.java)
        activity = controller.get()
        activity.setTheme(R.style.DarkTheme)
        controller.setup()
        shadowOf(activity.packageManager).setSystemFeature(PackageManager.FEATURE_LEANBACK, true)
        binding = FragmentPlayerBinding.inflate(LayoutInflater.from(activity))
        activity.setContentView(binding.root)
        binding.playerLayout.layoutParams.width = ViewGroup.LayoutParams.MATCH_PARENT
        binding.playerLayout.layoutParams.height = ViewGroup.LayoutParams.MATCH_PARENT
        binding.playerControls.root.visibility = View.VISIBLE
        binding.playerControls.root.alpha = 1f
        binding.playerControls.quality.visibility = View.VISIBLE
        binding.dragView.isFocusableInTouchMode = true
        binding.root.measure(
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
        )
        binding.root.layout(0, 0, 1920, 1080)
        fragment = TestPlayerFragment()
        ReflectionHelpers.setField(fragment, "componentContext", ContextWrapper(activity))
        ReflectionHelpers.setField(fragment, "mHost",
            object : FragmentHostCallback<AppCompatActivity>(activity, Handler(Looper.getMainLooper()), 0) {
                override fun onGetHost() = this@PlayerTvKeyEventTest.activity
            })
        ReflectionHelpers.setField(fragment, "_binding", binding)
        ReflectionHelpers.setField(fragment, "prefs", activity.prefs())
    }

    @After
    fun tearDown() {
        fragment.onDestroyView()
        controller.pause().stop().destroy()
    }

    @Test
    fun chatOnlyLeavesNavigationAndActivationToVisibleViews() {
        binding.playerLayout.visibility = View.GONE
        binding.chatLayout.visibility = View.VISIBLE
        binding.chatLayout.layoutParams = binding.chatLayout.layoutParams.apply {
            width = ViewGroup.LayoutParams.MATCH_PARENT
            height = ViewGroup.LayoutParams.MATCH_PARENT
        }
        binding.chatOnlyHeader.visibility = View.VISIBLE
        assertTrue(binding.chatOnlyWatch.requestFocus())
        assertSame(binding.chatOnlyWatch, binding.root.findFocus())

        for (key in listOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER)) {
            assertFalse(fragment.handleTvKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key)))
        }
        assertSame(binding.chatOnlyWatch, binding.root.findFocus())
        assertEquals(0, fragment.playPauseCount)
        assertEquals(0, fragment.rewindCount)
        assertEquals(0, fragment.fastForwardCount)
    }

    @Test
    fun focusedTimelineReceivesLeftAndRightForScrubbing() {
        val timeBar = binding.playerControls.progressBar
        timeBar.setDuration(100_000L)
        timeBar.setPosition(50_000L)
        var scrubPosition = 50_000L
        timeBar.addListener(object : TimeBar.OnScrubListener {
            override fun onScrubStart(timeBar: TimeBar, position: Long) { scrubPosition = position }
            override fun onScrubMove(timeBar: TimeBar, position: Long) { scrubPosition = position }
            override fun onScrubStop(timeBar: TimeBar, position: Long, canceled: Boolean) { scrubPosition = position }
        })
        assertTrue(timeBar.requestFocus())

        assertFalse(dispatch(KeyEvent.KEYCODE_DPAD_LEFT))
        assertTrue(scrubPosition < 50_000L)
        assertFalse(dispatch(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals(50_000L, scrubPosition)
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)

        assertTrue(timeBar.hasFocus())
        assertEquals(0, fragment.rewindCount)
        assertEquals(0, fragment.fastForwardCount)
    }

    @Test
    fun dedicatedSeekKeysSeekWithoutMovingControlFocus() {
        assertTrue(binding.playerControls.quality.requestFocus())
        for (key in listOf(KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_REWIND,
            KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD, KeyEvent.KEYCODE_MEDIA_NEXT,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD)) {
            assertTrue(fragment.handleTvKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key)))
            assertSame(binding.playerControls.quality, binding.root.findFocus())
        }

        assertEquals(3, fragment.rewindCount)
        assertEquals(3, fragment.fastForwardCount)
    }

    @Test
    fun directionalKeysStillMoveBetweenControls() {
        binding.playerControls.playPause.nextFocusRightId = binding.playerControls.quality.id
        assertTrue(binding.playerControls.playPause.requestFocus())

        assertTrue(fragment.handleTvKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))

        assertSame(binding.playerControls.quality, binding.root.findFocus())
        assertEquals(0, fragment.fastForwardCount)
    }

    @Test
    fun directionalFocusSearchStaysInsideControlsWithFullSizeVideoTouchTarget() {
        assertTrue(binding.playerControls.playPause.requestFocus())

        assertTrue(fragment.handleTvKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
        assertSame(binding.playerControls.fastForward, binding.root.findFocus())

        assertTrue(binding.playerControls.playPause.requestFocus())
        assertTrue(fragment.handleTvKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)))
        assertSame(binding.playerControls.progressBar, binding.root.findFocus())
    }

    @Test
    fun directionalKeysStillSeekFromVideoFocus() {
        assertTrue(binding.dragView.requestFocus())

        assertTrue(fragment.handleTvKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT)))
        assertTrue(fragment.handleTvKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))

        assertEquals(1, fragment.rewindCount)
        assertEquals(1, fragment.fastForwardCount)
    }

    @Test
    fun phoneMinimizedOfflineAndDestroyedViewsDoNotInterceptKeys() {
        val key = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER)
        shadowOf(activity.packageManager).setSystemFeature(PackageManager.FEATURE_LEANBACK, false)
        assertFalse(fragment.handleTvKeyEvent(key))
        shadowOf(activity.packageManager).setSystemFeature(PackageManager.FEATURE_LEANBACK, true)
        fragment.isMaximized = false
        assertFalse(fragment.handleTvKeyEvent(key))
        fragment.isMaximized = true
        binding.offlineOverlay.visibility = View.VISIBLE
        assertFalse(fragment.handleTvKeyEvent(key))
        binding.offlineOverlay.visibility = View.GONE
        ReflectionHelpers.setField(fragment, "_binding", null)
        assertFalse(fragment.handleTvKeyEvent(key))
        ReflectionHelpers.setField(fragment, "_binding", binding)
        assertEquals(0, fragment.playPauseCount)
    }

    @Test
    fun centerTogglesPlaybackOnceAndKeyUpDoesNotToggleAgain() {
        assertTrue(binding.dragView.requestFocus())

        assertTrue(fragment.handleTvKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER)))
        assertTrue(fragment.handleTvKeyEvent(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, 1)))
        assertFalse(fragment.handleTvKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER)))

        assertEquals(1, fragment.playPauseCount)
    }

    private fun dispatch(keyCode: Int): Boolean {
        val down = KeyEvent(KeyEvent.ACTION_DOWN, keyCode)
        val handled = fragment.handleTvKeyEvent(down)
        if (!handled) binding.root.dispatchKeyEvent(down)
        binding.root.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        return handled
    }

    private class TestPlayerFragment : PlayerFragment() {
        var playPauseCount = 0
        var rewindCount = 0
        var fastForwardCount = 0

        override fun onNetworkRestored() = Unit
        override fun playPause() { playPauseCount++ }
        override fun rewind() { rewindCount++ }
        override fun fastForward() { fastForwardCount++ }
    }
}
