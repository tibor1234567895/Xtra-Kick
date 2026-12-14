package com.xtrakick.app.ui.chat

import android.text.SpannableStringBuilder
import android.text.method.LinkMovementMethod
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.widget.TooltipCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import com.xtrakick.app.R
import com.xtrakick.app.model.chat.ChatMessage
import com.xtrakick.app.util.chat.ChatAdapterUtils
import com.xtrakick.app.util.chat.ChatListParityUtils
import com.xtrakick.app.util.chat.ChatReplyThreadUtils

class ReplyClickedChatAdapter(
    sourceMessages: List<ChatMessage>,
    private val config: DialogChatRenderConfig,
    selectedMessage: ChatMessage?,
    private val visibleMessage: (ChatMessage) -> ChatMessage? = { it },
) : RecyclerView.Adapter<ReplyClickedChatAdapter.ViewHolder>() {

    val threadParentId = selectedMessage?.reply?.threadParentId ?: selectedMessage?.id

    private val pendingByParent = mutableMapOf<String, MutableMap<String, ChatMessage>>()
    private val initialThread = synchronized(sourceMessages) {
        val candidates = sourceMessages.filterNot { it.isReply }.mapNotNull(visibleMessage)
        val thread = ChatReplyThreadUtils.resolveThread(candidates, selectedMessage?.let(visibleMessage))
        val included = thread.messages.toHashSet()
        candidates.filterNot { it in included }.forEach(::deferReply)
        thread
    }
    private val threadMessageIds = initialThread.threadIds.toMutableSet()
    private var syntheticRoot: ChatMessage? = initialThread.syntheticRoot
    val messages: MutableList<ChatMessage> = initialThread.messages.toMutableList()
    private val historyKeys = mutableSetOf<String>()
    private val parityTracker = DialogChatRenderConfig.LocalParityTracker(messages)

    var selectedMessage: ChatMessage? = normalizeSelectedMessage(selectedMessage?.let(visibleMessage))

    var messageClickListener: ((ChatMessage, ChatMessage?) -> Unit)? = null
    private var renderGeneration = 0L

    private fun normalizeSelectedMessage(seed: ChatMessage?): ChatMessage? {
        if (seed == null) return messages.lastOrNull()
        if (!seed.isReply) {
            return DialogChatRenderConfig.resolveSelectedMessageInstance(messages, seed)
        }
        val targetParent = seed.reply?.threadParentId?.takeIf { it.isNotBlank() }
        return messages.lastOrNull { it !== syntheticRoot && it.reply?.threadParentId == targetParent }
            ?: messages.firstOrNull { it.id == targetParent }
            ?: messages.lastOrNull()
    }

    fun currentThreadIds(): Set<String> = synchronized(messages) {
        LinkedHashSet(threadMessageIds)
    }

    fun hasUnresolvedParent(): Boolean = synchronized(messages) {
        ChatReplyThreadUtils.hasUnresolvedParent(messages, syntheticRoot)
    }

    fun resolvedRootTimestamp(): Long? = synchronized(messages) {
        ChatReplyThreadUtils.resolvedRootTimestamp(messages, syntheticRoot)
    }

    fun historyAnchorTimestamp(): Long? = synchronized(messages) {
        val realIds = HashSet<String>(messages.size)
        for (msg in messages) {
            if (!msg.isReply && msg !== syntheticRoot) {
                msg.id?.takeIf { it.isNotBlank() }?.let(realIds::add)
            }
        }
        val missingParentMsg = messages.firstOrNull { msg ->
            if (msg.isReply || msg === syntheticRoot) return@firstOrNull false
            val parentId = msg.reply?.threadParentId?.takeIf { it.isNotBlank() } ?: return@firstOrNull false
            parentId != msg.id && parentId !in realIds
        }
        missingParentMsg?.timestamp
            ?: messages.lastOrNull { !it.isReply && it !== syntheticRoot && it.timestamp != null }?.timestamp
            ?: selectedMessage?.timestamp
    }

    internal sealed class LiveUpdateResult {
        data class Changed(val index: Int, val selectedUpgraded: Boolean) : LiveUpdateResult()
        data class Inserted(
            val index: Int,
            val removedIndex: Int,
            val selectedChanged: Boolean = false,
            val reselectedPreExistingIndex: Int = -1,
        ) : LiveUpdateResult() {
            val removedFromStart get() = removedIndex == 0
        }
    }

    internal fun applyLiveMessage(message: ChatMessage, limit: Int): LiveUpdateResult? {
        if (message.isReply || limit <= 0) return null
        val id = message.id?.takeIf { it.isNotBlank() }
        val parentId = message.reply?.threadParentId?.takeIf { it.isNotBlank() }
        val needsFullMerge = synchronized(messages) {
            if (id !in threadMessageIds && parentId !in threadMessageIds) return null
            val existingSynthetic = syntheticRoot
            existingSynthetic?.id == id && id != null && parentId != null
        }
        if (needsFullMerge) {
            val prevSelected = selectedMessage
            if (mergeMessages(listOf(message), limit)) {
                val idx = synchronized(messages) { messages.indexOfFirst { it.id == id }.coerceAtLeast(0) }
                return LiveUpdateResult.Changed(idx, selectedMessage !== prevSelected)
            }
            return null
        }

        val result: LiveUpdateResult? = synchronized(messages) {
            val matches = (id != null && id in threadMessageIds) ||
                (parentId != null && parentId in threadMessageIds)
            if (!matches) return@synchronized null

            val existingSynthetic = syntheticRoot
            if (existingSynthetic != null && id != null && existingSynthetic.id == id) {
                val index = messages.indexOfFirst { it === existingSynthetic }
                if (index != -1) {
                    messages[index] = message
                    syntheticRoot = null
                    val upgraded = selectedMessage === existingSynthetic
                    if (upgraded) selectedMessage = message
                    return@synchronized LiveUpdateResult.Changed(index, upgraded)
                }
            }

            if (id != null) {
                val existingIdx = messages.indexOfFirst { it !== existingSynthetic && it.id == id }
                if (existingIdx != -1) {
                    val existing = messages[existingIdx]
                    if (!ChatReplyThreadUtils.isRicherMessage(existing, message)) {
                        return@synchronized null
                    }
                    messages[existingIdx] = message
                    val upgraded = selectedMessage === existing || selectedMessage?.id == id
                    if (upgraded) selectedMessage = message
                    return@synchronized LiveUpdateResult.Changed(existingIdx, upgraded)
                }
            }

            if (id != null) threadMessageIds.add(id)
            if (parentId != null) threadMessageIds.add(parentId)
            var removedIndex = -1
            var selectedChanged = false
            var reselectedPreExistingIndex = -1
            if (messages.size >= limit + historyKeys.size && messages.isNotEmpty()) {
                removedIndex = messages.indexOfFirst { ChatReplyThreadUtils.messageKey(it) !in historyKeys }
                val removed = messages.removeAt(removedIndex)
                parityTracker.evictAt(removedIndex)
                if (removed === syntheticRoot) syntheticRoot = null
                if (selectedMessage === removed) {
                    val nextIdx = messages.indexOfFirst { !it.isReply }
                    selectedMessage = if (nextIdx >= 0) {
                        reselectedPreExistingIndex = nextIdx
                        messages[nextIdx]
                    } else {
                        message
                    }
                    selectedChanged = true
                }
            }
            val insertStart = messages.size
            messages.add(message)
            parityTracker.append(messages, insertStart)
            LiveUpdateResult.Inserted(messages.lastIndex, removedIndex, selectedChanged, reselectedPreExistingIndex)
        }

        // Dispatch RecyclerView notifications outside the lock.
        when (result) {
            is LiveUpdateResult.Changed -> notifyItemChanged(result.index)
            is LiveUpdateResult.Inserted -> {
                if (result.removedIndex >= 0) notifyItemRemoved(result.removedIndex)
                notifyItemInserted(result.index)
                if (result.reselectedPreExistingIndex >= 0) {
                    notifyItemChanged(result.reselectedPreExistingIndex)
                }
            }
            null -> Unit
        }
        return result
    }

    fun updateMessage(message: ChatMessage): Boolean {
        if (message.isReply) return false
        var updatedIndex = -1
        var selectedChanged = false
        synchronized(messages) {
            val id = message.id?.takeIf { it.isNotBlank() }
            val parentId = message.reply?.threadParentId?.takeIf { it.isNotBlank() }
            var index = if (id != null) {
                messages.indexOfLast { !it.isReply && it.id == id }
            } else {
                -1
            }
            // Match optimistic pending reply confirmed in place with a real server ID.
            if (index == -1 && !message.isPending) {
                index = messages.indexOfLast { existing ->
                    existing.isPending &&
                        existing.reply?.threadParentId == parentId &&
                        existing.message == message.message &&
                        DialogChatRenderConfig.sameNonBlankIdentity(existing, message)
                }
            }
            if (index == -1) return false

            val previous = messages[index]
            messages[index] = message
            if (previous === syntheticRoot) {
                syntheticRoot = null
            }
            if (id != null) threadMessageIds.add(id)
            if (parentId != null) threadMessageIds.add(parentId)
            if (selectedMessage === previous || (id != null && selectedMessage?.id == id)) {
                selectedMessage = message
                selectedChanged = true
            }
            updatedIndex = index
        }
        if (updatedIndex >= 0) {
            notifyItemChanged(updatedIndex)
        }
        return selectedChanged
    }

    private fun deferReply(row: ChatMessage) {
        val parent = row.reply?.threadParentId?.takeIf { it.isNotBlank() } ?: return
        pendingByParent.getOrPut(parent) { linkedMapOf() }[ChatReplyThreadUtils.messageKey(row)] = row
    }

    fun finishHistory() = pendingByParent.clear()

    fun mergeHistory(page: ChatViewModel.ThreadPage, limit: Int): Boolean {
        page.unmatchedReplies.forEach(::deferReply)
        // Follow only branches whose parent has just been found, even across many batches.
        val connected = page.messages.toMutableList()
        var index = 0
        while (index < connected.size) {
            val row = connected[index++]
            for (key in listOfNotNull(row.id, row.reply?.threadParentId)) {
                pendingByParent.remove(key)?.values?.mapNotNullTo(connected, visibleMessage)
            }
        }
        val changed = mergeMessages(connected, limit, history = true)
        if (page.nextCursor == null) finishHistory()
        return changed
    }

    fun mergeMessages(incoming: List<ChatMessage>, limit: Int, history: Boolean = false): Boolean {
        if (incoming.isEmpty()) return false
        val changed = synchronized(messages) {
            // Fast-path: ignore unrelated bulk batches that cannot connect to this thread.
            val relevantIncoming = incoming.filterNot { it.isReply }.mapNotNull(visibleMessage)
            if (relevantIncoming.isEmpty()) return@synchronized false
            val hasDirectConnection = relevantIncoming.any { msg ->
                val id = msg.id?.takeIf { it.isNotBlank() }
                val parentId = msg.reply?.threadParentId?.takeIf { it.isNotBlank() }
                (id != null && id in threadMessageIds) || (parentId != null && parentId in threadMessageIds)
            }
            if (!hasDirectConnection) return@synchronized false

            val previousSynthetic = syntheticRoot
            val existingReal = messages.filter { it !== previousSynthetic }
            val combined = ArrayList<ChatMessage>(existingReal.size + relevantIncoming.size).apply {
                addAll(existingReal)
                addAll(relevantIncoming)
            }
            val anchorSelected = selectedMessage?.takeIf { it !== previousSynthetic }
            val resolved = ChatReplyThreadUtils.resolveThread(
                candidates = combined,
                selectedMessage = anchorSelected,
                extraSeedIds = threadMessageIds,
                includeSyntheticRoot = true,
                previousSynthetic = previousSynthetic,
            )
            threadMessageIds.addAll(resolved.threadIds)
            // The chat limit bounds the live buffer. Explicit history belongs to this dialog only.
            if (history) {
                val existingKeys = existingReal.mapTo(hashSetOf(), ChatReplyThreadUtils::messageKey)
                for (row in resolved.messages) {
                    val key = ChatReplyThreadUtils.messageKey(row)
                    if (key !in existingKeys && row !== resolved.syntheticRoot) historyKeys.add(key)
                }
            }
            val bounded = if (resolved.messages.size <= limit) {
                resolved.messages
            } else {
                val liveRows = resolved.messages.filterNot { ChatReplyThreadUtils.messageKey(it) in historyKeys }
                val evicted = liveRows.dropLast(limit).toHashSet()
                resolved.messages.filterNot { it in evicted }
            }
            val listChanged = bounded.size != messages.size ||
                bounded.indices.any { bounded[it] !== messages[it] }
            if (!listChanged) return@synchronized false

            syntheticRoot = resolved.syntheticRoot?.takeIf { candidate ->
                bounded.any { it === candidate }
            }
            val currentSelected = selectedMessage
            if (currentSelected != null) {
                val resolvedSelected = DialogChatRenderConfig.resolveSelectedMessageInstance(bounded, currentSelected)
                selectedMessage = if (bounded.any { it === resolvedSelected }) {
                    resolvedSelected
                } else {
                    bounded.lastOrNull { !it.isReply }
                }
            }
            messages.clear()
            messages.addAll(bounded)
            parityTracker.rebuild(messages)
            true
        }
        if (changed) {
            notifyDataSetChanged()
        }
        return changed
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        return ViewHolder(LayoutInflater.from(parent.context).inflate(R.layout.chat_list_item, parent, false))
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        bindMessage(holder, position)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty()) {
            bindMessage(holder, position)
        } else {
            super.onBindViewHolder(holder, position, payloads)
        }
    }

    fun invalidateFormatting() {
        renderGeneration += 1L
        synchronized(messages) {
            messages.forEach(ChatAdapterUtils::invalidatePreparedMessage)
        }
    }

    private fun renderSignature(): Long = config.renderConfigSignature * 31L + renderGeneration

    private fun bindMessage(holder: ViewHolder, position: Int) {
        val chatMessage = synchronized(messages) {
            messages.getOrNull(position)
        } ?: return
        val bindKey = DialogChatRenderConfig.messageBindKey(chatMessage)
        ChatAdapterUtils.beginImageBinding(holder.textView)
        val result = config.prepareMessage(chatMessage, renderSignature(), holder.textView.context)
        holder.bind(bindKey, chatMessage, result.builder, position, result.backgroundRes)
        if (result.images.isNotEmpty() || result.imagePaint != null) {
            ChatAdapterUtils.loadImages(
                config.fragment, holder.textView, { updatedBuilder ->
                    if (holder.isBoundTo(bindKey)) {
                        holder.updateFormattedText(chatMessage, updatedBuilder, result.backgroundRes)
                    }
                }, result.images, result.imagePaint, result.userName, result.userNameStartIndex,
                config.backgroundColor, result.builder, config.emoteSize, config.badgeSize,
                config.emoteQuality, config.animateGifs, config.enableOverlayEmotes, config.animatedEmoteFps
            )
        }
    }

    override fun getItemCount(): Int = synchronized(messages) {
        messages.size
    }

    override fun onViewAttachedToWindow(holder: ViewHolder) {
        super.onViewAttachedToWindow(holder)
        if (config.animateGifs) {
            ChatAdapterUtils.startSpanAnimations(holder.textView.text)
        }
    }

    override fun onViewDetachedFromWindow(holder: ViewHolder) {
        super.onViewDetachedFromWindow(holder)
        if (config.animateGifs) {
            ChatAdapterUtils.stopSpanAnimations(holder.textView.text)
        }
    }

    override fun onViewRecycled(holder: ViewHolder) {
        ChatAdapterUtils.clearImageBinding(holder.textView)
        if (config.animateGifs) ChatAdapterUtils.stopSpanAnimations(holder.textView.text)
        super.onViewRecycled(holder)
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        config.detachRecyclerView(recyclerView)
        super.onDetachedFromRecyclerView(recyclerView)
    }

    inner class ViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {

        private val dividerView: View = itemView.findViewById(R.id.chatLineDivider)
        private val dividerHighlightView: View = itemView.findViewById(R.id.chatLineDividerHighlight)
        private val dividerShadowView: View = itemView.findViewById(R.id.chatLineDividerShadow)
        val textView: TextView = itemView.findViewById(R.id.chatMessageText)
        private var currentBindKey: String? = null

        fun isBoundTo(bindKey: String): Boolean = currentBindKey == bindKey

        fun updateFormattedText(chatMessage: ChatMessage, formattedMessage: SpannableStringBuilder, backgroundRes: Int) {
            textView.text = formattedMessage
            applyRowBackground(chatMessage, bindingAdapterPosition, backgroundRes)
        }

        fun bind(
            bindKey: String,
            chatMessage: ChatMessage,
            formattedMessage: SpannableStringBuilder,
            position: Int,
            backgroundRes: Int,
        ) {
            currentBindKey = bindKey
            val density = textView.resources.displayMetrics.density
            textView.apply {
                text = formattedMessage
                textSize = config.messageTextSize
                alpha = if (chatMessage.isDeleted) 0.62f else 1f
                setLineSpacing(0f, 1.12f)
                minHeight = (48f * density).toInt()
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                movementMethod = LinkMovementMethod.getInstance()
                TooltipCompat.setTooltipText(this, chatMessage.message ?: chatMessage.systemMsg)
                setOnClickListener {
                    if (selectionStart == -1 && selectionEnd == -1 && chatMessage != selectedMessage && ChatAdapterUtils.hasUserIdentity(chatMessage)) {
                        val previous = selectedMessage
                        selectedMessage = chatMessage
                        messageClickListener?.invoke(chatMessage, previous)
                        val selectedBg = config.resolveSelectedBackgroundColor(context)
                        isSelected = true
                        setBackgroundColor(selectedBg)
                        DialogChatRenderConfig.syncNamePaintBackground(this, selectedBg)
                    }
                }
            }
            applyRowBackground(chatMessage, position, backgroundRes)
        }

        private fun applyRowBackground(chatMessage: ChatMessage, fallbackPosition: Int, backgroundRes: Int) {
            val currentPosition = ChatListParityUtils.resolveCurrentMessagePosition(
                messages, chatMessage, bindingAdapterPosition, fallbackPosition
            )
            val visualSlot = synchronized(messages) { parityTracker.slotAt(currentPosition) }
            val resolvedBackgroundColor = config.resolveLocalBackgroundColor(
                textView.context, visualSlot, backgroundRes
            )
            val dividerColors = config.resolveLocalDividerColor(messages, currentPosition, resolvedBackgroundColor)
            val selected = chatMessage == selectedMessage
            val bgColor = if (selected) {
                config.resolveSelectedBackgroundColor(textView.context)
            } else {
                resolvedBackgroundColor
            }
            textView.isSelected = selected
            textView.setBackgroundColor(bgColor)
            DialogChatRenderConfig.syncNamePaintBackground(textView, bgColor)
            dividerView.isVisible = dividerColors != null
            dividerColors?.let {
                dividerHighlightView.setBackgroundColor(it.highlightColor)
                dividerShadowView.setBackgroundColor(it.shadowColor)
            }
        }
    }
}
