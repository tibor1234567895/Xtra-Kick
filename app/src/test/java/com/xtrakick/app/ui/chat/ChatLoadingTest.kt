package com.xtrakick.app.ui.chat

import android.os.Looper
import android.os.SystemClock
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import com.xtrakick.app.db.AppDatabase
import com.xtrakick.app.model.chat.Emote
import com.xtrakick.app.model.chat.ChatMessage
import com.xtrakick.app.model.chat.GiftedSubInfo
import com.xtrakick.app.model.chat.KicksDonation
import com.xtrakick.app.model.chat.Poll
import com.xtrakick.app.model.chat.Prediction
import com.xtrakick.app.model.chat.RecentEmote
import com.xtrakick.app.repository.AuthRepository
import com.xtrakick.app.repository.BookmarksRepository
import com.xtrakick.app.repository.KickAccountMutedUsersStore
import com.xtrakick.app.repository.KickOfficialApiClient
import com.xtrakick.app.repository.KickPublicApiRepository
import com.xtrakick.app.repository.KickRepository
import com.xtrakick.app.repository.LocalFollowChannelRepository
import com.xtrakick.app.repository.MutedChatUsersRepository
import com.xtrakick.app.repository.NotificationUsersRepository
import com.xtrakick.app.repository.OfflineRepository
import com.xtrakick.app.repository.PlayerRepository
import com.xtrakick.app.repository.ShownNotificationsRepository
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.prefs
import com.xtrakick.app.util.tokenPrefs
import com.xtrakick.app.ui.player.PlayerViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

@Config(application = android.app.Application::class)
@RunWith(RobolectricTestRunner::class)
class ChatLoadingTest {
    private fun sendResponse(request: Request, status: Int, body: String): Response =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("fixture")
            .body(body.toResponseBody("application/json".toMediaType())).build()

    private fun oauthLogin() {
        login()
        context.tokenPrefs().edit().putString(AppConstants.KICK_LOGIN_METHOD, "oauth")
            .putString(AppConstants.KICK_REFRESH_TOKEN, "old-refresh").commit()
        context.prefs().edit().putString(AppConstants.KICK_DEBUG_OAUTH_BACKEND_OVERRIDE, "https://fixture.invalid").commit()
    }

