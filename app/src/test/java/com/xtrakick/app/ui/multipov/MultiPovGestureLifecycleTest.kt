package com.xtrakick.app.ui.multipov

import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.ContextThemeWrapper
import android.view.GestureDetector
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.FragmentActivity
import androidx.fragment.app.FragmentHostCallback
import com.xtrakick.app.R
import com.xtrakick.app.databinding.FragmentMultipovBinding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class MultiPovGestureLifecycleTest {
    @Test
    fun lateThermalCallbackCannotAccessADetachedFragment() {
        val activity = Robolectric.buildActivity(FragmentActivity::class.java).get()
        val fragment = hostedFragment(activity)
        ReflectionHelpers.callInstanceMethod<Unit>(fragment, "registerAdaptiveMonitors")
        val listener = ReflectionHelpers.getField<PowerManager.OnThermalStatusChangedListener>(fragment, "thermalStatusListener")
        ReflectionHelpers.callInstanceMethod<Unit>(fragment, "unregisterAdaptiveMonitors")
        ReflectionHelpers.setField(fragment, "mHost", null)
        ReflectionHelpers.setField(fragment, "componentContext", null)

        listener.onThermalStatusChanged(PowerManager.THERMAL_STATUS_MODERATE)
    }

    @Test
    fun keyboardObserverIsRemovedWhenTheViewDetachesBeforeDestruction() {
        val activityController = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val activity = activityController.get()
        val container = FrameLayout(activity)
        activity.setContentView(container)
        val fragment = hostedFragment(activity)
        val view = View(activity)
        var calls = 0
        val listener = ViewTreeObserver.OnGlobalLayoutListener { calls++ }
        ReflectionHelpers.callInstanceMethod<Unit>(fragment, "setKeyboardLayoutListener",
            ReflectionHelpers.ClassParameter.from(View::class.java, view),
            ReflectionHelpers.ClassParameter.from(ViewTreeObserver.OnGlobalLayoutListener::class.java, listener))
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
            assertNull(ReflectionHelpers.getField<Any?>(fragment, "keyboardLayoutListener"))
        } finally {
            activityController.pause().stop().destroy()
        }
    }

    @Test
    fun delayedShellTapCannotActOnDestroyedOrRecreatedView() {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.DarkTheme)
        val activity = Robolectric.buildActivity(AppCompatActivity::class.java).get()
        for (recreate in listOf(false, true)) {
            val fragment = hostedFragment(activity, context)
            val binding = FragmentMultipovBinding.inflate(LayoutInflater.from(context))
            ReflectionHelpers.setField(fragment, "_binding", binding)
            ReflectionHelpers.callInstanceMethod<Unit>(fragment, "setupGestures")
            val detector = ReflectionHelpers.getField<GestureDetector>(fragment, "gestureDetector")
            val now = SystemClock.uptimeMillis()
            for ((action, time) in listOf(MotionEvent.ACTION_DOWN to now, MotionEvent.ACTION_UP to now + 20)) {
                val event = MotionEvent.obtain(now, time, action, 100f, 100f, 0)
                detector.onTouchEvent(event)
                event.recycle()
            }
            ReflectionHelpers.setField(fragment, "_binding",
                if (recreate) FragmentMultipovBinding.inflate(LayoutInflater.from(context)) else null)

            shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)

            val listener = ReflectionHelpers.getField<GestureDetector.OnDoubleTapListener>(detector, "mDoubleTapListener")
            val event = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 0f, 0f, 0)
            try {
                assertFalse(listener.onDoubleTap(event))
                assertFalse(listener.onSingleTapConfirmed(event))
            } finally {
                event.recycle()
            }
        }
    }

    private fun hostedFragment(activity: FragmentActivity, context: Context = activity): MultiPovFragment =
        MultiPovFragment().apply {
            ReflectionHelpers.setField(this, "componentContext", ContextWrapper(context))
            ReflectionHelpers.setField(this, "mHost",
                object : FragmentHostCallback<FragmentActivity>(activity, Handler(Looper.getMainLooper()), 0) {
                    override fun onGetHost() = activity
                })
        }
}
