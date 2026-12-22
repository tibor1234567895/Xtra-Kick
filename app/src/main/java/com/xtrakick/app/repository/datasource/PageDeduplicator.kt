package com.xtrakick.app.repository.datasource

import androidx.paging.PagingSource
import com.xtrakick.app.model.ui.Game
import java.util.Locale

internal class PageDeduplicator<K : Any> {
    data class Snapshot<K>(
        val generation: Long,
        val priorIds: Set<String>,
        val priorKeys: Set<K?>,
    )

    private data class PageEntry<K>(
        val ids: Set<String>,
        val visitedKeys: Set<K?>,
    )

    private var generation = 0L
    private val pages = LinkedHashMap<K?, PageEntry<K>>()

    @Synchronized
    fun snapshot(params: PagingSource.LoadParams<K>): Snapshot<K> {
        val requestKey = params.key
        if (params is PagingSource.LoadParams.Refresh || requestKey == null) {
            generation++
            pages.clear()
            return Snapshot(generation, emptySet(), emptySet())
        }
        val priorIds = HashSet<String>()
        val priorKeys = HashSet<K?>()
        for ((key, entry) in pages) {
            if (key == requestKey) break
            priorKeys.add(key)
            priorKeys.addAll(entry.visitedKeys)
            priorIds.addAll(entry.ids)
        }
        return Snapshot(generation, priorIds, priorKeys)
    }

    @Synchronized
    fun record(
        generation: Long,
        requestKey: K?,
        emittedIds: Set<String>,
        visitedKeys: Set<K?> = setOf(requestKey),
    ) {
        if (generation != this.generation) return
        pages[requestKey] = PageEntry(emittedIds, visitedKeys)
    }
}

internal fun Game.dedupKey(): String? =
    gameId?.takeIf { it.isNotBlank() }
        ?: gameSlug?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }
        ?: gameName?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }
