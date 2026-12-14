package com.xtrakick.app.ui.chat

import androidx.fragment.app.Fragment
import com.xtrakick.app.model.chat.Badge
import com.xtrakick.app.model.chat.ChatMessage
import com.xtrakick.app.model.chat.Reply
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Random

@Config(application = android.app.Application::class)
@RunWith(RobolectricTestRunner::class)
class ReplyAndMessageDialogAdapterTest {

    private fun testRenderConfig(): DialogChatRenderConfig = DialogChatRenderConfig(
        localChatEmotes = emptyList(),
        thirdPartyEmotes = emptyList(),
        globalBadges = emptyList(),
        channelBadges = emptyList(),
        namePaints = emptyList(),
        stvBadges = emptyList(),
        personalEmoteSets = emptyMap(),
        stvUsers = emptyList(),
        enableTimestamps = false,
        timestampFormat = null,
        firstMsgVisibility = 0,
        firstChatMsg = "First",
        redeemedChatMsg = "Redeemed",
        redeemedNoMsg = "Redeemed",
        rewardChatMsg = "Reward",
        imageClick = { _, _, _, _, _, _, _ -> },
        useRandomColors = false,
        useReadableColors = false,
        isLightTheme = false,
        nameDisplay = "1",
        useBoldNames = false,
        showNamePaints = false,
        showStvBadges = false,
        showKickBadges = false,
        showPersonalEmotes = false,
        enableAlternatingLineShadows = true,
        alternatingLineShadowStrength = 50,
        showSystemMessageEmotes = false,
        chatUrl = null,
        getEmoteBytes = null,
        fragment = Fragment(),
        backgroundColor = 0,
        messageTextSize = 14f,
        emoteSize = 24,
        badgeSize = 18,
        emoteQuality = "1",
        animateGifs = false,
        animatedEmoteFps = 30,
        enableOverlayEmotes = false,
        random = Random(1L),
        userColors = HashMap(),
        savedColors = HashMap(),
        savedLocalChatEmotes = mutableMapOf(),
        savedLocalBadges = mutableMapOf(),
        savedLocalEmotes = mutableMapOf(),
        loggedInUser = null,
    )

    @Test
    fun historyConnectsEarlierBatchAndKeepsOlderRowsAtLiveLimit() {
        val selected = ChatMessage(id = "selected", timestamp = 4L, reply = Reply(threadParentId = "root"))
        val buffered = ChatMessage(id = "buffered", timestamp = 6L, reply = Reply(threadParentId = "child"))
        val adapter = ReplyClickedChatAdapter(listOf(selected, buffered), testRenderConfig(), selected)
        val child = ChatMessage(id = "child", timestamp = 3L, reply = Reply(threadParentId = "branch"))
        val unrelated = ChatMessage(id = "other", reply = Reply(threadParentId = "unknown"))
        val first = ChatViewModel.ThreadPage(emptyList(), "older", unmatchedReplies = listOf(child, unrelated))
        assertFalse(adapter.mergeHistory(first, limit = 1))
        val root = ChatMessage(id = "root", timestamp = 1L)
        val branch = ChatMessage(id = "branch", timestamp = 2L, reply = Reply(threadParentId = "root"))
        assertTrue(adapter.mergeHistory(ChatViewModel.ThreadPage(listOf(root, branch), null), limit = 1))
        assertEquals(listOf("root", "branch", "child", "selected", "buffered"), adapter.messages.map { it.id })
        assertSame(selected, adapter.selectedMessage)
        adapter.applyLiveMessage(ChatMessage(id = "live", timestamp = 5L, reply = Reply(threadParentId = "root")), 1)
        assertEquals(listOf("root", "branch", "child", "buffered", "live"), adapter.messages.map { it.id })
    }

