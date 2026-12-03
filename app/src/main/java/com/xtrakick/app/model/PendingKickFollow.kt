package com.xtrakick.app.model

import androidx.room.Entity

@Entity(tableName = "pending_kick_follows", primaryKeys = ["accountId", "login"])
data class PendingKickFollow(
    val accountId: String,
    val login: String,
    val channelId: String,
    val name: String?,
    val logo: String?,
    val following: Boolean,
    val previousSourceMask: Int,
    val revision: String,
    val attempts: Int = 0,
    val failed: Boolean = false,
)
