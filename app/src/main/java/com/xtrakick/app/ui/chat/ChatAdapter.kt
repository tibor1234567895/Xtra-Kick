package com.xtrakick.app.ui.chat

import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
import android.os.SystemClock
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.TextPaint
import android.text.TextUtils
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.LeadingMarginSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.core.view.doOnLayout
import androidx.core.view.updateLayoutParams
import androidx.appcompat.widget.TooltipCompat
import androidx.core.graphics.ColorUtils
import androidx.core.text.getSpans
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.DiffUtil
import com.xtrakick.app.R
import com.xtrakick.app.model.chat.ChatMessage
import com.xtrakick.app.model.chat.Emote
import com.xtrakick.app.model.chat.NamePaint
import com.xtrakick.app.model.chat.StvBadge
import com.xtrakick.app.model.chat.StvUser
import android.text.Spanned
import android.view.MotionEvent
import com.xtrakick.app.model.chat.ChatBadge
import com.xtrakick.app.model.chat.ChatEmote
import com.xtrakick.app.model.chat.ChatEmoteSpan
import com.xtrakick.app.model.chat.Image
import com.xtrakick.app.util.chat.ChatAdapterUtils
import com.xtrakick.app.util.chat.ChatBackgroundUtils
import com.xtrakick.app.util.chat.ChatListParityUtils
import java.util.Random

