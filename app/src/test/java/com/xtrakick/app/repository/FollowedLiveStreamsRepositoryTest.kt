package com.xtrakick.app.repository

import android.webkit.CookieManager
import android.appwidget.AppWidgetManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.room.Room
import com.xtrakick.app.db.AppDatabase
import com.xtrakick.app.model.ui.LocalFollowChannel
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.prefs
import com.xtrakick.app.util.tokenPrefs
import com.xtrakick.app.R
import com.xtrakick.app.ui.widget.LiveChannelsRemoteViewsFactory
import com.xtrakick.app.ui.widget.LiveChannelsWidgetProvider
import kotlinx.coroutines.CompletableDeferred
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@Config(application = android.app.Application::class)
@RunWith(RobolectricTestRunner::class)
class FollowedLiveStreamsRepositoryTest {
    private val context = RuntimeEnvironment.getApplication()
    private val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
    private val follows = LocalFollowChannelRepository(database.localFollowsChannel(), database)
    private val json = Json { ignoreUnknownKeys = true }
    private val executor = Executors.newSingleThreadExecutor()
    private val requests = CopyOnWriteArrayList<Request>()
    private val active = AtomicInteger()
    private val peak = AtomicInteger()
    private var publicStatus = 503
    private var publicChannelsStatus: Int? = null
    private var failKickOnlyBatch = false
    private val playbackPrefetched = CountDownLatch(1)
    private var channelStatus = 200
    private var failingChannel: Int? = null
    private var offlineChannels = false
    private var limitEnrichment = false
    private var beforeOfficialResponse: () -> Unit = {}
    private var channelGate: CountDownLatch? = null
    private var publicGate: CountDownLatch? = null
    private var publicEntered: CountDownLatch? = null
    private var identityEntered: CountDownLatch? = null
    private var identityGate: CountDownLatch? = null
    private var identityCall: okhttp3.Call? = null
    private var cancelPublic = false
    private var officialLiveResponse = "[]"
    private var websiteLiveResponse: String? = null
    private var officialStatus = 200
    private var rejectedOfficialBearer: String? = null
    private var mutedStatus = 200
    private var rejectedMutedBearer: String? = null
    private var identityStatus = 200
    private var identityResponse = "{}"
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        requests += request
        val path = request.url.encodedPath
        if (path == "/api/v2/channels/follow1/livestream") playbackPrefetched.countDown()
        var status = 200
        val body = when {
            path == "/api/v2/silenced-users" -> {
                status = if (rejectedMutedBearer != null && request.header("Authorization") == rejectedMutedBearer) 401 else mutedStatus
                """{"data":[]}"""
            }
            path == "/api/v1/user" -> {
                identityCall = chain.call()
                identityEntered?.countDown()
                identityGate?.await(5, TimeUnit.SECONDS)
                status = identityStatus
                identityResponse
            }
            path == "/api/v1/user/livestreams" -> {
                beforeOfficialResponse()
                status = if (rejectedOfficialBearer != null && request.header("Authorization") == rejectedOfficialBearer) {
                    401
                } else {
                    officialStatus
                }
                if (request.header("Authorization") == "Bearer fixture-mobile-token") officialLiveResponse
                else websiteLiveResponse ?: officialLiveResponse
            }
            path == "/public/v1/livestreams" -> {
                if (cancelPublic) throw kotlinx.coroutines.CancellationException("Refresh cancelled")
                publicEntered?.countDown()
                publicGate?.await(5, TimeUnit.SECONDS)
                status = publicStatus
                val ids = request.url.queryParameterValues("broadcaster_user_id").toSet()
                val entries = (1..27).filter { "${1000 + it}" in ids }.map {
                    """{"broadcaster_user_id":${1000 + it},"slug":"follow$it","viewer_count":$it}"""
                } + if ("9001" in ids) listOf("""{"broadcaster_user_id":9001,"slug":"IrfanLive","viewer_count":99}""") else emptyList()
                """{"data":[${entries.joinToString()}]}"""
            }
            path == "/public/v1/channels" -> {
                status = publicChannelsStatus ?: publicStatus
                val slugs = request.url.queryParameterValues("slug").toSet()
                if (failKickOnlyBatch && "follow1" !in slugs) status = 503
                val entries = (1..27).filter { "follow$it" in slugs }.map {
                    """{"broadcaster_user_id":${1000 + it},"slug":"follow$it"}"""
                } + if ("irfanlive" in slugs) listOf("""{"broadcaster_user_id":9001,"slug":"IrfanLive"}""") else emptyList()
                """{"data":[${entries.joinToString()}]}"""
            }
            path == "/public/v1/users/livestreams" -> {
                status = publicStatus
                """{"data":[]}"""
            }
            path.endsWith("/livestream") && limitEnrichment -> {
                status = 429
                "{}"
            }
            path.matches(Regex("/api/v2/channels/follow\\d+")) -> {
                val index = path.substringAfterLast("follow").toInt()
                if (failingChannel == null || failingChannel == index) status = channelStatus
                if (index > 4) channelGate?.await(5, TimeUnit.SECONDS)
                val count = active.incrementAndGet()
                peak.updateAndGet { maxOf(it, count) }
                try {
                    Thread.sleep(10)
                    if (offlineChannels) """{"id":$index,"slug":"follow$index","livestream":null}"""
                    else if (limitEnrichment) """{"id":$index,"slug":"follow$index","livestream":{"id":${2000 + index}}}"""
                    else """{"id":$index,"user_id":${1000 + index},"slug":"follow$index","livestream":{
                        "id":${2000 + index},"viewer_count":$index,"category":{"id":8,"name":"GTA"},
                        "thumbnail":{"url":"https://example.com/$index.jpg"}}}"""
                } finally {
                    active.decrementAndGet()
                }
            }
            path.endsWith("/event") -> """{"data":null}"""
            else -> """{"data":[]}"""
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("fixture")
            .body(body.toResponseBody("application/json".toMediaType())).build()
    }.build()

    private fun kickRepository() = KickRepository(context, client, null, executor, json,
        AuthRepository(null, null, executor, client, json), KickOfficialApiClient(context, client, json))

    private fun repository(kick: KickRepository = kickRepository()): FollowedLiveStreamsRepository {
        val publicApi = KickPublicApiRepository(null, null, executor, client, json)
        return FollowedLiveStreamsRepository(context, follows, publicApi, kick, json).apply {
            enablePrefetchTopStreams = false
        }
    }

    private suspend fun addFollows() {
        for (index in 1..27) follows.saveFollow(LocalFollowChannel("${1000 + index}", "follow$index"))
    }

