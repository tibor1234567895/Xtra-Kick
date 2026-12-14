package com.xtrakick.app

import android.app.Application
import android.os.Bundle
import android.os.Looper
import androidx.room.Room
import com.xtrakick.app.db.AppDatabase
import com.xtrakick.app.model.chat.ChatMessage
import com.xtrakick.app.model.kick.KickDropCampaignFull
import com.xtrakick.app.model.kick.KickDropRewardItem
import com.xtrakick.app.repository.AuthRepository
import com.xtrakick.app.repository.FollowedLiveStreamsRepository
import com.xtrakick.app.repository.KickOfficialApiClient
import com.xtrakick.app.repository.KickPublicApiRepository
import com.xtrakick.app.repository.KickRepository
import com.xtrakick.app.repository.KickRewardsRepository
import com.xtrakick.app.repository.LocalFollowChannelRepository
import com.xtrakick.app.repository.NotificationUsersRepository
import com.xtrakick.app.ui.chat.KickSlashCommandDispatcher
import com.xtrakick.app.ui.main.DropsViewModel
import com.xtrakick.app.ui.notifications.NotificationChannelsViewModel
import com.xtrakick.app.ui.widget.LiveChannelsRemoteViewsFactory
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.AppUpdateDownloader
import com.xtrakick.app.util.prefs
import com.xtrakick.app.util.tokenPrefs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@Config(application = Application::class)
@RunWith(RobolectricTestRunner::class)
class AdversarialHardeningTest {

    private val context = RuntimeEnvironment.getApplication()
    private val json = Json { ignoreUnknownKeys = true }
    private val executor = Executors.newSingleThreadExecutor()
    private val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
        .allowMainThreadQueries()
        .build()

    @After
    fun tearDown() {
        database.close()
        executor.shutdownNow()
    }

    private fun buildKickRepository(client: OkHttpClient): KickRepository = KickRepository(
        context,
        client,
        null,
        executor,
        json,
        AuthRepository(null, null, executor, client, json),
        KickOfficialApiClient(context, client, json),
    )

