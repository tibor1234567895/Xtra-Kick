package com.xtrakick.app.util.chat

import com.xtrakick.app.model.chat.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OptimisticChatTrackerTest {

    @Test fun slowHttpIsStillTrackedAfterLiveTtl() {
        var now = 1_000L
        val tracker = OptimisticChatTracker { now }
        tracker.register("pending:slow", null, "hi", "42", "alice", false, 0L)
        now += OptimisticChatTracker.LIVE_TTL_MS + 1
        assertNull(tracker.matchIncomingEcho(ChatMessage(id = "unrelated", userId = "99", message = "hi")))
        assertNotNull(tracker.onHttpFailure("pending:slow"))
        tracker.register("pending:slow2", null, "hi", "42", "alice", false, 0L)
        now += OptimisticChatTracker.LIVE_TTL_MS + 1
        assertNotNull(tracker.matchIncomingEcho(ChatMessage(id = "accepted", userId = "42", message = "hi")))
    }

    @Test
    fun knownServerIdDoesNotMatchAnotherMessageWithSameText() {
        val tracker = OptimisticChatTracker(nowProvider = { 1_000L })
        tracker.register("pending:1", null, "GG", "42", "alice", false, 0L)
        tracker.onHttpSuccess("pending:1", "expected")
        assertNull(tracker.matchIncomingEcho(ChatMessage(id = "other", userId = "42", message = "GG")))
        assertNotNull(tracker.matchIncomingEcho(ChatMessage(id = "expected", userId = "42", message = "GG")))
    }

    @Test
    fun normalLiveChatWaitsForEchoThenMatchesByServerMessageId() {
        var now = 1_000L
        val tracker = OptimisticChatTracker(nowProvider = { now })

        tracker.register(
            localId = "pending:1",
            replyPreviewLocalId = null,
            rawDisplayContent = "hello world",
            userId = "42",
            userLogin = "alice",
            delayedModeAtSend = false,
            delayMs = 0L,
        )

        val action = tracker.onHttpSuccess("pending:1", "srv-100")
        assertTrue(action is OptimisticChatTracker.HttpConfirmAction.WaitForEcho)

        now += 350L
        val match = tracker.matchIncomingEcho(
            ChatMessage(id = "srv-100", userId = "42", userLogin = "alice", message = "hello world")
        )
        assertNotNull(match)
        assertEquals("pending:1", match!!.entry.localId)
        assertFalse(match.keepInPlace)

        // Duplicate echo with same id must not match again.
        assertNull(
            tracker.matchIncomingEcho(
                ChatMessage(id = "srv-100", userId = "42", userLogin = "alice", message = "hello world")
            )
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
            delayedModeAtSend = false,
            delayMs = 0L,
        )

        now += 150L
        val match = tracker.matchIncomingEcho(
            ChatMessage(id = "srv-200", userId = "42", userLogin = "alice", message = "KEKW lol")
        )
        assertNotNull(match)
        assertEquals("pending:1", match!!.entry.localId)
        assertFalse(match.keepInPlace)

        val action = tracker.onHttpSuccess("pending:1", "srv-200")
        assertEquals(OptimisticChatTracker.HttpConfirmAction.AlreadyReconciled, action)
    }

    @Test
    fun ambiguousDuplicateEchoesWaitForHttpIds() {
        var now = 1_000L
        val tracker = OptimisticChatTracker(nowProvider = { now })

        tracker.register("pending:1", null, "KEKW", "42", "alice", delayedModeAtSend = false, delayMs = 0L)
        now += 50L
        tracker.register("pending:2", null, "KEKW", "42", "alice", delayedModeAtSend = false, delayMs = 0L)
        now += 50L
        tracker.register("pending:3", null, "KEKW", "42", "alice", delayedModeAtSend = false, delayMs = 0L)

        val first = tracker.matchIncomingEcho(ChatMessage(id = "srv-1", userId = "42", message = "KEKW"))
        val second = tracker.matchIncomingEcho(ChatMessage(id = "srv-2", userId = "42", message = "KEKW"))
        val third = tracker.matchIncomingEcho(ChatMessage(id = "srv-3", userId = "42", message = "KEKW"))

        assertNull(first)
        assertNull(second)
        assertNull(third)
        for (i in 1..3) {
            val action = tracker.onHttpSuccess("pending:$i", "srv-$i")
            assertTrue(action is OptimisticChatTracker.HttpConfirmAction.RemoveDuplicate)
            assertEquals("pending:$i", (action as OptimisticChatTracker.HttpConfirmAction.RemoveDuplicate).entry.localId)
        }
    }

    @Test
    fun otherUserSameTextDoesNotMatchPendingEntry() {
        val tracker = OptimisticChatTracker(nowProvider = { 1_000L })
        tracker.register("pending:1", null, "GG", "42", "alice", delayedModeAtSend = false, delayMs = 0L)

        assertNull(
            tracker.matchIncomingEcho(
                ChatMessage(id = "srv-99", userId = "99", userLogin = "bob", message = "GG")
            )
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
            delayedModeAtSend = true,
            delayMs = 5_000L,
        )

        val action = tracker.onHttpSuccess("pending:delay", "srv-delay-1")
        assertTrue(action is OptimisticChatTracker.HttpConfirmAction.ConfirmInPlaceNow)

        now += 4_800L
        val match = tracker.matchIncomingEcho(
            ChatMessage(id = "srv-delay-1", userId = "42", userLogin = "alice", message = "LMAO")
        )
        assertNotNull(match)
        assertTrue(match!!.keepInPlace)
        assertEquals("pending_reply:delay", match.entry.replyPreviewLocalId)
    }

    @Test
    fun echoFallbackTimeoutConfirmsInPlaceAndPreventsLateJump() {
        var now = 1_000L
        val tracker = OptimisticChatTracker(nowProvider = { now })

        tracker.register("pending:slow", null, "hi", "42", "alice", delayedModeAtSend = false, delayMs = 0L)
        assertTrue(tracker.onHttpSuccess("pending:slow", "srv-slow") is OptimisticChatTracker.HttpConfirmAction.WaitForEcho)

        now += OptimisticChatTracker.ECHO_FALLBACK_CONFIRM_MS
        val timedOut = tracker.onEchoFallbackTimeout("pending:slow")
        assertNotNull(timedOut)
        assertNull(tracker.onEchoFallbackTimeout("pending:slow"))

        now += 1_000L
        val lateEcho = tracker.matchIncomingEcho(
            ChatMessage(id = "srv-slow", userId = "42", userLogin = "alice", message = "hi")
        )
        assertNotNull(lateEcho)
        assertTrue(lateEcho!!.keepInPlace)
    }

    @Test
    fun httpFailureReturnsEntryForRollbackUnlessAlreadyConfirmedByEcho() {
        val tracker = OptimisticChatTracker(nowProvider = { 1_000L })

        tracker.register("pending:fail", "pending_reply:fail", "oops", "42", "alice", delayedModeAtSend = false, delayMs = 0L)
        val rolledBack = tracker.onHttpFailure("pending:fail")
        assertNotNull(rolledBack)
        assertEquals("pending_reply:fail", rolledBack!!.replyPreviewLocalId)
        assertNull(tracker.onHttpFailure("pending:fail"))

        // If echo beat HTTP and HTTP somehow errored later, do not roll back the confirmed message.
        tracker.register("pending:raced", null, "ok", "42", "alice", delayedModeAtSend = false, delayMs = 0L)
        assertNotNull(tracker.matchIncomingEcho(ChatMessage(id = "srv-ok", userId = "42", message = "ok")))
        assertNull(tracker.onHttpFailure("pending:raced"))
    }

    @Test
    fun expiredEntriesArePrunedAndClearEmptiesTracker() {
        var now = 1_000L
        val tracker = OptimisticChatTracker(nowProvider = { now })

        tracker.register("pending:old", null, "stale", "42", "alice", delayedModeAtSend = false, delayMs = 0L)
        tracker.onHttpSuccess("pending:old", "srv-old")
        now += OptimisticChatTracker.LIVE_TTL_MS + 1L
        assertNotNull(tracker.matchIncomingEcho(ChatMessage(id = "srv-old", userId = "42", message = "stale")))

        tracker.register("pending:new", null, "fresh", "42", "alice", delayedModeAtSend = false, delayMs = 0L)
        tracker.clear()
        assertNull(tracker.matchIncomingEcho(ChatMessage(id = "srv-new", userId = "42", message = "fresh")))
    }

    @Test
    fun concurrentRapidSendsReconcileWhenHttpCompletesOutOfOrder() {
        var now = 1_000L
        val tracker = OptimisticChatTracker(nowProvider = { now })

        tracker.register("pending:1", null, "KEKW", "42", "alice", delayedModeAtSend = false, delayMs = 0L)
        now += 20L
        tracker.register("pending:2", null, "KEKW", "42", "alice", delayedModeAtSend = false, delayMs = 0L)

        // Second HTTP request completes first with its server id.
        assertTrue(tracker.onHttpSuccess("pending:2", "srv-2") is OptimisticChatTracker.HttpConfirmAction.WaitForEcho)

        // Echo for srv-2 matches pending:2 by id, leaving pending:1 ready for srv-1.
        val match2 = tracker.matchIncomingEcho(ChatMessage(id = "srv-2", userId = "42", message = "KEKW"))
        assertEquals("pending:2", match2?.entry?.localId)

        val match1 = tracker.matchIncomingEcho(ChatMessage(id = "srv-1", userId = "42", message = "KEKW"))
        assertEquals("pending:1", match1?.entry?.localId)
        assertEquals(OptimisticChatTracker.HttpConfirmAction.AlreadyReconciled, tracker.onHttpSuccess("pending:1", "srv-1"))
    }

    @Test
    fun ambiguousEchoRemovesOnlyTheHttpIdentifiedPendingRow() {
        val tracker = OptimisticChatTracker(nowProvider = { 1_000L })

        // Echo arrives before HTTP2 succeeds and HTTP1 fails.
        tracker.register("pending:1", null, "KEKW", "42", "alice", delayedModeAtSend = false, delayMs = 0L)
        tracker.register("pending:2", null, "KEKW", "42", "alice", delayedModeAtSend = false, delayMs = 0L)
        assertNull(tracker.matchIncomingEcho(ChatMessage(id = "srv-2", userId = "42", message = "KEKW")))
        val actionA = tracker.onHttpSuccess("pending:2", "srv-2")
        assertTrue(actionA is OptimisticChatTracker.HttpConfirmAction.RemoveDuplicate)
        assertEquals("pending:2", (actionA as OptimisticChatTracker.HttpConfirmAction.RemoveDuplicate).entry.localId)
        assertNotNull(tracker.onHttpFailure("pending:1"))

        // The failed request may also finish before the successful one.
        tracker.register("pending:3", null, "KEKW", "42", "alice", delayedModeAtSend = false, delayMs = 0L)
        tracker.register("pending:4", null, "KEKW", "42", "alice", delayedModeAtSend = false, delayMs = 0L)
        assertNull(tracker.matchIncomingEcho(ChatMessage(id = "srv-4", userId = "42", message = "KEKW")))
        assertNotNull(tracker.onHttpFailure("pending:3"))
        val actionB = tracker.onHttpSuccess("pending:4", "srv-4")
        assertTrue(actionB is OptimisticChatTracker.HttpConfirmAction.RemoveDuplicate)
        assertEquals("pending:4", (actionB as OptimisticChatTracker.HttpConfirmAction.RemoveDuplicate).entry.localId)
    }

    @Test
    fun reversedEchoCannotHideAnotherSuccessfulSendWhenItsEchoIsLost() {
        for (delayed in listOf(false, true)) {
            val tracker = OptimisticChatTracker(nowProvider = { 1_000L })
            tracker.register("pending:1", null, "GG", "42", "alice", delayed, 5_000L)
            tracker.register("pending:2", null, "GG", "42", "alice", delayed, 5_000L)
            assertNull(tracker.matchIncomingEcho(ChatMessage(id = "srv-2", userId = "42", message = "GG")))

            val first = tracker.onHttpSuccess("pending:1", "srv-1")
            if (delayed) {
                assertTrue(first is OptimisticChatTracker.HttpConfirmAction.ConfirmInPlaceNow)
            } else {
                assertTrue(first is OptimisticChatTracker.HttpConfirmAction.WaitForEcho)
                assertEquals("srv-1", tracker.onEchoFallbackTimeout("pending:1")?.serverMessageId)
            }
            assertTrue(tracker.onHttpSuccess("pending:2", "srv-2") is OptimisticChatTracker.HttpConfirmAction.RemoveDuplicate)
            // A repeated echo must not claim the remaining request by content.
            assertNull(tracker.matchIncomingEcho(ChatMessage(id = "srv-2", userId = "42", message = "GG")))
            assertEquals("pending:1", tracker.matchIncomingEcho(ChatMessage(id = "srv-1", userId = "42", message = "GG"))?.entry?.localId)
        }
    }

    @Test
    fun delayedConfirmedEntrySurvivesRetainVisibleEntriesUntilEchoAndExpiresAfterTtl() {
        var now = 1_000L
        val tracker = OptimisticChatTracker(nowProvider = { now })
        tracker.register("pending:delay", null, "LMAO", "42", "alice", delayedModeAtSend = true, delayMs = 10_000L)
        assertTrue(tracker.onHttpSuccess("pending:delay", "srv-delay") is OptimisticChatTracker.HttpConfirmAction.ConfirmInPlaceNow)

        // Row scrolled past messageLimit before delayed echo arrived.
        tracker.retainVisibleEntries(emptySet())

        val match = tracker.matchIncomingEcho(ChatMessage(id = "srv-delay", userId = "42", message = "LMAO"))
        assertNotNull(match)
        assertTrue(match!!.keepInPlace)

        // A delayed confirmed entry whose echo never arrives expires cleanly after ttlMs.
        tracker.register("pending:lost", null, "LMAO", "42", "alice", delayedModeAtSend = true, delayMs = 10_000L)
        assertTrue(tracker.onHttpSuccess("pending:lost", "srv-lost") is OptimisticChatTracker.HttpConfirmAction.ConfirmInPlaceNow)
        now += 10_000L + OptimisticChatTracker.DELAYED_ECHO_GRACE_MS + 1L
        tracker.retainVisibleEntries(emptySet())
        assertNull(tracker.matchIncomingEcho(ChatMessage(id = "srv-lost", userId = "42", message = "LMAO")))
    }
}
