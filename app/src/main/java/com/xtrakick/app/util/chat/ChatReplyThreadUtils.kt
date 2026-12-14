package com.xtrakick.app.util.chat

import com.xtrakick.app.model.chat.ChatMessage

internal object ChatReplyThreadUtils {

    data class ThreadState(
        val messages: List<ChatMessage>,
        val threadIds: Set<String>,
        val syntheticRoot: ChatMessage?,
    )

    fun messageKey(message: ChatMessage): String =
        message.id?.takeIf { it.isNotBlank() }
            ?: "${message.timestamp}:${message.userLogin}:${message.message}:${message.systemMsg}"

    fun seedIdsFor(selectedMessage: ChatMessage?, extraSeedIds: Set<String> = emptySet()): Set<String> {
        val seeds = LinkedHashSet<String>(extraSeedIds.size + 2)
        extraSeedIds.forEach { if (it.isNotBlank()) seeds.add(it) }
        selectedMessage?.id?.takeIf { it.isNotBlank() }?.let(seeds::add)
        selectedMessage?.reply?.threadParentId?.takeIf { it.isNotBlank() }?.let(seeds::add)
        return seeds
    }

    /**
     * Returns true when any message in [messages] references a parent ID not present as a real
     * message in [messages] (excluding [syntheticRoot]).
     */
    fun hasUnresolvedParent(messages: List<ChatMessage>, syntheticRoot: ChatMessage? = null): Boolean {
        val realIds = HashSet<String>(messages.size)
        for (msg in messages) {
            if (!msg.isReply && msg !== syntheticRoot) {
                msg.id?.takeIf { it.isNotBlank() }?.let(realIds::add)
            }
        }
        return messages.any { msg ->
            if (msg.isReply || msg === syntheticRoot) return@any false
            val parentId = msg.reply?.threadParentId?.takeIf { it.isNotBlank() } ?: return@any false
            parentId != msg.id && parentId !in realIds
        }
    }

    /**
     * Returns the timestamp of the resolved real thread root (when every parent reference is
     * resolved and the earliest real message has a timestamp), or null if the root is still missing.
     */
    fun resolvedRootTimestamp(messages: List<ChatMessage>, syntheticRoot: ChatMessage? = null): Long? {
        if (messages.isEmpty() || hasUnresolvedParent(messages, syntheticRoot)) return null
        return messages.firstOrNull { !it.isReply && it !== syntheticRoot }?.timestamp
    }

