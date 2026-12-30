package com.xtrakick.app.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.xtrakick.app.model.ui.SubVodUrl

@Dao
interface SubVodUrlDao {
    @Query("SELECT * FROM sub_vod_urls WHERE videoId = :videoId LIMIT 1")
    suspend fun get(videoId: String): SubVodUrl?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: SubVodUrl)

    @Query("DELETE FROM sub_vod_urls WHERE videoId = :videoId")
    suspend fun deleteById(videoId: String)

    @Query("DELETE FROM sub_vod_urls WHERE localExpiresAtMs < :nowMs")
    suspend fun deleteExpired(nowMs: Long)
}
