package com.xtrakick.app.ui.player

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.text.format.DateUtils
import android.util.Log
import android.view.SurfaceHolder
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import com.xtrakick.app.util.bundleOf
import androidx.core.view.isVisible
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionToken
import com.xtrakick.app.BuildConfig
import com.xtrakick.app.R
import com.xtrakick.app.model.ui.Clip
import com.xtrakick.app.model.ui.OfflineVideo
import com.xtrakick.app.model.ui.Stream
import com.xtrakick.app.model.ui.Video
import com.xtrakick.app.model.ui.VideoStatsInfo
import java.util.Locale
import com.xtrakick.app.ui.download.DownloadDialog
import com.xtrakick.app.ui.main.MainActivity
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.DiagnosticLogger
import com.xtrakick.app.util.KickApiHelper
import com.xtrakick.app.util.UsagePing
import com.xtrakick.app.util.getAlertDialogBuilder
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(UnstableApi::class)
@AndroidEntryPoint
class Media3Fragment : PlayerFragment() {

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var screenOffResumeFuture: ListenableFuture<MediaController>? = null
    private val player: MediaController?
        get() = controllerFuture?.let { if (it.isDone && !it.isCancelled) runCatching { it.get() }.getOrNull() else null }
    private var playerListener: Player.Listener? = null
    private var pendingInitialLiveSync = false
    private var liveTargetOffsetMs: Long? = null
    private val updateProgressAction = Runnable { if (view != null) updateProgress() }
    private var surfaceHolderCallback: SurfaceHolder.Callback? = null
    private var earlyHandoff = false
    private var vodRecovering = false
    private val showVodBuffering = Runnable { playerLoading.buffering = true }
    private val isKickVod: Boolean
        get() = videoType == VIDEO && (arguments?.getString(KEY_VIDEO_SOURCE) ?: AppConstants.KICK).equals(AppConstants.KICK, true)

    private fun mediaItemUri(mediaItem: androidx.media3.common.MediaItem?): android.net.Uri? {
        return mediaItem?.mediaId?.takeIf { it.isNotBlank() }?.toUri()
            ?: mediaItem?.requestMetadata?.mediaUri
            ?: mediaItem?.localConfiguration?.uri
    }

    private fun resolveDuration(): Long {
        val playerDuration = player?.duration?.takeIf { it != androidx.media3.common.C.TIME_UNSET && it > 0L }
        if (playerDuration != null) {
            return playerDuration
        }
        if (videoType == CLIP) {
            val clipDuration = (arguments?.getDouble(KEY_DURATION, 0.0) ?: 0.0) * 1000L
            if (clipDuration > 0L) {
                return clipDuration.toLong()
            }
        }
        return 0L
    }

    override fun getDuration(): Long? = resolveDuration().takeIf { it > 0L }

    private fun updateDurationDisplay() {
        val controls = bindingOrNull?.playerControls ?: return
        val duration = resolveDuration()
        if (duration > 0 || videoType != STREAM) {
            controls.progressBar.setDuration(duration)
            controls.duration.text = DateUtils.formatElapsedTime(duration / 1000)
        }
    }

    /**
     * Re-shows the video surface after audio-only/chat-only hiding. clearVideoSurface()
     * detaches media3 from the holder, and a VISIBLE toggle alone does not guarantee the
     * holder callbacks refire — so reattach either the live surface or the holder itself,
     * or the renderer keeps playing without a target (black screen, audio still running).
     */
    private fun showVideoSurface(player: MediaController) {
        binding.playerSurface.visibility = View.VISIBLE
        if (binding.playerSurface.holder.surface?.isValid == true) {
            player.setVideoSurface(binding.playerSurface.holder.surface)
        }
    }

    private fun playerDebugLog(message: String) {
        if (BuildConfig.DEBUG && prefs.getBoolean(AppConstants.DEBUG_PLAYER_BUFFER_LOGS, false)) {
            Log.d(TAG, message)
        }
    }

    private fun logPlayerError(error: PlaybackException) {
        val responseCode = Media3ErrorUtils.httpResponseCode(error)
        val message = "Player error code=${error.errorCode} name=${error.errorCodeName} " +
            "http=$responseCode type=$videoType message=${error.message}"
        if (responseCode == 403 || responseCode == 404) {
            DiagnosticLogger.w(TAG, message)
        } else {
            DiagnosticLogger.e(TAG, message, error)
        }
    }


    private fun updateBuffering(state: Int) {
        val indicator = bindingOrNull?.bufferingIndicator ?: return
        val loading = state == Player.STATE_BUFFERING || vodRecovering
        indicator.removeCallbacks(showVodBuffering)
        if (isKickVod && loading && !indicator.isVisible) {
            indicator.postDelayed(showVodBuffering, 350L)
        } else {
            playerLoading.buffering = loading
        }
    }

    private fun handleVideoError(controller: MediaController) {
        vodRecovering = isKickVod
        if (vodRecovering && !binding.playerFreezeFrame.isVisible && viewModel.quality != AUDIO_ONLY_QUALITY) {
            captureFreezeFrame()
        }
        val result = controller.sendCustomCommand(SessionCommand(PlaybackService.GET_ERROR_CODE, Bundle.EMPTY), Bundle.EMPTY)
        result.addListener({
            if (bindingOrNull == null || !isAdded || player !== controller) return@addListener
            val response = runCatching { result.get() }.getOrNull()
            if (response?.extras?.getBoolean(PlaybackService.VOD_ERROR_HANDLED) == true) return@addListener
            if (isKickVod && !vodRecovering) return@addListener
            vodRecovering = false
            clearFreezeFrame()
            updateBuffering(controller.playbackState)
            updatePlayPauseButton()
            if (response?.resultCode != SessionResult.RESULT_SUCCESS) return@addListener
            val context = context ?: return@addListener
            if (!UsagePing.isNetworkAvailable(context)) return@addListener
            val code = response.extras.getInt(PlaybackService.RESULT)
            val skipToken = prefs.getString(AppConstants.TOKEN_SKIP_VIDEO_ACCESS_TOKEN, "2")?.toIntOrNull() ?: 2
            when {
                code != 0 && !(isKickVod && (code == 403 || code == 404)) && skipToken in 1..2 && viewModel.shouldRetry -> {
                    viewModel.shouldRetry = false
                    playVideo(skipToken == 2, controller.currentPosition)
                }
                code == 403 || (isKickVod && code == 404) -> {
                    UsagePing.notePlaybackError(context, KickLivePlayback.ENGINE_EXO_ONLY)
                    Toast.makeText(context, R.string.player_error, Toast.LENGTH_LONG).show()
                }
                else -> {
                    Toast.makeText(context, R.string.player_error, Toast.LENGTH_SHORT).show()
                    viewLifecycleOwner.lifecycleScope.launch {
                        delay(1500L)
                        if (player === controller && controller.playerError != null) controller.prepare()
                    }
                }
            }
        }, ContextCompat.getMainExecutor(requireContext()))
    }

    private fun updatePlayPauseButton(player: Player? = this.player): Boolean {
        if (view == null) return true
        val ctx = binding.root.context
        if (player != null && player.playbackState == Player.STATE_ENDED) {
            binding.playerControls.playPause.setImageResource(R.drawable.baseline_replay_black_48)
            binding.playerControls.playPause.contentDescription = ctx.getString(R.string.replay)
            binding.playerControls.playPause.visibility = View.VISIBLE
            return true
        }
        val showPlayButton = if (vodRecovering) player?.playWhenReady != true else Util.shouldShowPlayButton(player)
        if (showPlayButton) {
            binding.playerControls.playPause.setImageResource(R.drawable.baseline_play_arrow_black_48)
            binding.playerControls.playPause.contentDescription = ctx.getString(R.string.resume)
            binding.playerControls.playPause.visibility = View.VISIBLE
        } else {
            binding.playerControls.playPause.setImageResource(R.drawable.baseline_pause_black_48)
            binding.playerControls.playPause.contentDescription = ctx.getString(R.string.pause)
            binding.playerControls.playPause.visibility = if (videoType == STREAM && !prefs.getBoolean(AppConstants.PLAYER_PAUSE, false)) {
                View.GONE
            } else {
                View.VISIBLE
            }
        }
        return showPlayButton
    }

    override fun onResume() {
        super.onResume()
        // A canceled minimize can recreate the surface without another onStart.
        if (!earlyHandoff) return
        earlyHandoff = false
        val controller = player ?: return
        if (!controller.isConnected) {
            playerListener = null
            controllerFuture?.let { MediaController.releaseFuture(it) }
            connectController()
            return
        }
        setServiceSleepTimer(controller, -1L)
        restoreForegroundVideo(controller)
    }

    private fun restoreForegroundVideo(controller: MediaController) {
        if (viewModel.restoreQuality) {
            viewModel.restoreQuality = false
            val target = viewModel.previousQuality ?: viewModel.qualities.keys.firstOrNull { it != AUDIO_ONLY_QUALITY }
            changeQuality(target)
        } else if (viewModel.quality != AUDIO_ONLY_QUALITY && viewModel.quality != CHAT_ONLY_QUALITY) {
            showVideoSurface(controller)
        }
    }

    override fun onStart() {
        super.onStart()
        screenOffResumeFuture?.let { val _ = runCatching { MediaController.releaseFuture(it) } }
        screenOffResumeFuture = null

        registerSurfaceCallback()
        if (viewModel.restoreQuality) binding.playerSurface.visibility = View.VISIBLE
        connectController()
    }

