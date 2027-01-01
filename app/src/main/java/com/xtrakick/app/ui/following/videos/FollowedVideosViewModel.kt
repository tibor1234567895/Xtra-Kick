package com.xtrakick.app.ui.following.videos

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.LoadState
import androidx.paging.LoadStates
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.cachedIn
import com.xtrakick.app.R
import com.xtrakick.app.model.ui.Bookmark
import com.xtrakick.app.model.ui.Video
import com.xtrakick.app.repository.BookmarksRepository
import com.xtrakick.app.repository.FollowedVideosRepository
import com.xtrakick.app.repository.LocalFollowChannelRepository
import com.xtrakick.app.repository.PlayerRepository
import com.xtrakick.app.ui.common.cacheMediaImage
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.prefs
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
@OptIn(FlowPreview::class)
class FollowedVideosViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: FollowedVideosRepository,
    private val localFollows: LocalFollowChannelRepository,
    private val playerRepository: PlayerRepository,
    private val bookmarksRepository: BookmarksRepository,
) : ViewModel() {
    val positions = playerRepository.loadVideoPositions()
    val bookmarks = bookmarksRepository.loadBookmarksFlow()
    val partialFailure = MutableStateFlow(false)
    private val refreshGeneration = MutableStateFlow(0 to false)
    private val tabActivated = MutableStateFlow(false)
    private var followVersion = localFollows.changeVersion

    @OptIn(ExperimentalCoroutinesApi::class)
    val videos = combine(tabActivated, refreshGeneration) { activated, refresh -> refresh.takeIf { activated } }.flatMapLatest { refresh ->
        if (refresh == null) return@flatMapLatest emptyFlow()
        val (generation, forceRefresh) = refresh
        channelFlow {
            val loadingStates = LoadStates(
                refresh = LoadState.Loading,
                prepend = LoadState.NotLoading(endOfPaginationReached = true),
                append = LoadState.NotLoading(endOfPaginationReached = false),
            )
            if (generation == 0) {
                repository.cachedVideos().takeIf { it.isNotEmpty() }?.let {
                    send(PagingData.from(it.take(30), sourceLoadStates = loadingStates))
                }
            }
            val failureMessage = context.getString(R.string.videos_load_failed)
            val prefetch = repository.prefetchFollowedChannels(
                forceRefresh = forceRefresh,
                failureMessage = failureMessage,
                onProgress = { snapshot ->
                    send(PagingData.from(snapshot, sourceLoadStates = loadingStates))
                },
            )
            if (prefetch.ran) {
                partialFailure.value = prefetch.partialFailure
            }
            Pager(PagingConfig(pageSize = 30, initialLoadSize = 30, prefetchDistance = 3)) {
                repository.pagingSource(
                    forceRefresh = forceRefresh && !prefetch.ran,
                    onPartialFailure = { partialFailure.value = prefetch.partialFailure || it },
                    failureMessage = failureMessage,
                )
            }.flow.collect { send(it) }
        }
    }.cachedIn(viewModelScope)

    init {
        viewModelScope.launch {
            localFollows.followsChanged.debounce(500L).collect { refreshIfFollowsChanged() }
        }
    }

    fun refresh(forceRefresh: Boolean = true) {
        followVersion = localFollows.changeVersion
        partialFailure.value = false
        refreshGeneration.value = (refreshGeneration.value.first + 1) to forceRefresh
    }

    fun refreshIfFollowsChanged() {
        if (followVersion != localFollows.changeVersion) refresh(forceRefresh = false)
    }

    fun activateTab() {
        tabActivated.value = true
    }

    fun saveBookmark(video: Video) {
        val id = video.id ?: return
        viewModelScope.launch {
            val existing = bookmarksRepository.getBookmarkByVideoId(id)
            if (existing != null) {
                bookmarksRepository.deleteBookmark(existing)
            } else {
                val networkLibrary = context.prefs().getString(AppConstants.NETWORK_LIBRARY, "OkHttp")
                val thumbnail = cacheMediaImage(context.filesDir.path, "thumbnails", id, video.thumbnail) { url, output ->
                    playerRepository.downloadTo(networkLibrary, url, output)
                }
                val logo = cacheMediaImage(context.filesDir.path, "profile_pics", video.channelId, video.channelLogo) { url, output ->
                    playerRepository.downloadTo(networkLibrary, url, output)
                }
                bookmarksRepository.saveBookmark(Bookmark(
                    videoId = id, userId = video.channelId, userLogin = video.channelLogin,
                    userName = video.channelName, userLogo = logo, gameId = video.gameId,
                    gameSlug = video.gameSlug, gameName = video.gameName, title = video.title,
                    createdAt = video.uploadDate, thumbnail = thumbnail, type = video.type,
                    duration = video.duration, animatedPreviewURL = video.animatedPreviewURL,
                ))
            }
        }
    }
}
