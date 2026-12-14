package com.xtrakick.app.util.chat

import com.xtrakick.app.model.chat.ChatMessage
import com.xtrakick.app.model.chat.Reply
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatReplyThreadUtilsTest {

    @Test
    fun resolvesFullTwoWayKickConversationFromAnyMessageInChain() {
        val m1 = ChatMessage(id = "m1", userLogin = "alice", userName = "Alice", message = "going to need a storage unit", timestamp = 1000L)
        val m2 = ChatMessage(
            id = "m2",
            userLogin = "bob",
            userName = "Bob",
            message = "me next",
            reply = Reply(threadParentId = "m1", userLogin = "alice", userName = "Alice", message = m1.message),
            timestamp = 2000L,
        )
        val m3 = ChatMessage(
            id = "m3",
            userLogin = "alice",
            userName = "Alice",
            message = "haha true",
            reply = Reply(threadParentId = "m2", userLogin = "bob", userName = "Bob", message = m2.message),
            timestamp = 3000L,
        )
        val m4 = ChatMessage(
            id = "m4",
            userLogin = "bob",
            userName = "Bob",
            message = "see you there",
            reply = Reply(threadParentId = "m3", userLogin = "alice", userName = "Alice", message = m3.message),
            timestamp = 4000L,
        )
        val unrelated = ChatMessage(id = "u1", userLogin = "carol", userName = "Carol", message = "unrelated", timestamp = 2500L)
        val quotePreview = ChatMessage(isReply = true, reply = m2.reply, replyParent = m1, timestamp = 2000L)

        val candidates = listOf(m1, quotePreview, m2, unrelated, m3, m4)

        for (selected in listOf(m1, m2, m3, m4)) {
            val state = ChatReplyThreadUtils.resolveThread(candidates, selected)
            assertEquals(listOf("m1", "m2", "m3", "m4"), state.messages.map { it.id })
            assertNull(state.syntheticRoot)
            assertFalse(ChatReplyThreadUtils.hasUnresolvedParent(state.messages))
            assertEquals(1000L, ChatReplyThreadUtils.resolvedRootTimestamp(state.messages))
            assertTrue(setOf("m1", "m2", "m3", "m4").all { it in state.threadIds })
        }
    }

    @Test
    fun synthesizesQuotedRootWhenOriginalMessageScrolledOutOfBuffer() {
        val m2 = ChatMessage(
            id = "m2",
            userLogin = "bob",
            userName = "Bob",
            message = "me next",
            reply = Reply(threadParentId = "m1", userLogin = "alice", userName = "Alice", message = "going to need a storage unit"),
            timestamp = 2000L,
        )
        val m3 = ChatMessage(
            id = "m3",
            userLogin = "alice",
            userName = "Alice",
            message = "haha true",
            reply = Reply(threadParentId = "m2", userLogin = "bob", userName = "Bob", message = "me next"),
            timestamp = 3000L,
        )

        val state = ChatReplyThreadUtils.resolveThread(listOf(m2, m3), m2)

        assertEquals(listOf("m1", "m2", "m3"), state.messages.map { it.id })
        assertNotNull(state.syntheticRoot)
        assertEquals("m1", state.syntheticRoot?.id)
        assertEquals("Alice", state.syntheticRoot?.userName)
        assertEquals("going to need a storage unit", state.syntheticRoot?.message)
        assertTrue(ChatReplyThreadUtils.hasUnresolvedParent(state.messages, state.syntheticRoot))
        assertNull(ChatReplyThreadUtils.resolvedRootTimestamp(state.messages, state.syntheticRoot))
    }

    @Test
    fun reusesPreviousSyntheticInstanceWhenUnchanged() {
        val m2 = ChatMessage(
            id = "m2",
            userLogin = "bob",
            userName = "Bob",
            message = "me next",
            reply = Reply(threadParentId = "m1", userLogin = "alice", userName = "Alice", message = "hello"),
            timestamp = 2000L,
        )
        val first = ChatReplyThreadUtils.resolveThread(listOf(m2), m2)
        val second = ChatReplyThreadUtils.resolveThread(
            candidates = listOf(m2),
            selectedMessage = m2,
            extraSeedIds = first.threadIds,
            previousSynthetic = first.syntheticRoot,
        )

        assertNotNull(first.syntheticRoot)
        assertSame(first.syntheticRoot, second.syntheticRoot)
        assertSame(first.messages[0], second.messages[0])
    }

    @Test
    fun replacesSyntheticRootAndFindsEarlierAncestorAcrossHistoryPages() {
        val m2 = ChatMessage(
            id = "m2",
            userLogin = "bob",
            userName = "Bob",
            message = "me next",
            reply = Reply(threadParentId = "m1", userLogin = "alice", userName = "Alice", message = "storage unit"),
            timestamp = 2000L,
        )
        val m3 = ChatMessage(
            id = "m3",
            userLogin = "alice",
            userName = "Alice",
            message = "haha true",
            reply = Reply(threadParentId = "m2", userLogin = "bob", userName = "Bob", message = "me next"),
            timestamp = 3000L,
        )

        val initial = ChatReplyThreadUtils.resolveThread(listOf(m3), m3)
        assertEquals(listOf("m2", "m3"), initial.messages.map { it.id })
        assertNotNull(initial.syntheticRoot)

        val afterPage1 = ChatReplyThreadUtils.resolveThread(
            candidates = listOf(m3, m2),
            selectedMessage = m3,
            extraSeedIds = initial.threadIds,
        )
        assertEquals(listOf("m1", "m2", "m3"), afterPage1.messages.map { it.id })
        assertEquals("m1", afterPage1.syntheticRoot?.id)
        assertTrue("m1" in afterPage1.threadIds)

        val realM1 = ChatMessage(
            id = "m1",
            userId = "42",
            userLogin = "alice",
            userName = "Alice",
            message = "storage unit",
            timestamp = 1000L,
        )
        val page2Filtered = ChatReplyThreadUtils.resolveThread(
            candidates = listOf(realM1),
            selectedMessage = null,
            extraSeedIds = afterPage1.threadIds,
            includeSyntheticRoot = false,
        )
        assertEquals(listOf("m1"), page2Filtered.messages.map { it.id })

        val merged = ChatReplyThreadUtils.resolveThread(
            candidates = listOf(m3, m2) + page2Filtered.messages,
            selectedMessage = m3,
            extraSeedIds = afterPage1.threadIds,
        )
        assertEquals(listOf("m1", "m2", "m3"), merged.messages.map { it.id })
        assertNull(merged.syntheticRoot)
        assertEquals("42", merged.messages.first().userId)
    }

    @Test
    fun includesBranchingRepliesToSameParentInChronologicalOrder() {
        val m1 = ChatMessage(id = "m1", userLogin = "alice", message = "question", timestamp = 1000L)
        val m2 = ChatMessage(id = "m2", userLogin = "bob", message = "answer 1", reply = Reply(threadParentId = "m1"), timestamp = 2000L)
        val m5 = ChatMessage(id = "m5", userLogin = "dave", message = "answer 2", reply = Reply(threadParentId = "m1"), timestamp = 1500L)

        val state = ChatReplyThreadUtils.resolveThread(listOf(m2, m1, m5), m2)
        assertEquals(listOf("m1", "m5", "m2"), state.messages.map { it.id })
    }

    @Test
    fun ordersNullTimestampParentBeforeTimestampedChild() {
        val parent = ChatMessage(id = "m1", userLogin = "alice", message = "root without timestamp", timestamp = null)
        val child = ChatMessage(
            id = "m2",
            userLogin = "bob",
            message = "reply",
            reply = Reply(threadParentId = "m1", userLogin = "alice", message = "root without timestamp"),
            timestamp = 2000L,
        )

        val state = ChatReplyThreadUtils.resolveThread(listOf(child, parent), child)
        assertEquals(listOf("m1", "m2"), state.messages.map { it.id })
        assertNull(state.syntheticRoot)
    }

    @Test
    fun insertsMissingIntermediateAncestorBeforeItsChildNotBeforeEarlierRealRoot() {
        val m1 = ChatMessage(id = "m1", userLogin = "alice", message = "first", timestamp = 1000L)
        val m3 = ChatMessage(
            id = "m3",
            userLogin = "alice",
            message = "third",
            reply = Reply(threadParentId = "m2", userLogin = "bob", userName = "Bob", message = "deleted middle"),
            timestamp = 3000L,
        )

        val state = ChatReplyThreadUtils.resolveThread(
            candidates = listOf(m1, m3),
            selectedMessage = m3,
            extraSeedIds = setOf("m1", "m2", "m3"),
        )
        assertEquals(listOf("m1", "m2", "m3"), state.messages.map { it.id })
        assertEquals("m2", state.syntheticRoot?.id)
    }

    @Test
    fun handlesCyclesSelfRepliesEmptyMetadataAndQuotePreviewSeedSafely() {
        val selfReply = ChatMessage(
            id = "s1",
            userLogin = "alice",
            message = "self",
            reply = Reply(threadParentId = "s1"),
            timestamp = 1000L,
        )
        val selfState = ChatReplyThreadUtils.resolveThread(listOf(selfReply), selfReply)
        assertEquals(listOf("s1"), selfState.messages.map { it.id })
        assertNull(selfState.syntheticRoot)
        assertFalse(ChatReplyThreadUtils.hasUnresolvedParent(selfState.messages))

        val cycA = ChatMessage(id = "a", userLogin = "alice", message = "A", reply = Reply(threadParentId = "b"), timestamp = null)
        val cycB = ChatMessage(id = "b", userLogin = "bob", message = "B", reply = Reply(threadParentId = "a"), timestamp = null)
        val cycState = ChatReplyThreadUtils.resolveThread(listOf(cycA, cycB), cycA)
        assertEquals(setOf("a", "b"), cycState.messages.map { it.id }.toSet())
        assertNull(cycState.syntheticRoot)

        val emptyQuote = ChatMessage(
            id = "m2",
            userLogin = "bob",
            message = "reply",
            reply = Reply(threadParentId = "missing"),
            timestamp = 2000L,
        )
        val emptyState = ChatReplyThreadUtils.resolveThread(listOf(emptyQuote), emptyQuote)
        assertEquals(listOf("m2"), emptyState.messages.map { it.id })
        assertNull(emptyState.syntheticRoot)

        val previewSeed = ChatMessage(isReply = true, reply = Reply(threadParentId = "m1", userLogin = "alice", message = "hi"))
        val realReply = ChatMessage(id = "m2", userLogin = "bob", message = "yo", reply = previewSeed.reply, timestamp = 2000L)
        val previewState = ChatReplyThreadUtils.resolveThread(listOf(previewSeed, realReply), previewSeed)
        assertEquals(listOf("m1", "m2"), previewState.messages.map { it.id })
        assertEquals("m1", previewState.syntheticRoot?.id)
    }

    @Test
    fun ordersParentBeforeChildEvenWithEqualTimestampsOrNullMiddleNode() {
        // Same-second out-of-order [child, parent] must still place parent first.
        val parent = ChatMessage(id = "p1", userLogin = "alice", message = "parent", timestamp = 2000L)
        val child = ChatMessage(
            id = "c1",
            userLogin = "bob",
            message = "child",
            reply = Reply(threadParentId = "p1", userLogin = "alice", message = "parent"),
            timestamp = 2000L,
        )
        val sameSecond = ChatReplyThreadUtils.resolveThread(listOf(child, parent), child)
        assertEquals(listOf("p1", "c1"), sameSecond.messages.map { it.id })

        // Null-timestamp middle node A(1000) <- P(null) <- C(1000) must sort [A, P, C].
        val a = ChatMessage(id = "a", userLogin = "alice", message = "root", timestamp = 1000L)
        val p = ChatMessage(
            id = "p",
            userLogin = "bob",
            message = "middle",
            reply = Reply(threadParentId = "a", userLogin = "alice", message = "root"),
            timestamp = null,
        )
        val c = ChatMessage(
            id = "c",
            userLogin = "carol",
            message = "leaf",
            reply = Reply(threadParentId = "p", userLogin = "bob", message = "middle"),
            timestamp = 1000L,
        )
        val nullMiddle = ChatReplyThreadUtils.resolveThread(listOf(c, p, a), c)
        assertEquals(listOf("a", "p", "c"), nullMiddle.messages.map { it.id })
    }

    @Test
    fun upgradesStrippedSeedStubWhenRicherRealMessageArrives() {
        val stub = ChatMessage(id = "m1", userLogin = "alice", message = "hi", timestamp = 1000L)
        val rich = ChatMessage(
            id = "m1",
            userLogin = "alice",
            message = "hi",
            color = "#00FF00",
            badges = emptyList(),
            fullMsg = "raw",
            timestamp = 1000L,
        )
        val state = ChatReplyThreadUtils.resolveThread(listOf(stub, rich), stub)
        assertEquals(1, state.messages.size)
        assertEquals("#00FF00", state.messages[0].color)
        assertEquals("raw", state.messages[0].fullMsg)
    }

    @Test
    fun isRicherMessageNeverResurrectsDeletedOrDowngradesConfirmedMessages() {
        val deleted = ChatMessage(id = "m1", userLogin = "alice", message = "removed", isDeleted = true, timestamp = 1000L)
        val nonDeletedWithExtras = ChatMessage(
            id = "m1",
            userLogin = "alice",
            message = "removed",
            isDeleted = false,
            color = "#00FF00",
            fullMsg = "raw",
            timestamp = 1000L,
        )
        assertFalse(ChatReplyThreadUtils.isRicherMessage(deleted, nonDeletedWithExtras))
        assertTrue(ChatReplyThreadUtils.isRicherMessage(nonDeletedWithExtras, deleted))

        val confirmed = ChatMessage(id = "m2", userLogin = "bob", message = "ok", isPending = false, timestamp = 2000L)
        val pendingWithExtras = ChatMessage(
            id = "m2",
            userLogin = "bob",
            message = "ok",
            isPending = true,
            color = "#FF0000",
            timestamp = 2000L,
        )
        assertFalse(ChatReplyThreadUtils.isRicherMessage(confirmed, pendingWithExtras))
    }
}
