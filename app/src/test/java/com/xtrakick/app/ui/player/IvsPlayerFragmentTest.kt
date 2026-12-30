package com.xtrakick.app.ui.player

import android.app.Application
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.Configuration
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.SurfaceHolder
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentHostCallback
import androidx.room.Room
import com.amazonaws.ivs.player.Player
import com.amazonaws.ivs.player.Quality
import com.xtrakick.app.db.AppDatabase
import com.xtrakick.app.model.kick.KickChannelLivestream
import com.xtrakick.app.model.kick.KickChannelResponse
import com.xtrakick.app.repository.AuthRepository
import com.xtrakick.app.repository.KickOfficialApiClient
import com.xtrakick.app.repository.KickPublicApiRepository
import com.xtrakick.app.repository.KickRepository
import com.xtrakick.app.repository.KickRewardsRepository
import com.xtrakick.app.repository.LocalFollowChannelRepository
import com.xtrakick.app.repository.NotificationUsersRepository
import com.xtrakick.app.repository.PlayerRepository
import com.xtrakick.app.repository.ShownNotificationsRepository
import com.xtrakick.app.ui.main.MainActivity
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.prefs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowMediaSession
import org.robolectric.util.ReflectionHelpers
import java.lang.reflect.Field
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@Config(application = Application::class)
@RunWith(RobolectricTestRunner::class)
class IvsPlayerFragmentTest {

