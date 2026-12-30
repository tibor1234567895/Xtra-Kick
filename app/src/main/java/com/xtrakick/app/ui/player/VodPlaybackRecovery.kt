package com.xtrakick.app.ui.player

import android.net.Uri
import android.util.Base64
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import org.json.JSONObject

@OptIn(UnstableApi::class)
internal class VodLoadErrorHandlingPolicy : DefaultLoadErrorHandlingPolicy() {
    private fun firstSegmentFailure(info: LoadErrorHandlingPolicy.LoadErrorInfo) =
        info.mediaLoadData.dataType == C.DATA_TYPE_MEDIA && info.errorCount == 1

    private fun isRecoverableVodHttpError(info: LoadErrorHandlingPolicy.LoadErrorInfo): Boolean {
        val code = Media3ErrorUtils.httpResponseCode(info.exception)
        return code == 403 || code == 404
    }

    override fun getFallbackSelectionFor(
        fallbackOptions: LoadErrorHandlingPolicy.FallbackOptions,
        loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo,
    ): LoadErrorHandlingPolicy.FallbackSelection? {
        if (firstSegmentFailure(loadErrorInfo) && isRecoverableVodHttpError(loadErrorInfo)) return null
        return super.getFallbackSelectionFor(fallbackOptions, loadErrorInfo)
    }

    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        if (!isRecoverableVodHttpError(loadErrorInfo)) return super.getRetryDelayMsFor(loadErrorInfo)
        return if (firstSegmentFailure(loadErrorInfo)) 0L else C.TIME_UNSET
    }
}

internal fun isVodUrlStale(url: String, nowSeconds: Long = System.currentTimeMillis() / 1000): Boolean {
    val uri = Uri.parse(url)
    if (!uri.isHierarchical) return false
    val token = uri.getQueryParameter("init") ?: uri.getQueryParameter("token") ?: return false
    val payload = token.substringAfter('.', "").substringBefore('.', "")
    if (payload.isEmpty() || payload.length > 16_384) return false
    // The unverified expiry is only a scheduling hint. Kick still authorizes each request.
    val expiry = runCatching {
        JSONObject(String(Base64.decode(payload, Base64.URL_SAFE), Charsets.UTF_8)).getLong("exp")
    }.getOrNull() ?: return false
    return expiry in 1..(nowSeconds + 15)
}

/** One instance per recording. A resume can warm the next URL without interrupting buffered playback. */
internal class VodPlaybackRecovery(
    private val scope: CoroutineScope,
    private val resolve: suspend () -> String?,
    private val reload: (String) -> Unit,
    private val onGiveUp: () -> Unit = {},
) {
    private var request: Job? = null
    private var retryReset: Job? = null
    private var cachedUrl: String? = null
    private var retried = false
    private var reopenOnFailure = true
    var recovering = false
        private set

    fun onResume(url: String) {
        if (request?.isActive == true || !isVodUrlStale(url)) return
        val cached = cachedUrl
        if (cached == null || isVodUrlStale(cached)) refresh(url)
    }

    fun recover(
        url: String,
        userInitiated: Boolean = false,
        reopenOriginalOnFailure: Boolean = true,
    ): Boolean {
        if (recovering) return true
        if (retried && !userInitiated) return false
        retried = true
        recovering = true
        reopenOnFailure = reopenOriginalOnFailure
        refresh(url)
        return true
    }

    private fun refresh(url: String) {
        if (request?.isActive == true) return
        request = scope.launch {
            // Let Media3 finish dispatching the error and enter IDLE before changing the source.
            yield()
            val fresh = cachedUrl?.takeIf { recovering && !isVodUrlStale(it) } ?: try {
                resolve()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                null
            }
            ensureActive()
            if (recovering) {
                recovering = false
                cachedUrl = null
                // Reopen original URL on transient 403s, but stop and notify caller on terminal 404s when refresh yields null.
                val target = fresh ?: url.takeIf { reopenOnFailure }
                if (target != null) {
                    reload(target)
                } else {
                    onGiveUp()
                }
            } else {
                cachedUrl = fresh
            }
        }
    }

    fun onPlayingChanged(playing: Boolean) {
        retryReset?.cancel()
        if (playing && retried) {
            retryReset = scope.launch {
                delay(30_000L)
                retried = false
            }
        }
    }

    fun cancel() {
        request?.cancel()
        retryReset?.cancel()
    }
}
