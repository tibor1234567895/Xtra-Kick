package com.xtrakick.app.model.ui

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "sub_vod_urls",
    indices = [Index(value = ["localExpiresAtMs"])],
)
data class SubVodUrl(
    @PrimaryKey val videoId: String,
    val url: String,
    val expiresAt: Long,
    val expiresInSec: Long,
    val fetchedAtMs: Long,
    val localExpiresAtMs: Long,
    val source: String,
)
