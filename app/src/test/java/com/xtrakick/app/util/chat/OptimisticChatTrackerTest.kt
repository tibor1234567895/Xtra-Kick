package com.xtrakick.app.util.chat

import com.xtrakick.app.model.chat.ChatMessage
import com.xtrakick.app.model.chat.ChatEmote
import com.xtrakick.app.model.chat.Reply
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OptimisticChatTrackerTest {

    @Test fun slowHttpIsStillTrackedAfterLiveTtl() {
        var now = 1_000L
        val tracker = OptimisticChatTracker { now }
        tracker.register("pending:slow", null, "hi", "42", "alice")
        now += OptimisticChatTracker.LIVE_TTL_MS + 1
        assertNull(tracker.matchIncomingEcho(ChatMessage(id = "unrelated", userId = "99", message = "hi"))!!.entry)
        assertNotNull(tracker.onHttpFailure("pending:slow"))
        tracker.register("pending:slow2", null, "hi", "42", "alice")
        now += OptimisticChatTracker.LIVE_TTL_MS + 1
        assertNotNull(tracker.matchIncomingEcho(ChatMessage(id = "accepted", userId = "42", message = "hi"))!!.entry)
    }

    @Test
    fun knownServerIdDoesNotMatchAnotherMessageWithSameText() {
        val tracker = OptimisticChatTracker(nowProvider = { 1_000L })
        tracker.register("pending:1", null, "GG", "42", "alice")
        tracker.onHttpSuccess("pending:1", "expected")
        assertNull(tracker.matchIncomingEcho(ChatMessage(id = "other", userId = "42", message = "GG"))!!.entry)
        assertNotNull(tracker.matchIncomingEcho(ChatMessage(id = "expected", userId = "42", message = "GG"))!!.entry)
    }

    @Test
    fun normalLiveChatConfirmsImmediatelyOnHttpThenMatchesByServerMessageId() {
        var now = 1_000L
        val tracker = OptimisticChatTracker(nowProvider = { now })

        tracker.register(
            localId = "pending:1",
            replyPreviewLocalId = null,
            rawDisplayContent = "hello world",
            userId = "42",
            userLogin = "alice",
        )

        val action = tracker.onHttpSuccess("pending:1", "srv-100")
        assertTrue(action is OptimisticChatTracker.HttpConfirmAction.ConfirmInPlaceNow)

        now += 350L
        val match = tracker.matchIncomingEcho(
            ChatMessage(id = "srv-100", userId = "42", userLogin = "alice", message = "hello world")
        )
        assertNotNull(match)
        assertEquals("pending:1", match?.entry?.localId)

        // Duplicate echo with same id must not match again.
        assertNull(
            tracker.matchIncomingEcho(
                ChatMessage(id = "srv-100", userId = "42", userLogin = "alice", message = "hello world")
            )!!.entry
        )
    }

    @Test
    fun echoBeforeHttpReconcilesByContentAndMakesHttpSuccessANoOp() {
        var now = 1_000L
        val tracker = OptimisticChatTracker(nowProvider = { now })

        tracker.register(
            localId = "pending:1",
            replyPreviewLocalId = null,
            rawDisplayContent = "  KEKW   lol ",
            userId = "42",
            userLogin = "Alice",
        )

        now += 150L
        val match = tracker.matchIncomingEcho(
            ChatMessage(id = "srv-200", userId = "42", userLogin = "alice", message = "KEKW lol")
        )
        assertNotNull(match)
        assertEquals("pending:1", match?.entry?.localId)

        val action = tracker.onHttpSuccess("pending:1", "srv-200")
        assertEquals(OptimisticChatTracker.HttpConfirmAction.AlreadyReconciled, action)
    }

    @Test
    fun ambiguousDuplicateEchoesWaitForHttpIds() {
        var now = 1_000L
        val tracker = OptimisticChatTracker(nowProvider = { now })

        tracker.register("pending:1", null, "KEKW", "42", "alice")
        now += 50L
        tracker.register("pending:2", null, "KEKW", "42", "alice")
        now += 50L
        tracker.register("pending:3", null, "KEKW", "42", "alice")

        val first = tracker.matchIncomingEcho(ChatMessage(id = "srv-1", userId = "42", message = "KEKW"))
        val second = tracker.matchIncomingEcho(ChatMessage(id = "srv-2", userId = "42", message = "KEKW"))
        val third = tracker.matchIncomingEcho(ChatMessage(id = "srv-3", userId = "42", message = "KEKW"))

        assertNull(first)
        assertNull(second)
        assertNull(third)
        for (i in 3 downTo 1) {
            val action = tracker.onHttpSuccess("pending:$i", "srv-$i")
            assertTrue(action is OptimisticChatTracker.HttpConfirmAction.ConfirmInPlaceNow)
            val echo = tracker.drainDeferredEchoes().single()
            assertEquals("srv-$i", echo.message.id)
            assertEquals("pending:$i", echo.entry?.localId)
        }
    }

    @Test
    fun earlyAcknowledgmentWithoutIdWaitsForReversedEchoes() {
        val tracker = OptimisticChatTracker(nowProvider = { 1_000L })

        tracker.register("pending:1", null, "KEKW", "42", "alice")
        assertTrue(tracker.onHttpSuccess("pending:1", null) is OptimisticChatTracker.HttpConfirmAction.ConfirmInPlaceNow)
        tracker.register("pending:2", null, "KEKW", "42", "alice")

        val secondEcho = ChatMessage(id = "srv-2", userId = "42", message = "KEKW")
        val firstEcho = ChatMessage(id = "srv-1", userId = "42", message = "KEKW")
        assertNull(tracker.matchIncomingEcho(secondEcho))
        assertNull(tracker.matchIncomingEcho(firstEcho))
        assertTrue(tracker.drainDeferredEchoes().isEmpty())

        assertTrue(tracker.onHttpSuccess("pending:2", "srv-2") is OptimisticChatTracker.HttpConfirmAction.ConfirmInPlaceNow)
        assertEquals(
            listOf("srv-2" to "pending:2", "srv-1" to "pending:1"),
            tracker.drainDeferredEchoes().map { it.message.id to it.entry?.localId },
        )
    }

    @Test
    fun twoIdlessAcknowledgmentsSettleDeferredEchoesOnceEach() {
        val tracker = OptimisticChatTracker(nowProvider = { 1_000L })
        tracker.register("pending:1", null, "GG", "42", "alice")
        tracker.register("pending:2", null, "GG", "42", "alice")
        tracker.onHttpSuccess("pending:2", null)
        assertNull(tracker.matchIncomingEcho(ChatMessage(id = "srv-1", userId = "42", message = "GG")))
        assertNull(tracker.matchIncomingEcho(ChatMessage(id = "srv-2", userId = "42", message = "GG")))
        tracker.onHttpSuccess("pending:1", null)

        assertEquals(
            listOf("pending:1", "pending:2"),
            tracker.drainDeferredEchoes().map { it.entry?.localId },
        )
        assertTrue(tracker.drainDeferredEchoes().isEmpty())
    }

    @Test
    fun replyParentAndNativeEmoteIdentityDisambiguateReversedEchoes() {
        val tracker = OptimisticChatTracker()
        tracker.register("pending:1", "preview:1", "GG", "42", "alice", replyToMessageId = "parent-1", emoteIds = listOf("1"))
        tracker.register("pending:2", "preview:2", "GG", "42", "alice", replyToMessageId = "parent-2", emoteIds = listOf("1"))
        tracker.register("pending:3", "preview:3", "GG", "42", "alice", replyToMessageId = "parent-1", emoteIds = listOf("2"))
        tracker.onHttpSuccess("pending:1", null)
        tracker.onHttpSuccess("pending:3", null)

        fun echo(id: String, replyTarget: String, emoteId: String) = ChatMessage(
            id = id,
            userId = "42",
            message = "GG",
            emotes = listOf(ChatEmote(id = emoteId)),
            reply = Reply(threadParentId = replyTarget),
        )

        assertEquals("pending:2", tracker.matchIncomingEcho(echo("srv-2", "parent-2", "1"))?.entry?.localId)
        assertEquals("pending:3", tracker.matchIncomingEcho(echo("srv-3", "parent-1", "2"))?.entry?.localId)
        assertEquals("pending:1", tracker.matchIncomingEcho(echo("srv-1", "room:parent-1", "1"))?.entry?.localId)
        assertEquals(OptimisticChatTracker.HttpConfirmAction.AlreadyReconciled, tracker.onHttpSuccess("pending:2", null))
    }

    @Test
    fun plainAndReplyWithIdenticalTextUseTheirOwnRowsWithIdlessAcknowledgments() {
        val tracker = OptimisticChatTracker()
        tracker.register("pending:reply", "preview:reply", "GG", "42", "alice", replyToMessageId = "parent")
        tracker.register("pending:plain", null, "GG", "42", "alice")
        tracker.onHttpSuccess("pending:reply", null)
        tracker.onHttpSuccess("pending:plain", null)

        val plain = ChatMessage(id = "srv-plain", userId = "42", message = "GG")
        val reply = ChatMessage(id = "srv-reply", userId = "42", message = "GG", reply = Reply(threadParentId = "parent"))
        assertEquals("pending:plain", tracker.matchIncomingEcho(plain)?.entry?.localId)
        assertEquals("pending:reply", tracker.matchIncomingEcho(reply)?.entry?.localId)
    }

    @Test
    fun exactEchoAfterTtlStillMatchesAVisibleAcknowledgedRow() {
        var now = 1_000L
        val tracker = OptimisticChatTracker { now }
        tracker.register("pending:1", null, "GG", "42", "alice")
        tracker.onHttpSuccess("pending:1", "srv-1")
        now += OptimisticChatTracker.LIVE_TTL_MS + 1
        tracker.retainVisibleEntries(setOf("srv-1"))

        assertEquals("pending:1", tracker.matchIncomingEcho(ChatMessage(id = "srv-1", userId = "42", message = "GG"))?.entry?.localId)
    }

    @Test
    fun otherUserSameTextDoesNotMatchPendingEntry() {
        val tracker = OptimisticChatTracker(nowProvider = { 1_000L })
        tracker.register("pending:1", null, "GG", "42", "alice")

        assertNull(
            tracker.matchIncomingEcho(
                ChatMessage(id = "srv-99", userId = "99", userLogin = "bob", message = "GG")
            )!!.entry
        )
    }

    @Test
    fun liveChatDelayConfirmsImmediatelyOnHttpAndSilentlyReconcilesInPlace() {
        var now = 1_000L
        val tracker = OptimisticChatTracker(nowProvider = { now })

        tracker.register(
            localId = "pending:delay",
            replyPreviewLocalId = "pending_reply:delay",
            rawDisplayContent = "LMAO",
            userId = "42",
            userLogin = "alice",
            delayMs = 5_000L,
        )

        val action = tracker.onHttpSuccess("pending:delay", "srv-delay-1")
        assertTrue(action is OptimisticChatTracker.HttpConfirmAction.ConfirmInPlaceNow)

        now += 4_800L
        val match = tracker.matchIncomingEcho(
            ChatMessage(id = "srv-delay-1", userId = "42", userLogin = "alice", message = "LMAO")
        )
        assertNotNull(match)
        assertEquals("pending_reply:delay", match?.entry?.replyPreviewLocalId)
    }

    @Test
    fun httpFailureReturnsEntryForRollbackUnlessAlreadyConfirmedByEcho() {
        val tracker = OptimisticChatTracker(nowProvider = { 1_000L })

        tracker.register("pending:fail", "pending_reply:fail", "oops", "42", "alice")
        val rolledBack = tracker.onHttpFailure("pending:fail")
        assertNotNull(rolledBack)
        assertEquals("pending_reply:fail", rolledBack!!.replyPreviewLocalId)
        assertNull(tracker.onHttpFailure("pending:fail"))

        // If echo beat HTTP and HTTP somehow errored later, do not roll back the confirmed message.
        tracker.register("pending:raced", null, "ok", "42", "alice")
        assertNotNull(tracker.matchIncomingEcho(ChatMessage(id = "srv-ok", userId = "42", message = "ok"))!!.entry)
        assertNull(tracker.onHttpFailure("pending:raced"))
    }

    @Test
    fun expiredEntriesArePrunedAndClearEmptiesTracker() {
        var now = 1_000L
        val tracker = OptimisticChatTracker(nowProvider = { now })

        tracker.register("pending:old", null, "stale", "42", "alice")
        tracker.onHttpSuccess("pending:old", "srv-old")
        now += OptimisticChatTracker.LIVE_TTL_MS + 1L
        tracker.retainVisibleEntries(emptySet())
        assertNull(tracker.matchIncomingEcho(ChatMessage(id = "srv-old", userId = "42", message = "stale"))!!.entry)

        tracker.register("pending:new", null, "fresh", "42", "alice")
        tracker.clear()
        assertNull(tracker.matchIncomingEcho(ChatMessage(id = "srv-new", userId = "42", message = "fresh"))!!.entry)
    }

    @Test
    fun concurrentRapidSendsReconcileWhenHttpCompletesOutOfOrder() {
        var now = 1_000L
        val tracker = OptimisticChatTracker(nowProvider = { now })

        tracker.register("pending:1", null, "KEKW", "42", "alice")
        now += 20L
        tracker.register("pending:2", null, "KEKW", "42", "alice")

        // Second HTTP request completes first with its server id.
        assertTrue(tracker.onHttpSuccess("pending:2", "srv-2") is OptimisticChatTracker.HttpConfirmAction.ConfirmInPlaceNow)

        // Echo for srv-2 matches pending:2 by id, leaving pending:1 ready for srv-1.
        val match2 = tracker.matchIncomingEcho(ChatMessage(id = "srv-2", userId = "42", message = "KEKW"))
        assertEquals("pending:2", match2?.entry?.localId)

        val match1 = tracker.matchIncomingEcho(ChatMessage(id = "srv-1", userId = "42", message = "KEKW"))
        assertEquals("pending:1", match1?.entry?.localId)
        assertEquals(OptimisticChatTracker.HttpConfirmAction.AlreadyReconciled, tracker.onHttpSuccess("pending:1", "srv-1"))
    }

    @Test
    fun ambiguousEchoReconcilesOnlyTheHttpIdentifiedRow() {
        val tracker = OptimisticChatTracker(nowProvider = { 1_000L })

        // Echo arrives before HTTP2 succeeds and HTTP1 fails.
        tracker.register("pending:1", null, "KEKW", "42", "alice")
        tracker.register("pending:2", null, "KEKW", "42", "alice")
        assertNull(tracker.matchIncomingEcho(ChatMessage(id = "srv-2", userId = "42", message = "KEKW")))
        val actionA = tracker.onHttpSuccess("pending:2", "srv-2")
        assertTrue(actionA is OptimisticChatTracker.HttpConfirmAction.ConfirmInPlaceNow)
        assertEquals("pending:2", tracker.drainDeferredEchoes().single().entry?.localId)
        assertNotNull(tracker.onHttpFailure("pending:1"))

        // The failed request may also finish before the successful one.
        tracker.register("pending:3", null, "KEKW", "42", "alice")
        tracker.register("pending:4", null, "KEKW", "42", "alice")
        assertNull(tracker.matchIncomingEcho(ChatMessage(id = "srv-4", userId = "42", message = "KEKW")))
        assertNotNull(tracker.onHttpFailure("pending:3"))
        assertTrue(tracker.drainDeferredEchoes().isEmpty())
        val actionB = tracker.onHttpSuccess("pending:4", "srv-4")
        assertTrue(actionB is OptimisticChatTracker.HttpConfirmAction.ConfirmInPlaceNow)
        assertEquals("pending:4", tracker.drainDeferredEchoes().single().entry?.localId)
    }

    @Test
    fun reversedEchoCannotHideAnotherSuccessfulSendWhenItsEchoIsLost() {
        for (delayMs in listOf(0L, 5_000L)) {
            val tracker = OptimisticChatTracker(nowProvider = { 1_000L })
            tracker.register("pending:1", null, "GG", "42", "alice", delayMs = delayMs)
            tracker.register("pending:2", null, "GG", "42", "alice", delayMs = delayMs)
            assertNull(tracker.matchIncomingEcho(ChatMessage(id = "srv-2", userId = "42", message = "GG")))

            val first = tracker.onHttpSuccess("pending:1", "srv-1")
            assertTrue(first is OptimisticChatTracker.HttpConfirmAction.ConfirmInPlaceNow)
            assertTrue(tracker.onHttpSuccess("pending:2", "srv-2") is OptimisticChatTracker.HttpConfirmAction.ConfirmInPlaceNow)
            assertEquals("pending:2", tracker.drainDeferredEchoes().single().entry?.localId)
            // A repeated echo must not claim the remaining request by content.
            assertNull(tracker.matchIncomingEcho(ChatMessage(id = "srv-2", userId = "42", message = "GG"))!!.entry)
            assertEquals("pending:1", tracker.matchIncomingEcho(ChatMessage(id = "srv-1", userId = "42", message = "GG"))?.entry?.localId)
        }
    }

    @Test
    fun confirmedEntrySurvivesRetainVisibleEntriesUntilEchoAndExpiresAfterTtl() {
        var now = 1_000L
        val tracker = OptimisticChatTracker(nowProvider = { now })
        tracker.register("pending:delay", null, "LMAO", "42", "alice", delayMs = 10_000L)
        assertTrue(tracker.onHttpSuccess("pending:delay", "srv-delay") is OptimisticChatTracker.HttpConfirmAction.ConfirmInPlaceNow)

        // Row scrolled past messageLimit before delayed echo arrived.
        tracker.retainVisibleEntries(emptySet())

        val match = tracker.matchIncomingEcho(ChatMessage(id = "srv-delay", userId = "42", message = "LMAO"))
        assertNotNull(match?.entry)

        // A confirmed entry whose echo never arrives expires cleanly after ttlMs.
        tracker.register("pending:lost", null, "LMAO", "42", "alice", delayMs = 10_000L)
        assertTrue(tracker.onHttpSuccess("pending:lost", "srv-lost") is OptimisticChatTracker.HttpConfirmAction.ConfirmInPlaceNow)
        now += 10_000L + OptimisticChatTracker.DELAYED_ECHO_GRACE_MS + 1L
        tracker.retainVisibleEntries(emptySet())
        assertNull(tracker.matchIncomingEcho(ChatMessage(id = "srv-lost", userId = "42", message = "LMAO"))!!.entry)
    }
}
