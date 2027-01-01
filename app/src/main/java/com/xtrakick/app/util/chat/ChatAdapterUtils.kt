package com.xtrakick.app.util.chat

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Typeface
import android.graphics.drawable.Animatable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
import android.text.TextPaint
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.text.style.ImageSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.URLSpan
import android.text.util.Linkify
import android.util.Patterns
import android.view.View
import androidx.core.text.getSpans
import androidx.core.text.util.LinkifyCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import coil3.asDrawable
import coil3.imageLoader
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.xtrakick.app.BuildConfig
import com.xtrakick.app.R
import com.xtrakick.app.util.DiagnosticLogger
import com.xtrakick.app.model.chat.ChatMessage
import com.xtrakick.app.model.chat.Emote
import com.xtrakick.app.model.chat.Image
import com.xtrakick.app.model.chat.NamePaint
import com.xtrakick.app.model.chat.StvBadge
import com.xtrakick.app.model.chat.StvUser
import com.xtrakick.app.model.chat.ChatBadge
import com.xtrakick.app.model.chat.ChatEmote
import com.xtrakick.app.model.chat.ChatEmoteSpan
import com.xtrakick.app.repository.KickInlineBadgeData
import com.xtrakick.app.ui.view.CenteredImageSpan
import com.xtrakick.app.ui.view.NamePaintImageSpan
import com.xtrakick.app.ui.view.NamePaintSpan
import com.xtrakick.app.util.KickApiHelper
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.LinkedHashMap
import java.util.Random
import java.util.WeakHashMap
import kotlin.math.floor
import kotlin.math.pow

object ChatAdapterUtils {

    /** Neutral grey already used throughout this file for system/notice text. */
    private const val FALLBACK_USERNAME_COLOR = 0xFF999999.toInt()
    private const val DEFAULT_ANIMATED_EMOTE_FPS = 15
    private val BASE_CHAT_IMAGE_HEADERS = mapOf("User-Agent" to "Xtra/" + BuildConfig.VERSION_NAME)
    private val KICK_CHAT_IMAGE_HEADERS = mapOf(
        "User-Agent" to "Xtra/" + BuildConfig.VERSION_NAME,
        "Referer" to "https://kick.com/"
    )
    private val BASE_COIL_HEADERS = NetworkHeaders.Builder().apply {
        BASE_CHAT_IMAGE_HEADERS.forEach { (k, v) -> add(k, v) }
    }.build()
    private val KICK_COIL_HEADERS = NetworkHeaders.Builder().apply {
        KICK_CHAT_IMAGE_HEADERS.forEach { (k, v) -> add(k, v) }
    }.build()
    private val animatedFrameSchedulers = Collections.synchronizedMap(
        WeakHashMap<View, AnimatedFrameScheduler>()
    )

    private class AnimatedFrameScheduler(rootView: View, framesPerSecond: Int) {
        private val rootViewRef = WeakReference(rootView)
        private val dirtyViews = Collections.synchronizedMap(WeakHashMap<View, Unit>())
        private var frameIntervalMs = frameIntervalMs(framesPerSecond)
        private var lastInvalidateMs = 0L
        private var invalidateScheduled = false
        private val invalidateRunnable = Runnable {
            invalidateScheduled = false
            lastInvalidateMs = SystemClock.uptimeMillis()
            val views = synchronized(dirtyViews) {
                // Weak keys can disappear after a size check, so avoid toList's singleton shortcut.
                val snapshot = ArrayList<View>()
                val iterator = dirtyViews.keys.iterator()
                while (iterator.hasNext()) {
                    snapshot.add(iterator.next())
                }
                dirtyViews.clear()
                snapshot
            }
            views.forEach(View::invalidate)
        }

        fun updateFrameRate(framesPerSecond: Int) {
            frameIntervalMs = frameIntervalMs(framesPerSecond)
        }

        fun requestInvalidate(view: View) {
            if (!view.isShown) return
            dirtyViews[view] = Unit
            val rootView = rootViewRef.get() ?: return
            val now = SystemClock.uptimeMillis()
            val delayMs = frameIntervalMs - (now - lastInvalidateMs)
            if (delayMs <= 0L) {
                if (invalidateScheduled) {
                    rootView.removeCallbacks(invalidateRunnable)
                    invalidateScheduled = false
                }
                invalidateRunnable.run()
            } else if (!invalidateScheduled) {
                invalidateScheduled = true
                rootView.postDelayed(invalidateRunnable, delayMs)
            }
        }

        companion object {
            private fun frameIntervalMs(framesPerSecond: Int): Long =
                (1_000L / framesPerSecond.coerceIn(5, 60)).coerceAtLeast(1L)
        }
    }

    private fun animatedFrameScheduler(itemView: View, framesPerSecond: Int): AnimatedFrameScheduler {
        val rootView = itemView.rootView
        return synchronized(animatedFrameSchedulers) {
            animatedFrameSchedulers[rootView]?.apply {
                updateFrameRate(framesPerSecond)
            } ?: AnimatedFrameScheduler(rootView, framesPerSecond).also {
                animatedFrameSchedulers[rootView] = it
            }
        }
    }

    internal fun requestInvalidate(view: View, framesPerSecond: Int = DEFAULT_ANIMATED_EMOTE_FPS) {
        animatedFrameScheduler(view, framesPerSecond).requestInvalidate(view)
    }

    fun updateAnimatedEmoteFps(fps: Int) {
        MasterEmoteManager.updateFps(fps)
    }

    fun clearMasterEmotes() {
        MasterEmoteManager.clear()
    }

    fun stopIdleMasterEmotesNow() {
        MasterEmoteManager.stopIdleNow()
    }

    fun clearViewCaches() {
        MasterEmoteManager.clear()
        synchronized(preparedMessages) {
            preparedMessages.clear()
        }
        chatImageCoordinator.clear()
    }

    fun trimMemory() {
        MasterEmoteManager.trimIdle()
        synchronized(preparedMessages) {
            preparedMessages.clear()
        }
        chatImageCoordinator.clearCache()
    }

    internal fun containsUrlCandidate(text: CharSequence): Boolean {
        val len = text.length
        if (len < 4) return false
        for (i in 0 until len) {
            val ch = text[i]
            if (ch == ':' && i + 2 < len) {
                if (text[i + 1] == '/' && text[i + 2] == '/') return true
            }
            if (ch == '.' && i > 0 && i + 1 < len) {
                if (Character.isLetterOrDigit(text[i - 1]) && Character.isLetterOrDigit(text[i + 1])) return true
            }
        }
        return false
    }

    internal fun applyWebLinksIfNeeded(builder: SpannableStringBuilder) {
        if (!containsUrlCandidate(builder)) return
        LinkifyCompat.addLinks(builder, Linkify.WEB_URLS)
    }

    private class ThrottledAnimatedDrawable(
        private val delegate: Drawable,
        private val itemView: View,
        framesPerSecond: Int,
    ) : Drawable(), Animatable, Drawable.Callback {
        private val scheduler = animatedFrameScheduler(itemView, framesPerSecond)
        private val animation = delegate as Animatable

        init {
            delegate.callback = this
        }

        override fun draw(canvas: Canvas) = delegate.draw(canvas)

        override fun onBoundsChange(bounds: android.graphics.Rect) {
            delegate.bounds = bounds
        }

        override fun setAlpha(alpha: Int) {
            delegate.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            delegate.colorFilter = colorFilter
        }

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun getOpacity(): Int = delegate.opacity

        override fun getIntrinsicWidth(): Int = delegate.intrinsicWidth

        override fun getIntrinsicHeight(): Int = delegate.intrinsicHeight

        override fun start() = animation.start()

        override fun stop() = animation.stop()

        override fun isRunning(): Boolean = animation.isRunning

        override fun invalidateDrawable(who: Drawable) {
            scheduler.requestInvalidate(itemView)
        }

        override fun scheduleDrawable(who: Drawable, what: Runnable, `when`: Long) {
            itemView.postDelayed(what, (`when` - SystemClock.uptimeMillis()).coerceAtLeast(0L))
        }

        override fun unscheduleDrawable(who: Drawable, what: Runnable) {
            itemView.removeCallbacks(what)
        }
    }

    private fun throttleAnimatedDrawable(drawable: Drawable, itemView: View, framesPerSecond: Int): Drawable {
        return if (drawable is Animatable) {
            ThrottledAnimatedDrawable(drawable, itemView, framesPerSecond).apply {
                bounds = drawable.bounds
            }
        } else {
            drawable
        }
    }

    internal fun splitConcatenatedThirdPartyEmotes(token: String, emotes: List<Emote>): List<Emote>? {
        return ConcatenatedEmoteMatcher(emotes).split(token)
    }

    private val chatNameColors = intArrayOf(-65536, -16776961, -16744448, -5103070, -32944, -6632142, -47872, -13726889, -2448096, -2987746, -10510688, -14774017, -38476, -7722014, -16711809)
    private const val RED_HUE_DEGREES = 0f
    private const val GREEN_HUE_DEGREES = 120f
    private const val BLUE_HUE_DEGREES = 240f
    private const val PI_DEGREES = 180f
    private const val TWO_PI_DEGREES = 360f
    private const val CHAT_IMAGE_CACHE_SIZE = 300
    private val preparedMessages = Collections.synchronizedMap(WeakHashMap<ChatMessage, MutableMap<Long, MessageResult>>())
    private val chatImageCoordinator = RequestCoordinator<ChatImageKey, Drawable>(CHAT_IMAGE_CACHE_SIZE)

