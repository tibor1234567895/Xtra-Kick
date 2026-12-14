package com.xtrakick.app.ui.player

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.audiofx.DynamicsProcessing
import android.net.http.HttpEngine
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.os.ext.SdkExtensions
import com.xtrakick.app.util.NetworkUtils
import android.util.Log
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.core.content.IntentCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import com.xtrakick.app.util.bundleOf
import androidx.media3.common.AudioAttributes
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsManifest
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParserFactory
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.ParsingLoadable
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.xtrakick.app.BuildConfig
import com.xtrakick.app.R
import com.xtrakick.app.model.VideoPosition
import androidx.media3.datasource.HttpEngineDataSource
import androidx.media3.datasource.cronet.CronetDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.xtrakick.app.player.lowlatency.HlsPlaylistParser
import com.xtrakick.app.player.lowlatency.ProxyRoutingHttpDataSource
import com.xtrakick.app.repository.OfflineRepository
import com.xtrakick.app.repository.PlayerRepository
import com.xtrakick.app.repository.KickRepository
import com.xtrakick.app.repository.KickRewardsRepository
import com.xtrakick.app.repository.ShownNotificationsRepository
import com.xtrakick.app.ui.main.MainActivity
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.DiagnosticLogger
import com.xtrakick.app.util.KickApiHelper
import com.xtrakick.app.util.UsagePing
import com.xtrakick.app.util.getProxyPassword
import com.xtrakick.app.util.prefs
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import dagger.Lazy
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.Credentials
import okhttp3.OkHttpClient
import org.chromium.net.CronetEngine
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.Locale
import java.util.Timer
import java.util.concurrent.ExecutorService
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.concurrent.schedule
import kotlin.concurrent.scheduleAtFixedRate


private val DISALLOWED_EXTERNAL_PLAYER_COMMANDS = intArrayOf(
    Player.COMMAND_SEEK_TO_PREVIOUS,
    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
    Player.COMMAND_SEEK_TO_NEXT,
    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
    Player.COMMAND_SET_REPEAT_MODE,
    Player.COMMAND_SET_SHUFFLE_MODE,
)

private fun SharedPreferences.seekSeconds(key: String): Long =
    (getString(key, "10")?.toLongOrNull() ?: 10L).coerceIn(1L, 300L)

@OptIn(UnstableApi::class)
internal fun notificationSeekButtons(
    rewindSeconds: Long,
    forwardSeconds: Long,
    rewindLabel: String,
    forwardLabel: String,
    live: Boolean = false,
): List<CommandButton> = buildList {
    add(
        CommandButton.Builder(rewindSeekIcon(rewindSeconds))
            .setSessionCommand(SessionCommand(PlaybackService.NOTIFICATION_SEEK_BACK, Bundle.EMPTY))
            .setDisplayName(rewindLabel)
            .setSlots(CommandButton.SLOT_BACK)
            .build()
    )
    if (!live) {
        add(
            CommandButton.Builder(forwardSeekIcon(forwardSeconds))
                .setSessionCommand(SessionCommand(PlaybackService.NOTIFICATION_SEEK_FORWARD, Bundle.EMPTY))
                .setDisplayName(forwardLabel)
                .setSlots(CommandButton.SLOT_FORWARD)
                .build()
        )
    }
}

private fun rewindSeekIcon(seconds: Long): Int = when (seconds) {
    5L -> CommandButton.ICON_SKIP_BACK_5
    10L -> CommandButton.ICON_SKIP_BACK_10
    15L -> CommandButton.ICON_SKIP_BACK_15
    30L -> CommandButton.ICON_SKIP_BACK_30
    else -> CommandButton.ICON_REWIND
}

private fun forwardSeekIcon(seconds: Long): Int = when (seconds) {
    5L -> CommandButton.ICON_SKIP_FORWARD_5
    10L -> CommandButton.ICON_SKIP_FORWARD_10
    15L -> CommandButton.ICON_SKIP_FORWARD_15
    30L -> CommandButton.ICON_SKIP_FORWARD_30
    else -> CommandButton.ICON_FAST_FORWARD
}

internal fun handleNotificationSeekCommand(player: Player, customAction: String): Boolean = when (customAction) {
    PlaybackService.NOTIFICATION_SEEK_BACK -> {
        player.seekBack()
        true
    }
    PlaybackService.NOTIFICATION_SEEK_FORWARD -> {
        if (!player.isCurrentMediaItemLive) player.seekForward()
        true
    }
    else -> false
}

@OptIn(UnstableApi::class)
internal fun playbackControllerConnection(
    connectionResult: MediaSession.ConnectionResult,
    controllerUid: Int,
    appUid: Int,
): MediaSession.ConnectionResult {
    if (!connectionResult.isAccepted) return connectionResult
    val isOwnApp = controllerUid == appUid
    val playerCommands = if (isOwnApp) {
        Player.Commands.Builder().addAllCommands().build()
    } else {
        val original = connectionResult.availablePlayerCommands
        if (!DISALLOWED_EXTERNAL_PLAYER_COMMANDS.any { original.contains(it) }) {
            original
        } else {
            original.buildUpon().apply {
                for (command in DISALLOWED_EXTERNAL_PLAYER_COMMANDS) {
                    remove(command)
                }
            }.build()
        }
    }
    val sessionCommands = connectionResult.availableSessionCommands.buildUpon().apply {
        add(SessionCommand(PlaybackService.NOTIFICATION_SEEK_BACK, Bundle.EMPTY))
        add(SessionCommand(PlaybackService.NOTIFICATION_SEEK_FORWARD, Bundle.EMPTY))
        if (isOwnApp) {
            add(SessionCommand(PlaybackService.START_STREAM, Bundle.EMPTY))
            add(SessionCommand(PlaybackService.START_VIDEO, Bundle.EMPTY))
            add(SessionCommand(PlaybackService.RETRY_VOD, Bundle.EMPTY))
            add(SessionCommand(PlaybackService.START_CLIP, Bundle.EMPTY))
            add(SessionCommand(PlaybackService.START_OFFLINE_VIDEO, Bundle.EMPTY))
            add(SessionCommand(PlaybackService.STOP_PLAYBACK, Bundle.EMPTY))
            add(SessionCommand(PlaybackService.TOGGLE_DYNAMICS_PROCESSING, Bundle.EMPTY))
            add(SessionCommand(PlaybackService.SET_SLEEP_TIMER, Bundle.EMPTY))
            add(SessionCommand(PlaybackService.GET_QUALITIES, Bundle.EMPTY))
            add(SessionCommand(PlaybackService.GET_DURATION, Bundle.EMPTY))
            add(SessionCommand(PlaybackService.GET_ERROR_CODE, Bundle.EMPTY))
            add(SessionCommand(PlaybackService.GET_MEDIA_PLAYLIST, Bundle.EMPTY))
            add(SessionCommand(PlaybackService.GET_MULTIVARIANT_PLAYLIST, Bundle.EMPTY))
            add(SessionCommand(PlaybackService.UPDATE_CHANNEL_LOGO, Bundle.EMPTY))
            add(SessionCommand(PlaybackService.UPDATE_STREAM_METADATA, Bundle.EMPTY))
            add(SessionCommand(PlaybackService.SET_PIP_DISMISSED_BACKGROUND_AUDIO, Bundle.EMPTY))
        }
    }.build()
    val builder = MediaSession.ConnectionResult.AcceptedResultBuilder()
        .setAvailableSessionCommands(sessionCommands)
        .setAvailablePlayerCommands(playerCommands)
    connectionResult.mediaButtonPreferences?.let { builder.setMediaButtonPreferences(it) }
    return builder.build()
}

@OptIn(UnstableApi::class)
internal fun handleMediaButtonEvent(player: Player, intent: Intent): Boolean {
    val keyEvent = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
        ?: return false
    when (keyEvent.keyCode) {
        KeyEvent.KEYCODE_MEDIA_PREVIOUS,
        KeyEvent.KEYCODE_MEDIA_REWIND,
        KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD,
        KeyEvent.KEYCODE_MEDIA_STEP_BACKWARD -> {
            if (keyEvent.action == KeyEvent.ACTION_DOWN && keyEvent.repeatCount == 0) {
                if (!player.isCurrentMediaItemLive) {
                    player.seekBack()
                }
            }
            return true
        }
        KeyEvent.KEYCODE_MEDIA_NEXT,
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
        KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD,
        KeyEvent.KEYCODE_MEDIA_STEP_FORWARD -> {
            if (keyEvent.action == KeyEvent.ACTION_DOWN && keyEvent.repeatCount == 0) {
                if (!player.isCurrentMediaItemLive) {
                    player.seekForward()
                }
            }
            return true
        }
    }
    return false
}

// Estimates the VOD position matching the live edge the user is watching: time elapsed
// since the broadcast started minus the distance behind the live edge. The result can
// overshoot by the end-to-end pipeline latency (encode + CDN), which the client cannot
// observe, so a resume may land a few seconds ahead of the last rendered frame — the
// overshoot stays at the latency-target scale, typically a few seconds at most.
internal fun resolveLiveVodPositionMs(
    startedAtMs: Long,
    nowMs: Long = System.currentTimeMillis(),
    behindLiveMs: Long = 0L,
    isLiveRewound: Boolean = false,
    rewoundPositionMs: Long? = null,
): Long? {
    if (isLiveRewound) {
        return rewoundPositionMs?.takeIf { it >= 0L }
    }
    if (startedAtMs <= 0L || nowMs <= startedAtMs) return null
    val offsetMs = behindLiveMs.takeIf { it > 0L } ?: 0L
    return (nowMs - startedAtMs - offsetMs).takeIf { it > 0L }
}

