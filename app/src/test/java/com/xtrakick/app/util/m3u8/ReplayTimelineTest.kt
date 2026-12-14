package com.xtrakick.app.util.m3u8

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplayTimelineTest {
    private fun utc(value: String) = Instant.parse(value).toEpochMilli()

    @Test
    fun recordingGapSkipsMissingChatAndSeekingBackRestoresTheOriginalClock() {
        // Condensed xQc recording: first 692 segments total 6,927.033 seconds.
        val timeline = requireNotNull(ReplayTimeline.parse("""
            #EXTM3U
            #EXT-X-PROGRAM-DATE-TIME:2026-12-11T23:26:04.267Z
            #EXTINF:6927.033,
            first.ts
            #EXT-X-PROGRAM-DATE-TIME:2026-12-12T01:21:31.300Z
            #EXTINF:8.034,
            692.ts
            #EXT-X-DISCONTINUITY
            #EXT-X-TWITCH-DISCONTINUITY
            #EXT-X-PROGRAM-DATE-TIME:2026-12-12T01:22:49.579Z
            #EXTINF:10.383,
            694.ts
            #EXTINF:18020,
            rest.ts
        """.trimIndent()))
        val before = timeline.sectionAt(6_935_066)
        val after = timeline.sectionAt(6_935_067)
        assertEquals(70_245, after.originMs - before.originMs)
        assertFalse(6_935_067L in before)
        assertTrue(6_935_067L in after)
        assertFalse(before.accepts(utc("2026-12-12T01:22:01Z")))
        assertFalse(after.accepts(utc("2026-12-12T01:22:01Z")))
        assertTrue(after.accepts(utc("2026-12-12T01:22:49Z")))
        assertEquals(utc("2026-12-12T06:23:20.512Z"), timeline.sectionAt(24_966_000).timestampAt(24_966_000))
        assertEquals(24_964_488, utc("2026-12-12T06:23:19Z") - after.originMs)
        assertSame(before, timeline.sectionAt(0))
        assertSame(after, timeline.sectionAt(24_981_000))
    }

    @Test
    fun sparseAnchorsAndMultipleGapsDoNotDependOnSeekOrderOrDiscontinuityTags() {
        val timeline = requireNotNull(ReplayTimeline.parse("""
            #EXTINF:2.5,
            a.ts
            #EXT-X-PROGRAM-DATE-TIME:2026-12-12T01:00:02.500+01:00
            #EXTINF:2.5,
            b.ts
            #EXT-X-DISCONTINUITY
            #EXT-X-PROGRAM-DATE-TIME:2026-12-12T00:00:05.001Z
            #EXTINF:5,
            c.ts
            #EXT-X-PROGRAM-DATE-TIME:2026-12-12T00:00:20Z
            #EXTINF:5,
            d.ts
            #EXT-X-PROGRAM-DATE-TIME:2026-12-12T00:01:00Z
            #EXTINF:5,
            e.ts
        """.trimIndent()))
        val start = utc("2026-12-12T00:00:00Z")
        assertEquals(start + 45_000, timeline.sectionAt(15_000).originMs)
        assertEquals(start, timeline.sectionAt(0).originMs)
        assertSame(timeline.sectionAt(0), timeline.sectionAt(9_999))
        assertEquals(start + 10_000, timeline.sectionAt(10_000).originMs)
    }

    @Test
    fun missingOrUnusableTimingFallsBackToMetadata() {
        assertNull(ReplayTimeline.parse("#EXTINF:5,\na.ts"))
        assertNull(ReplayTimeline.parse("#EXT-X-PROGRAM-DATE-TIME:invalid\n#EXTINF:5,\na.ts"))
        val date = "#EXT-X-PROGRAM-DATE-TIME:2026-12-12T00:00:00Z\n"
        assertNull(ReplayTimeline.parse(date + "#EXTINF:NaN,\na.ts"))
        assertNull(ReplayTimeline.parse(date + "#EXTINF:10,\na.ts\n" + date + "#EXTINF:10,\nb.ts"))
    }
}
