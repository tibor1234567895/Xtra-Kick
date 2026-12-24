package com.xtrakick.app.repository

import com.xtrakick.app.model.kick.KickChatIdentityState
import com.xtrakick.app.util.prefs
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.Executors

@Config(application = android.app.Application::class)
@RunWith(RobolectricTestRunner::class)
class KickChatIdentityParsingTest {

    private val json = Json { ignoreUnknownKeys = true }
    private lateinit var kickRepository: KickRepository

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        val okHttpClient = OkHttpClient()
        val executor = Executors.newSingleThreadExecutor()
        val authRepository = AuthRepository(
            httpEngine = null,
            cronetEngine = null,
            cronetExecutor = executor,
            okHttpClient = okHttpClient,
            json = json,
        )
        val kickOfficialApiClient = KickOfficialApiClient(
            context = context,
            okHttpClient = okHttpClient,
            json = json,
        )
        kickRepository = KickRepository(
            context = context,
            okHttpClient = okHttpClient,
            cronetEngine = null,
            cronetExecutor = executor,
            json = json,
            authRepository = authRepository,
            kickOfficialApiClient = kickOfficialApiClient,
        )
    }

    @Test
    fun parsesV1AndV2BadgesColorLockedAndOrdering() {
        val raw = """
            {
              "data": {
                "identity": {
                  "color": "#FF55B3",
                  "badges": [
                    {"type": "subscriber", "text": "Subscriber", "active": true},
                    {"type": "moderator", "text": "Moderator", "active": false},
                    {"type": "verified", "text": "Verified", "active": false},
                    {"type": "vip", "text": "VIP", "active": false}
                  ],
                  "badges_v2": [
                    {"name": "early_supporter", "text": "Early Supporter", "selected": true, "image_url": "https://files.kick.com/early.png"}
                  ]
                }
              }
            }
        """.trimIndent()

        val state = kickRepository.parseKickChatIdentityResponse(raw, chatScopeId = "12345")

        assertEquals("#FF55B3", state.color)
        assertEquals(5, state.badges.size)

        // Global badges come first (verified, then v2 global badge)
        val verified = state.badges[0]
        assertEquals("verified", verified.key)
        assertTrue(verified.isGlobal)
        assertFalse(verified.isV2)
        assertFalse(verified.isLocked)
        assertFalse(verified.selected)

        val early = state.badges[1]
        assertEquals("early_supporter", early.key)
        assertTrue(early.isGlobal)
        assertTrue(early.isV2)
        assertTrue(early.selected)
        assertEquals("https://files.kick.com/early.png", early.imageUrl)

        // Channel badges follow in official order: moderator (locked -> forced selected), vip, subscriber
        val mod = state.badges[2]
        assertEquals("moderator", mod.key)
        assertFalse(mod.isGlobal)
        assertTrue(mod.isLocked)
        assertTrue(mod.selected)

        val vip = state.badges[3]
        assertEquals("vip", vip.key)
        assertFalse(vip.selected)

        val sub = state.badges[4]
        assertEquals("subscriber", sub.key)
        assertTrue(sub.selected)
    }

    @Test
    fun channelFounderBadgeUsesInlineArtworkEvenWithDirectUrl() {
        val raw = """
            {
              "data": {
                "identity": {
                  "badges_v2": [
                    {"name": "kick_founder22", "selected": true, "image_url": "https://files.kick.com/kf22.png"},
                    {"name": "founder", "selected": true, "image_url": "https://files.kick.com/wrong_founder.png"}
                  ]
                }
              }
            }
        """.trimIndent()

        val state = kickRepository.parseKickChatIdentityResponse(raw, chatScopeId = "12345")

        val platformFounder = state.badges.first { it.key == "kick_founder22" }
        val channelFounder = state.badges.first { it.key == "founder" }

        assertTrue(platformFounder.isGlobal)
        assertFalse(channelFounder.isGlobal)
        assertEquals("https://files.kick.com/kf22.png", platformFounder.imageUrl)
        assertTrue(channelFounder.imageUrl.orEmpty().startsWith("data:image/svg+xml"))
        assertFalse(platformFounder.imageUrl == channelFounder.imageUrl)
    }

    @Test(expected = IOException::class)
    fun throwsOnHtmlIdentityResponse() {
        kickRepository.parseKickChatIdentityResponse("<html><body>Just a moment...</body></html>")
    }

    @Test(expected = IOException::class)
    fun throwsOnEmptyIdentityResponse() {
        kickRepository.parseKickChatIdentityResponse("")
    }

    @Test(expected = IOException::class)
    fun throwsOnJsonErrorPayloadWithoutIdentityFields() {
        kickRepository.parseKickChatIdentityResponse("""{"message":"Unauthenticated"}""")
    }

    @Test
    fun deduplicatesBadgePresentInBothV1AndV2() {
        val raw = """
            {
              "data": {
                "identity": {
                  "badges": [
                    {"type": "subscriber", "text": "Subscriber", "active": false}
                  ],
                  "badges_v2": [
                    {"name": "subscriber", "text": "Subscriber", "selected": true}
                  ]
                }
              }
            }
        """.trimIndent()

        val state = kickRepository.parseKickChatIdentityResponse(raw)
        assertEquals(1, state.badges.size)
        assertTrue(state.badges.first().isV2)
        assertTrue(state.badges.first().selected)
    }

    @Test
    fun platformFounderFallsBackToLegacyCacheAndChannelFounderCacheIsPurgedOnRestore() {
        val context = RuntimeEnvironment.getApplication()
        val cachePayload = """
            {
              "entries": {
                "kick:founder:1": "https://files.kick.com/legacy_kf22.png",
                "kick:chat:chatroom:999:founder:1": "https://files.kick.com/stale_channel_founder.png",
                "kick:chat:chatroom:999:subscriber:1": "https://files.kick.com/sub.png"
              },
              "refreshed": {}
            }
        """.trimIndent()
        context.prefs().edit().putString("kick_badge_url_cache_v1", cachePayload).commit()

        val okHttpClient = OkHttpClient()
        val executor = Executors.newSingleThreadExecutor()
        val repo = KickRepository(
            context = context,
            okHttpClient = okHttpClient,
            cronetEngine = null,
            cronetExecutor = executor,
            json = json,
            authRepository = AuthRepository(null, null, executor, okHttpClient, json),
            kickOfficialApiClient = KickOfficialApiClient(context, okHttpClient, json),
        )

        repo.restoreKickBadgeCacheFromDisk()

        // Legacy kick:founder:1 serves as fallback for kick_founder22
        assertEquals("https://files.kick.com/legacy_kf22.png", repo.resolveKickBadgeUrl("kick_founder22", "1", "999"))
        // Stale channel-scoped founder entry was purged on restore
        assertNull(repo.resolveKickBadgeUrl("founder", "1", "999"))
        // Unrelated channel-scoped badge remains intact
        assertEquals("https://files.kick.com/sub.png", repo.resolveKickBadgeUrl("subscriber", "1", "999"))
        // Legacy SharedPreferences key was migrated out to cacheDir so default prefs stay tiny
        assertNull(context.prefs().getString("kick_badge_url_cache_v1", null))
        assertTrue(java.io.File(context.cacheDir, "kick_badge_url_cache_v1.json").isFile)
    }

    @Test
    fun buildUpdateBodyProducesExpectedJsonShape() {
        val body = kickRepository.buildKickChatIdentityUpdateBody(
            badgesV1 = listOf("subscriber", "founder"),
            badgesV2 = listOf("kick_founder22", "level"),
            color = "#FF55B3",
        )
        val root = json.parseToJsonElement(body).jsonObject
        assertEquals("#FF55B3", root["color"]?.jsonPrimitive?.content)
        assertEquals(listOf("subscriber", "founder"), root["badges"]?.jsonArray?.map { it.jsonPrimitive.content })
        assertEquals(
            listOf("kick_founder22", "level"),
            root["badges_v2"]?.jsonArray?.map { it.jsonObject["name"]?.jsonPrimitive?.content },
        )
    }

    @Test
    fun fallsBackToDefaultColorWhenMissing() {
        val raw = """{"data":{"identity":{"badges":[]}}}"""

        val state = kickRepository.parseKickChatIdentityResponse(raw)

        assertEquals(KickChatIdentityState.COLORS.first(), state.color)
        assertTrue(state.badges.isEmpty())
    }

    @Test
    fun badgeCacheBoundsPreferGlobalAndRecentlyRefreshedChannelsAndSanitizesUserAgent() {
        val context = RuntimeEnvironment.getApplication()
        java.io.File(context.cacheDir, "kick_badge_url_cache_v1.json").delete()

        val entries = buildString {
            append("""{"kick:founder:1":"https://files.kick.com/global_founder.png"""")
            // Real production scoped key formats: channel:<id>, chatroom:<id>, login:<slug>
            append(""","kick:chat:channel:1001:subscriber:1":"https://files.kick.com/old_channel.png"""")
            append(""","kick:chat:channel:9999:subscriber:1":"https://files.kick.com/fresh_channel.png"""")
            append(""","kick:chat:login:freshslug:subscriber:1":"https://files.kick.com/fresh_login.png"""")
            for (i in 1..2050) {
                append(""","kick:chat:channel:${2000 + i}:subscriber:1":"https://files.kick.com/ch_$i.png"""")
            }
            append("}")
        }
        val refreshed = buildString {
            // Retired website refresh timestamps must not displace channel API timestamps.
            append("""{"app_open_web":50,"1001":100,"9999":999999,"freshslug":999998""")
            for (i in 1..2050) {
                append(""","${2000 + i}":${1000 + i}""")
            }
            append("}")
        }
        val payload = """{"entries":$entries,"refreshed":$refreshed}"""
        context.prefs().edit().putString("kick_badge_url_cache_v1", payload).commit()

        val okHttpClient = OkHttpClient()
        val executor = Executors.newSingleThreadExecutor()
        val repo = KickRepository(
            context = context,
            okHttpClient = okHttpClient,
            cronetEngine = null,
            cronetExecutor = executor,
            json = json,
            authRepository = AuthRepository(null, null, executor, okHttpClient, json),
            kickOfficialApiClient = KickOfficialApiClient(context, okHttpClient, json),
        )
        try {
            repo.restoreKickBadgeCacheFromDisk()

            val persistedFile = java.io.File(context.cacheDir, "kick_badge_url_cache_v1.json")
            assertTrue(persistedFile.isFile)
            assertNull(context.prefs().getString("kick_badge_url_cache_v1", null))

            val root = json.parseToJsonElement(persistedFile.readText()).jsonObject
            val persistedEntries = root["entries"]!!.jsonObject
            val persistedRefreshed = root["refreshed"]!!.jsonObject

            assertEquals(2000, persistedEntries.size)
            assertEquals(500, persistedRefreshed.size)
            assertTrue(persistedEntries.containsKey("kick:founder:1"))
            assertTrue(persistedEntries.containsKey("kick:chat:channel:9999:subscriber:1"))
            assertTrue(persistedEntries.containsKey("kick:chat:login:freshslug:subscriber:1"))
            assertFalse(persistedEntries.containsKey("kick:chat:channel:1001:subscriber:1"))
            assertFalse(persistedRefreshed.containsKey("app_open_web"))
            assertTrue(persistedRefreshed.containsKey("channel:9999"))
            assertFalse(persistedRefreshed.containsKey("channel:1001"))

            // Verify extractBadgeScopeLookupKeys parses all production scoped key forms.
            assertEquals("channel:9999" to "9999", repo.extractBadgeScopeLookupKeys("kick:chat:channel:9999:subscriber:1"))
            assertEquals("chatroom:888" to "888", repo.extractBadgeScopeLookupKeys("kick:chat:chatroom:888:subscriber:1"))
            assertEquals("login:xqc" to "xqc", repo.extractBadgeScopeLookupKeys("kick:chat:login:xqc:subscriber:1"))
            assertEquals("user:42" to "42", repo.extractBadgeScopeLookupKeys("kick:chat:user:42:subscriber:1"))

            // Verify kickWebUserAgent is strictly printable ASCII and valid for OkHttp headers.
            val ua = repo.kickWebUserAgent
            assertTrue(ua.all { it.code in 0x20..0x7E })
            okhttp3.Headers.Builder().add("User-Agent", ua).build()
        } finally {
            repo.cancelBackgroundScopesForTests()
            executor.shutdownNow()
        }
    }

    @Test
    fun pruningPartOfAChannelBadgeCatalogInvalidatesOnlyItsRefreshGates() {
        val context = RuntimeEnvironment.getApplication()
        val now = System.currentTimeMillis()
        val payload = buildJsonObject {
            put("entries", buildJsonObject {
                put("kick:founder:1", JsonPrimitive("https://files.kick.com/global.png"))
                put("kick:chat:channel:2:subscriber:1", JsonPrimitive("https://files.kick.com/retained.png"))
                put("kick:chat:channel:3:subscriber:1", JsonPrimitive("https://files.kick.com/aliased.png"))
                put("kick:chat:chatroom:30:subscriber:1", JsonPrimitive("https://files.kick.com/aliased.png"))
                repeat(2100) { version ->
                    put("kick:chat:channel:1:subscriber:$version", JsonPrimitive("https://files.kick.com/sub_$version.png"))
                }
            })
            put("refreshed", buildJsonObject {
                put("1", JsonPrimitive(now))
                put("web:1", JsonPrimitive(now))
                put("2", JsonPrimitive(now + 1))
                put("web:2", JsonPrimitive(now + 1))
                put("3", JsonPrimitive(now + 2))
                put("web:3", JsonPrimitive(now + 2))
                put("30", JsonPrimitive(now - 1))
                put("chatroom:30", JsonPrimitive(now - 1))
                put("app_open_web", JsonPrimitive(now))
            })
        }
        context.prefs().edit().putString("kick_badge_url_cache_v1", payload.toString()).commit()
        kickRepository.restoreKickBadgeCacheFromDisk()

        val cacheFile = java.io.File(context.cacheDir, "kick_badge_url_cache_v1.json")
        val persisted = json.parseToJsonElement(cacheFile.readText()).jsonObject
        val entries = persisted.getValue("entries").jsonObject
        val refreshed = persisted.getValue("refreshed").jsonObject
        assertEquals(2000, entries.size)
        assertTrue(entries.keys.any { it.startsWith("kick:chat:channel:1:") })
        assertTrue(entries.containsKey("kick:chat:channel:3:subscriber:1"))
        assertFalse(entries.containsKey("kick:chat:chatroom:30:subscriber:1"))
        assertEquals(setOf("channel:2", "channel:3", "channel:30"), refreshed.keys)

        // A second persist must not resurrect the evicted catalog's in-memory gates.
        assertTrue(kickRepository.persistKickBadgeCacheToDisk())
        val repeated = json.parseToJsonElement(cacheFile.readText()).jsonObject.getValue("refreshed").jsonObject
        assertEquals(refreshed, repeated)
    }

    @Test
    fun scopedAliasesShareOneEntryWithoutLosingTiersOrInvalidatingRefresh() {
        val context = RuntimeEnvironment.getApplication()
        val payload = buildJsonObject {
            put("entries", buildJsonObject {
                for (tier in 1..550) {
                    for (name in listOf("subscriber", "subscription", "subscribers", "sub")) {
                        put("kick:chat:channel:42:$name:$tier", JsonPrimitive("https://files.kick.com/$tier.svg"))
                    }
                }
                put("kick:chat:chatroom:42:sub:1", JsonPrimitive("https://files.kick.com/room.svg"))
                put("kick:chat:user:42:gift_sub:5", JsonPrimitive("https://files.kick.com/gift.svg"))
                put("kick:chat:login:other:sub:1", JsonPrimitive("https://files.kick.com/1.svg"))
                put("kick:chat:channel:7:sub:1", JsonPrimitive("https://files.kick.com/alternate.svg"))
                put("kick:chat:channel:7:subscriber:1", JsonPrimitive("https://files.kick.com/main.svg"))
                put("kick:vip:1", JsonPrimitive("https://files.kick.com/old-vip.svg"))
            })
            put("refreshed", buildJsonObject {
                put("42", JsonPrimitive(System.currentTimeMillis()))
                put("web:42", JsonPrimitive(1))
                put("app_open_web", JsonPrimitive(1))
            })
        }
        context.prefs().edit().putString("kick_badge_url_cache_v1", payload.toString()).commit()
        kickRepository.restoreKickBadgeCacheFromDisk()
        val disk = java.io.File(context.cacheDir, "kick_badge_url_cache_v1.json")
        val cache = json.parseToJsonElement(disk.readText()).jsonObject
        val entries = cache.getValue("entries").jsonObject
        assertEquals(556, entries.size)
        assertEquals(JsonPrimitive("https://files.kick.com/alternate.svg"), entries["kick:chat:channel:7:sub:1"])
        assertEquals(JsonPrimitive("https://files.kick.com/main.svg"), entries["kick:chat:channel:7:subscriber:1"])
        assertEquals(setOf("channel:42"), cache.getValue("refreshed").jsonObject.keys)
        for (tier in 1..550) {
            assertEquals("https://files.kick.com/$tier.svg", kickRepository.resolveKickBadgeUrl("sub", "$tier", "channel:42"))
        }
        assertEquals("https://files.kick.com/room.svg", kickRepository.resolveKickBadgeUrl("subscriber", "1", "42"))
        assertEquals("https://files.kick.com/gift.svg", kickRepository.resolveKickBadgeUrl("sub_gifter", "5", "user:42"))
        assertEquals("https://files.kick.com/1.svg", kickRepository.resolveKickBadgeUrl("sub", "1", "other"))
        assertEquals("https://files.kick.com/old-vip.svg", kickRepository.resolveKickBadgeUrl("vip", "1"))
    }

    @Test
    fun allFormerWebBadgeTargetsHaveBundledArtwork() {
        val types = listOf("moderator", "vip", "verified", "founder", "subscriber", "sub_gifter", "staff", "broadcaster", "og")
        for (type in types) {
            val url = kickRepository.resolveKickInlineBadgeUrl(type, "1")
            assertTrue(type, !url.isNullOrBlank() && url.startsWith("data:image/"))
        }
    }

    @Test
    fun failedBadgeCacheMigrationDoesNotDeleteLegacySharedPreferences() {
        val context = RuntimeEnvironment.getApplication()
        val cacheTarget = java.io.File(context.cacheDir, "kick_badge_url_cache_v1.json")
        cacheTarget.deleteRecursively()
        // Occupy the cache file path with a non-empty directory so write/rename fails deterministically.
        assertTrue(cacheTarget.mkdirs())
        java.io.File(cacheTarget, "blocker").writeText("block")

        val payload = """{"entries":{"kick:founder:1":"https://files.kick.com/founder.png"},"refreshed":{}}"""
        context.prefs().edit().putString("kick_badge_url_cache_v1", payload).commit()

        val okHttpClient = OkHttpClient()
        val executor = Executors.newSingleThreadExecutor()
        val repo = KickRepository(
            context = context,
            okHttpClient = okHttpClient,
            cronetEngine = null,
            cronetExecutor = executor,
            json = json,
            authRepository = AuthRepository(null, null, executor, okHttpClient, json),
            kickOfficialApiClient = KickOfficialApiClient(context, okHttpClient, json),
        )
        try {
            repo.restoreKickBadgeCacheFromDisk()
            // Legacy SharedPreferences value must be preserved when disk migration fails.
            assertEquals(payload, context.prefs().getString("kick_badge_url_cache_v1", null))
        } finally {
            repo.cancelBackgroundScopesForTests()
            executor.shutdownNow()
            cacheTarget.deleteRecursively()
        }
    }
}
