package com.xtrakick.app.ui.settings

import android.content.Context
import android.content.SharedPreferences
import android.database.sqlite.SQLiteDatabase
import android.util.AtomicFile
import android.util.Xml
import com.xtrakick.app.db.AppDatabase
import com.xtrakick.app.di.DatabaseModule
import com.xtrakick.app.util.AppConstants
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import org.xmlpull.v1.XmlPullParser

internal object SettingsBackupRestore {
    private val EXCLUDED_PREF_KEYS = setOf(
        AppConstants.PROXY_PASSWORD,
        AppConstants.USAGE_PING_SEED,
        AppConstants.USAGE_PING_LAST_DAY,
        AppConstants.USAGE_SESSIONS_UNREPORTED,
        AppConstants.USAGE_UNREPORTED_CRASHES,
        AppConstants.USAGE_WATCH_TIME_UNREPORTED_MINUTES,
        AppConstants.USAGE_PLAYBACK_STARTS_UNREPORTED_IVS,
        AppConstants.USAGE_PLAYBACK_STARTS_UNREPORTED_EXO,
        AppConstants.USAGE_PLAYBACK_ERRORS_UNREPORTED,
        AppConstants.USAGE_PLAYBACK_ERRORS_UNREPORTED_IVS,
        AppConstants.USAGE_PLAYBACK_ERRORS_UNREPORTED_EXO,
        AppConstants.USAGE_PLAYBACK_ERROR_BATCH,
        AppConstants.USAGE_RECENT_CRASH_BUILDS,
        AppConstants.LAST_PLAYBACK_ENGINE,
        AppConstants.LAST_PLAYBACK_URL,
        AppConstants.LAST_PLAYBACK_TITLE,
        AppConstants.LAST_PLAYBACK_CHANNEL_NAME,
        AppConstants.LAST_PLAYBACK_CHANNEL_LOGO,
        AppConstants.LAST_PLAYBACK_STARTED_AT_MS,
        AppConstants.ACTIVE_LIVE_CHANNEL_ID,
        AppConstants.ACTIVE_LIVE_CHANNEL_LOGIN,
        AppConstants.ACTIVE_LIVE_UPDATED_MS,
        "pending_install_confirmation",
        "fcm_sync_pending_v1",
        "fcm_last_synced_signature_v1",
    )

    private fun isExcludedPreferenceKey(name: String): Boolean =
        name in EXCLUDED_PREF_KEYS || name.startsWith("pending_update_download_")

    fun writePreferences(values: Map<String, *>, output: OutputStream) {
        val xml = Xml.newSerializer().apply { setOutput(output, "utf-8") }
        xml.startDocument("utf-8", true)
        xml.startTag(null, "map")
        for ((name, value) in values) {
            if (isExcludedPreferenceKey(name)) continue
            val type = when (value) {
                is String -> "string"
                is Set<*> -> "set"
                is Boolean -> "boolean"
                is Int -> "int"
                is Long -> "long"
                is Float -> "float"
                else -> error("Unsupported preference value")
            }
            xml.startTag(null, type).attribute(null, "name", name)
            when (value) {
                is String -> xml.text(value)
                is Set<*> -> value.forEach { xml.startTag(null, "string").text(it as String).endTag(null, "string") }
                else -> xml.attribute(null, "value", value.toString())
            }
            xml.endTag(null, type)
        }
        xml.endTag(null, "map")
        xml.endDocument()
    }

