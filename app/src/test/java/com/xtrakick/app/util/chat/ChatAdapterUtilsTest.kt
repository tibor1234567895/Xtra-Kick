package com.xtrakick.app.util.chat

import com.xtrakick.app.model.chat.ChatMessage
import com.xtrakick.app.model.chat.Emote
import com.xtrakick.app.model.chat.Image
import com.xtrakick.app.model.chat.Reply
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ChatAdapterUtilsTest {

    @Test
    fun highlightsReplyDirectedAtLoggedInUser() {
        val chatMessage = ChatMessage(
            userLogin = "someoneelse",
            userName = "SomeoneElse",
            message = "thanks",
            reply = Reply(
                threadParentId = "parent-1",
                userLogin = "currentuser",
                userName = "CurrentUser",
                message = "hello"
            )
        )

        assertTrue(ChatAdapterUtils.isMessageHighlightedForLoggedInUser(chatMessage, "currentuser"))
    }

    @Test
    fun doesNotHighlightUsersOwnReply() {
        val chatMessage = ChatMessage(
            userLogin = "currentuser",
            userName = "CurrentUser",
            message = "self reply",
            reply = Reply(
                threadParentId = "parent-1",
                userLogin = "currentuser",
                userName = "CurrentUser",
                message = "hello"
            )
        )

        assertFalse(ChatAdapterUtils.isMessageHighlightedForLoggedInUser(chatMessage, "currentuser"))
    }

    @Test
    fun doesNotHighlightSyntheticReplyPreviewRow() {
        val previewRow = ChatMessage(
            isReply = true,
            reply = Reply(
                threadParentId = "parent-1",
                userLogin = "currentuser",
                userName = "CurrentUser",
                message = "hello"
            )
        )

        assertFalse(ChatAdapterUtils.isMessageHighlightedForLoggedInUser(previewRow, "currentuser"))
    }

    @Test
    fun splitsConcatenatedThirdPartyEmoteRuns() {
        val emotes = listOf(
            Emote(name = "dasmehdiDRIVE"),
            Emote(name = "berryybooSip"),
        )

        val result = ChatAdapterUtils.splitConcatenatedThirdPartyEmotes(
            "dasmehdiDRIVEberryybooSipberryybooSip",
            emotes
        )

        assertEquals(listOf("dasmehdiDRIVE", "berryybooSip", "berryybooSip"), result?.map { it.name })
    }

    @Test
    fun doesNotSplitPlainTextIntoThirdPartyEmotes() {
        val result = ChatAdapterUtils.splitConcatenatedThirdPartyEmotes(
            "UNDERSTOOD",
            listOf(Emote(name = "cat"), Emote(name = "dog"))
        )

        assertNull(result)
    }

    @Test
    fun concatenatedEmoteSplitKeepsFirstDuplicateName() {
        val first = Emote(name = "cat", source = Emote.CHANNEL_STV)
        val second = Emote(name = "cat", source = Emote.GLOBAL_STV)

        val result = ChatAdapterUtils.splitConcatenatedThirdPartyEmotes("catcat", listOf(first, second))

        assertSame(first, result?.get(0))
        assertSame(first, result?.get(1))
    }

    @Test
    fun usesSameChatImageKeyForKickFullsizeQualityAliases() {
        val image = Image(
            url1x = "https://files.kick.com/emotes/37217/fullsize",
            url2x = "https://files.kick.com/emotes/37217/fullsize",
            url3x = "https://files.kick.com/emotes/37217/fullsize",
            url4x = "https://files.kick.com/emotes/37217/fullsize",
            isEmote = true,
            isAnimated = false,
            start = 0,
            end = 1,
        )

        val key1x = ChatAdapterUtils.chatImageKeyForTest(image, "1", 30)
        val key4x = ChatAdapterUtils.chatImageKeyForTest(image, "4", 30)

        assertEquals(key1x, key4x)
    }

    @Test
    fun createsChatImageKeyForAnimatedImage() {
        val image = Image(
            url1x = "https://files.kick.com/emotes/37217/fullsize",
            isEmote = true,
            isAnimated = true,
            start = 0,
            end = 1,
        )

        assertNotNull(ChatAdapterUtils.chatImageKeyForTest(image, "1", 30))
    }

    @Test
    fun createsChatImageKeyForGifFormat() {
        val image = Image(
            url1x = "https://files.kick.com/emotes/37217/fullsize",
            format = "gif",
            isEmote = true,
            isAnimated = false,
            start = 0,
            end = 1,
        )

        assertNotNull(ChatAdapterUtils.chatImageKeyForTest(image, "1", 30))
    }

    @Test
    fun separatesAnimatedFromStaticChatImageKeys() {
        val static = Image(
            url1x = "https://files.kick.com/emotes/37217/fullsize",
            isEmote = true,
            isAnimated = false,
            start = 0,
            end = 1,
        )
        val animated = Image(
            url1x = "https://files.kick.com/emotes/37217/fullsize",
            isEmote = true,
            isAnimated = true,
            start = 0,
            end = 1,
        )

        assertNotEquals(
            ChatAdapterUtils.chatImageKeyForTest(static, "1", 30),
            ChatAdapterUtils.chatImageKeyForTest(animated, "1", 30),
        )
    }

    @Test
    fun separatesChatImageKeysByDisplaySizeAndKind() {
        val emote = Image(
            url1x = "https://files.kick.com/emotes/37217/fullsize",
            isEmote = true,
            start = 0,
            end = 1,
        )
        val badge = Image(
            url1x = "https://files.kick.com/emotes/37217/fullsize",
            isEmote = false,
            start = 0,
            end = 1,
        )

        assertNotEquals(
            ChatAdapterUtils.chatImageKeyForTest(emote, "1", 30),
            ChatAdapterUtils.chatImageKeyForTest(emote, "1", 18),
        )
        assertNotEquals(
            ChatAdapterUtils.chatImageKeyForTest(emote, "1", 30),
            ChatAdapterUtils.chatImageKeyForTest(badge, "1", 30),
        )
    }

    @Test
    fun doesNotCreateChatImageKeyWithoutSource() {
        val image = Image(
            isEmote = true,
            start = 0,
            end = 1,
        )

        assertNull(ChatAdapterUtils.chatImageKeyForTest(image, "4", 30))
    }

    @Test
    fun doesNotCreateChatImageKeyForZeroOrNegativeTargetHeight() {
        val image = Image(
            url1x = "https://files.kick.com/emotes/37217/fullsize",
            isEmote = true,
            start = 0,
            end = 1,
        )

        assertNull(ChatAdapterUtils.chatImageKeyForTest(image, "1", 0))
        assertNull(ChatAdapterUtils.chatImageKeyForTest(image, "1", -5))
    }

    @Test
    fun coalescesInFlightRequestsForSameKey() {
        val coordinator = ChatAdapterUtils.RequestCoordinator<String, String>(10)
        val loaderCalls = AtomicInteger(0)
        val callbacks = mutableListOf<String?>()
        var complete: ((String?) -> Unit)? = null

        repeat(5) {
            coordinator.load(
                key = "same",
                startLoad = { callback ->
                    loaderCalls.incrementAndGet()
                    complete = callback
                },
                callback = callbacks::add,
            )
        }
        complete?.invoke("loaded")

        assertEquals(1, loaderCalls.get())
        assertEquals(listOf("loaded", "loaded", "loaded", "loaded", "loaded"), callbacks)
    }

    @Test
    fun failedInFlightRequestIsNotCached() {
        val coordinator = ChatAdapterUtils.RequestCoordinator<String, String>(10)
        val loaderCalls = AtomicInteger(0)
        val callbacks = mutableListOf<String?>()

        coordinator.load(
            key = "same",
            startLoad = { callback ->
                loaderCalls.incrementAndGet()
                callback(null)
            },
            callback = callbacks::add,
        )
        coordinator.load(
            key = "same",
            startLoad = { callback ->
                loaderCalls.incrementAndGet()
                callback("loaded")
            },
            callback = callbacks::add,
        )

        assertEquals(2, loaderCalls.get())
        assertEquals(listOf(null, "loaded"), callbacks)
    }

    @Test
    fun staleFailureDoesNotCompleteNewRequest() {
        val coordinator = ChatAdapterUtils.RequestCoordinator<String, String>(10)
        val completions = mutableListOf<(String?) -> Unit>()
        val results = mutableListOf<String?>()

        coordinator.load("same", startLoad = completions::add, callback = results::add)
        completions[0](null)
        coordinator.load("same", startLoad = completions::add, callback = results::add)
        completions[0](null)
        completions[1]("retry")

        assertEquals(listOf(null, "retry"), results)
    }

    @Test
    fun clearedRequestCannotPopulateCacheOrCompleteReplacement() {
        val coordinator = ChatAdapterUtils.RequestCoordinator<String, String>(10)
        val completions = mutableListOf<(String?) -> Unit>()
        val results = mutableListOf<String?>()

        coordinator.load("same", startLoad = completions::add, callback = results::add)
        coordinator.clear()
        coordinator.load("same", startLoad = completions::add, callback = results::add)
        completions[0]("stale")
        assertTrue(results.isEmpty())
        completions[1]("current")
        coordinator.load("same", startLoad = completions::add, callback = results::add)

        assertEquals(2, completions.size)
        assertEquals(listOf("current", "current"), results)
    }

    @Test
    fun loaderStartupExceptionReleasesRequestForRetry() {
        val coordinator = ChatAdapterUtils.RequestCoordinator<String, String>(10)
        val results = mutableListOf<String?>()
        val failure = IllegalStateException("loader failed")

        try {
            coordinator.load("same", startLoad = { throw failure }, callback = results::add)
            throw AssertionError("Expected loader failure")
        } catch (error: IllegalStateException) {
            assertSame(failure, error)
        }
        coordinator.load("same", startLoad = { it("retry") }, callback = results::add)

        assertEquals(listOf(null, "retry"), results)
    }

    @Test
    fun clearingCompletedLoadDoesNotEvictCachedImage() {
        val coordinator = ChatAdapterUtils.RequestCoordinator<String, String>(10)
        val completions = mutableListOf<(String?) -> Unit>()
        val results = mutableListOf<String?>()

        coordinator.load("same", startLoad = completions::add, callback = results::add)
        completions[0]("loaded")
        completions[0](null)
        coordinator.load("same", startLoad = completions::add, callback = results::add)

        assertEquals(1, completions.size)
        assertEquals(listOf("loaded", "loaded"), results)
    }

    @Test
    fun shortTokenDoesNotSplitConcatenatedEmotes() {
        val emotes = listOf(Emote(name = "a"), Emote(name = "b"))
        assertNull(ChatAdapterUtils.splitConcatenatedThirdPartyEmotes("a", emotes))
        assertNull(ChatAdapterUtils.splitConcatenatedThirdPartyEmotes("", emotes))
    }

    @Test
    fun clearCacheEvictsCachedEntriesWhilePreservingInFlightRequests() {
        val coordinator = ChatAdapterUtils.RequestCoordinator<String, String>(10)
        val completions = mutableListOf<(String?) -> Unit>()
        val cachedResults = mutableListOf<String?>()
        val inFlightResults = mutableListOf<String?>()

        coordinator.load("cached", startLoad = completions::add, callback = cachedResults::add)
        completions[0]("cached-value")

        coordinator.load("inflight", startLoad = completions::add, callback = inFlightResults::add)
        coordinator.clearCache()

        // Cached entry was evicted and must re-load, while in-flight completion still delivers.
        coordinator.load("cached", startLoad = completions::add, callback = cachedResults::add)
        assertEquals(3, completions.size)

        completions[1]("inflight-value")
        assertEquals(listOf("inflight-value"), inFlightResults)
    }

    @Test
    fun emptyEmotesListDoesNotSplit() {
        assertNull(ChatAdapterUtils.splitConcatenatedThirdPartyEmotes("testemote", emptyList()))
    }
}
