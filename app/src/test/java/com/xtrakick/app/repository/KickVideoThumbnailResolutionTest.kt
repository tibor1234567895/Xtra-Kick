package com.xtrakick.app.repository

import android.webkit.CookieManager
import androidx.room.Room
import com.xtrakick.app.db.AppDatabase
import com.xtrakick.app.model.VideoPosition
import com.xtrakick.app.model.kick.KickChannelLivestream
import com.xtrakick.app.model.kick.KickChannelResponse
import com.xtrakick.app.model.kick.KickThumbnail
import com.xtrakick.app.model.ui.Video
import com.xtrakick.app.util.IncognitoMode
import com.xtrakick.app.util.KickApiHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

@Config(application = android.app.Application::class)
@RunWith(RobolectricTestRunner::class)
class KickVideoThumbnailResolutionTest {

    private val context = RuntimeEnvironment.getApplication()
    private val json = Json { ignoreUnknownKeys = true }
    private val executor = Executors.newSingleThreadExecutor()
    private val requests = CopyOnWriteArrayList<Request>()
    private var failWebVideos = false
    private var startTimeOverride: String? = null
    private var useExplicitWebDurationSeconds = false
    private val legacyLinkUuid = "2eb55251-7580-4b84-9c2d-3b810eebc461"
    private val arrayBroadcastUuid = "5130e6b9-7ab4-45f3-a983-62d59199fc28"
    private var livePlaybackId = 111
    private var modernPlaybackOnly = false
    private var playbackStatus = 200
    private var pauseDuringRequest = false

    private val v2Page1Body = """
        [
          {
            "id": 140270814,
            "channel_id": 668,
            "created_at": "2026-11-25 22:19:58",
            "start_time": "2026-11-25 22:19:55",
            "session_title": "Mega Day Stream",
            "is_live": false,
            "duration": 41017000,
            "source": "https://stream.kick.com/3c81249a5ce0/ivs/v1/196233775518/DsuAwCgUc9Bh/2026/11/25/22/19/grz1HiLuGURr/media/hls/master.m3u8",
            "thumbnail": {
              "src": "https://web.kick.com/api/v1/channels/668/thumbnail.jpeg?height=720"
            },
            "video": { "id": 140853209, "uuid": "6060da49-216a-4828-ac41-62d307ce8825" }
          },
          {
            "id": 140060512,
            "channel_id": 668,
            "created_at": "2026-11-24 20:50:34",
            "start_time": "2026-11-24 20:50:31",
            "session_title": "Live Now Recording",
            "is_live": true,
            "duration": 1200000,
            "source": "https://stream.kick.com/3c81249a5ce0/ivs/v1/196233775518/DsuAwCgUc9Bh/2026/11/24/20/50/liveRec/media/hls/master.m3u8",
            "thumbnail": {
              "src": "https://web.kick.com/api/v1/channels/668/thumbnail.jpeg?height=720"
            }
          }
        ]
    """.trimIndent()

