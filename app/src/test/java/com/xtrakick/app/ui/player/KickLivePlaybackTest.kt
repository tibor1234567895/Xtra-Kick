package com.xtrakick.app.ui.player

import com.xtrakick.app.ui.multipov.MultiPovQuality
import com.xtrakick.app.util.AppConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KickLivePlaybackTest {

    @Test
    fun shouldUseIvsOnlyForKickWhenEnabled() {
        assertTrue(
            KickLivePlayback.shouldUseIvs(
                streamSource = AppConstants.KICK,
                enginePreference = KickLivePlayback.ENGINE_IVS,
                forceStandardEngine = false
            )
        )
        assertFalse(
            KickLivePlayback.shouldUseIvs(
                streamSource = AppConstants.KICK,
                enginePreference = KickLivePlayback.ENGINE_EXO_ONLY,
                forceStandardEngine = false
            )
        )
        assertFalse(
            KickLivePlayback.shouldUseIvs(
                streamSource = null,
                enginePreference = KickLivePlayback.ENGINE_IVS,
                forceStandardEngine = false
            )
        )
    }

    @Test
    fun shouldUseIvsHonorsSessionFallbackFlag() {
        assertFalse(
            KickLivePlayback.shouldUseIvs(
                streamSource = AppConstants.KICK,
                enginePreference = KickLivePlayback.ENGINE_IVS,
                forceStandardEngine = true
            )
        )
    }

    @Test
    fun resolveInitialBitrateDefaultsToHighFor1080pAndSource() {
        assertEquals(KickLivePlayback.BITRATE_1080P_60, KickLivePlayback.resolveInitialBitrate("1080p60"))
        assertEquals(KickLivePlayback.BITRATE_1080P_60, KickLivePlayback.resolveInitialBitrate("Source"))
        assertEquals(KickLivePlayback.BITRATE_1080P_60, KickLivePlayback.resolveInitialBitrate("auto"))
        assertEquals(KickLivePlayback.BITRATE_1080P_60, KickLivePlayback.resolveInitialBitrate(null))
        assertEquals(KickLivePlayback.BITRATE_1080P, KickLivePlayback.resolveInitialBitrate("1080p30"))
    }

    @Test
    fun resolveInitialBitrateResolvesLowerResolutions() {
        assertEquals(KickLivePlayback.BITRATE_720P_60, KickLivePlayback.resolveInitialBitrate("720p60"))
        assertEquals(KickLivePlayback.BITRATE_720P, KickLivePlayback.resolveInitialBitrate("720p30"))
        assertEquals(KickLivePlayback.BITRATE_480P, KickLivePlayback.resolveInitialBitrate("480p30"))
        assertEquals(KickLivePlayback.BITRATE_360P, KickLivePlayback.resolveInitialBitrate("360p"))
        assertEquals(KickLivePlayback.BITRATE_160P, KickLivePlayback.resolveInitialBitrate("160p"))
    }

    @Test
    fun resolveInitialBitrateMatchesAllMultiPovQualities() {
        assertEquals(KickLivePlayback.BITRATE_1080P_60, KickLivePlayback.resolveInitialBitrate(MultiPovQuality.SOURCE.prefValue))
        assertEquals(KickLivePlayback.BITRATE_1080P, KickLivePlayback.resolveInitialBitrate(MultiPovQuality.P1080.prefValue))
        assertEquals(KickLivePlayback.BITRATE_720P, KickLivePlayback.resolveInitialBitrate(MultiPovQuality.P720.prefValue))
        assertEquals(KickLivePlayback.BITRATE_480P, KickLivePlayback.resolveInitialBitrate(MultiPovQuality.P480.prefValue))
        assertEquals(KickLivePlayback.BITRATE_360P, KickLivePlayback.resolveInitialBitrate(MultiPovQuality.P360.prefValue))
    }

    @Test
    fun recordBitrateOverridesStaticDefaults() {
        KickLivePlayback.clearBitrateCache()
        try {
            KickLivePlayback.recordBitrate("1080p60", 8_500_000)
            assertEquals(8_500_000, KickLivePlayback.resolveInitialBitrate("1080p60"))

            KickLivePlayback.recordBitrate("720p60", 3_800_000)
            assertEquals(3_800_000, KickLivePlayback.resolveInitialBitrate("720p60"))
        } finally {
            KickLivePlayback.clearBitrateCache()
        }
    }

    @Test
    fun selectAudioSaverPrefers480p() {
        val key = KickLivePlayback.selectAudioSaverKey(
            listOf(
                KickLivePlayback.AudioSaverCandidate("1080p60", 1080, 8_000_000),
                KickLivePlayback.AudioSaverCandidate("720p60", 720, 4_500_000),
                KickLivePlayback.AudioSaverCandidate("480p30", 480, 1_500_000),
                KickLivePlayback.AudioSaverCandidate("360p30", 360, 800_000),
                KickLivePlayback.AudioSaverCandidate("160p30", 160, 350_000),
            )
        )
        assertEquals("480p30", key)
    }

    @Test
    fun selectAudioSaverPicksBest480pVariant() {
        val key = KickLivePlayback.selectAudioSaverKey(
            listOf(
                KickLivePlayback.AudioSaverCandidate("480p30", 480, 1_300_000),
                KickLivePlayback.AudioSaverCandidate("480p30 1.5 Mbps", 480, 1_500_000),
                KickLivePlayback.AudioSaverCandidate("360p30", 360, 700_000),
            )
        )
        assertEquals("480p30 1.5 Mbps", key)
    }

    @Test
    fun selectAudioSaverFallsBackBelow480p() {
        val key = KickLivePlayback.selectAudioSaverKey(
            listOf(
                KickLivePlayback.AudioSaverCandidate("720p60", 720, 4_500_000),
                KickLivePlayback.AudioSaverCandidate("360p30", 360, 800_000),
                KickLivePlayback.AudioSaverCandidate("160p30", 160, 350_000),
            )
        )
        assertEquals("360p30", key)
    }

    @Test
    fun selectAudioSaverReturnsNullWhenEmpty() {
        assertEquals(null, KickLivePlayback.selectAudioSaverKey(emptyList()))
    }

    @Test
    fun selectAudioSaverHonorsPreferredHeightAndFallback() {
        val ladder = listOf(
            KickLivePlayback.AudioSaverCandidate("1080p60", 1080, 8_000_000),
            KickLivePlayback.AudioSaverCandidate("480p30", 480, 1_500_000),
            KickLivePlayback.AudioSaverCandidate("360p30", 360, 800_000),
            KickLivePlayback.AudioSaverCandidate("160p30", 160, 350_000),
        )
        assertEquals("360p30", KickLivePlayback.selectAudioSaverKey(ladder, preferredHeight = 360))
        assertEquals("160p30", KickLivePlayback.selectAudioSaverKey(ladder, preferredHeight = 160))
        assertEquals(
            "160p30",
            KickLivePlayback.selectAudioSaverKey(
                listOf(
                    KickLivePlayback.AudioSaverCandidate("480p30", 480, 1_500_000),
                    KickLivePlayback.AudioSaverCandidate("160p30", 160, 350_000),
                ),
                preferredHeight = 360
            )
        )
    }

    @Test
    fun parseAudioSaverHeightNormalizesValidAndUnknownValues() {
        assertEquals(480, KickLivePlayback.parseAudioSaverHeight(null))
        assertEquals(480, KickLivePlayback.parseAudioSaverHeight("480"))
        assertEquals(480, KickLivePlayback.parseAudioSaverHeight("480p"))
        assertEquals(360, KickLivePlayback.parseAudioSaverHeight("360"))
        assertEquals(360, KickLivePlayback.parseAudioSaverHeight("360p"))
        assertEquals(160, KickLivePlayback.parseAudioSaverHeight("160"))
        assertEquals(160, KickLivePlayback.parseAudioSaverHeight("160P"))
        assertEquals(480, KickLivePlayback.parseAudioSaverHeight("invalid"))
    }

    @Test
    fun estimateSegmentDownloadTimeMsCalculatesAccurately() {
        // 9 Mbps segment with 2000ms duration on 130 Mbps Wi-Fi: (9M * 2000) / 130M = ~138ms
        val timeMs = KickLivePlayback.estimateSegmentDownloadTimeMs(
            bandwidthEstimateBps = 130_000_000L,
            targetBitrateBps = 9_000_000,
            segmentDurationMs = 2_000L
        )
        assertEquals(138L, timeMs)

        // Invalid or zero estimates return 0L
        assertEquals(0L, KickLivePlayback.estimateSegmentDownloadTimeMs(0L, 9_000_000))
        assertEquals(0L, KickLivePlayback.estimateSegmentDownloadTimeMs(130_000_000L, 0))
    }

    @Test
    fun isBufferHealthyForRecoveryEvaluatesPhysicsAccurately() {
        val targetBitrate = 9_000_000 // 9 Mbps (1080p60)
        val highBandwidth = 130_000_000L // 130 Mbps
        val lowBandwidth = 11_000_000L // 11 Mbps

        // On 130 Mbps Wi-Fi, a 1.14s (1140ms) buffer is comfortably healthy
        assertTrue(
            KickLivePlayback.isBufferHealthyForRecovery(
                forwardBufferMs = 1_140L,
                bandwidthEstimateBps = highBandwidth,
                targetBitrateBps = targetBitrate
            )
        )

        // On 11 Mbps, downloading a 2s 9 Mbps chunk takes ~1.63s; 1.14s buffer is NOT safe
        assertFalse(
            KickLivePlayback.isBufferHealthyForRecovery(
                forwardBufferMs = 1_140L,
                bandwidthEstimateBps = lowBandwidth,
                targetBitrateBps = targetBitrate
            )
        )

        // Forward buffer below the absolute minimum safe floor (750ms) is never healthy
        assertFalse(
            KickLivePlayback.isBufferHealthyForRecovery(
                forwardBufferMs = 500L,
                bandwidthEstimateBps = highBandwidth,
                targetBitrateBps = targetBitrate
            )
        )
    }

    @Test
    fun hasSufficientBandwidthRequiresTwentyFivePercentOverhead() {
        val targetBitrate = 8_000_000 // 8 Mbps
        // Needs 10 Mbps (8 * 1.25)
        assertFalse(KickLivePlayback.hasSufficientBandwidth(9_900_000L, targetBitrate))
        assertTrue(KickLivePlayback.hasSufficientBandwidth(10_000_000L, targetBitrate))
        assertTrue(KickLivePlayback.hasSufficientBandwidth(250_000_000L, targetBitrate))

        // Unknown or zero estimate passes
        assertTrue(KickLivePlayback.hasSufficientBandwidth(0L, targetBitrate))
        assertTrue(KickLivePlayback.hasSufficientBandwidth(-1L, targetBitrate))
        assertTrue(KickLivePlayback.hasSufficientBandwidth(5_000_000L, 0))
    }

    @Test
    fun isBufferSafeForDownscaledCatchupRequiresDoubleRebufferAndThreeSecondsFloor() {
        // Balanced (1500ms): 2x = 3000ms
        assertFalse(KickLivePlayback.isBufferSafeForDownscaledCatchup(2_900L, 1_500))
        assertTrue(KickLivePlayback.isBufferSafeForDownscaledCatchup(3_000L, 1_500))

        // Lowest (1000ms): 2x = 2000ms, but floor is 3000ms
        assertFalse(KickLivePlayback.isBufferSafeForDownscaledCatchup(2_500L, 1_000))
        assertTrue(KickLivePlayback.isBufferSafeForDownscaledCatchup(3_000L, 1_000))

        // Stable (2000ms): 2x = 4000ms
        assertFalse(KickLivePlayback.isBufferSafeForDownscaledCatchup(3_500L, 2_000))
        assertTrue(KickLivePlayback.isBufferSafeForDownscaledCatchup(4_000L, 2_000))
    }

    @Test
    fun estimateLiveForwardBufferMsCalculatesHeadroomAboveChunkFloor() {
        // Normal live latency (2280ms) -> 2280 - 1500 = 780ms
        assertEquals(780L, KickLivePlayback.estimateLiveForwardBufferMs(2_280L, 1_500, 15_000))

        // Large drift (5000ms) -> 5000 - 1500 = 3500ms
        assertEquals(3_500L, KickLivePlayback.estimateLiveForwardBufferMs(5_000L, 1_500, 15_000))

        // Close to live edge (< 1500ms) clamps to 0L
        assertEquals(0L, KickLivePlayback.estimateLiveForwardBufferMs(1_400L, 1_500, 15_000))

        // Capped by max buffer
        assertEquals(8_000L, KickLivePlayback.estimateLiveForwardBufferMs(12_000L, 1_500, 8_000))

        // Null or invalid latency falls back to rebufferMs
        assertEquals(1_500L, KickLivePlayback.estimateLiveForwardBufferMs(null, 1_500, 15_000))
        assertEquals(1_500L, KickLivePlayback.estimateLiveForwardBufferMs(-1L, 1_500, 15_000))
    }

    @Test
    fun selectQualityKeyMatchesResolutionEvenWhenOnly60FpsExists() {
        val standardLadder = listOf("auto", "1080p60", "720p60", "480p30", "360p30", "160p30", "audio_only", "chat_only")
        assertEquals("1080p60", KickLivePlayback.selectQualityKey("1080", standardLadder))
        assertEquals("720p60", KickLivePlayback.selectQualityKey("720", standardLadder))
        assertEquals("1080p60", KickLivePlayback.selectQualityKey("1080p60", standardLadder))

        val mixedLadder = listOf("auto", "1080p60", "1080p30", "720p60", "480p30")
        assertEquals("1080p30", KickLivePlayback.selectQualityKey("1080", mixedLadder))
        assertEquals("1080p60", KickLivePlayback.selectQualityKey("1080p60", mixedLadder))

        assertEquals(
            "1080p30",
            KickLivePlayback.selectQualityKey("1080p60", listOf("auto", "1080p30", "720p60"))
        )
        assertEquals(
            "720p60",
            KickLivePlayback.selectQualityKey("1080", listOf("auto", "720p60", "480p30"))
        )
        assertEquals(
            "480p30",
            KickLivePlayback.selectQualityKey("160", listOf("auto", "720p60", "480p30"))
        )
        assertNull(KickLivePlayback.selectQualityKey("1080", listOf("auto", "audio_only", "chat_only")))
        assertEquals("source", KickLivePlayback.selectQualityKey("1080", listOf("source", "audio_only")))
    }

    @Test
    fun selectBestVideoFormatIndexPrioritizesResolutionOverFramerate() {
        val twoFormats = listOf(
            KickLivePlayback.VideoFormatCandidate(index = 0, height = 1080, frameRate = 60f),
            KickLivePlayback.VideoFormatCandidate(index = 1, height = 720, frameRate = 60f),
        )
        assertEquals(0, KickLivePlayback.selectBestVideoFormatIndex("1080p", twoFormats))

        val heightVsFps = listOf(
            KickLivePlayback.VideoFormatCandidate(index = 0, height = 720, frameRate = 60f),
            KickLivePlayback.VideoFormatCandidate(index = 1, height = 1080, frameRate = 30f),
        )
        assertEquals(1, KickLivePlayback.selectBestVideoFormatIndex("1080p30", heightVsFps))
    }

    @Test
    fun selectBestVideoFormatIndexSourcePicksHighestResolutionFpsAndBitrate() {
        val ascendingFormats = listOf(
            KickLivePlayback.VideoFormatCandidate(index = 0, height = 160, frameRate = 30f, bitrate = 350_000),
            KickLivePlayback.VideoFormatCandidate(index = 1, height = 720, frameRate = 60f, bitrate = 4_500_000),
            KickLivePlayback.VideoFormatCandidate(index = 2, height = 1080, frameRate = 60f, bitrate = 6_000_000),
            KickLivePlayback.VideoFormatCandidate(index = 3, height = 1080, frameRate = 60f, bitrate = 8_500_000),
        )
        assertEquals(3, KickLivePlayback.selectBestVideoFormatIndex("source", ascendingFormats))
        assertEquals(3, KickLivePlayback.selectBestVideoFormatIndex("Source", ascendingFormats))
        assertEquals(3, KickLivePlayback.selectBestVideoFormatIndex("1080p60 (8.5 Mbps)", ascendingFormats))
        assertEquals(2, KickLivePlayback.selectBestVideoFormatIndex("1080p60 (6.0 Mbps)", ascendingFormats))
    }

    @Test
    fun selectQualityKeyPrefersHighestBitrateVariantOnDuplicateRungs() {
        assertEquals(
            "1080p60",
            KickLivePlayback.selectQualityKey("1080", listOf("1080p60", "1080p60 5.5 Mbps", "720p60"))
        )
        assertEquals(
            "1080p60 (8.0 Mbps)",
            KickLivePlayback.selectQualityKey("1080", listOf("1080p60 (6.0 Mbps)", "1080p60 (8.0 Mbps)", "720p60"))
        )
        assertEquals(
            "1080p60 (6.0 Mbps)",
            KickLivePlayback.selectQualityKey("1080p60 (6.0 Mbps)", listOf("1080p60 (6.0 Mbps)", "1080p60 (8.0 Mbps)"))
        )
    }

    @Test
    fun duplicateBitrateVariantsAcceptCommaDecimalLabels() {
        val keys = listOf("1080p60 (6,0 Mbps)", "1080p60 (8,0 Mbps)", "720p60")
        assertEquals(keys[1], KickLivePlayback.selectQualityKey("1080", keys))
        assertEquals(keys[0], KickLivePlayback.selectQualityKey(keys[0], keys))
        assertEquals(keys[1], KickLivePlayback.selectQualityKey(keys[1], keys))
        val formats = listOf(
            KickLivePlayback.VideoFormatCandidate(0, 1080, 60f, 6_000_000),
            KickLivePlayback.VideoFormatCandidate(1, 1080, 60f, 8_000_000),
        )
        assertEquals(0, KickLivePlayback.selectBestVideoFormatIndex(keys[0], formats))
        assertEquals(1, KickLivePlayback.selectBestVideoFormatIndex(keys[1], formats))
    }

    @Test
    fun resolveInitialBitrateMapsBareResolutionPrefsTo60FpsCeiling() {
        KickLivePlayback.clearBitrateCache()
        assertTrue(KickLivePlayback.BITRATE_1080P_60 >= 10_000_000)
        assertEquals(KickLivePlayback.BITRATE_1080P_60, KickLivePlayback.resolveInitialBitrate("1080"))
        assertEquals(KickLivePlayback.BITRATE_720P_60, KickLivePlayback.resolveInitialBitrate("720"))

        KickLivePlayback.recordBitrate("1080p60", 9_200_000)
        try {
            assertEquals(9_200_000, KickLivePlayback.resolveInitialBitrate("1080"))
        } finally {
            KickLivePlayback.clearBitrateCache()
        }
    }

    @Test
    fun shouldApplyVideoTrackOverrideIsIdempotent() {
        assertFalse(KickLivePlayback.shouldApplyVideoTrackOverride(false, listOf(2), 2))
        assertTrue(KickLivePlayback.shouldApplyVideoTrackOverride(true, listOf(2), 2))
        assertTrue(KickLivePlayback.shouldApplyVideoTrackOverride(false, null, 2))
        assertTrue(KickLivePlayback.shouldApplyVideoTrackOverride(false, listOf(1), 2))
    }

    @Test
    fun isIvsStreamOfflineErrorRecognizesStreamEndMarkersAndExcludesGenericErrors() {
        assertTrue(KickLivePlayback.isIvsStreamOfflineError(404, "ERROR", "Not found"))
        assertTrue(KickLivePlayback.isIvsStreamOfflineError(0, "ERROR", "Failed to load playlist: HTTP 404"))
        assertTrue(KickLivePlayback.isIvsStreamOfflineError(0, "ERROR", "ErrorNotAvailable"))
        assertTrue(KickLivePlayback.isIvsStreamOfflineError(0, "ERROR_NOT_AVAILABLE", "Other"))
        assertFalse(KickLivePlayback.isIvsStreamOfflineError(0, "ERROR", "Failed to load playlist"))
        assertFalse(KickLivePlayback.isIvsStreamOfflineError(0, "ERROR", "Failed to load playlist: HTTP 503"))
        assertFalse(KickLivePlayback.isIvsStreamOfflineError(0, "ERROR", "Error 404000 segment 14042"))
        assertFalse(KickLivePlayback.isIvsStreamOfflineError(500, "NETWORK", "Connection reset"))
        assertFalse(KickLivePlayback.isIvsStreamOfflineError(0, "DECODER", "Codec failure"))
    }
}
