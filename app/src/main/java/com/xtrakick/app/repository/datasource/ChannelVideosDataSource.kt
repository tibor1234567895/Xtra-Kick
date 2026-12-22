package com.xtrakick.app.repository.datasource

import androidx.paging.PagingSource
import androidx.paging.PagingState
import com.xtrakick.app.model.ui.Video
import com.xtrakick.app.repository.KickRepository
import com.xtrakick.app.util.KickApiHelper
import kotlinx.coroutines.CancellationException
import java.io.IOException

class ChannelVideosDataSource(
    private val channelId: String?,
    private val channelLogin: String?,
    private val clipPeriod: String,
    private val clipBroadcastTypes: String,
    private val clipSort: String,
    private val kickRepository: KickRepository,
) : PagingSource<String, Video>() {
    private val deduplicator = PageDeduplicator<String>()

    override suspend fun load(params: LoadParams<String>): LoadResult<String, Video> {
        return if (channelLogin.isNullOrBlank()) {
            LoadResult.Page(
                data = emptyList(),
                prevKey = null,
                nextKey = null
            )
        } else try {
            kickLoad(params)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            LoadResult.Error(error)
        }
    }

    private suspend fun kickLoad(params: LoadParams<String>): LoadResult<String, Video> {
        val login = channelLogin?.takeIf { it.isNotBlank() } ?: throw Exception()
        val now = System.currentTimeMillis()
        val periodStart = when (clipPeriod) {
            "day" -> now - 24L * 60L * 60L * 1000L
            "week" -> now - 7L * 24L * 60L * 60L * 1000L
            "month" -> now - 30L * 24L * 60L * 60L * 1000L
            else -> null
        }
        val requestKey = params.key
        val snapshot = deduplicator.snapshot(params)
        val desiredCount = params.loadSize
        val aggregated = mutableListOf<Video>()
        val seenIds = HashSet(snapshot.priorIds)
        val emittedIds = HashSet<String>()
        var nextCursor = requestKey
        val visitedCursors = mutableSetOf<String?>()
        var pagesFetched = 0
        do {
            visitedCursors.add(nextCursor)
            val page = kickRepository.getChannelVideosPage(
                channelSlug = login,
                channelId = channelId,
                limit = maxOf(desiredCount, 30),
                cursor = nextCursor,
            ) ?: throw IOException("Channel video request failed")
            page.videos.forEach { video ->
                val id = video.id ?: return@forEach
                if (seenIds.add(id)) {
                    emittedIds.add(id)
                    aggregated += video
                }
            }
            nextCursor = page.nextCursor?.takeIf {
                it.isNotBlank() && page.videos.isNotEmpty() && it !in snapshot.priorKeys && it !in visitedCursors
            }
            pagesFetched++
        } while (aggregated.size < desiredCount && !nextCursor.isNullOrBlank() && pagesFetched < 5)
        deduplicator.record(snapshot.generation, requestKey, emittedIds, visitedCursors)
        val filtered = aggregated
            .asSequence()
            .filter { video ->
                when (clipBroadcastTypes) {
                    "all" -> true
                    "archive" -> video.type.equals("ARCHIVE", true) || video.type.isNullOrBlank()
                    "highlight" -> video.type.equals("HIGHLIGHT", true)
                    "upload" -> video.type.equals("UPLOAD", true)
                    else -> true
                }
            }
            .filter { video ->
                val start = periodStart ?: return@filter true
                val ts = video.uploadDate?.let { KickApiHelper.parseIso8601DateUTC(it) } ?: return@filter false
                ts >= start
            }
            .let { sequence ->
                when (clipSort) {
                    "views" -> sequence.sortedWith(
                        compareByDescending<Video> { it.viewCount ?: -1 }
                            .thenByDescending { it.uploadDate?.let(KickApiHelper::parseIso8601DateUTC) ?: Long.MIN_VALUE }
                    )
                    else -> sequence.sortedByDescending { it.uploadDate?.let(KickApiHelper::parseIso8601DateUTC) ?: Long.MIN_VALUE }
                }
            }
            .toList()
        return LoadResult.Page(
            data = filtered,
            prevKey = null,
            nextKey = nextCursor.takeIf { aggregated.isNotEmpty() }
        )
    }

    override fun getRefreshKey(state: PagingState<String, Video>): String? = null
}
