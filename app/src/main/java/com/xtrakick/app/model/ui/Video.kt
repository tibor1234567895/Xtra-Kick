package com.xtrakick.app.model.ui

import android.os.Parcelable
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.KickApiHelper
import kotlinx.parcelize.Parcelize
import kotlinx.serialization.Serializable

@Parcelize
@Serializable
class Video(
    val id: String? = null,
    val source: String? = AppConstants.KICK,
    val url: String? = null,
    val channelId: String? = null,
    val channelLogin: String? = null,
    val channelName: String? = null,
    val title: String? = null,
    val uploadDate: String? = null,
    val thumbnailUrl: String? = null,
    val viewCount: Int? = null,
    val type: String? = null,
    val duration: String? = null,

    var gameId: String? = null,
    var gameSlug: String? = null,
    var gameName: String? = null,
    var profileImageUrl: String? = null,
    val animatedPreviewURL: String? = null,
    val uuid: String? = null,
    val slug: String? = null,
    val vodId: String? = null,
    val isLive: Boolean = false,
    val videoRecordId: String? = null,
    val startedAt: String? = null,
) : Parcelable {

    val thumbnail: String?
        get() = KickApiHelper.getTemplateUrl(thumbnailUrl, "video")
    val channelLogo: String?
        get() = KickApiHelper.getTemplateUrl(profileImageUrl, "profileimage")
            ?: KickApiHelper.getDefaultProfilePicture(channelId, channelLogin ?: channelName)
}
