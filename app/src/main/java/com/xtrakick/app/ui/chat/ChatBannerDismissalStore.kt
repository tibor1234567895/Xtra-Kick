package com.xtrakick.app.ui.chat

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.xtrakick.app.model.chat.PinnedGift
import com.xtrakick.app.model.chat.Poll
import com.xtrakick.app.model.chat.Prediction
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.prefs
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Persists user-dismissed and auto-hidden poll, prediction, and pinned message IDs
 * across stream reopens, minimize/resume refreshes, and app restarts.
 */
internal class ChatBannerDismissalStore(context: Context) {
    private val appPrefs = context.prefs()
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private data class StoredRecord(val level: Int, val originId: String)

    fun markPollDismissed(poll: Poll?, channelScope: String? = null) {
        markRecord(KEY_POLLS, poll?.id, poll?.title, LEVEL_DISMISSED, channelScope)
    }

    fun isPollDismissed(poll: Poll, channelScope: String? = null): Boolean {
        return lookupLevel(KEY_POLLS, poll.id, poll.title, channelScope) != null
    }

    fun clearSupersededPollTitle(poll: Poll?, channelScope: String? = null) {
        clearSupersededTitle(KEY_POLLS, poll?.id, poll?.title, channelScope)
    }

    fun markPredictionHidden(prediction: Prediction?, level: Int, channelScope: String? = null) {
        markRecord(KEY_PREDICTIONS, prediction?.id, prediction?.title, level, channelScope)
    }

    fun isPredictionHidden(prediction: Prediction, channelScope: String? = null): Boolean {
        val level = lookupLevel(KEY_PREDICTIONS, prediction.id, prediction.title, channelScope) ?: return false
        return when (level) {
            LEVEL_DISMISSED, LEVEL_TERMINAL -> true
            LEVEL_LOCKED -> prediction.isLocked() || prediction.isActive()
            else -> false
        }
    }

    fun wasLockedAutoHiddenOnly(prediction: Prediction, channelScope: String? = null): Boolean {
        return lookupLevel(KEY_PREDICTIONS, prediction.id, prediction.title, channelScope) == LEVEL_LOCKED
    }

    fun clearSupersededPredictionTitle(prediction: Prediction?, channelScope: String? = null) {
        clearSupersededTitle(KEY_PREDICTIONS, prediction?.id, prediction?.title, channelScope)
    }

    fun markPinnedGiftDismissed(pinnedGift: PinnedGift?, channelScope: String? = null) {
        if (!appPrefs.getBoolean(AppConstants.CHAT_REMEMBER_DISMISSED_PINS, false)) return
        val id = pinnedGiftLookupId(pinnedGift) ?: return
        markRecord(
            KEY_PINNED_GIFTS,
            id,
            null,
            LEVEL_DISMISSED,
            channelScope,
            scopeIdByChannel = true,
        )
    }

    fun isPinnedGiftDismissed(pinnedGift: PinnedGift, channelScope: String? = null): Boolean {
        if (!appPrefs.getBoolean(AppConstants.CHAT_REMEMBER_DISMISSED_PINS, false)) return false
        val id = pinnedGiftLookupId(pinnedGift) ?: return false
        return lookupLevel(
            KEY_PINNED_GIFTS,
            id,
            null,
            channelScope,
            scopeIdByChannel = true,
        ) != null
    }

    fun clearPinnedGiftDismissed(pinnedGift: PinnedGift?, channelScope: String? = null) {
        val id = pinnedGiftLookupId(pinnedGift) ?: return
        val key = idRecordKey(id, channelScope, scopeByChannel = true)
        synchronized(lock) {
            val entries = LinkedHashMap(readRecords(KEY_PINNED_GIFTS))
            if (entries.remove(key) != null) {
                writeRecords(KEY_PINNED_GIFTS, entries)
            }
        }
    }

    private fun pinnedGiftLookupId(pinnedGift: PinnedGift?): String? {
        val rawId = pinnedGift?.id?.trim()?.takeIf { it.isNotBlank() } ?: return null
        return rawId.takeUnless { it.startsWith("kick-pinned:") }
    }

    fun clear() {
        synchronized(lock) {
            rawCache.clear()
            prefs.edit { clear() }
        }
    }

    private fun markRecord(
        prefsKey: String,
        id: String?,
        title: String?,
        level: Int,
        channelScope: String?,
        scopeIdByChannel: Boolean = false,
    ) {
        val normalizedId = id?.trim()?.takeIf { it.isNotBlank() }
        val titleKey = scopedTitleKey(title, channelScope)
        val idKey = normalizedId?.let { idRecordKey(it, channelScope, scopeIdByChannel) }
        if (idKey == null && titleKey == null) return
        val originId = normalizedId.orEmpty()
        synchronized(lock) {
            val entries = LinkedHashMap(readRecords(prefsKey))
            if (titleKey != null) {
                val previous = entries[titleKey]
                val nextLevel = if (previous != null && previous.originId == originId) {
                    maxOf(previous.level, level)
                } else {
                    level
                }
                entries.remove(titleKey)
                entries[titleKey] = StoredRecord(level = nextLevel, originId = originId)
            }
            if (idKey != null) {
                val nextLevel = maxOf(entries[idKey]?.level ?: 0, level)
                entries.remove(idKey)
                entries[idKey] = StoredRecord(level = nextLevel, originId = normalizedId)
            }
            trimToMaxEntries(entries)
            writeRecords(prefsKey, entries)
        }
    }