    @Test
    fun repeatedGoogleRejectionsAndAnonymousIdentityPromptOnceWithoutClearingLogin() = runBlocking {
        login("google")
        val kick = kickRepository()
        val recovery = kick.googleRecovery
        officialStatus = 401
        mutedStatus = 401
        repeat(2) {
            assertTrue(runCatching { kick.getKickAccountMutedUsers() }.exceptionOrNull() is KickWebResponseException)
            assertEquals(GoogleSessionRecovery.State.IDLE, recovery.state.value)
            val bearer = requireNotNull(kick.followedLiveBearers().firstOrNull())
            assertTrue(runCatching { kick.getUserLiveFollowedStreams(bearer) }.exceptionOrNull() is KickWebResponseException)
            kick.verifyGoogleSession()
            if (it == 0) {
                assertEquals(GoogleSessionRecovery.State.PROMPT, recovery.state.value)
                recovery.dismiss()
            }
            assertEquals(GoogleSessionRecovery.State.IDLE, recovery.state.value)
            assertEquals(bearer, kick.followedLiveBearers().firstOrNull())
        }
        assertEquals(1, requests.count { it.url.encodedPath == "/api/v1/user" })
    }

    @Test
    fun validIdentityAndTransientFailuresDoNotPromptForGoogleLogin() = runBlocking {
        login("google")
        val kick = kickRepository()
        val recovery = kick.googleRecovery
        for ((code, body) in listOf(
            200 to """{"id":123}""", 200 to """{"message":"temporary failure"}""", 200 to "invalid",
            403 to "", 404 to "", 429 to "", 503 to "",
        )) {
            identityStatus = code
            identityResponse = body
            repeat(2) { recovery.record("fixture-mobile-token", unauthorized = true) }
            assertEquals(GoogleSessionRecovery.State.VERIFY, recovery.state.value)
            kick.verifyGoogleSession()
            assertEquals(GoogleSessionRecovery.State.IDLE, recovery.state.value)
        }
    }

    @Test
    fun malformedAccountResponseDoesNotCancelReauthentication() = runBlocking {
        login("google")
        val kick = kickRepository()
        val recovery = kick.googleRecovery
        recovery.record("fixture-mobile-token", unauthorized = true, identityCheck = true)
        officialLiveResponse = """{"error":"unavailable"}"""
        val bearer = requireNotNull(kick.followedLiveBearers().firstOrNull())
        assertTrue(runCatching { kick.getUserLiveFollowedStreams(bearer) }.isFailure)
        assertEquals(GoogleSessionRecovery.State.PROMPT, recovery.state.value)
        officialLiveResponse = "[]"
        kick.getUserLiveFollowedStreams(bearer)
        assertEquals(GoogleSessionRecovery.State.IDLE, recovery.state.value)
    }

    @Test
    fun googleRecoveryIgnoresOldCredentialsAndClearsEvidenceAfterSuccess() = runBlocking {
        login("google")
        val recovery = kickRepository().googleRecovery
        recovery.record("fixture-mobile-token", unauthorized = true)
        recovery.record("fixture-mobile-token", unauthorized = false)
        recovery.record("fixture-mobile-token", unauthorized = true)
        assertEquals(GoogleSessionRecovery.State.IDLE, recovery.state.value)
        recovery.record("fixture-mobile-token", unauthorized = true)
        recovery.verify { login("oauth"); true }
        assertEquals(GoogleSessionRecovery.State.IDLE, recovery.state.value)
        recovery.record("fixture-mobile-token", unauthorized = true, identityCheck = true)
        assertEquals(GoogleSessionRecovery.State.IDLE, recovery.state.value)
        login("google")
        recovery.record("fixture-mobile-token", unauthorized = true, identityCheck = true)
        assertEquals(GoogleSessionRecovery.State.PROMPT, recovery.state.value)
    }

    @Test
    fun verifyGoogleSessionDoesNotSendWebViewCookies() = runBlocking {
        login("google")
        CookieManager.getInstance().setCookie("https://kick.com", "session_token=stale-web; kick_session=abc; XSRF-TOKEN=xsrf; Path=/")
        val kick = kickRepository()
        val recovery = kick.googleRecovery
        identityStatus = 401
        repeat(2) { recovery.record("fixture-mobile-token", unauthorized = true) }
        kick.verifyGoogleSession()
        assertEquals(GoogleSessionRecovery.State.PROMPT, recovery.state.value)
        val userRequest = requests.single { it.url.encodedPath == "/api/v1/user" }
        assertNull(userRequest.header("Cookie"))
        assertNull(userRequest.header("X-XSRF-TOKEN"))
        assertEquals("Bearer fixture-mobile-token", userRequest.header("Authorization"))
    }

    @Test
    fun mutedUsersWithAuthTokenCookieUsesGoogleBearerAndRecords401() = runBlocking {
        login("google")
        CookieManager.getInstance().setCookie("https://kick.com", "auth-token=unrelated; Path=/")
        val kick = kickRepository()
        mutedStatus = 401
        repeat(2) {
            assertTrue(runCatching { kick.getKickAccountMutedUsers() }.exceptionOrNull() is KickWebResponseException)
        }
        assertEquals(GoogleSessionRecovery.State.VERIFY, kick.googleRecovery.state.value)
        val mutedRequests = requests.filter { it.url.encodedPath == "/api/v2/silenced-users" }
        assertEquals(2, mutedRequests.size)
        assertTrue(mutedRequests.all { it.header("Authorization") == "Bearer fixture-mobile-token" })
    }

    @Test
    fun expiredWebSessionCookieFallsBackToValidGoogleTokenInSameRefresh() = runBlocking {
        login("google")
        CookieManager.getInstance().setCookie("https://kick.com", "session_token=expired-web; Path=/")
        follows.saveFollow(LocalFollowChannel("1001", "follow1"))
        rejectedOfficialBearer = "Bearer expired-web"
        officialLiveResponse = """[{"id":2001,"channel":{"id":1,"slug":"follow1","user_id":1001}}]"""
        val result = repository().loadLiveFollowed(true, false)
        assertTrue(result.networkSucceeded)
        assertEquals(listOf("follow1"), result.items.map { it.channelLogin })
        val authHeaders = requests.filter { it.url.encodedPath == "/api/v1/user/livestreams" }.map { it.header("Authorization") }
        assertEquals(listOf("Bearer expired-web", "Bearer fixture-mobile-token"), authHeaders)
    }

    @Test
    fun loggedOutWebSessionCookieDoesNotMarkLocalFollowsAsKickFollows() = runBlocking {
        login("web")
        follows.saveFollow(LocalFollowChannel("1001", "follow1"))
        officialLiveResponse = """[{"id":2001,"channel":{"id":1,"slug":"follow1","user_id":1001}}]"""
        val result = repository().loadLiveFollowed(true, true)
        assertEquals(listOf("follow1"), result.items.map { it.channelLogin })
        assertTrue(follows.loadFollows().single().isLocalOnlyFollow)
    }

