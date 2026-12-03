package com.xtrakick.app.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.xtrakick.app.model.PendingKickFollow
import kotlinx.coroutines.flow.Flow

@Dao
interface PendingKickFollowDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(action: PendingKickFollow)

    @Query("SELECT * FROM pending_kick_follows WHERE accountId = :accountId AND login = :login")
    suspend fun get(accountId: String, login: String): PendingKickFollow?

    @Query("SELECT * FROM pending_kick_follows WHERE failed = 0")
    suspend fun pending(): List<PendingKickFollow>

    @Query("SELECT * FROM pending_kick_follows WHERE failed = 1")
    fun failures(): Flow<List<PendingKickFollow>>

    @Query("DELETE FROM pending_kick_follows WHERE accountId = :accountId AND login = :login AND revision = :revision")
    suspend fun remove(accountId: String, login: String, revision: String)

    @Query("SELECT EXISTS(SELECT 1 FROM pending_kick_follows WHERE login = :login AND failed = 0)")
    suspend fun hasPending(login: String): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM pending_kick_follows WHERE login = :login AND failed = 0)")
    fun observePending(login: String): Flow<Boolean>
}
