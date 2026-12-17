package com.xtrakick.app.ui.player

import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.util.Base64
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.SurfaceHolder
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.room.Room
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import com.xtrakick.app.R
import com.xtrakick.app.databinding.FragmentPlayerBinding
import com.xtrakick.app.db.AppDatabase
import com.xtrakick.app.repository.AuthRepository
import com.xtrakick.app.repository.BookmarksRepository
import com.xtrakick.app.repository.KickAccountMutedUsersStore
import com.xtrakick.app.repository.KickOfficialApiClient
import com.xtrakick.app.repository.KickPublicApiRepository
import com.xtrakick.app.repository.KickRepository
import com.xtrakick.app.repository.LocalFollowChannelRepository
import com.xtrakick.app.repository.NotificationUsersRepository
import com.xtrakick.app.repository.OfflineRepository
import com.xtrakick.app.repository.PlayerRepository
import com.xtrakick.app.repository.ShownNotificationsRepository
import com.xtrakick.app.ui.main.MainActivity
import com.xtrakick.app.ui.main.MainViewModel
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.prefs
import kotlinx.serialization.json.Json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.schedule

@OptIn(UnstableApi::class)
@Config(application = Application::class, shadows = [Media3FragmentTest.RecordingController::class])
@RunWith(RobolectricTestRunner::class)
class Media3FragmentTest {
    @Test
    fun unchangedMetadataKeepsTheActiveWatchSession() {
        var playing = false
        val owner = KickViewerWatchOwner(kick, null, isRewardsEnabled = { true }, isPlaying = { playing })
        val job = Job()
        try {
            owner.setMetadata("42", "123", "channel")
            owner.javaClass.getDeclaredField("job").apply { isAccessible = true }.set(owner, job)
            playing = true
            owner.setMetadata("42", "123", "channel")
            assertTrue(job.isActive)
            playing = false
            owner.setMetadata("43", "124", "other")
            assertTrue(job.isCancelled)
        } finally {
            owner.release()
        }
    }

    private val appContext = RuntimeEnvironment.getApplication()
    private val controller = Shadow.newInstanceOf(MediaController::class.java)
    private val playback = Shadow.extract<RecordingController>(controller)
    private val database = Room.inMemoryDatabaseBuilder(appContext, AppDatabase::class.java).build()
    private val executor = Executors.newSingleThreadExecutor()
    private val json = Json { ignoreUnknownKeys = true }
    private val client = OkHttpClient.Builder().addInterceptor { error("Unexpected network request") }.build()
    private val auth = AuthRepository(null, null, executor, client, json)
    private val kick = KickRepository(
        appContext, client, null, executor, json, auth, KickOfficialApiClient(appContext, client, json),
    )
    private val publicApi = KickPublicApiRepository(null, null, executor, client, json)
    private val follows = LocalFollowChannelRepository(database.localFollowsChannel(), database)
    private val notifications = NotificationUsersRepository(
        appContext, database.notificationsDao(), kick, dagger.Lazy { error("Unused FCM") },
    )
    private val positionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val positionWriter = PlaybackPositionWriter(positionScope)
    private val playbackModel = PlayerViewModel(
        publicApi, kick, follows,
        ShownNotificationsRepository(appContext, database.shownNotificationsDao(), kick, publicApi, notifications, follows),
        notifications,
        PlayerRepository(
            appContext, null, null, executor, client, json, kick,
            database.recentEmotes(), database.videoPositions(),
        ),
        BookmarksRepository(database.bookmarks(), database.videos()),
        OfflineRepository(database.videos(), database.localFollowsChannel(), database.bookmarks()),
        positionWriter,
        com.xtrakick.app.repository.KickFollowActions(appContext, follows, kick, positionScope, notifications),
    )
    private val fragment = Media3Fragment().apply {
        val prefs = appContext.prefs()
        prefs.edit()
            .putBoolean(AppConstants.PLAYER_BACKGROUND_AUDIO, false)
            .putBoolean(AppConstants.PLAYER_BACKGROUND_AUDIO_LOCKED, false)
            .putBoolean(AppConstants.PLAYER_DISABLE_BACKGROUND_VIDEO, false)
            .commit()
        ReflectionHelpers.setField(this, "prefs", prefs)
        ReflectionHelpers.setField(this, "viewModel\$delegate", lazyOf(playbackModel))
        ReflectionHelpers.setField(this, "controllerFuture", Futures.immediateFuture(controller))
        val themedContext = ContextThemeWrapper(appContext, R.style.BaseDarkTheme)
        ReflectionHelpers.setField(this, "_binding", FragmentPlayerBinding.inflate(LayoutInflater.from(themedContext)))
    }

