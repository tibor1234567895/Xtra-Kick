package com.xtrakick.app.db

import android.app.Application
import androidx.room.Room
import com.xtrakick.app.model.ShownNotification
import com.xtrakick.app.model.ui.OfflineVideo
import com.xtrakick.app.model.ui.Stream
import com.xtrakick.app.repository.ShownNotificationsRepository
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@Config(application = Application::class)
@RunWith(RobolectricTestRunner::class)
class SessionPersistenceTest {
    private val database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
        .allowMainThreadQueries().build()

    @After fun close() = database.close()

    @Test fun outOfOrderAlertsAndPruningRetainNewestStartAcrossAliases() {
        val alerts = database.shownNotificationsDao()
        val keys = listOf("123", "Example")
        alerts.insertList(keys.map { ShownNotification(it, 900L) })
        alerts.insertList(keys.map { ShownNotification(it, 200L) })
        alerts.prune(500L)
        assertEquals(900L, alerts.newest(listOf("example")))
        assertEquals(900L, alerts.newest(listOf("123")))
        alerts.insertList(listOf(ShownNotification("123", 1200L)))
        assertEquals(1200L, alerts.newest(keys.reversed()))
    }

    @Test fun simultaneousSourcesPostOnceAndFailedPostsRemainRetryable() {
        val alerts = database.shownNotificationsDao()
        val time = java.time.Instant.now().toString()
        val gate = java.util.concurrent.CyclicBarrier(2)
        val count = java.util.concurrent.atomic.AtomicInteger()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        fun candidate(id: String) = Stream(channelId = id, channelLogin = "example", startedAt = time) to android.app.Notification()
        try {
            val failure = runCatching {
                ShownNotificationsRepository.postNewSessions(alerts, listOf(candidate("42")), emptyList()) { _, _ ->
                    throw SecurityException("blocked")
                }
            }
            assertTrue(failure.exceptionOrNull() is SecurityException)
            assertTrue(alerts.getAll().isEmpty())
            val attempts = listOf("42", "123").map { id ->
                pool.submit {
                    gate.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    ShownNotificationsRepository.postNewSessions(alerts, listOf(candidate(id)), emptyList()) { posted, accepted ->
                        count.addAndGet(posted.size)
                        posted.keys.forEach(accepted)
                    }
                }
            }
            attempts.forEach { it.get(10, java.util.concurrent.TimeUnit.SECONDS) }
            assertEquals(1, count.get())
            assertNotNull(alerts.newest(listOf("EXAMPLE")))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun failedRepairKeepsChatAndOnlyCurrentOwnerCanReplaceIt() {
        val videos = database.videos()
        val id = videos.insert(OfflineVideo(
            chatUrl = "old", chatBytes = 512, chatOffsetSeconds = 12,
            chatProgress = 130, status = OfflineVideo.STATUS_DOWNLOADED,
        )).toInt()
        videos.resetChatProgress(id, OfflineVideo.STATUS_PENDING)
        val pending = requireNotNull(videos.getById(id))
        assertEquals(OfflineVideo.STATUS_PENDING, pending.status)
        assertEquals(0, pending.chatProgress)
        videos.updateChatTotal(id, 180)
        videos.updateChatProgress(id, OfflineVideo.CHAT_FAILED)
        val failed = requireNotNull(videos.getById(id))
        assertEquals("old", failed.chatUrl)
        assertEquals(512L, failed.chatBytes)
        assertEquals(12, failed.chatOffsetSeconds)
        assertEquals(1, videos.commitChat(id, "old", "new", 1024, 180))
        assertEquals(0, videos.commitChat(id, "old", "late", 256, 150))
        val updated = requireNotNull(videos.getById(id))
        assertEquals("new", updated.chatUrl)
        assertEquals(1024L, updated.chatBytes)
        assertEquals(0, updated.chatOffsetSeconds)
        assertEquals(180, updated.chatProgress)
    }
}
