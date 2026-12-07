package com.xtrakick.app.ui.chat

import android.content.Context
import androidx.core.content.edit
import com.xtrakick.app.model.chat.PinnedGift
import com.xtrakick.app.model.chat.Poll
import com.xtrakick.app.model.chat.Prediction
import com.xtrakick.app.repository.KickFeatureParsingUtils
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.prefs
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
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

    @Before
    fun setUp() {
        context.prefs().edit { putBoolean(AppConstants.CHAT_REMEMBER_DISMISSED_PINS, true) }
    }

    @After
    fun tearDown() {
        store.clear()
        context.prefs().edit { remove(AppConstants.CHAT_REMEMBER_DISMISSED_PINS) }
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

    @Test
    fun pinnedGiftDismissalPersistsAcrossInstancesAndCanBeCleared() {
        val pinned = PinnedGift(id = "pin-1", message = "Welcome to the stream!")
        store.markPinnedGiftDismissed(pinned, "chan_a")

        val reloaded = ChatBannerDismissalStore(context)
        assertTrue(reloaded.isPinnedGiftDismissed(pinned, "chan_a"))

        reloaded.clearPinnedGiftDismissed(pinned, "chan_a")
        val reloadedAfterClear = ChatBannerDismissalStore(context)
        assertFalse(reloadedAfterClear.isPinnedGiftDismissed(pinned, "chan_a"))
    }

    @Test
    fun pinnedGiftWithDifferentIdOrNoIdIsNotBlockedByReusedMessage() {
        val pin1 = PinnedGift(id = "pin-1", message = "Use !discord")
        val pin2 = PinnedGift(id = "pin-2", message = "Use !discord")
        val syntheticPin2 = PinnedGift(id = "kick-pinned:mod:Use !discord", message = "Use !discord")

        store.markPinnedGiftDismissed(pin1, "chan_a")
        assertTrue(store.isPinnedGiftDismissed(pin1, "chan_a"))
        assertFalse(store.isPinnedGiftDismissed(pin2, "chan_a"))

        assertFalse(store.isPinnedGiftDismissed(syntheticPin2, "chan_a"))
        assertTrue(store.isPinnedGiftDismissed(pin1, "chan_a"))
    }

    @Test
    fun syntheticPinnedGiftDismissalDoesNotPersistOrHideLaterPinsWithSameText() {
        val syntheticPin = PinnedGift(id = "kick-pinned:42:Check schedule", message = "Check schedule")
        val realPinSameChannel = PinnedGift(id = "pin-99", message = "Check schedule")
        val realPinOtherChannel = PinnedGift(id = "pin-99", message = "Check schedule")

        store.markPinnedGiftDismissed(syntheticPin, "ChanA")
        assertFalse(ChatBannerDismissalStore(context).isPinnedGiftDismissed(syntheticPin, "ChanA"))
        assertFalse(store.isPinnedGiftDismissed(realPinSameChannel, " chana "))
        assertFalse(store.isPinnedGiftDismissed(realPinOtherChannel, "ChanB"))

        val giftOnlySyntheticPin = PinnedGift(id = "kick-pinned:42:500", giftValue = 500)
        store.markPinnedGiftDismissed(giftOnlySyntheticPin, "ChanA")
        assertFalse(store.isPinnedGiftDismissed(giftOnlySyntheticPin, "ChanA"))
    }

    @Test
    fun giftOnlyPinnedCardWithBlankMessagePersistsAndClearsById() {
        val giftOnly = PinnedGift(id = "gift-only-7", message = null, giftValue = 500)
        store.markPinnedGiftDismissed(giftOnly, "chan_a")

        val reloaded = ChatBannerDismissalStore(context)
        assertTrue(reloaded.isPinnedGiftDismissed(giftOnly, "chan_a"))

        reloaded.clearPinnedGiftDismissed(giftOnly, "chan_a")
        assertFalse(ChatBannerDismissalStore(context).isPinnedGiftDismissed(giftOnly, "chan_a"))
    }

    @Test
    fun pinnedGiftPersistenceIsOffByDefaultAndIgnoresStoredDismissalsWhileDisabled() {
        val pin = PinnedGift(id = "pin-1", message = "Check schedule")
        context.prefs().edit { remove(AppConstants.CHAT_REMEMBER_DISMISSED_PINS) }
        store.markPinnedGiftDismissed(pin, "chan_a")
        assertFalse(store.isPinnedGiftDismissed(pin, "chan_a"))

        context.prefs().edit { putBoolean(AppConstants.CHAT_REMEMBER_DISMISSED_PINS, true) }
        assertFalse(store.isPinnedGiftDismissed(pin, "chan_a"))
        store.markPinnedGiftDismissed(pin, "chan_a")
        assertTrue(store.isPinnedGiftDismissed(pin, "chan_a"))

        context.prefs().edit { putBoolean(AppConstants.CHAT_REMEMBER_DISMISSED_PINS, false) }
        assertFalse(ChatBannerDismissalStore(context).isPinnedGiftDismissed(pin, "chan_a"))
    }

    @Test
    fun pinnedGiftIdDismissalIsChannelScoped() {
        val pinChanA = PinnedGift(id = "999", message = "Pinned A")
        val pinChanB = PinnedGift(id = "999", message = "Pinned B")

        store.markPinnedGiftDismissed(pinChanA, "chan_a")
        assertTrue(store.isPinnedGiftDismissed(pinChanA, "chan_a"))
        assertFalse(store.isPinnedGiftDismissed(pinChanB, "chan_b"))
    }

    @Test
    fun roundTripRealtimePinnedDismissalStaysDismissedOnInitialStateReopen() {
        val realtimePin = KickFeatureParsingUtils.parsePinnedGiftUpdate(
            "App\\Events\\PinnedMessageCreated",
            """
            {
              "duration": 60,
              "pinnedBy": { "id": "999", "username": "Mod" },
              "message": { "id": "pin-42", "content": "Sub goal active" }
            }
            """.trimIndent()
        )!!.pinnedGift!!

        store.markPinnedGiftDismissed(realtimePin, "streamer_one")

        val reopenedPin = KickFeatureParsingUtils.parsePinnedGiftUpdate(
            "initial_state",
            """
            {
              "pinned_message": {
                "pinned_by": { "id": "999", "username": "Mod" },
                "message": { "id": "pin-42", "content": "Sub goal active" }
              }
            }
            """.trimIndent()
        )!!.pinnedGift!!

        val reloaded = ChatBannerDismissalStore(context)
        assertTrue(reloaded.isPinnedGiftDismissed(reopenedPin, "streamer_one"))
    }
}
