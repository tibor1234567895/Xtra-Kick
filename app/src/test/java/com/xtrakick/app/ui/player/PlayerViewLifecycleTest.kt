package com.xtrakick.app.ui.player

import android.app.Application
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.ContextThemeWrapper
import android.view.GestureDetector
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewConfiguration
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentHostCallback
import com.xtrakick.app.R
import com.xtrakick.app.databinding.FragmentPlayerBinding
import com.xtrakick.app.util.prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowSurfaceView
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PlayerViewLifecycleTest {
    @Test
    @Config(sdk = [28])
    fun playerControlsInflateWithFocusableBackgroundsOnPie() {
        val context = playerBinding().root.context
        val background = requireNotNull(context.getDrawable(R.drawable.tv_control_focus))
        assertTrue(background.isStateful)
        assertTrue(background.setState(intArrayOf(android.R.attr.state_focused)))
        assertTrue(background.setState(intArrayOf(android.R.attr.state_focused, android.R.attr.state_pressed)))
        assertTrue(background.setState(intArrayOf()))
    }

    @Test
    @Config(shadows = [DeferredPixelCopy::class, ValidSurface::class, CaptureSurfaceView::class])
    fun oldFreezeFrameCannotReplaceANewerCaptureOrClearItsPendingState() {
        for (recreate in listOf(false, true)) {
            DeferredPixelCopy.copies.clear()
            val fragment = IvsPlayerFragment()
            val original = playerBinding()
            original.playerSurface.layout(0, 0, 100, 100)
            assertTrue(original.playerSurface.holder.surface.isValid)
            assertEquals(100, original.playerSurface.width)
            assertEquals(100, original.playerSurface.height)
            ReflectionHelpers.setField(fragment, "_binding", original)
            ReflectionHelpers.callInstanceMethod<Unit>(fragment, "captureFreezeFrame")
            val first = DeferredPixelCopy.awaitCopy()
            ReflectionHelpers.callInstanceMethod<Unit>(fragment, "clearFreezeFrame")
            if (recreate) {
                val replacement = playerBinding()
                replacement.playerSurface.layout(0, 0, 100, 100)
                ReflectionHelpers.setField(fragment, "_binding", replacement)
            }
            ReflectionHelpers.callInstanceMethod<Unit>(fragment, "captureFreezeFrame")
            val second = DeferredPixelCopy.awaitCopy()
            val cover = ReflectionHelpers.getField<FragmentPlayerBinding>(fragment, "_binding").playerFreezeFrame

            first.second.onPixelCopyFinished(PixelCopy.SUCCESS)

            assertTrue(ReflectionHelpers.getField(fragment, "isFreezeFrameCaptureInProgress"))
            assertNull(cover.drawable)
            second.second.onPixelCopyFinished(PixelCopy.SUCCESS)
            assertFalse(ReflectionHelpers.getField(fragment, "isFreezeFrameCaptureInProgress"))
            assertSame(second.first, (cover.drawable as BitmapDrawable).bitmap)
            ReflectionHelpers.callInstanceMethod<Unit>(fragment, "clearFreezeFrame")
            assertNull(cover.drawable)
        }
    }

    @Implements(Surface::class)
    @Suppress("FunctionOnlyReturningConstant")
    class ValidSurface {
        @Implementation
        fun isValid(): Boolean = true
    }

    @Implements(SurfaceView::class)
    class CaptureSurfaceView : ShadowSurfaceView() {
        private val holder = object : ShadowSurfaceView.FakeSurfaceHolder() {
            override fun getSurface(): Surface = ReflectionHelpers.newInstance(Surface::class.java)
        }

        @Implementation
        override fun getHolder(): SurfaceHolder = holder
    }

    @Implements(PixelCopy::class)
    @Suppress("UtilityClassWithPublicConstructor")
    class DeferredPixelCopy {
        companion object {
            val copies = LinkedBlockingQueue<Pair<Bitmap, PixelCopy.OnPixelCopyFinishedListener>>()

            fun awaitCopy() = checkNotNull(copies.poll(5, TimeUnit.SECONDS))

            @JvmStatic
            @Implementation
            @Suppress("UNUSED_PARAMETER")
            fun request(source: Surface, dest: Bitmap, listener: PixelCopy.OnPixelCopyFinishedListener, handler: Handler) {
                check(Thread.currentThread() !== handler.looper.thread)
                copies += dest to listener
            }
        }
    }

    @Test
    fun delayedControllerTapStillWorksForItsCurrentView() {
        var updates = 0
        val fragment = object : PlayerFragment() {
            override fun onNetworkRestored() = Unit
            override fun updateProgress() { updates++ }
        }
        val binding = playerBinding()
        ReflectionHelpers.setField(fragment, "_binding", binding)
        val detector = controllerTapDetector(fragment, binding)
        sendTap(detector)
        shadowOf(Looper.getMainLooper())
            .idleFor((ViewConfiguration.getDoubleTapTimeout() + 250).toLong(), TimeUnit.MILLISECONDS)
        assertEquals(View.VISIBLE, binding.playerControls.root.visibility)
        assertTrue(updates > 0)
        fragment.onDestroyView()
    }

    @Test
    fun delayedControllerTapIsCancelledAtViewDestruction() {
        val fragment = object : PlayerFragment() {
            override fun onNetworkRestored() = Unit
        }
        val binding = playerBinding()
        ReflectionHelpers.setField(fragment, "_binding", binding)
        val detector = controllerTapDetector(fragment, binding)
        ReflectionHelpers.setField(fragment, "controllerTapDetector", detector)
        sendTap(detector)
        val handler = ReflectionHelpers.getField<Handler>(detector, "mHandler")
        val tapMessage = ReflectionHelpers.getStaticField<Int>(GestureDetector::class.java, "TAP")
        assertTrue(handler.hasMessages(tapMessage))

        fragment.onDestroyView()

        assertFalse(handler.hasMessages(tapMessage))
        assertNull(ReflectionHelpers.getField<Any?>(fragment, "controllerTapDetector"))
        assertNull(ReflectionHelpers.getField<Any?>(fragment, "_binding"))
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
        assertEquals(View.GONE, binding.playerControls.root.visibility)
    }

    @Test
    fun staleTapCannotShowControlsOnARecreatedView() {
        val fragment = object : PlayerFragment() {
            override fun onNetworkRestored() = Unit
            override fun updateProgress() { error("Stale tap updated progress") }
        }
        val original = playerBinding()
        ReflectionHelpers.setField(fragment, "_binding", original)
        val detector = controllerTapDetector(fragment, original)
        sendTap(detector)
        val replacement = playerBinding()
        ReflectionHelpers.setField(fragment, "_binding", replacement)

        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)

        assertEquals(View.GONE, original.playerControls.root.visibility)
        assertEquals(View.GONE, replacement.playerControls.root.visibility)
        val listener = ReflectionHelpers.getField<GestureDetector.OnDoubleTapListener>(detector, "mDoubleTapListener")
        val event = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 0f, 0f, 0)
        try {
            assertFalse(listener.onDoubleTap(event))
            assertFalse(listener.onSingleTapConfirmed(event))
        } finally {
            event.recycle()
        }
        fragment.onDestroyView()
    }

    private fun playerBinding(): FragmentPlayerBinding {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.BaseDarkTheme)
        return FragmentPlayerBinding.inflate(LayoutInflater.from(context)).also {
            it.playerControls.root.visibility = View.GONE
        }
    }

    private fun controllerTapDetector(fragment: PlayerFragment, binding: FragmentPlayerBinding): GestureDetector {
        ReflectionHelpers.setField(fragment, "prefs", binding.root.context.prefs())
        return ReflectionHelpers.callInstanceMethod(fragment, "createControllerTapDetector",
            ReflectionHelpers.ClassParameter.from(FragmentPlayerBinding::class.java, binding),
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, true))
    }

    private fun sendTap(detector: GestureDetector) {
        val now = SystemClock.uptimeMillis()
        for ((action, time) in listOf(MotionEvent.ACTION_DOWN to now, MotionEvent.ACTION_UP to now + 20)) {
            val event = MotionEvent.obtain(now, time, action, 100f, 100f, 0)
            detector.onTouchEvent(event)
            event.recycle()
        }
    }

    @Test
    @Config(sdk = [28])
    @Suppress("DEPRECATION")
    fun systemBarCallbacksUpdateAttachedWindowAndIgnoreDetachedCalls() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val activity = controller.get()
        val fragment = IvsPlayerFragment()
        val host = object : FragmentHostCallback<FragmentActivity>(activity, Handler(Looper.getMainLooper()), 0) {
            override fun onGetHost() = activity
        }
        ReflectionHelpers.setField(fragment, "mHost", host)
        try {
            val decor = activity.window.decorView
            val hiddenFlags = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            ReflectionHelpers.callInstanceMethod<Unit>(fragment, "hideStatusBar")
            assertEquals(hiddenFlags, decor.systemUiVisibility and hiddenFlags)
            ReflectionHelpers.callInstanceMethod<Unit>(fragment, "showStatusBar")
            assertEquals(0, decor.systemUiVisibility and hiddenFlags)

            ReflectionHelpers.callInstanceMethod<Unit>(fragment, "hideStatusBar")
            val visibilityBeforeDetach = decor.systemUiVisibility
            ReflectionHelpers.setField(fragment, "mHost", null)
            ReflectionHelpers.callInstanceMethod<Unit>(fragment, "showStatusBar")
            assertEquals(visibilityBeforeDetach, decor.systemUiVisibility)
            ReflectionHelpers.callInstanceMethod<Unit>(fragment, "hideStatusBar")
            assertEquals(visibilityBeforeDetach, decor.systemUiVisibility)
        } finally {
            ReflectionHelpers.setField(fragment, "mHost", null)
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun systemBarCallbacksWithoutAnActivityAreIgnored() {
        val fragment = IvsPlayerFragment()
        for (binding in listOf(playerBinding(), null)) {
            ReflectionHelpers.setField(fragment, "_binding", binding)
            ReflectionHelpers.callInstanceMethod<Unit>(fragment, "showStatusBar")
            ReflectionHelpers.callInstanceMethod<Unit>(fragment, "hideStatusBar")
        }
    }

    @Test
    fun controllerCallbacksAfterViewDestructionAreIgnored() {
        val fragment = IvsPlayerFragment()
        for (method in listOf("showController", "hideController")) {
            for (force in listOf(false, true)) {
                ReflectionHelpers.callInstanceMethod<Unit>(fragment, method,
                    ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, force))
            }
        }
        assertNull(ReflectionHelpers.getField<Any?>(fragment, "controllerAnimation"))
    }

    @Test
    fun keyboardListenerMovesWithTheViewAndIsRemovedAfterDetachedDestruction() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val activity = controller.get()
        val container = android.widget.FrameLayout(activity)
        activity.setContentView(container)
        val fragment = object : PlayerFragment() {
            override fun onNetworkRestored() = Unit
        }
        val view = View(activity)
        var calls = 0
        val listener = android.view.ViewTreeObserver.OnGlobalLayoutListener { calls++ }
        ReflectionHelpers.callInstanceMethod<Unit>(fragment, "setKeyboardLayoutListener",
            ReflectionHelpers.ClassParameter.from(View::class.java, view),
            ReflectionHelpers.ClassParameter.from(android.view.ViewTreeObserver.OnGlobalLayoutListener::class.java, listener))
        try {
            container.addView(view)
            val observer = view.viewTreeObserver
            val attachedCalls = calls
            observer.dispatchOnGlobalLayout()
            assertEquals(attachedCalls + 1, calls)

            container.removeView(view)
            val detachedCalls = calls
            observer.dispatchOnGlobalLayout()
            assertEquals(detachedCalls, calls)

            container.addView(view)
            val reattachedCalls = calls
            observer.dispatchOnGlobalLayout()
            assertEquals(reattachedCalls + 1, calls)
            container.removeView(view)
            fragment.onDestroyView()
            val destroyedCalls = calls
            observer.dispatchOnGlobalLayout()
            assertEquals(destroyedCalls, calls)
            assertNull(ReflectionHelpers.getField<Any?>(fragment, "keyboardLayoutView"))
            assertNull(ReflectionHelpers.getField<Any?>(fragment, "keyboardGlobalLayoutListener"))
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