    private fun lookupLevel(
        prefsKey: String,
        id: String?,
        title: String?,
        channelScope: String?,
        scopeIdByChannel: Boolean = false,
    ): Int? {
        val normalizedId = id?.trim()?.takeIf { it.isNotBlank() }
        val titleKey = scopedTitleKey(title, channelScope)
        if (normalizedId == null && titleKey == null) return null
        synchronized(lock) {
            val entries = readRecords(prefsKey)
            if (normalizedId != null) {
                entries[idRecordKey(normalizedId, channelScope, scopeIdByChannel)]?.let { return it.level }
                // Only honor a title match for an ID-carrying entity if that title was dismissed without an ID.
                return titleKey?.let { entries[it] }?.takeIf { it.originId.isEmpty() }?.level
            }
            return titleKey?.let { entries[it] }?.level
        }
    }

    private fun clearSupersededTitle(
        prefsKey: String,
        id: String?,
        title: String?,
        channelScope: String?,
    ) {
        val normalizedId = id?.trim()?.takeIf { it.isNotBlank() } ?: return
        val titleKey = scopedTitleKey(title, channelScope) ?: return
        synchronized(lock) {
            val existing = readRecords(prefsKey)[titleKey] ?: return
            if (existing.originId.isNotEmpty() && existing.originId != normalizedId) {
                val entries = LinkedHashMap(readRecords(prefsKey))
                entries.remove(titleKey)
                writeRecords(prefsKey, entries)
            }
        }
    }

    private fun trimToMaxEntries(entries: LinkedHashMap<String, StoredRecord>) {
        while (entries.size > MAX_ENTRIES) {
            val oldest = entries.keys.firstOrNull() ?: break
            entries.remove(oldest)
        }
    }

    private fun readRecords(prefsKey: String): LinkedHashMap<String, StoredRecord> {
        val raw = prefs.getString(prefsKey, null) ?: return LinkedHashMap()
        rawCache[prefsKey]?.takeIf { it.first == raw }?.let { return it.second }
        val result = LinkedHashMap<String, StoredRecord>()
        val _ = runCatching {
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i)
                if (obj != null) {
                    val key = obj.optString(FIELD_KEY).takeIf { it.isNotBlank() }
                    val level = obj.optInt(FIELD_LEVEL, LEVEL_DISMISSED)
                    val originId = obj.optString(FIELD_ORIGIN_ID, "")
                    if (key != null && level > 0) {
                        result[key] = StoredRecord(level = level, originId = originId)
                    }
                } else {
                    val legacyKey = array.optString(i).takeIf { it.isNotBlank() }
                    if (legacyKey != null) {
                        result[legacyKey] = StoredRecord(level = LEVEL_DISMISSED, originId = "")
                    }
                }
            }
        }
        rawCache[prefsKey] = raw to result
        return result
    }

    private fun writeRecords(prefsKey: String, entries: LinkedHashMap<String, StoredRecord>) {
        val array = JSONArray()
        entries.forEach { (key, record) ->
            array.put(
                JSONObject()
                    .put(FIELD_KEY, key)
                    .put(FIELD_LEVEL, record.level)
                    .put(FIELD_ORIGIN_ID, record.originId)
            )
        }
        val encoded = array.toString()
        rawCache[prefsKey] = encoded to entries
        prefs.edit { putString(prefsKey, encoded) }
    }

    private fun idRecordKey(normalizedId: String, channelScope: String?, scopeByChannel: Boolean): String {
        val scope = channelScope?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }
        return if (scopeByChannel && scope != null) {
            "ch:$scope:id:$normalizedId"
        } else {
            "id:$normalizedId"
        }
    }

    private fun scopedTitleKey(title: String?, channelScope: String?): String? {
        val normalizedTitle = title?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val scope = channelScope?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return "ch:$scope:title:${normalizedTitle.lowercase(Locale.ROOT)}"
    }

    companion object {
        private const val PREFS_NAME = "chat_banner_dismissals"
        private const val KEY_POLLS = "dismissed_polls"
        private const val KEY_PREDICTIONS = "hidden_predictions"
        private const val KEY_PINNED_GIFTS = "dismissed_pinned_gifts"
        private const val FIELD_KEY = "k"
        private const val FIELD_LEVEL = "l"
        private const val FIELD_ORIGIN_ID = "oid"
        private const val MAX_ENTRIES = 100
        private val lock = Any()
        private val rawCache = HashMap<String, Pair<String, LinkedHashMap<String, StoredRecord>>>(3)

        const val LEVEL_LOCKED = 1
        const val LEVEL_TERMINAL = 2
        const val LEVEL_DISMISSED = 3
    }
}
