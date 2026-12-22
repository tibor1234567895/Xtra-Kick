package com.xtrakick.app.repository.datasource

import androidx.paging.PagingSource
import androidx.paging.PagingState
import com.xtrakick.app.model.ui.Game
import com.xtrakick.app.repository.KickRepository
import com.xtrakick.app.repository.KickWebsiteSearchMapper
import kotlinx.coroutines.CancellationException

class SearchGamesDataSource(
    private val query: String,
    private val kickRepository: KickRepository,
    private val useLegacyKickSearch: Boolean,
) : PagingSource<Int, Game>() {
    private val searchResults = PageDeduplicator<Int>()
    private val legacyDeduplicator = PageDeduplicator<Int>()

    companion object {
        private const val KEY_WEBSITE_SEARCH = 10000
    }

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, Game> {
        val trimmedQuery = query.trim()
        return if (trimmedQuery.isBlank()) {
            LoadResult.Page(
                data = emptyList(),
                prevKey = null,
                nextKey = null
            )
        } else {
            try {
                val key = params.key ?: 1
                if (key == KEY_WEBSITE_SEARCH) {
                    loadWebsiteSearchResults(params)
                } else if (KickSearchLoadStrategy.useLegacySearch(useLegacyKickSearch)) {
                    kickLegacyLoad(params)
                } else {
                    kickTypesenseLoad(params)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LoadResult.Error(e)
            }
        }
    }

    private suspend fun kickTypesenseLoad(params: LoadParams<Int>): LoadResult<Int, Game> {
        val page = params.key ?: 1
        val pageSize = params.loadSize.coerceIn(10, 50)
        val snapshot = searchResults.snapshot(params)
        return try {
            val result = kickRepository.searchTypesenseCategories(
                query = query,
                page = page,
                perPage = pageSize
            )
            val keys = KickSearchLoadStrategy.ResultKeys(snapshot.priorIds)
            val games = result.hits.mapNotNull { hit ->
                if (!keys.add(hit.document.id, hit.document.slug)) return@mapNotNull null
                KickWebsiteSearchMapper.toGame(hit.document)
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
                data = games,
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

    private suspend fun loadWebsiteSearchResults(params: LoadParams<Int>): LoadResult<Int, Game> {
        val keys = KickSearchLoadStrategy.ResultKeys(searchResults.snapshot(params).priorIds)
        val response = try {
            kickRepository.searchWebsite(query)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        val websiteGames = response?.categories.orEmpty().mapNotNull {
            if (keys.add(it.id?.toString(), it.slug)) KickWebsiteSearchMapper.toGame(it) else null
        }

        return LoadResult.Page(
            data = websiteGames,
            prevKey = null,
            nextKey = null
        )
    }

    private suspend fun kickLegacyLoad(params: LoadParams<Int>): LoadResult<Int, Game> {
        val requestKey = params.key
        val snapshot = legacyDeduplicator.snapshot(params)
        var page = requestKey ?: 1
        var nextPage: Int? = page
        val emittedIds = HashSet<String>()
        val list = mutableListOf<Game>()
        var scannedPages = 0
        while (list.size < params.loadSize && nextPage != null && scannedPages < 5) {
            val response = kickRepository.getSubcategories(page = page, limit = params.loadSize)
            response.data
                .filter { kickRepository.matchesQuery(it, query) }
                .map { kickRepository.toGame(it) }
                .forEach { game ->
                    val id = game.dedupKey()
                    if (id == null || (id !in snapshot.priorIds && emittedIds.add(id))) {
                        list.add(game)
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
            data = list,
            prevKey = null,
            nextKey = nextPage
        )
    }

    override fun getRefreshKey(state: PagingState<Int, Game>): Int? = null
}
