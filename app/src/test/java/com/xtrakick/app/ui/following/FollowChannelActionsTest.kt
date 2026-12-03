package com.xtrakick.app.ui.following

import android.os.Looper
import android.webkit.CookieManager
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.work.Configuration
import androidx.work.WorkManager
import com.xtrakick.app.R
import com.xtrakick.app.db.AppDatabase
import com.xtrakick.app.model.ui.LocalFollowChannel
import com.xtrakick.app.repository.AuthRepository
import com.xtrakick.app.repository.BookmarksRepository
import com.xtrakick.app.repository.KickAccountMutedUsersStore
import com.xtrakick.app.repository.KickFollowActions
import com.xtrakick.app.repository.KickOfficialApiClient
import com.xtrakick.app.repository.KickPublicApiRepository
import com.xtrakick.app.repository.KickRepository
import com.xtrakick.app.repository.LocalFollowChannelRepository
import com.xtrakick.app.repository.MutedChatUsersRepository
import com.xtrakick.app.repository.NotificationUsersRepository
import com.xtrakick.app.repository.OfflineRepository
import com.xtrakick.app.repository.PlayerRepository
import com.xtrakick.app.repository.ShownNotificationsRepository
import com.xtrakick.app.ui.channel.ChannelPagerViewModel
import com.xtrakick.app.ui.chat.MessageClickedViewModel
import com.xtrakick.app.ui.player.PlaybackPositionWriter
import com.xtrakick.app.ui.player.PlayerViewModel
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.tokenPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@Config(application = android.app.Application::class)
@RunWith(RobolectricTestRunner::class)
class FollowChannelActionsTest {
    private val context = RuntimeEnvironment.getApplication()
    private val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
    private val executor = Executors.newSingleThreadExecutor()
    private val json = Json { ignoreUnknownKeys = true }
    private val requests = CopyOnWriteArrayList<Request>()
    private var status = 200
    private var response = ""
    private var gate: CountDownLatch? = null
    private var relationshipEntered: CountDownLatch? = null
    private var relationshipRelease: CountDownLatch? = null
    @Volatile private var remoteFollowing = false
    private var websiteAccount = 1
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        requests += chain.request()
        val request = chain.request()
        val write = request.url.encodedPath.endsWith("/follow")
        if (write) gate?.await(10, TimeUnit.SECONDS)
        val body = when {
            request.url.encodedPath == "/api/v1/user" -> """{"id":$websiteAccount}"""
            request.url.encodedPath.endsWith("/me") -> {
                val following = remoteFollowing
                relationshipEntered?.countDown()
                relationshipRelease?.await(10, TimeUnit.SECONDS)
                """{"is_following":$following}"""
            }
            write -> {
                if (status == 200 && response != """{"status":false}""") remoteFollowing = request.method == "POST"
                response
            }
            else -> "{}"
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(if (write) status else 200).message("fixture").body(body.toResponseBody("application/json".toMediaType())).build()
    }.build()
    private val kick = KickRepository(context, client, null, executor, json,
        AuthRepository(null, null, executor, client, json), KickOfficialApiClient(context, client, json))
    private val publicApi = KickPublicApiRepository(null, null, executor, client, json)
    private val follows = LocalFollowChannelRepository(database.localFollowsChannel(), database)
    private val notifications = NotificationUsersRepository(context, database.notificationsDao(), kick, dagger.Lazy { error("Unused FCM") })
    private val shown = ShownNotificationsRepository(context, database.shownNotificationsDao(), kick, publicApi, notifications, follows)
    private val bookmarks = BookmarksRepository(database.bookmarks(), database.videos())
    private val offline = OfflineRepository(database.videos(), database.localFollowsChannel(), database.bookmarks())
    private val positionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val store = ViewModelStore()
    private val actions = KickFollowActions(context, follows, kick, positionScope, notifications)
    @Before fun initWork() {
        if (runCatching { WorkManager.getInstance(context) }.isFailure) WorkManager.initialize(context, Configuration.Builder().build())
    }

