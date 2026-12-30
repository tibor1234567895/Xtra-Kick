package com.xtrakick.app.ui.multipov

import android.animation.ValueAnimator
import android.content.Context
import android.content.SharedPreferences
import android.graphics.SurfaceTexture
import android.media.audiofx.DynamicsProcessing
import android.net.Uri
import android.os.Build
import android.view.Surface
import android.view.TextureView
import android.view.animation.DecelerateInterpolator
import androidx.core.animation.doOnEnd
import androidx.core.content.edit
import androidx.annotation.OptIn
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.common.util.UnstableApi
import android.os.Handler
import android.os.Looper
import com.amazonaws.ivs.player.Player
import com.amazonaws.ivs.player.PlayerException
import com.amazonaws.ivs.player.Quality
import com.xtrakick.app.ui.player.KickLivePlayback
import com.xtrakick.app.ui.player.createVoiceCompressorDynamicsProcessing
import com.xtrakick.app.util.AppConstants as AppC
import com.xtrakick.app.util.DiagnosticLogger
import java.util.Collections
import java.util.IdentityHashMap

/**
 * IVS-native MultiPOV playback: one Amazon IVS player per slot.
 *
 * Differences vs. the solo player stack:
 * - Networking, buffers, and low-latency edge behavior are owned by the IVS SDK
 *   (low-latency mode on, auto quality) instead of hand-rolled Exo config.
 * - Thumbs quality caps become IVS auto-max-quality ceilings; focused stays auto.
 * - Any IVS playback error is treated as a possibly-stale URL and routed into
 *   the existing 403 re-resolve flow (2 tries, cooldown-aware in the ViewModel).
 * - DynamicsProcessing compressor applies to the focused slot's audio session,
 *   matching the solo player curve (+10dB postGain, multiband compression).
 */