internal data class LivePlaybackSample(val capturedAtMs: Long, val behindLiveMs: Long) {
    fun positionFrom(startedAtMs: Long): Long? =
        resolveLiveVodPositionMs(startedAtMs, capturedAtMs, behindLiveMs)
}

// Same-broadcast metadata refreshes can jitter the parsed start time by a few hundred
// milliseconds; under one second still counts as the same stream.
internal fun isDifferentLivestream(
    currentId: String?,
    currentStart: Long?,
    incomingId: String?,
    incomingStart: Long?,
): Boolean {
    if (currentId?.toLongOrNull() != null && incomingId?.toLongOrNull() != null) {
        return currentId != incomingId
    }
    return currentStart != null && incomingStart != null &&
        kotlin.math.abs(currentStart - incomingStart) >= 1_000L
}

internal fun hasMatchingLivestreamIdentity(
    currentId: String?,
    currentStart: Long?,
    incomingId: String?,
    incomingStart: Long?,
): Boolean {
    if (isDifferentLivestream(currentId, currentStart, incomingId, incomingStart)) return false
    return (currentId != null && currentId == incomingId) ||
        (currentStart != null && incomingStart != null)
}

@Singleton
class PlaybackPositionWriter @Inject constructor(private val scope: CoroutineScope) {
    private var tail: Job? = null

    @Synchronized
    fun enqueue(write: suspend () -> Unit): Job {
        val previous = tail
        return scope.launch {
            previous?.join()
            try {
                write()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DiagnosticLogger.w("PlaybackPositionWriter", "Failed to save playback position", e)
            }
        }.also { tail = it }
    }
}

@OptIn(UnstableApi::class)
@AndroidEntryPoint
class PlaybackService : MediaSessionService() {

