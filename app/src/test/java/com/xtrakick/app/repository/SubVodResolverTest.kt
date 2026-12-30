package com.xtrakick.app.repository

import android.app.Application
import android.os.Looper
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import com.xtrakick.app.R
import com.xtrakick.app.db.AppDatabase
import com.xtrakick.app.model.ui.Video
import com.xtrakick.app.model.ui.findVod
import com.xtrakick.app.ui.main.MainViewModel
import com.xtrakick.app.ui.player.PlaybackPositionWriter
import com.xtrakick.app.ui.player.PlayerViewModel
import com.xtrakick.app.ui.player.VodPlaybackRecovery
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.prefs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@Config(application = Application::class)
@RunWith(RobolectricTestRunner::class)
class SubVodResolverTest {

    private val context = RuntimeEnvironment.getApplication()
    private val json = Json { ignoreUnknownKeys = true }
    private val executor = Executors.newSingleThreadExecutor()
    private val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
        .allowMainThreadQueries()
        .build()

    private val sampleV7 = "01a28036-1e00-7d63-b709-3c65282234b0"
    private val sampleV4 = "550e8400-e29b-41d4-a716-446655440000"
    private val sampleMaster =
        "https://stream.kick.com/3c81249a5ce0/ivs/v1/196233775518/gF7htJHIPzP0/2026/12/16/18/55/KGJIfPLtnSnW/media/hls/master.m3u8"

    @Before
    fun enableCommunityVods() {
        context.prefs().edit().putBoolean(AppConstants.COMMUNITY_VODS, true).commit()
    }

    @After
    fun tearDown() {
        database.close()
        executor.shutdownNow()
    }

    private fun jsonResponse(
        request: okhttp3.Request,
        code: Int,
        body: String,
        headers: Map<String, String> = emptyMap(),
    ): Response {
        val builder = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("HTTP $code")
            .body(body.toResponseBody("application/json".toMediaType()))
        headers.forEach { (k, v) -> builder.header(k, v) }
        return builder.build()
    }

    private fun buildRepo(
        client: OkHttpClient,
        store: SubVodStore,
        backend: SubVodBackendClient,
    ): KickRepository = KickRepository(
        context = context,
        okHttpClient = client,
        cronetEngine = null,
        cronetExecutor = executor,
        json = json,
        authRepository = AuthRepository(null, null, executor, client, json),
        kickOfficialApiClient = KickOfficialApiClient(context, client, json),
        subVodStore = store,
        subVodBackendClient = backend,
    )