    @Test
    fun replyAdapterMergeIsIdempotentWithSyntheticRootAndUpgradesRealRoot() {
        val m2 = ChatMessage(
            id = "m2",
            userLogin = "bob",
            userName = "Bob",
            message = "me next",
            reply = Reply(threadParentId = "m1", userLogin = "alice", userName = "Alice", message = "storage unit"),
            timestamp = 2000L,
        )
        val adapter = ReplyClickedChatAdapter(listOf(m2), testRenderConfig(), m2)
        assertEquals(listOf("m1", "m2"), adapter.messages.map { it.id })
        val syntheticRef = adapter.messages[0]
        adapter.selectedMessage = syntheticRef

        val unrelated = ChatMessage(id = "u1", userLogin = "carol", message = "noise", timestamp = 2500L)
        assertFalse(adapter.mergeMessages(listOf(unrelated), limit = 600))
        assertSame(syntheticRef, adapter.messages[0])

        assertFalse(adapter.mergeMessages(listOf(m2), limit = 600))
        assertSame(syntheticRef, adapter.messages[0])

        val realM1 = ChatMessage(id = "m1", userId = "42", userLogin = "alice", userName = "Alice", message = "storage unit", timestamp = 1000L)
        assertTrue(adapter.mergeMessages(listOf(realM1), limit = 600))
        assertSame(realM1, adapter.messages[0])
        assertSame(realM1, adapter.selectedMessage)
        assertFalse(adapter.hasUnresolvedParent())
        assertEquals(1000L, adapter.resolvedRootTimestamp())
    }

    @Test
    fun replyAdapterTracksMultiTurnLiveChainOptimisticConfirmationAndNullLoginGuard() {
        val m1 = ChatMessage(id = "m1", userLogin = "alice", userName = "Alice", message = "start", timestamp = 1000L)
        val m2 = ChatMessage(
            id = "m2",
            userLogin = "bob",
            userName = "Bob",
            message = "reply",
            reply = Reply(threadParentId = "m1", userLogin = "alice", userName = "Alice", message = "start"),
            timestamp = 2000L,
        )
        val adapter = ReplyClickedChatAdapter(listOf(m1, m2), testRenderConfig(), m2)

        // Pending message with null userLogin must NOT match a different userName whose userLogin is also null.
        val pendingNullLogin = ChatMessage(
            id = "pending:local-0",
            userLogin = null,
            userName = "Alice",
            message = "same text",
            reply = Reply(threadParentId = "m2"),
            timestamp = 2500L,
            isPending = true,
        )
        assertNotNull(adapter.applyLiveMessage(pendingNullLogin, limit = 600))
        val differentUserSameText = ChatMessage(
            id = "m-other",
            userLogin = null,
            userName = "Charlie",
            message = "same text",
            reply = Reply(threadParentId = "m2"),
            timestamp = 2600L,
            isPending = false,
        )
        assertFalse(adapter.updateMessage(differentUserSameText))
        assertEquals("pending:local-0", adapter.messages.last().id)

        // Optimistic pending reply confirmed with real server ID "m3".
        val pendingM3 = ChatMessage(
            id = "pending:local-1",
            userLogin = "alice",
            userName = "Alice",
            message = "back to you",
            reply = Reply(threadParentId = "m2", userLogin = "bob", userName = "Bob", message = "reply"),
            timestamp = 3000L,
            isPending = true,
        )
        assertNotNull(adapter.applyLiveMessage(pendingM3, limit = 600))
        val confirmedM3 = pendingM3.copyContent(id = "m3", isPending = false)
        adapter.selectedMessage = pendingM3
        assertTrue(adapter.updateMessage(confirmedM3))
        assertSame(confirmedM3, adapter.selectedMessage)
        assertTrue(adapter.messages.any { it === confirmedM3 })

        // Subsequent live reply to confirmed "m3" is recognized via registered server ID.
        val m4 = ChatMessage(
            id = "m4",
            userLogin = "bob",
            userName = "Bob",
            message = "got it",
            reply = Reply(threadParentId = "m3", userLogin = "alice", userName = "Alice", message = "back to you"),
            timestamp = 4000L,
        )
        assertNotNull(adapter.applyLiveMessage(m4, limit = 600))
        assertSame(m4, adapter.messages.last())
    }