    private val webVideosBody = """
        {
          "data": [
            {
              "id": "01a214cb-42f8-75cd-b00f-f083ea893dfd",
              "is_live": false,
              "start_time": "2026-11-25T22:19:55Z",
              "duration": 41017,
              "title": "Mega Day Stream",
              "thumbnail": {
                "frame_ms": 20508500,
                "src": "https://web.kick.com/api/v1/videos/01a214cb-42f8-75cd-b00f-f083ea893dfd/thumbnails/20508500.jpeg?cwt=signed1"
              }
            },
            {
              "id": "01a20f53-0dd8-717a-9448-de51354741b0",
              "is_live": true,
              "start_time": "2026-11-24T20:50:31Z",
              "duration": 1200,
              "title": "Live Now Recording",
              "thumbnail": {
                "src": "https://web.kick.com/api/v1/channels/668/thumbnail.jpeg"
              }
            }
          ]
        }
    """.trimIndent()

    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        requests += request
        val isWebVideos = request.url.host == "web.kick.com" && request.url.encodedPath == "/api/v1/channels/668/videos"
        val (status, body) = when {
            request.url.encodedPath.endsWith("/playback-url") || request.url.encodedPath == "/current-viewers" -> {
                if (pauseDuringRequest) IncognitoMode.storage(context).edit().putLong(IncognitoMode.KEY, IncognitoMode.MANUAL).apply()
                playbackStatus to """{"playback_url":"https://stream.kick.com/authenticated/master.m3u8"}"""
            }
            request.url.host == "stream.kick.com" && request.url.encodedPath.endsWith("/master.m3u8") -> 200 to
                "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000000,RESOLUTION=1280x720\nmedia.m3u8\n"
            request.url.host == "stream.kick.com" && request.url.encodedPath.endsWith("/media.m3u8") -> 200 to
                "#EXTM3U\n#EXT-X-TARGETDURATION:13\n#EXTINF:10.5,\none.ts\n#EXTINF:12.25,\ntwo.ts\n#EXT-X-ENDLIST\n"
            request.url.encodedPath == "/api/v2/channels/xqc" -> 200 to """
                {"id":668,"user_id":669,"slug":"xqc","livestream":{
                  "id":$livePlaybackId,"created_at":"2026-11-25 22:19:55",
                  "session_title":"Current broadcast","category":{"id":16,"name":"Just Chatting"}}}
            """.trimIndent()
            request.url.encodedPath == "/api/v2/channels/xqc/livestream" -> 200 to """
                {"data":{"id":$livePlaybackId,"created_at":"2026-11-25 22:19:55",
                         "playback_url":"https://stream.kick.com/$livePlaybackId/master.m3u8"}}
            """.trimIndent()
            request.url.encodedPath == "/api/v2/channels/xqc/info" -> 200 to """
                {"id":668,"slug":"xqc","livestream":{
                  "id":140060512,"vod_id":"01a20f53-0dd8-717a-9448-de51354741b0"}}
            """.trimIndent()
            request.url.encodedPath == "/api/v2/channels/xqc/videos" && modernPlaybackOnly -> 200 to
                v2Page1Body.replace(Regex(""""source": "[^"]+""""), """"source": """"")
            request.url.encodedPath == "/api/v2/channels/xqc/videos" -> 200 to
                (startTimeOverride?.let { v2Page1Body.replace("2026-11-25 22:19:55", it) } ?: v2Page1Body)
            isWebVideos && failWebVideos -> 503 to """{"error":"unavailable"}"""
            isWebVideos -> 200 to if (useExplicitWebDurationSeconds) {
                webVideosBody.replace("\"duration\":", "\"duration_seconds\":")
            } else {
                webVideosBody
            }
            request.url.encodedPath == "/api/v1/stream/01a214cb-42f8-75cd-b00f-f083ea893dfd/playback" -> {
                assertEquals("POST", request.method)
                val payload = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                assertTrue(payload.contains("video_player"))
                assertTrue(payload.contains("non_personalised_ads"))
                playbackStatus to if (playbackStatus == 200) """
                    {"playback_url":{"vod":"https://stream.kick.com/recording/master.m3u8?token=test"},
                     "video_session":{"creator_id":"668"}}
                """.trimIndent() else """{"data":{"type":"Forbidden"}}"""
            }
            request.url.encodedPath == "/api/v1/stream/01a20000-0000-7000-8000-000000000001/playback" -> 200 to """
                {"playback_url":{"vod":"https://stream.kick.com/older/master.m3u8?token=old"},
                 "video_session":{"creator_id":"668"}}
            """.trimIndent()
            request.url.host == "web.kick.com" &&
                request.url.encodedPath == "/api/v1/channels/668/videos/01a20000-0000-7000-8000-000000000001" -> 200 to """
                {
                  "data": {
                    "id": "01a20000-0000-7000-8000-000000000001",
                    "is_live": false,
                    "start_time": "2026-10-01T12:00:00Z",
                    "duration": 3600,
                    "title": "Older Broadcast",
                    "channel": { "id": 668, "slug": "xqc", "username": "xQc" }
                  }
                }
            """.trimIndent()
            modernPlaybackOnly -> 404 to "{}"
            request.url.host == "web.kick.com" &&
                request.url.encodedPath == "/api/v1/channels/668/videos/6060da49-216a-4828-ac41-62d307ce8825" -> 200 to """
                {
                  "data": {
                    "videos": [{
                      "id": 140853209,
                      "uuid": "6060da49-216a-4828-ac41-62d307ce8825",
                      "livestream": {
                        "id": 140270814,
                        "session_title": "Mega Day Stream",
                        "duration": 41017000
                      },
                      "title": "Mega Day Stream",
                      "recording_url": "https://stream.kick.com/vod/master.m3u8"
                    }]
                  }
                }
            """.trimIndent()
            request.url.host == "web.kick.com" &&
                request.url.encodedPath == "/api/v1/channels/668/videos/$legacyLinkUuid" -> 200 to """
                {"id":140853210,"uuid":"$legacyLinkUuid","recording_url":"https://stream.kick.com/vod/master.m3u8"}
            """.trimIndent()
            request.url.host == "web.kick.com" &&
                request.url.encodedPath == "/api/v1/channels/668/videos/$arrayBroadcastUuid" -> 200 to """
                {"data":{"videos":[
                    {"id":140853211,"uuid":"$arrayBroadcastUuid","source":"https://stream.kick.com/vod/master.m3u8"},
                    {"livestream_id":999,"uuid":"$legacyLinkUuid","source":"https://stream.kick.com/other/master.m3u8"},
                    {"livestream_id":140270815,"video_id":140853211,"title":"Broadcast metadata"}
                ]}}
            """.trimIndent()
            else -> 404 to "{}"
        }
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(status)
            .message("fixture")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()
    }.build()

