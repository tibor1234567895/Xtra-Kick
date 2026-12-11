package com.xtrakick.app.ui.multipov

import com.amazonaws.ivs.player.Quality
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MultiPovQualityTest {
    private fun quality(height: Int, fps: Float, bitrate: Int): Quality =
        Quality::class.java.declaredConstructors.single().apply { isAccessible = true }
            .newInstance("${height}p", "", "", "", "", emptyArray<String>(), bitrate, height * 16 / 9, height, fps, false) as Quality

    @Test
    fun labelsUseTheAvailableRenditionWithoutDuplicatingTheResolution() {
        val ladder = listOf(quality(1080, 60f, 8_000_000), quality(360, 30f, 600_000))

        assertEquals("1080p60", MultiPovQuality.P1080.renditionLabel(ladder))
        assertEquals("360p30", MultiPovQuality.P360.renditionLabel(ladder))
        assertNull(MultiPovQuality.SOURCE.renditionLabel(ladder))
        assertNull(MultiPovQuality.P720.renditionLabel(ladder))
    }

    @Test
    fun labelsDescribeTheCeilingRatherThanALowerAdaptivePlaybackRendition() {
        val ladder = listOf(quality(720, 30f, 1_000_000), quality(720, 60f, 3_000_000), quality(360, 30f, 600_000))

        assertEquals("720p60", MultiPovQuality.P720.renditionLabel(ladder))
        assertNull(MultiPovQuality.P1080.renditionLabel(emptyList()))
    }
}
