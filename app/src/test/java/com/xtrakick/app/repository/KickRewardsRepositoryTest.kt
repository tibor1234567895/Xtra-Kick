package com.xtrakick.app.repository

import com.xtrakick.app.model.kick.KickDailyChallenge
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.tokenPrefs
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

@Config(application = android.app.Application::class)
@RunWith(RobolectricTestRunner::class)
class KickRewardsRepositoryTest {

    private val context = RuntimeEnvironment.getApplication()
    private val json = Json { ignoreUnknownKeys = true }
    private val executor = Executors.newSingleThreadExecutor()

    @After
    fun tearDown() {
        executor.shutdownNow()
    }

    @Test
    fun getCampaignLivestreamsSendsLangCodeAllAndParsesProfilePic() = runBlocking {
        val requests = CopyOnWriteArrayList<Request>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            val body = """
                {
                  "data": [
                    {
                      "id": "01a239ce-b5d0-700b-9a26-a88bea3ee5f7",
                      "channel": {
                        "id": "989544",
                        "profile_pic": "https://files.kick.com/images/user/1033129/avatar.webp",
                        "slug": "dasgasd3m",
                        "username": "Dasgasd3m"
                      }
                    }
                  ],
                  "message": "success"
                }
            """.trimIndent()
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val kickRepository = KickRepository(
            context,
            client,
            null,
            executor,
            json,
            AuthRepository(null, null, executor, client, json),
            KickOfficialApiClient(context, client, json),
        )
        val rewardsRepository = KickRewardsRepository(kickRepository, json)

        val channels = rewardsRepository.getCampaignLivestreams("camp-123")

        val dropsRequests = requests.filter {
            it.url.host == "web.kick.com" && it.url.encodedPath.contains("/drops/")
        }
        assertEquals(1, dropsRequests.size)
        assertEquals(
            "https://web.kick.com/api/v1/drops/campaigns/camp-123/livestreams?lang_code=all",
            dropsRequests.single().url.toString(),
        )
        assertEquals(1, channels.size)
        assertEquals("dasgasd3m", channels[0].slug)
        assertEquals("Dasgasd3m", channels[0].username)
        assertEquals("https://files.kick.com/images/user/1033129/avatar.webp", channels[0].profilePicture)
        assertEquals(true, channels[0].isLive)
    }

    @Test
    fun verifiesConfiguredRewardsPollIntervalIs120Seconds() {
        assertEquals(120_000L, KickRewardsRepository.REWARDS_POLL_INTERVAL_MS)
    }

    @Test
    fun verifiesChallengeCountdownProgression() {
        val challenge = KickDailyChallenge(
            id = "daily_1",
            status = "in_progress",
            recurrence = "daily",
            thresholdMinutes = 15,
            progressMinutes = 5,
            endsAtEpochMs = System.currentTimeMillis() + 3_600_000L,
            winnerName = null,
            winnerRarity = null,
            winnerCardUrl = null
        )

        assertEquals(10L, challenge.remainingMinutes)
        assertEquals(KickRewardsPolicy.DailyAction.WATCH_IN_PROGRESS, KickRewardsPolicy.decide(challenge))

        val claimableChallenge = KickDailyChallenge(
            id = "daily_1",
            status = "claimable",
            recurrence = "daily",
            thresholdMinutes = 15,
            progressMinutes = 15,
            endsAtEpochMs = System.currentTimeMillis() + 3_600_000L,
            winnerName = null,
            winnerRarity = null,
            winnerCardUrl = null
        )

        assertEquals(0L, claimableChallenge.remainingMinutes)
        assertEquals(KickRewardsPolicy.DailyAction.CLAIM_NOW, KickRewardsPolicy.decide(claimableChallenge))

        val claimedChallenge = KickDailyChallenge(
            id = "daily_1",
            status = "claimed",
            recurrence = "daily",
            thresholdMinutes = 15,
            progressMinutes = 15,
            endsAtEpochMs = System.currentTimeMillis() + 3_600_000L,
            winnerName = "Emote Pack",
            winnerRarity = "rare",
            winnerCardUrl = "https://kick.com/rewards/card.png"
        )
        assertEquals(0L, claimedChallenge.remainingMinutes)
        assertEquals(KickRewardsPolicy.DailyAction.ALREADY_CLAIMED, KickRewardsPolicy.decide(claimedChallenge))

        val overProgressChallenge = KickDailyChallenge(
            id = "daily_1",
            status = "in_progress",
            recurrence = "daily",
            thresholdMinutes = 15,
            progressMinutes = 20,
            endsAtEpochMs = null,
            winnerName = null,
            winnerRarity = null,
            winnerCardUrl = null
        )
        assertEquals(0L, overProgressChallenge.remainingMinutes)
    }

    @Test
    fun claimDropRewardCompletesSecondCallerEvenWhenFirstCallerIsCancelled() = runBlocking {
        context.tokenPrefs().edit()
            .putString(AppConstants.KICK_ACCESS_TOKEN, "test-token")
            .commit()
        val postEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releasePost = kotlinx.coroutines.CompletableDeferred<Unit>()
        val claimRequests = java.util.concurrent.atomic.AtomicInteger(0)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            if (request.url.encodedPath.endsWith("/drops/claim")) {
                claimRequests.incrementAndGet()
                postEntered.complete(Unit)
                runBlocking { releasePost.await() }
            }
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("""{"data":{}}""".toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val kickRepository = KickRepository(
            context,
            client,
            null,
            executor,
            json,
            AuthRepository(null, null, executor, client, json),
            KickOfficialApiClient(context, client, json),
        )
        val rewardsRepository = KickRewardsRepository(kickRepository, json)

        coroutineScope {
            val caller1 = launch(kotlinx.coroutines.Dispatchers.Default) {
                rewardsRepository.claimDropReward(rewardId = "rew-1", campaignId = "camp-1")
            }
            postEntered.await()
            val caller2Result = async(kotlinx.coroutines.Dispatchers.Default) {
                runCatching { rewardsRepository.claimDropReward(rewardId = "rew-1", campaignId = "camp-1") }
            }
            kotlinx.coroutines.delay(50)
            caller1.cancel()
            releasePost.complete(Unit)
            caller1.join()
            val result2 = caller2Result.await()
            org.junit.Assert.assertTrue("Caller 2 must succeed after POST completes, got: ${result2.exceptionOrNull()}", result2.isSuccess)
            assertEquals(1, claimRequests.get())
        }
    }
}