@OptIn(UnstableApi::class)
class MultiPovIvsPlaybackController(
    private val context: Context,
    private val prefs: SharedPreferences,
    private val onLoadState: (key: String, state: MultiPovLoadState) -> Unit,
    private val onHttpError: (key: String, responseCode: Int, url: String?) -> Unit = { _, _, _ -> },
    private val onPlaybackStateChanged: () -> Unit = {},
) {
    private val players = linkedMapOf<String, Player>()
    private val playerListeners = linkedMapOf<String, Player.Listener>()
    /** TextureView so each tile clips correctly (SurfaceView bleeds across neighbors). */
    private val surfaces = linkedMapOf<String, TextureView>()
    private val aspectFrames = linkedMapOf<String, AspectRatioFrameLayout>()
    private val ivsSurfaces = linkedMapOf<String, Surface>()
    /** Which SurfaceTexture each handed-out Surface was built from. Retained
     * across tile reparents (reorder/layout/immersive) so playback never
     * blanks; only freed when the slot's player/view goes away for good. */
    private val surfaceTextures = linkedMapOf<String, SurfaceTexture>()
    /** SurfaceTextures whose release ownership transferred to this controller
     * when onSurfaceTextureDestroyed returned false during a tile reparent. */
    private val retainedSurfaceTextures: MutableSet<SurfaceTexture> =
        Collections.newSetFromMap(IdentityHashMap())
    /** Last TextureView that owned each tracked SurfaceTexture. */
    private val surfaceTextureHosts = IdentityHashMap<SurfaceTexture, TextureView>()
    /** Output was nulled while the Surface object itself is still reusable —
     * re-hand it on next attach. */
    private val surfaceNulled = mutableSetOf<String>()
    private val currentUrls = linkedMapOf<String, String>()
    /** Per-stream volume; only the focused tile is audible. */
    private val volumes = linkedMapOf<String, Float>()
    /** User-paused streams — not auto-resumed by ensurePlaying/resume helpers. */
    private val userPaused = mutableSetOf<String>()
    private var sessionPaused = false
    /** Slots that hit an error — not auto-resumed until retry. */
    private val errored = mutableSetOf<String>()
    /** Play requested and not paused (IVS has no playWhenReady flag). */
    private val playRequested = mutableSetOf<String>()
    /** Audio compressor preference per stream (flag only in IVS mode). */
    private val compressorEnabled = mutableMapOf<String, Boolean>()
    private var dynamicsProcessing: DynamicsProcessing? = null
    private var dynamicsProcessingAudioSessionId: Int? = null
    /** Quality for all streams (thumbs get capped, focused stays auto). */
    private var streamQuality: MultiPovQuality = MultiPovQuality.SOURCE
    /** Non-focused tiles capped to 480p when true. */
    private var bandwidthSaving: Boolean = false
    private var adaptiveMaxHeight: Int? = null
    private var focusedKey: String? = null
    private var focusAnimator: ValueAnimator? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingNudges = mutableMapOf<String, Quality>()
    private val nudgeSafetyRunnables = mutableMapOf<String, Runnable>()
    /** Last applied cap signature per slot — re-applying ceilings on every UI
     * render resets renditions and rebuffers healthy tiles. */
    private val appliedCapKeys = linkedMapOf<String, String>()
    private val defaultVolume: Float
        get() = (prefs.getInt(AppC.PLAYER_VOLUME, 100) / 100f).coerceIn(0f, 1f)

    fun getQualities(key: String?): Collection<Quality> = key?.let { players[it]?.qualities }.orEmpty()

    /**
     * Explicit user request to re-assert the ceiling on the focused tile: nudges
     * quality back up when ABR has dropped below it. Selecting the already-active
     * ceiling never reaches [setStreamQuality] (ViewModel state dedupe), so the
     * quality dialog invokes this directly.
     */
    fun bumpFocusedToCeiling() {
        val key = focusedKey ?: return
        val player = players[key] ?: return
        appliedCapKeys.remove(key)
        applyQualityCap(player, focused = true, key = key)
    }

    fun setStreamQuality(quality: MultiPovQuality) {
        if (streamQuality == quality) return
        streamQuality = quality
        appliedCapKeys.clear()
        reapplyAllQualityCaps()
    }

    fun setBandwidthSaving(enabled: Boolean) {
        if (bandwidthSaving == enabled) return
        bandwidthSaving = enabled
        appliedCapKeys.clear()
        reapplyAllQualityCaps()
    }

    fun setAdaptiveMaxHeight(maxHeight: Int?) {
        if (adaptiveMaxHeight == maxHeight) return
        adaptiveMaxHeight = maxHeight
        appliedCapKeys.clear()
        reapplyAllQualityCaps()
    }

    fun setFocus(key: String?, crossfade: Boolean = true) {
        val targetVol = key?.let { volumeFor(it) } ?: defaultVolume
        if (key == focusedKey) {
            key?.let { runIvsOp(it) { p -> p.setVolume(targetVol) } }
            syncDynamicsProcessing()
            return
        }
        val previous = focusedKey
        focusedKey = key
        previous?.let { previousKey ->
            if (previousKey in pendingNudges) appliedCapKeys.remove(previousKey)
            players[previousKey]?.let { applyQualityCap(it, focused = false, key = previousKey, allowNudge = false) }
        }
        key?.let { focused ->
            players[focused]?.let { applyQualityCap(it, focused = true, key = focused, allowNudge = false) }
        }
        // Don't seek on focus change — that re-buffers under multi-stream load.
        val shouldCrossfade = crossfade &&
            prefs.getBoolean(AppC.MULTIPOV_AUDIO_CROSSFADE, true) &&
            previous != null &&
            key != null &&
            players.containsKey(previous) &&
            players.containsKey(key)
        if (!shouldCrossfade) {
            focusAnimator?.cancel()
            players.forEach { (slotKey, player) ->
                val _ = runCatching { player.setVolume(if (slotKey == focusedKey) volumeFor(slotKey) else 0f) }
            }
            syncDynamicsProcessing()
            return
        }
        val fromPlayer = players[previous] ?: return
        val toPlayer = players[key] ?: return
        focusAnimator?.cancel()
        // Live volumes follow an invariant (focused = volumeFor, others = 0),
        // so animate from tracked values instead of reading the player.
        val startFrom = volumeFor(previous)
        val startTo = 0f
        focusAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 180L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                val _ = runCatching { fromPlayer.setVolume(startFrom * (1f - t)) }
                val _ = runCatching { toPlayer.setVolume(startTo + (targetVol - startTo) * t) }
            }
            doOnEnd {
                players.forEach { (slotKey, player) ->
                    val _ = runCatching { player.setVolume(if (slotKey == focusedKey) volumeFor(slotKey) else 0f) }
                }
                syncDynamicsProcessing()
            }
            start()
        }
    }

    fun attachSurface(key: String, textureView: TextureView, aspectFrame: AspectRatioFrameLayout? = null) {
        surfaces[key] = textureView
        if (!textureView.isAvailable) {
            surfaceTextures[key]?.let { retained ->
                if (!retained.isReleased && runCatching { textureView.setSurfaceTexture(retained) }.isSuccess) {
                    retainedSurfaceTextures.remove(retained)
                    surfaceTextureHosts[retained] = textureView
                }
            }
        }
        if (aspectFrame != null) {
            aspectFrames[key] = aspectFrame
            aspectFrame.setAspectRatio(16f / 9f)
        }
        // Re-arming is cheap; the texture-identity check inside makes repeats no-ops.
        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                attachTextureSurface(key, textureView)
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                val retain = surfaces[key] === textureView && surfaceTextures[key] === surface
                if (retain) {
                    retainedSurfaceTextures.add(surface)
                } else {
                    retainedSurfaceTextures.remove(surface)
                    surfaceTextureHosts.remove(surface)
                    detachTextureSurface(key)
                    if (surfaceTextures[key] === surface) {
                        surfaceTextures.remove(key)
                        ivsSurfaces.remove(key)?.let { val _ = runCatching { it.release() } }
                        surfaceNulled.remove(key)
                    }
                }
                // Retain on reparent (reorder / layout / immersive): the player
                // keeps decoding into the texture, so the tile never blanks.
                return !retain
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
        }
        if (textureView.isAvailable) {
            attachTextureSurface(key, textureView)
        }
    }

    fun detachSurface(key: String) {
        val previousView = surfaces.remove(key)
        detachTextureSurface(key)
        // Tile is gone for good: release retained textures we own, while leaving
        // live attached view textures for the framework to release on detach.
        ivsSurfaces.remove(key)?.let { val _ = runCatching { it.release() } }
        surfaceTextures.remove(key)?.let { texture ->
            releaseTextureIfOwned(texture, previousView)
        }
        surfaceNulled.remove(key)
        aspectFrames.remove(key)
    }

    fun ensurePlaying(key: String, url: String, focused: Boolean) {
        if (url.isBlank()) {
            onLoadState(key, MultiPovLoadState.Error("Missing playback URL"))
            return
        }
        val existing = players[key]
        if (existing != null) {
            if (currentUrls[key] == url) {
                if (focused) focusedKey = key
                if (focusAnimator?.isRunning != true) {
                    val _ = runCatching { existing.setVolume(if (focused) volumeFor(key) else 0f) }
                }
                applyQualityCap(existing, focused = focused, key = key)
                if (!sessionPaused && key !in errored && key !in userPaused) {
                    val _ = runCatching { existing.play() }
                    playRequested.add(key)
                }
                if (focused) {
                    syncDynamicsProcessing()
                }
                return
            }
            releasePlayer(key)
        }
        if (focused) focusedKey = key
        val initialBitrate = KickLivePlayback.resolveInitialBitrate(
            if (focused) streamQuality.prefValue else "480p"
        )
        try {
            val player = Player.Factory.create(context.applicationContext).apply {
                setLogLevel(Player.LogLevel.ERROR)
                setLiveLowLatencyEnabled(true)
                setRebufferToLive(false)
                if (initialBitrate > 0) {
                    setAutoInitialBitrate(initialBitrate)
                }
                val _ = runCatching { setVolume(if (focused) volumeFor(key) else 0f) }
            }
            players[key] = player
            currentUrls[key] = url
            errored.remove(key)
            val listener = createPlayerListener(key, player, url)
            player.addListener(listener)
            playerListeners[key] = listener
            // First apply seeds the signature (or waits for the ladder).
            applyQualityCap(player, focused = focused, key = key)
            surfaces[key]?.let { attachTextureSurface(key, it) }
            onLoadState(key, MultiPovLoadState.Loading)
            if (!sessionPaused && key !in userPaused) {
                val _ = runCatching { player.load(Uri.parse(url)) }
                val _ = runCatching { player.play() }
                playRequested.add(key)
            } else {
                val _ = runCatching { player.load(Uri.parse(url)) }
            }
        } catch (e: Exception) {
            onLoadState(key, MultiPovLoadState.Error(e.message ?: "Failed to start player"))
        }
    }

    internal fun createPlayerListener(key: String, player: Player, fallbackUrl: String): Player.Listener =
        object : Player.Listener() {
            override fun onCue(cue: com.amazonaws.ivs.player.Cue) = Unit

            override fun onStateChanged(state: Player.State) {
                if (players[key] !== player) return
                when (state) {
                    Player.State.BUFFERING -> onLoadState(key, MultiPovLoadState.Loading)
                    Player.State.READY,
                    Player.State.PLAYING,
                    -> {
                        // SDK resets output volume on (re)start — keep muted tiles muted.
                        onLoadState(key, MultiPovLoadState.Ready)
                        assertFocusVolume(key, player)
                        if (key == focusedKey) {
                            syncDynamicsProcessing()
                        }
                    }
                    Player.State.ENDED -> onLoadState(key, MultiPovLoadState.Offline)
                    Player.State.IDLE -> {
                        if (key !in errored && key in playRequested) {
                            onLoadState(key, MultiPovLoadState.Loading)
                        }
                    }
                }
                onPlaybackStateChanged()
            }

            override fun onDurationChanged(duration: Long) = Unit

            override fun onRebuffering() {
                if (players[key] !== player) return
                onLoadState(key, MultiPovLoadState.Loading)
            }

            override fun onError(exception: PlayerException) {
                if (players[key] !== player) return
                // Don't fight an actively playing picture over a transient SDK error.
                if (runCatching { player.state == Player.State.PLAYING }.getOrDefault(false)) return
                errored.add(key)
                playRequested.remove(key)
                // Never show raw SDK payloads (JSON blobs, signed URLs) on the tile.
                onLoadState(key, MultiPovLoadState.Error(friendlyErrorMessage(exception.errorMessage)))
                onPlaybackStateChanged()
                // Route into the existing stale-URL re-resolve flow (2 tries, cooldown).
                onHttpError(key, 403, currentUrls[key] ?: fallbackUrl)
            }

            override fun onSeekCompleted(position: Long) = Unit

            override fun onVideoSizeChanged(width: Int, height: Int) {
                if (players[key] !== player) return
                if (width > 0 && height > 0) {
                    aspectFrames[key]?.setAspectRatio(width.toFloat() / height.toFloat())
                }
            }

            override fun onQualityChanged(quality: Quality) {
                if (players[key] !== player) return
                val nudgeTarget = pendingNudges[key]
                if (nudgeTarget != null && (quality == nudgeTarget || quality.bitrate >= nudgeTarget.bitrate)) {
                    cancelQualityNudge(key)
                    resumeAutoQuality(player, focused = key == focusedKey, nudgeTarget)
                }
                // Ladder arrived after load — thumbs caps can now apply.
                applyQualityCap(player, focused = key == focusedKey, key = key)
                assertFocusVolume(key, player)
                if (key == focusedKey) {
                    syncDynamicsProcessing()
                }
            }
        }

    fun retry(key: String, url: String?, focused: Boolean) {
        if (url.isNullOrBlank()) {
            onLoadState(key, MultiPovLoadState.Error("Missing playback URL"))
            return
        }
        userPaused.remove(key)
        errored.remove(key)
        releasePlayer(key)
        surfaces[key]?.let { attachSurface(key, it, aspectFrames[key]) }
        ensurePlaying(key, url, focused)
    }

    fun isPlaying(key: String?): Boolean {
        if (key == null) return false
        val player = players[key] ?: return false
        if (sessionPaused || key in userPaused || key in errored) return false
        val state = runCatching { player.state }.getOrNull() ?: return false
        return state == Player.State.PLAYING ||
            ((state == Player.State.BUFFERING || state == Player.State.READY) && key in playRequested)
    }

    fun hasActivePlayback(): Boolean = players.keys.any { isPlaying(it) }

    fun detachSecondarySurfaces() {
        players.keys.forEach { key ->
            if (key != focusedKey) {
                detachTextureSurface(key)
            }
        }
    }

    fun togglePlayPause(key: String?): Boolean {
        if (key == null) return false
        val player = players[key] ?: return false
        if (sessionPaused) {
            setPaused(key, false)
            return true
        }
        return if (key in userPaused || key !in playRequested) {
            userPaused.remove(key)
            errored.remove(key)
            val _ = runCatching { player.play() }
            playRequested.add(key)
            true
        } else {
            userPaused.add(key)
            playRequested.remove(key)
            DiagnosticLogger.logPause(
                callingContext = context,
                source = "MultiPovIvsPlaybackController.togglePlayPause",
                reason = "MultiPOV slot pause key=$key",
                isUserInitiated = true,
                engine = "AmazonIVS",
            )
            val _ = runCatching { player.pause() }
            false
        }
    }

    fun setPaused(key: String?, paused: Boolean) {
        if (key == null) return
        val player = players[key] ?: return
        if (paused) {
            userPaused.add(key)
            playRequested.remove(key)
            DiagnosticLogger.logPause(
                callingContext = context,
                source = "MultiPovIvsPlaybackController.setPaused",
                reason = "MultiPOV setPaused key=$key",
                isUserInitiated = true,
                engine = "AmazonIVS",
            )
            val _ = runCatching { player.pause() }
        } else {
            userPaused.remove(key)
            errored.remove(key)
            if (sessionPaused) {
                sessionPaused = false
                resumeAll()
                return
            }
            val _ = runCatching { player.play() }
            playRequested.add(key)
        }
    }

    fun volumeFor(key: String): Float = volumes[key] ?: defaultVolume

    fun setVolume(key: String?, volume: Float) {
        if (key == null) return
        val v = volume.coerceIn(0f, 1f)
        volumes[key] = v
        if (key == focusedKey) {
            players[key]?.let { val _ = runCatching { it.setVolume(v) } }
        }
    }

    fun seekToLive(key: String?) {
        val player = key?.let { players[it] } ?: return
        val _ = runCatching {
            player.setRebufferToLive(true)
            val duration = player.duration
            if (duration > 0L) {
                player.seekTo(duration)
            } else {
                currentUrls[key]?.let { player.load(Uri.parse(it)) }
            }
            if (!sessionPaused && key !in userPaused) {
                player.play()
                playRequested.add(key)
            }
            errored.remove(key)
        }
    }

    fun getLiveOffsetMs(key: String?): Long? {
        val player = key?.let { players[it] } ?: return null
        val offset = runCatching { player.liveLatency }.getOrNull() ?: return null
        return if (offset > 0L) offset else null
    }

    fun isCompressorEnabled(key: String?): Boolean {
        if (key == null) return false
        return compressorEnabled[key]
            ?: prefs.getBoolean(AppC.PLAYER_AUDIO_COMPRESSOR, false)
    }

    fun toggleCompressor(key: String?): Boolean {
        if (key == null) return false
        val next = !isCompressorEnabled(key)
        compressorEnabled[key] = next
        // Keep global pref in sync with the focused stream's choice (matches solo player).
        if (key == focusedKey) {
            prefs.edit { putBoolean(AppC.PLAYER_AUDIO_COMPRESSOR, next) }
            syncDynamicsProcessing()
        }
        return next
    }

    private fun syncDynamicsProcessing() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val key = focusedKey
        val enabled = if (key != null) isCompressorEnabled(key) else prefs.getBoolean(AppC.PLAYER_AUDIO_COMPRESSOR, false)
        if (!enabled) {
            dynamicsProcessing?.enabled = false
            return
        }
        val audioSessionId = key?.let { players[it]?.audioSessionId }?.takeIf { it > 0 } ?: return
        if (dynamicsProcessingAudioSessionId != audioSessionId || dynamicsProcessing == null) {
            reinitializeDynamicsProcessing(audioSessionId)
        } else if (dynamicsProcessing?.enabled != true) {
            dynamicsProcessing?.enabled = true
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.P)
    private fun reinitializeDynamicsProcessing(audioSessionId: Int) {
        releaseDynamicsProcessing()
        createVoiceCompressorDynamicsProcessing(audioSessionId, "MultiPovIvs")?.let { instance ->
            dynamicsProcessing = instance
            dynamicsProcessingAudioSessionId = audioSessionId
        }
    }

    private fun releaseDynamicsProcessing() {
        val _ = runCatching { dynamicsProcessing?.release() }
        dynamicsProcessing = null
        dynamicsProcessingAudioSessionId = null
    }

    fun pauseSecondaries() {
        DiagnosticLogger.logPause(
            callingContext = context,
            source = "MultiPovIvsPlaybackController.pauseSecondaries",
            reason = "Pause non-focused secondary streams",
            isUserInitiated = true,
            engine = "AmazonIVS",
        )
        players.forEach { (key, player) ->
            if (key != focusedKey) {
                playRequested.remove(key)
                val _ = runCatching { player.pause() }
            }
        }
    }

    fun resumeSecondaries() {
        if (sessionPaused) return
        players.forEach { (key, player) ->
            if (key != focusedKey && key !in errored && key !in userPaused) {
                val _ = runCatching { player.play() }
                playRequested.add(key)
            }
        }
    }

    fun pauseAll(userInitiated: Boolean = false) {
        if (userInitiated) sessionPaused = true
        DiagnosticLogger.logPause(
            callingContext = context,
            source = "MultiPovIvsPlaybackController.pauseAll",
            reason = "Pause all MultiPOV streams",
            isUserInitiated = userInitiated,
            engine = "AmazonIVS",
        )
        playRequested.clear()
        players.values.forEach { val _ = runCatching { it.pause() } }
    }

    fun resumeAll() {
        if (sessionPaused) return
        players.forEach { (key, player) ->
            if (key !in errored && key !in userPaused) {
                val _ = runCatching { player.play() }
                playRequested.add(key)
            }
        }
    }

    fun releasePlayer(key: String) {
        playerListeners.remove(key)
        detachTextureSurface(key)
        surfaceNulled.remove(key)
        players.remove(key)?.let { player ->
            val _ = runCatching { player.setSurface(null) }
            // Release off the main thread; IVS release can block briefly.
            Thread({ val _ = runCatching { player.release() } }, "MultiPovIvsRelease").start()
        }
        ivsSurfaces.remove(key)?.let { val _ = runCatching { it.release() } }
        surfaceTextures.remove(key)?.let { texture ->
            releaseTextureIfOwned(texture, surfaces[key])
        }
        currentUrls.remove(key)
        playRequested.remove(key)
        appliedCapKeys.remove(key)
        cancelQualityNudge(key)
        // Keep volumes / pause / compressor prefs for the slot if re-added later this session.
        if (focusedKey == key) {
            releaseDynamicsProcessing()
            focusedKey = null
        }
        reapplyAllQualityCaps()
    }

    fun releaseAll() {
        releaseDynamicsProcessing()
        focusAnimator?.cancel()
        focusAnimator = null
        nudgeSafetyRunnables.values.forEach { mainHandler.removeCallbacks(it) }
        nudgeSafetyRunnables.clear()
        pendingNudges.clear()
        players.keys.toList().forEach { releasePlayer(it) }
        playerListeners.clear()
        surfaces.clear()
        aspectFrames.clear()
        ivsSurfaces.values.forEach { val _ = runCatching { it.release() } }
        ivsSurfaces.clear()
        surfaceTextures.values.forEach { releaseTextureIfOwned(it, null) }
        surfaceTextures.clear()
        retainedSurfaceTextures.forEach { val _ = runCatching { it.release() } }
        retainedSurfaceTextures.clear()
        surfaceTextureHosts.clear()
        surfaceNulled.clear()
        currentUrls.clear()
        playRequested.clear()
        appliedCapKeys.clear()
        volumes.clear()
        userPaused.clear()
        sessionPaused = false
        errored.clear()
        compressorEnabled.clear()
        focusedKey = null
    }

    private fun runIvsOp(key: String, block: (Player) -> Unit) {
        try {
            players[key]?.let(block)
        } catch (_: Exception) {
        }
    }

    /** Focus invariant: focused tile at its volume, everything else silent.
     * Re-asserted on player events because the SDK resets volume on
     * (re)starts and rendition switches. */
    private fun assertFocusVolume(key: String, player: Player) {
        // Don't fight an in-flight crossfade — its doOnEnd re-asserts for all.
        if (focusAnimator?.isRunning == true) return
        val _ = runCatching { player.setVolume(if (key == focusedKey) volumeFor(key) else 0f) }
    }

    /**
     * Tile-safe error text: the SDK sometimes embeds JSON payloads and signed
     * URLs in its message. Show a short human line, never the raw blob.
     */
    private fun friendlyErrorMessage(raw: String): String {
        val trimmed = raw.trimStart()
        if (raw.contains("invalid_playsegments")) return "Stream unavailable right now"
        if (trimmed.startsWith("[{") || trimmed.startsWith("{")) return "Couldn't load this stream"
        val firstLine = raw.lineSequence().firstOrNull().orEmpty()
        // Strip embedded URLs (signed tokens must never reach the screen).
        val withoutUrls = firstLine.replace(Regex("https?://\\S+|/api/\\S+"), "").trim()
        return withoutUrls.take(120).ifBlank { "Couldn't load this stream" }
    }

    internal fun reattachNulledSurface(key: String, player: Player) {
        if (surfaceNulled.remove(key)) {
            ivsSurfaces[key]?.let { surface -> val _ = runCatching { player.setSurface(surface) } }
        }
    }

    private fun releaseTextureIfOwned(texture: SurfaceTexture, fallbackView: TextureView?) {
        val owned = retainedSurfaceTextures.remove(texture)
        val host = surfaceTextureHosts.remove(texture) ?: fallbackView
        if (owned || host == null || !host.isAttachedToWindow) {
            val _ = runCatching { texture.release() }
        }
    }

    private fun attachTextureSurface(key: String, textureView: TextureView) {
        val player = players[key] ?: return
        val surfaceTexture = textureView.surfaceTexture ?: return
        val retained = surfaceTextures[key]
        if (retained != null && retained !== surfaceTexture) {
            // Reparent re-attach: the retained texture is still live — swap it
            // back over the empty framework-created one.
            if (!retained.isReleased && runCatching { textureView.setSurfaceTexture(retained) }.isSuccess) {
                retainedSurfaceTextures.remove(retained)
                surfaceTextureHosts[retained] = textureView
                val _ = runCatching { surfaceTexture.release() }
                reattachNulledSurface(key, player)
                return
            }
            // Swap refused or texture already released: clean up if we still own it before wiring the fresh one.
            releaseTextureIfOwned(retained, null)
        }
        if (ivsSurfaces.containsKey(key) && surfaceTextures[key] === surfaceTexture) {
            surfaceTextureHosts[surfaceTexture] = textureView
            reattachNulledSurface(key, player)
            return
        }
        detachTextureSurface(key)
        // Superseded by a new texture: drop the old Surface object outright.
        ivsSurfaces.remove(key)?.let { val _ = runCatching { it.release() } }
        surfaceTextures.remove(key)?.let { previous ->
            if (previous !== retained && previous !== surfaceTexture) {
                releaseTextureIfOwned(previous, null)
            }
        }
        surfaceNulled.remove(key)
        try {
            val surface = Surface(surfaceTexture)
            ivsSurfaces[key] = surface
            surfaceTextures[key] = surfaceTexture
            surfaceTextureHosts[surfaceTexture] = textureView
            player.setSurface(surface)
        } catch (_: Exception) {
        }
    }

    private fun detachTextureSurface(key: String) {
        players[key]?.let { player ->
            val _ = runCatching { player.setSurface(null) }
        }
        // Keep the Surface object: it may still be reusable. Superseded/released
        // entries are dropped by the swap path, detachSurface and releasePlayer.
        if (ivsSurfaces.containsKey(key)) surfaceNulled.add(key)
    }

    private fun reapplyAllQualityCaps() {
        players.forEach { (key, player) ->
            applyQualityCap(player, focused = key == focusedKey, key = key)
        }
    }

    private fun cancelQualityNudge(key: String) {
        nudgeSafetyRunnables.remove(key)?.let { mainHandler.removeCallbacks(it) }
        pendingNudges.remove(key)
    }

    /** Resume auto quality, capped at [target] only when the slot has a ceiling. */
    private fun resumeAutoQuality(player: Player, focused: Boolean, target: Quality) {
        val _ = runCatching {
            player.setAutoQualityMode(true)
            player.setAutoMaxQuality(if (capHeightForSlot(focused = focused) == null) null else target)
        }
    }

    private fun nudgeQualityToTarget(key: String, player: Player, targetQuality: Quality) {
        cancelQualityNudge(key)
        pendingNudges[key] = targetQuality
        val _ = runCatching { player.setQuality(targetQuality) }
        val runnable = Runnable {
            nudgeSafetyRunnables.remove(key)
            if (pendingNudges.remove(key) == targetQuality && players[key] === player) {
                resumeAutoQuality(player, focused = key == focusedKey, targetQuality)
            }
        }
        nudgeSafetyRunnables[key] = runnable
        mainHandler.postDelayed(runnable, 5000L)
    }

    private fun applyQualityCap(player: Player, focused: Boolean, key: String? = null, allowNudge: Boolean = true) {
        val capHeight = capHeightForSlot(focused = focused)
        val ladder = runCatching { player.qualities }.getOrNull().orEmpty()
        if (ladder.isEmpty()) return // applied later from onQualityChanged

        val targetQuality = if (capHeight == null) {
            ladder.maxWithOrNull(compareBy({ it.height }, { it.bitrate }))
        } else {
            ladder.filter { it.height in 1..capHeight }
                .maxWithOrNull(compareBy({ it.height }, { it.bitrate }))
                ?: ladder.minWithOrNull(compareBy({ it.height }, { it.bitrate }))
        } ?: return

        if (key != null) {
            val signature = "cap|$capHeight|${targetQuality.height}|${targetQuality.bitrate}"
            if (appliedCapKeys[key] == signature) return
            appliedCapKeys[key] = signature
        }

        val currentQuality = player.quality
        val isDownscaled = currentQuality.height < targetQuality.height ||
            (currentQuality.height == targetQuality.height && currentQuality.bitrate < targetQuality.bitrate)

        val shouldNudge = allowNudge && focused && isDownscaled
        if (key != null && shouldNudge) {
            nudgeQualityToTarget(key, player, targetQuality)
        } else {
            if (key != null) cancelQualityNudge(key)
            resumeAutoQuality(player, focused = focused, targetQuality)
        }
    }

    /**
     * Default: [streamQuality] ceiling for every tile.
     * Bandwidth saving: non-focused capped to 480p; focused keeps [streamQuality].
     * Optional thermal/cellular adaptive cap still applies as a ceiling.
     */
    private fun capHeightForSlot(focused: Boolean): Int? {
        val selected = streamQuality.maxHeight
        val height = if (bandwidthSaving && !focused) minOf(selected ?: 480, 480) else selected
        val adaptive = adaptiveMaxHeight
        return when {
            height == null -> adaptive
            adaptive == null -> height
            else -> minOf(height, adaptive)
        }
    }
}
