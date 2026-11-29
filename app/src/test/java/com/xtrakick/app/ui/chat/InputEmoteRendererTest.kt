package com.xtrakick.app.ui.chat

import android.app.Activity
import android.app.Application
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.text.Editable
import android.view.View
import android.widget.EditText
import androidx.fragment.app.Fragment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class InputEmoteRendererTest {
    @Test
    fun lateImageCompletionStaysStoppedUntilChatResumes() {
        Robolectric.buildActivity(Activity::class.java).setup().visible().use { controller ->
            val input = EditText(controller.get())
            controller.get().setContentView(input)
            input.setText("emote")
            val renderer = InputEmoteRenderer(Fragment(), input, "4") { emptyMap() }
            val drawable = AnimatedDrawable()
            renderer.setAnimationsFrozen(true)
            addSpan(renderer, input, drawable)
            assertFalse(drawable.isRunning)
            renderer.setAnimationsFrozen(false)
            assertTrue(drawable.isRunning)
            renderer.setAnimationsFrozen(true)
            assertFalse(drawable.isRunning)
            renderer.detach()
        }
    }

    @Test
    fun hiddenInputDoesNotStartNewAnimations() {
        Robolectric.buildActivity(Activity::class.java).setup().visible().use { controller ->
            val input = EditText(controller.get())
            controller.get().setContentView(input)
            input.setText("emote")
            input.visibility = View.GONE
            val renderer = InputEmoteRenderer(Fragment(), input, "4") { emptyMap() }
            val drawable = AnimatedDrawable()
            addSpan(renderer, input, drawable)
            renderer.setAnimationsFrozen(false)
            assertFalse(drawable.isRunning)
            input.visibility = View.VISIBLE
            renderer.setAnimationsFrozen(false)
            assertTrue(drawable.isRunning)
            renderer.detach()
            assertFalse(drawable.isRunning)
        }
    }

    @Test
    fun wideEmotePreservesAspectRatioAtFullHeight() {
        Robolectric.buildActivity(Activity::class.java).setup().visible().use { controller ->
            val input = EditText(controller.get())
            controller.get().setContentView(input)
            input.setText("ome5")
            val renderer = InputEmoteRenderer(Fragment(), input, "4") { emptyMap() }
            val wideDrawable = AnimatedDrawable(intrinsicW = 96, intrinsicH = 32)
            ReflectionHelpers.callInstanceMethod<Unit>(
                renderer,
                "addSpan",
                ClassParameter.from(Editable::class.java, input.editableText),
                ClassParameter.from(Int::class.javaPrimitiveType, 0),
                ClassParameter.from(Int::class.javaPrimitiveType, 4),
                ClassParameter.from(Drawable::class.java, wideDrawable),
            )
            assertEquals(wideDrawable.bounds.height() * 3, wideDrawable.bounds.width())
            renderer.detach()
        }
    }

    private fun addSpan(renderer: InputEmoteRenderer, input: EditText, drawable: Drawable) {
        ReflectionHelpers.callInstanceMethod<Unit>(renderer, "addSpan",
            ClassParameter.from(Editable::class.java, input.editableText),
            ClassParameter.from(Int::class.javaPrimitiveType, 0),
            ClassParameter.from(Int::class.javaPrimitiveType, 5),
            ClassParameter.from(Drawable::class.java, drawable),
        )
    }

    private class AnimatedDrawable(
        private val intrinsicW: Int = -1,
        private val intrinsicH: Int = -1,
    ) : Drawable(), Animatable {
        private var running = false
        override fun getIntrinsicWidth() = intrinsicW
        override fun getIntrinsicHeight() = intrinsicH
        override fun start() { running = true }
        override fun stop() { running = false }
        override fun isRunning() = running
        override fun draw(canvas: Canvas) = Unit
        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(colorFilter: ColorFilter?) = Unit
        @Suppress("OVERRIDE_DEPRECATION")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}
