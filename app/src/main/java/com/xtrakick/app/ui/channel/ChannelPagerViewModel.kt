package com.xtrakick.app.ui.channel

import android.net.http.HttpEngine
import com.xtrakick.app.util.NetworkUtils
import androidx.core.content.edit
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.xtrakick.app.R
import com.xtrakick.app.model.ShownNotification
import com.xtrakick.app.model.ui.LocalFollowChannel
import com.xtrakick.app.model.ui.Stream
import com.xtrakick.app.model.ui.User
import com.xtrakick.app.repository.BookmarksRepository
import com.xtrakick.app.repository.KickPublicApiRepository
import com.xtrakick.app.repository.KickRepository
import com.xtrakick.app.repository.KickFollowActions
import com.xtrakick.app.repository.LocalFollowChannelRepository
import com.xtrakick.app.repository.NotificationUsersRepository
import com.xtrakick.app.repository.OfflineRepository
import com.xtrakick.app.repository.ShownNotificationsRepository
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.KickApiHelper
import com.xtrakick.app.util.prefs
import android.content.Context
import android.util.Log
import dagger.Lazy
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.chromium.net.CronetEngine
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ExecutorService
import javax.inject.Inject

@HiltViewModel
class ChannelPagerViewModel @Inject constructor(
    private val localFollowsChannel: LocalFollowChannelRepository,
    private val offlineRepository: OfflineRepository,
    private val bookmarksRepository: BookmarksRepository,
    private val shownNotificationsRepository: ShownNotificationsRepository,
    private val notificationUsersRepository: NotificationUsersRepository,
    private val kickPublicApiRepository: KickPublicApiRepository,
    private val kickRepository: KickRepository,
    private val httpEngine: Lazy<HttpEngine>?,
    private val cronetEngine: Lazy<CronetEngine>?,
    private val cronetExecutor: ExecutorService,
    private val okHttpClient: OkHttpClient,
    // Injected rather than passed in from the Fragment: enableNotifications runs in
    // viewModelScope, so holding a caller-supplied Activity Context would leak it across
    // configuration change.
    @param:ApplicationContext private val applicationContext: Context,
    savedStateHandle: SavedStateHandle,
    private val followActions: KickFollowActions,
) : ViewModel() {

    val integrity = MutableStateFlow<String?>(null)

    private val args = ChannelPagerFragmentArgs.fromSavedStateHandle(savedStateHandle)
    private val _notificationsEnabled = MutableStateFlow(false)
    val notificationsEnabled: StateFlow<Boolean> = _notificationsEnabled

    // Single canonical poll key for the notifications table. Channel page and player both
    // derive it the same way, so a row written on one screen is visible on the other.
    private fun canonicalKey(channelId: String?, channelLogin: String?): String? =
        (channelId ?: channelLogin)?.trim()?.takeIf { it.isNotBlank() }

    private fun allCandidateKeys(vararg extraKeys: String?): List<String> = listOfNotNull(
        args.channelId,
        args.channelLogin,
        _stream.value?.channelId,
        _stream.value?.channelLogin,
        _stream.value?.user?.channelId,
        _stream.value?.user?.channelLogin,
        _user.value?.channelId,
        _user.value?.channelLogin,
        *extraKeys
    ).map { it.trim() }.filter { it.isNotBlank() }.distinct()

    val notifications = MutableStateFlow<Pair<Boolean, String?>?>(null)
    private val _isFollowing = MutableStateFlow<Boolean?>(null)
    val isFollowing: StateFlow<Boolean?> = _isFollowing
    val follow = MutableStateFlow<Pair<Boolean, Int?>?>(null)
    private val _followSyncing = MutableStateFlow(false)
    val followSyncing: StateFlow<Boolean> = _followSyncing
    private var followAction: Job? = null
    init {
        args.channelLogin?.let { login ->
            viewModelScope.launch {
                localFollowsChannel.observeFollowing(login).collect { following ->
                    _isFollowing.value = following
                }
            }
            viewModelScope.launch {
                localFollowsChannel.observeKickFollowPending(login).collect { syncing ->
                    _followSyncing.value = syncing
                }
            }
        }
    }
    private var updatedLocalUser = false

    private val _fallbackCreatedAt = MutableStateFlow<String?>(null)
    val fallbackCreatedAt: StateFlow<String?> = _fallbackCreatedAt
    private var creationDateLookup: Job? = null

    private fun loadFallbackCreationDate(createdAt: String?) {
        val login = args.channelLogin?.takeIf { it.isNotBlank() } ?: return
        if (createdAt != null || _fallbackCreatedAt.value != null || creationDateLookup?.isActive == true) return
        creationDateLookup = viewModelScope.launch {
            _fallbackCreatedAt.value = kickRepository.getUserCardDetails(login, login).createdAt
        }
    }

    private val _stream = MutableStateFlow<Stream?>(null)
    val stream: StateFlow<Stream?> = _stream
    private val _user = MutableStateFlow<User?>(null)
    val user: StateFlow<User?> = _user

    fun loadStream(networkLibrary: String?, kickWebHeaders: Map<String, String>, kickPublicApiHeaders: Map<String, String>, enableIntegrity: Boolean) {
        if (_stream.value == null) {
            viewModelScope.launch {
                val loadedStream = if (!args.channelLogin.isNullOrBlank()) {
                    try {
                        val channelLogin = requireNotNull(args.channelLogin)
                        val channel = kickRepository.getChannel(channelLogin)
                        val stream = kickRepository.toStream(channel)
                        var lastBroadcast = stream.startedAt
                            ?: channel.previousLivestreams?.firstOrNull()?.createdAt?.let { kickRepository.normalizeDate(it) }
                        if (lastBroadcast == null && channel.livestream == null) {
                            lastBroadcast = try {
                                kickRepository.getChannelVideosPage(
                                    channelSlug = channelLogin,
                                    channelId = channel.id?.toString(),
                                    limit = 30,
                                    enrichThumbnails = false,
                                )?.videos?.firstOrNull()?.uploadDate
                            } catch (_: Exception) {
                                null
                            }
                        }
                        Stream(
                            id = stream.id,
                            source = stream.source,
                            channelId = stream.channelId,
                            channelLogin = stream.channelLogin,
                            channelName = stream.channelName,
                            gameId = stream.gameId,
                            gameSlug = stream.gameSlug,
                            gameName = stream.gameName,
                            title = stream.title,
                            viewerCount = stream.viewerCount,
                            startedAt = stream.startedAt,
                            thumbnailUrl = stream.thumbnailUrl,
                            profileImageUrl = stream.profileImageUrl,
                            tags = stream.tags,
                            user = User(
                                channelId = channel.id?.toString(),
                                channelLogin = channel.slug,
                                channelName = channel.user?.username,
                                profileImageUrl = channel.user?.profileImage,
                                followersCount = channel.followersCount,
                                bannerImageURL = channel.bannerUrl,
                                createdAt = kickRepository.normalizeDate(channel.user?.createdAt),
                                lastBroadcast = lastBroadcast,
                                isLive = channel.livestream != null,
                            )
                        )
                    } catch (_: Exception) {
                        null
                    }
                } else {
                    null
                }
                _stream.value = loadedStream
                if (loadedStream != null) {
                    loadedStream.user?.let { loadFallbackCreationDate(it.createdAt) }
                    val candidateKeys = allCandidateKeys(
                        loadedStream.channelId,
                        loadedStream.channelLogin,
                        loadedStream.user?.channelId,
                        loadedStream.user?.channelLogin
                    )
                    val _ = runCatching {
                        _notificationsEnabled.value = notificationUsersRepository.isNotificationEnabled(candidateKeys)
                    }
                }
            }
        }
    }

    fun loadUser(networkLibrary: String?, kickPublicApiHeaders: Map<String, String>) {
        if (_user.value == null) {
            viewModelScope.launch {
                val loadedUser = if (!args.channelLogin.isNullOrBlank()) {
                    try {
                        val channelLogin = requireNotNull(args.channelLogin)
                        val baseUser = kickRepository.getChannel(channelLogin).let { channel ->
                            kickRepository.toUser(channel, kickRepository.normalizeDate(channel.user?.createdAt))
                        }
                        if (baseUser.lastBroadcast == null) {
                            val resolvedLastBroadcast = _stream.value?.user?.lastBroadcast
                                ?: try {
                                    kickRepository.getChannelVideosPage(
                                        channelSlug = channelLogin,
                                        channelId = baseUser.channelId,
                                        limit = 30,
                                        enrichThumbnails = false,
                                    )?.videos?.firstOrNull()?.uploadDate
                                } catch (_: Exception) {
                                    null
                                }
                            if (resolvedLastBroadcast != null) {
                                baseUser.lastBroadcast = resolvedLastBroadcast
                            }
                        }
                        baseUser
                    } catch (_: Exception) {
                        null
                    }
                } else {
                    if (kickPublicApiHeaders.isNotEmpty()) {
                        try {
                            kickPublicApiRepository.getUsers(
                                networkLibrary = networkLibrary,
                                headers = kickPublicApiHeaders,
                                ids = args.channelId?.let { listOf(it) },
                                logins = if (args.channelId.isNullOrBlank()) args.channelLogin?.let { listOf(it) } else null
                            ).data.firstOrNull()?.let {
                                User(
                                    channelId = it.channelId,
                                    channelLogin = it.channelLogin,
                                    channelName = it.channelName,
                                    type = it.type,
                                    broadcasterType = it.broadcasterType,
                                    profileImageUrl = it.profileImageUrl,
                                    createdAt = it.createdAt,
                                )
                            }
                        } catch (_: Exception) {
                            null
                        }
                    } else null
                }
                _user.value = loadedUser
                if (loadedUser != null) {
                    loadFallbackCreationDate(loadedUser.createdAt)
                    val candidateKeys = allCandidateKeys(loadedUser.channelId, loadedUser.channelLogin)
                    val _ = runCatching {
                        _notificationsEnabled.value = notificationUsersRepository.isNotificationEnabled(candidateKeys)
                    }
                }
            }
        }
    }

    fun retry(networkLibrary: String?, kickWebHeaders: Map<String, String>, kickPublicApiHeaders: Map<String, String>, enableIntegrity: Boolean) {
        if (_stream.value == null) {
            loadStream(networkLibrary, kickWebHeaders, kickPublicApiHeaders, enableIntegrity)
        } else {
            if (_stream.value?.user == null && _user.value == null) {
                loadUser(networkLibrary, kickPublicApiHeaders)
            }
        }
    }

    fun enableNotifications(userId: String?, channelId: String?, channelLogin: String?, setting: Int, notificationsEnabled: Boolean, networkLibrary: String?, kickWebHeaders: Map<String, String>, enableIntegrity: Boolean) {
        viewModelScope.launch {
            val candidateKeys = allCandidateKeys(channelId, channelLogin)
            if (candidateKeys.isEmpty()) return@launch
            try {
                val slug = channelLogin ?: args.channelLogin
                val name = _user.value?.channelName ?: _stream.value?.user?.channelName ?: args.channelName ?: slug
                val logo = _user.value?.profileImageUrl ?: _stream.value?.channelLogo ?: args.channelLogo
                val key = notificationUsersRepository.enableNotificationsForChannel(
                    candidateKeys = candidateKeys,
                    preferredLogin = slug,
                    preferredName = name,
                    preferredLogoUrl = logo,
                    syncFcm = false,
                )
                if (key != null) {
                    if (!notificationsEnabled) {
                        applicationContext.prefs().edit { putBoolean(AppConstants.LIVE_NOTIFICATIONS_ENABLED, true) }
                    }
                    notificationUsersRepository.syncFcmSubscriptions()
                }
                _notificationsEnabled.value = true
                notifications.value = Pair(true, null)
                if (key != null && slug != null) {
                    notificationUsersRepository.saveChannelMetadata(key, slug, name, logo)
                    localFollowsChannel.getFollow(key, slug)?.let { follow ->
                        if (follow.userId.isNullOrBlank()) {
                            follow.userId = key
                            localFollowsChannel.updateFollow(follow)
                        }
                    }
                }
                if (notificationsEnabled && key != null) {
                    _stream.value?.startedAt.takeUnless { it.isNullOrBlank() }?.let { KickApiHelper.parseIso8601DateUTC(it) }?.let {
                        shownNotificationsRepository.saveList(listOf(ShownNotification(key, it)))
                    }
                }
                if (notificationsEnabled) {
                    // Kept separate from the enclosing catch so a notification failure is
                    // visible rather than being folded into the follow-toggle error path.
                    runCatching {
                        val newStreams = shownNotificationsRepository.getNewKickStreams(notificationUsersRepository)
                        if (newStreams.isNotEmpty()) {
                            shownNotificationsRepository.showLiveNotifications(applicationContext, newStreams)
                        }
                    }.onFailure {
                        Log.e(TAG, "failed to post live notifications after enabling", it)
                    }
                }
            } catch (e: Exception) {
                // Never swallow silently: an empty catch here left _notificationsEnabled
                // stale and the bell unresponsive (issues #44/#58).
                Log.e(TAG, "enableNotifications failed", e)
                notifications.value = Pair(false, e.message)
            }
        }
    }

    fun disableNotifications(userId: String?, channelId: String?, channelLogin: String?, setting: Int, networkLibrary: String?, kickWebHeaders: Map<String, String>, enableIntegrity: Boolean) {
        viewModelScope.launch {
            val candidateKeys = allCandidateKeys(channelId, channelLogin)
            if (candidateKeys.isEmpty()) return@launch
            try {
                notificationUsersRepository.disableNotificationsForChannel(candidateKeys)
                _notificationsEnabled.value = false
                notifications.value = Pair(false, null)
            } catch (e: Exception) {
                Log.e(TAG, "disableNotifications failed", e)
                notifications.value = Pair(false, e.message)
            }
        }
    }

    fun updateNotifications(networkLibrary: String?, kickWebHeaders: Map<String, String>, kickPublicApiHeaders: Map<String, String>) {
        viewModelScope.launch {
            shownNotificationsRepository.getNewKickStreams(notificationUsersRepository, markSeenOnly = true)
        }
    }

    fun isFollowingChannel(userId: String?, channelId: String?, channelLogin: String?, setting: Int, networkLibrary: String?, kickWebHeaders: Map<String, String>, kickPublicApiHeaders: Map<String, String>) {
        viewModelScope.launch {
            val candidateKeys = allCandidateKeys(channelId, channelLogin)
            if (candidateKeys.isEmpty()) {
                _notificationsEnabled.value = false
                return@launch
            }
            try {
                if (_isFollowing.value == null) {
                    _isFollowing.value = localFollowsChannel.getFollow(channelId ?: args.channelId, channelLogin ?: args.channelLogin) != null
                }
                // The heart also counts a Kick-account-only follow (made on another
                // device or before a local clear): local says no -> ask Kick.
                val login = channelLogin ?: args.channelLogin
                if (_isFollowing.value != true && !login.isNullOrBlank() && kickRepository.hasKickAccountFollowCapability()) {
                    val item = LocalFollowChannel(canonicalKey(channelId, channelLogin), login, args.channelName, args.channelLogo)
                    followActions.refreshFollowState(item)
                    _isFollowing.value = localFollowsChannel.getFollow(item.userId, login) != null
                }
                _notificationsEnabled.value = notificationUsersRepository.isNotificationEnabled(candidateKeys)
            } catch (e: Exception) {
                Log.e(TAG, "isFollowingChannel failed", e)
                _notificationsEnabled.value = false
            }
        }
    }

    fun saveFollowChannel(userId: String?, channelId: String?, channelLogin: String?, channelName: String?, setting: Int, notificationsEnabled: Boolean, networkLibrary: String?, kickWebHeaders: Map<String, String>, enableIntegrity: Boolean, kickFollow: Boolean = true) {
        if (followAction?.isActive == true) return
        followAction = viewModelScope.launch {
            try {
                val candidateKeys = allCandidateKeys(channelId, channelLogin)
                val followId = canonicalKey(channelId, channelLogin) ?: candidateKeys.firstOrNull()
                if (followId != null) {
                    val mask = if (kickFollow) {
                        AppConstants.FOLLOW_SOURCE_MASK_KICK
                    } else {
                        AppConstants.FOLLOW_SOURCE_MASK_LOCAL
                    }
                    val effectiveLogin = channelLogin ?: args.channelLogin
                    val logo = _user.value?.profileImageUrl
                        ?: _stream.value?.channelLogo
                        ?: _stream.value?.user?.profileImageUrl
                        ?: args.channelLogo
                    followActions.follow(LocalFollowChannel(followId, effectiveLogin, channelName, logo, mask), kickFollow)
                    _isFollowing.value = localFollowsChannel.getFollow(followId, effectiveLogin) != null
                    follow.value = Pair(true, null)
                    // Following never touches notifications — the bell button is the only
                    // thing that arms them.
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "saveFollowChannel failed", e)
                follow.value = Pair(false, R.string.kick_follow_update_failed)
            }
        }
    }

    fun deleteFollowChannel(userId: String?, channelId: String?, channelLogin: String?, setting: Int, networkLibrary: String?, kickWebHeaders: Map<String, String>, enableIntegrity: Boolean, kickFollow: Boolean = true) {
        if (followAction?.isActive == true) return
        followAction = viewModelScope.launch {
            try {
                val candidateKeys = allCandidateKeys(channelId, channelLogin)
                val item = LocalFollowChannel(channelId ?: args.channelId, channelLogin ?: args.channelLogin, args.channelName, args.channelLogo)
                val queued = followActions.unfollow(item, kickFollow)
                _isFollowing.value = localFollowsChannel.getFollow(item.userId, item.userLogin) != null
                follow.value = Pair(false, null)
                if (!queued) notificationUsersRepository.disableNotificationsForChannel(candidateKeys)
                _notificationsEnabled.value = false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "deleteFollowChannel failed", e)
                follow.value = Pair(false, R.string.kick_follow_update_failed)
            }
        }
    }

    fun updateLocalUser(networkLibrary: String?, filesDir: String, user: User) {
        if (!updatedLocalUser) {
            updatedLocalUser = true
            user.channelId.takeIf { !it.isNullOrBlank() }?.let { userId ->
                viewModelScope.launch {
                    localFollowsChannel.getFollow(userId, user.channelLogin)?.let { existing ->
                        val nextLogin = user.channelLogin?.takeIf { it.isNotBlank() } ?: existing.userLogin
                        val nextName = user.channelName?.takeIf { it.isNotBlank() } ?: existing.userName
                        val nextLogo = user.profileImageUrl?.takeIf { it.isNotBlank() } ?: existing.channelLogo
                        val changed = existing.userId != userId ||
                            existing.userLogin != nextLogin ||
                            existing.userName != nextName ||
                            existing.channelLogo != nextLogo
                        if (changed) {
                            localFollowsChannel.updateFollow(existing.apply {
                                this.userId = userId
                                userLogin = nextLogin
                                userName = nextName
                                channelLogo = nextLogo
                            })
                        }
                    }
                    val offlineVideos = offlineRepository.getVideosByUserId(userId)
                    val bookmarks = bookmarksRepository.getBookmarksByUserId(userId)
                    if (offlineVideos.isEmpty() && bookmarks.isEmpty()) return@launch
                    val downloadedLogo = user.channelLogo.takeIf { !it.isNullOrBlank() }?.let { logoUrl ->
                        withContext(Dispatchers.IO) {
                            try {
                                val (status, bytes) = NetworkUtils.fetchBytesRaw(
                                    httpEngine = httpEngine,
                                    cronetEngine = cronetEngine,
                                    executor = cronetExecutor,
                                    okHttp = okHttpClient,
                                    networkLibrary = networkLibrary,
                                    url = logoUrl,
                                )
                                if (status in 200..299 && bytes.isNotEmpty()) {
                                    val dir = File(filesDir, "profile_pics").apply { mkdirs() }
                                    val file = File(dir, userId)
                                    FileOutputStream(file).use { outputStream ->
                                        outputStream.write(bytes)
                                    }
                                    file.path
                                } else {
                                    null
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                null
                            }
                        }
                    }
                    offlineVideos.forEach {
                        offlineRepository.updateChannelMetadata(it.apply {
                            channelLogin = user.channelLogin
                            channelName = user.channelName
                            if (downloadedLogo != null) channelLogo = downloadedLogo
                        })
                    }
                    bookmarks.forEach {
                        bookmarksRepository.updateBookmark(it.apply {
                            userLogin = user.channelLogin
                            userName = user.channelName
                            if (downloadedLogo != null) userLogo = downloadedLogo
                        })
                    }
                }
            }
        }
    }

    private companion object {
        private const val TAG = "ChannelPagerViewModel"
    }
}