    private val repository = KickRepository(
        context,
        client,
        null,
        executor,
        json,
        AuthRepository(null, null, executor, client, json),
        KickOfficialApiClient(context, client, json),
    )

    @After
    fun tearDown() {
        repository.cancelBackgroundScopesForTests()
        executor.shutdownNow()
    }

    @Test
    fun enrichesStaticChannelVodThumbnailsFromWebVideosAndPreservesLiveVodThumbnail() = runBlocking {
        val page = repository.getChannelVideosPage("xqc", limit = 20)!!
        val finished = page.videos.single { it.id == "140270814" }
        val live = page.videos.single { it.id == "140060512" }
        assertFalse(finished.isLive)
        assertTrue(live.isLive)

        assertEquals(
            "https://web.kick.com/api/v1/videos/01a214cb-42f8-75cd-b00f-f083ea893dfd/thumbnails/20508500.jpeg?cwt=signed1",
            finished.thumbnailUrl,
        )
        assertNull(finished.vodId)
        assertEquals("https://web.kick.com/api/v1/channels/668/thumbnail.jpeg?height=720", live.thumbnailUrl)

        // Second page request reuses cached web.kick.com thumbnails.
        repository.getChannelVideosPage("xqc", limit = 20, cursor = "next-page")
        assertEquals(
            1,
            requests.count { it.url.host == "web.kick.com" && it.url.encodedPath == "/api/v1/channels/668/videos" },
        )
    }

    @Test
    fun matchesNearbyStartTimeUsingWebDurationInSeconds() = runBlocking {
        startTimeOverride = "2026-11-25 22:19:58"

        val video = repository.getChannelVideosPage("xqc")!!.videos.single { it.id == "140270814" }

        assertTrue(video.thumbnailUrl.orEmpty().startsWith("https://web.kick.com/api/v1/videos/"))
        assertEquals("41017", video.duration)
        assertNull(video.vodId)
    }

    @Test
    fun repeatedTitleAndDurationCannotMatchAnOlderBroadcast() = runBlocking {
        startTimeOverride = "2026-10-25 22:19:55"
        useExplicitWebDurationSeconds = true

        val video = repository.getChannelVideosPage("xqc")!!.videos.single { it.id == "140270814" }

        assertTrue(video.thumbnailUrl.orEmpty().endsWith("/media/thumbnails/thumb1.jpg"))
        assertNull(video.vodId)
    }

    @Test
    fun liveRewindSkipsWebThumbnailsWithoutAffectingTheVideoList() = runBlocking {
        val rewind = repository.getLiveVodInfo("xqc", "140060512")
        assertTrue(rewind?.url.orEmpty().endsWith("/liveRec/media/hls/master.m3u8"))
        assertFalse(requests.any { it.url.host == "web.kick.com" })

        val video = repository.getChannelVideosPage("xqc", limit = 5)!!.videos.single { it.id == "140270814" }
        assertTrue(
            "thumbnail=${video.thumbnailUrl}, requests=${requests.map { it.url.encodedPath }}",
            video.thumbnailUrl.orEmpty().startsWith("https://web.kick.com/api/v1/videos/"),
        )
    }

