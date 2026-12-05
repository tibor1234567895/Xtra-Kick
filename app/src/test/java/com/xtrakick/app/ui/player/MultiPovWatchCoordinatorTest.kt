package com.xtrakick.app.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiPovWatchCoordinatorTest {

    private class FakeWatchSession(
        val key: String,
        initialPollRewards: Boolean,
    ) : MultiPovWatchSession {
        val metadataUpdates = mutableListOf<Triple<String?, String?, String?>>()
        val pollRewardsHistory = mutableListOf(initialPollRewards)
        val rewardsToggles = mutableListOf<Boolean>()
        var stopAndReleaseCount = 0

        override fun setMetadata(channelId: String?, livestreamId: String?, channelLogin: String?) {
            metadataUpdates += Triple(channelId, livestreamId, channelLogin)
        }

        override fun setPollRewards(enabled: Boolean) {
            if (pollRewardsHistory.lastOrNull() != enabled) {
                pollRewardsHistory += enabled
            }
        }

        override fun onRewardsToggle(enabled: Boolean) {
            rewardsToggles += enabled
        }

        override fun stopAndRelease() {
            stopAndReleaseCount++
        }
    }

    @Test
    fun focusSwitchKeepsBothSessionsAliveWithoutDuplicateOrDisconnect() {
        val created = linkedMapOf<String, FakeWatchSession>()
        val factoryCalls = mutableMapOf<String, Int>()
        val coordinator = MultiPovWatchCoordinator { key, initialPoll ->
            factoryCalls[key] = (factoryCalls[key] ?: 0) + 1
            FakeWatchSession(key, initialPoll).also { created[key] = it }
        }

        val targetA = MultiPovWatchCoordinator.Target("a", "101", "1001", "alpha")
        val targetB = MultiPovWatchCoordinator.Target("b", "202", "2002", "beta")

        coordinator.sync(listOf(targetA, targetB))
        // Simulate switching focus from A to B (order/focus changes, both still playing)
        coordinator.sync(listOf(targetB, targetA))

        assertEquals(1, factoryCalls["a"])
        assertEquals(1, factoryCalls["b"])
        assertEquals(0, created.getValue("a").stopAndReleaseCount)
        assertEquals(0, created.getValue("b").stopAndReleaseCount)
        assertEquals(listOf(true), created.getValue("a").pollRewardsHistory)
        assertEquals(listOf(false), created.getValue("b").pollRewardsHistory)
        assertTrue(coordinator.isActive("a"))
        assertTrue(coordinator.isActive("b"))
    }

    @Test
    fun pausingPollingSlotPromotesRemainingSlotToPollRewardsWithoutRecreating() {
        val created = linkedMapOf<String, FakeWatchSession>()
        val coordinator = MultiPovWatchCoordinator { key, initialPoll ->
            FakeWatchSession(key, initialPoll).also { created[key] = it }
        }

        val targetA = MultiPovWatchCoordinator.Target("a", "101", "1001", "alpha")
        val targetB = MultiPovWatchCoordinator.Target("b", "202", "2002", "beta")

        coordinator.sync(listOf(targetA, targetB))
        assertEquals(listOf(true), created.getValue("a").pollRewardsHistory)
        assertEquals(listOf(false), created.getValue("b").pollRewardsHistory)

        // Focused slot A pauses; secondary slot B keeps playing and takes over 120s rewards polling
        coordinator.sync(listOf(targetB))

        assertEquals(1, created.getValue("a").stopAndReleaseCount)
        assertEquals(0, created.getValue("b").stopAndReleaseCount)
        assertEquals(listOf(false, true), created.getValue("b").pollRewardsHistory)
        assertFalse(coordinator.isActive("a"))
        assertTrue(coordinator.isActive("b"))
    }

    @Test
    fun rewardsToggleAndClearPropagateToAllActiveSessions() {
        val created = linkedMapOf<String, FakeWatchSession>()
        val coordinator = MultiPovWatchCoordinator { key, initialPoll ->
            FakeWatchSession(key, initialPoll).also { created[key] = it }
        }

        coordinator.sync(
            listOf(
                MultiPovWatchCoordinator.Target("a", "101", "1001", "alpha"),
                MultiPovWatchCoordinator.Target("b", "202", "2002", "beta"),
            )
        )
        coordinator.onRewardsToggle(false)
        coordinator.onRewardsToggle(true)

        assertEquals(listOf(false, true), created.getValue("a").rewardsToggles)
        assertEquals(listOf(false, true), created.getValue("b").rewardsToggles)

        coordinator.clear()
        assertFalse(coordinator.isActive("a"))
        assertFalse(coordinator.isActive("b"))
        assertEquals(1, created.getValue("a").stopAndReleaseCount)
        assertEquals(1, created.getValue("b").stopAndReleaseCount)
    }
}