    private fun model(screen: String): ViewModel {
        context.tokenPrefs().edit().clear().putString(AppConstants.KICK_ACCESS_TOKEN, "fixture-token")
            .putString(AppConstants.KICK_LOGIN_METHOD, AppConstants.KICK_LOGIN_METHOD_GOOGLE)
            .putString(AppConstants.KICK_USER_ID, "1").putString(AppConstants.KICK_USER_LOGIN, "viewer").commit()
        CookieManager.getInstance().removeAllCookies(null)
        return when (screen) {
            "channel" -> ChannelPagerViewModel(follows, offline, bookmarks, shown, notifications, publicApi, kick,
                null, null, executor, client, context, SavedStateHandle(mapOf(
                    "channelId" to "1", "channelLogin" to "follow1", "channelLogo" to "https://example.com/avatar",
                )), actions)
            "player" -> PlayerViewModel(publicApi, kick, follows, shown, notifications,
                PlayerRepository(context, null, null, executor, client, json, kick, database.recentEmotes(), database.videoPositions()),
                bookmarks, offline, PlaybackPositionWriter(positionScope), actions)
            else -> MessageClickedViewModel(publicApi, kick, KickAccountMutedUsersStore(kick), follows,
                MutedChatUsersRepository(database.mutedChatUsers()), context, actions).apply {
                ReflectionHelpers.setField(this, "currentIsKick", true)
                ReflectionHelpers.setField(this, "currentChannelId", "1")
                ReflectionHelpers.setField(this, "currentChannelLogin", "follow1")
            }
        }.also { store.put(screen, it) }
    }

    private fun save(model: ViewModel, onKick: Boolean = true) {
        when (model) {
            is ChannelPagerViewModel -> model.saveFollowChannel(null, "1", "follow1", "follow1", 0, false, "OkHttp", emptyMap(), false, onKick)
            is PlayerViewModel -> model.saveFollowChannel(null, "1", "follow1", "follow1", 0, false, null, "OkHttp", emptyMap(), false, onKick, "https://example.com/avatar")
            is MessageClickedViewModel -> model.follow(onKick, "follow1")
        }
    }

    private fun remove(model: ViewModel) {
        when (model) {
            is ChannelPagerViewModel -> model.deleteFollowChannel(null, "1", "follow1", 0, "OkHttp", emptyMap(), false)
            is PlayerViewModel -> model.deleteFollowChannel(null, "1", "follow1", 0, "OkHttp", emptyMap(), false)
            is MessageClickedViewModel -> model.unfollow("follow1")
        }
    }

    private suspend fun finish(model: ViewModel) = withTimeout(5_000) {
        do {
            shadowOf(Looper.getMainLooper()).idle()
            delay(5)
        } while (when (model) {
            is MessageClickedViewModel -> model.uiState.value.isFollowActionInProgress
            else -> (ReflectionHelpers.getField<Job?>(model, "followAction"))?.isActive == true
        })
    }

    private fun refresh(model: ViewModel): Job {
        val children = model.viewModelScope.coroutineContext[Job]!!.children.toSet()
        when (model) {
            is ChannelPagerViewModel -> model.isFollowingChannel(null, "1", "follow1", 0, "OkHttp", emptyMap(), emptyMap())
            is PlayerViewModel -> model.isFollowingChannel(null, "1", "follow1", 0, "OkHttp", emptyMap(), emptyMap(), force = true)
        }
        return model.viewModelScope.coroutineContext[Job]!!.children.last { it !in children }
    }

    private suspend fun awaitCondition(condition: () -> Boolean) = withTimeout(5_000) {
        while (!condition()) {
            shadowOf(Looper.getMainLooper()).idle()
            delay(5)
        }
    }

    @After fun close() {
        gate?.countDown()
        relationshipRelease?.countDown()
        store.clear()
        positionScope.cancel()
        context.tokenPrefs().edit().clear().commit()
        database.close()
        executor.shutdownNow()
    }

