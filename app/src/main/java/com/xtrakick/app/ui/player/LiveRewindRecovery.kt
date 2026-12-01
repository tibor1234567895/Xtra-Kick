package com.xtrakick.app.ui.player

import com.xtrakick.app.repository.KickRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal class LiveRewindRecovery(
    private val scope: CoroutineScope,
    private val loadRecording: suspend (String, String?, String?) -> KickRepository.LiveVodInfo?,
) {
    private var job: Job? = null

    fun start(
        channelLogin: String,
        livestreamId: String?,
        startedAt: String?,
        positionMs: Long,
        shouldRecover: () -> Boolean,
        reload: (String, Long) -> Unit,
        onFinished: () -> Unit = {},
    ) {
        if (job?.isActive == true || positionMs <= 0L) return
        job = scope.launch {
            var pollDelayMs = 3_000L
            while (shouldRecover()) {
                delay(pollDelayMs)
                if (!shouldRecover()) return@launch
                val info = try {
                    loadRecording(channelLogin, livestreamId, startedAt)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    null
                }
                if (!shouldRecover()) return@launch
                if (info?.durationMs != null && info.durationMs > positionMs + 250L) {
                    reload(info.url, positionMs)
                    return@launch
                }
                if (info != null && !info.isLive) {
                    onFinished()
                    return@launch
                }
                pollDelayMs = (pollDelayMs * 3L).coerceAtMost(30_000L)
            }
        }
    }

    fun cancel() {
        job?.cancel()
        job = null
    }
}
