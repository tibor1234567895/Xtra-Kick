package com.xtrakick.app.ui.player

import android.app.Application
import com.xtrakick.app.repository.AuthRepository
import com.xtrakick.app.repository.KickOfficialApiClient
import com.xtrakick.app.repository.KickRepository
import com.xtrakick.app.util.chat.KickViewerWatchWebSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.Executors

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class KickViewerWatchOwnerTest {

    private val executor = Executors.newSingleThreadExecutor()

    @After
    fun tearDown() {
        executor.shutdownNow()
    }

    private fun createKickRepository(): KickRepository {
        val context = RuntimeEnvironment.getApplication()
        val client = OkHttpClient()
        val json = Json { ignoreUnknownKeys = true }
        val auth = AuthRepository(null, null, executor, client, json)
        return KickRepository(context, client, null, executor, json, auth, KickOfficialApiClient(context, client, json))
    }

    private fun createOwner(kick: KickRepository = createKickRepository()): KickViewerWatchOwner =
        KickViewerWatchOwner(
            kickRepository = kick,
            trustManager = null,
            debugLogging = false,
            isRewardsEnabled = { false },
            isPlaying = { false },
            rewardsRepository = null,
            pollRewards = false,
        )

    @Test
    fun pauseStopsReportingEvenWhenPreviousDisconnectIsBlocked() {
        val kick = createKickRepository()
        val owner = createOwner(kick)
        val watch = KickViewerWatchWebSocket(kick, "123", "456", null, null)
        val pending = Job()
        val heartbeat = Job()
        try {
            ReflectionHelpers.setField(owner, "watch", watch)
            ReflectionHelpers.setField(owner, "stopJob", pending)
            ReflectionHelpers.setField(watch, "currentViewersHeartbeatJob", heartbeat)
            owner.onRewardsToggle(false)
            assertTrue(pending.isActive)
            assertTrue(heartbeat.isCancelled)
            assertTrue(ReflectionHelpers.getField<Boolean>(watch, "stopped"))
        } finally {
            pending.cancel()
            owner.release()
        }
    }

    private fun awaitCancelled(scopeJob: Job) = runBlocking {
        withTimeout(2_000L) { scopeJob.join() }
    }

    @Test
    fun setPollRewardsControlsActiveWebSocketJobAndIgnoresStoppedSocket() {
        val kick = createKickRepository()
        val owner = createOwner(kick)
        val watch = KickViewerWatchWebSocket(kick, "114586", "124297944", "streamer", null, pollRewards = false)
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            ReflectionHelpers.setField(watch, "parentScope", testScope)
            ReflectionHelpers.setField(watch, "started", true)
            ReflectionHelpers.setField(watch, "stopped", false)
            ReflectionHelpers.setField(owner, "watch", watch)

            owner.setPollRewards(true)
            val firstJob = ReflectionHelpers.getField<Job?>(watch, "rewardsPollJob")
            assertTrue(firstJob?.isActive == true)

            // Repeat enable is idempotent and does not spawn a duplicate job
            owner.setPollRewards(true)
            assertSame(firstJob, ReflectionHelpers.getField<Job?>(watch, "rewardsPollJob"))

            owner.setPollRewards(false)
            assertNull(ReflectionHelpers.getField<Job?>(watch, "rewardsPollJob"))
            assertFalse(firstJob!!.isActive)

            ReflectionHelpers.setField(watch, "stopped", true)
            owner.setPollRewards(true)
            assertNull(ReflectionHelpers.getField<Job?>(watch, "rewardsPollJob"))
        } finally {
            testScope.cancel()
            owner.release()
        }
    }

    @Test
    fun consecutiveStopAndIdempotentStopAndReleaseJoinPendingStopsBeforeCancellingScope() {
        val kick = createKickRepository()
        val owner = createOwner(kick)
        val firstPendingStop = Job()
        val secondWatch = KickViewerWatchWebSocket(kick, "114586", "124297944", "streamer", null)
        ReflectionHelpers.setField(owner, "stopJob", firstPendingStop)
        ReflectionHelpers.setField(owner, "watch", secondWatch)

        owner.stop()
        val chainedStop = ReflectionHelpers.getField<Job?>(owner, "stopJob")!!
        assertTrue(chainedStop.isActive)

        owner.stopAndRelease()
        // Second call while releasing must be a safe no-op, not cancel scope early
        owner.stopAndRelease()
        val scopeJob = ReflectionHelpers.getField<CoroutineScope>(owner, "scope").coroutineContext[Job]!!
        assertTrue(chainedStop.isActive)
        assertTrue(scopeJob.isActive)

        firstPendingStop.complete()
        awaitCancelled(scopeJob)
        assertFalse(chainedStop.isActive)
        assertFalse(scopeJob.isActive)
    }

    @Test
    fun stopAndReleaseWhenIdleCancelsScopeAndAllowsRelease() {
        val owner = createOwner()
        owner.stopAndRelease()
        val scopeJob = ReflectionHelpers.getField<CoroutineScope>(owner, "scope").coroutineContext[Job]!!
        assertFalse(scopeJob.isActive)
        owner.release()
    }
}