    private suspend fun awaitSendError() = withTimeout(6_000) {
        while (viewModel.chatMessages.none { it.systemMsg != null }) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
            delay(10)
        }
        assertFalse(viewModel.chatMessages.any { it.isPending })
    }

    @Test fun forbiddenDoesNotRetryOrClearEitherLoginMethod() = runBlocking {
        for (google in listOf(false, true)) {
            oauthLogin()
            if (google) login()
            viewModel.chatMessages.clear()
            requests.clear()
            sendHandler = { req ->
                if (req.method == "POST") sendResponse(req, 403, """{"message":"Forbidden"}""") else null
            }
            viewModel.send("private-chat-content", null, "OkHttp", "42", "test", false)
            awaitSendError()
            val logs = org.robolectric.shadows.ShadowLog.getLogsForTag("KickChatSend").map { it.msg }
            assertTrue(logs.any { it.contains("stage=initial status=403") })
            assertFalse(logs.any { it.contains("private-chat-content") || it.contains("test-session") })
            assertEquals(1, requests.count { it.method == "POST" })
            assertEquals("test-session", context.tokenPrefs().getString(AppConstants.KICK_ACCESS_TOKEN, null))
        }
    }

    @Test fun refreshTransportFailurePreservesSessionAndRollsBackSend() = runBlocking {
        oauthLogin()
        sendHandler = { req ->
            when {
                req.url.encodedPath.endsWith("/refresh") -> throw java.io.IOException("fixture transport failure")
                req.method == "POST" -> sendResponse(req, 401, "{}")
                else -> null
            }
        }
        viewModel.send("hello", null, "OkHttp", "42", "test", false)
        awaitSendError()
        assertEquals("test-session", context.tokenPrefs().getString(AppConstants.KICK_ACCESS_TOKEN, null))
        assertEquals("old-refresh", context.tokenPrefs().getString(AppConstants.KICK_REFRESH_TOKEN, null))
        assertEquals(1, requests.count { it.url.encodedPath.endsWith("/refresh") })
    }

    @Test fun staleRefreshRejectionCannotClearNewLogin() = runBlocking {
        oauthLogin()
        sendHandler = { req ->
            when {
                req.url.encodedPath.endsWith("/refresh") -> {
                    context.tokenPrefs().edit().putString(AppConstants.KICK_ACCESS_TOKEN, "new-session")
                        .putString(AppConstants.KICK_REFRESH_TOKEN, "new-refresh").commit()
                    sendResponse(req, 400, """{"code":"invalid_grant"}""")
                }
                req.method == "POST" -> sendResponse(req, 401, "{}")
                else -> null
            }
        }
        viewModel.send("hello", null, "OkHttp", "42", "test", false)
        awaitSendError()
        assertEquals("new-session", context.tokenPrefs().getString(AppConstants.KICK_ACCESS_TOKEN, null))
        assertEquals("new-refresh", context.tokenPrefs().getString(AppConstants.KICK_REFRESH_TOKEN, null))
    }

    @Test fun staleGoogleUnauthorizedCannotClearNewLogin() = runBlocking {
        login()
        sendHandler = { req ->
            if (req.method == "POST") {
                context.tokenPrefs().edit().putString(AppConstants.KICK_ACCESS_TOKEN, "new-session").commit()
                sendResponse(req, 401, "{}")
            } else null
        }
        viewModel.send("hello", null, "OkHttp", "42", "test", false)
        awaitSendError()
        assertEquals("new-session", context.tokenPrefs().getString(AppConstants.KICK_ACCESS_TOKEN, null))
        assertEquals(1, requests.count { it.method == "POST" })
    }

    @Test fun staleInitialRefreshRejectionCannotClearNewLogin() = runBlocking {
        oauthLogin()
        context.tokenPrefs().edit().remove(AppConstants.KICK_ACCESS_TOKEN).commit()
        sendHandler = { req ->
            if (req.url.encodedPath.endsWith("/refresh")) {
                context.tokenPrefs().edit().putString(AppConstants.KICK_ACCESS_TOKEN, "new-session")
                    .putString(AppConstants.KICK_REFRESH_TOKEN, "new-refresh").commit()
                sendResponse(req, 400, """{"code":"invalid_grant"}""")
            } else null
        }
        viewModel.send("hello", null, "OkHttp", "42", "test", false)
        awaitSendError()
        assertEquals("new-session", context.tokenPrefs().getString(AppConstants.KICK_ACCESS_TOKEN, null))
        assertEquals("new-refresh", context.tokenPrefs().getString(AppConstants.KICK_REFRESH_TOKEN, null))
    }

    @Test fun staleRetryUnauthorizedCannotClearNewLogin() = runBlocking {
        oauthLogin()
        sendHandler = { req ->
            when {
                req.url.encodedPath.endsWith("/refresh") -> sendResponse(req, 200,
                    """{"access_token":"fresh-session","refresh_token":"fresh-refresh","expires_in":3600,"token_type":"Bearer"}""")
                req.method == "POST" -> {
                    if (req.header("Authorization") == "Bearer fresh-session") {
                        context.tokenPrefs().edit().putString(AppConstants.KICK_ACCESS_TOKEN, "new-session")
                            .putString(AppConstants.KICK_REFRESH_TOKEN, "new-refresh").commit()
                    }
                    sendResponse(req, 401, "{}")
                }
                else -> null
            }
        }
        viewModel.send("hello", null, "OkHttp", "42", "test", false)
        awaitSendError()
        assertEquals(2, requests.count { it.url.encodedPath == "/public/v1/chat" })
        assertEquals("new-session", context.tokenPrefs().getString(AppConstants.KICK_ACCESS_TOKEN, null))
        assertEquals("new-refresh", context.tokenPrefs().getString(AppConstants.KICK_REFRESH_TOKEN, null))
    }

    @Test fun revokedCurrentSessionStillLogsOut() = runBlocking {
        for (google in listOf(false, true)) {
            oauthLogin()
            if (google) login()
            viewModel.chatMessages.clear()
            sendHandler = { req ->
                when {
                    req.url.encodedPath.endsWith("/refresh") -> sendResponse(req, 400, """{"code":"invalid_grant"}""")
                    req.method == "POST" -> sendResponse(req, 401, "{}")
                    else -> null
                }
            }
            viewModel.send("hello", null, "OkHttp", "42", "test", false)
            awaitSendError()
            assertNull(context.tokenPrefs().getString(AppConstants.KICK_ACCESS_TOKEN, null))
            assertNull(context.tokenPrefs().getString(AppConstants.KICK_REFRESH_TOKEN, null))
        }
    }

    @Test fun concurrentRejectedTokensShareOneRefreshRequest() = runBlocking {
        oauthLogin()
        sendHandler = { req ->
            if (req.url.encodedPath.endsWith("/refresh")) {
                sendResponse(req, 200, """{"access_token":"fresh-session","refresh_token":"fresh-refresh","expires_in":3600,"token_type":"Bearer"}""")
            } else null
        }
        val results = kotlinx.coroutines.coroutineScope {
            List(2) {
                async(Dispatchers.IO) {
                    kick.getKickPublicApiHeadersWithRefresh("OkHttp", forceRefresh = true,
                        expectedAccessToken = "test-session", propagateFailure = true)
                }
            }.map { it.await() }
        }
        assertEquals(1, requests.count { it.url.encodedPath.endsWith("/refresh") })
        assertTrue(results.all { it[AppConstants.HEADER_TOKEN]?.contains("fresh-session") == true })
    }

    @Test fun selectedNativeEmoteSurvivesMissingAndReloadedCatalog() {
        viewModel.rememberSelectedKickEmote("collectiblesdanse", "101")
        val rebuild = ChatViewModel::class.java.getDeclaredMethod("rebuildKickEmoteTokenMap")
            .apply { isAccessible = true }
        rebuild.invoke(viewModel)
        val tokensField = ChatViewModel::class.java.getDeclaredField("kickEmoteTokenMap")
            .apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val tokens = tokensField.get(viewModel) as Map<String, String>
        assertEquals("[emote:101:collectiblesdanse]", encodeKickChatMessage("collectiblesdanse", tokens))
        viewModel.rememberSelectedKickEmote("SevenTV", null)
        viewModel.rememberSelectedKickEmote("invalid", "-1")
        @Suppress("UNCHECKED_CAST")
        val unchanged = tokensField.get(viewModel) as Map<String, String>
        assertEquals("SevenTV invalid", encodeKickChatMessage("SevenTV invalid", unchanged))
    }

    @Test fun whispersStayLocalInBothCommandModesAndReplies() {
        context.tokenPrefs().edit()
            .putString(AppConstants.KICK_USER_ID, "43")
            .putString(AppConstants.KICK_ACCESS_TOKEN, "test-session")
            .putString(AppConstants.KICK_LOGIN_METHOD, AppConstants.KICK_LOGIN_METHOD_GOOGLE)
            .commit()
        viewModel.send("/w someone private", null, "OkHttp", "42", "test", useApiCommands = true)
        viewModel.send("/WHISPER\tsomeone private", null, "OkHttp", "42", "test", useApiCommands = false)
        viewModel.send("/w someone private", "reply-id", "OkHttp", "42", "test", useApiCommands = true)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(3, viewModel.chatMessages.size)
        assertTrue(viewModel.chatMessages.all { it.systemMsg?.contains("not available") == true })
        assertFalse("Whisper text must never be sent to channel chat", requests.any { it.method == "POST" })
    }

    @Test fun deletingMessagesPreservesDonationAndGiftContent() {
        val donation = KicksDonation(100)
        val gift = GiftedSubInfo("Gifter")
        val message = ChatMessage(id = "event", timestamp = 5000, kicksDonation = donation, giftedSubInfo = gift)
        val method = ChatViewModel::class.java.getDeclaredMethod("createDeletedMessage", ChatMessage::class.java)
            .apply { isAccessible = true }
        val deleted = method.invoke(viewModel, message) as ChatMessage

        assertTrue(deleted.isDeleted)
        assertEquals(message.timestamp, deleted.timestamp)
        assertSame(donation, deleted.kicksDonation)
        assertSame(gift, deleted.giftedSubInfo)
    }
    @Test fun relativeReplayTimestampsPreserveDonationAndGiftContent() {
        val donation = KicksDonation(100, giftName = "Gift")
        val gift = GiftedSubInfo("Gifter", count = 5)
        val message = ChatMessage(id = "event", timestamp = 5000, isDeleted = true,
            kicksDonation = donation, giftedSubInfo = gift)
        val method = ChatViewModel::class.java.getDeclaredMethod("withRelativeReplayTimestamp",
            ChatMessage::class.java, Long::class.javaPrimitiveType).apply { isAccessible = true }
        val relative = method.invoke(viewModel, message, 2000L) as ChatMessage

        assertEquals(3000L, relative.timestamp)
        assertTrue(relative.isDeleted)
        assertSame(donation, relative.kicksDonation)
        assertSame(gift, relative.giftedSubInfo)
    }
    @Test fun moderatedOptimisticRowsStayDeletedAfterEchoInPlaceAndAfterReordering() = runBlocking {
        for (hasFollowingMessage in listOf(false, true)) {
            val pending = ChatMessage(id = "pending:test", userId = "43", message = "hello", isPending = true, isDeleted = true)
            @Suppress("UNCHECKED_CAST")
            val raw = ChatViewModel::class.java.getDeclaredField("rawChatMessages").apply { isAccessible = true }
                .get(viewModel) as MutableList<ChatMessage>
            raw.clear()
            viewModel.chatMessages.clear()
            raw += pending
            viewModel.chatMessages += pending
            if (hasFollowingMessage) {
                val other = ChatMessage(id = "other", userId = "44", message = "later")
                raw += other
                viewModel.chatMessages += other
            }
            val tracker = com.xtrakick.app.util.chat.OptimisticChatTracker()
            tracker.register("pending:test", null, "hello", "43", "tester", false, 0L)
            val server = ChatMessage(id = "server", userId = "43", message = "hello")
            val match = tracker.matchIncomingEcho(server)!!
            val method = ChatViewModel::class.java.getDeclaredMethod("reconcileOptimisticEcho",
                com.xtrakick.app.util.chat.OptimisticChatTracker.EchoMatch::class.java,
                ChatMessage::class.java, Continuation::class.java).apply { isAccessible = true }
            suspendCoroutineUninterceptedOrReturn<Unit> { cont -> method.invoke(viewModel, match, server, cont) }
            assertFalse(viewModel.chatMessages.any { it.id == "pending:test" })
            assertTrue(viewModel.chatMessages.single { it.id == "server" }.isDeleted)
            assertTrue(raw.single { it.id == "server" }.isDeleted)
            if (hasFollowingMessage) assertEquals("server", viewModel.chatMessages.last().id)
        }
    }

    @Test fun emoteOnlyModeUsesHintWithoutDuplicatingTheSendErrorInChat() {
        viewModel.roomState.value = com.xtrakick.app.model.chat.RoomState("1", null, null, null, null)
        val evaluate = ChatViewModel::class.java.getDeclaredMethod("evaluateChatRestriction",
            String::class.java, String::class.java).apply { isAccessible = true }
        evaluate.invoke(viewModel, "test", "Test")
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(com.xtrakick.app.util.chat.KickChatSendErrorMapper.Reason.EMOTES_ONLY,
            viewModel.chatRestriction.value?.reason)
        assertEquals(context.getString(com.xtrakick.app.R.string.room_emote), viewModel.chatRestriction.value?.inputHint)
        assertTrue(viewModel.chatMessages.isEmpty())
        val format = ChatViewModel::class.java.getDeclaredMethod("formatKickChatSendError", Throwable::class.java,
            com.xtrakick.app.util.chat.KickChatSendErrorMapper.Reason::class.java, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }
        assertEquals("This chat is emote-only.", format.invoke(viewModel, java.io.IOException("emote only"),
            com.xtrakick.app.util.chat.KickChatSendErrorMapper.Reason.EMOTES_ONLY, false))
    }

    @Test fun chatRestrictionsUseHintsWithoutAddingDuplicateTimelineNotices() {
        val evaluate = ChatViewModel::class.java.getDeclaredMethod("evaluateChatRestriction",
            String::class.java, String::class.java).apply { isAccessible = true }
        val modes = listOf(
            com.xtrakick.app.model.chat.RoomState("1", null, null, null, null),
            com.xtrakick.app.model.chat.RoomState(null, null, null, null, "1"),
            com.xtrakick.app.model.chat.RoomState(null, "0", null, null, null),
            com.xtrakick.app.model.chat.RoomState(null, "10", null, null, null),
        )
        for (mode in modes) {
            viewModel.roomState.value = mode
            evaluate.invoke(viewModel, "test", "Test")
            shadowOf(Looper.getMainLooper()).idle()
            assertNotNull(viewModel.chatRestriction.value)
            assertTrue(viewModel.chatMessages.isEmpty())
        }
        viewModel.roomState.value = com.xtrakick.app.model.chat.RoomState(null, null, null, null, null)
        evaluate.invoke(viewModel, "test", "Test")
        assertNull(viewModel.chatRestriction.value)
    }

    @Test fun sendRestrictionMessagesStayConciseAndKeepConfiguredDurations() {
        val format = ChatViewModel::class.java.getDeclaredMethod("formatKickChatSendError", Throwable::class.java,
            com.xtrakick.app.util.chat.KickChatSendErrorMapper.Reason::class.java, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }
        val cases = mapOf(
            com.xtrakick.app.util.chat.KickChatSendErrorMapper.Reason.SUBSCRIBERS_ONLY to "This chat is subscribers-only.",
            com.xtrakick.app.util.chat.KickChatSendErrorMapper.Reason.FOLLOWERS_ONLY to "This chat is followers-only.",
            com.xtrakick.app.util.chat.KickChatSendErrorMapper.Reason.RATE_LIMITED to "You are sending messages too quickly.",
            com.xtrakick.app.util.chat.KickChatSendErrorMapper.Reason.BOT_PROTECTION to "Bot protection is active.",
        )
        for ((restriction, expected) in cases) {
            assertEquals(expected, format.invoke(viewModel, java.io.IOException("rejected"), restriction, true))
        }
        viewModel.roomState.value = com.xtrakick.app.model.chat.RoomState(null, null, null, "5", null)
        assertEquals("Slow mode: 5 seconds between messages.",
            format.invoke(viewModel, java.io.IOException("slow mode"), com.xtrakick.app.util.chat.KickChatSendErrorMapper.Reason.SLOW_MODE, false))
        viewModel.roomState.value = com.xtrakick.app.model.chat.RoomState(null, "10", null, null, null)
        val expected = context.getString(com.xtrakick.app.R.string.kick_chat_send_followers_for,
            com.xtrakick.app.util.KickApiHelper.getDurationFromSeconds(context, "600"))
        assertEquals(expected, format.invoke(viewModel, java.io.IOException("followers only"), com.xtrakick.app.util.chat.KickChatSendErrorMapper.Reason.FOLLOWERS_ONLY, false))
    }

    private val context = RuntimeEnvironment.getApplication()
    private val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
    private val executor = Executors.newSingleThreadExecutor()
    private val json = Json { ignoreUnknownKeys = true }
    private val requests = CopyOnWriteArrayList<Request>()
    private var sendHandler: ((Request) -> Response?)? = null
    private var historyMode = "empty"
    private var channelCategory = ""
    private var livestreamStatus = 200
    private var testChannelMode = "live"
    private var testLivestreamCreatedAt: String? = null
    private var pollJson = "{}"
    private var predictionJson = "{}"
    private val message = """{"id":"m1","content":"hello","created_at":"2026-11-02T10:00:00Z","sender":{"id":43,"username":"tester"}}"""
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        requests += request
        sendHandler?.invoke(request)?.let { return@addInterceptor it }
        val path = request.url.encodedPath
        var status = 200
        val body = when {
            path.endsWith("/polls") -> pollJson
            path.endsWith("/predictions/latest") -> predictionJson
            path == "/api/v2/channels/test" -> when (testChannelMode) {
                "offline" -> """{"id":42,"user_id":43,"slug":"test","livestream":null}"""
                "error" -> {
                    status = 500
                    "{}"
                }
                else -> {
                    val createdAtJson = testLivestreamCreatedAt?.let { ""","created_at":"$it"""" }.orEmpty()
                    """
                        {"id":42,"user_id":43,"slug":"test","livestream":{
                        "id":17,"session_title":"Live title","viewer_count":50$createdAtJson$channelCategory}}
                    """
                }
            }
            path == "/api/v2/channels/test/livestream" -> {
                status = livestreamStatus
                """{"data":{"id":17,"categories":[{
                "id":8,"name":"Grand Theft Auto V (GTA)","slug":"grand-theft-auto-v"}]}}"""
            }
            path == "/api/v2/channels/quiet" -> """{"id":42,"user_id":43,"slug":"quiet","chatroom":{"id":9}}"""
            path == "/api/v2/channels/quiet/livestream" -> """{"data":{"id":17,"viewer_count":21}}"""
            path == "/api/v1/chat/42/history" -> when (historyMode) {
                "error" -> { status = 503; "{}" }
                "malformed" -> if (request.url.host == "web.kick.com") "{}" else """{"data":{"messages":[$message]}}"""
                else -> """{"data":{"messages":[]}}"""
            }
            path == "/api/v2/channels/42/messages" -> """{"messages":[$message]}"""
            else -> "{}"
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("fixture")
            .body(body.toResponseBody("application/json".toMediaType())).build()
    }.build()
    private val kick = KickRepository(context, client, null, executor, json,
        AuthRepository(null, null, executor, client, json), KickOfficialApiClient(context, client, json))
    private val publicApi = KickPublicApiRepository(null, null, executor, client, json)
    private val follows = LocalFollowChannelRepository(database.localFollowsChannel(), database)
    private val notifications = NotificationUsersRepository(context, database.notificationsDao(), kick, dagger.Lazy { error("Unused FCM") })
    private val shown = ShownNotificationsRepository(context, database.shownNotificationsDao(), kick, publicApi, notifications, follows)
    private val player = PlayerRepository(context, null, null, executor, client, json, kick, database.recentEmotes(), database.videoPositions())
    private val viewModel = ChatViewModel(context, kick, MutedChatUsersRepository(database.mutedChatUsers()),
        KickAccountMutedUsersStore(kick), player, shown, null, json)
    private val store = ViewModelStore().apply { put("chat", viewModel) }

    @After fun close() {
        store.clear()
        shadowOf(Looper.getMainLooper()).idle()
        database.close()
        ChatBannerDismissalStore(context).clear()
        context.tokenPrefs().edit().clear().commit()
        context.prefs().edit().remove(AppConstants.KICK_DEBUG_OAUTH_BACKEND_OVERRIDE).remove(AppConstants.CHAT_POLLS_SHOW).remove(AppConstants.CHAT_PREDICTIONS_SHOW).commit()
        executor.shutdownNow()
    }

    private fun login() {
        context.tokenPrefs().edit()
            .putString(AppConstants.KICK_USER_ID, "43")
            .putString(AppConstants.KICK_ACCESS_TOKEN, "test-session")
            .putString(AppConstants.KICK_LOGIN_METHOD, AppConstants.KICK_LOGIN_METHOD_GOOGLE)
            .commit()
    }

    private fun applyPrediction(value: Prediction) {
        ChatViewModel::class.java.getDeclaredMethod("applyPredictionUpdate", Prediction::class.java)
            .apply { isAccessible = true }.invoke(viewModel, value)
    }

    private fun applyPoll(value: Poll) {
        ChatViewModel::class.java.getDeclaredMethod("applyPollUpdate", Poll::class.java)
            .apply { isAccessible = true }.invoke(viewModel, value)
    }

    private suspend fun refreshPrediction() = withTimeout(5_000) {
        viewModel.refreshKickChannelPointState("OkHttp", "42", "test")
        while (viewModel.latestPrediction.value == null) {
            shadowOf(Looper.getMainLooper()).idle()
            delay(5)
        }
    }

    @Test fun refreshHonorsDisabledBannerPreferences() = runBlocking {
        login()
        context.prefs().edit().putBoolean(AppConstants.CHAT_POLLS_SHOW, false)
            .putBoolean(AppConstants.CHAT_PREDICTIONS_SHOW, false).commit()
        pollJson = """{"poll":{"id":"poll1","title":"Poll","remaining":60,"options":[{"id":1,"label":"Yes","votes":2}]}}"""
        predictionJson = """{"prediction":{"id":"p1","status":"OPEN","title":"Question","outcomes":[]}}"""

        refreshPrediction()

        assertNull(viewModel.poll.value)
        assertNull(viewModel.prediction.value)
        assertEquals("OPEN", viewModel.latestPrediction.value?.status)
    }

    @Test fun terminalRefreshReplacesCurrentOpenPrediction() = runBlocking {
        login()
        for (status in listOf("RESOLVED", "CANCELED", "RESOLVE_PENDING", "CANCEL_PENDING")) {
            applyPrediction(Prediction("p1", null, null, emptyList(), null, "OPEN", "Question", null))
            viewModel.latestPrediction.value = null
            predictionJson = """{"prediction":{"id":"p1","status":"$status","title":"Question","outcomes":[]}}"""

            refreshPrediction()

            assertEquals(status, viewModel.prediction.value?.status)
        }
    }

    @Test fun reenabledBannersCanShowTheSamePollAndPrediction() {
        val poll = Poll("poll1", "Question", "ACTIVE", emptyList(), 0, 60_000)
        val prediction = Prediction("p1", null, null, emptyList(), null, "OPEN", "Question", null)
        applyPoll(poll)
        applyPrediction(prediction)
        context.prefs().edit().putBoolean(AppConstants.CHAT_POLLS_SHOW, false)
            .putBoolean(AppConstants.CHAT_PREDICTIONS_SHOW, false).commit()
        applyPoll(poll)
        applyPrediction(prediction)
        assertNull(viewModel.poll.value)
        assertNull(viewModel.prediction.value)

        context.prefs().edit().putBoolean(AppConstants.CHAT_POLLS_SHOW, true)
            .putBoolean(AppConstants.CHAT_PREDICTIONS_SHOW, true).commit()
        applyPoll(poll)
        applyPrediction(prediction)

        assertFalse(viewModel.pollClosed)
        assertFalse(viewModel.predictionClosed)
    }

    @Test fun pastPredictionRefreshStaysInChannelPointsWithoutOpeningBanner() = runBlocking {
        login()
        predictionJson = """{"prediction":{"id":"past","status":"RESOLVED","title":"Question","outcomes":[]}}"""

        refreshPrediction()

        assertEquals("RESOLVED", viewModel.latestPrediction.value?.status)
        assertNull(viewModel.prediction.value)
    }

    @Test fun optimisticPollVotePreservesRemainingCountdown() {
        applyPoll(Poll("poll1", "Question", "ACTIVE", listOf(Poll.PollChoice(1, "Yes", 2)), 2, 60_000))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(20))
        assertEquals(40, viewModel.pollSecondsLeft.value)

        viewModel.applyOptimisticPollVote(1, null)

        assertEquals(40, viewModel.pollSecondsLeft.value)
        assertEquals(true, viewModel.poll.value?.hasVoted)
        assertEquals(3, viewModel.poll.value?.totalVotes)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(40))
        assertTrue(viewModel.poll.value?.isEnded() == true)
    }

    @Test fun pollVoteResponseWithoutTimingKeepsCountdownAndServerTimingStillUpdatesIt() {
        applyPoll(Poll("poll1", "Question", "ACTIVE", emptyList(), 0, 60_000))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(20))

        viewModel.applyOptimisticPollVote(1, Poll("poll1", "Question", "ACTIVE", emptyList(), 1, null))
        assertEquals(40, viewModel.pollSecondsLeft.value)

        applyPoll(Poll("poll1", "Question", "ACTIVE", emptyList(), 1, 30_000))
        assertEquals(30, viewModel.pollSecondsLeft.value)
    }

    @Test fun dismissedPredictionStaysClosedAcrossRefreshAndReopenedViewModel() = runBlocking {
        login()
        predictionJson = """{"prediction":{"id":"p_locked","status":"LOCKED","title":"Win match","outcomes":[]}}"""

        refreshPrediction()
        assertEquals("p_locked", viewModel.prediction.value?.id)

        viewModel.dismissPrediction()
        assertTrue(viewModel.predictionClosed)
        assertNull(viewModel.prediction.value)

        // Simulate minimize/resume refresh on the same stream.
        viewModel.latestPrediction.value = null
        refreshPrediction()
        assertTrue(viewModel.predictionClosed)
        assertNull(viewModel.prediction.value)
        assertEquals("p_locked", viewModel.latestPrediction.value?.id)

        // Even if the prediction later resolves, manual dismissal keeps the banner closed.
        applyPrediction(Prediction("p_locked", null, null, emptyList(), null, "RESOLVED", "Win match", null))
        assertTrue(viewModel.predictionClosed)
        assertNull(viewModel.prediction.value)

        // Simulate reopening the stream (fresh ChatViewModel).
        val reopened = ChatViewModel(
            context, kick, MutedChatUsersRepository(database.mutedChatUsers()),
            KickAccountMutedUsersStore(kick), player, shown, null, json
        )
        try {
            withTimeout(5_000) {
                reopened.refreshKickChannelPointState("OkHttp", "42", "test")
                while (reopened.latestPrediction.value == null) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(5)
                }
            }
            assertNull(reopened.prediction.value)
            assertTrue(reopened.predictionClosed)
        } finally {
            ViewModelStore().apply { put("reopened", reopened) }.clear()
        }
    }

    @Test fun dismissedPollStaysClosedAcrossRefreshAndReopenedViewModel() = runBlocking {
        login()
        testChannelMode = "offline"
        pollJson = """{"poll":{"id":"poll_keep_closed","title":"Poll","remaining":60,"options":[{"id":1,"label":"Yes","votes":2}]}}"""
        predictionJson = """{"prediction":{"id":"p_marker0","status":"RESOLVED","title":"Done","outcomes":[]}}"""

        refreshPrediction()
        assertEquals("poll_keep_closed", viewModel.poll.value?.id)

        viewModel.dismissPoll()
        assertTrue(viewModel.pollClosed)
        assertNull(viewModel.poll.value)

        // Same poll ending or refreshing must not reopen after dismissal.
        applyPoll(Poll("poll_keep_closed", "Poll", "COMPLETED", emptyList(), 2, 0))
        assertTrue(viewModel.pollClosed)
        assertNull(viewModel.poll.value)

        val reopened = ChatViewModel(
            context, kick, MutedChatUsersRepository(database.mutedChatUsers()),
            KickAccountMutedUsersStore(kick), player, shown, null, json
        )
        try {
            requests.clear()
            predictionJson = """{"prediction":{"id":"p_marker","status":"RESOLVED","title":"Done","outcomes":[]}}"""
            withTimeout(5_000) {
                reopened.refreshKickChannelPointState("OkHttp", "42", "test")
                while (reopened.latestPrediction.value == null) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(5)
                }
            }
            assertTrue(requests.any { it.url.encodedPath.endsWith("/polls") })
            assertNull(reopened.poll.value)
            assertTrue(reopened.pollClosed)
            assertEquals("poll_keep_closed", reopened.latestPoll.value?.id)
        } finally {
            ViewModelStore().apply { put("reopened", reopened) }.clear()
        }
    }

    @Test fun endedPollAutoTimeoutStaysHiddenAcrossReopenedViewModel() = runBlocking {
        login()
        pollJson = """{"poll":{"id":"poll_auto_hide","title":"Poll","remaining":1,"options":[{"id":1,"label":"Yes","votes":2}]}}"""
        predictionJson = """{"prediction":{"id":"p_marker1","status":"RESOLVED","title":"Done","outcomes":[]}}"""

        refreshPrediction()
        assertEquals("poll_auto_hide", viewModel.poll.value?.id)

        // 1s active countdown + 20s result display timeout.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(22))
        assertTrue(viewModel.pollClosed)
        assertNull(viewModel.poll.value)

        // Even if server briefly returns the same poll again, reopened ViewModel stays closed.
        val reopened = ChatViewModel(
            context, kick, MutedChatUsersRepository(database.mutedChatUsers()),
            KickAccountMutedUsersStore(kick), player, shown, null, json
        )
        try {
            predictionJson = """{"prediction":{"id":"p_marker2","status":"RESOLVED","title":"Done","outcomes":[]}}"""
            withTimeout(5_000) {
                reopened.refreshKickChannelPointState("OkHttp", "42", "test")
                while (reopened.latestPrediction.value == null) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(5)
                }
            }
            assertNull(reopened.poll.value)
            assertTrue(reopened.pollClosed)
        } finally {
            ViewModelStore().apply { put("reopened", reopened) }.clear()
        }
    }

    @Test fun lockedPredictionTimeoutStaysHiddenAcrossRefreshButAllowsLiveResolution() = runBlocking {
        login()
        predictionJson = """{"prediction":{"id":"p_timeout","status":"LOCKED","title":"Locked pred","outcomes":[]}}"""

        refreshPrediction()
        assertEquals("LOCKED", viewModel.prediction.value?.status)

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(21))
        assertTrue(viewModel.predictionClosed)
        assertNull(viewModel.prediction.value)

        // Refreshing the same LOCKED prediction must keep it hidden.
        viewModel.latestPrediction.value = null
        refreshPrediction()
        assertTrue(viewModel.predictionClosed)
        assertNull(viewModel.prediction.value)

        // If the prediction later resolves live without user dismissal, show the result once.
        applyPrediction(Prediction("p_timeout", null, null, emptyList(), null, "RESOLVED", "Locked pred", null))
        assertFalse(viewModel.predictionClosed)
        assertEquals("RESOLVED", viewModel.prediction.value?.status)

        // Once the terminal result times out, it stays hidden too.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(21))
        assertTrue(viewModel.predictionClosed)
        assertNull(viewModel.prediction.value)
        applyPrediction(Prediction("p_timeout", null, null, emptyList(), null, "RESOLVED", "Locked pred", null))
        assertTrue(viewModel.predictionClosed)
        assertNull(viewModel.prediction.value)
    }

    @Test fun offlineChannelLoadsActivePollAndKeepsDismissedPollInChannelPoints() = runBlocking {
        login()
        pollJson = """{"poll":{"id":"poll_offline","title":"Poll","remaining":60,"options":[{"id":1,"label":"Yes","votes":2}]}}"""
        predictionJson = """{"prediction":{"id":"p_offline","status":"LOCKED","title":"Stale locked","outcomes":[]}}"""

        withTimeout(5_000) {
            viewModel.refreshKickChannelPointState("OkHttp", "42", "quiet")
            while (viewModel.latestPrediction.value == null) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(5)
            }
        }

        assertEquals("poll_offline", viewModel.poll.value?.id)
        assertNull(viewModel.prediction.value)
        assertEquals("p_offline", viewModel.latestPrediction.value?.id)

        viewModel.dismissPoll()
        assertNull(viewModel.poll.value)
        assertEquals("poll_offline", viewModel.latestPoll.value?.id)
        viewModel.latestPrediction.value = null
        viewModel.refreshKickChannelPointState("OkHttp", "42", "quiet")
        awaitMainUntil { viewModel.latestPrediction.value != null }
        assertNull(viewModel.poll.value)
        assertTrue(viewModel.pollClosed)
        assertEquals("poll_offline", viewModel.latestPoll.value?.id)
        viewModel.applyOptimisticPollVote(1, serverPoll = null)
        assertEquals(true, viewModel.latestPoll.value?.hasVoted)
        assertNull(viewModel.poll.value)
    }

    @Test fun offlineActivePredictionStaysAvailableAfterBannerDismissal() = runBlocking {
        login()
        testChannelMode = "offline"
        predictionJson = """{"prediction":{"id":"offline_open","status":"OPEN","title":"Offline prediction","outcomes":[]}}"""
        refreshPrediction()
        assertEquals("offline_open", viewModel.prediction.value?.id)

        viewModel.dismissPrediction()
        assertNull(viewModel.prediction.value)
        assertEquals("offline_open", viewModel.latestPrediction.value?.id)
        viewModel.latestPrediction.value = null
        refreshPrediction()
        assertNull(viewModel.prediction.value)
        assertEquals("offline_open", viewModel.latestPrediction.value?.id)
        assertTrue(viewModel.latestPrediction.value?.isActive() == true)
    }

    @Test fun staleLockedPredictionDoesNotAutoOpenBannerOnStreamOpen() = runBlocking {
        login()
        val oldTime = Instant.now().minus(Duration.ofHours(2)).toString()
        predictionJson = """{"prediction":{"id":"p_old","status":"LOCKED","title":"Old locked","created_at":"$oldTime","updated_at":"$oldTime","outcomes":[]}}"""

        refreshPrediction()

        assertEquals("p_old", viewModel.latestPrediction.value?.id)
        assertNull(viewModel.prediction.value)
    }

    @Test fun previousStreamPredictionDoesNotOpenBannerWhileCurrentStreamPredictionOpens() = runBlocking {
        login()
        val streamStart = Instant.now().minusSeconds(60)
        testLivestreamCreatedAt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneOffset.UTC)
            .format(streamStart)
        val beforeStream = streamStart.minusSeconds(120).toString()
        predictionJson = """{"prediction":{"id":"p_prev","status":"OPEN","title":"Prev stream","created_at":"$beforeStream","outcomes":[]}}"""

        refreshPrediction()
        assertEquals("p_prev", viewModel.latestPrediction.value?.id)
        assertNull(viewModel.prediction.value)

        viewModel.latestPrediction.value = null
        val afterStreamOffset = DateTimeFormatter.ISO_OFFSET_DATE_TIME
            .withZone(ZoneOffset.UTC)
            .format(streamStart.plusSeconds(30))
        predictionJson = """{"prediction":{"id":"p_curr","status":"OPEN","title":"Curr stream","created_at":"$afterStreamOffset","outcomes":[]}}"""

        refreshPrediction()
        assertEquals("p_curr", viewModel.prediction.value?.id)
    }

    @Test fun activePollRemainsAvailableWhenChannelGoesOfflineOrLiveStatusFails() = runBlocking {
        login()
        val nowIso = Instant.now().toString()
        pollJson = """{"poll":{"id":"p_live","title":"Live poll","remaining":60,"options":[{"id":1,"label":"Yes","votes":2}]}}"""
        predictionJson = """{"prediction":{"id":"pred_live","status":"LOCKED","title":"Live locked","created_at":"$nowIso","updated_at":"$nowIso","outcomes":[]}}"""

        viewModel.refreshKickChannelPointState("OkHttp", "42", "test", verifyChannelLive = true)
        awaitMainUntil { viewModel.poll.value?.id == "p_live" && viewModel.prediction.value?.id == "pred_live" }

        testChannelMode = "offline"
        viewModel.latestPrediction.value = null
        val offlinePollReqsBefore = requests.count { it.url.encodedPath == "/api/v2/channels/test" }
        viewModel.refreshKickChannelPointState("OkHttp", "42", "test", forceRefresh = false, verifyChannelLive = true)
        awaitMainUntil {
            requests.count { it.url.encodedPath == "/api/v2/channels/test" } > offlinePollReqsBefore &&
                viewModel.latestPrediction.value != null
        }
        assertEquals("p_live", viewModel.poll.value?.id)

        val dismissalStore = ChatBannerDismissalStore(context)
        assertFalse(dismissalStore.isPollDismissed(Poll("p_live", "Live poll", "ACTIVE", emptyList(), 0, 0), "test"))
        assertFalse(
            dismissalStore.isPredictionHidden(
                Prediction("pred_live", null, null, emptyList(), null, "LOCKED", "Live locked", null),
                "test",
            )
        )

        testChannelMode = "live"
        viewModel.refreshKickChannelPointState("OkHttp", "42", "test", verifyChannelLive = true)
        awaitMainUntil { viewModel.poll.value?.id == "p_live" && viewModel.prediction.value?.id == "pred_live" }

        testChannelMode = "error"
        viewModel.latestPrediction.value = null
        viewModel.streamId = "17"
        val errorReqsBefore = requests.count { it.url.encodedPath == "/api/v2/channels/test" }
        viewModel.refreshKickChannelPointState("OkHttp", "42", "test", verifyChannelLive = true)
        awaitMainUntil {
            requests.count { it.url.encodedPath == "/api/v2/channels/test" } > errorReqsBefore &&
                viewModel.latestPrediction.value != null
        }
        assertEquals("p_live", viewModel.poll.value?.id)
    }

    @Test fun emptyPollDeleteEventAndIdlessPollUpdateRespectDismissal() = runBlocking {
        login()
        pollJson = """{"poll":{"id":"123","title":"Vote","remaining":60,"options":[{"id":1,"label":"Yes","votes":2}]}}"""
        viewModel.refreshKickChannelPointState("OkHttp", "42", "test")
        awaitMainUntil { viewModel.poll.value?.id == "123" }

        val listener = createKickListener()
        dispatchKickChatEvent(listener, "PollDeleteEvent", "{}")
        assertNull(viewModel.poll.value)
        assertNull(viewModel.latestPoll.value)
        assertTrue(viewModel.pollClosed)

        dispatchKickChatEvent(
            listener,
            "PollUpdateEvent",
            """{"title":"Vote","options":[{"id":1,"label":"Yes","votes":3}],"remaining":45}""",
        )
        assertNull(viewModel.poll.value)
        assertTrue(viewModel.pollClosed)

        dispatchKickChatEvent(
            listener,
            "PollUpdateEvent",
            """{"title":"New Question","options":[{"id":1,"label":"A","votes":1}],"remaining":45}""",
        )
        assertEquals("New Question", viewModel.poll.value?.title)
        assertFalse(viewModel.pollClosed)
    }

    @Test fun activePollRemainsInLatestPollAfterDismissalAndClearsOnNullPollsResponse() = runBlocking {
        login()
        pollJson = """{"poll":{"id":"poll_keep","title":"Keep in sheet","remaining":60,"options":[{"id":1,"label":"Yes","votes":2}]}}"""
        viewModel.refreshKickChannelPointState("OkHttp", "42", "test")
        awaitMainUntil { viewModel.poll.value?.id == "poll_keep" }

        viewModel.dismissPoll()
        assertNull(viewModel.poll.value)
        assertTrue(viewModel.pollClosed)
        assertEquals("poll_keep", viewModel.latestPoll.value?.id)
        assertTrue(viewModel.latestPoll.value?.isActive() == true)

        pollJson = "{}"
        val pollReqsBefore = requests.count { it.url.encodedPath.endsWith("/polls") }
        viewModel.refreshKickChannelPointState("OkHttp", "42", "test")
        awaitMainUntil {
            requests.count { it.url.encodedPath.endsWith("/polls") } > pollReqsBefore &&
                viewModel.latestPoll.value == null
        }
    }

    @Test fun startLiveRewindChatClearsLiveBannersWithoutPersistingDismissal() = runBlocking {
        applyPoll(Poll("p_rew", "Rewind poll", "ACTIVE", listOf(Poll.PollChoice(1, "Yes", 1)), 1, 60_000))
        applyPrediction(Prediction("pred_rew", null, null, emptyList(), null, "OPEN", "Rewind pred", null))
        assertNotNull(viewModel.poll.value)
        assertNotNull(viewModel.prediction.value)

        viewModel.startLiveRewindChat("42", "test", "Test", System.currentTimeMillis() - 60_000L, 10_000L, { 10_000L })

        assertNull(viewModel.poll.value)
        assertNull(viewModel.prediction.value)
        assertNull(viewModel.latestPoll.value)
        assertNull(viewModel.latestPrediction.value)

        val dismissalStore = ChatBannerDismissalStore(context)
        assertFalse(dismissalStore.isPollDismissed(Poll("p_rew", "Rewind poll", "ACTIVE", emptyList(), 0, 0), "test"))
        assertFalse(
            dismissalStore.isPredictionHidden(
                Prediction("pred_rew", null, null, emptyList(), null, "OPEN", "Rewind pred", null),
                "test",
            )
        )
    }

    @Test fun onChatEventPredictionAndStopStreamUseSessionGenerationAndMainDispatch() = runBlocking {
        val liveListener = createKickListener()
        dispatchKickChatEvent(
            liveListener,
            "PredictionCreated",
            """{"id":"p_ws","title":"WS pred","status":"OPEN","duration":120,"outcomes":[]}""",
        )
        assertEquals("p_ws", viewModel.prediction.value?.id)

        viewModel.dismissPrediction()
        dispatchKickChatEvent(
            liveListener,
            "App\\Events\\PredictionLocked",
            """{"id":"p_ws","title":"WS pred","status":"LOCKED","outcomes":[]}""",
        )
        assertNull(viewModel.prediction.value)
        assertTrue(viewModel.predictionClosed)

        applyPoll(Poll("p_stop", "Stop poll", "ACTIVE", emptyList(), 0, 60_000))
        applyPrediction(Prediction("p_stop2", null, null, emptyList(), null, "OPEN", "Stop pred", null))
        dispatchKickChatEvent(liveListener, "App\\Events\\StopStreamBroadcast", "{}")
        assertNull(viewModel.poll.value)
        assertNull(viewModel.prediction.value)

        val dismissalStore = ChatBannerDismissalStore(context)
        assertFalse(dismissalStore.isPollDismissed(Poll("p_stop", "Stop poll", "ACTIVE", emptyList(), 0, 0), "test"))
        assertFalse(
            dismissalStore.isPredictionHidden(
                Prediction("p_stop2", null, null, emptyList(), null, "OPEN", "Stop pred", null),
                "test",
            )
        )

        viewModel.disconnect()
        dispatchKickChatEvent(
            liveListener,
            "PollUpdateEvent",
            """{"poll_id":"p_stale","title":"Stale WS poll","options":[{"id":1,"label":"A","votes":1}],"remaining":30}""",
        )
        assertNull(viewModel.poll.value)
    }

    @Test fun newInstanceSetsVerifyChannelLiveFlag() {
        val playerChatArgs = ChatFragment.newInstance("42", "test", "Test", "17", AppConstants.KICK).requireArguments()
        val profileChatArgs = ChatFragment.newInstance("42", "test", "Test", null, AppConstants.KICK, verifyChannelLive = true)
            .requireArguments()

        assertFalse(playerChatArgs.getBoolean("verifyChannelLive", false))
        assertTrue(profileChatArgs.getBoolean("verifyChannelLive", false))
    }

    @Test fun refreshBeforeStartLiveResumeLiveAndReturnToLiveChatPreservesChannelPointResults() = runBlocking {
        login()
        pollJson = """{"poll":{"id":"p_seq","title":"Seq poll","remaining":60,"options":[{"id":1,"label":"Yes","votes":2}]}}"""
        predictionJson = """{"prediction":{"id":"pred_seq","status":"OPEN","title":"Seq pred","outcomes":[]}}"""

        viewModel.refreshKickChannelPointState("OkHttp", "42", "test", verifyChannelLive = true)
        viewModel.startLive("OkHttp", "42", "test", "Test", "17")
        awaitMainUntil { viewModel.poll.value?.id == "p_seq" && viewModel.prediction.value?.id == "pred_seq" }

        viewModel.stopLiveChat()
        viewModel.poll.value = null
        viewModel.prediction.value = null
        viewModel.latestPoll.value = null
        viewModel.latestPrediction.value = null
        val resumeReqsBefore = requests.count { it.url.encodedPath.endsWith("/polls") }
        viewModel.refreshKickChannelPointState("OkHttp", "42", "test", verifyChannelLive = true)
        viewModel.resumeLive("42", "test")
        awaitMainUntil {
            requests.count { it.url.encodedPath.endsWith("/polls") } > resumeReqsBefore &&
                viewModel.latestPoll.value?.id == "p_seq" &&
                viewModel.latestPrediction.value?.id == "pred_seq"
        }

        viewModel.startLiveRewindChat("42", "test", "Test", System.currentTimeMillis() - 60_000L, 10_000L, { 10_000L })
        val rewindReturnReqsBefore = requests.count { it.url.encodedPath.endsWith("/polls") }
        viewModel.returnToLiveChat("OkHttp", "42", "test", "Test", "17")
        viewModel.refreshKickChannelPointState("OkHttp", "42", "test", verifyChannelLive = true)
        awaitMainUntil {
            requests.count { it.url.encodedPath.endsWith("/polls") } > rewindReturnReqsBefore &&
                viewModel.poll.value?.id == "p_seq" &&
                viewModel.prediction.value?.id == "pred_seq"
        }
    }

    @Test fun votingAndUpdatesOnDismissedActivePollPreserveChannelPointsTimerAndProgress() = runBlocking {
        applyPoll(Poll("p_vote", "Vote me", "ACTIVE", listOf(Poll.PollChoice(1, "Yes", 2)), 2, 60_000))
        viewModel.dismissPoll()
        assertNull(viewModel.poll.value)
        assertTrue(viewModel.pollClosed)
        assertEquals(60, viewModel.pollSecondsLeft.value)
        assertNotNull(viewModel.pollProgress.value)

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
        assertEquals(50, viewModel.pollSecondsLeft.value)

        viewModel.applyOptimisticPollVote(1, serverPoll = null)
        assertNull(viewModel.poll.value)
        assertTrue(viewModel.pollClosed)
        assertEquals(true, viewModel.latestPoll.value?.hasVoted)
        assertEquals(3, viewModel.latestPoll.value?.totalVotes)
        assertEquals(50, viewModel.pollSecondsLeft.value)
        assertNotNull(viewModel.pollProgress.value)

        val listener = createKickListener()
        dispatchKickChatEvent(
            listener,
            "PollUpdateEvent",
            """{"poll_id":"p_vote","title":"Vote me","options":[{"id":1,"label":"Yes","votes":5}],"remaining":40}""",
        )
        assertNull(viewModel.poll.value)
        assertTrue(viewModel.pollClosed)
        assertEquals(5, viewModel.latestPoll.value?.totalVotes)
        assertEquals(40, viewModel.pollSecondsLeft.value)
        assertNotNull(viewModel.pollProgress.value)

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(40))
        assertNull(viewModel.poll.value)
        assertNull(viewModel.pollSecondsLeft.value)
        assertNull(viewModel.pollProgress.value)
        assertTrue(viewModel.latestPoll.value?.isEnded() == true)
    }

    @Test fun minimalIdlessTitlelessPollUpdateDoesNotMatchClosedLastPollSnapshot() = runBlocking {
        applyPoll(Poll("p_old", "Old poll", "ACTIVE", listOf(Poll.PollChoice(1, "A", 1)), 1, 60_000))
        viewModel.dismissPoll()
        assertNull(viewModel.poll.value)

        val listener = createKickListener()
        dispatchKickChatEvent(
            listener,
            "PollUpdateEvent",
            """{"options":[{"id":1,"label":"New opt","votes":3}],"remaining":30}""",
        )
        assertNotNull(viewModel.poll.value)
        assertFalse(viewModel.pollClosed)
        assertEquals("New opt", viewModel.poll.value?.choices?.firstOrNull()?.title)
    }

    @Test fun livestreamStatusUpdatedOfflineClearsLiveBannersWithoutPersistingDismissal() = runBlocking {
        applyPoll(Poll("p_stat", "Status poll", "ACTIVE", emptyList(), 0, 60_000))
        applyPrediction(Prediction("pred_stat", null, null, emptyList(), null, "OPEN", "Status pred", null))
        val listener = createKickListener()

        dispatchKickChatEvent(listener, "livestream.status.updated", """{"is_live":true}""")
        assertEquals("p_stat", viewModel.poll.value?.id)
        assertEquals("pred_stat", viewModel.prediction.value?.id)

        dispatchKickChatEvent(listener, "livestream.status.updated", """{"is_live":false}""")
        assertNull(viewModel.poll.value)
        assertNull(viewModel.prediction.value)

        val dismissalStore = ChatBannerDismissalStore(context)
        assertFalse(dismissalStore.isPollDismissed(Poll("p_stat", "Status poll", "ACTIVE", emptyList(), 0, 0), "test"))
        assertFalse(
            dismissalStore.isPredictionHidden(
                Prediction("pred_stat", null, null, emptyList(), null, "OPEN", "Status pred", null),
                "test",
            )
        )
    }

    private suspend fun awaitMainUntil(predicate: () -> Boolean) = withTimeout(5_000) {
        while (!predicate()) {
            shadowOf(Looper.getMainLooper()).idle()
            delay(5)
        }
    }

    private fun currentSessionGeneration(): Long {
        val field = ChatViewModel::class.java.getDeclaredField("chatSessionGeneration").apply { isAccessible = true }
        return field.getLong(viewModel)
    }

    private fun createKickListener(sessionGeneration: Long = currentSessionGeneration()): Any {
        val listenerClass = Class.forName("com.xtrakick.app.ui.chat.ChatViewModel\$KickCentrifugoChatListener")
        val ctor = listenerClass.declaredConstructors.single().apply { isAccessible = true }
        return ctor.newInstance(
            viewModel,
            "test",
            "42",
            "Test",
            false,
            false,
            false,
            false,
            true,
            true,
            false,
            sessionGeneration,
        )
    }

    private suspend fun dispatchKickChatEvent(listener: Any, eventName: String, messageJson: String) {
        val method = listener.javaClass.getDeclaredMethod(
            "onChatEvent",
            String::class.java,
            String::class.java,
            String::class.java,
            Continuation::class.java,
        ).apply { isAccessible = true }
        val job = CoroutineScope(Dispatchers.IO).launch {
            suspendCoroutineUninterceptedOrReturn<Unit> { cont ->
                method.invoke(listener, eventName, "test", messageJson, cont)
            }
        }
        finish(job)
    }

    private suspend fun finish(job: Job) = withTimeout(5_000) {
        while (job.isActive) {
            shadowOf(Looper.getMainLooper()).idle()
            delay(5)
        }
        job.join()
    }

    private suspend fun loadPlayerStream(
        channelLogin: String = "test",
        channelId: String = "43",
        viewerCount: Int = 50,
    ): PlayerViewModel {
        val model = PlayerViewModel(publicApi, kick, follows, shown, notifications,
            player, BookmarksRepository(database.bookmarks(), database.videos()),
            OfflineRepository(database.videos(), database.localFollowsChannel(), database.bookmarks()))
        store.put("player", model)
        model.loadStream(
            channelId = channelId,
            channelLogin = channelLogin,
            viewerCount = viewerCount,
            loop = false,
            networkLibrary = "OkHttp",
            kickPublicApiHeaders = emptyMap(),
            kickWebHeaders = emptyMap(),
            enableIntegrity = false,
        )
        withTimeout(5_000) {
            while (model.stream.value == null) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(5)
            }
        }
        return model
    }

    @Test fun notificationWithoutCategoryGetsLivestreamCategoryOnFirstOpen() = runBlocking {
        val stream = loadPlayerStream().stream.value!!

        assertEquals("Grand Theft Auto V (GTA)", stream.gameName)
        assertEquals("8", stream.gameId)
        assertEquals("grand-theft-auto-v", stream.gameSlug)
        assertEquals("Live title", stream.title)
        assertEquals(50, stream.viewerCount)
        assertTrue(requests.any { it.url.encodedPath == "/api/v2/channels/test/livestream" })
    }

    @Test fun blankCategoryNameAlsoLoadsLivestreamDetails() = runBlocking {
        channelCategory = """, "category":{"id":8,"name":" "}"""

        assertEquals("Grand Theft Auto V (GTA)", loadPlayerStream().stream.value!!.gameName)
    }

    @Test fun completeChannelMetadataAvoidsExtraLivestreamRequest() = runBlocking {
        channelCategory = """, "category":{"id":16,"name":"Just Chatting","slug":"just-chatting"}"""

        assertEquals("Just Chatting", loadPlayerStream().stream.value!!.gameName)
        assertFalse(requests.any { it.url.encodedPath == "/api/v2/channels/test/livestream" })
    }

    @Test fun failedCategoryEnrichmentStillPublishesAvailableStreamInfo() = runBlocking {
        livestreamStatus = 503

        val stream = loadPlayerStream().stream.value!!

        assertEquals("Live title", stream.title)
        assertEquals(50, stream.viewerCount)
        assertNull(stream.gameName)
    }

    @Test fun emoteSearchDoesNotReadRecentEmotes() {
        val unreadableRecents = object : AbstractList<RecentEmote>() {
            override val size: Int get() = error("Search must not read recents")
            override fun get(index: Int): RecentEmote = error("Search must not read recents")
        }
        viewModel.thirdPartyEmotes.addAll(listOf(
            Emote(name = "Pog", source = Emote.CHANNEL_STV),
            Emote(name = "Kappa", source = Emote.CHANNEL_STV),
        ))

        val sections = viewModel.getEmotePickerSections(unreadableRecents, " pOg ")

        assertEquals(listOf("7tv"), sections.map { it.key })
        assertEquals(listOf("Pog"), sections.single().emotes.map { it.name })
    }

    @Test fun blankEmoteSearchPreservesRecentOrderingAndRemovesUnknownEmotes() {
        viewModel.userEmotes.addAll(listOf(Emote(name = "Pog"), Emote(name = "Kappa")))
        val recents = listOf(
            RecentEmote("Pog", usedAt = 100L),
            RecentEmote("Kappa", usedAt = 200L),
            RecentEmote("Pog", usedAt = 50L),
            RecentEmote("Unknown", usedAt = 300L),
        )

        for (query in listOf("", " \t\n")) {
            val recentSection = viewModel.getEmotePickerSections(recents, query).first()
            assertEquals("recent", recentSection.key)
            assertEquals(listOf("Kappa", "Pog"), recentSection.emotes.map { it.name })
        }
    }

    @Test fun verifiedEmptyChatStopsWithoutProbingOtherIdsOrEndpointFamilies() = runBlocking {
        finish(viewModel.loadRecentMessages("OkHttp", "quiet", "43"))
        assertTrue(viewModel.chatMessages.isEmpty())
        assertEquals(listOf("/api/v1/chat/42/history"), requests.map { it.url.encodedPath }
            .filter { it.startsWith("/api/v1/chat/") || it.endsWith("/messages") })
    }

    @Test fun failedHistoryStillUsesRecentMessagesFallbackWithTheCanonicalId() = runBlocking {
        historyMode = "error"
        finish(viewModel.loadRecentMessages("OkHttp", "quiet", "43"))
        assertEquals(listOf("hello"), viewModel.chatMessages.mapNotNull { it.message })
        assertEquals(2, requests.count { it.url.encodedPath == "/api/v1/chat/42/history" })
        assertEquals(1, requests.count { it.url.encodedPath == "/api/v2/channels/42/messages" })
        assertFalse(requests.any { it.url.encodedPath in listOf("/api/v1/chat/43/history", "/api/v1/chat/9/history",
            "/api/v2/channels/43/messages", "/api/v2/channels/9/messages") })
    }

    @Test fun malformedHistoryIsNotAcceptedAsAQuietChannel() = runBlocking {
        historyMode = "malformed"
        finish(viewModel.loadRecentMessages("OkHttp", "quiet", "43"))
        assertEquals(listOf("hello"), viewModel.chatMessages.mapNotNull { it.message })
        assertEquals(2, requests.count { it.url.encodedPath == "/api/v1/chat/42/history" })
        assertFalse(requests.any { it.url.encodedPath.endsWith("/messages") })
    }

    @Test fun viewerPollingWaitsForStaleWebSocketCountsAndStopsForVideos() = runBlocking {
        val model = loadPlayerStream(channelLogin = "quiet", channelId = "42", viewerCount = 10)
        assertEquals(1, requests.count { it.url.encodedPath.endsWith("/livestream") })
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
        model.onWebSocketViewerCount(SystemClock.elapsedRealtime())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
        assertEquals(1, requests.count { it.url.encodedPath.endsWith("/livestream") })
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(60))
        withTimeout(5_000) {
            while (model.viewerCountUpdate.value == null) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(5)
            }
        }
        assertEquals(21, model.viewerCountUpdate.value)
        assertEquals(2, requests.count { it.url.encodedPath.endsWith("/livestream") })
        model.loadVideo("OkHttp", emptyMap(), null, "kick", "42", "quiet", null, null, false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(3))
        assertEquals(2, requests.count { it.url.encodedPath.endsWith("/livestream") })
    }
}
