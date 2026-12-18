package com.xtrakick.app.ui.player

import android.app.Application
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.widget.ImageView
import com.xtrakick.app.ui.player.PlayerViewLifecycleTest.DeferredPixelCopy
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@Config(
    application = Application::class,
    sdk = [33],
    shadows = [
        DeferredPixelCopy::class,
        PlayerViewLifecycleTest.ValidSurface::class,
        PlayerViewLifecycleTest.CaptureSurfaceView::class,
    ],
)
@RunWith(RobolectricTestRunner::class)
class VideoReturnFrameTest {
    private val context = RuntimeEnvironment.getApplication()
    private val cover = ImageView(context).apply { visibility = View.GONE }
    private val video = SurfaceView(context).apply { layout(0, 0, 3840, 2160) }
    private val main = shadowOf(Looper.getMainLooper())

    @Before
    fun resetCopies() {
        DeferredPixelCopy.copies.clear()
    }

    @Test
    fun boundedCaptureSurvivesLongBackgroundAndClearsOnFirstBuffer() {
        val frame = capturedFrame()
        frame.onStop()
        main.idleFor(Duration.ofMinutes(1))
        frame.showUntilVideoReturns()
        assertEquals(View.VISIBLE, cover.visibility)
        finishProbe(PixelCopy.ERROR_SOURCE_NO_DATA)
        assertEquals(View.VISIBLE, cover.visibility)
        finishProbe(PixelCopy.SUCCESS)
        assertEquals(View.GONE, cover.visibility)
        assertNull(cover.drawable)
    }

    @Test
    fun pauseWithoutPromptStopExpires() {
        val frame = capturedFrame()
        main.idleFor(Duration.ofSeconds(2))
        frame.onStop()
        frame.showUntilVideoReturns()
        assertEquals(View.GONE, cover.visibility)
    }

    @Test
    fun lateCaptureAfterImmediateReturnIsIgnored() {
        val frame = VideoReturnFrame(video, cover)
        frame.capture()
        frame.onStop()
        frame.showUntilVideoReturns()
        DeferredPixelCopy.awaitCopy().second.onPixelCopyFinished(PixelCopy.SUCCESS)
        frame.showUntilVideoReturns()
        assertEquals(View.GONE, cover.visibility)
    }

    @Test
    fun staleProbeCannotHideNextPreviewAndStalledCopyCannotLeaveItStuck() {
        val first = capturedFrame()
        first.onStop()
        first.showUntilVideoReturns()
        main.idleFor(Duration.ofMillis(100))
        val stale = DeferredPixelCopy.awaitCopy()
        first.clear()
        val second = capturedFrame()
        second.onStop()
        second.showUntilVideoReturns()
        stale.second.onPixelCopyFinished(PixelCopy.SUCCESS)
        assertEquals(View.VISIBLE, cover.visibility)
        main.idleFor(Duration.ofSeconds(3))
        DeferredPixelCopy.awaitCopy().second.onPixelCopyFinished(PixelCopy.ERROR_SOURCE_NO_DATA)
        assertEquals(View.GONE, cover.visibility)
        assertNull(cover.drawable)
    }

    @Test
    fun stopBeforeResumeCancelsPreviewAndDoesNotReuseItOnNextStart() {
        val frame = capturedFrame()
        frame.onStop()
        frame.showUntilVideoReturns()
        frame.onStop()
        assertEquals(View.GONE, cover.visibility)
        main.idleFor(Duration.ofSeconds(3))
        frame.showUntilVideoReturns()
        assertEquals(View.GONE, cover.visibility)
        assertNull(cover.drawable)
    }

    @Test
    fun terminalErrorDropsPreviewImmediately() {
        val frame = capturedFrame()
        frame.onStop()
        frame.showUntilVideoReturns()
        finishProbe(PixelCopy.ERROR_SOURCE_INVALID)
        assertEquals(View.GONE, cover.visibility)
    }

    private fun finishProbe(result: Int) {
        main.idleFor(Duration.ofMillis(80))
        val copy = DeferredPixelCopy.awaitCopy()
        assertEquals(1, copy.first.width)
        copy.second.onPixelCopyFinished(result)
    }

    private fun capturedFrame() = VideoReturnFrame(video, cover).also {
        it.capture()
        val copy = DeferredPixelCopy.awaitCopy()
        assertEquals(960, copy.first.width)
        assertEquals(540, copy.first.height)
        copy.second.onPixelCopyFinished(PixelCopy.SUCCESS)
    }
}
