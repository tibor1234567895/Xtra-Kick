package com.xtrakick.app.ui.chat

import android.content.Context
import com.xtrakick.app.model.chat.Poll
import com.xtrakick.app.model.chat.Prediction
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@Config(application = android.app.Application::class)
@RunWith(RobolectricTestRunner::class)
class ChatBannerDismissalStoreTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val store = ChatBannerDismissalStore(context)

    @After
    fun tearDown() {
        store.clear()
    }

    @Test
    fun levelPrecedenceNeverDowngradesDismissedToLockedOrTerminal() {
        val pred = Prediction("p1", null, null, emptyList(), null, "LOCKED", "Win?", null)

        store.markPredictionHidden(pred, ChatBannerDismissalStore.LEVEL_LOCKED, "chan_a")
        assertTrue(store.isPredictionHidden(pred, "chan_a"))
        assertTrue(store.wasLockedAutoHiddenOnly(pred, "chan_a"))

        store.markPredictionHidden(pred, ChatBannerDismissalStore.LEVEL_TERMINAL, "chan_a")
        assertTrue(store.isPredictionHidden(pred, "chan_a"))
        assertFalse(store.wasLockedAutoHiddenOnly(pred, "chan_a"))

        store.markPredictionHidden(pred, ChatBannerDismissalStore.LEVEL_DISMISSED, "chan_a")
        store.markPredictionHidden(pred, ChatBannerDismissalStore.LEVEL_LOCKED, "chan_a")
        store.markPredictionHidden(pred, ChatBannerDismissalStore.LEVEL_TERMINAL, "chan_a")

        assertTrue(store.isPredictionHidden(pred, "chan_a"))
        assertFalse(store.wasLockedAutoHiddenOnly(pred, "chan_a"))
    }

    @Test
    fun titleFallbackIsChannelScopedWhileExactIdMatchesIgnoreReusedTitles() {
        val noIdChanA = Poll(null, "Winner?", "ACTIVE", emptyList(), 0, null)
        val noIdChanB = Poll(null, "Winner?", "ACTIVE", emptyList(), 0, null)
        store.markPollDismissed(noIdChanA, "ChannelA")

        assertTrue(store.isPollDismissed(noIdChanA, " channela "))
        assertFalse(store.isPollDismissed(noIdChanB, "ChannelB"))

        val id1 = Poll("poll_1", "Same title", "ACTIVE", emptyList(), 0, null)
        val id2 = Poll("poll_2", "Same title", "ACTIVE", emptyList(), 0, null)
        store.markPollDismissed(id1, "ChannelA")

        assertTrue(store.isPollDismissed(id1, "ChannelA"))
        assertFalse(store.isPollDismissed(id2, "ChannelA"))
    }

    @Test
    fun evictsOldestBeyondMaxEntriesAndPersistsAcrossInstances() {
        for (i in 1..55) {
            store.markPollDismissed(Poll("poll_$i", "Title $i", "ACTIVE", emptyList(), 0, null), "chan")
            store.markPredictionHidden(
                Prediction("pred_$i", null, null, emptyList(), null, "OPEN", "Pred $i", null),
                ChatBannerDismissalStore.LEVEL_DISMISSED,
                "chan",
            )
        }

        val reloaded = ChatBannerDismissalStore(context)
        for (i in 1..5) {
            assertFalse("Poll $i should be evicted", reloaded.isPollDismissed(Poll("poll_$i", "Title $i", "ACTIVE", emptyList(), 0, null), "chan"))
            assertFalse("Pred $i should be evicted", reloaded.isPredictionHidden(Prediction("pred_$i", null, null, emptyList(), null, "OPEN", "Pred $i", null), "chan"))
        }
        for (i in 6..55) {
            assertTrue("Poll $i should remain", reloaded.isPollDismissed(Poll("poll_$i", "Title $i", "ACTIVE", emptyList(), 0, null), "chan"))
            assertTrue("Pred $i should remain", reloaded.isPredictionHidden(Prediction("pred_$i", null, null, emptyList(), null, "OPEN", "Pred $i", null), "chan"))
        }
    }

    @Test
    fun idlessDismissalBlocksSubsequentRestEntityWithIdAndSameTitle() {
        val idlessPoll = Poll(null, "Winner?", "ACTIVE", emptyList(), 0, null)
        val restPoll = Poll("poll_99", "Winner?", "ACTIVE", emptyList(), 0, null)
        store.markPollDismissed(idlessPoll, "chan_a")

        assertTrue(store.isPollDismissed(restPoll, "chan_a"))
        assertFalse(store.isPollDismissed(restPoll, "chan_b"))

        val idlessPred = Prediction(null, null, null, emptyList(), null, "LOCKED", "Match?", null)
        val restPred = Prediction("pred_99", null, null, emptyList(), null, "LOCKED", "Match?", null)
        store.markPredictionHidden(idlessPred, ChatBannerDismissalStore.LEVEL_DISMISSED, "chan_a")

        assertTrue(store.isPredictionHidden(restPred, "chan_a"))
        assertFalse(store.isPredictionHidden(restPred, "chan_b"))
    }

    @Test
    fun clearSupersededTitlePreventsPoll1FromBlockingNewIdlessUpdates() {
        val poll1 = Poll("poll_1", "Map?", "ACTIVE", emptyList(), 0, null)
        val poll2 = Poll("poll_2", "Map?", "ACTIVE", emptyList(), 0, null)
        val poll2Idless = Poll(null, "Map?", "ACTIVE", emptyList(), 0, null)
        store.markPollDismissed(poll1, "chan_a")

        assertFalse(store.isPollDismissed(poll2, "chan_a"))
        store.clearSupersededPollTitle(poll2, "chan_a")

        assertFalse(store.isPollDismissed(poll2Idless, "chan_a"))
        assertTrue(store.isPollDismissed(poll1, "chan_a"))

        val idlessBlocked = Poll(null, "Keep blocked", "ACTIVE", emptyList(), 0, null)
        val otherIdSameTitle = Poll("poll_other", "Keep blocked", "ACTIVE", emptyList(), 0, null)
        store.markPollDismissed(idlessBlocked, "chan_a")
        store.clearSupersededPollTitle(otherIdSameTitle, "chan_a")
        assertTrue(store.isPollDismissed(otherIdSameTitle, "chan_a"))
        assertTrue(store.isPollDismissed(idlessBlocked, "chan_a"))
    }
}
