package com.xtrakick.app.ui.player

import com.amazonaws.ivs.player.Quality
import com.xtrakick.app.util.AppConstants
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

object KickLivePlayback {
    const val ENGINE_EXO_ONLY = "exo_only"
    const val ENGINE_IVS = "ivs_kick_live"
    private val HTTP_404_REGEX = Regex("""\b404\b""")

    fun shouldUseIvs(streamSource: String?, enginePreference: String?, forceStandardEngine: Boolean): Boolean {
        return !forceStandardEngine &&
                streamSource.equals(AppConstants.KICK, true) &&
                enginePreference == ENGINE_IVS
    }

    fun qualityKey(quality: Quality): String {
        val height = quality.height
        val frameRate = quality.framerate.roundToInt().takeIf { it > 0 }
        return when {
            height > 0 && frameRate != null -> "${height}p$frameRate"
            height > 0 -> "${height}p"
            !quality.name.isNullOrBlank() -> quality.name
            else -> quality.toString()
        }
    }

    fun bitrateLabel(quality: Quality): String? {
        return quality.bitrate.takeIf { it > 0 }?.let { bitrate ->
            "${(bitrate / 1_000_000f).let { mbps -> "%.1f".format(mbps) }} Mbps"
        }
    }

    fun qualityLabel(quality: Quality): String {
        val key = qualityKey(quality)
        val bitrate = bitrateLabel(quality)?.let { " $it" } ?: ""
        return "$key$bitrate".trim()
    }

    data class AudioSaverCandidate(val key: String, val height: Int, val bitrate: Int)

    const val AUDIO_SAVER_HEIGHT_480P = 480
    const val AUDIO_SAVER_HEIGHT_360P = 360
    const val AUDIO_SAVER_HEIGHT_160P = 160

    fun parseAudioSaverHeight(prefValue: String?): Int {
        return when (prefValue?.trim()?.lowercase(Locale.ROOT)?.removeSuffix("p")) {
            "160" -> AUDIO_SAVER_HEIGHT_160P
            "360" -> AUDIO_SAVER_HEIGHT_360P
            else -> AUDIO_SAVER_HEIGHT_480P
        }
    }

    /**
     * Audio-saver ceiling: defaults to 480p (keeps source audio on STANDARD ladders;
     * 360p drops to 64 kbps, 160p to 48 kbps). Prefers exact [preferredHeight], falls
     * back to highest below [preferredHeight], else lowest available rung.
     */
    fun selectAudioSaverKey(
        candidates: List<AudioSaverCandidate>,
        preferredHeight: Int = AUDIO_SAVER_HEIGHT_480P,
    ): String? {
        if (candidates.isEmpty()) return null
        val targetHeight = preferredHeight.coerceAtLeast(1)
        candidates.filter { it.height == targetHeight }.maxByOrNull { it.bitrate }?.let { return it.key }
        candidates.filter { it.height in 1 until targetHeight }
            .sortedWith(compareByDescending<AudioSaverCandidate> { it.height }.thenByDescending { it.bitrate })
            .firstOrNull()?.let { return it.key }
        return candidates.sortedWith(compareBy<AudioSaverCandidate> { it.height }.thenBy { it.bitrate }).first().key
    }

    const val BITRATE_1080P_60 = 10_000_000
    const val BITRATE_1080P = 6_000_000
    const val BITRATE_720P_60 = 4_500_000
    const val BITRATE_720P = 3_000_000
    const val BITRATE_480P = 1_500_000
    const val BITRATE_360P = 800_000
    const val BITRATE_160P = 350_000

    private val observedBitrates = ConcurrentHashMap<String, Int>()

    fun recordBitrate(qualityKey: String, bitrate: Int) {
        if (bitrate > 0 && qualityKey.isNotBlank()) {
            observedBitrates[qualityKey.trim().lowercase()] = bitrate
        }
    }

    /**
     * Resolves an initial starting bitrate (bps) for adaptive mode startup hint.
     * Prevents IVS Player from defaulting to the lowest rendition ladder (e.g. 480p)
     * during the initial 2-3s before bandwidth estimation settles.
     */
    fun resolveInitialBitrate(qualityKey: String?): Int {
        val cleanKey = qualityKey?.trim()?.lowercase() ?: return BITRATE_1080P_60
        observedBitrates[cleanKey]?.let { return it }

        return when {
            cleanKey == "1080" -> observedBitrates["1080p60"] ?: BITRATE_1080P_60
            cleanKey == "720" -> observedBitrates["720p60"] ?: BITRATE_720P_60
            cleanKey.contains("source") || cleanKey.startsWith("1080p60") -> BITRATE_1080P_60
            cleanKey.startsWith("1080") -> BITRATE_1080P
            cleanKey.startsWith("720p60") -> BITRATE_720P_60
            cleanKey.startsWith("720") -> BITRATE_720P
            cleanKey.startsWith("480") -> BITRATE_480P
            cleanKey.startsWith("360") -> BITRATE_360P
            cleanKey.startsWith("160") -> BITRATE_160P
            cleanKey == "auto" -> BITRATE_1080P_60
            else -> BITRATE_1080P_60
        }
    }

