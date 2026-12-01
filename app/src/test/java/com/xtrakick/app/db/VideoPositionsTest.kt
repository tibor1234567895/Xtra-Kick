package com.xtrakick.app.db

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import com.xtrakick.app.di.DatabaseModule
import com.xtrakick.app.model.VideoPosition
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class VideoPositionsTest {
    private val context = RuntimeEnvironment.getApplication()
    private val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
    private val positions = database.videoPositions()
    private val uuid = "ab50658c-3257-4bbc-a1a0-fa82a30c3f70"

    @After fun close() = database.close()

    @Test fun uuidAndNumericEntriesMergeAndLaterNumericOnlyWritesPreserveTheAlias() {
        positions.save(VideoPosition("123", 10_000, updatedAt = 1))
        positions.save(VideoPosition(uuid, 20_000, updatedAt = 2))
        positions.save(VideoPosition("123", 30_000, uuid, updatedAt = 3))
        positions.save(VideoPosition("123", 15_000, updatedAt = 4))
        assertEquals(1, positions.getByIds(listOf("123", uuid)).size)
        assertEquals(15_000L, positions.getByIds(listOf(uuid)).single().position)
        assertEquals(uuid, positions.getByIds(listOf("123")).single().uuid)
    }

    @Test fun delayedOldWritesDoNotOverwriteNewerPositionsButExplicitZeroCanBeSaved() {
        positions.save(VideoPosition("123", 20_000, uuid, 20))
        positions.save(VideoPosition(uuid, 10_000, updatedAt = 10))
        assertEquals(20_000L, positions.getByIds(listOf(uuid)).single().position)
        positions.save(VideoPosition(uuid, 0, updatedAt = 30))
        assertEquals(0L, positions.getByIds(listOf("123")).single().position)
    }

    @Test fun allNumericIdsRemainUsableWhenKickReturnsDifferentIdsForTheSameUuid() {
        positions.save(VideoPosition("136551024", 120_000, uuid, 1))
        positions.save(VideoPosition("140853209", 130_000, uuid, 2))
        positions.save(VideoPosition("136551024", 140_000, updatedAt = 3))
        assertEquals(140_000L, positions.getByIds(listOf("140853209")).single().position)
        assertEquals(140_000L, positions.getByIds(listOf(uuid)).single().position)
        positions.deleteAll()
        assertTrue(positions.getByIds(listOf("136551024", "140853209", uuid)).isEmpty())
        assertTrue(positions.getAliases(listOf("136551024", "140853209")).isEmpty())
    }

    @Test fun migrationPreservesNumericHistoryAndAllowsNewUuidHistory() {
        val name = "history-migration"
        val path = context.getDatabasePath(name)
        val original = DatabaseModule().buildDatabase(context, name)
        try { original.openHelper.writableDatabase } finally { original.close() }
        SQLiteDatabase.openDatabase(path.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("DROP TABLE video_positions")
            it.execSQL("CREATE TABLE video_positions (id INTEGER NOT NULL PRIMARY KEY, position INTEGER NOT NULL)")
            it.execSQL("INSERT INTO video_positions VALUES (123, 456789)")
            it.execSQL("DELETE FROM room_master_table")
            it.version = 38
        }
        val migrated = DatabaseModule().buildDatabase(context, name)
        try {
            val db = migrated.openHelper.writableDatabase
            db.query("SELECT id, position FROM video_positions").use {
                assertTrue(it.moveToFirst())
                assertEquals("123", it.getString(0))
                assertEquals(456789L, it.getLong(1))
            }
            db.execSQL("INSERT INTO video_positions (id, position, updatedAt) VALUES (?, 12000, 1)", arrayOf(uuid))
        } finally { migrated.close() }
        context.deleteDatabase(name)
    }

    @Test fun progressIndexFindsBothIdentifiers() {
        val index = VideoPosition.index(listOf(VideoPosition("123", 5000, uuid, 1)))
        assertEquals(5000L, VideoPosition.findPosition(index, "123"))
        assertEquals(5000L, VideoPosition.findPosition(index, uuid))
        val separate = VideoPosition.index(listOf(VideoPosition("123", 1000, updatedAt = 1), VideoPosition(uuid, 8000, updatedAt = 2)))
        assertEquals(8000L, VideoPosition.findPosition(separate, "123", uuid))
        val legacy = VideoPosition.index(listOf(VideoPosition("136551024", 579000, updatedAt = 0)))
        assertEquals(579000L, VideoPosition.findPosition(legacy, "140853209", uuid, "136551024"))
    }

    @Test fun liveStreamPositionResumesAndMergesWhenVodAppears() {
        val livestreamId = "136551024"
        val videoRecordId = "140853209"
        positions.save(VideoPosition(livestreamId, 1_800_000L, updatedAt = 10))

        val index = VideoPosition.index(listOf(positions.getByIds(listOf(livestreamId)).single()))
        assertEquals(1_800_000L, VideoPosition.findPosition(index, livestreamId, uuid, videoRecordId))
        assertEquals(1_800_000L, positions.getByIds(listOf(livestreamId, uuid, videoRecordId)).firstOrNull()?.position)

        positions.save(VideoPosition(livestreamId, 2_400_000L, uuid, updatedAt = 20), listOf(videoRecordId))
        assertEquals(2_400_000L, positions.getByIds(listOf(uuid)).single().position)
        assertEquals(2_400_000L, positions.getByIds(listOf(videoRecordId)).single().position)
    }
}
