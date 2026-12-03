package com.xtrakick.app.db

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import com.xtrakick.app.model.ui.LocalFollowChannel
import kotlinx.coroutines.flow.Flow

@Dao
interface LocalFollowsChannelDao {

    @Query("SELECT EXISTS(SELECT 1 FROM local_follows WHERE LOWER(userLogin) = :login)")
    fun observeFollowing(login: String): Flow<Boolean>

    @Query("SELECT * FROM local_follows")
    fun getAll(): List<LocalFollowChannel>

    @Query(
        """
        SELECT * FROM local_follows
        WHERE (:userId IS NOT NULL AND userId = :userId)
            OR (:userLogin IS NOT NULL AND userLogin = :userLogin)
        """
    )
    fun getByUserIdOrLogin(userId: String?, userLogin: String?): List<LocalFollowChannel>

    @Insert
    fun insert(video: LocalFollowChannel): Long

    @Query("DELETE FROM local_follows")
    fun deleteAll()

    @Delete
    fun delete(video: LocalFollowChannel)

    @Update
    fun update(video: LocalFollowChannel)

    @Update
    fun updateAll(items: List<LocalFollowChannel>)
}