    const val DEFAULT_SEGMENT_DURATION_MS = 2_000L

    /**
     * Estimates the time (in ms) required to download a single media segment of the target bitrate.
     */
    fun estimateSegmentDownloadTimeMs(
        bandwidthEstimateBps: Long,
        targetBitrateBps: Int,
        segmentDurationMs: Long = DEFAULT_SEGMENT_DURATION_MS
    ): Long {
        if (bandwidthEstimateBps <= 0L || targetBitrateBps <= 0) return 0L
        return ((targetBitrateBps.toDouble() * segmentDurationMs) / bandwidthEstimateBps).toLong()
    }

    /**
     * Determines if the current forward buffer is healthy enough to switch to a higher quality without stalling.
     * Physics-based: Compares forward buffer against the predicted download time of the next segment (with a
     * 1.5x safety multiplier), while respecting the live-edge forward buffer floor (750ms).
     */
    fun isBufferHealthyForRecovery(
        forwardBufferMs: Long,
        bandwidthEstimateBps: Long,
        targetBitrateBps: Int,
        segmentDurationMs: Long = DEFAULT_SEGMENT_DURATION_MS,
        minSafeFloorMs: Long = LiveLatencySettings.MIN_SAFE_FORWARD_BUFFER_MS
    ): Boolean {
        if (forwardBufferMs < minSafeFloorMs) return false
        if (bandwidthEstimateBps <= 0L) return true
        val downloadTimeMs = estimateSegmentDownloadTimeMs(bandwidthEstimateBps, targetBitrateBps, segmentDurationMs)
        val requiredBufferMs = (downloadTimeMs * 1.5).toLong().coerceAtLeast(minSafeFloorMs)
        return forwardBufferMs >= requiredBufferMs
    }

    /**
     * Checks if current bandwidth estimate exceeds the target rendition's bitrate with
     * a 25% safety overhead (e.g. 10 Mbps for an 8 Mbps stream).
     */
    fun hasSufficientBandwidth(bandwidthEstimateBps: Long, targetBitrateBps: Int): Boolean {
        if (bandwidthEstimateBps <= 0L || targetBitrateBps <= 0) return true
        return bandwidthEstimateBps >= (targetBitrateBps * 1.25).toLong()
    }

    /**
     * Determines if forward buffer is deep enough (at least 2x rebuffer threshold, min 3,000ms)
     * to safely allow latency catch-up acceleration even while downscaled.
     */
    fun isBufferSafeForDownscaledCatchup(forwardBufferMs: Long, rebufferMs: Int?): Boolean {
        val safeThreshold = ((rebufferMs ?: 1_500) * 2L).coerceAtLeast(3_000L)
        return forwardBufferMs >= safeThreshold
    }

    /**
     * Kick AWS IVS HLS chunks are delivered in ~1.5s–2.0s GOP segments.
     * The newest playable frame on the CDN is roughly 1.5s behind real-time broadcasting.
     */
    const val KICK_LIVE_EDGE_FLOOR_MS = 1_500L

    /**
     * Estimates the forward buffer for an unseeked live stream where position is 0.
     * Buffer ahead of playhead is the distance between playhead latency and the chunk generation edge.
     */
    fun estimateLiveForwardBufferMs(
        latencyMs: Long?,
        rebufferMs: Int,
        maxBufferMs: Int
    ): Long {
        if (latencyMs == null || latencyMs <= 0L) {
            return rebufferMs.toLong()
        }
        return (latencyMs - KICK_LIVE_EDGE_FLOOR_MS).coerceIn(0L, maxBufferMs.toLong())
    }

    data class VideoFormatCandidate(
        val index: Int,
        val height: Int,
        val frameRate: Float,
        val bitrate: Int = 0,
    )

    private data class ParsedQualityCandidate<T>(
        val item: T,
        val resolution: Int,
        val fps: Int,
        val bitrateRank: Int,
    )

    private val MBPS_REGEX = Regex("""(\d+(?:[.,]\d+)?)\s*mbps""", RegexOption.IGNORE_CASE)

    private fun parseMbpsBps(text: String?): Int? {
        val match = text?.let { MBPS_REGEX.find(it) } ?: return null
        val mbps = match.groupValues.getOrNull(1)?.replace(',', '.')?.toDoubleOrNull() ?: return null
        return (mbps * 1_000_000.0).roundToInt()
    }

    private fun parseResolutionAndFps(text: String?): Pair<Int, Int>? {
        val trimmed = text?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val pIndex = trimmed.indexOf('p', ignoreCase = true)
        val resPart = if (pIndex >= 0) trimmed.substring(0, pIndex) else trimmed
        val resolution = resPart.takeWhile { it.isDigit() }.toIntOrNull() ?: return null
        val fpsPart = if (pIndex >= 0) trimmed.substring(pIndex + 1) else ""
        val fps = fpsPart.takeWhile { it.isDigit() }.toIntOrNull() ?: 30
        return resolution to fps
    }

