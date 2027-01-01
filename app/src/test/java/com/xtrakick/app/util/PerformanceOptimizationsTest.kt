package com.xtrakick.app.util

import android.text.SpannableStringBuilder
import android.text.style.URLSpan
import android.view.View
import android.widget.TextView
import androidx.constraintlayout.widget.ConstraintLayout
import com.xtrakick.app.model.ui.Tag
import com.xtrakick.app.ui.common.TagFilterHelper
import com.xtrakick.app.util.chat.ChatAdapterUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.time.OffsetDateTime

@RunWith(RobolectricTestRunner::class)
class PerformanceOptimizationsTest {

    @Test
    fun parseIso8601DateUTCMatchesOffsetDateTimeAcrossStandardAndEdgeFormats() {
        val validCases = listOf(
            "2026-12-31T23:59:59Z" to "2026-12-31T23:59:59Z",
            "2026-12-31T23:59:59.5Z" to "2026-12-31T23:59:59.5Z",
            "2026-12-31T23:59:59.52Z" to "2026-12-31T23:59:59.52Z",
            "2026-12-31T23:59:59.523Z" to "2026-12-31T23:59:59.523Z",
            "2026-12-31T23:59:59.523987Z" to "2026-12-31T23:59:59.523987Z",
            "2026-12-31 23:59:59" to "2026-12-31T23:59:59Z",
            "2026-12-31 23:59:59.123456" to "2026-12-31T23:59:59.123456Z",
            "2026-12-31T18:30:00+02:30" to "2026-12-31T18:30:00+02:30",
            "2026-12-31T18:30:00-05:00" to "2026-12-31T18:30:00-05:00",
            "2026-12-31T18:30:00+0000" to "2026-12-31T18:30:00+00:00",
            "2026-12-31T18:30:00-0430" to "2026-12-31T18:30:00-04:30",
            "2024-02-29T12:00:00Z" to "2024-02-29T12:00:00Z", // leap day
            "2000-02-29T00:00:00Z" to "2000-02-29T00:00:00Z", // 400-year leap day
            "  2026-06-15t08:15:30z  " to "2026-06-15T08:15:30Z",
        )
        for ((input, canonical) in validCases) {
            val expected = OffsetDateTime.parse(canonical).toInstant().toEpochMilli()
            assertEquals("Mismatch for $input", expected, KickApiHelper.parseIso8601DateUTC(input))
        }
    }

    @Test
    fun parseIso8601DateUTCRejectsInvalidDatesAndEpochs() {
        val invalidCases = listOf(
            "",
            "   ",
            "not-a-date",
            "2026-02-29T12:00:00Z", // non-leap year
            "1900-02-29T12:00:00Z", // 100-year non-leap
            "2026-04-31T12:00:00Z", // April has 30 days
            "2026-13-01T12:00:00Z",
            "2026-01-01T25:00:00Z",
            "2026-01-01T12:60:00Z",
            "2026-01-01T12:00:60Z",
            "2026-01-01T12:00:00.abcZ",
            "1970-01-01T00:00:00Z", // epoch 0 filtered by takeIf { it > 0 }
        )
        for (input in invalidCases) {
            assertNull("Expected null for $input", KickApiHelper.parseIso8601DateUTC(input))
        }
    }

    @Test
    fun chatUrlCandidateFastFilterMatchesUrlsAndSkipsPlainMessages() {
        assertFalse(ChatAdapterUtils.containsUrlCandidate("GGs everyone!!"))
        assertFalse(ChatAdapterUtils.containsUrlCandidate("LOL what a play..."))
        assertFalse(ChatAdapterUtils.containsUrlCandidate("hello. world"))
        assertFalse(ChatAdapterUtils.containsUrlCandidate("a.b"))

        assertTrue(ChatAdapterUtils.containsUrlCandidate("check https://kick.com/xqc"))
        assertTrue(ChatAdapterUtils.containsUrlCandidate("watch http://example.org/test"))
        assertTrue(ChatAdapterUtils.containsUrlCandidate("go to www.kick.com"))
        assertTrue(ChatAdapterUtils.containsUrlCandidate("see (kick.com/live)"))
        assertTrue(ChatAdapterUtils.containsUrlCandidate("my link is clip.tv/abc"))
        assertTrue(ChatAdapterUtils.containsUrlCandidate("connect to 192.168.0.1"))
        assertTrue(ChatAdapterUtils.containsUrlCandidate("visit café.com now"))
        assertTrue(ChatAdapterUtils.containsUrlCandidate("site kick.рф"))
    }

