package com.xtrakick.app.ui.player

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.text.format.DateUtils
import android.util.Log
import android.view.SurfaceHolder
import android.view.View
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.core.content.edit
import androidx.core.view.isVisible
import androidx.media3.common.util.UnstableApi
import com.amazonaws.ivs.player.Cue
import com.amazonaws.ivs.player.Player
import com.amazonaws.ivs.player.PlayerException
import com.amazonaws.ivs.player.Quality
import com.amazonaws.ivs.player.TextCue
import com.amazonaws.ivs.player.TextTrack
import com.xtrakick.app.BuildConfig
import com.xtrakick.app.R
import com.xtrakick.app.model.ui.Stream
import com.xtrakick.app.model.ui.VideoStatsInfo
import com.xtrakick.app.ui.main.MainActivity
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.DiagnosticLogger
import com.xtrakick.app.util.getAlertDialogBuilder
import java.util.Locale
import com.xtrakick.app.util.KickApiHelper
import com.xtrakick.app.util.NetworkMonitor
import com.xtrakick.app.util.UsagePing
import com.xtrakick.app.util.prefs

@OptIn(UnstableApi::class)
class IvsPlayerFragment : PlayerFragment() {

    private var playbackService: IvsPlayerService? = null
    private var serviceConnection: ServiceConnection? = null
    private val player: Player?
        get() = playbackService?.player
    private var displayedCaption: String? = null
    private val captionTimeline = IvsCaptionTimeline()
    private val updateCaptionsAction = object : Runnable {
        override fun run() {
            val binding = bindingOrNull ?: return
            val text = captionTimeline.textAt(player?.position ?: 0L)
            if (text != displayedCaption) {
                displayedCaption = text
                binding.subtitleView.setCues(text?.let {
                    listOf(androidx.media3.common.text.Cue.Builder().setText(it).build())
                } ?: emptyList())
            }
            if (!captionTimeline.isEmpty) binding.subtitleView.postDelayed(this, 100L)
        }
    }
    private var playerListener: Player.Listener? = null
    private var detachedEarlyListener: Player.Listener? = null
    private var surfaceHolderCallback: SurfaceHolder.Callback? = null
    private var surfaceCreated = false
    private val updateProgressAction = Runnable { if (bindingOrNull != null && isAdded) updateProgress() }
    private val qualitiesByKey = linkedMapOf<String, Quality>()
    private var maxLadderQuality: Quality? = null
    private var currentUrl: String? = null
    private var recoveryInProgress = false
    private var sameUrlRetryAttempted = false
    private var resumeOnStart = false
    private var backgroundAudioTransitionRequested = false
    private var backgroundSaverApplied = false
    private var isCatchingUp = false
    private var pendingAutomaticQualityLog: String? = null
    private var pendingAutomaticQualityTransport: NetworkMonitor.NetworkType? = null
    private var lastBufferRecoveryTimeMs = 0L
    private val rebufferBreaker = RebufferCircuitBreaker()
    private val audioTransitionWatchdog = AudioTransitionWatchdog()
    private var networkLossGraceRunnable: Runnable? = null
    private var networkPauseApplied = false
    private var lastBandwidthKbps: Long? = null
    private var pendingQualityNudge: Quality? = null
    private var qualityNudgeSafetyRunnable: Runnable? = null
    private var downscaleRecoveryTicks = 0
    private var lastQualityNudgeTimeMs = 0L
    private var qualityAppliedForCurrentStream = false
    private var pendingSeekPosition: Long? = null

    private fun isQualityLockEnabled(): Boolean {
        return prefs.getBoolean(AppConstants.PLAYER_LOCK_QUALITY, false)
    }

    private fun playerDebugLog(message: String) {
        if (BuildConfig.DEBUG && prefs.getBoolean(AppConstants.DEBUG_PLAYER_BUFFER_LOGS, false)) {
            Log.d(TAG, message)
        }
    }

    private fun playerDebugWarn(message: String) {
        if (BuildConfig.DEBUG && prefs.getBoolean(AppConstants.DEBUG_PLAYER_BUFFER_LOGS, false)) {
            Log.w(TAG, message)
        }
    }

