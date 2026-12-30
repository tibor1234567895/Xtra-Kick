package com.xtrakick.app.ui.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.audiofx.DynamicsProcessing
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.content.edit
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.DefaultMediaNotificationProvider
import coil3.imageLoader
import com.xtrakick.app.util.DiagnosticLogger
import coil3.request.Disposable
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.toBitmap
import com.amazonaws.ivs.player.Quality
import com.xtrakick.app.BuildConfig
import com.amazonaws.ivs.player.MediaPlayer
import com.amazonaws.ivs.player.Player
import com.amazonaws.ivs.player.PlayerException
import com.amazonaws.ivs.player.Source
import com.xtrakick.app.R
import com.xtrakick.app.model.VideoPosition
import com.xtrakick.app.model.ui.Stream
import com.xtrakick.app.repository.KickRepository
import com.xtrakick.app.repository.KickRewardsRepository
import com.xtrakick.app.repository.PlayerRepository
import com.xtrakick.app.repository.ShownNotificationsRepository
import com.xtrakick.app.ui.main.MainActivity
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.IncognitoMode
import com.xtrakick.app.util.isDeviceLockedOrScreenOff
import com.xtrakick.app.util.KickApiHelper
import com.xtrakick.app.util.NetworkMonitor
import com.xtrakick.app.util.UsagePing
import com.xtrakick.app.util.playerDefaultQuality
import com.xtrakick.app.util.prefs
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import javax.inject.Inject
import javax.net.ssl.X509TrustManager

@OptIn(UnstableApi::class)
@AndroidEntryPoint
class IvsPlayerService : Service() {

    @Inject
    lateinit var networkMonitor: NetworkMonitor

    @Inject
    lateinit var kickRepository: KickRepository

    @Inject
    lateinit var shownNotificationsRepository: ShownNotificationsRepository

    @Inject
    lateinit var rewardsRepository: KickRewardsRepository

    @Inject
    lateinit var playerRepository: PlayerRepository

    @Inject
    lateinit var positionWriter: PlaybackPositionWriter

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val recoveryScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var endedCheck: Job? = null
    private var lastEndedRetryMs = -20_000L
    private var endedRetryCount = 0
    private val liveRewindRecovery by lazy {
        LiveRewindRecovery(recoveryScope) { login, id, start ->
            kickRepository.getLiveVodInfo(login, id, start, includeDuration = true)
        }
    }

    @Inject
    @JvmField
    var trustManager: X509TrustManager? = null

    private fun playerDebugLog(message: String) {
        if (BuildConfig.DEBUG && prefs().getBoolean(AppConstants.DEBUG_PLAYER_BUFFER_LOGS, false)) {
            Log.d(TAG, message)
        }
    }

    private fun playerDebugWarn(message: String) {
        if (BuildConfig.DEBUG && prefs().getBoolean(AppConstants.DEBUG_PLAYER_BUFFER_LOGS, false)) {
            Log.w(TAG, message)
        }
    }

    @Volatile var player: Player? = null
        private set

    var title: String? = null
        private set
    var channelName: String? = null
        private set
    var channelLogo: String? = null
        private set
    var currentUrl: String? = null
        private set

    private var session: MediaSession? = null
    private var notificationManager: NotificationManager? = null
    private var applicationHandler: Handler? = null
    private var currentArtworkBitmap: Bitmap? = null
    private var loadedArtworkUrl: String? = null
    private var loadingArtworkUrl: String? = null
    private var artworkDisposable: Disposable? = null
    private var backgroundPlaybackEnabled = false
    @Volatile
    internal var pipDismissedWithBackgroundAudioAtMs = 0L
    private var lastNotifiedTitle: String? = null
    private var lastNotifiedChannel: String? = null
    private var lastNotifiedPlaying: Boolean? = null
    private var lastNotifiedOngoing: Boolean? = null
    private var lastNotifiedArtworkUrl: String? = null
    private var foregroundAttemptedInStartCommand = false
    private var hasStablePlayback = false
    private var playbackRequested = false
    private var isPaused = false
    private var retryCount = 0
    // The service owns errors received without a fragment until recovery or source replacement.
    // A rebind cannot replay the missed callback, and a pause only defers the reload.
    private class PendingReload(val url: String)
    private var pendingReload: PendingReload? = null
    private var startedAtMs = 0L
    private var isLiveRewound = false
    private var currentLivestreamId: String? = null
    private var currentChannelLogin: String? = null
    private var pendingRewindSeekPositionMs: Long? = null
    private var recoverySeekPositionMs: Long? = null
    private var hasPlayedCurrentStream = false
    private var wasPlayingLive = false
    private var lastLivePlaybackSample: LivePlaybackSample? = null
    private var lastLiveWatchedPositionMs: Long? = null
    private var lastSavedLivePositionMs: Long? = null
    private var chatOnly = false
    private var surfaceAttached = false
    private var attachedSurfaceRef: android.view.Surface? = null
    private var suspendedByFocusLoss = false
    private var volumeBeforeDuck: Float? = null
    private var deadStreamWatchdog: Runnable? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wifiLockSafetyRunnable: Runnable? = null
    private var dynamicsProcessing: DynamicsProcessing? = null

    private val playerHandler = Handler(Looper.getMainLooper())
    private val sleepTimerAction = Runnable { stopPlayback() }

    internal fun setSleepTimer(durationMs: Long) {
        playerHandler.removeCallbacks(sleepTimerAction)
        if (durationMs > 0) playerHandler.postDelayed(sleepTimerAction, durationMs)
    }
    private var servicePlayerListener: Player.Listener? = null
    @Volatile private var destroying = false
    @Volatile private var watchPlaybackActive = false

    fun runPlayerOp(opName: String, block: (Player) -> Unit) {
        val current = player ?: return
        playerHandler.post {
            if (destroying || player !== current) return@post
            try {
                block(current)
            } catch (e: Exception) {
                playerDebugWarn("player op $opName failed: ${e.message}")
            }
        }
    }

    /**
     * Warms an IVS source (playlists fetched, nothing playing). A later [playStream] or
     * backoff retry for the same URL swaps it in via loadSource(), saving 1-2 playlist
     * round trips. Capped; evicted on tune-away/stop/destroy.
     */
    private val preloadedSources = LinkedHashMap<String, Source>()

    fun preloadStream(url: String) {
        if (url.isBlank()) return
        runPlayerOp("preload") { player ->
            val mediaPlayer = player as? MediaPlayer ?: return@runPlayerOp
            synchronized(preloadedSources) {
                if (preloadedSources.containsKey(url)) return@runPlayerOp
            }
            try {
                mediaPlayer.preload(
                    Uri.parse(url),
                    object : Source.Listener {
                        override fun onLoad(source: Source) {
                            val stale = synchronized(preloadedSources) {
                                if (destroying || this@IvsPlayerService.player !== mediaPlayer) {
                                    true
                                } else {
                                    val existing = preloadedSources.put(url, source)
                                    if (existing != null && existing !== source) {
                                        releaseSourceQuietly(existing)
                                    }
                                    while (preloadedSources.size > MAX_PRELOADED_SOURCES) {
                                        val oldest = preloadedSources.keys.firstOrNull()
                                        val removed = oldest?.let { preloadedSources.remove(it) }
                                        if (removed != null) releaseSourceQuietly(removed) else break
                                    }
                                    false
                                }
                            }
                            if (stale) {
                                releaseSourceQuietly(source)
                                return
                            }
                            playerDebugLog("preloaded url=$url")
                        }

                        override fun onError(error: Source.LoadError) {
                            playerDebugLog(
                                "preload failed url=$url type=${error.errorType} code=${error.code} message=${error.message}"
                            )
                        }
                    }
                )
            } catch (e: Exception) {
                playerDebugWarn("preload failed: ${e.message}")
            }
        }
    }

    /** Player-executor only. True when a warm source was used. */
    private fun usePreloadedSource(player: Player, url: String): Boolean {
        val cached = synchronized(preloadedSources) { preloadedSources[url] } ?: return false
        val mediaPlayer = player as? MediaPlayer ?: return false
        return try {
            mediaPlayer.loadSource(cached)
            playerDebugLog("playStream using preloaded source url=$url")
            true
        } catch (e: Exception) {
            playerDebugWarn("preloaded loadSource failed, falling back to load: ${e.message}")
            synchronized(preloadedSources) {
                if (preloadedSources[url] === cached) preloadedSources.remove(url)
            }
            releaseSourceQuietly(cached)
            false
        }
    }

    /** Called on the SDK main-looper owner to keep load/play ordering. */
    private fun evictPreloadedSources() {
        val evicted = synchronized(preloadedSources) {
            val all = preloadedSources.values.toList()
            preloadedSources.clear()
            all
        }
        evicted.forEach(::releaseSourceQuietly)
    }

    private fun releaseSourceQuietly(source: Source) {
        try {
            source.release()
        } catch (_: Exception) {
        }
    }
    interface MultiPovDelegate {
        fun isPlaying(): Boolean
        fun hasAnyPlaying(): Boolean
        fun onPlay()
        fun onPause()
    }

    private var multiPovDelegate: MultiPovDelegate? = null
    private val multiPovWatchCoordinator: MultiPovWatchCoordinator by lazy {
        MultiPovWatchCoordinator { key, initialPollRewards ->
            KickViewerWatchOwner(
                kickRepository = kickRepository,
                trustManager = trustManager,
                debugLogging = BuildConfig.DEBUG,
                isRewardsEnabled = kickRepository::isWatchTrackingEnabled,
                isPlaying = { multiPovDelegate != null && multiPovWatchCoordinator.isActive(key) },
                rewardsRepository = rewardsRepository,
                pollRewards = initialPollRewards,
            )
        }
    }

    fun attachMultiPovSession(delegate: MultiPovDelegate) {
        cancelLiveRecovery()
        multiPovDelegate = delegate
        runPlayerOp("multipov-attach-pause-solo") { it.pause() }
        stopKickViewerWatch()
        watchOwner.clearMetadata()
        evictPreloadedSources()
        disarmDeadStreamWatchdog()
        disarmIdleStop()
    }

    fun detachMultiPovSession() {
        if (multiPovDelegate == null) return
        multiPovDelegate = null
        releasePlaybackLocks()
        stopKickViewerWatch()
        multiPovWatchCoordinator.clear()
        clearActiveLiveChannel()
        dismissMediaNotificationAndSession()
        stopSelf()
    }

    fun updateMultiPovSession(
        focusedStream: Stream?,
        focusedUrl: String?,
        focusedPlaying: Boolean,
        anyPlaying: Boolean,
        activeKickWatchTargets: List<MultiPovWatchCoordinator.Target>,
    ) {
        if (multiPovDelegate == null) return
        this.currentUrl = focusedUrl
        this.title = focusedStream?.title?.trim()
        this.channelName = focusedStream?.channelName ?: focusedStream?.channelLogin
        this.channelLogo = focusedStream?.channelLogo
        if (channelLogo != loadedArtworkUrl) {
            currentArtworkBitmap = null
            loadedArtworkUrl = null
        }
        val isKick = focusedStream?.source.equals(AppConstants.KICK, true) || focusedStream?.channelId != null
        val channelId = focusedStream?.channelId.takeIf { isKick }
        val channelLogin = (focusedStream?.channelLogin ?: focusedStream?.channelName).takeIf { isKick }
        this.startedAtMs = focusedStream?.startedAt?.let { KickApiHelper.parseIso8601DateUTC(it) } ?: 0L
        playbackUsageId = focusedStream?.id ?: channelLogin ?: channelId ?: focusedUrl
        saveActiveLiveChannel(channelId, channelLogin)

        // All MultiPOV Kick watch sockets are managed in one coordinator (never solo watchOwner).
        watchPlaybackActive = false
        multiPovWatchCoordinator.sync(activeKickWatchTargets)

        if (focusedPlaying) {
            requestAudioFocus()
        } else {
            abandonAudioFocus()
        }
        if (anyPlaying) {
            UsagePing.noteWatchStarted()
            UsagePing.notePlaybackStarted(this, KickLivePlayback.ENGINE_IVS, playbackUsageId)
            acquirePlaybackLocks()
        } else {
            UsagePing.noteWatchStopped(this)
            releasePlaybackLocks()
        }
        updatePlaybackState()
        updateNotification()
    }