    @Test
    fun reconstructedFallbackSeedResolvesToExactRealInstanceInBothAdapters() {
        val badges = listOf(Badge(setId = "subscriber", version = "12", title = "Subscriber"))
        val m1 = ChatMessage(id = "m1", userId = "1", userLogin = "alice", userName = "Alice", message = "hi", timestamp = 1000L)
        val m2 = ChatMessage(
            id = "m2",
            userId = "2",
            userLogin = "bob",
            userName = "Bob",
            message = "hello",
            badges = badges,
            reply = Reply(threadParentId = "m1", userLogin = "alice", userName = "Alice", message = "hi"),
            timestamp = 2000L,
        )
        val reconstructedStub = ChatMessage(
            id = "m2",
            userId = "2",
            userLogin = "bob",
            userName = "Bob",
            message = "hello",
            badges = null,
            reply = Reply(threadParentId = "m1"),
            timestamp = 2000L,
        )

        val replyAdapter = ReplyClickedChatAdapter(listOf(m1, m2), testRenderConfig(), reconstructedStub)
        assertSame(m2, replyAdapter.selectedMessage)
        assertEquals(1, replyAdapter.messages.indexOf(replyAdapter.selectedMessage))

        val messageAdapter = MessageClickedChatAdapter(
            sourceMessagesProvider = { listOf(m1, m2) },
            config = testRenderConfig(),
            replyClick = {},
            selectedMessage = reconstructedStub,
        )
        assertSame(m2, messageAdapter.selectedMessage)
        assertEquals(badges, messageAdapter.selectedMessage?.badges)
        assertEquals(0, messageAdapter.messages.indexOf(messageAdapter.selectedMessage))
    }

    @Test
    fun messageAdapterPairsQuotePreviewsEvictsSafelyAndRebuildsFromLiveProvider() {
        val m1 = ChatMessage(id = "m1", userId = "1", userLogin = "alice", userName = "Alice", message = "hi", timestamp = 1000L)
        val preview = ChatMessage(
            isReply = true,
            reply = Reply(threadParentId = "m1", userLogin = "alice", userName = "Alice", message = "hi"),
            replyParent = m1,
            timestamp = 2000L,
        )
        val m2 = ChatMessage(
            id = "m2",
            userId = "2",
            userLogin = "bob",
            userName = "Bob",
            message = "hello alice",
            reply = preview.reply,
            timestamp = 2000L,
        )
        val liveSource = mutableListOf(m1, preview, m2)

        val adapter = MessageClickedChatAdapter(
            sourceMessagesProvider = { liveSource },
            config = testRenderConfig(),
            replyClick = {},
            selectedMessage = m2,
        )
        assertEquals(2, adapter.messages.size)
        assertTrue(adapter.messages[0].isReply)
        assertSame(m2, adapter.messages[1])

        // Duplicate batch append is ignored; overflow strictly respects limit without leaving lone preview.
        assertEquals(null, adapter.appendMessages(listOf(preview, m2), limit = 3))

        val m3 = ChatMessage(id = "m3", userId = "2", userLogin = "bob", userName = "Bob", message = "third", timestamp = 3000L)
        val m4 = ChatMessage(id = "m4", userId = "2", userLogin = "bob", userName = "Bob", message = "fourth", timestamp = 4000L)
        val m5 = ChatMessage(id = "m5", userId = "2", userLogin = "bob", userName = "Bob", message = "fifth", timestamp = 5000L)
        assertNotNull(adapter.appendMessages(listOf(m3, m4, m5), limit = 2))
        assertEquals(listOf("m4", "m5"), adapter.messages.map { it.id })

        // Limit = 1 with paired preview keeps only the real message and never exceeds limit.
        val p6 = ChatMessage(isReply = true, reply = Reply(threadParentId = "m1", message = "hi"), timestamp = 6000L)
        val m6 = ChatMessage(id = "m6", userId = "2", userLogin = "bob", userName = "Bob", message = "sixth", reply = p6.reply, timestamp = 6000L)
        assertNotNull(adapter.appendLiveMessage(m6, p6, limit = 1))
        assertEquals(listOf("m6"), adapter.messages.map { it.id })

        // Optimistic confirmation updates pending message and returns selectedChanged = true.
        val pendingM7 = ChatMessage(id = "pending:7", userId = "2", userLogin = "bob", userName = "Bob", message = "pending msg", timestamp = 7000L, isPending = true)
        assertNotNull(adapter.appendLiveMessage(pendingM7, null, limit = 10))
        adapter.selectedMessage = pendingM7
        val confirmedM7 = pendingM7.copyContent(id = "m7", isPending = false)
        assertTrue(adapter.updateMessage(confirmedM7))
        assertSame(confirmedM7, adapter.selectedMessage)
        assertSame(confirmedM7, adapter.messages.last())

        // Mute -> unmute rebuilds from live source provider.
        liveSource.add(m3)
        adapter.applyMutedState(true)
        assertTrue(adapter.messages.isEmpty())
        adapter.applyMutedState(false)
        assertEquals(3, adapter.messages.size)
        assertSame(m3, adapter.messages.last())
    }

