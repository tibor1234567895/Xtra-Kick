package com.xtrakick.app.util.chat

import com.xtrakick.app.model.chat.ChatMessage

internal fun matchesTargetMessageId(messageId: String?, targetId: String?): Boolean {
    if (messageId.isNullOrBlank() || targetId.isNullOrBlank()) return false
    if (messageId.equals(targetId, ignoreCase = true)) return true
    return messageId.length >= 8 && targetId.length >= 8 &&
        (messageId.endsWith(":$targetId", ignoreCase = true) || targetId.endsWith(":$messageId", ignoreCase = true))
}

/**
 * Tracks locally echoed (optimistic) outgoing chat messages so they can be:
 * - confirmed in-place immediately on HTTP success and silently updated with server metadata on echo,
 * - reconciled in-place when the server echo arrives before HTTP completes, or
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
        val ttlMs: Long,
        var serverMessageId: String? = null,
        var httpConfirmed: Boolean = false,
        var reconciledByEcho: Boolean = false,
        val replyToMessageId: String? = null,
        val emoteIds: List<String> = emptyList(),
    )

    sealed class HttpConfirmAction {
        /** Already reconciled by Centrifugo echo before HTTP returned. */
        data object AlreadyReconciled : HttpConfirmAction()

        /** HTTP send succeeded — confirm in place immediately and keep tracking for silent echo dedup. */
        data class ConfirmInPlaceNow(val entry: Entry) : HttpConfirmAction()

        /** Another pending entry already reconciled this server id — remove this duplicate pending row. */
        data class RemoveDuplicate(val entry: Entry) : HttpConfirmAction()
    }

    data class EchoResolution(val message: ChatMessage, val entry: Entry? = null)

    private data class DeferredEcho(val message: ChatMessage, val candidateIds: Set<String>)

    private val lock = Any()
    private val entries = ArrayList<Entry>()
    private val recentReconciledServerIds = LinkedHashSet<String>()
    private val deferredEchoes = ArrayList<DeferredEcho>()

    fun register(
        localId: String,
        replyPreviewLocalId: String?,
        rawDisplayContent: String?,
        userId: String?,
        userLogin: String?,
        delayMs: Long = 0L,
        replyToMessageId: String? = null,
        emoteIds: List<String> = emptyList(),
    ): Entry = synchronized(lock) {
        val now = nowProvider()
        pruneLocked(now)
        val ttlMs = if (delayMs > 0L) {
            (delayMs + DELAYED_ECHO_GRACE_MS).coerceAtMost(MAX_DELAYED_TTL_MS)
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
            ttlMs = ttlMs,
            replyToMessageId = replyToMessageId?.trim()?.takeIf { it.isNotBlank() },
            emoteIds = emoteIds,
        )
        entries.add(entry)
        entry.copy()
    }

    fun onHttpSuccess(localId: String, serverMessageId: String?): HttpConfirmAction? = synchronized(lock) {
        val idx = entries.indexOfFirst { it.localId == localId }
        if (idx == -1) return null
        val entry = entries[idx]
        val normalizedServerId = serverMessageId?.trim()?.takeIf { it.isNotBlank() }
        if (entry.reconciledByEcho) {
            if (normalizedServerId != null) {
                entry.serverMessageId = normalizedServerId
            }
            entry.httpConfirmed = true
            entries.removeAt(idx)
            return HttpConfirmAction.AlreadyReconciled
        }
        if (normalizedServerId != null) {
            val claimedByOther = entries.indexOfFirst {
                it.localId != localId && it.reconciledByEcho && it.serverMessageId == normalizedServerId
            }
            if (claimedByOther != -1 || normalizedServerId in recentReconciledServerIds) {
                entries.removeAt(idx)
                if (claimedByOther != -1) {
                    val otherIdx = if (claimedByOther > idx) claimedByOther - 1 else claimedByOther
                    entries[otherIdx].httpConfirmed = true
                    entries.removeAt(otherIdx)
                }
                return HttpConfirmAction.RemoveDuplicate(
                    entry.copy(serverMessageId = normalizedServerId, httpConfirmed = true)
                )
            }
            entry.serverMessageId = normalizedServerId
        }
        entry.httpConfirmed = true
        return HttpConfirmAction.ConfirmInPlaceNow(entry.copy())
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
        return if (entry.reconciledByEcho) null else entry.copy()
    }

    /** A null result keeps the echo queued until the candidate sends can be disambiguated. */
    fun matchIncomingEcho(incoming: ChatMessage): EchoResolution? = synchronized(lock) {
        pruneLocked(nowProvider())
        val incomingId = incoming.id?.trim()?.takeIf { it.isNotBlank() }
        if (entries.isEmpty() || incoming.isReply || incomingId in recentReconciledServerIds) {
            return EchoResolution(incoming)
        }
        findByServerId(incomingId)?.let { return reconcileLocked(incoming, incomingId, it) }

        val candidates = findByContent(incoming, incomingId)
        if (candidates.isEmpty()) return EchoResolution(incoming)

        val ambiguous = candidates.size > 1 && candidates.any { !it.httpConfirmed }
        if (ambiguous || deferredEchoes.any { echo -> candidates.any { it.localId in echo.candidateIds } }) {
            deferredEchoes.add(DeferredEcho(incoming, candidates.mapTo(mutableSetOf()) { it.localId }))
            return null
        }
        reconcileLocked(incoming, incomingId, preferredContentMatch(candidates))
    }

    fun drainDeferredEchoes(): List<EchoResolution> = synchronized(lock) {
        val resolved = mutableListOf<EchoResolution>()
        val iterator = deferredEchoes.iterator()
        while (iterator.hasNext()) {
            val (incoming, candidateIds) = iterator.next()
            val incomingId = incoming.id?.trim()?.takeIf { it.isNotBlank() }
            val exact = findByServerId(incomingId)?.takeIf { it.localId in candidateIds }
            val candidates = if (exact == null) findByContent(incoming, incomingId, candidateIds) else emptyList()
            if (candidates.any { !it.httpConfirmed }) continue
            resolved.add(reconcileLocked(incoming, incomingId, exact ?: preferredContentMatch(candidates)))
            iterator.remove()
        }
        resolved
    }

    fun markDeferredMessagesDeleted(matches: (ChatMessage) -> Boolean) = synchronized(lock) {
        deferredEchoes.replaceAll { echo ->
            if (matches(echo.message)) echo.copy(message = echo.message.copyContent(isDeleted = true)) else echo
        }
    }

    private fun findByServerId(id: String?): Entry? =
        id?.let { entries.firstOrNull { entry -> !entry.reconciledByEcho && entry.serverMessageId == id } }

    private fun preferredContentMatch(candidates: List<Entry>): Entry? =
        candidates.firstOrNull { it.replyToMessageId == null && it.emoteIds.isEmpty() }
            ?: candidates.firstOrNull { it.replyToMessageId == null }
            ?: candidates.firstOrNull { it.emoteIds.isEmpty() }
            ?: candidates.firstOrNull()

    private fun findByContent(incoming: ChatMessage, id: String?, candidateIds: Set<String>? = null): List<Entry> {
        val content = normalizeContent(incoming.message)
        val replyTarget = incoming.reply?.threadParentId?.trim()?.takeIf { it.isNotBlank() }
        val emoteIds = incoming.emotes.orEmpty().mapNotNull { it.id }
        val now = nowProvider()
        return entries.filter { entry ->
            !entry.reconciledByEcho &&
                (candidateIds == null || entry.localId in candidateIds) &&
                (id == null || entry.serverMessageId == null) &&
                (!entry.httpConfirmed || now - entry.createdAtMs <= entry.ttlMs) &&
                entry.normalizedContent == content &&
                (replyTarget == null || matchesTargetMessageId(entry.replyToMessageId, replyTarget)) &&
                (emoteIds.isEmpty() || entry.emoteIds == emoteIds) &&
                matchesSender(entry, incoming)
        }
    }

    private fun reconcileLocked(incoming: ChatMessage, incomingId: String?, entry: Entry?): EchoResolution {
        if (entry == null) return EchoResolution(incoming)
        entry.reconciledByEcho = true
        if (incomingId != null) {
            entry.serverMessageId = incomingId
            recordReconciledServerIdLocked(incomingId)
        }
        val snapshot = entry.copy()
        if (entry.httpConfirmed) {
            entries.remove(entry)
        }
        return EchoResolution(incoming, snapshot)
    }

    fun retainVisibleEntries(messageIds: Set<String>) = synchronized(lock) {
        val now = nowProvider()
        entries.removeAll { entry ->
            val keepForEchoDedup = entry.httpConfirmed &&
                !entry.reconciledByEcho &&
                now - entry.createdAtMs <= entry.ttlMs
            !keepForEchoDedup && entry.localId !in messageIds && entry.serverMessageId !in messageIds
        }
    }

    fun clear() = synchronized(lock) {
        entries.clear()
        recentReconciledServerIds.clear()
        deferredEchoes.clear()
    }

    private fun recordReconciledServerIdLocked(serverId: String) {
        recentReconciledServerIds.remove(serverId)
        recentReconciledServerIds.add(serverId)
        while (recentReconciledServerIds.size > MAX_RECENT_RECONCILED_IDS) {
            val iterator = recentReconciledServerIds.iterator()
            if (iterator.hasNext()) {
                val _ = iterator.next()
                iterator.remove()
            } else {
                break
            }
        }
    }

    private fun pruneLocked(now: Long) {
        entries.removeAll {
            (it.reconciledByEcho || (it.httpConfirmed && it.serverMessageId == null)) &&
                now - it.createdAtMs > it.ttlMs
        }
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
        private const val MAX_RECENT_RECONCILED_IDS = 64

        internal fun normalizeContent(raw: String?): String {
            if (raw.isNullOrBlank()) return ""
            return raw.trim().replace(WHITESPACE_REGEX, " ")
        }

        private val WHITESPACE_REGEX = Regex("\\s+")
    }
}
