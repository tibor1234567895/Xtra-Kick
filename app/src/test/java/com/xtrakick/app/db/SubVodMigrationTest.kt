package com.xtrakick.app.db

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import com.xtrakick.app.di.DatabaseModule
import com.xtrakick.app.model.ui.SubVodUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@Config(application = Application::class)
@RunWith(RobolectricTestRunner::class)
class SubVodMigrationTest {

    @Test
    fun migrationFrom42PreservesExistingData() = verifyMigration(42)

    @Test
    fun migrationFromEarly43PreservesCachedVodAndComputesExpiry() = verifyMigration(43)

    private fun verifyMigration(fromVersion: Int) = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val dbName = "subvod_migration_${fromVersion}_test.db"
        context.deleteDatabase(dbName)

        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()
        val rawDb = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        try {
            val schema42File = java.io.File("schemas/com.xtrakick.app.db.AppDatabase/42.json")
            val schemaJson = org.json.JSONObject(schema42File.readText())
            val entities = schemaJson.getJSONObject("database").getJSONArray("entities")
            for (i in 0 until entities.length()) {
                val entity = entities.getJSONObject(i)
                val tableName = entity.getString("tableName")
                val createSql = entity.getString("createSql").replace("\${TABLE_NAME}", tableName)
                rawDb.execSQL(createSql)
                val indices = entity.optJSONArray("indices")
                if (indices != null) {
                    for (j in 0 until indices.length()) {
                        val indexSql = indices.getJSONObject(j)
                            .getString("createSql")
                            .replace("\${TABLE_NAME}", tableName)
                        rawDb.execSQL(indexSql)
                    }
                }
            }
            rawDb.execSQL("INSERT INTO `recent_search` (`query`, `type`, `lastSearched`) VALUES ('asmongold', 'channel', 1700000000)")
            if (fromVersion == 43) {
                rawDb.execSQL("CREATE TABLE sub_vod_urls (videoId TEXT NOT NULL PRIMARY KEY, url TEXT NOT NULL, expiresAt INTEGER NOT NULL, expiresInSec INTEGER NOT NULL, fetchedAtMs INTEGER NOT NULL, source TEXT NOT NULL)")
                rawDb.execSQL("CREATE INDEX index_sub_vod_urls_expiresAt ON sub_vod_urls(expiresAt)")
                rawDb.execSQL("INSERT INTO sub_vod_urls VALUES ('old', 'https://example.org', 1700003600, 3600, 1700000000000, 'webhook')")
            }
            rawDb.version = fromVersion
        } finally {
            rawDb.close()
        }

        val migrated = DatabaseModule().buildDatabase(context, dbName)
        try {
            val searches = withContext(Dispatchers.IO) { migrated.recentSearchDao().getAll("channel") }
            assertEquals(1, searches.size)
            assertEquals("asmongold", searches.first().query)
            if (fromVersion == 43) {
                assertEquals(1700003600000L, migrated.subVodUrls().get("old")?.localExpiresAtMs)
            }

            val freshRow = SubVodUrl(
                videoId = "01a28036-1e00-7d63-b709-3c65282234b0",
                url = "https://stream.kick.com/3c81249a5ce0/ivs/v1/196233775518/gF7htJHIPzP0/2026/12/16/18/55/KGJIfPLtnSnW/media/hls/master.m3u8",
                expiresAt = 1800039360L,
                expiresInSec = 3600L,
                fetchedAtMs = 1700000000000L,
                localExpiresAtMs = 1700003600000L,
                source = "webhook",
            )
            val staleRow = freshRow.copy(
                videoId = "01a25227-be10-77b1-a91e-d0c117fd516a",
                localExpiresAtMs = 1699990000000L,
            )
            migrated.subVodUrls().upsert(freshRow)
            migrated.subVodUrls().upsert(staleRow)
            migrated.subVodUrls().deleteExpired(1700000000000L)

            val loaded = migrated.subVodUrls().get(freshRow.videoId)
            assertNotNull(loaded)
            assertEquals(freshRow.url, loaded?.url)
            assertNull(migrated.subVodUrls().get(staleRow.videoId))
        } finally {
            migrated.close()
            context.deleteDatabase(dbName)
        }
    }
}
