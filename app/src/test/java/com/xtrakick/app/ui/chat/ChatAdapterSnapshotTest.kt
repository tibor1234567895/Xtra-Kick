package com.xtrakick.app.ui.chat

import android.app.Application
import android.graphics.Color
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.xtrakick.app.model.chat.ChatEmote
import com.xtrakick.app.model.chat.ChatMessage
import com.xtrakick.app.model.chat.Emote
import com.xtrakick.app.model.chat.KicksDonation
import com.xtrakick.app.util.chat.ChatBackgroundUtils
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ChatAdapterSnapshotTest {
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun kicksRowsKeepTheirOwnAlternatingBackgroundAndSeparator() {
        val activity = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val fragment = Fragment()
        activity.get().supportFragmentManager.beginTransaction().add(fragment, "chat").commitNow()
        val messages = listOf(
            ChatMessage(id = "before", message = "hello"),
            ChatMessage(id = "gift-1", userName = "donor", kicksDonation = KicksDonation(amount = 500)),
            ChatMessage(id = "gift-2", userName = "another", kicksDonation = KicksDonation(amount = 500)),
            ChatMessage(id = "after", message = "world"),
        )
        try {
            for (shadowsEnabled in listOf(true, false)) {
                val adapter = adapter(messages, fragment = fragment, enableAlternatingLineShadows = shadowsEnabled)
                val parent = RecyclerView(activity.get()).apply { layoutManager = LinearLayoutManager(context) }
                val holder = adapter.onCreateViewHolder(parent, adapter.getItemViewType(0))
                messages.indices.forEach { index ->
                    adapter.onBindViewHolder(holder, index)
                    val row = holder.itemView
                    row.measure(View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(150, View.MeasureSpec.EXACTLY))
                    row.layout(0, 0, 500, 150)
                    val bitmap = Bitmap.createBitmap(500, 150, Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(Color.BLACK)
                    row.draw(Canvas(bitmap))
                    val expected = ChatBackgroundUtils.resolveMessageBackgroundColor(
                        Color.BLACK, null, shadowsEnabled, 3, index,
                    )
                    assertEquals("Row $index outer background", expected, bitmap.getPixel(0, 75))
                    assertEquals("Row $index separator",
                        if (shadowsEnabled && index > 0) View.VISIBLE else View.GONE,
                        row.findViewById<View>(com.xtrakick.app.R.id.chatLineDivider).visibility)
                    bitmap.recycle()
                }
            }
        } finally {
            activity.pause().stop().destroy()
        }
    }

    @Test fun sourceMutationDoesNotChangeTheDisplayedCountOrRows() {
        val source = mutableListOf(ChatMessage(id = "one"), ChatMessage(id = "two"))
        val adapter = adapter(source)
        source.clear()
        assertEquals(2, adapter.itemCount)
        assertEquals(listOf("one", "two"), adapter.currentList.map { it.id })
    }

    @Test fun headTrimsResetsAndNewMessagesStayConsistentWhileScrolling() {
        val source = MutableList(100) { ChatMessage(id = "$it", message = "message $it") }
        val adapter = adapter(source)
        val rv = RecyclerView(RuntimeEnvironment.getApplication()).apply {
            layoutManager = LinearLayoutManager(context)
            this.adapter = adapter
        }
        layout(rv)
        rv.scrollBy(0, 100)
        rv.fling(0, 1200)
        repeat(5) { round ->
            source.removeAt(0)
            source.add(ChatMessage(id = "new-$round", message = "new $round"))
            val snapshot = source.toList()
            adapter.submitList(snapshot)
            awaitList(adapter, snapshot)
            layout(rv)
            assertEquals(100, adapter.itemCount)
        }
        adapter.submitList(emptyList())
        awaitList(adapter, emptyList())
        source.clear()
        source.add(ChatMessage(id = "after-seek", message = "after seek"))
        adapter.submitList(source.toList())
        awaitList(adapter, source)
        layout(rv)
        assertEquals("after-seek", adapter.currentList.single().id)
        assertTrue(rv.childCount > 0)
        rv.stopScroll()
    }

    @Test fun appendAndTrimDispatchOnlyTheirExactRanges() {
        val original = List(3) { ChatMessage(id = "$it") }
        val adapter = adapter(original)
        val events = mutableListOf<String>()
        adapter.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
            override fun onItemRangeInserted(positionStart: Int, itemCount: Int) { events += "insert:$positionStart:$itemCount" }
            override fun onItemRangeRemoved(positionStart: Int, itemCount: Int) { events += "remove:$positionStart:$itemCount" }
            override fun onChanged() { fail("Unexpected full reset") }
        })
        val appended = original + ChatMessage(id = "3")
        adapter.submitList(appended)
        assertEquals(listOf("insert:3:1"), events)
        events.clear()
        val trimmed = appended.drop(2) + ChatMessage(id = "4")
        adapter.submitList(trimmed)
        assertEquals(trimmed, adapter.currentList)
        assertEquals(listOf("remove:0:2", "insert:2:1"), events)
    }

    @Test fun newerImmediateAppendSupersedesPendingContentDiff() {
        val original = listOf(ChatMessage(id = "one", message = "old"))
        val adapter = adapter(original)
        val replacement = listOf(ChatMessage(id = "one", message = "edited"))
        adapter.submitList(replacement)
        val latest = original + ChatMessage(id = "two")
        adapter.submitList(latest)
        Thread.sleep(100)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(latest, adapter.currentList)
    }

    @Test fun changedContentAndReorderedRowsCommitCorrectSnapshots() {
        val original = listOf(ChatMessage(id = "one"), ChatMessage(id = "two"))
        val adapter = adapter(original)
        val edited = listOf(original[1], ChatMessage(id = "one", message = "edited"))
        var committed = false
        adapter.submitList(edited) { committed = true }
        awaitList(adapter, edited)
        assertTrue(committed)
        assertEquals("edited", adapter.currentList.last().message)
    }

    @Test fun inPlacePendingConfirmationAndSubsequentAppendsCommitSynchronously() {
        val base = ChatMessage(id = "srv-0", message = "hello")
        val pending = ChatMessage(id = "pending:1", message = "KEKW", isPending = true)
        val adapter = adapter(listOf(base, pending))

        val confirmed = ChatMessage(id = "srv-1", message = "KEKW", isPending = false)
        adapter.submitList(listOf(base, confirmed))
        assertEquals(listOf("srv-0", "srv-1"), adapter.currentList.map { it.id })
        assertFalse(adapter.currentList.last().isPending)

        val next = ChatMessage(id = "srv-2", message = "world")
        adapter.submitList(listOf(base, confirmed, next))
        assertEquals(listOf("srv-0", "srv-1", "srv-2"), adapter.currentList.map { it.id })
    }

    @Test fun twoPhaseReplyAndNonTailPendingUpgradesCommitSynchronouslyInPlace() {
        val pendingReply = ChatMessage(id = "pending_reply:1", message = "parent", isReply = true, isPending = true)
        val pendingMsg = ChatMessage(id = "pending:1", message = "my reply", isPending = true)
        val pendingNullId = ChatMessage(id = "pending:2", message = "no server id", isPending = true)
        val trailing = ChatMessage(id = "srv-tail", message = "other chatter")
        val adapter = adapter(listOf(pendingReply, pendingMsg, pendingNullId, trailing))

        val events = mutableListOf<String>()
        adapter.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
            override fun onItemRangeChanged(positionStart: Int, itemCount: Int) { events += "change:$positionStart:$itemCount" }
            override fun onItemRangeChanged(positionStart: Int, itemCount: Int, payload: Any?) { events += "change:$positionStart:$itemCount" }
            override fun onItemRangeInserted(positionStart: Int, itemCount: Int) { events += "insert:$positionStart:$itemCount" }
            override fun onItemRangeRemoved(positionStart: Int, itemCount: Int) { events += "remove:$positionStart:$itemCount" }
            override fun onChanged() { fail("Unexpected full reset") }
        })

        // Phase 1 (HTTP 200): reply preview keeps pending_reply ID with isPending=false; null-id msg keeps pending:2 ID.
        val httpReply = pendingReply.copyContent(isPending = false)
        val httpMsg = pendingMsg.copyContent(id = "srv-1", isPending = false)
        val httpNullId = pendingNullId.copyContent(isPending = false)
        adapter.submitList(listOf(httpReply, httpMsg, httpNullId, trailing))
        assertEquals(listOf("change:0:1", "change:1:1", "change:2:1"), events)
        assertEquals(listOf("pending_reply:1", "srv-1", "pending:2", "srv-tail"), adapter.currentList.map { it.id })

        // Phase 2 (Pusher echo): reply preview switches to id=null; null-id msg switches to srv-2.
        events.clear()
        val echoReply = ChatMessage(id = null, message = "parent", isReply = true, isPending = false)
        val echoMsg = ChatMessage(id = "srv-1", message = "my reply", isPending = false)
        val echoNullId = ChatMessage(id = "srv-2", message = "no server id", isPending = false)
        adapter.submitList(listOf(echoReply, echoMsg, echoNullId, trailing))
        assertEquals(listOf("change:0:1", "change:1:1", "change:2:1"), events)
        assertEquals(listOf(null, "srv-1", "srv-2", "srv-tail"), adapter.currentList.map { it.id })
    }

    @Test fun rollbackFollowedByRapidAppendsConvergesWithoutStarvation() {
        val m0 = ChatMessage(id = "0", message = "m0")
        val pending = ChatMessage(id = "pending:1", message = "fail", isPending = true)
        val m1 = ChatMessage(id = "1", message = "m1")
        val adapter = adapter(listOf(m0, pending, m1))

        val rolledBack = listOf(m0, m1)
        adapter.submitList(rolledBack)
        val latest = mutableListOf(m0, m1)
        repeat(10) { i ->
            latest += ChatMessage(id = "live-$i", message = "live $i")
            adapter.submitList(latest.toList())
        }
        awaitList(adapter, latest)
        assertEquals(12, adapter.itemCount)
    }

    @Test fun pendingMessagesRenderAtFullOpacityUnlessDimmingIsEnabled() {
        val pending = ChatMessage(id = "pending:1", message = "my reply", isPending = true)

        assertEquals(1f, boundMessageAlpha(adapter(listOf(pending)), pending))
        assertEquals(0.55f, boundMessageAlpha(adapter(listOf(pending), dimPendingMessages = true), pending))
    }

    private fun boundMessageAlpha(adapter: ChatAdapter, pending: ChatMessage): Float {
        val rv = RecyclerView(RuntimeEnvironment.getApplication()).apply {
            layoutManager = LinearLayoutManager(context)
            this.adapter = adapter
        }
        layout(rv)
        awaitList(adapter, listOf(pending))
        layout(rv)
        val holder = rv.findViewHolderForAdapterPosition(0) ?: error("no row bound")
        return holder.itemView.findViewById<TextView>(com.xtrakick.app.R.id.chatMessageText).alpha
    }

    private fun layout(rv: RecyclerView) {
        rv.measure(View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.EXACTLY))
        rv.layout(0, 0, 500, 100)
    }

    private fun awaitList(adapter: ChatAdapter, expected: List<ChatMessage>) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (adapter.currentList != expected && System.nanoTime() < deadline) {
            Thread.sleep(5)
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertEquals(expected, adapter.currentList)
    }

    @Test
    fun danmakuUsesChatEmoteOffsetsAndThirdPartyLayers() {
        val body = android.text.SpannableStringBuilder("😀 Wave Cat Hat")
        val message = ChatMessage(
            userName = "Sam", message = body.toString(),
            emotes = listOf(ChatEmote(id = "42", name = "Wave", url1x = "kick", begin = 2, end = 5)),
        )
        val emotes = listOf(
            Emote(name = "Cat", url1x = "cat", url4x = "large"),
            Emote(name = "Hat", url1x = "hat", isOverlayEmote = true),
        )
        val images = adapter(listOf(message), emotes = emotes, overlay = true).danmakuEmotes(message, body)
        assertEquals(listOf("kick", "cat"), images.map { it.url1x })
        assertEquals("hat", images.last().overlayEmote?.url1x)
        assertEquals("large", images.last().url4x)
        assertEquals(listOf(3, 5), images.map { it.start })
        assertEquals(listOf(".", "."), images.map { body.substring(it.start, it.end) })
    }

    private fun adapter(
        messages: List<ChatMessage>,
        dimPendingMessages: Boolean = false,
        fragment: Fragment = Fragment(),
        enableAlternatingLineShadows: Boolean = false,
        emotes: List<Emote> = emptyList(),
        overlay: Boolean = false,
    ) = ChatAdapter(
        initialMessages = messages,
        localChatEmotes = emptyList(), thirdPartyEmotes = emotes, globalBadges = emptyList(),
        channelBadges = emptyList(), namePaints = emptyList(),
        stvBadges = emptyList(), personalEmoteSets = emptyMap(), stvUsers = emptyList(),
        enableTimestamps = false, timestampFormat = null, firstMsgVisibility = 2,
        firstChatMsg = "", redeemedChatMsg = "", redeemedNoMsg = "", rewardChatMsg = "",
        useRandomColors = false, useReadableColors = false, isLightTheme = false, nameDisplay = null,
        useBoldNames = false, showNamePaints = false, showStvBadges = false, showKickBadges = false,
        showPersonalEmotes = false, enableAlternatingLineShadows = enableAlternatingLineShadows, alternatingLineShadowStrength = 3,
        showSystemMessageEmotes = false, chatUrl = null, getEmoteBytes = null, fragment = fragment,
        backgroundColor = Color.BLACK, dialogBackgroundColor = Color.BLACK,
        messageTextSize = 14f, emoteSize = 28, badgeSize = 18, emoteQuality = "1", animateGifs = false,
        animatedEmoteFps = 15, enableOverlayEmotes = overlay, channelId = null, loggedInUser = null,
        messageClickListener = null, replyClickListener = null, replyModeClickListener = null, imageClickListener = null,
        dimPendingMessages = dimPendingMessages,
    )
}
