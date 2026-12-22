package com.xtrakick.app.repository.datasource

import androidx.paging.PagingSource
import androidx.paging.PagingState
import com.xtrakick.app.model.ui.Game
import com.xtrakick.app.repository.KickRepository
import kotlinx.coroutines.CancellationException
import java.util.Locale

class GamesDataSource(
    private val tags: List<String>?,
    private val kickRepository: KickRepository,
    @Suppress("UnusedPrivateProperty") private val apiPref: List<String>,
) : PagingSource<Int, Game>() {
    private val deduplicator = PageDeduplicator<Int>()

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, Game> = try {
        kickLoad(params)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        LoadResult.Error(e)
    }

    private suspend fun kickLoad(params: LoadParams<Int>): LoadResult<Int, Game> {
        val requestKey = params.key
        val snapshot = deduplicator.snapshot(params)
        val page = requestKey ?: 1
        val response = kickRepository.getSubcategories(page = page, limit = params.loadSize)
        val seenInLoad = HashSet(snapshot.priorIds)
        val emittedIds = HashSet<String>()
        val normalizedTags = tags?.mapNotNull { it.trim().lowercase(Locale.ROOT).takeIf(String::isNotEmpty) }?.toSet()
        val list = response.data
            .map { kickRepository.toGame(it) }
            .filter { game ->
                normalizedTags.isNullOrEmpty() || game.tags.orEmpty().any { tag ->
                    tag.name?.trim()?.lowercase(Locale.ROOT) in normalizedTags
                }
            }
            .filter { game ->
                val id = game.dedupKey()
                if (id == null) true else seenInLoad.add(id).also { added -> if (added) emittedIds.add(id) }
            }
        deduplicator.record(snapshot.generation, requestKey, emittedIds)
        return LoadResult.Page(
            data = list,
            prevKey = null,
            nextKey = if (!response.nextPageUrl.isNullOrBlank()) {
                page + 1
            } else null
        )
    }

    override fun getRefreshKey(state: PagingState<Int, Game>): Int? {
        return state.anchorPosition?.let { anchorPosition ->
            val anchorPage = state.closestPageToPosition(anchorPosition)
            anchorPage?.prevKey?.plus(1) ?: anchorPage?.nextKey?.minus(1)
        }
    }
}
