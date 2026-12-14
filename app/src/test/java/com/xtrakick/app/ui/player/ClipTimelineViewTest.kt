package com.xtrakick.app.ui.player

import android.app.Application
import android.view.MotionEvent
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@Config(application = Application::class)
@RunWith(RobolectricTestRunner::class)
class ClipTimelineViewTest {
    @Test
    fun disablingDuringDragReleasesParentAndIgnoresTouchesUntilNewGesture() {
        val context = RuntimeEnvironment.getApplication()
        var interceptBlocked = false
        val parent = object : FrameLayout(context) {
            override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
                interceptBlocked = disallowIntercept
            }
        }
        val timeline = ClipTimelineView(context)
        parent.addView(timeline)
        timeline.layout(0, 0, 1000, 100)
        var changes = 0
        timeline.onRangeChanged = { _, _, _ -> changes++ }
        timeline.onPlayheadScrubbing = { changes++ }
        fun touch(action: Int, x: Float): Boolean {
            val event = MotionEvent.obtain(0, 0, action, x, 50f, 0)
            return try { timeline.onTouchEvent(event) } finally { event.recycle() }
        }

        assertTrue(touch(MotionEvent.ACTION_DOWN, 0f))
        assertTrue(interceptBlocked)
        timeline.isEnabled = false
        assertFalse(interceptBlocked)
        assertFalse(touch(MotionEvent.ACTION_MOVE, 300f))
        assertFalse(touch(MotionEvent.ACTION_DOWN, 500f))
        timeline.isEnabled = true
        touch(MotionEvent.ACTION_MOVE, 200f)
        assertEquals(0, changes)
        assertTrue(touch(MotionEvent.ACTION_DOWN, 500f))
        assertTrue(changes > 0)
    }
}
