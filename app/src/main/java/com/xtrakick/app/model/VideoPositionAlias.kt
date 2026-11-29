package com.xtrakick.app.model

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "video_position_aliases", indices = [Index(value = ["videoId"])])
data class VideoPositionAlias(@PrimaryKey val alias: String, val videoId: String)