    @Test
    fun invalidChatDragProgressKeepsLastLayoutAndNextValidDragStillWorks() {
        val context = android.view.ContextThemeWrapper(RuntimeEnvironment.getApplication(), com.xtrakick.app.R.style.BaseDarkTheme)
        val binding = com.xtrakick.app.databinding.FragmentPlayerBinding.inflate(android.view.LayoutInflater.from(context))
        val fragment = IvsPlayerFragment()
        ReflectionHelpers.setField(fragment, "_binding", binding)
        ReflectionHelpers.setField(fragment, "chatWidthLandscape", 400)
        val apply = PlayerFragment::class.java.getDeclaredMethod("applyChatOpenProgress",
            Float::class.javaPrimitiveType, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
        val animate = PlayerFragment::class.java.getDeclaredMethod("animateChatOpenProgressTo",
            Float::class.javaPrimitiveType).apply { isAccessible = true }
        apply.invoke(fragment, 0.5f, false)
        for (invalid in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            apply.invoke(fragment, invalid, false)
            apply.invoke(fragment, invalid, true)
            animate.invoke(fragment, invalid)
            assertEquals(0.5f, ReflectionHelpers.getField<Float>(fragment, "chatOpenProgress"))
            assertEquals(200f, binding.chatLayout.translationX)
            assertEquals(200, (binding.playerLayout.layoutParams as android.widget.FrameLayout.LayoutParams).marginEnd)
            assertNull(ReflectionHelpers.getField<Any?>(fragment, "chatProgressAnimator"))
        }
        apply.invoke(fragment, 0.75f, false)
        assertEquals(100f, binding.chatLayout.translationX)
        apply.invoke(fragment, 2f, false)
        assertEquals(0f, binding.chatLayout.translationX)
        apply.invoke(fragment, -1f, false)
        assertEquals(400f, binding.chatLayout.translationX)
    }

    @Test
    fun playbackServicesReceiveTaskRemovalCallbacks() {
        val context = RuntimeEnvironment.getApplication()
        for (service in listOf(IvsPlayerService::class.java, PlaybackService::class.java)) {
            val info = context.packageManager.getServiceInfo(android.content.ComponentName(context, service), 0)
            assertEquals(0, info.flags and android.content.pm.ServiceInfo.FLAG_STOP_WITH_TASK)
        }
    }

    @Test
    fun skipsWhileReplayLoadsAdjustThePendingPosition() {
        val fragment = IvsPlayerFragment()
        ReflectionHelpers.setField(fragment, "pendingSeekPosition", 570_000L)
        assertEquals(570_000L, fragment.getCurrentPosition())
        fragment.seek(fragment.getCurrentPosition()!! - 30_000L)
        assertEquals(540_000L, fragment.getCurrentPosition())
        fragment.seek(fragment.getCurrentPosition()!! + 10_000L)
        assertEquals(550_000L, fragment.getCurrentPosition())
    }

    @Test
    fun rewindUsesResolvedStartTimeAndRejectsUnknownTimeline() {
        assertEquals(570_000L, PlayerFragment.liveRewindTargetPosition(30L, 1_000_000L, 1_600_000L, null))
        assertEquals(90_000L, PlayerFragment.liveRewindTargetPosition(30L, null, 1_600_000L, 120_000L))
        assertNull(PlayerFragment.liveRewindTargetPosition(30L, null, 1_600_000L, null))
        assertNull(PlayerFragment.liveRewindTargetPosition(30L, 1_700_000L, 1_600_000L, 0L))
        assertEquals(0L, PlayerFragment.liveRewindTargetPosition(-1L, null, 1_600_000L, null))
        assertEquals(0L, PlayerFragment.liveRewindTargetPosition(300L, null, 1_600_000L, 120_000L))
    }

    @Test
    fun replayLoadDisablesLivePoliciesAndReturningLiveRestoresThem() {
        val service = Robolectric.buildService(IvsPlayerService::class.java).get()
        val context = RuntimeEnvironment.getApplication()
        val executor = Executors.newSingleThreadExecutor()
        val json = Json { ignoreUnknownKeys = true }
        val client = OkHttpClient.Builder().addInterceptor { error("Unexpected network request") }.build()
        val auth = AuthRepository(null, null, executor, client, json)
        val kick = KickRepository(
            context, client, null, executor, json, auth,
            KickOfficialApiClient(context, client, json),
        )
        service.kickRepository = kick
        service.rewardsRepository = KickRewardsRepository(kick, json)
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val publicApi = KickPublicApiRepository(null, null, executor, client, json)
        val follows = LocalFollowChannelRepository(database.localFollowsChannel(), database)
        val notifications = NotificationUsersRepository(
            context, database.notificationsDao(), kick, dagger.Lazy { error("Unused FCM") },
        )
        service.shownNotificationsRepository = ShownNotificationsRepository(
            context, database.shownNotificationsDao(), kick, publicApi, notifications, follows,
        )
        val calls = mutableListOf<Pair<String, Any?>>()
        val player = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, args ->
            when (method.name) {
                "setLiveLowLatencyEnabled", "setRebufferToLive", "load", "play" -> {
                    calls += method.name to args?.firstOrNull()
                    null
                }
                "getState" -> Player.State.READY
                "getDuration", "getPosition", "getBufferedPosition", "getLiveLatency" -> 0L
                "getPlaybackRate" -> 1f
                else -> null
            }
        } as Player
        ReflectionHelpers.setField(service, "player", player)
        try {
            service.playStream("https://example.com/replay.m3u8", null, null, null, isLiveRewound = true)
            org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf("setLiveLowLatencyEnabled" to false, "setRebufferToLive" to false), calls.take(2))
            assertTrue(calls.any { it.first == "load" })
            assertTrue(calls.any { it.first == "play" })

            calls.clear()
            service.enterChatOnly()
            org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertFalse(service.isPlaybackRequested())
            service.play()
            org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertFalse(calls.any { it.first == "play" })

            calls.clear()
            service.playStream("https://example.com/live.m3u8", null, null, null)
            org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf("setLiveLowLatencyEnabled" to true, "setRebufferToLive" to true), calls.take(2))
        } finally {
            ReflectionHelpers.getField<Handler>(service, "playerHandler").removeCallbacksAndMessages(null)
            executor.shutdownNow()
            database.close()
        }
    }

    @Test
    fun sdkOperationsFromOtherThreadsRunOnMainAndStalePostsAreDiscarded() {
        val service = Robolectric.buildService(IvsPlayerService::class.java).get()
        val calls = mutableListOf<Looper?>()
        val player = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, _ ->
            if (method.name == "play") calls += Looper.myLooper()
            null
        } as Player
        ReflectionHelpers.setField(service, "player", player)
        val sender = Thread { service.runPlayerOp("test") { it.play() } }
        sender.start()
        sender.join(1_000L)
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(Looper.getMainLooper()), calls)

        service.runPlayerOp("stale") { it.play() }
        ReflectionHelpers.setField(service, "player", null)
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, calls.size)
    }

    @Test
    fun terminalSdkReleaseRunsOnTheSameMainLooper() {
        val service = Robolectric.buildService(IvsPlayerService::class.java).get()
        val calls = mutableListOf<Pair<String, Looper?>>()
        val player = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, _ ->
            calls += method.name to Looper.myLooper()
            if (method.name == "getState") Player.State.READY else null
        } as Player
        IvsPlayerService::class.java.getDeclaredMethod("releasePlayer", Player::class.java).apply {
            isAccessible = true
        }.invoke(service, player)
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(calls.any { it.first == "release" })
        assertTrue(calls.all { it.second == Looper.getMainLooper() })
    }

    @Test
    @Config(shadows = [RecordingMediaSession::class])
    fun lateStartTimeReplacesFiniteSdkDurationWithoutAdvertisingLiveSeeking() {
        val context = RuntimeEnvironment.getApplication()
        val service = Robolectric.buildService(IvsPlayerService::class.java).get()
        val session = MediaSession(context, "live-timing-test")
        val published = Shadow.extract<RecordingMediaSession>(session)
        val player = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, _ ->
            when (method.name) {
                "getDuration" -> 240_000L
                "getPosition" -> 0L
                "getState" -> Player.State.PLAYING
                "getPlaybackRate" -> 1f
                else -> null
            }
        } as Player
        ReflectionHelpers.setField(service, "player", player)
        ReflectionHelpers.setField(service, "session", session)
        ReflectionHelpers.setField(service, "currentUrl", "https://example.com/live.m3u8")
        val start = System.currentTimeMillis() - 44 * 60_000L

        try {
            service.updateStreamMetadata(livestreamId = null, startedAt = start)
            val metadata = requireNotNull(published.metadata)
            val state = requireNotNull(published.state)
            assertTrue(metadata.getLong(MediaMetadata.METADATA_KEY_DURATION) >= 44 * 60_000L)
            assertTrue(state.position >= 44 * 60_000L)
            val seekActions = PlaybackState.ACTION_SEEK_TO or
                PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS
            assertEquals(0L, state.actions and seekActions)

            context.prefs().edit().putBoolean(AppConstants.PLAYER_SHOW_STREAM_NOTIFICATION_SEEKBAR, false).commit()
            service.updateStreamMetadata(livestreamId = null, startedAt = start - 1)
            assertEquals(-1L, requireNotNull(published.metadata).getLong(MediaMetadata.METADATA_KEY_DURATION))
        } finally {
            session.release()
            ReflectionHelpers.getField<Handler>(service, "playerHandler").removeCallbacksAndMessages(null)
        }
    }

    @Implements(MediaSession::class)
    class RecordingMediaSession : ShadowMediaSession() {
        var metadata: MediaMetadata? = null
            private set
        var state: PlaybackState? = null
            private set

        @Implementation
        fun setMetadata(value: MediaMetadata?) {
            metadata = value
        }

        @Implementation
        fun setPlaybackState(value: PlaybackState?) {
            state = value
        }
    }

    private fun testQuality(name: String, bitrate: Int, height: Int) =
        Quality::class.java.declaredConstructors.single().apply {
            isAccessible = true
        }.newInstance(
            name, "avc1", "source", "source", "source", emptyArray<String>(),
            bitrate, height * 16 / 9, height, 60f, false
        ) as Quality

    @Test
    fun audioSaverSwitchesAtBufferBoundariesAndRestoresAutomaticSelection() {
        val source = testQuality("1080p60", 9_000_000, 1080)
        val saver = testQuality("480p", 1_000_000, 480)
        val calls = mutableListOf<List<Any?>>()
        val player = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, args ->
            when (method.name) {
                "getQuality" -> source
                "isAutoQualityMode" -> false
                "setQuality", "setAutoMaxQuality", "setAutoQualityMode" -> {
                    calls.add(args.orEmpty().toList())
                    null
                }
                else -> null
            }
        } as Player
        val service = org.robolectric.Robolectric.buildService(IvsPlayerService::class.java).get()
        ReflectionHelpers.setField(service, "player", player)
        ReflectionHelpers.setField(service, "backgroundPlaybackEnabled", true)
        ReflectionHelpers.setField(service, "applicationHandler", Handler(Looper.getMainLooper()))
        ReflectionHelpers.callInstanceMethod<Unit>(
            service, "registerPlayerListener", ReflectionHelpers.ClassParameter.from(Player::class.java, player),
        )
        val main = org.robolectric.Shadows.shadowOf(Looper.getMainLooper())
        service.scheduleBackgroundAudioSaver(saver)
        service.restoreForegroundQuality(source, true)
        main.idleFor(3, TimeUnit.SECONDS)
        assertTrue(calls.isEmpty())
        service.scheduleBackgroundAudioSaver(saver)
        main.idleFor(3, TimeUnit.SECONDS)
        ReflectionHelpers.getField<Player.Listener>(service, "servicePlayerListener").onQualityChanged(saver)
        service.restoreForegroundQuality(source, true)
        main.idle()
        assertEquals(listOf(listOf(saver, true), listOf(saver), listOf(true), listOf(source, true)), calls)
    }

    @Test
    fun qualityRecoverySwitchPreservesTheBufferedVideo() {
        val quality = testQuality("1080p60", 9_000_000, 1080)
        val qualityArguments = CompletableFuture<List<Any?>>()
        val player = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, args ->
            if (method.name == "setQuality") qualityArguments.complete(args.orEmpty().toList())
            null
        } as Player
        val service = org.robolectric.Robolectric.buildService(IvsPlayerService::class.java).get()
        IvsPlayerService::class.java.getDeclaredField("player").apply {
            isAccessible = true
            set(service, player)
        }
        val fragment = IvsPlayerFragment()
        PlayerFragment::class.java.getDeclaredField("prefs").apply {
            isAccessible = true
            set(fragment, RuntimeEnvironment.getApplication().prefs())
        }
        IvsPlayerFragment::class.java.getDeclaredField("playbackService").apply {
            isAccessible = true
            set(fragment, service)
        }

        try {
            IvsPlayerFragment::class.java.getDeclaredMethod("nudgeQualityToTarget", Quality::class.java).apply {
                isAccessible = true
            }.invoke(fragment, quality)

            org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(quality, true), qualityArguments.get(5, TimeUnit.SECONDS))
        } finally {
            ReflectionHelpers.getField<Handler>(service, "playerHandler").removeCallbacksAndMessages(null)
        }
    }

    @Test
    fun activityPipExitDoesNotDiscardStateNeededByThePlayersStopHandler() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        val fragment = IvsPlayerFragment()
        val pipState = PlayerFragment::class.java.getDeclaredField("wasInPictureInPictureMode").apply {
            isAccessible = true
            setBoolean(fragment, true)
        }
        MainActivity::class.java.getDeclaredField("playerFragment").apply {
            isAccessible = true
            set(activity, fragment)
        }

        activity.onPictureInPictureModeChanged(false, Configuration())

        assertTrue(pipState.getBoolean(fragment))
    }

    @Test
    fun genuinePipDismissalIsNotMistakenForScreenLockWhenNoUserLeaveHintWasDelivered() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        val fragment = IvsPlayerFragment()
        val host = object : FragmentHostCallback<MainActivity>(activity, Handler(Looper.getMainLooper()), 0) {
            override fun onGetHost() = activity
        }
        Fragment::class.java.getDeclaredField("mHost").apply {
            isAccessible = true
            set(fragment, host)
        }
        PlayerFragment::class.java.superclass!!.getDeclaredField("componentContext").apply {
            isAccessible = true
            set(fragment, ContextWrapper(activity))
        }
        PlayerFragment::class.java.getDeclaredField("wasInPictureInPictureMode").apply {
            isAccessible = true
            setBoolean(fragment, true)
        }
        PlayerFragment::class.java.getDeclaredField("pipEnteredAtMs").apply {
            isAccessible = true
            setLong(fragment, SystemClock.uptimeMillis())
        }
        SystemClock.sleep(1_000)
        val screenLocked = PlayerFragment::class.java.getDeclaredMethod("isScreenLockedOrOff").apply {
            isAccessible = true
        }

        assertFalse(screenLocked.invoke(fragment) as Boolean)
        val screenOff = PlayerFragment::class.java.getDeclaredField("isScreenOff").apply {
            isAccessible = true
            setBoolean(fragment, true)
        }
        assertTrue(screenLocked.invoke(fragment) as Boolean)
        screenOff.setBoolean(fragment, false)
        fragment.clearPipDismissState()
        assertTrue(screenLocked.invoke(fragment) as Boolean)
    }

    @Test
    fun closeWithoutViewStillClearsSurfaceCallbackAndCanBeRepeated() {
        val fragment = IvsPlayerFragment()
        val callbackField = IvsPlayerFragment::class.java.getDeclaredField("surfaceHolderCallback").apply {
            isAccessible = true
        }
        callbackField.set(fragment, object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = Unit
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
            override fun surfaceDestroyed(holder: SurfaceHolder) = Unit
        })

        fragment.close()

        assertNull(callbackField.get(fragment))
        fragment.close()
    }

    @Test
    fun computeEffectiveBufferMsReturnsZeroWhenBufferingOrIdle() {
        val fragment = IvsPlayerFragment()
        val computeMethod = IvsPlayerFragment::class.java.getDeclaredMethod(
            "computeEffectiveBufferMs",
            Player::class.java,
            Long::class.javaPrimitiveType
        ).apply { isAccessible = true }

        val bufferingPlayer = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, _ ->
            when (method.name) {
                "getState" -> Player.State.BUFFERING
                "getPosition" -> 0L
                "getBufferedPosition" -> 8_000_000L
                else -> null
            }
        } as Player

        val idlePlayer = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, _ ->
            when (method.name) {
                "getState" -> Player.State.IDLE
                "getPosition" -> 10_000L
                "getBufferedPosition" -> 12_000L
                else -> null
            }
        } as Player

        assertEquals(0L, computeMethod.invoke(fragment, bufferingPlayer, 2_280L))
        assertEquals(0L, computeMethod.invoke(fragment, idlePlayer, 2_280L))
    }

    @Test
    fun computeEffectiveBufferMsReturnsFallbackOnlyWhenLivePositionIsUnseekedOrRawBufferIsHuge() {
        val fragment = IvsPlayerFragment()
        PlayerFragment::class.java.getDeclaredField("videoType").apply {
            isAccessible = true
            set(fragment, PlayerFragment.STREAM)
        }
        val computeMethod = IvsPlayerFragment::class.java.getDeclaredMethod(
            "computeEffectiveBufferMs",
            Player::class.java,
            Long::class.javaPrimitiveType
        ).apply { isAccessible = true }

        val unseekedLivePlayer = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, _ ->
            when (method.name) {
                "getState" -> Player.State.PLAYING
                "getPosition" -> 0L
                "getBufferedPosition" -> 8_108_000L
                else -> null
            }
        } as Player

        val normalLivePlayer = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, _ ->
            when (method.name) {
                "getState" -> Player.State.PLAYING
                "getPosition" -> 32_000L
                "getBufferedPosition" -> 33_500L
                else -> null
            }
        } as Player

        assertEquals(1_000L, computeMethod.invoke(fragment, unseekedLivePlayer, 1_000L))
        assertEquals(1_500L, computeMethod.invoke(fragment, normalLivePlayer, 1_000L))
    }

    @Test
    fun goLiveSkipThresholdMatchesCatchupDriftThreshold() {
        assertEquals(LiveLatencySettings.CATCHUP_DRIFT_THRESHOLD_MS, IvsPlayerFragment.GO_LIVE_SKIP_THRESHOLD_MS)
    }

    private fun endedBackgroundService(
        events: MutableList<String>,
        loadedUrls: MutableList<String> = mutableListOf(),
        state: () -> Player.State = { Player.State.ENDED },
    ): Pair<IvsPlayerService, AppDatabase> {
        val (service, database) = createTestIvsPlayerService()
        val player = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, args ->
            when (method.name) {
                "getState" -> state()
                "getLiveLatency", "getPosition" -> 0L
                "getAudioSessionId" -> 0
                "getPlaybackRate" -> 1f
                "load" -> {
                    events.add(method.name)
                    args?.firstOrNull()?.toString()?.let(loadedUrls::add)
                    null
                }
                "play" -> {
                    events.add(method.name)
                    null
                }
                else -> null
            }
        } as Player
        ReflectionHelpers.setField(service, "player", player)
        ReflectionHelpers.setField(service, "backgroundPlaybackEnabled", true)
        ReflectionHelpers.setField(service, "playbackRequested", true)
        ReflectionHelpers.setField(service, "hasStablePlayback", true)
        ReflectionHelpers.setField(service, "currentChannelLogin", "alpha")
        ReflectionHelpers.setField(service, "currentLivestreamId", "123")
        ReflectionHelpers.setField(service, "currentUrl", "https://example.test/stream.m3u8")
        return service to database
    }

    @Test
    fun backgroundEndCompletesAfterForegroundRebind() {
        val events = mutableListOf<String>()
        val (service, database) = endedBackgroundService(events)
        try {
            val result = CompletableDeferred<IvsPlayerService.BackgroundEndProbe>()
            assertTrue(service.checkBackgroundEnd { result.await() })
            service.onBind(null)
            service.setBackgroundPlaybackEnabled(false)
            assertFalse(service.shouldRecoverLiveEndInFragment())
            result.complete(IvsPlayerService.BackgroundEndProbe.Live("123", "https://example.test/fresh.m3u8"))
            org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf("load", "play"), events)
            assertEquals("https://example.test/fresh.m3u8", service.currentUrl)
            assertFalse(service.isBackgroundEndCheckActive())
            assertTrue(service.shouldRecoverLiveEndInFragment())
        } finally {
            database.close()
        }
    }

    @Test
    fun backgroundEndInterruptedByFocusLossRechecksOnGainAfterRebind() {
        val fresh = "https://example.test/fresh.m3u8"
        val replacement = "https://example.test/new.m3u8"
        fun checkResume(expected: List<String>, interrupt: (IvsPlayerService) -> Unit = {}) {
            val events = mutableListOf<String>()
            val urls = mutableListOf<String>()
            val (service, database) = endedBackgroundService(events, urls)
            try {
                val main = org.robolectric.Shadows.shadowOf(Looper.getMainLooper())
                val focus = ReflectionHelpers.getField<AudioManager.OnAudioFocusChangeListener>(service, "audioFocusChangeListener")
                val pending = CompletableDeferred<KickChannelResponse>()
                ReflectionHelpers.setField(service.kickRepository, "inFlightChannelRequests", mutableMapOf("alpha" to pending))
                assertTrue(service.checkBackgroundEnd())
                main.idle()
                assertTrue(service.isBackgroundEndCheckActive())
                focus.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
                service.onBind(null)
                service.setBackgroundPlaybackEnabled(false)
                main.idle()
                assertTrue(events.isEmpty())
                interrupt(service)
                focus.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
                main.idle()
                pending.complete(KickChannelResponse(livestream = KickChannelLivestream(id = 123, playbackUrl = fresh)))
                main.idleFor(2, TimeUnit.SECONDS)
                assertEquals(expected, urls)
                assertEquals(expected.flatMap { listOf("load", "play") }, events)
            } finally {
                database.close()
            }
        }
        checkResume(listOf(fresh))
        checkResume(emptyList()) { it.pause(clearPlaybackRequest = true) }
        checkResume(listOf(replacement)) { it.playStream(replacement, null, null, null, channelLogin = "beta") }
    }

    @Test
    fun missingBroadcastIdRequiresMatchingStartBeforeAdoptingAnotherUrl() {
        val fresh = "https://example.test/fresh.m3u8"
        fun checkProbe(start: Long?, expected: List<String>) {
            val urls = mutableListOf<String>()
            val (service, database) = endedBackgroundService(mutableListOf(), urls)
            try {
                ReflectionHelpers.setField(service, "currentLivestreamId", null)
                ReflectionHelpers.setField(service, "startedAtMs", 120_000L)
                assertTrue(service.checkBackgroundEnd { IvsPlayerService.BackgroundEndProbe.Live("456", fresh, start) })
                org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
                assertEquals(expected, urls)
            } finally {
                database.close()
            }
        }
        checkProbe(null, listOf("https://example.test/stream.m3u8"))
        checkProbe(120_000L, listOf(fresh))
        checkProbe(150_000L, emptyList())
    }

    @Test
    fun backgroundEndDoesNotPlayTheNextBroadcast() {
        val events = mutableListOf<String>()
        val (service, database) = endedBackgroundService(events)
        try {
            assertTrue(
                service.checkBackgroundEnd {
                    IvsPlayerService.BackgroundEndProbe.Live("456", "https://example.test/next.m3u8")
                }
            )
            org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertTrue(events.isEmpty())
            assertFalse(service.isPlaybackRequested())
            assertNull(service.currentUrl)
        } finally {
            database.close()
        }
    }

    @Test
    fun backgroundEndRetriesSameBroadcastWithBackoffAndRespectsPause() {
        val events = mutableListOf<String>()
        val loadedUrls = mutableListOf<String>()
        val (service, database) = endedBackgroundService(events, loadedUrls)
        try {
            val main = org.robolectric.Shadows.shadowOf(Looper.getMainLooper())
            val result = CompletableDeferred<IvsPlayerService.BackgroundEndProbe>()
            assertTrue(service.checkBackgroundEnd { result.await() })
            assertTrue(service.checkBackgroundEnd { error("duplicate check") })
            ReflectionHelpers.setField(service, "isPaused", true)
            result.complete(IvsPlayerService.BackgroundEndProbe.Live("123", "https://example.test/fresh.m3u8"))
            main.idle()
            assertTrue(events.isEmpty())
            ReflectionHelpers.setField(service, "isPaused", false)
            assertTrue(
                service.checkBackgroundEnd {
                    IvsPlayerService.BackgroundEndProbe.Live("123", "https://example.test/fresh.m3u8")
                }
            )
            main.idle()
            assertEquals(listOf("load", "play"), events)
            assertEquals(listOf("https://example.test/fresh.m3u8"), loadedUrls)
            assertEquals("https://example.test/fresh.m3u8", service.currentUrl)
            assertTrue(service.checkBackgroundEnd { IvsPlayerService.BackgroundEndProbe.TransientError })
            main.idle()
            assertEquals(1, loadedUrls.size)
            main.idleFor(1, TimeUnit.SECONDS)
            assertEquals(listOf("load", "play", "load", "play"), events)
            assertFalse(service.checkBackgroundEnd { error("retry loop") })
        } finally {
            database.close()
        }
    }

    @Test
    fun backgroundEndHandlesTransientErrorWithoutStoppingPlayback() {
        val events = mutableListOf<String>()
        val loadedUrls = mutableListOf<String>()
        val (service, database) = endedBackgroundService(events, loadedUrls)
        try {
            assertTrue(service.checkBackgroundEnd { IvsPlayerService.BackgroundEndProbe.TransientError })
            org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf("load", "play"), events)
            assertEquals(listOf("https://example.test/stream.m3u8"), loadedUrls)
            assertTrue(service.isPlaybackRequested())
        } finally {
            database.close()
        }
    }

    @Test
    fun backgroundEndKeepsSessionActiveAndBufferingWhileProbeInFlight() {
        val events = mutableListOf<String>()
        val (service, database) = endedBackgroundService(events)
        try {
            val player = ReflectionHelpers.getField<Player>(service, "player")
            val result = CompletableDeferred<IvsPlayerService.BackgroundEndProbe>()
            assertTrue(service.checkBackgroundEnd { result.await() })
            assertTrue(service.isBackgroundEndCheckActive())
            assertEquals(
                android.media.session.PlaybackState.STATE_BUFFERING,
                service.resolveMediaPlaybackState(player, error = false),
            )
            result.complete(IvsPlayerService.BackgroundEndProbe.Offline)
            org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertFalse(service.isPlaybackRequested())
            assertEquals(
                android.media.session.PlaybackState.STATE_STOPPED,
                service.resolveMediaPlaybackState(player, error = false),
            )
        } finally {
            database.close()
        }
    }

    private fun playerError() = com.amazonaws.ivs.player.PlayerException::class.java
        .getDeclaredConstructor(com.amazonaws.ivs.player.ErrorType::class.java, String::class.java)
        .apply { isAccessible = true }
        .newInstance(com.amazonaws.ivs.player.ErrorType.ERROR, "failed")

    @Test
    fun backgroundErrorDuringTemporaryFocusLossWaitsForGainAndHonorsManualPause() {
        val events = mutableListOf<String>()
        val (service, database) = endedBackgroundService(events) { Player.State.READY }
        try {
            val focus = ReflectionHelpers.getField<AudioManager.OnAudioFocusChangeListener>(service, "audioFocusChangeListener")
            val main = org.robolectric.Shadows.shadowOf(Looper.getMainLooper())
            focus.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
            service.handlePlayerError(playerError())
            main.idleFor(3, TimeUnit.SECONDS)
            assertTrue(events.isEmpty())
            assertTrue(service.isPlaybackRequested())
            focus.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
            main.idle()
            assertEquals(listOf("load", "play"), events)

            events.clear()
            focus.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
            service.handlePlayerError(playerError())
            service.pause(clearPlaybackRequest = true)
            focus.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
            main.idle()
            assertFalse(service.isPlaybackRequested())
            assertTrue(events.isEmpty())
        } finally {
            database.close()
        }
    }

    @Test
    fun pendingErrorSurvivesFocusLossBeforeAndAfterRetryDeadline() {
        fun checkFocus(waitSeconds: Long, manualPause: Boolean) {
            val events = mutableListOf<String>()
            val (service, database) = endedBackgroundService(events) { Player.State.IDLE }
            try {
                val focus = ReflectionHelpers.getField<AudioManager.OnAudioFocusChangeListener>(service, "audioFocusChangeListener")
                val main = org.robolectric.Shadows.shadowOf(Looper.getMainLooper())
                service.handlePlayerError(playerError())
                focus.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
                assertFalse(service.canResumeAfterBackground())
                assertFalse(service.needsEmptyPlayerRecovery())
                main.idleFor(waitSeconds, TimeUnit.SECONDS)
                assertTrue(events.isEmpty())
                if (manualPause) service.pause(clearPlaybackRequest = true)
                focus.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
                main.idleFor(2, TimeUnit.SECONDS)
                assertEquals(if (manualPause) emptyList() else listOf("load", "play"), events)
            } finally {
                database.close()
            }
        }
        for (wait in listOf(0L, 2L)) {
            checkFocus(wait, manualPause = false)
            checkFocus(wait, manualPause = true)
        }
    }

    @Test
    fun delayedRetrySurvivesRebindUntilRecoveryPauseOrReplacement() {
        fun checkRetry(nextState: Player.State, rebind: Boolean, expected: List<String>, interrupt: (IvsPlayerService) -> Unit = {}) {
            val events = mutableListOf<String>()
            val urls = mutableListOf<String>()
            var state = Player.State.IDLE
            val (service, database) = endedBackgroundService(events, urls) { state }
            try {
                val player = requireNotNull(service.player)
                ReflectionHelpers.callInstanceMethod<Unit>(
                    service, "registerPlayerListener", ReflectionHelpers.ClassParameter.from(Player::class.java, player),
                )
                val listener = ReflectionHelpers.getField<Player.Listener>(service, "servicePlayerListener")
                listener.onError(playerError())
                listener.onStateChanged(Player.State.IDLE)
                assertEquals(android.media.session.PlaybackState.STATE_BUFFERING, service.resolveMediaPlaybackState(player))
                if (rebind) {
                    service.onBind(null)
                    service.setBackgroundPlaybackEnabled(false)
                    assertFalse(service.needsEmptyPlayerRecovery())
                }
                state = nextState
                listener.onStateChanged(state)
                interrupt(service)
                org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idleFor(2, TimeUnit.SECONDS)
                assertEquals(expected, urls)
                assertEquals(expected.flatMap { listOf("load", "play") }, events)
                if (urls.isNotEmpty()) {
                    state = Player.State.PLAYING
                    listener.onStateChanged(state)
                    assertEquals(android.media.session.PlaybackState.STATE_PLAYING, service.resolveMediaPlaybackState(player))
                }
            } finally {
                database.close()
            }
        }
        val original = "https://example.test/stream.m3u8"
        val replacement = "https://example.test/new.m3u8"
        checkRetry(Player.State.IDLE, false, listOf(original))
        checkRetry(Player.State.PLAYING, false, emptyList())
        for (state in listOf(Player.State.IDLE, Player.State.READY)) {
            checkRetry(state, true, listOf(original))
            checkRetry(state, true, emptyList()) { it.pause(clearPlaybackRequest = true) }
            checkRetry(state, true, listOf(replacement)) { it.playStream(replacement, null, null, null, channelLogin = "beta") }
        }
    }

    @Test
    fun backgroundErrorExhaustedRetriesStopsPlaybackCleanly() {
        val events = mutableListOf<String>()
        val (service, database) = endedBackgroundService(events)
        try {
            ReflectionHelpers.setField(service, "retryCount", 2)
            service.handlePlayerError(playerError())
            assertFalse(service.isPlaybackRequested())
            assertNull(service.currentUrl)
        } finally {
            database.close()
        }
    }

    private fun stubIvsListener(): Player.Listener = object : Player.Listener() {
        override fun onCue(cue: com.amazonaws.ivs.player.Cue) = Unit
        override fun onDurationChanged(duration: Long) = Unit
        override fun onStateChanged(state: Player.State) = Unit
        override fun onError(exception: com.amazonaws.ivs.player.PlayerException) = Unit
        override fun onRebuffering() = Unit
        override fun onSeekCompleted(position: Long) = Unit
        override fun onVideoSizeChanged(width: Int, height: Int) = Unit
        override fun onQualityChanged(quality: com.amazonaws.ivs.player.Quality) = Unit
    }

    private fun createTestPlayerViewModel(
        service: IvsPlayerService,
        database: AppDatabase,
        positionScope: CoroutineScope,
        executor: java.util.concurrent.ExecutorService,
    ): PlayerViewModel {
        val app = RuntimeEnvironment.getApplication()
        val follows = LocalFollowChannelRepository(database.localFollowsChannel(), database)
        val notifications = NotificationUsersRepository(
            app, database.notificationsDao(), service.kickRepository, dagger.Lazy { error("Unused FCM") },
        )
        return PlayerViewModel(
            KickPublicApiRepository(null, null, executor, OkHttpClient(), Json { ignoreUnknownKeys = true }),
            service.kickRepository,
            follows,
            service.shownNotificationsRepository,
            notifications,
            service.playerRepository,
            com.xtrakick.app.repository.BookmarksRepository(database.bookmarks(), database.videos()),
            com.xtrakick.app.repository.OfflineRepository(database.videos(), database.localFollowsChannel(), database.bookmarks()),
            service.positionWriter,
            com.xtrakick.app.repository.KickFollowActions(app, follows, service.kickRepository, positionScope, notifications),
        )
    }

    @Test
    fun onStopDetachesFragmentListenerBeforeSurfaceDetach() {
        val callOrder = mutableListOf<String>()
        val (service, database) = createTestIvsPlayerService()
        val positionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val context = android.view.ContextThemeWrapper(RuntimeEnvironment.getApplication(), com.xtrakick.app.R.style.BaseDarkTheme)
            val binding = com.xtrakick.app.databinding.FragmentPlayerBinding.inflate(android.view.LayoutInflater.from(context))
            val fragment = IvsPlayerFragment()
            ReflectionHelpers.setField(fragment, "_binding", binding)
            ReflectionHelpers.setField(fragment, "playbackService", service)
            ReflectionHelpers.setField(fragment, "currentUrl", "https://example.test/stream.m3u8")
            ReflectionHelpers.setField(fragment, "backgroundAudioTransitionRequested", true)
            ReflectionHelpers.setField(fragment, "playerListener", stubIvsListener())
            val player = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, args ->
                when (method.name) {
                    "getState" -> Player.State.PLAYING
                    "removeListener" -> {
                        callOrder.add("removeListener")
                        null
                    }
                    "setSurface" -> {
                        if (args?.firstOrNull() == null) callOrder.add("detachSurface")
                        null
                    }
                    else -> null
                }
            } as Player
            ReflectionHelpers.setField(service, "player", player)
            ReflectionHelpers.setField(service, "playbackRequested", true)
            ReflectionHelpers.setField(service, "surfaceAttached", true)
            ReflectionHelpers.setField(service, "currentUrl", "https://example.test/stream.m3u8")
            ReflectionHelpers.setField(fragment, "prefs", RuntimeEnvironment.getApplication().prefs())
            ReflectionHelpers.setField(fragment, "viewModel\$delegate", lazyOf(createTestPlayerViewModel(service, database, positionScope, executor)))

            fragment.onStop()

            val removeIdx = callOrder.indexOf("removeListener")
            val detachIdx = callOrder.indexOf("detachSurface")
            assertTrue("Expected removeListener before detachSurface, got $callOrder", removeIdx in 0 until detachIdx)
            assertNull(ReflectionHelpers.getField(fragment, "playerListener"))
            assertTrue(ReflectionHelpers.getField(service, "backgroundPlaybackEnabled"))
            assertTrue(service.isPlaybackRequested())
        } finally {
            positionScope.cancel()
            executor.shutdownNow()
            database.close()
        }
    }

    @Test
    fun surfaceDestroyedWhileStartedThenResumeReattachesListenerAndClearsBackgroundFlag() {
        val events = mutableListOf<String>()
        val (service, database) = createTestIvsPlayerService()
        val positionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val context = android.view.ContextThemeWrapper(RuntimeEnvironment.getApplication(), com.xtrakick.app.R.style.BaseDarkTheme)
            val binding = com.xtrakick.app.databinding.FragmentPlayerBinding.inflate(android.view.LayoutInflater.from(context))
            val fragment = IvsPlayerFragment()
            val listener = stubIvsListener()
            ReflectionHelpers.setField(fragment, "_binding", binding)
            ReflectionHelpers.setField(fragment, "playbackService", service)
            ReflectionHelpers.setField(fragment, "playerListener", listener)
            val player = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, _ ->
                when (method.name) {
                    "getState" -> Player.State.PLAYING
                    "removeListener" -> {
                        events.add("removeListener")
                        null
                    }
                    "addListener" -> {
                        events.add("addListener")
                        null
                    }
                    else -> null
                }
            } as Player
            ReflectionHelpers.setField(service, "player", player)
            ReflectionHelpers.setField(service, "playbackRequested", true)
            ReflectionHelpers.setField(service, "currentUrl", "https://example.test/stream.m3u8")
            ReflectionHelpers.setField(fragment, "prefs", RuntimeEnvironment.getApplication().prefs())
            ReflectionHelpers.setField(fragment, "viewModel\$delegate", lazyOf(createTestPlayerViewModel(service, database, positionScope, executor)))

            // Simulate surfaceDestroyed() firing while STARTED (user started minimize gesture), then cancelling back to onResume().
            val lifecycle = fragment.lifecycle as androidx.lifecycle.LifecycleRegistry
            lifecycle.currentState = androidx.lifecycle.Lifecycle.State.STARTED
            ReflectionHelpers.setField(fragment, "detachedEarlyListener", listener)
            ReflectionHelpers.setField(fragment, "playerListener", null)
            service.setBackgroundPlaybackEnabled(true)

            fragment.onResume()

            assertEquals(listOf("addListener"), events)
            assertEquals(listener, ReflectionHelpers.getField(fragment, "playerListener"))
            assertNull(ReflectionHelpers.getField(fragment, "detachedEarlyListener"))
            assertFalse(ReflectionHelpers.getField(service, "backgroundPlaybackEnabled"))
        } finally {
            positionScope.cancel()
            executor.shutdownNow()
            database.close()
        }
    }

    private fun createTestIvsPlayerService(): Pair<IvsPlayerService, AppDatabase> {
        val service = Robolectric.buildService(IvsPlayerService::class.java).get()
        val context = RuntimeEnvironment.getApplication()
        val executor = Executors.newSingleThreadExecutor()
        val json = Json { ignoreUnknownKeys = true }
        val client = OkHttpClient.Builder().addInterceptor { error("Unexpected network request") }.build()
        val auth = AuthRepository(null, null, executor, client, json)
        val kick = KickRepository(
            context, client, null, executor, json, auth,
            KickOfficialApiClient(context, client, json),
        )
        service.kickRepository = kick
        service.rewardsRepository = KickRewardsRepository(kick, json)
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val publicApi = KickPublicApiRepository(null, null, executor, client, json)
        val follows = LocalFollowChannelRepository(database.localFollowsChannel(), database)
        val notifications = NotificationUsersRepository(
            context, database.notificationsDao(), kick, dagger.Lazy { error("Unused FCM") },
        )
        service.shownNotificationsRepository = ShownNotificationsRepository(
            context, database.shownNotificationsDao(), kick, publicApi, notifications, follows,
        )
        service.playerRepository = PlayerRepository(
            context, null, null, executor, client, json, kick, database.recentEmotes(), database.videoPositions(),
        )
        service.positionWriter = PlaybackPositionWriter(CoroutineScope(SupervisorJob() + Dispatchers.IO))
        return service to database
    }

    private fun playbackRequestedField(): Field {
        return IvsPlayerService::class.java.getDeclaredField("playbackRequested").apply {
            isAccessible = true
        }
    }

    @Test
    fun sleepTimerStopsBackgroundPlaybackAndCanBeCanceled() {
        val (service, db) = createTestIvsPlayerService()
        try {
            val requested = playbackRequestedField()
            val looper = org.robolectric.Shadows.shadowOf(Looper.getMainLooper())
            service.setBackgroundPlaybackEnabled(true)
            requested.setBoolean(service, true)
            service.setSleepTimer(1_000)
            service.setSleepTimer(0)
            looper.idleFor(1_000, TimeUnit.MILLISECONDS)
            assertTrue(requested.getBoolean(service))

            service.setSleepTimer(1_000)
            looper.idleFor(1_000, TimeUnit.MILLISECONDS)
            assertFalse(requested.getBoolean(service))
            assertFalse(service.isBackgroundPlaybackEnabled())
        } finally {
            db.close()
        }
    }

    @Test
    fun taskRemovedStopsPlaybackEvenWhenBackgroundPlaybackWasEnabled() {
        val (service, db) = createTestIvsPlayerService()
        try {
            service.setBackgroundPlaybackEnabled(true)
            val field = playbackRequestedField()
            field.setBoolean(service, true)

            service.onTaskRemoved(null)

            assertFalse(service.isBackgroundPlaybackEnabled())
            assertFalse(field.getBoolean(service))
        } finally {
            db.close()
        }
    }

    @Test
    fun taskRemovedPreservesPlaybackWhenPipDismissedWithBackgroundAudio() {
        val (service, db) = createTestIvsPlayerService()
        try {
            service.setBackgroundPlaybackEnabled(true)
            val field = playbackRequestedField()
            field.setBoolean(service, true)
            service.markPipDismissedWithBackgroundAudio()

            service.onTaskRemoved(null)

            assertTrue(service.isBackgroundPlaybackEnabled())
            assertTrue(field.getBoolean(service))
            assertEquals(0L, service.pipDismissedWithBackgroundAudioAtMs)
        } finally {
            db.close()
        }
    }

    @Test
    fun taskRemovedStopsPlaybackWhenPipDismissHandoffExpired() {
        val (service, db) = createTestIvsPlayerService()
        try {
            service.setBackgroundPlaybackEnabled(true)
            val field = playbackRequestedField()
            field.setBoolean(service, true)
            service.pipDismissedWithBackgroundAudioAtMs = SystemClock.elapsedRealtime() - 60_000

            service.onTaskRemoved(null)

            assertFalse(service.isBackgroundPlaybackEnabled())
            assertFalse(field.getBoolean(service))
        } finally {
            db.close()
        }
    }

    @Test
    fun changeVolumeDoesNotOverwritePlayerVolumePrefWhenVolumeIsReduced() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        val fragment = IvsPlayerFragment()
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(activity)
        prefs.edit().putInt(AppConstants.PLAYER_VOLUME, 100).commit()

        PlayerFragment::class.java.superclass!!.getDeclaredField("componentContext").apply {
            isAccessible = true
            set(fragment, ContextWrapper(activity))
        }
        PlayerFragment::class.java.getDeclaredField("prefs").apply {
            isAccessible = true
            set(fragment, prefs)
        }
        PlayerFragment::class.java.getDeclaredField("isVolumeReduced").apply {
            isAccessible = true
            setBoolean(fragment, true)
        }

        fragment.changeVolume(0f)

        assertEquals(100, prefs.getInt(AppConstants.PLAYER_VOLUME, -1))
    }

    @Test
    fun closeResetsVolumeReductionState() {
        val fragment = IvsPlayerFragment()
        val isReducedField = PlayerFragment::class.java.getDeclaredField("isVolumeReduced").apply {
            isAccessible = true
            setBoolean(fragment, true)
        }
        val preMuteField = PlayerFragment::class.java.getDeclaredField("preMuteVolume").apply {
            isAccessible = true
            set(fragment, 0.8f)
        }

        fragment.close()

        assertFalse(isReducedField.getBoolean(fragment))
        assertNull(preMuteField.get(fragment))
    }

    @Test
    fun toggleMute_withLowInitialVolumeAndNonZeroDuck_doesNotBlastTo100Percent() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        val fragment = IvsPlayerFragment()
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(activity)
        prefs.edit()
            .putInt(AppConstants.PLAYER_VOLUME, 15)
            .putInt(AppConstants.PIP_REDUCED_VOLUME_LEVEL, 20)
            .commit()

        PlayerFragment::class.java.superclass!!.getDeclaredField("componentContext").apply {
            isAccessible = true
            set(fragment, ContextWrapper(activity))
        }
        PlayerFragment::class.java.getDeclaredField("prefs").apply {
            isAccessible = true
            set(fragment, prefs)
        }

        // Initially at 15% volume (< 20% duck target).
        // First toggle: should duck/mute (NOT treat as already ducked).
        fragment.toggleMute()

        val isReducedField = PlayerFragment::class.java.getDeclaredField("isVolumeReduced").apply { isAccessible = true }
        assertTrue(isReducedField.getBoolean(fragment))

        // Second toggle: should restore to 15% (NOT blast to 100%).
        fragment.toggleMute()

        assertFalse(isReducedField.getBoolean(fragment))
        val preMuteField = PlayerFragment::class.java.getDeclaredField("preMuteVolume").apply { isAccessible = true }
        assertNull(preMuteField.get(fragment))
    }

    @Test
    fun changeVolume_fromUserBelowDuckLevel_clearsVolumeReducedState() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        val fragment = IvsPlayerFragment()
        val prefs = androidx.preference.PreferenceManager.getDefaultSharedPreferences(activity)
        prefs.edit()
            .putInt(AppConstants.PLAYER_VOLUME, 100)
            .putInt(AppConstants.PIP_REDUCED_VOLUME_LEVEL, 20)
            .commit()

        PlayerFragment::class.java.superclass!!.getDeclaredField("componentContext").apply {
            isAccessible = true
            set(fragment, ContextWrapper(activity))
        }
        PlayerFragment::class.java.getDeclaredField("prefs").apply {
            isAccessible = true
            set(fragment, prefs)
        }
        val isReducedField = PlayerFragment::class.java.getDeclaredField("isVolumeReduced").apply {
            isAccessible = true
            setBoolean(fragment, true)
        }

        // User sets slider to 10% (< 20% duck target)
        fragment.changeVolume(0.10f, fromUser = true)

        assertFalse(isReducedField.getBoolean(fragment))
        assertEquals(10, prefs.getInt(AppConstants.PLAYER_VOLUME, -1))
    }

    @Test
    fun audioFocusGain_whenUserMutedWhileDucked_preservesMute() {
        val (service, db) = createTestIvsPlayerService()
        try {
            val volumeField = IvsPlayerService::class.java.getDeclaredField("volumeBeforeDuck").apply { isAccessible = true }
            volumeField.set(service, 1.0f)

            // User mutes while focus is lost/ducked
            service.onUserVolumeChanged(0f)

            // volumeBeforeDuck must be invalidated so focus gain doesn't unmute
            assertNull(volumeField.get(service))
        } finally {
            db.close()
        }
    }

    @Test
    fun repeatedDuckingIsRestoredWhenAudioFocusIsAbandoned() {
        val service = Robolectric.buildService(IvsPlayerService::class.java).get()
        val volumeChanges = mutableListOf<Float>()
        var volume = 0.5f
        val player = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, args ->
            when (method.name) {
                "getVolume" -> volume
                "setVolume" -> {
                    volume = args!![0] as Float
                    volumeChanges += volume
                    null
                }
                else -> null
            }
        } as Player
        ReflectionHelpers.setField(service, "player", player)
        val focus = ReflectionHelpers.getField<android.media.AudioManager.OnAudioFocusChangeListener>(service, "audioFocusChangeListener")
        focus.onAudioFocusChange(android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
        focus.onAudioFocusChange(android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        ReflectionHelpers.callInstanceMethod<Unit>(service, "abandonAudioFocus")
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf(0.1f, 0.5f), volumeChanges)
    }

    @Test
    fun savedInstanceState_retainsVolumeReductionState() {
        val fragment = IvsPlayerFragment()
        PlayerFragment::class.java.getDeclaredField("isVolumeReduced").apply {
            isAccessible = true
            setBoolean(fragment, true)
        }
        PlayerFragment::class.java.getDeclaredField("preMuteVolume").apply {
            isAccessible = true
            set(fragment, 0.45f)
        }

        val bundle = Bundle()
        fragment.onSaveInstanceState(bundle)

        val restoredFragment = IvsPlayerFragment()
        val isReducedField = PlayerFragment::class.java.getDeclaredField("isVolumeReduced").apply { isAccessible = true }
        val preMuteField = PlayerFragment::class.java.getDeclaredField("preMuteVolume").apply { isAccessible = true }

        restoredFragment.restoreVolumeReductionState(bundle)

        assertTrue(isReducedField.getBoolean(restoredFragment))
        assertEquals(0.45f, preMuteField.get(restoredFragment))
    }

    private fun createLiveTestIvsService(): Triple<IvsPlayerService, AppDatabase, CoroutineScope> {
        val (service, db) = createTestIvsPlayerService()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        service.positionWriter = PlaybackPositionWriter(scope)
        return Triple(service, db, scope)
    }

    @Test
    fun livePlayStreamRolloverPauseAndStopSavesPositionsViaRealHandlers() {
        val (service, db, scope) = createLiveTestIvsService()
        try {
            var state = Player.State.IDLE
            val latencyMs = 3_000L
            val mockPlayer = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, _ ->
                when (method.name) {
                    "getState" -> state
                    "getLiveLatency" -> latencyMs
                    "getPosition" -> 0L
                    "getPlaybackRate" -> 1f
                    else -> null
                }
            } as Player
            ReflectionHelpers.setField(service, "player", mockPlayer)
            val now = System.currentTimeMillis()
            val streamAStart = now - 600_000L
            service.playStream(
                url = "https://stream.kick.com/a.m3u8",
                title = "Stream A",
                channelName = "Alpha",
                channelLogo = null,
                streamStartedAtMs = null,
                channelId = "1",
                livestreamId = null,
                channelLogin = "alpha",
            )
            state = Player.State.PLAYING
            service.handleLivePositionStateChange(Player.State.PLAYING)

            // Cross-channel update from Stream B must be rejected and must NOT contaminate Stream B
            service.updateStreamMetadata("222", now - 30_000L, expectedChannelLogin = "beta")
            val rejectedB = runBlocking(Dispatchers.IO) {
                ReflectionHelpers.getField<Job?>(service.positionWriter, "tail")?.join()
                db.videoPositions().getByIds(listOf("222"))
            }
            assertTrue("Wrong-channel update must not write Stream A under Stream B's ID", rejectedB.isEmpty())

            // Metadata arriving after the pause recovers the last watched frame.
            service.pause(clearPlaybackRequest = true)
            state = Player.State.READY
            service.handleLivePositionStateChange(Player.State.READY)
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMinutes(5))
            service.updateStreamMetadata("111", streamAStart, expectedChannelLogin = "alpha")
            val savedA = runBlocking(Dispatchers.IO) {
                ReflectionHelpers.getField<Job?>(service.positionWriter, "tail")?.join()
                db.videoPositions().getByIds(listOf("111")).singleOrNull()?.position
            }
            assertTrue("Expected ~597s for Stream A, got $savedA", savedA != null && savedA in 590_000L..605_000L)

            // Polling sees the new broadcast while IVS still plays the old source.
            service.play()
            state = Player.State.PLAYING
            service.handleLivePositionStateChange(Player.State.PLAYING)
            val streamRolloverStart = System.currentTimeMillis() - 15_000L
            service.updateStreamMetadata("333", streamRolloverStart, expectedChannelLogin = "alpha")
            assertTrue(runBlocking(Dispatchers.IO) { db.videoPositions().getByIds(listOf("333")).isEmpty() })
            service.playStream(
                url = "https://stream.kick.com/restarted.m3u8",
                title = "Restarted",
                channelName = "Alpha",
                channelLogo = null,
                streamStartedAtMs = streamRolloverStart,
                livestreamId = "333",
                channelLogin = "alpha",
            )
            service.saveLivePosition(force = true)
            assertTrue(runBlocking(Dispatchers.IO) { db.videoPositions().getByIds(listOf("333")).isEmpty() })
            service.handleLivePositionStateChange(Player.State.PLAYING)
            service.saveLivePosition(force = true)
            val (flushedA, savedRollover) = runBlocking(Dispatchers.IO) {
                ReflectionHelpers.getField<Job?>(service.positionWriter, "tail")?.join()
                db.videoPositions().getByIds(listOf("111")).singleOrNull()?.position to
                    db.videoPositions().getByIds(listOf("333")).singleOrNull()?.position
            }
            assertTrue("Expected the old broadcast to retain progress, got $flushedA", flushedA != null && flushedA >= 590_000L)
            assertTrue("Expected ~12s for rolled-over 333 (not 597s), got $savedRollover", savedRollover != null && savedRollover in 5_000L..25_000L)

            // Switching directly to Stream B saves 333 and resets tracking so unplayed Stream B writes nothing
            val streamBStart = System.currentTimeMillis() - 60_000L
            state = Player.State.IDLE
            service.playStream(
                url = "https://stream.kick.com/b.m3u8",
                title = "Stream B",
                channelName = "Beta",
                channelLogo = null,
                streamStartedAtMs = streamBStart,
                channelId = "2",
                livestreamId = "222",
                channelLogin = "beta",
            )
            val unplayedB = runBlocking(Dispatchers.IO) {
                ReflectionHelpers.getField<Job?>(service.positionWriter, "tail")?.join()
                db.videoPositions().getByIds(listOf("222"))
            }
            assertTrue("Unplayed Stream B should not have a saved position yet", unplayedB.isEmpty())

            // Stream B plays, pauses (freezes position), wall clock advances, then stops
            state = Player.State.PLAYING
            service.handleLivePositionStateChange(Player.State.PLAYING)
            service.pause(clearPlaybackRequest = true)
            val pausedB = runBlocking(Dispatchers.IO) {
                ReflectionHelpers.getField<Job?>(service.positionWriter, "tail")?.join()
                db.videoPositions().getByIds(listOf("222")).singleOrNull()?.position
            }
            assertTrue("Expected ~57s for Stream B, got $pausedB", pausedB != null && pausedB in 50_000L..65_000L)

            state = Player.State.READY
            service.handleLivePositionStateChange(Player.State.READY)
            ReflectionHelpers.setField(service, "startedAtMs", streamBStart - 300_000L)
            service.stopPlayback()
            val afterStopB = runBlocking(Dispatchers.IO) {
                ReflectionHelpers.getField<Job?>(service.positionWriter, "tail")?.join()
                db.videoPositions().getByIds(listOf("222")).single().position
            }
            assertEquals(pausedB, afterStopB)

            // Disabling the preference prevents further live position saves
            service.prefs().edit().putBoolean(AppConstants.PLAYER_USE_VIDEOPOSITIONS, false).commit()
            service.playStream(
                url = "https://stream.kick.com/c.m3u8",
                title = "Stream C",
                channelName = "Gamma",
                channelLogo = null,
                streamStartedAtMs = System.currentTimeMillis() - 120_000L,
                channelId = "3",
                livestreamId = "999999",
                channelLogin = "gamma",
            )
            state = Player.State.PLAYING
            service.handleLivePositionStateChange(Player.State.PLAYING)
            service.stopPlayback()
            val disabledEntries = runBlocking(Dispatchers.IO) {
                ReflectionHelpers.getField<Job?>(service.positionWriter, "tail")?.join()
                db.videoPositions().getByIds(listOf("999999"))
            }
            assertTrue(disabledEntries.isEmpty())
        } finally {
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun ivsLiveRewindDoesNotOverwriteSavedPositionWithZeroBeforeSeekCompletes() {
        val (service, db, scope) = createLiveTestIvsService()
        try {
            var state = Player.State.PLAYING
            var positionMs = 0L
            val mockPlayer = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, _ ->
                when (method.name) {
                    "getState" -> state
                    "getLiveLatency" -> 2_000L
                    "getPosition" -> positionMs
                    "getPlaybackRate" -> 1f
                    else -> null
                }
            } as Player
            ReflectionHelpers.setField(service, "player", mockPlayer)
            val startedAtMs = System.currentTimeMillis() - 2_700_000L // 45m live
            service.playStream(
                url = "https://stream.kick.com/live.m3u8",
                title = "Live",
                channelName = "Alpha",
                channelLogo = null,
                streamStartedAtMs = startedAtMs,
                channelId = "1",
                livestreamId = "111",
                channelLogin = "alpha",
            )
            service.handleLivePositionStateChange(Player.State.PLAYING)

            // Rewind 5m to 40m (2_400_000L); IVS initially reports position == 0L until seek completes
            service.playStream(
                url = "https://stream.kick.com/vod.m3u8",
                title = "Live",
                channelName = "Alpha",
                channelLogo = null,
                streamStartedAtMs = startedAtMs,
                channelId = "1",
                livestreamId = "111",
                channelLogin = "alpha",
                isLiveRewound = true,
                initialRewindPositionMs = 2_400_000L,
            )
            // Drive real state transitions while player.position is still 0L
            positionMs = 0L
            state = Player.State.PLAYING
            service.handleLivePositionStateChange(Player.State.PLAYING)
            service.saveLivePosition(force = false)
            state = Player.State.BUFFERING
            service.handleLivePositionStateChange(Player.State.BUFFERING)

            val duringRewindSeek = runBlocking(Dispatchers.IO) {
                ReflectionHelpers.getField<Job?>(service.positionWriter, "tail")?.join()
                db.videoPositions().getByIds(listOf("111")).single().position
            }
            assertEquals(2_400_000L, duringRewindSeek)

            // Real onSeekCompleted clears pending seek; advancing to 41m and stopping saves 41m
            service.handleSeekCompleted(2_400_000L)
            service.saveLivePosition(force = true)
            val afterSeek = runBlocking(Dispatchers.IO) {
                ReflectionHelpers.getField<Job?>(service.positionWriter, "tail")?.join()
                db.videoPositions().getByIds(listOf("111")).single().position
            }
            assertEquals(2_400_000L, afterSeek)
            positionMs = 2_460_000L
            state = Player.State.PLAYING
            service.handleLivePositionStateChange(Player.State.PLAYING)
            service.updateStreamMetadata("222", System.currentTimeMillis() - 15_000L, expectedChannelLogin = "alpha")
            service.stopPlayback()
            val afterRewindStop = runBlocking(Dispatchers.IO) {
                ReflectionHelpers.getField<Job?>(service.positionWriter, "tail")?.join()
                db.videoPositions().getByIds(listOf("111")).single().position
            }
            assertEquals(2_460_000L, afterRewindStop)
            assertTrue(runBlocking(Dispatchers.IO) { db.videoPositions().getByIds(listOf("222")).isEmpty() })
        } finally {
            scope.cancel()
            db.close()
        }
    }

    @Test
    fun ivsServiceForegroundStartPromotesAndDefersStop() {
        val (service, database) = createTestIvsPlayerService()
        try {
            ReflectionHelpers.setField(service, "applicationHandler", Handler(Looper.getMainLooper()))
            val shadowService = Shadows.shadowOf(service)
            val mediaIntent = Intent(RuntimeEnvironment.getApplication(), IvsPlayerService::class.java).apply {
                action = Intent.ACTION_MEDIA_BUTTON
                putExtra(IvsPlayerService.EXTRA_STARTED_AS_FOREGROUND, true)
            }
            service.onStartCommand(mediaIntent, 0, 1)
            assertNotNull(shadowService.lastForegroundNotification)
            assertFalse(shadowService.isStoppedBySelf)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertTrue(shadowService.isStoppedBySelf)
        } finally {
            database.close()
        }
    }

    @Test
    fun ivsServiceForegroundStopPlaybackStopsActiveSessionAfterCommittingForeground() {
        val (service, database) = createTestIvsPlayerService()
        try {
            ReflectionHelpers.setField(service, "applicationHandler", Handler(Looper.getMainLooper()))
            ReflectionHelpers.setField(service, "currentUrl", "https://example.test/live.m3u8")
            ReflectionHelpers.setField(service, "playbackRequested", true)
            val shadowService = Shadows.shadowOf(service)
            val stopIntent = Intent(RuntimeEnvironment.getApplication(), IvsPlayerService::class.java).apply {
                action = IvsPlayerService.ACTION_STOP_PLAYBACK
                putExtra(IvsPlayerService.EXTRA_STARTED_AS_FOREGROUND, true)
            }
            service.onStartCommand(stopIntent, 0, 1)
            assertNotNull(shadowService.lastForegroundNotification)
            assertFalse(shadowService.isStoppedBySelf)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertTrue(shadowService.isStoppedBySelf)
            assertNull(service.currentUrl)
        } finally {
            database.close()
        }
    }
}