    private val watchOwner by lazy {
        KickViewerWatchOwner(
            kickRepository = kickRepository,
            trustManager = trustManager,
            debugLogging = BuildConfig.DEBUG,
            isRewardsEnabled = kickRepository::isWatchTrackingEnabled,
            isPlaying = { watchPlaybackActive },
            rewardsRepository = rewardsRepository,
        )
    }
    private val rewardsPreferenceChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == AppConstants.KICK_DAILY_REWARDS_ENABLED || key == IncognitoMode.KEY) {
            val enabled = kickRepository.isWatchTrackingEnabled()
            watchOwner.onRewardsToggle(enabled)
            multiPovWatchCoordinator.onRewardsToggle(enabled)
        } else if (key == AppConstants.PLAYER_AUDIO_FOCUS) {
            if (prefs().getBoolean(AppConstants.PLAYER_AUDIO_FOCUS, true)) {
                if (playbackRequested && !isPaused) requestAudioFocus()
            } else {
                abandonAudioFocus()
                if (suspendedByFocusLoss && playbackRequested) play()
            }
        }
    }

    private fun startKickViewerWatchIfNeeded() {
        watchOwner.startIfNeeded()
    }

    private fun stopKickViewerWatch() {
        watchPlaybackActive = false
        watchOwner.stop()
    }

    private var playbackUsageId: String? = null

    fun setKickViewerMetadata(channelId: String?, livestreamId: String?, channelLogin: String?) {
        playbackUsageId = livestreamId ?: channelLogin ?: channelId ?: currentUrl
        watchOwner.setMetadata(channelId, livestreamId, channelLogin)
    }
    private var dynamicsProcessingAudioSessionId: Int? = null
    private var becomingNoisyReceiver: BroadcastReceiver? = null
    private var audioManager: AudioManager? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var idleStopRunnable: Runnable? = null
    private val liveSeekbarTicker: Runnable = object : Runnable {
        override fun run() {
            val ivsPlayer = player
            if (ivsPlayer != null && ivsPlayer.state == Player.State.PLAYING) {
                // keep the synthetic live timeline (stream uptime) in sync with the session
                updatePlaybackState()
                updateMetadata()
                saveLivePosition(force = false)
                applicationHandler?.postDelayed(this, 30_000L)
            }
        }
    }

    private fun clearLivePositionTracking() {
        cancelLiveRecovery()
        lastEndedRetryMs = -20_000L
        endedRetryCount = 0
        liveRewindRecovery.cancel()
        recoverySeekPositionMs = null
        currentLivestreamId = null
        currentChannelLogin = null
        pendingRewindSeekPositionMs = null
        hasPlayedCurrentStream = false
        wasPlayingLive = false
        lastLivePlaybackSample = null
        lastLiveWatchedPositionMs = null
        lastSavedLivePositionMs = null
    }

    private fun matchesActiveChannel(expectedChannelLogin: String?): Boolean {
        if (currentUrl == null) return false
        val normalizedExpected = expectedChannelLogin?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }
        return normalizedExpected == currentChannelLogin
    }

    internal fun handleLivePositionStateChange(state: Player.State) {
        if (state == Player.State.PLAYING) {
            hasPlayedCurrentStream = true
            wasPlayingLive = true
            if (!isLiveRewound) captureLiveWatchedPosition()
        } else if (wasPlayingLive) {
            saveLivePosition(force = true)
            wasPlayingLive = false
        }
    }

    internal fun handleSeekCompleted(position: Long) {
        if (isLiveRewound && position >= 0L) {
            pendingRewindSeekPositionMs = null
            lastLiveWatchedPositionMs = position
            if (hasPlayedCurrentStream) {
                saveLivePosition(force = true, completedRewindPositionMs = position)
            }
        }
        recoverLiveRewind()
    }

    fun noteRewindSeek(positionMs: Long) {
        if (isLiveRewound) {
            liveRewindRecovery.cancel()
            pendingRewindSeekPositionMs = positionMs.coerceAtLeast(0L)
        }
    }

    internal fun recoverLiveRewind(): Boolean {
        val login = currentChannelLogin ?: return false
        val ivsPlayer = player ?: return false
        if (!isLiveRewound || !canResumePlayback() || ivsPlayer.state != Player.State.ENDED) {
            liveRewindRecovery.cancel()
            return false
        }
        val url = currentUrl
        val position = ivsPlayer.position
        liveRewindRecovery.start(login, currentLivestreamId, startedAtMs.takeIf { it > 0L }?.let {
            java.time.Instant.ofEpochMilli(it).toString()
        }, position,
            shouldRecover = {
                isLiveRewound && currentUrl == url && currentChannelLogin == login &&
                    canResumePlayback() &&
                    ivsPlayer.state == Player.State.ENDED && kotlin.math.abs(ivsPlayer.position - position) < 1_000L
            },
            reload = { newUrl, resumePosition ->
                currentUrl = newUrl
                pendingRewindSeekPositionMs = resumePosition
                recoverySeekPositionMs = resumePosition
                runPlayerOp("rewind-refresh") {
                    it.load(Uri.parse(newUrl))
                    it.play()
                }
            },
            onFinished = { if (boundClients == 0) stopPlaybackForGood() },
        )
        return position > 0L
    }

    private fun canResumePlayback(): Boolean = playbackRequested && !isPaused && !suspendedByFocusLoss

    // onUnbind can arrive after the fragment has removed its listener.
    private val fragmentHandlesRecovery: Boolean
        get() = boundClients > 0 && !backgroundPlaybackEnabled

    private fun cancelLiveRecovery() {
        endedCheck?.cancel()
        pendingReload = null
    }

    internal fun needsEmptyPlayerRecovery(): Boolean =
        player?.state == Player.State.IDLE && canResumeAfterBackground() && pendingReload == null

    internal fun canResumeAfterBackground(): Boolean =
        !suspendedByFocusLoss && (!isPaused || playbackRequested)

    private fun canRecoverLive(): Boolean =
        !isLiveRewound && multiPovDelegate == null && canResumePlayback()

    internal fun shouldRecoverLiveEndInFragment(): Boolean =
        canRecoverLive() && !isBackgroundEndCheckActive()

    internal sealed interface BackgroundEndProbe {
        data class Live(val livestreamId: String?, val playbackUrl: String?, val startedAtMs: Long? = null) : BackgroundEndProbe
        data object Offline : BackgroundEndProbe
        data object TransientError : BackgroundEndProbe
    }

    internal fun isBackgroundEndCheckActive(): Boolean = endedCheck?.isActive == true

    fun ensureForegroundPromotion() {
        val hasContent = currentUrl != null || multiPovDelegate != null
        if (lastNotifiedPlaying == null && playbackRequested && hasContent) {
            updateNotification()
        }
    }

    // As in the foreground, an ENDED event alone does not establish that the broadcast went offline.
    internal fun checkBackgroundEnd(
        probeLive: suspend (String) -> BackgroundEndProbe = { login ->
            val channel = kickRepository.getChannel(login, prefetchBadgeCatalog = false, forceRefresh = true)
            val stream = channel.livestream
            if (stream != null) {
                BackgroundEndProbe.Live(
                    stream.id?.toString(),
                    stream.playbackUrl ?: channel.playbackUrl,
                    stream.createdAt?.let(KickApiHelper::parseIso8601DateUTC),
                )
            } else {
                BackgroundEndProbe.Offline
            }
        },
    ): Boolean {
        // Focus may return after a rebind. The new listener never saw the original ENDED event.
        if (!canRecoverLive() || !hasStablePlayback) return false
        val login = currentChannelLogin ?: return false
        val url = currentUrl ?: return false
        if (endedCheck?.isActive == true) return true
        if (SystemClock.elapsedRealtime() - lastEndedRetryMs >= 20_000L) endedRetryCount = 0
        if (endedRetryCount >= 2) return false
        endedCheck = recoveryScope.launch(Dispatchers.Main) {
            if (endedRetryCount > 0) delay(1_000L)
            val probe = try {
                withTimeoutOrNull(5_000L) { probeLive(login) } ?: BackgroundEndProbe.TransientError
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                BackgroundEndProbe.TransientError
            }
            val current = player ?: return@launch
            if (destroying || !canRecoverLive() || current.state != Player.State.ENDED) return@launch
            if (currentUrl != url || currentChannelLogin != login) return@launch
            val reloadUrl = when (probe) {
                is BackgroundEndProbe.Offline -> {
                    DiagnosticLogger.i(TAG, "IVS background ended probe=offline")
                    stopPlaybackForGood()
                    return@launch
                }
                is BackgroundEndProbe.Live -> {
                    val start = startedAtMs.takeIf { it > 0L }
                    when {
                        hasMatchingLivestreamIdentity(currentLivestreamId, start, probe.livestreamId, probe.startedAtMs) ->
                            probe.playbackUrl?.takeIf { it.isNotBlank() } ?: url
                        isDifferentLivestream(currentLivestreamId, start, probe.livestreamId, probe.startedAtMs) -> {
                            stopPlaybackForGood()
                            return@launch
                        }
                        // Missing identity permits a retry only on the original source.
                        else -> url
                    }
                }
                is BackgroundEndProbe.TransientError -> {
                    DiagnosticLogger.i(TAG, "IVS background ended probe=transient_error retryingCurrentUrl=true")
                    url
                }
            }
            lastEndedRetryMs = SystemClock.elapsedRealtime()
            endedRetryCount++
            pendingReload = null
            try {
                current.load(Uri.parse(reloadUrl))
                if (reloadUrl != url) {
                    currentUrl = reloadUrl
                    val _ = runCatching { prefs().edit { putString(AppConstants.LAST_PLAYBACK_URL, reloadUrl) } }
                }
                current.play()
            } catch (e: Exception) {
                playerDebugWarn("background-live-ended failed: ${e.message}")
                stopPlaybackForGood()
            }
        }
        return true
    }

    private fun applyRecoverySeek() {
        val position = recoverySeekPositionMs ?: return
        val ivsPlayer = player ?: return
        val duration = ivsPlayer.duration
        if (duration <= 0L && ivsPlayer.state != Player.State.PLAYING) return
        recoverySeekPositionMs = null
        val target = if (duration > 0L) position.coerceAtMost((duration - 1_000L).coerceAtLeast(0L)) else position
        runPlayerOp("rewind-refresh-seek") { it.seekTo(target) }
    }

    private fun captureLiveWatchedPosition(): Long? {
        if (chatOnly || multiPovDelegate != null) return null
        val sample = LivePlaybackSample(System.currentTimeMillis(), player?.liveLatency ?: 0L)
        lastLivePlaybackSample = sample
        return sample.positionFrom(startedAtMs)?.also { lastLiveWatchedPositionMs = it }
    }

    internal fun saveLivePosition(force: Boolean, completedRewindPositionMs: Long? = null) {
        if (chatOnly || multiPovDelegate != null || !hasPlayedCurrentStream) return
        val ivsPlayer = player
        val liveActive = ivsPlayer?.state == Player.State.PLAYING && !isPaused
        val position = when {
            isLiveRewound -> resolveLiveVodPositionMs(
                startedAtMs = startedAtMs,
                isLiveRewound = true,
                rewoundPositionMs = completedRewindPositionMs ?: pendingRewindSeekPositionMs
                    ?: ivsPlayer?.position?.takeIf { it >= 0L && (it != 0L || (lastLiveWatchedPositionMs ?: 0L) == 0L) }
                    ?: lastLiveWatchedPositionMs,
            )?.also { lastLiveWatchedPositionMs = it }
            liveActive || wasPlayingLive -> captureLiveWatchedPosition() ?: lastLiveWatchedPositionMs
            else -> lastLiveWatchedPositionMs
                ?: lastLivePlaybackSample?.positionFrom(startedAtMs)?.also { lastLiveWatchedPositionMs = it }
        } ?: return
        if (!prefs().getBoolean(AppConstants.PLAYER_USE_VIDEOPOSITIONS, true)) return
        val liveId = currentLivestreamId?.takeIf { it.isNotBlank() } ?: return
        val previous = lastSavedLivePositionMs
        if (!force && previous != null && position - previous in 0..2000) return
        lastSavedLivePositionMs = position
        if (!::playerRepository.isInitialized || !::positionWriter.isInitialized) return
        val saved = VideoPosition(liveId, position)
        positionWriter.enqueue {
            playerRepository.saveVideoPosition(saved)
        }
    }
    fun onUserVolumeChanged(volume: Float) {
        if (volumeBeforeDuck != null) {
            volumeBeforeDuck = if (volume <= 0f) null else volume
        }
    }

    private fun restoreDuckedVolume() {
        val volume = volumeBeforeDuck ?: return
        volumeBeforeDuck = null
        runPlayerOp("audiofocus-restore-volume") { it.setVolume(volume) }
    }

    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                DiagnosticLogger.logNonUiPause(
                    this@IvsPlayerService,
                    "IvsPlayerService.audioFocus",
                    "AUDIOFOCUS_LOSS",
                    "state=${player?.state} latency=${player?.liveLatency}ms channel=$channelName"
                )
                // Permanent loss: clear the request so the idle timer can reclaim the
                // service and a later AUDIOFOCUS_GAIN doesn't auto-resume. Restore the
                // volume first — CAN_DUCK may have ducked it, and a manual resume from
                // the notification would otherwise play at 20%.
                suspendedByFocusLoss = false
                pause(clearPlaybackRequest = true)
                updatePlaybackState()
                updateNotification()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                DiagnosticLogger.logNonUiPause(
                    this@IvsPlayerService,
                    "IvsPlayerService.audioFocus",
                    "AUDIOFOCUS_LOSS_TRANSIENT",
                    "state=${player?.state} latency=${player?.liveLatency}ms channel=$channelName"
                )
                suspendedByFocusLoss = true
                pause(clearPlaybackRequest = false)
                updatePlaybackState()
                updateNotification()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                if (volumeBeforeDuck == null) {
                    val volume = player?.volume ?: (prefs().getInt(AppConstants.PLAYER_VOLUME, 100) / 100f)
                    volumeBeforeDuck = volume
                    runPlayerOp("audiofocus-duck") { it.setVolume(volume * 0.2f) }
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                val resume = suspendedByFocusLoss && playbackRequested
                suspendedByFocusLoss = false
                restoreDuckedVolume()
                if (resume) play()
            }
        }
    }

    private fun requestAudioFocus(): Boolean {
        if (!prefs().getBoolean(AppConstants.PLAYER_AUDIO_FOCUS, true)) {
            return true
        }
        val am = audioManager ?: (getSystemService(Context.AUDIO_SERVICE) as AudioManager).also { audioManager = it }
        val focusRequest = audioFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener(audioFocusChangeListener)
            .build().also { audioFocusRequest = it }
        val result = am.requestAudioFocus(focusRequest)
        return result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonAudioFocus() {
        restoreDuckedVolume()
        val am = audioManager ?: return
        audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
    }

    private fun isDeviceLockedOrScreenOff(): Boolean = applicationContext.isDeviceLockedOrScreenOff()

    private fun acquirePlaybackLocks() {
        // Only hold locks while actively playing/buffering — safety timeout on both
        // (re-acquired on each state change while playback continues).
        wakeLock?.takeUnless { it.isHeld }?.acquire(WAKE_LOCK_TIMEOUT_MS)
        wifiLock?.takeUnless { it.isHeld }?.acquire()
        armWifiLockSafetyTimeout()
    }

    private fun releasePlaybackLocks() {
        disarmWifiLockSafetyTimeout()
        wakeLock?.takeIf { it.isHeld }?.release()
        wifiLock?.takeIf { it.isHeld }?.release()
    }

    /**
     * WifiLock (unlike WakeLock) has no acquire(timeout) overload, so schedule the
     * same 10-minute fallback manually: keep re-arming while playback is active,
     * release when the player is stuck anywhere else.
     */
    private fun armWifiLockSafetyTimeout() {
        disarmWifiLockSafetyTimeout()
        val runnable = Runnable {
            wifiLockSafetyRunnable = null
            val isPlaying = multiPovDelegate?.hasAnyPlaying() ?: run {
                val state = player?.state
                state == Player.State.PLAYING || state == Player.State.BUFFERING
            }
            if (isPlaying) {
                wakeLock?.takeUnless { it.isHeld }?.acquire(WAKE_LOCK_TIMEOUT_MS)
                armWifiLockSafetyTimeout()
            } else {
                releasePlaybackLocks()
            }
        }
        wifiLockSafetyRunnable = runnable
        applicationHandler?.postDelayed(runnable, WAKE_LOCK_TIMEOUT_MS)
    }

    private fun disarmWifiLockSafetyTimeout() {
        wifiLockSafetyRunnable?.let { applicationHandler?.removeCallbacks(it) }
        wifiLockSafetyRunnable = null
    }

    private fun syncLocksWithState(state: Player.State) {
        // Battery optimization: tie locks strictly to playback state.
        // Hold while PLAYING, BUFFERING, or probing a background ENDED transition; release on PAUSE/READY/ENDED.
        val probingEnded = state == Player.State.ENDED && isBackgroundEndCheckActive()
        if (state == Player.State.PLAYING || state == Player.State.BUFFERING || probingEnded) {
            acquirePlaybackLocks()
        } else {
            // When playbackRequested is still true but player is READY (paused),
            // we still release — explicit play() will re-acquire.
            if (state == Player.State.READY || state == Player.State.ENDED) {
                releasePlaybackLocks()
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun onCreate() {
        super.onCreate()
        isRunning = true
        prefs().registerOnSharedPreferenceChangeListener(rewardsPreferenceChangeListener)
        IncognitoMode.storage(this).registerOnSharedPreferenceChangeListener(rewardsPreferenceChangeListener)
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "IvsPlayerService:WakeLock"
        ).apply {
            setReferenceCounted(false)
        }
        wifiLock = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).let { wifiManager ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                wifiManager.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "IvsPlayerService:WifiLock")
            } else {
                @Suppress("DEPRECATION")
                wifiManager.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "IvsPlayerService:WifiLock")
            }
        }.apply {
            setReferenceCounted(false)
        }
        val ivsPlayer = Player.Factory.create(this).apply {
            setLogLevel(Player.LogLevel.ERROR)
            setLiveLowLatencyEnabled(true)
            setRebufferToLive(true)
            setVolume(prefs().getInt(AppConstants.PLAYER_VOLUME, 100) / 100f)
        }
        player = ivsPlayer
        registerPlayerListener(ivsPlayer)
        initializeMediaSession()
    }

    private fun registerPlayerListener(ivsPlayer: Player) {
        var lastPlaybackState = Player.State.IDLE
        ivsPlayer.addListener(
            object : Player.Listener() {
                override fun onCue(cue: com.amazonaws.ivs.player.Cue) = Unit

                override fun onStateChanged(state: Player.State) {
                    if (chatOnly) {
                        stopKickViewerWatch()
                        if (state == Player.State.PLAYING || state == Player.State.BUFFERING) {
                            runPlayerOp("chat-only-pause") { it.pause() }
                        }
                        releasePlaybackLocks()
                        return
                    }
                    if (multiPovDelegate == null) watchPlaybackActive = state == Player.State.PLAYING && !isPaused
                    if (lastPlaybackState == Player.State.PLAYING && state != Player.State.PLAYING) {
                        DiagnosticLogger.logPause(
                            callingContext = this@IvsPlayerService,
                            source = "IvsPlayerService.onStateChanged",
                            reason = "State transitioned from $lastPlaybackState to $state",
                            isUserInitiated = false,
                            engine = "AmazonIVS",
                            details = "channel=$channelName latency=${ivsPlayer.liveLatency}ms pos=${ivsPlayer.position}ms buf=${ivsPlayer.bufferedPosition}ms bw=${ivsPlayer.bandwidthEstimate} playbackRequested=$playbackRequested surfaceAttached=$surfaceAttached boundClients=$boundClients background=$backgroundPlaybackEnabled",
                        )
                    }
                    lastPlaybackState = state
                    if (state == Player.State.PLAYING || state == Player.State.BUFFERING) {
                        hasStablePlayback = true
                    }
                    handleLivePositionStateChange(state)
                    if (state == Player.State.READY || state == Player.State.PLAYING) applyRecoverySeek()
                    val recoveringRewind = state == Player.State.ENDED && recoverLiveRewind()
                    if (state != Player.State.ENDED) {
                        endedCheck?.cancel()
                        liveRewindRecovery.cancel()
                    }
                    if (state == Player.State.PLAYING && canResumePlayback()) {
                        pendingReload = null
                        UsagePing.noteWatchStarted()
                        UsagePing.notePlaybackStarted(this@IvsPlayerService, KickLivePlayback.ENGINE_IVS, playbackUsageId)
                        retryCount = 0
                        if (multiPovDelegate == null) startKickViewerWatchIfNeeded()
                        requestAudioFocus()
                    } else {
                        UsagePing.noteWatchStopped(this@IvsPlayerService)
                        if (multiPovDelegate == null &&
                            (state != Player.State.BUFFERING || !playbackRequested || isPaused || suspendedByFocusLoss)) {
                            stopKickViewerWatch()
                        }
                    }
                    val readyToPlay = state == Player.State.READY || (state == Player.State.IDLE && backgroundPlaybackEnabled)
                    if (readyToPlay && canResumePlayback() && pendingReload == null) {
                        player?.play()
                    }
                    val serviceHandlesEnd = !recoveringRewind && !fragmentHandlesRecovery && canResumePlayback()
                    if (state == Player.State.ENDED && serviceHandlesEnd && !checkBackgroundEnd()) {
                        stopPlaybackForGood()
                        return
                    }
                    syncDeadStreamWatchdog()
                    syncLocksWithState(state)
                    if (state == Player.State.READY || state == Player.State.PLAYING) {
                        syncDynamicsProcessingWithPreference()
                    }
                    playerDebugLog(
                        "state=$state backgroundPlaybackEnabled=$backgroundPlaybackEnabled " +
                            "surfaceAttached=$surfaceAttached urlPresent=${!currentUrl.isNullOrBlank()}"
                    )
                    if (state == Player.State.BUFFERING) {
                        playerDebugLog(
                            "buffering liveLatency=${ivsPlayer.liveLatency} " +
                                "buffered=${ivsPlayer.bufferedPosition} position=${ivsPlayer.position} " +
                                "bwEstimate=${ivsPlayer.bandwidthEstimate}"
                        )
                    }
                    if (state == Player.State.PLAYING) {
                        applicationHandler?.removeCallbacks(liveSeekbarTicker)
                        applicationHandler?.post(liveSeekbarTicker)
                    } else {
                        applicationHandler?.removeCallbacks(liveSeekbarTicker)
                    }
                    updatePlaybackState()
                    updateMetadata()
                    updateNotification()
                }

                override fun onDurationChanged(duration: Long) {
                    applyRecoverySeek()
                    updatePlaybackState()
                    updateMetadata()
                    updateNotification()
                }

                override fun onRebuffering() {
                    // Deliberately hands-off: the stall policy is the SDK default
                    // (resume in place). Recovery for clusters lives in the
                    // fragment's circuit breaker.
                    playerDebugLog(
                        "rebuffering liveLatency=${ivsPlayer.liveLatency} " +
                            "buffered=${ivsPlayer.bufferedPosition} position=${ivsPlayer.position} " +
                            "bwEstimate=${ivsPlayer.bandwidthEstimate}"
                    )
                }

                override fun onError(exception: PlayerException) {
                    handlePlayerError(exception)
                }

                override fun onSeekCompleted(position: Long) {
                    handleSeekCompleted(position)
                }

                override fun onVideoSizeChanged(width: Int, height: Int) = Unit

                override fun onQualityChanged(quality: com.amazonaws.ivs.player.Quality) {
                    if (backgroundSaverQuality == quality && deferredAudioSaverRunnable == null && !ivsPlayer.isAutoQualityMode) {
                        ivsPlayer.setAutoMaxQuality(quality)
                        ivsPlayer.setAutoQualityMode(true)
                    }
                    playerDebugLog("onQualityChanged -> ${quality.name} (${quality.width}x${quality.height}, ${quality.bitrate} bps)")
                }
            }.also { servicePlayerListener = it }
        )
    }

    @Suppress("DEPRECATION")
    private fun initializeMediaSession() {
        val rewindMs = (prefs().getString(AppConstants.PLAYER_REWIND, "10")?.toLongOrNull() ?: 10L).coerceIn(1L, 300L) * 1000L
        val fastForwardMs = (prefs().getString(AppConstants.PLAYER_FORWARD, "10")?.toLongOrNull() ?: 10L).coerceIn(1L, 300L) * 1000L
        session = MediaSession(this, TAG).apply {
            setSessionActivity(PendingIntent.getActivity(
                this@IvsPlayerService, REQUEST_CODE_RESUME,
                Intent(this@IvsPlayerService, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    action = MainActivity.INTENT_OPEN_PLAYER
                }, PendingIntent.FLAG_IMMUTABLE
            ))
            // Volumee and other external controllers filter on flags. Without these
            // dumpsys shows flags=0 and Volumee shows "No player is active".
            // Use LOCAL playback (not REMOTE) — REMOTE makes SystemUI show a
            // casting/remote-volume icon near the slider (see screenshots).
            setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
            setPlaybackToLocal(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            setCallback(
                object : MediaSession.Callback() {
                    override fun onPlay() {
                        if (multiPovDelegate != null) {
                            multiPovDelegate?.onPlay()
                        } else {
                            play()
                            updatePlaybackState()
                            updateNotification()
                        }
                    }

                    override fun onPause() {
                        val callerInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            val caller = session?.currentControllerInfo
                            "caller=${caller?.packageName ?: "unknown"}(pid=${caller?.pid ?: -1},uid=${caller?.uid ?: -1})"
                        } else {
                            "caller=unknown(pid=-1,uid=-1)"
                        }
                        DiagnosticLogger.logPause(
                            callingContext = this@IvsPlayerService,
                            source = "IvsPlayerService.MediaSession",
                            reason = "onPause from $callerInfo",
                            isUserInitiated = false,
                            engine = "AmazonIVS",
                            details = "state=${player?.state} channel=$channelName boundClients=$boundClients background=$backgroundPlaybackEnabled $callerInfo",
                        )
                        if (multiPovDelegate != null) {
                            multiPovDelegate?.onPause()
                        } else {
                            pause(clearPlaybackRequest = true)
                            updatePlaybackState()
                            updateNotification()
                        }
                    }

                    override fun onStop() {
                        val callerInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            val caller = session?.currentControllerInfo
                            "caller=${caller?.packageName ?: "unknown"}(pid=${caller?.pid ?: -1},uid=${caller?.uid ?: -1})"
                        } else {
                            "caller=unknown(pid=-1,uid=-1)"
                        }
                        val isBufferingOrPlaying = player?.state == Player.State.BUFFERING || player?.state == Player.State.PLAYING
                        val shouldIgnore = boundClients > 0 || (playbackRequested && isBufferingOrPlaying)
                        DiagnosticLogger.logPause(
                            callingContext = this@IvsPlayerService,
                            source = "IvsPlayerService.MediaSession",
                            reason = "onStop from $callerInfo (ignored=$shouldIgnore)",
                            isUserInitiated = false,
                            engine = "AmazonIVS",
                            details = "state=${player?.state} channel=$channelName boundClients=$boundClients background=$backgroundPlaybackEnabled playbackRequested=$playbackRequested $callerInfo",
                        )
                        if (shouldIgnore) {
                            // Fragment is actively bound (user in-app) or live playback is actively requested/buffering.
                            // Automated external stop commands (e.g. OxygenOS SystemUI firing on transient buffer underruns)
                            // must NOT interrupt or pause playback.
                            playerDebugWarn("MediaSession.onStop ignored (boundClients=$boundClients, state=${player?.state}, playbackRequested=$playbackRequested) from $callerInfo")
                            return
                        }
                        if (multiPovDelegate != null) {
                            multiPovDelegate?.onPause()
                            detachMultiPovSession()
                        } else {
                            saveLivePosition(force = true)
                            clearLivePositionTracking()
                            playbackRequested = false
                            abandonAudioFocus()
                            runPlayerOp("session-stop-pause") { it.pause() }
                            releasePlaybackLocks()
                            clearLastPlaybackRequestIfCurrent()
                            updatePlaybackState()
                            updateNotification()
                            stopSelf()
                        }
                    }

                    override fun onSeekTo(pos: Long) {
                        if (isLivePlayback()) return
                        runPlayerOp("session-seek") { it.seekTo(pos) }
                    }

                    override fun onSkipToNext() {
                        if (isLivePlayback()) return
                        runPlayerOp("session-skip-next") { it.seekTo(it.position + fastForwardMs) }
                    }

                    override fun onSkipToPrevious() {
                        if (isLivePlayback()) return
                        runPlayerOp("session-skip-prev") { it.seekTo((it.position - rewindMs).coerceAtLeast(0L)) }
                    }

                    override fun onFastForward() {
                        onSkipToNext()
                    }

                    override fun onRewind() {
                        onSkipToPrevious()
                    }

                    override fun onMediaButtonEvent(mediaButtonEvent: Intent): Boolean {
                        val keyEvent = IntentCompat.getParcelableExtra(mediaButtonEvent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                        if (keyEvent != null && keyEvent.action == KeyEvent.ACTION_DOWN) {
                            when (keyEvent.keyCode) {
                                KeyEvent.KEYCODE_MEDIA_PAUSE,
                                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                                KeyEvent.KEYCODE_HEADSETHOOK,
                                KeyEvent.KEYCODE_MEDIA_STOP -> {
                                    DiagnosticLogger.logNonUiPause(
                                        this@IvsPlayerService,
                                        "IvsPlayerService.MediaSession.onMediaButtonEvent",
                                        "keyCode=${keyEvent.keyCode} source=${keyEvent.source}",
                                        "state=${player?.state} channel=$channelName"
                                    )
                                }
                            }
                        }
                        return super.onMediaButtonEvent(mediaButtonEvent)
                    }
                }
            )
            isActive = true
        }
        notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val channelId = getString(R.string.notification_playback_channel_id)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && notificationManager?.getNotificationChannel(channelId) == null) {
            notificationManager?.createNotificationChannel(
                NotificationChannel(
                    channelId,
                    ContextCompat.getString(this, R.string.notification_playback_channel_title),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                        setShowBadge(false)
                    }
                }
            )
        }
        applicationHandler = Handler(Looper.getMainLooper())
        if (prefs().getBoolean(AppConstants.PLAYER_HANDLE_AUDIO_BECOMING_NOISY, true)) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && playbackRequested) {
                        DiagnosticLogger.logNonUiPause(
                            this@IvsPlayerService,
                            "IvsPlayerService.becomingNoisy",
                            "ACTION_AUDIO_BECOMING_NOISY",
                            "state=${player?.state} channel=$channelName"
                        )
                        playerDebugLog("headset disconnected, pausing")
                        pause(clearPlaybackRequest = true)
                        updatePlaybackState()
                        updateNotification()
                    }
                }
            }
            becomingNoisyReceiver = receiver
            val _ = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    registerReceiver(receiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), Context.RECEIVER_NOT_EXPORTED)
                } else {
                    @Suppress("UnspecifiedRegisterReceiverFlag")
                    registerReceiver(receiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
                }
            }
        }
        playerDebugLog("service created")
    }

    fun playStream(
        url: String,
        title: String?,
        channelName: String?,
        channelLogo: String?,
        streamStartedAtMs: Long? = null,
        channelId: String? = null,
        livestreamId: String? = null,
        channelLogin: String? = null,
        initialBitrate: Int = 0,
        isLiveRewound: Boolean = false,
        initialRewindPositionMs: Long? = null,
    ) {
        val nextLivestreamId = livestreamId?.takeIf { it.isNotBlank() }
        val nextChannelLogin = channelLogin?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }
        val currentStart = startedAtMs.takeIf { it > 0L }
        val nextStart = streamStartedAtMs?.takeIf { it > 0L }
        val sameSource = url == currentUrl && !isDifferentLivestream(currentLivestreamId, currentStart, nextLivestreamId, nextStart)
        val sameBroadcast = hasMatchingLivestreamIdentity(currentLivestreamId, currentStart, nextLivestreamId, nextStart)
        val sameStream = nextChannelLogin == currentChannelLogin && (sameSource || sameBroadcast)
        clearBackgroundAudioSaver()
        if (!sameStream || this.isLiveRewound != isLiveRewound) {
            saveLivePosition(force = true)
            clearLivePositionTracking()
        } else {
            cancelLiveRecovery()
            liveRewindRecovery.cancel()
            recoverySeekPositionMs = null
        }
        this.currentChannelLogin = nextChannelLogin
        if (nextLivestreamId != null) {
            this.currentLivestreamId = nextLivestreamId
        }
        this.isLiveRewound = isLiveRewound
        this.pendingRewindSeekPositionMs = if (isLiveRewound) initialRewindPositionMs?.takeIf { it >= 0L } else null
        chatOnly = false
        this.currentUrl = url
        this.title = title
        this.channelName = channelName
        this.channelLogo = channelLogo
        if (channelLogo != loadedArtworkUrl) {
            currentArtworkBitmap = null
            loadedArtworkUrl = null
        }
        setKickViewerMetadata(channelId, livestreamId, channelLogin)
        if (streamStartedAtMs != null && streamStartedAtMs > 0L) {
            this.startedAtMs = streamStartedAtMs
        } else if (!sameStream) {
            this.startedAtMs = 0L
        }
        // A rewound position stays session-local: after process death the service comes
        // back at the live edge, and the position row keeps the last edge-relative sample
        // for the later VOD resume.
        if (!isLiveRewound) {
            saveLastPlaybackRequest(url, title, channelName, channelLogo, startedAtMs, channelId, currentLivestreamId, channelLogin)
        }
        saveActiveLiveChannel(channelId, channelLogin)
        hasStablePlayback = false
        retryCount = 0
        releaseDynamicsProcessing()
        playerDebugLog("playStream channel=$channelName title=$title")
        playbackRequested = true
        isPaused = false
        suspendedByFocusLoss = false
        disarmDeadStreamWatchdog()
        disarmIdleStop()
        requestAudioFocus()
        val targetInitialBitrate = initialBitrate.takeIf { it > 0 } ?: KickLivePlayback.resolveInitialBitrate(null)
        // Don't acquire locks pre-emptively — wait for BUFFERING/PLAYING callback.
        runPlayerOp("playStream-load-play") {
            volumeBeforeDuck = null
            it.setLiveLowLatencyEnabled(!isLiveRewound)
            it.setRebufferToLive(!isLiveRewound)
            it.setVolume(prefs().getInt(AppConstants.PLAYER_VOLUME, 100) / 100f)
            it.setAutoQualityMode(true)
            if (targetInitialBitrate > 0) {
                it.setAutoInitialBitrate(targetInitialBitrate)
            }
            if (!usePreloadedSource(it, url)) {
                evictPreloadedSources()
                it.load(Uri.parse(url))
            }
            it.play()
        }
        channelLogo?.takeIf { it.isNotBlank() }?.let { loadArtwork(it) }
        updatePlaybackState()
        updateMetadata()
        updateNotification()
    }

    fun updateChannelLogo(logo: String?) {
        val clean = logo?.takeIf { it.isNotBlank() } ?: return
        if (!this.channelLogo.isNullOrBlank() &&
            !KickApiHelper.isDefaultProfilePicture(this.channelLogo) &&
            KickApiHelper.isDefaultProfilePicture(clean)
        ) {
            return
        }
        if (this.channelLogo != clean) {
            this.channelLogo = clean
            if (loadedArtworkUrl != clean) {
                currentArtworkBitmap = null
                loadedArtworkUrl = null
                loadArtwork(clean)
            }
            updateMetadata()
            updateNotification()
        } else if (currentArtworkBitmap == null) {
            loadArtwork(clean)
        }
    }

    fun updateStreamMetadata(
        livestreamId: String?,
        startedAt: Long?,
        expectedChannelLogin: String? = null,
    ) {
        if (!matchesActiveChannel(expectedChannelLogin)) return
        val cleanId = livestreamId?.takeIf { it.isNotBlank() }
        val validStartedAt = startedAt?.takeIf { it > 0L }
        if (isDifferentLivestream(currentLivestreamId, startedAtMs.takeIf { it > 0L }, cleanId, validStartedAt)) return
        val updatedId = cleanId ?: currentLivestreamId
        val updatedStart = validStartedAt ?: startedAtMs
        val idChanged = updatedId != currentLivestreamId
        val startedAtChanged = updatedStart != startedAtMs
        if (!idChanged && !startedAtChanged) return
        currentLivestreamId = updatedId
        startedAtMs = updatedStart
        if (!isLiveRewound) {
            prefs().edit {
                if (idChanged) putString(LAST_PLAYBACK_LIVESTREAM_ID, currentLivestreamId)
                if (startedAtChanged) putLong(AppConstants.LAST_PLAYBACK_STARTED_AT_MS, startedAtMs)
            }
        }
        if (hasPlayedCurrentStream) {
            saveLivePosition(force = true)
        }
        if (startedAtChanged) {
            updatePlaybackState()
            updateMetadata()
        }
    }

    private fun isLivePlayback(): Boolean = multiPovDelegate != null || currentUrl != null

    private fun saveLastPlaybackRequest(
        url: String,
        title: String?,
        channelName: String?,
        channelLogo: String?,
        startedAtMs: Long,
        channelId: String?,
        livestreamId: String?,
        channelLogin: String?,
    ) {
        try {
            prefs().edit {
                putString(AppConstants.LAST_PLAYBACK_ENGINE, "ivs")
                putString(AppConstants.LAST_PLAYBACK_URL, url)
                putString(AppConstants.LAST_PLAYBACK_TITLE, title)
                putString(AppConstants.LAST_PLAYBACK_CHANNEL_NAME, channelName)
                putString(AppConstants.LAST_PLAYBACK_CHANNEL_LOGO, channelLogo)
                putLong(AppConstants.LAST_PLAYBACK_STARTED_AT_MS, startedAtMs)
                putString(LAST_PLAYBACK_CHANNEL_ID, channelId)
                putString(LAST_PLAYBACK_LIVESTREAM_ID, livestreamId)
                putString(LAST_PLAYBACK_CHANNEL_LOGIN, channelLogin)
            }
        } catch (_: Exception) {
        }
    }

    private fun saveActiveLiveChannel(channelId: String?, channelLogin: String?) {
        PlaybackTrackingUtils.saveActiveLiveChannel(prefs(), shownNotificationsRepository, ioScope, channelId, channelLogin)
    }

    private fun clearActiveLiveChannel() {
        PlaybackTrackingUtils.clearActiveLiveChannel(prefs())
        lastNotifiedTitle = null
        lastNotifiedChannel = null
        lastNotifiedPlaying = null
        lastNotifiedOngoing = null
        lastNotifiedArtworkUrl = null
    }

    private fun clearLastPlaybackRequestIfCurrent() {
        if (prefs().getString(AppConstants.LAST_PLAYBACK_URL, null) == currentUrl) {
            try {
                prefs().edit {
                    remove(AppConstants.LAST_PLAYBACK_URL)
                    remove(AppConstants.LAST_PLAYBACK_TITLE)
                    remove(AppConstants.LAST_PLAYBACK_CHANNEL_NAME)
                    remove(AppConstants.LAST_PLAYBACK_CHANNEL_LOGO)
                    remove(AppConstants.LAST_PLAYBACK_STARTED_AT_MS)
                    remove(LAST_PLAYBACK_CHANNEL_ID)
                    remove(LAST_PLAYBACK_LIVESTREAM_ID)
                    remove(LAST_PLAYBACK_CHANNEL_LOGIN)
                }
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Restores the last playback request after the service process was killed
     * (e.g. headset PLAY button received while nothing is playing).
     */
    private fun restoreFromSavedRequest(): Boolean {
        val prefs = prefs()
        val url = prefs.getString(AppConstants.LAST_PLAYBACK_URL, null)
        if (url.isNullOrBlank()) return false
        if (!currentUrl.isNullOrBlank()) return false
        playStream(
            url = url,
            title = prefs.getString(AppConstants.LAST_PLAYBACK_TITLE, null),
            channelName = prefs.getString(AppConstants.LAST_PLAYBACK_CHANNEL_NAME, null),
            channelLogo = prefs.getString(AppConstants.LAST_PLAYBACK_CHANNEL_LOGO, null),
            streamStartedAtMs = if (prefs.getLong(AppConstants.LAST_PLAYBACK_STARTED_AT_MS, 0L) > 0L) {
                prefs.getLong(AppConstants.LAST_PLAYBACK_STARTED_AT_MS, 0L)
            } else {
                null
            },
            channelId = prefs.getString(LAST_PLAYBACK_CHANNEL_ID, null),
            livestreamId = prefs.getString(LAST_PLAYBACK_LIVESTREAM_ID, null),
            channelLogin = prefs.getString(LAST_PLAYBACK_CHANNEL_LOGIN, null),
            initialBitrate = KickLivePlayback.resolveInitialBitrate(playerDefaultQuality(networkMonitor.isCellular)),
        )
        return true
    }

    /**
     * Stops the service when it has been left paused/idle for 10 minutes without
     * playback being requested (mirrors upstream Xtra's idle auto-stop).
     */
    private fun armIdleStop() {
        if (idleStopRunnable == null && !playbackRequested && boundClients == 0) {
            val runnable = Runnable {
                idleStopRunnable = null
                if (!playbackRequested) {
                    stopSelf()
                }
            }
            idleStopRunnable = runnable
            applicationHandler?.postDelayed(runnable, 600_000L)
        }
    }

    private fun disarmIdleStop() {
        idleStopRunnable?.let { applicationHandler?.removeCallbacks(it) }
        idleStopRunnable = null
    }

    /**
     * Background playback only: if the player sits in READY/IDLE while background
     * playback is requested, the stream went offline (IVS reports READY instead of
     * an error) and nothing will ever play — tear the service down after a grace
     * period instead of leaving a ghost "playing" notification behind. ENDED
     * streams are torn down regardless of the background setting since a finished
     * live stream cannot resume. The pause-for-app-leave path (background setting
     * off, auto-resume on return) is excluded because it has already reached
     * PLAYING in this session ([hasStablePlayback]); a READY/IDLE session that never
     * played and has no bound fragment is a headset/media-button restore of an
     * already-offline stream and IS a candidate.
     */
    private fun syncDeadStreamWatchdog() {
        if (!isDeadStreamCandidate()) {
            disarmDeadStreamWatchdog()
            return
        }
        if (deadStreamWatchdog != null) return
        val runnable = Runnable {
            deadStreamWatchdog = null
            if (isDeadStreamCandidate()) {
                DiagnosticLogger.logNonUiPause(
                    this@IvsPlayerService,
                    "IvsPlayerService.deadStreamWatchdog",
                    "deadStreamCandidate state=${player?.state}",
                    "channel=$channelName background=$backgroundPlaybackEnabled"
                )
                playerDebugWarn("dead stream watchdog: stopping background playback state=${player?.state}")
                stopPlaybackForGood()
            }
        }
        deadStreamWatchdog = runnable
        applicationHandler?.postDelayed(runnable, DEAD_STREAM_TIMEOUT_MS)
    }

    private fun isDeadStreamCandidate(): Boolean {
        if (isLiveRewound && player?.state == Player.State.ENDED && canResumePlayback()) return false
        if (surfaceAttached || boundClients > 0 || suspendedByFocusLoss || !playbackRequested || multiPovDelegate != null || isPaused) return false
        val state = player?.state ?: return false
        return state == Player.State.ENDED ||
            ((state == Player.State.READY || state == Player.State.IDLE) && !hasStablePlayback)
    }

    private fun disarmDeadStreamWatchdog() {
        deadStreamWatchdog?.let { applicationHandler?.removeCallbacks(it) }
        deadStreamWatchdog = null
    }

    /** Stops for good and clears the resume entry so a headset PLAY won't restart a dead stream. */
    private fun stopPlaybackForGood() {
        clearLastPlaybackRequestIfCurrent()
        stopPlayback()
    }

    fun attachSurface(surface: android.view.Surface?) {
        if (attachedSurfaceRef == surface && surfaceAttached == (surface != null)) {
            return
        }
        attachedSurfaceRef = surface
        surfaceAttached = surface != null
        if (surface == null) {
            // Android's SurfaceHolder.Callback.surfaceDestroyed requires that the surface
            // is no longer being accessed before surfaceDestroyed returns. If setSurface(null)
            // is only posted asynchronously to the SDK owner, Android tears down the native
            // BLASTBufferQueue while MediaCodec is still rendering, causing a fatal
            // MediaCodec$CodecException (rendering to non-initialized surface / UNKNOWN_ERROR 0x80000000).
            // Detach synchronously right here on the calling thread (matching Amazon's PlayerView).
            try {
                player?.setSurface(null)
            } catch (e: Exception) {
                playerDebugWarn("synchronous detachSurface failed: ${e.message}")
            }
        }
        runPlayerOp("attachSurface attached=$surfaceAttached") { player ->
            val targetSurface = surface?.takeIf { it.isValid && attachedSurfaceRef == surface }
            player.setSurface(targetSurface)
        }
        playerDebugLog("attachSurface attached=$surfaceAttached")
        // The stream may already be dead (READY/IDLE/ENDED) from while the surface
        // was attached; no state change will fire after detach, so re-evaluate here.
        syncDeadStreamWatchdog()
    }

    fun setBackgroundPlaybackEnabled(enabled: Boolean) {
        backgroundPlaybackEnabled = enabled
        playerDebugLog("setBackgroundPlaybackEnabled enabled=$enabled")
        updateNotification()
    }

    private var backgroundSaverQuality: Quality? = null
    private var deferredAudioSaverRunnable: Runnable? = null

    fun scheduleBackgroundAudioSaver(saver: Quality) {
        clearBackgroundAudioSaver()
        backgroundSaverQuality = saver
        val runnable = Runnable {
            deferredAudioSaverRunnable = null
            runPlayerOp("audio-saver-ceiling") {
                if (!backgroundPlaybackEnabled || backgroundSaverQuality !== saver) return@runPlayerOp
                // Changing the ABR ceiling mid-buffer can flush the audio track. Switch at
                // the buffer boundary and re-enable ABR when the saver rendition arrives.
                if (it.quality.bitrate > saver.bitrate) {
                    it.setQuality(saver, true)
                } else {
                    it.setAutoMaxQuality(saver)
                    if (!it.isAutoQualityMode) it.setAutoQualityMode(true)
                }
            }
        }
        deferredAudioSaverRunnable = runnable
        applicationHandler?.postDelayed(runnable, 2_000L)
        playerDebugLog("scheduled background audio saver to ${saver.name} in 2000ms")
    }

    fun clearBackgroundAudioSaver() {
        deferredAudioSaverRunnable?.let { applicationHandler?.removeCallbacks(it) }
        deferredAudioSaverRunnable = null
        backgroundSaverQuality = null
    }

    fun restoreForegroundQuality(target: Quality?, shouldLock: Boolean): Boolean {
        val hadPendingDownshift = deferredAudioSaverRunnable != null
        val previousSaver = backgroundSaverQuality
        clearBackgroundAudioSaver()
        if (previousSaver == null) return false
        if (hadPendingDownshift) {
            playerDebugLog("restoreForegroundQuality: downshift was still pending, cancelled without touching player")
            return false
        }
        playerDebugLog("restoring foreground quality: target=${target?.name}, shouldLock=$shouldLock")
        runPlayerOp("foreground-ceiling-restore") {
            if (shouldLock && target != null) {
                it.setQuality(target, true)
            } else {
                it.setAutoMaxQuality(target)
                if (!it.isAutoQualityMode) it.setAutoQualityMode(true)
            }
        }
        return true
    }

    fun isBackgroundPlaybackEnabled(): Boolean = backgroundPlaybackEnabled

    fun isPlaybackRequested(): Boolean = playbackRequested

    fun isPaused(): Boolean = isPaused

    fun play() {
        if (chatOnly) return
        session?.isActive = true
        playbackRequested = true
        isPaused = false
        suspendedByFocusLoss = false
        disarmDeadStreamWatchdog()
        disarmIdleStop()
        requestAudioFocus()
        if (recoverLiveRewind()) return
        if (player?.state == Player.State.ENDED && checkBackgroundEnd()) {
            syncLocksWithState(Player.State.ENDED)
            updatePlaybackState()
            updateNotification()
            return
        }
        // Locks will be acquired on PLAYING/BUFFERING state change.
        val reload = pendingReload
        if (reload != null) {
            retryPlayback(reload)
        } else {
            runPlayerOp("play") { if (canResumePlayback() && pendingReload == null) it.play() }
        }
        // If player is already in PLAYING/BUFFERING, acquire now; otherwise wait for callback.
        player?.state?.let { syncLocksWithState(it) }
        updatePlaybackState()
        updateNotification()
    }

    fun pause(clearPlaybackRequest: Boolean) {
        endedCheck?.cancel()
        DiagnosticLogger.logPause(
            callingContext = this,
            source = "IvsPlayerService.pause",
            reason = "pause(clearPlaybackRequest=$clearPlaybackRequest)",
            isUserInitiated = clearPlaybackRequest,
            engine = "AmazonIVS",
            details = "channel=$channelName state=${player?.state} latency=${player?.liveLatency}ms pos=${player?.position}ms boundClients=$boundClients background=$backgroundPlaybackEnabled",
        )
        saveLivePosition(force = true)
        wasPlayingLive = false
        isPaused = true
        if (clearPlaybackRequest) {
            playbackRequested = false
            abandonAudioFocus()
        }
        disarmDeadStreamWatchdog()
        stopKickViewerWatch()
        runPlayerOp("pause") { it.pause() }
        releasePlaybackLocks()
        armIdleStop()
        updatePlaybackState()
        updateNotification()
    }

    fun enterChatOnly() {
        saveLivePosition(force = true)
        wasPlayingLive = false
        chatOnly = true
        setBackgroundPlaybackEnabled(false)
        pause(clearPlaybackRequest = true)
        attachSurface(null)
        runPlayerOp("chat-only-evict") { evictPreloadedSources() }
        dismissMediaNotificationAndSession()
    }

    fun resetForReload() {
        cancelLiveRecovery()
        watchPlaybackActive = false
        clearBackgroundAudioSaver()
        backgroundPlaybackEnabled = false
        playbackRequested = false
        isPaused = false
        disarmDeadStreamWatchdog()
        abandonAudioFocus()
        runPlayerOp("reset-pause") {
            it.pause()
            // A fresh URL is about to arrive; drop any warm source for the stale one.
            evictPreloadedSources()
        }
        releasePlaybackLocks()
        updatePlaybackState()
        updateNotification()
    }

    fun toggleDynamicsProcessing(): Boolean {
        val enabled = !prefs().getBoolean(AppConstants.PLAYER_AUDIO_COMPRESSOR, false)
        prefs().edit { putBoolean(AppConstants.PLAYER_AUDIO_COMPRESSOR, enabled) }
        syncDynamicsProcessingWithPreference()
        return enabled
    }

    fun stopPlayback() {
        saveLivePosition(force = true)
        clearLivePositionTracking()
        watchPlaybackActive = false
        UsagePing.notePlaybackEnded(KickLivePlayback.ENGINE_IVS)
        DiagnosticLogger.logPause(
            callingContext = this,
            source = "IvsPlayerService.stopPlayback",
            reason = "Playback stopping and tearing down service",
            isUserInitiated = false,
            engine = "AmazonIVS",
            details = "channel=$channelName state=${player?.state} boundClients=$boundClients background=$backgroundPlaybackEnabled",
        )
        clearBackgroundAudioSaver()
        watchOwner.clearMetadata()
        clearActiveLiveChannel()
        // Drop the stale URL synchronously so a fragment binding mid-switch can't
        // adopt the previous stream (black screen + spinner until the fresh URL
        // resolves). Queued player ops on the main looper run after this.
        currentUrl = null
        backgroundPlaybackEnabled = false
        playbackRequested = false
        volumeBeforeDuck = null
        isPaused = false
        suspendedByFocusLoss = false
        disarmDeadStreamWatchdog()
        surfaceAttached = false
        attachedSurfaceRef = null
        try {
            player?.setSurface(null)
        } catch (_: Exception) {
        }
        abandonAudioFocus()
        // Queued behind in-flight load/play so play() can't resurrect after stop.
        runPlayerOp("stop") {
            try {
                it.setSurface(null)
            } catch (_: Exception) {
            }
            try {
                it.pause()
            } catch (_: Exception) {
            }
            evictPreloadedSources()
        }
        releasePlaybackLocks()
        dismissMediaNotificationAndSession()
        stopSelf()
    }

    private fun retryPlayback(reload: PendingReload) {
        runPlayerOp("retry") {
            if (pendingReload !== reload || !canResumePlayback() || isBackgroundEndCheckActive()) return@runPlayerOp
            pendingReload = null
            if (currentUrl != reload.url || it.state == Player.State.PLAYING) return@runPlayerOp
            it.setLiveLowLatencyEnabled(!isLiveRewound)
            it.setRebufferToLive(!isLiveRewound)
            if (!usePreloadedSource(it, reload.url)) it.load(Uri.parse(reload.url))
            it.play()
        }
    }

    internal fun handlePlayerError(exception: PlayerException) {
        if (multiPovDelegate == null) stopKickViewerWatch()
        if (isPaused || suspendedByFocusLoss) {
            if (!isLiveRewound) pendingReload = currentUrl?.let(::PendingReload)
            return
        }
        pendingReload = null
        val isStreamOffline = KickLivePlayback.isIvsStreamOfflineError(
            exception.code,
            exception.errorType.name,
            exception.errorMessage,
        )
        val retryUrl = currentUrl
        val canRetry = canResumePlayback() && !retryUrl.isNullOrBlank() && retryCount < 2
        if (isStreamOffline || !UsagePing.isNetworkAvailable(this)) {
            UsagePing.clearPendingPlaybackError(KickLivePlayback.ENGINE_IVS)
        } else if (fragmentHandlesRecovery || canRetry) {
            UsagePing.notePendingPlaybackError(this, KickLivePlayback.ENGINE_IVS, playbackUsageId)
        } else {
            UsagePing.notePlaybackError(this, KickLivePlayback.ENGINE_IVS)
        }
        DiagnosticLogger.logPause(
            callingContext = this,
            source = "IvsPlayerService.onError",
            reason = "PlayerException code=${exception.code} type=${exception.errorType} source=${exception.source}: ${exception.errorMessage}",
            isUserInitiated = false,
            engine = "AmazonIVS",
            details = "channel=$channelName state=${player?.state} background=$backgroundPlaybackEnabled boundClients=$boundClients retryCount=$retryCount url=$currentUrl",
            throwable = exception,
        )
        playerDebugWarn(
            "error code=${exception.code} type=${exception.errorType} source=${exception.source} " +
                "backgroundPlaybackEnabled=$backgroundPlaybackEnabled message=${exception.errorMessage}"
        )
        if (!fragmentHandlesRecovery && canRetry) {
            retryCount += 1
            val delayMs = 1_000L * retryCount
            playerDebugLog("onError in background, retrying count=$retryCount in ${delayMs}ms url=$retryUrl")
            preloadStream(retryUrl)
            val reload = PendingReload(retryUrl)
            pendingReload = reload
            playerHandler.postDelayed({ retryPlayback(reload) }, delayMs)
            updatePlaybackState()
            updateNotification()
        } else {
            updatePlaybackState(error = true)
            updateNotification()
            releasePlaybackLocks()
            if (!fragmentHandlesRecovery) {
                // Background playback retries are exhausted — stop cleanly instead of
                // leaving a dead ERROR-state notification up forever.
                stopPlaybackForGood()
            }
        }
    }

    internal fun resolveMediaPlaybackState(ivsPlayer: Player, error: Boolean = false): Int = when {
        multiPovDelegate != null -> {
            if (multiPovDelegate?.isPlaying() == true) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        }
        error -> PlaybackState.STATE_ERROR
        currentUrl == null && !playbackRequested -> PlaybackState.STATE_STOPPED
        isPaused -> PlaybackState.STATE_PAUSED
        ivsPlayer.state == Player.State.PLAYING -> PlaybackState.STATE_PLAYING
        pendingReload != null -> PlaybackState.STATE_BUFFERING
        ivsPlayer.state == Player.State.BUFFERING -> PlaybackState.STATE_BUFFERING
        ivsPlayer.state == Player.State.READY && playbackRequested -> PlaybackState.STATE_PLAYING
        ivsPlayer.state == Player.State.READY -> PlaybackState.STATE_PAUSED
        ivsPlayer.state == Player.State.ENDED && isBackgroundEndCheckActive() -> PlaybackState.STATE_BUFFERING
        ivsPlayer.state == Player.State.ENDED || ivsPlayer.state == Player.State.IDLE -> PlaybackState.STATE_STOPPED
        else -> if (playbackRequested) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
    }

    private fun updatePlaybackState(error: Boolean = false) {
        val ivsPlayer = player ?: return
        val live = isLivePlayback()
        val showSeekbar = prefs().getBoolean(AppConstants.PLAYER_SHOW_STREAM_NOTIFICATION_SEEKBAR, true)
        val liveDuration = if (live && startedAtMs > 0L) {
            (System.currentTimeMillis() - startedAtMs).coerceAtLeast(0L)
        } else {
            0L
        }
        val state = resolveMediaPlaybackState(ivsPlayer, error)
        val isStopped = state == PlaybackState.STATE_STOPPED
        val seekActions = if (live) 0L else {
            PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                PlaybackState.ACTION_FAST_FORWARD or PlaybackState.ACTION_REWIND or PlaybackState.ACTION_SEEK_TO
        }
        session?.isActive = !isStopped
        session?.setPlaybackState(
            PlaybackState.Builder().apply {
                setState(
                    state,
                    when {
                        isStopped -> PlaybackState.PLAYBACK_POSITION_UNKNOWN
                        live && showSeekbar && liveDuration > 0L -> liveDuration
                        live -> -1L
                        else -> ivsPlayer.position
                    },
                    if (state == PlaybackState.STATE_PLAYING) {
                        if (multiPovDelegate != null) 1f else ivsPlayer.playbackRate
                    } else 0f
                )
                setActions(
                    if (isStopped) {
                        0L
                    } else {
                        val baseActions = PlaybackState.ACTION_PLAY or
                            PlaybackState.ACTION_PAUSE or
                            PlaybackState.ACTION_PLAY_PAUSE
                        if (live) {
                            baseActions
                        } else {
                            baseActions or PlaybackState.ACTION_STOP or seekActions
                        }
                    }
                )
            }.build()
        )
    }

    private fun loadArtwork(url: String) {
        if (url.isBlank()) return
        if (loadedArtworkUrl == url && currentArtworkBitmap != null) return
        if (loadingArtworkUrl == url) return

        artworkDisposable?.dispose()
        artworkDisposable = null
        loadingArtworkUrl = url

        artworkDisposable = imageLoader.enqueue(
            buildArtworkRequest(this, url)
                .target(
                    onSuccess = { image ->
                        loadingArtworkUrl = null
                        artworkDisposable = null
                        if (this.channelLogo == url) {
                            val bitmap = ensureSoftwareBitmap(runCatching { image.toBitmap() }.getOrNull()) ?: return@target
                            currentArtworkBitmap = bitmap
                            loadedArtworkUrl = url
                            setMetadata(bitmap)
                            sendNotification(bitmap)
                        }
                    },
                    onError = {
                        loadingArtworkUrl = null
                        artworkDisposable = null
                    }
                )
                .build()
        )
    }

    private fun updateMetadata() {
        channelLogo?.takeIf { it.isNotBlank() }?.let(::loadArtwork)
        setMetadata(currentArtworkBitmap)
    }

    private fun setMetadata(bitmap: Bitmap?) {
        player?.let { player ->
            val showSeekbar = prefs().getBoolean(AppConstants.PLAYER_SHOW_STREAM_NOTIFICATION_SEEKBAR, true)
            val live = isLivePlayback()
            val liveDuration = if (live && startedAtMs > 0L) {
                (System.currentTimeMillis() - startedAtMs).coerceAtLeast(0L)
            } else {
                -1L
            }
            val safeBitmap = ensureSoftwareBitmap(bitmap)
            session?.setMetadata(
                MediaMetadata.Builder().apply {
                    putText(MediaMetadata.METADATA_KEY_TITLE, title)
                    putText(MediaMetadata.METADATA_KEY_ARTIST, channelName)
                    if (safeBitmap != null) {
                        putBitmap(MediaMetadata.METADATA_KEY_ART, safeBitmap)
                        putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, safeBitmap)
                        putBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON, safeBitmap)
                    }
                    // expose the stream uptime as a synthetic timeline so system UI
                    // can render a seekbar for live streams too
                    putLong(
                        MediaMetadata.METADATA_KEY_DURATION,
                        when {
                            live && showSeekbar && liveDuration > 0L -> liveDuration
                            !live && player.duration > 0L -> player.duration
                            else -> -1L
                        }
                    )
                }.build()
            )
        }
    }

    private fun updateNotification(forceForeground: Boolean = false) {
        channelLogo?.takeIf { it.isNotBlank() }?.let(::loadArtwork)
        sendNotification(currentArtworkBitmap, forceForeground = forceForeground)
    }

    private fun sendNotification(bitmap: Bitmap?, forceForeground: Boolean = false) {
        if (currentUrl == null && multiPovDelegate == null) return
        val ivsPlayer = player ?: return
        session?.isActive = true
        val isPlaying = if (multiPovDelegate != null) {
            multiPovDelegate?.isPlaying() == true
        } else {
            !isPaused && (
                ivsPlayer.state == Player.State.PLAYING ||
                    ivsPlayer.state == Player.State.BUFFERING ||
                    pendingReload != null ||
                    (ivsPlayer.state == Player.State.ENDED && isBackgroundEndCheckActive())
                )
        }
        val ongoing = isPlaying || multiPovDelegate?.hasAnyPlaying() == true
        val artworkUrl = loadedArtworkUrl
        // Every startForeground() counts in notification history.
        val sameMeta = title == lastNotifiedTitle && channelName == lastNotifiedChannel && artworkUrl == lastNotifiedArtworkUrl
        val sameState = isPlaying == lastNotifiedPlaying && ongoing == lastNotifiedOngoing
        if (!forceForeground && sameMeta && sameState) {
            return
        }
        val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, getString(R.string.notification_playback_channel_id))
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }.apply {
            setContentTitle(title)
            setContentText(channelName)
            setSmallIcon(R.drawable.notification_icon)
            val safeBitmap = ensureSoftwareBitmap(bitmap)
            if (safeBitmap != null) {
                setLargeIcon(safeBitmap)
            }
            setVisibility(Notification.VISIBILITY_PUBLIC)
            setOnlyAlertOnce(true)
            setOngoing(ongoing)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                setCategory(Notification.CATEGORY_TRANSPORT)
            }
            setStyle(
                Notification.MediaStyle()
                    .setMediaSession(session?.sessionToken)
                    .setShowActionsInCompactView(0)
            )
            setContentIntent(
                PendingIntent.getActivity(
                    this@IvsPlayerService,
                    REQUEST_CODE_RESUME,
                    Intent(this@IvsPlayerService, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                        action = MainActivity.INTENT_OPEN_PLAYER
                    },
                    PendingIntent.FLAG_IMMUTABLE
                )
            )
            addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(
                        this@IvsPlayerService,
                        if (isPlaying) {
                            androidx.media3.session.R.drawable.media3_icon_pause
                        } else {
                            androidx.media3.session.R.drawable.media3_icon_play
                        }
                    ),
                    ContextCompat.getString(
                        this@IvsPlayerService,
                        if (isPlaying) R.string.pause else R.string.resume
                    ),
                    PendingIntent.getService(
                        this@IvsPlayerService,
                        REQUEST_CODE_PLAY_PAUSE,
                        Intent(this@IvsPlayerService, IvsPlayerService::class.java).apply {
                            action = INTENT_PLAY_PAUSE
                        },
                        PendingIntent.FLAG_IMMUTABLE
                    )
                ).build()
            )
        }.build()
        foregroundAttemptedInStartCommand = true
        try {
            startMediaForeground(notification)
            lastNotifiedTitle = title
            lastNotifiedChannel = channelName
            lastNotifiedPlaying = isPlaying
            lastNotifiedOngoing = ongoing
            lastNotifiedArtworkUrl = artworkUrl
        } catch (e: Exception) {
            // An ordinary notification does not keep the service alive. Retry promotion on the next update.
            lastNotifiedPlaying = null
            DiagnosticLogger.w(TAG, "startForeground not allowed from background state", e)
            notificationManager?.notify(NOTIFICATION_ID, notification)
        }
    }

    private fun startMediaForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun promotePlaceholderForeground(): Boolean {
        foregroundAttemptedInStartCommand = true
        return runCatching {
            val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, getString(R.string.notification_playback_channel_id))
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
            }.setSmallIcon(R.drawable.notification_icon)
                .setContentTitle(getString(R.string.app_name))
                .setOnlyAlertOnce(true)
                .build()
            startMediaForeground(notification)
        }.isSuccess
    }

    private fun hasUnrestorableSession(): Boolean =
        currentUrl == null && multiPovDelegate == null

    private fun canResumeCurrentSession(ivsPlayer: Player?): Boolean {
        if (currentUrl.isNullOrBlank()) return false
        return ivsPlayer?.state == Player.State.READY ||
            ivsPlayer?.state == Player.State.ENDED ||
            playbackRequested
    }

    private fun stopAfterForegroundStart(onlyIfUnrestorable: Boolean = true) {
        val promoted = promotePlaceholderForeground()
        val handler = applicationHandler
        if (promoted && handler != null) {
            // Defer stopForeground/stopSelf until after onStartCommand returns so Android 11/12
            // commits the foreground transition before tearing down the service.
            handler.post {
                if (!onlyIfUnrestorable || hasUnrestorableSession()) {
                    stopPlayback()
                }
            }
        } else {
            stopPlayback()
        }
    }

    private fun satisfyForegroundStartIfNeeded(startedAsForeground: Boolean) {
        if (!startedAsForeground || foregroundAttemptedInStartCommand) return
        updateNotification(forceForeground = true)
        if (foregroundAttemptedInStartCommand) return
        if (currentUrl == null && multiPovDelegate == null) {
            stopAfterForegroundStart(onlyIfUnrestorable = true)
        } else {
            promotePlaceholderForeground()
        }
    }

    private fun dismissMediaNotificationAndSession() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        notificationManager?.cancel(NOTIFICATION_ID)
        session?.setPlaybackState(
            PlaybackState.Builder()
                .setState(PlaybackState.STATE_STOPPED, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 0f)
                .setActions(0L)
                .build()
        )
        session?.isActive = false
        lastNotifiedTitle = null
        lastNotifiedChannel = null
        lastNotifiedPlaying = null
        lastNotifiedOngoing = null
        lastNotifiedArtworkUrl = null
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        foregroundAttemptedInStartCommand = false
        if (intent == null) {
            return START_NOT_STICKY
        }
        val startedAsForeground = intent.getBooleanExtra(EXTRA_STARTED_AS_FOREGROUND, false)
        if (intent.action == ACTION_STOP_PLAYBACK) {
            DiagnosticLogger.i(TAG, "ACTION_STOP_PLAYBACK intent received, stopping service")
            UsagePing.clearPendingPlaybackError(KickLivePlayback.ENGINE_IVS)
            if (startedAsForeground) {
                stopAfterForegroundStart(onlyIfUnrestorable = false)
            } else {
                stopPlayback()
            }
            return START_NOT_STICKY
        }
        if (Intent.ACTION_MEDIA_BUTTON == intent.action) {
            val keyEvent = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
            if (keyEvent != null && keyEvent.action == KeyEvent.ACTION_DOWN) {
                when (keyEvent.keyCode) {
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> {
                        if (multiPovDelegate != null) {
                            if (multiPovDelegate?.isPlaying() == true) {
                                multiPovDelegate?.onPause()
                            } else {
                                multiPovDelegate?.onPlay()
                            }
                        } else {
                            val ivsPlayer = player
                            if (ivsPlayer?.state == Player.State.PLAYING) {
                                DiagnosticLogger.logNonUiPause(
                                    this@IvsPlayerService,
                                    "IvsPlayerService.onStartCommand.ACTION_MEDIA_BUTTON",
                                    "keyCode=${keyEvent.keyCode} (PLAY_PAUSE/HEADSETHOOK)",
                                    "state=${ivsPlayer.state} channel=$channelName"
                                )
                                pause(clearPlaybackRequest = true)
                            } else {
                                if (canResumeCurrentSession(ivsPlayer)) {
                                    play()
                                } else if (!restoreFromSavedRequest()) {
                                    // See KEYCODE_MEDIA_PLAY: startForegroundService
                                    // requires the service to go foreground here.
                                    stopAfterForegroundStart(onlyIfUnrestorable = true)
                                    return START_NOT_STICKY
                                }
                            }
                            updatePlaybackState()
                            updateNotification()
                        }
                    }
                    KeyEvent.KEYCODE_MEDIA_PLAY -> {
                        if (multiPovDelegate != null) {
                            multiPovDelegate?.onPlay()
                        } else {
                            val ivsPlayer = player
                            if (canResumeCurrentSession(ivsPlayer)) {
                                play()
                            } else if (!restoreFromSavedRequest()) {
                                // Started via startForegroundService (headset PLAY with
                                // the process dead) and nothing to restore: the service
                                // must still enter the foreground within the system
                                // timeout or the app crashes — post the idle state.
                                stopAfterForegroundStart(onlyIfUnrestorable = true)
                                return START_NOT_STICKY
                            }
                            updatePlaybackState()
                            updateNotification()
                        }
                    }
                    KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP -> {
                        DiagnosticLogger.logNonUiPause(
                            this@IvsPlayerService,
                            "IvsPlayerService.onStartCommand.ACTION_MEDIA_BUTTON",
                            "keyCode=${keyEvent.keyCode} (PAUSE/STOP)",
                            "state=${player?.state} channel=$channelName"
                        )
                        if (multiPovDelegate != null) {
                            multiPovDelegate?.onPause()
                        } else {
                            pause(clearPlaybackRequest = true)
                            if (keyEvent.keyCode == KeyEvent.KEYCODE_MEDIA_STOP) {
                                clearLastPlaybackRequestIfCurrent()
                            }
                            updatePlaybackState()
                            updateNotification()
                        }
                    }
                    KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                        if (!isLivePlayback()) {
                            val fastForwardMs = (prefs().getString(AppConstants.PLAYER_FORWARD, "10")?.toLongOrNull() ?: 10L).coerceIn(1L, 300L) * 1000L
                            runPlayerOp("media-next") { it.seekTo(it.position + fastForwardMs) }
                        }
                    }
                    KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                        if (!isLivePlayback()) {
                            val rewindMs = (prefs().getString(AppConstants.PLAYER_REWIND, "10")?.toLongOrNull() ?: 10L).coerceIn(1L, 300L) * 1000L
                            runPlayerOp("media-prev") { it.seekTo((it.position - rewindMs).coerceAtLeast(0L)) }
                        }
                    }
                }
            }
        } else when (intent.action) {
            INTENT_PLAY_PAUSE -> {
                if (multiPovDelegate != null) {
                    if (multiPovDelegate?.isPlaying() == true) {
                        multiPovDelegate?.onPause()
                    } else {
                        multiPovDelegate?.onPlay()
                    }
                } else {
                    val ivsPlayer = player
                    if (ivsPlayer?.state == Player.State.PLAYING) {
                        DiagnosticLogger.logPause(
                            callingContext = this@IvsPlayerService,
                            source = "IvsPlayerService.INTENT_PLAY_PAUSE",
                            reason = "Notification/Widget play/pause action received",
                            isUserInitiated = true,
                            engine = "AmazonIVS",
                            details = "channel=$channelName",
                        )
                        pause(clearPlaybackRequest = true)
                    } else {
                        play()
                    }
                    updatePlaybackState()
                    updateNotification()
                }
            }
            INTENT_RESUME_BACKGROUND_IF_LOCKED -> {
                if (multiPovDelegate != null) {
                    if (isDeviceLockedOrScreenOff() && !currentUrl.isNullOrBlank()) {
                        multiPovDelegate?.onPlay()
                    }
                } else if (playbackRequested && !suspendedByFocusLoss && !currentUrl.isNullOrBlank()) {
                    // Late SCREEN_OFF arrived after onStop paused for "unlocked PiP".
                    // Only resume audio when the device is actually locked/off now.
                    val state = player?.state
                    val resumable = state != null && state != Player.State.PLAYING && state != Player.State.ENDED
                    if (resumable && isDeviceLockedOrScreenOff()) {
                        playerDebugLog("late screen-off resume state=$state background=$backgroundPlaybackEnabled")
                        backgroundPlaybackEnabled = true
                        play()
                        updatePlaybackState()
                        updateNotification()
                    }
                }
            }
        }
        satisfyForegroundStartIfNeeded(startedAsForeground)
        return START_STICKY
    }

    private var boundClients = 0

    override fun onBind(intent: Intent?): IBinder {
        boundClients += 1
        disarmIdleStop()
        return ServiceBinder()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        boundClients = (boundClients - 1).coerceAtLeast(0)
        DiagnosticLogger.i(TAG, "IVS unbind background=$backgroundPlaybackEnabled requested=$playbackRequested state=${player?.state} promoted=${lastNotifiedPlaying != null}")
        // No state change will fire just because the fragment left; re-evaluate the
        // dead-stream watchdog so an already-dead stream cannot ride along unwatched.
        syncDeadStreamWatchdog()
        if (!backgroundPlaybackEnabled && !playbackRequested && multiPovDelegate == null) {
            stopSelf()
        }
        return super.onUnbind(intent)
    }

    inner class ServiceBinder : Binder() {
        fun getService() = this@IvsPlayerService
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (consumePipDismissedBackgroundAudioHandoff()) {
            return
        }
        super.onTaskRemoved(rootIntent)
        if (multiPovDelegate != null) {
            detachMultiPovSession()
        } else {
            UsagePing.clearPendingPlaybackError(KickLivePlayback.ENGINE_IVS)
            stopPlayback()
        }
    }

    fun markPipDismissedWithBackgroundAudio() {
        pipDismissedWithBackgroundAudioAtMs = SystemClock.elapsedRealtime()
    }

    // The handoff is only honored for a short window after the PiP window is dismissed;
    // a stale mark must not keep playback alive on an unrelated later task removal.
    private fun consumePipDismissedBackgroundAudioHandoff(): Boolean {
        val at = pipDismissedWithBackgroundAudioAtMs
        pipDismissedWithBackgroundAudioAtMs = 0L
        return at != 0L && SystemClock.elapsedRealtime() - at < PIP_DISMISS_HANDOFF_TTL_MS
    }

    private fun syncDynamicsProcessingWithPreference() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return
        }
        if (!prefs().getBoolean(AppConstants.PLAYER_AUDIO_COMPRESSOR, false)) {
            dynamicsProcessing?.enabled = false
            return
        }
        val audioSessionId = player?.audioSessionId?.takeIf { it > 0 } ?: return
        if (dynamicsProcessingAudioSessionId != audioSessionId || dynamicsProcessing == null) {
            reinitializeDynamicsProcessing(audioSessionId)
        } else if (dynamicsProcessing?.enabled != true) {
            dynamicsProcessing?.enabled = true
        }
    }

    private fun reinitializeDynamicsProcessing(audioSessionId: Int) {
        releaseDynamicsProcessing()
        createVoiceCompressorDynamicsProcessing(audioSessionId, TAG)?.let { instance ->
            dynamicsProcessing = instance
            dynamicsProcessingAudioSessionId = audioSessionId
        }
    }

    private fun releaseDynamicsProcessing() {
        val _ = runCatching { dynamicsProcessing?.release() }
        dynamicsProcessing = null
        dynamicsProcessingAudioSessionId = null
    }

    override fun onDestroy() {
        recoveryScope.cancel()
        saveLivePosition(force = true)
        clearLivePositionTracking()
        playerHandler.removeCallbacks(sleepTimerAction)
        destroying = true
        watchPlaybackActive = false
        isRunning = false
        UsagePing.notePlaybackEnded(KickLivePlayback.ENGINE_IVS)
        UsagePing.noteWatchStopped(this)
        becomingNoisyReceiver?.let { val _ = runCatching { unregisterReceiver(it) } }
        becomingNoisyReceiver = null
        ioScope.cancel()
        watchOwner.release()
        multiPovWatchCoordinator.clear()
        clearActiveLiveChannel()
        artworkDisposable?.dispose()
        artworkDisposable = null
        loadingArtworkUrl = null
        currentArtworkBitmap = null
        loadedArtworkUrl = null
        applicationHandler?.removeCallbacksAndMessages(null)
        wifiLockSafetyRunnable = null
        dismissMediaNotificationAndSession()
        session?.release()
        abandonAudioFocus()
        releaseDynamicsProcessing()
        playerHandler.removeCallbacksAndMessages(null)
        val doomed = player
        player = null
        servicePlayerListener?.let { listener -> val _ = runCatching { doomed?.removeListener(listener) } }
        servicePlayerListener = null
        doomed?.let(::releasePlayer)
        releasePlaybackLocks()
        wakeLock = null
        wifiLock = null
        prefs().unregisterOnSharedPreferenceChangeListener(rewardsPreferenceChangeListener)
        IncognitoMode.storage(this).unregisterOnSharedPreferenceChangeListener(rewardsPreferenceChangeListener)
        super.onDestroy()
    }

    private fun releasePlayer(target: Player) {
        val deadline = SystemClock.uptimeMillis() + SAFE_RELEASE_WAIT_MS
        val _ = runCatching {
            if (target.state == Player.State.PLAYING || target.state == Player.State.BUFFERING) target.pause()
        }
        playerHandler.post(object : Runnable {
            override fun run() {
                val state = runCatching { target.state }.getOrNull()
                val safe = state == null || state == Player.State.IDLE ||
                    state == Player.State.READY || state == Player.State.ENDED
                if (!safe && SystemClock.uptimeMillis() < deadline) {
                    playerHandler.postDelayed(this, SAFE_RELEASE_POLL_MS)
                    return
                }
                val _ = runCatching { target.setSurface(null) }
                evictPreloadedSources()
                val _ = runCatching { target.release() }
            }
        })
    }

    companion object {
        private const val TAG = "IvsPlayerService"
        private const val NOTIFICATION_ID = DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID
        private const val REQUEST_CODE_RESUME = 0
        private const val REQUEST_CODE_PLAY_PAUSE = 1
        private const val INTENT_PLAY_PAUSE = "com.xtrakick.app.IVS_PLAY_PAUSE"
        const val INTENT_RESUME_BACKGROUND_IF_LOCKED = "com.xtrakick.app.IVS_RESUME_BACKGROUND_IF_LOCKED"
        const val ACTION_STOP_PLAYBACK = "com.xtrakick.app.IVS_STOP_PLAYBACK"
        const val EXTRA_STARTED_AS_FOREGROUND = "com.xtrakick.app.IVS_STARTED_AS_FOREGROUND"
        private const val PIP_DISMISS_HANDOFF_TTL_MS = 15_000L

        @Volatile
        var isRunning: Boolean = false
            private set

        fun stopService(context: Context) {
            if (!isRunning) return
            try {
                val intent = Intent(context, IvsPlayerService::class.java).apply {
                    action = ACTION_STOP_PLAYBACK
                }
                context.startService(intent)
            } catch (e: Exception) {
                DiagnosticLogger.w(TAG, "Failed to send stop to IvsPlayerService", e)
            }
        }
        private const val LAST_PLAYBACK_CHANNEL_ID = "last_playback_channel_id"
        private const val LAST_PLAYBACK_LIVESTREAM_ID = "last_playback_livestream_id"
        private const val LAST_PLAYBACK_CHANNEL_LOGIN = "last_playback_channel_login"

        /** Safety timeout — locks are explicitly released on pause/stop, this is fallback only. */
        private const val WAKE_LOCK_TIMEOUT_MS = 10L * 60L * 1000L

        /** Grace period before a background READY/IDLE player is declared a dead stream. */
        private const val DEAD_STREAM_TIMEOUT_MS = 30_000L

        /** Cap on warm sources held for preload → loadSource swaps. */
        private const val MAX_PRELOADED_SOURCES = 2

        /** Pre-release wait budget for reaching a safe player state. */
        private const val SAFE_RELEASE_WAIT_MS = 1_000L
        private const val SAFE_RELEASE_POLL_MS = 50L
        internal const val ARTWORK_MAX_SIZE_PX = 512

        internal fun buildArtworkRequest(context: Context, url: String): ImageRequest.Builder =
            ImageRequest.Builder(context)
                .data(url)
                .size(ARTWORK_MAX_SIZE_PX, ARTWORK_MAX_SIZE_PX)
                .allowHardware(false)

        internal fun ensureSoftwareBitmap(bitmap: Bitmap?): Bitmap? {
            if (bitmap == null || bitmap.isRecycled) return null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && bitmap.config == Bitmap.Config.HARDWARE) {
                return runCatching { bitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
            }
            return bitmap
        }
    }
}

internal fun createVoiceCompressorDynamicsProcessing(audioSessionId: Int, tag: String): DynamicsProcessing? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
    var created: DynamicsProcessing? = null
    return runCatching {
        DynamicsProcessing(0, audioSessionId, null).apply {
            created = this
            for (channelIdx in 0 until channelCount) {
                for (bandIdx in 0 until getMbcByChannelIndex(channelIdx).bandCount) {
                    setMbcBandByChannelIndex(
                        channelIdx,
                        bandIdx,
                        getMbcBandByChannelIndex(channelIdx, bandIdx).apply {
                            attackTime = 0f
                            releaseTime = 0.25f
                            ratio = 1.6f
                            threshold = -50f
                            kneeWidth = 40f
                            preGain = 0f
                            postGain = 10f
                        }
                    )
                }
            }
            enabled = true
        }
    }.onFailure { error ->
        DiagnosticLogger.w(tag, "DynamicsProcessing initialization failed", error)
        val _ = runCatching { created?.release() }
    }.getOrNull()
}