    @Test
    fun canonicalUuidV7_cachedInLruAndRoomWithRelativeTtl_toleratesNtpSkew_andNonV7MakesNoBackendCall() = runBlocking {
        val wallMs = AtomicLong(1_700_000_000_000L)
        val elapsedMs = AtomicLong(10_000L)
        val backendHits = AtomicInteger(0)

        val http = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                if (req.url.encodedPath.startsWith("/v1/vod/")) {
                    backendHits.incrementAndGet()
                    assertTrue(req.header("X-Auth-Signature").orEmpty().length == 64)
                    return@Interceptor jsonResponse(
                        req,
                        200,
                        """{"url":"$sampleMaster","expires_at":1800039360,"expires_in":3600,"source":"webhook"}""",
                    )
                }
                jsonResponse(req, 404, "{}")
            })
            .build()

        val store = SubVodStore(database.subVodUrls(), wallMs::get, elapsedMs::get)
        val backend = SubVodBackendClient(http, "http://127.0.0.1:8080", "unit-secret", true, true, elapsedMs::get)
        val repo = buildRepo(http, store, backend)

        context.prefs().edit().putBoolean(AppConstants.COMMUNITY_VODS, false).commit()
        val disabled = VodResolution.Miss(VodPlaybackFailure.Generic)
        assertEquals(disabled, repo.resolveSubOnlyVod(sampleV7))
        assertEquals(0, backendHits.get())
        // Default preference (key unset) enables subscriber-only VOD lookup.
        context.prefs().edit().remove(AppConstants.COMMUNITY_VODS).commit()

        // Legacy UUIDv4 must NOT call backend
        assertEquals(VodResolution.Miss(VodPlaybackFailure.Generic), repo.resolveSubOnlyVod(videoId = sampleV4))
        assertEquals(0, backendHits.get())

        val expectedHit = VodResolution.Hit(sampleMaster, "webhook", sampleV7)
        assertEquals(expectedHit, repo.resolveSubOnlyVod(videoId = sampleV7))
        assertEquals(1, backendHits.get())

        context.prefs().edit().putBoolean(AppConstants.COMMUNITY_VODS, false).commit()
        assertEquals(disabled, repo.resolveSubOnlyVod(sampleV7))
        assertEquals(1, backendHits.get())
        enableCommunityVods()

        // Backward 10s NTP wall-clock step does NOT invalidate cached entry
        wallMs.addAndGet(-10_000L)
        assertEquals(expectedHit, repo.resolveSubOnlyVod(videoId = sampleV7))
        assertEquals(1, backendHits.get())

        // Fresh SubVodStore reads from Room using relative TTL
        val coldStore = SubVodStore(database.subVodUrls(), wallMs::get, elapsedMs::get)
        val coldRepo = buildRepo(http, coldStore, backend)
        assertEquals(expectedHit, coldRepo.resolveSubOnlyVod(videoId = sampleV7))
        assertEquals(1, backendHits.get())

        // Advance wall clock beyond expires_in -> Room row expired, re-fetches
        wallMs.addAndGet(3_611_000L)
        assertEquals(expectedHit, coldRepo.resolveSubOnlyVod(videoId = sampleV7))
        assertEquals(2, backendHits.get())
    }

    @Test
    fun statusMatrix_401CooldownRecovers_429HonorsRetryAfter_oversizedRejected_breakerIgnoresTimeouts_and410DeletesRoom() = runBlocking {
        val wallMs = AtomicLong(1_700_000_000_000L)
        val elapsedMs = AtomicLong(10_000L)
        val callCount = AtomicInteger(0)
        var mode = "404_retry"

        val http = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                if (!req.url.encodedPath.startsWith("/v1/vod/")) {
                    return@Interceptor jsonResponse(req, 404, "{}")
                }
                callCount.incrementAndGet()
                when (mode) {
                    "404_retry" -> jsonResponse(req, 404, """{"code":"not_captured","retry_after":30}""")
                    "401" -> jsonResponse(req, 401, """{"code":"unauthorized"}""")
                    "429" -> jsonResponse(req, 429, """{"code":"rate_limited"}""", mapOf("Retry-After" to "120"))
                    "410" -> jsonResponse(req, 410, """{"code":"expired"}""")
                    "oversized" -> jsonResponse(req, 200, "x".repeat(70_000))
                    "timeout" -> throw SocketTimeoutException("read timed out")
                    "500" -> jsonResponse(req, 500, """{"code":"internal_error"}""")
                    "200" -> jsonResponse(req, 200, """{"url":"$sampleMaster","expires_at":1800039360,"expires_in":3600,"source":"client"}""")
                    else -> jsonResponse(req, 404, "{}")
                }
            })
            .build()

        // Host validation rejects http://localhost.evil.com
        val badHostClient = SubVodBackendClient(http, "http://localhost.evil.com:8080", "unit-secret", true, true, elapsedMs::get)
        assertFalse(badHostClient.isConfigured())

        val store = SubVodStore(database.subVodUrls(), wallMs::get, elapsedMs::get)
        val backend = SubVodBackendClient(http, "https://kickauth.tiborlaszlo.ovh", "unit-secret", true, false, elapsedMs::get)
        val repo = buildRepo(http, store, backend)

        // 404 with retry_after caches in memory only
        assertEquals(VodResolution.Miss(VodPlaybackFailure.NotCaptured(retryable = true)), repo.resolveSubOnlyVod(sampleV7))
        assertEquals(1, callCount.get())
        assertEquals(VodResolution.Miss(VodPlaybackFailure.NotCaptured(retryable = true)), repo.resolveSubOnlyVod(sampleV7))
        assertEquals(1, callCount.get())
        assertNull(database.subVodUrls().get(sampleV7))

        // Retry with bypassNegativeCache hits backend and persists to Room
        mode = "200"
        assertEquals(VodResolution.Hit(sampleMaster, "client", sampleV7), repo.resolveSubOnlyVod(sampleV7, bypassNegativeCache = true))
        assertEquals(2, callCount.get())

        // markExpired deletes from Room and prevents Room resurrection
        store.markExpired(sampleV7)
        assertNull(database.subVodUrls().get(sampleV7))
        assertEquals(VodResolution.Miss(VodPlaybackFailure.Expired), repo.resolveSubOnlyVod(sampleV7))
        assertEquals(2, callCount.get())

        // 401 pauses for 10m cooldown (not permanent process kill) and recovers after clock advances
        val otherV7 = "01a25227-be10-77b1-a91e-d0c117fd516a"
        mode = "401"
        assertEquals(VodResolution.Miss(VodPlaybackFailure.BackendUnavailable), repo.resolveSubOnlyVod(otherV7))
        assertTrue(backend.isPaused())
        elapsedMs.addAndGet(601_000L)
        assertFalse(backend.isPaused())

        // 429 honors Retry-After (120s)
        mode = "429"
        assertEquals(VodResolution.Miss(VodPlaybackFailure.BackendUnavailable), repo.resolveSubOnlyVod(otherV7))
        assertTrue(backend.isPaused())
        elapsedMs.addAndGet(121_000L)
        assertFalse(backend.isPaused())

        // Oversized (>64KB) response rejected cleanly
        mode = "oversized"
        assertEquals(VodResolution.Miss(VodPlaybackFailure.BackendUnavailable), repo.resolveSubOnlyVod(otherV7))

        // Timeouts do NOT trip breaker
        mode = "timeout"
        repeat(4) {
            assertEquals(VodResolution.Miss(VodPlaybackFailure.Offline), repo.resolveSubOnlyVod(otherV7))
        }
        assertFalse(backend.isPaused())

        // 3 consecutive 500s DO trip breaker
        mode = "500"
        repeat(3) {
            assertEquals(VodResolution.Miss(VodPlaybackFailure.BackendUnavailable), repo.resolveSubOnlyVod(otherV7))
        }
        assertTrue(backend.isPaused())
    }

    @Test
    fun refreshVodPlaybackUrl_andGetVodDownloadUrl_withVodId_resolveCanonicalV7() = runBlocking {
        val wallMs = AtomicLong(1_700_000_000_000L)
        val elapsedMs = AtomicLong(10_000L)
        val refreshedMaster = sampleMaster.replace("KGJIfPLtnSnW", "NEWREC123456")

        val http = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                if (req.url.encodedPath == "/v1/vod/$sampleV7") {
                    return@Interceptor jsonResponse(
                        req,
                        200,
                        """{"url":"$refreshedMaster","expires_at":1800039360,"expires_in":3600,"source":"webhook"}""",
                    )
                }
                jsonResponse(req, 200, """{"playback_url":{"vod":""}}""")
            })
            .build()

        val store = SubVodStore(database.subVodUrls(), wallMs::get, elapsedMs::get)
        store.putPositive(sampleV7, sampleMaster, 1800039360L, 3600L, "webhook")
        val backend = SubVodBackendClient(http, "http://127.0.0.1:8080", "unit-secret", true, true, elapsedMs::get)
        val repo = buildRepo(http, store, backend)

        val result = repo.refreshVodPlaybackUrl(
            vodId = sampleV7,
            videoId = "123456",
            videoUuid = null,
            channelLogin = "streamer",
            channelId = "123",
        )
        assertEquals(refreshedMaster, result)

        // getVodDownloadUrl passes vodId even when videoId is numeric and scans channel videos at most once
        val listCalls = AtomicInteger(0)
        val nonV7BackendCalls = AtomicInteger(0)
        val downloadHttp = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.contains("/videos") -> {
                        listCalls.incrementAndGet()
                        jsonResponse(req, 200, """[]""")
                    }
                    path == "/v1/vod/$sampleV7" ->
                        jsonResponse(req, 200, """{"url":"$refreshedMaster","expires_at":1800039360,"expires_in":3600,"source":"webhook"}""")
                    path.startsWith("/v1/vod/") -> {
                        nonV7BackendCalls.incrementAndGet()
                        jsonResponse(req, 400, """{"code":"invalid_id"}""")
                    }
                    else -> jsonResponse(req, 404, "{}")
                }
            })
            .build()
        val downloadBackend = SubVodBackendClient(downloadHttp, "http://127.0.0.1:8080", "unit-secret", true, true, elapsedMs::get)
        val downloadRepo = buildRepo(downloadHttp, store, downloadBackend)
        store.invalidate(sampleV7)
        val downloadUrl = downloadRepo.getVodDownloadUrl(
            videoId = "123456",
            channelLogin = "streamer",
            channelId = "123",
            vodId = sampleV7,
            videoUuid = sampleV4,
        )
        assertEquals(refreshedMaster, downloadUrl)
        assertTrue("Expected at most 1 channel-list scan in getVodDownloadUrl, got ${listCalls.get()}", listCalls.get() <= 1)

        // Legacy non-UUIDv7 resolved via channel fallback must never trigger a /v1/vod/<non-v7> request
        assertEquals(
            VodResolution.Miss(VodPlaybackFailure.Generic),
            downloadRepo.resolveSubOnlyVod(videoId = sampleV4, channelLogin = "streamer"),
        )
        assertEquals(0, nonV7BackendCalls.get())
    }

    @Test
    fun reportLiveStream_respectsOptInToggleAndDebouncesDeterministically() {
        val reports = AtomicInteger(0)
        val reportedLatch = CountDownLatch(1)
        val http = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                if (req.url.encodedPath == "/v1/vod/report") {
                    reports.incrementAndGet()
                    reportedLatch.countDown()
                    return@Interceptor jsonResponse(req, 202, """{"accepted":true}""")
                }
                jsonResponse(req, 404, "{}")
            })
            .build()

        val store = SubVodStore(database.subVodUrls(), System::currentTimeMillis) { 1_000L }
        val backend = SubVodBackendClient(http, "http://127.0.0.1:8080", "unit-secret", true, true) { 1_000L }
        val repo = buildRepo(http, store, backend)

        context.prefs().edit().putBoolean(AppConstants.COMMUNITY_VODS, false).commit()
        repo.reportLiveStreamForSubVod("streamer", "125354542", sampleV7)
        assertEquals(0, reports.get())

        // Default preference (key unset) enables live reporting and still debounces duplicates.
        context.prefs().edit().remove(AppConstants.COMMUNITY_VODS).commit()
        repo.reportLiveStreamForSubVod("streamer", "125354542", sampleV7)
        repo.reportLiveStreamForSubVod("streamer", "125354542", sampleV7)
        assertTrue(reportedLatch.await(2, TimeUnit.SECONDS))
        assertEquals(1, reports.get())
    }

    @Test
    fun singleFlightCancellation_doesNotCancelSiblingWaiter_andUrlValidationStrict() = runBlocking {
        assertTrue(SubVodBackendClient.isValidStreamKickMasterUrl(sampleMaster))
        assertFalse(SubVodBackendClient.isValidStreamKickMasterUrl("$sampleMaster?token=1"))
        assertFalse(SubVodBackendClient.isValidStreamKickMasterUrl(sampleMaster.replace("master.m3u8", "other.m3u8")))
        assertFalse(SubVodBackendClient.isValidStreamKickMasterUrl("https://stream.kick.com/evil/master.m3u8"))
        assertFalse(SubVodBackendClient.isValidStreamKickMasterUrl("https://user:pass@stream.kick.com/3c81249a5ce0/ivs/v1/196233775518/gF7htJHIPzP0/2026/12/16/18/55/KGJIfPLtnSnW/media/hls/master.m3u8"))

        val hits = AtomicInteger(0)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val http = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                if (req.url.encodedPath.startsWith("/v1/vod/")) {
                    hits.incrementAndGet()
                    entered.countDown()
                    release.await(2, TimeUnit.SECONDS)
                    return@Interceptor jsonResponse(
                        req,
                        200,
                        """{"url":"$sampleMaster","expires_at":1800039360,"expires_in":3600,"source":"webhook"}""",
                    )
                }
                jsonResponse(req, 404, "{}")
            })
            .build()

        val store = SubVodStore(database.subVodUrls(), System::currentTimeMillis) { 1_000L }
        val backend = SubVodBackendClient(http, "http://127.0.0.1:8080", "unit-secret", true, true) { 1_000L }
        val repo = buildRepo(http, store, backend)

        val callerA = async(Dispatchers.Default) { repo.resolveSubOnlyVod(sampleV7) }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val callerB = async(Dispatchers.Default) { repo.resolveSubOnlyVod(sampleV7) }
        delay(20)
        // Cancel callerA while lookup is in flight; callerB MUST still receive the result!
        callerA.cancel()
        release.countDown()
        assertEquals(VodResolution.Hit(sampleMaster, "webhook", sampleV7), callerB.await())
        assertEquals(1, hits.get())
    }

    @Test
    fun vodPlaybackRecovery_on404DoesNotReloadDeadOriginalUrlWhenRefreshReturnsNull_andFiresOnGiveUp() = runBlocking {
        val reloads = mutableListOf<String>()
        var giveUps = 0
        val recovery = VodPlaybackRecovery(
            scope = this,
            resolve = { null },
            reload = { reloads.add(it) },
            onGiveUp = { giveUps += 1 },
        )
        assertTrue(recovery.recover(sampleMaster, reopenOriginalOnFailure = false))
        delay(50)
        assertTrue(reloads.isEmpty())
        assertEquals(1, giveUps)
        assertFalse(recovery.recovering)

        // Also verify onGiveUp fires when recover(reopenOriginalOnFailure = false) piggybacks on an in-flight onResume prefetch
        val gate = CompletableDeferred<String?>()
        val staleUrl = "$sampleMaster?init=eyJhbGciOiJub25lIn0.eyJleHAiOjF9.sig"
        val reloads2 = mutableListOf<String>()
        var giveUps2 = 0
        val recovery2 = VodPlaybackRecovery(
            scope = this,
            resolve = { gate.await() },
            reload = { reloads2.add(it) },
            onGiveUp = { giveUps2 += 1 },
        )
        recovery2.onResume(staleUrl)
        delay(20)
        assertTrue(recovery2.recover(staleUrl, reopenOriginalOnFailure = false))
        gate.complete(null)
        delay(50)
        assertTrue(reloads2.isEmpty())
        assertEquals(1, giveUps2)
        assertFalse(recovery2.recovering)
    }

    @Test
    fun singleFlightFastPathCleanup_oversizedErrorStatusHandling_redirectBlocked_andStoreTtlClamped() = runBlocking {
        val wallMs = AtomicLong(1_700_000_000_000L)
        val elapsedMs = AtomicLong(10_000L)
        val hugeHtml = "<html>" + "x".repeat(80_000) + "</html>"
        var mode = "401_huge"
        val callCount = AtomicInteger(0)

        val http = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                callCount.incrementAndGet()
                when (mode) {
                    "401_huge" -> jsonResponse(req, 401, hugeHtml)
                    "429_huge" -> jsonResponse(req, 429, hugeHtml, mapOf("Retry-After" to "90"))
                    "502_huge" -> jsonResponse(req, 502, hugeHtml)
                    "302" -> jsonResponse(req, 302, "", mapOf("Location" to "https://evil.example/steal"))
                    "200" -> jsonResponse(
                        req,
                        200,
                        """{"url":"$sampleMaster","expires_at":1800039360,"expires_in":999999999999999,"source":"webhook"}""",
                    )
                    else -> jsonResponse(req, 404, hugeHtml)
                }
            })
            .build()

        val store = SubVodStore(database.subVodUrls(), wallMs::get, elapsedMs::get)
        val backend = SubVodBackendClient(http, "https://kickauth.tiborlaszlo.ovh", "unit-secret", true, false, elapsedMs::get)
        val repo = buildRepo(http, store, backend)

        // 401 with >64KB body still triggers 10m cooldown
        assertEquals(VodResolution.Miss(VodPlaybackFailure.BackendUnavailable), repo.resolveSubOnlyVod(sampleV7))
        assertTrue(backend.isPaused())
        assertEquals(0, repo.inFlightSubVodLookupCount())

        // Fast-path return while paused must NOT leak a stale Deferred in inFlightSubVodLookups
        assertEquals(VodResolution.Miss(VodPlaybackFailure.BackendUnavailable), repo.resolveSubOnlyVod(sampleV7))
        assertEquals(0, repo.inFlightSubVodLookupCount())

        // After cooldown expires, 429 with >64KB body still honors Retry-After
        elapsedMs.addAndGet(601_000L)
        mode = "429_huge"
        assertEquals(VodResolution.Miss(VodPlaybackFailure.BackendUnavailable), repo.resolveSubOnlyVod(sampleV7))
        assertTrue(backend.isPaused())
        assertEquals(0, repo.inFlightSubVodLookupCount())

        // After 429 expires, 302 redirect is NOT followed and returns Unavailable
        elapsedMs.addAndGet(91_000L)
        mode = "302"
        val callsBeforeRedirect = callCount.get()
        assertEquals(VodResolution.Miss(VodPlaybackFailure.BackendUnavailable), repo.resolveSubOnlyVod(sampleV7))
        assertEquals(callsBeforeRedirect + 1, callCount.get())

        // 3 consecutive 502s with >64KB HTML bodies trip the circuit breaker
        mode = "502_huge"
        repeat(3) {
            assertEquals(VodResolution.Miss(VodPlaybackFailure.BackendUnavailable), repo.resolveSubOnlyVod(sampleV7))
        }
        assertTrue(backend.isPaused())

        // Unpause (5m breaker pause) and verify 200 with huge expires_in is clamped safely without Long overflow
        elapsedMs.addAndGet(301_000L)
        mode = "200"
        assertEquals(VodResolution.Hit(sampleMaster, "webhook", sampleV7), repo.resolveSubOnlyVod(sampleV7))
        val saved = database.subVodUrls().get(sampleV7)
        assertNotNull(saved)
        assertTrue(saved!!.expiresInSec <= 31L * 86_400L)
        assertTrue(saved.localExpiresAtMs > wallMs.get())
        assertEquals(0, repo.inFlightSubVodLookupCount())
    }

    @Test
    fun listingMatchesOnlyPresentIdentifiersAndIncludesLegacyRecords() {
        val target = Video(id = "123", uuid = "legacy", videoRecordId = "456", vodId = sampleV7)
        val videos = listOf(Video(id = "other", slug = ""), target)
        assertNull(videos.findVod(null))
        assertNull(videos.findVod(" ", "", ""))
        assertNull(videos.findVod(null, videoUuid = "unknown"))
        assertEquals(target, videos.findVod("456"))
        assertEquals(target, videos.findVod(null, videoUuid = "legacy"))
        assertEquals(target, videos.findVod(null, vodId = sampleV7))
    }

    @Test
    fun mainViewModel_loadVideo_deepLinkSubVodHitAndMiss() = runBlocking {
        val wallMs = AtomicLong(1_700_000_000_000L)
        val elapsedMs = AtomicLong(10_000L)
        var backendMode = "200"

        val http = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.startsWith("/v1/vod/") && backendMode == "200" ->
                        jsonResponse(req, 200, """{"url":"$sampleMaster","expires_at":1800039360,"expires_in":3600,"source":"webhook"}""")
                    path.startsWith("/v1/vod/") ->
                        jsonResponse(req, 404, """{"code":"not_captured"}""")
                    else -> jsonResponse(req, 404, "{}")
                }
            })
            .build()

        val store = SubVodStore(database.subVodUrls(), wallMs::get, elapsedMs::get)
        val backend = SubVodBackendClient(http, "http://127.0.0.1:8080", "unit-secret", true, true, elapsedMs::get)
        val auth = AuthRepository(null, null, executor, http, json)
        val repo = buildRepo(http, store, backend)
        val publicApi = KickPublicApiRepository(null, null, executor, http, json)
        val playerRepo = PlayerRepository(context, null, null, executor, http, json, repo, database.recentEmotes(), database.videoPositions())
        val vm = MainViewModel(
            context,
            publicApi,
            repo,
            playerRepo,
            OfflineRepository(database.videos(), database.localFollowsChannel(), database.bookmarks()),
            auth,
            http,
            json,
            dagger.Lazy { error("Unused FCM") },
            KickAccountMutedUsersStore(repo),
        )
        val vmStore = ViewModelStore().apply { put("main", vm) }
        try {
            vm.loadVideo(videoId = sampleV7, offset = 42L, channelLogin = null)
            withTimeout(3_000L) {
                while (vm.video.value == null) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(10)
                }
            }
            val (video, offset) = vm.video.value!!
            assertNotNull(video)
            assertEquals(sampleMaster, video!!.url)
            assertEquals(sampleV7, video.vodId)
            assertEquals(42L, offset)
            assertNull(vm.videoLoadFailed.value)

            // Miss maps NotCaptured to R.string.sub_vod_unavailable
            vm.video.value = null
            backendMode = "404"
            val otherV7 = "01a25227-be10-77b1-a91e-d0c117fd516a"
            vm.loadVideo(videoId = otherV7, offset = null, channelLogin = null)
            withTimeout(3_000L) {
                while (vm.videoLoadFailed.value == null) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(10)
                }
            }
            assertNull(vm.video.value)
            assertEquals(R.string.sub_vod_unavailable, vm.videoLoadFailed.value)

            // Cancelling an in-flight loadVideo by starting a new one must NOT emit spurious videoLoadFailed
            val slowEntered = CountDownLatch(1)
            val releaseSlow = CountDownLatch(1)
            val slowV7 = "01a28036-1e00-7d63-b709-3c65282234b1"
            val fastV7 = "01a28036-1e00-7d63-b709-3c65282234b2"
            val cancelHttp = OkHttpClient.Builder()
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    val path = req.url.encodedPath
                    when {
                        path.endsWith("/$slowV7") -> {
                            slowEntered.countDown()
                            releaseSlow.await(2, TimeUnit.SECONDS)
                            jsonResponse(req, 404, """{"code":"not_captured"}""")
                        }
                        path.endsWith("/$fastV7") ->
                            jsonResponse(req, 200, """{"url":"$sampleMaster","expires_at":1800039360,"expires_in":3600,"source":"webhook"}""")
                        else -> jsonResponse(req, 404, "{}")
                    }
                })
                .build()
            val cancelBackend = SubVodBackendClient(cancelHttp, "http://127.0.0.1:8080", "unit-secret", true, true, elapsedMs::get)
            val cancelRepo = buildRepo(cancelHttp, store, cancelBackend)
            val cancelPlayerRepo = PlayerRepository(context, null, null, executor, cancelHttp, json, cancelRepo, database.recentEmotes(), database.videoPositions())
            val cancelVm = MainViewModel(
                context,
                KickPublicApiRepository(null, null, executor, cancelHttp, json),
                cancelRepo,
                cancelPlayerRepo,
                OfflineRepository(database.videos(), database.localFollowsChannel(), database.bookmarks()),
                AuthRepository(null, null, executor, cancelHttp, json),
                cancelHttp,
                json,
                dagger.Lazy { error("Unused FCM") },
                KickAccountMutedUsersStore(cancelRepo),
            )
            val cancelStore = ViewModelStore().apply { put("cancel", cancelVm) }
            try {
                cancelVm.loadVideo(videoId = slowV7, offset = 1L, channelLogin = null)
                withTimeout(3_000L) {
                    while (!slowEntered.await(10, TimeUnit.MILLISECONDS)) {
                        shadowOf(Looper.getMainLooper()).idle()
                    }
                }
                cancelVm.loadVideo(videoId = fastV7, offset = 2L, channelLogin = null)
                shadowOf(Looper.getMainLooper()).idle()
                releaseSlow.countDown()
                withTimeout(3_000L) {
                    while (cancelVm.video.value == null) {
                        shadowOf(Looper.getMainLooper()).idle()
                        delay(10)
                    }
                }
                delay(50)
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(fastV7, cancelVm.video.value?.first?.vodId)
                assertNull("Cancelled job must not flash videoLoadFailed", cancelVm.videoLoadFailed.value)
            } finally {
                cancelStore.clear()
                shadowOf(Looper.getMainLooper()).idle()
            }
        } finally {
            vmStore.clear()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun playerViewModel_loadVideo_publicFastPathZeroBackendCalls_subOnlySingleListScan_andRetryBypassesNegativeCache() = runBlocking {
        val wallMs = AtomicLong(1_700_000_000_000L)
        val elapsedMs = AtomicLong(10_000L)
        val backendCalls = AtomicInteger(0)
        val channelVideoListCalls = AtomicInteger(0)
        var directPlaybackUrl: String? = "https://stream.kick.com/public/master.m3u8"
        var backendMode = "404_retry"

        val http = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                when {
                    path.endsWith("/playback") -> {
                        val url = directPlaybackUrl
                        if (url != null) {
                            jsonResponse(req, 200, """{"playback_url":{"vod":"$url"}}""")
                        } else {
                            jsonResponse(req, 403, """{"error":"sub_only"}""")
                        }
                    }
                    path.contains("/videos") -> {
                        channelVideoListCalls.incrementAndGet()
                        jsonResponse(req, 200, """[]""")
                    }
                    path.startsWith("/v1/vod/") -> {
                        backendCalls.incrementAndGet()
                        if (backendMode == "200") {
                            jsonResponse(req, 200, """{"url":"$sampleMaster","expires_at":1800039360,"expires_in":3600,"source":"webhook"}""")
                        } else {
                            jsonResponse(req, 404, """{"code":"not_captured","retry_after":30}""")
                        }
                    }
                    else -> jsonResponse(req, 404, "{}")
                }
            })
            .build()

        val store = SubVodStore(database.subVodUrls(), wallMs::get, elapsedMs::get)
        val backend = SubVodBackendClient(http, "http://127.0.0.1:8080", "unit-secret", true, true, elapsedMs::get)
        val repo = buildRepo(http, store, backend)
        val publicApi = KickPublicApiRepository(null, null, executor, http, json)
        val playerRepo = PlayerRepository(context, null, null, executor, http, json, repo, database.recentEmotes(), database.videoPositions())
        val localFollows = LocalFollowChannelRepository(database.localFollowsChannel(), database)
        val notifUsersRepo = NotificationUsersRepository(
            context = context,
            notificationUsersDao = database.notificationsDao(),
            kickRepository = repo,
            fcmSyncManager = dagger.Lazy { error("Unused FCM") },
        )
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val vm = PlayerViewModel(
            kickPublicApiRepository = publicApi,
            kickRepository = repo,
            localFollowsChannel = localFollows,
            shownNotificationsRepository = ShownNotificationsRepository(
                context = context,
                shownNotificationsDao = database.shownNotificationsDao(),
                kickRepository = repo,
                kickPublicApiRepository = publicApi,
                notificationUsersRepository = notifUsersRepo,
                localFollowChannelRepository = localFollows,
            ),
            notificationUsersRepository = notifUsersRepo,
            playerRepository = playerRepo,
            bookmarksRepository = BookmarksRepository(database.bookmarks(), database.videos()),
            offlineRepository = OfflineRepository(database.videos(), database.localFollowsChannel(), database.bookmarks()),
            positionWriter = PlaybackPositionWriter(testScope),
            followActions = KickFollowActions(context, localFollows, repo, testScope, notifUsersRepo),
        )
        val vmStore = ViewModelStore().apply { put("player", vm) }
        try {
            // 1. Public VOD with canonical vodId: 0 backend calls
            vm.loadVideo(
                networkLibrary = null,
                kickWebHeaders = emptyMap(),
                videoId = "123",
                videoSource = AppConstants.KICK,
                channelId = "42",
                channelLogin = null,
                playerType = null,
                supportedCodecs = null,
                enableIntegrity = false,
                vodId = sampleV7,
            )
            withTimeout(3_000L) {
                while (vm.videoResult.value == null) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(10)
                }
            }
            assertEquals("https://stream.kick.com/public/master.m3u8", vm.videoResult.value)
            assertEquals(0, backendCalls.get())
            assertEquals(0, channelVideoListCalls.get())

            // 2. Sub-only VOD: direct playback 403 -> parallel lookup + at most 1 channel-video scan -> NotCaptured(retryable=true)
            vm.videoResult.value = null
            directPlaybackUrl = null
            backendMode = "404_retry"
            vm.loadVideo(
                networkLibrary = null,
                kickWebHeaders = emptyMap(),
                videoId = "123",
                videoSource = AppConstants.KICK,
                channelId = "42",
                channelLogin = "streamer",
                playerType = null,
                supportedCodecs = null,
                enableIntegrity = false,
                vodId = sampleV7,
            )
            withTimeout(3_000L) {
                while (vm.vodPlaybackFailure.value == null) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(10)
                }
            }
            assertEquals(VodPlaybackFailure.NotCaptured(retryable = true), vm.vodPlaybackFailure.value)
            assertEquals(1, backendCalls.get())
            assertTrue("Expected at most 1 channel video list scan, got ${channelVideoListCalls.get()}", channelVideoListCalls.get() <= 1)

            // 3. Retry with bypassNegativeCache = true recovers cleanly once backend captures
            backendMode = "200"
            vm.loadVideo(
                networkLibrary = null,
                kickWebHeaders = emptyMap(),
                videoId = "123",
                videoSource = AppConstants.KICK,
                channelId = "42",
                channelLogin = "streamer",
                playerType = null,
                supportedCodecs = null,
                enableIntegrity = false,
                vodId = sampleV7,
                bypassNegativeCache = true,
            )
            withTimeout(3_000L) {
                while (vm.videoResult.value == null) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(10)
                }
            }
            assertEquals(sampleMaster, vm.videoResult.value)
            assertNull(vm.vodPlaybackFailure.value)
            assertEquals(2, backendCalls.get())
        } finally {
            vmStore.clear()
            testScope.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun lookupRejectsInvalidPathAndIncognitoBlocksLiveReport() = runBlocking {
        val vodNetworkCalls = AtomicInteger(0)
        val http = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                if (req.url.encodedPath.startsWith("/v1/vod/")) vodNetworkCalls.incrementAndGet()
                jsonResponse(req, 200, "{}")
            })
            .build()
        val backend = SubVodBackendClient(http, "http://127.0.0.1:8080", "unit-secret", true, true) { 1_000L }
        assertEquals(SubVodBackendClient.LookupResult.Invalid, backend.lookup("../stats"))
        assertEquals(SubVodBackendClient.LookupResult.Invalid, backend.lookup(sampleV4))
        assertEquals(0, vodNetworkCalls.get())

        val repo = buildRepo(http, SubVodStore(database.subVodUrls()), backend)
        enableCommunityVods()
        com.xtrakick.app.util.IncognitoMode.setUntil(context, com.xtrakick.app.util.IncognitoMode.MANUAL)
        try {
            repo.reportLiveStreamForSubVod("streamer", "12345", sampleV7)
            delay(100)
            assertEquals(0, vodNetworkCalls.get())
        } finally {
            com.xtrakick.app.util.IncognitoMode.setUntil(context, 0L)
        }
    }

    @Test
    fun findVodMatchesCaseInsensitiveUuids() {
        val upperV7 = sampleV7.uppercase(java.util.Locale.ROOT)
        val listed = listOf(
            com.xtrakick.app.model.ui.Video(
                id = "123",
                vodId = sampleV7,
                uuid = sampleV4,
                channelLogin = "streamer",
            )
        )
        assertEquals("123", listed.findVod(videoId = upperV7)?.id)
        assertEquals("123", listed.findVod(videoId = "other", vodId = upperV7)?.id)
        assertEquals("123", listed.findVod(videoId = "other", videoUuid = sampleV4.uppercase(java.util.Locale.ROOT))?.id)
    }
}
