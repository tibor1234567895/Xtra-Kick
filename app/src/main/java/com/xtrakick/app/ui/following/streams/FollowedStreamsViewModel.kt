package com.xtrakick.app.ui.following.streams

import android.content.Context
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.xtrakick.app.model.ui.SortChannel
import com.xtrakick.app.model.ui.Stream
import com.xtrakick.app.repository.FollowedLiveStreamsRepository
import com.xtrakick.app.repository.LocalFollowChannelRepository
import com.xtrakick.app.repository.SortChannelRepository
import com.xtrakick.app.util.AppConstants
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
    internal val localFollowsChannel: LocalFollowChannelRepository,
    internal val followedLiveStreamsRepository: FollowedLiveStreamsRepository,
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
    private var requestedFollowVersion = -1L
    private var showPartialResults = false
    private var pullInProgress = false
    internal var lastRefreshedAt = 0L
    private var lastRefreshProgressAt = 0L

    companion object {
        // Bound loading indicators while large follow lists continue loading in batches.
        private const val REFRESH_TIMEOUT_MS = 30_000L
    }

    private fun currentAccount(): String? =
        applicationContext.tokenPrefs().getString(AppConstants.KICK_USER_ID, null)

    internal fun hasAccountChanged(): Boolean = currentAccount() != loadedAccount

    fun maybeRefreshIfStale(minAgeMs: Long = 30_000L, silent: Boolean = true): Boolean {
        val accountChanged = currentAccount() != loadedAccount
        val now = System.currentTimeMillis()
        val age = now - lastRefreshedAt
        val expired = allLoadedStreams.isNotEmpty() && age !in 0..FollowedLiveStreamsRepository.CACHE_TTL_MS
        if (expired && !accountChanged) {
            allLoadedStreams = emptyList()
            val pulling = pullInProgress && _uiState.value.isRefreshing
            _uiState.value = FollowedStreamsUiState(isInitialLoading = !pulling, isRefreshing = pulling)
            if (refreshJob?.isActive == true && remainingRefreshTimeMs() > 0) {
                showPartialResults = !pulling
                return true
            }
        }
        val due = if (refreshJob?.isActive == true) remainingRefreshTimeMs() <= 0 else age !in 0 until minAgeMs
        if (!expired && !accountChanged && !due) return false
        refresh(silent = silent)
        return true
    }

    init {
        viewModelScope.launch {
            localFollowsChannel.followsChanged
                .debounce(500L)
                .collect {
                    if (requestedFollowVersion == localFollowsChannel.changeVersion && loadedAccount == currentAccount()) return@collect
                    val pulling = pullInProgress && _uiState.value.isRefreshing
                    refresh(silent = !pulling, isPullToRefresh = pulling, forceRestart = true)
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
        val accountChanged = currentAccount() != loadedAccount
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

    fun refresh(silent: Boolean = false, isPullToRefresh: Boolean = false, forceRestart: Boolean = false) {
        val account = currentAccount()
        val accountChanged = account != loadedAccount
        val canCoalesce = silent && !forceRestart && !accountChanged
        if (canCoalesce && refreshJob?.isActive == true && remainingRefreshTimeMs() > 0) return
        val generation = ++refreshGeneration
        if (accountChanged) {
            loadedAccount = account
            lastRefreshedAt = 0L
            allLoadedStreams = emptyList()
            _uiState.value = FollowedStreamsUiState()
        }
        requestedFollowVersion = localFollowsChannel.changeVersion
        pullInProgress = isPullToRefresh
        lastRefreshProgressAt = SystemClock.elapsedRealtime()
        refreshJob?.cancel()

        val currentState = _uiState.value
        // A refresh can already have shown newer partial results than the saved snapshot.
        if (!currentState.hasLoadedOnce) {
            followedLiveStreamsRepository.freshSnapshot(requireComplete = true)?.let {
                allLoadedStreams = it.items
                lastRefreshedAt = it.cachedAt
            }
        }
        val currentItems = if (currentState.hasLoadedOnce) currentState.items else visibleStreams()
        showPartialResults = !isPullToRefresh && allLoadedStreams.isEmpty()

        val awaitingResult = allLoadedStreams.isEmpty() && (!currentState.hasLoadedOnce || currentState.refreshFailed)
        val isInitial = awaitingResult && !isPullToRefresh
        val isRefreshing = !silent && (!awaitingResult || isPullToRefresh)

        _uiState.value = currentState.copy(
            items = currentItems,
            refreshFailed = false,
            isInitialLoading = isInitial,
            isRefreshing = isRefreshing,
            showEmpty = currentItems.isEmpty() && !awaitingResult,
            hasLoadedOnce = !awaitingResult,
        )

        refreshJob = viewModelScope.launch {
            val loadingTimeout = launch { monitorRefresh(generation) }
            try {
                val result = followedLiveStreamsRepository.loadLiveFollowed(
                    forceRefresh = true,
                    allowPerChannelFallback = true,
                    onPartial = { items ->
                        updateStateForGeneration(generation, items, partial = true)
                    },
                )
                finishRefresh(generation, result)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                reportRefreshFailure(generation)
            } finally {
                loadingTimeout.cancel()
                if (refreshGeneration == generation) {
                    pullInProgress = false
                    refreshJob = null
                    if (loadedAccount != currentAccount()) {
                        refresh()
                    } else {
                        val finalState = _uiState.value
                        if (finalState.isRefreshing || finalState.isInitialLoading) {
                            _uiState.value = finalState.copy(
                                isInitialLoading = false,
                                isRefreshing = false,
                                showEmpty = finalState.items.isEmpty(),
                                hasLoadedOnce = true,
                            )
                        }
                    }
                }
            }
        }
    }

    private fun remainingRefreshTimeMs() = REFRESH_TIMEOUT_MS - (SystemClock.elapsedRealtime() - lastRefreshProgressAt)

    private suspend fun monitorRefresh(generation: Long) {
        while (refreshGeneration == generation) {
            val state = _uiState.value
            val remaining = remainingRefreshTimeMs()
            if (remaining <= 0L) {
                if (!state.hasLoadedOnce || state.isRefreshing) reportRefreshFailure(generation)
                delay(REFRESH_TIMEOUT_MS)
            } else {
                delay(remaining)
            }
        }
    }

    internal fun finishRefresh(generation: Long, result: FollowedLiveStreamsRepository.LoadResult) {
        if (generation != refreshGeneration || loadedAccount != currentAccount()) return
        if (result.networkSucceeded || result.hasPartialResults) {
            updateStateForGeneration(generation, result.items, partial = false, failed = !result.networkSucceeded)
        } else {
            reportRefreshFailure(generation)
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

    internal fun updateStateForGeneration(
        generation: Long,
        items: List<Stream>,
        partial: Boolean,
        failed: Boolean = false,
    ) {
        if (refreshGeneration != generation) return
        lastRefreshProgressAt = SystemClock.elapsedRealtime()
        // Every batch counts as progress, but only an empty initial load renders batches.
        if (partial && (!showPartialResults || items.isEmpty())) return
        lastRefreshedAt = System.currentTimeMillis()
        // The repository also publishes the final list through its partial callback.
        val deduped = if (items === allLoadedStreams) _uiState.value.items else {
            allLoadedStreams = items
            visibleStreams()
        }
        _uiState.value = _uiState.value.copy(
            items = deduped,
            refreshFailed = failed,
            isInitialLoading = false,
            isRefreshing = false,
            showEmpty = deduped.isEmpty(),
            hasLoadedOnce = true,
        )
    }

    private fun List<Stream>.distinctByStreamer(): List<Stream> = distinctBy { stream ->
        stream.channelLogin?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
            ?: stream.channelId?.trim()?.takeIf { it.isNotEmpty() }
            ?: stream.id?.trim()?.takeIf { it.isNotEmpty() }
            ?: stream.channelName?.trim()?.lowercase(Locale.ROOT)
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