class ChatAdapter(
    initialMessages: List<ChatMessage>,
    private val localChatEmotes: List<ChatEmote>,
    private val thirdPartyEmotes: List<Emote>,
    private val globalBadges: List<ChatBadge>,
    private val channelBadges: List<ChatBadge>,
    private val namePaints: List<NamePaint>,
    private val stvBadges: List<StvBadge>,
    private val personalEmoteSets: Map<String, List<Emote>>,
    private val stvUsers: List<StvUser>,
    private var enableTimestamps: Boolean,
    private var timestampFormat: String?,
    private var firstMsgVisibility: Int,
    private val firstChatMsg: String,
    private val redeemedChatMsg: String,
    private val redeemedNoMsg: String,
    private val rewardChatMsg: String,
    private var useRandomColors: Boolean,
    private var useReadableColors: Boolean,
    private val isLightTheme: Boolean,
    private val nameDisplay: String?,
    private var useBoldNames: Boolean,
    private var showNamePaints: Boolean,
    private var showStvBadges: Boolean,
    private var showKickBadges: Boolean,
    private var showPersonalEmotes: Boolean,
    private var enableAlternatingLineShadows: Boolean,
    private var alternatingLineShadowStrength: Int,
    private var showSystemMessageEmotes: Boolean,
    private val chatUrl: String?,
    private val getEmoteBytes: ((String, Pair<Long, Int>) -> ByteArray?)?,
    private val fragment: Fragment,
    private val backgroundColor: Int,
    private val dialogBackgroundColor: Int,
    private var messageTextSize: Float,
    private var emoteSize: Int,
    private var badgeSize: Int,
    private var emoteQuality: String,
    private var animateGifs: Boolean,
    private var animatedEmoteFps: Int,
    private var enableOverlayEmotes: Boolean,
    private val channelId: String?,
    var loggedInUser: String?,
    private val messageClickListener: ((String?, ChatMessage?) -> Unit)?,
    private val replyClickListener: ((ChatMessage, Boolean) -> Unit)?,
    private val replyModeClickListener: ((ChatMessage) -> Unit)?,
    private val imageClickListener: ((String?, String?, String?, Boolean?, Int?, Boolean?, String?) -> Unit)?,
    private var messageSpacingDp: Int = DEFAULT_MESSAGE_SPACING_DP,
    private var dimPendingMessages: Boolean = false,
) : RecyclerView.Adapter<ChatAdapter.ViewHolder>() {

    var currentList: List<ChatMessage> = emptyList()
        private set
    private val messages: List<ChatMessage> get() = currentList
    private var listGeneration = 0
    private var diffJob: Job? = null
    private var pendingDiffList: List<ChatMessage>? = null
    private var pendingDiffCallback: Runnable? = null

    override fun getItemCount(): Int = currentList.size

    fun submitList(list: List<ChatMessage>, commitCallback: Runnable? = null) {
        if (tryCommitSynchronously(list, commitCallback)) {
            diffJob?.cancel()
            diffJob = null
            pendingDiffList = null
            pendingDiffCallback = null
            return
        }
        pendingDiffList = list
        pendingDiffCallback = commitCallback
        if (diffJob?.isActive == true) return
        val scope = runCatching { fragment.viewLifecycleOwner.lifecycleScope }
            .getOrElse { fragment.lifecycleScope }
        diffJob = scope.launch {
            while (pendingDiffList != null) {
                val target = pendingDiffList!!
                val callback = pendingDiffCallback
                pendingDiffList = null
                pendingDiffCallback = null
                if (!tryCommitSynchronously(target, callback)) {
                    val generation = ++listGeneration
                    val previous = currentList
                    val diff = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                        DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                            override fun getOldListSize(): Int = previous.size
                            override fun getNewListSize(): Int = target.size
                            override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                                val old = previous[oldItemPosition]
                                val new = target[newItemPosition]
                                return old === new || (old.id != null && old.id == new.id && old.isReply == new.isReply)
                            }
                            override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                                previous[oldItemPosition] === target[newItemPosition]
                        })
                    }
                    if (generation == listGeneration) {
                        currentList = target
                        diff.dispatchUpdatesTo(this@ChatAdapter)
                        callback?.run()
                    }
                }
            }
            diffJob = null
        }
    }

    private fun tryCommitSynchronously(list: List<ChatMessage>, commitCallback: Runnable?): Boolean {
        val previous = currentList
        if (list.isEmpty()) {
            ++listGeneration
            currentList = list
            if (previous.isNotEmpty()) notifyItemRangeRemoved(0, previous.size)
            commitCallback?.run()
            return true
        }
        val firstNew = list.first()
        val removed = if (previous.isEmpty()) 0 else {
            val exactIdx = previous.indexOfFirst { old ->
                old === firstNew || (old.id != null && old.id == firstNew.id && old.isReply == firstNew.isReply)
            }
            if (exactIdx != -1) {
                exactIdx
            } else {
                previous.indexOfFirst { old -> isPendingIdUpgrade(old, firstNew) }
            }
        }
        if (removed < 0) return false
        val retained = previous.size - removed
        if (list.size < retained) return false
        var changedIndices: MutableList<Int>? = null
        for (i in 0 until retained) {
            val old = previous[i + removed]
            val new = list[i]
            if (old === new) continue
            val sameSlotUpdate = (old.id != null && old.id == new.id && old.isReply == new.isReply) ||
                isPendingIdUpgrade(old, new)
            if (!sameSlotUpdate) return false
            if (changedIndices == null) changedIndices = mutableListOf()
            changedIndices.add(i)
        }
        ++listGeneration
        currentList = list
        if (removed > 0) notifyItemRangeRemoved(0, removed)
        changedIndices?.forEach { notifyItemChanged(it) }
        if (list.size > retained) notifyItemRangeInserted(retained, list.size - retained)
        commitCallback?.run()
        return true
    }

    private fun isPendingIdUpgrade(old: ChatMessage, new: ChatMessage): Boolean {
        if (old.isReply != new.isReply || new.isPending) return false
        val oldPending = old.isPending || old.id?.startsWith("pending") == true
        val newPendingId = new.id?.startsWith("pending") == true
        return oldPending && !newPendingId
    }

    init {
        submitList(synchronized(initialMessages) { initialMessages.toList() })
    }

    companion object {
        const val PAYLOAD_REFORMAT = "payload_reformat"
        const val DEFAULT_MESSAGE_SPACING_DP = 3
        private const val MAX_LOCAL_MEDIA_CACHE_ENTRIES = 128
        private const val MAX_USER_COLOR_CACHE_ENTRIES = 4096
        private const val MAX_REPLY_PREVIEW_KEY_ENTRIES = 512

        private fun <V> boundedMap(maxEntries: Int, accessOrder: Boolean): HashMap<String, V> =
            object : LinkedHashMap<String, V>(16, 0.75f, accessOrder) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, V>?): Boolean =
                    size > maxEntries
            }

        private fun boundedKeySet(maxEntries: Int): MutableSet<String> =
            java.util.Collections.newSetFromMap(boundedMap<Boolean>(maxEntries, accessOrder = false))
    }

    private var selectedMessage: ChatMessage? = null
    private val random = Random()
    private val userColors = boundedMap<Int>(MAX_USER_COLOR_CACHE_ENTRIES, accessOrder = false)
    private val savedColors = boundedMap<Int>(MAX_USER_COLOR_CACHE_ENTRIES, accessOrder = false)
    private val savedLocalChatEmotes = boundedMap<ByteArray>(MAX_LOCAL_MEDIA_CACHE_ENTRIES, accessOrder = true)
    private val savedLocalBadges = boundedMap<ByteArray>(MAX_LOCAL_MEDIA_CACHE_ENTRIES, accessOrder = true)
    private val savedLocalEmotes = boundedMap<ByteArray>(MAX_LOCAL_MEDIA_CACHE_ENTRIES, accessOrder = true)
    private val expandedReplyPreviewKeys = boundedKeySet(MAX_REPLY_PREVIEW_KEY_ENTRIES)
    private val truncatableReplyPreviewKeys = boundedKeySet(MAX_REPLY_PREVIEW_KEY_ENTRIES)
    private var renderGeneration = 0L

    data class LiveSettings(
        val enableTimestamps: Boolean,
        val timestampFormat: String?,
        val firstMsgVisibility: Int,
        val useRandomColors: Boolean,
        val useReadableColors: Boolean,
        val useBoldNames: Boolean,
        val showNamePaints: Boolean,
        val showStvBadges: Boolean,
        val showKickBadges: Boolean,
        val showPersonalEmotes: Boolean,
        val enableAlternatingLineShadows: Boolean,
        val alternatingLineShadowStrength: Int,
        val showSystemMessageEmotes: Boolean,
        val messageTextSize: Float,
        val emoteSize: Int,
        val badgeSize: Int,
        val emoteQuality: String,
        val animateGifs: Boolean,
        val animatedEmoteFps: Int,
        val enableOverlayEmotes: Boolean,
        val messageSpacingDp: Int = DEFAULT_MESSAGE_SPACING_DP,
        val dimPendingMessages: Boolean = false,
    )

    private fun renderConfigSignature(): Long {
        var result = 1L
        result = 31L * result + (if (enableTimestamps) 1 else 0)
        result = 31L * result + (timestampFormat?.hashCode() ?: 0)
        result = 31L * result + firstMsgVisibility
        result = 31L * result + firstChatMsg.hashCode()
        result = 31L * result + redeemedChatMsg.hashCode()
        result = 31L * result + redeemedNoMsg.hashCode()
        result = 31L * result + rewardChatMsg.hashCode()
        result = 31L * result + (if (useRandomColors) 1 else 0)
        result = 31L * result + (if (useReadableColors) 1 else 0)
        result = 31L * result + (if (isLightTheme) 1 else 0)
        result = 31L * result + (nameDisplay?.hashCode() ?: 0)
        result = 31L * result + (if (useBoldNames) 1 else 0)
        result = 31L * result + (if (showNamePaints) 1 else 0)
        result = 31L * result + (if (showStvBadges) 1 else 0)
        result = 31L * result + (if (showKickBadges) 1 else 0)
        result = 31L * result + (if (showPersonalEmotes) 1 else 0)
        result = 31L * result + (if (showSystemMessageEmotes) 1 else 0)
        result = 31L * result + (chatUrl?.hashCode() ?: 0)
        result = 31L * result + (loggedInUser?.hashCode() ?: 0)
        result = 31L * result + java.lang.Float.floatToIntBits(messageTextSize)
        result = 31L * result + emoteSize
        result = 31L * result + badgeSize
        result = 31L * result + emoteQuality.hashCode()
        result = 31L * result + (if (animateGifs) 1 else 0)
        result = 31L * result + animatedEmoteFps
        result = 31L * result + (if (enableOverlayEmotes) 1 else 0)
        result = 31L * result + (if (enableAlternatingLineShadows) 1 else 0)
        result = 31L * result + alternatingLineShadowStrength
        result = 31L * result + messageSpacingDp
        result = 31L * result + (if (dimPendingMessages) 1 else 0)
        return result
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
        messages.forEach(ChatAdapterUtils::invalidatePreparedMessage)
    }

    private fun currentLiveSettings() = LiveSettings(
        enableTimestamps = enableTimestamps,
        timestampFormat = timestampFormat,
        firstMsgVisibility = firstMsgVisibility,
        useRandomColors = useRandomColors,
        useReadableColors = useReadableColors,
        useBoldNames = useBoldNames,
        showNamePaints = showNamePaints,
        showStvBadges = showStvBadges,
        showKickBadges = showKickBadges,
        showPersonalEmotes = showPersonalEmotes,
        enableAlternatingLineShadows = enableAlternatingLineShadows,
        alternatingLineShadowStrength = alternatingLineShadowStrength,
        showSystemMessageEmotes = showSystemMessageEmotes,
        messageTextSize = messageTextSize,
        emoteSize = emoteSize,
        badgeSize = badgeSize,
        emoteQuality = emoteQuality,
        animateGifs = animateGifs,
        animatedEmoteFps = animatedEmoteFps,
        enableOverlayEmotes = enableOverlayEmotes,
        messageSpacingDp = messageSpacingDp,
        dimPendingMessages = dimPendingMessages,
    )

    fun updateLiveSettings(settings: LiveSettings): Boolean {
        if (currentLiveSettings() == settings) {
            return false
        }
        enableTimestamps = settings.enableTimestamps
        timestampFormat = settings.timestampFormat
        firstMsgVisibility = settings.firstMsgVisibility
        useRandomColors = settings.useRandomColors
        useReadableColors = settings.useReadableColors
        useBoldNames = settings.useBoldNames
        showNamePaints = settings.showNamePaints
        showStvBadges = settings.showStvBadges
        showKickBadges = settings.showKickBadges
        showPersonalEmotes = settings.showPersonalEmotes
        enableAlternatingLineShadows = settings.enableAlternatingLineShadows
        alternatingLineShadowStrength = settings.alternatingLineShadowStrength
        showSystemMessageEmotes = settings.showSystemMessageEmotes
        messageTextSize = settings.messageTextSize
        emoteSize = settings.emoteSize
        badgeSize = settings.badgeSize
        emoteQuality = settings.emoteQuality
        if (animatedEmoteFps != settings.animatedEmoteFps) {
            animatedEmoteFps = settings.animatedEmoteFps
            ChatAdapterUtils.updateAnimatedEmoteFps(settings.animatedEmoteFps)
        }
        if (animateGifs != settings.animateGifs && !settings.animateGifs) {
            ChatAdapterUtils.clearMasterEmotes()
        }
        animateGifs = settings.animateGifs
        enableOverlayEmotes = settings.enableOverlayEmotes
        messageSpacingDp = settings.messageSpacingDp
        dimPendingMessages = settings.dimPendingMessages
        invalidateFormatting()
        return true
    }

    private fun renderSignature(): Long = renderConfigSignature() * 31L + renderGeneration

    /**
     * Identifies the message a holder is bound to, so a late image load can tell whether the
     * holder still shows the same message before applying its update.
     *
     * Deliberately excludes the adapter position: the head of the list is trimmed constantly on
     * a busy channel, which shifts every position by one and used to change the key of every
     * visible row. That made [ViewHolder.isBoundTo] report false for rows that had not actually
     * changed, dropping their pending emote updates on the floor.
     */
    private fun messageBindKey(chatMessage: ChatMessage): String {
        return chatMessage.id
            ?: chatMessage.fullMsg
            ?: "${chatMessage.timestamp ?: 0L}:${chatMessage.userId.orEmpty()}:${chatMessage.message.orEmpty()}"
    }

    // Scroll-resilient double-tap detection: fast chat rebinds and shifts rows between the two
    // taps of a double-tap, so the pair is matched by tapped message instead of coordinates.
    private var lastTapBindKey: String? = null
    private var lastTapAt = 0L
    @Volatile
    var animationsFrozen: Boolean = false

    internal fun danmakuEmotes(message: ChatMessage, body: SpannableStringBuilder): List<Image> {
        val user = message.userId?.takeIf { showPersonalEmotes }?.let { id ->
            synchronized(stvUsers) { ChatAdapterUtils.lookupStvUser(stvUsers, id) }
        }
        val images = arrayListOf<Image>()
        ChatAdapterUtils.prepareEmotes(
            message, body.toString(), body, 0, images, null, enableOverlayEmotes, false, null,
            chatUrl, getEmoteBytes, localChatEmotes, showPersonalEmotes, personalEmoteSets, user,
            thirdPartyEmotes, savedLocalChatEmotes, savedLocalEmotes,
        )
        return images
    }

    internal fun loadDanmakuEmote(
        image: Image,
        size: Int,
        host: View,
        active: () -> Boolean,
        loaded: (Drawable) -> Unit,
    ) {
        val current = { active() && fragment.isAdded && fragment.view != null && host.isAttachedToWindow }
        ChatAdapterUtils.loadImage(fragment, image, emoteQuality, size, host, animatedEmoteFps, animateGifs, current) {
            if (it != null && current()) {
                loaded(ChatAdapterUtils.prepareDrawableForChat(fragment, it, size, host, animateGifs, animatedEmoteFps))
            }
        }
    }

    internal fun openDanmakuMessage(message: ChatMessage) {
        messageClickListener?.invoke(channelId, message)
    }

    private fun bindMessage(holder: ViewHolder, position: Int) {
        val messages = currentList
        val chatMessage = messages.getOrNull(position) ?: return
        val bindKey = messageBindKey(chatMessage)
        ChatAdapterUtils.beginImageBinding(holder.textView)
        val result = ChatAdapterUtils.prepareChatMessage(
            chatMessage, renderSignature(), enableTimestamps, timestampFormat, firstMsgVisibility, firstChatMsg, redeemedChatMsg, redeemedNoMsg,
            rewardChatMsg, null, useRandomColors, random, useReadableColors, isLightTheme, nameDisplay, useBoldNames, showNamePaints,
            namePaints, showStvBadges, showKickBadges, stvBadges, showPersonalEmotes, personalEmoteSets, stvUsers, enableOverlayEmotes, showSystemMessageEmotes,
            loggedInUser, chatUrl, getEmoteBytes, userColors, savedColors, localChatEmotes, thirdPartyEmotes, globalBadges, channelBadges, savedLocalChatEmotes, savedLocalBadges,
            savedLocalEmotes, holder.textView.context
        )
        val effectiveEmoteSize = if (chatMessage.isReply) (emoteSize * 0.7f).toInt().coerceAtLeast(12) else emoteSize.coerceAtLeast(1)
        val effectiveBadgeSize = if (chatMessage.isReply) (badgeSize * 0.7f).toInt().coerceAtLeast(10) else badgeSize.coerceAtLeast(1)
        ChatAdapterUtils.reserveImagePlaceholders(result.builder, result.images, effectiveEmoteSize, effectiveBadgeSize)
        if (ChatAdapterUtils.hasUserIdentity(chatMessage)) {
            val name = result.userName
            val nameStart = result.userNameStartIndex
            if (name != null && nameStart != null) {
                result.builder.setSpan(
                    object : ClickableSpan() {
                        override fun onClick(widget: View) {
                            if (chatMessage.isPending) return
                            selectedMessage = chatMessage
                            messageClickListener?.invoke(channelId, chatMessage)
                        }

                        override fun updateDrawState(ds: TextPaint) {}
                    },
                    nameStart,
                    nameStart + name.length,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }
        if (chatMessage.isReply) {
            // Indent the quoted-context lines so they read as subordinate to the row's own
            // message instead of looking like an independent chat line.
            val newlineIndex = result.builder.indexOf('\n')
            if (newlineIndex >= 0) {
                result.builder.setSpan(
                    LeadingMarginSpan.Standard((12f * holder.textView.context.resources.displayMetrics.density).toInt()),
                    0,
                    newlineIndex + 1,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }
        holder.bind(bindKey, chatMessage, result.builder, position, result.backgroundRes)
        if (result.images.isNotEmpty() || result.imagePaint != null) {
            ChatAdapterUtils.loadImages(
                fragment, holder.textView, { updatedBuilder ->
                    if (holder.isBoundTo(bindKey)) {
                        holder.updateFormattedText(updatedBuilder)
                    }
                }, result.images, result.imagePaint, result.userName, result.userNameStartIndex,
                backgroundColor, result.builder, effectiveEmoteSize, effectiveBadgeSize, emoteQuality, animateGifs, enableOverlayEmotes,
                animatedEmoteFps
            )
        }
    }

    private fun buildDialogChatRenderConfig(): DialogChatRenderConfig {
        return DialogChatRenderConfig(
            localChatEmotes = localChatEmotes,
            thirdPartyEmotes = thirdPartyEmotes,
            globalBadges = globalBadges,
            channelBadges = channelBadges,
            namePaints = namePaints,
            stvBadges = stvBadges,
            personalEmoteSets = personalEmoteSets,
            stvUsers = stvUsers,
            enableTimestamps = enableTimestamps,
            timestampFormat = timestampFormat,
            firstMsgVisibility = firstMsgVisibility,
            firstChatMsg = firstChatMsg,
            redeemedChatMsg = redeemedChatMsg,
            redeemedNoMsg = redeemedNoMsg,
            rewardChatMsg = rewardChatMsg,
            imageClick = { url, name, format, isAnimated, source, thirdParty, emoteId ->
                imageClickListener?.invoke(url, name, format, isAnimated, source, thirdParty, emoteId)
            },
            useRandomColors = useRandomColors,
            useReadableColors = useReadableColors,
            isLightTheme = isLightTheme,
            nameDisplay = nameDisplay,
            useBoldNames = useBoldNames,
            showNamePaints = showNamePaints,
            showStvBadges = showStvBadges,
            showKickBadges = showKickBadges,
            showPersonalEmotes = showPersonalEmotes,
            enableAlternatingLineShadows = enableAlternatingLineShadows,
            alternatingLineShadowStrength = alternatingLineShadowStrength,
            showSystemMessageEmotes = showSystemMessageEmotes,
            chatUrl = chatUrl,
            getEmoteBytes = getEmoteBytes,
            fragment = fragment,
            backgroundColor = dialogBackgroundColor,
            messageTextSize = messageTextSize,
            emoteSize = emoteSize.coerceAtLeast(1),
            badgeSize = badgeSize.coerceAtLeast(1),
            emoteQuality = emoteQuality,
            animateGifs = animateGifs,
            animatedEmoteFps = animatedEmoteFps,
            enableOverlayEmotes = enableOverlayEmotes,
            random = random,
            userColors = userColors,
            savedColors = savedColors,
            savedLocalChatEmotes = savedLocalChatEmotes,
            savedLocalBadges = savedLocalBadges,
            savedLocalEmotes = savedLocalEmotes,
            loggedInUser = loggedInUser,
        )
    }

    fun createMessageClickedChatAdapter(selectedMessageOverride: ChatMessage? = selectedMessage): MessageClickedChatAdapter {
        return MessageClickedChatAdapter(
            sourceMessagesProvider = { currentList },
            config = buildDialogChatRenderConfig(),
            replyClick = { chatMessage ->
                if (!chatMessage.isPending && chatMessage.id?.startsWith("pending") != true) {
                    replyClickListener?.invoke(chatMessage, true)
                }
            },
            selectedMessage = selectedMessageOverride,
        )
    }

    fun createReplyClickedChatAdapter(
        selectedMessageOverride: ChatMessage? = selectedMessage,
        visibleMessage: (ChatMessage) -> ChatMessage? = { it },
    ): ReplyClickedChatAdapter {
        return ReplyClickedChatAdapter(
            sourceMessages = currentList,
            config = buildDialogChatRenderConfig(),
            selectedMessage = selectedMessageOverride,
            visibleMessage = visibleMessage,
        )
    }

    private fun replyPreviewKey(chatMessage: ChatMessage): String? {
        if (!chatMessage.isReply) return null
        return listOfNotNull(
            chatMessage.reply?.threadParentId,
            chatMessage.reply?.userLogin,
            chatMessage.reply?.userName,
            chatMessage.reply?.message,
            chatMessage.timestamp?.toString(),
            chatMessage.fullMsg
        ).joinToString("|").takeIf { it.isNotBlank() }
    }

    private fun resolveMessageBackgroundColor(context: Context, position: Int, backgroundRes: Int): Int =
        ChatListParityUtils.resolveMessageBackgroundColor(
            messages = messages,
            context = context,
            position = position,
            surfaceColor = backgroundColor,
            backgroundRes = backgroundRes,
            enableAlternatingLineShadows = enableAlternatingLineShadows,
            alternatingLineShadowStrength = alternatingLineShadowStrength,
        )

    private fun resolveCurrentMessagePosition(chatMessage: ChatMessage, adapterPosition: Int, fallbackPosition: Int): Int =
        ChatListParityUtils.resolveCurrentMessagePosition(messages, chatMessage, adapterPosition, fallbackPosition)

    private fun resolveDividerColor(position: Int, backgroundColor: Int): ChatBackgroundUtils.DividerColors? =
        ChatListParityUtils.resolveDividerColor(
            messages = messages,
            position = position,
            surfaceColor = backgroundColor,
            enableAlternatingLineShadows = enableAlternatingLineShadows,
            alternatingLineShadowStrength = alternatingLineShadowStrength,
        )

    private fun parseRewardColor(color: String?): Int? {
        return runCatching { Color.parseColor(color) }.getOrNull()
    }

    private fun createRewardBackgroundDrawable(baseBackgroundColor: Int, rewardColor: Int): LayerDrawable {
        val stripeDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 0f
            setColor(ColorUtils.setAlphaComponent(rewardColor, 235))
        }
        val cardDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 10f
            setColor(
                ColorUtils.compositeColors(
                    ColorUtils.setAlphaComponent(rewardColor, 40),
                    baseBackgroundColor
                )
            )
        }
        val insetCardDrawable = InsetDrawable(cardDrawable, 18, 4, 8, 4)
        return LayerDrawable(arrayOf(stripeDrawable, insetCardDrawable)).apply {
            setLayerInset(0, 8, 4, 0, 4)
            setLayerSize(0, 6, -1)
        }
    }

    private fun createKicksBackgroundDrawable(baseBackgroundColor: Int): Drawable {
        val density = fragment.resources.displayMetrics.density
        val cyanBorderColor = Color.parseColor("#00E7C5")
        val cardColor = ColorUtils.compositeColors(
            Color.parseColor("#2000E7C5"),
            ColorUtils.compositeColors(Color.parseColor("#F00C1B20"), baseBackgroundColor)
        )
        val cardDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 10f * density
            setColor(cardColor)
            setStroke((1.5f * density).toInt().coerceAtLeast(1), cyanBorderColor)
        }
        val hInset = (6f * density).toInt()
        val vInset = (3f * density).toInt()
        return InsetDrawable(cardDrawable, hInset, vInset, hInset, vInset)
    }

    private fun createGiftedSubBackgroundDrawable(baseBackgroundColor: Int, accentColor: Int): LayerDrawable {
        val density = fragment.resources.displayMetrics.density
        val cardColor = ColorUtils.compositeColors(
            Color.parseColor("#F0181A1D"),
            baseBackgroundColor
        )
        val stripeDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 2f * density
            setColor(accentColor)
        }
        val cardDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 8f * density
            setColor(cardColor)
        }
        val insetCard = InsetDrawable(
            cardDrawable,
            (14f * density).toInt(),
            (2.5f * density).toInt(),
            (6f * density).toInt(),
            (2.5f * density).toInt()
        )
        return LayerDrawable(arrayOf(stripeDrawable, insetCard)).apply {
            val leftStripeInset = (8f * density).toInt()
            val vStripeInset = (2.5f * density).toInt()
            setLayerInset(0, leftStripeInset, vStripeInset, 0, vStripeInset)
            setLayerSize(0, (4f * density).toInt().coerceAtLeast(1), -1)
        }
    }

    override fun onViewAttachedToWindow(holder: ViewHolder) {
        super.onViewAttachedToWindow(holder)
        if (animateGifs && !animationsFrozen && holder.itemView.isShown) {
            ChatAdapterUtils.startSpanAnimations(holder.textView.text)
        }
    }

    override fun onViewDetachedFromWindow(holder: ViewHolder) {
        super.onViewDetachedFromWindow(holder)
        if (animateGifs) {
            ChatAdapterUtils.stopSpanAnimations(holder.textView.text)
        }
    }

    override fun onViewRecycled(holder: ViewHolder) {
        ChatAdapterUtils.clearImageBinding(holder.textView)
        // Recycle can precede detach; stop frame callbacks here so an animated
        // row can't keep decoding after it leaves the pool.
        if (animateGifs) {
            ChatAdapterUtils.stopSpanAnimations(holder.textView.text)
        }
        super.onViewRecycled(holder)
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        for (i in 0 until recyclerView.childCount) {
            val textView = recyclerView.getChildAt(i).findViewById<TextView>(R.id.chatMessageText) ?: continue
            ChatAdapterUtils.clearImageBinding(textView)
            if (animateGifs) ChatAdapterUtils.stopSpanAnimations(textView.text)
        }
        synchronized(savedLocalChatEmotes) { savedLocalChatEmotes.clear() }
        synchronized(savedLocalBadges) { savedLocalBadges.clear() }
        synchronized(savedLocalEmotes) { savedLocalEmotes.clear() }
        expandedReplyPreviewKeys.clear()
        truncatableReplyPreviewKeys.clear()
        super.onDetachedFromRecyclerView(recyclerView)
    }

    inner class ViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {

        private val containerView: View = itemView.findViewById(R.id.chatMessageContainer)
        private val dividerView: View = itemView.findViewById(R.id.chatLineDivider)
        private val dividerHighlightView: View = itemView.findViewById(R.id.chatLineDividerHighlight)
        private val dividerShadowView: View = itemView.findViewById(R.id.chatLineDividerShadow)
        val textView: TextView = itemView.findViewById(R.id.chatMessageText)
        private val expandView: ImageView = itemView.findViewById(R.id.chatMessageExpand)
        private var currentBindKey: String? = null
        private var bindSeq = 0L
        private var lastDownX = 0f
        private var lastDownY = 0f

        // Set while the current gesture carries more than one pointer, so palm contact
        // cannot open the message/user card or stack dialogs.
        private var gestureHasMultiplePointers = false

        fun isBoundTo(bindKey: String): Boolean = currentBindKey == bindKey

        fun updateFormattedText(updatedBuilder: SpannableStringBuilder) {
            textView.text = updatedBuilder
            if (animateGifs && animationsFrozen) {
                ChatAdapterUtils.stopSpanAnimations(updatedBuilder)
            }
        }

        @android.annotation.SuppressLint("ClickableViewAccessibility")
        fun bind(bindKey: String, chatMessage: ChatMessage, formattedMessage: SpannableStringBuilder, position: Int, backgroundRes: Int) {
            if (animateGifs && textView.text !== formattedMessage) {
                ChatAdapterUtils.stopSpanAnimations(textView.text)
            }
            currentBindKey = bindKey
            bindSeq++
            val boundSeq = bindSeq
            val currentPosition = resolveCurrentMessagePosition(chatMessage, bindingAdapterPosition, position)
            val resolvedBackgroundColor = resolveMessageBackgroundColor(textView.context, currentPosition, backgroundRes)
            itemView.setBackgroundColor(resolvedBackgroundColor)
            val dividerColors = resolveDividerColor(currentPosition, resolvedBackgroundColor)
            val previewKey = replyPreviewKey(chatMessage)
            val expanded = previewKey != null && previewKey in expandedReplyPreviewKeys
            val rewardColor = parseRewardColor(chatMessage.reward?.backgroundColor)
            val isRewardRedemption = chatMessage.reward?.title != null
            val density = textView.resources.displayMetrics.density
            val hPadding = (6f * density).toInt()
            val vPaddingNormal = (messageSpacingDp.coerceIn(0, 12) * density).toInt()
            val isPrecededByReplyPreview = currentPosition > 0 &&
                ChatListParityUtils.sharesVisualBlockWithPrevious(messages, currentPosition)
            val isKicksDonation = chatMessage.kicksDonation != null
            val isGiftedSub = chatMessage.giftedSubInfo != null
            textView.apply {
                movementMethod = if (chatMessage.isReply) null else LinkMovementMethod.getInstance()
                maxLines = if (chatMessage.isReply && !expanded) 3 else Int.MAX_VALUE
                ellipsize = if (chatMessage.isReply && !expanded) TextUtils.TruncateAt.END else null
                text = formattedMessage
                textSize = if (chatMessage.isReply) messageTextSize * 0.88f else messageTextSize
                alpha = when {
                    chatMessage.isPending && dimPendingMessages -> 0.55f
                    chatMessage.isDeleted -> 0.62f
                    chatMessage.isReply -> if (isLightTheme) 1f else 0.88f
                    else -> 1f
                }
                when {
                    isKicksDonation -> {
                        containerView.background = createKicksBackgroundDrawable(resolvedBackgroundColor)
                        val hPad = (16f * density).toInt()
                        val vPad = (8f * density).toInt()
                        setPaddingRelative(hPad, vPad, hPad, vPad)
                    }
                    isGiftedSub -> {
                        val gifterColor = ChatAdapterUtils.getSavedColor(
                            chatMessage.giftedSubInfo.gifterColor ?: chatMessage.color ?: "#00E701",
                            savedColors, useReadableColors, isLightTheme = false,
                        )
                        containerView.background = createGiftedSubBackgroundDrawable(resolvedBackgroundColor, gifterColor)
                        val hPadLeft = (22f * density).toInt()
                        val hPadRight = (12f * density).toInt()
                        val vPad = (6f * density).toInt()
                        setPaddingRelative(hPadLeft, vPad, hPadRight, vPad)
                    }
                    isRewardRedemption -> {
                        val effectiveRewardColor = rewardColor ?: Color.parseColor("#53FC18")
                        containerView.background = createRewardBackgroundDrawable(resolvedBackgroundColor, effectiveRewardColor)
                        val hPadRewardLeft = (26f * density).toInt()
                        val vPadReward = (6f * density).toInt()
                        val hPadRewardRight = (12f * density).toInt()
                        setPaddingRelative(hPadRewardLeft, vPadReward, hPadRewardRight, vPadReward)
                    }
                    chatMessage.isReply -> {
                        containerView.setBackgroundColor(resolvedBackgroundColor)
                        val topPad = vPaddingNormal
                        val bottomPad = (1f * density).toInt()
                        setPaddingRelative(hPadding, topPad, hPadding, bottomPad)
                    }
                    isPrecededByReplyPreview -> {
                        containerView.setBackgroundColor(resolvedBackgroundColor)
                        val topPad = (1.5f * density).toInt()
                        setPaddingRelative(hPadding, topPad, hPadding, vPaddingNormal)
                    }
                    else -> {
                        containerView.setBackgroundColor(resolvedBackgroundColor)
                        setPaddingRelative(hPadding, vPaddingNormal, hPadding, vPaddingNormal)
                    }
                }
                if (chatMessage.isReply) {
                    setLineSpacing(0f, 1.08f)
                } else {
                    setLineSpacing(0f, 1.12f)
                }
                val minContentHeight = if (chatMessage.isReply) {
                    (emoteSize * 0.7f).toInt().coerceAtLeast(12)
                } else {
                    (22f * density).toInt().coerceAtLeast(badgeSize)
                }
                minHeight = minContentHeight + paddingTop + paddingBottom
                minimumHeight = minHeight
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                if (chatMessage.isReply) {
                    TooltipCompat.setTooltipText(this, chatMessage.replyParent?.message ?: chatMessage.replyParent?.systemMsg)
                    setOnClickListener { handleMessageTap(chatMessage, bindingAdapterPosition) }
                    updateReplyExpandUi(showExpand = expanded || (previewKey != null && previewKey in truncatableReplyPreviewKeys), expanded = expanded)
                    doOnLayout {
                        if (boundSeq != bindSeq || !isBoundTo(bindKey)) return@doOnLayout
                        val layout = layout ?: return@doOnLayout
                        if (expanded) {
                            truncatableReplyPreviewKeys.add(previewKey)
                            updateReplyExpandUi(showExpand = true, expanded = true)
                            return@doOnLayout
                        }
                        val lastLine = layout.lineCount - 1
                        val text = layout.text
                        var visibleLength = text.length
                        while (visibleLength > 0 && text[visibleLength - 1].isWhitespace()) {
                            visibleLength--
                        }
                        val isTruncated = layout.lineCount > 3 ||
                            (lastLine >= 0 && (layout.getLineEnd(lastLine) < visibleLength || layout.getEllipsisCount(lastLine) > 0))
                        if (isTruncated) {
                            previewKey?.let { truncatableReplyPreviewKeys.add(it) }
                        }
                        updateReplyExpandUi(
                            showExpand = isTruncated || (previewKey != null && previewKey in truncatableReplyPreviewKeys),
                            expanded = false
                        )
                    }
                } else {
                    updateReplyExpandUi(showExpand = false, expanded = false)
                    TooltipCompat.setTooltipText(this, chatMessage.message ?: chatMessage.systemMsg)
                    setOnClickListener { handleMessageTap(chatMessage, bindingAdapterPosition) }
                }
                setOnTouchListener { _, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            lastDownX = event.x
                            lastDownY = event.y
                            gestureHasMultiplePointers = false
                        }
                        MotionEvent.ACTION_POINTER_DOWN -> gestureHasMultiplePointers = true
                    }
                    false
                }
                setOnLongClickListener { view ->
                    val tv = view as? TextView ?: return@setOnLongClickListener false
                    val emoteSpan = findEmoteSpanAt(tv, lastDownX, lastDownY)
                    if (emoteSpan != null && imageClickListener != null) {
                        imageClickListener.invoke(
                            emoteSpan.url,
                            emoteSpan.name,
                            emoteSpan.format,
                            emoteSpan.isAnimated,
                            emoteSpan.source,
                            emoteSpan.thirdParty,
                            emoteSpan.emoteId
                        )
                        true
                    } else {
                        if (!gestureHasMultiplePointers && !chatMessage.isPending) {
                            // Long-press on a quote preview row opens the reply conversation thread;
                            // long-press on a regular message row opens the sender's user card.
                            if (isSyntheticQuoteRow(chatMessage)) {
                                val threadSeed = findPairedReplyMessage(chatMessage, bindingAdapterPosition)
                                    ?: chatMessage.replyParent
                                    ?: chatMessage
                                val hasThreadId = !threadSeed.reply?.threadParentId.isNullOrBlank() || !threadSeed.id.isNullOrBlank()
                                if (!threadSeed.isPending &&
                                    threadSeed.id?.startsWith("pending") != true &&
                                    hasThreadId
                                ) {
                                    replyClickListener?.invoke(threadSeed, false)
                                }
                            } else {
                                selectedMessage = chatMessage
                                if (ChatAdapterUtils.hasUserIdentity(chatMessage)) {
                                    messageClickListener?.invoke(channelId, chatMessage)
                                }
                            }
                        }
                        true
                    }
                }
            }
            dividerView.isVisible = dividerColors != null && !isGiftedSub
            dividerColors?.let {
                dividerHighlightView.setBackgroundColor(it.highlightColor)
                dividerShadowView.setBackgroundColor(it.shadowColor)
            }
            expandView.setOnClickListener {
                val key = previewKey ?: return@setOnClickListener
                if (key in expandedReplyPreviewKeys) {
                    expandedReplyPreviewKeys.remove(key)
                } else {
                    expandedReplyPreviewKeys.add(key)
                }
                val adapterPosition = bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION } ?: return@setOnClickListener
                notifyItemChanged(adapterPosition, PAYLOAD_REFORMAT)
            }
        }

        // Official-app gesture model: single tap on the message text is a no-op, a quick second
        // tap on the same message opens reply mode for it. Username taps open the card via
        // the ClickableSpan added in bindMessage. Reply previews (synthetic quote rows) forward
        // their gestures to the reply message that follows them.
        private fun handleMessageTap(message: ChatMessage, position: Int) {
            if (message.isPending) return
            val now = SystemClock.elapsedRealtime()
            val bindKey = messageBindKey(message)
            val isDoubleTap = !gestureHasMultiplePointers &&
                now - lastTapAt < 300L &&
                lastTapBindKey == bindKey
            lastTapBindKey = if (isDoubleTap) null else bindKey
            lastTapAt = if (isDoubleTap) 0L else now
            if (!isDoubleTap) return
            // The synthetic quote preview row (isReply, no server id) precedes its reply message; a
            // double-tap on either targets the reply message itself.
            val target = if (isSyntheticQuoteRow(message)) {
                findPairedReplyMessage(message, position)
            } else {
                message
            }
            if (target != null && ChatAdapterUtils.hasUserIdentity(target)) {
                if (target.isPending || target.id?.startsWith("pending") == true) return
                selectedMessage = target
                replyModeClickListener?.invoke(target)
            }
        }

        private fun findPairedReplyMessage(message: ChatMessage, position: Int): ChatMessage? {
            if (!isSyntheticQuoteRow(message) || position == RecyclerView.NO_POSITION || position + 1 >= currentList.size) {
                return null
            }
            val parentId = message.reply?.threadParentId?.takeIf { it.isNotBlank() } ?: return null
            return currentList.getOrNull(position + 1)?.takeIf {
                !it.isReply && it.id != null && it.reply?.threadParentId == parentId
            }
        }

        private fun isSyntheticQuoteRow(message: ChatMessage): Boolean =
            message.isReply && (message.id == null || message.id.startsWith("pending_reply:"))

        private fun updateReplyExpandUi(showExpand: Boolean, expanded: Boolean) {
            expandView.isVisible = showExpand
            expandView.isEnabled = showExpand
            expandView.rotation = if (expanded) 180f else 0f
            expandView.contentDescription = textView.context.getString(
                if (expanded) R.string.pinned_message_collapse else R.string.pinned_message_expand
            )
            textView.updateLayoutParams<ConstraintLayout.LayoutParams> {
                endToStart = if (showExpand) R.id.chatMessageExpand else ConstraintLayout.LayoutParams.UNSET
                endToEnd = if (showExpand) ConstraintLayout.LayoutParams.UNSET else ConstraintLayout.LayoutParams.PARENT_ID
            }
        }

        private fun findEmoteSpanAt(tv: TextView, touchX: Float, touchY: Float): ChatEmoteSpan? {
            val layout = tv.layout ?: return null
            val spanned = tv.text as? Spanned ?: return null
            if (spanned.isEmpty() || layout.lineCount == 0) return null

            val x = (touchX - tv.totalPaddingLeft + tv.scrollX).coerceAtLeast(0f)
            val y = (touchY - tv.totalPaddingTop + tv.scrollY).coerceAtLeast(0f)

            val line = layout.getLineForVertical(y.toInt())
            val lineTop = layout.getLineTop(line)
            val lineBottom = layout.getLineBottom(line)
            if (y < lineTop || y > lineBottom) return null

            val lineStart = layout.getLineStart(line)
            val lineEnd = layout.getLineEnd(line)
            val candidateSpans = spanned.getSpans(lineStart, lineEnd, ChatEmoteSpan::class.java)
            if (candidateSpans.isEmpty()) return null

            val density = tv.resources.displayMetrics.density
            val slop = 10f * density

            var bestSpan: ChatEmoteSpan? = null
            var minDistance = Float.MAX_VALUE

            for (span in candidateSpans) {
                val spanStart = spanned.getSpanStart(span)
                val spanEnd = spanned.getSpanEnd(span)
                if (spanStart < 0 || spanEnd < 0) continue

                val spanLeft = layout.getPrimaryHorizontal(spanStart)
                val spanRight = layout.getPrimaryHorizontal(spanEnd)
                val minX = minOf(spanLeft, spanRight)
                val maxX = maxOf(spanLeft, spanRight)

                if (x in (minX - slop)..(maxX + slop)) {
                    val center = (minX + maxX) / 2f
                    val distance = kotlin.math.abs(x - center)
                    if (distance < minDistance) {
                        minDistance = distance
                        bestSpan = span
                    }
                }
            }
            return bestSpan
        }
    }
}
