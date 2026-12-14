package com.xtrakick.app.ui.following.streams

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.xtrakick.app.model.ui.SortChannel
import com.xtrakick.app.model.ui.Stream
import com.xtrakick.app.repository.FollowedLiveStreamsRepository
import com.xtrakick.app.repository.LocalFollowChannelRepository
import com.xtrakick.app.repository.SortChannelRepository
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.prefs
import com.xtrakick.app.util.tokenPrefs
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay

@HiltViewModel
@OptIn(FlowPreview::class)
class FollowedStreamsViewModel @Inject constructor(
    @param:ApplicationContext private val applicationContext: Context,
    private val localFollowsChannel: LocalFollowChannelRepository,
    private val followedLiveStreamsRepository: FollowedLiveStreamsRepository,
    private val sortChannelRepository: SortChannelRepository,
) : ViewModel() {

    data class FollowedStreamsUiState(
        val items: List<Stream> = emptyList(),
        val isInitialLoading: Boolean = false,
        val isRefreshing: Boolean = false,
        val showEmpty: Boolean = false,
        val hasLoadedOnce: Boolean = false,
        val refreshFailed: Boolean = false,
    )

    val sortText = MutableStateFlow<CharSequence?>(null)
    val sort = MutableStateFlow(FollowedStreamsSortDialog.SORT_VIEWERS)
    val filtersText = MutableStateFlow<CharSequence?>(null)
    val activeTags = MutableStateFlow<Set<String>>(emptySet())
    private var loadedAccount: String? = null
    private var allLoadedStreams = emptyList<Stream>()

    private val _uiState = MutableStateFlow(FollowedStreamsUiState())
    val uiState: StateFlow<FollowedStreamsUiState> = _uiState.asStateFlow()

    private var refreshJob: Job? = null
    private var refreshGeneration = 0L
    private var lastRefreshedAt = 0L
    private var lastRefreshProgressAt = 0L

    companion object {
        // Bound loading indicators while large follow lists continue loading in batches.
        private const val REFRESH_TIMEOUT_MS = 30_000L
        private const val STALE_CACHE_MAX_AGE_MS = 24L * 60L * 60L * 1000L
    }

    private fun currentAccount(): String? =
        applicationContext.tokenPrefs().getString(AppConstants.KICK_USER_ID, null)

    fun maybeRefreshIfStale(minAgeMs: Long = 30_000L, silent: Boolean = true): Boolean {
        val accountChanged = _uiState.value.hasLoadedOnce && currentAccount() != loadedAccount
        val now = System.currentTimeMillis()
        if (accountChanged || (now - lastRefreshedAt >= minAgeMs && refreshJob == null)) {
            refresh(silent = silent)
            return true
        }
        return false
    }

    init {
        viewModelScope.launch {
            localFollowsChannel.followsChanged
                .debounce(500L)
                .collect {
                    refreshJob?.cancel()
                    refresh(silent = true)
                }
        }
    }

    fun initialize() {
        if (sortText.value == null) {
            viewModelScope.launch {
                val savedSort = sortChannelRepository.getById("followed_streams")?.videoSort
                setSort(savedSort, persist = false)
            }
        }
        // Recompute every time so the sort bar follows app-locale changes
        sortText.value = buildSortText(sort.value)
        val accountChanged = _uiState.value.hasLoadedOnce && currentAccount() != loadedAccount
        if (accountChanged || (!_uiState.value.hasLoadedOnce && refreshJob == null)) {
            refresh()
        }
    }

    fun setSort(value: String?, persist: Boolean) {
        val normalizedSort = normalizeSort(value)
        sort.value = normalizedSort
        sortText.value = buildSortText(normalizedSort)
        applyFilterAndSort()
        if (persist) {
            viewModelScope.launch {
                val item = sortChannelRepository.getById("followed_streams")?.apply {
                    videoSort = normalizedSort
                } ?: SortChannel(
                    id = "followed_streams",
                    videoSort = normalizedSort,
                )
                sortChannelRepository.save(item)
            }
        }
    }

    fun toggleTagFilter(tag: String) {
        setTagFilters(com.xtrakick.app.ui.common.TagFilterHelper.toggleTag(activeTags.value, tag).toSet())
    }

    fun clearTagFilters() {
        setTagFilters(emptySet())
    }

    fun setTagFilters(tags: Set<String>) {
        activeTags.value = tags
        updateFiltersText()
        applyFilterAndSort()
    }

    private fun updateFiltersText() {
        val tags = activeTags.value
        filtersText.value = if (tags.isNotEmpty()) {
            applicationContext.resources.getQuantityString(
                com.xtrakick.app.R.plurals.tags,
                tags.size,
                tags.joinToString()
            )
        } else {
            null
        }
    }

    private fun applyFilterAndSort() {
        val deduped = visibleStreams()
        _uiState.value = _uiState.value.copy(
            items = deduped,
            showEmpty = deduped.isEmpty() && _uiState.value.hasLoadedOnce,
        )
    }

    private fun visibleStreams(): List<Stream> =
        allLoadedStreams.filterByTags(activeTags.value).distinctByStreamer().sortedForFollowedLive()

    private fun List<Stream>.filterByTags(tags: Set<String>): List<Stream> {
        if (tags.isEmpty()) return this
        fun String.compact() = replace(" ", "").replace("_", "").replace("-", "")

        val queries = tags.mapNotNull { tag ->
            val query = tag.trim().lowercase(Locale.ROOT)
            if (query.isEmpty()) null else query to query.compact()
        }
        return filter { stream ->
            val fields = buildList {
                stream.tags?.forEach { add(it.trim().lowercase(Locale.ROOT)) }
                stream.title?.let { add(it.trim().lowercase(Locale.ROOT)) }
                stream.gameName?.let { add(it.trim().lowercase(Locale.ROOT)) }
            }
            queries.all { (query, compact) ->
                fields.any { field ->
                    field.contains(query) || (compact.isNotEmpty() && field.compact().contains(compact))
                }
            }
        }
    }

    fun refresh(silent: Boolean = false, isPullToRefresh: Boolean = false) {
        val account = applicationContext.tokenPrefs().getString(AppConstants.KICK_USER_ID, null)
        if (account != loadedAccount) {
            loadedAccount = account
            refreshJob?.cancel()
            allLoadedStreams = emptyList()
            _uiState.value = FollowedStreamsUiState()
        }
        val now = System.currentTimeMillis()
        if (silent && refreshJob?.isActive == true) {
            // A hung first load must not starve unlock/pull retries forever.
            if (now - lastRefreshProgressAt < REFRESH_TIMEOUT_MS) {
                return
            }
            refreshJob?.cancel()
        }
        val generation = ++refreshGeneration
        lastRefreshProgressAt = now
        refreshJob?.cancel()

        // Stale-while-revalidate: seed even the first load from cache (up to a
        // day old) so unlock shows a list + top spinner instead of a stuck
        // full-screen spinner when the network is slow (screen-off launch).
        followedLiveStreamsRepository.cachedSnapshot(STALE_CACHE_MAX_AGE_MS)?.let { allLoadedStreams = it.items }
        val currentState = _uiState.value
        val currentItems = visibleStreams()

        val isInitial = !silent && currentItems.isEmpty() && !isPullToRefresh && !currentState.hasLoadedOnce
        val isRefreshing = !silent && (currentItems.isNotEmpty() || isPullToRefresh)

        _uiState.value = currentState.copy(
            items = currentItems,
            refreshFailed = false,
            isInitialLoading = isInitial,
            isRefreshing = isRefreshing,
            showEmpty = currentItems.isEmpty() && currentState.hasLoadedOnce,
            hasLoadedOnce = currentState.hasLoadedOnce || currentItems.isNotEmpty(),
        )

        refreshJob = viewModelScope.launch {
            val loadingTimeout = launch {
                delay(REFRESH_TIMEOUT_MS)
                if (refreshGeneration == generation) {
                    _uiState.value = _uiState.value.copy(isInitialLoading = false, isRefreshing = false)
                }
            }
            try {
                val result = followedLiveStreamsRepository.loadLiveFollowed(
                    forceRefresh = true,
                    allowPerChannelFallback = true,
                    onPartial = { items ->
                        lastRefreshProgressAt = System.currentTimeMillis()
                        if (items.isNotEmpty()) {
                            updateStateForGeneration(
                                generation, items, false, false, hasLoadedOnce = true,
                            )
                        }
                    },
                )
                if (!result.networkSucceeded) {
                    reportRefreshFailure(generation)
                    return@launch
                }
                val items = result.items
                lastRefreshedAt = System.currentTimeMillis()
                updateStateForGeneration(generation, items, false, false, hasLoadedOnce = true)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                reportRefreshFailure(generation)
            } finally {
                loadingTimeout.cancel()
                if (refreshGeneration == generation) {
                    refreshJob = null
                    val finalState = _uiState.value
                    if (finalState.isRefreshing || finalState.isInitialLoading) {
                        _uiState.value = finalState.copy(
                            isInitialLoading = false,
                            isRefreshing = false,
                            showEmpty = finalState.items.isEmpty() && finalState.hasLoadedOnce,
                            hasLoadedOnce = true,
                        )
                    }
                }
            }
        }
    }

    private fun reportRefreshFailure(generation: Long) {
        if (generation != refreshGeneration) return
        _uiState.value = _uiState.value.copy(
            refreshFailed = true,
            isInitialLoading = false,
            isRefreshing = false,
            hasLoadedOnce = true,
            showEmpty = _uiState.value.items.isEmpty(),
        )
    }

    private fun updateStateForGeneration(
        generation: Long,
        items: List<Stream>,
        isInitialLoading: Boolean,
        isRefreshing: Boolean,
        hasLoadedOnce: Boolean,
    ) {
        if (refreshGeneration != generation) return
        allLoadedStreams = items
        val deduped = visibleStreams()
        _uiState.value = _uiState.value.copy(
            items = deduped,
            isInitialLoading = isInitialLoading,
            isRefreshing = isRefreshing,
            showEmpty = deduped.isEmpty() && hasLoadedOnce,
            hasLoadedOnce = hasLoadedOnce,
        )
    }

    private fun List<Stream>.distinctByStreamer(): List<Stream> {
        return distinctBy { stream ->
            stream.channelLogin?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
                ?: stream.channelId?.trim()?.takeIf { it.isNotEmpty() }
                ?: stream.id?.trim()?.takeIf { it.isNotEmpty() }
                ?: stream.channelName?.trim()?.lowercase(Locale.ROOT)
        }
    }

    private fun List<Stream>.sortedForFollowedLive(): List<Stream> {
        val nameComparator = compareBy<Stream, String>(String.CASE_INSENSITIVE_ORDER) { it.channelName ?: it.channelLogin ?: "" }
        return when (sort.value) {
            FollowedStreamsSortDialog.SORT_VIEWERS_ASC -> sortedWith(
                compareBy<Stream> { it.viewerCount ?: 0 }.then(nameComparator)
            )
            FollowedStreamsSortDialog.SORT_RECENT -> sortedWith(
                compareByDescending<Stream> { it.startedAt ?: "" }.then(nameComparator)
            )
            else -> sortedWith(
                compareByDescending<Stream> { it.viewerCount ?: 0 }.then(nameComparator)
            )
        }
    }

    private fun normalizeSort(value: String?): String {
        return when (value) {
            FollowedStreamsSortDialog.SORT_VIEWERS_ASC,
            FollowedStreamsSortDialog.SORT_RECENT -> value
            else -> FollowedStreamsSortDialog.SORT_VIEWERS
        }
    }

    private fun buildSortText(value: String): CharSequence {
        return applicationContext.getString(
            com.xtrakick.app.R.string.sort_by,
            applicationContext.getString(
                when (normalizeSort(value)) {
                    FollowedStreamsSortDialog.SORT_VIEWERS_ASC -> com.xtrakick.app.R.string.viewers_low
                    FollowedStreamsSortDialog.SORT_RECENT -> com.xtrakick.app.R.string.recent
                    else -> com.xtrakick.app.R.string.viewers_high
                }
            )
        )
    }

}
