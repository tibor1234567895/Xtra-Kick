package com.xtrakick.app.repository.datasource

import androidx.paging.PagingSource
import androidx.paging.PagingState
import com.xtrakick.app.model.ui.LocalFollowChannel
import com.xtrakick.app.model.ui.Video
import com.xtrakick.app.repository.KickRepository
import com.xtrakick.app.util.KickApiHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.IOException
import java.util.Locale

class FollowedVideosDataSource(
    private val loadFollows: suspend () -> List<LocalFollowChannel>,
    private val loadPage: suspend (LocalFollowChannel, String?) -> ChannelPage,
    private val onPartialFailure: (Boolean) -> Unit,
    private val onInitialLoaded: suspend () -> Unit = {},
    private val failureMessage: String,
) : PagingSource<Int, Video>() {
    data class ChannelPage(val page: KickRepository.KickVideoPage, val stale: Boolean = false)

    private data class TimedVideo(val video: Video, val uploadedAt: Long, val tieKey: String)

    private data class Channel(
        val follow: LocalFollowChannel,
        val videos: ArrayDeque<TimedVideo> = ArrayDeque(),
        var cursor: String? = null,
        var exhausted: Boolean = false,
        var failed: Boolean = false,
        val visited: MutableSet<String?> = mutableSetOf(),
    ) {
        fun copyForLoad() = copy(videos = ArrayDeque(videos), visited = visited.toMutableSet())
    }

    companion object {
        const val MAX_CONCURRENT_REQUESTS = 8
        private const val PARTIAL_FAILURE_MIN_PERCENT = 25

        val NEWEST_FIRST: Comparator<Video> = compareByDescending<Video> {
            it.uploadDate?.let(KickApiHelper::parseIso8601DateUTC) ?: Long.MIN_VALUE
        }.thenBy { it.uuid ?: it.id.orEmpty() }

        private val TIMED_NEWEST_FIRST: Comparator<TimedVideo> =
            compareByDescending<TimedVideo> { it.uploadedAt }.thenBy { it.tieKey }

        private fun Video.toTimed(): TimedVideo = TimedVideo(
            video = this,
            uploadedAt = uploadDate?.let(KickApiHelper::parseIso8601DateUTC) ?: Long.MIN_VALUE,
            tieKey = uuid ?: id.orEmpty(),
        )

        internal fun shouldReportPartialFailure(failedCount: Int, totalCount: Int): Boolean {
            if (failedCount <= 0 || totalCount <= 0) return false
            return failedCount * 100 >= totalCount * PARTIAL_FAILURE_MIN_PERCENT
        }
    }

    private var channels: List<Channel>? = null
    private var emitted = emptySet<String>()
    private val requests = Semaphore(MAX_CONCURRENT_REQUESTS)

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, Video> {
        if (params is LoadParams.Prepend) return LoadResult.Page(emptyList(), null, params.key)
        return try {
            val initial = channels == null
            val working = channels?.map { it.copyForLoad() } ?: loadFollows()
                .filter { !it.userLogin.isNullOrBlank() }
                .distinctBy { it.userLogin!!.trim().lowercase(Locale.ROOT) }.map { Channel(it) }
            suspend fun fillEmptyChannels() {
                val empty = working.filter { it.videos.isEmpty() && !it.exhausted }
                if (empty.isEmpty()) return
                coroutineScope {
                    empty.map { channel ->
                        async {
                            requests.withPermit {
                                val cursor = channel.cursor
                                val result = try {
                                    loadPage(channel.follow, cursor)
                                } catch (error: CancellationException) {
                                    throw error
                                } catch (error: Exception) {
                                    if (!initial) throw error
                                    channel.exhausted = true
                                    channel.failed = true
                                    return@withPermit
                                }
                                channel.visited.add(cursor)
                                channel.videos.addAll(
                                    result.page.videos.filterNot { it.isLive }
                                        .map { it.toTimed() }
                                        .sortedWith(TIMED_NEWEST_FIRST)
                                )
                                channel.cursor = result.page.nextCursor?.takeIf { it.isNotBlank() && it !in channel.visited }
                                channel.exhausted = channel.cursor == null
                                channel.failed = channel.failed || result.stale
                            }
                        }
                    }.awaitAll()
                }
            }
            val seen = emitted.toMutableSet()
            val videos = mutableListOf<Video>()
            while (videos.size < params.loadSize) {
                fillEmptyChannels()
                var channel: Channel? = null
                for (candidate in working) {
                    if (candidate.videos.isEmpty()) continue
                    if (channel == null || TIMED_NEWEST_FIRST.compare(candidate.videos.first(), channel.videos.first()) < 0) {
                        channel = candidate
                    }
                }
                if (channel != null) {
                    val video = channel.videos.removeFirst().video
                    val ids = listOfNotNull(video.id, video.uuid)
                    val duplicate = ids.any { it in seen }
                    seen.addAll(ids)
                    if (ids.isNotEmpty() && !duplicate) videos += video
                } else if (working.all { it.exhausted }) {
                    break
                }
            }
            val failedCount = working.count { it.failed }
            if (initial && videos.isEmpty() && failedCount > 0) {
                throw IOException(failureMessage)
            }
            channels = working
            emitted = seen
            if (initial) {
                onPartialFailure(shouldReportPartialFailure(failedCount, working.size))
                onInitialLoaded()
            }
            val next = if (working.any { it.videos.isNotEmpty() || !it.exhausted }) (params.key ?: 0) + videos.size else null
            LoadResult.Page(videos, null, next)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            LoadResult.Error(error)
        }
    }

    override fun getRefreshKey(state: PagingState<Int, Video>): Int? = null
}