    @Test
    fun liveRewindRequiresTheCurrentBroadcastAndCanMatchRecordingStartWithoutAnId() = runBlocking {
        assertNull(repository.getLiveVodInfo("xqc", "999999", "2026-11-24T20:50:31Z"))
        assertNull(repository.getLiveVodInfo("xqc", startedAt = "2026-11-25T22:19:55Z"))

        val matched = repository.getLiveVodInfo("xqc", startedAt = "2026-11-24T20:50:31Z")
        assertEquals("140060512", matched?.livestreamId)
        assertTrue(matched?.url.orEmpty().endsWith("/liveRec/media/hls/master.m3u8"))

        // Cross-endpoint timestamps can jitter by a few hundred ms; under one second matches.
        val jittered = repository.getLiveVodInfo("xqc", startedAt = "2026-11-24T20:50:31.400Z")
        assertEquals("140060512", jittered?.livestreamId)

        // A startedAt beyond the one-second window is a different broadcast, not the live one.
        assertNull(repository.getLiveVodInfo("xqc", startedAt = "2026-11-24T20:50:32.500Z"))

        // Before stream metadata populates, the channel's single live recording is the broadcast.
        val noMetadata = repository.getLiveVodInfo("xqc")
        assertEquals("140060512", noMetadata?.livestreamId)
    }

    @Test
    fun pauseRejectsInFlightAuthenticatedResponseAndSeparatesPlaybackCaches() = runBlocking {
        CookieManager.getInstance().setCookie("https://kick.com", "session_token=123|test; Path=/")
        assertTrue(repository.resolveLivePlayback("xqc")!!.url.contains("/authenticated/"))
        IncognitoMode.storage(context).edit().putLong(IncognitoMode.KEY, IncognitoMode.MANUAL).apply()
        assertTrue(repository.resolveLivePlayback("xqc")!!.url.contains("/111/"))
        assertNull(repository.pingCurrentViewers("111"))
        assertFalse(requests.any { it.url.encodedPath == "/current-viewers" })
        IncognitoMode.storage(context).edit().remove(IncognitoMode.KEY).apply()
        pauseDuringRequest = true
        assertTrue(repository.resolveLivePlayback("xqc", forceRefresh = true)!!.url.contains("/111/"))
        assertEquals(2, requests.count { it.url.encodedPath.endsWith("/playback-url") })
        IncognitoMode.storage(context).edit().remove(IncognitoMode.KEY).apply()
        assertTrue(repository.resolveLivePlayback("xqc")!!.url.contains("/authenticated/"))
    }

    @Test
    fun pauseDuringFailedHeartbeatPreventsRetry() = runBlocking {
        CookieManager.getInstance().setCookie("https://kick.com", "session_token=123|test; Path=/")
        pauseDuringRequest = true
        playbackStatus = 503
        assertNull(repository.pingCurrentViewers("111"))
        assertEquals(1, requests.count { it.url.encodedPath == "/current-viewers" })
    }

    @Test
    fun selectedBroadcastDoesNotReuseAnotherBroadcastsCachedPlaybackUrl() = runBlocking {
        val first = repository.resolveLivePlayback("xqc")
        assertEquals("111", first?.livestreamId)
        assertTrue(first?.url.orEmpty().contains("/111/"))

        livePlaybackId = 222
        val second = repository.resolveLivePlayback("xqc", expectedLivestreamId = "222")
        assertEquals("222", second?.livestreamId)
        assertTrue(second?.url.orEmpty().contains("/222/"))
        assertEquals(second, repository.resolveLivePlayback("xqc", expectedLivestreamId = "222"))
    }

