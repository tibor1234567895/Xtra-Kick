package com.xtrakick.app.ui.player

import android.app.Application
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import com.xtrakick.app.ui.player.PlayerViewLifecycleTest.DeferredPixelCopy
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
class PlayerLoadingIndicatorTest {
    private val video = SurfaceView(RuntimeEnvironment.getApplication()).apply { layout(0, 0, 3840, 2160) }
    private val main = shadowOf(Looper.getMainLooper())
    private val visibility = mutableListOf<Boolean>()
    private val indicator = PlayerLoadingIndicator { visibility += it }

    @Before
    fun resetCopies() {
        DeferredPixelCopy.copies.clear()
    }

    @Test
    fun fastReturnNeverFlashesOrCapturesAFallbackImage() {
        indicator.waitForVideo(video)
        main.idleFor(Duration.ofMillis(199))
        assertTrue(DeferredPixelCopy.copies.isEmpty())
        assertTrue(visibility.isEmpty())
        finishProbe(1, PixelCopy.SUCCESS)
        assertTrue(visibility.isEmpty())
    }

    @Test
    fun playingWithoutVideoKeepsSpinnerUntilFirstBuffer() {
        indicator.waitForVideo(video)
        finishProbe(200, PixelCopy.ERROR_SOURCE_NO_DATA)
        indicator.buffering = false
        assertTrue(visibility.last())
        finishProbe(80, PixelCopy.ERROR_SOURCE_NO_DATA)
        assertTrue(visibility.last())
        finishProbe(80, PixelCopy.SUCCESS)
        assertEquals(listOf(true, false), visibility)
    }

    @Test
    fun firstFrameDoesNotDismissRealBuffering() {
        indicator.waitForVideo(video)
        finishProbe(200, PixelCopy.ERROR_SOURCE_NO_DATA)
        indicator.buffering = true
        indicator.stopWaiting()
        assertTrue(visibility.last())
        indicator.buffering = false
        assertEquals(listOf(true, false), visibility)
        main.idleFor(Duration.ofSeconds(6))
        assertTrue(DeferredPixelCopy.copies.isEmpty())
    }

    @Test
    fun staleProbeCannotHideNextSpinnerAndStalledCopyTimesOut() {
        indicator.waitForVideo(video)
        main.idleFor(Duration.ofMillis(200))
        val stale = DeferredPixelCopy.awaitCopy()
        indicator.stopWaiting()
        indicator.waitForVideo(video)
        finishProbe(200, PixelCopy.ERROR_SOURCE_NO_DATA)
        stale.second.onPixelCopyFinished(PixelCopy.SUCCESS)
        assertTrue(visibility.last())
        main.idleFor(Duration.ofSeconds(5))
        assertFalse(visibility.last())
        DeferredPixelCopy.awaitCopy().second.onPixelCopyFinished(PixelCopy.ERROR_SOURCE_NO_DATA)
        assertFalse(visibility.last())
    }

    @Test
    fun firstFrameCallbackBeforeDelayCancelsProbe() {
        indicator.waitForVideo(video)
        indicator.stopWaiting()
        main.idleFor(Duration.ofSeconds(1))
        assertTrue(DeferredPixelCopy.copies.isEmpty())
        assertTrue(visibility.isEmpty())
    }

    @Test
    fun unrecoverableCopyErrorClearsSpinner() {
        indicator.waitForVideo(video)
        finishProbe(200, PixelCopy.ERROR_SOURCE_NO_DATA)
        finishProbe(80, PixelCopy.ERROR_SOURCE_INVALID)
        assertFalse(visibility.last())
    }

    private fun finishProbe(delayMs: Long, result: Int) {
        main.idleFor(Duration.ofMillis(delayMs))
        val (bitmap, callback) = DeferredPixelCopy.awaitCopy()
        assertEquals(1, bitmap.width)
        assertEquals(1, bitmap.height)
        callback.onPixelCopyFinished(result)
    }
}
