package com.xtrakick.app.ui.main

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.core.content.edit
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.xtrakick.app.BuildConfig
import com.xtrakick.app.R
import com.xtrakick.app.model.AppUpdateInfo
import com.xtrakick.app.util.AppUpdateCheckResult
import com.xtrakick.app.util.AppUpdateDownloader
import com.xtrakick.app.util.CrashReports
import com.xtrakick.app.util.OFFICIAL_UPDATE_FEED
import com.xtrakick.app.util.UpdateDownloadProgress
import com.xtrakick.app.util.fetchAppUpdateResult
import com.xtrakick.app.util.fetchAppUpdateText
import com.xtrakick.app.util.migrateUpdateCheckFrequencyIfNeeded
import com.xtrakick.app.util.shouldForceAppUpdateCheck
import com.xtrakick.app.model.kick.auth.KickBackendIntrospectRequest
import com.xtrakick.app.model.ui.Clip
import com.xtrakick.app.model.ui.Game
import com.xtrakick.app.model.ui.OfflineVideo
import com.xtrakick.app.model.ui.User
import com.xtrakick.app.model.ui.Video
import com.xtrakick.app.model.ui.findVod
import com.xtrakick.app.repository.AuthRepository
import com.xtrakick.app.repository.KickAccountMutedUsersStore
import com.xtrakick.app.repository.KickAuthRequestException
import com.xtrakick.app.repository.KickPublicApiRepository
import com.xtrakick.app.repository.KickRepository
import com.xtrakick.app.repository.OfflineRepository
import com.xtrakick.app.repository.PlayerRepository
import com.xtrakick.app.repository.VodPlaybackFailure
import com.xtrakick.app.repository.VodResolution
import com.xtrakick.app.ui.common.cacheMediaImage
import com.xtrakick.app.ui.download.StreamDownloadWorker
import com.xtrakick.app.ui.download.VideoDownloadWorker
import com.xtrakick.app.ui.login.LoginActivity
import com.xtrakick.app.util.AuthStateHelper
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.DiagnosticLogger
import com.xtrakick.app.util.KickOAuthConfig
import com.xtrakick.app.util.KickApiHelper
import com.xtrakick.app.util.prefs
import com.xtrakick.app.util.tokenPrefs
import com.xtrakick.app.util.FcmSyncManager
import dagger.Lazy
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import javax.inject.Inject

