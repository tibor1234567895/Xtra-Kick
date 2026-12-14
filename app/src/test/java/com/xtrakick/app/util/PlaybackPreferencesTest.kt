package com.xtrakick.app.util

import android.app.Application
import com.xtrakick.app.R
import com.xtrakick.app.model.ui.OfflineVideo
import com.xtrakick.app.model.ui.Video
import com.xtrakick.app.ui.common.sameVideoContent
import com.xtrakick.app.ui.settings.validSeekSeconds
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@Config(application = Application::class)
@RunWith(RobolectricTestRunner::class)
class PlaybackPreferencesTest {
    private val context = RuntimeEnvironment.getApplication()

    @Test fun firstUseAndExplicitPreferencesAreIndependentOfLastStream() {
        context.prefs().edit().clear().putString(AppConstants.PLAYER_QUALITY, "360p").commit()
        assertEquals("1080p60", context.playerDefaultQuality(false))
        assertEquals("1080p60", context.playerDefaultQuality(true))
        assertFalse("saved" in context.resources.getStringArray(R.array.playerQualityValues))
        context.prefs().edit().putString(AppConstants.PLAYER_DEFAULTQUALITY, "Source")
            .putString(AppConstants.PLAYER_DEFAULT_CELLULAR_QUALITY, "480").commit()
        assertEquals("Source", context.playerDefaultQuality(false))
        assertEquals("480", context.playerDefaultQuality(true))
    }

    @Test fun oldSavedPreferenceBecomesOneFixedChoice() {
        context.prefs().edit().putString(AppConstants.PLAYER_DEFAULTQUALITY, "saved")
            .putString(AppConstants.PLAYER_QUALITY, "720p60 (3 Mbps)").commit()
        assertEquals("720p60", context.playerDefaultQuality(false))
        context.prefs().edit().putString(AppConstants.PLAYER_QUALITY, "360p").commit()
        assertEquals("720p60", context.playerDefaultQuality(false))
    }

    @Test fun queuedItemsRemainInQueueAndReadablePrefixesCanPlay() {
        val video = OfflineVideo(status = OfflineVideo.STATUS_QUEUED)
        assertEquals(R.string.download_queued, DownloadStorage.playability(context, video))
        val file = File.createTempFile("prefix", ".mp4", context.cacheDir)
        try {
            video.url = file.absolutePath
            assertEquals(R.string.download_queued, DownloadStorage.playability(context, video))
            file.writeBytes(byteArrayOf(1))
            assertNull(DownloadStorage.playability(context, video))
            video.status = OfflineVideo.STATUS_DOWNLOADED
            file.delete()
            assertEquals(R.string.download_unavailable, DownloadStorage.playability(context, video))
        } finally {
            file.delete()
        }
    }

    @Test fun seekRangeIncludesBothEndpointsAndRejectsOverflow() {
        listOf("", "0", "-1", "301", "9".repeat(60)).forEach { assertNull(validSeekSeconds(it)) }
        assertEquals(1, validSeekSeconds("1"))
        assertEquals(300, validSeekSeconds("300"))
    }

    @Test fun liveReplayChangesRequireRebindingEvenWhenTheTitleAndViewsStayTheSame() {
        val live = Video(id = "42", isLive = true, viewCount = 0)
        assertTrue(sameVideoContent(live, Video(id = "42", isLive = true, viewCount = 0)))
        assertFalse(sameVideoContent(live, Video(id = "42", isLive = false, viewCount = 0)))
        assertFalse(sameVideoContent(live, Video(id = "42", isLive = true, viewCount = 0, gameName = "IRL")))
    }

    @Test fun safMissingContentUriMapsToUnavailableNotUnreadable() {
        val uriStr = "content://com.xtrakick.test.missing/document/deleted.mp4"
        org.robolectric.Shadows.shadowOf(context.contentResolver).registerInputStreamSupplier(
            android.net.Uri.parse(uriStr),
            java.util.function.Supplier { throw java.io.FileNotFoundException("deleted externally") },
        )
        val missing = OfflineVideo(
            status = OfflineVideo.STATUS_DOWNLOADED,
            url = uriStr,
        )
        assertEquals(R.string.download_unavailable, DownloadStorage.playability(context, missing))
    }

    @Test fun tagFilterHelperNormalizesSeparatorsAndIgnoresSeparatorOnlyTags() {
        val added = com.xtrakick.app.ui.common.TagFilterHelper.toggleTag(emptyList(), "Open World")
        assertArrayEquals(arrayOf("Open World"), added)
        // Toggling equivalent hyphenated variant removes existing normalized tag instead of duplicating.
        val removed = com.xtrakick.app.ui.common.TagFilterHelper.toggleTag(added.toList(), "Open-World")
        assertEquals(0, removed.size)
        // Separator-only tag is ignored.
        val unchanged = com.xtrakick.app.ui.common.TagFilterHelper.toggleTag(added.toList(), "---")
        assertArrayEquals(arrayOf("Open World"), unchanged)
    }
}
