package com.xtrakick.app.ui.settings

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import com.xtrakick.app.di.DatabaseModule
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.IncognitoMode
import com.xtrakick.app.util.prefs
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@Config(application = Application::class)
@RunWith(RobolectricTestRunner::class)
class SettingsBackupRestoreTest {
    private val context = RuntimeEnvironment.getApplication()
    private val database = DatabaseModule().buildDatabase(context, "database")

    @After fun cleanup() { database.close() }

    @Test
    fun backupCannotTransferOrOverrideLocalPause() {
        val prefs = context.prefs()
        IncognitoMode.storage(context).edit().putLong(IncognitoMode.KEY, IncognitoMode.MANUAL).apply()
        prefs.edit().putString("old", "value").apply()
        val output = ByteArrayOutputStream()
        SettingsBackupRestore.writePreferences(prefs.all, output)
        assertFalse(output.toString("UTF-8").contains(IncognitoMode.KEY))
        SettingsBackupRestore.replacePreferences(prefs, mapOf(IncognitoMode.KEY to "invalid"))
        assertEquals(IncognitoMode.MANUAL, IncognitoMode.storage(context).getLong(IncognitoMode.KEY, 0L))
        assertFalse(prefs.contains("old"))
    }

    private fun stagedDatabase(marker: String): File {
        val file = File.createTempFile("restore-test", ".db", context.cacheDir)
        val staged = DatabaseModule().buildDatabase(context, file.path)
        try {
            staged.openHelper.writableDatabase.execSQL("CREATE TABLE marker (value TEXT)")
            staged.openHelper.writableDatabase.execSQL("INSERT INTO marker VALUES (?)", arrayOf(marker))
        } finally { staged.close() }
        return file
    }

    @Test fun malformedDatabaseCannotChangePreferencesOrCloseTheLiveDatabase() {
        context.prefs().edit().putString("sentinel", "old").commit()
        val bad = File.createTempFile("bad-restore", ".db", context.cacheDir).apply { writeBytes(ByteArray(8192) { 65 }) }
        var closed = false
        assertThrows(Exception::class.java) {
            SettingsBackupRestore.apply(context, database, context.prefs(), mapOf("sentinel" to "new"), bad) { closed = true }
        }
        assertFalse(closed)
        assertEquals("old", context.prefs().getString("sentinel", null))
        assertTrue(database.isOpen)
    }

    @Test fun validSqliteWithoutTheRoomSchemaIsRejected() {
        val currentVersion = database.openHelper.readableDatabase.version
        val file = File.createTempFile("wrong-schema", ".db", context.cacheDir)
        SQLiteDatabase.openOrCreateDatabase(file, null).use {
            it.execSQL("CREATE TABLE wrong_table (id INTEGER)")
            it.version = currentVersion
        }
        assertThrows(Exception::class.java) { SettingsBackupRestore.validateDatabase(context, file, currentVersion) }
    }

    @Test fun newerBackupIsRejectedBeforeReplacement() {
        val currentVersion = database.openHelper.readableDatabase.version
        val file = stagedDatabase("future")
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { it.version = currentVersion + 1 }
        assertThrows(IllegalArgumentException::class.java) { SettingsBackupRestore.validateDatabase(context, file, currentVersion) }
    }

