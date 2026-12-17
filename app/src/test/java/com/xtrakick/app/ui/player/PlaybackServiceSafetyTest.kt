package com.xtrakick.app.ui.player

import android.app.Application
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionCommands
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.room.Room
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.xtrakick.app.db.AppDatabase
import com.xtrakick.app.repository.AuthRepository
import com.xtrakick.app.repository.KickOfficialApiClient
import com.xtrakick.app.repository.KickRepository
import com.xtrakick.app.repository.KickRewardsRepository
import com.xtrakick.app.repository.PlayerRepository
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.UsagePing
import com.xtrakick.app.util.prefs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.util.ReflectionHelpers
import java.time.Duration
import java.util.concurrent.Executors

@OptIn(UnstableApi::class)
@Config(application = Application::class)
@RunWith(RobolectricTestRunner::class)
class PlaybackServiceSafetyTest {
    @Test fun vodForbiddenErrorsCountOnlyWhenRecoveryFails() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.prefs()
        val engine = KickLivePlayback.ENGINE_EXO_ONLY
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val capabilities = ShadowNetworkCapabilities.newInstance()
        Shadows.shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        Shadows.shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        Shadows.shadowOf(connectivity).setNetworkCapabilities(connectivity.activeNetwork, capabilities)
        assertTrue(UsagePing.isNetworkAvailable(context))
        val looper = Shadows.shadowOf(Looper.getMainLooper())
        fun error(code: Int) = PlaybackException(
            "HTTP $code",
            HttpDataSource.InvalidResponseCodeException(
                code, "Rejected", null, emptyMap(),
                DataSpec(Uri.parse("https://stream.kick.com/vod/master.m3u8")), byteArrayOf(),
            ),
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
        )
        try {
            for (id in listOf("142429626", "01a214cb-42f8-75cd-b00f-f083ea893dfd")) {
                prefs.edit().clear().commit()
                UsagePing.resetInteractionForTests()
                UsagePing.notePlaybackEnded(engine)
                val service = Robolectric.buildService(PlaybackService::class.java).get()
                ReflectionHelpers.setField(service, "currentVideoIdString", id)
                ReflectionHelpers.setField(service, "playbackUsageId", "vod:$id")

                service.trackPlaybackError(error(403))
                looper.idleFor(Duration.ofSeconds(5))
                UsagePing.notePlaybackStarted(context, engine, "vod:$id")
                looper.idleFor(Duration.ofSeconds(11))
                assertEquals(0, prefs.getInt(AppConstants.USAGE_PLAYBACK_ERRORS_UNREPORTED, 0))

                service.trackPlaybackError(error(403))
                looper.idleFor(Duration.ofSeconds(11))
                assertEquals(1, prefs.getInt(AppConstants.USAGE_PLAYBACK_ERRORS_UNREPORTED_EXO, 0))

                service.trackPlaybackError(error(403))
                service.trackPlaybackError(error(404))
                looper.idleFor(Duration.ofSeconds(11))
                assertEquals(1, prefs.getInt(AppConstants.USAGE_PLAYBACK_ERRORS_UNREPORTED, 0))

                ReflectionHelpers.setField(service, "background", true)
                ReflectionHelpers.setField(service, "backgroundPrepareRetryCount", Int.MAX_VALUE)
                service.trackPlaybackError(error(403))
                assertEquals(2, prefs.getInt(AppConstants.USAGE_PLAYBACK_ERRORS_UNREPORTED, 0))
                looper.idleFor(Duration.ofSeconds(11))
                assertEquals(2, prefs.getInt(AppConstants.USAGE_PLAYBACK_ERRORS_UNREPORTED_EXO, 0))
            }
        } finally {
            UsagePing.resetInteractionForTests()
            UsagePing.notePlaybackEnded(engine)
            prefs.edit().clear().commit()
        }
    }

    @Test fun restorePastTheRecordingEndIsCorrectedEvenWithoutAReadyEvent() {
        val service = Robolectric.buildService(PlaybackService::class.java).get()
        val seeks = mutableListOf<Long>()
        val player = object : SimpleBasePlayer(Looper.getMainLooper()) {
            private var playbackState = Player.STATE_BUFFERING
            private var durationMs = androidx.media3.common.C.TIME_UNSET

            override fun getState(): State = State.Builder()
                .setAvailableCommands(Player.Commands.Builder().addAllCommands().build())
                .setPlaybackState(playbackState)
                .setPlaylist(listOf(MediaItemData.Builder("vod")
                    .setDurationUs(if (durationMs == androidx.media3.common.C.TIME_UNSET) durationMs else durationMs * 1000)
                    .build()))
                .setContentPositionMs(500_000L)
                .build()

            override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
                seeks.add(positionMs)
                return Futures.immediateVoidFuture()
            }

            override fun handleRelease(): ListenableFuture<*> = Futures.immediateVoidFuture()

            fun update(state: Int, duration: Long) {
                playbackState = state
                durationMs = duration
                invalidateState()
            }
        }
        try {
            player.addListener(service.videoRestoreListener)
            assertEquals(Player.STATE_BUFFERING, player.playbackState)
            service.pendingVideoRestorePositionMs = 500_000L
            player.update(Player.STATE_ENDED, 120_000L)
            org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(0L), seeks)
            assertNull(service.pendingVideoRestorePositionMs)

            service.pendingVideoRestorePositionMs = 500_000L
            player.update(Player.STATE_READY, androidx.media3.common.C.TIME_UNSET)
            org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(500_000L, service.pendingVideoRestorePositionMs)
            player.update(Player.STATE_READY, 120_000L)
            org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(0L, 0L), seeks)
            assertNull(service.pendingVideoRestorePositionMs)

            service.pendingVideoRestorePositionMs = 60_000L
            player.update(Player.STATE_READY, 240_000L)
            org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(0L, 0L), seeks)
            assertNull(service.pendingVideoRestorePositionMs)

            service.pendingVideoRestorePositionMs = 500_000L
            service.pendingVideoRestoreIsLive = true
            player.update(Player.STATE_ENDED, 120_000L)
            org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(0L, 0L, 119_000L), seeks)
        } finally {
            player.release()
        }
    }

    @Test fun otherAppsKeepTheirOriginalControllerPermissions() {
        val defaults = MediaSession.ConnectionResult.accept(SessionCommands.EMPTY,
            Player.Commands.Builder().add(Player.COMMAND_GET_CURRENT_MEDIA_ITEM).build())
        val result = playbackControllerConnection(defaults, 2000, 1000)
        assertNotSame(defaults, result)
        assertNull(result.mediaButtonPreferences)
        assertTrue(result.availableSessionCommands.contains(SessionCommand(PlaybackService.NOTIFICATION_SEEK_BACK, Bundle.EMPTY)))
        assertTrue(result.availableSessionCommands.contains(SessionCommand(PlaybackService.NOTIFICATION_SEEK_FORWARD, Bundle.EMPTY)))
        assertFalse(result.availableSessionCommands.contains(SessionCommand(PlaybackService.START_OFFLINE_VIDEO, Bundle.EMPTY)))
        assertFalse(result.availablePlayerCommands.contains(Player.COMMAND_CHANGE_MEDIA_ITEMS))
        val rejected = MediaSession.ConnectionResult.reject()
        assertSame(rejected, playbackControllerConnection(rejected, 2000, 1000))
    }

    @Test fun externalControllersStripTrackSkipsAndRepeatCommands() {
        val externalWithDisallowed = MediaSession.ConnectionResult.accept(
            SessionCommands.EMPTY,
            Player.Commands.Builder()
                .add(Player.COMMAND_PLAY_PAUSE)
                .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                .add(Player.COMMAND_SEEK_TO_NEXT)
                .add(Player.COMMAND_SET_REPEAT_MODE)
                .add(Player.COMMAND_SET_SHUFFLE_MODE)
                .add(Player.COMMAND_SEEK_BACK)
                .add(Player.COMMAND_SEEK_FORWARD)
                .build()
        )
        val result = playbackControllerConnection(externalWithDisallowed, 2000, 1000)
        assertNotSame(externalWithDisallowed, result)
        assertTrue(result.availablePlayerCommands.contains(Player.COMMAND_PLAY_PAUSE))
        assertTrue(result.availablePlayerCommands.contains(Player.COMMAND_SEEK_BACK))
        assertTrue(result.availablePlayerCommands.contains(Player.COMMAND_SEEK_FORWARD))
        assertFalse(result.availablePlayerCommands.contains(Player.COMMAND_SEEK_TO_PREVIOUS))
        assertFalse(result.availablePlayerCommands.contains(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM))
        assertFalse(result.availablePlayerCommands.contains(Player.COMMAND_SEEK_TO_NEXT))
        assertFalse(result.availablePlayerCommands.contains(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM))
        assertFalse(result.availablePlayerCommands.contains(Player.COMMAND_SET_REPEAT_MODE))
        assertFalse(result.availablePlayerCommands.contains(Player.COMMAND_SET_SHUFFLE_MODE))
    }

    @Test fun ownAppRetainsCustomCommandsAndSystemDefaultsArePreserved() {
        val trusted = MediaSession.ConnectionResult.accept(SessionCommands.EMPTY,
            Player.Commands.Builder().add(Player.COMMAND_PLAY_PAUSE).build())
        val external = playbackControllerConnection(trusted, 2000, 1000)
        assertNotSame(trusted, external)
        assertTrue(external.availablePlayerCommands.contains(Player.COMMAND_PLAY_PAUSE))
        assertFalse(external.availableSessionCommands.contains(SessionCommand(PlaybackService.START_VIDEO, Bundle.EMPTY)))
        assertFalse(external.availableSessionCommands.contains(SessionCommand(PlaybackService.RETRY_VOD, Bundle.EMPTY)))
        assertFalse(external.availableSessionCommands.contains(SessionCommand(PlaybackService.UPDATE_STREAM_METADATA, Bundle.EMPTY)))
        val own = playbackControllerConnection(trusted, 1000, 1000)
        assertTrue(own.availableSessionCommands.contains(SessionCommand(PlaybackService.START_VIDEO, Bundle.EMPTY)))
        assertTrue(own.availableSessionCommands.contains(SessionCommand(PlaybackService.RETRY_VOD, Bundle.EMPTY)))
        assertTrue(own.availableSessionCommands.contains(SessionCommand(PlaybackService.UPDATE_STREAM_METADATA, Bundle.EMPTY)))
        assertTrue(own.availableSessionCommands.contains(SessionCommand(PlaybackService.GET_MEDIA_PLAYLIST, Bundle.EMPTY)))
        assertTrue(own.availableSessionCommands.contains(SessionCommand(PlaybackService.SET_PIP_DISMISSED_BACKGROUND_AUDIO, Bundle.EMPTY)))
        assertTrue(own.availablePlayerCommands.contains(Player.COMMAND_PLAY_PAUSE))
    }

    @Test
    fun freshPipDismissMarkIsConsumedOnTaskRemoved() {
        val service = Robolectric.buildService(PlaybackService::class.java).get()
        service.pipDismissedWithBackgroundAudioAtMs = SystemClock.elapsedRealtime()

        service.onTaskRemoved(null)

        assertEquals(0L, service.pipDismissedWithBackgroundAudioAtMs)
    }

    @Test
    fun expiredPipDismissMarkIsClearedOnTaskRemoved() {
        val service = Robolectric.buildService(PlaybackService::class.java).get()
        service.pipDismissedWithBackgroundAudioAtMs = SystemClock.elapsedRealtime() - 60_000

        service.onTaskRemoved(null)

        assertEquals(0L, service.pipDismissedWithBackgroundAudioAtMs)
    }

    @Test fun finalPositionWritesStayOrderedAndOutliveTheServiceScope() = runBlocking {
        val appScope = CoroutineScope(coroutineContext + Job())
        val serviceScope = CoroutineScope(coroutineContext + Job())
        val releaseFirst = CompletableDeferred<Unit>()
        val saved = mutableListOf<Long>()
        val writer = PlaybackPositionWriter(appScope)
        try {
            writer.enqueue { releaseFirst.await(); saved.add(10) }
            val finalWrite = writer.enqueue { saved.add(20) }
            serviceScope.cancel()
            delay(25)
            assertTrue(saved.isEmpty())
            releaseFirst.complete(Unit)
            finalWrite.join()
            assertEquals(listOf(10L, 20L), saved)
        } finally { appScope.cancel(); serviceScope.cancel() }
    }

    @Test fun positionWriterCatchesErrorsWithoutBreakingSubsequentWrites() = runBlocking {
        val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val saved = mutableListOf<Long>()
        val writer = PlaybackPositionWriter(appScope)
        try {
            writer.enqueue { error("transient sqlite failure") }
            val second = writer.enqueue { saved.add(42L) }
            second.join()
            assertEquals(listOf(42L), saved)
        } finally {
            appScope.cancel()
        }
    }

    @Test fun playbackServiceLiveHandlersTrackNullIdReloadRolloverAndPauseFreeze() {
        val context = RuntimeEnvironment.getApplication()
        val service = Robolectric.buildService(PlaybackService::class.java).get()
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val executor = Executors.newSingleThreadExecutor()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val json = Json { ignoreUnknownKeys = true }
            val client = OkHttpClient.Builder().addInterceptor { error("Unexpected network") }.build()
            val auth = AuthRepository(null, null, executor, client, json)
            val kick = KickRepository(context, client, null, executor, json, auth, KickOfficialApiClient(context, client, json))
            service.kickRepository = kick
            service.rewardsRepository = KickRewardsRepository(kick, json)
            service.playerRepository = PlayerRepository(
                context, null, null, executor, client, json, kick, database.recentEmotes(), database.videoPositions(),
            )
            val writer = PlaybackPositionWriter(scope)
            service.positionWriter = writer

            var playing = true
            val livePlayer = object : SimpleBasePlayer(Looper.getMainLooper()) {
                override fun getState(): State = State.Builder()
                    .setAvailableCommands(Player.Commands.Builder().addAllCommands().build())
                    .setPlayWhenReady(playing, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                    .setPlaybackState(if (playing) Player.STATE_READY else Player.STATE_IDLE)
                    .setPlaylist(listOf(MediaItemData.Builder("live")
                        .setDurationUs(3_600_000_000L)
                        .setLiveConfiguration(MediaItem.LiveConfiguration.UNSET)
                        .build()))
                    .setContentPositionMs(5_000L)
                    .build()
            }

            // 1. START_STREAM with null ID (Following tab) -> playback starts -> same-channel null-ID reload keeps tracking
            val stream1Start = System.currentTimeMillis() - 600_000L
            service.handleStartStreamTracking(livestreamId = null, channelLogin = "alpha", startedAtMs = 0L)
            service.handleLivePlayingStateChanged(isPlaying = true, player = livePlayer)
            service.handleStartStreamTracking(livestreamId = null, channelLogin = "ALPHA", startedAtMs = 0L)

            // 2. Wrong-channel UPDATE_STREAM_METADATA is rejected
            service.applyStreamMetadataUpdate("beta", "999", stream1Start, livePlayer)
            val rejected = runBlocking(Dispatchers.IO) {
                ReflectionHelpers.getField<Job?>(writer, "tail")?.join()
                database.videoPositions().getByIds(listOf("999"))
            }
            assertTrue(rejected.isEmpty())

            // Metadata arriving after the pause recovers the last watched frame.
            playing = false
            service.handleLivePlayingStateChanged(isPlaying = false, player = livePlayer)
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMinutes(5))
            service.applyStreamMetadataUpdate("ALPHA", "111", stream1Start, livePlayer)
            val saved1 = runBlocking(Dispatchers.IO) {
                ReflectionHelpers.getField<Job?>(writer, "tail")?.join()
                database.videoPositions().getByIds(listOf("111")).singleOrNull()?.position
            }
            assertTrue("Expected ~600s for 111, got $saved1", saved1 != null && saved1 in 585_000L..610_000L)

            // Metadata alone cannot give the old player a new broadcast identity.
            playing = true
            val stream2Start = System.currentTimeMillis() - 15_000L
            service.applyStreamMetadataUpdate("alpha", "222", stream2Start, livePlayer)
            assertTrue(runBlocking(Dispatchers.IO) { database.videoPositions().getByIds(listOf("222")).isEmpty() })
            service.handleStartStreamTracking("222", "alpha", stream2Start, url = "https://stream.kick.com/b.m3u8")
            ReflectionHelpers.callInstanceMethod<Unit>(service, "savePosition")
            assertTrue(runBlocking(Dispatchers.IO) { database.videoPositions().getByIds(listOf("222")).isEmpty() })
            service.handleLivePlayingStateChanged(isPlaying = true, player = livePlayer)
            ReflectionHelpers.callInstanceMethod<Unit>(service, "savePosition")
            val (afterRollover1, saved2) = runBlocking(Dispatchers.IO) {
                ReflectionHelpers.getField<Job?>(writer, "tail")?.join()
                database.videoPositions().getByIds(listOf("111")).singleOrNull()?.position to
                    database.videoPositions().getByIds(listOf("222")).singleOrNull()?.position
            }
            assertTrue("Expected the old broadcast to retain progress, got $afterRollover1", afterRollover1 != null && afterRollover1 >= 585_000L)
            assertTrue("Expected ~15s for rolled-over 222 (not 600s), got $saved2", saved2 != null && saved2 in 5_000L..25_000L)

            // 5. Pause freezes Stream 2's watched position; onDestroy after simulated 10m time skip preserves frozen value
            playing = false
            service.handleLivePlayingStateChanged(isPlaying = false, player = livePlayer)
            ReflectionHelpers.callInstanceMethod<Unit>(service, "savePosition")
            val frozenBeforeDestroy = runBlocking(Dispatchers.IO) {
                ReflectionHelpers.getField<Job?>(writer, "tail")?.join()
                database.videoPositions().getByIds(listOf("222")).single().position
            }
            ReflectionHelpers.setField(service, "currentStreamStartedAtMs", stream2Start - 600_000L)
            service.onDestroy()

            val persistedAfterDestroy = runBlocking(Dispatchers.IO) {
                ReflectionHelpers.getField<Job?>(writer, "tail")?.join()
                database.videoPositions().getByIds(listOf("222")).single().position
            }
            assertEquals(frozenBeforeDestroy, persistedAfterDestroy)
            assertTrue("Paused position must not drift by 10m, got $persistedAfterDestroy", persistedAfterDestroy < 60_000L)
        } finally {
            scope.cancel()
            database.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun mediaButtonEventsRouteToRelativeSeeksOnVodAndFilterDuplicates() {
        val player = MockButtonPlayer(live = false)

        val prevIntent = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
            Intent.EXTRA_KEY_EVENT,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
        )
        assertTrue(handleMediaButtonEvent(player, prevIntent))
        assertEquals(listOf(115_000L), player.seeks)

        // ACTION_UP is consumed but does not invoke duplicate seek
        val prevUpIntent = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
            Intent.EXTRA_KEY_EVENT,
            KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
        )
        assertTrue(handleMediaButtonEvent(player, prevUpIntent))
        assertEquals(listOf(115_000L), player.seeks)

        // Long press repeat count > 0 does not trigger duplicate seeks
        val repeatIntent = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
            Intent.EXTRA_KEY_EVENT,
            KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PREVIOUS, 1)
        )
        assertTrue(handleMediaButtonEvent(player, repeatIntent))
        assertEquals(listOf(115_000L), player.seeks)

        // KEYCODE_MEDIA_SKIP_BACKWARD seeks back
        val skipBackIntent = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
            Intent.EXTRA_KEY_EVENT,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD)
        )
        assertTrue(handleMediaButtonEvent(player, skipBackIntent))
        assertEquals(listOf(115_000L, 115_000L), player.seeks)

        // KEYCODE_MEDIA_NEXT and KEYCODE_MEDIA_SKIP_FORWARD seek forward (+15s default increment)
        val nextIntent = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
            Intent.EXTRA_KEY_EVENT,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT)
        )
        assertTrue(handleMediaButtonEvent(player, nextIntent))
        assertEquals(listOf(115_000L, 115_000L, 135_000L), player.seeks)

        val skipFwdIntent = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
            Intent.EXTRA_KEY_EVENT,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD)
        )
        assertTrue(handleMediaButtonEvent(player, skipFwdIntent))
        assertEquals(listOf(115_000L, 115_000L, 135_000L, 135_000L), player.seeks)
    }

    @Test
    fun mediaButtonEventsOnLiveStreamsConsumeKeysWithoutSeeking() {
        val player = MockButtonPlayer(live = true)

        val prevIntent = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
            Intent.EXTRA_KEY_EVENT,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
        )
        assertTrue(handleMediaButtonEvent(player, prevIntent))
        assertTrue(player.seeks.isEmpty())

        val nextIntent = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
            Intent.EXTRA_KEY_EVENT,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT)
        )
        assertTrue(handleMediaButtonEvent(player, nextIntent))
        assertTrue(player.seeks.isEmpty())
    }

    @Test
    fun mediaButtonEventsUnhandledKeysFallThrough() {
        val player = MockButtonPlayer(live = false)
        val playPauseIntent = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
            Intent.EXTRA_KEY_EVENT,
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        )
        assertFalse(handleMediaButtonEvent(player, playPauseIntent))
        assertTrue(player.seeks.isEmpty())
    }

    @Test
    fun notificationSeekButtonsExposeLabelledCustomCommands() {
        val buttons = notificationSeekButtons(30L, 30L, "Rewind 30 seconds", "Fast forward 30 seconds")

        assertEquals(2, buttons.size)
        assertEquals(CommandButton.ICON_SKIP_BACK_30, buttons[0].icon)
        assertEquals(CommandButton.ICON_SKIP_FORWARD_30, buttons[1].icon)
        assertEquals("Rewind 30 seconds", buttons[0].displayName)
        assertEquals("Fast forward 30 seconds", buttons[1].displayName)
        assertEquals(SessionCommand(PlaybackService.NOTIFICATION_SEEK_BACK, Bundle.EMPTY), buttons[0].sessionCommand)
        assertEquals(SessionCommand(PlaybackService.NOTIFICATION_SEEK_FORWARD, Bundle.EMPTY), buttons[1].sessionCommand)
        assertTrue(buttons[0].slots.contains(CommandButton.SLOT_BACK))
        assertTrue(buttons[1].slots.contains(CommandButton.SLOT_FORWARD))
    }

    @Test
    fun notificationSeekButtonsUseGenericIconsForArbitraryIntervals() {
        val buttons = notificationSeekButtons(7L, 45L, "Rewind", "Forward")

        assertEquals(CommandButton.ICON_REWIND, buttons[0].icon)
        assertEquals(CommandButton.ICON_FAST_FORWARD, buttons[1].icon)
    }

    @Test
    fun liveNotificationPublishesOnlyRewind() {
        val buttons = notificationSeekButtons(10, 10, "Rewind", "Fast forward", live = true)
        assertEquals(PlaybackService.NOTIFICATION_SEEK_BACK, buttons.single().sessionCommand?.customAction)
    }

    @Test
    fun notificationSeekCommandsRewindAndForwardVodButNeverForwardLive() {
        val vod = MockButtonPlayer(live = false)
        assertTrue(handleNotificationSeekCommand(vod, PlaybackService.NOTIFICATION_SEEK_BACK))
        assertEquals(listOf(115_000L), vod.seeks)
        assertTrue(handleNotificationSeekCommand(vod, PlaybackService.NOTIFICATION_SEEK_FORWARD))
        assertEquals(listOf(115_000L, 135_000L), vod.seeks)

        val live = MockButtonPlayer(live = true)
        assertTrue(handleNotificationSeekCommand(live, PlaybackService.NOTIFICATION_SEEK_BACK))
        assertTrue(handleNotificationSeekCommand(live, PlaybackService.NOTIFICATION_SEEK_FORWARD))
        assertEquals(listOf(115_000L), live.seeks)

        assertFalse(handleNotificationSeekCommand(vod, "unrelated"))
    }

    @Test
    fun resolveLiveVodPositionComputesElapsedOffsetAndSupportsRewind() {
        val startedAt = 1_700_000_000_000L
        assertEquals(
            1_795_000L,
            resolveLiveVodPositionMs(
                startedAtMs = startedAt,
                nowMs = startedAt + 1_800_000L,
                behindLiveMs = 5_000L,
            ),
        )
        assertEquals(
            60_000L,
            resolveLiveVodPositionMs(
                startedAtMs = startedAt,
                nowMs = startedAt + 60_000L,
                behindLiveMs = androidx.media3.common.C.TIME_UNSET,
            ),
        )
        assertNull(resolveLiveVodPositionMs(startedAtMs = 0L, nowMs = startedAt + 60_000L))
        assertNull(resolveLiveVodPositionMs(startedAtMs = startedAt, nowMs = startedAt))
        assertNull(resolveLiveVodPositionMs(startedAtMs = startedAt, nowMs = startedAt + 3_000L, behindLiveMs = 5_000L))

        assertEquals(
            450_000L,
            resolveLiveVodPositionMs(
                startedAtMs = 0L,
                nowMs = 0L,
                isLiveRewound = true,
                rewoundPositionMs = 450_000L,
            ),
        )
        assertEquals(
            0L,
            resolveLiveVodPositionMs(
                startedAtMs = startedAt,
                nowMs = startedAt + 60_000L,
                isLiveRewound = true,
                rewoundPositionMs = 0L,
            ),
        )
        assertNull(resolveLiveVodPositionMs(startedAtMs = startedAt, isLiveRewound = true, rewoundPositionMs = null))
    }

    @Test
    fun pausedBackgroundBehindLiveWindowErrorDoesNotAutoResume() {
        val service = Robolectric.buildService(PlaybackService::class.java).get()
        val context = RuntimeEnvironment.getApplication()
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
            val client = okhttp3.OkHttpClient.Builder().addInterceptor { error("Unexpected network") }.build()
            val auth = com.xtrakick.app.repository.AuthRepository(null, null, executor, client, json)
            val kick = com.xtrakick.app.repository.KickRepository(
                context, client, null, executor, json, auth,
                com.xtrakick.app.repository.KickOfficialApiClient(context, client, json),
            )
            service.kickRepository = kick
            service.rewardsRepository = com.xtrakick.app.repository.KickRewardsRepository(kick, json)
            ReflectionHelpers.setField(service, "background", true)
            var prepared = 0
            var playWhenReadyState = false
            val player = object : SimpleBasePlayer(Looper.getMainLooper()) {
                override fun handlePrepare(): ListenableFuture<*> {
                    prepared += 1
                    return Futures.immediateVoidFuture()
                }

                override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
                    playWhenReadyState = playWhenReady
                    return Futures.immediateVoidFuture()
                }

                override fun getState(): State = State.Builder()
                    .setAvailableCommands(Player.Commands.Builder().addAllCommands().build())
                    .setPlayWhenReady(playWhenReadyState, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                    .build()
            }
            val error = androidx.media3.common.PlaybackException(
                "behind live window",
                androidx.media3.exoplayer.source.BehindLiveWindowException(),
                androidx.media3.common.PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW,
            )
            service.handlePlayerError(player, error)
            org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertFalse(playWhenReadyState)
            assertEquals(0, prepared)
        } finally {
            executor.shutdownNow()
        }
    }

    private class MockButtonPlayer(val live: Boolean) : SimpleBasePlayer(Looper.getMainLooper()) {
        val seeks = mutableListOf<Long>()

        override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
            seeks.add(positionMs)
            return Futures.immediateVoidFuture()
        }

        private val playbackState = State.Builder()
            .setAvailableCommands(Player.Commands.Builder().addAllCommands().build())
            .setPlaylist(listOf(MediaItemData.Builder("test")
                .setDurationUs(240_000_000L)
                .setLiveConfiguration(if (live) MediaItem.LiveConfiguration.UNSET else null)
                .build()))
            .setContentPositionMs(120_000L)
            .build()

        override fun getState(): State = playbackState
    }
}
