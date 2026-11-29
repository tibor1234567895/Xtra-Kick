package com.xtrakick.app.model.chat

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "recent_emotes",
    indices = [
        Index(value = ["used_at"]),
    ],
)
class RecentEmote(
    @PrimaryKey
    val name: String,
    @ColumnInfo(name = "used_at")
    val usedAt: Long,
    @ColumnInfo(name = "pin_order")
    val pinOrder: Int? = null,
) {
    val isPinned: Boolean
        get() = pinOrder != null

    companion object {
        const val MAX_SIZE = 50
    }
}