    private class StreamLoadErrorHandlingPolicy : DefaultLoadErrorHandlingPolicy(6) {
        override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
            val exception = loadErrorInfo.exception as? HttpDataSource.InvalidResponseCodeException
            if (exception?.responseCode == 403 || exception?.responseCode == 404) {
                return androidx.media3.common.C.TIME_UNSET
            }
            return super.getRetryDelayMsFor(loadErrorInfo)
        }
    }

    @Inject
    @JvmField
    var httpEngine: Lazy<HttpEngine>? = null

    @Inject
    @JvmField
    var cronetEngine: Lazy<CronetEngine>? = null

    @Inject
    lateinit var cronetExecutor: ExecutorService

    @Inject
    lateinit var okHttpClient: OkHttpClient

    @Inject
    lateinit var playerRepository: PlayerRepository

    @Inject
    lateinit var offlineRepository: OfflineRepository

    @Inject
    lateinit var kickRepository: KickRepository

    @Inject
    lateinit var shownNotificationsRepository: ShownNotificationsRepository

    @Inject
    lateinit var rewardsRepository: KickRewardsRepository

    @Inject
    @JvmField
    var trustManager: javax.net.ssl.X509TrustManager? = null

    @Inject
    lateinit var positionWriter: PlaybackPositionWriter

    private var mediaSession: MediaSession? = null
    private var notificationIsLive = false
    private var dynamicsProcessing: DynamicsProcessing? = null
    private var background = false
    @Volatile
    internal var pipDismissedWithBackgroundAudioAtMs = 0L
    private var backgroundPrepareRetryCount = 0
    private var currentVideoIdString: String? = null
    private var currentVideoUuid: String? = null
    private var currentVideoRecordId: String? = null
    private var vodRecovery: VodPlaybackRecovery? = null
    private var rewindChannelLogin: String? = null
    private var rewindStartedAt: String? = null
    internal var pendingVideoRestorePositionMs: Long? = null
    internal var pendingVideoRestoreIsLive: Boolean = false
    private var currentLivestreamId: String? = null
    private var currentLivestreamUrl: String? = null
    private var currentChannelLogin: String? = null
    private var currentStreamStartedAtMs: Long = 0L
    private var isCurrentItemLiveStream = false
    private var hasPlayedCurrentStream = false
    private var wasPlayingLive = false
    private var lastLivePlaybackSample: LivePlaybackSample? = null
    private var lastLiveWatchedPositionMs: Long? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private fun clearCurrentVideo() {
        vodRecovery?.cancel()
        vodRecovery = null
        liveRewindRecovery.cancel()
        rewindChannelLogin = null
        rewindStartedAt = null
        pendingVideoRestorePositionMs = null
        currentVideoIdString = null
        currentVideoUuid = null
        currentVideoRecordId = null
    }

    internal val videoRestoreListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (events.containsAny(Player.EVENT_TIMELINE_CHANGED, Player.EVENT_PLAYBACK_STATE_CHANGED)) {
                clampVideoRestore(player)
            }
            if (events.containsAny(Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_POSITION_DISCONTINUITY)) {
                if (events.contains(Player.EVENT_POSITION_DISCONTINUITY)) liveRewindRecovery.cancel()
                recoverLiveRewind(player)
            }
        }
    }

    internal fun recoverLiveRewind(player: Player) {
        val login = rewindChannelLogin
        if (login == null || !player.playWhenReady || player.playbackState != Player.STATE_ENDED) {
            liveRewindRecovery.cancel()
            return
        }
        val uri = player.currentMediaItem?.localConfiguration?.uri ?: return
        val videoId = currentVideoIdString
        val position = player.currentPosition
        liveRewindRecovery.start(login, videoId, rewindStartedAt, position,
            shouldRecover = {
                rewindChannelLogin == login && currentVideoIdString == videoId &&
                    player.currentMediaItem?.localConfiguration?.uri == uri &&
                    player.playWhenReady && player.playbackState == Player.STATE_ENDED &&
                    kotlin.math.abs(player.currentPosition - position) < 1_000L
            },
            reload = { url, resumePosition ->
                val exoPlayer = player as? ExoPlayer ?: return@start
                exoPlayer.setMediaSource(recordingMediaSource(url, player.mediaMetadata), resumePosition)
                exoPlayer.prepare()
            },
        )
    }

    private fun recordingMediaSource(uri: String?, metadata: MediaMetadata): HlsMediaSource =
        HlsMediaSource.Factory(DefaultDataSource.Factory(this, buildHttpDataSourceFactory()))
            .apply { if (vodRecovery != null) setLoadErrorHandlingPolicy(VodLoadErrorHandlingPolicy()) }
            .setPlaylistParserFactory(CustomHlsPlaylistParserFactory())
            .createMediaSource(MediaItem.Builder().setMediaId(uri.orEmpty()).setUri(uri?.toUri()).setMediaMetadata(metadata).build())

    private fun createVodRecovery(player: ExoPlayer, extras: Bundle): VodPlaybackRecovery {
        val vodId = extras.getString(VOD_ID)
        val id = currentVideoIdString
        val uuid = currentVideoUuid
        val login = extras.getString(CHANNEL_LOGIN)
        val channelId = extras.getString(CHANNEL_ID)
        return VodPlaybackRecovery(recoveryScope, resolve = {
            kickRepository.refreshVodPlaybackUrl(vodId, id, uuid, login, channelId)
        }, reload = { url ->
            val currentItem = player.currentMediaItem
            val canReload = currentItem != null && (
                player.playbackState == Player.STATE_IDLE ||
                    (currentItem.mediaId != url && isVodUrlStale(currentItem.mediaId))
                )
            if (canReload) {
                val position = player.currentPosition
                logBufferDebug("VOD recovery at ${position}ms freshUrl=${url != currentItem.mediaId}")
                player.setMediaSource(recordingMediaSource(url, player.mediaMetadata), position)
                player.prepare()
            }
        })
    }

    private fun clampVideoRestore(player: Player) {
        val position = pendingVideoRestorePositionMs ?: return
        val duration = player.duration.takeIf { it != androidx.media3.common.C.TIME_UNSET && it > 0L } ?: return
        pendingVideoRestorePositionMs = null
        if (position >= duration) player.seekTo(if (pendingVideoRestoreIsLive) (duration - 1000L).coerceAtLeast(0L) else 0L)
    }

    private fun clearCurrentLiveStream() {
        currentLivestreamId = null
        currentLivestreamUrl = null
        currentChannelLogin = null
        currentStreamStartedAtMs = 0L
        isCurrentItemLiveStream = false
        hasPlayedCurrentStream = false
        wasPlayingLive = false
        lastLivePlaybackSample = null
        lastLiveWatchedPositionMs = null
    }

    private fun clearAllTrackedPositions() {
        clearCurrentLiveStream()
        clearCurrentVideo()
        offlineVideoId = null
        lastSavedPosition = null
    }

    internal fun handleStartStreamTracking(livestreamId: String?, channelLogin: String?, startedAtMs: Long, url: String? = null) {
        val newLivestreamId = livestreamId?.takeIf { it.isNotBlank() }
        val newChannelLogin = channelLogin?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }
        val newStartedAt = startedAtMs.takeIf { it > 0L }
        val currentStartedAt = currentStreamStartedAtMs.takeIf { it > 0L }
        val sameSource = url == currentLivestreamUrl &&
            !isDifferentLivestream(currentLivestreamId, currentStartedAt, newLivestreamId, newStartedAt)
        val sameBroadcast = hasMatchingLivestreamIdentity(currentLivestreamId, currentStartedAt, newLivestreamId, newStartedAt)
        val isSameLiveStream = isCurrentItemLiveStream && newChannelLogin == currentChannelLogin && (sameSource || sameBroadcast)
        if (!isSameLiveStream) {
            savePosition()
            clearCurrentLiveStream()
        }
        clearCurrentVideo()
        offlineVideoId = null
        lastSavedPosition = null
        isCurrentItemLiveStream = true
        currentChannelLogin = newChannelLogin
        currentLivestreamUrl = url
        if (newLivestreamId != null) {
            currentLivestreamId = newLivestreamId
        }
        if (startedAtMs > 0L) {
            currentStreamStartedAtMs = startedAtMs
        }
    }

    internal fun handleLivePlayingStateChanged(isPlaying: Boolean, player: Player?) {
        if (isPlaying) {
            if (isCurrentItemLiveStream) {
                hasPlayedCurrentStream = true
                wasPlayingLive = true
                if (player != null) captureLiveWatchedPosition(player)
            }
        } else if (wasPlayingLive) {
            if (player != null) captureLiveWatchedPosition(player)
            wasPlayingLive = false
        }
    }

    internal fun applyStreamMetadataUpdate(
        expectedChannelLogin: String?,
        livestreamId: String?,
        startedAtMs: Long,
        player: Player?,
    ) {
        if (!isCurrentItemLiveStream || !matchesActiveChannel(expectedChannelLogin)) return
        val cleanId = livestreamId?.takeIf { it.isNotBlank() }
        val validStartedAt = startedAtMs.takeIf { it > 0L }
        if (isDifferentLivestream(currentLivestreamId, currentStreamStartedAtMs.takeIf { it > 0L }, cleanId, validStartedAt)) return
        val updatedId = cleanId ?: currentLivestreamId
        val updatedStart = validStartedAt ?: currentStreamStartedAtMs
        if (updatedId == currentLivestreamId && updatedStart == currentStreamStartedAtMs) return
        currentLivestreamId = updatedId
        currentStreamStartedAtMs = updatedStart
        if (hasPlayedCurrentStream) {
            if (player?.isPlaying == true) {
                captureLiveWatchedPosition(player)
                startSavePositionTimerIfNeeded()
            }
            savePosition()
        }
    }

    private fun matchesActiveChannel(expectedChannelLogin: String?): Boolean {
        return expectedChannelLogin?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() } == currentChannelLogin
    }

    private fun startSavePositionTimerIfNeeded() {
        val trackable = currentVideoIdString != null || offlineVideoId != null ||
            (isCurrentItemLiveStream && (currentLivestreamId != null || currentStreamStartedAtMs > 0L))
        if (savePositionTimer == null && trackable) {
            savePositionTimer = Timer().apply {
                val _ = scheduleAtFixedRate(30000, 30000) {
                    mainHandler.post {
                        updateSavedPosition()
                    }
                }
            }
        }
    }

    private fun captureLiveWatchedPosition(player: Player): Long? {
        if (!isCurrentItemLiveStream) return null
        val sample = LivePlaybackSample(System.currentTimeMillis(), player.currentLiveOffset)
        lastLivePlaybackSample = sample
        return sample.positionFrom(currentStreamStartedAtMs)?.also { lastLiveWatchedPositionMs = it }
    }
    private var playbackUsageId: String? = null
    private var offlineVideoId: Int? = null
    private lateinit var activeLatencyConfig: LiveLatencyConfig
    private var sleepTimer: Timer? = null
    private var sleepTimerEndTime = 0L
    private var lastSavedPosition: Long? = null
    private var savePositionTimer: Timer? = null
    private var idleStopTimer: Timer? = null
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val recoveryScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val liveRewindRecovery by lazy {
        LiveRewindRecovery(recoveryScope) { login, id, start ->
            kickRepository.getLiveVodInfo(login, id, start, includeDuration = true)
        }
    }
    private val watchOwner by lazy {        KickViewerWatchOwner(
            kickRepository = kickRepository,
            trustManager = trustManager,
            debugLogging = BuildConfig.DEBUG,
            isRewardsEnabled = { prefs().getBoolean(AppConstants.KICK_DAILY_REWARDS_ENABLED, true) },
            isPlaying = { mediaSession?.player?.isPlaying == true },
            rewardsRepository = rewardsRepository,
        )
    }
    private val rewardsPreferenceChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == AppConstants.KICK_DAILY_REWARDS_ENABLED) {
            watchOwner.onRewardsToggle(prefs().getBoolean(AppConstants.KICK_DAILY_REWARDS_ENABLED, true))
        } else if (key == AppConstants.PLAYER_AUDIO_FOCUS) {
            mediaSession?.player?.setAudioAttributes(
                AudioAttributes.DEFAULT, prefs().getBoolean(AppConstants.PLAYER_AUDIO_FOCUS, true),
            )
        }
    }

    private fun startKickViewerWatchIfNeeded() {
        watchOwner.startIfNeeded()
    }

    private fun stopKickViewerWatch() {
        watchOwner.stop()
    }

    /**
     * Stops the service when it has been left paused/idle/errored for 10 minutes,
     * mirroring upstream Xtra's idle auto-stop. SystemUI's persistent session
     * controller must not block the timer (verified on device: 17 controllers while
     * paused), so only a controller from this app's own UID — the in-app player
     * fragment, where the user may intentionally sit on a paused screen — defers it.
     */
    private fun startIdleTimerIfUnused() {
        if (idleStopTimer == null && mediaSession?.player?.isPlaying != true) {
            idleStopTimer = Timer().apply {
                schedule(600000) {
                    Handler(Looper.getMainLooper()).post {
                        // Playback may have resumed between scheduling and this post
                        // (stopIdleTimer cancels the timer, not an already-queued runnable).
                        if (mediaSession?.player?.isPlaying == true) {
                            idleStopTimer = null
                            return@post
                        }
                        if (hasOwnAppController()) {
                            // In-app controller still bound (user parked on the player):
                            // re-arm so we stop once they leave.
                            idleStopTimer = null
                            startIdleTimerIfUnused()
                        } else {
                            savePosition()
                            pauseAllPlayersAndStopSelf()
                        }
                    }
                }
            }
        }
    }

    private fun hasOwnAppController(): Boolean {
        val session = mediaSession ?: return false
        return session.connectedControllers.any { it.uid == Process.myUid() }
    }

    private fun stopIdleTimer() {
        idleStopTimer?.cancel()
        idleStopTimer = null
    }

    private fun saveActiveLiveChannel(channelId: String?, channelLogin: String?) {
        PlaybackTrackingUtils.saveActiveLiveChannel(prefs(), shownNotificationsRepository, ioScope, channelId, channelLogin)
    }

    private fun clearActiveLiveChannel() {
        PlaybackTrackingUtils.clearActiveLiveChannel(prefs())
    }

    private fun isBufferDebugEnabled(): Boolean {
        return BuildConfig.DEBUG && prefs().getBoolean(AppConstants.DEBUG_PLAYER_BUFFER_LOGS, false)
    }

    private fun logBufferDebug(message: String) {
        if (isBufferDebugEnabled()) {
            Log.d(TAG, message)
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        prefs().registerOnSharedPreferenceChangeListener(rewardsPreferenceChangeListener)
        activeLatencyConfig = LiveLatencySettings.resolve(prefs())
        val player = ExoPlayer.Builder(this).apply {
            setLoadControl(LiveLatencySettings.toLoadControl(activeLatencyConfig))
            setAudioAttributes(AudioAttributes.DEFAULT, prefs().getBoolean(AppConstants.PLAYER_AUDIO_FOCUS, true))
            setHandleAudioBecomingNoisy(prefs().getBoolean(AppConstants.PLAYER_HANDLE_AUDIO_BECOMING_NOISY, true))
            setSeekBackIncrementMs(prefs().seekSeconds(AppConstants.PLAYER_REWIND) * 1000L)
            setSeekForwardIncrementMs(prefs().seekSeconds(AppConstants.PLAYER_FORWARD) * 1000L)
            setWakeMode(androidx.media3.common.C.WAKE_MODE_NETWORK)
            // PlaybackRefreshRateController owns window refresh-rate policy (including
            // releasing it when minimized and boosting on scroll); ExoPlayer's default
            // Surface.setFrameRate vote fights high-refresh scrolling in miniplayer mode.
            setVideoChangeFrameRateStrategy(androidx.media3.common.C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
        }.build()
        val rewindSeconds = prefs().seekSeconds(AppConstants.PLAYER_REWIND)
        val forwardSeconds = prefs().seekSeconds(AppConstants.PLAYER_FORWARD)
        val rewindLabel = "${getString(R.string.rewind)} ${getString(R.string.seconds_full, rewindSeconds.toString())}"
        val forwardLabel = "${getString(R.string.forward)} ${getString(R.string.seconds_full, forwardSeconds.toString())}"
        val recordedSeekButtons = notificationSeekButtons(rewindSeconds, forwardSeconds, rewindLabel, forwardLabel)
        val liveSeekButtons = notificationSeekButtons(rewindSeconds, forwardSeconds, rewindLabel, forwardLabel, live = true)
        logBufferDebug(
            "PlaybackService created with latency=${LiveLatencySettings.describe(activeLatencyConfig)}"
        )
        player.addListener(videoRestoreListener)
        player.addListener(
            object : Player.Listener {
                override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
                    val live = player.isCurrentMediaItemLive
                    if (notificationIsLive != live) {
                        notificationIsLive = live
                        mediaSession?.setMediaButtonPreferences(if (live) liveSeekButtons else recordedSeekButtons)
                    }
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    logBufferDebug(
                        "playbackState=${playbackStateName(playbackState)} " +
                            "playWhenReady=${player.playWhenReady} isPlaying=${player.isPlaying} " +
                            "background=$background " +
                            "mediaItemPresent=${player.currentMediaItem != null}"
                    )
                    if (playbackState == androidx.media3.common.Player.STATE_ENDED || playbackState == androidx.media3.common.Player.STATE_IDLE) {
                        stopKickViewerWatch()
                        DiagnosticLogger.logPause(
                            callingContext = this@PlaybackService,
                            source = "PlaybackService.onPlaybackStateChanged",
                            reason = "State changed to ${playbackStateName(playbackState)}",
                            isUserInitiated = false,
                            engine = "Media3",
                            details = "channel=${player.mediaMetadata.artist ?: player.mediaMetadata.title} playWhenReady=${player.playWhenReady} background=$background pos=${player.currentPosition}ms",
                        )
                    }
                }

                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    if (playWhenReady && player.playbackState != Player.STATE_IDLE) {
                        player.currentMediaItem?.mediaId?.let { vodRecovery?.onResume(it) }
                    }
                    logBufferDebug(
                        "playWhenReadyChanged playWhenReady=$playWhenReady reason=$reason " +
                            "background=$background"
                    )
                    if (!playWhenReady) {
                        stopKickViewerWatch()
                        val isUser = reason == androidx.media3.common.Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST
                        val reasonStr = when (reason) {
                            androidx.media3.common.Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST -> "USER_REQUEST"
                            androidx.media3.common.Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS -> "AUDIO_FOCUS_LOSS"
                            androidx.media3.common.Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY -> "AUDIO_BECOMING_NOISY"
                            androidx.media3.common.Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE -> "REMOTE"
                            androidx.media3.common.Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM -> "END_OF_MEDIA_ITEM"
                            else -> "reason_$reason"
                        }
                        DiagnosticLogger.logPause(
                            callingContext = this@PlaybackService,
                            source = "PlaybackService.onPlayWhenReadyChanged",
                            reason = reasonStr,
                            isUserInitiated = isUser,
                            engine = "Media3",
                            details = "channel=${player.mediaMetadata.artist ?: player.mediaMetadata.title} background=$background pos=${player.currentPosition}ms state=${playbackStateName(player.playbackState)}",
                        )
                    }
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    vodRecovery?.onPlayingChanged(isPlaying)
                    logBufferDebug(
                        "isPlayingChanged isPlaying=$isPlaying " +
                            "background=$background " +
                            "currentPosition=${player.currentPosition}"
                    )
                    if (isPlaying) {
                        UsagePing.noteWatchStarted()
                        UsagePing.notePlaybackStarted(this@PlaybackService, KickLivePlayback.ENGINE_EXO_ONLY, playbackUsageId)
                        backgroundPrepareRetryCount = 0
                        startKickViewerWatchIfNeeded()
                        stopIdleTimer()
                        handleLivePlayingStateChanged(isPlaying = true, player = player)
                        startSavePositionTimerIfNeeded()
                    } else {
                        UsagePing.noteWatchStopped(this@PlaybackService)
                        handleLivePlayingStateChanged(isPlaying = false, player = player)
                        if (!player.playWhenReady || player.playbackState != Player.STATE_BUFFERING) {
                            stopKickViewerWatch()
                        }
                        savePositionTimer?.cancel()
                        savePositionTimer = null
                        updateSavedPosition()
                        startIdleTimerIfUnused()
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    stopKickViewerWatch()
                    logPlayerError(error)
                    val httpCode = Media3ErrorUtils.httpResponseCode(error)
                    trackPlaybackError(error)
                    if (httpCode == 403 && vodRecovery != null) {
                        val url = player.currentMediaItem?.mediaId
                        if (url != null && vodRecovery?.recover(url) == true) return
                        if (background) {
                            savePosition()
                            pauseAllPlayersAndStopSelf()
                        }
                        return
                    }
                    val isRecording = currentVideoIdString != null || vodRecovery != null || offlineVideoId != null
                    if (httpCode == 404 && !isRecording) {
                        DiagnosticLogger.w(TAG, "stream 404 terminal error in service, stopping playback")
                        savePosition()
                        clearCurrentLiveStream()
                        player.clearMediaItems()
                        player.stop()
                        if (!background) {
                            // Foreground: the fragment shows its own ended overlay and
                            // will bind a fresh session on retry — release this one so
                            // the notification/session don't outlive the dead stream.
                            pauseAllPlayersAndStopSelf()
                        }
                        return
                    }
                    if (!background && !isRecording && !Media3ErrorUtils.isBehindLiveWindowError(error)) {
                        // Foreground live-stream error: the fragment owns recovery (restart,
                        // fresh-URL retry, offline overlay, network-restored restart) via
                        // its still-bound MediaController. But playWhenReady stays true on
                        // an errored player, and plain pause() leaves the service in the
                        // foreground for Media3's FGS timeout — use the documented
                        // immediate teardown instead. VOD/offline playback is excluded:
                        // those keep the old behavior (fragment-side handling only).
                        DiagnosticLogger.w(TAG, "foreground live playerError terminal, stopping foreground service")
                        savePosition()
                        pauseAllPlayersAndStopSelf()
                        return
                    }
                    if (background) {
                        if (Media3ErrorUtils.isBehindLiveWindowError(error)) {
                            DiagnosticLogger.w(
                                TAG,
                                "behindLiveWindow recovery start background=$background " +
                                    "state=${playbackStateName(player.playbackState)} playWhenReady=${player.playWhenReady} " +
                                    "isPlaying=${player.isPlaying} mediaItemPresent=${player.currentMediaItem != null}"
                            )
                            player.seekToDefaultPosition()
                            player.playWhenReady = true
                            player.prepare()
                            Handler(Looper.getMainLooper()).postDelayed({
                                DiagnosticLogger.w(
                                    TAG,
                                    "behindLiveWindow recovery followup background=$background " +
                                        "state=${playbackStateName(player.playbackState)} playWhenReady=${player.playWhenReady} " +
                                        "isPlaying=${player.isPlaying} error=${player.playerError?.errorCodeName}"
                                )
                            }, 5000L)
                            return
                        }
                        if (error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ||
                            error.errorCodeName == "ERROR_CODE_DECODING_FAILED" ||
                            Media3ErrorUtils.isObsoleteSurfaceError(error) ||
                            error.cause is androidx.media3.exoplayer.mediacodec.MediaCodecDecoderException ||
                            error.cause is android.media.MediaCodec.CodecException) {
                            DiagnosticLogger.w(TAG, "background decoding error on video renderer: disabling video track and clearing surface")
                            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().apply {
                                setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, true)
                            }.build()
                            player.clearVideoSurface()
                        }
                        // Cap prepare() retries so a persistent error (DNS down, 5xx,
                        // timeouts) can't loop error→prepare forever in the background.
                        if (backgroundPrepareRetryCount >= BACKGROUND_PREPARE_MAX_RETRIES) {
                            DiagnosticLogger.w(
                                TAG,
                                "background playerError recovery exhausted after $backgroundPrepareRetryCount prepare() retries, stopping playback"
                            )
                            savePosition()
                            pauseAllPlayersAndStopSelf()
                            return
                        }
                        backgroundPrepareRetryCount += 1
                        DiagnosticLogger.w(
                            TAG,
                            "background playerError recovery via prepare retry=$backgroundPrepareRetryCount " +
                                "code=${error.errorCodeName} " +
                                "state=${playbackStateName(player.playbackState)} playWhenReady=${player.playWhenReady}"
                        )
                        player.prepare()
                    }
                }

                override fun onAudioSessionIdChanged(audioSessionId: Int) {
                    dynamicsProcessing?.let {
                        it.release()
                        dynamicsProcessing = null
                    }
                    if (prefs().getBoolean(AppConstants.PLAYER_AUDIO_COMPRESSOR, false)) {
                        reinitializeDynamicsProcessing(audioSessionId)
                    }
                }
            }
        )
        mediaSession = MediaSession.Builder(
            this,
            MediaNotificationPlayer(player) {
                prefs().getBoolean(AppConstants.PLAYER_SHOW_STREAM_NOTIFICATION_SEEKBAR, true)
            }
        ).apply {
            setMediaButtonPreferences(recordedSeekButtons)
            setSessionActivity(
                PendingIntent.getActivity(
                    this@PlaybackService,
                    REQUEST_CODE_RESUME,
                    Intent(this@PlaybackService, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                        action = MainActivity.INTENT_OPEN_PLAYER
                    },
                    PendingIntent.FLAG_IMMUTABLE
                )
            )
            setCallback(
                object : MediaSession.Callback {
                    override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
                        val connectionResult = super.onConnect(session, controller)
                        return playbackControllerConnection(connectionResult, controller.uid, Process.myUid())
                    }

                    override fun onMediaButtonEvent(session: MediaSession, controller: MediaSession.ControllerInfo, intent: Intent): Boolean {
                        if (handleMediaButtonEvent(session.player, intent)) {
                            return true
                        }
                        return super.onMediaButtonEvent(session, controller, intent)
                    }

                    override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo, customCommand: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
                        if (customCommand.customAction == NOTIFICATION_SEEK_FORWARD && session.player.isCurrentMediaItemLive) {
                            return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
                        }
                        if (handleNotificationSeekCommand(session.player, customCommand.customAction)) {
                            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                        }
                        if (controller.uid != Process.myUid()) {
                            return Futures.immediateFuture(SessionResult(SessionError.ERROR_PERMISSION_DENIED))
                        }
                        return when (customCommand.customAction) {
                            START_STREAM -> {
                                val uri = customCommand.customExtras.getString(URI)
                                playbackUsageId = "stream:${customCommand.customExtras.getString(LIVESTREAM_ID)
                                    ?: customCommand.customExtras.getString(CHANNEL_LOGIN) ?: uri}"
                                val title = customCommand.customExtras.getString(TITLE)
                                val channelName = customCommand.customExtras.getString(CHANNEL_NAME)
                                val channelLogo = customCommand.customExtras.getString(CHANNEL_LOGO)
                                val isKick = customCommand.customExtras.getBoolean(IS_KICK_STREAM, false)
                                    || customCommand.customExtras.getString(IS_KICK_STREAM).equals(AppConstants.KICK, ignoreCase = true)
                                watchOwner.setMetadata(
                                    customCommand.customExtras.getString(CHANNEL_ID)?.takeIf { isKick },
                                    customCommand.customExtras.getString(LIVESTREAM_ID)?.takeIf { isKick },
                                    customCommand.customExtras.getString(CHANNEL_LOGIN)?.takeIf { isKick },
                                )
                                logBufferDebug(
                                    "START_STREAM received channel=$channelName uriPresent=${!uri.isNullOrBlank()}"
                                )
                                DiagnosticLogger.i(
                                    TAG,
                                    "START_STREAM service received channel=$channelName " +
                                        "background=$background " +
                                        "${summarizePlaybackUri(uri)}"
                                )
                                // mark the media3 engine as the last used one so the
                                // headset-button resume receiver stays out of the way
                                prefs().edit { putString(AppConstants.LAST_PLAYBACK_ENGINE, "media3") }
                                if (isKick) {
                                    saveActiveLiveChannel(
                                        customCommand.customExtras.getString(CHANNEL_ID),
                                        customCommand.customExtras.getString(CHANNEL_LOGIN),
                                    )
                                } else {
                                    clearActiveLiveChannel()
                                }
                                stopIdleTimer()
                                handleStartStreamTracking(
                                    livestreamId = customCommand.customExtras.getString(LIVESTREAM_ID),
                                    channelLogin = customCommand.customExtras.getString(CHANNEL_LOGIN),
                                    startedAtMs = customCommand.customExtras.getLong(STREAM_STARTED_AT_MS, 0L),
                                    url = uri,
                                )
                                // A new stream gets its own full retry budget: a partial
                                // count from the previous stream must not shorten it.
                                backgroundPrepareRetryCount = 0
                                val proxyHost = prefs().getString(AppConstants.PROXY_HOST, null)
                                val proxyPort = prefs().getString(AppConstants.PROXY_PORT, null)?.toIntOrNull()
                                val proxyUser = prefs().getString(AppConstants.PROXY_USER, null)
                                val proxyPassword = getProxyPassword()
                                val proxyMultivariantPlaylist = prefs().getBoolean(AppConstants.PROXY_MULTIVARIANT_PLAYLIST, false)
                                val validProxyConfiguration = PlaybackProxyUtils.isValidProxyConfiguration(proxyHost, proxyPort)
                                val streamLatencyConfig = activeLatencyConfig
                                val catchupEnabled = if (isKick) prefs().getBoolean(AppConstants.PLAYER_IVS_LATENCY_CATCHUP, true) else true
                                logBufferDebug("Starting live stream with lowLatencyHls=true latency=${LiveLatencySettings.describe(streamLatencyConfig)} catchupEnabled=$catchupEnabled")
                                if (proxyMultivariantPlaylist && !validProxyConfiguration) {
                                    PlaybackProxyUtils.logInvalidProxyConfiguration("playback_service", proxyHost, proxyPort)
                                }
                                val multivariantPlaylistProxyClient = if (proxyMultivariantPlaylist && validProxyConfiguration) {
                                    val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(proxyHost, proxyPort!!))
                                    okHttpClient.newBuilder().apply {
                                        proxySelector(
                                            object : ProxySelector() {
                                                override fun select(u: URI): List<Proxy> = listOf(proxy, Proxy.NO_PROXY)

                                                override fun connectFailed(u: URI, sa: SocketAddress, e: IOException) {}
                                            }
                                        )
                                        if (!proxyUser.isNullOrBlank() && !proxyPassword.isNullOrBlank()) {
                                            proxyAuthenticator { _, response ->
                                                response.request.newBuilder().header(
                                                    "Proxy-Authorization", Credentials.basic(proxyUser, proxyPassword)
                                                ).build()
                                            }
                                        }
                                    }.build()
                                } else null
                                player.setMediaSource(
                                    HlsMediaSource.Factory(
                                        DefaultDataSource.Factory(
                                            this@PlaybackService,
                                            buildHttpDataSourceFactory(multivariantPlaylistProxyClient).apply {
                                                prefs().getString(AppConstants.PLAYER_STREAM_HEADERS, null)?.let {
                                                    try {
                                                        val json = JSONObject(it)
                                                        hashMapOf<String, String>().apply {
                                                            json.keys().forEach { key ->
                                                                put(key, json.optString(key))
                                                            }
                                                        }
                                                    } catch (e: Exception) {
                                                        null
                                                    }
                                                }?.let {
                                                    setDefaultRequestProperties(it)
                                                }
                                            }
                                        )
                                    ).apply {
                                        setPlaylistParserFactory(CustomHlsPlaylistParserFactory())
                                        setLoadErrorHandlingPolicy(StreamLoadErrorHandlingPolicy())
                                    }.createMediaSource(
                                        MediaItem.Builder().apply {
                                            setMediaId(uri.orEmpty())
                                            setUri(uri?.toUri())
                                            setLiveConfiguration(LiveLatencySettings.toLiveConfiguration(streamLatencyConfig, catchupEnabled))
                                            setMediaMetadata(
                                                MediaMetadata.Builder().apply {
                                                    setTitle(title)
                                                    setArtist(channelName)
                                                    setArtworkUri(channelLogo?.toUri())
                                                }.build()
                                            )
                                        }.build()
                                    )
                                )
                                session.player.volume = prefs().getInt(AppConstants.PLAYER_VOLUME, 100) / 100f
                                session.player.setPlaybackSpeed(1f)
                                session.player.prepare()
                                session.player.playWhenReady = true
                                Handler(Looper.getMainLooper()).postDelayed({
                                    val errorName = session.player.playerError?.errorCodeName
                                    val followupMessage =
                                        "START_STREAM service followup channel=$channelName ${summarizePlaybackUri(uri)} " +
                                            "state=${playbackStateName(session.player.playbackState)} " +
                                            "playWhenReady=${session.player.playWhenReady} isPlaying=${session.player.isPlaying} " +
                                            "error=$errorName"
                                    if (errorName != null) {
                                        DiagnosticLogger.w(TAG, followupMessage)
                                    } else {
                                        DiagnosticLogger.i(TAG, followupMessage)
                                    }
                                }, 5000L)
                                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                            }
                            RETRY_VOD -> {
                                val url = player.currentMediaItem?.mediaId
                                val recovery = vodRecovery
                                if (player.playbackState == Player.STATE_IDLE && recovery?.recovering != true) {
                                    val canRefresh = recovery != null && url != null
                                    val shouldRefresh = canRefresh && (Media3ErrorUtils.httpResponseCode(player.playerError) == 403 || isVodUrlStale(url))
                                    if (shouldRefresh) {
                                        recovery.recover(url, userInitiated = true)
                                    } else {
                                        player.prepare()
                                    }
                                }
                                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                            }
                            START_VIDEO -> {
                                vodRecovery?.cancel()
                                vodRecovery = null
                                liveRewindRecovery.cancel()
                                pendingVideoRestorePositionMs = null
                                val uri = customCommand.customExtras.getString(URI)
                                val title = customCommand.customExtras.getString(TITLE)
                                val channelName = customCommand.customExtras.getString(CHANNEL_NAME)
                                val channelLogo = customCommand.customExtras.getString(CHANNEL_LOGO)
                                watchOwner.clearMetadata()
                                val newId = customCommand.customExtras.getLong(VIDEO_ID).takeIf { it != 0L }
                                val newIdString = customCommand.customExtras.getString(VIDEO_ID_STRING)
                                    ?: newId?.toString()
                                playbackUsageId = "video:${newIdString ?: uri}"
                                val isSameVideo = !newIdString.isNullOrBlank() && newIdString == currentVideoIdString
                                val position = if (isSameVideo && session.player.currentMediaItem != null && !customCommand.customExtras.getBoolean(FORCE_VIDEO_SEEK)) {
                                    session.player.currentPosition
                                } else {
                                    customCommand.customExtras.getLong(PLAYBACK_POSITION)
                                }
                                // mark the media3 engine as the last used one so the
                                // headset-button resume receiver stays out of the way
                                prefs().edit { putString(AppConstants.LAST_PLAYBACK_ENGINE, "media3") }
                                clearActiveLiveChannel()
                                stopIdleTimer()
                                if (!isSameVideo) {
                                    savePosition()
                                    lastSavedPosition = null
                                }
                                clearCurrentLiveStream()
                                currentVideoIdString = newIdString
                                currentVideoUuid = customCommand.customExtras.getString(VIDEO_UUID)
                                currentVideoRecordId = customCommand.customExtras.getString(VIDEO_RECORD_ID)
                                val liveRecording = customCommand.customExtras.getBoolean(LIVE_RECORDING)
                                rewindChannelLogin = customCommand.customExtras.getString(CHANNEL_LOGIN).takeIf { liveRecording }
                                rewindStartedAt = customCommand.customExtras.getString(STREAM_STARTED_AT)
                                offlineVideoId = null
                                // A new item gets its own full retry budget.
                                if (backgroundPrepareRetryCount > 0) backgroundPrepareRetryCount = 0
                                if (!liveRecording && customCommand.customExtras.getBoolean(KICK_VOD)) {
                                    vodRecovery = createVodRecovery(player, customCommand.customExtras)
                                }
                                val staleUrl = uri?.takeIf { vodRecovery != null && isVodUrlStale(it) }
                                if (staleUrl != null) player.stop()
                                val source = recordingMediaSource(uri, MediaMetadata.Builder()
                                    .setTitle(title).setArtist(channelName).setArtworkUri(channelLogo?.toUri()).build())
                                if (vodRecovery != null) player.setMediaSource(source, position) else player.setMediaSource(source)
                                session.player.volume = prefs().getInt(AppConstants.PLAYER_VOLUME, 100) / 100f
                                session.player.setPlaybackSpeed(prefs().getFloat(AppConstants.PLAYER_SPEED, 1f))
                                if (staleUrl != null) {
                                    vodRecovery?.recover(staleUrl)
                                } else {
                                    session.player.prepare()
                                }
                                session.player.playWhenReady = true
                                if (vodRecovery == null) session.player.seekTo(position)
                                pendingVideoRestorePositionMs = position.takeIf { it > 0L }
                                pendingVideoRestoreIsLive = customCommand.customExtras.getBoolean(LIVE_RECORDING)
                                clampVideoRestore(session.player)
                                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                            }
                            START_CLIP -> {
                                val uri = customCommand.customExtras.getString(URI)
                                playbackUsageId = "clip:${customCommand.customExtras.getString(CLIP_ID) ?: uri}"
                                val title = customCommand.customExtras.getString(TITLE)
                                val channelName = customCommand.customExtras.getString(CHANNEL_NAME)
                                val channelLogo = customCommand.customExtras.getString(CHANNEL_LOGO)
                                watchOwner.clearMetadata()
                                savePosition()
                                clearCurrentLiveStream()
                                clearCurrentVideo()
                                offlineVideoId = null
                                lastSavedPosition = null
                                prefs().edit { putString(AppConstants.LAST_PLAYBACK_ENGINE, "media3") }
                                clearActiveLiveChannel()
                                stopIdleTimer()
                                // A new item gets its own full retry budget.
                                if (backgroundPrepareRetryCount > 0) backgroundPrepareRetryCount = 0
                                val dataSourceFactory = DefaultDataSource.Factory(
                                    this@PlaybackService,
                                    buildHttpDataSourceFactory()
                                )
                                val mediaItem = MediaItem.Builder().apply {
                                    setMediaId(uri.orEmpty())
                                    setUri(uri?.toUri())
                                    setMediaMetadata(
                                        MediaMetadata.Builder().apply {
                                            setTitle(title)
                                            setArtist(channelName)
                                            setArtworkUri(channelLogo?.toUri())
                                        }.build()
                                    )
                                }.build()
                                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().apply {
                                    setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, false)
                                    clearOverridesOfType(androidx.media3.common.C.TRACK_TYPE_VIDEO)
                                }.build()
                                val mediaSource = if (uri?.contains(".m3u8", ignoreCase = true) == true) {
                                    HlsMediaSource.Factory(dataSourceFactory).apply {
                                        setPlaylistParserFactory(CustomHlsPlaylistParserFactory())
                                    }.createMediaSource(mediaItem)
                                } else {
                                    ProgressiveMediaSource.Factory(dataSourceFactory).createMediaSource(mediaItem)
                                }
                                player.setMediaSource(mediaSource)
                                session.player.volume = prefs().getInt(AppConstants.PLAYER_VOLUME, 100) / 100f
                                session.player.setPlaybackSpeed(prefs().getFloat(AppConstants.PLAYER_SPEED, 1f))
                                session.player.prepare()
                                session.player.playWhenReady = true
                                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                            }
                            START_OFFLINE_VIDEO -> {
                                val uri = customCommand.customExtras.getString(URI)
                                if (uri.isNullOrBlank()) {
                                    DiagnosticLogger.w(TAG, "START_OFFLINE_VIDEO ignored: missing uri")
                                    Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
                                } else {
                                val title = customCommand.customExtras.getString(TITLE)
                                val channelName = customCommand.customExtras.getString(CHANNEL_NAME)
                                val channelLogo = customCommand.customExtras.getString(CHANNEL_LOGO)
                                watchOwner.clearMetadata()
                                val newId = customCommand.customExtras.getInt(VIDEO_ID).takeIf { it != 0 }
                                playbackUsageId = "offline:${newId ?: uri}"
                                val position = if (offlineVideoId == newId && session.player.currentMediaItem != null) {
                                    session.player.currentPosition
                                } else {
                                    customCommand.customExtras.getLong(PLAYBACK_POSITION)
                                }
                                prefs().edit { putString(AppConstants.LAST_PLAYBACK_ENGINE, "media3") }
                                clearActiveLiveChannel()
                                stopIdleTimer()
                                if (offlineVideoId != newId) {
                                    savePosition()
                                    lastSavedPosition = null
                                }
                                clearCurrentLiveStream()
                                clearCurrentVideo()
                                offlineVideoId = newId
                                // A new item gets its own full retry budget.
                                if (backgroundPrepareRetryCount > 0) backgroundPrepareRetryCount = 0
                                session.player.setMediaItem(
                                    MediaItem.Builder().apply {
                                        setMediaId(uri.orEmpty())
                                        setUri(uri.toUri())
                                        setMediaMetadata(
                                            MediaMetadata.Builder().apply {
                                                setTitle(title)
                                                setArtist(channelName)
                                                setArtworkUri(channelLogo?.toUri())
                                            }.build()
                                        )
                                    }.build()
                                )
                                session.player.volume = prefs().getInt(AppConstants.PLAYER_VOLUME, 100) / 100f
                                session.player.setPlaybackSpeed(prefs().getFloat(AppConstants.PLAYER_SPEED, 1f))
                                session.player.prepare()
                                session.player.playWhenReady = true
                                session.player.seekTo(position)
                                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                                }
                            }
                            UPDATE_CHANNEL_LOGO -> {
                                val logo = customCommand.customExtras.getString(CHANNEL_LOGO)
                                if (!logo.isNullOrBlank() && !KickApiHelper.isDefaultProfilePicture(logo)) {
                                    val currentItem = session.player.currentMediaItem
                                    val currentArtwork = currentItem?.mediaMetadata?.artworkUri?.toString()
                                    if (currentItem != null && currentArtwork != logo) {
                                        val updatedMetadata = currentItem.mediaMetadata.buildUpon()
                                            .setArtworkUri(logo.toUri())
                                            .build()
                                        val updatedItem = currentItem.buildUpon()
                                            .setMediaMetadata(updatedMetadata)
                                            .build()
                                        session.player.replaceMediaItem(session.player.currentMediaItemIndex, updatedItem)
                                    }
                                }
                                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                            }
                            UPDATE_STREAM_METADATA -> {
                                applyStreamMetadataUpdate(
                                    expectedChannelLogin = customCommand.customExtras.getString(CHANNEL_LOGIN),
                                    livestreamId = customCommand.customExtras.getString(LIVESTREAM_ID),
                                    startedAtMs = customCommand.customExtras.getLong(STREAM_STARTED_AT_MS, 0L),
                                    player = session.player,
                                )
                                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                            }
                            TOGGLE_DYNAMICS_PROCESSING -> {
                                if (dynamicsProcessing?.enabled == true) {
                                    dynamicsProcessing?.enabled = false
                                } else {
                                    if (dynamicsProcessing == null) {
                                        reinitializeDynamicsProcessing(player.audioSessionId)
                                    } else {
                                        dynamicsProcessing?.enabled = true
                                    }
                                }
                                val enabled = dynamicsProcessing?.enabled
                                prefs().edit { putBoolean(AppConstants.PLAYER_AUDIO_COMPRESSOR, enabled == true) }
                                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS, bundleOf(
                                    RESULT to enabled
                                )))
                            }
                            STOP_PLAYBACK -> {
                                UsagePing.clearPendingPlaybackError(KickLivePlayback.ENGINE_EXO_ONLY)
                                UsagePing.notePlaybackEnded(KickLivePlayback.ENGINE_EXO_ONLY)
                                DiagnosticLogger.i(TAG, "STOP_PLAYBACK custom command received")
                                watchOwner.clearMetadata()
                                clearActiveLiveChannel()
                                savePosition()
                                clearAllTrackedPositions()
                                stopIdleTimer()
                                session.player.clearMediaItems()
                                session.player.stop()
                                pauseAllPlayersAndStopSelf()
                                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                            }
                            SET_PIP_DISMISSED_BACKGROUND_AUDIO -> {
                                markPipDismissedWithBackgroundAudio()
                                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                            }
                            SET_SLEEP_TIMER -> {
                                val duration = customCommand.customExtras.getLong(DURATION)
                                background = duration != -1L
                                if (background && prefs().getBoolean(AppConstants.PLAYER_DISABLE_BACKGROUND_VIDEO, true)) {
                                    session.player.trackSelectionParameters = session.player.trackSelectionParameters.buildUpon().apply {
                                        setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, true)
                                    }.build()
                                    session.player.clearVideoSurface()
                                }
                                val endTime = sleepTimerEndTime
                                sleepTimer?.cancel()
                                sleepTimerEndTime = 0L
                                if (duration > 0L) {
                                    sleepTimer = Timer().apply {
                                        schedule(duration) {
                                            Handler(Looper.getMainLooper()).post {
                                                savePosition()
                                                mediaSession?.player?.clearMediaItems()
                                                pauseAllPlayersAndStopSelf()
                                            }
                                        }
                                    }
                                    sleepTimerEndTime = System.currentTimeMillis() + duration
                                }
                                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS, bundleOf(
                                    RESULT to endTime
                                )))
                            }
                            GET_QUALITIES -> {
                                val playlist = (session.player.currentManifest as? HlsManifest)?.multivariantPlaylist
                                if (BuildConfig.DEBUG) {
                                    Log.d(
                                        "KickVodQuality",
                                        "service manifest variants=${playlist?.variants?.size ?: 0} " +
                                            "labels=${playlist?.variants?.map { it.format.label }} " +
                                            "videoGroups=${playlist?.videos?.map { "${it.groupId}:${it.name}" }} " +
                                            "urls=${playlist?.variants?.map { it.url.toString() }}"
                                    )
                                }
                                val names = playlist?.variants
                                    ?.map { it.format.label }
                                    ?.takeIf { labels -> labels.size == playlist.variants.size && labels.all { !it.isNullOrBlank() } }
                                    ?.map { it!! }
                                    ?.toTypedArray()
                                if (!names.isNullOrEmpty()) {
                                    if (BuildConfig.DEBUG) {
                                        Log.d("KickVodQuality", "service usingLabels=${names.toList()}")
                                    }
                                    Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS, bundleOf(
                                        NAMES to names,
                                        CODECS to playlist.variants.map { it.format.codecs }.toTypedArray(),
                                        BITRATES to playlist.variants.map { it.format.bitrate }.toIntArray(),
                                        URLS to playlist.variants.map { it.url.toString() }.toTypedArray(),
                                    )))
                                } else {
                                    val variants = playlist?.variants?.mapNotNull { variant ->
                                        val name = playlist.videos.find { it.groupId == variant.videoGroupId }?.name
                                            ?: variant.url.toString()
                                                .substringBeforeLast("/")
                                                .substringAfterLast("/")
                                                .takeIf { it.isNotBlank() && it != "hls" }
                                        name?.let { variant to it }
                                    }
                                    if (BuildConfig.DEBUG) {
                                        Log.d("KickVodQuality", "service usingFallback=${variants?.map { it.second }}")
                                    }
                                    Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS, bundleOf(
                                        NAMES to variants?.map { it.second }?.toTypedArray(),
                                        CODECS to variants?.map { it.first.format.codecs }?.toTypedArray(),
                                        BITRATES to variants?.map { it.first.format.bitrate }?.toIntArray(),
                                        URLS to variants?.map { it.first.url.toString() }?.toTypedArray(),
                                    )))
                                }
                            }
                            GET_DURATION -> {
                                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS, bundleOf(
                                    RESULT to (session.player.currentManifest as? HlsManifest)?.mediaPlaylist?.durationUs?.div(1000)
                                )))
                            }
                            GET_ERROR_CODE -> {
                                // HLS wraps chunk failures two or three levels deep, so only
                                // inspecting the direct cause returned null here — the caller
                                // read 0 and blind-restarted with the same expired URL instead
                                // of refreshing it on 403 or reporting stream-end on 404. The
                                // chain walker below was already present, used only for logging.
                                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS, bundleOf(
                                    RESULT to session.player.playerError?.let { Media3ErrorUtils.httpResponseCode(it) },
                                    VOD_ERROR_HANDLED to (vodRecovery?.recovering == true || session.player.playerError == null),
                                )))
                            }
                            GET_MEDIA_PLAYLIST -> {
                                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS, bundleOf(
                                    RESULT to (session.player.currentManifest as? HlsManifest)?.mediaPlaylist?.tags?.toTypedArray()
                                )))
                            }
                            GET_MULTIVARIANT_PLAYLIST -> {
                                Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS, bundleOf(
                                    RESULT to (session.player.currentManifest as? HlsManifest)?.multivariantPlaylist?.tags?.toTypedArray()
                                )))
                            }
                            else -> super.onCustomCommand(session, controller, customCommand, args)
                        }
                    }
                }
            )
        }.build()
    }

    private fun reinitializeDynamicsProcessing(audioSessionId: Int) {
        val _ = runCatching { dynamicsProcessing?.release() }
        dynamicsProcessing = createVoiceCompressorDynamicsProcessing(audioSessionId, TAG)
    }

    private fun savePosition() = persistPosition(force = true)

    private fun updateSavedPosition() = persistPosition(force = false)

    private fun shouldSkipPeriodicSave(force: Boolean, position: Long): Boolean {
        val savedPosition = lastSavedPosition
        return !force && savedPosition != null && position - savedPosition in 0..2000
    }

    private fun persistPosition(force: Boolean) {
        if (!prefs().getBoolean(AppConstants.PLAYER_USE_VIDEOPOSITIONS, true)) return
        val player = mediaSession?.player
        val vid = currentVideoIdString
        val offId = offlineVideoId
        if (vid != null || offId != null) {
            if (player == null || player.currentTracks.isEmpty) return
            val currentPosition = player.currentPosition
            if (shouldSkipPeriodicSave(force, currentPosition)) return
            if (!::positionWriter.isInitialized) return
            lastSavedPosition = currentPosition
            val saved = vid?.let { VideoPosition(it, currentPosition, currentVideoUuid) }
            val otherIds = listOfNotNull(currentVideoRecordId)
            positionWriter.enqueue {
                if (saved != null && ::playerRepository.isInitialized) {
                    playerRepository.saveVideoPosition(saved, otherIds)
                } else if (offId != null && ::offlineRepository.isInitialized) {
                    offlineRepository.updateVideoPosition(offId, currentPosition)
                }
            }
            return
        }
        val liveId = currentLivestreamId ?: return
        if (!isCurrentItemLiveStream || !hasPlayedCurrentStream) return
        val livePosition = player?.takeIf { it.isPlaying }?.let(::captureLiveWatchedPosition)
            ?: lastLiveWatchedPositionMs
            ?: lastLivePlaybackSample?.positionFrom(currentStreamStartedAtMs)?.also { lastLiveWatchedPositionMs = it }
            ?: return
        if (shouldSkipPeriodicSave(force, livePosition)) return
        if (!::playerRepository.isInitialized || !::positionWriter.isInitialized) return
        lastSavedPosition = livePosition
        val saved = VideoPosition(liveId, livePosition)
        positionWriter.enqueue {
            playerRepository.saveVideoPosition(saved)
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_PLAYBACK) {
            if (intent.getStringExtra(EXTRA_STOP_TOKEN) != STOP_TOKEN) {
                return START_NOT_STICKY
            }
            DiagnosticLogger.i(TAG, "ACTION_STOP_PLAYBACK intent received, stopping service")
            UsagePing.clearPendingPlaybackError(KickLivePlayback.ENGINE_EXO_ONLY)
            watchOwner.clearMetadata()
            clearActiveLiveChannel()
            savePosition()
            clearAllTrackedPositions()
            stopIdleTimer()
            mediaSession?.player?.run {
                clearMediaItems()
                stop()
            }
            pauseAllPlayersAndStopSelf()
            return START_NOT_STICKY
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (consumePipDismissedBackgroundAudioHandoff()) {
            return
        }
        super.onTaskRemoved(rootIntent)
        UsagePing.clearPendingPlaybackError(KickLivePlayback.ENGINE_EXO_ONLY)
        savePosition()
        clearAllTrackedPositions()
        clearActiveLiveChannel()
        pauseAllPlayersAndStopSelf()
    }

    private fun markPipDismissedWithBackgroundAudio() {
        pipDismissedWithBackgroundAudioAtMs = SystemClock.elapsedRealtime()
    }

    // The handoff is only honored for a short window after the PiP window is dismissed;
    // a stale mark must not keep playback alive on an unrelated later task removal.
    private fun consumePipDismissedBackgroundAudioHandoff(): Boolean {
        val at = pipDismissedWithBackgroundAudioAtMs
        pipDismissedWithBackgroundAudioAtMs = 0L
        return at != 0L && SystemClock.elapsedRealtime() - at < PIP_DISMISS_HANDOFF_TTL_MS
    }

    override fun onDestroy() {
        recoveryScope.cancel()
        savePosition()
        clearAllTrackedPositions()
        isRunning = false
        UsagePing.notePlaybackEnded(KickLivePlayback.ENGINE_EXO_ONLY)
        UsagePing.noteWatchStopped(this)
        watchOwner.release()
        clearActiveLiveChannel()
        ioScope.cancel()
        sleepTimer?.cancel()
        sleepTimer = null
        savePositionTimer?.cancel()
        savePositionTimer = null
        idleStopTimer?.cancel()
        idleStopTimer = null
        dynamicsProcessing?.release()
        dynamicsProcessing = null
        mediaSession?.run {
            player.release()
            release()
            mediaSession = null
        }
        prefs().unregisterOnSharedPreferenceChangeListener(rewardsPreferenceChangeListener)
        super.onDestroy()
    }

    internal fun trackPlaybackError(error: PlaybackException) {
        val isExpectedError = Media3ErrorUtils.httpResponseCode(error) == 404 ||
            Media3ErrorUtils.isBehindLiveWindowError(error)
        if (isExpectedError || (offlineVideoId == null && !UsagePing.isNetworkAvailable(this))) {
            UsagePing.clearPendingPlaybackError(KickLivePlayback.ENGINE_EXO_ONLY)
            return
        }
        val retriesExhausted = background && backgroundPrepareRetryCount >= BACKGROUND_PREPARE_MAX_RETRIES
        if (retriesExhausted) {
            UsagePing.notePlaybackError(this, KickLivePlayback.ENGINE_EXO_ONLY)
        } else {
            UsagePing.notePendingPlaybackError(this, KickLivePlayback.ENGINE_EXO_ONLY, playbackUsageId)
        }
    }

    private fun logPlayerError(error: PlaybackException) {
        val responseCode = Media3ErrorUtils.httpResponseCode(error)
        val message = "playerError code=${error.errorCode} name=${error.errorCodeName} " +
            "http=$responseCode background=$background " +
            "message=${error.message}"
        val p = mediaSession?.player
        DiagnosticLogger.logPause(
            callingContext = this,
            source = "PlaybackService.logPlayerError",
            reason = message,
            isUserInitiated = false,
            engine = "Media3",
            details = "pos=${p?.currentPosition ?: -1L}ms playWhenReady=${p?.playWhenReady}",
            throwable = error,
        )
        if (responseCode == 403 || responseCode == 404 ||
            Media3ErrorUtils.isBehindLiveWindowError(error) ||
            (background && Media3ErrorUtils.isObsoleteSurfaceError(error))
        ) {
            DiagnosticLogger.w(TAG, message)
        } else {
            DiagnosticLogger.e(TAG, message, error)
        }
    }


    private fun summarizePlaybackUri(uri: String?): String {
        if (uri.isNullOrBlank()) {
            return "uri=missing"
        }
        return runCatching {
            val parsed = uri.toUri()
            val query = parsed.query
            "uriHost=${parsed.host ?: "unknown"} uriPath=${parsed.path ?: "unknown"} " +
                "queryPresent=${!query.isNullOrBlank()} queryHash=${query.shortHash()} uriHash=${uri.shortHash()}"
        }.getOrDefault("uri=unparseable uriHash=${uri.shortHash()}")
    }

    private fun String?.shortHash(): String {
        return if (isNullOrBlank()) {
            "none"
        } else {
            Integer.toHexString(hashCode())
        }
    }


    class CustomHlsPlaylistParserFactory(): HlsPlaylistParserFactory {
        override fun createPlaylistParser(): ParsingLoadable.Parser<HlsPlaylist> {
            return HlsPlaylistParser()
        }

        override fun createPlaylistParser(multivariantPlaylist: HlsMultivariantPlaylist, previousMediaPlaylist: HlsMediaPlaylist?): ParsingLoadable.Parser<HlsPlaylist> {
            return HlsPlaylistParser(multivariantPlaylist, previousMediaPlaylist)
        }
    }

    private fun buildHttpDataSourceFactory(proxyClient: OkHttpClient? = null): HttpDataSource.Factory {
        val networkLibrary = prefs().getString(AppConstants.NETWORK_LIBRARY, "OkHttp")
        val http = NetworkUtils.resolveHttpEngine(networkLibrary, httpEngine)
        val cronet = NetworkUtils.resolveCronetEngine(networkLibrary, cronetEngine)
        val primary: HttpDataSource.Factory = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= 7 &&
                http is HttpEngine -> HttpEngineDataSource.Factory(http, cronetExecutor)
            cronet != null -> CronetDataSource.Factory(cronet, cronetExecutor)
            else -> {
                if (proxyClient == null) return OkHttpDataSource.Factory(okHttpClient)
                val direct = okHttpClient.newBuilder().followRedirects(false).build()
                val proxy = proxyClient.newBuilder().followRedirects(false).build()
                return ProxyRoutingHttpDataSource.Factory(
                    OkHttpDataSource.Factory(direct), OkHttpDataSource.Factory(proxy), followPlaylistRedirects = true,
                )
            }
        }
        return if (proxyClient != null) {
            ProxyRoutingHttpDataSource.Factory(primary, OkHttpDataSource.Factory(proxyClient))
        } else {
            primary
        }
    }

    companion object {
        private const val TAG = "PlaybackService"
        const val START_STREAM = "startStream"
        const val START_VIDEO = "startVideo"
        const val RETRY_VOD = "retryVod"
        const val START_CLIP = "startClip"
        const val START_OFFLINE_VIDEO = "startOfflineVideo"
        const val STOP_PLAYBACK = "stopPlayback"
        const val TOGGLE_DYNAMICS_PROCESSING = "toggleDynamicsProcessing"
        const val SET_SLEEP_TIMER = "setSleepTimer"
        const val GET_QUALITIES = "getQualities"
        const val GET_DURATION = "getDuration"
        const val GET_ERROR_CODE = "getErrorCode"
        const val GET_MEDIA_PLAYLIST = "getMediaPlaylist"
        const val GET_MULTIVARIANT_PLAYLIST = "getMultivariantPlaylist"
        const val UPDATE_CHANNEL_LOGO = "updateChannelLogo"
        const val UPDATE_STREAM_METADATA = "updateStreamMetadata"
        const val SET_PIP_DISMISSED_BACKGROUND_AUDIO = "setPipDismissedBackgroundAudio"
        const val NOTIFICATION_SEEK_BACK = "notificationSeekBack"
        const val NOTIFICATION_SEEK_FORWARD = "notificationSeekForward"
        const val ACTION_STOP_PLAYBACK = "com.xtrakick.app.ACTION_STOP_PLAYBACK"
        private const val EXTRA_STOP_TOKEN = "stop_token"
        private val STOP_TOKEN = java.util.UUID.randomUUID().toString()
        private const val PIP_DISMISS_HANDOFF_TTL_MS = 15_000L

        @Volatile
        var isRunning: Boolean = false
            private set

        fun stopService(context: Context) {
            if (!isRunning) return
            try {
                val intent = Intent(context, PlaybackService::class.java).apply {
                    action = ACTION_STOP_PLAYBACK
                    putExtra(EXTRA_STOP_TOKEN, STOP_TOKEN)
                }
                context.startService(intent)
            } catch (e: Exception) {
                DiagnosticLogger.w(TAG, "Failed to send stop to PlaybackService", e)
            }
        }

        const val RESULT = "result"
        const val URI = "uri"
        const val VIDEO_ID = "videoId"
        const val VIDEO_ID_STRING = "videoIdString"
    const val VOD_ID = "vodId"
    const val KICK_VOD = "kickVod"
    const val VOD_ERROR_HANDLED = "vodErrorHandled"
        const val VIDEO_UUID = "videoUuid"
        const val VIDEO_RECORD_ID = "videoRecordId"
        const val FORCE_VIDEO_SEEK = "forceVideoSeek"
        const val LIVE_RECORDING = "liveRecording"
        const val CLIP_ID = "clipId"
        const val PLAYBACK_POSITION = "playbackPosition"
        const val TITLE = "title"
        const val CHANNEL_NAME = "channelName"
        const val CHANNEL_LOGO = "channelLogo"
        const val CHANNEL_ID = "channelId"
        const val CHANNEL_LOGIN = "channelLogin"
        const val LIVESTREAM_ID = "livestreamId"
        const val STREAM_STARTED_AT_MS = "streamStartedAtMs"
        const val STREAM_STARTED_AT = "streamStartedAt"
        const val IS_KICK_STREAM = "isKickStream"
        const val DURATION = "duration"
        const val NAMES = "names"
        const val CODECS = "codecs"
        const val BITRATES = "bitrates"
        const val URLS = "urls"

        const val REQUEST_CODE_RESUME = 2

        /** Max background error→prepare() recovery attempts before giving up. */
        private const val BACKGROUND_PREPARE_MAX_RETRIES = 5

        private fun playbackStateName(playbackState: Int): String {
            return when (playbackState) {
                Player.STATE_IDLE -> "IDLE"
                Player.STATE_BUFFERING -> "BUFFERING"
                Player.STATE_READY -> "READY"
                Player.STATE_ENDED -> "ENDED"
                else -> playbackState.toString()
            }
        }
    }
}
