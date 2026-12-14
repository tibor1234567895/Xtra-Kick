package com.xtrakick.app.util.m3u8

import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import kotlin.math.roundToLong

/** Each uninterrupted stretch of video has its own wall-clock origin. */
internal class ReplayTimeline private constructor(private val sections: List<Section>) {
    class Section(
        val startMs: Long,
        val originMs: Long,
        val endMs: Long = Long.MAX_VALUE,
    ) {
        operator fun contains(positionMs: Long) = positionMs >= startMs && positionMs < endMs

        fun timestampAt(positionMs: Long) = originMs + positionMs

        // Kick truncates message times to seconds. Keep the bucket containing the first frame.
        val firstMessageMs = timestampAt(startMs) / 1_000 * 1_000

        fun accepts(timestampMs: Long) = timestampMs >= firstMessageMs && timestampMs - originMs < endMs
    }

    fun sectionAt(positionMs: Long): Section {
        val index = sections.binarySearchBy(positionMs) { it.startMs }
        return sections[if (index >= 0) index else (-index - 2).coerceAtLeast(0)]
    }

    fun sectionForTimestamp(timestampMs: Long): Section? {
        val index = sections.binarySearchBy(timestampMs) { it.firstMessageMs }
        return sections.getOrNull(if (index >= 0) index else -index - 2)?.takeIf { it.accepts(timestampMs) }
    }

    companion object {
        // Smaller differences can be rounding noise within one second of archived chat.
        private const val GAP_THRESHOLD_MS = 1_000L

        fun parse(playlist: String): ReplayTimeline? {
            val sections = mutableListOf<Section>()
            var elapsedUs = 0L
            var dateMs: Long? = null
            var durationUs: Long? = null
            for (raw in playlist.lineSequence()) {
                val line = raw.trim()
                when {
                    line.startsWith("#EXT-X-PROGRAM-DATE-TIME:") -> dateMs = try {
                        OffsetDateTime.parse(line.substringAfter(':').trim()).toInstant().toEpochMilli()
                    } catch (_: DateTimeParseException) {
                        null
                    }
                    line.startsWith("#EXTINF:") -> {
                        val seconds = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull()
                            ?: return null
                        if (!seconds.isFinite() || seconds <= 0 || seconds > 86_400) return null
                        durationUs = (seconds * 1_000_000).roundToLong()
                    }
                    line.isNotEmpty() && !line.startsWith('#') -> {
                        // Commit the segment at its URI, after both timing tags have been read.
                        val position = (elapsedUs + 500) / 1_000
                        elapsedUs += durationUs ?: return null
                        durationUs = null
                        val origin = (dateMs ?: continue) - position
                        dateMs = null
                        val previous = sections.lastOrNull()
                        val gapMs = origin - (previous?.originMs ?: origin)
                        when {
                            previous == null -> sections += Section(0, origin)
                            gapMs <= -GAP_THRESHOLD_MS -> return null
                            gapMs >= GAP_THRESHOLD_MS -> {
                                sections[sections.lastIndex] = Section(previous.startMs, previous.originMs, position)
                                sections += Section(position, origin)
                            }
                        }
                    }
                }
            }
            return if (sections.isEmpty()) null else ReplayTimeline(sections)
        }
    }
}