    /**
     * Collects the connected reply conversation containing [selectedMessage] / [extraSeedIds]
     * in O(N) time by traversing Kick parent-child links both upward (to the root) and downward
     * (to all transitive replies).
     *
     * Ordering guarantees parents precede children even when a real parent has a null timestamp,
     * and any synthesized missing parent is inserted directly before its earliest referencing child.
     */
    fun resolveThread(
        candidates: List<ChatMessage>,
        selectedMessage: ChatMessage?,
        extraSeedIds: Set<String> = emptySet(),
        includeSyntheticRoot: Boolean = true,
        previousSynthetic: ChatMessage? = null,
    ): ThreadState {
        val realCandidates = ArrayList<ChatMessage>(candidates.size + 1)
        val candidateIndexByKey = HashMap<String, Int>(candidates.size + 1)
        val parentById = HashMap<String, String>()
        val childrenByParentId = HashMap<String, MutableList<String>>()

        fun recordParentLink(msg: ChatMessage) {
            val id = msg.id?.takeIf { it.isNotBlank() } ?: return
            val parentId = msg.reply?.threadParentId?.takeIf { it.isNotBlank() } ?: return
            if (parentId != id) {
                parentById[id] = parentId
                val children = childrenByParentId.getOrPut(parentId) { mutableListOf() }
                if (id !in children) children.add(id)
            }
        }

        fun indexMessage(msg: ChatMessage) {
            if (msg.isReply) return
            val key = messageKey(msg)
            val existingIdx = candidateIndexByKey[key]
            if (existingIdx != null) {
                if (isRicherMessage(realCandidates[existingIdx], msg)) {
                    realCandidates[existingIdx] = msg
                    recordParentLink(msg)
                }
                return
            }
            candidateIndexByKey[key] = realCandidates.size
            realCandidates.add(msg)
            recordParentLink(msg)
        }

        candidates.forEach(::indexMessage)
        if (selectedMessage != null && !selectedMessage.isReply) {
            indexMessage(selectedMessage)
        }

        val visitedIds = LinkedHashSet<String>()
        val queue = ArrayDeque<String>()
        fun enqueue(id: String?) {
            if (!id.isNullOrBlank() && visitedIds.add(id)) {
                queue.addLast(id)
            }
        }

        seedIdsFor(selectedMessage, extraSeedIds).forEach(::enqueue)

        while (queue.isNotEmpty()) {
            val currentId = queue.removeFirst()
            parentById[currentId]?.let(::enqueue)
            childrenByParentId[currentId]?.forEach(::enqueue)
        }

        val matched = ArrayList<ChatMessage>()
        val presentIds = HashSet<String>()
        for (msg in realCandidates) {
            val id = msg.id?.takeIf { it.isNotBlank() }
            val parentId = msg.reply?.threadParentId?.takeIf { it.isNotBlank() }
            val inThread = (id != null && id in visitedIds) ||
                (parentId != null && parentId in visitedIds) ||
                (selectedMessage != null && !selectedMessage.isReply && msg === selectedMessage)
            if (inThread) {
                matched.add(msg)
                if (id != null) {
                    presentIds.add(id)
                    visitedIds.add(id)
                }
                if (parentId != null) {
                    visitedIds.add(parentId)
                }
            }
        }

        if (matched.size > 1) {
            val ordered = sortThreadTopologically(matched)
            matched.clear()
            matched.addAll(ordered)
        }

        var syntheticRoot: ChatMessage? = null
        if (includeSyntheticRoot) {
            val firstMissingIdx = matched.indexOfFirst { msg ->
                val parentId = msg.reply?.threadParentId?.takeIf { it.isNotBlank() }
                parentId != null && parentId != msg.id && parentId !in presentIds
            }
            if (firstMissingIdx >= 0) {
                val missingRootReply = matched[firstMissingIdx].reply
                val parentId = missingRootReply?.threadParentId?.takeIf { it.isNotBlank() }
                val hasContent = missingRootReply != null && (
                    !missingRootReply.message.isNullOrBlank() ||
                        !missingRootReply.userLogin.isNullOrBlank() ||
                        !missingRootReply.userName.isNullOrBlank()
                    )
                if (parentId != null && hasContent) {
                    val userName = missingRootReply.userName ?: missingRootReply.userLogin
                    val placeholder = previousSynthetic?.takeIf {
                        val sameAuthor = it.userId == missingRootReply.userId && it.userLogin == missingRootReply.userLogin && it.userName == userName
                        it.id == parentId && sameAuthor && it.message == missingRootReply.message
                    } ?: run {
                        ChatMessage(
                            id = parentId,
                            userId = missingRootReply.userId,
                            userLogin = missingRootReply.userLogin,
                            userName = userName,
                            message = missingRootReply.message,
                            emotes = missingRootReply.emotes,
                            timestamp = null,
                        )
                    }
                    matched.add(firstMissingIdx, placeholder)
                    syntheticRoot = placeholder
                    visitedIds.add(parentId)
                }
            }
        }

        if (matched.isEmpty() && selectedMessage != null && !selectedMessage.isReply) {
            matched.add(selectedMessage)
        }

        return ThreadState(
            messages = matched,
            threadIds = visitedIds,
            syntheticRoot = syntheticRoot,
        )
    }

    internal fun isRicherMessage(existing: ChatMessage, candidate: ChatMessage): Boolean {
        if (existing === candidate) return false
        if (!existing.isPending && candidate.isPending) return false
        if (existing.isDeleted && !candidate.isDeleted) return false
        if (existing.isPending && !candidate.isPending) return true
        if (!existing.isDeleted && candidate.isDeleted) return true
        if (existing.badges == null && candidate.badges != null) return true
        if (existing.emotes == null && candidate.emotes != null) return true
        if (existing.color == null && candidate.color != null) return true
        if (existing.fullMsg == null && candidate.fullMsg != null) return true
        if (existing.timestamp == null && candidate.timestamp != null) return true
        if (existing.reply == null && candidate.reply != null) return true
        return false
    }

