package com.xtrakick.app.ui.player

import android.app.Application
import android.net.Uri
import android.os.Looper
import android.util.Base64
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo
import java.io.IOException
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(UnstableApi::class)
@Config(application = Application::class)
@RunWith(RobolectricTestRunner::class)
class VodPlaybackRecoveryTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val main = shadowOf(Looper.getMainLooper())
    private val reloads = mutableListOf<String>()
    private val master = "https://web.kick.com/api/v1/stream/manifest.m3u8"
    private fun signed(expiry: Long): String {
        val payload = Base64.encodeToString("""{"exp":$expiry}""".toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        return "$master?init=header.$payload.signature"
    }

    @After fun close() = scope.cancel()

    @Test fun onlyKnownExpiredOrExpiringUrlsNeedRefresh() {
        assertFalse(isVodUrlStale(master))
        assertFalse(isVodUrlStale("$master?init=bad.token.value"))
        assertFalse(isVodUrlStale(signed(1016), 1000))
        assertTrue(isVodUrlStale(signed(1015), 1000))
        assertTrue(isVodUrlStale(signed(900).replace("init=", "token="), 1000))
    }

    @Test fun forbiddenBypassesBackoffButOtherFailuresKeepMedia3Policy() {
        val spec = DataSpec(Uri.parse(master))
        fun error(code: Int, dataType: Int = C.DATA_TYPE_MANIFEST, count: Int = 1) = LoadErrorInfo(
            LoadEventInfo.Builder(1L, spec, 0L).build(), MediaLoadData(dataType),
            IOException(HttpDataSource.InvalidResponseCodeException(code, "error", null, emptyMap(), spec, byteArrayOf())), count,
        )
        val policy = VodLoadErrorHandlingPolicy()
        assertEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(error(403)))
        assertEquals(0L, policy.getRetryDelayMsFor(error(403, C.DATA_TYPE_MEDIA)))
        assertEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(error(403, C.DATA_TYPE_MEDIA, 2)))
        assertEquals(DefaultLoadErrorHandlingPolicy().getRetryDelayMsFor(error(500)), policy.getRetryDelayMsFor(error(500)))
    }

    @Test fun resumeKeepsBufferedPlaybackAndSharesRefreshWithForbidden() {
        val pending = CompletableDeferred<String>()
        var requests = 0
        val recovery = VodPlaybackRecovery(scope, { requests++; pending.await() }, reloads::add)
        recovery.onResume(master)
        recovery.onResume(signed(4_000_000_000))
        main.idle()
        assertEquals(0, requests)
        recovery.onResume(signed(1))
        main.idle()
        assertEquals(1, requests)
        assertFalse(recovery.recovering)
        assertTrue(recovery.recover(signed(1)))
        assertTrue(recovery.recover(signed(1)))
        assertTrue(recovery.recovering)
        assertTrue(reloads.isEmpty())
        pending.complete(master)
        main.idle()
        assertEquals(listOf(master), reloads)
        assertEquals(1, requests)
        assertFalse(recovery.recovering)
        assertFalse(recovery.recover(master))
    }

    @Test fun completedWarmupIsReusedWithoutInterruptingThePlayer() {
        var requests = 0
        val recovery = VodPlaybackRecovery(scope, { requests++; master }, reloads::add)
        recovery.onResume(signed(1))
        main.idle()
        recovery.onResume(signed(1))
        main.idle()
        assertTrue(reloads.isEmpty())
        recovery.recover(signed(1))
        main.idle()
        assertEquals(listOf(master), reloads)
        assertEquals(1, requests)
    }

    @Test fun failedLookupRetriesMasterOnlyOnceUntilStablePlayback() {
        val recovery = VodPlaybackRecovery(scope, { throw IOException() }, reloads::add)
        assertTrue(recovery.recover(master))
        main.idle()
        assertFalse(recovery.recover(master))
        recovery.onPlayingChanged(true)
        main.idleFor(Duration.ofSeconds(2))
        recovery.onPlayingChanged(false)
        main.idleFor(Duration.ofMinutes(1))
        assertFalse(recovery.recover(master))
        recovery.onPlayingChanged(true)
        main.idleFor(Duration.ofSeconds(30))
        assertTrue(recovery.recover(master))
        main.idle()
        assertEquals(listOf(master, master), reloads)
    }

    @Test fun manualRetryAfterFailedRefreshGetsOneFreshUrlWithoutRearmingAutomaticRetries() {
        var requests = 0
        val expired = signed(1)
        val recovery = VodPlaybackRecovery(scope, {
            if (++requests == 1) throw IOException()
            master
        }, reloads::add)
        assertTrue(recovery.recover(expired))
        main.idle()
        assertEquals(listOf(expired), reloads)
        assertFalse(recovery.recover(expired))

        assertTrue(recovery.recover(expired, userInitiated = true))
        assertTrue(recovery.recover(expired, userInitiated = true))
        main.idle()
        assertEquals(2, requests)
        assertEquals(listOf(expired, master), reloads)
        assertFalse(recovery.recover(master))
    }

    @Test fun leavingRecordingCancelsPendingReload() {
        val pending = CompletableDeferred<String>()
        val recovery = VodPlaybackRecovery(scope, { pending.await() }, reloads::add)
        recovery.recover(master)
        main.idle()
        recovery.cancel()
        pending.complete("another")
        main.idle()
        assertTrue(reloads.isEmpty())
    }
}
