package com.xtrakick.app.repository

import android.webkit.CookieManager
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.tokenPrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.Executors

@Config(application = android.app.Application::class)
@RunWith(RobolectricTestRunner::class)
class KickFollowBrowserFallbackTest {
    private val context = RuntimeEnvironment.getApplication()
    private val executor = Executors.newSingleThreadExecutor()
    private val json = Json { ignoreUnknownKeys = true }
    private var nativeStatus = 429
    private var nativeBody = ""
    private var nativeCalls = 0
    private var browserBody = """{"status":true}"""
    private var clipInitiateBody =
        """{"id":"clip-1","preview_url":"https://stream.kick.com/clip-1/preview.m3u8","source_duration":60}"""
    private var clipFinalizeBody =
        """{"id":"clip-1","title":"Test Clip","clip_url":"https://kick.com/streamer/clips/clip-1"}"""
    private var webClipStatus = 200
    private var webClipBody = ""
    private var browserFailure: Exception? = null
    private val browserCalls = mutableListOf<Pair<String, Boolean>>()
    private val mobileClipCalls = mutableListOf<String>()
    private val webClipCalls = mutableListOf<String>()
    private val browser = object : KickFollowWebView(context) {
        override suspend fun execute(slug: String, follow: Boolean, token: String): String {
            browserCalls += slug to follow
            assertEquals("1|website-token", token)
            browserFailure?.let { throw it }
            return browserBody
        }
    }
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val url = chain.request().url
        val path = url.encodedPath
        if (path.endsWith("/follow")) nativeCalls++
        val (status, responseBody) = when {
            url.host == "mobile.kick.com" && path.contains("/clips") -> {
                mobileClipCalls += url.toString()
                nativeStatus to if (nativeStatus == 200) {
                    if (path.endsWith("/finalize")) clipFinalizeBody else clipInitiateBody
                } else {
                    nativeBody
                }
            }
            url.host == "web.kick.com" && path.contains("/clips") -> {
                webClipCalls += url.toString()
                webClipStatus to if (webClipStatus == 200) {
                    if (path.endsWith("/finalize")) clipFinalizeBody else clipInitiateBody
                } else {
                    webClipBody
                }
            }
            else -> nativeStatus to nativeBody
        }
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
            .code(status).message("fixture").body(responseBody.toResponseBody()).build()
    }.build()

    private fun repository(websiteSession: Boolean = true): KickRepository {
        context.tokenPrefs().edit().clear().putString(AppConstants.KICK_ACCESS_TOKEN, "oauth-token")
            .putLong(AppConstants.KICK_ACCESS_TOKEN_EXPIRES_AT, Long.MAX_VALUE).commit()
        CookieManager.getInstance().removeAllCookies(null)
        if (websiteSession) {
            CookieManager.getInstance().setCookie("https://kick.com", "session_token=1%7Cwebsite-token; Path=/; Secure")
        }
        return KickRepository(context, client, null, executor, json,
            AuthRepository(null, null, executor, client, json), KickOfficialApiClient(context, client, json), browser)
    }

    @After fun close() {
        context.tokenPrefs().edit().clear().commit()
        CookieManager.getInstance().removeAllCookies(null)
        executor.shutdownNow()
    }

    @Test fun empty429UsesWebsiteSessionAndReturnsConfirmedFollow() = runBlocking {
        assertTrue(repository().setKickAccountFollow(" streamer ", true))
        assertEquals(listOf("streamer" to true), browserCalls)
        assertEquals(1, nativeCalls)
    }

    @Test fun browserUnfollowAcceptsFalseRelationshipAsSuccess() = runBlocking {
        browserBody = """{"is_following":false}"""
        assertTrue(repository().setKickAccountFollow("streamer", false))
        assertEquals(listOf("streamer" to false), browserCalls)
    }

    @Test fun successfulNativeRequestDoesNotStartBrowser() = runBlocking {
        nativeStatus = 200
        assertTrue(repository().setKickAccountFollow("streamer", true))
        assertTrue(browserCalls.isEmpty())
    }

    @Test fun structuredRateLimitIsNotRetriedInBrowser() {
        nativeBody = """{"message":"Too many requests"}"""
        val repository = repository()
        val failure = assertThrows(KickWebResponseException::class.java) {
            runBlocking { repository.setKickAccountFollow("streamer", true) }
        }
        assertEquals(429, failure.statusCode)
        assertTrue(browserCalls.isEmpty())
    }

    @Test fun otherErrorsAreNotRetriedInBrowser() {
        nativeStatus = 403
        val repository = repository()
        assertThrows(KickWebResponseException::class.java) {
            runBlocking { repository.setKickAccountFollow("streamer", true) }
        }
        assertTrue(browserCalls.isEmpty())
    }

    @Test fun oauthWithoutWebsiteSessionDoesNotStartAnonymousBrowser() {
        val repository = repository(websiteSession = false)
        assertThrows(KickWebResponseException::class.java) {
            runBlocking { repository.setKickAccountFollow("streamer", true) }
        }
        assertTrue(browserCalls.isEmpty())
    }

    @Test fun browserRejectionRemainsFailureWithoutMoreRequests() {
        browserFailure = KickWebResponseException(429, "", "fixture")
        val repository = repository()
        assertThrows(KickWebResponseException::class.java) {
            runBlocking { repository.setKickAccountFollow("streamer", true) }
        }
        assertEquals(1, browserCalls.size)
        assertEquals(1, nativeCalls)
    }

    @Test fun browserCancellationPropagates() {
        browserFailure = CancellationException("cancelled")
        val repository = repository()
        assertThrows(CancellationException::class.java) {
            runBlocking { repository.setKickAccountFollow("streamer", true) }
        }
        assertEquals(1, browserCalls.size)
        assertEquals(1, nativeCalls)
    }

    @Test fun successfulNativeClipRequestSkipsWebFallbackAndBrowser() = runBlocking {
        nativeStatus = 200
        val clip = repository().initiateKickClip("01a214cb-42f8-75cd-b00f-f083ea893dfd", 120L)
        assertEquals("clip-1", clip.id)
        assertEquals(listOf("https://mobile.kick.com/api/v1/clips"), mobileClipCalls)
        assertTrue(webClipCalls.isEmpty())
        assertTrue(browserCalls.isEmpty())
    }

    @Test fun clipEmpty429FallsBackNativelyToWebKickAndCachesUntilTokenRotates() = runBlocking {
        val repository = repository()
        val tempClip = repository.initiateKickClip("01a214cb-42f8-75cd-b00f-f083ea893dfd", 42L)
        assertEquals("clip-1", tempClip.id)
        assertEquals(1, mobileClipCalls.size)

        val finalized = repository.finalizeKickClip("clip-1", "Test Clip", 10, 30, "streamer")
        assertEquals("https://kick.com/streamer/clips/clip-1", finalized.clipUrl)
        // Cached webClipFallbackToken goes directly to web.kick.com without re-hitting mobile 429.
        assertEquals(1, mobileClipCalls.size)
        assertEquals(
            listOf(
                "https://web.kick.com/api/v1/clips",
                "https://web.kick.com/api/v1/clips/clip-1/finalize",
            ),
            webClipCalls,
        )

        // Rotating session_token invalidates cached webClipFallbackToken.
        nativeStatus = 200
        CookieManager.getInstance().setCookie("https://kick.com", "session_token=2%7Crotated-token; Path=/; Secure")
        repository.finalizeKickClip("clip-1", "Rotated Clip", 10, 30, "streamer")
        assertEquals(2, mobileClipCalls.size)
        assertEquals(2, webClipCalls.size)
        assertTrue(browserCalls.isEmpty())
    }

    @Test fun expiredWebClipFallbackClearsAndRetriesMobileTokenForGoogleSession() = runBlocking {
        val repository = repository()
        context.tokenPrefs().edit()
            .putString(AppConstants.KICK_LOGIN_METHOD, AppConstants.KICK_LOGIN_METHOD_GOOGLE)
            .putLong(AppConstants.KICK_ACCESS_TOKEN_EXPIRES_AT, 0L)
            .commit()

        repository.initiateKickClip("01a214cb-42f8-75cd-b00f-f083ea893dfd")
        assertEquals(1, mobileClipCalls.size)
        assertEquals(1, webClipCalls.size)

        // Cached web session expires (401) -> clears cache and retries mobile.kick.com with mobileToken.
        webClipStatus = 401
        webClipBody = """{"message":"Unauthenticated."}"""
        nativeStatus = 200
        val finalized = repository.finalizeKickClip("clip-1", "Recovered", 10, 30, "streamer")
        assertEquals("https://kick.com/streamer/clips/clip-1", finalized.clipUrl)
        assertEquals(2, webClipCalls.size)
        assertEquals(2, mobileClipCalls.size)

        // If mobile retry returns empty 429 on a stale web fallback, do not loop back to web.kick.com.
        nativeStatus = 429
        nativeBody = ""
        webClipStatus = 200
        repository.initiateKickClip("01a214cb-42f8-75cd-b00f-f083ea893dfd")
        // Re-cached webClipFallbackToken via empty 429 -> mobile=3, web=3.
        webClipStatus = 401
        val failed429 = assertThrows(KickWebResponseException::class.java) {
            runBlocking { repository.finalizeKickClip("clip-1", "No Loop", 10, 30, "streamer") }
        }
        assertEquals(429, failed429.statusCode)
        assertEquals(4, webClipCalls.size)
        assertEquals(4, mobileClipCalls.size)
    }

    @Test fun clipStructuredRateLimitAndOtherErrorsDoNotFallBack() {
        nativeBody = """{"message":"Too many requests"}"""
        val rateLimited = assertThrows(KickWebResponseException::class.java) {
            runBlocking { repository().initiateKickClip("01a214cb-42f8-75cd-b00f-f083ea893dfd") }
        }
        assertEquals(429, rateLimited.statusCode)

        nativeStatus = 403
        nativeBody = ""
        assertThrows(KickWebResponseException::class.java) {
            runBlocking { repository().initiateKickClip("01a214cb-42f8-75cd-b00f-f083ea893dfd") }
        }

        nativeStatus = 429
        assertThrows(java.io.IOException::class.java) {
            runBlocking { repository(websiteSession = false).initiateKickClip("01a214cb-42f8-75cd-b00f-f083ea893dfd") }
        }
        val legacyGoogleRepo = repository(websiteSession = false)
        context.tokenPrefs().edit()
            .putString(AppConstants.KICK_LOGIN_METHOD, AppConstants.KICK_LOGIN_METHOD_GOOGLE)
            .putLong(AppConstants.KICK_ACCESS_TOKEN_EXPIRES_AT, 0L)
            .commit()
        val google429 = assertThrows(KickWebResponseException::class.java) {
            runBlocking { legacyGoogleRepo.initiateKickClip("01a214cb-42f8-75cd-b00f-f083ea893dfd") }
        }
        assertEquals(429, google429.statusCode)
        assertTrue(webClipCalls.isEmpty())
        assertTrue(browserCalls.isEmpty())
    }

    @Test fun cachedBrowserFollowTokenDoesNotBypassNativeDelete() = runBlocking {
        val repository = repository()
        // First POST hits empty 429 and caches browserFollowToken for subsequent POSTs.
        assertTrue(repository.setKickAccountFollow("streamer", true))
        assertEquals(1, nativeCalls)
        assertEquals(listOf("streamer" to true), browserCalls)

        // DELETE should still use fast native Cronet first instead of spinning up WebView.
        nativeStatus = 200
        assertTrue(repository.setKickAccountFollow("streamer", false))
        assertEquals(2, nativeCalls)
        assertEquals(listOf("streamer" to true), browserCalls)

        // Subsequent POST reuses cached browserFollowToken directly.
        assertTrue(repository.setKickAccountFollow("streamer", true))
        assertEquals(2, nativeCalls)
        assertEquals(listOf("streamer" to true, "streamer" to true), browserCalls)
    }

    @Test fun followWebViewSkipsOnlyIvsAndDatazoomPlayerScripts() {
        assertTrue(KickFollowWebView.shouldSkipPlayerScript(android.net.Uri.parse("https://kick.com/ivs/1.56.2/amazon-ivs-wasmworker.min.js")))
        assertTrue(KickFollowWebView.shouldSkipPlayerScript(android.net.Uri.parse("https://kick.com/datazoom/2.33.0/datazoom.js")))
        org.junit.Assert.assertFalse(KickFollowWebView.shouldSkipPlayerScript(android.net.Uri.parse("https://kick.com/terms-of-service")))
        org.junit.Assert.assertFalse(KickFollowWebView.shouldSkipPlayerScript(android.net.Uri.parse("https://kick.com/api/v2/channels/streamer/follow")))
        org.junit.Assert.assertFalse(KickFollowWebView.shouldSkipPlayerScript(android.net.Uri.parse("https://kick.com/149e9513-01fa-4fb0-aad4-566afd725d1b/p.js")))
    }
}
