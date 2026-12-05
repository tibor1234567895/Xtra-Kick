package com.xtrakick.app.ui.player

import com.xtrakick.app.repository.KickRepository
import com.xtrakick.app.repository.KickRewardsRepository
import com.xtrakick.app.util.chat.KickViewerWatchWebSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import javax.net.ssl.X509TrustManager

interface MultiPovWatchSession {
    fun setMetadata(channelId: String?, livestreamId: String?, channelLogin: String?)
    fun setPollRewards(enabled: Boolean)
    fun onRewardsToggle(enabled: Boolean)
    fun stopAndRelease()
}

/**
 * Single owner for viewer watch presence. Both player engines delegate here
 * so timings, messages and ID resolution stay identical.
 */
class KickViewerWatchOwner(
    private val kickRepository: KickRepository,
    private val trustManager: X509TrustManager?,
    private val debugLogging: Boolean = false,
    private val isRewardsEnabled: () -> Boolean,
    private val isPlaying: () -> Boolean,
    private val rewardsRepository: KickRewardsRepository? = null,
    pollRewards: Boolean = true,
) : MultiPovWatchSession {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var watch: KickViewerWatchWebSocket? = null
    private var job: Job? = null
    private var stopJob: Job? = null
    private var channelId: String? = null
    private var livestreamId: String? = null
    private var channelLogin: String? = null
    @Volatile
    private var pollRewardsEnabled: Boolean = pollRewards
    @Volatile
    private var releasing = false

    override fun setMetadata(channelId: String?, livestreamId: String?, channelLogin: String?) {
        val nextChannelId = channelId?.takeIf { it.isNotBlank() }
        val nextLivestreamId = livestreamId?.takeIf { it.isNotBlank() }
        val nextChannelLogin = channelLogin?.takeIf { it.isNotBlank() }
        if (this.channelId == nextChannelId && this.livestreamId == nextLivestreamId && this.channelLogin == nextChannelLogin) {
            if (isPlaying()) startIfNeeded()
            return
        }
        stop()
        this.channelId = nextChannelId
        this.livestreamId = nextLivestreamId
        this.channelLogin = nextChannelLogin
        if (isPlaying()) {
            startIfNeeded()
        }
    }

    fun clearMetadata() {
        stop()
        channelId = null
        livestreamId = null
        channelLogin = null
    }

    fun startIfNeeded() {
        val cid = channelId?.takeIf { it.isNotBlank() }
        val lid = livestreamId?.takeIf { it.isNotBlank() }
        val login = channelLogin?.takeIf { it.isNotBlank() }
        if (cid == null && lid == null && login == null) return
        if (!isRewardsEnabled()) return
        if (job?.isActive == true) return
        watch = KickViewerWatchWebSocket(
            kickRepository = kickRepository,
            channelId = cid,
            livestreamId = lid,
            channelLogin = login,
            trustManager = trustManager,
            debugLogging = debugLogging,
            rewardsRepository = rewardsRepository,
            pollRewards = pollRewardsEnabled,
        ).also { job = it.start(scope) }
    }

    override fun setPollRewards(enabled: Boolean) {
        pollRewardsEnabled = enabled
        watch?.setRewardsPollingEnabled(enabled)
    }

    fun stop() {
        val w = watch ?: run {
            job?.cancel()
            job = null
            return
        }
        watch = null
        job = null
        val prevStop = stopJob
        stopJob = scope.launch {
            prevStop?.join()
            w.stop()
        }
    }

    override fun onRewardsToggle(enabled: Boolean) {
        if (enabled) {
            if (isPlaying()) startIfNeeded()
        } else {
            stop()
        }
    }

    fun release() {
        job?.cancel()
        job = null
        stopJob = null
        watch = null
        scope.cancel()
    }

    override fun stopAndRelease() {
        if (releasing) return
        releasing = true
        val w = watch
        val pendingStop = stopJob
        watch = null
        job = null
        stopJob = null
        if (w == null && pendingStop?.isActive != true) {
            scope.cancel()
            return
        }
        scope.launch {
            try {
                pendingStop?.join()
                w?.stop()
            } finally {
                scope.cancel()
            }
        }
    }
}
