package com.xtrakick.app.repository

import android.database.sqlite.SQLiteDatabase
import com.xtrakick.app.di.DatabaseModule
import com.xtrakick.app.model.ui.LocalFollowChannel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@Config(application = android.app.Application::class)
@RunWith(RobolectricTestRunner::class)
class KickFollowOutboxTest {
    private val context = RuntimeEnvironment.getApplication()
    private val name = "follow-outbox-test"
    private var database = DatabaseModule().buildDatabase(context, name)
    private fun repository() = LocalFollowChannelRepository(database.localFollowsChannel(), database)
    private fun item(login: String = "channel", mask: Int = 2) = LocalFollowChannel(login, login, sourceMask = mask)

    @After fun close() {
        database.close()
        context.deleteDatabase(name)
    }

    @Test fun queuedIntentAndOptimisticStateSurviveDatabaseReopen() = runBlocking {
        val action = repository().stageKickFollow("account", item(), true)
        database.close()
        database = DatabaseModule().buildDatabase(context, name)
        assertEquals(action, database.pendingKickFollows().get("account", "channel"))
        assertEquals(2, repository().getFollow("channel", "channel")?.sourceMask)
    }

    @Test fun pendingFlowReflectsStagedConfirmedAndFailedIntents() = runBlocking {
        val follows = repository()
        val action = follows.stageKickFollow("account", item(), true)
        assertTrue(follows.observeKickFollowPending("channel").first())
        assertTrue(follows.observeKickFollowPending("CHANNEL").first())
        follows.finishKickFollow(action)
        assertFalse(follows.observeKickFollowPending("channel").first())
        val retry = follows.stageKickFollow("account", item(), true)
        follows.failKickFollow(retry, permanent = true)
        assertFalse(follows.observeKickFollowPending("channel").first())
    }

    @Test fun reconciliationCannotUndoPendingFollowOrUnfollow() = runBlocking {
        val follows = repository()
        follows.saveFollow(item("remove"))
        follows.stageKickFollow("account", item("add"), true)
        follows.stageKickFollow("account", item("remove"), false)
        follows.reconcileKickFollows(listOf(item("remove"))) { true }
        assertEquals(2, follows.getFollow("add", "add")?.sourceMask)
        assertNull(follows.getFollow("remove", "remove"))
    }

    @Test fun failedFollowRestoresLocalBookmarkWithoutKeepingKickBit() = runBlocking {
        val follows = repository()
        follows.saveFollow(item(mask = 1))
        val action = follows.stageKickFollow("account", item(), true)
        assertEquals(3, follows.getFollow("channel", "channel")?.sourceMask)
        follows.failKickFollow(action, permanent = true)
        assertEquals(1, follows.getFollow("channel", "channel")?.sourceMask)
        assertTrue(database.pendingKickFollows().get("account", "channel")!!.failed)
    }

    @Test fun staleSnapshotCannotRemoveConfirmedFollow() = runBlocking {
        val follows = repository()
        val action = follows.stageKickFollow("account", item(), true)
        val snapshotVersion = follows.changeVersion
        follows.finishKickFollow(action)
        assertFalse(follows.reconcileKickFollows(emptyList()) { follows.changeVersion == snapshotVersion })
        assertEquals(2, follows.getFollow("channel", "channel")?.sourceMask)
    }

    @Test fun staleSnapshotCannotResurrectConfirmedUnfollow() = runBlocking {
        val follows = repository()
        follows.saveFollow(item())
        val action = follows.stageKickFollow("account", item(), false)
        val snapshotVersion = follows.changeVersion
        follows.finishKickFollow(action)
        assertFalse(follows.reconcileKickFollows(listOf(item())) { follows.changeVersion == snapshotVersion })
        assertNull(follows.getFollow("channel", "channel"))
    }

    @Test fun earlierConfirmedWriteBecomesRollbackStateForLatestIntent() = runBlocking {
        val follows = repository()
        val first = follows.stageKickFollow("account", item(), true)
        val latest = follows.stageKickFollow("account", item(), false)
        follows.finishKickFollow(first)
        val updated = database.pendingKickFollows().get("account", "channel")!!
        assertEquals(latest.revision, updated.revision)
        assertEquals(2, updated.previousSourceMask)
        follows.failKickFollow(updated, permanent = true)
        assertEquals(2, follows.getFollow("channel", "channel")?.sourceMask)
    }

    @Test fun oldFailureCannotRollbackNewerIntent() = runBlocking {
        val follows = repository()
        val first = follows.stageKickFollow("account", item(), true)
        val latest = follows.stageKickFollow("account", item(), false)
        follows.failKickFollow(first, permanent = true)
        assertEquals(latest, database.pendingKickFollows().get("account", "channel"))
        assertFalse(database.pendingKickFollows().get("account", "channel")!!.failed)
        assertNull(follows.getFollow("channel", "channel"))
    }

    @Test fun version41MigrationPreservesExistingFollows() = runBlocking {
        repository().saveFollow(item(mask = 3))
        database.close()
        SQLiteDatabase.openDatabase(context.getDatabasePath(name).path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("DROP TABLE pending_kick_follows")
            it.execSQL("DELETE FROM room_master_table")
            it.version = 41
        }
        database = DatabaseModule().buildDatabase(context, name)
        assertEquals(3, repository().getFollow("channel", "channel")?.sourceMask)
        assertTrue(database.pendingKickFollows().pending().isEmpty())
    }

    @Test fun lateConfirmationRepairsRollbackAfterNewerSchedulingFailure() = runBlocking {
        val follows = repository()
        val first = follows.stageKickFollow("account", item(), true)
        val latest = follows.stageKickFollow("account", item(), false)
        follows.failKickFollow(latest, permanent = true)
        follows.finishKickFollow(first)
        assertEquals(2, follows.getFollow("channel", "channel")?.sourceMask)
    }

    @Test fun oldAccountIntentIsDiscardedWithoutMovingItOntoAnotherAccount() = runBlocking {
        val follows = repository()
        follows.saveFollow(item(mask = 1))
        val old = follows.stageKickFollow("old", item(), true)
        follows.discardKickFollow(old, "new")
        assertEquals(1, follows.getFollow("channel", "channel")?.sourceMask)
        assertNull(database.pendingKickFollows().get("old", "channel"))
    }

    @Test fun discardingOldAccountCannotUndoNewAccountIntentForSameChannel() = runBlocking {
        val follows = repository()
        val old = follows.stageKickFollow("old", item(), true)
        val current = follows.stageKickFollow("new", item(), true)
        follows.discardKickFollow(old, "new")
        assertEquals(current, database.pendingKickFollows().get("new", "channel"))
        assertEquals(2, follows.getFollow("channel", "channel")?.sourceMask)
    }
}
