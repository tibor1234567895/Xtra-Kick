package com.xtrakick.app.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.xtrakick.app.model.VideoPosition
import com.xtrakick.app.model.VideoPositionAlias
import kotlinx.coroutines.flow.Flow

@Dao
interface VideoPositionsDao {

    @Query("SELECT * FROM video_positions UNION ALL SELECT a.alias AS id, v.position, v.uuid, v.updatedAt FROM video_position_aliases a JOIN video_positions v ON v.id = a.videoId")
    fun getAll(): Flow<List<VideoPosition>>

    @Query("SELECT * FROM video_positions WHERE id IN (:ids) OR uuid IN (:ids) OR id IN (SELECT videoId FROM video_position_aliases WHERE alias IN (:ids)) ORDER BY updatedAt DESC")
    fun getByIds(ids: List<String>): List<VideoPosition>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(position: VideoPosition)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertAliases(aliases: List<VideoPositionAlias>)

    @Query("SELECT alias FROM video_position_aliases WHERE videoId IN (:ids)")
    fun getAliases(ids: List<String>): List<String>

    @Query("DELETE FROM video_position_aliases WHERE videoId IN (:ids)")
    fun deleteAliases(ids: List<String>)

    @Query("DELETE FROM video_positions WHERE id IN (:ids) OR uuid IN (:ids)")
    fun deleteByIds(ids: List<String>)

    @Transaction
    fun save(position: VideoPosition, otherIds: List<String> = emptyList()) {
        val ids = (listOfNotNull(position.id, position.uuid) + otherIds).distinct()
        val previous = getByIds(ids)
        val previousIds = previous.map { it.id }
        val aliases = (ids + previousIds + getAliases(previousIds)).distinct()
        val newest = (listOf(position) + previous).maxBy { it.updatedAt }
        val id = (previousIds + position.id).firstOrNull { it.toLongOrNull() != null }
            ?: previous.firstOrNull()?.id ?: position.id
        val uuid = position.uuid ?: previous.firstNotNullOfOrNull { it.uuid }
            ?: position.id.takeIf { it.toLongOrNull() == null }
        deleteAliases(previousIds)
        deleteByIds(previousIds)
        insert(VideoPosition(id, newest.position, uuid, newest.updatedAt))
        insertAliases((aliases + listOfNotNull(uuid)).distinct().map { VideoPositionAlias(it, id) })
    }

    @Query("DELETE FROM video_positions")
    fun deletePositions()

    @Query("DELETE FROM video_position_aliases")
    fun deleteAllAliases()

    @Transaction
    fun deleteAll() {
        deleteAllAliases()
        deletePositions()
    }
}
