package com.xtrakick.app.repository

import android.content.Context
import android.os.SystemClock
import android.webkit.CookieManager
import androidx.room.Room
import coil3.annotation.ExperimentalCoilApi
import coil3.network.NetworkHeaders
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.request.Options
import com.xtrakick.app.KickApp
import com.xtrakick.app.db.AppDatabase
import com.xtrakick.app.di.AppModule
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.AuthStateHelper
import com.xtrakick.app.util.chat.KickCentrifugoChatWebSocket
import com.xtrakick.app.util.chat.KickViewerWatchWebSocket
import com.xtrakick.app.util.coil.CacheControlCacheStrategy
import com.xtrakick.app.util.prefs
import com.xtrakick.app.util.tokenPrefs
import java.util.Date
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@Config(application = android.app.Application::class)
@RunWith(RobolectricTestRunner::class)
class NetworkOptimizationsTest {

    private suspend fun withPlayerRepository(
        statusForUrl: (String) -> Pair<Int, String>,
        block: suspend (PlayerRepository, AtomicInteger) -> Unit,
    ) {
        val calls = AtomicInteger(0)
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                if (url.contains("7tv.io")) {
                    calls.incrementAndGet()
                }
                val (code, body) = statusForUrl(url)
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(if (code == 200) "OK" else "ERR")
                    .body(body.toResponseBody())
                    .build()
            }
            .build()
        val executor = Executors.newSingleThreadExecutor()
        val context: Context = RuntimeEnvironment.getApplication()
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val json = Json { ignoreUnknownKeys = true }
        val kick = KickRepository(
            context = context,
            okHttpClient = client,
            cronetEngine = null,
            cronetExecutor = executor,
            json = json,
            authRepository = AuthRepository(null, null, executor, client, json),
            kickOfficialApiClient = KickOfficialApiClient(context, client, json),
        ).also { it.cancelBackgroundScopesForTests() }
        val repo = PlayerRepository(
            context = context,
            httpEngine = null,
            cronetEngine = null,
            cronetExecutor = executor,
            okHttpClient = client,
            json = json,
            kickRepository = kick,
            recentEmotes = database.recentEmotes(),
            videoPositions = database.videoPositions(),
        )
        try {
            block(repo, calls)
        } finally {
            database.close()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdownNow()
            executor.shutdownNow()
        }
    }

    private suspend fun withKickRepository(
        responseBody: (Request) -> String,
        block: suspend (KickRepository, Context) -> Unit,
    ) {
        val context: Context = RuntimeEnvironment.getApplication()
        val executor = Executors.newSingleThreadExecutor()
        val json = Json { ignoreUnknownKeys = true }
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(responseBody(request).toResponseBody("application/json".toMediaType())).build()
        }.build()
        try {
            val repo = KickRepository(
                context, client, null, executor, json,
                AuthRepository(null, null, executor, client, json), KickOfficialApiClient(context, client, json),
            ).also { it.cancelBackgroundScopesForTests() }
            block(repo, context)
        } finally {
            context.tokenPrefs().edit().clear().commit()
            CookieManager.getInstance().removeAllCookies(null)
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdownNow()
            executor.shutdownNow()
        }
    }

    @Test
    fun stv404IsNegativelyCachedUntilClearedWhile5xxRetries() = runBlocking {
        withPlayerRepository(
            statusForUrl = { url ->
                when {
                    url.endsWith("/999") -> 404 to """{"error":"not found"}"""
                    url.endsWith("/500") -> 500 to "server error"
                    else -> 200 to """{"user":{"id":"stv_123"}}"""
                }
            },
        ) { repo, calls ->
            // First 404 hits network; second call within TTL hits negative cache (0 network calls).
            assertNull(repo.getStvUser("OkHttp", "999"))
            assertNull(repo.getStvUser("OkHttp", "999"))
            assertNull(repo.loadStvChannelStyle("OkHttp", "999"))
            assertEquals(1, calls.get())

            // Clearing cache re-enables network fetch.
            repo.clearStvMemoryCache()
            assertNull(repo.getStvUser("OkHttp", "999"))
            assertEquals(2, calls.get())

            // Transient 500 must NOT be negatively cached.
            assertNull(repo.getStvUser("OkHttp", "500"))
            assertNull(repo.getStvUser("OkHttp", "500"))
            assertEquals(4, calls.get())

            // Valid 200 is cached normally.
            assertEquals("stv_123", repo.getStvUser("OkHttp", "42"))
            assertEquals("stv_123", repo.getStvUser("OkHttp", "42"))
            assertEquals(5, calls.get())
        }
    }

    @Test
    fun stvNotFoundCacheRespectsTtl() = runBlocking {
        withPlayerRepository(statusForUrl = { 404 to "" }) { repo, _ ->
            val key = "https://7tv.io/v3/users/KICK/12345"
            val t0 = SystemClock.elapsedRealtime()
            repo.putStvNotFoundCache(key, nowMs = t0)
            assertEquals(true, repo.isStvNotFoundCached(key, ttlMs = 60_000L, nowMs = t0 + 30_000L))
            assertEquals(false, repo.isStvNotFoundCached(key, ttlMs = 60_000L, nowMs = t0 + 60_001L))
        }
    }

    @Test
    fun centrifugoChannelTokensFetchInParallelAndPreserveOrder() = runBlocking {
        val inFlight = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val socket = KickCentrifugoChatWebSocket(
            chatroomId = "100",
            channelId = "200",
            publicChannelNames = listOf("pub-1"),
            privateChannelNames = listOf("priv-1"),
            fetchConnectionUrl = { null },
            fetchAuthToken = { null },
            fetchChannelToken = { channel ->
                val cur = inFlight.incrementAndGet()
                maxConcurrent.accumulateAndGet(cur, Math::max)
                try {
                    // Earlier channels take longer so completion order differs from subscribe order.
                    val sleepMs = if (channel == "chatrooms.100.v2") 120L else 40L
                    delay(sleepMs)
                    if (channel == "pub-1") error("transient error")
                    "tok:$channel"
                } finally {
                    inFlight.decrementAndGet()
                }
            },
            trustManager = null,
            listener = object : KickCentrifugoChatWebSocket.Listener {},
        )

        val expectedOrder = KickCentrifugoChatWebSocket.buildChannelNames(
            chatroomId = "100",
            channelId = "200",
            publicChannelNames = listOf("pub-1"),
            privateChannelNames = listOf("priv-1"),
        )
        val result = socket.fetchChannelTokensInOrder()
        assertEquals(expectedOrder, result.map { it.first })
        assertEquals(null, result.first { it.first == "pub-1" }.second)
        assertEquals("tok:priv-1", result.first { it.first == "priv-1" }.second)
        assertTrue("Expected concurrent channel token requests, got maxConcurrent=${maxConcurrent.get()}", maxConcurrent.get() >= 2)
    }

    @Test
    fun channelMeCallsCoalesceAndInvalidateOnFollowMutation() = runBlocking {
        val meCalls = AtomicInteger(0)
        var isFollowing = false
        withKickRepository(responseBody = { request ->
            when (request.url.encodedPath) {
                "/api/v2/channels/demo/me" -> {
                    meCalls.incrementAndGet()
                    Thread.sleep(60)
                    """{"is_following":$isFollowing,"is_subscribed":true}"""
                }
                "/api/v2/channels/demo/follow" -> {
                    isFollowing = request.method == "POST"
                    """{"status":true}"""
                }
                else -> error("Unexpected path ${request.url.encodedPath}")
            }
        }) { repo, context ->
            context.tokenPrefs().edit().clear()
                .putString(AppConstants.KICK_USER_ID, "first-account")
                .putString(AppConstants.KICK_ACCESS_TOKEN, "fixture-token")
                .putLong(AppConstants.KICK_ACCESS_TOKEN_EXPIRES_AT, Long.MAX_VALUE)
                .commit()
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().setCookie("https://kick.com", "session_token=testtoken")
            // Concurrent follow-state + subscriber-emote checks share one /me request.
            val (followBefore, subAccess) = listOf(
                async { repo.getKickAccountFollowState("demo") },
                async { repo.canAccessKickSubscriberEmotes("demo") },
            ).awaitAll()
            assertEquals(false, followBefore)
            assertEquals(true, subAccess)
            assertEquals(1, meCalls.get())

            // Follow mutation invalidates the /me cache so subsequent read sees updated state.
            assertEquals(true, repo.setKickAccountFollow("demo", true))
            assertEquals(true, repo.getKickAccountFollowState("demo"))
            assertEquals(2, meCalls.get())

            context.tokenPrefs().edit().putString(AppConstants.KICK_USER_ID, "second-account").commit()
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().setCookie("https://kick.com", "session_token=second-token")
            assertEquals(true, repo.canAccessKickSubscriberEmotes("demo"))
            assertEquals(3, meCalls.get())
        }
    }

    @Test
    fun channelMeDiscardsResponseFromPreviousAccount() = runBlocking {
        val oldRequestStarted = CompletableDeferred<Unit>()
        val releaseOldRequest = CountDownLatch(1)
        withKickRepository(responseBody = { request ->
            val oldAccount = request.header("Authorization") == "Bearer first-token"
            if (oldAccount) {
                oldRequestStarted.complete(Unit)
                check(releaseOldRequest.await(10, TimeUnit.SECONDS))
            }
            """{"is_following":$oldAccount,"is_subscribed":$oldAccount}"""
        }) { repo, context ->
            val cookies = CookieManager.getInstance()
            context.tokenPrefs().edit().clear().putString(AppConstants.KICK_USER_ID, "first-account").commit()
            cookies.removeAllCookies(null)
            cookies.setCookie("https://kick.com", "session_token=first-token")
            val oldFollowState = async { repo.getKickAccountFollowState("demo") }
            try {
                withTimeout(5_000) { oldRequestStarted.await() }
                context.tokenPrefs().edit().putString(AppConstants.KICK_USER_ID, "second-account").commit()
                cookies.setCookie("https://kick.com", "session_token=second-token")
            } finally {
                releaseOldRequest.countDown()
            }

            assertNull(oldFollowState.await())
            assertEquals(false, repo.canAccessKickSubscriberEmotes("demo"))
        }
    }

    @Test
    fun watchedChannelUsesTheSuppliedCurrentBroadcastWithoutAnUnconditionalRefresh() = runBlocking {
        val livestreamCalls = AtomicInteger(0)
        var responseId = 222L
        withKickRepository(responseBody = { request ->
            if (request.url.encodedPath.endsWith("/livestream")) {
                livestreamCalls.incrementAndGet()
                """{"id":$responseId,"playback_url":"https://stream.kick.com/$responseId/index.m3u8"}"""
            } else {
                """{"id":4242,"slug":"demo","livestream":{"id":222,"playback_url":"https://stream.kick.com/222/index.m3u8"}}"""
            }
        }) { repo, _ ->
            assertEquals(222L, repo.getChannelLivestream("demo")?.id)
            assertEquals(1, livestreamCalls.get())

            responseId = 333L
            assertEquals(222L, repo.getChannelLivestream("demo", expectedLivestreamId = 222L)?.id)
            assertEquals(1, livestreamCalls.get())

            assertEquals(333L, repo.getChannelLivestream("demo", expectedLivestreamId = 333L)?.id)
            assertEquals(2, livestreamCalls.get())
        }
    }

    @Test
    fun watchHeartbeatUsesFreshChannelMetadataWhenTheLivestreamEndpointFails() = runBlocking {
        val heartbeat = CompletableDeferred<String?>()
        withKickRepository(responseBody = { request ->
            when (request.url.encodedPath) {
                "/api/v2/channels/demo/livestream" -> "null"
                "/api/v2/channels/demo" -> """{"id":4242,"slug":"demo","livestream":{"id":333}}"""
                "/current-viewers" -> {
                    heartbeat.complete(request.url.queryParameter("ids[]"))
                    "{}"
                }
                else -> "{}"
            }
        }) { repo, context ->
            context.prefs().edit().putBoolean(AppConstants.KICK_DAILY_REWARDS_ENABLED, true).commit()
            val watch = KickViewerWatchWebSocket(repo, "4242", "222", "demo", null, pollRewards = false)
            watch.start(this)
            try {
                assertEquals("333", withTimeout(5_000) { heartbeat.await() })
            } finally {
                watch.stop()
                context.prefs().edit().remove(AppConstants.KICK_DAILY_REWARDS_ENABLED).commit()
            }
        }
    }

    @Test
    fun channelOwnerRetainsSubscriberEmoteAccessAfterFollowStatePrimesMeCache() = runBlocking {
        withKickRepository(responseBody = { """{"is_following":false}""" }) { repo, context ->
            context.tokenPrefs().edit().clear()
                .putString(AppConstants.KICK_USER_LOGIN, "mychannel")
                .putString(AppConstants.KICK_ACCESS_TOKEN, "fixture-token")
                .putLong(AppConstants.KICK_ACCESS_TOKEN_EXPIRES_AT, Long.MAX_VALUE)
                .commit()
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().setCookie("https://kick.com", "session_token=testtoken")
            assertEquals(false, repo.getKickAccountFollowState("mychannel"))
            assertEquals(true, repo.canAccessKickSubscriberEmotes("mychannel"))
        }
    }

    @OptIn(ExperimentalCoilApi::class)
    @Test
    fun staticCdnHeuristicFreshnessAvoids304WhileRespectingNoCacheAndLiveThumbnails() = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val options = Options(context)
        val baseTimeMs = 1_760_000_000_000L
        val strategy = CacheControlCacheStrategy(
            now = { Date(baseTimeMs + 60_000L) },
            heuristicFreshnessMillis = { request -> KickApp.staticImageFallbackFreshnessMs(request.url) },
        )

        // Legacy files.kick.com image with Last-Modified + ETag but missing Cache-Control -> fresh cache hit (no 304).
        val staticReq = NetworkRequest(url = "https://files.kick.com/images/profile_image/default1.jpeg")
        val staticCached = NetworkResponse(
            code = 200,
            requestMillis = baseTimeMs,
            responseMillis = baseTimeMs,
            headers = NetworkHeaders.Builder()
                .add("Last-Modified", "Tue, 23 Sep 2025 23:35:39 GMT")
                .add("ETag", "\"abc123\"")
                .build(),
        )
        val staticRead = strategy.read(staticCached, staticReq, options)
        assertTrue("Expected direct cache hit for static CDN asset", staticRead.response != null && staticRead.request == null)

        // Explicit Cache-Control: no-cache must STILL revalidate even on files.kick.com.
        val noCacheResp = staticCached.copy(
            headers = staticCached.headers.newBuilder().add("Cache-Control", "no-cache").build(),
        )
        val noCacheRead = strategy.read(noCacheResp, staticReq, options)
        assertTrue("Expected conditional revalidation when Cache-Control: no-cache is present", noCacheRead.response == null && noCacheRead.request != null)

        // Live thumbnail endpoint (web.kick.com) without Cache-Control must NOT use static CDN heuristic.
        val liveThumbReq = NetworkRequest(url = "https://web.kick.com/api/v1/channels/123/thumbnail.jpeg?height=720")
        val liveThumbRead = strategy.read(staticCached, liveThumbReq, options)
        assertTrue("Expected live thumbnail without Cache-Control to revalidate", liveThumbRead.response == null && liveThumbRead.request != null)
    }

    @Test
    fun getChatHistoryIdAndChannelVideosCoalesceConcurrentRequests() = runBlocking {
        val channelCalls = AtomicInteger(0)
        val videoPageCalls = AtomicInteger(0)
        val webVideosCalls = AtomicInteger(0)
        withKickRepository(responseBody = { request ->
            when (request.url.encodedPath) {
                "/api/v2/channels/demo" -> {
                    channelCalls.incrementAndGet()
                    Thread.sleep(50)
                    """{"id":4242,"slug":"demo","user":{"username":"demo"}}"""
                }
                "/api/v2/channels/demo/videos" -> {
                    videoPageCalls.incrementAndGet()
                    Thread.sleep(50)
                    """[{"id":1,"slug":"v1","created_at":"2026-12-30T10:00:00Z","duration":60000,"video":{"uuid":"u-1"},"thumbnail":{"src":"https://files.kick.com/images/default-thumbnail.jpg"}}]"""
                }
                "/api/v1/channels/4242/videos" -> {
                    webVideosCalls.incrementAndGet()
                    Thread.sleep(50)
                    """{"data":[{"id":"u-1","thumbnail_url":"https://web.kick.com/thumb.jpeg"}]}"""
                }
                else -> """{}"""
            }
        }) { repo, _ ->
            // Concurrent getChannel + getChatHistoryId share one /api/v2/channels/demo request.
            val (channel, historyId) = listOf(
                async { repo.getChannel("demo", prefetchBadgeCatalog = false).id?.toString() },
                async { repo.getChatHistoryId("demo") },
            ).awaitAll()
            assertEquals("4242", channel)
            assertEquals("4242", historyId)
            assertEquals(1, channelCalls.get())

            // Concurrent getChannelVideosPage requests (both enriched and unenriched) coalesce v2/videos and web v1/videos.
            val pages = listOf(
                async { repo.getChannelVideosPage("demo", channelId = "4242", limit = 30, enrichThumbnails = true) },
                async { repo.getChannelVideosPage("demo", channelId = "4242", limit = 30, enrichThumbnails = false) },
                async { repo.getChannelVideosPage("demo", channelId = "4242", limit = 30, enrichThumbnails = true) },
            ).awaitAll()
            assertEquals(listOf(1, 1, 1), pages.map { it?.videos?.size })
            assertEquals(1, videoPageCalls.get())
            assertEquals(1, webVideosCalls.get())

            // Subsequent enrichThumbnails=false reuses the cached enriched page without hitting the network.
            val reused = repo.getChannelVideosPage("demo", channelId = "4242", limit = 30, enrichThumbnails = false)
            assertEquals(1, reused?.videos?.size)
            assertEquals(1, videoPageCalls.get())
        }
    }

    @Test
    fun videoPageRequestsAndCacheStayWithTheAccountThatFetchedThem() = runBlocking {
        val firstRequestStarted = CompletableDeferred<Unit>()
        val releaseFirstRequest = CountDownLatch(1)
        val requests = AtomicInteger()
        withKickRepository(responseBody = { request ->
            if (request.url.encodedPath != "/api/v2/channels/demo/videos") return@withKickRepository "{}"
            requests.incrementAndGet()
            val id = if (request.header("Authorization") == "Bearer first-token") {
                firstRequestStarted.complete(Unit)
                check(releaseFirstRequest.await(10, TimeUnit.SECONDS))
                "first-video"
            } else {
                "second-video"
            }
            """[{"id":"$id"}]"""
        }) { repo, context ->
            fun switchAccount(account: String) {
                context.tokenPrefs().edit().putString(AppConstants.KICK_USER_ID, account).commit()
                CookieManager.getInstance().setCookie("https://kick.com", "session_token=$account-token")
            }
            switchAccount("first")
            val firstPage = async { repo.getChannelVideosPage("demo", enrichThumbnails = false) }
            try {
                withTimeout(5_000) { firstRequestStarted.await() }
                switchAccount("second")
                val secondPage = withTimeout(5_000) { repo.getChannelVideosPage("demo", enrichThumbnails = false) }
                assertEquals("second-video", secondPage?.videos?.single()?.id)
            } finally {
                releaseFirstRequest.countDown()
            }
            assertNull(firstPage.await())
            val cached = repo.getChannelVideosPage("demo", enrichThumbnails = false)
            assertEquals("second-video", cached?.videos?.single()?.id)
            assertEquals(2, requests.get())
        }
    }

    @Test
    fun rotatingVolatileKickCookiesDoesNotDropPlaybackOrAuthScopedResponses() = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val executor = Executors.newSingleThreadExecutor()
        val json = Json { ignoreUnknownKeys = true }
        val playbackRequested = CountDownLatch(1)
        val cookiesRotated = CountDownLatch(1)
        val jsonMediaType = "application/json".toMediaType()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = when (request.url.encodedPath) {
                "/api/v2/channels/demo/livestream" -> {
                    check(playbackRequested.await(5, TimeUnit.SECONDS))
                    val jsonBody = Buffer().writeUtf8("""{"id":555,"playback_url":"https://stream.kick.com/555/index.m3u8"}""")
                    val source = object : ForwardingSource(jsonBody) {
                        override fun read(sink: Buffer, byteCount: Long): Long {
                            // The repository applies Set-Cookie before reading this response body.
                            cookiesRotated.countDown()
                            return super.read(sink, byteCount)
                        }
                    }
                    source.buffer().asResponseBody(jsonMediaType, jsonBody.size)
                }
                "/api/v2/channels/demo/playback-url" -> {
                    playbackRequested.countDown()
                    check(cookiesRotated.await(5, TimeUnit.SECONDS))
                    """{"data":"https://stream.kick.com/555/auth.m3u8"}""".toResponseBody(jsonMediaType)
                }
                "/api/v2/channels/demo/me" ->
                    """{"is_following":true,"is_subscribed":true}""".toResponseBody(jsonMediaType)
                else -> "{}".toResponseBody(jsonMediaType)
            }
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .addHeader("Set-Cookie", "XSRF-TOKEN=rotated-${System.nanoTime()}; Path=/")
                .addHeader("Set-Cookie", "__cf_bm=cf-${System.nanoTime()}; Path=/")
                .addHeader("Set-Cookie", "kick_session=sess-${System.nanoTime()}; Path=/")
                .body(body)
                .build()
        }.build()
        try {
            val cookies = CookieManager.getInstance()
            context.tokenPrefs().edit().clear()
                .putString(AppConstants.KICK_USER_ID, "user-1")
                .putString(AppConstants.KICK_ACCESS_TOKEN, "fixture-token")
                .putLong(AppConstants.KICK_ACCESS_TOKEN_EXPIRES_AT, Long.MAX_VALUE)
                .commit()
            cookies.removeAllCookies(null)
            cookies.setCookie("https://kick.com", "session_token=stable-token")
            cookies.setCookie("https://kick.com", "XSRF-TOKEN=initial-xsrf")
            val repo = KickRepository(
                context, client, null, executor, json,
                AuthRepository(null, null, executor, client, json), KickOfficialApiClient(context, client, json),
            ).also { it.cancelBackgroundScopesForTests() }

            val playback = repo.resolveLivePlayback("demo", forceRefresh = true)
            assertEquals("https://stream.kick.com/555/auth.m3u8", playback?.url)
            assertEquals(true, repo.getKickAccountFollowState("demo"))
            assertEquals(true, repo.canAccessKickSubscriberEmotes("demo"))
        } finally {
            context.tokenPrefs().edit().clear().commit()
            CookieManager.getInstance().removeAllCookies(null)
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdownNow()
            executor.shutdownNow()
        }
    }

    @Test
    fun accountSwitchMidPlaybackFallsBackToPublicStreamUrlInsteadOfReturningNull() = runBlocking {
        val livestreamStarted = CompletableDeferred<Unit>()
        val releaseLivestream = CountDownLatch(1)
        withKickRepository(responseBody = { request ->
            when (request.url.encodedPath) {
                "/api/v2/channels/demo/livestream" -> {
                    livestreamStarted.complete(Unit)
                    check(releaseLivestream.await(10, TimeUnit.SECONDS))
                    """{"id":777,"playback_url":"https://stream.kick.com/777/public.m3u8"}"""
                }
                "/api/v2/channels/demo/playback-url" ->
                    """{"data":"https://stream.kick.com/777/user1-auth.m3u8"}"""
                else -> """{}"""
            }
        }) { repo, context ->
            val cookies = CookieManager.getInstance()
            context.tokenPrefs().edit().clear().putString(AppConstants.KICK_USER_ID, "user-1").commit()
            cookies.removeAllCookies(null)
            cookies.setCookie("https://kick.com", "session_token=token-1")

            val resolved = async { repo.resolveLivePlayback("demo", forceRefresh = true) }
            try {
                withTimeout(5_000) { livestreamStarted.await() }
                context.tokenPrefs().edit().putString(AppConstants.KICK_USER_ID, "user-2").commit()
                cookies.setCookie("https://kick.com", "session_token=token-2")
            } finally {
                releaseLivestream.countDown()
            }

            // Authenticated URL from user-1 must not leak, but public fallback URL still plays.
            assertEquals("https://stream.kick.com/777/public.m3u8", resolved.await()?.url)
        }
    }

    @Test
    fun cronetExecutorScalesPastFourConcurrentTasks() {
        val executor = AppModule().providesCronetExecutor()
        val concurrentTasks = 8
        val allRunning = CountDownLatch(concurrentTasks)
        val release = CountDownLatch(1)
        try {
            repeat(concurrentTasks) {
                executor.execute {
                    allRunning.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
            }
            assertTrue(
                "Cronet executor must scale concurrently past 4 threads (got blocked with ${allRunning.count} waiting)",
                allRunning.await(5, TimeUnit.SECONDS),
            )
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun getRawDoesNotResurrectCookiesAfterLogoutDuringInFlightRequest() = runBlocking {
        val requestStarted = CompletableDeferred<Unit>()
        val releaseRequest = CountDownLatch(1)
        val context: Context = RuntimeEnvironment.getApplication()
        val executor = Executors.newSingleThreadExecutor()
        val json = Json { ignoreUnknownKeys = true }
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            if (request.url.encodedPath == "/api/v2/channels/demo/livestream") {
                requestStarted.complete(Unit)
                check(releaseRequest.await(10, TimeUnit.SECONDS))
            }
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .addHeader("Set-Cookie", "session_token=resurrected-user-a; Path=/")
                .addHeader("Set-Cookie", "XSRF-TOKEN=user-a-xsrf; Path=/")
                .body("""{"id":888,"playback_url":"https://stream.kick.com/888/index.m3u8"}""".toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        try {
            val cookies = CookieManager.getInstance()
            context.tokenPrefs().edit().clear()
                .putString(AppConstants.KICK_USER_ID, "user-a")
                .commit()
            cookies.removeAllCookies(null)
            cookies.setCookie("https://kick.com", "session_token=user-a-token")
            val repo = KickRepository(
                context, client, null, executor, json,
                AuthRepository(null, null, executor, client, json), KickOfficialApiClient(context, client, json),
            ).also { it.cancelBackgroundScopesForTests() }

            val inFlight = async { repo.getChannelLivestream("demo", forceRefresh = true) }
            try {
                withTimeout(5_000) { requestStarted.await() }
                AuthStateHelper.clearKickAuth(context)
                cookies.removeAllCookies(null)
            } finally {
                releaseRequest.countDown()
            }

            assertEquals(888L, inFlight.await()?.id)
            val cookiesAfter = cookies.getCookie("https://kick.com").orEmpty()
            assertTrue("Logged-out session must not resurrect cookies, got: $cookiesAfter", !cookiesAfter.contains("resurrected-user-a"))
            assertTrue("Logged-out session must not persist old XSRF cookie, got: $cookiesAfter", !cookiesAfter.contains("user-a-xsrf"))
        } finally {
            context.tokenPrefs().edit().clear().commit()
            CookieManager.getInstance().removeAllCookies(null)
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdownNow()
            executor.shutdownNow()
        }
    }

    @Test
    fun followSyncAndWebUserIdSurviveKickSessionCookieRotation() = runBlocking {
        val userCalls = AtomicInteger(0)
        val context: Context = RuntimeEnvironment.getApplication()
        val executor = Executors.newSingleThreadExecutor()
        val json = Json { ignoreUnknownKeys = true }
        val cookies = CookieManager.getInstance()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            // Simulate concurrent kick.com response rotating kick_session mid-sync.
            cookies.setCookie("https://kick.com", "kick_session=rotated-${System.nanoTime()}")
            val body = when (request.url.encodedPath) {
                "/api/v1/user" -> {
                    userCalls.incrementAndGet()
                    """{"id":999,"username":"demo"}"""
                }
                "/api/v2/channels/followed-page" ->
                    """{"channels":[{"channel_slug":"alpha","user_username":"Alpha","is_live":false}],"nextCursor":null}"""
                else -> """{}"""
            }
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        try {
            context.tokenPrefs().edit().clear()
                .putString(AppConstants.KICK_USER_ID, "999")
                .commit()
            cookies.removeAllCookies(null)
            cookies.setCookie("https://kick.com", "session_token=stable-follow-token")
            cookies.setCookie("https://kick.com", "kick_session=initial-sess")
            val repo = KickRepository(
                context, client, null, executor, json,
                AuthRepository(null, null, executor, client, json), KickOfficialApiClient(context, client, json),
            ).also { it.cancelBackgroundScopesForTests() }

            val synced = repo.getFollowedChannelsForSync("OkHttp", expectedAccountId = "999")
            assertEquals(listOf("alpha"), synced.map { it.login })

            // Subsequent cached getKickWebUserId hits cache despite kick_session rotation.
            val callsBefore = userCalls.get()
            assertEquals("999", repo.getKickWebUserId(allowCache = true))
            assertEquals(callsBefore, userCalls.get())
        } finally {
            context.tokenPrefs().edit().clear().commit()
            CookieManager.getInstance().removeAllCookies(null)
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdownNow()
            executor.shutdownNow()
        }
    }
}
