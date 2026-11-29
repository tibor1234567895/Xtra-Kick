package com.xtrakick.app.repository

import com.xtrakick.app.model.kick.KickChatIdentityState
import com.xtrakick.app.util.prefs
import kotlinx.serialization.json.Json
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
}