    internal class IndexedMutableList<T, K>(
        private val keySelector: (T) -> K?,
    ) : MutableList<T> {
        private val delegate = ArrayList<T>()
        private var index: HashMap<K, T>? = null
        @Volatile
        private var dirty = true

        @Synchronized
        private fun markDirty() {
            dirty = true
        }

        @Synchronized
        private fun ensureIndex(): HashMap<K, T> {
            val current = index
            if (!dirty && current != null) return current
            val rebuilt = HashMap<K, T>((delegate.size * 2).coerceAtLeast(16))
            for (item in delegate) {
                val key = keySelector(item)
                if (key != null) {
                    rebuilt.putIfAbsent(key, item)
                }
            }
            index = rebuilt
            dirty = false
            return rebuilt
        }

        @Synchronized
        fun findByKey(key: K): T? = if (delegate.isEmpty()) null else ensureIndex()[key]

        @Synchronized
        fun keyMap(): Map<K, T> = if (delegate.isEmpty()) emptyMap() else ensureIndex()

        override val size: Int @Synchronized get() = delegate.size
        @Synchronized override fun contains(element: T): Boolean = delegate.contains(element)
        @Synchronized override fun containsAll(elements: Collection<T>): Boolean = delegate.containsAll(elements)
        @Synchronized override fun get(index: Int): T = delegate[index]
        @Synchronized override fun indexOf(element: T): Int = delegate.indexOf(element)
        @Synchronized override fun isEmpty(): Boolean = delegate.isEmpty()
        @Synchronized override fun lastIndexOf(element: T): Int = delegate.lastIndexOf(element)
        @Synchronized override fun equals(other: Any?): Boolean = delegate == other
        @Synchronized override fun hashCode(): Int = delegate.hashCode()
        @Synchronized override fun toString(): String = delegate.toString()

        @Synchronized
        override fun add(element: T): Boolean {
            dirty = true
            return delegate.add(element)
        }

        @Synchronized
        override fun add(index: Int, element: T) {
            dirty = true
            delegate.add(index, element)
        }

        @Synchronized
        override fun addAll(index: Int, elements: Collection<T>): Boolean {
            val changed = delegate.addAll(index, elements)
            if (changed) dirty = true
            return changed
        }

        @Synchronized
        override fun addAll(elements: Collection<T>): Boolean {
            val changed = delegate.addAll(elements)
            if (changed) dirty = true
            return changed
        }

        @Synchronized
        override fun clear() {
            delegate.clear()
            index = null
            dirty = true
        }

        @Synchronized
        override fun remove(element: T): Boolean {
            val changed = delegate.remove(element)
            if (changed) dirty = true
            return changed
        }

        @Synchronized
        override fun removeAll(elements: Collection<T>): Boolean {
            val changed = delegate.removeAll(elements.toSet())
            if (changed) dirty = true
            return changed
        }

        @Synchronized
        override fun removeAt(index: Int): T {
            dirty = true
            return delegate.removeAt(index)
        }

        @Synchronized
        override fun retainAll(elements: Collection<T>): Boolean {
            val changed = delegate.retainAll(elements.toSet())
            if (changed) dirty = true
            return changed
        }

        @Synchronized
        override fun set(index: Int, element: T): T {
            dirty = true
            return delegate.set(index, element)
        }

        @Synchronized
        override fun iterator(): MutableIterator<T> = wrapIterator(delegate.iterator())

        private fun wrapIterator(base: MutableIterator<T>): MutableIterator<T> =
            object : MutableIterator<T> by base {
                override fun remove() {
                    base.remove()
                    markDirty()
                }
            }

        @Synchronized
        override fun listIterator(): MutableListIterator<T> = wrapListIterator(delegate.listIterator())

        @Synchronized
        override fun listIterator(index: Int): MutableListIterator<T> = wrapListIterator(delegate.listIterator(index))

        private fun wrapListIterator(base: MutableListIterator<T>): MutableListIterator<T> =
            object : MutableListIterator<T> by base {
                override fun add(element: T) {
                    base.add(element)
                    markDirty()
                }

                override fun remove() {
                    base.remove()
                    markDirty()
                }

                override fun set(element: T) {
                    base.set(element)
                    markDirty()
                }
            }

        @Synchronized
        override fun subList(fromIndex: Int, toIndex: Int): MutableList<T> =
            InvalidatingSubList(delegate.subList(fromIndex, toIndex))

        private inner class InvalidatingSubList(
            private val backing: MutableList<T>,
        ) : MutableList<T> by backing {
            override fun add(element: T): Boolean = backing.add(element).also { if (it) markDirty() }
            override fun add(index: Int, element: T) {
                backing.add(index, element)
                markDirty()
            }
            override fun addAll(elements: Collection<T>): Boolean = backing.addAll(elements).also { if (it) markDirty() }
            override fun addAll(index: Int, elements: Collection<T>): Boolean = backing.addAll(index, elements).also { if (it) markDirty() }
            override fun clear() {
                backing.clear()
                markDirty()
            }
            override fun remove(element: T): Boolean = backing.remove(element).also { if (it) markDirty() }
            override fun removeAll(elements: Collection<T>): Boolean = backing.removeAll(elements.toSet()).also { if (it) markDirty() }
            override fun removeAt(index: Int): T = backing.removeAt(index).also { markDirty() }
            override fun retainAll(elements: Collection<T>): Boolean = backing.retainAll(elements.toSet()).also { if (it) markDirty() }
            override fun set(index: Int, element: T): T = backing.set(index, element).also { markDirty() }
            override fun iterator(): MutableIterator<T> = wrapIterator(backing.iterator())
            override fun listIterator(): MutableListIterator<T> = wrapListIterator(backing.listIterator())
            override fun listIterator(index: Int): MutableListIterator<T> = wrapListIterator(backing.listIterator(index))
            override fun subList(fromIndex: Int, toIndex: Int): MutableList<T> =
                InvalidatingSubList(backing.subList(fromIndex, toIndex))
            override fun equals(other: Any?): Boolean = backing == other
            override fun hashCode(): Int = backing.hashCode()
            override fun toString(): String = backing.toString()
        }
    }

    @Suppress("UNCHECKED_CAST")
    internal fun lookupChatBadge(badges: List<ChatBadge>, normalizedSetId: String, version: String): ChatBadge? {
        if (badges.isEmpty()) return null
        if (badges is IndexedMutableList<*, *>) {
            return (badges as IndexedMutableList<ChatBadge, Pair<String, String>>).findByKey(normalizedSetId to version)
        }
        return badges.find { it.setId.removePrefix("kick:") == normalizedSetId && it.version == version }
    }

    @Suppress("UNCHECKED_CAST")
    internal fun lookupStvUser(users: List<StvUser>, userId: String): StvUser? {
        if (users.isEmpty()) return null
        if (users is IndexedMutableList<*, *>) {
            return (users as IndexedMutableList<StvUser, String>).findByKey(userId)
        }
        return users.find { it.userId == userId }
    }

    @Suppress("UNCHECKED_CAST")
    internal fun lookupStvBadge(badges: List<StvBadge>, badgeId: String): StvBadge? {
        if (badges.isEmpty()) return null
        if (badges is IndexedMutableList<*, *>) {
            return (badges as IndexedMutableList<StvBadge, String>).findByKey(badgeId)
        }
        return badges.find { it.id == badgeId }
    }

    @Suppress("UNCHECKED_CAST")
    internal fun lookupNamePaint(paints: List<NamePaint>, paintId: String): NamePaint? {
        if (paints.isEmpty()) return null
        if (paints is IndexedMutableList<*, *>) {
            return (paints as IndexedMutableList<NamePaint, String>).findByKey(paintId)
        }
        return paints.find { it.id == paintId }
    }

    @Suppress("UNCHECKED_CAST")
    internal fun lookupPersonalEmotesByName(personalEmotes: List<Emote>?): Map<String, Emote>? {
        if (personalEmotes.isNullOrEmpty()) return null
        if (personalEmotes is IndexedMutableList<*, *>) {
            return (personalEmotes as IndexedMutableList<Emote, String>).keyMap()
        }
        val map = HashMap<String, Emote>(personalEmotes.size * 2)
        for (e in personalEmotes) {
            val name = e.name
            if (!name.isNullOrBlank()) {
                map.putIfAbsent(name, e)
            }
        }
        return map
    }

    internal data class ChatImageKey(
        val source: String,
        val targetHeight: Int,
        val isEmote: Boolean,
        val isAnimated: Boolean = false,
    )

    internal class RequestCoordinator<K, V>(private val maxEntries: Int) {
        private val cache = object : LinkedHashMap<K, V>(maxEntries, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean {
                return size > maxEntries
            }
        }
        private val inFlight = mutableMapOf<K, MutableList<(V?) -> Unit>>()

        fun load(
            key: K,
            onCacheHit: ((K) -> Unit)? = null,
            onInFlightJoin: ((K) -> Unit)? = null,
            onEnqueue: ((K) -> Unit)? = null,
            startLoad: (((V?) -> Unit) -> Unit),
            callback: (V?) -> Unit,
        ) {
            val pending = mutableListOf(callback)
            synchronized(this) {
                cache[key]?.let {
                    onCacheHit?.invoke(key)
                    callback(it)
                    return
                }
                inFlight[key]?.let {
                    it.add(callback)
                    onInFlightJoin?.invoke(key)
                    return
                }
                inFlight[key] = pending
                onEnqueue?.invoke(key)
            }
            val complete: (V?) -> Unit = { value ->
                val callbacks = synchronized(this) {
                    if (inFlight[key] !== pending) {
                        emptyList()
                    } else {
                        if (value != null && value !is Animatable) {
                            cache[key] = value
                        }
                        inFlight.remove(key).orEmpty()
                    }
                }
                callbacks.forEach { it(value) }
            }
            try {
                startLoad(complete)
            } catch (error: Exception) {
                complete(null)
                throw error
            }
        }

        fun clearCache() {
            synchronized(this) {
                cache.clear()
            }
        }

        fun clear() {
            synchronized(this) {
                cache.clear()
                inFlight.clear()
            }
        }
    }

    internal fun chatImageKeyForTest(image: Image, emoteQuality: String, targetHeight: Int): ChatImageKey? {
        return resolveImageSource(image, emoteQuality)?.let { source ->
            createChatImageKey(image, source, targetHeight)
        }
    }

    private fun resolveDisplayName(userName: String?, userLogin: String?, nameDisplay: String?): String {
        return if (userName != null && userLogin != null && !userLogin.equals(userName, true)) {
            when (nameDisplay) {
                "0" -> "$userName($userLogin)"
                "1" -> userName
                else -> userLogin
            }
        } else {
            userName ?: userLogin ?: "Anonymous"
        }
    }

    private fun resolveReplyDisplayName(chatMessage: ChatMessage, nameDisplay: String?): String? {
        val replyLogin = chatMessage.replyParent?.userLogin ?: chatMessage.reply?.userLogin
        val replyName = chatMessage.replyParent?.userName ?: chatMessage.reply?.userName
        if (replyName == null && replyLogin == null) return null
        return resolveDisplayName(replyName, replyLogin, nameDisplay)
    }

    private fun appendDeletedLabel(
        builder: SpannableStringBuilder,
        start: Int,
        savedColors: HashMap<String, Int>,
        useReadableColors: Boolean,
        isLightTheme: Boolean,
    ): Int {
        val deletedLabel = "(Deleted)"
        builder.append(deletedLabel)
        builder.setSpan(
            ForegroundColorSpan(getSavedColor("#B95C5C", savedColors, useReadableColors, isLightTheme)),
            start,
            start + deletedLabel.length,
            SPAN_EXCLUSIVE_EXCLUSIVE
        )
        builder.setSpan(StyleSpan(Typeface.ITALIC), start, start + deletedLabel.length, SPAN_EXCLUSIVE_EXCLUSIVE)
        return deletedLabel.length
    }