    @Test
    fun localDialogVisualParityIgnoresMainChatSlotsAndGroupsQuoteBlocks() {
        val preview = ChatMessage(
            isReply = true,
            reply = Reply(threadParentId = "p1", message = "orig"),
            timestamp = 1000L,
        ).apply { visualParitySlot = 10 }
        val reply = ChatMessage(
            id = "m1",
            message = "reply",
            reply = Reply(threadParentId = "p1", message = "orig"),
            timestamp = 1000L,
        ).apply { visualParitySlot = 10 }
        val second = ChatMessage(id = "m2", message = "second", timestamp = 2000L).apply { visualParitySlot = 14 }
        val third = ChatMessage(id = "m3", message = "third", timestamp = 3000L).apply { visualParitySlot = 22 }

        val list = listOf(preview, reply, second, third)
        val tracker = DialogChatRenderConfig.LocalParityTracker(list)
        assertEquals(0, tracker.slotAt(0))
        assertEquals(0, tracker.slotAt(1))
        assertEquals(1, tracker.slotAt(2))
        assertEquals(2, tracker.slotAt(3))

        // Head eviction keeps remaining rows' parity slots stable (no stripe flip).
        tracker.evictHead(2)
        assertEquals(1, tracker.slotAt(0))
        assertEquals(2, tracker.slotAt(1))

        // Prepending older rows preserves existing slots.
        val older = ChatMessage(id = "m0", message = "older", timestamp = 500L)
        tracker.prepend(listOf(older, second, third), insertedCount = 1)
        assertEquals(0, tracker.slotAt(0))
        assertEquals(1, tracker.slotAt(1))
        assertEquals(2, tracker.slotAt(2))
    }

    @Test
    fun messageAdapterUpgradesStubsAndDeduplicatesLiveMessages() {
        val stub = ChatMessage(id = "m1", userId = "2", userLogin = "bob", userName = "Bob", message = "hi", timestamp = 1000L)
        val adapter = MessageClickedChatAdapter(
            sourceMessagesProvider = { emptyList() },
            config = testRenderConfig(),
            replyClick = {},
            selectedMessage = stub,
        )
        assertSame(stub, adapter.selectedMessage)

        // Duplicate stub live message is rejected without growing list.
        assertEquals(null, adapter.appendLiveMessage(stub.copyContent(id = "m1"), null, limit = 10))
        assertEquals(1, adapter.messages.size)

        // Richer message with same ID upgrades stub & selectedMessage in place.
        val rich = ChatMessage(
            id = "m1",
            userId = "2",
            userLogin = "bob",
            userName = "Bob",
            message = "hi",
            color = "#123456",
            fullMsg = "raw-m1",
            timestamp = 1000L,
        )
        assertTrue(adapter.prependMessages(listOf(rich), limit = 10))
        assertEquals(1, adapter.messages.size)
        assertSame(rich, adapter.selectedMessage)
        assertSame(rich, adapter.messages[0])
    }

