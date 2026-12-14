package com.xtrakick.app.ui.chat

import android.content.Context
import android.text.SpannableStringBuilder
import android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
import android.text.TextUtils
import android.text.method.LinkMovementMethod
import android.text.style.LeadingMarginSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.widget.TooltipCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import com.xtrakick.app.R
import com.xtrakick.app.model.chat.ChatMessage
import com.xtrakick.app.model.chat.StvBadge
import com.xtrakick.app.util.chat.ChatAdapterUtils
import com.xtrakick.app.util.chat.ChatListParityUtils
import com.xtrakick.app.util.chat.ChatReplyThreadUtils

class MessageClickedChatAdapter(
    private val sourceMessagesProvider: () -> List<ChatMessage>,
    private val config: DialogChatRenderConfig,
    private val replyClick: (ChatMessage) -> Unit,
    selectedMessage: ChatMessage?,
) : RecyclerView.Adapter<MessageClickedChatAdapter.ViewHolder>() {

    val userId = selectedMessage?.userId?.takeIf { it.isNotBlank() }
    val userLogin = selectedMessage?.userLogin?.takeIf { it.isNotBlank() }
    val userName = selectedMessage?.userName?.takeIf { it.isNotBlank() }

    private fun equalsIgnoreCase(left: String?, right: String?): Boolean {
        return !left.isNullOrBlank() && !right.isNullOrBlank() && left.equals(right, true)
    }

    fun matchesSelectedUser(message: ChatMessage): Boolean {
        if (message.isReply) return false
        return (!userId.isNullOrBlank() && message.userId == userId) ||
            (!userLogin.isNullOrBlank() && (
                equalsIgnoreCase(message.userLogin, userLogin) ||
                    equalsIgnoreCase(message.userName, userLogin)
                )) ||
            (!userName.isNullOrBlank() && (
                equalsIgnoreCase(message.userName, userName) ||
                    equalsIgnoreCase(message.userLogin, userName)
                ))
    }

    fun resolveSelectedStvBadge(): StvBadge? {
        if (!config.showStvBadges || userId.isNullOrBlank()) {
            return null
        }
        val badgeId = synchronized(config.stvUsers) {
            ChatAdapterUtils.lookupStvUser(config.stvUsers, userId)?.badgeId
        } ?: return null
        return synchronized(config.stvBadges) {
            ChatAdapterUtils.lookupStvBadge(config.stvBadges, badgeId)
        }
    }

    fun extractMatchingMessages(candidates: List<ChatMessage>): MutableList<ChatMessage> {
        val result = ArrayList<ChatMessage>()
        for (i in candidates.indices) {
            val message = candidates[i]
            if (!matchesSelectedUser(message)) continue
            if (i > 0 && ChatListParityUtils.sharesVisualBlockWithPrevious(candidates, i)) {
                result.add(candidates[i - 1])
            }
            result.add(message)
        }
        return result
    }

    val messages: MutableList<ChatMessage> = rebuildFromSource(selectedMessage)
    private val parityTracker = DialogChatRenderConfig.LocalParityTracker(messages)
    var selectedMessage: ChatMessage? = DialogChatRenderConfig.resolveSelectedMessageInstance(messages, selectedMessage)
    var muted = false

    var messageClickListener: ((ChatMessage, ChatMessage?) -> Unit)? = null
    private var renderGeneration = 0L
    private var cachedSelectableBackgroundResId: Int? = null

    private fun rebuildFromSource(fallbackSeed: ChatMessage? = selectedMessage): MutableList<ChatMessage> {
        val matched = if (!userId.isNullOrBlank() || !userLogin.isNullOrBlank() || !userName.isNullOrBlank()) {
            val snapshot = sourceMessagesProvider()
            synchronized(snapshot) {
                extractMatchingMessages(snapshot).ifEmpty { null }
            }
        } else {
            null
        }
        return matched ?: fallbackSeed?.let { mutableListOf(it) } ?: mutableListOf()
    }

    fun updateMessage(message: ChatMessage): Boolean {
        if (message.isReply) return false
        var updatedIndex = -1
        var selectedChanged = false
        synchronized(messages) {
            val id = message.id?.takeIf { it.isNotBlank() }
            var index = if (id != null) {
                messages.indexOfLast { !it.isReply && it.id == id }
            } else {
                -1
            }
            if (index == -1 && !message.isPending) {
                index = messages.indexOfLast { existing ->
                    existing.isPending &&
                        existing.reply?.threadParentId == message.reply?.threadParentId &&
                        existing.message == message.message &&
                        DialogChatRenderConfig.sameNonBlankIdentity(existing, message)
                }
            }
            if (index == -1) return false
            val previous = messages[index]
            messages[index] = message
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

    /**
     * Appends a single live message (with its optional paired quote preview) respecting [limit].
     * Returns the new last index when rows were inserted, or null if skipped (upgrades an existing
     * stub in place if a richer instance with the same ID arrives).
     */
    fun appendLiveMessage(message: ChatMessage, preview: ChatMessage?, limit: Int): Int? {
        if (muted || limit <= 0 || !matchesSelectedUser(message)) return null
        var upgradedIndex = -1
        var removedCount = 0
        var insertStart = 0
        var insertedCount = 0
        var lastIndex = -1
        var reselectedPreExistingIndex = -1
        synchronized(messages) {
            val id = message.id?.takeIf { it.isNotBlank() }
            if (id != null) {
                val existingIdx = messages.indexOfLast { !it.isReply && it.id == id }
                if (existingIdx != -1) {
                    val existing = messages[existingIdx]
                    if (ChatReplyThreadUtils.isRicherMessage(existing, message)) {
                        messages[existingIdx] = message
                        if (selectedMessage === existing || selectedMessage?.id == id) {
                            selectedMessage = message
                        }
                        upgradedIndex = existingIdx
                    }
                    return@synchronized
                }
            }
            val incoming = if (preview != null && limit >= 2) listOf(preview, message) else listOf(message)
            val (removed, evictedSelected) = evictFromHeadLocked(incoming.size, limit)
            removedCount = removed
            insertStart = messages.size
            messages.addAll(incoming)
            parityTracker.append(messages, insertStart)
            if (evictedSelected) {
                val nextSelectedIdx = messages.indexOfFirst { !it.isReply }
                selectedMessage = nextSelectedIdx.takeIf { it >= 0 }?.let(messages::get)
                if (nextSelectedIdx in 0 until insertStart) {
                    reselectedPreExistingIndex = nextSelectedIdx
                }
            }
            insertedCount = incoming.size
            lastIndex = messages.lastIndex
        }
        if (upgradedIndex >= 0) {
            notifyItemChanged(upgradedIndex)
            return null
        }
        if (removedCount > 0) notifyItemRangeRemoved(0, removedCount)
        if (insertedCount > 0) notifyItemRangeInserted(insertStart, insertedCount)
        if (reselectedPreExistingIndex >= 0) notifyItemChanged(reselectedPreExistingIndex)
        return lastIndex.takeIf { it >= 0 }
    }

    /**
     * Prepends older history messages (deduplicated against existing messages, upgrading any
     * reconstructed stubs in place) up to [limit]. Returns true when rows were inserted or upgraded.
     */
    fun prependMessages(incoming: List<ChatMessage>, limit: Int): Boolean {
        if (muted || limit <= 0 || incoming.isEmpty()) return false
        var insertedCount = 0
        val upgradedIndices = ArrayList<Int>()
        synchronized(messages) {
            val matched = extractMatchingMessages(incoming)
            val unseen = filterAndUpgradePairsLocked(matched, upgradedIndices)
            val left = limit - messages.size
            if (left > 0) {
                val items = boundPairSafeTail(unseen, left)
                if (items.isNotEmpty()) {
                    messages.addAll(0, items)
                    parityTracker.prepend(messages, items.size)
                    insertedCount = items.size
                }
            }
        }
        if (insertedCount > 0) {
            notifyItemRangeInserted(0, insertedCount)
        }
        upgradedIndices.forEach { notifyItemChanged(it + insertedCount) }
        return insertedCount > 0 || upgradedIndices.isNotEmpty()
    }

    /**
     * Appends newer bulk messages (deduplicated against existing messages, upgrading any
     * reconstructed stubs in place) respecting [limit].
     * Returns the new last index when rows were inserted, or null if skipped.
     */
    fun appendMessages(incoming: List<ChatMessage>, limit: Int): Int? {
        if (muted || limit <= 0 || incoming.isEmpty()) return null
        var removedCount = 0
        var insertStart = 0
        var insertedCount = 0
        var lastIndex = -1
        var reselectedPreExistingIndex = -1
        val upgradedIndices = ArrayList<Int>()
        synchronized(messages) {
            val matched = extractMatchingMessages(incoming)
            val unseen = filterAndUpgradePairsLocked(matched, upgradedIndices)
            val items = boundPairSafeTail(unseen, limit)
            if (items.isNotEmpty()) {
                val (removed, evictedSelected) = evictFromHeadLocked(items.size, limit)
                removedCount = removed
                insertStart = messages.size
                messages.addAll(items)
                parityTracker.append(messages, insertStart)
                if (evictedSelected) {
                    val nextSelectedIdx = messages.indexOfFirst { !it.isReply }
                    selectedMessage = nextSelectedIdx.takeIf { it >= 0 }?.let(messages::get)
                    if (nextSelectedIdx in 0 until insertStart) {
                        reselectedPreExistingIndex = nextSelectedIdx
                    }
                }
                insertedCount = items.size
                lastIndex = messages.lastIndex
            }
        }
        if (removedCount > 0) notifyItemRangeRemoved(0, removedCount)
        upgradedIndices.forEach { idx ->
            val shifted = idx - removedCount
            if (shifted >= 0) notifyItemChanged(shifted)
        }
        if (insertedCount > 0) notifyItemRangeInserted(insertStart, insertedCount)
        if (reselectedPreExistingIndex >= 0) notifyItemChanged(reselectedPreExistingIndex)
        return lastIndex.takeIf { it >= 0 }
    }

    private fun evictFromHeadLocked(incomingCount: Int, limit: Int): Pair<Int, Boolean> {
        val overflow = (messages.size + incomingCount) - limit
        if (overflow <= 0) return 0 to false
        var removedCount = overflow.coerceAtMost(messages.size)
        var evictedSelected = false
        for (i in 0 until removedCount) {
            if (messages[i] === selectedMessage) {
                evictedSelected = true
                break
            }
        }
        messages.subList(0, removedCount).clear()
        // Evicting from index 0 can only leave an unpaired preview if a lone preview remains.
        if (messages.size == 1 && messages[0].isReply) {
            messages.removeAt(0)
            removedCount += 1
        }
        parityTracker.evictHead(removedCount)
        return removedCount to evictedSelected
    }

    private fun boundPairSafeTail(items: List<ChatMessage>, maxCount: Int): List<ChatMessage> {
        if (maxCount <= 0 || items.isEmpty()) return emptyList()
        val sliced = if (items.size > maxCount) items.takeLast(maxCount) else items
        return if (sliced.size == 1 && sliced[0].isReply) emptyList() else sliced
    }

    private fun filterAndUpgradePairsLocked(
        matched: List<ChatMessage>,
        upgradedIndices: MutableList<Int>,
    ): List<ChatMessage> {
        val existingIndexById = HashMap<String, Int>(messages.size)
        for (idx in messages.indices) {
            val msg = messages[idx]
            if (!msg.isReply) {
                msg.id?.takeIf { it.isNotBlank() }?.let { existingIndexById[it] = idx }
            }
        }
        val seenNewIds = HashSet<String>(matched.size)
        val filtered = ArrayList<ChatMessage>(matched.size)

        fun tryUpgradeExisting(candidate: ChatMessage): Boolean {
            val id = candidate.id?.takeIf { it.isNotBlank() } ?: return false
            val existingIdx = existingIndexById[id] ?: return false
            val existing = messages[existingIdx]
            if (ChatReplyThreadUtils.isRicherMessage(existing, candidate)) {
                messages[existingIdx] = candidate
                if (selectedMessage === existing || selectedMessage?.id == id) {
                    selectedMessage = candidate
                }
                if (existingIdx !in upgradedIndices) upgradedIndices.add(existingIdx)
            }
            return true
        }

        var i = 0
        while (i < matched.size) {
            val current = matched[i]
            if (current.isReply && i + 1 < matched.size && !matched[i + 1].isReply) {
                val replyMsg = matched[i + 1]
                val replyId = replyMsg.id?.takeIf { it.isNotBlank() }
                if (!tryUpgradeExisting(replyMsg) && (replyId == null || seenNewIds.add(replyId))) {
                    filtered.add(current)
                    filtered.add(replyMsg)
                }
                i += 2
            } else if (!current.isReply) {
                val id = current.id?.takeIf { it.isNotBlank() }
                if (!tryUpgradeExisting(current) && (id == null || seenNewIds.add(id))) {
                    filtered.add(current)
                }
                i += 1
            } else {
                i += 1
            }
        }
        return filtered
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

    private fun resolveSelectableBackgroundResId(context: Context): Int {
        cachedSelectableBackgroundResId?.let { return it }
        val outValue = TypedValue()
        val resolved = if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)) {
            outValue.resourceId
        } else {
            0
        }
        cachedSelectableBackgroundResId = resolved
        return resolved
    }

    private fun bindMessage(holder: ViewHolder, position: Int) {
        val chatMessage = synchronized(messages) {
            messages.getOrNull(position)
        } ?: return
        val bindKey = DialogChatRenderConfig.messageBindKey(chatMessage)
        ChatAdapterUtils.beginImageBinding(holder.textView)
        val result = config.prepareMessage(chatMessage, renderSignature(), holder.textView.context)
        if (chatMessage.isReply) {
            val indentPx = (12f * holder.textView.context.resources.displayMetrics.density).toInt()
            result.builder.setSpan(
                LeadingMarginSpan.Standard(indentPx),
                0,
                result.builder.length,
                SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        val effectiveEmoteSize = if (chatMessage.isReply) (config.emoteSize * 0.7f).toInt().coerceAtLeast(12) else config.emoteSize
        val effectiveBadgeSize = if (chatMessage.isReply) (config.badgeSize * 0.7f).toInt().coerceAtLeast(10) else config.badgeSize
        holder.bind(bindKey, chatMessage, result.builder, position, result.backgroundRes)
        if (result.images.isNotEmpty() || result.imagePaint != null) {
            ChatAdapterUtils.loadImages(
                config.fragment, holder.textView, { updatedBuilder ->
                    if (holder.isBoundTo(bindKey)) {
                        holder.updateFormattedText(chatMessage, updatedBuilder, result.backgroundRes)
                    }
                }, result.images, result.imagePaint, result.userName, result.userNameStartIndex,
                config.backgroundColor, result.builder, effectiveEmoteSize, effectiveBadgeSize,
                config.emoteQuality, config.animateGifs, config.enableOverlayEmotes, config.animatedEmoteFps
            )
        }
    }

    override fun getItemCount(): Int = synchronized(messages) {
        messages.size
    }

    fun applyMutedState(muted: Boolean) {
        if (this.muted == muted) return
        this.muted = muted
        synchronized(messages) {
            messages.clear()
            if (!muted) {
                messages.addAll(rebuildFromSource())
            }
            parityTracker.rebuild(messages)
        }
        notifyDataSetChanged()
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

        private val containerView: View = itemView.findViewById(R.id.chatMessageContainer)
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
            val hPad = (6f * density).toInt()
            val vPadNormal = (2.5f * density).toInt()
            val currentPosition = ChatListParityUtils.resolveCurrentMessagePosition(
                messages, chatMessage, bindingAdapterPosition, position
            )
            val isPrecededByReplyPreview = !chatMessage.isReply && synchronized(messages) {
                ChatListParityUtils.sharesVisualBlockWithPrevious(messages, currentPosition)
            }

            textView.apply {
                movementMethod = if (chatMessage.isReply) null else LinkMovementMethod.getInstance()
                maxLines = if (chatMessage.isReply) 2 else Int.MAX_VALUE
                ellipsize = if (chatMessage.isReply) TextUtils.TruncateAt.END else null
                text = formattedMessage
                textSize = if (chatMessage.isReply) config.messageTextSize * 0.88f else config.messageTextSize
                alpha = when {
                    chatMessage.isDeleted -> 0.62f
                    chatMessage.isReply -> if (config.isLightTheme) 1f else 0.88f
                    else -> 1f
                }
                setLineSpacing(0f, if (chatMessage.isReply) 1.08f else 1.12f)
                if (chatMessage.isReply) {
                    // Bottom-align inside a 48dp touch target so the quote sits flush above its
                    // paired reply while preserving an accessible tap area.
                    minHeight = (48f * density).toInt()
                    gravity = Gravity.BOTTOM or Gravity.START
                    setPaddingRelative(hPad, (8f * density).toInt(), hPad, (2f * density).toInt())
                    val rippleRes = resolveSelectableBackgroundResId(context)
                    foreground = if (rippleRes != 0) ContextCompat.getDrawable(context, rippleRes) else null
                    TooltipCompat.setTooltipText(this, chatMessage.replyParent?.message ?: chatMessage.replyParent?.systemMsg)
                    ViewCompat.replaceAccessibilityAction(
                        this,
                        AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK,
                        context.getString(R.string.open_reply_thread_action),
                        null,
                    )
                    setOnClickListener {
                        val pos = ChatListParityUtils.resolveCurrentMessagePosition(
                            messages, chatMessage, bindingAdapterPosition, position
                        )
                        val target = synchronized(messages) {
                            messages.getOrNull(pos + 1)?.takeIf {
                                !it.isReply && ChatListParityUtils.belongsToReplyPreview(chatMessage, it)
                            }
                        } ?: chatMessage.replyParent
                        target?.takeIf { !it.reply?.threadParentId.isNullOrBlank() || !it.id.isNullOrBlank() }
                            ?.let { replyClick(it) }
                    }
                } else {
                    minHeight = 0
                    gravity = Gravity.TOP or Gravity.START
                    foreground = null
                    val topPad = if (isPrecededByReplyPreview) (1.5f * density).toInt() else vPadNormal
                    setPaddingRelative(hPad, topPad, hPad, vPadNormal)
                    ViewCompat.removeAccessibilityAction(this, AccessibilityNodeInfoCompat.ACTION_CLICK)
                    TooltipCompat.setTooltipText(this, chatMessage.message ?: chatMessage.systemMsg)
                    setOnClickListener {
                        if (selectionStart == -1 && selectionEnd == -1 && chatMessage != selectedMessage && ChatAdapterUtils.hasUserIdentity(chatMessage)) {
                            val previous = selectedMessage
                            selectedMessage = chatMessage
                            messageClickListener?.invoke(chatMessage, previous)
                            val selectedBg = config.resolveSelectedBackgroundColor(context)
                            isSelected = true
                            containerView.setBackgroundColor(selectedBg)
                            DialogChatRenderConfig.syncNamePaintBackground(this, selectedBg)
                        }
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
            val selected = !chatMessage.isReply && chatMessage == selectedMessage
            val bgColor = if (selected) {
                config.resolveSelectedBackgroundColor(textView.context)
            } else {
                resolvedBackgroundColor
            }
            textView.isSelected = selected
            textView.setBackgroundColor(android.graphics.Color.TRANSPARENT)
            containerView.setBackgroundColor(bgColor)
            DialogChatRenderConfig.syncNamePaintBackground(textView, bgColor)
            dividerView.isVisible = dividerColors != null
            dividerColors?.let {
                dividerHighlightView.setBackgroundColor(it.highlightColor)
                dividerShadowView.setBackgroundColor(it.shadowColor)
            }
        }
    }
}