    @Test
    fun partialPublicFailureWithFallbackDisabledPreservesCompleteCache() = runBlocking {
        login("oauth")
        for (index in 1..3) follows.saveFollow(LocalFollowChannel("${1000 + index}", "follow$index"))
        val repo = repository()
        assertEquals(3, repo.loadLiveFollowed(true, true).items.size)
        val cached = repo.cachedSnapshot(Long.MAX_VALUE)
        // Leave only follow1 cached so fast (/public/v1/livestreams -> 200) resolves 1/3 while bulk (/public/v1/channels -> 503) fails.
        context.prefs().edit().putString(FollowedLiveStreamsRepository.BROADCASTER_ID_CACHE_KEY, """{"follow1":"1001"}""").commit()
        publicStatus = 200
        publicChannelsStatus = 503
        val partial = repo.loadLiveFollowed(forceRefresh = true, allowPerChannelFallback = false)
        assertFalse(partial.networkSucceeded)
        assertTrue(partial.hasPartialResults)
        assertEquals(1, partial.items.size)
        assertEquals(cached, repo.cachedSnapshot(Long.MAX_VALUE))
    }

    @Test
    fun incompleteOfficialLoadWithFallbackDisabledPreservesFreshCompleteCache() = runBlocking {
        login("google")
        for (index in 1..2) follows.saveFollow(LocalFollowChannel("${1000 + index}", "follow$index"))
        val repo = repository()
        assertEquals(2, repo.loadLiveFollowed(true, true).items.size)
        officialLiveResponse = """[{"id":2001,"channel":{"id":1,"slug":"follow1","user_id":1001}}]"""
        val fastOnly = repo.loadLiveFollowed(forceRefresh = true, allowPerChannelFallback = false)
        assertTrue(fastOnly.networkSucceeded)
        assertEquals(1, fastOnly.items.size)
        assertEquals(2, repo.freshSnapshot(requireComplete = true)?.items?.size)
    }

    @Test
    fun concurrentIncompleteFallbackDisabledLoadDoesNotShortCircuitForceRefresh() = runBlocking {
        login("google")
        for (index in 1..2) follows.saveFollow(LocalFollowChannel("${1000 + index}", "follow$index"))
        val repo = repository()
        assertEquals(2, repo.loadLiveFollowed(true, true).items.size)
        requests.clear()

        val officialEntered = CountDownLatch(1)
        val releaseOfficial = CountDownLatch(1)
        officialLiveResponse = """[{"id":2001,"channel":{"id":1,"slug":"follow1","user_id":1001}}]"""
        beforeOfficialResponse = {
            officialEntered.countDown()
            releaseOfficial.await(5, TimeUnit.SECONDS)
            beforeOfficialResponse = {}
        }

        val fastOnly = async(kotlinx.coroutines.Dispatchers.IO) {
            repo.loadLiveFollowed(forceRefresh = true, allowPerChannelFallback = false)
        }
        assertTrue(kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { officialEntered.await(5, TimeUnit.SECONDS) })
        // UNDISPATCHED enters loadLiveFollowed synchronously up to loadMutex.withLock before we release fastOnly.
        val fullRefresh = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            repo.loadLiveFollowed(forceRefresh = true, allowPerChannelFallback = true)
        }
        releaseOfficial.countDown()