    private fun awaitMainUntil(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            if (System.currentTimeMillis() > deadline) {
                throw AssertionError("Timed out after ${timeoutMs}ms waiting for main looper condition")
            }
            Thread.sleep(10L)
        }
    }

    @Test
    fun slashCommandDispatcherEmitsLocalizedFeedbackForUnsupportedCommands() = runBlocking {
        val client = OkHttpClient.Builder().addInterceptor { error("No network expected") }.build()
        val emitted = CopyOnWriteArrayList<ChatMessage>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val dispatcher = KickSlashCommandDispatcher(
                context = context,
                kickRepository = buildKickRepository(client),
                scope = scope,
                emitMessage = { emitted += it },
                onDisconnect = {},
                resolveChatroomId = { _, _ -> "1" },
                sendMessageFallback = { _, _, _, _ -> error("Should not fallback") },
            )
            dispatcher.dispatch("/user alice", "OkHttp", "1", "chan")
            dispatcher.dispatch("/mods", "OkHttp", "1", "chan")
            dispatcher.dispatch("/vips", "OkHttp", "1", "chan")
            dispatcher.dispatch("/category IRL", "OkHttp", "1", "chan")

            assertEquals(4, emitted.size)
            assertEquals(context.getString(R.string.command_user), emitted[0].systemMsg)
            assertEquals(context.getString(R.string.command_mods), emitted[1].systemMsg)
            assertEquals(context.getString(R.string.command_vips), emitted[2].systemMsg)
            assertEquals(context.getString(R.string.command_category), emitted[3].systemMsg)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun dropsViewModelRecoversFromLostPostResponseAndDedupesConcurrentClaims() = runBlocking {
        context.tokenPrefs().edit()
            .putString(AppConstants.KICK_ACCESS_TOKEN, "test-token")
            .commit()
        val claimAttempts = AtomicInteger(0)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            when {
                req.url.encodedPath.endsWith("/drops/claim") -> {
                    claimAttempts.incrementAndGet()
                    throw IOException("simulated lost response after server commit")
                }
                req.url.encodedPath.endsWith("/drops/progress") -> Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(
                        """{"data":[{"id":"camp-1","name":"Camp","status":"active","rewards":[{"id":"rew-1","name":"Badge","claimed":true,"progress":1.0,"required_units":15}]}]}"""
                            .toResponseBody("application/json".toMediaType())
                    )
                    .build()
                else -> Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("""{"data":[]}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }
        }.build()

        val rewardsRepo = KickRewardsRepository(buildKickRepository(client), json)
        val vm = DropsViewModel(rewardsRepo)
        val reward = KickDropRewardItem(
            id = "rew-1",
            name = "Badge",
            requiredUnits = 15L,
            categoryId = null,
            organizationId = null,
            imageUrl = null,
            claimed = false,
            currentUnits = 15L,
        )
        val campaign = KickDropCampaignFull(
            id = "camp-1",
            name = "Camp",
            status = "active",
            startsAtEpochMs = null,
            endsAtEpochMs = null,
            connectUrl = null,
            url = null,
            rule = null,
            category = null,
            organization = null,
            channels = emptyList(),
            rewards = listOf(reward),
        )
        var outcome: Boolean? = null
        vm.claimReward(campaign, reward) { outcome = it }
        // Immediate duplicate tap while claim is pending must be ignored.
        vm.claimReward(campaign, reward) { error("Duplicate claim should not fire") }

        awaitMainUntil { outcome != null }
        assertTrue(outcome == true)
        assertEquals(1, claimAttempts.get())
    }

    @Test
    fun appUpdateDownloaderCancelClearsProgressAtomically() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            entered.complete(Unit)
            Thread.sleep(2_000L)
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(ByteArray(1024).toResponseBody("application/octet-stream".toMediaType()))
                .build()
        }.build()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val downloader = AppUpdateDownloader(context, client, scope, "TestUpdater")
            downloader.start(
                "https://github.com/tibor1234567895/Xtra-Kick/releases/download/v1.0.0/app.apk",
                expectedSize = 1024L,
            )
            withTimeout(2_000L) { entered.await() }
            assertTrue(downloader.progress.value != null)
            downloader.cancel()
            assertNull(downloader.progress.value)
            delay(100L)
            assertNull(downloader.progress.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun widgetFactoryAvatarReloadSkipsRedundantNetworkFetchAndForcedRefreshClearsFlag() {
        val networkHits = AtomicInteger(0)
        val client = OkHttpClient.Builder().addInterceptor {
            networkHits.incrementAndGet()
            throw IOException("offline")
        }.build()
        val kickRepo = buildKickRepository(client)
        val publicApi = KickPublicApiRepository(null, null, executor, client, json)
        val localFollows = LocalFollowChannelRepository(database.localFollowsChannel(), database)
        val repo = FollowedLiveStreamsRepository(context, localFollows, publicApi, kickRepo, json)
        val factory = LiveChannelsRemoteViewsFactory(context, repo, appWidgetId = 77)
        try {
            val flag = ReflectionHelpers.getField<AtomicBoolean>(factory, "avatarReloadPending")
            networkHits.set(0)
            flag.set(true)
            factory.onDataSetChanged()
            assertFalse(flag.get())
            assertEquals(0, networkHits.get())

            // Forced refresh must consume avatarReloadPending too so it cannot swallow the next non-forced update.
            flag.set(true)
            val pendingRefreshIds = ReflectionHelpers.getStaticField<MutableSet<Int>>(
                com.xtrakick.app.ui.widget.LiveChannelsWidgetProvider::class.java,
                "pendingRefreshWidgetIds",
            )
            pendingRefreshIds.add(77)
            factory.onDataSetChanged()
            assertFalse("Forced refresh must clear avatarReloadPending", flag.get())
        } finally {
            factory.onDestroy()
        }
    }

    @Test
    fun notificationChannelsViewModelCaseInsensitiveEnableAllAndReactivationEvent() = runBlocking {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(404)
                .message("Not Found")
                .body("{}".toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val kickRepo = buildKickRepository(client)
        val publicApi = KickPublicApiRepository(null, null, executor, client, json)
        val notifRepo = NotificationUsersRepository(
            context, database.notificationsDao(), kickRepo, dagger.Lazy { error("Unused FCM in debug") },
        )
        val followsRepo = LocalFollowChannelRepository(database.localFollowsChannel(), database)
        // Login-only mixed-case follow exercises case-insensitive saved(row) matching in enableAll.
        followsRepo.upsertLocalFollow("", "AlphaStreamer", "AlphaStreamer", null)
        context.prefs().edit().putBoolean(AppConstants.LIVE_NOTIFICATIONS_ENABLED, false).commit()

        val vm = NotificationChannelsViewModel(context, notifRepo, followsRepo, kickRepo, publicApi)
        awaitMainUntil { vm.channels.value != null }
        val initial = vm.channels.value!!
        assertEquals(1, initial.size)
        assertFalse(initial[0].enabled)

        vm.enableAll()
        awaitMainUntil { vm.channels.value?.all { it.enabled } == true }
        assertTrue(vm.channels.value!!.single().enabled)
        assertNull(vm.updateError.value)
        assertTrue(context.prefs().getBoolean(AppConstants.LIVE_NOTIFICATIONS_ENABLED, false))

        // Turning master switch off while a channel is already enabled, then enabling again, emits reactivatedEvent.
        context.prefs().edit().putBoolean(AppConstants.LIVE_NOTIFICATIONS_ENABLED, false).commit()
        val reactivated = AtomicBoolean(false)
        val collectScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val collectJob = collectScope.launch { vm.reactivatedEvent.collect { reactivated.set(true) } }
        try {
            vm.enableAll()
            awaitMainUntil { reactivated.get() }
            assertTrue(reactivated.get())
        } finally {
            collectJob.cancel()
            collectScope.cancel()
        }

        val undoTarget = checkNotNull(vm.undoTarget())
        assertFalse(undoTarget.master)
        vm.undo(undoTarget)
        awaitMainUntil { !context.prefs().getBoolean(AppConstants.LIVE_NOTIFICATIONS_ENABLED, true) }
        assertFalse(context.prefs().getBoolean(AppConstants.LIVE_NOTIFICATIONS_ENABLED, true))
    }

    @Test
    fun clipCreatorSheetRestoresSuccessStateAndHidesControlsOnInitiationFailure() {
        val controller = org.robolectric.Robolectric.buildActivity(androidx.fragment.app.FragmentActivity::class.java)
        controller.get().setTheme(R.style.BaseDarkTheme)
        controller.setup()
        val activity = controller.get()
        try {
            val savedState = Bundle().apply {
                putString("title", "My Clip")
                putString("clip", "clip-123")
                putString("source", "https://example.test/preview.mp4")
                putInt("duration", 60)
                putFloat("low", 15f)
                putFloat("high", 45f)
                putBoolean("playing", false)
                putBoolean("muted", true)
                putString("resultId", "final-1")
                putString("resultTitle", "My Clip")
                putString("resultUrl", "https://kick.com/chan/clips/final-1")
            }
            val sheet = com.xtrakick.app.ui.player.ClipCreatorSheet.newInstance("chan")
            activity.supportFragmentManager.beginTransaction().add(sheet, "clip").commitNow()
            val coordinator = androidx.coordinatorlayout.widget.CoordinatorLayout(activity)
            val sheetParent = android.widget.FrameLayout(activity).apply {
                layoutParams = androidx.coordinatorlayout.widget.CoordinatorLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    behavior = com.google.android.material.bottomsheet.BottomSheetBehavior<android.view.View>()
                }
            }
            coordinator.addView(sheetParent)
            val root = sheet.onCreateView(activity.layoutInflater, sheetParent, savedState)
            sheetParent.addView(root)
            // Drive real ClipCreatorSheet.onViewCreated with savedState (omitted "position" + resultId + playing=false).
            sheet.onViewCreated(root, savedState)

            assertFalse(
                "Restoring paused Success screen must preserve resumePreview=false",
                ReflectionHelpers.getField<Boolean>(sheet, "resumePreview"),
            )
            assertNull(
                "Omitted position key must not restore 0L",
                ReflectionHelpers.getField<Long?>(sheet, "restoredPosition"),
            )
            assertEquals(
                android.view.View.VISIBLE,
                root.findViewById<android.view.View>(R.id.clipSuccessContainer).visibility,
            )

            // Drive real showInitiationFailure and verify editor-only controls are hidden while title+Retry stay visible.
            val showFail = com.xtrakick.app.ui.player.ClipCreatorSheet::class.java
                .getDeclaredMethod("showInitiationFailure", Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
            showFail.invoke(sheet, R.string.clip_creation_failed)
            assertEquals(android.view.View.GONE, root.findViewById<android.view.View>(R.id.clipPlaybackControlsRow).visibility)
            assertEquals(android.view.View.GONE, root.findViewById<android.view.View>(R.id.clipTimeline).visibility)
            assertEquals(android.view.View.GONE, root.findViewById<android.view.View>(R.id.clipRangeLabel).visibility)
            assertEquals(android.view.View.VISIBLE, root.findViewById<android.view.View>(R.id.clipContentContainer).visibility)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
