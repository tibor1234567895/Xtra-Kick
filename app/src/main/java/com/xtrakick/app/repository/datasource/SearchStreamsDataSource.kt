package com.xtrakick.app.repository.datasource

import androidx.paging.PagingSource
import androidx.paging.PagingState
import com.xtrakick.app.model.ui.Stream
import com.xtrakick.app.model.kick.KickEvent
import com.xtrakick.app.repository.KickRepository
import com.xtrakick.app.repository.KickWebsiteSearchMapper
import kotlinx.coroutines.CancellationException
import com.xtrakick.app.util.AppConstants
import java.util.Locale

class SearchStreamsDataSource(
    private val query: String,
    private val kickRepository: KickRepository,
    private val useLegacyKickSearch: Boolean,
) : PagingSource<String, Stream>() {
    @Volatile
    private var matchingEvents: List<KickEvent>? = null
    private val eventDeduplicator = PageDeduplicator<String>()
    private val directoryDeduplicator = PageDeduplicator<String>()
    private val languageCodes = StreamsDataSource.requestedLanguageCodes(null, listOf(query))
    private val languageSource = if (!useLegacyKickSearch && languageCodes.isNotEmpty()) {
        StreamsDataSource("VIEWER_COUNT", languages = languageCodes.toTypedArray(), kickRepository = kickRepository,
            apiPref = listOf(AppConstants.KICK))
    } else null

    override suspend fun load(params: LoadParams<String>): LoadResult<String, Stream> {
        if (query.isBlank()) return LoadResult.Page(emptyList(), null, null)
        return try {
            languageSource?.let { source ->
                val key = params.key?.toIntOrNull()
                val request = when (params) {
                    is LoadParams.Refresh -> LoadParams.Refresh(key, params.loadSize, params.placeholdersEnabled)
                    is LoadParams.Append -> LoadParams.Append(requireNotNull(key), params.loadSize, params.placeholdersEnabled)
                    is LoadParams.Prepend -> LoadParams.Prepend(requireNotNull(key), params.loadSize, params.placeholdersEnabled)
                }
                return when (val result = source.load(request)) {
                    is LoadResult.Page -> LoadResult.Page(result.data, result.prevKey?.toString(), result.nextKey?.toString())
                    is LoadResult.Error -> LoadResult.Error(result.throwable)
                    is LoadResult.Invalid -> LoadResult.Invalid()
                }
            }
            if (useLegacyKickSearch) {
                loadDirectory(params)
            } else {
                val events = matchingEvents ?: try {
                    kickRepository.getSearchEvents().filter { KickWebsiteSearchMapper.matchesEvent(it, query) }
                        .also { matchingEvents = it }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
                if (events.isNotEmpty()) return loadEvent(params, events)
                val streams = kickRepository.searchWebsite(query).livestreams.tags
                    .filter { StreamsDataSource.matchesSearchTag(it, query) }
                    .distinctBy { it.channel?.id ?: it.channelId ?: it.id }
                    .map { KickWebsiteSearchMapper.toStream(it) }
                LoadResult.Page(data = streams, prevKey = null, nextKey = null)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LoadResult.Error(e)
        }
    }

    private suspend fun loadEvent(params: LoadParams<String>, events: List<KickEvent>): LoadResult<String, Stream> {
        val requestKey = params.key
        val snapshot = eventDeduplicator.snapshot(params)
        val eventIndex = requestKey?.substringBefore(':')?.toIntOrNull() ?: 0
        val cursor = requestKey?.substringAfter(':', "")?.takeIf { it.isNotBlank() }
        val event = events.getOrNull(eventIndex) ?: return LoadResult.Page(emptyList(), null, null)
        val response = kickRepository.getEventStreams(event.id, cursor)
        val seenInLoad = HashSet(snapshot.priorIds)
        val emittedIds = HashSet<String>()
        val streams = kickRepository.toEventStreams(event, response.streams)
            .filter { stream ->
                val key = stream.channelId ?: stream.channelLogin ?: return@filter false
                seenInLoad.add(key).also { added -> if (added) emittedIds.add(key) }
            }
        eventDeduplicator.record(snapshot.generation, requestKey, emittedIds)
        val candidateNext = response.nextCursor?.takeIf { it.isNotBlank() && it != cursor }
            ?.let { "$eventIndex:$it" }
            ?.takeIf { it !in snapshot.priorKeys }
        val nextKey = when {
            candidateNext != null -> candidateNext
            eventIndex + 1 < events.size -> "${eventIndex + 1}:"
            else -> null
        }
        return LoadResult.Page(data = streams, prevKey = null, nextKey = nextKey)
    }

    private suspend fun loadDirectory(params: LoadParams<String>): LoadResult<String, Stream> {
        val requestKey = params.key
        val snapshot = directoryDeduplicator.snapshot(params)
        var page = requestKey?.toIntOrNull() ?: 1
        var nextPage: Int? = page
        val seenInLoad = HashSet(snapshot.priorIds)
        val emittedIds = HashSet<String>()
        val streams = mutableListOf<Stream>()
        var scannedPages = 0
        while (streams.size < minOf(params.loadSize, 8) && nextPage != null && scannedPages < 8) {
            val response = kickRepository.getLivestreams(page = page, limit = params.loadSize, sort = "desc")
            response.data
                .filter { StreamsDataSource.matchesSearchTag(it, query) }
                .map { kickRepository.toStream(it) }
                .forEach { stream ->
                    val key = stream.channelId ?: stream.channelLogin?.lowercase(Locale.ROOT) ?: stream.id
                    if (key.isNullOrBlank() || seenInLoad.add(key).also { added -> if (added) emittedIds.add(key) }) {
                        streams += stream
                    }
                }
            scannedPages++
            nextPage = if (!response.nextPageUrl.isNullOrBlank()) page + 1 else null
            page++
        }
        directoryDeduplicator.record(snapshot.generation, requestKey, emittedIds)
        return LoadResult.Page(data = streams, prevKey = null, nextKey = nextPage?.toString())
    }

    override fun getRefreshKey(state: PagingState<String, Stream>): String? = null
}
