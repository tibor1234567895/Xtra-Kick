package com.xtrakick.app.repository.datasource

import androidx.paging.PagingSource.LoadResult
import com.xtrakick.app.util.AppConstants
import java.util.Locale

internal object KickSearchLoadStrategy {

    fun useLegacySearch(legacyEnabled: Boolean): Boolean = legacyEnabled

    class ResultKeys(private val previous: Set<String>) {
        val emitted = HashSet<String>()

        fun add(id: String?, slug: String?): Boolean {
            val idKey = id?.trim()?.takeIf { it.isNotEmpty() }?.let { "id:$it" }
            val slugKey = slug?.trim()?.takeIf { it.isNotEmpty() }?.let { "slug:${it.lowercase(Locale.ROOT)}" }
            if (seen(idKey) || seen(slugKey)) return false
            if (idKey != null) emitted.add(idKey)
            if (slugKey != null) emitted.add(slugKey)
            return true
        }

        private fun seen(key: String?) = key != null && (key in previous || key in emitted)
    }

    fun <T : Any> shouldTryNextApi(
        apiPref: String?,
        legacyEnabled: Boolean,
        result: LoadResult.Page<Int, T>
    ): Boolean {
        if (apiPref == AppConstants.KICK && !legacyEnabled) {
            return false
        }
        return result.data.isEmpty() && result.nextKey == null
    }
}