    private fun isReplyDirectedAtLoggedInUser(chatMessage: ChatMessage, loggedInUser: String?): Boolean {
        if (loggedInUser.isNullOrBlank()) {
            return false
        }
        if (chatMessage.userLogin.equals(loggedInUser, true)) {
            return false
        }
        val replyTargets = listOfNotNull(
            chatMessage.replyParent?.userLogin,
            chatMessage.replyParent?.userName,
            chatMessage.reply?.userLogin,
            chatMessage.reply?.userName,
        )
        return replyTargets.any { it.equals(loggedInUser, true) }
    }

    fun hasUserIdentity(chatMessage: ChatMessage?): Boolean {
        return chatMessage != null &&
            (!chatMessage.userId.isNullOrBlank() ||
                !chatMessage.userLogin.isNullOrBlank() ||
                !chatMessage.userName.isNullOrBlank())
    }

    fun isMessageHighlightedForLoggedInUser(
        chatMessage: ChatMessage,
        loggedInUser: String?,
        renderedText: CharSequence? = null,
    ): Boolean {
        if (loggedInUser.isNullOrBlank()) {
            return false
        }
        if (chatMessage.isReply) {
            return false
        }
        if (isReplyDirectedAtLoggedInUser(chatMessage, loggedInUser)) {
            return true
        }
        if (chatMessage.userLogin.equals(loggedInUser, true)) {
            return false
        }
        val textToInspect = renderedText?.toString() ?: chatMessage.message ?: return false
        return textToInspect
            .split(" ")
            .any { token ->
                token.contains(loggedInUser, true) && !Patterns.WEB_URL.matcher(token).matches()
            }
    }

