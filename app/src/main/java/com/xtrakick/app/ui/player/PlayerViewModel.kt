package com.xtrakick.app.ui.player

import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.xtrakick.app.R
import com.xtrakick.app.model.VideoPosition
import com.xtrakick.app.model.ui.Bookmark
import com.xtrakick.app.model.ui.LocalFollowChannel
import com.xtrakick.app.model.ui.Stream
import com.xtrakick.app.model.ui.User
import com.xtrakick.app.model.ui.Video
import com.xtrakick.app.repository.BookmarksRepository
import com.xtrakick.app.repository.KickPublicApiRepository
import com.xtrakick.app.repository.KickRepository
import com.xtrakick.app.repository.LocalFollowChannelRepository
import com.xtrakick.app.repository.NotificationUsersRepository
import com.xtrakick.app.repository.OfflineRepository
import com.xtrakick.app.repository.PlayerRepository
import com.xtrakick.app.ui.common.cacheMediaImage
import com.xtrakick.app.repository.ShownNotificationsRepository
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.DiagnosticLogger
import com.xtrakick.app.util.KickApiHelper
import com.xtrakick.app.util.KickClipApi
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

private const val KICK_STREAM_REFRESH_RETRY_COOLDOWN_MS = 60_000L

@HiltViewModel
class PlayerViewModel @Inject constructor(
    private val kickPublicApiRepository: KickPublicApiRepository,
    private val kickRepository: KickRepository,
    private val localFollowsChannel: LocalFollowChannelRepository,
    private val shownNotificationsRepository: ShownNotificationsRepository,
    private val notificationUsersRepository: NotificationUsersRepository,
    private val playerRepository: PlayerRepository,
    private val bookmarksRepository: BookmarksRepository,
    private val offlineRepository: OfflineRepository,
    private val positionWriter: PlaybackPositionWriter,
) : ViewModel() {

    val integrity = MutableStateFlow<String?>(null)

    val streamResult = MutableStateFlow<KickRepository.LivePlaybackSource?>(null)
    val streamError = MutableStateFlow<Int?>(null)
    val stream = MutableStateFlow<Stream?>(null)
    private var streamJob: Job? = null
    val viewerCountUpdate = MutableStateFlow<Int?>(null)
    private var viewerCountJob: Job? = null
    private var viewerCountLogin: String? = null
    private var lastViewerCountAt = 0L
    var useCustomProxy = false

    val videoResult = MutableStateFlow<String?>(null)
    val videoError = MutableStateFlow<Int?>(null)
    val videoUploadDate = MutableStateFlow<String?>(null)
    var backupQualities: List<String>? = null
    var playbackPosition: Long? = null
    var pendingVideoSeek = false
    val savedPosition = MutableStateFlow<Long?>(null)
    val isBookmarked = MutableStateFlow<Boolean?>(null)
    var shouldRetry = true
    private var lastKickStreamRefreshRetryAtMs = 0L

    val clipUrls = MutableStateFlow<Map<Pair<String, String?>, String>?>(null)

    val savedOfflineVideoPosition = MutableStateFlow<Long?>(null)
    val resolvedChannelLogo = MutableStateFlow<String?>(null)

    fun resolveChannelLogo(channelLogin: String?, channelId: String?) {
        val slug = channelLogin?.trim()?.takeIf { it.isNotBlank() }
        val id = channelId?.trim()?.takeIf { it.isNotBlank() }
        val lookupKey = slug ?: id ?: return
        val cachedLogo = (slug?.let(kickRepository::getCachedChannel) ?: id?.let(kickRepository::getCachedChannel))
            ?.user?.profileImage
            ?.takeIf { it.isNotBlank() && !KickApiHelper.isDefaultProfilePicture(it) }
        if (cachedLogo != null) {
            resolvedChannelLogo.value = KickApiHelper.getTemplateUrl(cachedLogo, "profileimage")
            return
        }
        viewModelScope.launch {
            val fetchedLogo = runCatching {
                kickRepository.getChannel(lookupKey, prefetchBadgeCatalog = false).user?.profileImage
            }.getOrElse { if (it is CancellationException) throw it else null }
                ?.takeIf { it.isNotBlank() && !KickApiHelper.isDefaultProfilePicture(it) }
            if (fetchedLogo != null) {
                resolvedChannelLogo.value = KickApiHelper.getTemplateUrl(fetchedLogo, "profileimage")
            }
        }
    }

    fun shouldRetryKickStreamWithFreshUrl(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastKickStreamRefreshRetryAtMs < KICK_STREAM_REFRESH_RETRY_COOLDOWN_MS) {
            return false
        }
        lastKickStreamRefreshRetryAtMs = now
        return true
    }

    fun hasKickClipCapability(): Boolean = kickRepository.hasKickClipCapability()

    var currentVideoVodId: String? = null
    var liveStreamUrl: String? = null
    var isLiveRewound: Boolean = false

    suspend fun getLiveVodInfo(channelSlug: String, livestreamId: String?, startedAt: String?, includeDuration: Boolean = false): KickRepository.LiveVodInfo? =
        kickRepository.getLiveVodInfo(channelSlug, livestreamId, startedAt, includeDuration)

    suspend fun getLivestreamVodId(channelLogin: String): String? =
        kickRepository.getLivestreamVodId(channelLogin)

    suspend fun resolveVodId(channelLogin: String?, videoId: String?, videoUuid: String?): String? = withContext(Dispatchers.IO) {
        currentVideoVodId?.takeIf { it.isNotBlank() }?.let { return@withContext it }
        val resolved = kickRepository.getVodIngestionId(
            videoUuid = videoUuid,
            videoId = videoId,
            channelLogin = channelLogin,
        )
        resolved?.takeIf { it.isNotBlank() }?.also { currentVideoVodId = it }
    }

    suspend fun initiateKickClip(videoId: String, positionSeconds: Long? = null): KickClipApi.TemporaryClip =
        kickRepository.initiateKickClip(videoId, positionSeconds)

    suspend fun finalizeKickClip(
        clipId: String,
        title: String?,
        startSeconds: Int,
        durationSeconds: Int,
        channelLogin: String? = null,
    ): KickClipApi.FinalizedClip =
        kickRepository.finalizeKickClip(clipId, title, startSeconds, durationSeconds, channelLogin)

    var qualities: Map<String, Pair<String, String?>> = emptyMap()
    var quality: String? = null
    var previousQuality: String? = null
    var playlistUrl: Uri? = null
    var updateQualities = false
    var started = false
    var restoreQuality = false
    var resume = false
    val loaded = MutableStateFlow(false)
    private val _isFollowing = MutableStateFlow<Boolean?>(null)
    val isFollowing: StateFlow<Boolean?> = _isFollowing
    val followsChanged = localFollowsChannel.followsChanged
    val follow = MutableStateFlow<Pair<Boolean, String?>?>(null)
    private var loadStreamJob: Job? = null

    fun loadStreamResult(
        channelLogin: String,
        forceRefresh: Boolean = false,
        stalePlaybackUrl: String? = null,
        forceRefreshRetryAttempted: Boolean = false,
        expectedLivestreamId: String? = null,
        expectedStartedAt: String? = null,
    ) {
        if (!forceRefresh && loadStreamJob?.isActive == true) {
            return
        }
        if (forceRefresh || streamResult.value == null) {
            loadStreamJob?.cancel()
            streamError.value = null
            loadStreamJob = viewModelScope.launch {
                try {
                    val playback = kickRepository.resolveLivePlayback(channelLogin, forceRefresh, expectedLivestreamId, expectedStartedAt)
                        ?: throw Exception("Kick playback URL unavailable")
                    if (forceRefresh) {
                        // Successful URL resolution is routine recovery noise; keep failures as ERROR.
                        DiagnosticLogger.i(
                            "PlayerViewModel",
                            "Kick stream force refresh resolved channel=$channelLogin " +
                            "${summarizePlaybackUrl(playback.url)} expired=${summarizePlaybackUrl(stalePlaybackUrl)} sameAsExpired=${playback.url == stalePlaybackUrl}"
                        )
                    }
                    streamResult.value = playback
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val isNetworkFailure = e is IOException || e.cause is IOException
                    if (e.message == "failed integrity check" && integrity.value == null) {
                        integrity.value = "refreshStream"
                        return@launch
                    }
                    // First try (cache) failed but channel may be live — retry once with fresh network (e.g. after clear data without account the search cached a stale null livestream).
                    if (!forceRefresh && shouldRetryKickStreamWithFreshUrl()) {
                        DiagnosticLogger.i(
                            "PlayerViewModel",
                            "Kick stream initial fetch failed channel=$channelLogin message=${e.message} — retrying with forceRefresh"
                        )
                        loadStreamResult(
                            channelLogin = channelLogin,
                            forceRefresh = true,
                            stalePlaybackUrl = stalePlaybackUrl
                        )
                        return@launch
                    }
                    // Transient failure on force-refresh: retry once with a short delay before declaring the stream ended.
                    if (forceRefresh && !forceRefreshRetryAttempted) {
                        DiagnosticLogger.w(
                            "PlayerViewModel",
                            "Kick stream force refresh failed channel=$channelLogin message=${e.message} — retrying once after 500ms"
                        )
                        delay(500L)
                        loadStreamResult(
                            channelLogin = channelLogin,
                            forceRefresh = true,
                            stalePlaybackUrl = stalePlaybackUrl,
                            forceRefreshRetryAttempted = true
                        )
                        return@launch
                    }
                    if (forceRefresh) {
                        if (isNetworkFailure) {
                            DiagnosticLogger.w(
                                "PlayerViewModel",
                                "Kick stream force refresh failed channel=$channelLogin (network error): ${e.message}"
                            )
                        } else if (e.message == "Kick playback URL unavailable") {
                            DiagnosticLogger.i(
                                "PlayerViewModel",
                                "Kick stream force refresh: channel=$channelLogin is offline"
                            )
                        } else {
                            DiagnosticLogger.e(
                                "PlayerViewModel",
                                "Kick stream force refresh failed channel=$channelLogin message=${e.message}",
                                e
                            )
                        }
                    }
                    streamError.value = if (isNetworkFailure) R.string.no_connection else R.string.stream_ended
                }
            }
        }
    }

    private fun summarizePlaybackUrl(url: String?): String {
        if (url.isNullOrBlank()) {
            return "url=missing"
        }
        return runCatching {
            val uri = Uri.parse(url)
            val query = uri.query
            "urlHost=${uri.host ?: "unknown"} urlPath=${uri.path ?: "unknown"} " +
                "queryPresent=${!query.isNullOrBlank()} queryHash=${query.shortHash()} urlHash=${url.shortHash()}"
        }.getOrDefault("url=unparseable")
    }

    private fun String?.shortHash(): String {
        return if (isNullOrBlank()) {
            "none"
        } else {
            Integer.toHexString(hashCode())
        }
    }

    fun loadStream(
        channelId: String?,
        channelLogin: String?,
        viewerCount: Int?,
        loop: Boolean,
        networkLibrary: String?,
        kickPublicApiHeaders: Map<String, String>,
        kickWebHeaders: Map<String, String>,
        enableIntegrity: Boolean,
        expectedStreamId: String? = null,
        expectedStartedAt: String? = null,
    ) {
        startViewerCountPolling(channelLogin)
        if (loop) {
            streamJob?.cancel()
            streamJob = viewModelScope.launch {
                var firstAttempt = true
                while (isActive) {
                    try {
                        updateStream(
                            channelLogin = channelLogin,
                            forceRefresh = !firstAttempt,
                            expectedStreamId = expectedStreamId.takeIf { firstAttempt },
                            expectedStartedAt = expectedStartedAt.takeIf { firstAttempt },
                        )
                        firstAttempt = false
                        delay(300000L)
                    } catch (e: Exception) {
                        if (e.message == "failed integrity check" && integrity.value == null) {
                            integrity.value = "stream"
                        }
                        delay(60000L)
                    }
                }
            }
        } else if (needsInitialStreamFetch(viewerCount)) {
            viewModelScope.launch {
                try {
                    updateStream(
                        channelLogin = channelLogin,
                        expectedStreamId = expectedStreamId,
                        expectedStartedAt = expectedStartedAt,
                    )
                } catch (e: Exception) {
                    if (e.message == "failed integrity check" && integrity.value == null) {
                        integrity.value = "stream"
                    }
                }
            }
        }
    }

    private fun needsInitialStreamFetch(viewerCount: Int?): Boolean {
        if (viewerCount == null) return true
        val current = stream.value ?: return true
        return current.channelLogo.isNullOrBlank() ||
            current.id.isNullOrBlank() ||
            current.startedAt.isNullOrBlank()
    }

    private suspend fun updateStream(
        channelLogin: String?,
        forceRefresh: Boolean = false,
        expectedStreamId: String? = null,
        expectedStartedAt: String? = null,
    ) {
        stream.value = channelLogin?.let { login ->
            var channel = kickRepository.getChannel(login, forceRefresh = forceRefresh)
            val expectedStartedAtMs = expectedStartedAt?.let { KickApiHelper.parseIso8601DateUTC(it) }
            val cachedStartedAtMs = channel.livestream?.createdAt?.let { KickApiHelper.parseIso8601DateUTC(it) }
            val isStaleCache = !forceRefresh && (
                (!expectedStreamId.isNullOrBlank() && channel.livestream?.id?.toString() != expectedStreamId) ||
                    (expectedStartedAtMs != null && cachedStartedAtMs != null && cachedStartedAtMs < expectedStartedAtMs)
                )
            if (isStaleCache) {
                channel = runCatching { kickRepository.getChannel(login, forceRefresh = true) }.getOrDefault(channel)
            }
            val livestream = if (channel.livestream?.category?.name.isNullOrBlank()) {
                try {
                    kickRepository.getChannelLivestream(login, forceRefresh = true)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    null
                }
            } else {
                null
            }
            kickRepository.toStream(channel, livestream)
        }
    }

    fun onWebSocketViewerCount(receivedAt: Long) {
        lastViewerCountAt = receivedAt
    }

    private fun startViewerCountPolling(channelLogin: String?) {
        viewerCountJob?.cancel()
        viewerCountUpdate.value = null
        val login = channelLogin?.trim()?.takeIf { it.isNotBlank() } ?: return
        if (viewerCountLogin != login) {
            viewerCountLogin = login
            lastViewerCountAt = 0L
        }
        viewerCountJob = viewModelScope.launch {
            while (isActive) {
                delay(60_000L)
                if (lastViewerCountAt > 0L && SystemClock.elapsedRealtime() - lastViewerCountAt < 60_000L) continue
                try {
                    val count = runCatching {
                        kickRepository.getChannelLivestream(login, forceRefresh = true)?.viewerCount
                    }.getOrElse { if (it is CancellationException) throw it else null } ?: runCatching {
                        kickRepository.getChannel(login, forceRefresh = true).livestream?.viewerCount
                    }.getOrElse { if (it is CancellationException) throw it else null }
                    if (count != null && count >= 0) {
                        viewerCountUpdate.value = count
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                }
            }
        }
    }

    fun loadVideo(
        networkLibrary: String?,
        kickWebHeaders: Map<String, String>,
        videoId: String?,
        videoSource: String?,
        channelId: String?,
        channelLogin: String?,
        playerType: String?,
        supportedCodecs: String?,
        enableIntegrity: Boolean
    ) {
        viewerCountJob?.cancel()
        if (videoResult.value == null) {
            viewModelScope.launch {
                try {
                    val resolvedSource = videoSource?.takeIf { it.isNotBlank() } ?: AppConstants.KICK
                    if (resolvedSource.equals(AppConstants.KICK, true)) {
                        var fallbackVideo: Video? = null
                        val kickUrl = videoId?.let { vid ->
                            runCatching {
                                kickRepository.getVideoById(
                                    videoId = vid,
                                    channelSlugOrId = channelLogin ?: channelId,
                                    channelId = channelId,
                                )?.also { fallbackVideo = it }?.url
                            }.getOrNull()
                        } ?: channelLogin?.let { login ->
                            runCatching {
                                kickRepository.getChannelVideos(
                                    channelSlug = login,
                                    channelId = channelId,
                                    limit = 50
                                ).firstOrNull { it.id == videoId || it.uuid == videoId || it.slug == videoId || it.vodId == videoId }
                            }.getOrNull()?.also { fallbackVideo = it }?.url
                        }
                        if (!kickUrl.isNullOrBlank()) {
                            fallbackVideo?.uploadDate?.takeIf { it.isNotBlank() }?.let { videoUploadDate.value = it }
                            fallbackVideo?.vodId?.takeIf { it.isNotBlank() }?.let { currentVideoVodId = it }
                            videoResult.value = kickUrl
                            backupQualities = null
                        } else {
                            // Subscriber-only replays omit playback_url from every web API;
                            // probe the unauthenticated IVS recording before giving up.
                            val fallbackUrl = videoId?.let { vid ->
                                runCatching {
                                    kickRepository.resolveSubOnlyVodPlaybackUrl(
                                        videoId = vid,
                                        channelId = channelId ?: fallbackVideo?.channelId,
                                        channelLogin = channelLogin ?: fallbackVideo?.channelLogin,
                                        listedVideo = fallbackVideo,
                                    )
                                }.getOrNull()
                            }
                            if (!fallbackUrl.isNullOrBlank()) {
                                fallbackVideo?.uploadDate?.takeIf { it.isNotBlank() }?.let { videoUploadDate.value = it }
                                fallbackVideo?.vodId?.takeIf { it.isNotBlank() }?.let { currentVideoVodId = it }
                                videoResult.value = fallbackUrl
                                backupQualities = null
                            } else {
                                videoError.value = R.string.video_source_unavailable
                            }
                        }
                    } else {
                        videoError.value = R.string.video_source_unavailable
                    }
                } catch (e: Exception) {
                    if (e.message == "failed integrity check" && integrity.value == null) {
                        integrity.value = "refreshVideo"
                    }
                }
            }
        }
    }

    fun getVideoPosition(id: String, uuid: String? = null, videoRecordId: String? = null) {
        viewModelScope.launch {
            savedPosition.value = playerRepository.getVideoPosition(id, uuid, videoRecordId)?.position ?: 0
        }
    }

    fun saveVideoPosition(
        id: String,
        position: Long,
        uuid: String? = null,
        videoRecordId: String? = null,
        allowBeforeLoaded: Boolean = false,
    ) {
        if (loaded.value || allowBeforeLoaded) {
            val saved = VideoPosition(id, position, uuid)
            positionWriter.enqueue {
                playerRepository.saveVideoPosition(saved, listOfNotNull(videoRecordId))
            }
        }
    }

    val resolutionChangeFlow = playerRepository.resolutionChangeFlow
    val qualityChangeFlow = playerRepository.qualityChangeFlow

    fun checkBookmark(id: String) {
        viewModelScope.launch {
            isBookmarked.value = bookmarksRepository.getBookmarkByVideoId(id) != null
        }
    }

    fun saveBookmark(filesDir: String, networkLibrary: String?, kickPublicApiHeaders: Map<String, String>, kickWebHeaders: Map<String, String>, videoId: String?, title: String?, uploadDate: String?, duration: String?, type: String?, animatedPreviewUrl: String?, channelId: String?, channelLogin: String?, channelName: String?, channelLogo: String?, thumbnail: String?, gameId: String?, gameSlug: String?, gameName: String?) {
        viewModelScope.launch {
            val item = videoId?.let { bookmarksRepository.getBookmarkByVideoId(it) }
            if (item != null) {
                bookmarksRepository.deleteBookmark(item)
            } else {
                val downloadedThumbnail = viewModelScope.cacheMediaImage(filesDir, "thumbnails", videoId, thumbnail) { url, output ->
                    playerRepository.downloadTo(networkLibrary, url, output)
                }
                val downloadedLogo = viewModelScope.cacheMediaImage(filesDir, "profile_pics", channelId, channelLogo) { url, output ->
                    playerRepository.downloadTo(networkLibrary, url, output)
                }
                val userTypes = channelId?.let {
                    if (kickPublicApiHeaders.isNotEmpty()) {
                        try {
                            kickPublicApiRepository.getUsers(
                                networkLibrary = networkLibrary,
                                headers = kickPublicApiHeaders,
                                ids = listOf(channelId)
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
                        } catch (e: Exception) {
                            null
                        }
                    } else null
                }
                bookmarksRepository.saveBookmark(
                    Bookmark(
                        videoId = videoId,
                        userId = channelId,
                        userLogin = channelLogin,
                        userName = channelName,
                        userType = userTypes?.type,
                        userBroadcasterType = userTypes?.broadcasterType,
                        userLogo = downloadedLogo,
                        gameId = gameId,
                        gameSlug = gameSlug,
                        gameName = gameName,
                        title = title,
                        createdAt = uploadDate,
                        thumbnail = downloadedThumbnail,
                        type = type,
                        duration = duration,
                        animatedPreviewURL = animatedPreviewUrl
                    )
                )
            }
        }
    }

    fun loadClip(networkLibrary: String?, kickWebHeaders: Map<String, String>, id: String?, enableIntegrity: Boolean) {
        if (clipUrls.value == null) {
            viewModelScope.launch {
                try {
                    clipUrls.value = playerRepository.loadClipUrls(networkLibrary, kickWebHeaders, id, enableIntegrity) ?: emptyMap()
                } catch (e: Exception) {
                    if (e.message == "failed integrity check" && integrity.value == null) {
                        integrity.value = "refreshClip"
                    } else {
                        clipUrls.value = emptyMap()
                    }
                }
            }
        }
    }

    fun getOfflineVideoPosition(id: Int) {
        viewModelScope.launch {
            val video = offlineRepository.getVideoById(id)
            val position = video?.lastWatchPosition ?: 0
            // start from the beginning when the saved position is at (or past) the end
            val duration = video?.duration
            savedOfflineVideoPosition.value = if (duration != null && duration > 0 && position >= duration) 0 else position
        }
    }

    fun saveOfflineVideoPosition(id: Int, position: Long) {
        if (loaded.value) {
            positionWriter.enqueue {
                offlineRepository.updateVideoPosition(id, position)
            }
        }
    }

    fun isFollowingChannel(userId: String?, channelId: String?, channelLogin: String?, setting: Int, networkLibrary: String?, kickWebHeaders: Map<String, String>, kickPublicApiHeaders: Map<String, String>, force: Boolean = false) {
        if (force || _isFollowing.value == null) {
            viewModelScope.launch {
                try {
                    if (!(channelId ?: channelLogin).isNullOrBlank()) {
                        _isFollowing.value = localFollowsChannel.getFollow(channelId, channelLogin) != null
                    }
                    val login = channelLogin ?: (channelId?.takeIf { it.any { c -> c.isLetter() } })
                    if (_isFollowing.value != true && !login.isNullOrBlank() && kickRepository.hasKickAccountFollowCapability()) {
                        kickRepository.getKickAccountFollowState(login)?.let { kickFollows ->
                            if (kickFollows) {
                                _isFollowing.value = true
                                localFollowsChannel.upsertLocalFollow(
                                    userId = channelId,
                                    userLogin = login,
                                    userName = stream.value?.channelName,
                                    channelLogo = stream.value?.channelLogo ?: stream.value?.user?.profileImageUrl,
                                    sourceMask = AppConstants.FOLLOW_SOURCE_MASK_KICK
                                )
                            }
                        }
                    }
                } catch (e: Exception) {

                }
            }
        }
    }

    fun saveFollowChannel(userId: String?, channelId: String?, channelLogin: String?, channelName: String?, setting: Int, notificationsEnabled: Boolean, startedAt: String?, networkLibrary: String?, kickWebHeaders: Map<String, String>, enableIntegrity: Boolean, kickFollow: Boolean = true, channelLogo: String? = null) {
        viewModelScope.launch {
            try {
                val candidateKeys = listOfNotNull(channelId, channelLogin, userId).map { it.trim() }.filter { it.isNotBlank() }
                val followId = (channelId ?: channelLogin)?.trim()?.takeIf { it.isNotBlank() } ?: candidateKeys.firstOrNull()
                if (followId != null) {
                    val mask = if (kickFollow) {
                        AppConstants.FOLLOW_SOURCE_MASK_KICK or AppConstants.FOLLOW_SOURCE_MASK_LOCAL
                    } else {
                        AppConstants.FOLLOW_SOURCE_MASK_LOCAL
                    }
                    val logo = stream.value?.channelLogo
                        ?: stream.value?.user?.profileImageUrl
                        ?: channelLogo
                        ?: channelLogin?.let { slug ->
                            try {
                                val resp = kickRepository.getChannel(slug)
                                resp.user?.profilePic ?: resp.user?.profilePicV2
                            } catch (_: Exception) {
                                null
                            }
                        }
                    localFollowsChannel.saveFollow(LocalFollowChannel(followId, channelLogin, channelName, logo, mask))
                    _isFollowing.value = true
                    follow.value = Pair(true, null)
                    mirrorFollowOnKick(channelLogin, true, kickFollow)
                    // Following never touches notifications — the bell button is the only
                    // thing that arms them.
                }
            } catch (e: Exception) {

            }
        }
    }

    /** Best-effort mirror of the follow onto the logged-in Kick account. */
    private fun mirrorFollowOnKick(channelLogin: String?, follow: Boolean, enabled: Boolean) {
        val slug = channelLogin?.trim()?.takeIf { it.isNotBlank() } ?: return
        DiagnosticLogger.i("PlayerViewModel", "mirrorFollowOnKick slug=$slug follow=$follow enabled=$enabled hasCapability=${kickRepository.hasKickAccountFollowCapability()}")
        if (!enabled || !kickRepository.hasKickAccountFollowCapability()) return
        viewModelScope.launch {
            val verb = if (follow) "follow" else "unfollow"
            DiagnosticLogger.i("PlayerViewModel", "Starting Kick account $verb for $slug...")
            runCatching { kickRepository.setKickAccountFollow(slug, follow) }
                .onSuccess { applied ->
                    if (applied) {
                        DiagnosticLogger.i("PlayerViewModel", "Kick account $verb succeeded for $slug")
                    } else {
                        DiagnosticLogger.w("PlayerViewModel", "Kick account $verb returned a negative status for $slug")
                    }
                }
                .onFailure {
                    DiagnosticLogger.w("PlayerViewModel", "Kick account $verb failed for $slug: ${it.message}")
                }
        }
    }

    fun deleteFollowChannel(userId: String?, channelId: String?, channelLogin: String?, setting: Int, networkLibrary: String?, kickWebHeaders: Map<String, String>, enableIntegrity: Boolean, kickFollow: Boolean = true) {
        viewModelScope.launch {
            try {
                val candidateKeys = listOfNotNull(channelId, channelLogin, userId).map { it.trim() }.filter { it.isNotBlank() }
                val followId = (channelId ?: channelLogin)?.trim()?.takeIf { it.isNotBlank() }
                if (followId != null) {
                    val existing = localFollowsChannel.getFollow(channelId, channelLogin)
                    val wasKickFollow = existing?.isKickFollow == true || (kickFollow && kickRepository.hasKickAccountFollowCapability())
                    existing?.let { localFollowsChannel.deleteFollow(it) }
                    _isFollowing.value = false
                    follow.value = Pair(false, null)
                    mirrorFollowOnKick(channelLogin, false, wasKickFollow)
                    notificationUsersRepository.disableNotificationsForChannel(candidateKeys)
                }
            } catch (e: Exception) {
                DiagnosticLogger.w("PlayerViewModel", "deleteFollowChannel failed: ${e.message}")
            }
        }
    }
}
