package com.xtrakick.app.ui.chat

import android.app.Application
import android.graphics.Color
import android.graphics.drawable.Animatable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.LayerDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ImageSpan
import android.view.View
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.xtrakick.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Random

@Config(application = Application::class)
@RunWith(RobolectricTestRunner::class)
class ChatDialogAnimationTest {
    @Test
    fun detachingDialogsStopsAnimationsInsideNestedMessageRows() {
        checkDetachAnimations(animateGifs = true)
    }

    @Test
    fun detachingDialogsRespectsDisabledAnimations() {
        checkDetachAnimations(animateGifs = false)
    }

    private fun checkDetachAnimations(animateGifs: Boolean) {
        for (adapter in adapters(animateGifs)) {
            val recyclerView = RecyclerView(RuntimeEnvironment.getApplication())
            recyclerView.layoutManager = LinearLayoutManager(recyclerView.context)
            adapter.onDetachedFromRecyclerView(recyclerView)
            val animations = List(2) { TestAnimation() }
            for ((index, animation) in animations.withIndex()) {
                val row = adapter.onCreateViewHolder(recyclerView, 0).itemView
                val drawable = if (index == 0) animation else LayerDrawable(arrayOf(animation))
                val text = SpannableString("emote").apply {
                    setSpan(ImageSpan(drawable), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                row.findViewById<TextView>(R.id.chatMessageText).setText(text, TextView.BufferType.SPANNABLE)
                recyclerView.addView(row)
                animation.start()
                assertTrue(animation.isRunning)
            }
            recyclerView.addView(View(recyclerView.context))
            adapter.onDetachedFromRecyclerView(recyclerView)
            adapter.onDetachedFromRecyclerView(recyclerView)

            for (animation in animations) {
                assertEquals(adapter.javaClass.simpleName, !animateGifs, animation.isRunning)
            }
        }
    }

    @Test
    fun dialogOnDestroyViewDetachesRecyclerViewAdapterAndClearsAdapterField() {
        val recyclerView = com.xtrakick.app.ui.view.MaxHeightRecyclerView(RuntimeEnvironment.getApplication())
        recyclerView.layoutManager = LinearLayoutManager(recyclerView.context)
        val animation = TestAnimation()
        val sample = com.xtrakick.app.model.chat.ChatMessage(id = "m1", userLogin = "alice", message = "hi", timestamp = 1000L)
        val config = adapters(animateGifs = true).filterIsInstance<ReplyClickedChatAdapter>().single().let {
            org.robolectric.util.ReflectionHelpers.getField<DialogChatRenderConfig>(it, "config")
        }
        val adapter = ReplyClickedChatAdapter(listOf(sample), config, sample)
        recyclerView.adapter = adapter
        recyclerView.measure(
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.AT_MOST),
        )
        recyclerView.layout(0, 0, 400, 400)
        assertTrue(recyclerView.childCount > 0)
        val textView = recyclerView.getChildAt(0).findViewById<TextView>(R.id.chatMessageText)
        val text = SpannableString("emote").apply {
            setSpan(ImageSpan(animation), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        textView.setText(text, TextView.BufferType.SPANNABLE)
        animation.start()
        assertTrue(animation.isRunning)

        // Setting adapter = null (as both dialogs' onDestroyView now do) triggers onDetachedFromRecyclerView.
        recyclerView.adapter = null
        org.junit.Assert.assertFalse(animation.isRunning)
    }

    private fun adapters(animateGifs: Boolean): List<RecyclerView.Adapter<*>> {
        val config = DialogChatRenderConfig(
            localChatEmotes = emptyList(),
            thirdPartyEmotes = emptyList(),
            globalBadges = emptyList(),
            channelBadges = emptyList(),
            namePaints = emptyList(),
            stvBadges = emptyList(),
            personalEmoteSets = emptyMap(),
            stvUsers = emptyList(),
            enableTimestamps = false,
            timestampFormat = null,
            firstMsgVisibility = 2,
            firstChatMsg = "",
            redeemedChatMsg = "",
            redeemedNoMsg = "",
            rewardChatMsg = "",
            imageClick = { _, _, _, _, _, _, _ -> },
            useRandomColors = false,
            useReadableColors = false,
            isLightTheme = false,
            nameDisplay = null,
            useBoldNames = false,
            showNamePaints = false,
            showStvBadges = false,
            showKickBadges = false,
            showPersonalEmotes = false,
            enableAlternatingLineShadows = false,
            alternatingLineShadowStrength = 0,
            showSystemMessageEmotes = false,
            chatUrl = null,
            getEmoteBytes = null,
            fragment = Fragment(),
            backgroundColor = Color.BLACK,
            messageTextSize = 14f,
            emoteSize = 28,
            badgeSize = 18,
            emoteQuality = "1",
            animateGifs = animateGifs,
            enableOverlayEmotes = false,
            random = Random(0),
            userColors = hashMapOf(),
            savedColors = hashMapOf(),
            savedLocalChatEmotes = mutableMapOf(),
            savedLocalBadges = mutableMapOf(),
            savedLocalEmotes = mutableMapOf(),
            loggedInUser = null,
        )
        return listOf(
            MessageClickedChatAdapter(
                sourceMessagesProvider = { emptyList() },
                config = config,
                replyClick = {},
                selectedMessage = null,
            ),
            ReplyClickedChatAdapter(
                sourceMessages = emptyList(),
                config = config,
                selectedMessage = null,
            ),
        )
    }

    private class TestAnimation : ColorDrawable(Color.WHITE), Animatable {
        private var running = false

        override fun start() {
            running = true
        }

        override fun stop() {
            running = false
        }

        override fun isRunning(): Boolean = running
    }
}
