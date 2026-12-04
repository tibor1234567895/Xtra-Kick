package com.xtrakick.app.ui.multipov

import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.ContextThemeWrapper
import android.view.GestureDetector
import android.view.LayoutInflater
import android.view.MotionEvent
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.FragmentHostCallback
import com.xtrakick.app.R
import com.xtrakick.app.databinding.FragmentMultipovBinding
import org.junit.Assert.assertFalse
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
    fun delayedShellTapCannotActOnDestroyedOrRecreatedView() {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.DarkTheme)
        val activity = Robolectric.buildActivity(AppCompatActivity::class.java).get()
        for (recreate in listOf(false, true)) {
            val fragment = MultiPovFragment()
            val binding = FragmentMultipovBinding.inflate(LayoutInflater.from(context))
            ReflectionHelpers.setField(fragment, "componentContext", ContextWrapper(context))
            ReflectionHelpers.setField(fragment, "mHost",
                object : FragmentHostCallback<AppCompatActivity>(activity, Handler(Looper.getMainLooper()), 0) {
                    override fun onGetHost() = activity
                })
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
}
