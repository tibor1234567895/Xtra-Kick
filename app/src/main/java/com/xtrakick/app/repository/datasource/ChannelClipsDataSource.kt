package com.xtrakick.app.repository.datasource

import androidx.paging.PagingSource
import androidx.paging.PagingState
import com.xtrakick.app.model.kick.ClipsPeriod
import com.xtrakick.app.model.ui.Clip
import com.xtrakick.app.repository.KickRepository
import com.xtrakick.app.util.KickApiHelper
import kotlinx.coroutines.CancellationException
import java.io.IOException

class ChannelClipsDataSource(
    private val channelId: String?,
    private val channelLogin: String?,
    private val sort: String?,
    private val gqlQueryPeriod: ClipsPeriod?,
    private val gqlPeriod: String?,
    private val startedAt: String?,
    private val endedAt: String?,
    private val kickRepository: KickRepository,
) : PagingSource<String, Clip>() {
    private val deduplicator = PageDeduplicator<String>()

    override suspend fun load(params: LoadParams<String>): LoadResult<String, Clip> {
        if (channelLogin.isNullOrBlank()) {
            return LoadResult.Page(
                data = emptyList(),
                prevKey = null,
                nextKey = null
            )
        }
        return try {
            val kickTime = when (gqlQueryPeriod) {
                ClipsPeriod.LAST_DAY -> "day"
                ClipsPeriod.LAST_WEEK -> "week"
                ClipsPeriod.LAST_MONTH -> "month"
                ClipsPeriod.ALL_TIME -> "all"
                else -> when (gqlPeriod) {
                    "LAST_DAY" -> "day"
                    "LAST_WEEK" -> "week"
                    "LAST_MONTH" -> "month"
                    "ALL_TIME" -> "all"
                    else -> null
                }
            }
            loadSortedClipPage(params, sort, startedAt, endedAt, deduplicator) { cursor, limit, serverSort ->
                kickRepository.getChannelClipsPage(
                    channelSlug = channelLogin,
                    channelId = channelId,
                    limit = limit,
                    sort = serverSort,
                    time = kickTime,
                    cursor = cursor,
                ) ?: throw IOException("Channel clip request failed")
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            LoadResult.Error(error)
        }
    }

    override fun getRefreshKey(state: PagingState<String, Clip>): String? = null
}

internal const val RECENT_CLIP_SORT_LIMIT = 100
private const val RECENT_CLIP_PAGE_SIZE = 20
private const val MAX_EMPTY_CLIP_PAGES = 5

internal suspend fun loadSortedClipPage(
    params: PagingSource.LoadParams<String>,
    sort: String?,
    startedAt: String?,
    endedAt: String?,
    deduplicator: PageDeduplicator<String> = PageDeduplicator(),
    fetch: suspend (cursor: String?, limit: Int, sort: String?) -> KickRepository.KickClipPage,
): PagingSource.LoadResult.Page<String, Clip> {
    val sortRecent = sort in setOf("time", "date", "duration")
    val requestKey = params.key
    val snapshot = deduplicator.snapshot(params)
    val start = startedAt?.let(KickApiHelper::parseIso8601DateUTC)
    val end = endedAt?.let(KickApiHelper::parseIso8601DateUTC)
    var cursor = requestKey
    val pageIds = HashSet<String>()
    val clips = mutableListOf<Pair<Clip, Long>>()
    val visitedCursors = mutableSetOf<String?>()
    val maxPages = if (sortRecent) RECENT_CLIP_SORT_LIMIT / RECENT_CLIP_PAGE_SIZE else MAX_EMPTY_CLIP_PAGES
    var pagesFetched = 0
    while (pagesFetched < maxPages && (sortRecent || clips.isEmpty())) {
        visitedCursors.add(cursor)
        val page = fetch(
            cursor,
            if (sortRecent) RECENT_CLIP_PAGE_SIZE else maxOf(params.loadSize, RECENT_CLIP_PAGE_SIZE),
            if (sortRecent) "time" else sort,
        )
        pagesFetched++
        page.clips.forEach { clip ->
            val id = clip.id
            if (id != null && (id in snapshot.priorIds || !pageIds.add(id))) return@forEach
            val date = clip.uploadDate?.let(KickApiHelper::parseIso8601DateUTC)
            val timestamp = date ?: Long.MIN_VALUE
            val inRange = (date != null || (start == null && end == null)) &&
                (start == null || timestamp >= start) &&
                (end == null || timestamp <= end)
            if (inRange) {
                clips.add(clip to timestamp)
            }
        }
        cursor = page.nextCursor?.takeIf { next ->
            next.isNotBlank() && page.clips.isNotEmpty() && next !in snapshot.priorKeys && next !in visitedCursors
        }
        if (cursor == null) break
    }
    val comparator = when (sort) {
        "time", "date" -> compareByDescending<Pair<Clip, Long>> { it.second }
            .thenByDescending { it.first.viewCount ?: -1 }
        "duration" -> compareByDescending<Pair<Clip, Long>> { it.first.duration ?: -1.0 }
            .thenByDescending { it.second }
        else -> compareByDescending<Pair<Clip, Long>> { it.first.viewCount ?: -1 }
            .thenByDescending { it.second }
    }
    val sorted = clips
        .asSequence()
        .take(if (sortRecent) RECENT_CLIP_SORT_LIMIT else clips.size)
        .sortedWith(comparator)
        .map { it.first }
        .toList()
    deduplicator.record(
        generation = snapshot.generation,
        requestKey = requestKey,
        emittedIds = pageIds,
        visitedKeys = visitedCursors,
    )
    return PagingSource.LoadResult.Page(
        data = sorted,
        prevKey = null,
        // New clips outside the date range still advance a view-sorted feed.
        nextKey = if (sortRecent || (pageIds.isEmpty() && sorted.isEmpty())) null else cursor,
    )
}