    @Test
    fun fallsBackToIvsVodThumbnailWhenWebVideosEndpointFails() = runBlocking {
        failWebVideos = true
        val page = repository.getChannelVideosPage("xqc", limit = 20)!!
        val finished = page.videos.single { it.id == "140270814" }

        assertEquals(
            "https://stream.kick.com/3c81249a5ce0/ivs/v1/196233775518/DsuAwCgUc9Bh/2026/11/25/22/19/grz1HiLuGURr/media/thumbnails/thumb1.jpg",
            finished.thumbnailUrl,
        )
    }

    @Test
    fun toStreamFallsBackToWebChannelThumbnailWhenV2ThumbnailIsNullOrBlockedStreamHost() {
        val channelNullThumb = KickChannelResponse(
            id = 26869410L,
            userId = 27894320L,
            slug = "absi",
            livestream = KickChannelLivestream(id = 140395815L, thumbnail = null),
        )
        val channelBlockedThumb = KickChannelResponse(
            id = 11853347L,
            slug = "maherco",
            livestream = KickChannelLivestream(
                id = 140490776L,
                thumbnail = KickThumbnail(url = "https://stream.kick.com/thumbnails/livestream/140490776/thumb0/video_thumbnail/thumb0.jpg"),
            ),
        )
        val offlineChannel = KickChannelResponse(
            id = 668L,
            slug = "xqc",
            livestream = null,
        )

        assertEquals(
            "https://web.kick.com/api/v1/channels/26869410/thumbnail.jpeg?height=720",
            repository.toStream(channelNullThumb).thumbnailUrl,
        )
        assertEquals(
            "https://web.kick.com/api/v1/channels/11853347/thumbnail.jpeg?height=720",
            repository.toStream(channelBlockedThumb).thumbnailUrl,
        )
        assertNull(repository.toStream(offlineChannel).thumbnailUrl)
    }

    @Test
    fun helperDetectsStaticChannelThumbnailsAndDropsDeadDefaultThumbnail() {
        assertTrue(KickApiHelper.isStaticKickChannelThumbnailUrl("https://web.kick.com/api/v1/channels/668/thumbnail.jpeg?height=720"))
        assertTrue(KickApiHelper.isStaticKickChannelThumbnailUrl("https://web.kick.com/api/v1/channels/668/thumbnail.jpeg"))
        assertFalse(KickApiHelper.isStaticKickChannelThumbnailUrl("https://web.kick.com/api/v1/videos/01a2/thumbnails/20508500.jpeg?cwt=abc"))

        assertNull(KickApiHelper.getTemplateUrl(null, "video"))
        assertNull(KickApiHelper.getTemplateUrl("", "game"))
        assertNull(KickApiHelper.getTemplateUrl("https://files.kick.com/images/default-thumbnail.png", "video"))

        assertEquals(
            "https://stream.kick.com/3c81249a5ce0/ivs/v1/196233775518/DsuAwCgUc9Bh/2026/11/25/22/19/grz1HiLuGURr/media/thumbnails/thumb1.jpg",
            KickApiHelper.deriveIvsVodThumbnailUrl(
                "https://stream.kick.com/3c81249a5ce0/ivs/v1/196233775518/DsuAwCgUc9Bh/2026/11/25/22/19/grz1HiLuGURr/media/hls/master.m3u8",
            ),
        )
        assertNull(KickApiHelper.deriveIvsVodThumbnailUrl("https://example.com/master.m3u8"))
        assertEquals("https://web.kick.com/api/v1/channels/668/thumbnail.jpeg?height=720", KickApiHelper.buildKickChannelThumbnailUrl("668"))
        assertNull(KickApiHelper.buildKickChannelThumbnailUrl("xqc"))
    }

    @Test
    fun liveStreamIdMatchesPublishedChannelVodIdAndDeepLinkedVideoId() = runBlocking {
        val liveStream = repository.toStream(
            KickChannelResponse(
                id = 668L,
                slug = "xqc",
                livestream = KickChannelLivestream(id = 140270814L, title = "Mega Day Stream"),
            )
        )
        val channelVods = repository.getChannelVideos("xqc")
        val publishedVod = channelVods.first { it.uuid == "6060da49-216a-4828-ac41-62d307ce8825" }
        assertEquals("140270814", liveStream.id)
        assertEquals(liveStream.id, publishedVod.id)

        val deepLinkedVod = repository.getVideoById("6060da49-216a-4828-ac41-62d307ce8825", channelId = "668")
        assertEquals("140270814", deepLinkedVod?.id)
        assertEquals("https://stream.kick.com/vod/master.m3u8", deepLinkedVod?.url)
        assertEquals("6060da49-216a-4828-ac41-62d307ce8825", deepLinkedVod?.uuid)
        assertEquals("140853209", deepLinkedVod?.videoRecordId)
    }