@HiltViewModel
class MainViewModel @Inject constructor(
    @param:ApplicationContext private val applicationContext: Context,
    private val kickPublicApiRepository: KickPublicApiRepository,
    private val kickRepository: KickRepository,
    private val playerRepository: PlayerRepository,
    private val offlineRepository: OfflineRepository,
    private val authRepository: AuthRepository,
    private val okHttpClient: OkHttpClient,
    private val json: Json,
    private val fcmSyncManager: Lazy<FcmSyncManager>,
    private val kickAccountMutedUsersStore: KickAccountMutedUsersStore,
) : ViewModel() {

    init {
        viewModelScope.launch(Dispatchers.IO) {
            val _ = runCatching { fcmSyncManager.get().syncSubscriptions() }
        }
        // Warm the account muted-users list at app launch so account-level mutes
        // (e.g. made on the web) are already filtering before any chat connects.
        viewModelScope.launch {
            if (kickRepository.hasKickAccountFollowCapability()) {
                val _ = runCatching { kickAccountMutedUsersStore.refreshIfStale() }
            }
        }
    }

    fun syncFcmSubscriptions() {
        viewModelScope.launch(Dispatchers.IO) {
            val _ = runCatching { fcmSyncManager.get().syncSubscriptions() }
        }
    }

    enum class KickValidationState {
        IDLE,
        RUNNING,
        COMPLETE,
    }

    private val kickAuthValidateTag = "KickAuthValidate"
    private var kickValidationJob: Job? = null

    private fun isNetworkDebugEnabled(): Boolean {
        return applicationContext.prefs().getBoolean(AppConstants.DEBUG_NETWORK_LOGS, false)
    }

    val integrity = MutableStateFlow<String?>(null)

    private val _kickValidationState = MutableStateFlow(
        if (KickApiHelper.checkedValidation) KickValidationState.COMPLETE else KickValidationState.IDLE
    )
    val kickValidationState: StateFlow<KickValidationState> = _kickValidationState.asStateFlow()

    val checkNetworkStatus = MutableStateFlow(false)
    val isNetworkAvailable = MutableStateFlow<Boolean?>(null)

    var isPlayerOpened = false
    var isMultiPovOpened = false

    private var sleepTimerJob: Job? = null
    var sleepTimerEndTime = 0L
    val sleepTimerExpired = MutableSharedFlow<Long>(replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun cancelSleepTimer() {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        sleepTimerEndTime = 0L
        sleepTimerExpired.resetReplayCache()
    }

    fun scheduleSleepTimer(durationMs: Long) {
        cancelSleepTimer()
        if (durationMs > 0L) {
            val deadline = System.currentTimeMillis() + durationMs
            sleepTimerEndTime = deadline
            sleepTimerJob = viewModelScope.launch {
                kotlinx.coroutines.delay(durationMs)
                if (sleepTimerEndTime == deadline) {
                    sleepTimerExpired.tryEmit(deadline)
                }
            }
        }
    }

    suspend fun getOfflineVideoById(id: Int): OfflineVideo? = offlineRepository.getVideoById(id)

    val video = MutableStateFlow<Pair<Video?, Long?>?>(null)
    val videoLoadFailed = MutableStateFlow<Int?>(null)
    private var loadVideoJob: Job? = null
    val clip = MutableStateFlow<Clip?>(null)
    val clipLoadFailed = MutableStateFlow(false)
    val user = MutableStateFlow<User?>(null)
    val game = MutableStateFlow<Pair<Game?, String?>?>(null)

    val updateInfo = MutableSharedFlow<AppUpdateInfo?>(replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val appUpdateDownloader by lazy {
        AppUpdateDownloader(applicationContext, okHttpClient, viewModelScope, "MainViewModel")
    }
    val updateDownloadProgress: StateFlow<UpdateDownloadProgress?>
        get() = appUpdateDownloader.progress
    private var updateCheckJob: Job? = null
    @Volatile
    private var checkedUpdatesSucceededThisSession = false
    @Volatile
    private var lastFailedUpdateCheckElapsedMs = 0L

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun consumeUpdateInfo() {
        updateInfo.resetReplayCache()
    }

    private fun markKickValidationComplete() {
        _kickValidationState.value = KickValidationState.COMPLETE
        KickApiHelper.checkedValidation = true
    }

    fun startKickValidationIfNeeded(activity: Activity) {
        if (!activity.prefs().getBoolean(AppConstants.VALIDATE_TOKENS, true)) {
            markKickValidationComplete()
            return
        }
        validate(
            networkLibrary = activity.prefs().getString(AppConstants.NETWORK_LIBRARY, "OkHttp"),
            kickWebHeaders = emptyMap(),
            gqlWebClientId = null,
            gqlWebToken = null,
            kickPublicApiHeaders = emptyMap(),
            accountId = activity.tokenPrefs().getString(AppConstants.KICK_USER_ID, null),
            accountLogin = activity.tokenPrefs().getString(AppConstants.KICK_USER_LOGIN, null),
            activity = activity,
        )
    }

    suspend fun awaitKickValidationComplete(timeoutMs: Long): Boolean {
        if (_kickValidationState.value == KickValidationState.COMPLETE) {
            return true
        }
        return withTimeoutOrNull(timeoutMs) {
            kickValidationState.first { it == KickValidationState.COMPLETE }
            true
        } ?: false
    }

    private inline fun <T> runSuspendCatching(block: () -> T): T? =
        runCatching(block).onFailure { if (it is CancellationException) throw it }.getOrNull()

    private fun videoWithResolvedUrl(
        item: Video?,
        id: String,
        channelLogin: String?,
        url: String,
        vodId: String,
    ): Video = Video(
        id = item?.id ?: id,
        source = AppConstants.KICK,
        url = url,
        channelId = item?.channelId,
        channelLogin = channelLogin ?: item?.channelLogin,
        channelName = item?.channelName ?: channelLogin,
        title = item?.title,
        uploadDate = item?.uploadDate,
        thumbnailUrl = item?.thumbnailUrl,
        viewCount = item?.viewCount,
        type = item?.type ?: "ARCHIVE",
        duration = item?.duration,
        gameId = item?.gameId,
        gameSlug = item?.gameSlug,
        gameName = item?.gameName,
        profileImageUrl = item?.profileImageUrl,
        animatedPreviewURL = item?.animatedPreviewURL,
        uuid = item?.uuid ?: id,
        slug = item?.slug,
        vodId = vodId,
        isLive = item?.isLive ?: false,
        videoRecordId = item?.videoRecordId,
        startedAt = item?.startedAt,
    )

    private suspend fun resolveDirectVideo(id: String, channelLogin: String?): Video? {
        val listed = channelLogin?.let { login ->
            runSuspendCatching {
                kickRepository.getChannelVideos(channelSlug = login, limit = 50).findVod(id)
            }
        }
        if (!listed?.url.isNullOrBlank()) return listed

        val listedCanonicalId = listed?.vodId?.takeIf { kickRepository.isCanonicalIngestionVodId(it) }
        val resolved = if (listedCanonicalId != null) {
            val directUrl = runSuspendCatching { kickRepository.requestDirectVodPlaybackUrl(listedCanonicalId) }
            if (!directUrl.isNullOrBlank()) {
                return videoWithResolvedUrl(listed, id, channelLogin, directUrl, listedCanonicalId)
            }
            listed
        } else {
            runSuspendCatching {
                kickRepository.getVideoById(
                    videoId = id,
                    channelSlugOrId = channelLogin,
                    allowChannelListScan = channelLogin.isNullOrBlank(),
                    preloadedListedVideo = listed,
                )
            } ?: listed
        }
        if (!resolved?.url.isNullOrBlank()) return resolved

        val canonicalArgId = id.takeIf { kickRepository.isCanonicalIngestionVodId(it) }
            ?.takeUnless { it.equals(listedCanonicalId, ignoreCase = true) }
            ?: return resolved
        val directUrl = runSuspendCatching { kickRepository.requestDirectVodPlaybackUrl(canonicalArgId) }
        return if (!directUrl.isNullOrBlank()) {
            videoWithResolvedUrl(resolved, id, channelLogin, directUrl, canonicalArgId)
        } else {
            resolved
        }
    }

    fun loadVideo(
        videoId: String?,
        offset: Long?,
        channelLogin: String? = null,
    ) {
        if (video.value == null) {
            loadVideoJob?.cancel()
            loadVideoJob = viewModelScope.launch {
                val id = videoId?.takeIf { it.isNotBlank() }
                videoLoadFailed.value = null
                val item = id?.let { resolveDirectVideo(it, channelLogin) }
                if (item != null && !item.url.isNullOrBlank()) {
                    video.value = item to offset
                } else if (id != null) {
                    when (
                        val resolution = runSuspendCatching {
                            kickRepository.resolveSubOnlyVod(
                                videoId = id,
                                channelLogin = channelLogin ?: item?.channelLogin,
                                listedVideo = item,
                            )
                        }
                    ) {
                        is VodResolution.Hit -> {
                            video.value = videoWithResolvedUrl(
                                item = item,
                                id = id,
                                channelLogin = channelLogin,
                                url = resolution.url,
                                vodId = resolution.canonicalId,
                            ) to offset
                        }
                        is VodResolution.Miss -> {
                            video.value = null
                            videoLoadFailed.value = when (resolution.failure) {
                                is VodPlaybackFailure.NotCaptured,
                                VodPlaybackFailure.Expired -> R.string.sub_vod_unavailable
                                VodPlaybackFailure.Offline -> R.string.no_connection
                                else -> R.string.video_source_unavailable
                            }
                        }
                        null -> {
                            video.value = null
                            videoLoadFailed.value = R.string.video_source_unavailable
                        }
                    }
                } else {
                    video.value = null
                    videoLoadFailed.value = R.string.video_source_unavailable
                }
            }
        }
    }

    fun loadClip(clipId: String?, channelLogin: String? = null) {
        if (clip.value == null) {
            viewModelScope.launch {
                val id = clipId?.takeIf { it.isNotBlank() }
                clipLoadFailed.value = false
                val loadedClip = if (id == null) {
                    null
                } else {
                    val clipResult = runCatching { kickRepository.getClip(id) }.getOrNull()
                    if (clipResult != null && clipResult.channelLogin.isNullOrBlank() && !channelLogin.isNullOrBlank()) {
                        clipResult.channelLogin = channelLogin
                    }
                    clipResult
                }
                clip.value = loadedClip
                clipLoadFailed.value = loadedClip == null
            }
        }
    }

    fun loadUser(login: String?, networkLibrary: String?, kickWebHeaders: Map<String, String>, kickPublicApiHeaders: Map<String, String>, enableIntegrity: Boolean) {
        if (user.value == null) {
            viewModelScope.launch {
                val slug = login?.trim()?.takeIf { it.isNotBlank() }
                user.value = if (slug == null) {
                    null
                } else {
                    runCatching {
                        kickRepository.getChannel(slug).let { channel ->
                            User(
                                channelId = channel.id?.toString(),
                                channelLogin = channel.slug,
                                channelName = channel.user?.username,
                                profileImageUrl = channel.user?.profileImage,
                            )
                        }
                    }.getOrNull()
                        ?: runCatching {
                            kickRepository.getOfficialChannels(networkLibrary, slugs = listOf(slug)).firstOrNull()?.let {
                                User(
                                    channelId = it.broadcasterUserId?.toString(),
                                    channelLogin = it.slug,
                                    channelName = it.slug,
                                    profileImageUrl = it.thumbnail,
                                )
                            }
                        }.getOrNull()
                        ?: User(channelLogin = slug, channelName = slug)
                }
            }
        }
    }

    fun loadGame(gameSlug: String? = null, gameName: String? = null, tag: String?, networkLibrary: String?, kickWebHeaders: Map<String, String>, kickPublicApiHeaders: Map<String, String>, enableIntegrity: Boolean) {
        if (game.value == null) {
            viewModelScope.launch {
                val slug = gameSlug?.trim()?.takeIf { it.isNotBlank() }
                val name = gameName?.trim()?.takeIf { it.isNotBlank() }
                val resolved = when {
                    !slug.isNullOrBlank() -> runCatching {
                        kickRepository.getSubcategories(page = 1, limit = 100).data
                            .firstOrNull { it.slug.equals(slug, true) || it.name.equals(slug, true) }
                            ?.let {
                                Game(
                                    gameId = it.id?.toString(),
                                    gameSlug = it.slug,
                                    gameName = it.name,
                                    boxArtUrl = it.banner?.imageUrl,
                                )
                            }
                    }.getOrNull()
                    !name.isNullOrBlank() -> runCatching {
                        kickPublicApiRepository.getGames(
                            networkLibrary = networkLibrary,
                            headers = kickPublicApiHeaders,
                            names = listOf(name),
                        ).data.firstOrNull()?.let {
                            Game(
                                gameId = it.id,
                                gameName = it.name,
                                boxArtUrl = it.boxArtUrl,
                            )
                        }
                    }.getOrNull()
                        ?: runCatching {
                            kickRepository.getSubcategories(page = 1, limit = 100).data
                                .firstOrNull { it.name.equals(name, true) }
                                ?.let {
                                    Game(
                                        gameId = it.id?.toString(),
                                        gameSlug = it.slug,
                                        gameName = it.name,
                                        boxArtUrl = it.banner?.imageUrl,
                                    )
                                }
                        }.getOrNull()
                    else -> null
                } ?: Game(
                    gameSlug = slug,
                    gameName = name ?: slug,
                )
                game.value = resolved to tag
            }
        }
    }

    fun downloadStream(networkLibrary: String?, filesDir: String, id: String?, title: String?, startedAt: String?, channelId: String?, channelLogin: String?, channelName: String?, channelLogo: String?, thumbnail: String?, gameId: String?, gameSlug: String?, gameName: String?, downloadPath: String, quality: String, downloadChat: Boolean, downloadChatEmotes: Boolean, wifiOnly: Boolean) {
        viewModelScope.launch {
            if (!channelLogin.isNullOrBlank()) {
                val downloadedThumbnail = viewModelScope.cacheMediaImage(filesDir, "thumbnails", id, thumbnail) { url, output ->
                    playerRepository.downloadTo(networkLibrary, url, output)
                }
                val downloadedLogo = viewModelScope.cacheMediaImage(filesDir, "profile_pics", channelId, channelLogo) { url, output ->
                    playerRepository.downloadTo(networkLibrary, url, output)
                }
                val videoId = offlineRepository.saveVideo(
                    OfflineVideo(
                        name = title,
                        channelId = channelId,
                        channelLogin = channelLogin,
                        channelName = channelName,
                        channelLogo = downloadedLogo,
                        thumbnail = downloadedThumbnail,
                        gameId = gameId,
                        gameSlug = gameSlug,
                        gameName = gameName,
                        uploadDate = startedAt?.let { KickApiHelper.parseIso8601DateUTC(it) },
                        downloadDate = System.currentTimeMillis(),
                        downloadPath = downloadPath,
                        status = OfflineVideo.STATUS_BLOCKED,
                        quality = if (!quality.contains("Audio", true)) quality else "audio",
                        downloadChat = downloadChat,
                        downloadChatEmotes = downloadChatEmotes,
                        live = true
                    )
                ).toInt()
                WorkManager.getInstance(applicationContext).enqueueUniqueWork(
                    channelLogin,
                    ExistingWorkPolicy.REPLACE,
                    OneTimeWorkRequestBuilder<StreamDownloadWorker>()
                        .setInputData(workDataOf(StreamDownloadWorker.KEY_VIDEO_ID to videoId))
                        .addTag(StreamDownloadWorker.VIDEO_TAG_PREFIX + videoId)
                        .setConstraints(
                            Constraints.Builder()
                                .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                                .build()
                        )
                        .build()
                )
            }
        }
    }

    fun downloadVideo(networkLibrary: String?, filesDir: String, id: String?, title: String?, uploadDate: String?, type: String?, channelId: String?, channelLogin: String?, channelName: String?, channelLogo: String?, thumbnail: String?, gameId: String?, gameSlug: String?, gameName: String?, url: String, downloadPath: String, quality: String, from: Long, to: Long, downloadChat: Boolean, downloadChatEmotes: Boolean, playlistToFile: Boolean, wifiOnly: Boolean) {
        viewModelScope.launch {
            val resolvedLogo = if (!channelLogin.isNullOrBlank() &&
                (channelLogo.isNullOrBlank() || channelLogo.startsWith("https://kick.com/img/default-profile-pictures/"))) {
                try {
                    kickRepository.getChannel(channelLogin, prefetchBadgeCatalog = false).user?.profileImage ?: channelLogo
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    channelLogo
                }
            } else channelLogo
            val downloadedThumbnail = viewModelScope.cacheMediaImage(filesDir, "thumbnails", id, thumbnail) { url, output ->
                playerRepository.downloadTo(networkLibrary, url, output)
            }
            val downloadedLogo = viewModelScope.cacheMediaImage(filesDir, "profile_pics", channelId, resolvedLogo) { url, output ->
                playerRepository.downloadTo(networkLibrary, url, output)
            }
            val videoId = offlineRepository.saveVideo(
                OfflineVideo(
                    sourceUrl = url,
                    name = title,
                    channelId = channelId,
                    channelLogin = channelLogin,
                    channelName = channelName,
                    channelLogo = downloadedLogo,
                    thumbnail = downloadedThumbnail,
                    gameId = gameId,
                    gameSlug = gameSlug,
                    gameName = gameName,
                    uploadDate = uploadDate?.let { KickApiHelper.parseIso8601DateUTC(it) },
                    downloadDate = System.currentTimeMillis(),
                    downloadPath = downloadPath,
                    fromTime = from,
                    toTime = to,
                    status = OfflineVideo.STATUS_BLOCKED,
                    type = type,
                    videoId = id,
                    quality = if (!quality.contains("Audio", true)) quality else "audio",
                    downloadChat = downloadChat,
                    downloadChatEmotes = downloadChatEmotes,
                    playlistToFile = playlistToFile
                )
            ).toInt()
            WorkManager.getInstance(applicationContext).enqueueUniqueWork(
                VideoDownloadWorker.workName(videoId),
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<VideoDownloadWorker>()
                    .setInputData(workDataOf(VideoDownloadWorker.KEY_VIDEO_ID to videoId))
                    .addTag(videoId.toString())
                    .setConstraints(
                        Constraints.Builder()
                            .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                            .build()
                    )
                    .build()
            )
        }
    }

    fun downloadClip(networkLibrary: String?, filesDir: String, clipId: String?, title: String?, uploadDate: String?, duration: Double?, videoId: String?, vodOffset: Int?, channelId: String?, channelLogin: String?, channelName: String?, channelLogo: String?, thumbnail: String?, gameId: String?, gameSlug: String?, gameName: String?, url: String, downloadPath: String, quality: String, downloadChat: Boolean, downloadChatEmotes: Boolean, playlistToFile: Boolean, wifiOnly: Boolean) {
        viewModelScope.launch {
            val downloadedThumbnail = viewModelScope.cacheMediaImage(filesDir, "thumbnails", clipId, thumbnail) { url, output ->
                playerRepository.downloadTo(networkLibrary, url, output)
            }
            val downloadedLogo = viewModelScope.cacheMediaImage(filesDir, "profile_pics", channelId, channelLogo) { url, output ->
                playerRepository.downloadTo(networkLibrary, url, output)
            }
            // Prefer Kick's prepared clip MP4 over the source HLS playlist
            // (~130MB vs ~660MB for the same clip). Null falls back to [url].
            val resolvedUrl = runCatching { kickRepository.getClipDownloadUrl(clipId.orEmpty()) }.getOrNull() ?: url
            val vodOffsetMs = vodOffset?.toLong()?.times(1000L)
            val durationMs = duration?.toLong()?.times(1000L)
            // VOD-backed HLS variants span the whole stream: trim the download
            // to the clip window (same basis the chat replay already uses).
            // Self-contained clip assets (clips.kick.com playlists, prepared
            // MP4s) already are exactly the clip — trimming them by the VOD
            // offset would collapse the range to a single segment.
            val clipRange = if (!resolvedUrl.substringBefore('?').endsWith(".mp4", ignoreCase = true) &&
                !url.substringBefore('?').contains("clips.kick.com", ignoreCase = true) &&
                vodOffsetMs != null && durationMs != null && durationMs > 0
            ) {
                Pair(vodOffsetMs, vodOffsetMs + durationMs)
            } else null
            val videoId = offlineRepository.saveVideo(
                OfflineVideo(
                    sourceUrl = resolvedUrl,
                    sourceStartPosition = vodOffsetMs,
                    name = title,
                    channelId = channelId,
                    channelLogin = channelLogin,
                    channelName = channelName,
                    channelLogo = downloadedLogo,
                    thumbnail = downloadedThumbnail,
                    gameId = gameId,
                    gameSlug = gameSlug,
                    gameName = gameName,
                    duration = durationMs,
                    fromTime = clipRange?.first,
                    toTime = clipRange?.second,
                    uploadDate = uploadDate?.let { KickApiHelper.parseIso8601DateUTC(it) },
                    downloadDate = System.currentTimeMillis(),
                    downloadPath = downloadPath,
                    status = OfflineVideo.STATUS_BLOCKED,
                    videoId = videoId,
                    clipId = clipId,
                    quality = if (!quality.contains("Audio", true)) quality else "audio",
                    downloadChat = downloadChat,
                    downloadChatEmotes = downloadChatEmotes,
                    playlistToFile = playlistToFile
                )
            ).toInt()
            WorkManager.getInstance(applicationContext).enqueueUniqueWork(
                VideoDownloadWorker.workName(videoId),
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<VideoDownloadWorker>()
                    .setInputData(workDataOf(VideoDownloadWorker.KEY_VIDEO_ID to videoId))
                    .addTag(videoId.toString())
                    .setConstraints(
                        Constraints.Builder()
                            .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                            .build()
                    )
                    .build()
            )
        }
    }

    fun validate(networkLibrary: String?, kickWebHeaders: Map<String, String>, gqlWebClientId: String?, gqlWebToken: String?, kickPublicApiHeaders: Map<String, String>, accountId: String?, accountLogin: String?, activity: Activity) {
        if (_kickValidationState.value == KickValidationState.COMPLETE) {
            val accessToken = activity.tokenPrefs().getString(AppConstants.KICK_ACCESS_TOKEN, null)
            val expiresAt = activity.tokenPrefs().getLong(AppConstants.KICK_ACCESS_TOKEN_EXPIRES_AT, 0L)
            val now = System.currentTimeMillis() / 1000L
            if (!accessToken.isNullOrBlank() && AuthStateHelper.isKickAccessTokenUsable(expiresAt, now)) {
                KickApiHelper.checkedValidation = true
                return
            }
            _kickValidationState.value = KickValidationState.IDLE
        }
        if (kickValidationJob?.isActive == true) {
            return
        }
        _kickValidationState.value = KickValidationState.RUNNING
        kickValidationJob = viewModelScope.launch {
            try {
                val accessToken = activity.tokenPrefs().getString(AppConstants.KICK_ACCESS_TOKEN, null)
                if (accessToken.isNullOrBlank()) {
                    return@launch
                }
                if (AuthStateHelper.isKickGoogleSession(activity)) {
                    // Google-login sessions hold Kick's mobile-gateway token, which is not
                    // an OAuth token: the backend introspect/refresh path cannot validate
                    // it. The official app validates it against GET /api/v1/user instead.
                    val user = try {
                        kickRepository.getKickMobileUser(accessToken)
                    } catch (e: CancellationException) {
                        // Caller cancellation is not an auth failure — let it propagate.
                        throw e
                    } catch (e: KickAuthRequestException.HttpFailure) {
                        if (e.statusCode == 401) {
                            kickRepository.googleRecovery.record(accessToken, unauthorized = true, identityCheck = true)
                        } else if (isNetworkDebugEnabled()) {
                            DiagnosticLogger.w(
                                kickAuthValidateTag,
                                "Kick mobile user validation non-fatal error: ${e.message}",
                            )
                        }
                        return@launch
                    } catch (e: Exception) {
                        if (isNetworkDebugEnabled()) {
                            DiagnosticLogger.w(
                                kickAuthValidateTag,
                                "Kick mobile user validation non-fatal error: ${e.message}",
                            )
                        }
                        return@launch
                    }
                    if (user == null) {
                        // Kick can return 403/404 during transient Cloudflare challenges on the
                        // mobile user endpoint. Do not clear the session or force logout on a null
                        // user here — leave the token in place so transient blocks don't wipe auth.
                        if (isNetworkDebugEnabled()) {
                            DiagnosticLogger.w(
                                kickAuthValidateTag,
                                "Kick mobile user validation returned null (possible transient 403/404/WAF), skipping profile refresh",
                            )
                        }
                        return@launch
                    }
                    val userId = user.optString("id").takeIf { it.isNotBlank() && it != "null" }
                    if (userId == null || activity.tokenPrefs().getString(AppConstants.KICK_ACCESS_TOKEN, null) != accessToken) {
                        return@launch
                    }
                    kickRepository.googleRecovery.record(accessToken, unauthorized = false)
                    val loginName = user.optString("username").takeIf { it.isNotBlank() && it != "null" } ?: userId
                    activity.tokenPrefs().edit {
                        putString(AppConstants.KICK_USER_ID, userId)
                        putString(AppConstants.USER_ID, userId)
                        putString(AppConstants.KICK_USER_LOGIN, loginName)
                        putString(AppConstants.USERNAME, loginName)
                    }
                    return@launch
                }
                val now = System.currentTimeMillis() / 1000L
                val expiresAt = activity.tokenPrefs().getLong(AppConstants.KICK_ACCESS_TOKEN_EXPIRES_AT, 0L)
                val backendBaseUrl = KickOAuthConfig.getBackendBaseUrl(activity)
                    ?: throw IllegalStateException("401")
                val refreshToken = activity.tokenPrefs().getString(AppConstants.KICK_REFRESH_TOKEN, null)
                var activeToken = accessToken
                val shouldRefresh = expiresAt > 0L && expiresAt <= now + 30L
                if (!shouldRefresh) {
                    val introspect = runCatching {
                        authRepository.introspectKickToken(
                            networkLibrary = networkLibrary,
                            backendBaseUrl = backendBaseUrl,
                            request = KickBackendIntrospectRequest(
                                token = accessToken,
                            ),
                        )
                    }.getOrElse { error ->
                        if (isNetworkDebugEnabled()) {
                            DiagnosticLogger.w(kickAuthValidateTag, "Introspect failed, falling back to users endpoint: ${error.message}", error)
                        }
                        null
                    }
                    if (introspect != null && !introspect.active) {
                        throw IllegalStateException("401")
                    }
                }
                if (shouldRefresh) {
                    if (refreshToken.isNullOrBlank()) {
                        throw IllegalStateException("401")
                    }
                    kickRepository.getKickPublicApiHeadersWithRefresh(
                        networkLibrary, forceRefresh = true, expectedAccessToken = accessToken, propagateFailure = true,
                    )
                    activeToken = activity.tokenPrefs().getString(AppConstants.KICK_ACCESS_TOKEN, null)
                        ?.takeIf { it.isNotBlank() } ?: throw IllegalStateException("401")
                }
                val user = try {
                    authRepository.getKickCurrentUser(networkLibrary, activeToken).data.firstOrNull()
                } catch (e: Exception) {
                    if (KickAuthRequestException.isUnauthorized(e)) {
                        throw IllegalStateException("401")
                    }
                    throw e
                }
                if (user == null) {
                    throw IllegalStateException("401")
                }
                val userId = user.id?.toString()
                val loginName = user.name ?: user.channelSlug ?: userId
                if (isNetworkDebugEnabled()) {
                    Log.i(kickAuthValidateTag, "Kick OAuth validated via /public/v1/users. userId=${userId ?: "null"} login=${loginName ?: "unknown"}")
                }
                activity.tokenPrefs().edit {
                    putString(AppConstants.KICK_USER_ID, userId)
                    putString(AppConstants.KICK_USER_LOGIN, loginName)
                    putString(AppConstants.USER_ID, userId)
                    putString(AppConstants.USERNAME, loginName)
                }
            } catch (e: Exception) {
                if ((e is IllegalStateException && e.message == "401") || KickAuthRequestException.isSessionUnusable(e)) {
                    AuthStateHelper.markUnexpectedLogout(activity)
                    Toast.makeText(activity, R.string.token_expired, Toast.LENGTH_LONG).show()
                    AuthStateHelper.clearKickAuth(activity)
                    AuthStateHelper.clearLegacyWebAuth(activity)
                    (activity as? MainActivity)?.loginResultLauncher?.launch(Intent(activity, LoginActivity::class.java))
                } else if (KickAuthRequestException.isBackendUnavailable(e)) {
                    Toast.makeText(activity, R.string.kick_oauth_backend_unreachable, Toast.LENGTH_LONG).show()
                }
            } finally {
                markKickValidationComplete()
                kickValidationJob = null
            }
        }
    }

    @Synchronized
    fun checkUpdatesIfNeeded(
        bypassFailureCooldown: Boolean = false,
        now: Long = System.currentTimeMillis(),
        elapsedRealtimeMs: Long = SystemClock.elapsedRealtime(),
        fromLauncher: Boolean = false,
        online: Boolean = true,
    ) {
        if (fromLauncher) checkedUpdatesSucceededThisSession = false
        if (!online) return
        val previous = updateCheckJob?.takeIf { it.isActive }
        if (previous != null && !fromLauncher && !bypassFailureCooldown) return
        // A foreground check can still be deciding whether it is due when the launcher intent arrives.
        updateCheckJob = viewModelScope.launch(Dispatchers.IO) {
            previous?.join()
            val prefs = applicationContext.prefs()
            if (prefs.getBoolean(AppConstants.UPDATE_CHECK_ENABLED, true)) {
                val lastFailure = lastFailedUpdateCheckElapsedMs
                if (!bypassFailureCooldown && lastFailure > 0L && elapsedRealtimeMs - lastFailure in 0L until FAILED_UPDATE_CHECK_RETRY_MS) {
                    return@launch
                }
                val frequencyDays = migrateUpdateCheckFrequencyIfNeeded(prefs).toLongOrNull() ?: 0L
                val everyStartup = frequencyDays <= 0L
                val recheckIntervalMs = if (everyStartup) STARTUP_RECHECK_INTERVAL_MS else frequencyDays * 86_400_000L
                val tokenPrefs = applicationContext.tokenPrefs()
                val lastCheckTimestamp = tokenPrefs.getLong(AppConstants.UPDATE_LAST_CHECK_TIMESTAMP, 0L)
                val lastForcedCheck = tokenPrefs.getLong(AppConstants.UPDATE_LAST_FORCED_CHECK_TIMESTAMP, 0L)
                val intervalElapsed = lastCheckTimestamp == 0L || now < lastCheckTimestamp || now - lastCheckTimestamp >= recheckIntervalMs
                val startupDue = everyStartup && !checkedUpdatesSucceededThisSession
                val hasPendingCrash = CrashReports.hasPending(applicationContext)
                val forcedCheck = shouldForceAppUpdateCheck(hasPendingCrash, lastForcedCheck, now)
                if (!startupDue && !intervalElapsed && !forcedCheck) return@launch

                val skippedReleaseTime = tokenPrefs.getLong(AppConstants.UPDATE_SKIPPED_RELEASE_TIME, 0L)
                val lastInstallTime = tokenPrefs.getLong(AppConstants.UPDATE_LAST_INSTALL_TIME, 0L)
                val configuredUrl = prefs.getString(AppConstants.UPDATE_URL, null) ?: OFFICIAL_UPDATE_FEED

                if (BuildConfig.DEBUG && prefs.getBoolean(AppConstants.DEBUG_MOCK_UPDATE_AVAILABLE, false)) {
                    val mockTime = now + 86_400_000L
                    if (mockTime > maxOf(lastInstallTime, skippedReleaseTime)) {
                        val mockInfo = AppUpdateInfo(
                            downloadUrl = "https://github.com/tibor1234567895/Xtra-Kick/releases/latest",
                            size = 25_000_000L,
                            updatedAt = mockTime,
                            releaseTitle = "v99.0.0 (Debug Test Update)",
                            releaseNotes = "### Simulated Release Notes\n- Verified in-app updater startup checks\n- Verified Remind Me Later and Skip actions"
                        )
                        recordSuccessfulUpdateCheck(tokenPrefs, now, forcedCheck)
                        updateInfo.emit(mockInfo)
                        return@launch
                    }
                }

                val result = try {
                    fetchAppUpdateResult(
                        json = json,
                        configuredFeed = configuredUrl,
                        lastChecked = lastInstallTime,
                        skippedReleaseTime = skippedReleaseTime,
                    ) { feedUrl ->
                        fetchAppUpdateText(okHttpClient, feedUrl)
                    }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    if (e is java.io.IOException) {
                        DiagnosticLogger.w("MainViewModel", "checkUpdates network non-fatal error: ${e.message ?: e.javaClass.simpleName}")
                    } else {
                        DiagnosticLogger.e("MainViewModel", "checkUpdates failed", e)
                    }
                    AppUpdateCheckResult.Failed
                }

                when (result) {
                    is AppUpdateCheckResult.UpdateAvailable -> {
                        recordSuccessfulUpdateCheck(tokenPrefs, now, forcedCheck)
                        updateInfo.emit(result.info)
                    }
                    AppUpdateCheckResult.UpToDate -> {
                        recordSuccessfulUpdateCheck(tokenPrefs, now, forcedCheck)
                    }
                    AppUpdateCheckResult.Failed -> {
                        lastFailedUpdateCheckElapsedMs = elapsedRealtimeMs
                    }
                }
            }
        }
    }

    private fun recordSuccessfulUpdateCheck(
        tokenPrefs: android.content.SharedPreferences,
        now: Long,
        forcedCheck: Boolean,
    ) {
        tokenPrefs.edit {
            putLong(AppConstants.UPDATE_LAST_CHECK_TIMESTAMP, now)
            if (forcedCheck) {
                putLong(AppConstants.UPDATE_LAST_FORCED_CHECK_TIMESTAMP, now)
            }
        }
        checkedUpdatesSucceededThisSession = true
        lastFailedUpdateCheckElapsedMs = 0L
    }

    companion object {
        internal const val FAILED_UPDATE_CHECK_RETRY_MS = 5 * 60 * 1000L
        internal const val STARTUP_RECHECK_INTERVAL_MS = 4 * 60 * 60 * 1000L
    }

    fun downloadUpdate(url: String, expectedSize: Long?) = appUpdateDownloader.start(url, expectedSize)

    fun cancelUpdateDownload() = appUpdateDownloader.cancel()

    fun deleteOldImages() {
        viewModelScope.launch(Dispatchers.IO) {
            offlineRepository.deleteOldImages()
        }
    }
}
