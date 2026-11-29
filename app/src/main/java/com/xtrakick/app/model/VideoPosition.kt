package com.xtrakick.app.model

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "video_positions", indices = [Index(value = ["uuid"])])
data class VideoPosition(
    @PrimaryKey
    val id: String,
    val position: Long,
    val uuid: String? = null,
    val updatedAt: Long = System.currentTimeMillis(),
) {
    companion object {
        fun index(positions: List<VideoPosition>): Map<String, VideoPosition> = buildMap {
            positions.forEach { position ->
                listOfNotNull(position.id, position.uuid).forEach { id ->
                    if ((get(id)?.updatedAt ?: Long.MIN_VALUE) <= position.updatedAt) put(id, position)
                }
            }
        }

        fun findPosition(index: Map<String, VideoPosition>, id: String?, uuid: String? = null, videoRecordId: String? = null): Long? =
            listOfNotNull(index[id], index[uuid], index[videoRecordId]).maxByOrNull { it.updatedAt }?.position
    }
}