    @Test fun stagedBackupUsesTheLiveMigrationsAndKeepsItsData() {
        val currentVersion = database.openHelper.readableDatabase.version
        val file = stagedDatabase("kept")
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("DROP TABLE muted_chat_users")
            it.execSQL("DELETE FROM room_master_table")
            it.version = 35
        }
        SettingsBackupRestore.validateDatabase(context, file, currentVersion)
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use {
            assertEquals(currentVersion, it.version)
            it.rawQuery("SELECT value FROM marker", null).use { row ->
                assertTrue(row.moveToFirst())
                assertEquals("kept", row.getString(0))
            }
        }
    }

    @Test fun failedPreferenceApplicationRollsBackTheDatabaseAndPreferences() {
        database.openHelper.writableDatabase.execSQL("CREATE TABLE marker (value TEXT)")
        database.openHelper.writableDatabase.execSQL("INSERT INTO marker VALUES ('old')")
        context.prefs().edit().putString("sentinel", "old").commit()
        val staged = stagedDatabase("new")
        var closed = false
        assertThrows(IllegalStateException::class.java) {
            SettingsBackupRestore.apply(context, database, context.prefs(), mapOf("bad" to Any()), staged) { closed = true }
        }
        assertTrue(closed)
        assertEquals("old", context.prefs().getString("sentinel", null))
        SQLiteDatabase.openDatabase(context.getDatabasePath("database").path, null, SQLiteDatabase.OPEN_READONLY).use {
            it.rawQuery("SELECT value FROM marker", null).use { row ->
                assertTrue(row.moveToFirst())
                assertEquals("old", row.getString(0))
            }
        }
    }

    @Test fun preferenceXmlIsFullyParsedBeforeApplication() {
        val values = SettingsBackupRestore.readPreferences("""
            <map><string name="text">hello</string><boolean name="flag" value="true"/><int name="count" value="3"/>
            <long name="time" value="4"/><float name="speed" value="1.5"/><set name="tags"><string>a</string><string>b</string></set></map>
        """.trimIndent().byteInputStream())
        assertEquals(setOf("a", "b"), values["tags"])
        assertEquals(true, values["flag"])
        assertEquals(3, values["count"])
        assertEquals(4L, values["time"])
        SettingsBackupRestore.replacePreferences(context.prefs(), values)
        assertEquals("hello", context.prefs().getString("text", null))
        for (xml in listOf("<maple/>", "<map><boolean name='flag' value='nonsense'/></map>", "<map><string name='x'>unfinished")) {
            assertThrows(Exception::class.java) { SettingsBackupRestore.readPreferences(xml.byteInputStream()) }
            assertEquals("hello", context.prefs().getString("text", null))
        }
    }

    @Test fun exportOmitsTheLegacyProxyPasswordBeforeMigration() {
        val prefs = context.prefs()
        prefs.edit().putString(AppConstants.PROXY_PASSWORD, "old-proxy-password")
            .putString("name", "<&>\" name").putStringSet("tags", setOf("a", "b"))
            .putBoolean("flag", true).putInt("count", 4).putLong("time", 5L).putFloat("speed", 1.5f).commit()
        val output = ByteArrayOutputStream()
        SettingsBackupRestore.writePreferences(prefs.all, output)

        assertFalse(output.toString(Charsets.UTF_8.name()).contains("old-proxy-password"))
        assertEquals(prefs.all - AppConstants.PROXY_PASSWORD,
            SettingsBackupRestore.readPreferences(output.toByteArray().inputStream()))
        assertEquals("old-proxy-password", prefs.getString(AppConstants.PROXY_PASSWORD, null))
    }

    @Test fun failedAtomicCopyPreservesTheOriginalFile() {
        val target = File(context.cacheDir, "atomic-original").apply { writeText("original") }
        assertThrows(Exception::class.java) { SettingsBackupRestore.replaceDatabase(target, File(context.cacheDir, "does-not-exist")) }
        assertEquals("original", target.readText())
    }

    @Test fun backupExcludesDeviceBoundKeysPreservesLocalSeedAndCleansSafetyDir() {
        val prefs = context.prefs()
        prefs.edit().clear()
            .putString(AppConstants.USAGE_PING_SEED, "local-seed")
            .putInt(AppConstants.USAGE_SESSIONS_UNREPORTED, 7)
            .putString("pending_install_confirmation", "42|intent:#Intent;end")
            .putString(AppConstants.ACTIVE_LIVE_CHANNEL_LOGIN, "streamer")
            .putString("theme_choice", "dark")
            .commit()

        val exported = ByteArrayOutputStream()
        SettingsBackupRestore.writePreferences(prefs.all, exported)
        assertEquals(mapOf("theme_choice" to "dark"), SettingsBackupRestore.readPreferences(exported.toByteArray().inputStream()))

        SettingsBackupRestore.apply(
            context, database, prefs,
            mapOf(
                AppConstants.PROXY_PASSWORD to "bad",
                AppConstants.USAGE_PING_SEED to "foreign",
                "pending_install_confirmation" to "99|intent:#Intent;end",
                AppConstants.ACTIVE_LIVE_CHANNEL_LOGIN to "other",
                "theme_choice" to "amoled",
            ),
            stagedDatabase("restored"),
        ) {}
        assertNull(prefs.getString(AppConstants.PROXY_PASSWORD, null))
        assertEquals("local-seed", prefs.getString(AppConstants.USAGE_PING_SEED, null))
        assertNull(prefs.getString("pending_install_confirmation", null))
        assertNull(prefs.getString(AppConstants.ACTIVE_LIVE_CHANNEL_LOGIN, null))
        assertEquals("amoled", prefs.getString("theme_choice", null))
        assertFalse(File(context.filesDir, "backup-before-restore").exists())
    }
}
