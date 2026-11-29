package com.xtrakick.app.repository.datasource

import android.app.Application
import androidx.paging.PagingSource
import com.xtrakick.app.model.ui.LocalFollowChannel
import com.xtrakick.app.model.ui.Video
import com.xtrakick.app.repository.KickRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class FollowedVideosDataSourceTest {
    private fun video(id: String, day: Int, uuid: String = id) = Video(
        id = id, uuid = uuid, uploadDate = "2026-11-${day.toString().padStart(2, '0')}T12:00:00Z",
    )

    private fun page(vararg videos: Video, cursor: String? = null) =
        FollowedVideosDataSource.ChannelPage(KickRepository.KickVideoPage(videos.toList(), cursor))

    private fun refresh(size: Int = 3) = PagingSource.LoadParams.Refresh<Int>(null, size, false)
    private fun append(key: Int, size: Int = 3) = PagingSource.LoadParams.Append(key, size, false)

    @Test fun skipsLiveOnlyPagesAndKeepsCompletedRecordingsWithTheSameId() = runBlocking {
        val source = FollowedVideosDataSource(
            loadFollows = { listOf(LocalFollowChannel(userLogin = "a")) },
            loadPage = { _, cursor ->
                if (cursor == null) page(Video(id = "123", isLive = true, duration = "0"), cursor = "next")
                else page(video("123", 2), video("older", 1))
            }, onPartialFailure = {}, failureMessage = "failed",
        )
        val result = source.load(refresh()) as PagingSource.LoadResult.Page
        assertEquals(listOf("123", "older"), result.data.map { it.id })
        assertTrue(result.data.none { it.isLive })
        assertNull(result.nextKey)
    }

    @Test fun aChannelWithOnlyAnActiveRecordingHasAnEmptyCompletedVideoFeed() = runBlocking {
        var partial = false
        val source = FollowedVideosDataSource(
            loadFollows = { listOf(LocalFollowChannel(userLogin = "a")) },
            loadPage = { _, _ -> page(Video(id = "live", isLive = true, duration = "120")) },
            onPartialFailure = { partial = it }, failureMessage = "failed",
        )
        val result = source.load(refresh()) as PagingSource.LoadResult.Page
        assertTrue(result.data.isEmpty())
        assertNull(result.nextKey)
        assertFalse(partial)
    }

    @Test fun mergesChannelPagesBeforeEmittingOlderVideosAndDeduplicatesAcrossPages() = runBlocking {
        val source = FollowedVideosDataSource(
            loadFollows = { listOf(LocalFollowChannel(userLogin = "a"), LocalFollowChannel(userLogin = "b")) },
            loadPage = { follow, cursor ->
                when (follow.userLogin to cursor) {
                    "a" to null -> page(video("a10", 10), cursor = "next")
                    "a" to "next" -> page(video("a10", 10), video("a9", 9), video("a6", 6))
                    else -> page(video("b8", 8), video("b7", 7), video("b5", 5))
                }
            }, onPartialFailure = {}, failureMessage = "failed",
        )
        val first = source.load(refresh()) as PagingSource.LoadResult.Page
        assertEquals(listOf("a10", "a9", "b8"), first.data.map { it.id })
        val second = source.load(append(first.nextKey!!)) as PagingSource.LoadResult.Page
        assertEquals(listOf("b7", "a6", "b5"), second.data.map { it.id })
        assertNull(second.nextKey)
    }

    @Test fun partialInitialFailureKeepsAvailableVideosAndReportsTheMissingChannel() = runBlocking {
        var partial = false
        val source = FollowedVideosDataSource(
            loadFollows = { listOf(LocalFollowChannel(userLogin = "a"), LocalFollowChannel(userLogin = "b")) },
            loadPage = { follow, _ -> if (follow.userLogin == "a") throw IOException() else page(video("b", 2)) },
            onPartialFailure = { partial = it }, failureMessage = "failed",
        )
        val result = source.load(refresh()) as PagingSource.LoadResult.Page
        assertEquals(listOf("b"), result.data.map { it.id })
        assertTrue(partial)
    }

    @Test fun failedAppendCanRetryWithoutLosingBufferedOrAlreadyEmittedVideos() = runBlocking {
        var fail = true
        val source = FollowedVideosDataSource(
            loadFollows = { listOf(LocalFollowChannel(userLogin = "a")) },
            loadPage = { _, cursor ->
                if (cursor == null) page(video("a3", 3), cursor = "next")
                else if (fail) throw IOException() else page(video("a2", 2), video("a1", 1))
            }, onPartialFailure = {}, failureMessage = "failed",
        )
        val first = source.load(refresh(1)) as PagingSource.LoadResult.Page
        assertTrue(source.load(append(first.nextKey!!)) is PagingSource.LoadResult.Error)
        fail = false
        val retried = source.load(append(first.nextKey!!)) as PagingSource.LoadResult.Page
        assertEquals(listOf("a2", "a1"), retried.data.map { it.id })
        assertNull(retried.nextKey)
    }

    @Test fun reportsCursorFailureWhileFillingTheInitialPage() = runBlocking {
        var partial = false
        val source = FollowedVideosDataSource(
            loadFollows = { listOf(LocalFollowChannel(userLogin = "a")) },
            loadPage = { _, cursor ->
                if (cursor != null) throw IOException("cursor failed")
                page(video("a3", 3), cursor = "next")
            }, onPartialFailure = { partial = it }, failureMessage = "failed",
        )
        val result = source.load(refresh()) as PagingSource.LoadResult.Page
        assertEquals(listOf("a3"), result.data.map { it.id })
        assertTrue(partial)
    }

    @Test fun failedCursorWithNoCompletedVideosReturnsAnErrorAndCanRetry() = runBlocking {
        var fail = true
        val source = FollowedVideosDataSource(
            loadFollows = { listOf(LocalFollowChannel(userLogin = "a")) },
            loadPage = { _, cursor ->
                if (cursor == null) page(Video(id = "live", isLive = true), cursor = "next")
                else if (fail) throw IOException("cursor failed") else page(video("a3", 3))
            }, onPartialFailure = {}, failureMessage = "failed",
        )
        assertTrue(source.load(refresh()) is PagingSource.LoadResult.Error)
        fail = false
        val retried = source.load(refresh()) as PagingSource.LoadResult.Page
        assertEquals(listOf("a3"), retried.data.map { it.id })
    }

    @Test fun successfulCursorPagesDoNotDiluteTheFailedChannelCount() = runBlocking {
        var partial = false
        val source = FollowedVideosDataSource(
            loadFollows = { listOf(LocalFollowChannel(userLogin = "a")) },
            loadPage = { _, cursor ->
                val index = cursor?.toInt() ?: 0
                if (index == 5) throw IOException("cursor failed")
                page(video("a$index", 25 - index), cursor = (index + 1).toString())
            }, onPartialFailure = { partial = it }, failureMessage = "failed",
        )
        val result = source.load(refresh(10)) as PagingSource.LoadResult.Page
        assertEquals((0..4).map { "a$it" }, result.data.map { it.id })
        assertTrue(partial)
    }

    @Test fun initialFailureDoesNotHideCompletedVideosBehindAnotherChannelsLiveOnlyPage() = runBlocking {
        var partial = false
        val source = FollowedVideosDataSource(
            loadFollows = { listOf(LocalFollowChannel(userLogin = "a"), LocalFollowChannel(userLogin = "b")) },
            loadPage = { follow, cursor ->
                if (follow.userLogin == "a") throw IOException("channel failed")
                if (cursor == null) page(Video(id = "live", isLive = true), cursor = "next")
                else page(video("b3", 3))
            }, onPartialFailure = { partial = it }, failureMessage = "failed",
        )
        val result = source.load(refresh()) as PagingSource.LoadResult.Page
        assertEquals(listOf("b3"), result.data.map { it.id })
        assertTrue(partial)
    }

    @Test fun largeFollowListsRespectConcurrencyCapAndDoNotSkipChannels() = runBlocking {
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val calls = AtomicInteger()
        val source = FollowedVideosDataSource(
            loadFollows = { (1..120).map { LocalFollowChannel(userLogin = "channel$it") } },
            loadPage = { follow, _ ->
                val count = active.incrementAndGet()
                peak.updateAndGet { maxOf(it, count) }
                delay(1)
                active.decrementAndGet()
                calls.incrementAndGet()
                page(video(follow.userLogin!!, 1))
            }, onPartialFailure = {}, failureMessage = "failed",
        )
        val result = source.load(refresh(150)) as PagingSource.LoadResult.Page
        assertEquals(120, result.data.size)
        assertEquals(120, calls.get())
        assertTrue(peak.get() <= FollowedVideosDataSource.MAX_CONCURRENT_REQUESTS)
    }

    @Test fun isolatedChannelFailureInLargeFollowListDoesNotTriggerPartialFailureBanner() = runBlocking {
        var partial = false
        val source = FollowedVideosDataSource(
            loadFollows = { (1..20).map { LocalFollowChannel(userLogin = "channel$it") } },
            loadPage = { follow, _ ->
                if (follow.userLogin == "channel1") throw IOException("404")
                page(video(follow.userLogin!!, 1))
            },
            onPartialFailure = { partial = it },
            failureMessage = "failed",
        )
        val result = source.load(refresh(30)) as PagingSource.LoadResult.Page
        assertEquals(19, result.data.size)
        assertFalse(partial)
    }

    @Test fun emptyAndFailedFeedsHaveDifferentResultsAndRepeatedCursorsTerminate() = runBlocking {
        fun source(fail: Boolean) = FollowedVideosDataSource(
            loadFollows = { listOf(LocalFollowChannel(userLogin = "a")) },
            loadPage = { _, _ -> if (fail) throw IOException() else page(cursor = "same") },
            onPartialFailure = {}, failureMessage = "failed",
        )
        val empty = source(false).load(refresh()) as PagingSource.LoadResult.Page
        assertTrue(empty.data.isEmpty())
        assertNull(empty.nextKey)
        assertTrue(source(true).load(refresh()) is PagingSource.LoadResult.Error)
    }
}