    @Test
    fun uuidLinkRetainsNumericHistoryLookupWhenNoEndpointSuppliesABroadcastId() = runBlocking {
        val video = repository.getVideoById(legacyLinkUuid, channelId = "668")

        assertEquals("140853210", video?.id)
        assertEquals(legacyLinkUuid, video?.uuid)
    }

    @Test
    fun vodRefreshUsesOnePlaybackRequestWhenIngestionIdIsKnownAndRespectsDenial() = runBlocking {
        val id = "01a214cb-42f8-75cd-b00f-f083ea893dfd"
        val legacy = "6060da49-216a-4828-ac41-62d307ce8825"
        suspend fun refresh() = repository.refreshVodPlaybackUrl(id, "140270814", legacy, "xqc", "668")
        val url = "https://stream.kick.com/recording/master.m3u8?token=test"
        assertEquals(url, refresh())
        assertEquals(url, refresh())
        val apiPaths = requests.map { it.url.encodedPath }.filter { it.startsWith("/api/") }
        assertEquals(List(2) { "/api/v1/stream/$id/playback" }, apiPaths)
        playbackStatus = 403
        assertNull(refresh())
        playbackStatus = 200
        modernPlaybackOnly = true
        assertEquals(url, repository.refreshVodPlaybackUrl(null, "140270814", legacy, "xqc", "668"))
    }

    @Test
    fun downloadResolvesEmptyListingSourceAndPreservesSignedUrl() = runBlocking {
        modernPlaybackOnly = true
        assertEquals(
            "https://stream.kick.com/recording/master.m3u8?token=test",
            repository.getVodDownloadUrl("140270814", "xqc", "668")
        )
        playbackStatus = 403
        assertNull(repository.getVodDownloadUrl("140270814", "xqc", "668"))
    }

    @Test
    fun downloadFallsBackToMatchingLegacyRecording() = runBlocking {
        playbackStatus = 404
        val url = repository.getVodDownloadUrl("140270814", "xqc", "668")
        assertTrue(url?.endsWith("/grz1HiLuGURr/media/hls/master.m3u8") == true)
    }

    @Test
    fun playbackEndpointOpensLegacyAndCurrentLinksUsingTheSameSavedBroadcast() = runBlocking {
        modernPlaybackOnly = true
        val ids = listOf("140270814", "6060da49-216a-4828-ac41-62d307ce8825", "01a214cb-42f8-75cd-b00f-f083ea893dfd")
        for (id in ids) {
            val video = repository.getVideoById(id, "xqc", "668")
            assertEquals("140270814", video?.id)
            assertEquals("140853209", video?.videoRecordId)
            assertEquals("6060da49-216a-4828-ac41-62d307ce8825", video?.uuid)
            assertEquals("01a214cb-42f8-75cd-b00f-f083ea893dfd", video?.vodId)
            assertEquals("https://stream.kick.com/recording/master.m3u8?token=test", video?.url)
            assertEquals("41017", video?.duration)
        }
    }

    @Test
    fun playbackEndpointSupportsABareCurrentLinkAndKeepsAccessRejections() = runBlocking {
        modernPlaybackOnly = true
        val id = "01a214cb-42f8-75cd-b00f-f083ea893dfd"
        assertEquals("41017", repository.getVideoById(id)?.duration)
        playbackStatus = 403
        assertNull(repository.getVideoById("140270814", "xqc", "668"))
    }

    @Test
    fun aStaleLiveTileNeverResolvesToAnotherBroadcast() = runBlocking {
        val selected = Video(id = "111", channelLogin = "xqc", isLive = true)
        assertEquals("111", repository.resolveLiveVideo(selected)?.id)
        livePlaybackId = 222
        assertNull(repository.resolveLiveVideo(selected))
        assertEquals("222", repository.resolveLiveVideo(Video(id = "222", channelLogin = "xqc", isLive = true))?.id)
    }

