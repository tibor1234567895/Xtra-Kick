package com.xtrakick.app.repository

import com.xtrakick.app.model.kick.KickChannelResponse
import com.xtrakick.app.model.kick.KickChatroom
import com.xtrakick.app.model.kick.KickMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@Config(application = android.app.Application::class)
@RunWith(RobolectricTestRunner::class)
class KickBadgeCatalogTest {
    private val context = RuntimeEnvironment.getApplication()
    private val json = Json { ignoreUnknownKeys = true }
    private val executor = Executors.newSingleThreadExecutor()
    private val paths = CopyOnWriteArrayList<String>()
    private val channel = KickChannelResponse(id = 3, slug = "sample", chatroom = KickChatroom(id = 30))
    private val catalog = """{"subscriber_badges":[{"months":1,"badge_image":{"src":"https://files.kick.com/one.png"}}]}"""
    private val repos = mutableListOf<KickRepository>()

    private fun repository(body: (String) -> String): KickRepository {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val path = chain.request().url.encodedPath
            val response = if (path.startsWith("/api/")) {
                paths.add(path)
                body(path)
            } else "{}"
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .body(response.toResponseBody()).build()
        }.build()
        return KickRepository(context, client, null, executor, json,
            AuthRepository(null, null, executor, client, json), KickOfficialApiClient(context, client, json))
            .also(repos::add)
    }

    @After fun close() {
        repos.forEach { it.cancelBackgroundScopesForTests() }
        executor.shutdownNow()
    }

    @Test fun nestedBadgeImagesKeepTheirTier() = runBlocking {
        val repo = repository {
            """{"subscriber_badges":[
                {"months":1,"badge_image":{"src":"https://files.kick.com/one.png"}},
                {"months":3,"image":{"src":"https://files.kick.com/three.png"}},
                {"months":6,"icon":{"src":"https://files.kick.com/six.png"}},
                {"months":9,"badge":{"src":"https://files.kick.com/nine.png"}}
            ]}"""
        }
        repo.prefetchKickBadgeCatalog(channel)
        for ((tier, name) in mapOf(1 to "one", 3 to "three", 6 to "six", 9 to "nine")) {
            assertEquals("https://files.kick.com/$name.png", repo.resolveKickBadgeUrl("sub", "$tier", "30"))
        }
    }

    @Test fun customTierNamesStayScopedInBothChannelAndCatalogResponses() = runBlocking {
        val named = catalog.replace("\"months\"", "\"name\":\"Bronze\",\"months\"")
        val repo = repository { named }
        repo.cacheKickBadgeUrls(json.decodeFromString<KickChannelResponse>(
            """{"id":7,"slug":"other",${named.drop(1)}"""))
        repo.prefetchKickBadgeCatalog(channel)
        assertNull(repo.resolveKickBadgeUrl("bronze", "1"))
        assertEquals("https://files.kick.com/one.png", repo.resolveKickBadgeUrl("subscriber", "1", "channel:7"))
        val message = json.decodeFromString<KickMessage>(
            """{"chatroom_id":30,"sender":{"identity":{"badges":[{"type":"subscriber","count":1}]}}}""")
        assertEquals("https://files.kick.com/one.png", repo.toChatMessage(message).badges?.single()?.url1x)
    }

    @Test fun emptyChatroomsAndErrorsCannotSuppressChannelRecovery() = runBlocking {
        var recovering = false
        val repo = repository { path ->
            when {
                path.endsWith("/chatroom") -> "{}"
                recovering -> catalog
                path.endsWith("/info") -> """{"error":"unavailable"}"""
                else -> "invalid"
            }
        }
        repo.prefetchKickBadgeCatalog(channel, forceRefresh = false)
        recovering = true
        repo.prefetchKickBadgeCatalog(channel, forceRefresh = false)
        assertEquals("https://files.kick.com/one.png", repo.resolveKickBadgeUrl("sub", "1", "30"))
    }

    @Test fun genericBadgeCollectionsDoNotTreatScopeLabelsAsBadgeNames() = runBlocking {
        val body = """{"badges":[
            {"name":"subscriber","badge_type":"channel","months":6,"image_url":"https://files.kick.com/six.png"},
            {"name":"vip","badge_type":"global","image_url":"https://files.kick.com/vip.png"}
        ]}"""
        val repo = repository { body }
        repo.cacheKickBadgeUrls(json.decodeFromString<KickChannelResponse>("""{"id":7,${body.drop(1)}"""))
        repo.prefetchKickBadgeCatalog(channel)
        assertNull(repo.resolveKickBadgeUrl("channel", "6"))
        assertNull(repo.resolveKickBadgeUrl("global", "1"))
        assertEquals("https://files.kick.com/vip.png", repo.resolveKickBadgeUrl("vip", "1"))
        for (scope in listOf("channel:7", "30")) {
            assertEquals("https://files.kick.com/six.png", repo.resolveKickBadgeUrl("subscriber", "6", scope))
        }
    }

    @Test fun genericVipArtworkCannotHideAMissingSubscriberTier() = runBlocking {
        var recovered = false
        val repo = repository { path ->
            when {
                path.endsWith("/chatroom") -> "{}"
                recovered -> catalog
                else -> """{"badges":[
                    {"name":"vip","image_url":"https://files.kick.com/vip.png"},
                    {"name":"sub","months":1,"badge_image":null}]}"""
            }
        }
        repo.prefetchKickBadgeCatalog(channel, false)
        assertEquals("https://files.kick.com/vip.png", repo.resolveKickBadgeUrl("vip", "1"))
        recovered = true
        repeat(2) { repo.prefetchKickBadgeCatalog(channel, false) }
        assertEquals(2, paths.count { it.endsWith("/info") })
        assertEquals("https://files.kick.com/one.png", repo.resolveKickBadgeUrl("sub", "1", "30"))
    }

    @Test fun partialCatalogRetriesUntilMissingTierIsRecoveredWithoutReplacingGoodArt() = runBlocking {
        var recovered = false
        val repo = repository { path ->
            when {
                path.endsWith("/info") -> """{"subscriber_badges":[
                    {"months":1,"badge_image":{"src":"https://files.kick.com/one.png"}},
                    {"months":6,"badge_image":null}]}"""
                path == "/api/v1/channels/sample" && recovered -> """{"badges":[
                    {"name":"sub","months":1,"image_url":"https://files.kick.com/stale.png"},
                    {"name":"sub","months":6,"image_url":"https://files.kick.com/six.png"}]}"""
                else -> """{"subscriber_badges":[]}"""
            }
        }
        repo.prefetchKickBadgeCatalog(channel, false)
        recovered = true
        repeat(2) { repo.prefetchKickBadgeCatalog(channel, false) }
        assertEquals(2, paths.count { it.endsWith("/info") })
        assertEquals("https://files.kick.com/one.png", repo.resolveKickBadgeUrl("sub", "1", "30"))
        assertEquals("https://files.kick.com/six.png", repo.resolveKickBadgeUrl("sub", "6", "30"))
    }

    @Test fun malformedImageMetadataCannotReplaceGoodChatroomArt() = runBlocking {
        val repo = repository { path ->
            when {
                path.endsWith("/info") -> """{"subscriber_badges":[{"months":6,"badge_image":{"src":null,"width":72}}]}"""
                path.endsWith("/chatroom") -> """{"subscriber_badges":[{"months":6,"badge_image":{"src":"https://files.kick.com/six.png"}}]}"""
                else -> "{}"
            }
        }
        repeat(2) { repo.prefetchKickBadgeCatalog(channel, false) }
        assertEquals(1, paths.count { it.endsWith("/info") })
        assertEquals("https://files.kick.com/six.png", repo.resolveKickBadgeUrl("sub", "6", "30"))
    }

    @Test fun validAliasReplacesObsoleteCanonicalArtwork() = runBlocking {
        val file = java.io.File(context.cacheDir, "kick_badge_url_cache_v1.json")
        file.writeText("""{"entries":{
            "kick:chat:chatroom:30:subscriber:6":"https://www.kickdatabase.com/kickBadges/old.png",
            "kick:chat:chatroom:30:sub:6":"https://files.kick.com/six.png",
            "kick:chat:chatroom:30:gift_sub:1":"https://files.kick.com/gift.png",
            "kick:chat:chatroom:30:sub_gifter:1":""
        }}""")
        val repo = repository { "{}" }
        repo.prefetchKickBadgeCatalog(channel, false)
        assertEquals("https://files.kick.com/six.png", repo.resolveKickBadgeUrl("subscriber", "6", "30"))
        assertEquals("https://files.kick.com/gift.png", repo.resolveKickBadgeUrl("sub_gifter", "1", "30"))
    }

    @Test fun sharedRefreshPopulatesAdditionalDownloadScopes() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val repo = repository { path ->
            if (path.endsWith("/info")) {
                started.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS))
                catalog
            } else "{}"
        }
        try {
            withTimeout(10_000) {
                val live = async { repo.prefetchKickBadgeCatalog(KickChannelResponse(id = 3, slug = "sample"), false) }
                started.await()
                val download = async(start = CoroutineStart.UNDISPATCHED) { repo.prefetchKickBadgeCatalog(channel) }
                release.countDown()
                live.await()
                download.await()
            }
            assertEquals(1, paths.count { it.endsWith("/info") })
            assertEquals("https://files.kick.com/one.png", repo.resolveKickBadgeUrl("sub", "1", "30"))
        } finally {
            release.countDown()
        }
    }

    @Test fun chatAfterAvatarLookupRequestsMissingCatalog() = runBlocking {
        val requested = CompletableDeferred<Unit>()
        val repo = repository { path ->
            if (path.endsWith("/info")) {
                requested.complete(Unit)
                catalog
            } else """{"id":3,"slug":"sample"}"""
        }
        repo.getChannel("sample", prefetchBadgeCatalog = false)
        repo.getChannel("sample")
        withTimeout(3000) { requested.await() }
        assertEquals(1, paths.count { it == "/api/v2/channels/sample" })
    }

    @Test fun legacyChannelGateCannotHideMissingRoomArtAfterRestart() = runBlocking {
        val file = java.io.File(context.cacheDir, "kick_badge_url_cache_v1.json")
        file.writeText("""{"entries":{"kick:chat:channel:3:subscriber:1":"https://files.kick.com/one.png"},
            "refreshed":{"3":${System.currentTimeMillis()}}}""")
        val repo = repository { catalog }
        repo.prefetchKickBadgeCatalog(channel, false)
        assertEquals("https://files.kick.com/one.png", repo.resolveKickBadgeUrl("sub", "1", "30"))
        assertTrue(repo.persistKickBadgeCacheToDisk())
        repo.cancelBackgroundScopesForTests()
        paths.clear()
        val restored = repository { "invalid" }
        restored.prefetchKickBadgeCatalog(channel, false)
        assertTrue(paths.isEmpty())
        assertEquals("https://files.kick.com/one.png", restored.resolveKickBadgeUrl("sub", "1", "30"))
    }

    @Test fun pruningRoomArtReopensOnlyItsCatalogAfterRestart() = runBlocking {
        val now = System.currentTimeMillis()
        val file = java.io.File(context.cacheDir, "kick_badge_url_cache_v1.json")
        val entries = (1..1999).joinToString(",") { tier ->
            """"kick:chat:channel:30:subscriber:$tier":"https://files.kick.com/$tier.png""""
        }
        file.writeText("""{"entries":{$entries,
            "kick:chat:channel:3:subscriber:1":"https://files.kick.com/one.png",
            "kick:chat:chatroom:30:subscriber:1":"https://files.kick.com/one.png"},
            "refreshed":{"channel:3":$now,"login:sample":$now,"chatroom:30":${now - 1000},
            "channel:30":$now,"login:other":$now}}""")
        val other = KickChannelResponse(id = 30, slug = "other")
        val repo = repository { "invalid" }
        repo.prefetchKickBadgeCatalog(other, false)
        assertTrue(repo.persistKickBadgeCacheToDisk())
        repo.cancelBackgroundScopesForTests()
        val restored = repository { catalog }
        restored.prefetchKickBadgeCatalog(other, false)
        assertTrue(paths.isEmpty())
        assertNull(restored.resolveKickBadgeUrl("sub", "1", "30"))
        restored.prefetchKickBadgeCatalog(channel, false)
        assertEquals(1, paths.count { it.endsWith("/info") })
        assertEquals("https://files.kick.com/one.png", restored.resolveKickBadgeUrl("sub", "1", "30"))
    }

    @Test fun typeOnlyFounderBadgesUseDistinctArtAndDirectUrlsStillWin() {
        val repo = repository { "{}" }
        fun render(badge: String): String? {
            val message = json.decodeFromString<KickMessage>(
                """{"chatroom_id":30,"sender":{"identity":{"badges":[$badge]}}}""")
            return repo.toChatMessage(message).badges?.single()?.url1x
        }
        assertTrue(render("""{"type":"kick_founder22"}""")!!.contains("/kick_founder22_"))
        assertTrue(render("""{"type":"founder"}""")!!.startsWith("data:image/"))
        for (type in listOf("vip", "moderator", "verified", "staff", "broadcaster", "og")) {
            assertEquals(repo.resolveKickInlineBadgeUrl(type, "1"), render("""{"type":"$type"}"""))
        }
        assertEquals("https://files.kick.com/new.png", render(
            """{"type":"kick_founder22","image_url":"https://files.kick.com/new.png"}"""))
    }
}