    private fun <T> pickPreferredBitrateMatch(
        matches: List<ParsedQualityCandidate<T>>,
        targetBitrateBps: Int?,
    ): T {
        if (targetBitrateBps != null) {
            val realBitrateMatches = matches.filter { it.bitrateRank in 1 until Int.MAX_VALUE }
            if (realBitrateMatches.isNotEmpty()) {
                return realBitrateMatches.minBy { abs(it.bitrateRank - targetBitrateBps) }.item
            }
        }
        return matches.first().item
    }

    private fun <T> pickBestQualityCandidate(
        targetResolution: Int,
        targetFps: Int,
        targetBitrateBps: Int?,
        sortedDescending: List<ParsedQualityCandidate<T>>,
    ): T? {
        if (sortedDescending.isEmpty()) return null
        // 1. Exact resolution with fps <= targetFps (highest matching fps, then preferred/highest bitrate)
        val matchingWithinFps = sortedDescending.filter { it.resolution == targetResolution && it.fps <= targetFps }
        if (matchingWithinFps.isNotEmpty()) {
            val maxFps = matchingWithinFps.first().fps
            return pickPreferredBitrateMatch(matchingWithinFps.filter { it.fps == maxFps }, targetBitrateBps)
        }
        // 2. Exact resolution at any fps (lowest fps first so "1080" matches 1080p60 when 1080p30 isn't offered,
        //    while still picking the highest bitrate variant at that fps)
        val exactResolution = sortedDescending.filter { it.resolution == targetResolution }
        if (exactResolution.isNotEmpty()) {
            val minFps = exactResolution.last().fps
            return pickPreferredBitrateMatch(exactResolution.filter { it.fps == minFps }, targetBitrateBps)
        }
        // 3. Highest available resolution below target
        sortedDescending.firstOrNull { it.resolution < targetResolution }?.let { return it.item }
        // 4. Lowest available rung (highest fps/bitrate at that minimum resolution)
        val minResolution = sortedDescending.last().resolution
        return sortedDescending.first { it.resolution == minResolution }.item
    }

    fun selectQualityKey(
        targetQualityString: String?,
        availableKeys: Collection<String>,
        excludedKeys: Set<String> = setOf("auto", "audio_only", "chat_only"),
    ): String? {
        val (targetResolution, targetFps) = parseResolutionAndFps(targetQualityString) ?: return null
        val selectable = availableKeys.filterNot { it in excludedKeys }
        if (selectable.isEmpty()) return null

        val numericCandidates = selectable.mapNotNull { key ->
            val (resolution, fps) = parseResolutionAndFps(key) ?: return@mapNotNull null
            val bitrateRank = parseMbpsBps(key) ?: Int.MAX_VALUE
            ParsedQualityCandidate(key, resolution, fps, bitrateRank)
        }.sortedWith(
            compareByDescending<ParsedQualityCandidate<String>> { it.resolution }
                .thenByDescending { it.fps }
                .thenByDescending { it.bitrateRank }
                .thenBy { it.item }
        )

        if (numericCandidates.isEmpty()) {
            return selectable.firstOrNull()
        }

        return pickBestQualityCandidate(
            targetResolution = targetResolution,
            targetFps = targetFps,
            targetBitrateBps = parseMbpsBps(targetQualityString),
            sortedDescending = numericCandidates,
        )
    }

    fun selectBestVideoFormatIndex(
        targetQualityString: String?,
        formats: List<VideoFormatCandidate>,
    ): Int? {
        if (formats.isEmpty()) return null
        val sorted = formats.map { format ->
            val fps = floor(format.frameRate).toInt().takeIf { it > 0 } ?: 30
            ParsedQualityCandidate(format.index, format.height, fps, format.bitrate.coerceAtLeast(0))
        }.sortedWith(
            compareByDescending<ParsedQualityCandidate<Int>> { it.resolution }
                .thenByDescending { it.fps }
                .thenByDescending { it.bitrateRank }
                .thenBy { it.item }
        )

        val (targetResolution, targetFps) = parseResolutionAndFps(targetQualityString)
            ?: return sorted.firstOrNull()?.item

        return pickBestQualityCandidate(
            targetResolution = targetResolution,
            targetFps = targetFps,
            targetBitrateBps = parseMbpsBps(targetQualityString),
            sortedDescending = sorted,
        )
    }

    fun shouldApplyVideoTrackOverride(
        isVideoDisabled: Boolean,
        currentOverrideTrackIndices: List<Int>?,
        targetIndex: Int,
    ): Boolean {
        return isVideoDisabled || currentOverrideTrackIndices != listOf(targetIndex)
    }

    fun isIvsStreamOfflineError(code: Int, errorTypeName: String?, errorMessage: String?): Boolean {
        val msg = errorMessage.orEmpty()
        val errorType = errorTypeName.orEmpty()
        return code == 404 ||
            HTTP_404_REGEX.containsMatchIn(msg) ||
            msg.contains("ErrorNotAvailable", ignoreCase = true) ||
            errorType.contains("ErrorNotAvailable", ignoreCase = true) ||
            errorType.contains("NOT_AVAILABLE", ignoreCase = true)
    }

    @androidx.annotation.VisibleForTesting
    fun clearBitrateCache() {
        observedBitrates.clear()
    }
}