        assertTrue(fastOnly.await().networkSucceeded)
        val fullResult = fullRefresh.await()
        assertFalse(fullResult.fromCache)
        assertEquals(2, fullResult.items.size)
        assertEquals(2, requests.count { it.url.encodedPath == "/api/v1/user/livestreams" })
    }

    @Test
    fun cachedMismatchedWebSessionCookieIsSkippedInFavorOfGoogleToken() = runBlocking {
        login("google")
        context.tokenPrefs().edit().putString(AppConstants.KICK_USER_ID, "1267209").commit()
        CookieManager.getInstance().setCookie("https://kick.com", "session_token=420708377|other-account; Path=/")
        identityResponse = """{"id":999999}"""
        val kick = kickRepository()
        assertEquals("999999", kick.getKickWebUserId(allowCache = true))
        assertEquals(listOf("Bearer fixture-mobile-token"), kick.followedLiveBearers())
    }

    @Test
    fun resolveKickWebSessionBearerPrecedenceMatchesCronetAndOkHttp() {
        val kick = kickRepository()
        assertEquals(
            "Bearer sess-tok",
            kick.resolveKickWebSessionBearer("session_token=sess-tok; auth-token=web-auth", "Bearer app-tok"),
        )
        assertEquals(
            "Bearer app-tok",
            kick.resolveKickWebSessionBearer("auth-token=web-auth", "Bearer app-tok"),
        )
        assertEquals(
            "Bearer app-tok",
            kick.resolveKickWebSessionBearer("auth-token=web-auth", "app-tok"),
        )
        assertEquals(
            "Bearer web-auth",
            kick.resolveKickWebSessionBearer("auth-token=web-auth", null),
        )
        assertEquals(
            "Bearer web-auth",
            kick.resolveKickWebSessionBearer("auth-token=web-auth", "   "),
        )
        assertNull(kick.resolveKickWebSessionBearer(null, null))
    }

    @Test
    fun sanctumSessionTokenWithNumericPrefixWorksForLoggedInUser() = runBlocking {
        login("oauth")
        context.tokenPrefs().edit().putString(AppConstants.KICK_USER_ID, "1267209").commit()
        CookieManager.getInstance().setCookie("https://kick.com", "session_token=420708377|sanctum-secret; Path=/")
        follows.saveFollow(LocalFollowChannel("1001", "follow1"))
        officialLiveResponse = """[{"id":2001,"channel":{"id":1,"slug":"follow1","user_id":1001}}]"""
        val result = repository().loadLiveFollowed(true, false)
        assertTrue(result.networkSucceeded)
        assertEquals("Bearer 420708377|sanctum-secret", requests.single { it.url.encodedPath == "/api/v1/user/livestreams" }.header("Authorization"))
    }

    @Test
    fun mutedUsersFallsBackFromExpiredWebSessionToValidGoogleToken() = runBlocking {
        login("google")
        CookieManager.getInstance().setCookie("https://kick.com", "session_token=expired-web; Path=/")
        rejectedMutedBearer = "Bearer expired-web"
        val kick = kickRepository()
        assertTrue(kick.getKickAccountMutedUsers().isEmpty())
        val authHeaders = requests.filter { it.url.encodedPath == "/api/v2/silenced-users" }.map { it.header("Authorization") }
        assertEquals(listOf("Bearer expired-web", "Bearer fixture-mobile-token"), authHeaders)
        assertEquals(GoogleSessionRecovery.State.IDLE, kick.googleRecovery.state.value)
    }

    @Test
    fun verifyGoogleSessionCancelsInFlightOkHttpCallOnCoroutineCancellation() = runBlocking {
        login("google")
        val kick = kickRepository()
        val recovery = kick.googleRecovery
        repeat(2) { recovery.record("fixture-mobile-token", unauthorized = true) }
        assertEquals(GoogleSessionRecovery.State.VERIFY, recovery.state.value)

        val entered = CountDownLatch(1).also { identityEntered = it }
        val gate = CountDownLatch(1).also { identityGate = it }
        val job = async(kotlinx.coroutines.Dispatchers.Default) { kick.verifyGoogleSession() }
        try {
            assertTrue(kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { entered.await(5, TimeUnit.SECONDS) })
            job.cancel()
            withTimeout(1_000) {
                while (!requireNotNull(identityCall).isCanceled()) kotlinx.coroutines.delay(5)
            }
            assertTrue(requireNotNull(identityCall).isCanceled())
            gate.countDown()
            job.join()
            assertEquals(GoogleSessionRecovery.State.VERIFY, recovery.state.value)
        } finally {
            gate.countDown()
        }
    }

    @Test
    fun broadcasterIdCacheAndMarkKickFollowsWorkUnderTurkishLocale() = runBlocking {
        val previous = java.util.Locale.getDefault()
        java.util.Locale.setDefault(java.util.Locale.forLanguageTag("tr-TR"))
        try {
            // Exercise broadcasterIdCache write/read in Public API bulk + fast paths under tr-TR.
            login("oauth")
            follows.saveFollow(LocalFollowChannel(userId = null, userLogin = "IrfanLive"))
            publicStatus = 200
            val oauthRepo = repository()
            val first = oauthRepo.loadLiveFollowed(true, false)
            assertEquals(listOf("IrfanLive"), first.items.map { it.channelLogin })
            assertEquals(1, requests.count { it.url.encodedPath == "/public/v1/channels" })
            requests.clear()
            val second = oauthRepo.loadLiveFollowed(true, false)
            assertEquals(listOf("IrfanLive"), second.items.map { it.channelLogin })
            assertEquals(0, requests.count { it.url.encodedPath == "/public/v1/channels" })

            // Exercise markKickFollows normalization under tr-TR.
            login("google")
            context.tokenPrefs().edit().putString(AppConstants.KICK_USER_ID, "acc-tr").commit()
            officialLiveResponse = """[{"id":2001,"channel":{"id":1,"slug":"IRFANLIVE","user_id":9001}}]"""
            repository().loadLiveFollowed(true, false)
            assertTrue(follows.loadFollows().single().isKickFollow)
        } finally {
            java.util.Locale.setDefault(previous)
        }
    }

    @Test
    fun authCookieAloneDoesNotQualifyForPrivateLiveAndCannotOverrideMobileLogin() = runBlocking {
        follows.saveFollow(LocalFollowChannel("1001", "follow1"))
        for (state in listOf("oauth", "google")) {
            login(state)
            CookieManager.getInstance().setCookie("https://kick.com", "auth-token=unrelated; Path=/")
            val result = repository().loadLiveFollowed(true, true)
            assertEquals("follow1", result.items.single().channelLogin)
            val privateRequests = requests.filter { it.url.encodedPath == "/api/v1/user/livestreams" }
            if (state == "oauth") assertTrue(privateRequests.isEmpty())
            else assertEquals(listOf("Bearer fixture-mobile-token"), privateRequests.single().headers("Authorization"))
        }
    }

    @Test
    fun rejectedSessionFallsBackWithoutRepeated401AndNewCredentialsRetryImmediately() = runBlocking {
        login("google")
        context.tokenPrefs().edit().putString(AppConstants.KICK_USER_ID, "999").commit()
        follows.saveFollow(LocalFollowChannel("1001", "follow1"))
        val kick = kickRepository()
        val repo = repository(kick)
        officialStatus = 401
        repeat(2) { assertEquals("follow1", repo.loadLiveFollowed(true, true).items.single().channelLogin) }
        assertTrue(!repo.loadLiveFollowed(true, false).networkSucceeded)
        assertEquals(1, requests.count { it.url.encodedPath == "/api/v1/user/livestreams" })
        CookieManager.getInstance().setCookie("https://kick.com", "session_token=renewed; Path=/")
        officialStatus = 200
        identityResponse = """{"id":999}"""
        assertEquals("999", kick.getKickWebUserId(allowCache = true))
        assertTrue(repo.loadLiveFollowed(true, false).networkSucceeded)
        assertEquals("Bearer renewed", requests.last().header("Authorization"))
    }

    @Test
    fun officialLiveDoesNotIntroduceUnimportedFollowsDuringVisit() = runBlocking {
        login("google")
        follows.saveFollow(LocalFollowChannel("1001", "follow1", sourceMask = 2))
        officialLiveResponse = """[
            {"id":2001,"channel":{"id":1,"slug":"follow1","user_id":1001}},
            {"id":2002,"channel":{"id":2,"slug":"follow2","user_id":1002}}
        ]"""
        assertEquals(listOf("follow1"), repository().loadLiveFollowed(true, true).items.map { it.channelLogin })
    }

    @Test
    fun newlySavedKickFollowIsCheckedWhenOfficialLiveListOmitsIt() = runBlocking {
        for (state in listOf("google", "combined")) {
            login(state)
            follows.saveFollow(LocalFollowChannel("1", "follow1", sourceMask = 2))
            officialLiveResponse = "[]"
            val result = repository().loadLiveFollowed(true, true)
            assertEquals(state, listOf("follow1"), result.items.map { it.channelLogin })
            assertTrue(state, requests.any { it.url.encodedPath == "/api/v2/channels/follow1" })
        }
    }

    @Test
    fun channelIdIsResolvedToBroadcasterIdBeforePublicLiveLookup() = runBlocking {
        login("oauth")
        follows.saveFollow(LocalFollowChannel("1", "follow1", sourceMask = 2))
        context.prefs().edit().putString("kick_broadcaster_id_cache_v1", """{"follow1":"1"}""").commit()
        publicStatus = 200
        val loader = repository()
        assertEquals(listOf("follow1"), loader.loadLiveFollowed(true, true).items.map { it.channelLogin })
        assertEquals(listOf("1001"), requests.single { it.url.encodedPath == "/public/v1/livestreams" }
            .url.queryParameterValues("broadcaster_user_id"))
        assertEquals("follow1", requests.single { it.url.encodedPath == "/public/v1/channels" }.url.queryParameter("slug"))
        requests.clear()
        assertEquals(1, loader.loadLiveFollowed(true, true).items.size)
        assertFalse(requests.any { it.url.encodedPath == "/public/v1/channels" })
        assertEquals("1001", requests.single { it.url.encodedPath == "/public/v1/livestreams" }.url.queryParameter("broadcaster_user_id"))
    }

    @Test
    fun previouslyLiveSavedChannelSurvivesExternalUnfollowUntilSyncApplies() = runBlocking {
        login("google")
        follows.saveFollow(LocalFollowChannel("1001", "follow1", sourceMask = 2))
        officialLiveResponse = """[{"id":2001,"channel":{"id":1,"slug":"follow1","user_id":1001}}]"""
        val loader = repository()
        loader.loadLiveFollowed(true, true)
        officialLiveResponse = "[]"
        assertEquals(listOf("follow1"), loader.loadLiveFollowed(true, true).items.map { it.channelLogin })
        assertTrue(requests.any { it.url.encodedPath == "/api/v2/channels/follow1" })
        follows.reconcileKickFollows(emptyList()) { true }
        assertTrue(loader.loadLiveFollowed(true, true).items.isEmpty())
    }

    private fun login(state: String) {
        context.tokenPrefs().edit().clear().commit()
        context.prefs().edit().clear().commit()
        CookieManager.getInstance().removeAllCookies(null)
        if (state in listOf("oauth", "combined", "expired")) {
            context.tokenPrefs().edit().putString(AppConstants.KICK_ACCESS_TOKEN, "fixture-token")
                .putLong(AppConstants.KICK_ACCESS_TOKEN_EXPIRES_AT, if (state == "expired") 1L else Long.MAX_VALUE).commit()
        } else if (state == "google") {
            context.tokenPrefs().edit().putString(AppConstants.KICK_ACCESS_TOKEN, "fixture-mobile-token")
                .putString(AppConstants.KICK_LOGIN_METHOD, AppConstants.KICK_LOGIN_METHOD_GOOGLE).commit()
        }
        if (state in listOf("web", "combined")) {
            CookieManager.getInstance().setCookie("https://kick.com", "session_token=fixture-session; Path=/")
        }
        requests.clear()
    }

    @After fun close() {
        channelGate?.countDown()
        publicGate?.countDown()
        identityGate?.countDown()
        login("logged-out")
        database.close()
        executor.shutdownNow()
    }

    @Test fun fallbackLoadsBeyondTwentyProgressivelyForEveryLoginMode() = runBlocking {
        addFollows()
        for (state in listOf("logged-out", "oauth", "web", "combined", "google", "expired")) {
            login(state)
            val partialSizes = mutableListOf<Int>()
            val result = repository().loadLiveFollowed(forceRefresh = true, allowPerChannelFallback = true) {
                partialSizes += it.size
            }
            assertEquals(state, 27, result.items.size)
            assertEquals(state, "follow27", result.items.first().channelLogin)
            assertTrue(state, partialSizes.any { it in 1..26 })
            assertEquals(state, 27, requests.count { it.url.encodedPath.matches(Regex("/api/v2/channels/follow\\d+")) })
            assertTrue(state, peak.get() <= 4)
        }
    }

    @Test fun successfulPublicBatchAvoidsPerChannelRequests() = runBlocking {
        addFollows()
        login("oauth")
        publicStatus = 200
        val result = repository().loadLiveFollowed(forceRefresh = true, allowPerChannelFallback = true)
        assertEquals(27, result.items.size)
        assertEquals(1, requests.count { it.url.encodedPath == "/public/v1/livestreams" })
        assertFalse(requests.any { it.url.encodedPath.startsWith("/api/v2/channels/follow") })
    }

    @Test fun partialFallbackCannotReplaceACompleteSnapshot() = runBlocking {
        login("logged-out")
        for (index in 1..3) follows.saveFollow(LocalFollowChannel("${1000 + index}", "follow$index"))
        val repo = repository()
        val complete = repo.loadLiveFollowed(true, true)
        assertEquals(3, complete.items.size)
        val cached = repo.cachedSnapshot(Long.MAX_VALUE)
        failingChannel = 2
        for (status in listOf(429, 503)) {
            channelStatus = status
            val partial = repo.loadLiveFollowed(true, true)
            assertEquals(2, partial.items.size)
            assertFalse(partial.networkSucceeded)
            assertTrue(partial.hasPartialResults)
            assertEquals(cached, repo.cachedSnapshot(Long.MAX_VALUE))
        }
    }

    @Test fun missingOrGoneChannelDoesNotFailRefresh() = runBlocking {
        login("logged-out")
        for (index in 1..3) follows.saveFollow(LocalFollowChannel("${1000 + index}", "follow$index"))
        failingChannel = 2
        val repo = repository()
        for (status in listOf(404, 410)) {
            channelStatus = status
            val result = repo.loadLiveFollowed(true, true)
            assertEquals(listOf("follow3", "follow1"), result.items.map { it.channelLogin })
            assertTrue(result.networkSucceeded)
            assertFalse(result.hasPartialResults)
            assertEquals(2, repo.freshSnapshot(requireComplete = true)?.items?.size)
        }
    }

    @Test fun officialLiveSuccessDoesNotFailWhenOfflineKickFollowFallbackRateLimits() = runBlocking {
        login("google")
        offlineChannels = true
        follows.saveFollow(LocalFollowChannel("1001", "follow1", sourceMask = 2))
        for (index in 2..6) follows.saveFollow(LocalFollowChannel("${1000 + index}", "follow$index", sourceMask = 2))
        officialLiveResponse = """[{"id":2001,"channel":{"id":1,"slug":"follow1","user_id":1001}}]"""
        failingChannel = 3
        channelStatus = 429
        val kick = kickRepository()
        val repo = repository(kick).apply { enablePrefetchTopStreams = true }
        try {
            val result = repo.loadLiveFollowed(true, true)
            assertTrue(result.networkSucceeded)
            assertFalse(result.hasPartialResults)
            assertEquals(listOf("follow1"), result.items.map { it.channelLogin })
            assertNull(repo.freshSnapshot(requireComplete = true))
            assertTrue(repo.loadLiveFollowed().fromCache)
            assertFalse(playbackPrefetched.await(500, TimeUnit.MILLISECONDS))
            channelStatus = 200
            assertFalse(repo.loadLiveFollowed(allowPerChannelFallback = true).fromCache)
            assertEquals(1, repo.freshSnapshot(requireComplete = true)?.items?.size)
        } finally {
            kick.cancelBackgroundScopesForTests()
        }
    }

    @Test fun rateLimitCannotReplaceSixVerifiedRowsWithFour() = runBlocking {
        login("google")
        for (i in 1..6) follows.saveFollow(LocalFollowChannel("$i", "follow$i", sourceMask = 2))
        officialLiveResponse = """[{"id":2001,"channel":{"id":1,"slug":"follow1"}}]"""
        val repo = repository()
        assertEquals(6, repo.loadLiveFollowed(true, true).items.size)
        val cached = repo.freshSnapshot(requireComplete = true)
        requests.clear()
        failingChannel = 3
        channelStatus = 429
        val result = repo.loadLiveFollowed(true, true)
        assertFalse(result.networkSucceeded)
        assertTrue(result.hasPartialResults)
        assertEquals(4, result.items.size)
        assertEquals(4, requests.count { it.url.encodedPath.matches(Regex("/api/v2/channels/follow\\d+")) })
        assertEquals(cached, repo.freshSnapshot(requireComplete = true))
        assertEquals(6, repository().freshSnapshot(requireComplete = true)?.items?.size)
    }

    @Test fun unmatchableOfficialRowsDoNotConfirmOfflineStatus() = runBlocking {
        login("google")
        follows.saveFollow(LocalFollowChannel("1", "follow1", sourceMask = 2))
        channelStatus = 503
        val repo = repository()
        for (body in listOf("[null,{}]", """[{"id":2001,"channel":{"id":1}}]""")) {
            officialLiveResponse = body
            val result = repo.loadLiveFollowed(true, true)
            assertFalse(body, result.networkSucceeded)
            assertNull(repo.cachedSnapshot(Long.MAX_VALUE))
        }
    }

    @Test fun pendingAndDualSourceFollowsNeedIndependentVerification() = runBlocking {
        login("google")
        context.tokenPrefs().edit().putString(AppConstants.KICK_USER_ID, "999").commit()
        follows.stageKickFollow("999", LocalFollowChannel("1", "follow1"), true)
        follows.saveFollow(LocalFollowChannel("2", "follow2", sourceMask = 3))
        val repo = repository()
        for (index in 1..2) {
            offlineChannels = true
            failingChannel = index
            channelStatus = 503
            assertFalse(repo.loadLiveFollowed(true, true).networkSucceeded)
            assertNull(repo.cachedSnapshot(Long.MAX_VALUE))
        }
    }

    @Test fun unknownWebsiteIdentityCannotConfirmMissedChannels() = runBlocking {
        login("google")
        context.tokenPrefs().edit().putString(AppConstants.KICK_USER_ID, "999").commit()
        CookieManager.getInstance().setCookie("https://kick.com", "session_token=unverified; Path=/")
        rejectedOfficialBearer = "Bearer fixture-mobile-token"
        follows.saveFollow(LocalFollowChannel("1", "follow1", sourceMask = 2))
        channelStatus = 503
        val repo = repository()
        assertFalse(repo.loadLiveFollowed(true, true).networkSucceeded)
        assertNull(repo.cachedSnapshot(Long.MAX_VALUE))
    }

    @Test fun unverifiedEmptyWebsiteResponseStillTriesGoogleSession() = runBlocking {
        login("google")
        context.tokenPrefs().edit().putString(AppConstants.KICK_USER_ID, "999").commit()
        CookieManager.getInstance().setCookie("https://kick.com", "session_token=unverified; Path=/")
        follows.saveFollow(LocalFollowChannel("1", "follow1", sourceMask = 2))
        websiteLiveResponse = "[]"
        officialLiveResponse = """[{"id":2001,"channel":{"id":1,"slug":"follow1"}}]"""
        channelStatus = 503
        val result = repository().loadLiveFollowed(true, true)
        assertTrue(result.networkSucceeded)
        assertEquals(listOf("follow1"), result.items.map { it.channelLogin })
        assertEquals(listOf("Bearer unverified", "Bearer fixture-mobile-token"),
            requests.filter { it.url.encodedPath == "/api/v1/user/livestreams" }.map { it.header("Authorization") })
        assertFalse(requests.any { it.url.encodedPath == "/api/v2/channels/follow1" })
    }

    @Test fun recentlySeenLiveFollowIsProtectedEvenWithAnOlderCompleteEmptyCache() =
        checkRecentlyLiveFollow(refreshWidget = false)

    @Test fun forcedWidgetRefreshCannotForgetAnUnverifiedLiveFollow() =
        checkRecentlyLiveFollow(refreshWidget = true)

    @Test fun failedRefreshStillProtectsItsVerifiedLiveRows() =
        checkRecentlyLiveFollow(refreshWidget = false, localSecondFollow = true)

    @Test fun skippedWidgetChecksDoNotExtendTheLiveObservation() =
        checkPartialExpiry(recreate = false)

    @Test fun widgetAfterRestartKeepsOnlyTheRemainingObservationTime() =
        checkPartialExpiry(recreate = true)

    private fun checkPartialExpiry(recreate: Boolean) = runBlocking {
        login("google")
        for (i in 1..2) follows.saveFollow(LocalFollowChannel("$i", "follow$i", sourceMask = 2))
        var repo = repository()
        channelStatus = 503
        failingChannel = 2
        assertEquals("follow1", repo.loadLiveFollowed(true, true).items.single().channelLogin)
        if (recreate) {
            val key = FollowedLiveStreamsRepository.CACHE_KEY
            val persisted = org.json.JSONObject(requireNotNull(context.prefs().getString(key, null)))
            persisted.put("cachedAt", System.currentTimeMillis() - 30_000L)
            context.prefs().edit().putString(key, persisted.toString()).commit()
            repo = repository()
        } else {
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(30))
        }
        assertTrue(repo.loadLiveFollowed(true, false).items.isEmpty())
        offlineChannels = true
        failingChannel = 1
        assertFalse(repo.loadLiveFollowed(true, true).networkSucceeded)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(16))
        assertTrue(repo.loadLiveFollowed(true, true).networkSucceeded)
    }

    private fun checkRecentlyLiveFollow(refreshWidget: Boolean, localSecondFollow: Boolean = false) = runBlocking {
        login("google")
        follows.saveFollow(LocalFollowChannel("1", "follow1", sourceMask = 2))
        follows.saveFollow(LocalFollowChannel("2", "follow2", sourceMask = if (localSecondFollow) 1 else 2))
        val repo = repository()
        offlineChannels = true
        assertTrue(repo.loadLiveFollowed(true, true).items.isEmpty())
        val complete = requireNotNull(repo.freshSnapshot(requireComplete = true))
        offlineChannels = false
        channelStatus = 503
        failingChannel = 2
        val partial = repo.loadLiveFollowed(true, true)
        assertEquals(localSecondFollow, partial.hasPartialResults)
        assertEquals(listOf("follow1"), partial.items.map { it.channelLogin })
        assertEquals(complete, repo.freshSnapshot(requireComplete = true))
        if (partial.networkSucceeded) {
            assertEquals(listOf("follow1"), repo.peekCache().map { it.channelLogin })
            val shared = repo.loadLiveFollowed()
            assertTrue(shared.fromCache)
            assertEquals(listOf("follow1"), shared.items.map { it.channelLogin })
        }
        if (refreshWidget) {
            val widget = repo.loadLiveFollowed(forceRefresh = true, allowPerChannelFallback = false)
            assertTrue(widget.networkSucceeded)
            assertTrue(widget.items.isEmpty())
        }
        offlineChannels = true
        failingChannel = 1
        assertFalse(repo.loadLiveFollowed(true, true).networkSucceeded)
        assertEquals(complete, repo.freshSnapshot(requireComplete = true))
        channelStatus = 200
        assertTrue(repo.loadLiveFollowed(true, true).networkSucceeded)
        channelStatus = 503
        assertTrue(repo.loadLiveFollowed(true, true).networkSucceeded)
    }

    @Test fun fastReadersReuseNewPartialWhilePreservingStaleCompleteCache() = runBlocking {
        login("google")
        for (i in 1..2) follows.saveFollow(LocalFollowChannel("$i", "follow$i", sourceMask = 2))
        val old = System.currentTimeMillis() - 3_600_000L
        context.prefs().edit().putString(FollowedLiveStreamsRepository.CACHE_KEY,
            """{"cachedAt":$old,"items":[{"channelLogin":"follow2"}],"account":"","complete":true}""").commit()
        officialLiveResponse = """[{"id":2001,"channel":{"id":1,"slug":"follow1"}}]"""
        val repo = repository()
        assertTrue(repo.loadLiveFollowed(true, false).networkSucceeded)
        val second = repo.loadLiveFollowed()
        assertTrue(second.fromCache)
        assertEquals(listOf("follow1"), second.items.map { it.channelLogin })
        assertNull(repo.freshSnapshot(requireComplete = true))
        assertEquals(old, repo.cachedSnapshot(Long.MAX_VALUE)?.cachedAt)
        assertEquals(1, requests.count { it.url.encodedPath == "/api/v1/user/livestreams" })
    }

    @Test fun failedOptionalBulkLookupDoesNotDiscardVerifiedLocalRowsForWidget() = runBlocking {
        login("combined")
        context.tokenPrefs().edit().putString(AppConstants.KICK_USER_ID, "999").commit()
        identityResponse = """{"id":999}"""
        val kick = kickRepository()
        assertEquals("999", kick.getKickWebUserId(allowCache = true))
        follows.saveFollow(LocalFollowChannel("1", "follow1"))
        for (i in 2..51) follows.saveFollow(LocalFollowChannel("$i", "follow$i", sourceMask = 2))
        failKickOnlyBatch = true
        publicStatus = 200
        val repo = repository(kick)
        val result = repo.loadLiveFollowed(true, false)
        assertEquals(2, requests.count { it.url.encodedPath == "/public/v1/channels" })
        assertTrue(result.networkSucceeded)
        assertTrue(result.items.any { it.channelLogin == "follow1" })
        assertNull(repo.freshSnapshot(requireComplete = true))
    }

    @Test fun officialLiveSuccessStillFailsWhenLocalOnlyFollowRateLimits() = runBlocking {
        login("google")
        follows.saveFollow(LocalFollowChannel("1001", "follow1", sourceMask = 2))
        follows.saveFollow(LocalFollowChannel("1002", "follow2", sourceMask = 1))
        officialLiveResponse = """[{"id":2001,"channel":{"id":1,"slug":"follow1","user_id":1001}}]"""
        failingChannel = 2
        channelStatus = 429
        val repo = repository()
        val result = repo.loadLiveFollowed(true, true)
        assertFalse(result.networkSucceeded)
        assertTrue(result.hasPartialResults)
    }

    @Test fun partialOfflineFallbackDoesNotMarkEmptyPartialResults() = runBlocking {
        login("logged-out")
        for (index in 1..2) follows.saveFollow(LocalFollowChannel("${1000 + index}", "follow$index"))
        offlineChannels = true
        failingChannel = 2
        channelStatus = 429
        val result = repository().loadLiveFollowed(true, true)
        assertTrue(result.items.isEmpty())
        assertFalse(result.networkSucceeded)
        assertFalse(result.hasPartialResults)
    }

    @Test fun rateLimitedPrivateRequestDoesNotFanOutToSameHost() = runBlocking {
        login("google")
        addFollows()
        officialStatus = 429
        val result = repository().loadLiveFollowed(true, true)
        assertFalse(result.networkSucceeded)
        assertFalse(result.hasPartialResults)
        assertEquals(1, requests.count { it.url.encodedPath == "/api/v1/user/livestreams" })
        assertFalse(requests.any { it.url.encodedPath.startsWith("/api/v2/channels/") })
    }

    @Test fun oldOfficialResponseCannotMarkTheNewAccountsLocalFollows() = runBlocking {
        login("google")
        context.tokenPrefs().edit().putString(AppConstants.KICK_USER_ID, "old").commit()
        follows.saveFollow(LocalFollowChannel("1001", "follow1"))
        officialLiveResponse = """[{"id":2001,"channel":{"id":1,"slug":"follow1","user_id":1001}}]"""
        beforeOfficialResponse = {
            context.tokenPrefs().edit().putString(AppConstants.KICK_USER_ID, "new").commit()
        }
        val repo = repository()
        val error = runCatching { repo.loadLiveFollowed(true, true) }.exceptionOrNull()
        assertTrue(error is kotlinx.coroutines.CancellationException)
        assertTrue(follows.loadFollows().single().isLocalOnlyFollow)
        assertTrue(repo.peekCache().isEmpty())
    }

    @Test fun enrichmentRateLimitKeepsVerifiedStreamsAndStopsSubsequentBatches() = runBlocking {
        login("logged-out")
        addFollows()
        limitEnrichment = true
        val repo = repository()
        val result = repo.loadLiveFollowed(true, true)
        assertTrue(result.hasPartialResults)
        assertFalse(result.networkSucceeded)
        assertEquals(4, result.items.size)
        assertTrue(requests.count { it.url.encodedPath.endsWith("/livestream") } in 1..4)
        assertEquals(4, requests.count { it.url.encodedPath.matches(Regex("/api/v2/channels/follow\\d+")) })
        assertTrue(repo.peekCache().isEmpty())
    }

    @Test fun accountChangeAfterMixedBatchCancelsTheFinalResult() = runBlocking {
        login("logged-out")
        for (index in 1..2) follows.saveFollow(LocalFollowChannel("${1000 + index}", "follow$index"))
        failingChannel = 2
        channelStatus = 503
        val repo = repository()
        val failure = runCatching {
            repo.loadLiveFollowed(true, true) {
                context.tokenPrefs().edit().putString(AppConstants.KICK_USER_ID, "another-account").commit()
            }
        }.exceptionOrNull()
        assertTrue(failure is kotlinx.coroutines.CancellationException)
        assertTrue(repo.peekCache().isEmpty())
    }

    @Test fun emptyProgressCannotHideCompleteRowsFromSharedReaders() = runBlocking {
        login("logged-out")
        for (index in 1..5) follows.saveFollow(LocalFollowChannel("${1000 + index}", "follow$index"))
        val repo = repository()
        assertEquals(5, repo.loadLiveFollowed(true, true).items.size)
        offlineChannels = true
        var batches = 0
        val result = repo.loadLiveFollowed(true, true) {
            if (batches++ == 0) assertEquals(5, repo.peekCache().size)
        }
        assertTrue(batches >= 2)
        assertTrue(result.networkSucceeded)
        assertTrue(repo.peekCache().isEmpty())
    }

    @Test fun rateLimitStopsFurtherFallbackBatches() = runBlocking {
        addFollows()
        login("logged-out")
        channelStatus = 429
        assertTrue(repository().loadLiveFollowed(forceRefresh = true, allowPerChannelFallback = true).items.isEmpty())
        assertEquals(4, requests.count { it.url.encodedPath.matches(Regex("/api/v2/channels/follow\\d+")) })
    }

    @Test fun cachedConsumersDoNotWaitForTheRestOfALargeFollowingRefresh() = runBlocking {
        addFollows()
        login("logged-out")
        val repository = repository()
        val firstBatch = CompletableDeferred<Unit>()
        val gate = CountDownLatch(1)
        channelGate = gate
        val refresh = async {
            repository.loadLiveFollowed(forceRefresh = true, allowPerChannelFallback = true) {
                if (it.size == 4) firstBatch.complete(Unit)
            }
        }
        try {
            withTimeout(5_000) { firstBatch.await() }
            val cached = withTimeout(1_000) { repository.loadLiveFollowed() }
            assertTrue(cached.fromCache)
            assertEquals(4, cached.items.size)
            assertTrue(refresh.isActive)
        } finally {
            gate.countDown()
        }
        assertEquals(27, refresh.await().items.size)
    }

    @Test fun widgetUsesFreshCacheAndOnlyExplicitRefreshForcesANetworkReload() = runBlocking {
        addFollows()
        login("oauth")
        publicStatus = 200
        val repository = repository()
        val loaded = repository.loadLiveFollowed(forceRefresh = true)
        loaded.items.forEach { it.profileImageUrl = "data:image/png;base64,invalid-test-image" }
        val factory = LiveChannelsRemoteViewsFactory(context, repository)
        try {
            // Playback prefetch runs independently; count the following-data request being tested.
            val before = requests.count { it.url.encodedPath == "/public/v1/livestreams" }
            factory.onDataSetChanged()
            assertEquals(before, requests.count { it.url.encodedPath == "/public/v1/livestreams" })
            assertEquals(27, factory.getCount())
            val row = factory.getViewAt(0)!!.apply(context, FrameLayout(context))
            assertEquals("follow27", row.findViewById<TextView>(R.id.widgetChannelName).text.toString())
            shadowOf(AppWidgetManager.getInstance(context)).createWidget(LiveChannelsWidgetProvider::class.java, R.layout.widget_live_channels)
            LiveChannelsWidgetProvider.notifyDataChanged(context, forceRefresh = true)
            factory.onDataSetChanged()
            assertEquals(2, requests.count { it.url.encodedPath == "/public/v1/livestreams" })
        } finally {
            factory.onDestroy()
            LiveChannelsWidgetProvider.consumeRefreshRequest()
        }
    }

    @Test fun widgetClearsOldAccountRowsWhenTheAccountChangesDuringRefresh() = runBlocking {
        login("oauth")
        for (index in 1..27) {
            follows.saveFollow(LocalFollowChannel("${1000 + index}", "follow$index", sourceMask = AppConstants.FOLLOW_SOURCE_MASK_KICK))
        }
        publicStatus = 200
        val repository = repository()
        repository.loadLiveFollowed(forceRefresh = true)
        val factory = LiveChannelsRemoteViewsFactory(context, repository)
        try {
            factory.onDataSetChanged()
            assertEquals(27, factory.getCount())
            shadowOf(AppWidgetManager.getInstance(context)).createWidget(LiveChannelsWidgetProvider::class.java, R.layout.widget_live_channels)
            LiveChannelsWidgetProvider.notifyDataChanged(context, forceRefresh = true)
            val entered = CountDownLatch(1).also { publicEntered = it }
            val release = CountDownLatch(1).also { publicGate = it }
            val refresh = async(kotlinx.coroutines.Dispatchers.IO) { factory.onDataSetChanged() }
            try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    assertTrue(entered.await(5, TimeUnit.SECONDS))
                }
                context.tokenPrefs().edit().putString(AppConstants.KICK_USER_ID, "new-account").commit()
                follows.clearKickFollows()
            } finally {
                release.countDown()
            }
            refresh.await()
            assertTrue(repository.peekCache().isEmpty())
            assertEquals(0, factory.getCount())
        } finally {
            factory.onDestroy()
            LiveChannelsWidgetProvider.consumeRefreshRequest()
        }
    }

    @Test fun widgetKeepsSameAccountCacheWhenRefreshFails() = runBlocking {
        addFollows()
        login("oauth")
        publicStatus = 200
        val repository = repository()
        repository.loadLiveFollowed(forceRefresh = true)
        val factory = LiveChannelsRemoteViewsFactory(context, repository)
        try {
            factory.onDataSetChanged()
            cancelPublic = true
            shadowOf(AppWidgetManager.getInstance(context)).createWidget(LiveChannelsWidgetProvider::class.java, R.layout.widget_live_channels)
            LiveChannelsWidgetProvider.notifyDataChanged(context, forceRefresh = true)
            factory.onDataSetChanged()
            assertEquals(27, factory.getCount())
        } finally {
            factory.onDestroy()
            LiveChannelsWidgetProvider.consumeRefreshRequest()
        }
    }

    @Test fun widgetKeepsCacheAndReportsNetworkFailureWhenAllArmsReturn503() = runBlocking {
        addFollows()
        login("oauth")
        publicStatus = 200
        val repository = repository()
        val initial = repository.loadLiveFollowed(forceRefresh = true)
        assertTrue(initial.networkSucceeded)
        assertEquals(27, initial.items.size)

        publicStatus = 503
        val failed = repository.loadLiveFollowed(forceRefresh = true)
        assertFalse(failed.networkSucceeded)
        assertEquals(27, repository.peekCache().size)

        val factory = LiveChannelsRemoteViewsFactory(context, repository)
        try {
            shadowOf(AppWidgetManager.getInstance(context)).createWidget(LiveChannelsWidgetProvider::class.java, R.layout.widget_live_channels)
            LiveChannelsWidgetProvider.notifyDataChanged(context, forceRefresh = true)
            factory.onDataSetChanged()
            assertEquals(27, factory.getCount())
        } finally {
            factory.onDestroy()
            LiveChannelsWidgetProvider.consumeRefreshRequest()
        }
    }

    @Test fun perChannelFallbackFailurePreservesCacheAndReportsNetworkFailure() = runBlocking {
        addFollows()
        login("logged-out")
        channelStatus = 200
        val repository = repository()
        val initial = repository.loadLiveFollowed(forceRefresh = true, allowPerChannelFallback = true)
        assertTrue(initial.networkSucceeded)
        assertEquals(27, initial.items.size)

        channelStatus = 503
        val failed = repository.loadLiveFollowed(forceRefresh = true, allowPerChannelFallback = true)
        assertFalse(failed.networkSucceeded)
        assertEquals(27, repository.peekCache().size)
    }

    @Test fun slugOnlyBulkFallbackFailurePreservesCacheAndReportsNetworkFailure() = runBlocking {
        follows.saveFollow(LocalFollowChannel(userId = null, userLogin = "follow1"))
        login("logged-out")
        channelStatus = 200
        val repository = repository()
        val initial = repository.loadLiveFollowed(forceRefresh = true, allowPerChannelFallback = true)
        assertTrue(initial.networkSucceeded)
        assertEquals(1, initial.items.size)

        // Clear broadcaster ID cache and switch to oauth with 503 on public channels lookup.
        context.prefs().edit().remove("kick_broadcaster_id_cache_v2").commit()
        context.tokenPrefs().edit()
            .putString(AppConstants.KICK_ACCESS_TOKEN, "fixture-token")
            .putLong(AppConstants.KICK_ACCESS_TOKEN_EXPIRES_AT, Long.MAX_VALUE)
            .commit()
        publicStatus = 503
        val failed = repository.loadLiveFollowed(forceRefresh = true, allowPerChannelFallback = false)
        assertFalse(failed.networkSucceeded)
        assertEquals(1, repository.peekCache().size)
    }
}
