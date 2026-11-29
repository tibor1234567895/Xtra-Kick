package com.xtrakick.app.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.xtrakick.app.model.chat.RecentEmote
import kotlinx.coroutines.flow.Flow


@Dao
interface RecentEmotesDao {

    @Query(
        "SELECT * FROM recent_emotes " +
            "ORDER BY CASE WHEN pin_order IS NULL THEN 1 ELSE 0 END ASC, pin_order ASC, used_at DESC"
    )
    fun getAllFlow(): Flow<List<RecentEmote>>

    @Query(
        "SELECT * FROM recent_emotes " +
            "ORDER BY CASE WHEN pin_order IS NULL THEN 1 ELSE 0 END ASC, pin_order ASC, used_at DESC"
    )
    fun getAll(): List<RecentEmote>

    @Query("UPDATE recent_emotes SET used_at = :usedAt WHERE name = :name")
    fun updateUsedAt(name: String, usedAt: Long): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertIgnore(emote: RecentEmote)

    @Query(
        "DELETE FROM recent_emotes WHERE pin_order IS NULL AND name NOT IN (" +
            "SELECT name FROM recent_emotes WHERE pin_order IS NULL ORDER BY used_at DESC LIMIT ${RecentEmote.MAX_SIZE}" +
            ")"
    )
    fun deleteOld()

    @Query("DELETE FROM recent_emotes WHERE name = :name")
    fun deleteByName(name: String)

    @Query("DELETE FROM recent_emotes WHERE pin_order IS NULL")
    fun clearUnpinned()

    @Query("SELECT pin_order FROM recent_emotes WHERE name = :name LIMIT 1")
    fun getPinOrder(name: String): Int?

    @Query("SELECT MAX(pin_order) FROM recent_emotes")
    fun getMaxPinOrder(): Int?

    @Query("SELECT MIN(pin_order) FROM recent_emotes")
    fun getMinPinOrder(): Int?

    @Query("UPDATE recent_emotes SET pin_order = :pinOrder WHERE name = :name")
    fun setPinOrder(name: String, pinOrder: Int?): Int

    @Transaction
    fun ensureMaxSizeAndInsert(emotes: Collection<RecentEmote>) {
        emotes.forEach { emote ->
            if (updateUsedAt(emote.name, emote.usedAt) == 0) {
                insertIgnore(emote)
            }
        }
        deleteOld()
    }

    @Transaction
    fun pinEmote(name: String, usedAt: Long) {
        if (getPinOrder(name) != null) return
        val nextOrder = (getMaxPinOrder() ?: -1) + 1
        if (setPinOrder(name, nextOrder) == 0) {
            insertIgnore(RecentEmote(name = name, usedAt = usedAt, pinOrder = nextOrder))
        }
    }

    @Transaction
    fun unpinEmote(name: String) {
        setPinOrder(name, null)
        deleteOld()
    }

    @Transaction
    fun movePinnedEmoteToFront(name: String) {
        if (getPinOrder(name) == null) return
        val frontOrder = (getMinPinOrder() ?: 0) - 1
        setPinOrder(name, frontOrder)
    }
}