    /**
     * Serializes player mutations onto the SDK main looper (direct call when unbound),
     * so fragment touches can't race the service's load/play on another thread.
     */
    private fun runIvsOp(opName: String, block: (Player) -> Unit) {
        val service = playbackService
        if (service != null) {
            service.runPlayerOp(opName, block)
        } else {
            try {
                player?.let(block)
            } catch (e: Exception) {
                playerDebugWarn("player op $opName failed: ${e.message}")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            resumeOnStart = savedInstanceState.getBoolean(KEY_RESUME_ON_START, false)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_RESUME_ON_START, resumeOnStart)
    }

    override fun onResume() {
        super.onResume()
        val service = playbackService
        if (service != null) {
            detachedEarlyListener?.let { listener ->
                if (playerListener == null) {
                    service.setBackgroundPlaybackEnabled(false)
                    playerListener = listener
                    service.player?.addListener(listener)
                }
                detachedEarlyListener = null
            }
            service.ensureForegroundPromotion()
        }
        if (viewModel.restoreQuality) {
            viewModel.restoreQuality = false
            val targetQuality = viewModel.previousQuality ?: viewModel.qualities.keys.firstOrNull { it != AUDIO_ONLY_QUALITY }
            changeQuality(targetQuality)
        }
        if (player != null &&
            isVideoQuality(viewModel.quality) &&
            !backgroundSaverApplied
        ) {
            val lockQuality = isQualityLockEnabled()
            if (lockQuality && player?.isAutoQualityMode == true) {
                changeQuality(viewModel.quality)
            } else if (!lockQuality && player?.isAutoQualityMode == false) {
                applyQualityCeiling("quality-unlock", qualitiesByKey[viewModel.quality])
            }
        }
        attachSurfaceIfAvailable()
        if (resumeOnStart && player?.state != Player.State.PLAYING) {
            playbackService?.let { resumePlaybackOrReload(it, "onResume") }
        }
        if (serviceConnection != null) {
            startIvsService(Intent(requireContext(), IvsPlayerService::class.java))
        }
    }

    override fun onStart() {
        super.onStart()
        surfaceHolderCallback?.let { binding.playerSurface.holder.removeCallback(it) }
        val callback = object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surfaceCreated = true
                val service = playbackService
                attachSurfaceIfAvailable()
                if (resumeOnStart && player?.state != Player.State.PLAYING) {
                    service?.let { resumePlaybackOrReload(it, "surfaceCreated") }
                }
                clearFreezeFrame()
                updatePlayingState()
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surfaceCreated = false
                if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) &&
                    shouldContinuePlaybackInBackground() &&
                    playbackService?.isPlaybackRequested() == true
                ) {
                    playerListener?.let {
                        player?.removeListener(it)
                        detachedEarlyListener = it
                    }
                    playerListener = null
                    playbackService?.setBackgroundPlaybackEnabled(true)
                }
                playbackService?.attachSurface(null)
            }
        }
        binding.playerSurface.holder.addCallback(callback)
        surfaceHolderCallback = callback
        if (binding.playerSurface.holder.surface?.isValid == true) {
            surfaceCreated = true
        }
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (serviceConnection !== this || bindingOrNull == null || !isAdded) {
                    return
                }
                val binder = service as IvsPlayerService.ServiceBinder
                val boundService = binder.getService()
                playbackService = boundService
                val sleepTimeLeft = (activity as? MainActivity)?.getSleepTimerTimeLeft() ?: 0L
                if (sleepTimeLeft > 0L) boundService.setSleepTimer(sleepTimeLeft)
                boundService.setKickViewerMetadata(
                    channelId = requireArguments().getString(KEY_CHANNEL_ID)
                        .takeIf { requireArguments().getString(KEY_STREAM_SOURCE).equals(AppConstants.KICK, true) },
                    livestreamId = requireArguments().getString(KEY_STREAM_ID)
                        .takeIf { requireArguments().getString(KEY_STREAM_SOURCE).equals(AppConstants.KICK, true) },
                    channelLogin = requireArguments().getString(KEY_CHANNEL_LOGIN)
                        .takeIf { requireArguments().getString(KEY_STREAM_SOURCE).equals(AppConstants.KICK, true) },
                )
                if (viewModel.started) {
                    boundService.updateStreamMetadata(
                        livestreamId = requireArguments().getString(KEY_STREAM_ID),
                        startedAt = requireArguments().getString(KEY_STARTED_AT)?.let { KickApiHelper.parseIso8601DateUTC(it) },
                        expectedChannelLogin = requireArguments().getString(KEY_CHANNEL_LOGIN),
                    )
                }
                // Prefer this fragment's own URL/args over the reused service's URL:
                // after stopPlayback() clears it, a fresh fragment falls through to
                // its own resolve instead of briefly resuming the previous stream.
                currentUrl = currentUrl ?: requireArguments().getString(KEY_RESOLVED_STREAM_URL) ?: boundService.currentUrl
                boundService.setBackgroundPlaybackEnabled(false)
                attachSurfaceIfAvailable()
                if (viewModel.quality == CHAT_ONLY_QUALITY) {
                    boundService.enterChatOnly()
                    binding.playerSurface.visibility = View.GONE
                } else if (viewModel.quality == AUDIO_ONLY_QUALITY) {
                    binding.playerSurface.visibility = View.GONE
                } else {
                    binding.playerSurface.visibility = View.VISIBLE
                }
                restoreForegroundCeiling()
                val listener = object : Player.Listener() {
                    private fun isActive(): Boolean = playerListener === this && bindingOrNull != null && isAdded

                    override fun onTextTracksChanged(tracks: List<TextTrack>) {
                        if (!isActive()) return
                        toggleSubtitles(prefs.getBoolean(AppConstants.PLAYER_SUBTITLES_ENABLED, false))
                    }

                    override fun onTextTrackChanged(track: TextTrack?) {
                        if (!isActive()) return
                        clearCaptions()
                        setSubtitlesButton()
                    }

                    override fun onCue(cue: Cue) {
                        if (!isActive()) return
                        if (cue !is TextCue || !prefs.getBoolean(AppConstants.PLAYER_SUBTITLES_ENABLED, false)) return
                        val selected = player?.textTrack ?: return
                        if (cue.trackId != null && cue.trackId != selected.id) return
                        val subtitleView = bindingOrNull?.subtitleView ?: return
                        captionTimeline.add(cue.text, cue.startTime, cue.endTime, player?.position ?: 0L)
                        subtitleView.removeCallbacks(updateCaptionsAction)
                        updateCaptionsAction.run()
                    }

                    override fun onDurationChanged(duration: Long) {
                        if (!isActive()) return
                        val controls = bindingOrNull?.playerControls ?: return
                        controls.progressBar.setDuration(duration.coerceAtLeast(0L))
                        if (duration > 0L) {
                            controls.duration.text = DateUtils.formatElapsedTime(duration / 1000)
                            pendingSeekPosition?.let { pos ->
                                pendingSeekPosition = null
                                seek(pos.coerceIn(0L, duration))
                            }
                        }
                        updateProgress()
                    }

                    override fun onStateChanged(state: Player.State) {
                        if (!isActive()) return
                        if (state == Player.State.READY) toggleSubtitles(prefs.getBoolean(AppConstants.PLAYER_SUBTITLES_ENABLED, false))
                        if (state == Player.State.IDLE || state == Player.State.ENDED) clearCaptions()
                        setSubtitlesButton()
                        playerLoading.buffering = state == Player.State.BUFFERING
                        if (state == Player.State.READY || state == Player.State.PLAYING) {
                            pendingSeekPosition?.let { pos ->
                                val dur = player?.duration ?: 0L
                                if (dur > 0L) {
                                    pendingSeekPosition = null
                                    seek(pos.coerceIn(0L, (dur - 1000L).coerceAtLeast(0L)))
                                } else if (state == Player.State.PLAYING) {
                                    pendingSeekPosition = null
                                    seek(pos)
                                }
                            }
                        }
                        if (state != Player.State.PLAYING) {
                            clearScrollingChat()
                            resetCatchupState()
                        }
                        if (state == Player.State.BUFFERING) {
                            downscaleRecoveryTicks = 0
                            val bufferingPlayer = player
                            if (bufferingPlayer != null) {
                                playerDebugLog(
                                    "fragment buffering liveLatency=${bufferingPlayer.liveLatency} " +
                                        "buffered=${bufferingPlayer.bufferedPosition} " +
                                        "position=${bufferingPlayer.position}"
                                )
                            }
                            // A lone stall is normal; a cluster after playback started means
                            // the session is stuck (stale URL, wedged estimator) —
                            // reload with a fresh URL.
                            if (!recoveryInProgress &&
                                lastBufferRecoveryTimeMs > 0L &&
                                rebufferBreaker.record(SystemClock.uptimeMillis())
                            ) {
                                playerDebugLog("repeated rebuffering, reloading with fresh URL")
                                reloadIvsLiveStreamWithFreshUrl("repeated rebuffering")
                            }
                        } else if (state == Player.State.PLAYING) {
                            clearFreezeFrame()
                            lastBufferRecoveryTimeMs = SystemClock.uptimeMillis()

                        } else if (state == Player.State.ENDED && videoType == STREAM &&
                            playbackService?.shouldRecoverLiveEndInFragment() == true
                        ) {
                            DiagnosticLogger.logNonUiPause(
                                context,
                                "IvsPlayerFragment.onStateChanged",
                                "Player.State.ENDED on live stream",
                                "latency=${player?.liveLatency}ms pos=${player?.position}ms buf=${player?.bufferedPosition}ms"
                            )
                            recoverFromLiveStreamEnded()
                            return
                        } else if ((state == Player.State.READY || state == Player.State.ENDED) &&
                            playbackService?.isPlaybackRequested() == false &&
                            lastPausedTimestampMs == 0L
                        ) {
                            noteStreamPaused()
                            captureFreezeFrame()
                        }
                        if (state == Player.State.READY || state == Player.State.PLAYING) {
                            if (!viewModel.loaded.value) {
                                viewModel.loaded.value = true
                            }
                            populateQualities()
                        }
                        updatePlayingState()
                    }

                    override fun onError(exception: PlayerException) {
                        if (!isActive() || playbackService?.isPaused() == true) return
                        DiagnosticLogger.logPause(
                            callingContext = context,
                            source = "IvsPlayerFragment.onError",
                            reason = "PlayerException code=${exception.code} type=${exception.errorType} source=${exception.source} session=${player?.sessionId}: ${exception.errorMessage}",
                            isUserInitiated = false,
                            engine = "AmazonIVS",
                            details = "channel=${arguments?.getString(KEY_CHANNEL_LOGIN)} state=${player?.state}",
                            throwable = exception,
                        )
                        playerDebugWarn(
                            "IVS playback error code=${exception.code} type=${exception.errorType} source=${exception.source} session=${player?.sessionId}: ${exception.errorMessage}"
                        )
                        if (isStreamOfflineError(exception)) {
                            handleIvsStreamOffline()
                        } else {
                            retryIvsPlayback(showMessage = true)
                        }
                    }

                    override fun onRebuffering() {
                        if (!isActive()) return
                        playerLoading.buffering = true
                        resetCatchupState()
                        downscaleRecoveryTicks = 0
                        cancelQualityNudge()
                    }

                    override fun onSeekCompleted(position: Long) {
                        if (!isActive()) return
                        updateProgress()
                    }

                    override fun onVideoSizeChanged(width: Int, height: Int) = Unit

                    override fun onQualityChanged(quality: Quality) {
                        if (!isActive()) return
                        playerDebugLog("IVS onQualityChanged -> ${quality.name} (${quality.width}x${quality.height}, ${quality.bitrate} bps) saverApplied=$backgroundSaverApplied")
                        val nudgeTarget = pendingQualityNudge
                        if (nudgeTarget != null && (quality == nudgeTarget || quality.name == nudgeTarget.name)) {
                            cancelQualityNudge()
                            finishQualityNudge("quality-nudge", nudgeTarget)
                        }
                        if (automaticQualityChangeInProgress) {
                            val key = qualitiesByKey.entries.find { it.value == quality }?.key
                            if (key != null) {
                                viewModel.quality = key
                                if (pendingAutomaticQualityLog == key) {
                                    val transport = pendingAutomaticQualityTransport
                                    pendingAutomaticQualityLog = null
                                    pendingAutomaticQualityTransport = null
                                    logAutomaticQualityChange(key, transport)
                                } else if (pendingAutomaticQualityLog != null) {
                                    pendingAutomaticQualityLog = null
                                    pendingAutomaticQualityTransport = null
                                }
                            }
                        }
                        setQualityText()
                    }
                }
                playerListener = listener
                player?.addListener(listener)
                toggleSubtitles(prefs.getBoolean(AppConstants.PLAYER_SUBTITLES_ENABLED, false))
                if (resumeOnStart && player?.state != Player.State.PLAYING) {
                    resumePlaybackOrReload(boundService, "onServiceConnected")
                } else {
                    if (player?.state == Player.State.PLAYING) clearFreezeFrame()
                    recoverEmptyIvsServiceIfNeeded(boundService)
                }
                val hasPlaybackState = player?.state == Player.State.READY ||
                    player?.state == Player.State.PLAYING || player?.state == Player.State.BUFFERING
                if (viewModel.started && hasPlaybackState) {
                    if (!viewModel.loaded.value) {
                        viewModel.loaded.value = true
                    }
                    populateQualities()
                }
                updatePlayingState()
                if ((isInitialized || !enableNetworkCheck) && !viewModel.started) {
                    startPlayer()
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                playbackService = null
            }
        }
        serviceConnection = connection
        val intent = Intent(requireContext(), IvsPlayerService::class.java)
        startIvsService(intent)
        requireContext().bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }

    private fun startIvsService(intent: Intent): Boolean {
        return try {
            requireContext().startService(intent)
            true
        } catch (e: Exception) {
            if (!isBackgroundServiceStartDenied(e)) {
                DiagnosticLogger.w(TAG, "Failed to start IvsPlayerService", e)
                return false
            }
            DiagnosticLogger.w(
                TAG,
                "IVS service start denied (proceeding with bindService) " +
                    "foreground=${lifecycle.currentState} urlPresent=${!requireArguments().getString(KEY_RESOLVED_STREAM_URL).isNullOrBlank()}",
                e
            )
            false
        }
    }

    private fun isBackgroundServiceStartDenied(error: Throwable): Boolean {
        return (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            error.javaClass.name == "android.app.BackgroundServiceStartNotAllowedException") ||
            (error is IllegalStateException && error.message?.contains("Not allowed to start service", ignoreCase = true) == true)
    }

    override fun initialize() {
        if (player != null && !viewModel.started) {
            startPlayer()
        }
        super.initialize()
    }

    private fun updatePlayingState() {
        val controls = bindingOrNull?.playerControls ?: return
        val isPlaying = isPlaybackPlaying()
        val state = player?.state ?: Player.State.IDLE
        playerLoading.buffering = state == Player.State.BUFFERING
        with(controls) {
            if (isPlaying) {
                playPause.setImageResource(R.drawable.baseline_pause_black_48)
                playPause.contentDescription = getString(R.string.pause)
                if (videoType == STREAM && !prefs.getBoolean(AppConstants.PLAYER_PAUSE, false)) {
                    playPause.visibility = View.GONE
                } else {
                    playPause.visibility = View.VISIBLE
                }
            } else {
                playPause.setImageResource(R.drawable.baseline_play_arrow_black_48)
                playPause.contentDescription = getString(R.string.play)
                playPause.visibility = View.VISIBLE
            }
            val duration = player?.duration?.takeIf { it > 0 } ?: 0L
            progressBar.setDuration(duration)
            if (viewModel.quality == CHAT_ONLY_QUALITY) playPause.visibility = View.GONE
        }
        setPipActions(isPlaying)
        controllerAutoHide = isPlaying
        if (!prefs.getBoolean(AppConstants.PLAYER_KEEP_SCREEN_ON_WHEN_PAUSED, false) && canEnterPictureInPicture()) {
            view?.keepScreenOn = isPlaying
        }
        updateProgress()
        if (isPlaying) {
            sameUrlRetryAttempted = false
            rescheduleHideController()
        }
        if (videoType != STREAM && useController) {
            showController()
        }
    }

    private fun populateQualities() {
        val ivsPlayer = player ?: return
        val availableQualities = ivsPlayer.qualities
            .sortedWith(compareByDescending<Quality> { it.height }.thenByDescending { it.framerate }.thenByDescending { it.bitrate })
        if (availableQualities.isEmpty()) return
        qualitiesByKey.clear()
        maxLadderQuality = availableQualities.firstOrNull()
        val map = linkedMapOf<String, Pair<String, String?>>()
        map[AUTO_QUALITY] = getString(R.string.auto) to null
        availableQualities.forEach { quality ->
            val baseKey = KickLivePlayback.qualityKey(quality)
            // disambiguate variants sharing a name with the bitrate, e.g. "720p 2.5 Mbps"
            val key = if (qualitiesByKey.containsKey(baseKey)) {
                val bitrateSuffix = KickLivePlayback.bitrateLabel(quality)
                val suffixed = if (bitrateSuffix != null) "$baseKey $bitrateSuffix" else baseKey
                generateSequence(suffixed) { "$it+" }.first { !qualitiesByKey.containsKey(it) }
            } else {
                baseKey
            }
            qualitiesByKey[key] = quality
            map[key] = KickLivePlayback.qualityLabel(quality) to null
            if (quality.bitrate > 0) {
                KickLivePlayback.recordBitrate(key, quality.bitrate)
            }
        }
        map[AUDIO_ONLY_QUALITY] = getString(R.string.audio_only) to null
        map[CHAT_ONLY_QUALITY] = getString(R.string.chat_only) to null
        if (map != viewModel.qualities) {
            val previousQuality = viewModel.quality
            viewModel.qualities = map
            // Preserve an explicit manual selection across ladder refreshes
            // (e.g. post-rebuffer repopulate). Only fall back to default when
            // the current key vanished; otherwise re-applying the same quality
            // would flicker renditions after every stall.
            if (previousQuality == null || !map.containsKey(previousQuality)) {
                setDefaultQuality()
            } else {
                viewModel.quality = previousQuality
            }
            changePlayerMode()
            val shouldApply = !qualityAppliedForCurrentStream ||
                viewModel.quality != previousQuality ||
                !qualitiesByKey.containsKey(previousQuality) ||
                (viewModel.quality != AUTO_QUALITY && ivsPlayer.isAutoQualityMode) ||
                (isQualityLockEnabled() && viewModel.quality != AUTO_QUALITY)
            if (shouldApply) {
                qualityAppliedForCurrentStream = true
                runAutomaticQualityChange {
                    changeQuality(viewModel.quality)
                }
            } else {
                setQualityText()
            }
        } else if (!qualityAppliedForCurrentStream && viewModel.quality != null) {
            qualityAppliedForCurrentStream = true
            runAutomaticQualityChange {
                changeQuality(viewModel.quality)
            }
        }
    }

    override fun startStream(url: String?) {
        clearCaptions()
        val resolvedUrl = url?.takeIf { it.isNotBlank() } ?: return
        if (viewModel.isLiveRewound && pendingSeekPosition == null && currentUrl == resolvedUrl) {
            pendingSeekPosition = player?.position?.takeIf { it > 0L }
        }
        hideOfflineOverlay()
        recoveryInProgress = false
        qualityAppliedForCurrentStream = false
        backgroundSaverApplied = false
        cancelQualityNudge()
        lastQualityNudgeTimeMs = 0L
        if (currentUrl != resolvedUrl) {
            clearVideoReturn()
            sameUrlRetryAttempted = false
        }
        currentUrl = resolvedUrl
        requireArguments().putString(KEY_RESOLVED_STREAM_URL, resolvedUrl)
        if (viewModel.quality == CHAT_ONLY_QUALITY) {
            playbackService?.enterChatOnly()
            bindingOrNull?.playerSurface?.visibility = View.GONE
            viewModel.loaded.value = true
            updatePlayingState()
            return
        }
        rebufferBreaker.reset()
        lastBandwidthKbps = null
        lastBufferRecoveryTimeMs = 0L
        viewModel.playlistUrl = null
        viewModel.loaded.value = false
        bindingOrNull?.let { b ->
            b.playerSurface.visibility =
                if (viewModel.quality == AUDIO_ONLY_QUALITY) View.GONE else View.VISIBLE
            b.playerControls.progressBar.setDuration(0L)
            b.playerControls.duration.text = null
            b.playerControls.position.text = null
        }
        attachSurfaceIfAvailable()
        val preferredQuality = resolvePreferredQualityForCurrentNetwork()
            ?: resolveConfiguredQualityPreference(networkMonitor.isCellular)
        val initialBitrate = KickLivePlayback.resolveInitialBitrate(preferredQuality)
        val isKickSource = requireArguments().getString(KEY_STREAM_SOURCE).let {
            it == null || it.equals(AppConstants.KICK, true)
        }
        playbackService?.playStream(
            url = resolvedUrl,
            title = requireArguments().getString(KEY_TITLE),
            channelName = requireArguments().getString(KEY_CHANNEL_NAME),
            channelLogo = requireArguments().getString(KEY_CHANNEL_LOGO),
            streamStartedAtMs = requireArguments().getString(KEY_STARTED_AT)?.let { KickApiHelper.parseIso8601DateUTC(it) },
            channelId = requireArguments().getString(KEY_CHANNEL_ID).takeIf { isKickSource },
            livestreamId = requireArguments().getString(KEY_STREAM_ID).takeIf { isKickSource },
            channelLogin = requireArguments().getString(KEY_CHANNEL_LOGIN).takeIf { isKickSource },
            initialBitrate = initialBitrate,
            isLiveRewound = viewModel.isLiveRewound,
            initialRewindPositionMs = pendingSeekPosition.takeIf { viewModel.isLiveRewound },
        )
        updatePlayingState()
    }

    override fun updateChannelLogo(logo: String?) {
        val clean = logo?.takeIf { it.isNotBlank() } ?: return
        playbackService?.updateChannelLogo(clean)
    }

    override fun updateStreamMetadata(streamId: String?, startedAt: String?) {
        playbackService?.updateStreamMetadata(
            livestreamId = streamId,
            startedAt = startedAt?.let { KickApiHelper.parseIso8601DateUTC(it) },
            expectedChannelLogin = requireArguments().getString(KEY_CHANNEL_LOGIN),
        )
    }

    override fun getLiveBehindOffsetMs(): Long = player?.liveLatency?.takeIf { it > 0L } ?: 0L

    override fun getCurrentPosition(): Long? = pendingSeekPosition ?: player?.position

    override fun pausePlaybackForOverlay() {
        DiagnosticLogger.logPause(
            callingContext = context,
            source = "IvsPlayerFragment.pausePlaybackForOverlay",
            reason = "Overlay opened",
            isUserInitiated = true,
            engine = "AmazonIVS",
            details = "channel=${arguments?.getString(KEY_CHANNEL_LOGIN)}",
        )
        player?.pause()
    }

    override fun resumePlaybackAfterOverlay() {
        player?.play()
    }

    override fun getCurrentSpeed(): Float? = player?.playbackRate
    override fun isPlaybackPlaying() = playbackService?.isPaused() != true && player?.state == Player.State.PLAYING

    override fun getCurrentVolume(): Float? = player?.volume

    override fun playPause() {
        if (viewModel.quality == CHAT_ONLY_QUALITY) return
        when (player?.state) {
            Player.State.PLAYING -> {
                noteStreamPaused()
                captureFreezeFrame()
                DiagnosticLogger.logPause(
                    callingContext = context,
                    source = "IvsPlayerFragment.playPause",
                    reason = "User tapped Play/Pause button in UI",
                    isUserInitiated = true,
                    engine = "AmazonIVS",
                    details = "channel=${arguments?.getString(KEY_CHANNEL_LOGIN)} state=${player?.state}",
                )
                playbackService?.pause(clearPlaybackRequest = true)
            }
            Player.State.READY,
            Player.State.ENDED -> {
                if (!isPausedLiveStreamStale() || !reloadIvsLiveStreamWithFreshUrl("stale pause resume")) {
                    playbackService?.play()
                }
            }
            Player.State.IDLE -> {
                if (!reloadIvsLiveStreamWithFreshUrl("idle play")) {
                    currentUrl?.let { startStream(it) } ?: playbackService?.play()
                }
            }
            else -> {
                val url = currentUrl ?: resolveStreamUrl()
                if (!url.isNullOrBlank()) {
                    if (!reloadIvsLiveStreamWithFreshUrl("unresponsive play")) {
                        startStream(url)
                    }
                }
            }
        }
    }

    override fun seek(position: Long) {
        if (seekChatOnly(position)) {
            pendingSeekPosition = null
            return
        }
        if (pendingSeekPosition != null) {
            pendingSeekPosition = position.coerceAtLeast(0L)
            playbackService?.noteRewindSeek(position)
            return
        }
        clearCaptions()
        playbackService?.noteRewindSeek(position)
        runIvsOp("fragment-seek") { it.seekTo(position) }
        activeChatFragment()?.seekTo(position)
    }

    override fun getDuration(): Long? = player?.duration?.takeIf { it > 0L }

    override fun switchLiveToVod(vodUrl: String, targetPositionMs: Long, startedAtStr: String?) {
        if (viewModel.isLiveRewound) {
            seek(targetPositionMs)
            return
        }
        if (currentUrl != null) {
            viewModel.liveStreamUrl = currentUrl
        }
        viewModel.isLiveRewound = true
        cancelPendingSkip()
        resetCatchupState()
        pendingSeekPosition = targetPositionMs
        if (viewModel.quality == CHAT_ONLY_QUALITY) {
            startChatOnlyClock(targetPositionMs)
            pendingSeekPosition = null
        }
        startStream(vodUrl)
        updateLiveRewindUi(isRewound = true)
        val effectiveStart = startedAtStr ?: requireArguments().getString(KEY_STARTED_AT) ?: viewModel.stream.value?.startedAt
        startChatLiveRewind(effectiveStart, targetPositionMs)
    }

    override fun returnLiveEdge() {
        cancelPendingSkip()
        val liveUrl = prepareReturnToLive()
        pendingSeekPosition = null
        player?.setRebufferToLive(true)
        if (!liveUrl.isNullOrBlank()) {
            startStream(liveUrl)
        } else {
            reloadKickStreamWithFreshResolvedUrl(reason = "return-to-live")
        }
        updateLiveRewindUi(isRewound = false)
        activeChatFragment()?.returnToLiveChat()
    }

    override fun seekToLivePosition() {
        clearCaptions()
        if (viewModel.isLiveRewound) {
            returnLiveEdge()
            context?.let {
                Toast.makeText(it, R.string.syncing_to_live, Toast.LENGTH_SHORT).show()
            }
            return
        }
        val ivsPlayer = player ?: return
        // A fresh load starts a couple segments back, so reloading near-live lands
        // around the live edge floor (~1.8s–2.2s). Skip reload only when latency is
        // already within the target drift threshold; otherwise reload to sync to the live edge.
        val latency = ivsPlayer.liveLatency.takeIf { it > 0L }
        val target = LiveLatencySettings.resolve(prefs).targetOffsetMs
        if (ivsPlayer.duration <= 0L && latency != null && latency <= target + GO_LIVE_SKIP_THRESHOLD_MS) {
            context?.let {
                Toast.makeText(it, R.string.ivs_already_live, Toast.LENGTH_SHORT).show()
            }
            return
        }
        // Only an explicit tap jumps to live; auto paths always resume in place.
        ivsPlayer.setRebufferToLive(true)
        resetCatchupState()
        lastBufferRecoveryTimeMs = 0L
        val duration = ivsPlayer.duration
        if (duration > 0L) {
            ivsPlayer.seekTo(duration)
        } else {
            currentUrl?.let { ivsPlayer.load(Uri.parse(it)) }
            playbackService?.play()
        }
        context?.let {
            Toast.makeText(it, R.string.syncing_to_live, Toast.LENGTH_SHORT).show()
        }
    }

    override fun setPlaybackSpeed(speed: Float) {
        super.setPlaybackSpeed(speed)
        runIvsOp("fragment-set-rate") { it.setPlaybackRate(speed) }
    }

    override fun changeVolume(volume: Float, fromUser: Boolean, persistPref: Boolean) {
        super.changeVolume(volume, fromUser, persistPref)
        runIvsOp("fragment-set-volume") { it.setVolume(volume) }
        playbackService?.onUserVolumeChanged(volume)
        if (persistPref && (!isVolumeReduced || fromUser)) {
            prefs.edit { putInt(AppConstants.PLAYER_VOLUME, (volume * 100f).toInt()) }
        }
    }

    override fun updateProgress() {
        val controls = bindingOrNull?.playerControls ?: return
        with(controls) {
            val latency = if (viewModel.isLiveRewound) null else player?.liveLatency?.takeIf { it > 0L }
            val catchupEnabled = prefs.getBoolean(AppConstants.PLAYER_IVS_LATENCY_CATCHUP, true)
            val latencyConfig = LiveLatencySettings.resolve(prefs)
            val targetOffsetMs = latencyConfig.targetOffsetMs
            updateLatency(latency, targetOffsetMs)

            val ivsPlayer = player
            if (ivsPlayer != null && ivsPlayer.state == Player.State.PLAYING) {
                playerLoading.buffering = false
                val estimatedFallbackMs = KickLivePlayback.estimateLiveForwardBufferMs(
                    latency,
                    latencyConfig.rebufferMs,
                    latencyConfig.maxBufferMs
                )
                val forwardBufferMs = computeEffectiveBufferMs(ivsPlayer, estimatedFallbackMs)
                val now = SystemClock.uptimeMillis()

                val targetQuality = getTargetQuality()
                val isDownscaled = isDownscaled(ivsPlayer.quality, targetQuality)

                // Option A: Auto-recovery watchdog when downscaled in adaptive mode
                if (ivsPlayer.isAutoQualityMode &&
                    isDownscaled &&
                    targetQuality != null &&
                    !backgroundSaverApplied &&
                    !isQualityLockEnabled()
                ) {
                    val isBufferHealthy = KickLivePlayback.isBufferHealthyForRecovery(
                        forwardBufferMs = forwardBufferMs,
                        bandwidthEstimateBps = ivsPlayer.bandwidthEstimate,
                        targetBitrateBps = targetQuality.bitrate
                    )
                    val hasSufficientBandwidth = KickLivePlayback.hasSufficientBandwidth(
                        bandwidthEstimateBps = ivsPlayer.bandwidthEstimate,
                        targetBitrateBps = targetQuality.bitrate
                    )

                    if (isBufferHealthy && hasSufficientBandwidth) {
                        downscaleRecoveryTicks++
                        val cooldownElapsed = (now - lastQualityNudgeTimeMs) >= QUALITY_RECOVERY_COOLDOWN_MS
                        if (downscaleRecoveryTicks >= DOWNSCALE_RECOVERY_REQUIRED_TICKS &&
                            cooldownElapsed &&
                            pendingQualityNudge == null
                        ) {
                            downscaleRecoveryTicks = 0
                            lastQualityNudgeTimeMs = now
                            playerDebugLog(
                                "IVS auto-recovery: buffer=${forwardBufferMs}ms, " +
                                    "bw=${ivsPlayer.bandwidthEstimate / 1000}kbps -> nudging up to ${targetQuality.name}"
                            )
                            nudgeQualityToTarget(targetQuality)
                        }
                    } else {
                        downscaleRecoveryTicks = 0
                    }
                } else {
                    downscaleRecoveryTicks = 0
                }

                if (catchupEnabled && latency != null) {
                    val isInGracePeriod = (now - lastBufferRecoveryTimeMs) < LiveLatencySettings.REBUFFER_GRACE_PERIOD_MS
                    // Only the lowest-latency profile may exceed 1.08x (max 1.12x).
                    val profile = prefs.getString(AppConstants.PLAYER_LATENCY_PROFILE, LiveLatencySettings.DEFAULT_PROFILE)
                    val maxSpeed = LiveLatencySettings.maxIvsCatchupSpeed(profile, latencyConfig.maxPlaybackSpeed)

                    val desiredSpeed = LiveLatencySettings.calculateIvsCatchupSpeed(
                        latencyMs = latency,
                        targetOffsetMs = targetOffsetMs,
                        forwardBufferMs = forwardBufferMs,
                        isInGracePeriod = isInGracePeriod,
                        maxSpeedLimit = maxSpeed,
                        isCurrentlyCatchingUp = isCatchingUp,
                        minSpeedLimit = latencyConfig.minPlaybackSpeed
                    )

                    // Coordinate catch-up with resolution recovery:
                    // Avoid depleting thin buffers while downscaled from a manual target quality.
                    // However, if forward buffer is comfortably deep (at least 2x rebuffer threshold, min 3000ms),
                    // or if playing on Auto, catch-up can safely run.
                    val shouldHoldCatchupForResolution = viewModel.quality != AUTO_QUALITY &&
                        isDownscaled &&
                        !KickLivePlayback.isBufferSafeForDownscaledCatchup(forwardBufferMs, latencyConfig.rebufferMs)
                    val speedToApply = if (shouldHoldCatchupForResolution) {
                        null
                    } else {
                        desiredSpeed
                    }

                    if (speedToApply != null) {
                        if (ivsPlayer.playbackRate != speedToApply) {
                            playerDebugLog("IVS catch-up: latency=${latency}ms buf=${forwardBufferMs}ms -> setting speed to ${speedToApply}x")
                            runIvsOp("fragment-catchup-rate") { it.setPlaybackRate(speedToApply) }
                            isCatchingUp = true
                        }
                    } else {
                        if (isCatchingUp) {
                            playerDebugLog("IVS catch-up: latency=${latency}ms buf=${forwardBufferMs}ms target (~${targetOffsetMs}ms), restoring speed to 1.0x")
                        }
                        resetCatchupState()
                    }
                } else {
                    resetCatchupState()
                }

                if (audioTransitionWatchdog.isArmed()) {
                    if (recoveryInProgress) {
                        audioTransitionWatchdog.resetObservation()
                    } else if (audioTransitionWatchdog.onPosition(ivsPlayer.position, now)) {
                        playerDebugLog("audio-only watchdog: PLAYING without position progress, reloading")
                        reloadIvsLiveStreamWithFreshUrl("audio-only watchdog")
                    }
                }
            } else {
                downscaleRecoveryTicks = 0
                resetCatchupState()
                audioTransitionWatchdog.resetObservation()
            }

            val currentPosition = ivsPlayer?.position ?: 0L
            if (viewModel.isLiveRewound && currentPosition > 0L) {
                activeChatFragment()?.updatePosition(currentPosition)
            }

            if (root.isVisible && !progressBar.isPressed) {
                val dur = ivsPlayer?.duration ?: 0L
                progressBar.setPosition(currentPosition)
                progressBar.setBufferedPosition(ivsPlayer?.bufferedPosition ?: 0L)
                if (dur > 0L) {
                    progressBar.setDuration(dur)
                    duration.text = DateUtils.formatElapsedTime(dur / 1000)
                }
                position.text = if (currentPosition > 0L) {
                    DateUtils.formatElapsedTime(currentPosition / 1000)
                } else {
                    null
                }
            }
            root.removeCallbacks(updateProgressAction)
            if (ivsPlayer?.state == Player.State.PLAYING || ivsPlayer?.state == Player.State.BUFFERING) {
                val pollDelayMs = if (needsFastProgressPoll(root.isVisible)) 500L else 1000L
                root.postDelayed(updateProgressAction, pollDelayMs)
            }
        }
    }

    private fun needsFastProgressPoll(controlsVisible: Boolean): Boolean {
        return controlsVisible || viewModel.isLiveRewound || isCatchingUp ||
            downscaleRecoveryTicks > 0 || audioTransitionWatchdog.isArmed()
    }

    override fun getVideoStats(): VideoStatsInfo? {
        val ivsPlayer = player ?: return null
        if (view == null) return null
        val q = ivsPlayer.quality
        val stats = ivsPlayer.statistics

        val downloadRes = if (q.width > 0 && q.height > 0) "${q.width}×${q.height}" else null
        val renderRes = downloadRes
        val viewportRes = if (binding.playerSurface.width > 0 && binding.playerSurface.height > 0) {
            "${binding.playerSurface.width}×${binding.playerSurface.height}"
        } else null

        val bitrateBps = stats.videoBitRate.takeIf { it > 0 } ?: q.bitrate.takeIf { it > 0 }
        val downloadBitrate = bitrateBps?.let { "${it / 1000} Kbps" }

        val bw = ivsPlayer.bandwidthEstimate.takeIf { it > 0 }
        val bandwidthEstimate = bw?.let {
            // SDK reports bits/sec. The raw estimate measures burst capacity
            // and swings wildly (1M-192M seen on one link), so smooth it into
            // a usable trend gauge instead of displaying every spike raw.
            val bwKbps = it / 1000
            val smoothed = lastBandwidthKbps?.let { last ->
                (last * SMOOTHED_BANDWIDTH_OLD_WEIGHT + bwKbps * (1f - SMOOTHED_BANDWIDTH_OLD_WEIGHT)).toLong()
            } ?: bwKbps
            lastBandwidthKbps = smoothed
            "$smoothed Kbps"
        }

        val liveFps = stats.frameRate.takeIf { it > 0 }
        val targetFps = q.framerate.takeIf { it > 0 }
        val fpsBase = when {
            liveFps != null && targetFps != null -> "${targetFps.toInt()} (live: $liveFps)"
            targetFps != null -> "${targetFps.toInt()}"
            liveFps != null -> "$liveFps"
            else -> null
        }
        // Surface catch-up so latency paydown is visible in stats, not mystery.
        val fpsStr = if (isCatchingUp && fpsBase != null) {
            val rate = ivsPlayer.playbackRate
            "$fpsBase @${String.format(Locale.US, "%.2f", rate)}x"
        } else {
            fpsBase
        }

        val dropped = stats.droppedFrames
        val decoded = stats.decodedFrames
        val skippedStr = if (decoded > 0) "$dropped / $decoded" else "$dropped"

        val latMs = ivsPlayer.liveLatency.takeIf { it > 0 }
        val latStr = latMs?.let { String.format(Locale.US, "%.2f sec.", it / 1000.0) }

        val isBuffering = ivsPlayer.state == Player.State.BUFFERING
        val isPlaybackActive = ivsPlayer.state == Player.State.PLAYING || ivsPlayer.state == Player.State.READY
        val bufferStr = when {
            isBuffering || !isPlaybackActive -> "0.00 sec."
            else -> {
                val latencyConfig = LiveLatencySettings.resolve(prefs)
                val fallbackBufferMs = KickLivePlayback.estimateLiveForwardBufferMs(
                    latMs,
                    latencyConfig.rebufferMs,
                    latencyConfig.maxBufferMs
                )
                val effectiveBufferMs = computeEffectiveBufferMs(ivsPlayer, fallbackBufferMs)
                String.format(Locale.US, "%.2f sec.", effectiveBufferMs / 1000.0)
            }
        }

        val codecs = q.codecs.takeIf { it.isNotBlank() }
        val backendVersion = "Amazon IVS ${ivsPlayer.version}"

        return VideoStatsInfo(
            resolution = downloadRes,
            viewportResolution = viewportRes,
            downloadBitrate = downloadBitrate,
            bandwidthEstimate = bandwidthEstimate,
            fps = fpsStr,
            skippedFrames = skippedStr,
            bufferSize = bufferStr,
            latencyToBroadcaster = latStr,
            codecs = codecs,
            protocol = "HLS",
            backendVersion = backendVersion
        )
    }

    private fun isLiveRewoundSafe(): Boolean = runCatching { viewModel.isLiveRewound }.getOrDefault(false)

    private fun computeEffectiveBufferMs(ivsPlayer: Player, fallbackMs: Long): Long {
        if (ivsPlayer.state == Player.State.BUFFERING ||
            ivsPlayer.state == Player.State.IDLE ||
            ivsPlayer.state == Player.State.ENDED
        ) {
            return 0L
        }
        val pos = ivsPlayer.position
        val buf = ivsPlayer.bufferedPosition
        val rawBufferMs = (buf - pos).coerceAtLeast(0L)
        return if (videoType == STREAM && !isLiveRewoundSafe() && (pos <= 0L || rawBufferMs > 60_000L)) {
            fallbackMs
        } else {
            rawBufferMs
        }
    }

    override fun changeQuality(selectedQuality: String?) {
        if (selectedQuality == CHAT_ONLY_QUALITY) {
            if (viewModel.quality != CHAT_ONLY_QUALITY) {
                startChatOnlyClock()
                viewModel.previousQuality = viewModel.quality
            }
            pendingSeekPosition = null
            viewModel.quality = CHAT_ONLY_QUALITY
            viewModel.restoreQuality = false
            resumeOnStart = false
            backgroundAudioTransitionRequested = false
            cancelPendingSkip()
            cancelQualityNudge()
            resetCatchupState()
            clearCaptions()
            playbackService?.enterChatOnly()
            bindingOrNull?.playerSurface?.visibility = View.GONE
            playerLoading.buffering = false
            updatePlayingState()
            changePlayerMode()
            setQualityText()
            return
        }
        val wasChatOnly = viewModel.quality == CHAT_ONLY_QUALITY
        if (wasChatOnly) {
            val replayPosition = stopChatOnlyClock()
            if (viewModel.isLiveRewound || videoType != STREAM) pendingSeekPosition = replayPosition
            viewModel.quality = selectedQuality
            viewModel.restoreQuality = false
            changePlayerMode()
            currentUrl?.let { startStream(it) }
        }
        if (selectedQuality == AUDIO_ONLY_QUALITY) {
            startAudioOnly()
            viewModel.restoreQuality = false
            return
        }
        val wasAudioOnly = viewModel.quality == AUDIO_ONLY_QUALITY
        if (!wasAudioOnly && !wasChatOnly) {
            viewModel.previousQuality = viewModel.quality
        } else {
            // Explicit choice sticks across lock/unlock and background returns.
            viewModel.restoreQuality = false
        }
        viewModel.quality = selectedQuality
        if (wasAudioOnly) {
            exitAudioOnlyMode()
        }
        if (player == null) return
        // A manual pick acts as a ceiling over adaptive mode (like the official
        // app): the player may dip below on trouble and climbs back on its own
        // instead of stalling on a locked rendition.
        when (selectedQuality) {
            AUTO_QUALITY -> {
                cancelQualityNudge()
                applyQualityCeiling("quality-auto", null)
            }
            else -> qualitiesByKey[selectedQuality]?.let { targetQuality ->
                if (isQualityLockEnabled()) {
                    applyQualityCeiling("quality-lock", targetQuality)
                } else {
                    val activeQuality = player?.quality
                    val isDifferent = activeQuality == null || activeQuality.name != targetQuality.name
                    val canNudgeQuality = player?.state == Player.State.READY || player?.state == Player.State.PLAYING

                    if (isDifferent && !wasAudioOnly && canNudgeQuality) {
                        // Smooth adaptive transition: switches at buffer boundary without flushing,
                        // immediately sets ceiling, and re-arms ABR when target is reached.
                        nudgeQualityToTarget(targetQuality)
                    } else {
                        applyQualityCeiling("quality-ceiling", targetQuality)
                    }
                }
            }
        }
        setQualityText()
    }

    private fun getTargetQuality(): Quality? {
        if (viewModel.quality != AUTO_QUALITY) {
            return qualitiesByKey[viewModel.quality]
        }
        val ivsPlayer = player ?: return maxLadderQuality
        val bw = ivsPlayer.bandwidthEstimate
        if (bw <= 0L) return maxLadderQuality
        // qualitiesByKey maintains descending ladder order (highest rendition first).
        return qualitiesByKey.values.firstOrNull {
            KickLivePlayback.hasSufficientBandwidth(bw, it.bitrate)
        } ?: maxLadderQuality
    }

    private fun isDownscaled(activeQuality: Quality, targetQuality: Quality?): Boolean {
        return targetQuality != null && activeQuality.bitrate in 1 until targetQuality.bitrate
    }

    override fun resolveQualityDisplayText(): String? {
        val configuredText = viewModel.qualities[viewModel.quality]?.first ?: return null
        val ivsPlayer = player ?: return configuredText
        if (!ivsPlayer.isAutoQualityMode) return configuredText

        val activeKey = KickLivePlayback.qualityKey(ivsPlayer.quality)
        val isDownscaled = isDownscaled(ivsPlayer.quality, getTargetQuality())

        return when {
            viewModel.quality == AUTO_QUALITY && activeKey.isNotBlank() -> "$configuredText ($activeKey)"
            isDownscaled -> "$configuredText (Playing: $activeKey)"
            else -> configuredText
        }
    }

    override fun resolveQualityDialogItems(): List<String> {
        val baseItems = viewModel.qualities.values.map { it.first }
        val ivsPlayer = player ?: return baseItems
        if (!ivsPlayer.isAutoQualityMode || viewModel.quality == AUTO_QUALITY) return baseItems

        val selectedIndex = viewModel.qualities.keys.indexOf(viewModel.quality)
        if (selectedIndex < 0) return baseItems

        val activeQuality = ivsPlayer.quality
        if (!isDownscaled(activeQuality, getTargetQuality())) return baseItems

        val activeKey = KickLivePlayback.qualityKey(activeQuality)
        return baseItems.mapIndexed { index, itemText ->
            if (index == selectedIndex) "$itemText (Currently: $activeKey)" else itemText
        }
    }

    override fun onNetworkTypeChanged(type: NetworkMonitor.NetworkType) {
        val previous = previousNetworkType
        previousNetworkType = type
        retryStreamIfNetworkRestored(previous, type)
        if (previous == null || previous == type || videoType != STREAM) return
        if (type == NetworkMonitor.NetworkType.OTHER || type == NetworkMonitor.NetworkType.NONE || type == NetworkMonitor.NetworkType.UNKNOWN) return
        if (previous == NetworkMonitor.NetworkType.OTHER || previous == NetworkMonitor.NetworkType.NONE || previous == NetworkMonitor.NetworkType.UNKNOWN) return
        val isCellular = type == NetworkMonitor.NetworkType.CELLULAR
        val preferredQuality = resolvePreferredQuality(isCellular) ?: return
        val activeQuality = player?.quality
        val targetQuality = getTargetQuality()
        val isDownscaled = activeQuality != null && targetQuality != null && isDownscaled(activeQuality, targetQuality)
        if (preferredQuality != viewModel.quality || (!isCellular && isDownscaled)) {
            pendingAutomaticQualityLog = preferredQuality
            pendingAutomaticQualityTransport = type
            runAutomaticQualityChange {
                changeQuality(preferredQuality)
            }
        }
    }

    override fun startAudioOnly() {
        if (viewModel.quality == CHAT_ONLY_QUALITY) {
            changeQuality(AUDIO_ONLY_QUALITY)
            return
        }
        super.startAudioOnly()
        cancelQualityNudge()
        if (viewModel.quality != AUDIO_ONLY_QUALITY) {
            backgroundAudioTransitionRequested = true
            viewModel.restoreQuality = true
            viewModel.previousQuality = viewModel.quality
            viewModel.quality = AUDIO_ONLY_QUALITY
        }
        playbackService?.attachSurface(null)
        bindingOrNull?.playerSurface?.visibility = View.GONE
        applyAudioSaverCeiling()
        changePlayerMode()
        setQualityText()
    }

    /**
     * Applies quality ceiling or hard-locks quality if player_lock_quality is enabled.
     * Audio-saver ceiling always stays in ABR to conserve bandwidth in the background.
     */
    private fun applyQualityCeiling(opName: String, target: Quality?) {
        cancelQualityNudge()
        val shouldLock = isQualityLockEnabled() &&
            target != null &&
            viewModel.quality != AUTO_QUALITY &&
            !backgroundSaverApplied &&
            opName != "audio-saver-ceiling" &&
            opName != "foreground-ceiling-restore"

        if (shouldLock) {
            playerDebugLog("IVS quality hard-lock ($opName): setting ${target.name} (${target.bitrate} bps)")
            runIvsOp(opName) {
                if (!it.isAutoQualityMode && it.quality == target) return@runIvsOp
                it.setAutoQualityMode(false)
                it.setQuality(target)
            }
        } else {
            runIvsOp(opName) {
                if (!it.isAutoQualityMode) {
                    it.setAutoQualityMode(true)
                }
                it.setAutoMaxQuality(target)
            }
        }
    }

    /** Caps IVS ABR at the configured audio-saver rung (480p default): same source, no reload. */
    private fun applyAudioSaverCeiling(deferred: Boolean = false): Boolean {
        val preferredHeight = KickLivePlayback.parseAudioSaverHeight(
            context?.prefs()?.getString(
                AppConstants.PLAYER_AUDIO_SAVER_RUNG,
                AppConstants.PLAYER_AUDIO_SAVER_RUNG_DEFAULT
            )
        )
        val saver = KickLivePlayback.selectAudioSaverKey(
            qualitiesByKey.map { (key, quality) ->
                KickLivePlayback.AudioSaverCandidate(key, quality.height, quality.bitrate)
            },
            preferredHeight = preferredHeight
        )?.let { qualitiesByKey[it] } ?: return false
        playerDebugLog("applyAudioSaverCeiling target saver=${saver.name} (${saver.bitrate} bps) pref=${preferredHeight}p deferred=$deferred")
        if (viewModel.quality == AUDIO_ONLY_QUALITY && !audioTransitionWatchdog.isArmed()) {
            audioTransitionWatchdog.arm(SystemClock.uptimeMillis())
        }
        val service = playbackService
        if (service != null) {
            if (deferred) {
                service.scheduleBackgroundAudioSaver(saver)
            } else {
                service.clearBackgroundAudioSaver()
                service.runPlayerOp("audio-saver-ceiling") {
                    if (!it.isAutoQualityMode) {
                        it.setAutoQualityMode(true)
                    }
                    it.setAutoMaxQuality(saver)
                }
            }
        }
        return true
    }

    /** Restores the user's ceiling after a background saver stint, climbing smoothly. */
    private fun restoreForegroundCeiling() {
        backgroundSaverApplied = false
        val service = playbackService ?: return
        playerDebugLog("restoreForegroundCeiling restoring to viewModel.quality=${viewModel.quality}")
        if (viewModel.quality == AUDIO_ONLY_QUALITY) {
            service.clearBackgroundAudioSaver()
            applyAudioSaverCeiling()
            return
        }
        val target = if (viewModel.quality == AUTO_QUALITY) null else qualitiesByKey[viewModel.quality]
        val wasDownshifted = service.restoreForegroundQuality(target, isQualityLockEnabled())
        if (wasDownshifted && target != null && !isQualityLockEnabled()) {
            // Player was actively downscaled to the configured audio-saver quality while in background.
            // Reset recovery timer and pre-seed recovery ticks so watchdog restores target immediately
            // upon confirming healthy buffer and bandwidth.
            lastQualityNudgeTimeMs = 0L
            downscaleRecoveryTicks = DOWNSCALE_RECOVERY_REQUIRED_TICKS
        } else {
            lastQualityNudgeTimeMs = SystemClock.uptimeMillis()
        }
    }

    override fun toggleAudioCompressor() {
        val controls = bindingOrNull?.playerControls ?: return
        val enabled = playbackService?.toggleDynamicsProcessing()
        if (enabled == true) {
            controls.audioCompressor.setImageResource(R.drawable.baseline_audio_compressor_on_24dp)
        } else {
            controls.audioCompressor.setImageResource(R.drawable.baseline_audio_compressor_off_24dp)
        }
    }

    override fun downloadVideo() {
        Toast.makeText(requireContext(), R.string.ivs_feature_not_supported, Toast.LENGTH_SHORT).show()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode)
        updatePlayingState()
    }

    private fun clearCaptions() {
        captionTimeline.clear()
        displayedCaption = null
        bindingOrNull?.subtitleView?.apply {
            removeCallbacks(updateCaptionsAction)
            setCues(emptyList())
        }
    }

    override fun setSubtitlesButton() {
        val controls = bindingOrNull?.playerControls ?: return
        val available = !player?.textTracks.isNullOrEmpty()
        val isEnabled = available && prefs.getBoolean(AppConstants.PLAYER_SUBTITLES_ENABLED, false)
        controls.subtitles.isVisible = available && prefs.getBoolean(AppConstants.PLAYER_SUBTITLES, false)
        controls.subtitles.setImageResource(if (isEnabled) androidx.media3.ui.R.drawable.exo_ic_subtitle_on else androidx.media3.ui.R.drawable.exo_ic_subtitle_off)
        controls.subtitles.setOnClickListener { showSubtitleSelection() }
        (childFragmentManager.findFragmentByTag("closeOnPip") as? PlayerSettingsDialog)?.setSubtitles(available)
    }

    override fun toggleSubtitles(enabled: Boolean) {
        clearCaptions()
        val tracks = player?.textTracks.orEmpty()
        val language = prefs.getString(AppConstants.PLAYER_CAPTION_LANGUAGE, Locale.getDefault().language)
        player?.textTrack = if (enabled) tracks.find { it.languageTag == language }
            ?: tracks.find { it.languageTag == "en" } ?: tracks.firstOrNull() else null
        setSubtitlesButton()
    }

    override fun showSubtitleSelection() {
        val tracks = player?.textTracks.orEmpty()
        if (tracks.isEmpty()) return
        val labels = listOf(getString(R.string.hide_subtitles)) + tracks.map {
            Locale.forLanguageTag(it.languageTag.orEmpty()).getDisplayLanguage(Locale.getDefault()).ifBlank { it.label }
        }
        val selected = if (prefs.getBoolean(AppConstants.PLAYER_SUBTITLES_ENABLED, false)) {
            val current = player?.textTrack
            if (current != null) {
                tracks.indexOf(current) + 1
            } else {
                val savedLang = prefs.getString(AppConstants.PLAYER_CAPTION_LANGUAGE, Locale.getDefault().language)
                val idx = tracks.indexOfFirst { it.languageTag == savedLang }
                if (idx >= 0) idx + 1 else 1
            }
        } else {
            0
        }
        requireContext().getAlertDialogBuilder()
            .setTitle(R.string.subtitles)
            .setSingleChoiceItems(labels.toTypedArray(), selected) { dialog, index ->
                prefs.edit {
                    putBoolean(AppConstants.PLAYER_SUBTITLES_ENABLED, index > 0)
                    if (index > 0) putString(AppConstants.PLAYER_CAPTION_LANGUAGE, tracks[index - 1].languageTag)
                }
                clearCaptions()
                player?.textTrack = tracks.getOrNull(index - 1)
                setSubtitlesButton()
                dialog.dismiss()
            }.show()
    }

    override fun showPlaylistTags(mediaPlaylist: Boolean) {
        Toast.makeText(requireContext(), R.string.ivs_feature_not_supported, Toast.LENGTH_SHORT).show()
    }

    internal fun setServiceSleepTimer(durationMs: Long) {
        playbackService?.setSleepTimer(durationMs)
    }

    override fun close() {
        super.close()
        UsagePing.clearPendingPlaybackError(KickLivePlayback.ENGINE_IVS)
        if (isAdded && (viewModel.quality == CHAT_ONLY_QUALITY || playbackService == null)) {
            savePosition()
        }
        clearCaptions()
        clearFreezeFrame()
        cancelQualityNudge()
        lastQualityNudgeTimeMs = 0L
        backgroundSaverApplied = false
        cancelNetworkLossGrace()
        networkPauseApplied = false
        bindingOrNull?.playerControls?.root?.removeCallbacks(updateProgressAction)
        val service = playbackService
        val ivsPlayer = service?.player
        resetCatchupState()
        playerListener?.let { ivsPlayer?.removeListener(it) }
        playerListener = null
        detachedEarlyListener = null
        surfaceHolderCallback?.let { bindingOrNull?.playerSurface?.holder?.removeCallback(it) }
        surfaceHolderCallback = null
        service?.attachSurface(null)
        service?.stopPlayback()
        serviceConnection?.let {
            try {
                requireContext().unbindService(it)
            } catch (_: IllegalArgumentException) {
            }
        }
        serviceConnection = null
        playbackService = null
        context?.let { IvsPlayerService.stopService(it) }
    }

    override fun onStop() {
        audioTransitionWatchdog.resetObservation()
        surfaceHolderCallback?.let { bindingOrNull?.playerSurface?.holder?.removeCallback(it) }
        surfaceHolderCallback = null
        clearCaptions()
        super.onStop()
        if (shouldClosePlaybackAfterPipDismiss()) {
            close()
            (activity as? MainActivity)?.closePlayer()
            clearPipDismissState()
            return
        }
        bindingOrNull?.playerControls?.root?.removeCallbacks(updateProgressAction)
        cancelQualityNudge()
        cancelNetworkLossGrace()
        networkPauseApplied = false
        val ivsPlayer = player
        resetCatchupState()
        val shouldKeepPlaying = ivsPlayer?.let { shouldContinueIvsInBackground(it) } ?: false
        playerDebugLog(
            "onStop state=${ivsPlayer?.state} shouldKeepPlaying=$shouldKeepPlaying urlPresent=${!currentUrl.isNullOrBlank()} recoveryInProgress=$recoveryInProgress"
        )
        if (viewModel.quality == CHAT_ONLY_QUALITY) {
            savePosition()
        }
        if (ivsPlayer != null) {
            // Detach the fragment listener before flipping background ownership or tearing down the surface
            // so synchronous surface-detach events cannot trigger competing fragment + service recovery.
            playerListener?.let { ivsPlayer.removeListener(it) }
            playerListener = null
            detachedEarlyListener = null
            playbackService?.setBackgroundPlaybackEnabled(shouldKeepPlaying)
            // Detach explicitly: the system may destroy the surface only after
            // onStop, when playbackService is already null and the surface callback
            // can no longer reach the service (leaving surfaceAttached stale-true).
            playbackService?.attachSurface(null)
            if (shouldKeepPlaying) {
                playbackService?.saveLivePosition(force = true)
                lastBackgroundPauseAtMs = 0L
                if (isGenuinePip() && !isScreenLockedOrOff() &&
                    prefs.getBoolean(AppConstants.PLAYER_BACKGROUND_AUDIO_PIP_CLOSED, false)
                ) {
                    playbackService?.markPipDismissedWithBackgroundAudio()
                }
                if (prefs.getBoolean("player_use_background_audio_track", false)) {
                    prefs.edit {
                        putBoolean(AppConstants.PLAYER_DISABLE_BACKGROUND_VIDEO, true)
                        remove("player_use_background_audio_track")
                    }
                }
                backgroundSaverApplied =
                    prefs.getBoolean(AppConstants.PLAYER_DISABLE_BACKGROUND_VIDEO, true) &&
                        applyAudioSaverCeiling(deferred = true)
                resumeOnStart = false
            } else {
                resumeOnStart = playbackService?.isPlaybackRequested() == true
                DiagnosticLogger.logPause(
                    callingContext = context,
                    source = "IvsPlayerFragment.onStop",
                    reason = "shouldKeepPlaybackAliveInBackground=false (state=${ivsPlayer.state})",
                    isUserInitiated = false,
                    engine = "AmazonIVS",
                    details = "resumeOnStart=$resumeOnStart locked=${isScreenLockedOrOff()} pip=${activity?.isInPictureInPictureMode} channel=${arguments?.getString(KEY_CHANNEL_LOGIN)}",
                )
                if (ivsPlayer.state == Player.State.PLAYING) {
                    playbackService?.pause(clearPlaybackRequest = false)
                    updatePlayingState()
                } else if (resumeOnStart) {
                    playbackService?.pause(clearPlaybackRequest = false)
                }
                if (resumeOnStart) {
                    noteBackgroundPause()
                    DiagnosticLogger.i(
                        TAG,
                        "IVS onStop paused shouldKeep=false resumeOnStart=true locked=${isScreenLockedOrOff()} " +
                            "pip=${activity?.isInPictureInPictureMode}"
                    )
                }
            }
            backgroundAudioTransitionRequested = false
        }
        serviceConnection?.let {
            try {
                requireContext().unbindService(it)
            } catch (_: IllegalArgumentException) {
            }
        }
        serviceConnection = null
        playbackService = null
        clearPipDismissState()
    }

    override fun onScreenOffWhileStopped() {
        if (!resumeOnStart || !isAdded) return
        val url = currentUrl ?: requireArguments().getString(KEY_RESOLVED_STREAM_URL)
        if (url.isNullOrBlank()) return
        // Service survived paused (playbackRequested kept). Nudge it to resume
        // audio now that the device is confirmed locked/off.
        try {
            DiagnosticLogger.i(TAG, "IVS late screen-off resume pip=${activity?.isInPictureInPictureMode}")
            requireContext().startService(
                Intent(requireContext(), IvsPlayerService::class.java).apply {
                    action = IvsPlayerService.INTENT_RESUME_BACKGROUND_IF_LOCKED
                }
            )
            resumeOnStart = false
        } catch (e: Exception) {
            DiagnosticLogger.w(TAG, "IVS late screen-off resume failed: ${e.message}")
        }
    }

    override fun onDestroyView() {
        clearCaptions()
        bindingOrNull?.playerControls?.root?.removeCallbacks(updateProgressAction)
        surfaceHolderCallback?.let { bindingOrNull?.playerSurface?.holder?.removeCallback(it) }
        surfaceHolderCallback = null
        super.onDestroyView()
    }

    override fun onNetworkRestored() {
        cancelNetworkLossGrace()
        // Only a sustained outage pauses + reloads. Brief validation flaps
        // (roam, revalidation, doze) ride through inside the IVS SDK.
        if (networkPauseApplied) {
            networkPauseApplied = false
            if (isResumed && videoType == STREAM && currentUrl != null) {
                startStream(currentUrl)
            }
        }
    }

    override fun onNetworkLost() {
        if (videoType == STREAM && isResumed && playbackService?.isBackgroundPlaybackEnabled() != true) {
            cancelNetworkLossGrace()
            val runnable = Runnable {
                networkLossGraceRunnable = null
                if (!isAdded) return@Runnable
                networkPauseApplied = true
                DiagnosticLogger.logNonUiPause(
                    context,
                    "IvsPlayerFragment.onNetworkLost",
                    "network loss grace elapsed",
                    "channel=${arguments?.getString(KEY_CHANNEL_LOGIN)}"
                )
                player?.pause()
                updatePlayingState()
            }
            networkLossGraceRunnable = runnable
            view?.postDelayed(runnable, NETWORK_LOSS_GRACE_MS)
        }
    }

    private fun cancelNetworkLossGrace() {
        networkLossGraceRunnable?.let { view?.removeCallbacks(it) }
        networkLossGraceRunnable = null
    }

    private fun isStreamOfflineError(exception: PlayerException): Boolean =
        KickLivePlayback.isIvsStreamOfflineError(
            code = exception.code,
            errorTypeName = exception.errorType.name,
            errorMessage = exception.errorMessage,
        )

    private fun handleIvsStreamOffline() {
        if (!isAdded) return
        recoveryInProgress = false
        sameUrlRetryAttempted = false
        UsagePing.clearPendingPlaybackError(KickLivePlayback.ENGINE_IVS)
        playbackService?.stopPlayback()
        if (!reloadIvsLiveStreamWithFreshUrl("offline check")) {
            // A playlist load failure while offline is a connection loss, not the stream ending.
            val isOffline = networkMonitor.networkType.value == NetworkMonitor.NetworkType.NONE
            showOfflineOverlay(if (isOffline) R.string.no_connection else R.string.stream_ended)
        }
    }

    private fun retryIvsPlayback(showMessage: Boolean) {
        val resolvedUrl = currentUrl ?: requireArguments().getString(KEY_RESOLVED_STREAM_URL)
        if (recoveryInProgress || !isAdded || resolvedUrl.isNullOrBlank()) {
            playerDebugLog(
                "retryIvsPlayback ignored recoveryInProgress=$recoveryInProgress isAdded=$isAdded urlPresent=${!resolvedUrl.isNullOrBlank()}"
            )
            return
        }
        resumeOnStart = false
        recoveryInProgress = true
        playerDebugLog(
            "retryIvsPlayback showMessage=$showMessage stream=${requireArguments().getString(KEY_CHANNEL_LOGIN)} resolvedUrlPresent=true"
        )
        if (reloadIvsLiveStreamWithFreshUrl("playback error")) {
            DiagnosticLogger.i(
                TAG,
                "IVS playback error recovery: retrying IVS with fresh Kick URL stream=${requireArguments().getString(KEY_CHANNEL_LOGIN)}"
            )
            return
        }
        if (!sameUrlRetryAttempted && !resolvedUrl.isNullOrBlank()) {
            sameUrlRetryAttempted = true
            DiagnosticLogger.i(
                TAG,
                "IVS playback error recovery: retrying same URL in IVS stream=${requireArguments().getString(KEY_CHANNEL_LOGIN)}"
            )
            startStream(resolvedUrl)
            return
        }
        recoveryInProgress = false
        sameUrlRetryAttempted = false
        playbackService?.stopPlayback()
        val isOffline = networkMonitor.networkType.value == NetworkMonitor.NetworkType.NONE
        if (isOffline) {
            UsagePing.clearPendingPlaybackError(KickLivePlayback.ENGINE_IVS)
        } else {
            context?.let { UsagePing.notePlaybackError(it, KickLivePlayback.ENGINE_IVS) }
        }
        showOfflineOverlay(if (isOffline) R.string.no_connection else R.string.stream_ended)
    }

    private fun resolveStreamUrl(): String? =
        currentPlaybackUrl() ?: currentUrl ?: requireArguments().getString(KEY_RESOLVED_STREAM_URL)

    private fun resumePlaybackOrReload(service: IvsPlayerService, reason: String) {
        resumeOnStart = false
        if (!service.canResumeAfterBackground()) return
        if (service.needsEmptyPlayerRecovery()) {
            if (!reloadIvsLiveStreamWithFreshUrl(reason)) {
                val url = resolveStreamUrl()
                if (!url.isNullOrBlank()) {
                    startStream(url)
                } else {
                    service.play()
                }
            }
        } else {
            service.play()
        }
        clearFreezeFrame()
        updatePlayingState()
    }

    private fun recoverEmptyIvsServiceIfNeeded(service: IvsPlayerService) {
        if (!viewModel.started || recoveryInProgress) return
        if (service.isPaused() || !service.needsEmptyPlayerRecovery()) return
        val url = resolveStreamUrl()
        DiagnosticLogger.i(
            TAG,
            "IVS resumed with empty service stream=${requireArguments().getString(KEY_CHANNEL_LOGIN)} " +
                "urlPresent=${!url.isNullOrBlank()}"
        )
        if (!url.isNullOrBlank()) {
            if (!reloadIvsLiveStreamWithFreshUrl("empty service recovery")) {
                startStream(url)
            }
        } else {
            updatePlayingState()
        }
    }

    private var liveEndedRecoveryAttempts = 0
    private var lastLiveEndedRecoveryTimeMs = 0L

    private fun recoverFromLiveStreamEnded() {
        val now = SystemClock.uptimeMillis()
        if (now - lastLiveEndedRecoveryTimeMs > 20_000L) {
            liveEndedRecoveryAttempts = 0
        }
        lastLiveEndedRecoveryTimeMs = now
        liveEndedRecoveryAttempts++
        if (liveEndedRecoveryAttempts > 3) {
            playerDebugWarn("Live stream hit ENDED repeatedly ($liveEndedRecoveryAttempts times), aborting auto-recovery")
            updatePlayingState()
            return
        }
        playerDebugWarn("Live stream hit ENDED unexpectedly (attempt $liveEndedRecoveryAttempts); auto-recovering to live edge")
        val ivsPlayer = player ?: return
        ivsPlayer.setRebufferToLive(true)
        resetCatchupState()
        if (!reloadIvsLiveStreamWithFreshUrl("ended recovery")) {
            val url = currentUrl ?: resolveStreamUrl()
            if (!url.isNullOrBlank()) {
                ivsPlayer.load(Uri.parse(url))
                playbackService?.play()
            }
        }
        updatePlayingState()
    }

    private fun reloadIvsLiveStreamWithFreshUrl(reason: String): Boolean {
        if (viewModel.isLiveRewound || viewModel.quality == CHAT_ONLY_QUALITY) return false
        val resolvedUrl = resolveStreamUrl()
        if (resolvedUrl.isNullOrBlank()) {
            return false
        }
        bindingOrNull?.playerSurface?.visibility =
            if (viewModel.quality == AUDIO_ONLY_QUALITY) View.GONE else View.VISIBLE
        attachSurfaceIfAvailable()
        val started = reloadKickStreamWithFreshResolvedUrl(
            stalePlaybackUrl = resolvedUrl,
            reason = "IVS $reason",
            delayMs = 0L
        )
        if (started) {
            recoveryInProgress = true
            resumeOnStart = false
            playbackService?.resetForReload()
        }
        return started
    }

    private fun shouldContinueIvsInBackground(player: Player): Boolean {
        val endRecovering = playbackService?.isBackgroundEndCheckActive() == true
        return viewModel.quality != CHAT_ONLY_QUALITY && !currentUrl.isNullOrBlank() &&
            (player.state != Player.State.ENDED || endRecovering) &&
            if (backgroundAudioTransitionRequested) {
                true
            } else {
                playbackService?.isPlaybackRequested() == true &&
                    shouldContinuePlaybackInBackground()
            }
    }

    private fun exitAudioOnlyMode() {
        audioTransitionWatchdog.disarm()
        bindingOrNull?.playerSurface?.visibility = View.VISIBLE
        attachSurfaceIfAvailable()
        changePlayerMode()
        updatePlayingState()
    }

    private fun attachSurfaceIfAvailable() {
        val surface = bindingOrNull?.playerSurface?.holder?.surface ?: return
        if (viewModel.quality == AUDIO_ONLY_QUALITY || viewModel.quality == CHAT_ONLY_QUALITY) return
        if (surfaceCreated && surface.isValid) {
            playbackService?.attachSurface(surface)
        }
    }

    private fun resetCatchupState() {
        if (!isCatchingUp) return
        isCatchingUp = false
        runIvsOp("fragment-catchup-reset") { it.setPlaybackRate(1.0f) }
    }

    private fun nudgeQualityToTarget(targetQuality: Quality) {
        cancelQualityNudge()
        pendingQualityNudge = targetQuality
        playerDebugLog("IVS quality nudge: stepping up to ${targetQuality.name} (${targetQuality.bitrate} bps)")
        runIvsOp("quality-nudge") {
            // Keep queued video while the new rendition is fetched.
            it.setAutoMaxQuality(targetQuality)
            it.setQuality(targetQuality, true)
        }
        val runnable = Runnable {
            qualityNudgeSafetyRunnable = null
            if (pendingQualityNudge == targetQuality) {
                pendingQualityNudge = null
                finishQualityNudge("quality-nudge-safety", targetQuality)
            }
        }
        qualityNudgeSafetyRunnable = runnable
        view?.postDelayed(runnable, QUALITY_NUDGE_SAFETY_TIMEOUT_MS)
    }

    private fun finishQualityNudge(opPrefix: String, targetQuality: Quality) {
        if (isQualityLockEnabled() && viewModel.quality != AUTO_QUALITY) {
            playerDebugLog("IVS quality nudge finished ($opPrefix): locking quality to ${targetQuality.name}")
            runIvsOp("$opPrefix-lock") {
                it.setAutoQualityMode(false)
                it.setQuality(targetQuality)
            }
        } else {
            playerDebugLog("IVS quality nudge finished ($opPrefix): re-arming auto ceiling for ${targetQuality.name}")
            runIvsOp("$opPrefix-rearm") {
                it.setAutoQualityMode(true)
                val autoMax = if (viewModel.quality == AUTO_QUALITY) null else targetQuality
                it.setAutoMaxQuality(autoMax)
            }
        }
    }

    private fun cancelQualityNudge() {
        qualityNudgeSafetyRunnable?.let { view?.removeCallbacks(it) }
        qualityNudgeSafetyRunnable = null
        pendingQualityNudge = null
        downscaleRecoveryTicks = 0
    }

    companion object {
        private const val TAG = "IvsPlayerFragment"
        private const val KEY_RESUME_ON_START = "resume_on_start"
        // Reloads start a couple segments back; skip reload only when already within safe drift margin of target.
        const val GO_LIVE_SKIP_THRESHOLD_MS = LiveLatencySettings.CATCHUP_DRIFT_THRESHOLD_MS
        // Brief VALIDATED-capability flaps recover on their own; only pause the
        // player when the loss outlasts this grace period.
        private const val NETWORK_LOSS_GRACE_MS = 4_000L
        // Weight of the previous value when smoothing the jumpy SDK bandwidth
        // estimate into a readable trend.
        private const val SMOOTHED_BANDWIDTH_OLD_WEIGHT = 0.7f
        private const val QUALITY_NUDGE_SAFETY_TIMEOUT_MS = 5_000L
        private const val DOWNSCALE_RECOVERY_REQUIRED_TICKS = 5
        private const val QUALITY_RECOVERY_COOLDOWN_MS = 8_000L

        fun newInstance(item: Stream, resolvedUrl: String?, forceStandardLiveEngine: Boolean): IvsPlayerFragment {
            return IvsPlayerFragment().apply {
                arguments = getStreamArguments(item, resolvedUrl, forceStandardLiveEngine)
            }
        }
    }
}
