package com.xtrakick.app.repository.datasource

import androidx.paging.PagingSource
import androidx.paging.PagingState
import com.xtrakick.app.model.ui.User
import com.xtrakick.app.repository.KickRepository
import com.xtrakick.app.repository.KickWebsiteSearchMapper
import kotlinx.coroutines.CancellationException

class SearchChannelsDataSource(
    private val query: String,
    private val kickRepository: KickRepository,
    private val useLegacyKickSearch: Boolean,
) : PagingSource<Int, User>() {
    private val searchResults = PageDeduplicator<Int>()
    private val legacyDeduplicator = PageDeduplicator<Int>()
    private var usingTypesenseFallback = false

    companion object {
        private const val KEY_WEBSITE_SEARCH = 10000
    }

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, User> {
        if (query.isBlank()) return LoadResult.Page(emptyList(), null, null)
        if (params is LoadParams.Refresh) usingTypesenseFallback = false
        return try {
            when {
                params.key == KEY_WEBSITE_SEARCH -> loadWebsiteSearchResults(params)
                !useLegacyKickSearch || usingTypesenseFallback -> kickTypesenseLoad(params)
                else -> {
                    val result = kickLegacyLoad(params)
                    if (params.key == null && KickSearchLoadStrategy.shouldTryNextApi("kick", useLegacyKickSearch, result)) {
                        usingTypesenseFallback = true
                        kickTypesenseLoad(params)
                    } else result
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LoadResult.Error(e)
        }
    }

    private suspend fun kickTypesenseLoad(params: LoadParams<Int>): LoadResult<Int, User> {
        val page = params.key ?: 1
        val pageSize = params.loadSize.coerceIn(10, 50)
        val snapshot = searchResults.snapshot(params)
        return try {
            val result = kickRepository.searchTypesenseChannels(
                query = query,
                page = page,
                perPage = pageSize
            )
            val keys = KickSearchLoadStrategy.ResultKeys(snapshot.priorIds)
            val users = result.hits.mapNotNull { hit ->
                if (!keys.add(hit.document.id, hit.document.slug)) return@mapNotNull null
                KickWebsiteSearchMapper.toUser(hit.document)
            }
            searchResults.record(snapshot.generation, params.key, keys.emitted)
            val totalFound = result.found ?: 0
            val hasMore = (page * pageSize) < totalFound && result.hits.isNotEmpty()
            val nextKey = if (hasMore) {
                page + 1
            } else {
                KEY_WEBSITE_SEARCH
            }
            LoadResult.Page(
                data = users,
                prevKey = null,
                nextKey = nextKey
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (page == 1) {
                loadWebsiteSearchResults(params)
            } else {
                LoadResult.Error(e)
            }
        }
    }

    private suspend fun loadWebsiteSearchResults(params: LoadParams<Int>): LoadResult<Int, User> {
        val keys = KickSearchLoadStrategy.ResultKeys(searchResults.snapshot(params).priorIds)
        val response = try {
            kickRepository.searchWebsite(query)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        val websiteChannels = response?.channels.orEmpty().mapNotNull {
            if (keys.add(it.id?.toString(), it.slug)) KickWebsiteSearchMapper.toUser(it) else null
        }

        return LoadResult.Page(
            data = websiteChannels,
            prevKey = null,
            nextKey = null
        )
    }

    private suspend fun kickLegacyLoad(params: LoadParams<Int>): LoadResult.Page<Int, User> {
        val requestKey = params.key
        val snapshot = legacyDeduplicator.snapshot(params)
        var page = requestKey ?: 1
        var nextPage: Int? = page
        val emittedIds = HashSet<String>()
        val users = mutableListOf<User>()
        var scannedPages = 0
        while (users.size < params.loadSize && nextPage != null && scannedPages < 5) {
            val response = kickRepository.getLivestreams(page = page, limit = params.loadSize, sort = "desc")
            response.data
                .filter { kickRepository.matchesQuery(it, query) }
                .forEach { stream ->
                    val channelId = stream.channel?.id?.toString() ?: stream.channelId?.toString() ?: return@forEach
                    if (channelId !in snapshot.priorIds && emittedIds.add(channelId)) {
                        users += User(
                            channelId = channelId,
                            channelLogin = stream.channel?.slug,
                            channelName = stream.channel?.user?.username,
                            profileImageUrl = stream.channel?.user?.profileImage,
                            isLive = true
                        )
                    }
                }
            scannedPages += 1
            nextPage = if (!response.nextPageUrl.isNullOrBlank()) {
                page + 1
            } else {
                null
            }
            page += 1
        }
        legacyDeduplicator.record(snapshot.generation, requestKey, emittedIds)
        return LoadResult.Page(
            data = users,
            prevKey = null,
            nextKey = nextPage
        )
    }

    override fun getRefreshKey(state: PagingState<Int, User>): Int? = null
}