    private suspend fun resetFollow() {
        follows.removeLocalFollow("1", "follow1")
        follows.pendingKickFollows.get("1", "follow1")?.let { follows.pendingKickFollows.remove(it.accountId, it.login, it.revision) }
        remoteFollowing = false
        status = 200
        response = ""
    }

    @Test fun delayedRelationshipReadCannotUndoPendingOrConfirmedUnfollow() = runBlocking {
        for (screen in listOf("channel", "player")) {
            for (confirmBeforeRead in listOf(false, true)) {
                val model = model(screen)
                remoteFollowing = true
                relationshipEntered = CountDownLatch(1)
                relationshipRelease = CountDownLatch(1)
                val refresh = refresh(model)
                awaitCondition { relationshipEntered!!.count == 0L }
                actions.unfollow(LocalFollowChannel("1", "follow1"), kickDefault = true)
                if (confirmBeforeRead) assertTrue(actions.drain())
                relationshipRelease!!.countDown()
                awaitCondition { !refresh.isActive }
                assertNull("$screen, confirmed=$confirmBeforeRead", follows.getFollow("1", "follow1"))
                assertTrue(actions.drain())
                assertEquals(false, remoteFollowing)
                assertNull(follows.getFollow("1", "follow1"))
                resetFollow()
            }
        }
    }

    @Test fun delayedRelationshipReadCannotImportAcrossAccountOrCredentialChanges() = runBlocking {
        for (screen in listOf("channel", "player")) {
            for (changeAccount in listOf(false, true)) {
                val model = model(screen)
                remoteFollowing = true
                relationshipEntered = CountDownLatch(1)
                relationshipRelease = CountDownLatch(1)
                val refresh = refresh(model)
                awaitCondition { relationshipEntered!!.count == 0L }
                context.tokenPrefs().edit().apply {
                    if (changeAccount) putString(AppConstants.KICK_USER_ID, "2")
                    else putString(AppConstants.KICK_ACCESS_TOKEN, "rotated-token")
                }.commit()
                relationshipRelease!!.countDown()
                awaitCondition { !refresh.isActive }
                assertNull("$screen, accountChanged=$changeAccount", follows.getFollow("1", "follow1"))
                resetFollow()
            }
        }
    }

    @Test fun remoteFollowIsCachedForTheCurrentSession() = runBlocking {
        for (screen in listOf("channel", "player")) {
            val model = model(screen)
            remoteFollowing = true
            val refresh = refresh(model)
            awaitCondition { !refresh.isActive }
            assertEquals(screen, AppConstants.FOLLOW_SOURCE_MASK_KICK, follows.getFollow("1", "follow1")?.sourceMask)
            resetFollow()
        }
    }

    @Test fun queuedFollowSurvivesItsViewModelAndKeepsOnlyKickSource() = runBlocking {
        for (screen in listOf("channel", "player", "message")) {
            val model = model(screen)
            gate = CountDownLatch(1)
            requests.clear()
            save(model)
            finish(model)
            assertEquals(screen, AppConstants.FOLLOW_SOURCE_MASK_KICK, follows.getFollow("1", "follow1")?.sourceMask)
            assertEquals(true, follows.pendingKickFollows.get("1", "follow1")?.following)
            store.clear()
            gate!!.countDown()
            assertTrue(actions.drain())
            assertTrue(remoteFollowing)
            assertNull(follows.pendingKickFollows.get("1", "follow1"))
            assertEquals(screen, 1, requests.count { it.method == "POST" && it.url.encodedPath.endsWith("/follow") })
            resetFollow()
        }
    }

    @Test fun permanentRejectionRollsBackAndPersistsAFailureNotice() = runBlocking {
        for (screen in listOf("channel", "player", "message")) {
            val model = model(screen)
            status = 403
            save(model)
            finish(model)
            actions.drain()
            assertNull(screen, follows.getFollow("1", "follow1"))
            assertEquals(true, follows.pendingKickFollows.get("1", "follow1")?.failed)
            resetFollow()
        }
    }

