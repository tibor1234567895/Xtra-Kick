package com.xtrakick.app.ui.chat

import android.content.Context
import android.os.Bundle
import android.text.Spannable
import android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.text.getSpans
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.RecyclerView
import com.xtrakick.app.R
import com.xtrakick.app.model.chat.ChatBadge
import com.xtrakick.app.model.chat.ChatEmote
import com.xtrakick.app.model.chat.ChatMessage
import com.xtrakick.app.model.chat.Emote
import com.xtrakick.app.model.chat.NamePaint
import com.xtrakick.app.model.chat.Reply
import com.xtrakick.app.model.chat.StvBadge
import com.xtrakick.app.model.chat.StvUser
import com.xtrakick.app.ui.view.NamePaintImageSpan
import com.xtrakick.app.util.chat.ChatAdapterUtils
import com.xtrakick.app.util.chat.ChatBackgroundUtils
import com.xtrakick.app.util.chat.ChatListParityUtils
import java.util.Random

/**
 * Immutable rendering configuration shared by [MessageClickedChatAdapter] and [ReplyClickedChatAdapter].
 * Computes visual parity locally per dialog list without reading or mutating [ChatMessage.visualParitySlot].
 */
class DialogChatRenderConfig(
    val localChatEmotes: List<ChatEmote>,
    val thirdPartyEmotes: List<Emote>,
    val globalBadges: List<ChatBadge>,
    val channelBadges: List<ChatBadge>,
    val namePaints: List<NamePaint>,
    val stvBadges: List<StvBadge>,
    val personalEmoteSets: Map<String, List<Emote>>,
    val stvUsers: List<StvUser>,
    val enableTimestamps: Boolean,
    val timestampFormat: String?,
    val firstMsgVisibility: Int,
    val firstChatMsg: String,
    val redeemedChatMsg: String,
    val redeemedNoMsg: String,
    val rewardChatMsg: String,
    val imageClick: (String?, String?, String?, Boolean?, Int?, Boolean?, String?) -> Unit,
    val useRandomColors: Boolean,
    val useReadableColors: Boolean,
    val isLightTheme: Boolean,
    val nameDisplay: String?,
    val useBoldNames: Boolean,
    val showNamePaints: Boolean,
    val showStvBadges: Boolean,
    val showKickBadges: Boolean,
    val showPersonalEmotes: Boolean,
    val enableAlternatingLineShadows: Boolean,
    val alternatingLineShadowStrength: Int,
    val showSystemMessageEmotes: Boolean,
    val chatUrl: String?,
    val getEmoteBytes: ((String, Pair<Long, Int>) -> ByteArray?)?,
    val fragment: Fragment,
    val backgroundColor: Int,
    val messageTextSize: Float,
    val emoteSize: Int,
    val badgeSize: Int,
    val emoteQuality: String,
    val animateGifs: Boolean,
    val animatedEmoteFps: Int = 30,
    val enableOverlayEmotes: Boolean,
    val random: Random,
    val userColors: HashMap<String, Int>,
    val savedColors: HashMap<String, Int>,
    val savedLocalChatEmotes: MutableMap<String, ByteArray>,
    val savedLocalBadges: MutableMap<String, ByteArray>,
    val savedLocalEmotes: MutableMap<String, ByteArray>,
    val loggedInUser: String?,
) {
    val renderConfigSignature: Long = run {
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
        result = 31L * result + messageTextSize.toBits()
        result = 31L * result + emoteSize
        result = 31L * result + badgeSize
        result = 31L * result + emoteQuality.hashCode()
        result = 31L * result + (if (animateGifs) 1 else 0)
        result = 31L * result + animatedEmoteFps
        result = 31L * result + (if (enableOverlayEmotes) 1 else 0)
        result
    }

    fun prepareMessage(chatMessage: ChatMessage, renderSignature: Long, context: Context) =
        ChatAdapterUtils.prepareChatMessage(
            chatMessage, renderSignature, enableTimestamps, timestampFormat, firstMsgVisibility, firstChatMsg,
            redeemedChatMsg, redeemedNoMsg, rewardChatMsg, imageClick,
            useRandomColors, random, useReadableColors, isLightTheme, nameDisplay, useBoldNames, showNamePaints,
            namePaints, showStvBadges, showKickBadges, stvBadges, showPersonalEmotes, personalEmoteSets, stvUsers,
            enableOverlayEmotes, showSystemMessageEmotes, loggedInUser, chatUrl, getEmoteBytes, userColors,
            savedColors, localChatEmotes, thirdPartyEmotes, globalBadges, channelBadges, savedLocalChatEmotes,
            savedLocalBadges, savedLocalEmotes, context
        )

    fun resolveLocalBackgroundColor(
        context: Context,
        visualParitySlot: Int,
        backgroundRes: Int,
    ): Int {
        val overlayColor = backgroundRes.takeIf { it != 0 }?.let { ContextCompat.getColor(context, it) }
        return ChatBackgroundUtils.resolveMessageBackgroundColor(
            surfaceColor = backgroundColor,
            overlayColor = overlayColor,
            alternatingLineShadowEnabled = enableAlternatingLineShadows,
            alternatingLineShadowStrength = alternatingLineShadowStrength,
            position = visualParitySlot,
        )
    }

    fun resolveLocalDividerColor(
        messages: List<ChatMessage>,
        position: Int,
        rowBackgroundColor: Int,
    ): ChatBackgroundUtils.DividerColors? =
        ChatListParityUtils.resolveDividerColor(
            messages = messages,
            position = position,
            surfaceColor = rowBackgroundColor,
            enableAlternatingLineShadows = enableAlternatingLineShadows,
            alternatingLineShadowStrength = alternatingLineShadowStrength,
        )

    fun resolveSelectedBackgroundColor(context: Context): Int =
        ChatListParityUtils.resolveSelectedBackgroundColor(context, backgroundColor)

    fun detachRecyclerView(recyclerView: RecyclerView) {
        for (i in 0 until recyclerView.childCount) {
            val textView = recyclerView.getChildAt(i).findViewById<TextView>(R.id.chatMessageText) ?: continue
            ChatAdapterUtils.clearImageBinding(textView)
            if (animateGifs) ChatAdapterUtils.stopSpanAnimations(textView.text)
        }
    }

    /**
     * Maintains O(1) per-row visual parity slots locally for dialog adapters without mutating
     * [ChatMessage.visualParitySlot] and without flipping stripe colors when head rows are evicted.
     */
    internal class LocalParityTracker(initialMessages: List<ChatMessage>) {
        private val slots = ArrayList<Int>(initialMessages.size)
        private var nextSlot = 0

        init {
            rebuild(initialMessages)
        }

        fun slotAt(position: Int): Int =
            if (position in slots.indices) slots[position] else position.coerceAtLeast(0)

        fun rebuild(messages: List<ChatMessage>) {
            slots.clear()
            nextSlot = 0
            for (i in messages.indices) {
                val slot = if (i > 0 && ChatListParityUtils.sharesVisualBlockWithPrevious(messages, i)) {
                    slots[i - 1]
                } else {
                    nextSlot++
                }
                slots.add(slot)
            }
        }

        fun evictAt(index: Int) {
            slots.removeAt(index)
        }

        fun evictHead(count: Int) {
            val removeCount = count.coerceAtMost(slots.size)
            if (removeCount > 0) {
                slots.subList(0, removeCount).clear()
            }
        }

        fun append(messages: List<ChatMessage>, startIndex: Int) {
            for (i in startIndex until messages.size) {
                val slot = if (i > 0 && i - 1 < slots.size && ChatListParityUtils.sharesVisualBlockWithPrevious(messages, i)) {
                    slots[i - 1]
                } else {
                    nextSlot++
                }
                slots.add(slot)
            }
        }

        fun prepend(messages: List<ChatMessage>, insertedCount: Int) {
            if (insertedCount <= 0) return
            if (slots.isEmpty()) {
                rebuild(messages)
                return
            }
            val firstExistingSlot = slots[0]
            val prefixSlots = IntArray(insertedCount)
            var currentSlot = firstExistingSlot
            for (i in insertedCount - 1 downTo 0) {
                val sharesWithNext = i + 1 < messages.size && ChatListParityUtils.sharesVisualBlockWithPrevious(messages, i + 1)
                if (!sharesWithNext) {
                    currentSlot -= 1
                }
                prefixSlots[i] = currentSlot
            }
            val prefixList = ArrayList<Int>(insertedCount)
            for (slot in prefixSlots) prefixList.add(slot)
            slots.addAll(0, prefixList)
        }
    }

    companion object {
        private const val KEY_SEED_ID = "seed_id"
        private const val KEY_SEED_USER_ID = "seed_user_id"
        private const val KEY_SEED_USER_LOGIN = "seed_user_login"
        private const val KEY_SEED_USER_NAME = "seed_user_name"
        private const val KEY_SEED_MESSAGE = "seed_message"
        private const val KEY_SEED_TIMESTAMP = "seed_timestamp"
        private const val KEY_SEED_PARENT_ID = "seed_parent_id"
        private const val KEY_SEED_REPLY_LOGIN = "seed_reply_login"
        private const val KEY_SEED_REPLY_USER_ID = "seed_reply_user_id"
        private const val KEY_SEED_REPLY_NAME = "seed_reply_name"
        private const val KEY_SEED_REPLY_MESSAGE = "seed_reply_message"

        fun writeMessageSeed(out: Bundle, msg: ChatMessage?, includeReply: Boolean) {
            if (msg == null) return
            out.putString(KEY_SEED_ID, msg.id)
            out.putString(KEY_SEED_USER_ID, msg.userId)
            out.putString(KEY_SEED_USER_LOGIN, msg.userLogin)
            out.putString(KEY_SEED_USER_NAME, msg.userName)
            out.putString(KEY_SEED_MESSAGE, msg.message)
            msg.timestamp?.let { out.putLong(KEY_SEED_TIMESTAMP, it) }
            if (includeReply) {
                msg.reply?.let { reply ->
                    out.putString(KEY_SEED_PARENT_ID, reply.threadParentId)
                    out.putString(KEY_SEED_REPLY_USER_ID, reply.userId)
                    out.putString(KEY_SEED_REPLY_LOGIN, reply.userLogin)
                    out.putString(KEY_SEED_REPLY_NAME, reply.userName)
                    out.putString(KEY_SEED_REPLY_MESSAGE, reply.message)
                }
            }
        }

        fun readMessageSeed(bundle: Bundle?, requireThreadIdentity: Boolean): ChatMessage? {
            if (bundle == null) return null
            val id = bundle.getString(KEY_SEED_ID)
            val parentId = if (requireThreadIdentity) bundle.getString(KEY_SEED_PARENT_ID) else null
            val userId = bundle.getString(KEY_SEED_USER_ID)
            val userLogin = bundle.getString(KEY_SEED_USER_LOGIN)
            val userName = bundle.getString(KEY_SEED_USER_NAME)
            val message = bundle.getString(KEY_SEED_MESSAGE)
            if (requireThreadIdentity) {
                if (id.isNullOrBlank() && parentId.isNullOrBlank()) return null
            } else {
                if (userId.isNullOrBlank() && userLogin.isNullOrBlank() && userName.isNullOrBlank()) return null
            }
            val timestamp = if (bundle.containsKey(KEY_SEED_TIMESTAMP)) bundle.getLong(KEY_SEED_TIMESTAMP) else null
            val reply = parentId?.takeIf { it.isNotBlank() }?.let {
                Reply(
                    threadParentId = it,
                    userId = bundle.getString(KEY_SEED_REPLY_USER_ID),
                    userLogin = bundle.getString(KEY_SEED_REPLY_LOGIN),
                    userName = bundle.getString(KEY_SEED_REPLY_NAME),
                    message = bundle.getString(KEY_SEED_REPLY_MESSAGE),
                )
            }
            return ChatMessage(
                id = id,
                userId = userId,
                userLogin = userLogin,
                userName = userName,
                message = message,
                reply = reply,
                timestamp = timestamp,
            )
        }

        fun syncNamePaintBackground(textView: TextView, backgroundColor: Int) {
            val spannable = textView.text as? Spannable ?: return
            val spans = spannable.getSpans<NamePaintImageSpan>()
            if (spans.isEmpty()) return
            var changed = false
            for (span in spans) {
                if (span.backgroundColor != backgroundColor) {
                    span.backgroundColor = backgroundColor
                    spannable.setSpan(span, spannable.getSpanStart(span), spannable.getSpanEnd(span), SPAN_EXCLUSIVE_EXCLUSIVE)
                    changed = true
                }
            }
            if (changed) textView.invalidate()
        }

        fun messageBindKey(chatMessage: ChatMessage): String =
            "${if (chatMessage.isReply) "reply" else "msg"}:${chatMessage.id ?: "${chatMessage.timestamp}:${chatMessage.userLogin}:${chatMessage.message}"}"

        /**
         * Resolves a potentially reconstructed seed (e.g., from `savedInstanceState` after Activity
         * recreation) to the matching live `ChatMessage` instance inside [messages] so reference
         * equality (`===`), selection highlight, scroll positioning, and rich metadata (badges) are preserved.
         */
        internal fun resolveSelectedMessageInstance(messages: List<ChatMessage>, seed: ChatMessage?): ChatMessage? {
            if (seed == null) return null
            if (messages.any { it === seed }) return seed
            val seedId = seed.id?.takeIf { it.isNotBlank() }
            if (seedId != null) {
                messages.lastOrNull { !it.isReply && it.id == seedId }?.let { return it }
            }
            if (seed.timestamp != null || !seed.message.isNullOrBlank()) {
                messages.lastOrNull { candidate ->
                    !candidate.isReply &&
                        candidate.timestamp == seed.timestamp &&
                        candidate.message == seed.message &&
                        sameNonBlankIdentity(candidate, seed)
                }?.let { return it }
            }
            return seed
        }

        internal fun sameNonBlankIdentity(left: ChatMessage, right: ChatMessage): Boolean {
            return (!left.userLogin.isNullOrBlank() && left.userLogin.equals(right.userLogin, ignoreCase = true)) ||
                (!left.userName.isNullOrBlank() && left.userName.equals(right.userName, ignoreCase = true)) ||
                (!left.userId.isNullOrBlank() && left.userId == right.userId)
        }
    }
}