    @Test
    fun replyAdapterReselectsOnHeadEvictionAndSynthesizesGrandparentOnLiveUpgrade() {
        val m2 = ChatMessage(
            id = "m2",
            userId = "2",
            userLogin = "bob",
            message = "second",
            reply = Reply(threadParentId = "m1", userLogin = "alice", message = "first"),
            timestamp = 2000L,
        )
        val adapter = ReplyClickedChatAdapter(
            sourceMessages = listOf(m2),
            config = testRenderConfig(),
            selectedMessage = m2,
        )
        assertEquals(listOf("m1", "m2"), adapter.messages.map { it.id })

        // Live arrival of m1 which itself replies to m0 upgrades m1 AND synthesizes m0.
        val realM1WithParent = ChatMessage(
            id = "m1",
            userId = "1",
            userLogin = "alice",
            message = "first",
            reply = Reply(threadParentId = "m0", userLogin = "rooter", message = "zero"),
            timestamp = 1000L,
        )
        val upgradeRes = adapter.applyLiveMessage(realM1WithParent, limit = 10)
        assertNotNull(upgradeRes)
        assertEquals(listOf("m0", "m1", "m2"), adapter.messages.map { it.id })

        // Evicting selectedMessage from head selects a remaining message instead of dangling.
        adapter.selectedMessage = adapter.messages.first()
        val m3 = ChatMessage(
            id = "m3",
            userId = "3",
            userLogin = "carol",
            message = "third",
            reply = Reply(threadParentId = "m2"),
            timestamp = 3000L,
        )
        val evictResult = adapter.applyLiveMessage(m3, limit = 3) as ReplyClickedChatAdapter.LiveUpdateResult.Inserted
        assertTrue(evictResult.removedFromStart)
        assertTrue(evictResult.selectedChanged)
        assertEquals(0, evictResult.reselectedPreExistingIndex)
        assertEquals(listOf("m1", "m2", "m3"), adapter.messages.map { it.id })
        assertTrue(adapter.messages.any { it === adapter.selectedMessage })
    }

    @Test
    fun messageAdapterEvictionAtLimitOneKeepsSelectedNonNullAndMuteRebuildsParity() {
        val m1 = ChatMessage(id = "m1", userId = "2", userLogin = "bob", userName = "Bob", message = "first", timestamp = 1000L)
        val m2 = ChatMessage(id = "m2", userId = "2", userLogin = "bob", userName = "Bob", message = "second", timestamp = 2000L)
        val source = mutableListOf(m1, m2)
        val adapter = MessageClickedChatAdapter(
            sourceMessagesProvider = { source },
            config = testRenderConfig(),
            replyClick = {},
            selectedMessage = m1,
        )
        // Limit = 1 evicts m1 and must reselect incoming m3 (never null).
        val m3 = ChatMessage(id = "m3", userId = "2", userLogin = "bob", userName = "Bob", message = "third", timestamp = 3000L)
        assertNotNull(adapter.appendLiveMessage(m3, null, limit = 1))
        assertSame(m3, adapter.selectedMessage)

        // Mute -> unmute rebuilds parity tracker cleanly.
        adapter.applyMutedState(true)
        assertTrue(adapter.messages.isEmpty())
        adapter.applyMutedState(false)
        assertEquals(2, adapter.messages.size)
        val tracker = org.robolectric.util.ReflectionHelpers.getField<DialogChatRenderConfig.LocalParityTracker>(adapter, "parityTracker")
        assertEquals(0, tracker.slotAt(0))
        assertEquals(1, tracker.slotAt(1))
    }

    @Test
    fun maxHeightRecyclerViewRespectsTighterParentMeasureSpec() {
        val rv = com.xtrakick.app.ui.view.MaxHeightRecyclerView(org.robolectric.RuntimeEnvironment.getApplication())
        rv.layoutManager = androidx.recyclerview.widget.LinearLayoutManager(rv.context)
        rv.maxHeightPx = 500
        val wSpec = android.view.View.MeasureSpec.makeMeasureSpec(400, android.view.View.MeasureSpec.EXACTLY)
        val tighterParentHSpec = android.view.View.MeasureSpec.makeMeasureSpec(220, android.view.View.MeasureSpec.EXACTLY)
        rv.measure(wSpec, tighterParentHSpec)
        assertEquals(220, rv.measuredHeight)
    }
}
