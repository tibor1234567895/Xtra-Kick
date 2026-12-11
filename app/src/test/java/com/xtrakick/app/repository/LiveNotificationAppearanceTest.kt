package com.xtrakick.app.repository

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.core.app.NotificationCompat
import com.xtrakick.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@Config(application = Application::class, sdk = [26, 28, 36])
@RunWith(RobolectricTestRunner::class)
class LiveNotificationAppearanceTest {
    private val context = RuntimeEnvironment.getApplication()
    private val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val channelId = "live-test"

    @Test
    fun singleLiveAlertIsNotHiddenBehindAnArtworkFreeSummary() {
        post(1)
        ShownNotificationsRepository.updateLiveNotificationGroup(context, manager, channelId)
        val notifications = manager.activeNotifications
        assertEquals(1, notifications.size)
        assertNull(notifications.single().notification.group)
    }

    @Test
    fun multipleAlertsAreGroupedAndRemainingSingleAlertSurvivesSummaryRemoval() {
        post(1)
        post(2)
        ShownNotificationsRepository.updateLiveNotificationGroup(context, manager, channelId)
        assertEquals(3, manager.activeNotifications.size)
        assertTrue(manager.activeNotifications.all { it.notification.group == ShownNotificationsRepository.GROUP_KEY })

        manager.cancel(1)
        ShownNotificationsRepository.updateLiveNotificationGroup(context, manager, channelId)
        assertEquals(2, manager.activeNotifications.single().id)
        assertNull(manager.activeNotifications.single().notification.group)
    }

    @Test
    fun groupingIncludesNotificationsThatHaveNotReachedTheActiveListYet() {
        manager.createNotificationChannel(NotificationChannel(channelId, "Live", NotificationManager.IMPORTANCE_DEFAULT))
        val pending = (1..2).associateWith { id ->
            NotificationCompat.Builder(context, channelId)
                .setSmallIcon(R.drawable.notification_icon).setContentTitle("Channel $id").build()
        }

        ShownNotificationsRepository.updateLiveNotificationGroup(context, manager, channelId, pending)

        assertEquals(3, manager.activeNotifications.size)
        assertTrue(manager.activeNotifications.all { it.notification.group == ShownNotificationsRepository.GROUP_KEY })
        assertTrue(manager.activeNotifications.filter { it.id in pending }.all {
            it.notification.flags and Notification.FLAG_ONLY_ALERT_ONCE == 0
        })
    }

    @Test
    fun singlePendingAlertIsPostedWithoutASummaryAndCanAlert() {
        manager.createNotificationChannel(NotificationChannel(channelId, "Live", NotificationManager.IMPORTANCE_DEFAULT))
        val notification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.notification_icon).setContentTitle("Channel 1").build()

        ShownNotificationsRepository.updateLiveNotificationGroup(context, manager, channelId, mapOf(1 to notification))