    fun prepareChatMessage(chatMessage: ChatMessage, cacheSignature: Long, enableTimestamps: Boolean, timestampFormat: String?, firstMsgVisibility: Int, firstChatMsg: String, redeemedChatMsg: String, redeemedNoMsg: String, rewardChatMsg: String, imageClick: ((String?, String?, String?, Boolean?, Int?, Boolean?, String?) -> Unit)?, useRandomColors: Boolean, random: Random, useReadableColors: Boolean, isLightTheme: Boolean, nameDisplay: String?, useBoldNames: Boolean, showNamePaints: Boolean, namePaints: List<NamePaint>, showStvBadges: Boolean, showKickBadges: Boolean, stvBadges: List<StvBadge>, showPersonalEmotes: Boolean, personalEmoteSets: Map<String, List<Emote>>, stvUsers: List<StvUser>, enableOverlayEmotes: Boolean, showSystemMessageEmotes: Boolean, loggedInUser: String?, chatUrl: String?, getEmoteBytes: ((String, Pair<Long, Int>) -> ByteArray?)?, userColors: HashMap<String, Int>, savedColors: HashMap<String, Int>, localChatEmotes: List<ChatEmote>, thirdPartyEmotes: List<Emote>, globalBadges: List<ChatBadge>, channelBadges: List<ChatBadge>, savedLocalChatEmotes: MutableMap<String, ByteArray>, savedLocalBadges: MutableMap<String, ByteArray>, savedLocalEmotes: MutableMap<String, ByteArray>, context: Context? = null): MessageResult {
        synchronized(preparedMessages) {
            preparedMessages[chatMessage]?.get(cacheSignature)?.let { return it.copyForBind() }
        }
        val builder = SpannableStringBuilder()
        val images = ArrayList<Image>()
        var imagePaint: NamePaint? = null
        var userName: String? = null
        var userNameStartIndex: Int? = null
        var wasMentioned = false
        var builderIndex = 0
        var backgroundRes = 0
        when {
            chatMessage.isReply -> {
                val replyUser = resolveReplyDisplayName(chatMessage, nameDisplay)
                val string = if (!replyUser.isNullOrBlank()) {
                    "↳ $replyUser: "
                } else {
                    "↳ "
                }
                val quoteColor = if (isLightTheme) "#595959" else "#B0B0B0"
                builder.append(string)
                builder.setSpan(ForegroundColorSpan(getSavedColor(quoteColor, savedColors, useReadableColors, isLightTheme)), 0, string.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                builderIndex += string.length
                val message = chatMessage.reply?.message
                if (message != null) {
                    builder.append(message)
                    builder.setSpan(ForegroundColorSpan(getSavedColor(quoteColor, savedColors, useReadableColors, isLightTheme)), builderIndex, builderIndex + message.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                    val replySourceMessage = chatMessage.replyParent?.takeIf { it.message == message } ?: chatMessage
                    prepareEmotes(replySourceMessage, message, builder, builderIndex, images, null, enableOverlayEmotes, useBoldNames, loggedInUser, chatUrl, getEmoteBytes, localChatEmotes, showPersonalEmotes, personalEmoteSets, null, thirdPartyEmotes, savedLocalChatEmotes, savedLocalEmotes)
                    builderIndex = builder.length
                }
                if (isReplyDirectedAtLoggedInUser(chatMessage, loggedInUser)) {
                    backgroundRes = R.color.chatMessageMention
                }
            }
            chatMessage.kicksDonation != null -> {
                val donation = chatMessage.kicksDonation
                if (chatMessage.timestamp != null && enableTimestamps) {
                    val timestamp = KickApiHelper.getTimestamp(chatMessage.timestamp, timestampFormat)
                    if (timestamp != null) {
                        builder.append("$timestamp ")
                        builder.setSpan(ForegroundColorSpan(getSavedColor("#999999", savedColors, useReadableColors, isLightTheme)), 0, timestamp.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                        builderIndex += timestamp.length + 1
                    }
                }
                val senderName = donation.senderName ?: chatMessage.userName ?: chatMessage.userLogin ?: "Someone"
                val rawColor = donation.senderColor ?: chatMessage.color ?: "#00E701"
                val nameColor = getSavedColor(rawColor, savedColors, useReadableColors, isLightTheme = false)

                val nameStart = builderIndex
                builder.append(senderName)
                builder.setSpan(ForegroundColorSpan(nameColor), nameStart, nameStart + senderName.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                builder.setSpan(StyleSpan(Typeface.BOLD), nameStart, nameStart + senderName.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                userName = senderName
                userNameStartIndex = nameStart
                builderIndex += senderName.length

                val sentLabel = context?.getString(R.string.kick_sent_kicks) ?: "sent"
                val sentText = if (!donation.recipientName.isNullOrBlank()) {
                    " $sentLabel kicks to ${donation.recipientName}\n"
                } else {
                    " $sentLabel\n"
                }
                val sentStart = builderIndex
                builder.append(sentText)
                builder.setSpan(ForegroundColorSpan(Color.WHITE), sentStart, sentStart + sentText.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                builder.setSpan(StyleSpan(Typeface.BOLD), sentStart, sentStart + sentText.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                builderIndex += sentText.length

                val coinDrawable = context?.let { ContextCompat.getDrawable(it, R.drawable.ic_kick_coin)?.mutate() }
                if (coinDrawable != null) {
                    builder.append(". ")
                    val density = context.resources.displayMetrics.density
                    val coinSize = (20f * density).toInt()
                    coinDrawable.setBounds(0, 0, coinSize, coinSize)
                    builder.setSpan(CenteredImageSpan(coinDrawable), builderIndex, builderIndex + 1, SPAN_EXCLUSIVE_EXCLUSIVE)
                    builder.setSpan(ForegroundColorSpan(Color.TRANSPARENT), builderIndex, builderIndex + 1, SPAN_EXCLUSIVE_EXCLUSIVE)
                    builderIndex += 2
                }

                val formattedAmount = java.text.NumberFormat.getIntegerInstance(java.util.Locale.US).format(donation.amount)
                val amountStart = builderIndex
                builder.append(formattedAmount)
                builder.setSpan(ForegroundColorSpan(Color.WHITE), amountStart, amountStart + formattedAmount.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                builder.setSpan(StyleSpan(Typeface.BOLD), amountStart, amountStart + formattedAmount.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                builder.setSpan(RelativeSizeSpan(1.2f), amountStart, amountStart + formattedAmount.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                builderIndex += formattedAmount.length

                val gemDrawable = context?.let { ContextCompat.getDrawable(it, R.drawable.ic_kick_gem)?.mutate() }
                if (gemDrawable != null) {
                    builder.append(" . ")
                    val density = context.resources.displayMetrics.density
                    val gemSize = (22f * density).toInt()
                    gemDrawable.setBounds(0, 0, gemSize, gemSize)
                    builder.setSpan(CenteredImageSpan(gemDrawable), builderIndex + 1, builderIndex + 2, SPAN_EXCLUSIVE_EXCLUSIVE)
                    builder.setSpan(ForegroundColorSpan(Color.TRANSPARENT), builderIndex + 1, builderIndex + 2, SPAN_EXCLUSIVE_EXCLUSIVE)
                    builderIndex += 3
                }

                val donorMsg = donation.message ?: chatMessage.message
                if (!donorMsg.isNullOrBlank()) {
                    builder.append("\n")
                    builderIndex += 1
                    val msgStart = builderIndex
                    builder.append(donorMsg)
                    builder.setSpan(ForegroundColorSpan(Color.WHITE), msgStart, msgStart + donorMsg.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                    prepareEmotes(
                        chatMessage, donorMsg, builder, msgStart, images, imageClick,
                        enableOverlayEmotes, useBoldNames,
                        loggedInUser, chatUrl, getEmoteBytes, localChatEmotes,
                        showPersonalEmotes, personalEmoteSets, null, thirdPartyEmotes,
                        savedLocalChatEmotes, savedLocalEmotes
                    )
                    builderIndex = builder.length
                }
            }
            chatMessage.giftedSubInfo != null -> {
                val gift = chatMessage.giftedSubInfo
                if (chatMessage.timestamp != null && enableTimestamps) {
                    val timestamp = KickApiHelper.getTimestamp(chatMessage.timestamp, timestampFormat)
                    if (timestamp != null) {
                        builder.append("$timestamp ")
                        builder.setSpan(ForegroundColorSpan(getSavedColor("#999999", savedColors, useReadableColors, isLightTheme)), 0, timestamp.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                        builderIndex += timestamp.length + 1
                    }
                }

                val rawColor = gift.gifterColor ?: chatMessage.color ?: "#00E701"
                val gifterColor = getSavedColor(rawColor, savedColors, useReadableColors, isLightTheme = false)

                val giftDrawable = context?.let { ContextCompat.getDrawable(it, R.drawable.baseline_card_giftcard_black_24)?.mutate() }
                if (giftDrawable != null) {
                    val density = context.resources.displayMetrics.density
                    val iconSize = (18f * density).toInt()
                    giftDrawable.setBounds(0, 0, iconSize, iconSize)
                    giftDrawable.setTint(gifterColor)
                    builder.append(". ")
                    builder.setSpan(CenteredImageSpan(giftDrawable), builderIndex, builderIndex + 1, SPAN_EXCLUSIVE_EXCLUSIVE)
                    builder.setSpan(ForegroundColorSpan(Color.TRANSPARENT), builderIndex, builderIndex + 1, SPAN_EXCLUSIVE_EXCLUSIVE)
                    builderIndex += 2
                }

                if (gift.isCommunityGift) {
                    val nameStart = builderIndex
                    builder.append(gift.gifterName)
                    builder.setSpan(ForegroundColorSpan(gifterColor), nameStart, nameStart + gift.gifterName.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                    builder.setSpan(StyleSpan(Typeface.BOLD), nameStart, nameStart + gift.gifterName.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                    userName = gift.gifterName
                    userNameStartIndex = nameStart
                    builderIndex += gift.gifterName.length

                    val notice = if (context != null) {
                        if (gift.count > 1) {
                            "\n" + context.getString(R.string.kick_gifted_community_subs, gift.count)
                        } else {
                            "\n" + context.getString(R.string.kick_gifted_community_sub)
                        }
                    } else {
                        if (gift.count > 1) {
                            "\nGifted ${gift.count} subscriptions to the community!"
                        } else {
                            "\nGifted a subscription to the community!"
                        }
                    }
                    val noticeStart = builderIndex
                    builder.append(notice)
                    builder.setSpan(ForegroundColorSpan(Color.parseColor("#D0D3D6")), noticeStart, noticeStart + notice.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                    builderIndex += notice.length
                } else {
                    val nameStart = builderIndex
                    builder.append(gift.gifterName)
                    builder.setSpan(ForegroundColorSpan(gifterColor), nameStart, nameStart + gift.gifterName.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                    builder.setSpan(StyleSpan(Typeface.BOLD), nameStart, nameStart + gift.gifterName.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                    userName = gift.gifterName
                    userNameStartIndex = nameStart
                    builderIndex += gift.gifterName.length

                    val middleText = " gifted a sub to "
                    val midStart = builderIndex
                    builder.append(middleText)
                    builder.setSpan(ForegroundColorSpan(Color.parseColor("#C8CCD0")), midStart, midStart + middleText.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                    builderIndex += middleText.length

                    val giftee = gift.gifteeName ?: "a viewer"
                    val gifteeStart = builderIndex
                    builder.append(giftee)
                    builder.setSpan(ForegroundColorSpan(Color.WHITE), gifteeStart, gifteeStart + giftee.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                    builder.setSpan(StyleSpan(Typeface.BOLD), gifteeStart, gifteeStart + giftee.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                    builderIndex += giftee.length
                }
            }
            chatMessage.reward?.title != null -> {
                if (chatMessage.timestamp != null && enableTimestamps) {
                    val timestamp = KickApiHelper.getTimestamp(chatMessage.timestamp, timestampFormat)
                    if (timestamp != null) {
                        builder.append("$timestamp ")
                        builder.setSpan(ForegroundColorSpan(getSavedColor("#999999", savedColors, useReadableColors, isLightTheme)), 0, timestamp.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                        builderIndex += timestamp.length + 1
                    }
                }

                val pointsDrawable = context?.let { ContextCompat.getDrawable(it, R.drawable.ic_channel_points_black_24)?.mutate() }
                if (pointsDrawable != null) {
                    val density = context.resources.displayMetrics.density
                    val iconSize = (16f * density).toInt()
                    pointsDrawable.setBounds(0, 0, iconSize, iconSize)
                    pointsDrawable.setTint(if (isLightTheme) Color.BLACK else Color.WHITE)
                    builder.append(". ")
                    builder.setSpan(CenteredImageSpan(pointsDrawable), builderIndex, builderIndex + 1, SPAN_EXCLUSIVE_EXCLUSIVE)
                    builder.setSpan(ForegroundColorSpan(Color.TRANSPARENT), builderIndex, builderIndex + 1, SPAN_EXCLUSIVE_EXCLUSIVE)
                    builderIndex += 2
                }

                val rawColor = chatMessage.color
                val userColor = if (rawColor != null) {
                    getSavedColor(rawColor, savedColors, useReadableColors, isLightTheme)
                } else {
                    userColors[chatMessage.userName] ?: if (useRandomColors) {
                        chatNameColors[random.nextInt(chatNameColors.size)]
                    } else {
                        -10066329
                    }.let { newColor ->
                        if (useReadableColors) adaptUsernameColor(newColor, isLightTheme) else newColor
                    }.also { if (chatMessage.userName != null) userColors[chatMessage.userName] = it }
                }

                val displayName = resolveDisplayName(chatMessage.userName, chatMessage.userLogin, nameDisplay)

                val nameStart = builderIndex
                builder.append(displayName)
                builder.setSpan(ForegroundColorSpan(userColor), nameStart, nameStart + displayName.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                if (useBoldNames) {
                    builder.setSpan(StyleSpan(Typeface.BOLD), nameStart, nameStart + displayName.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                userName = displayName
                userNameStartIndex = nameStart
                builderIndex += displayName.length

                val hasRedeemedLabel = (context?.getString(R.string.has_redeemed) ?: "has redeemed") + " "
                builder.append("\n$hasRedeemedLabel")
                builderIndex += 1
                val actionStart = builderIndex
                val actionColor = if (isLightTheme) Color.parseColor("#666666") else Color.parseColor("#C8CCD0")
                builder.setSpan(ForegroundColorSpan(actionColor), actionStart, actionStart + hasRedeemedLabel.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                builderIndex += hasRedeemedLabel.length

                val rewardTitle = chatMessage.reward.title.orEmpty()
                val titleStart = builderIndex
                builder.append(rewardTitle)
                val titleColor = if (isLightTheme) Color.BLACK else Color.WHITE
                builder.setSpan(ForegroundColorSpan(titleColor), titleStart, titleStart + rewardTitle.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                builder.setSpan(StyleSpan(Typeface.BOLD), titleStart, titleStart + rewardTitle.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                builderIndex += rewardTitle.length

                if (!chatMessage.message.isNullOrBlank()) {
                    builder.append("\n")
                    builderIndex += 1
                    val msgStart = builderIndex
                    builder.append(chatMessage.message)
                    val msgColor = if (isLightTheme) Color.BLACK else Color.WHITE
                    builder.setSpan(ForegroundColorSpan(msgColor), msgStart, msgStart + chatMessage.message.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                    prepareEmotes(
                        chatMessage, chatMessage.message, builder, msgStart, images, imageClick,
                        enableOverlayEmotes, useBoldNames,
                        loggedInUser, chatUrl, getEmoteBytes, localChatEmotes,
                        showPersonalEmotes, personalEmoteSets, null, thirdPartyEmotes,
                        savedLocalChatEmotes, savedLocalEmotes
                    )
                    builderIndex = builder.length
                }
            }
            chatMessage.message.isNullOrBlank() && chatMessage.systemMsg != null -> {
                if (chatMessage.timestamp != null && enableTimestamps) {
                    val timestamp = KickApiHelper.getTimestamp(chatMessage.timestamp, timestampFormat)
                    if (timestamp != null) {
                        builder.append("$timestamp ")
                        builder.setSpan(ForegroundColorSpan(getSavedColor("#999999", savedColors, useReadableColors, isLightTheme)), 0, timestamp.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                        builderIndex += timestamp.length + 1
                    }
                }
                builder.append(chatMessage.systemMsg)
                builder.setSpan(ForegroundColorSpan(getSavedColor("#999999", savedColors, useReadableColors, isLightTheme)), builderIndex, builderIndex + chatMessage.systemMsg.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                if (showSystemMessageEmotes) {
                    prepareEmotes(chatMessage, chatMessage.systemMsg, builder, builderIndex, images, imageClick, enableOverlayEmotes, useBoldNames, loggedInUser, chatUrl, getEmoteBytes, localChatEmotes, showPersonalEmotes, personalEmoteSets, null, thirdPartyEmotes, savedLocalChatEmotes, savedLocalEmotes)
                }
                builderIndex = builder.length
            }
            else -> {
                if (chatMessage.systemMsg != null) {
                    builder.append("${chatMessage.systemMsg}\n")
                    builderIndex += chatMessage.systemMsg.length + 1
                } else {
                    if (chatMessage.msgId != null && chatMessage.msgId != "kick_moderation") {
                        val msgId = KickApiHelper.getMessageIdString(chatMessage.msgId) ?: chatMessage.msgId
                        builder.append("$msgId\n")
                        builderIndex += msgId.length + 1
                    }
                }
                if (chatMessage.isFirst && firstMsgVisibility == 0) {
                    builder.append("$firstChatMsg\n")
                    builderIndex += firstChatMsg.length + 1
                }
                if (chatMessage.reward?.id != null && firstMsgVisibility == 0) {
                    builder.append("$rewardChatMsg\n")
                    builderIndex += rewardChatMsg.length + 1
                }
                if (chatMessage.timestamp != null && enableTimestamps) {
                    val timestamp = KickApiHelper.getTimestamp(chatMessage.timestamp, timestampFormat)
                    if (timestamp != null) {
                        builder.append("$timestamp ")
                        builder.setSpan(ForegroundColorSpan(getSavedColor("#999999", savedColors, useReadableColors, isLightTheme)), builderIndex, builderIndex + timestamp.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                        builderIndex += timestamp.length + 1
                    }
                }
                chatMessage.badges?.forEach { chatBadge ->
                    // Live-message badges carry a "kick:" set-id prefix while the badge catalogs
                    // use raw API set ids; normalize both sides or the catalogs never match.
                    val chatBadgeSetId = chatBadge.setId.removePrefix("kick:")
                    val badge = synchronized(channelBadges) {
                        lookupChatBadge(channelBadges, chatBadgeSetId, chatBadge.version)
                    } ?:
                    synchronized(globalBadges) {
                        lookupChatBadge(globalBadges, chatBadgeSetId, chatBadge.version)
                    }
                    if (badge != null) {
                        builder.append(". ")
                        builder.setSpan(ForegroundColorSpan(Color.TRANSPARENT), builderIndex, builderIndex + 1, SPAN_EXCLUSIVE_EXCLUSIVE)
                        if (imageClick != null) {
                            builder.setSpan(object : ClickableSpan() {
                                override fun onClick(widget: View) {
                                    imageClick(badge.url4x ?: badge.url3x ?: badge.url2x ?: badge.url1x, badge.title, null, null, null, null, null)
                                }

                                override fun updateDrawState(ds: TextPaint) {}
                            }, builderIndex, builderIndex + 1, SPAN_EXCLUSIVE_EXCLUSIVE)
                        }
                        images.add(Image(
                            localDataLoader = badge.localData?.let { getLocalEmoteData(badge.setId + badge.version, it, savedLocalBadges, chatUrl, getEmoteBytes) },
                            url1x = badge.url1x,
                            url2x = badge.url2x,
                            url3x = badge.url3x,
                            url4x = badge.url4x,
                            start = builderIndex++,
                            end = builderIndex++
                        ))
                    } else if (showKickBadges) {
                        val kickBadgeUrl = chatBadge.url4x ?: chatBadge.url3x ?: chatBadge.url2x ?: chatBadge.url1x
                            ?: KickInlineBadgeData.forBadge(chatBadge.setId.removePrefix("kick:"), chatBadge.version)
                        if (!kickBadgeUrl.isNullOrBlank()) {
                            builder.append(". ")
                            builder.setSpan(ForegroundColorSpan(Color.TRANSPARENT), builderIndex, builderIndex + 1, SPAN_EXCLUSIVE_EXCLUSIVE)
                            if (imageClick != null) {
                                builder.setSpan(object : ClickableSpan() {
                                    override fun onClick(widget: View) {
                                        imageClick(
                                            kickBadgeUrl,
                                            chatBadge.title ?: chatBadge.setId.removePrefix("kick:"),
                                            null,
                                            null,
                                            null,
                                            null,
                                            null
                                        )
                                    }

                                    override fun updateDrawState(ds: TextPaint) {}
                                }, builderIndex, builderIndex + 1, SPAN_EXCLUSIVE_EXCLUSIVE)
                            }
                            images.add(Image(
                                url1x = chatBadge.url1x ?: kickBadgeUrl,
                                url2x = chatBadge.url2x,
                                url3x = chatBadge.url3x,
                                url4x = chatBadge.url4x,
                                start = builderIndex++,
                                end = builderIndex++
                            ))
                        }
                    }
                }
                val stvUser = if ((showStvBadges || showNamePaints || showPersonalEmotes) && !chatMessage.userId.isNullOrBlank()) {
                    synchronized(stvUsers) {
                        lookupStvUser(stvUsers, chatMessage.userId)
                    }
                } else null
                if (showStvBadges && !chatMessage.userId.isNullOrBlank()) {
                    val badge = stvUser?.badgeId?.let { badgeId ->
                        synchronized(stvBadges) {
                            lookupStvBadge(stvBadges, badgeId)
                        }
                    }
                    if (badge != null) {
                        builder.append(". ")
                        builder.setSpan(ForegroundColorSpan(Color.TRANSPARENT), builderIndex, builderIndex + 1, SPAN_EXCLUSIVE_EXCLUSIVE)
                        if (imageClick != null) {
                            builder.setSpan(object : ClickableSpan() {
                                override fun onClick(widget: View) {
                                    imageClick(badge.url4x ?: badge.url3x ?: badge.url2x ?: badge.url1x, badge.name, badge.format, true, null, true, null)
                                }

                                override fun updateDrawState(ds: TextPaint) {}
                            }, builderIndex, builderIndex + 1, SPAN_EXCLUSIVE_EXCLUSIVE)
                        }
                        images.add(Image(
                            url1x = badge.url1x,
                            url2x = badge.url2x,
                            url3x = badge.url3x,
                            url4x = badge.url4x,
                            format = badge.format,
                            isAnimated = true,
                            thirdParty = true,
                            start = builderIndex++,
                            end = builderIndex++
                        ))
                    }
                }
                val color = if (chatMessage.color != null) {
                    getSavedColor(chatMessage.color, savedColors, useReadableColors, isLightTheme)
                } else {
                    userColors[chatMessage.userName] ?: if (useRandomColors) {
                        chatNameColors[random.nextInt(chatNameColors.size)]
                    } else {
                        -10066329
                    }.let { newColor ->
                        if (useReadableColors) {
                            adaptUsernameColor(newColor, isLightTheme)
                        } else {
                            newColor
                        }.also { if (chatMessage.userName != null) userColors[chatMessage.userName] = it }
                    }
                }
                if (!chatMessage.userName.isNullOrBlank()) {
                    userNameStartIndex = builderIndex
                    userName = resolveDisplayName(chatMessage.userName, chatMessage.userLogin, nameDisplay)
                    builder.append(userName)
                    builder.setSpan(ForegroundColorSpan(color), builderIndex, builderIndex + userName.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                    if (useBoldNames) {
                        builder.setSpan(StyleSpan(Typeface.BOLD), builderIndex, builderIndex + userName.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    if (showNamePaints && !chatMessage.userId.isNullOrBlank()) {
                        stvUser?.paintId?.let { paintId ->
                            synchronized(namePaints) {
                                lookupNamePaint(namePaints, paintId)
                            }
                        }?.let { paint ->
                            when (paint.type) {
                                "LINEAR_GRADIENT", "RADIAL_GRADIENT" -> {
                                    if (paint.colors != null && paint.colorPositions != null) {
                                        builder.setSpan(
                                            NamePaintSpan(
                                                userName,
                                                paint.type,
                                                paint.colors,
                                                paint.colorPositions,
                                                paint.angle,
                                                paint.repeat,
                                                paint.shadows
                                            ),
                                            builderIndex,
                                            builderIndex + userName.length,
                                            SPAN_EXCLUSIVE_EXCLUSIVE
                                        )
                                    }
                                }
                                "URL" -> {
                                    if (!paint.imageUrl.isNullOrBlank()) {
                                        imagePaint = paint
                                        userNameStartIndex = builderIndex
                                    }
                                }
                            }
                        }
                    }
                    builderIndex += userName.length
                    if (!chatMessage.isAction) {
                        builder.append(": ")
                        builderIndex += 2
                    } else {
                        builder.append(" ")
                        builderIndex += 1
                    }
                }
                if (chatMessage.message != null) {
                    val messageStart = builderIndex
                    builder.append(chatMessage.message)
                    if (chatMessage.isAction) {
                        builder.setSpan(ForegroundColorSpan(color), builderIndex, builderIndex + chatMessage.message.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    val result = prepareEmotes(chatMessage, chatMessage.message, builder, builderIndex, images, imageClick, enableOverlayEmotes, useBoldNames, loggedInUser, chatUrl, getEmoteBytes, localChatEmotes, showPersonalEmotes, personalEmoteSets, stvUser, thirdPartyEmotes, savedLocalChatEmotes, savedLocalEmotes)
                    wasMentioned = result || isMessageHighlightedForLoggedInUser(chatMessage, loggedInUser, builder.subSequence(messageStart, builder.length))
                    builderIndex = builder.length
                    if (chatMessage.isDeleted) {
                        builder.setSpan(StrikethroughSpan(), messageStart, builderIndex, SPAN_EXCLUSIVE_EXCLUSIVE)
                        builder.append(" ")
                        builderIndex += 1
                        builderIndex += appendDeletedLabel(builder, builderIndex, savedColors, useReadableColors, isLightTheme)
                    }
                }
                when {
                    chatMessage.isFirst && firstMsgVisibility < 2 -> backgroundRes = R.color.chatMessageFirst
                    chatMessage.reward?.id != null && firstMsgVisibility < 2 -> backgroundRes = R.color.chatMessageReward
                    chatMessage.systemMsg != null || (chatMessage.msgId != null && chatMessage.msgId != "kick_moderation") -> backgroundRes = R.color.chatMessageNotice
                    wasMentioned -> backgroundRes = R.color.chatMessageMention
                }
            }
        }
        applyWebLinksIfNeeded(builder)
        val result = MessageResult(builder, images, imagePaint, userName, userNameStartIndex, backgroundRes)
        synchronized(preparedMessages) {
            val messageCache = preparedMessages.getOrPut(chatMessage) { mutableMapOf() }
            messageCache[cacheSignature] = result
        }
        return result.copyForBind()
    }

    class MessageResult(
        val builder: SpannableStringBuilder,
        val images: ArrayList<Image>,
        val imagePaint: NamePaint?,
        val userName: String?,
        val userNameStartIndex: Int?,
        val backgroundRes: Int,
    ) {
        fun copyForBind(): MessageResult {
            return MessageResult(
                builder = SpannableStringBuilder(builder),
                images = ArrayList(images),
                imagePaint = imagePaint,
                userName = userName,
                userNameStartIndex = userNameStartIndex,
                backgroundRes = backgroundRes
            )
        }
    }

    fun invalidatePreparedMessage(chatMessage: ChatMessage) {
        synchronized(preparedMessages) {
            preparedMessages.remove(chatMessage)
        }
    }

    fun reserveImagePlaceholders(
        builder: SpannableStringBuilder,
        images: List<Image>,
        emoteSize: Int,
        badgeSize: Int,
    ) {
        images.forEach { image ->
            val imageSize = (if (image.isEmote) {
                emoteSize
            } else {
                badgeSize
            }).coerceAtLeast(1)
            val placeholder = ColorDrawable(Color.TRANSPARENT).apply {
                setBounds(0, 0, imageSize, imageSize)
            }
            replaceImageSpan(builder, image.start, image.end, CenteredImageSpan(placeholder))
        }
    }

    private fun removeImageSpan(
        builder: SpannableStringBuilder,
        start: Int,
        end: Int,
    ) {
        val existingSpans = builder.getSpans(start, end, ImageSpan::class.java)
        for (i in 0 until existingSpans.size) {
            val existing = existingSpans[i]
            if (builder.getSpanStart(existing) == start && builder.getSpanEnd(existing) == end) {
                val drawable = existing.drawable
                if (drawable is Animatable) {
                    drawable.stop()
                } else if (drawable is LayerDrawable) {
                    for (layer in 0 until drawable.numberOfLayers) {
                        (drawable.getDrawable(layer) as? Animatable)?.stop()
                    }
                }
                builder.removeSpan(existing)
            }
        }
    }

    private fun replaceImageSpan(
        builder: SpannableStringBuilder,
        start: Int,
        end: Int,
        span: CenteredImageSpan,
    ) {
        removeImageSpan(builder, start, end)
        builder.setSpan(span, start, end, SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    internal fun getSavedColor(color: String, savedColors: HashMap<String, Int>, useReadableColors: Boolean, isLightTheme: Boolean): Int {
        // Color.parseColor throws on any malformed string, and both callers feed it wire data
        // (chatMessage.color and emote.color) from inside onBindViewHolder — so one bad value
        // from any chatter crashed the app mid-scroll. Fall back instead, and cache the
        // fallback so a bad value isn't re-parsed for every message.
        return savedColors[color] ?: runCatching { Color.parseColor(color) }
            .getOrDefault(FALLBACK_USERNAME_COLOR)
            .let { newColor ->
                if (useReadableColors) {
                    adaptUsernameColor(newColor, isLightTheme)
                } else {
                    newColor
                }.also { savedColors[color] = it }
            }
    }

    private fun adaptUsernameColor(color: Int, isLightTheme: Boolean): Int {
        val colorArray = FloatArray(3)
        ColorUtils.colorToHSL(color, colorArray)
        if (isLightTheme) {
            val luminanceMax = 0.75f -
                    maxOf(1f - ((colorArray[0] - GREEN_HUE_DEGREES) / 100f).pow(2f), RED_HUE_DEGREES) * 0.4f
            colorArray[2] = minOf(colorArray[2], luminanceMax)
        } else {
            val distToRed = RED_HUE_DEGREES - colorArray[0]
            val distToBlue = BLUE_HUE_DEGREES - colorArray[0]
            val normDistanceToRed = distToRed - TWO_PI_DEGREES * floor((distToRed + PI_DEGREES) / TWO_PI_DEGREES)
            val normDistanceToBlue = distToBlue - TWO_PI_DEGREES * floor((distToBlue + PI_DEGREES) / TWO_PI_DEGREES)

            val luminanceMin = 0.3f +
                    maxOf((1f - (normDistanceToBlue / 40f).pow(2f)) * 0.35f, RED_HUE_DEGREES) +
                    maxOf((1f - (normDistanceToRed / 40f).pow(2f)) * 0.1f, RED_HUE_DEGREES)
            colorArray[2] = maxOf(colorArray[2], luminanceMin)
        }

        return ColorUtils.HSLToColor(colorArray)
    }

    internal fun prepareEmotes(chatMessage: ChatMessage, message: String, builder: SpannableStringBuilder, startIndex: Int, images: ArrayList<Image>, imageClick: ((String?, String?, String?, Boolean?, Int?, Boolean?, String?) -> Unit)?, enableOverlayEmotes: Boolean, useBoldNames: Boolean, loggedInUser: String?, chatUrl: String?, getEmoteBytes: ((String, Pair<Long, Int>) -> ByteArray?)?, localChatEmotes: List<ChatEmote>, showPersonalEmotes: Boolean, personalEmoteSets: Map<String, List<Emote>>, stvUser: StvUser?, thirdPartyEmotes: List<Emote>, savedLocalChatEmotes: MutableMap<String, ByteArray>, savedLocalEmotes: MutableMap<String, ByteArray>): Boolean {
        var wasMentioned = false
        try {
            var builderIndex = startIndex
            val split = builder.substring(builderIndex).split(" ")
            var previousImage: Image? = null
            val localEmotesById = if (localChatEmotes.isNotEmpty()) {
                localChatEmotes.associateBy { it.id }
            } else {
                emptyMap()
            }
            val chatEmotes = chatMessage.emotes?.map {
                val realBegin = message.offsetByCodePoints(0, it.begin)
                val realEnd = if (it.begin == realBegin) {
                    it.end
                } else {
                    it.end + realBegin - it.begin
                }
                localEmotesById[it.id]?.let { emote ->
                    ChatEmote(
                        id = emote.id,
                        name = emote.name,
                        localData = emote.localData,
                        format = emote.format,
                        isAnimated = emote.isAnimated,
                        begin = realBegin,
                        end = realEnd,
                        setId = emote.setId,
                        ownerId = emote.ownerId
                    )
                } ?: ChatEmote(
                    id = it.id,
                    name = it.name,
                    localData = it.localData,
                    url1x = it.url1x,
                    url2x = it.url2x,
                    url3x = it.url3x,
                    url4x = it.url4x,
                    format = it.format,
                    isAnimated = it.isAnimated,
                    begin = realBegin,
                    end = realEnd,
                    setId = it.setId,
                    ownerId = it.ownerId
                )
            }?.sortedBy { it.begin }?.toMutableList()
            val personalEmotes = if (showPersonalEmotes) {
                stvUser?.emoteSetId?.let { setId ->
                    synchronized(personalEmoteSets) {
                        personalEmoteSets[setId]
                    }
                }
            } else null
            val concatenatedEmoteMatcher = ConcatenatedEmoteMatcherCache.get(
                stvUser?.emoteSetId,
                personalEmotes,
                thirdPartyEmotes
            )
            val personalEmotesByName = lookupPersonalEmotesByName(personalEmotes)
            for (value in split) {
                val emote = personalEmotesByName?.get(value) ?: concatenatedEmoteMatcher.getExactEmote(value)
                if (emote != null) {
                    if (emote.isOverlayEmote && enableOverlayEmotes && previousImage != null) {
                        builder.replace(builderIndex - 1, builderIndex + value.length, "")
                        val image = Image(
                            localDataLoader = emote.localData?.let { getLocalEmoteData(emote.name!!, it, savedLocalEmotes, chatUrl, getEmoteBytes) },
                            url1x = emote.url1x,
                            url2x = emote.url2x,
                            url3x = emote.url3x,
                            url4x = emote.url4x,
                            format = emote.format,
                            isAnimated = emote.isAnimated,
                            isEmote = true,
                            thirdParty = emote.thirdParty,
                            start = previousImage.start,
                            end = previousImage.end
                        )
                        if (!chatEmotes.isNullOrEmpty()) {
                            val removed = value.length + 1
                            chatEmotes.forEach {
                                it.begin -= removed
                                it.end -= removed
                            }
                        }
                        previousImage.overlayEmote = image
                        previousImage = image
                        continue
                    } else {
                        builder.replace(builderIndex, builderIndex + value.length, ".")
                        builder.setSpan(ForegroundColorSpan(Color.TRANSPARENT), builderIndex, builderIndex + 1, SPAN_EXCLUSIVE_EXCLUSIVE)
                        if (imageClick != null) {
                            builder.setSpan(object : ClickableSpan() {
                                override fun onClick(widget: View) {
                                    imageClick(emote.url4x ?: emote.url3x ?: emote.url2x ?: emote.url1x, emote.name, emote.format, emote.isAnimated, emote.source, emote.thirdParty, null)
                                }

                                override fun updateDrawState(ds: TextPaint) {}
                            }, builderIndex, builderIndex + 1, SPAN_EXCLUSIVE_EXCLUSIVE)
                        }
                        builder.setSpan(
                            ChatEmoteSpan(
                                url = emote.url4x ?: emote.url3x ?: emote.url2x ?: emote.url1x,
                                name = emote.name ?: value,
                                format = emote.format,
                                isAnimated = emote.isAnimated,
                                source = emote.source,
                                thirdParty = emote.thirdParty,
                                emoteId = null
                            ),
                            builderIndex,
                            builderIndex + 1,
                            SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                        val image = Image(
                            localDataLoader = emote.localData?.let { getLocalEmoteData(emote.name!!, it, savedLocalEmotes, chatUrl, getEmoteBytes) },
                            url1x = emote.url1x,
                            url2x = emote.url2x,
                            url3x = emote.url3x,
                            url4x = emote.url4x,
                            format = emote.format,
                            isAnimated = emote.isAnimated,
                            isEmote = true,
                            thirdParty = emote.thirdParty,
                            start = builderIndex,
                            end = builderIndex + 1
                        )
                        images.add(image)
                        if (!chatEmotes.isNullOrEmpty()) {
                            val removed = value.length - 1
                            chatEmotes.forEach {
                                it.begin -= removed
                                it.end -= removed
                            }
                        }
                        previousImage = image
                        builderIndex += 2
                        continue
                    }
                }
                val concatenatedEmotes = concatenatedEmoteMatcher.split(value)
                if (!concatenatedEmotes.isNullOrEmpty()) {
                    val nonOverlayCount = concatenatedEmotes.count { !(it.isOverlayEmote && enableOverlayEmotes && previousImage != null) }
                    val replacement = ".".repeat(nonOverlayCount.coerceAtLeast(1))
                    builder.replace(builderIndex, builderIndex + value.length, replacement)
                    builder.setSpan(ForegroundColorSpan(Color.TRANSPARENT), builderIndex, builderIndex + replacement.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                    var imageOffset = 0
                    concatenatedEmotes.forEach { matchedEmote ->
                        if (matchedEmote.isOverlayEmote && enableOverlayEmotes && previousImage != null) {
                            previousImage.overlayEmote = Image(
                                localDataLoader = matchedEmote.localData?.let { getLocalEmoteData(matchedEmote.name!!, it, savedLocalEmotes, chatUrl, getEmoteBytes) },
                                url1x = matchedEmote.url1x,
                                url2x = matchedEmote.url2x,
                                url3x = matchedEmote.url3x,
                                url4x = matchedEmote.url4x,
                                format = matchedEmote.format,
                                isAnimated = matchedEmote.isAnimated,
                                isEmote = true,
                                thirdParty = matchedEmote.thirdParty,
                                start = previousImage.start,
                                end = previousImage.end
                            )
                        } else {
                            val imageStart = builderIndex + imageOffset
                            if (imageClick != null) {
                                builder.setSpan(object : ClickableSpan() {
                                    override fun onClick(widget: View) {
                                        imageClick(
                                            matchedEmote.url4x ?: matchedEmote.url3x ?: matchedEmote.url2x ?: matchedEmote.url1x,
                                            matchedEmote.name,
                                            matchedEmote.format,
                                            matchedEmote.isAnimated,
                                            matchedEmote.source,
                                            matchedEmote.thirdParty,
                                            null
                                        )
                                    }

                                    override fun updateDrawState(ds: TextPaint) {}
                                }, imageStart, imageStart + 1, SPAN_EXCLUSIVE_EXCLUSIVE)
                            }
                            builder.setSpan(
                                ChatEmoteSpan(
                                    url = matchedEmote.url4x ?: matchedEmote.url3x ?: matchedEmote.url2x ?: matchedEmote.url1x,
                                    name = matchedEmote.name,
                                    format = matchedEmote.format,
                                    isAnimated = matchedEmote.isAnimated,
                                    source = matchedEmote.source,
                                    thirdParty = matchedEmote.thirdParty,
                                    emoteId = null
                                ),
                                imageStart,
                                imageStart + 1,
                                SPAN_EXCLUSIVE_EXCLUSIVE
                            )
                            val image = Image(
                                localDataLoader = matchedEmote.localData?.let { getLocalEmoteData(matchedEmote.name!!, it, savedLocalEmotes, chatUrl, getEmoteBytes) },
                                url1x = matchedEmote.url1x,
                                url2x = matchedEmote.url2x,
                                url3x = matchedEmote.url3x,
                                url4x = matchedEmote.url4x,
                                format = matchedEmote.format,
                                isAnimated = matchedEmote.isAnimated,
                                isEmote = true,
                                thirdParty = matchedEmote.thirdParty,
                                start = imageStart,
                                end = imageStart + 1
                            )
                            images.add(image)
                            previousImage = image
                            imageOffset += 1
                        }
                    }
                    if (!chatEmotes.isNullOrEmpty()) {
                        val removed = value.length - replacement.length
                        chatEmotes.forEach {
                            it.begin -= removed
                            it.end -= removed
                        }
                    }
                    builderIndex += replacement.length + 1
                    continue
                }
                val chatEmote = chatEmotes?.firstOrNull()?.let { first ->
                    val messageIndex = builderIndex - startIndex
                    when {
                        first.begin == messageIndex -> first
                        first.begin < messageIndex -> {
                            chatEmotes.remove(first)
                            chatEmotes.firstOrNull()?.takeIf { it.begin == messageIndex }
                        }
                        else -> null
                    }
                }
                if (chatEmote != null) {
                    chatEmotes.remove(chatEmote)
                    builder.replace(builderIndex, builderIndex + value.length, ".")
                    builder.setSpan(ForegroundColorSpan(Color.TRANSPARENT), builderIndex, builderIndex + 1, SPAN_EXCLUSIVE_EXCLUSIVE)
                    val emote = localEmotesById[chatEmote.id]?.let { emote ->
                        ChatEmote(
                            id = emote.id,
                            name = emote.name,
                            localData = emote.localData,
                            format = emote.format,
                            isAnimated = emote.isAnimated,
                            begin = builderIndex,
                            end = builderIndex + 1,
                            setId = emote.setId,
                            ownerId = emote.ownerId
                        )
                    } ?: chatEmote
                    if (imageClick != null) {
                        builder.setSpan(object : ClickableSpan() {
                            override fun onClick(widget: View) {
                                imageClick(emote.url4x ?: emote.url3x ?: emote.url2x ?: emote.url1x, value, emote.format, emote.isAnimated, null, null, emote.id)
                            }

                            override fun updateDrawState(ds: TextPaint) {}
                        }, builderIndex, builderIndex + 1, SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    builder.setSpan(
                        ChatEmoteSpan(
                            url = emote.url4x ?: emote.url3x ?: emote.url2x ?: emote.url1x ?: "https://files.kick.com/emotes/${emote.id}/fullsize",
                            name = emote.name ?: value,
                            format = emote.format,
                            isAnimated = emote.isAnimated,
                            source = null,
                            thirdParty = null,
                            emoteId = emote.id
                        ),
                        builderIndex,
                        builderIndex + 1,
                        SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    val image = Image(
                        localDataLoader = emote.localData?.let { getLocalEmoteData(emote.id!!, it, savedLocalChatEmotes, chatUrl, getEmoteBytes) },
                        url1x = emote.url1x,
                        url2x = emote.url2x,
                        url3x = emote.url3x,
                        url4x = emote.url4x,
                        format = emote.format,
                        isAnimated = emote.isAnimated,
                        isEmote = true,
                        start = builderIndex,
                        end = builderIndex + 1
                    )
                    images.add(image)
                    if (!chatEmotes.isNullOrEmpty()) {
                        val removed = value.length - 1
                        chatEmotes.forEach {
                            it.begin -= removed
                            it.end -= removed
                        }
                    }
                    previousImage = image
                    builderIndex += 2
                    continue
                }
                if ((value.startsWith("http://", true) || value.startsWith("https://", true) || (value.length > 3 && value.contains('.'))) && Patterns.WEB_URL.matcher(value).matches()) {
                    val url = if (value.startsWith("http://", true) || value.startsWith("https://", true)) value else "https://$value"
                    val scheme = android.net.Uri.parse(url).scheme?.lowercase(java.util.Locale.ROOT)
                    if (scheme == "http" || scheme == "https") {
                        builder.setSpan(URLSpan(url), builderIndex, builderIndex + value.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                        previousImage = null
                        builderIndex += value.length + 1
                        continue
                    }
                }
                if (value.startsWith('@') && useBoldNames) {
                    builder.setSpan(StyleSpan(Typeface.BOLD), builderIndex, builderIndex + value.length, SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                if (!wasMentioned &&
                    !loggedInUser.isNullOrBlank() &&
                    value.contains(loggedInUser, true) &&
                    chatMessage.userId != null &&
                    chatMessage.userLogin != loggedInUser
                ) {
                    wasMentioned = true
                }
                previousImage = null
                builderIndex += value.length + 1
            }
        } catch (e: Exception) {

        }
        return wasMentioned
    }

    private fun getLocalEmoteData(name: String, data: Pair<Long, Int>, savedLocalEmotes: MutableMap<String, ByteArray>, chatUrl: String?, getEmoteBytes: ((String, Pair<Long, Int>) -> ByteArray?)?): () -> ByteArray? = {
        synchronized(savedLocalEmotes) {
        savedLocalEmotes[name] ?: chatUrl?.let { url ->
            getEmoteBytes?.let { get ->
                get(url, data)?.also {
                    if (savedLocalEmotes.size >= 100) {
                        savedLocalEmotes.remove(savedLocalEmotes.keys.first())
                    }
                    savedLocalEmotes[name] = it
                }
            }
        }
        }
    }

    fun beginImageBinding(itemView: View) {
        itemView.setTag(R.id.chat_image_binding, Any())
    }

    fun clearImageBinding(itemView: View) {
        itemView.setTag(R.id.chat_image_binding, null)
    }

    fun loadImages(fragment: Fragment, itemView: View, bind: (SpannableStringBuilder) -> Unit, images: List<Image>, imagePaint: NamePaint?, userName: String?, userNameStartIndex: Int?, backgroundColor: Int, builder: SpannableStringBuilder, emoteSize: Int, badgeSize: Int, emoteQuality: String, animateGifs: Boolean, enableOverlayEmotes: Boolean, animatedEmoteFps: Int = DEFAULT_ANIMATED_EMOTE_FPS) {
        val bindingToken = itemView.getTag(R.id.chat_image_binding)
        val isCurrentBinding = { fragment.isAdded && itemView.getTag(R.id.chat_image_binding) === bindingToken }
        if (imagePaint != null) {
            val paintUrl = imagePaint.imageUrl
            val paintTargetSize = ((itemView as? android.widget.TextView)?.lineHeight?.takeIf { it > 0 } ?: badgeSize).coerceAtLeast(1)
            val paintKey = if (paintUrl != null && animateGifs && MasterEmoteManager.isSyncEnabled) {
                ChatImageKey(paintUrl, paintTargetSize, isEmote = false, isAnimated = true)
            } else null
            val existingPaintMaster = paintKey?.let { MasterEmoteManager.getMaster(it) }
            if (existingPaintMaster != null) {
                val proxy = ProxyEmoteDrawable(existingPaintMaster, itemView).also {
                    startAnimationIfOnScreen(it, itemView)
                }
                try {
                    builder.setSpan(
                        NamePaintImageSpan(
                            userName!!,
                            imagePaint.shadows,
                            (itemView.background as? ColorDrawable)?.color,
                            backgroundColor,
                            proxy
                        ),
                        userNameStartIndex!!,
                        userNameStartIndex + userName.length,
                        SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                } catch (_: IndexOutOfBoundsException) {
                }
                bind(builder)
            } else {
                try {
                    fragment.requireContext().imageLoader.enqueue(
                        ImageRequest.Builder(fragment.requireContext()).apply {
                            data(paintUrl)
                            size(paintTargetSize, paintTargetSize)
                            crossfade(false)
                            httpHeaders(NetworkHeaders.Builder().apply {
                                add("User-Agent", "Xtra/" + BuildConfig.VERSION_NAME)
                            }.build())
                            target(
                                onSuccess = onSuccess@{
                                    if (!isCurrentBinding()) return@onSuccess
                                    (it.asDrawable(fragment.resources)).let { loaded ->
                                        val result = if (loaded is Animatable && animateGifs && MasterEmoteManager.isSyncEnabled) {
                                            if (paintKey != null) {
                                                val master = MasterEmoteManager.getOrCreateMaster(paintKey, loaded, paintTargetSize, animatedEmoteFps)
                                                ProxyEmoteDrawable(master, itemView).also { proxy ->
                                                    startAnimationIfOnScreen(proxy, itemView)
                                                }
                                            } else {
                                                throttleAnimatedDrawable(loaded, itemView, animatedEmoteFps).also { anim ->
                                                    startAnimationIfOnScreen(anim, itemView)
                                                }
                                            }
                                        } else loaded
                                        try {
                                            builder.setSpan(
                                                NamePaintImageSpan(
                                                    userName!!,
                                                    imagePaint.shadows,
                                                    (itemView.background as? ColorDrawable)?.color,
                                                    backgroundColor,
                                                    result
                                                ),
                                                userNameStartIndex!!,
                                                userNameStartIndex + userName.length,
                                                SPAN_EXCLUSIVE_EXCLUSIVE
                                            )
                                        } catch (_: IndexOutOfBoundsException) {
                                        }
                                        bind(builder)
                                    }
                                },
                            )
                        }.build()
                    )
                } catch (t: Throwable) {
                    DiagnosticLogger.w("ChatAdapterUtils", "Failed to enqueue paint ImageRequest", t)
                }
            }
        }
        images.forEach { image ->
            val imageSize = if (image.isEmote) {
                emoteSize
            } else {
                badgeSize
            }
            loadImage(fragment, image, emoteQuality, imageSize, itemView, animatedEmoteFps, animateGifs, isCurrentBinding) { loaded ->
                if (!isCurrentBinding()) return@loadImage
                if (loaded != null) {
                    val result = prepareDrawableForChat(fragment, loaded, imageSize, itemView, animateGifs, animatedEmoteFps)
                    if (image.overlayEmote != null) {
                        val drawables = arrayOf(result)
                        nextOverlayEmote(fragment, drawables, image.overlayEmote!!, image, itemView, bind, builder, emoteSize, emoteQuality, animateGifs, enableOverlayEmotes, animatedEmoteFps, isCurrentBinding)
                    } else {
                        replaceImageSpan(builder, image.start, image.end, CenteredImageSpan(result))
                        bind(builder)
                    }
                } else {
                    removeImageSpan(builder, image.start, image.end)
                    bind(builder)
                }
            }
        }
    }

    private fun nextOverlayEmote(fragment: Fragment, drawables: Array<Drawable>, image: Image, bottomImage: Image, itemView: View, bind: (SpannableStringBuilder) -> Unit, builder: SpannableStringBuilder, emoteSize: Int, emoteQuality: String, animateGifs: Boolean, enableOverlayEmotes: Boolean, animatedEmoteFps: Int, isCurrentBinding: () -> Boolean) {
        loadImage(fragment, image, emoteQuality, emoteSize, itemView, animatedEmoteFps, animateGifs, isCurrentBinding) { loaded ->
            if (!isCurrentBinding()) return@loadImage
            val array = if (loaded != null) {
                val result = prepareDrawableForChat(fragment, loaded, emoteSize, itemView, animateGifs, animatedEmoteFps)
                drawables.plus(result)
            } else {
                drawables
            }
            if (image.overlayEmote != null) {
                nextOverlayEmote(fragment, array, image.overlayEmote!!, bottomImage, itemView, bind, builder, emoteSize, emoteQuality, animateGifs, enableOverlayEmotes, animatedEmoteFps, isCurrentBinding)
            } else if (array.isNotEmpty()) {
                val layer = LayerDrawable(array)
                val width = array.maxOf { it.bounds.right }
                val height = array.maxOf { it.bounds.bottom }
                layer.setBounds(0, 0, width, height)
                replaceImageSpan(builder, bottomImage.start, bottomImage.end, CenteredImageSpan(layer))
                bind(builder)
            } else {
                removeImageSpan(builder, bottomImage.start, bottomImage.end)
                bind(builder)
            }
        }
    }

    internal fun findExistingMaster(key: ChatImageKey): MasterAnimatedEmote? {
        val masterKey = if (key.isAnimated) key else key.copy(isAnimated = true)
        return MasterEmoteManager.getMaster(masterKey)
    }

    internal fun loadImage(
        fragment: Fragment,
        image: Image,
        emoteQuality: String,
        targetHeight: Int,
        itemView: View,
        animatedEmoteFps: Int,
        animateGifs: Boolean,
        isCurrentBinding: () -> Boolean,
        onLoaded: (Drawable?) -> Unit,
    ) {
        if (!isCurrentBinding()) return
        if (targetHeight <= 0) {
            onLoaded(null)
            return
        }
        val isAnimated = (image.isAnimated || image.format.equals("gif", true))
        val isSyncCandidate = isAnimated && animateGifs && MasterEmoteManager.isSyncEnabled

        image.localDataLoader?.let { load ->
            fragment.viewLifecycleOwner.lifecycleScope.launch {
                val source = withContext(Dispatchers.IO) {
                    runCatching { load() }.getOrNull()
                }
                if (!isCurrentBinding()) return@launch
                if (source == null) {
                    onLoaded(null)
                    return@launch
                }
                loadImageUncached(fragment, image, source, targetHeight) { onLoaded(it) }
            }
            return
        }
        val source = resolveImageSource(image, emoteQuality)
        if (source == null) {
            onLoaded(null)
            return
        }
        val key = createChatImageKey(image, source, targetHeight)
        if (key != null) {
            if (animateGifs && MasterEmoteManager.isSyncEnabled) {
                val existingMaster = findExistingMaster(key)
                if (existingMaster != null) {
                    onLoaded(ProxyEmoteDrawable(existingMaster, itemView))
                    return
                }
            }
            if (isSyncCandidate) {
                chatImageCoordinator.load(
                    key = key,
                    startLoad = { complete ->
                        loadImageUncached(fragment, image, source, targetHeight) { result ->
                            complete(result)
                        }
                    },
                    callback = callback@{ rawDrawable ->
                        if (!isCurrentBinding()) return@callback
                        if (rawDrawable != null) {
                            if (rawDrawable is Animatable) {
                                val master = MasterEmoteManager.getOrCreateMaster(key, rawDrawable, targetHeight, animatedEmoteFps)
                                onLoaded(ProxyEmoteDrawable(master, itemView))
                            } else {
                                onLoaded(cloneDrawableForBind(fragment, rawDrawable))
                            }
                        } else {
                            onLoaded(null)
                        }
                    },
                )
                return
            }

            chatImageCoordinator.load(
                key = key,
                startLoad = { complete ->
                    loadImageUncached(fragment, image, source, targetHeight) { result ->
                        complete(result)
                    }
                },
                callback = callback@{ cached ->
                    if (!isCurrentBinding()) return@callback
                    if (cached != null) {
                        if (cached is Animatable && animateGifs && MasterEmoteManager.isSyncEnabled) {
                            val masterKey = key.copy(isAnimated = true)
                            val master = MasterEmoteManager.getOrCreateMaster(masterKey, cached, targetHeight, animatedEmoteFps)
                            onLoaded(ProxyEmoteDrawable(master, itemView))
                        } else {
                            onLoaded(cloneDrawableForBind(fragment, cached))
                        }
                    } else {
                        onLoaded(null)
                    }
                },
            )
        } else {
            loadImageUncached(fragment, image, source, targetHeight) { result ->
                onLoaded(result)
            }
        }
    }

    private fun loadImageUncached(fragment: Fragment, image: Image, source: Any, targetHeight: Int, onLoaded: (Drawable?) -> Unit) {
        if (targetHeight <= 0 || !fragment.isAdded || fragment.context == null) {
            onLoaded(null)
            return
        }
        loadCoil(fragment, image, source, targetHeight, onLoaded)
    }

    private fun loadCoil(fragment: Fragment, image: Image, source: Any, targetHeight: Int, onLoaded: (Drawable?) -> Unit) {
        val context = fragment.context ?: run {
            onLoaded(null)
            return
        }
        val safeTargetHeight = targetHeight.coerceAtLeast(1)
        try {
            val resources = context.resources
            context.imageLoader.enqueue(
                ImageRequest.Builder(context).apply {
                    data(source)
                    size(safeTargetHeight, safeTargetHeight)
                    crossfade(false)
                    if (source is String && source.startsWith("http", ignoreCase = true)) {
                        val headers = if (source.contains(".kick.com", ignoreCase = true)) {
                            KICK_COIL_HEADERS
                        } else {
                            BASE_COIL_HEADERS
                        }
                        httpHeaders(headers)
                    }
                    target(
                        onError = {
                            onLoaded(null)
                        },
                        onSuccess = {
                            onLoaded((it.asDrawable(resources)))
                        },
                    )
                    listener(
                        onError = { _, _ -> },
                        onCancel = {
                            onLoaded(null)
                        }
                    )
                }.build()
            )
        } catch (t: Throwable) {
            DiagnosticLogger.w("ChatAdapterUtils", "Failed to enqueue Coil request", t)
            onLoaded(null)
        }
    }

    private fun cloneDrawableForBind(fragment: Fragment, drawable: Drawable): Drawable {
        if (drawable is ProxyEmoteDrawable) return drawable
        val resources = try {
            if (fragment.isAdded) fragment.resources else null
        } catch (_: Throwable) {
            null
        }
        return (resources?.let { drawable.constantState?.newDrawable(it) }
            ?: drawable.constantState?.newDrawable()
            ?: drawable).mutate()
    }

    internal fun prepareDrawableForChat(
        fragment: Fragment,
        drawable: Drawable,
        targetHeight: Int,
        itemView: View,
        animateGifs: Boolean,
        animatedEmoteFps: Int,
    ): Drawable {
        if (drawable is ProxyEmoteDrawable) {
            startAnimationIfOnScreen(drawable, itemView)
            return drawable
        }
        val safeTargetHeight = targetHeight.coerceAtLeast(1)
        val result = cloneDrawableForBind(fragment, drawable)
        val intrinsicWidth = result.intrinsicWidth.takeIf { it > 0 } ?: safeTargetHeight
        val intrinsicHeight = result.intrinsicHeight.takeIf { it > 0 } ?: safeTargetHeight
        val widthRatio = intrinsicWidth.toFloat() / intrinsicHeight.toFloat()
        val width = if (widthRatio == 1f) {
            safeTargetHeight
        } else {
            (safeTargetHeight * widthRatio).toInt().coerceAtLeast(1)
        }
        result.setBounds(0, 0, width, safeTargetHeight)
        if (result is Animatable && animateGifs) {
            return throttleAnimatedDrawable(result, itemView, animatedEmoteFps).also {
                startAnimationIfOnScreen(it, itemView)
            }
        }
        return result
    }

    /**
     * Starts an animated chat drawable only while its row is on screen.
     *
     * Rows recycle while their emotes are still downloading, and ChatAdapter's
     * onViewDetachedFromWindow has already run by the time a late image arrives. Starting the
     * animation unconditionally leaves it decoding frames and rescheduling itself through
     * [View.postDelayed] forever, for a row nobody can see. ChatAdapter.onViewAttachedToWindow
     * starts the animation if the row scrolls back into view.
     */
    private fun startAnimationIfOnScreen(drawable: Drawable, itemView: View) {
        if (itemView.isAttachedToWindow && itemView.isShown) {
            (drawable as? Animatable)?.start()
        }
    }

    private fun createChatImageKey(image: Image, source: Any, targetHeight: Int): ChatImageKey? {
        // Local payloads have no stable URL to key on; view size must be positive.
        // Animated images ARE keyed so the coordinator deduplicates in-flight
        // decodes. Its completion path still refuses to cache Animatable
        // drawables and each bind clones via cloneDrawableForBind, so no mutable
        // drawable is ever shared across rows.
        if (image.localData != null || image.localDataLoader != null || targetHeight <= 0) {
            return null
        }
        val sourceString = source as? String ?: return null
        return ChatImageKey(
            source = sourceString,
            targetHeight = targetHeight,
            isEmote = image.isEmote,
            isAnimated = image.isAnimated || image.format.equals("gif", true),
        )
    }

    private fun resolveImageSource(image: Image, emoteQuality: String): Any? {
        return image.localData ?: if (image.isEmote) {
            when (emoteQuality) {
                "4" -> image.url4x ?: image.url3x ?: image.url2x ?: image.url1x
                "3" -> image.url3x ?: image.url2x ?: image.url1x
                "2" -> image.url2x ?: image.url1x
                else -> image.url1x
            }
        } else {
            image.url4x ?: image.url3x ?: image.url2x ?: image.url1x
        }
    }

    fun startSpanAnimations(text: CharSequence?) {
        val spanned = text as? android.text.Spanned ?: return
        val imageSpans = spanned.getSpans<ImageSpan>()
        for (span in imageSpans) {
            val drawable = span.drawable
            if (drawable is Animatable) {
                drawable.start()
            } else if (drawable is LayerDrawable) {
                for (i in 0 until drawable.numberOfLayers) {
                    (drawable.getDrawable(i) as? Animatable)?.start()
                }
            }
        }
        val namePaintSpans = spanned.getSpans<NamePaintImageSpan>()
        for (span in namePaintSpans) {
            (span.drawable as? Animatable)?.start()
        }
    }

    fun stopSpanAnimations(text: CharSequence?) {
        val spanned = text as? android.text.Spanned ?: return
        val imageSpans = spanned.getSpans<ImageSpan>()
        for (span in imageSpans) {
            val drawable = span.drawable
            if (drawable is Animatable) {
                drawable.stop()
            } else if (drawable is LayerDrawable) {
                for (i in 0 until drawable.numberOfLayers) {
                    (drawable.getDrawable(i) as? Animatable)?.stop()
                }
            }
        }
        val namePaintSpans = spanned.getSpans<NamePaintImageSpan>()
        for (span in namePaintSpans) {
            (span.drawable as? Animatable)?.stop()
        }
    }

}
