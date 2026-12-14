package com.xtrakick.app.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.xtrakick.app.model.ShownNotification

@Dao
interface ShownNotificationsDao {

    @Query("SELECT * FROM shown_notifications")
    fun getAll(): List<ShownNotification>

    @Query("SELECT MAX(startedAt) FROM shown_notifications WHERE channelId COLLATE NOCASE IN (:keys)")
    fun newest(keys: List<String>): Long?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertMissing(items: List<ShownNotification>)

    @Query("UPDATE shown_notifications SET startedAt = :time WHERE channelId = :key AND startedAt < :time")
    fun advance(key: String, time: Long)

    @Transaction
    fun insertList(items: List<ShownNotification>) {
        insertMissing(items)
        items.forEach { advance(it.channelId, it.startedAt) }
    }

    @Query("DELETE FROM shown_notifications")
    fun deleteAll()

    @Query("DELETE FROM shown_notifications WHERE startedAt < :cutoff")
    fun prune(cutoff: Long)
}
