package com.xtrakick.app.ui.player

import android.app.Application
import android.os.Looper
import com.xtrakick.app.repository.KickRepository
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
import org.robolectric.Robolectric
import org.robolectric.util.ReflectionHelpers
import java.lang.reflect.Proxy
import java.time.Duration

@Config(application = Application::class)
@RunWith(RobolectricTestRunner::class)
class LiveRewindRecoveryTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After fun close() = scope.cancel()

    @Test fun ivsServiceReloadsAndSeeksWhileNoFragmentIsBound() {
        val service = Robolectric.buildService(IvsPlayerService::class.java).get()
        val loads = mutableListOf<String>()
        val seeks = mutableListOf<Long>()
        var state = com.amazonaws.ivs.player.Player.State.ENDED
        val player = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(com.amazonaws.ivs.player.Player::class.java)) { _, method, args ->
            when (method.name) {
                "getState" -> state
                "getPosition" -> 30_000L
                "getDuration" -> 60_000L
                "load" -> { loads += args[0].toString(); null }
                "seekTo" -> { seeks += args[0] as Long; null }
                else -> null
            }
        } as com.amazonaws.ivs.player.Player
        ReflectionHelpers.setField(service, "player", player)
        ReflectionHelpers.setField(service, "currentUrl", "https://example.com/old.m3u8")
        ReflectionHelpers.setField(service, "currentChannelLogin", "test")
        ReflectionHelpers.setField(service, "currentLivestreamId", "123")
        ReflectionHelpers.setField(service, "isLiveRewound", true)
        ReflectionHelpers.setField(service, "playbackRequested", true)
        ReflectionHelpers.setField(service, "liveRewindRecovery\$delegate", lazyOf(LiveRewindRecovery(scope) { _, _, _ ->
            KickRepository.LiveVodInfo("https://example.com/new.m3u8", isLive = true, durationMs = 60_000L)
        }))
        assertTrue(service.recoverLiveRewind())
        assertFalse(ReflectionHelpers.callInstanceMethod<Boolean>(service, "isDeadStreamCandidate"))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
        assertEquals(listOf("https://example.com/new.m3u8"), loads)
        state = com.amazonaws.ivs.player.Player.State.READY
        ReflectionHelpers.callInstanceMethod<Void>(service, "applyRecoverySeek")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(30_000L), seeks)
        ReflectionHelpers.setField(service, "isPaused", true)
        state = com.amazonaws.ivs.player.Player.State.ENDED
        assertFalse(service.recoverLiveRewind())
    }

    @Test fun media3ServiceReloadsTheRecordingWithoutAUiController() {
        val service = Robolectric.buildService(PlaybackService::class.java).get()
        service.okHttpClient = okhttp3.OkHttpClient()
        val loads = mutableListOf<Pair<String, Long>>()
        val item = androidx.media3.common.MediaItem.fromUri("https://example.com/old.m3u8")
        val player = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(androidx.media3.exoplayer.ExoPlayer::class.java)) { _, method, args ->
            when (method.name) {
                "getPlayWhenReady" -> true
                "getPlaybackState" -> androidx.media3.common.Player.STATE_ENDED
                "getCurrentPosition" -> 30_000L
                "getCurrentMediaItem" -> item
                "getMediaMetadata" -> androidx.media3.common.MediaMetadata.EMPTY
                "setMediaSource" -> {
                    val source = args[0] as androidx.media3.exoplayer.source.MediaSource
                    loads += source.mediaItem.localConfiguration!!.uri.toString() to args[1] as Long
                    null
                }
                else -> null
            }
        } as androidx.media3.exoplayer.ExoPlayer
        ReflectionHelpers.setField(service, "rewindChannelLogin", "test")
        ReflectionHelpers.setField(service, "currentVideoIdString", "123")
        ReflectionHelpers.setField(service, "liveRewindRecovery\$delegate", lazyOf(LiveRewindRecovery(scope) { _, _, _ ->
            KickRepository.LiveVodInfo("https://example.com/new.m3u8", isLive = true, durationMs = 60_000L)
        }))
        service.recoverLiveRewind(player)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
        assertEquals(listOf("https://example.com/new.m3u8" to 30_000L), loads)
    }

    @Test fun growingRecordingRetriesWithBackoffAndResumesOnceAtTheRecordedEdge() {
        var requests = 0
        val reloads = mutableListOf<Pair<String, Long>>()
        val recovery = LiveRewindRecovery(scope) { login, id, start ->
            assertEquals("test", login)
            assertEquals("123", id)
            assertEquals("start", start)
            requests++
            KickRepository.LiveVodInfo("refreshed", isLive = true, durationMs = if (requests == 1) 30_000L else 60_000L)
        }
        repeat(2) { recovery.start("test", "123", "start", 30_000L, { true }, { url, position -> reloads += url to position }) }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
        assertEquals(1, requests)
        assertTrue(reloads.isEmpty())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(8))
        assertEquals(1, requests)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(listOf("refreshed" to 30_000L), reloads)
    }

    @Test fun pauseAndCancellationPreventRequestsOrLateReloads() {
        var requested = true
        var requests = 0
        var reloads = 0
        val response = CompletableDeferred<KickRepository.LiveVodInfo?>()
        val recovery = LiveRewindRecovery(scope) { _, _, _ -> requests++; response.await() }
        recovery.start("test", "123", null, 30_000L, { requested }, { _, _ -> reloads++ })
        requested = false
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
        assertEquals(0, requests)
        requested = true
        recovery.start("test", "123", null, 30_000L, { requested }, { _, _ -> reloads++ })
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
        assertEquals(1, requests)
        recovery.cancel()
        response.complete(KickRepository.LiveVodInfo("old", isLive = true, durationMs = 60_000L))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, reloads)
    }

    @Test fun finishedRecordingStopsAndNetworkErrorsRetry() {
        var requests = 0
        var finished = false
        val recovery = LiveRewindRecovery(scope) { _, _, _ ->
            requests++
            if (requests == 1) throw java.io.IOException("offline")
            KickRepository.LiveVodInfo("finished", isLive = false, durationMs = 30_000L)
        }
        recovery.start("test", "123", null, 30_000L, { true }, { _, _ -> fail("No additional recording available") }, { finished = true })
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(12))
        assertTrue(finished)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(1))
        assertEquals(2, requests)
    }
}