    @After
    fun close() {
        positionScope.cancel()
        database.close()
        executor.shutdownNow()
    }

    @Test
    fun chatOnlyReplayClockAdvancesAndSeeksWithoutPlayingVideo() {
        ReflectionHelpers.callInstanceMethod<Void>(fragment, "startChatOnlyClock",
            ReflectionHelpers.ClassParameter.from(Long::class.javaPrimitiveType, 30_000L))
        playbackModel.quality = "chat_only"
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(3))
        assertEquals(33_000L, fragment.getChatPosition())
        assertTrue(fragment.isChatPlaybackPlaying())
        fragment.seek(5_000L)
        assertEquals(5_000L, fragment.getChatPosition())
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(2))
        assertEquals(7_000L, fragment.getChatPosition())
        playbackModel.quality = "auto"
        assertEquals(fragment.getCurrentPosition(), fragment.getChatPosition())
    }

    @Test
    fun aSavedLiveRecordingStartsRewoundAndKeepsTheReturnToLiveUrl() {
        attachForModeChanges()
        ReflectionHelpers.setField(fragment, "componentContext", android.content.ContextWrapper(appContext))
        ReflectionHelpers.setField(fragment, "videoType", "stream")
        fragment.arguments = Bundle().apply {
            putString("type", "stream")
            putString("streamId", "123")
            putString("resolvedStreamUrl", "https://stream.kick.com/live/master.m3u8")
        }
        fragment.setInitialLiveRewind("https://stream.kick.com/recording/master.m3u8", 60_000L)
        ReflectionHelpers.callInstanceMethod<Void>(fragment, "startPlayer")
        assertTrue(playbackModel.isLiveRewound)
        val resume = playback.commands.last { it.customAction == PlaybackService.START_VIDEO }.customExtras
        assertEquals(60_000L, resume.getLong(PlaybackService.PLAYBACK_POSITION))
        assertTrue(resume.getBoolean(PlaybackService.LIVE_RECORDING))
        assertTrue(resume.getBoolean(PlaybackService.FORCE_VIDEO_SEEK))
        assertFalse(fragment.requireArguments().containsKey("initialRewindUrl"))
        val liveUrl = ReflectionHelpers.callInstanceMethod<String>(fragment, "prepareReturnToLive")
        assertFalse(playbackModel.isLiveRewound)
        assertEquals("https://stream.kick.com/live/master.m3u8", liveUrl)
    }

    @Test
    fun playAtTheRecordedEdgeDoesNotRestartTheRecording() {
        attachForModeChanges()
        playbackModel.isLiveRewound = true
        playback.state = androidx.media3.common.Player.STATE_ENDED
        playback.playRequested = false
        fragment.playPause()
        assertTrue(playback.playRequested)
        assertEquals(0, playback.defaultSeeks)
    }

    private fun attachForModeChanges(
        target: PlayerFragment = fragment,
        activity: androidx.fragment.app.FragmentActivity = org.robolectric.Robolectric.buildActivity(androidx.fragment.app.FragmentActivity::class.java).get(),
    ) {
        val host = object : androidx.fragment.app.FragmentHostCallback<androidx.fragment.app.FragmentActivity>(
            activity, android.os.Handler(Looper.getMainLooper()), 0,
        ) {
            override fun onGetHost() = activity
        }
        ReflectionHelpers.setField(target, "mHost", host)
        PlayerFragment::class.java.superclass!!.getDeclaredField("componentContext").apply {
            isAccessible = true
            set(target, android.content.ContextWrapper(activity))
        }
        val binding = ReflectionHelpers.getField<FragmentPlayerBinding>(fragment, "_binding")
        ReflectionHelpers.setField(target, "mView", binding.root)
        target.arguments = Bundle()
        target.networkMonitor = com.xtrakick.app.util.NetworkMonitor(appContext)
    }

    @Test fun playAfterVodErrorRequestsServiceRetryInsteadOfPreparingRejectedUrl() {
        attachForModeChanges()
        ReflectionHelpers.setField(fragment, "componentContext", android.content.ContextWrapper(appContext))
        ReflectionHelpers.setField(fragment, "videoType", "video")
        playback.error = androidx.media3.common.PlaybackException(
            "Forbidden", null, androidx.media3.common.PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
        )
        fragment.playPause()
        assertEquals(PlaybackService.RETRY_VOD, playback.commands.single().customAction)
        assertEquals(0, playback.prepares)
        assertTrue(playback.playRequested)
        fragment.playPause()
        assertFalse(playback.playRequested)
        assertEquals(1, playback.commands.size)
    }

    @Test fun pauseDuringVodRecoveryDoesNotPrepareTheRejectedUrl() {
        attachForModeChanges()
        ReflectionHelpers.setField(fragment, "componentContext", android.content.ContextWrapper(appContext))
        ReflectionHelpers.setField(fragment, "videoType", "video")
        ReflectionHelpers.setField(fragment, "vodRecovering", true)
        fragment.playPause()
        assertFalse(playback.playRequested)
        fragment.playPause()
        assertTrue(playback.playRequested)
        assertEquals(0, playback.prepares)
        ReflectionHelpers.setField(fragment, "vodRecovering", false)
        fragment.playPause()
        assertTrue(playback.playRequested)
        assertEquals(1, playback.prepares)
    }

    @Test fun explicitVodSeekAndUuidAreSentOnceAndDoNotAffectQualityChanges() {
        attachForModeChanges()
        ReflectionHelpers.setField(fragment, "videoType", "video")
        fragment.arguments = Bundle().apply {
            putString("videoId", "123")
            putString("vodId", "ingestion-id")
            putString("channelId", "789")
            putString("videoUuid", "video-uuid")
            putString("videoRecordId", "456")
        }
        playbackModel.pendingVideoSeek = true
        fragment.startVideo("https://stream.kick.com/vod/master.m3u8", 0L, true)
        val first = playback.commands.last { it.customAction == PlaybackService.START_VIDEO }.customExtras
        assertTrue(first.getBoolean(PlaybackService.FORCE_VIDEO_SEEK))
        assertTrue(first.getBoolean(PlaybackService.KICK_VOD))
        assertEquals("ingestion-id", first.getString(PlaybackService.VOD_ID))
        assertEquals("789", first.getString(PlaybackService.CHANNEL_ID))
        assertEquals("video-uuid", first.getString(PlaybackService.VIDEO_UUID))
        assertEquals("456", first.getString(PlaybackService.VIDEO_RECORD_ID))
        assertEquals(0L, first.getLong(PlaybackService.PLAYBACK_POSITION))
        assertFalse(playbackModel.pendingVideoSeek)
        fragment.startVideo("https://stream.kick.com/vod/master.m3u8", 1000L, true)
        assertFalse(playback.commands.last().customExtras.getBoolean(PlaybackService.FORCE_VIDEO_SEEK))
    }

    @Test
    @Config(sdk = [28])
    fun restoringChatOnlyStopsPlaybackWithoutRestartingItsClock() {
        attachForModeChanges()
        playbackModel.quality = "chat_only"
        ReflectionHelpers.callInstanceMethod<Void>(fragment, "startChatOnlyClock",
            ReflectionHelpers.ClassParameter.from(Long::class.javaPrimitiveType, 30_000L))
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(3))
        fragment.changeQuality("chat_only")
        assertEquals(1, playback.stops)
        assertEquals(33_000L, fragment.getChatPosition())
        fragment.startStream("https://example.com/live.m3u8")
        assertEquals(2, playback.stops)
        assertTrue(playback.commands.isEmpty())
        assertEquals(33_000L, fragment.getChatPosition())
    }

    @Test
    @Config(sdk = [28])
    fun leavingRewoundChatOnlyForAudioOnlyPreservesAudioModeAndRecordingPosition() {
        attachForModeChanges()
        playbackModel.quality = "chat_only"
        playbackModel.isLiveRewound = true
        ReflectionHelpers.setField(fragment, "videoType", "stream")
        ReflectionHelpers.setField(fragment, "activePlaybackUrl", "https://example.com/recording.m3u8")
        ReflectionHelpers.callInstanceMethod<Void>(fragment, "startChatOnlyClock",
            ReflectionHelpers.ClassParameter.from(Long::class.javaPrimitiveType, 30_000L))
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(3))
        fragment.changeQuality("audio_only")
        assertTrue(playback.tracks.disabledTrackTypes.contains(androidx.media3.common.C.TRACK_TYPE_VIDEO))
        val binding = ReflectionHelpers.getField<FragmentPlayerBinding>(fragment, "_binding")
        assertEquals(android.view.View.GONE, binding.playerSurface.visibility)
        val command = playback.commands.single { it.customAction == PlaybackService.START_VIDEO }
        assertEquals("https://example.com/recording.m3u8", command.customExtras.getString(PlaybackService.URI))
        assertEquals(33_000L, command.customExtras.getLong(PlaybackService.PLAYBACK_POSITION))
        assertTrue(playback.playRequested)
    }

    @Test
    fun ivsChatOnlySeekUpdatesItsClockEvenWithAPendingPlayerSeek() {
        val ivs = IvsPlayerFragment()
        ReflectionHelpers.setField(ivs, "viewModel\$delegate", lazyOf(playbackModel))
        playbackModel.quality = "chat_only"
        ReflectionHelpers.setField(ivs, "pendingSeekPosition", 30_000L)
        ReflectionHelpers.callInstanceMethod<Void>(ivs, "startChatOnlyClock",
            ReflectionHelpers.ClassParameter.from(Long::class.javaPrimitiveType, 30_000L))
        ivs.seek(5_000L)
        assertEquals(5_000L, ivs.getChatPosition())
        assertNull(ReflectionHelpers.getField<Long?>(ivs, "pendingSeekPosition"))
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(2))
        assertEquals(7_000L, ivs.getChatPosition())
    }

    @Test
    fun changingChatOnlySpeedKeepsTheElapsedPositionAndUsesTheNewRate() {
        ReflectionHelpers.callInstanceMethod<Void>(fragment, "startChatOnlyClock",
            ReflectionHelpers.ClassParameter.from(Long::class.javaPrimitiveType, 30_000L))
        playbackModel.quality = "chat_only"
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(3))
        fragment.setPlaybackSpeed(2f)
        assertEquals(33_000L, fragment.getChatPosition())
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(2))
        assertEquals(37_000L, fragment.getChatPosition())
    }

    @Test
    fun chatOnlyUsesFullHeightAndKeepsPlaybackActionsAccessibleAfterRotation() {
        val binding = ReflectionHelpers.getField<FragmentPlayerBinding>(fragment, "_binding")
        playbackModel.quality = "chat_only"
        binding.playerControls.title.text = "Current stream title"
        binding.playerControls.title.visibility = android.view.View.VISIBLE
        var openedChannel = false
        binding.playerControls.channel.setOnClickListener { openedChannel = true }
        val updateLayout = PlayerFragment::class.java.getDeclaredMethod(
            "updateChatOnlyLayout", Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }

        for (portrait in listOf(true, false)) {
            binding.chatLayout.isPortrait = portrait
            updateLayout.invoke(fragment, false)
            binding.chatLayout.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(1920, android.view.View.MeasureSpec.EXACTLY),
            )
            assertEquals(1920, binding.chatLayout.measuredHeight)
            assertEquals(android.view.View.GONE, binding.playerLayout.visibility)
            assertEquals(android.view.View.VISIBLE, binding.chatOnlyHeader.visibility)
            assertTrue(binding.chatOnlyWatch.hasOnClickListeners())
            assertTrue(binding.chatOnlySettings.hasOnClickListeners())
            assertEquals("Current stream title", binding.chatOnlyTitle.text.toString())
        }
        binding.chatOnlyChannel.performClick()
        assertTrue(openedChannel)
    }

    @Test
    fun destroyViewWithRegisteredSurfaceCallbackClearsBindingAndCanBeRepeated() {
        val callback = object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = Unit
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
            override fun surfaceDestroyed(holder: SurfaceHolder) = Unit
        }
        val binding = ReflectionHelpers.getField<FragmentPlayerBinding>(fragment, "_binding")
        binding.playerSurface.holder.addCallback(callback)
        ReflectionHelpers.setField(fragment, "surfaceHolderCallback", callback)

        fragment.onDestroyView()

        assertNull(ReflectionHelpers.getField<Any?>(fragment, "surfaceHolderCallback"))
        assertNull(ReflectionHelpers.getField<Any?>(fragment, "_binding"))
        fragment.onDestroyView()
    }

    @Test
    fun playingSessionKeepsItsResumeRequestWhenTheAppStops() {
        fragment.onPause()
        assertTrue(controller.playWhenReady)
        fragment.onStop()

        assertFalse(controller.playWhenReady)
        assertTrue(playbackModel.resume)
    }

    @Test
    fun userPausedSessionDoesNotRequestResumeWhenTheAppStops() {
        playback.playRequested = false
        fragment.onPause()
        fragment.onStop()

        assertFalse(controller.playWhenReady)
        assertFalse(playbackModel.resume)
    }

    @Test
    fun backgroundAudioContinuesWithoutRequestingResume() {
        appContext.prefs().edit()
            .putBoolean(AppConstants.PLAYER_BACKGROUND_AUDIO, true)
            .putBoolean(AppConstants.PLAYER_DISABLE_BACKGROUND_VIDEO, true)
            .commit()
        fragment.onPause()
        playback.handoffEvents.clear()
        fragment.onStop()

        assertEquals(listOf("handoff", "disable", "detach"), playback.handoffEvents)
        assertTrue(controller.playWhenReady)
        assertFalse(playbackModel.resume)
        assertTrue(playbackModel.restoreQuality)
    }

    @Test
    fun startAudioOnlyHandsOffBeforeDisablingVideoOrDetachingSurface() {
        appContext.prefs().edit()
            .putBoolean(AppConstants.PLAYER_BACKGROUND_AUDIO, true)
            .putBoolean(AppConstants.PLAYER_DISABLE_BACKGROUND_VIDEO, true)
            .commit()
        playback.handoffEvents.clear()
        ReflectionHelpers.callInstanceMethod<Unit>(fragment, "startAudioOnly")

        assertEquals(listOf("handoff", "disable", "detach"), playback.handoffEvents)
        assertNull(ReflectionHelpers.getField(fragment, "controllerFuture"))
    }

    private fun startWithBackgroundAudio(): android.view.SurfaceHolder.Callback {
        attachForModeChanges()
        Media3Fragment::class.java.superclass!!.getDeclaredField("componentContext").apply {
            isAccessible = true
            set(fragment, android.content.ContextWrapper(appContext))
        }
        appContext.prefs().edit()
            .putBoolean(AppConstants.PLAYER_BACKGROUND_AUDIO, true)
            .putBoolean(AppConstants.PLAYER_DISABLE_BACKGROUND_VIDEO, true)
            .commit()
        ReflectionHelpers.callInstanceMethod<Unit>(fragment, "registerSurfaceCallback")
        return ReflectionHelpers.getField(fragment, "surfaceHolderCallback")
    }

    @Test
    fun surfaceDestroyedOnlyHandsOffWhenLeavingForeground() {
        val callback = startWithBackgroundAudio()
        val binding = ReflectionHelpers.getField<FragmentPlayerBinding>(fragment, "_binding")
        val lifecycle = fragment.lifecycle as androidx.lifecycle.LifecycleRegistry

        // While RESUMED in foreground, surface destruction must NOT hand off or overwrite quality.
        lifecycle.currentState = androidx.lifecycle.Lifecycle.State.RESUMED
        playbackModel.quality = "1080p60"
        playback.handoffEvents.clear()
        callback.surfaceDestroyed(binding.playerSurface.holder)
        assertEquals(listOf("detach"), playback.handoffEvents)
        assertEquals("1080p60", playbackModel.quality)

        // While STARTED (leaving foreground on minimize), surface destruction must hand off BEFORE disable/detach.
        lifecycle.currentState = androidx.lifecycle.Lifecycle.State.STARTED
        playback.handoffEvents.clear()
        callback.surfaceDestroyed(binding.playerSurface.holder)
        assertEquals(listOf("handoff", "disable", "detach"), playback.handoffEvents)
        assertTrue(playbackModel.restoreQuality)
        assertEquals("audio_only", playbackModel.quality)

        lifecycle.currentState = androidx.lifecycle.Lifecycle.State.RESUMED
        fragment.onResume()
        callback.surfaceCreated(binding.playerSurface.holder)
        assertEquals("1080p60", playbackModel.quality)
        assertFalse(playbackModel.restoreQuality)
        assertFalse(androidx.media3.common.C.TRACK_TYPE_VIDEO in playback.tracks.disabledTrackTypes)
        assertEquals(-1L, playback.commands.last().customExtras.getLong(PlaybackService.DURATION))
        assertEquals(2, playback.handoffEvents.count { it == "handoff" })
        assertEquals("attach", playback.handoffEvents.last())
        assertEquals(binding.playerSurface.holder.surface, playback.attachedSurface)
    }

    @Test
    fun canceledMinimizePreservesActivityTimerAndStopTransfersRemainingTimeOnce() {
        val main = org.robolectric.Shadows.shadowOf(Looper.getMainLooper())
        val activity = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).get()
        val model = MainViewModel(
            appContext, publicApi, kick, PlayerRepository(
                appContext, null, null, executor, client, json, kick, database.recentEmotes(), database.videoPositions(),
            ), OfflineRepository(database.videos(), database.localFollowsChannel(), database.bookmarks()),
            auth, client, json, dagger.Lazy { error("Unused FCM") }, KickAccountMutedUsersStore(kick),
        )
        val store = androidx.lifecycle.ViewModelStore().apply { put("main", model) }
        val service = org.robolectric.Robolectric.buildService(PlaybackService::class.java).get()
        try {
            ReflectionHelpers.setField(activity, "viewModel\$delegate", lazyOf(model))
            attachForModeChanges(activity = activity)
            ReflectionHelpers.setField(fragment, "componentContext", android.content.ContextWrapper(appContext))
            appContext.prefs().edit().putBoolean(AppConstants.PLAYER_BACKGROUND_AUDIO, true).commit()
            ReflectionHelpers.callInstanceMethod<Unit>(fragment, "registerSurfaceCallback")
            val callback = ReflectionHelpers.getField<SurfaceHolder.Callback>(fragment, "surfaceHolderCallback")
            val holder = ReflectionHelpers.getField<FragmentPlayerBinding>(fragment, "_binding").playerSurface.holder
            playback.onHandoff = { duration -> service.updateSleepTimer(duration) { controller.stop() } }
            activity.setSleepTimer(400L)
            val deadline = model.sleepTimerEndTime
            main.idleFor(100, TimeUnit.MILLISECONDS)
            callback.surfaceDestroyed(holder)
            fragment.onResume()
            assertEquals(deadline, model.sleepTimerEndTime)
            assertEquals(0L, ReflectionHelpers.getField<Long>(service, "sleepTimerEndTime"))
            main.idleFor(100, TimeUnit.MILLISECONDS)
            callback.surfaceDestroyed(holder)
            fragment.onStop()
            val serviceDeadline = ReflectionHelpers.getField<Long>(service, "sleepTimerEndTime")
            assertTrue(
                "Expected service deadline near $deadline, was $serviceDeadline",
                kotlin.math.abs(serviceDeadline - deadline) <= 250L,
            )
            assertEquals(0, playback.stops)
            val queued = CountDownLatch(1)
            val waitMs = (serviceDeadline - System.currentTimeMillis()).coerceAtLeast(1L) + 50L
            ReflectionHelpers.getField<java.util.Timer>(service, "sleepTimer").schedule(waitMs) { queued.countDown() }
            assertTrue(queued.await(3, TimeUnit.SECONDS))
            main.idleFor(1, TimeUnit.SECONDS)
            assertEquals(listOf(deadline), model.sleepTimerExpired.replayCache)
            assertEquals(1, playback.stops)
            assertFalse(controller.playWhenReady)
        } finally {
            service.updateSleepTimer(-1L) {}
            store.clear()
        }
    }

    @Test
    fun canceledMinimizeRestoresAnAlreadyCreatedSurfaceBeforeCommandReplies() {
        val callback = startWithBackgroundAudio()
        val holder = ReflectionHelpers.getField<FragmentPlayerBinding>(fragment, "_binding").playerSurface.holder
        val lifecycle = fragment.lifecycle as androidx.lifecycle.LifecycleRegistry
        playbackModel.quality = "1080p60"
        lifecycle.currentState = androidx.lifecycle.Lifecycle.State.STARTED
        val background = SettableFuture.create<SessionResult>()
        val foreground = SettableFuture.create<SessionResult>()
        playback.handoffReply = background
        callback.surfaceDestroyed(holder)
        callback.surfaceCreated(holder)
        assertNull(playback.attachedSurface)
        assertEquals(0L, playback.commands.last().customExtras.getLong(PlaybackService.DURATION))
        playback.handoffReply = foreground
        lifecycle.currentState = androidx.lifecycle.Lifecycle.State.RESUMED
        fragment.onResume()
        assertEquals(holder.surface, playback.attachedSurface)
        assertEquals(-1L, playback.commands.last().customExtras.getLong(PlaybackService.DURATION))
        foreground.set(SessionResult(SessionResult.RESULT_SUCCESS))
        background.set(SessionResult(SessionResult.RESULT_SUCCESS))
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals("1080p60", playbackModel.quality)
        assertFalse(androidx.media3.common.C.TRACK_TYPE_VIDEO in playback.tracks.disabledTrackTypes)
        assertEquals(holder.surface, playback.attachedSurface)
    }

    @Test
    @Config(shadows = [RecordingController::class, ControllerBuilder::class])
    fun canceledMinimizeReplacesADisconnectedControllerWithoutLosingQuality() {
        val callback = startWithBackgroundAudio()
        val holder = ReflectionHelpers.getField<FragmentPlayerBinding>(fragment, "_binding").playerSurface.holder
        playbackModel.quality = "720p"
        callback.surfaceDestroyed(holder)
        val previous = ReflectionHelpers.getField<Any>(fragment, "controllerFuture")
        playback.connected = false
        fragment.onResume()
        val next = ReflectionHelpers.getField<SettableFuture<MediaController>>(fragment, "controllerFuture")
        assertTrue(previous !== next)
        assertEquals("720p", playbackModel.previousQuality)
        assertTrue(playbackModel.restoreQuality)
        assertEquals(1, playback.handoffEvents.count { it == "handoff" })
        val replacement = Shadow.newInstanceOf(MediaController::class.java)
        val resumed = Shadow.extract<RecordingController>(replacement)
        resumed.tracks = playback.tracks
        callback.surfaceCreated(holder)
        playbackModel.started = true
        ReflectionHelpers.setField(fragment, "videoType", "stream")
        assertTrue(next.set(replacement))
        assertEquals(ReflectionHelpers.getField<Any>(fragment, "playerListener"), requireNotNull(resumed.listener))
        assertEquals("720p", playbackModel.quality)
        assertFalse(playbackModel.restoreQuality)
        assertFalse(androidx.media3.common.C.TRACK_TYPE_VIDEO in resumed.tracks.disabledTrackTypes)
        assertEquals(holder.surface, resumed.attachedSurface)
        assertEquals(-1L, resumed.commands.single { it.customAction == PlaybackService.SET_SLEEP_TIMER }
            .customExtras.getLong(PlaybackService.DURATION))
    }

    @Test
    fun closingMedia3FragmentSendsStopPlaybackBeforeClearingTracks() {
        attachForModeChanges()
        Media3Fragment::class.java.superclass!!.getDeclaredField("componentContext").apply {
            isAccessible = true
            set(fragment, android.content.ContextWrapper(appContext))
        }
        ReflectionHelpers.setField(fragment, "videoType", "stream")
        fragment.arguments = Bundle().apply {
            putString("channelLogin", "alpha")
            putString("streamId", "136551024")
        }

        fragment.close()
        org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertFalse(playback.playRequested)
        assertEquals(0, playback.stops)
        assertTrue(playback.commands.any { it.customAction == PlaybackService.STOP_PLAYBACK })
    }

    @Test
    fun liveRewindOnMedia3SendsStreamIdAndChannelLoginMetadata() {
        attachForModeChanges()
        ReflectionHelpers.setField(fragment, "videoType", "stream")
        fragment.arguments = Bundle().apply {
            putString("channelLogin", "alpha")
            putString("streamId", "136551024")
        }

        fragment.startVideo("https://stream.kick.com/vod/master.m3u8", 120_000L, true)

        val startVideo = playback.commands.last { it.customAction == PlaybackService.START_VIDEO }.customExtras
        assertFalse(startVideo.getBoolean(PlaybackService.KICK_VOD))
        assertEquals("136551024", startVideo.getString(PlaybackService.VIDEO_ID_STRING))
        assertEquals(136551024L, startVideo.getLong(PlaybackService.VIDEO_ID))

        fragment.updateStreamMetadata("136551024", "2026-11-30T12:00:00Z")
        val metadata = playback.commands.last { it.customAction == PlaybackService.UPDATE_STREAM_METADATA }.customExtras
        assertEquals("alpha", metadata.getString(PlaybackService.CHANNEL_LOGIN))
        assertEquals("136551024", metadata.getString(PlaybackService.LIVESTREAM_ID))
        assertTrue(metadata.getLong(PlaybackService.STREAM_STARTED_AT_MS) > 0L)
    }

    @Test
    fun playerViewModelSavePositionSurvivesViewModelClear() {
        val store = androidx.lifecycle.ViewModelStore()
        store.put("player", playbackModel)
        playbackModel.saveVideoPosition("136551024", 420_000L, allowBeforeLoaded = true)
        store.clear()

        val saved = runBlocking(Dispatchers.IO) {
            ReflectionHelpers.getField<Job?>(positionWriter, "tail")?.join()
            database.videoPositions().getByIds(listOf("136551024")).singleOrNull()?.position
        }
        assertEquals(420_000L, saved)
    }

    @Test
    fun staleKickVodStartSetsVodRecoveringAndBlocksPrematurePrepareOnPlayTap() {
        attachForModeChanges()
        ReflectionHelpers.setField(fragment, "videoType", "video")
        fragment.arguments = Bundle().apply {
            putString("channelLogin", "alpha")
            putString("videoId", "136551024")
        }
        playback.state = androidx.media3.common.Player.STATE_IDLE
        playback.error = null
        playback.playRequested = false

        val expiredPayload = Base64.encodeToString(
            """{"exp":1000}""".toByteArray(),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
        )
        val expiredUrl = "https://stream.kick.com/vod/master.m3u8?token=header.$expiredPayload.sig"
        fragment.startVideo(expiredUrl, 30_000L, true)
        assertTrue(ReflectionHelpers.getField<Boolean>(fragment, "vodRecovering"))

        // Tapping Play while stale-URL recovery is in flight must not call player.prepare() on the stale URL.
        fragment.playPause()
        assertEquals(0, playback.prepares)
    }

    @Implements(MediaController.Builder::class, isInAndroidSdk = false)
    class ControllerBuilder {
        @Implementation
        fun buildAsync(): ListenableFuture<MediaController> = SettableFuture.create()
    }

    @Implements(MediaController::class, isInAndroidSdk = false)
    class RecordingController {
        var playRequested = true
        var error: androidx.media3.common.PlaybackException? = null

        @Implementation
        fun getPlayerError() = error

        var state = androidx.media3.common.Player.STATE_IDLE
        var defaultSeeks = 0
        var prepares = 0
        var stops = 0
        var tracks = androidx.media3.common.TrackSelectionParameters.DEFAULT
        val commands = mutableListOf<SessionCommand>()
        val handoffEvents = mutableListOf<String>()

        @Implementation
        fun getTrackSelectionParameters() = tracks

        @Implementation
        fun setTrackSelectionParameters(value: androidx.media3.common.TrackSelectionParameters) {
            tracks = value
            if (androidx.media3.common.C.TRACK_TYPE_VIDEO in value.disabledTrackTypes) handoffEvents += "disable"
        }

        @Implementation
        fun getCurrentMediaItem(): androidx.media3.common.MediaItem? = null

        @Implementation
        fun getPlaybackState() = state

        @Implementation
        fun seekToDefaultPosition() { defaultSeeks++ }

        @Implementation
        fun getBufferedPosition() = 0L

        @Implementation
        fun stop() { stops++; playRequested = false }

        @Implementation
        fun prepare() { prepares++ }

        @Implementation
        fun play() { playRequested = true }

        @Implementation
        fun setPlaybackSpeed(speed: Float) = Unit

        var connected = true
        var handoffReply: ListenableFuture<SessionResult>? = null
        var onHandoff: ((Long) -> Unit)? = null

        var listener: androidx.media3.common.Player.Listener? = null
            private set

        @Implementation
        fun addListener(listener: androidx.media3.common.Player.Listener) {
            this.listener = listener
        }

        @Implementation
        fun isConnected() = connected

        @Implementation
        fun getPlayWhenReady() = playRequested

        @Implementation
        fun getPlaybackParameters() = androidx.media3.common.PlaybackParameters.DEFAULT

        @Implementation
        fun getCurrentPosition() = 0L

        @Implementation
        fun getDuration() = 120_000L

        @Implementation
        fun isPlaying() = false

        @Implementation
        fun getApplicationLooper(): Looper = Looper.getMainLooper()

        @Implementation
        fun pause() {
            playRequested = false
        }

        var attachedSurface: android.view.Surface? = null
            private set

        @Implementation
        fun setVideoSurface(surface: android.view.Surface?) {
            attachedSurface = surface
            handoffEvents += "attach"
        }

        @Implementation
        fun clearVideoSurface() {
            attachedSurface = null
            handoffEvents += "detach"
        }

        @Implementation
        fun sendCustomCommand(command: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
            commands += command
            if (command.customAction == PlaybackService.SET_SLEEP_TIMER) {
                handoffEvents += "handoff"
                onHandoff?.invoke(command.customExtras.getLong(PlaybackService.DURATION))
                handoffReply?.let { return it }
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        @Implementation
        fun release() = Unit
    }
}
