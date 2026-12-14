package com.xtrakick.app.model.chat

class Reply(
    val threadParentId: String? = null,
    val userLogin: String? = null,
    val userName: String? = null,
    val message: String? = null,
    val emotes: List<ChatEmote>? = null,
    val userId: String? = null,
)