        val child = manager.activeNotifications.single().notification
        assertNull(child.group)
        assertEquals("Channel 1", child.extras.getCharSequence(Notification.EXTRA_TITLE))
        assertEquals(0, child.flags and Notification.FLAG_ONLY_ALERT_ONCE)
    }

    @Test
    fun groupingDoesNotChangeOtherNotificationChannels() {
        post(1)
        ShownNotificationsRepository.updateLiveNotificationGroup(context, manager, "different-channel")
        assertEquals(1, manager.activeNotifications.size)
        assertEquals(0, manager.activeNotifications.single().notification.flags and android.app.Notification.FLAG_GROUP_SUMMARY)
    }

    @Test
    fun systemSummaryIsNotCopiedOrCountedAsALiveAlert() {
        post(1)
        post(2)
        postSummary(99, "ranker_group", "ranker_group")

        ShownNotificationsRepository.updateLiveNotificationGroup(context, manager, channelId)

        val notifications = manager.activeNotifications
        assertNull(notifications.singleOrNull { it.id == 99 && it.tag == null })
        assertEquals("ranker_group", notifications.single { it.tag == "ranker_group" }.notification.group)
        val summary = notifications.single { it.id == ShownNotificationsRepository.SUMMARY_NOTIFICATION_ID }
        assertEquals(listOf("Channel 1", "Channel 2"),
            summary.notification.extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.map { it.toString() })
    }

    @Test
    fun systemSummaryDoesNotCauseASingleLiveAlertToBeGrouped() {
        post(1)
        postSummary(99, "ranker_group", "ranker_group")

        ShownNotificationsRepository.updateLiveNotificationGroup(context, manager, channelId)

        assertEquals(2, manager.activeNotifications.size)
        assertNull(manager.activeNotifications.single { it.id == 1 }.notification.group)
        assertTrue(manager.activeNotifications.none { it.id == ShownNotificationsRepository.SUMMARY_NOTIFICATION_ID })
    }

    @Test
    fun systemSummaryWithTheSameIdAsALiveAlertDoesNotOverwriteIt() {
        post(1)
        post(2)
        postSummary(1, "ranker_group", "ranker_group")

        ShownNotificationsRepository.updateLiveNotificationGroup(context, manager, channelId)

        val child = manager.activeNotifications.single { it.id == 1 && it.tag == null }.notification
        assertEquals("Channel 1", child.extras.getCharSequence(Notification.EXTRA_TITLE))
        assertEquals(0, child.flags and Notification.FLAG_GROUP_SUMMARY)
    }

    @Test
    fun previouslyCopiedSummaryIsRemovedAndLiveAlertsArePreserved() {
        post(1)
        post(2)
        ShownNotificationsRepository.updateLiveNotificationGroup(context, manager, channelId)
        postSummary(99, null, ShownNotificationsRepository.GROUP_KEY)

        ShownNotificationsRepository.updateLiveNotificationGroup(context, manager, channelId)

        assertEquals(setOf(1, 2, ShownNotificationsRepository.SUMMARY_NOTIFICATION_ID),
            manager.activeNotifications.map { it.id }.toSet())
        assertTrue(manager.activeNotifications.all { it.notification.group == ShownNotificationsRepository.GROUP_KEY })
        assertTrue(manager.activeNotifications.filter { it.id != ShownNotificationsRepository.SUMMARY_NOTIFICATION_ID }.all {
            it.notification.groupAlertBehavior == Notification.GROUP_ALERT_SUMMARY
        })
    }

    @Test
    fun newAlertStillAlertsWhenAPreviouslyCopiedSummaryIsRemoved() {
        post(1)
        postSummary(99, null, ShownNotificationsRepository.GROUP_KEY)
        val incoming = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.notification_icon).setContentTitle("Channel 2").build()

        ShownNotificationsRepository.updateLiveNotificationGroup(context, manager, channelId, mapOf(2 to incoming))

        val notifications = manager.activeNotifications
        assertFalse(notifications.any { it.id == 99 })
        val child = notifications.single { it.id == 2 }.notification
        assertEquals(0, child.flags and Notification.FLAG_ONLY_ALERT_ONCE)
        assertEquals(Notification.GROUP_ALERT_ALL, child.groupAlertBehavior)
    }

    @Test
    fun previouslyCopiedSummaryDoesNotKeepTheLastLiveAlertGrouped() {
        post(1)
        post(2)
        ShownNotificationsRepository.updateLiveNotificationGroup(context, manager, channelId)
        postSummary(99, null, ShownNotificationsRepository.GROUP_KEY)
        manager.cancel(2)

        ShownNotificationsRepository.updateLiveNotificationGroup(context, manager, channelId)

        assertEquals(1, manager.activeNotifications.single().id)
        assertNull(manager.activeNotifications.single().notification.group)
    }

    @Test
    fun allCopiedSummariesAreRemovedTogether() {
        post(1)
        post(2)
        postSummary(98, null, ShownNotificationsRepository.GROUP_KEY)
        postSummary(99, null, ShownNotificationsRepository.GROUP_KEY)

        ShownNotificationsRepository.updateLiveNotificationGroup(context, manager, channelId)

        assertEquals(setOf(1, 2, ShownNotificationsRepository.SUMMARY_NOTIFICATION_ID),
            manager.activeNotifications.map { it.id }.toSet())
    }

    @Test
    fun incomingAlertCanReuseACopiedSummaryId() {
        post(1)
        postSummary(2, null, ShownNotificationsRepository.GROUP_KEY)
        val incoming = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.notification_icon).setContentTitle("New stream").build()

        ShownNotificationsRepository.updateLiveNotificationGroup(context, manager, channelId, mapOf(2 to incoming))

        val child = manager.activeNotifications.single { it.id == 2 }.notification
        assertEquals("New stream", child.extras.getCharSequence(Notification.EXTRA_TITLE))
        assertEquals(0, child.flags and (Notification.FLAG_GROUP_SUMMARY or Notification.FLAG_ONLY_ALERT_ONCE))
        assertEquals(Notification.GROUP_ALERT_ALL, child.groupAlertBehavior)
    }

    @Test
    fun loneIncomingAlertCanReuseACopiedSummaryIdWhileOtherCopiesAreRemoved() {
        manager.createNotificationChannel(NotificationChannel(channelId, "Live", NotificationManager.IMPORTANCE_DEFAULT))
        postSummary(2, null, ShownNotificationsRepository.GROUP_KEY)
        postSummary(99, null, ShownNotificationsRepository.GROUP_KEY)
        val incoming = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.notification_icon).setContentTitle("New stream").build()

        ShownNotificationsRepository.updateLiveNotificationGroup(context, manager, channelId, mapOf(2 to incoming))

        val alert = manager.activeNotifications.single()
        assertEquals(2, alert.id)
        assertEquals("New stream", alert.notification.extras.getCharSequence(Notification.EXTRA_TITLE))
        assertNull(alert.notification.group)
        assertEquals(0, alert.notification.flags and (Notification.FLAG_GROUP_SUMMARY or Notification.FLAG_ONLY_ALERT_ONCE))
        assertEquals(Notification.GROUP_ALERT_ALL, alert.notification.groupAlertBehavior)
    }

    @Test
    fun repairingCopiesPreservesArtworkTapActionTimestampAndOtherChannels() {
        post(1)
        post(2)
        val timestamp = System.currentTimeMillis() - 1000
        val tapAction = PendingIntent.getActivity(context, 1, Intent("open-stream"), PendingIntent.FLAG_IMMUTABLE)
        manager.notify(1, NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.notification_icon).setContentTitle("Channel 1")
            .setWhen(timestamp).setContentIntent(tapAction)
            .setLargeIcon(Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)).build())
        val otherChannel = "playback-test"
        manager.createNotificationChannel(NotificationChannel(otherChannel, "Playback", NotificationManager.IMPORTANCE_LOW))
        manager.notify(3, NotificationCompat.Builder(context, otherChannel)
            .setSmallIcon(R.drawable.notification_icon).setContentTitle("Playback").build())
        postSummary(99, null, ShownNotificationsRepository.GROUP_KEY)

        ShownNotificationsRepository.updateLiveNotificationGroup(context, manager, channelId)

        val notifications = manager.activeNotifications
        val child = notifications.single { it.id == 1 }.notification
        assertEquals(timestamp, child.`when`)
        assertEquals(tapAction, child.contentIntent)
        assertNotNull(child.getLargeIcon())
        val playback = notifications.single { it.id == 3 }.notification
        assertEquals("Playback", playback.extras.getCharSequence(Notification.EXTRA_TITLE))
        assertEquals(otherChannel, playback.channelId)
        assertNull(playback.group)
    }

    private fun postSummary(id: Int, tag: String?, group: String) {
        manager.notify(tag, id, NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.notification_icon).setGroup(group).setGroupSummary(true).build())
    }

    private fun post(id: Int) {
        manager.createNotificationChannel(NotificationChannel(channelId, "Live", NotificationManager.IMPORTANCE_DEFAULT))
        manager.notify(id, NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.notification_icon).setContentTitle("Channel $id").build())
    }
}