    fun readPreferences(input: InputStream): Map<String, Any> {
        val parser = Xml.newPullParser().apply { setInput(input, "utf-8") }
        parser.nextTag()
        parser.require(XmlPullParser.START_TAG, null, "map")
        val values = linkedMapOf<String, Any>()
        while (parser.nextTag() == XmlPullParser.START_TAG) {
            val type = parser.name
            val name = requireNotNull(parser.getAttributeValue(null, "name"))
            require(name.isNotBlank() && name !in values) { "Invalid preference key" }
            val value = parser.getAttributeValue(null, "value")
            values[name] = when (type) {
                "string" -> parser.nextText()
                "set" -> buildSet {
                    while (parser.nextTag() == XmlPullParser.START_TAG) {
                        parser.require(XmlPullParser.START_TAG, null, "string")
                        add(parser.nextText())
                    }
                    parser.require(XmlPullParser.END_TAG, null, "set")
                }
                else -> {
                    val parsed = when (type) {
                        "boolean" -> requireNotNull(value).toBooleanStrict()
                        "int" -> requireNotNull(value).toInt()
                        "long" -> requireNotNull(value).toLong()
                        "float" -> requireNotNull(value).toFloat().also { require(it.isFinite()) }
                        else -> error("Unsupported preference type")
                    }
                    parser.nextTag()
                    parser.require(XmlPullParser.END_TAG, null, type)
                    parsed
                }
            }
        }
        parser.require(XmlPullParser.END_TAG, null, "map")
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            require(parser.eventType != XmlPullParser.START_TAG) { "Unexpected preference content" }
        }
        return values
    }

    fun validateDatabase(context: Context, file: File, currentVersion: Int) {
        require(file.length() >= 4096) { "Backup database is too small" }
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { sqlite ->
            require(sqlite.version in 9..currentVersion) { "Unsupported backup database version" }
            sqlite.rawQuery("PRAGMA quick_check", null).use { result ->
                require(result.moveToFirst() && result.getString(0) == "ok" && !result.moveToNext()) { "Invalid backup database" }
            }
        }
        // Use the live migrations and Room schema validation on the staged copy.
        val staged = DatabaseModule().buildDatabase(context, file.path)
        try {
            staged.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use { result ->
                check(result.moveToFirst() && result.getInt(0) == 0) { "Cannot checkpoint staged database" }
            }
        } finally {
            staged.close()
        }
    }

    fun replacePreferences(prefs: SharedPreferences, values: Map<String, *>) {
        applyPreferences(prefs, values, filterExcluded = true)
    }

    private fun applyPreferences(prefs: SharedPreferences, values: Map<String, *>, filterExcluded: Boolean) {
        // Keep this install's local anonymous ping seed so restoring a backup never mints
        // a duplicate install or imports another device's seed/secrets/transient runtime keys.
        val localSeed = if (filterExcluded) prefs.getString(AppConstants.USAGE_PING_SEED, null) else null
        val editor = prefs.edit().clear()
        if (!localSeed.isNullOrBlank()) {
            editor.putString(AppConstants.USAGE_PING_SEED, localSeed)
        }
        values.forEach { (name, value) ->
            if (filterExcluded && isExcludedPreferenceKey(name)) return@forEach
            when (value) {
                is String -> editor.putString(name, value)
                is Boolean -> editor.putBoolean(name, value)
                is Int -> editor.putInt(name, value)
                is Long -> editor.putLong(name, value)
                is Float -> editor.putFloat(name, value)
                is Set<*> -> editor.putStringSet(name, value.map { it as String }.toSet())
                else -> error("Unsupported preference value")
            }
        }
        check(editor.commit()) { "Cannot save restored preferences" }
    }

    fun replaceDatabase(target: File, prepared: File) {
        val atomic = AtomicFile(target)
        val output = atomic.startWrite()
        try {
            prepared.inputStream().use { it.copyTo(output) }
            atomic.finishWrite(output)
        } catch (error: Throwable) {
            atomic.failWrite(output)
            throw error
        }
    }

    fun apply(
        context: Context,
        database: AppDatabase,
        prefs: SharedPreferences,
        newPreferences: Map<String, Any>?,
        preparedDatabase: File?,
        onDatabaseClosed: () -> Unit,
    ) {
        if (preparedDatabase != null) validateDatabase(context, preparedDatabase, database.openHelper.readableDatabase.version)
        val oldPreferences = prefs.all
        val safetyDir = File(context.filesDir, "backup-before-restore").apply { check(isDirectory || mkdirs()) }
        File(safetyDir, "preferences.xml").outputStream().use { writePreferences(oldPreferences, it) }
        val target = context.getDatabasePath("database")
        val savedDatabase = File(safetyDir, "database")
        if (preparedDatabase != null) {
            database.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(FULL)").use { result ->
                check(result.moveToFirst() && result.getInt(0) == 0) { "Cannot checkpoint current database" }
            }
            database.close()
            onDatabaseClosed()
            target.copyTo(savedDatabase, overwrite = true)
        }
        try {
            if (preparedDatabase != null) {
                File(target.path + "-shm").delete()
                File(target.path + "-wal").delete()
                replaceDatabase(target, preparedDatabase)
            }
            if (newPreferences != null) replacePreferences(prefs, newPreferences)
        } catch (error: Throwable) {
            try {
                if (preparedDatabase != null) replaceDatabase(target, savedDatabase)
                applyPreferences(prefs, oldPreferences, filterExcluded = false)
            } catch (rollbackError: Throwable) {
                error.addSuppressed(rollbackError)
            }
            throw error
        }
        safetyDir.deleteRecursively()
    }
}