    private fun registerSurfaceCallback() {
        surfaceHolderCallback?.let { binding.playerSurface.holder.removeCallback(it) }
        val callback = object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                val controller = player
                if (controller != null && controller.isConnected && viewModel.quality != AUDIO_ONLY_QUALITY && viewModel.quality != CHAT_ONLY_QUALITY) {
                    if (prefs.getBoolean(AppConstants.PLAYER_DISABLE_BACKGROUND_VIDEO, true) &&
                        controller.trackSelectionParameters.disabledTrackTypes.contains(androidx.media3.common.C.TRACK_TYPE_VIDEO)
                    ) {
                        val selectedQuality = viewModel.quality
                        if (selectedQuality != null && selectedQuality != AUTO_QUALITY) {
                            runAutomaticQualityChange {
                                changeQuality(selectedQuality)
                            }
                        } else {
                            clearVideoTrackOverrideIfNeeded(controller)
                        }
                    }
                    controller.setVideoSurface(holder.surface)
                }
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                val controller = player
                if (controller != null && controller.isConnected) {
                    val leavingForeground = !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
                    if (leavingForeground && viewModel.quality != CHAT_ONLY_QUALITY && shouldContinuePlaybackInBackground()) {
                        earlyHandoff = true
                        // The activity still owns the timer until onStop. Only hand off decoder recovery here.
                        setServiceSleepTimer(controller, 0L)
                        if (prefs.getBoolean(AppConstants.PLAYER_DISABLE_BACKGROUND_VIDEO, true)) {
                            if (viewModel.quality != AUDIO_ONLY_QUALITY) {
                                viewModel.restoreQuality = true
                                viewModel.previousQuality = viewModel.quality
                                viewModel.quality = AUDIO_ONLY_QUALITY
                            }
                            controller.trackSelectionParameters = controller.trackSelectionParameters.buildUpon().apply {
                                setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, true)
                            }.build()
                        }
                    }
                    controller.clearVideoSurface()
                }
            }
        }
        binding.playerSurface.holder.addCallback(callback)
        surfaceHolderCallback = callback
    }

    private fun connectController() {
        val future = MediaController.Builder(
            requireContext(),
            SessionToken(
                requireContext(),
                ComponentName(requireContext(), PlaybackService::class.java)
            )
        ).setListener(object : MediaController.Listener {
            override fun onCustomCommand(
                controller: MediaController,
                command: SessionCommand,
                args: Bundle,
            ): ListenableFuture<SessionResult> {
                if (command.customAction == PlaybackService.VOD_RECOVERY_FAILED) {
                    val isActiveController = bindingOrNull != null && isAdded && player === controller
                    if (isActiveController && vodRecovering) {
                        vodRecovering = false
                        clearFreezeFrame()
                        updateBuffering(controller.playbackState)
                        updatePlayPauseButton(controller)
                        context?.let { ctx ->
                            UsagePing.notePlaybackError(ctx, KickLivePlayback.ENGINE_EXO_ONLY)
                            Toast.makeText(ctx, R.string.player_error, Toast.LENGTH_LONG).show()
                        }
                    }
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                return super.onCustomCommand(controller, command, args)
            }
        }).buildAsync()
        controllerFuture = future
        future.addListener({
            if (bindingOrNull == null || controllerFuture !== future || future.isCancelled) return@addListener
            val controller = runCatching { future.get() }.getOrNull() ?: return@addListener
            val listener = object : Player.Listener {
                private fun isActive(): Boolean = playerListener === this && bindingOrNull != null && isAdded

                override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                    if (!isActive()) return
                    if (videoSize.width > 0 && videoSize.height > 0) {
                        val aspect = videoSize.width.toFloat() / videoSize.height.toFloat()
                        bindingOrNull?.aspectRatioFrameLayout?.setAspectRatio(aspect)
                    }
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (!isActive()) return
                    if (playbackState != Player.STATE_IDLE) vodRecovering = false
                    updateBuffering(playbackState)
                    if (playbackState == Player.STATE_READY) {
                        maybeSyncToLiveEdge(player, "onPlaybackStateChanged")
                    }
                    val showPlayButton = updatePlayPauseButton()
                    setPipActions(!showPlayButton)
                    updateProgress()
                    controllerAutoHide = !showPlayButton
                    if (showPlayButton) {
                        if (videoType != STREAM && useController && playbackState == Player.STATE_ENDED) {
                            showController()
                        }
                    } else {
                        rescheduleHideController()
                    }
                }

                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    if (!isActive()) return
                    updateBuffering(controller.playbackState)
                    val showPlayButton = updatePlayPauseButton()
                    setPipActions(!showPlayButton)
                    updateProgress()
                    controllerAutoHide = !showPlayButton
                    if (showPlayButton) {
                        if (videoType != STREAM && useController && player?.playbackState == Player.STATE_ENDED) {
                            showController()
                        }
                    } else {
                        rescheduleHideController()
                    }
                }

                override fun onAvailableCommandsChanged(availableCommands: Player.Commands) {
                    if (!isActive()) return
                    updatePlayPauseButton()
                    updateDurationDisplay()
                    updateProgress()
                }

                override fun onCues(cueGroup: CueGroup) {
                    if (!isActive()) return
                    bindingOrNull?.subtitleView?.setCues(cueGroup.cues)
                }

                override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                    if (!isActive()) return
                    updatePlayPauseButton()
                    updateDurationDisplay()
                    updateProgress()
                    if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                        activeChatFragment()?.seekTo(newPosition.positionMs)
                    }
                }

                override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
                    if (!isActive()) return
                    chatFragment?.updateSpeed(playbackParameters.speed)
                }

                override fun onRenderedFirstFrame() {
                    if (!isActive()) return
                    playerLoading.stopWaiting()
                    clearFreezeFrame()
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (!isActive()) return
                    if (!isPlaying) clearScrollingChat()
                    if (isPlaying) {
                        clearFreezeFrame()
                    } else if (player?.playWhenReady == false && lastPausedTimestampMs == 0L) {
                        noteStreamPaused()
                        captureFreezeFrame()
                    }
                    updateProgress()
                    if (!prefs.getBoolean(AppConstants.PLAYER_KEEP_SCREEN_ON_WHEN_PAUSED, false) && canEnterPictureInPicture()) {
                        requireView().keepScreenOn = isPlaying
                    }
                    if (videoType != STREAM) {
                        if (isPlaying) {
                            chatFragment?.startReplayChatLoad()
                        }
                    }
                }

                override fun onTracksChanged(tracks: Tracks) {
                    if (!isActive()) return
                    if (!tracks.isEmpty && !viewModel.loaded.value) {
                        viewModel.loaded.value = true
                        toggleSubtitles(prefs.getBoolean(AppConstants.PLAYER_SUBTITLES_ENABLED, false))
                    }
                    setSubtitlesButton()
                    if (!tracks.isEmpty) {
                        val currentQuality = viewModel.quality
                        if (viewModel.qualities.containsKey(AUTO_QUALITY) &&
                            isVideoQuality(currentQuality) &&
                            player?.let { needsVideoTrackOverride(it, currentQuality) } == true
                        ) {
                            runAutomaticQualityChange {
                                changeQuality(currentQuality)
                            }
                        }
                        chatFragment?.startReplayChatLoad()
                    }
                }

                override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                    if (!isActive()) return
                    if (isKickVod && reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) {
                        syncVodUrl(controller)
                    }
                    updateDurationDisplay()
                    updateProgress()
                    maybeSyncToLiveEdge(player, "onTimelineChanged")
                    if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED && !timeline.isEmpty && viewModel.qualities.containsKey(AUTO_QUALITY)) {
                        viewModel.updateQualities = viewModel.quality != AUDIO_ONLY_QUALITY
                    }
                    if (viewModel.qualities.isEmpty() || viewModel.updateQualities) {
                        val expectedView = bindingOrNull?.root ?: return
                        val expectedController = player ?: return
                        val uiExecutor = ContextCompat.getMainExecutor(requireContext())
                        expectedController.sendCustomCommand(
                            SessionCommand(PlaybackService.GET_QUALITIES, Bundle.EMPTY),
                            Bundle.EMPTY
                        ).let { result ->
                            result.addListener({
                                if (bindingOrNull?.root !== expectedView || player !== expectedController || !isAdded
                                    || !viewLifecycleOwner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
                                    || childFragmentManager.isStateSaved) return@addListener
                                val reply = runCatching { result.get() }.getOrNull() ?: return@addListener
                                if (reply.resultCode == SessionResult.RESULT_SUCCESS) {
                                    val names = reply.extras.getStringArray(PlaybackService.NAMES)
                                    val codecs = reply.extras.getStringArray(PlaybackService.CODECS)?.map { codec ->
                                        codec?.substringBefore('.').let {
                                            when (it) {
                                                "av01" -> "AV1"
                                                "hev1" -> "H.265"
                                                "avc1" -> "H.264"
                                                else -> it
                                            }
                                        }
                                    }?.takeUnless { it.all { it == "H.264" || it == "mp4a" } }
                                    val urls = reply.extras.getStringArray(PlaybackService.URLS)
                                    val bitrates = reply.extras.getIntArray(PlaybackService.BITRATES)
                                    if (BuildConfig.DEBUG) {
                                        Log.d(
                                            "KickVodQuality",
                                            "fragment result names=${names?.toList()} urls=${urls?.toList()} " +
                                                "existing=${viewModel.qualities.keys.toList()} update=${viewModel.updateQualities} videoType=$videoType"
                                        )
                                    }
                                    if (!names.isNullOrEmpty() && !urls.isNullOrEmpty()) {
                                        // disambiguate variants that share the same name but
                                        // differ in bitrate, so one doesn't overwrite the other
                                        val nameCounts = mutableMapOf<String, Int>()
                                        names.forEach { quality -> nameCounts[quality] = (nameCounts[quality] ?: 0) + 1 }
                                        fun displayName(index: Int): String {
                                            val quality = names[index]
                                            return if ((nameCounts[quality] ?: 0) > 1) {
                                                bitrates?.getOrNull(index)?.takeIf { it > 0 }?.let { bitrate ->
                                                    "$quality (${"%.1f".format(bitrate / 1_000_000f)} Mbps)"
                                                } ?: "$quality ${index + 1}"
                                            } else {
                                                quality
                                            }
                                        }
                                        val map = mutableMapOf<String, Pair<String, String?>>()
                                        map[AUTO_QUALITY] = Pair(getString(R.string.auto), null)
                                        names.forEachIndexed { index, quality ->
                                            urls.getOrNull(index)?.let { url ->
                                                when {
                                                    quality.equals("source", true) -> {
                                                        val label = getString(R.string.source)
                                                        map["source"] = Pair(codecs?.getOrNull(index)?.let { "$label $it" } ?: label, url)
                                                    }
                                                    quality.startsWith("audio", true) -> {
                                                        map[AUDIO_ONLY_QUALITY] = Pair(getString(R.string.audio_only), url)
                                                    }
                                                    else -> {
                                                        val display = displayName(index)
                                                        map[display] = Pair(codecs?.getOrNull(index)?.let { "$display $it" } ?: display, url)
                                                    }
                                                }
                                            }
                                        }
                                        if (!map.containsKey(AUDIO_ONLY_QUALITY)) {
                                            map[AUDIO_ONLY_QUALITY] = Pair(getString(R.string.audio_only), null)
                                        }
                                        if (videoType == STREAM) {
                                            map[CHAT_ONLY_QUALITY] = Pair(getString(R.string.chat_only), null)
                                        }
                                        val sorted = map.toList()
                                            .sortedByDescending {
                                                it.first.substringAfter("p", "").takeWhile { it.isDigit() }.toIntOrNull()
                                            }
                                            .sortedByDescending {
                                                it.first.substringBefore("p", "").takeWhile { it.isDigit() }.toIntOrNull()
                                            }
                                            .sortedByDescending {
                                                it.first == "source"
                                            }
                                            .sortedByDescending {
                                                it.first == "auto"
                                            }
                                            .toMap()
                                        val previousQuality = viewModel.quality
                                        viewModel.qualities = sorted
                                        if (BuildConfig.DEBUG) {
                                            Log.d("KickVodQuality", "fragment map=${viewModel.qualities.map { "${it.key}:${it.value.first}" }}")
                                        }
                                        if (previousQuality == null || !sorted.containsKey(previousQuality)) {
                                            setDefaultQuality()
                                        } else {
                                            viewModel.quality = previousQuality
                                        }
                                        changePlayerMode()
                                        if (viewModel.quality == AUDIO_ONLY_QUALITY ||
                                            (isVideoQuality(viewModel.quality) && !expectedController.currentTracks.isEmpty)
                                        ) {
                                            runAutomaticQualityChange {
                                                changeQuality(viewModel.quality)
                                            }
                                        }
                                    }
                                    if (reason == Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE) {
                                        viewModel.updateQualities = false
                                    }
                                }
                            }, uiExecutor)
                        }
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (!isActive()) return
                    DiagnosticLogger.logPause(
                        callingContext = context,
                        source = "Media3Fragment.onPlayerError",
                        reason = "PlaybackException errorCode=${error.errorCode} (${error.errorCodeName}): ${error.message}",
                        isUserInitiated = false,
                        engine = "Media3",
                        details = "channel=${arguments?.getString(KEY_CHANNEL_LOGIN)} isPlaying=${player?.isPlaying}",
                        throwable = error,
                    )
                    logPlayerError(error)
                    when (videoType) {
                        STREAM -> {
                            if (Media3ErrorUtils.isBehindLiveWindowError(error)) {
                                viewLifecycleOwner.lifecycleScope.launch {
                                    runCatching {
                                        val wasPlaying = player?.playWhenReady == true
                                        seekToLivePosition()
                                        player?.prepare()
                                        player?.playWhenReady = wasPlaying
                                    }.onFailure {
                                        restartPlayer()
                                    }
                                }
                                return
                            }
                            player?.sendCustomCommand(
                                SessionCommand(PlaybackService.GET_ERROR_CODE, Bundle.EMPTY),
                                Bundle.EMPTY
                            )?.let { result ->
                                result.addListener({
                                    if (bindingOrNull == null || !isAdded) return@addListener
                                    val sessionResult = runCatching { result.get() }.getOrNull() ?: return@addListener
                                    if (sessionResult.resultCode == SessionResult.RESULT_SUCCESS) {
                                        val responseCode = sessionResult.extras.getInt(PlaybackService.RESULT)
                                        val context = context ?: return@addListener
                                        val connectivityManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                                        val networkCapabilities = connectivityManager.getNetworkCapabilities(connectivityManager.activeNetwork)
                                        val isNetworkAvailable = networkCapabilities != null
                                                && networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                                                && networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                                        if (isNetworkAvailable) {
                                            when {
                                                responseCode == 404 -> {
                                                    if (!retryKickStreamWithFreshResolvedUrl("404 recovery")) {
                                                        player?.clearMediaItems()
                                                        player?.stop()
                                                        showOfflineOverlay(R.string.stream_ended)
                                                    }
                                                }
                                                responseCode == 403 && retryKickStreamWithFreshResolvedUrl() -> {
                                                    Toast.makeText(context, R.string.player_error, Toast.LENGTH_SHORT).show()
                                                }
                                                viewModel.useCustomProxy && responseCode >= 400 -> {
                                                    Toast.makeText(context, R.string.proxy_error, Toast.LENGTH_LONG).show()
                                                    viewModel.useCustomProxy = false
                                                    viewLifecycleOwner.lifecycleScope.launch {
                                                        delay(1500L)
                                                        try {
                                                            restartPlayer()
                                                        } catch (e: Exception) {
                                                        }
                                                    }
                                                }
                                                responseCode == 403 -> {
                                                    UsagePing.notePlaybackError(context, KickLivePlayback.ENGINE_EXO_ONLY)
                                                    Toast.makeText(context, R.string.player_error, Toast.LENGTH_LONG).show()
                                                }
                                                else -> {
                                                    Toast.makeText(context, R.string.player_error, Toast.LENGTH_SHORT).show()
                                                    viewLifecycleOwner.lifecycleScope.launch {
                                                        delay(1500L)
                                                        try {
                                                            restartPlayer()
                                                        } catch (e: Exception) {
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }, ContextCompat.getMainExecutor(requireContext()))
                            }
                        }
                        VIDEO -> handleVideoError(controller)
                        CLIP -> {
                            // There is no playback ladder to retry for clips; one re-prepare
                            // recovers transient decoder/surface failures instead of leaving
                            // the player idle with a frozen screen.
                            viewLifecycleOwner.lifecycleScope.launch {
                                delay(1500L)
                                val _ = runCatching { player?.prepare() }
                            }
                        }
                    }
                }
            }
            playerListener = listener
            controller.addListener(listener)
            restoreForegroundVideo(controller)
            val expectedView = bindingOrNull?.root ?: return@addListener
            val expectedController = player ?: return@addListener
            val uiExecutor = ContextCompat.getMainExecutor(requireContext())
            setServiceSleepTimer(expectedController, -1L).let { result ->
                result.addListener({
                    if (bindingOrNull?.root !== expectedView || player !== expectedController || !isAdded
                        || !viewLifecycleOwner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
                        || childFragmentManager.isStateSaved) return@addListener
                    val reply = runCatching { result.get() }.getOrNull() ?: return@addListener
                    if (reply.resultCode == SessionResult.RESULT_SUCCESS) {
                        val endTime = reply.extras.getLong(PlaybackService.RESULT)
                        if (endTime > 0L) {
                            val duration = endTime - System.currentTimeMillis()
                            if (duration > 0L) {
                                (activity as? MainActivity)?.setSleepTimer(duration)
                            } else {
                                minimize()
                                close()
                                (activity as? MainActivity)?.closePlayer()
                            }
                        }
                    }
                }, uiExecutor)
            }
            if (viewModel.resume) {
                viewModel.resume = false
                player?.playWhenReady = true
                player?.prepare()
            }
            player?.let { player ->
                if (isKickVod) updateBuffering(player.playbackState)
                if (viewModel.loaded.value && player.currentMediaItem == null) {
                    viewModel.started = false
                }
                if (viewModel.started && player.currentMediaItem != null) {
                    if (isKickVod) syncVodUrl(player)
                    chatFragment?.startReplayChatLoad()
                }
                if (!prefs.getBoolean(AppConstants.PLAYER_KEEP_SCREEN_ON_WHEN_PAUSED, false) && canEnterPictureInPicture()) {
                    requireView().keepScreenOn = player.isPlaying
                }
                updateProgress()
                updatePlayPauseButton()
            }
            if ((isInitialized || !enableNetworkCheck) && !viewModel.started) {
                playerDebugLog(
                    "onStart starting player initialized=$isInitialized enableNetworkCheck=$enableNetworkCheck " +
                        "currentMediaItemPresent=${player?.currentMediaItem != null}"
                )
                startPlayer()
            } else if (videoType == STREAM && viewModel.started) {
                sendStreamMetadataUpdate(
                    livestreamId = requireArguments().getString(KEY_STREAM_ID)?.takeIf { it.isNotBlank() },
                    startedAtMs = requireArguments().getString(KEY_STARTED_AT)?.let { KickApiHelper.parseIso8601DateUTC(it) } ?: 0L,
                )
            }
            player?.let { player ->
                setPipActions(player.playbackState != Player.STATE_ENDED && player.playbackState != Player.STATE_IDLE && player.playWhenReady)
            }
        }, MoreExecutors.directExecutor())
    }

    override fun initialize() {
        if (player != null && !viewModel.started) {
            playerDebugLog("initialize starting fresh playback")
            startPlayer()
        }
        super.initialize()
    }

    override fun updateChannelLogo(logo: String?) {
        val clean = logo?.takeIf { it.isNotBlank() } ?: return
        player?.sendCustomCommand(
            SessionCommand(
                PlaybackService.UPDATE_CHANNEL_LOGO,
                bundleOf(PlaybackService.CHANNEL_LOGO to clean)
            ),
            Bundle.EMPTY
        )
    }

    override fun updateStreamMetadata(streamId: String?, startedAt: String?) {
        val startedAtMs = startedAt?.let { KickApiHelper.parseIso8601DateUTC(it) } ?: 0L
        sendStreamMetadataUpdate(livestreamId = streamId, startedAtMs = startedAtMs)
    }

    private fun sendStreamMetadataUpdate(livestreamId: String?, startedAtMs: Long) {
        if (livestreamId.isNullOrBlank() && startedAtMs <= 0L) return
        player?.sendCustomCommand(
            SessionCommand(
                PlaybackService.UPDATE_STREAM_METADATA,
                bundleOf(
                    PlaybackService.CHANNEL_LOGIN to requireArguments().getString(KEY_CHANNEL_LOGIN),
                    PlaybackService.LIVESTREAM_ID to livestreamId,
                    PlaybackService.STREAM_STARTED_AT_MS to startedAtMs,
                )
            ),
            Bundle.EMPTY
        )
    }

    override fun getLiveBehindOffsetMs(): Long =
        player?.currentLiveOffset?.takeIf { it != androidx.media3.common.C.TIME_UNSET && it > 0L } ?: 0L

    override fun startStream(url: String?) {
        if (activePlaybackUrl != url) clearVideoReturn()
        hideOfflineOverlay()
        activePlaybackUrl = url
        if (viewModel.quality == CHAT_ONLY_QUALITY) {
            player?.stop()
            updateChatOnlyLayout()
            return
        }
        val latencyConfig = LiveLatencySettings.resolve(prefs)
        liveTargetOffsetMs = latencyConfig.targetOffsetMs
        pendingInitialLiveSync = true
        val urlHash = url.shortHash()
        playerDebugLog("Starting live stream with lowLatencyHls=true latency=${LiveLatencySettings.describe(latencyConfig)}")
        DiagnosticLogger.i(
            TAG,
            "START_STREAM command sending channel=${requireArguments().getString(KEY_CHANNEL_LOGIN)} " +
                "urlPresent=${!url.isNullOrBlank()} urlHash=$urlHash latency=${LiveLatencySettings.describe(latencyConfig)}"
        )
        player?.let { player ->
            val audioOnly = viewModel.quality == AUDIO_ONLY_QUALITY
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().apply {
                setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, audioOnly)
                if (!audioOnly) clearOverridesOfType(androidx.media3.common.C.TRACK_TYPE_VIDEO)
            }.build()
            if (!audioOnly) showVideoSurface(player)
        }
        val commandResult = player?.sendCustomCommand(
            SessionCommand(
                PlaybackService.START_STREAM, bundleOf(
                    PlaybackService.URI to url,
                    PlaybackService.TITLE to requireArguments().getString(KEY_TITLE),
                    PlaybackService.CHANNEL_NAME to requireArguments().getString(KEY_CHANNEL_NAME),
                    PlaybackService.CHANNEL_LOGO to requireArguments().getString(KEY_CHANNEL_LOGO),
                    PlaybackService.CHANNEL_ID to requireArguments().getString(KEY_CHANNEL_ID),
                    PlaybackService.CHANNEL_LOGIN to requireArguments().getString(KEY_CHANNEL_LOGIN),
                    PlaybackService.LIVESTREAM_ID to requireArguments().getString(KEY_STREAM_ID),
                    PlaybackService.STREAM_STARTED_AT_MS to (requireArguments().getString(KEY_STARTED_AT)?.let { KickApiHelper.parseIso8601DateUTC(it) } ?: 0L),
                    PlaybackService.IS_KICK_STREAM to requireArguments().getString(KEY_STREAM_SOURCE)
                        .equals(AppConstants.KICK, ignoreCase = true),
                )
            ), Bundle.EMPTY
        )
        commandResult?.addListener({
            runCatching { commandResult.get() }
                .onSuccess {
                    DiagnosticLogger.i(
                        TAG,
                        "START_STREAM command result channel=${requireArguments().getString(KEY_CHANNEL_LOGIN)} " +
                            "result=${it.resultCode} urlHash=$urlHash"
                    )
                }
                .onFailure {
                    DiagnosticLogger.e(TAG, "START_STREAM command failed channel=${requireArguments().getString(KEY_CHANNEL_LOGIN)} urlHash=$urlHash", it)
                }
        }, MoreExecutors.directExecutor())
        viewLifecycleOwner.lifecycleScope.launch {
            delay(5000L)
            val controller = player
            val errorName = controller?.playerError?.errorCodeName
            val followupMessage =
                "START_STREAM followup channel=${requireArguments().getString(KEY_CHANNEL_LOGIN)} urlHash=$urlHash " +
                    "state=${controller?.playbackState?.let(::playbackStateName) ?: "missing"} " +
                    "playWhenReady=${controller?.playWhenReady} isPlaying=${controller?.isPlaying} " +
                    "error=$errorName"
            if (errorName != null) {
                DiagnosticLogger.w(TAG, followupMessage)
            } else {
                DiagnosticLogger.i(TAG, followupMessage)
            }
        }
    }

    private fun String?.shortHash(): String {
        return if (isNullOrBlank()) {
            "none"
        } else {
            Integer.toHexString(hashCode())
        }
    }

    private fun playbackStateName(playbackState: Int): String {
        return when (playbackState) {
            Player.STATE_IDLE -> "IDLE"
            Player.STATE_BUFFERING -> "BUFFERING"
            Player.STATE_READY -> "READY"
            Player.STATE_ENDED -> "ENDED"
            else -> playbackState.toString()
        }
    }

    private fun syncVodUrl(controller: MediaController) {
        val url = mediaItemUri(controller.currentMediaItem)?.toString() ?: return
        if (url == activePlaybackUrl) return
        activePlaybackUrl = url
        chatFragment?.updateKickReplayUrl(url)
    }

    override fun startVideo(url: String?, playbackPosition: Long?, multivariantPlaylist: Boolean) {
        activePlaybackUrl = url
        if (videoType == VIDEO && !url.isNullOrBlank()) {
            chatFragment?.updateKickReplayUrl(url)
        }
        if (viewModel.quality == CHAT_ONLY_QUALITY) {
            startChatOnlyClock(playbackPosition ?: getChatPosition() ?: 0L)
            player?.stop()
            updateChatOnlyLayout()
            return
        }
        player?.let { player ->
            pendingInitialLiveSync = false
            liveTargetOffsetMs = null
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().apply {
                setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, viewModel.quality == AUDIO_ONLY_QUALITY)
                clearOverridesOfType(androidx.media3.common.C.TRACK_TYPE_VIDEO)
            }.build()
            if (viewModel.quality == AUDIO_ONLY_QUALITY) {
                player.clearVideoSurface()
                binding.playerSurface.visibility = View.GONE
            } else {
                showVideoSurface(player)
            }
            val startingStaleVod = isKickVod && !viewModel.isLiveRewound && !url.isNullOrBlank() && isVodUrlStale(url)
            vodRecovering = startingStaleVod
            if (startingStaleVod) {
                updateBuffering(Player.STATE_IDLE)
                updatePlayPauseButton(player)
            }
            val videoIdArg = requireArguments().getString(KEY_VIDEO_ID)?.takeIf { it.isNotBlank() }
                ?: requireArguments().getString(KEY_STREAM_ID)?.takeIf { videoType == STREAM && it.isNotBlank() }
            player.sendCustomCommand(
                SessionCommand(
                    PlaybackService.START_VIDEO, bundleOf(
                        PlaybackService.URI to url,
                        PlaybackService.PLAYBACK_POSITION to playbackPosition,
                        PlaybackService.VIDEO_ID to videoIdArg?.toLongOrNull(),
                        PlaybackService.VIDEO_ID_STRING to videoIdArg,
                    PlaybackService.KICK_VOD to isKickVod,
                    PlaybackService.VOD_ID to (viewModel.currentVideoVodId ?: requireArguments().getString(KEY_VOD_ID)),
                    PlaybackService.CHANNEL_ID to requireArguments().getString(KEY_CHANNEL_ID),
                        PlaybackService.VIDEO_UUID to requireArguments().getString(KEY_VIDEO_UUID),
                        PlaybackService.VIDEO_RECORD_ID to requireArguments().getString(KEY_VIDEO_RECORD_ID),
                        PlaybackService.FORCE_VIDEO_SEEK to viewModel.pendingVideoSeek,
                        PlaybackService.LIVE_RECORDING to viewModel.isLiveRewound,
                        PlaybackService.CHANNEL_LOGIN to requireArguments().getString(KEY_CHANNEL_LOGIN),
                        PlaybackService.STREAM_STARTED_AT to requireArguments().getString(KEY_STARTED_AT),
                        PlaybackService.TITLE to requireArguments().getString(KEY_TITLE),
                        PlaybackService.CHANNEL_NAME to requireArguments().getString(KEY_CHANNEL_NAME),
                        PlaybackService.CHANNEL_LOGO to requireArguments().getString(KEY_CHANNEL_LOGO),
                    )
                ), Bundle.EMPTY
            )
            viewModel.pendingVideoSeek = false
            if (playbackPosition != null && playbackPosition > 0L) {
                chatFragment?.updatePosition(playbackPosition)
            }
        }
    }

    override fun startClip(url: String?) {
        activePlaybackUrl = url
        player?.let { player ->
            pendingInitialLiveSync = false
            liveTargetOffsetMs = null
            val quality = viewModel.qualities.entries.find { it.key == viewModel.quality }
            if (quality?.key == AUDIO_ONLY_QUALITY) {
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().apply {
                    setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, true)
                    clearOverridesOfType(androidx.media3.common.C.TRACK_TYPE_VIDEO)
                }.build()
                // release the video renderer before the SurfaceView's surface dies,
                // or the codec keeps rendering into an obsolete surface and errors out
                player.clearVideoSurface()
                binding.playerSurface.visibility = View.GONE
            } else {
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().apply {
                    setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, false)
                    clearOverridesOfType(androidx.media3.common.C.TRACK_TYPE_VIDEO)
                }.build()
                showVideoSurface(player)
            }
            player.sendCustomCommand(
                SessionCommand(
                    PlaybackService.START_CLIP, bundleOf(
                        PlaybackService.URI to url,
                        PlaybackService.CLIP_ID to requireArguments().getString(KEY_CLIP_ID),
                        PlaybackService.TITLE to requireArguments().getString(KEY_TITLE),
                        PlaybackService.CHANNEL_NAME to requireArguments().getString(KEY_CHANNEL_NAME),
                        PlaybackService.CHANNEL_LOGO to requireArguments().getString(KEY_CHANNEL_LOGO),
                    )
                ), Bundle.EMPTY
            )
        }
    }

    override fun currentPlaybackUrl(): String? {
        return activePlaybackUrl ?: mediaItemUri(player?.currentMediaItem)?.toString()
    }

    override fun startOfflineVideo(url: String?, position: Long) {
        activePlaybackUrl = url
        player?.let { player ->
            pendingInitialLiveSync = false
            liveTargetOffsetMs = null
            val quality = viewModel.qualities.entries.find { it.key == viewModel.quality }
            if (quality?.key == AUDIO_ONLY_QUALITY) {
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().apply {
                    setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, true)
                    clearOverridesOfType(androidx.media3.common.C.TRACK_TYPE_VIDEO)
                }.build()
                player.clearVideoSurface()
                binding.playerSurface.visibility = View.GONE
            } else {
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().apply {
                    setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, false)
                    clearOverridesOfType(androidx.media3.common.C.TRACK_TYPE_VIDEO)
                }.build()
                showVideoSurface(player)
            }
            player.sendCustomCommand(
                SessionCommand(
                    PlaybackService.START_OFFLINE_VIDEO, bundleOf(
                        PlaybackService.URI to url,
                        PlaybackService.VIDEO_ID to requireArguments().getInt(KEY_OFFLINE_VIDEO_ID),
                        PlaybackService.PLAYBACK_POSITION to position,
                        PlaybackService.TITLE to requireArguments().getString(KEY_TITLE),
                        PlaybackService.CHANNEL_NAME to requireArguments().getString(KEY_CHANNEL_NAME),
                        PlaybackService.CHANNEL_LOGO to requireArguments().getString(KEY_CHANNEL_LOGO),
                    )
                ), Bundle.EMPTY
            )
        }
    }

    override fun getCurrentPosition(): Long? {
        val controller = player ?: return null
        // The shared service can still report the previous video's playhead during clip loading.
        if (videoType == CLIP && (activePlaybackUrl == null || mediaItemUri(controller.currentMediaItem)?.toString() != activePlaybackUrl)) {
            return null
        }
        return controller.currentPosition
    }

    override fun pausePlaybackForOverlay() {
        player?.pause()
    }

    override fun resumePlaybackAfterOverlay() {
        player?.play()
    }

    override fun getCurrentSpeed() = player?.playbackParameters?.speed
    override fun isPlaybackPlaying() = player?.isPlaying == true

    override fun getCurrentVolume() = player?.volume ?: (prefs.getInt(AppConstants.PLAYER_VOLUME, 100) / 100f)

    override fun playPause() {
        if (isSkipPending()) {
            commitPendingSkip()
        }
        player?.let { player ->
            val retryIdleVod = isKickVod && player.playbackState == Player.STATE_IDLE && !vodRecovering
            if (player.playbackState == Player.STATE_ENDED) {
                if (viewModel.isLiveRewound) {
                    player.play()
                    return
                }
                clearFreezeFrame()
                player.seekToDefaultPosition()
                player.play()
                controllerAutoHide = true
                rescheduleHideController()
            } else if (!retryIdleVod && (player.isPlaying || player.playWhenReady)) {
                noteStreamPaused()
                captureFreezeFrame()
                DiagnosticLogger.logPause(
                    callingContext = context,
                    source = "Media3Fragment.playPause",
                    reason = "User tapped Play/Pause button in UI",
                    isUserInitiated = true,
                    engine = "Media3",
                    details = "channel=${arguments?.getString(KEY_CHANNEL_LOGIN)} state=${player.playbackState}",
                )
                player.pause()
            } else {
                if (isPausedLiveStreamStale()) {
                    player.seekToDefaultPosition()
                    reloadKickStreamWithFreshResolvedUrl(reason = "stale pause resume", delayMs = 0L)
                } else {
                    val needsVodRetry = retryIdleVod &&
                        (player.playerError != null || activePlaybackUrl?.let(::isVodUrlStale) == true)
                    if (needsVodRetry) {
                        vodRecovering = true
                        updateBuffering(Player.STATE_IDLE)
                        updatePlayPauseButton(player)
                        player.sendCustomCommand(SessionCommand(PlaybackService.RETRY_VOD, Bundle.EMPTY), Bundle.EMPTY)
                    } else if (player.playbackState == Player.STATE_IDLE && !vodRecovering) {
                        player.prepare()
                    }
                    player.play()
                }
                controllerAutoHide = true
                rescheduleHideController()
            }
        } ?: Util.handlePlayPauseButtonAction(player)
    }

    override fun executeRawRewind() {
        player?.seekBack()
    }

    override fun executeRawFastForward() {
        player?.seekForward()
    }

    override fun seek(position: Long) {
        if (seekChatOnly(position)) return
        player?.seekTo(position)
        activeChatFragment()?.seekTo(position)
    }

    override fun isHoldToSpeedAvailable(): Boolean =
        videoType == VIDEO || videoType == CLIP || videoType == OFFLINE_VIDEO || viewModel.isLiveRewound

    override fun switchLiveToVod(vodUrl: String, targetPositionMs: Long, startedAtStr: String?) {
        if (viewModel.isLiveRewound) {
            seek(targetPositionMs)
            return
        }
        if (activePlaybackUrl != null) {
            viewModel.liveStreamUrl = activePlaybackUrl
        }
        viewModel.isLiveRewound = true
        if (viewModel.quality == CHAT_ONLY_QUALITY) {
            startChatOnlyClock(targetPositionMs)
            activePlaybackUrl = vodUrl
        } else {
            startVideo(vodUrl, targetPositionMs, true)
        }
        updateLiveRewindUi(isRewound = true)
        val effectiveStart = startedAtStr ?: requireArguments().getString(KEY_STARTED_AT) ?: viewModel.stream.value?.startedAt
        startChatLiveRewind(effectiveStart, targetPositionMs)
    }

    override fun returnLiveEdge() {
        val liveUrl = prepareReturnToLive()
        if (!liveUrl.isNullOrBlank()) {
            startStream(liveUrl)
        } else {
            reloadKickStreamWithFreshResolvedUrl(reason = "return-to-live")
        }
        updateLiveRewindUi(isRewound = false)
        activeChatFragment()?.returnToLiveChat()
    }

    override fun seekToLivePosition() {
        if (viewModel.isLiveRewound) {
            returnLiveEdge()
            context?.let {
                Toast.makeText(it, R.string.syncing_to_live, Toast.LENGTH_SHORT).show()
            }
            return
        }
        player?.seekToDefaultPosition()
    }

    override fun setPlaybackSpeed(speed: Float) {
        super.setPlaybackSpeed(speed)
        player?.setPlaybackSpeed(speed)
    }

    override fun changeVolume(volume: Float, fromUser: Boolean, persistPref: Boolean) {
        super.changeVolume(volume, fromUser, persistPref)
        player?.volume = volume
        if (persistPref && (!isVolumeReduced || fromUser)) {
            prefs.edit { putInt(AppConstants.PLAYER_VOLUME, (volume * 100f).toInt()) }
        }
    }

    override fun updateProgress() {
        with(binding.playerControls) {
            if (videoType == STREAM && isMaximized) {
                val offset = if (viewModel.isLiveRewound) null else player?.currentLiveOffset?.takeIf { it != androidx.media3.common.C.TIME_UNSET }
                val targetOffset = liveTargetOffsetMs ?: LiveLatencySettings.resolve(prefs).targetOffsetMs
                updateLatency(offset, targetOffset)
            }
            if (root.isVisible && !progressBar.isPressed && !isSkipPending()) {
                val currentPosition = player?.currentPosition ?: 0
                position.text = DateUtils.formatElapsedTime(currentPosition / 1000)
                progressBar.setPosition(currentPosition)
                progressBar.setBufferedPosition(player?.bufferedPosition ?: 0)
                if (videoType != STREAM || viewModel.isLiveRewound) {
                    updateDurationDisplay()
                }
            }
            root.removeCallbacks(updateProgressAction)
            player?.let { player ->
                val shouldPoll = root.isVisible || (videoType == STREAM && isMaximized)
                if (player.isPlaying && shouldPoll) {
                    val speed = player.playbackParameters.speed
                    val delay = if (speed > 0f) {
                        (progressBar.preferredUpdateDelay / speed).toLong().coerceIn(200L..1000L)
                    } else {
                        1000
                    }
                    root.postDelayed(updateProgressAction, delay)
                }
            }
        }
    }

    override fun getVideoStats(): VideoStatsInfo? {
        val exoPlayer = player ?: return null
        if (view == null) return null

        val videoFormat = exoPlayer.currentTracks.groups
            .filter { it.type == androidx.media3.common.C.TRACK_TYPE_VIDEO }
            .flatMap { group -> (0 until group.length).filter { group.isTrackSelected(it) }.map { group.getTrackFormat(it) } }
            .firstOrNull()

        val width = videoFormat?.width?.takeIf { it > 0 } ?: exoPlayer.videoSize.width.takeIf { it > 0 }
        val height = videoFormat?.height?.takeIf { it > 0 } ?: exoPlayer.videoSize.height.takeIf { it > 0 }
        val downloadRes = if (width != null && height != null) "${width}×${height}" else null
        val renderRes = downloadRes
        val viewportRes = if (binding.playerSurface.width > 0 && binding.playerSurface.height > 0) {
            "${binding.playerSurface.width}×${binding.playerSurface.height}"
        } else null

        val bitrateBps = videoFormat?.bitrate?.takeIf { it > 0 } ?: videoFormat?.peakBitrate?.takeIf { it > 0 }
        val downloadBitrate = bitrateBps?.let { "${it / 1000} Kbps" }

        val fps = videoFormat?.frameRate?.takeIf { it > 0 }
        val fpsStr = fps?.let { String.format(Locale.US, "%.0f", it) }

        val pos = exoPlayer.currentPosition
        val buf = exoPlayer.bufferedPosition
        val bufferMs = (buf - pos).coerceAtLeast(0L)
        val bufferStr = String.format(Locale.US, "%.2f sec.", bufferMs / 1000.0)

        val liveOffsetMs = exoPlayer.currentLiveOffset.takeIf { it != androidx.media3.common.C.TIME_UNSET }
        val latStr = liveOffsetMs?.let { String.format(Locale.US, "%.2f sec.", it / 1000.0) }

        val codecs = videoFormat?.codecs ?: videoFormat?.sampleMimeType
        val protocol = if (videoType == STREAM) "HLS" else "MP4"
        val backendVersion = "Media3 ${androidx.media3.common.MediaLibraryInfo.VERSION}"

        return VideoStatsInfo(
            resolution = downloadRes,
            viewportResolution = viewportRes,
            downloadBitrate = downloadBitrate,
            bandwidthEstimate = null,
            fps = fpsStr,
            skippedFrames = null,
            bufferSize = bufferStr,
            latencyToBroadcaster = latStr,
            codecs = codecs,
            protocol = protocol,
            backendVersion = backendVersion
        )
    }

    private fun maybeSyncToLiveEdge(player: Player?, source: String) {
        if (!pendingInitialLiveSync || videoType != STREAM || player == null) {
            return
        }
        val resolvedConfig = LiveLatencySettings.resolve(prefs)
        liveTargetOffsetMs = resolvedConfig.targetOffsetMs
        if (!player.isCurrentMediaItemLive) {
            return
        }
        val liveOffset = player.currentLiveOffset.takeIf { it != androidx.media3.common.C.TIME_UNSET }
        if (LiveLatencySettings.shouldForceLiveEdgeSync(resolvedConfig, liveOffset)) {
            playerDebugLog(
                "Correcting initial live offset from ${liveOffset}ms to target ${resolvedConfig.targetOffsetMs}ms via seekToDefaultPosition ($source)"
            )
            player.seekToDefaultPosition()
        }
        if (liveOffset != null) {
            pendingInitialLiveSync = false
        }
    }

    override fun toggleAudioCompressor() {
        player?.sendCustomCommand(
            SessionCommand(
                PlaybackService.TOGGLE_DYNAMICS_PROCESSING,
                Bundle.EMPTY
            ), Bundle.EMPTY
        )?.let { result ->
            result.addListener({
                val b = bindingOrNull ?: return@addListener
                val sessionResult = runCatching { result.get() }.getOrNull() ?: return@addListener
                if (sessionResult.resultCode == SessionResult.RESULT_SUCCESS) {
                    val state = sessionResult.extras.getBoolean(PlaybackService.RESULT)
                    if (state) {
                        b.playerControls.audioCompressor.setImageResource(R.drawable.baseline_audio_compressor_on_24dp)
                    } else {
                        b.playerControls.audioCompressor.setImageResource(R.drawable.baseline_audio_compressor_off_24dp)
                    }
                }
            }, ContextCompat.getMainExecutor(requireContext()))
        }
    }

    override fun setSubtitlesButton() {
        with(binding.playerControls) {
            val textTracks = player?.currentTracks?.groups.orEmpty().filter { it.type == androidx.media3.common.C.TRACK_TYPE_TEXT }
            if (textTracks.isNotEmpty() && prefs.getBoolean(AppConstants.PLAYER_SUBTITLES, false)) {
                subtitles.visibility = View.VISIBLE
                subtitles.setImageResource(if (textTracks.any { it.isSelected }) androidx.media3.ui.R.drawable.exo_ic_subtitle_on else androidx.media3.ui.R.drawable.exo_ic_subtitle_off)
                subtitles.setOnClickListener { showSubtitleSelection() }
            } else {
                subtitles.visibility = View.GONE
            }
            (childFragmentManager.findFragmentByTag("closeOnPip") as? PlayerSettingsDialog?)?.setSubtitles(textTracks.isNotEmpty())
        }
    }

    override fun toggleSubtitles(enabled: Boolean) {
        player?.let { player ->
            if (enabled) {
                val groups = player.currentTracks.groups.filter { it.type == androidx.media3.common.C.TRACK_TYPE_TEXT }
                val language = prefs.getString(AppConstants.PLAYER_CAPTION_LANGUAGE, java.util.Locale.getDefault().language)
                (groups.find { it.getTrackFormat(0).language == language }
                    ?: groups.find { it.getTrackFormat(0).language == "en" } ?: groups.firstOrNull())?.let {
                    player.trackSelectionParameters = player.trackSelectionParameters
                        .buildUpon()
                        .setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_TEXT, false)
                        .setOverrideForType(TrackSelectionOverride(it.mediaTrackGroup, 0))
                        .build()
                }
            } else {
                bindingOrNull?.subtitleView?.setCues(emptyList())
                player.trackSelectionParameters = player.trackSelectionParameters
                    .buildUpon()
                    .setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_TEXT, true)
                    .clearOverridesOfType(androidx.media3.common.C.TRACK_TYPE_TEXT)
                    .build()
            }
        }
    }

    override fun showSubtitleSelection() {
        val groups = player?.currentTracks?.groups.orEmpty().filter { it.type == androidx.media3.common.C.TRACK_TYPE_TEXT }
        if (groups.isEmpty()) return
        val labels = listOf(getString(R.string.hide_subtitles)) + groups.map {
            val format = it.getTrackFormat(0)
            format.language?.let { language -> java.util.Locale.forLanguageTag(language).getDisplayLanguage(java.util.Locale.getDefault()) }
                ?: format.label ?: getString(R.string.subtitles)
        }
        requireContext().getAlertDialogBuilder().setTitle(R.string.subtitles)
            .setSingleChoiceItems(labels.toTypedArray(), groups.indexOfFirst { it.isSelected } + 1) { dialog, index ->
                prefs.edit {
                    putBoolean(AppConstants.PLAYER_SUBTITLES_ENABLED, index > 0)
                    if (index > 0) putString(AppConstants.PLAYER_CAPTION_LANGUAGE, groups[index - 1].getTrackFormat(0).language)
                }
                if (index == 0) {
                    toggleSubtitles(false)
                } else {
                    player?.let { player ->
                        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                            .setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_TEXT, false)
                            .setOverrideForType(TrackSelectionOverride(groups[index - 1].mediaTrackGroup, 0))
                            .build()
                    }
                }
                setSubtitlesButton()
                dialog.dismiss()
            }.show()
    }

    override fun showPlaylistTags(mediaPlaylist: Boolean) {
        val expectedView = bindingOrNull?.root ?: return
        val expectedController = player ?: return
        val uiExecutor = ContextCompat.getMainExecutor(requireContext())
        expectedController.sendCustomCommand(
            SessionCommand(
                if (mediaPlaylist) {
                    PlaybackService.GET_MEDIA_PLAYLIST
                } else {
                    PlaybackService.GET_MULTIVARIANT_PLAYLIST
                },
                Bundle.EMPTY
            ), Bundle.EMPTY
        ).let { result ->
            result.addListener({
                if (bindingOrNull?.root !== expectedView || player !== expectedController || !isAdded
                    || !viewLifecycleOwner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
                    || childFragmentManager.isStateSaved) return@addListener
                val reply = runCatching { result.get() }.getOrNull() ?: return@addListener
                if (reply.resultCode == SessionResult.RESULT_SUCCESS) {
                    val tags = reply.extras.getStringArray(PlaybackService.RESULT)?.joinToString("\n")
                    if (!tags.isNullOrBlank()) {
                        requireContext().getAlertDialogBuilder().apply {
                            setView(NestedScrollView(context).apply {
                                addView(HorizontalScrollView(context).apply {
                                    addView(TextView(context).apply {
                                        text = tags
                                        textSize = 12F
                                        setTextIsSelectable(true)
                                    })
                                })
                            })
                            setNegativeButton(R.string.copy_clip) { _, _ ->
                                val clipboard = ContextCompat.getSystemService(requireContext(), ClipboardManager::class.java)
                                clipboard?.setPrimaryClip(ClipData.newPlainText("label", tags))
                            }
                            setPositiveButton(android.R.string.ok, null)
                        }.show()
                    }
                }
            }, uiExecutor)
        }
    }

    override fun changeQuality(selectedQuality: String?) {
        val wasChatOnly = viewModel.quality == CHAT_ONLY_QUALITY
        if (selectedQuality == CHAT_ONLY_QUALITY) {
            if (!wasChatOnly) {
                startChatOnlyClock()
                viewModel.previousQuality = viewModel.quality
            }
            viewModel.quality = CHAT_ONLY_QUALITY
            player?.stop()
            changePlayerMode()
            return
        }
        val replayPosition = if (wasChatOnly) stopChatOnlyClock() else null
        if (!wasChatOnly) viewModel.previousQuality = viewModel.quality
        viewModel.quality = selectedQuality
        val quality = viewModel.qualities.entries.find { it.key == selectedQuality }
        player?.let { player ->
            if (selectedQuality == AUDIO_ONLY_QUALITY) {
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().apply {
                    setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, true)
                }.build()
                quality?.value?.second?.takeUnless { viewModel.isLiveRewound }?.let { uri ->
                    val position = player.currentPosition
                    if (viewModel.qualities.containsKey(AUTO_QUALITY)) {
                        player.currentMediaItem?.let { mediaItem ->
                            viewModel.playlistUrl = mediaItemUri(mediaItem)
                        }
                    }
                    player.currentMediaItem?.let { mediaItem ->
                        player.setMediaItem(mediaItem.buildUpon().setUri(uri).setMediaId(uri).build())
                        player.prepare()
                        player.seekTo(position)
                    }
                }
                player.clearVideoSurface()
                binding.playerSurface.visibility = View.GONE
            } else {
                if (quality != null) {
                    player.currentMediaItem?.let { mediaItem ->
                        when (quality.key) {
                            AUTO_QUALITY -> {
                                viewModel.playlistUrl?.let { uri ->
                                    if (mediaItemUri(mediaItem) != uri) {
                                        val position = player.currentPosition
                                        player.setMediaItem(mediaItem.buildUpon().setUri(uri).setMediaId(uri.toString()).build())
                                        player.prepare()
                                        player.seekTo(position)
                                    }
                                    viewModel.playlistUrl = null
                                } ?: run {
                                    if (player.playbackState == Player.STATE_IDLE) {
                                        player.prepare()
                                    }
                                }
                                clearVideoTrackOverrideIfNeeded(player)
                            }
                            else -> {
                                if (viewModel.qualities.containsKey(AUTO_QUALITY)) {
                                    viewModel.playlistUrl?.let { uri ->
                                        val position = player.currentPosition
                                        player.setMediaItem(mediaItem.buildUpon().setUri(uri).setMediaId(uri.toString()).build())
                                        player.prepare()
                                        player.seekTo(position)
                                        viewModel.playlistUrl = null
                                    } ?: run {
                                        if (player.playbackState == Player.STATE_IDLE) {
                                            player.prepare()
                                        }
                                    }
                                    val params = player.trackSelectionParameters
                                    val isVideoDisabled = params.disabledTrackTypes.contains(androidx.media3.common.C.TRACK_TYPE_VIDEO)
                                    val resolved = resolveTargetVideoTrack(player, quality.key)
                                    if (resolved != null) {
                                        val (videoGroup, targetIndex) = resolved
                                        val existingIndices = params.overrides[videoGroup]?.trackIndices
                                        if (KickLivePlayback.shouldApplyVideoTrackOverride(isVideoDisabled, existingIndices, targetIndex)) {
                                            player.trackSelectionParameters = params.buildUpon().apply {
                                                setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, false)
                                                clearOverridesOfType(androidx.media3.common.C.TRACK_TYPE_VIDEO)
                                                setOverrideForType(TrackSelectionOverride(videoGroup, targetIndex))
                                            }.build()
                                        }
                                    } else if (isVideoDisabled) {
                                        clearVideoTrackOverrideIfNeeded(player)
                                    }
                                } else {
                                    clearVideoTrackOverrideIfNeeded(player)
                                    if (mediaItemUri(mediaItem)?.toString() != quality.value.second && !quality.value.second.isNullOrBlank()) {
                                        val position = player.currentPosition
                                        player.setMediaItem(mediaItem.buildUpon().setUri(quality.value.second).setMediaId(quality.value.second ?: "").build())
                                        player.prepare()
                                        player.seekTo(position)
                                    }
                                }
                            }
                        }
                    }
                } else {
                    val params = player.trackSelectionParameters
                    if (params.disabledTrackTypes.contains(androidx.media3.common.C.TRACK_TYPE_VIDEO)) {
                        player.trackSelectionParameters = params.buildUpon().apply {
                            setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, false)
                        }.build()
                    }
                }
                showVideoSurface(player)
            }
        }
        if (wasChatOnly) {
            if (viewModel.isLiveRewound) {
                startVideo(activePlaybackUrl, replayPosition, true)
            } else if (videoType == STREAM) {
                startStream(activePlaybackUrl)
            } else {
                player?.prepare()
                replayPosition?.let { player?.seekTo(it) }
            }
            player?.play()
        }
        changePlayerMode()
    }

    override fun startAudioOnly() {
        super.startAudioOnly()
        if (viewModel.quality == CHAT_ONLY_QUALITY) {
            savePosition()
        }
        player?.let { player ->
            if (player.isConnected) {
                if (viewModel.quality != CHAT_ONLY_QUALITY) {
                    savePosition()
                }
                handOffToService(player)
                if (viewModel.quality != AUDIO_ONLY_QUALITY) {
                    viewModel.restoreQuality = true
                    viewModel.previousQuality = viewModel.quality
                    viewModel.quality = AUDIO_ONLY_QUALITY
                    if (prefs.getBoolean(AppConstants.PLAYER_DISABLE_BACKGROUND_VIDEO, true)) {
                        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().apply {
                            setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, true)
                        }.build()
                        player.clearVideoSurface()
                        binding.playerSurface.visibility = View.GONE
                    }
                }
            }
        }
        playerListener?.let { player?.removeListener(it) }
        playerListener = null
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
    }

    override fun downloadVideo() {
        val expectedView = bindingOrNull?.root ?: return
        val expectedController = player ?: return
        val uiExecutor = ContextCompat.getMainExecutor(requireContext())
        expectedController.sendCustomCommand(
            SessionCommand(PlaybackService.GET_DURATION, Bundle.EMPTY),
            Bundle.EMPTY
        ).let { result ->
            result.addListener({
                if (bindingOrNull?.root !== expectedView || player !== expectedController || !isAdded
                    || !viewLifecycleOwner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
                    || childFragmentManager.isStateSaved) return@addListener
                val reply = runCatching { result.get() }.getOrNull() ?: return@addListener
                if (reply.resultCode == SessionResult.RESULT_SUCCESS) {
                    val totalDuration = reply.extras.getLong(PlaybackService.RESULT)
                    val qualities = viewModel.qualities.filter { !it.value.second.isNullOrBlank() }
                    DownloadDialog.newInstance(
                        id = requireArguments().getString(KEY_VIDEO_ID),
                        title = requireArguments().getString(KEY_TITLE),
                        uploadDate = requireArguments().getString(KEY_UPLOAD_DATE),
                        duration = requireArguments().getString(KEY_DURATION),
                        videoType = requireArguments().getString(KEY_VIDEO_TYPE),
                        animatedPreviewUrl = requireArguments().getString(KEY_VIDEO_ANIMATED_PREVIEW),
                        channelId = requireArguments().getString(KEY_CHANNEL_ID),
                        channelLogin = requireArguments().getString(KEY_CHANNEL_LOGIN),
                        channelName = requireArguments().getString(KEY_CHANNEL_NAME),
                        channelLogo = requireArguments().getString(KEY_CHANNEL_LOGO),
                        thumbnail = requireArguments().getString(KEY_THUMBNAIL),
                        gameId = requireArguments().getString(KEY_GAME_ID),
                        gameSlug = requireArguments().getString(KEY_GAME_SLUG),
                        gameName = requireArguments().getString(KEY_GAME_NAME),
                        totalDuration = totalDuration,
                        currentPosition = getCurrentPosition(),
                        qualityKeys = qualities.keys.toTypedArray(),
                        qualityNames = qualities.map { it.value.first }.toTypedArray(),
                        qualityUrls = qualities.mapNotNull { it.value.second }.toTypedArray(),
                        vodId = viewModel.currentVideoVodId ?: requireArguments().getString(KEY_VOD_ID),
                        videoUuid = requireArguments().getString(KEY_VIDEO_UUID),
                    ).show(childFragmentManager, null)
                }
            }, uiExecutor)
        }
    }

    override fun close() {
        super.close()
        UsagePing.clearPendingPlaybackError(KickLivePlayback.ENGINE_EXO_ONLY)
        clearFreezeFrame()
        if (videoType != STREAM || viewModel.quality == CHAT_ONLY_QUALITY || player?.isConnected != true) {
            savePosition()
        }
        DiagnosticLogger.logPause(
            callingContext = context,
            source = "Media3Fragment.close",
            reason = "Player closed",
            isUserInitiated = true,
            engine = "Media3",
            details = "channel=${arguments?.getString(KEY_CHANNEL_LOGIN)}",
        )
        player?.let { p ->
            p.pause()
            p.clearVideoSurface()
            p.sendCustomCommand(SessionCommand(PlaybackService.STOP_PLAYBACK, Bundle.EMPTY), Bundle.EMPTY)
        }
        playerListener?.let { player?.removeListener(it) }
        playerListener = null
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        context?.let { PlaybackService.stopService(it) }
    }

    private fun handOffToService(controller: MediaController) {
        // The service owns decoder recovery once the UI starts detaching video.
        val duration = (activity as? MainActivity)?.getSleepTimerTimeLeft() ?: 0L
        setServiceSleepTimer(controller, duration.coerceAtLeast(0L))
    }

    private fun setServiceSleepTimer(controller: MediaController, duration: Long) =
        controller.sendCustomCommand(
            SessionCommand(PlaybackService.SET_SLEEP_TIMER, bundleOf(PlaybackService.DURATION to duration)),
            Bundle.EMPTY,
        )

    override fun onStop() {
        earlyHandoff = false
        bindingOrNull?.bufferingIndicator?.removeCallbacks(showVodBuffering)
        vodRecovering = false
        super.onStop()
        if (shouldClosePlaybackAfterPipDismiss()) {
            close()
            (activity as? MainActivity)?.closePlayer()
            clearPipDismissState()
            return
        }
        if (viewModel.quality == CHAT_ONLY_QUALITY) {
            savePosition()
        }
        player?.let { player ->
            if (player.isConnected) {
                if (viewModel.quality != CHAT_ONLY_QUALITY) {
                    savePosition()
                }
                if (shouldContinuePlaybackInBackground()) {
                    if (isGenuinePip() && !isScreenLockedOrOff() &&
                        prefs.getBoolean(AppConstants.PLAYER_BACKGROUND_AUDIO_PIP_CLOSED, false)
                    ) {
                        player.sendCustomCommand(
                            SessionCommand(PlaybackService.SET_PIP_DISMISSED_BACKGROUND_AUDIO, Bundle.EMPTY),
                            Bundle.EMPTY,
                        )
                    }
                    handOffToService(player)
                    if (player.playWhenReady && viewModel.quality != AUDIO_ONLY_QUALITY) {
                        viewModel.restoreQuality = true
                        viewModel.previousQuality = viewModel.quality
                        viewModel.quality = AUDIO_ONLY_QUALITY
                        if (prefs.getBoolean(AppConstants.PLAYER_DISABLE_BACKGROUND_VIDEO, true)) {
                            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().apply {
                                setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, true)
                            }.build()
                        }
                    }
                } else {
                    viewModel.resume = player.playWhenReady
                    DiagnosticLogger.logPause(
                        callingContext = context,
                        source = "Media3Fragment.onStop",
                        reason = "shouldContinuePlaybackInBackground=false",
                        isUserInitiated = false,
                        engine = "Media3",
                        details = "resume=${viewModel.resume} locked=${isScreenLockedOrOff()} pip=${activity?.isInPictureInPictureMode} channel=${arguments?.getString(KEY_CHANNEL_LOGIN)}",
                    )
                    player.pause()
                    handOffToService(player)
                    if (viewModel.resume) {
                        lastBackgroundPauseAtMs = 0L
                        noteBackgroundPause()
                        DiagnosticLogger.i(
                            TAG,
                            "Media3 onStop paused shouldKeep=false resume=true locked=${isScreenLockedOrOff()} " +
                                "pip=${activity?.isInPictureInPictureMode}"
                        )
                    }
                }
                // Detach the video surface before the UI view's native window/Surface is destroyed by the system
                player.clearVideoSurface()
                binding.playerSurface.visibility = View.GONE
            }
        }
        binding.playerControls.root.removeCallbacks(updateProgressAction)
        playerListener?.let { player?.removeListener(it) }
        playerListener = null
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        surfaceHolderCallback?.let { binding.playerSurface.holder.removeCallback(it) }
        surfaceHolderCallback = null
        clearPipDismissState()
    }

    override fun onScreenOffWhileStopped() {
        if (!viewModel.resume || !isAdded) return
        // Late SCREEN_OFF after an "unlocked" pause decision: resume background
        // audio now that lock is confirmed. Mirror the keep-path transition so
        // onStart restores the previous quality correctly.
        if (viewModel.quality != AUDIO_ONLY_QUALITY) {
            viewModel.restoreQuality = true
            viewModel.previousQuality = viewModel.quality
            viewModel.quality = AUDIO_ONLY_QUALITY
        }
        try {
            DiagnosticLogger.i(
                TAG,
                "Media3 late screen-off resume pip=${activity?.isInPictureInPictureMode}"
            )
            val appContext = requireContext().applicationContext
            val future = MediaController.Builder(
                appContext,
                SessionToken(appContext, ComponentName(appContext, PlaybackService::class.java))
            ).buildAsync()
            screenOffResumeFuture?.let { val _ = runCatching { MediaController.releaseFuture(it) } }
            screenOffResumeFuture = future
            future.addListener({
                try {
                    if (screenOffResumeFuture !== future || future.isCancelled) return@addListener
                    val controller = future.get()
                    if (controller.currentMediaItem != null &&
                        controller.playbackState != Player.STATE_ENDED &&
                        controller.playbackState != Player.STATE_IDLE
                    ) {
                        if (prefs.getBoolean(AppConstants.PLAYER_DISABLE_BACKGROUND_VIDEO, true)) {
                            controller.trackSelectionParameters =
                                controller.trackSelectionParameters.buildUpon().apply {
                                    setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, true)
                                }.build()
                        }
                        controller.playWhenReady = true
                        val _ = runCatching { controller.prepare() }
                        viewModel.resume = false
                    }
                } catch (_: Exception) {
                } finally {
                    val _ = runCatching { MediaController.releaseFuture(future) }
                    if (screenOffResumeFuture === future) {
                        screenOffResumeFuture = null
                    }
                }
            }, ContextCompat.getMainExecutor(appContext))
        } catch (e: Exception) {
            DiagnosticLogger.w(TAG, "Media3 late screen-off resume failed: ${e.message}")
        }
    }

    override fun onDestroyView() {
        surfaceHolderCallback?.let { bindingOrNull?.playerSurface?.holder?.removeCallback(it) }
        surfaceHolderCallback = null
        super.onDestroyView()
        screenOffResumeFuture?.let { val _ = runCatching { MediaController.releaseFuture(it) } }
        screenOffResumeFuture = null
        player?.let {
            if (it.isConnected) {
                it.clearVideoSurface()
            }
        }
    }

    override fun onNetworkRestored() {
        if (isResumed) {
            if (videoType == STREAM) {
                restartPlayer()
            } else {
                player?.prepare()
            }
        }
    }

    override fun onNetworkLost() {
        if (videoType != STREAM && isResumed) {
            player?.stop()
        }
    }


    private fun clearVideoTrackOverrideIfNeeded(player: Player) {
        val params = player.trackSelectionParameters
        val hasVideoOverride = params.overrides.keys.any { it.type == androidx.media3.common.C.TRACK_TYPE_VIDEO }
        val isVideoDisabled = params.disabledTrackTypes.contains(androidx.media3.common.C.TRACK_TYPE_VIDEO)
        if (isVideoDisabled || hasVideoOverride) {
            player.trackSelectionParameters = params.buildUpon().apply {
                setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, false)
                clearOverridesOfType(androidx.media3.common.C.TRACK_TYPE_VIDEO)
            }.build()
        }
    }

    private fun resolveTargetVideoTrack(
        player: Player,
        qualityKey: String?,
    ): Pair<androidx.media3.common.TrackGroup, Int>? {
        if (qualityKey.isNullOrBlank() || player.currentTracks.isEmpty) return null
        val group = player.currentTracks.groups.find { it.type == androidx.media3.common.C.TRACK_TYPE_VIDEO }
            ?: return null
        if (group.mediaTrackGroup.length <= 0) return null
        val formats = (0 until group.mediaTrackGroup.length).mapNotNull { i ->
            val format = group.mediaTrackGroup.getFormat(i)
            if (format.roleFlags and androidx.media3.common.C.ROLE_FLAG_TRICK_PLAY != 0) return@mapNotNull null
            KickLivePlayback.VideoFormatCandidate(i, format.height, format.frameRate, format.bitrate)
        }
        val index = KickLivePlayback.selectBestVideoFormatIndex(qualityKey, formats) ?: return null
        return group.mediaTrackGroup to index
    }

    private fun needsVideoTrackOverride(player: Player, qualityKey: String?): Boolean {
        val (videoGroup, targetIndex) = resolveTargetVideoTrack(player, qualityKey) ?: return false
        val params = player.trackSelectionParameters
        val isDisabled = params.disabledTrackTypes.contains(androidx.media3.common.C.TRACK_TYPE_VIDEO)
        val existingIndices = params.overrides[videoGroup]?.trackIndices
        return KickLivePlayback.shouldApplyVideoTrackOverride(isDisabled, existingIndices, targetIndex)
    }

    companion object {
        private const val TAG = "Media3Fragment"
        fun newInstance(item: Stream): Media3Fragment {
            return Media3Fragment().apply {
                arguments = getStreamArguments(item)
            }
        }

        fun newInstance(item: Stream, resolvedUrl: String?, forceStandardLiveEngine: Boolean): Media3Fragment {
            return Media3Fragment().apply {
                arguments = getStreamArguments(item, resolvedUrl, forceStandardLiveEngine)
            }
        }

        fun newInstance(item: Video, offset: Long?, ignoreSavedPosition: Boolean): Media3Fragment {
            return Media3Fragment().apply {
                arguments = getVideoArguments(item, offset, ignoreSavedPosition)
            }
        }

        fun newInstance(item: Clip): Media3Fragment {
            return Media3Fragment().apply {
                arguments = getClipArguments(item)
            }
        }

        fun newInstance(item: OfflineVideo): Media3Fragment {
            return Media3Fragment().apply {
                arguments = getOfflineVideoArguments(item)
            }
        }
    }
}