    @Test
    fun applyWebLinksIfNeededAddsUrlSpansOnlyWhenUrlPresent() {
        val plain = SpannableStringBuilder("user: PogChamp that clutch was insane 10/10")
        ChatAdapterUtils.applyWebLinksIfNeeded(plain)
        assertEquals(0, plain.getSpans(0, plain.length, URLSpan::class.java).size)

        val versionOnly = SpannableStringBuilder("version 2.55.0 is out")
        ChatAdapterUtils.applyWebLinksIfNeeded(versionOnly)
        assertEquals(0, versionOnly.getSpans(0, versionOnly.length, URLSpan::class.java).size)

        val withUrl = SpannableStringBuilder("user: check (https://kick.com/test) now")
        ChatAdapterUtils.applyWebLinksIfNeeded(withUrl)
        val spans = withUrl.getSpans(0, withUrl.length, URLSpan::class.java)
        assertEquals(1, spans.size)
        assertEquals("https://kick.com/test", spans[0].url)

        val withIp = SpannableStringBuilder("server 192.168.0.1 online")
        ChatAdapterUtils.applyWebLinksIfNeeded(withIp)
        assertEquals(1, withIp.getSpans(0, withIp.length, URLSpan::class.java).size)

        val withIdn = SpannableStringBuilder("visit café.com today")
        ChatAdapterUtils.applyWebLinksIfNeeded(withIdn)
        assertEquals(1, withIdn.getSpans(0, withIdn.length, URLSpan::class.java).size)
    }

    @Test
    fun recycledGameTagUsesCurrentListenerAndLetsUnselectableTapsReachTheCard() {
        val container = ConstraintLayout(RuntimeEnvironment.getApplication()).apply { id = View.generateViewId() }
        val tags = listOf(Tag(id = "1", name = "Adventure"))
        val clicks = mutableListOf<String>()
        TagFilterHelper.bindGameTags(container, tags, emptySet()) { clicks += "old" }
        val chip = container.getChildAt(1) as TextView
        TagFilterHelper.bindGameTags(container, tags, emptySet()) { clicks += "new" }
        chip.performClick()
        assertEquals(listOf("new"), clicks)

        TagFilterHelper.bindGameTags(container, listOf(Tag(name = "Other")), emptySet()) { clicks += "other" }
        assertFalse(chip.isClickable)
        assertFalse(chip.hasOnClickListeners())
        TagFilterHelper.bindGameTags(container, tags, emptySet()) { clicks += "restored" }
        assertTrue(chip.isClickable)
        chip.performClick()
        assertEquals(listOf("new", "restored"), clicks)
    }

    @Test
    fun bindTagsReusesChipViewsAcrossRecycleAndUpdatesClicksAndVisibility() {
        val context = RuntimeEnvironment.getApplication()
        val container = ConstraintLayout(context).apply { id = View.generateViewId() }
        val clicked = mutableListOf<String>()

        TagFilterHelper.bindTags(container, listOf("English", "IRL"), emptySet()) { clicked += it }
        assertEquals(View.VISIBLE, container.visibility)
        assertEquals(3, container.childCount) // 1 Flow + 2 TextViews
        val chip0 = container.getChildAt(1) as TextView
        val chip1 = container.getChildAt(2) as TextView
        assertEquals("English", chip0.text)
        assertEquals("IRL", chip1.text)
        chip1.performClick()
        assertEquals(listOf("IRL"), clicked)

        // Rebind with 1 tag: must reuse existing chip0 and hide chip1 (zero child inflation)
        TagFilterHelper.bindTags(container, listOf("Gaming"), setOf("gaming")) { clicked += it }
        assertEquals(3, container.childCount)
        assertSame(chip0, container.getChildAt(1))
        assertEquals(View.VISIBLE, chip0.visibility)
        assertEquals("Gaming", chip0.text)
        assertEquals(View.GONE, chip1.visibility)
        chip0.performClick()
        assertEquals(listOf("IRL", "Gaming"), clicked)

        TagFilterHelper.bindTags(container, listOf("Gaming"), setOf("gaming")) { clicked += "new:$it" }
        chip0.performClick()
        assertEquals("new:Gaming", clicked.last())

        // Empty list hides container without discarding pooled chips
        TagFilterHelper.bindTags(container, emptyList(), emptySet()) { clicked += it }
        assertEquals(View.GONE, container.visibility)
        assertEquals(3, container.childCount)
    }
}