    @Test
    fun liveRewindReadsTheAvailableDurationAndWhetherTheRecordingHasFinished() = runBlocking {
        val finished = repository.getLiveVodInfo("xqc", "140270814", includeDuration = true)
        assertEquals(22_750L, finished?.durationMs)
        assertFalse(requireNotNull(finished).isLive)
        val live = repository.getLiveVodInfo("xqc", "140060512", includeDuration = true)
        assertEquals(22_750L, live?.durationMs)
        assertTrue(requireNotNull(live).isLive)
    }

    @Test
    fun metadataOnlyArrayCompletesTheRequestedPlayableVodAndAllHistoryAliases() = runBlocking {
        val video = checkNotNull(repository.getVideoById(arrayBroadcastUuid, channelId = "668"))
        assertEquals("140270815", video.id)
        assertEquals("140853211", video.videoRecordId)
        assertEquals(arrayBroadcastUuid, video.uuid)
        assertEquals("https://stream.kick.com/vod/master.m3u8", video.url)
        val aliases = listOfNotNull(video.id, video.uuid, video.videoRecordId)
        withContext(Dispatchers.IO) {
            val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
            try {
                val positions = database.videoPositions()
                for (id in aliases) {
                    positions.deleteAll()
                    positions.save(VideoPosition(id, 345_000L))
                    assertEquals(345_000L, positions.getByIds(aliases).single().position)
                }
            } finally {
                database.close()
            }
        }
    }

    @Test
    fun bareDeepLinkOlderThanFirstPageResolvesViaPlaybackCreatorIdAndSingleWebVideo() = runBlocking {
        modernPlaybackOnly = true
        val olderVodId = "01a20000-0000-7000-8000-000000000001"
        val video = checkNotNull(repository.getVideoById(olderVodId))
        assertEquals(olderVodId, video.id)
        assertEquals("https://stream.kick.com/older/master.m3u8?token=old", video.url)
        assertEquals("Older Broadcast", video.title)
        assertEquals("3600", video.duration)
        assertEquals("xqc", video.channelLogin)
        assertEquals("668", video.channelId)
    }

    @Test
    fun vodIngestionIdValidatesUuidV7AndHandlesLegacyLiveAndFailureCases() = runBlocking {
        val v7Years = listOf(
            "019214cb-42f8-75cd-b00f-f083ea893dfd",
            "01a214cb-42f8-75cd-b00f-f083ea893dfd",
            "01b214cb-42f8-75cd-b00f-f083ea893dfd",
        )
        for (id in v7Years) {
            assertEquals(id, repository.getVodIngestionId(id, null, "xqc"))
            assertEquals(id, repository.getVodIngestionId(null, id, "xqc"))
        }
        assertNull(repository.getVodIngestionId("6060da49-216a-4828-ac41-62d307ce8825", null, null))
        assertNull(repository.getVodIngestionId(null, "   ", "xqc"))
        assertFalse(requests.any { it.url.encodedPath.contains("/video") || it.url.encodedPath.contains("/channels/xqc") })

        modernPlaybackOnly = true
        val direct = "01a214cb-42f8-75cd-b00f-f083ea893dfd"
        assertEquals(direct, repository.getVodIngestionId(null, "140270814", "xqc"))
        assertEquals(direct, repository.getVodIngestionId("6060da49-216a-4828-ac41-62d307ce8825", null, "xqc"))
        assertFalse(requests.any { it.url.encodedPath.startsWith("/api/v1/video/") })
    }

    @Test
    fun failedWebVideosReturnsNullForNonLiveIngestionId() = runBlocking {
        modernPlaybackOnly = true
        failWebVideos = true
        assertNull(repository.getVodIngestionId(null, "140270814", "xqc"))
    }

    @Test
    fun liveVodIngestionIdFallsBackToLivestreamInfoWhenWebVideosIsUnavailable() = runBlocking {
        modernPlaybackOnly = true
        failWebVideos = true
        assertEquals(
            "01a20f53-0dd8-717a-9448-de51354741b0",
            repository.getVodIngestionId(null, "140060512", "xqc"),
        )
    }
}