    /**
     * Orders thread messages so every real parent strictly precedes all of its children (even with
     * equal timestamps, clock skew, or null-timestamp middle nodes) while preserving chronological
     * order among independent branches and breaking any cycles deterministically.
     */
    private fun sortThreadTopologically(messages: List<ChatMessage>): List<ChatMessage> {
        val effectiveTimestamps = computeEffectiveTimestamps(messages)
        val n = messages.size
        val indexById = HashMap<String, Int>(n)
        for (i in 0 until n) {
            messages[i].id?.takeIf { it.isNotBlank() }?.let { indexById.putIfAbsent(it, i) }
        }
        val children = Array(n) { ArrayList<Int>() }
        val inDegree = IntArray(n)
        for (i in 0 until n) {
            val parentId = messages[i].reply?.threadParentId?.takeIf { it.isNotBlank() }
            val parentIdx = parentId?.let(indexById::get)
            if (parentIdx != null && parentIdx != i) {
                children[parentIdx].add(i)
                inDegree[i]++
            }
        }
        val ready = java.util.PriorityQueue<Int>(
            n,
            compareBy<Int>({ effectiveTimestamps[messages[it]] ?: Long.MAX_VALUE }, { it }),
        )
        for (i in 0 until n) {
            if (inDegree[i] == 0) ready.add(i)
        }
        val emitted = BooleanArray(n)
        val result = ArrayList<ChatMessage>(n)
        while (result.size < n) {
            if (ready.isEmpty()) {
                var best = -1
                var bestTs = Long.MAX_VALUE
                for (i in 0 until n) {
                    val ts = effectiveTimestamps[messages[i]] ?: Long.MAX_VALUE
                    if (!emitted[i] && (best == -1 || ts < bestTs)) {
                        best = i
                        bestTs = ts
                    }
                }
                if (best != -1) ready.add(best)
            }
            val next = ready.poll() ?: break
            if (!emitted[next]) {
                emitted[next] = true
                result.add(messages[next])
                for (child in children[next]) {
                    if (!emitted[child]) {
                        inDegree[child]--
                        if (inDegree[child] <= 0) ready.add(child)
                    }
                }
            }
        }
        return result
    }

    /**
     * Computes sort timestamps so a real parent with a null timestamp is ordered immediately before
     * its earliest timestamped descendant (cycle-safe).
     */
    private fun computeEffectiveTimestamps(messages: List<ChatMessage>): Map<ChatMessage, Long> {
        val childrenByParent = HashMap<String, MutableList<ChatMessage>>()
        for (msg in messages) {
            val parentId = msg.reply?.threadParentId?.takeIf { it.isNotBlank() }
            if (parentId != null && parentId != msg.id) {
                childrenByParent.getOrPut(parentId) { mutableListOf() }.add(msg)
            }
        }
        val memo = HashMap<ChatMessage, Long>(messages.size)
        val visiting = HashSet<ChatMessage>()

        fun resolveTimestamp(msg: ChatMessage): Long {
            memo[msg]?.let { return it }
            msg.timestamp?.let { ts ->
                memo[msg] = ts
                return ts
            }
            if (!visiting.add(msg)) return Long.MAX_VALUE
            val id = msg.id?.takeIf { it.isNotBlank() }
            val earliestChild = id?.let { childrenByParent[it] }
                ?.minOfOrNull { resolveTimestamp(it) }
                ?.takeIf { it != Long.MAX_VALUE }
            visiting.remove(msg)
            val resolved = earliestChild?.let { (it - 1L).coerceAtLeast(Long.MIN_VALUE) } ?: Long.MAX_VALUE
            memo[msg] = resolved
            return resolved
        }

        messages.forEach(::resolveTimestamp)
        return memo
    }
}
