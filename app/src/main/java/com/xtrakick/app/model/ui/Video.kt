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

internal fun List<Video>.findVod(videoId: String?, vodId: String? = null, videoUuid: String? = null): Video? {
    val id = videoId?.trim()?.takeIf { it.isNotEmpty() }
    val ingestion = vodId?.trim()?.takeIf { it.isNotEmpty() }
    val uuid = videoUuid?.trim()?.takeIf { it.isNotEmpty() }
    return firstOrNull { video ->
        (id != null && (id.equals(video.id, ignoreCase = true) ||
            id.equals(video.uuid, ignoreCase = true) ||
            id.equals(video.slug, ignoreCase = true) ||
            id.equals(video.vodId, ignoreCase = true) ||
            id.equals(video.videoRecordId, ignoreCase = true))) ||
            (ingestion != null && (ingestion.equals(video.vodId, ignoreCase = true) ||
                ingestion.equals(video.id, ignoreCase = true) ||
                ingestion.equals(video.uuid, ignoreCase = true))) ||
            (uuid != null && (uuid.equals(video.uuid, ignoreCase = true) ||
                uuid.equals(video.id, ignoreCase = true)))
    }
}