    @Test fun transientRejectionKeepsPendingIntentAndRetriesWithoutAnotherTap() = runBlocking {
        val model = model("channel")
        status = 429
        save(model)
        finish(model)
        assertEquals(false, actions.drain())
        assertEquals(false, follows.pendingKickFollows.get("1", "follow1")?.failed)
        assertNull((model as ChannelPagerViewModel).follow.value?.second)
        status = 200
        assertTrue(actions.drain())
        assertTrue(remoteFollowing)
        assertNull(follows.pendingKickFollows.get("1", "follow1"))
    }

    @Test fun unfollowQueuedDuringFollowWinsAfterTheFirstWriteCompletes() = runBlocking {
        val model = model("channel")
        gate = CountDownLatch(1)
        save(model)
        finish(model)
        val delivery = async(Dispatchers.IO) { actions.drain() }
        withTimeout(5_000) { while (requests.none { it.method == "POST" && it.url.encodedPath.endsWith("/follow") }) delay(5) }
        remove(model)
        finish(model)
        assertEquals(false, follows.pendingKickFollows.get("1", "follow1")?.following)
        gate!!.countDown()
        assertTrue(delivery.await())
        assertEquals(false, remoteFollowing)
        assertNull(follows.getFollow("1", "follow1"))
        assertNull(follows.pendingKickFollows.get("1", "follow1"))
    }

    @Test fun missingWebsiteCapabilityDoesNotSilentlyFollowLocally() = runBlocking {
        for (screen in listOf("channel", "player", "message")) {
            val model = model(screen)
            context.tokenPrefs().edit().remove(AppConstants.KICK_LOGIN_METHOD).commit()
            save(model)
            finish(model)
            assertNull(screen, follows.getFollow("1", "follow1"))
            assertNull(follows.pendingKickFollows.get("1", "follow1"))
        }
    }

    @Test fun localFollowAndUnfollowDoNotTouchKickEvenWithKickDefault() = runBlocking {
        for (screen in listOf("channel", "player", "message")) {
            val model = model(screen)
            save(model, false)
            finish(model)
            assertEquals(screen, AppConstants.FOLLOW_SOURCE_MASK_LOCAL, follows.getFollow("1", "follow1")?.sourceMask)
            remove(model)
            finish(model)
            assertNull(screen, follows.getFollow("1", "follow1"))
        }
        assertTrue(requests.toString(), requests.none { it.url.encodedPath.endsWith("/follow") })
    }

    @Test fun explicitNegativeResponseRollsBackQueuedFollow() = runBlocking {
        val model = model("channel")
        response = """{"status":false}"""
        save(model)
        finish(model)
        actions.drain()
        assertNull(follows.getFollow("1", "follow1"))
        assertEquals(true, follows.pendingKickFollows.get("1", "follow1")?.failed)
    }

    @Test fun mismatchedWebsiteAccountNeverReceivesQueuedWrite() = runBlocking {
        val model = model("channel")
        websiteAccount = 2
        save(model)
        finish(model)
        actions.drain()
        assertTrue(requests.none { it.url.encodedPath.endsWith("/follow") })
        assertNull(follows.getFollow("1", "follow1"))
    }

    @Test fun changedCredentialMustBeVerifiedAgainBeforeWriting() = runBlocking {
        val model = model("channel")
        save(model)
        finish(model)
        actions.drain()
        context.tokenPrefs().edit().putString(AppConstants.KICK_ACCESS_TOKEN, "different-fixture-token").commit()
        websiteAccount = 2
        remove(model)
        finish(model)
        actions.drain()
        assertTrue(requests.none { it.method == "DELETE" && it.url.encodedPath.endsWith("/follow") })
        assertEquals(2, follows.getFollow("1", "follow1")?.sourceMask)
    }
}
