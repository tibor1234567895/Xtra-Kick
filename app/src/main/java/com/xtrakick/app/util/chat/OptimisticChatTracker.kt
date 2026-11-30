package com.xtrakick.app.util.chat

import com.xtrakick.app.model.chat.ChatMessage

/**
 * Tracks locally echoed (optimistic) outgoing chat messages so they can be:
 * - upgraded in-place when confirmed at the tail (or while Live Chat Delay is active),
 * - snapped to true server order when other confirmed messages landed first, or
 * - rolled back cleanly on HTTP send failure.
 */
internal class OptimisticChatTracker(
    private val nowProvider: () -> Long = System::currentTimeMillis,
) {
    data class Entry(
        val localId: String,
        val replyPreviewLocalId: String?,
        val normalizedContent: String,
        val userId: String?,
        val userLogin: String?,
        val createdAtMs: Long,
        val delayedModeAtSend: Boolean,
        val ttlMs: Long,
        var serverMessageId: String? = null,
        var httpConfirmed: Boolean = false,
        var confirmedInPlaceByHttp: Boolean = false,
        var reconciledByEcho: Boolean = false,
    )

    sealed class HttpConfirmAction {
        /** Already reconciled by Centrifugo echo before HTTP returned. */
        data object AlreadyReconciled : HttpConfirmAction()

        /** Live Chat Delay was active at send — brighten immediately and keep tracking for silent echo dedup. */
        data class ConfirmInPlaceNow(val entry: Entry) : HttpConfirmAction()

        /** Normal live chat — wait briefly for Centrifugo echo to land in true server order. */
        data class WaitForEcho(val entry: Entry) : HttpConfirmAction()
    }

    data class EchoMatch(
        val entry: Entry,
        /** True when the row was already confirmed in place (Live Chat Delay or HTTP timeout fallback). */
        val keepInPlace: Boolean,
    )

    private val lock = Any()
    private val entries = ArrayList<Entry>()

    fun register(
        localId: String,
        replyPreviewLocalId: String?,
        rawDisplayContent: String?,
        userId: String?,
        userLogin: String?,
        delayedModeAtSend: Boolean,
        delayMs: Long,
    ): Entry = synchronized(lock) {
        val now = nowProvider()
        pruneLocked(now)
        val ttlMs = if (delayedModeAtSend) {
            (delayMs.coerceAtLeast(0L) + DELAYED_ECHO_GRACE_MS).coerceAtMost(MAX_DELAYED_TTL_MS)
        } else {
            LIVE_TTL_MS
        }
        val entry = Entry(
            localId = localId,
            replyPreviewLocalId = replyPreviewLocalId,
            normalizedContent = normalizeContent(rawDisplayContent),
            userId = userId?.trim()?.takeIf { it.isNotBlank() },
            userLogin = userLogin?.trim()?.lowercase()?.takeIf { it.isNotBlank() },
            createdAtMs = now,
            delayedModeAtSend = delayedModeAtSend,
            ttlMs = ttlMs,
        )
        entries.add(entry)
        entry
    }

    fun onHttpSuccess(localId: String, serverMessageId: String?): HttpConfirmAction? = synchronized(lock) {
        val entry = entries.firstOrNull { it.localId == localId } ?: return null
        val normalizedServerId = serverMessageId?.trim()?.takeIf { it.isNotBlank() }
        if (normalizedServerId != null) {
            entry.serverMessageId = normalizedServerId
        }
        entry.httpConfirmed = true
        if (entry.reconciledByEcho) {
            entries.remove(entry)
            return HttpConfirmAction.AlreadyReconciled
        }
        return if (entry.delayedModeAtSend) {
            entry.confirmedInPlaceByHttp = true
            HttpConfirmAction.ConfirmInPlaceNow(entry)
        } else {
            HttpConfirmAction.WaitForEcho(entry)
        }
    }

    /**
     * Called after [ECHO_FALLBACK_CONFIRM_MS] in normal live chat if HTTP succeeded
     * but Centrifugo never echoed the message (e.g. socket reconnecting).
     */
    fun onEchoFallbackTimeout(localId: String): Entry? = synchronized(lock) {
        val entry = entries.firstOrNull { it.localId == localId } ?: return null
        if (entry.reconciledByEcho || !entry.httpConfirmed || entry.confirmedInPlaceByHttp) return null
        entry.confirmedInPlaceByHttp = true
        return entry
    }

    /**
     * Called when HTTP send fails. Returns the entry to roll back from the chat timeline,
     * or null if Centrifugo already confirmed it (or it was already cleared).
     */
    fun onHttpFailure(localId: String): Entry? = synchronized(lock) {
        val idx = entries.indexOfFirst { it.localId == localId }
        if (idx == -1) return null
        val entry = entries[idx]
        entries.removeAt(idx)
        return if (entry.reconciledByEcho) null else entry
    }

    /**
     * Attempts to match an incoming real-time server [ChatMessage] against a pending/confirmed local echo.
     */
    fun matchIncomingEcho(incoming: ChatMessage): EchoMatch? = synchronized(lock) {
        val now = nowProvider()
        pruneLocked(now)
        if (entries.isEmpty() || incoming.isReply) return null

        val incomingId = incoming.id?.trim()?.takeIf { it.isNotBlank() }
        val byIdIdx = if (incomingId != null) {
            entries.indexOfFirst { !it.reconciledByEcho && it.serverMessageId == incomingId }
        } else {
            -1
        }

        val matchedIdx = if (byIdIdx != -1) {
            byIdIdx
        } else {
            val normalizedIncoming = normalizeContent(incoming.message)
            entries.indexOfFirst { entry ->
                !entry.reconciledByEcho &&
                    (entry.serverMessageId == null || incomingId == null) &&
                    matchesSender(entry, incoming) &&
                    entry.normalizedContent == normalizedIncoming
            }
        }
        if (matchedIdx == -1) return null

        val entry = entries[matchedIdx]
        entry.reconciledByEcho = true
        if (incomingId != null) {
            entry.serverMessageId = incomingId
        }
        val keepInPlace = entry.delayedModeAtSend || entry.confirmedInPlaceByHttp
        if (entry.httpConfirmed) {
            entries.removeAt(matchedIdx)
        }
        return EchoMatch(
            entry = entry,
            keepInPlace = keepInPlace,
        )
    }

    fun retainVisibleEntries(messageIds: Set<String>) = synchronized(lock) {
        entries.removeAll { it.localId !in messageIds && it.serverMessageId !in messageIds }
    }

    fun clear() = synchronized(lock) {
        entries.clear()
    }

    private fun pruneLocked(now: Long) {
        entries.removeAll { it.reconciledByEcho && now - it.createdAtMs > it.ttlMs }
    }

    private fun matchesSender(entry: Entry, incoming: ChatMessage): Boolean {
        val incomingUserId = incoming.userId?.trim()?.takeIf { it.isNotBlank() }
        if (entry.userId != null && incomingUserId != null) {
            return entry.userId == incomingUserId
        }
        val incomingLogin = (incoming.userLogin ?: incoming.userName)?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
        return entry.userLogin != null && incomingLogin != null && entry.userLogin == incomingLogin
    }

    companion object {
        const val LIVE_TTL_MS = 20_000L
        const val DELAYED_ECHO_GRACE_MS = 20_000L
        const val MAX_DELAYED_TTL_MS = 150_000L
        const val ECHO_FALLBACK_CONFIRM_MS = 2_500L

        internal fun normalizeContent(raw: String?): String {
            if (raw.isNullOrBlank()) return ""
            return raw.trim().replace(WHITESPACE_REGEX, " ")
        }

        private val WHITESPACE_REGEX = Regex("\\s+")
    }
}
