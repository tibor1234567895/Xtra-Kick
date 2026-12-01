package com.xtrakick.app.model.kick

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNames

@Serializable
class KickLivestreamsResponse(
    @SerialName("current_page")
    val currentPage: Int? = null,
    @SerialName("next_page_url")
    val nextPageUrl: String? = null,
    val data: List<KickLivestream> = emptyList(),
)

@Serializable
@OptIn(ExperimentalSerializationApi::class)
class KickLivestream(
    val id: Long? = null,
    @SerialName("channel_id")
    val channelId: Long? = null,
    @JsonNames("language_code")
    val language: String? = null,
    @SerialName("is_mature")
    val isMature: Boolean? = null,
    @SerialName("created_at")
    val createdAt: String? = null,
    @SerialName("session_title")
    val title: String? = null,
    @SerialName("viewer_count")
    val viewerCount: Int? = null,
    val thumbnail: KickThumbnail? = null,
    @JsonNames("custom_tags")
    val tags: List<String>? = null,
    val channel: KickChannelSummary? = null,
    val categories: List<KickCategory>? = null,
)

@Serializable
class KickSubcategoriesResponse(
    @SerialName("current_page")
    val currentPage: Int? = null,
    @SerialName("next_page_url")
    val nextPageUrl: String? = null,
    val data: List<KickSubcategory> = emptyList(),
)

@Serializable
class KickSubcategory(
    val id: Long? = null,
    @SerialName("category_id")
    val categoryId: Long? = null,
    val name: String? = null,
    val slug: String? = null,
    val viewers: Int? = null,
    val banner: KickBanner? = null,
    val tags: List<String>? = null,
)

@Serializable
class KickChannelResponse(
    val id: Long? = null,
    @SerialName("user_id")
    val userId: Long? = null,
    val slug: String? = null,
    @SerialName("playback_url")
    val playbackUrl: String? = null,
    @SerialName("followers_count")
    val followersCount: Int? = null,
    @SerialName("banner_image")
    val bannerImage: KickBanner? = null,
    @SerialName("recent_categories")
    val recentCategories: List<KickSubcategory>? = null,
    @SerialName("subscriber_badges")
    val subscriberBadges: List<KickChannelBadge>? = null,
    @SerialName("founder_badges")
    val founderBadges: List<KickChannelBadge>? = null,
    val badges: List<KickChannelBadge>? = null,
    @SerialName("offline_banner_image")
    val offlineBannerImage: KickBanner? = null,
    val chatroom: KickChatroom? = null,
    val livestream: KickChannelLivestream? = null,
    @SerialName("previous_livestreams")
    val previousLivestreams: List<KickChannelLivestream>? = null,
    val user: KickUser? = null,
) {
    /** Channel page backdrop: the banner, falling back to the offline banner image. */
    val bannerUrl: String?
        get() = bannerImage?.url?.takeIf { it.isNotBlank() }
            ?: offlineBannerImage?.src?.takeIf { it.isNotBlank() }
}

@Serializable
class KickChannelSummary(
    val id: Long? = null,
    val slug: String? = null,
    @SerialName("playback_url")
    val playbackUrl: String? = null,
    val user: KickUser? = null,
)

@Serializable
@OptIn(ExperimentalSerializationApi::class)
class KickChannelLivestream(
    val id: Long? = null,
    @SerialName("created_at")
    val createdAt: String? = null,
    @SerialName("session_title")
    val title: String? = null,
    @SerialName("viewer_count")
    val viewerCount: Int? = null,
    @SerialName("playback_url")
    val playbackUrl: String? = null,
    @SerialName("vod_id")
    val vodId: String? = null,
    val thumbnail: KickThumbnail? = null,
    var category: KickCategory? = null,
    val categories: List<KickCategory>? = null,
    @JsonNames("custom_tags")
    val tags: List<String>? = null,
    @JsonNames("language_code")
    val language: String? = null,
    @SerialName("is_mature")
    val isMature: Boolean? = null,
) {
    init {
        if (category == null) {
            category = categories?.firstOrNull()
        }
    }
}

@Serializable
class KickCategory(
    val id: Long? = null,
    val name: String? = null,
    val slug: String? = null,
    val tags: List<String>? = null,
)

@Serializable
class KickThumbnail(
    val src: String? = null,
    @SerialName("url")
    val url: String? = null,
    val srcset: String? = null,
    val responsive: String? = null,
) {
    val imageUrl: String?
        get() {
            val candidates = buildList {
                listOf(url, src).forEach { value ->
                    value?.trim()?.takeIf { it.isNotBlank() }?.let(::add)
                }
                addAll(extractImageSetUrls(srcset))
                addAll(extractImageSetUrls(responsive))
            }
            return candidates.firstOrNull { !it.contains("://stream.kick.com/", ignoreCase = true) }
                ?: candidates.firstOrNull()
        }

    private fun extractImageSetUrls(value: String?): List<String> {
        return value
            ?.split(',')
            ?.asSequence()
            ?.map { candidate -> candidate.trim().substringBefore(' ').trim() }
            ?.filter { candidate -> candidate.isNotBlank() }
            ?.toList()
            .orEmpty()
    }
}

@Serializable
class KickChannelLink(
    val title: String? = null,
    val description: String? = null,
    val link: String? = null,
    val image: KickThumbnail? = null,
    val order: Int = 0,
)

@Serializable
class KickBanner(
    val url: String? = null,
    val src: String? = null,
    val srcset: String? = null,
) {
    val imageUrl: String?
        get() = listOf(url, src)
            .mapNotNull { it?.trim()?.takeIf { value -> value.isNotBlank() } }
            .firstOrNull()
}

@Serializable
class KickWebsiteSearchResponse(
    val channels: List<KickSearchChannel> = emptyList(),
    val categories: List<KickSubcategory> = emptyList(),
    val livestreams: KickWebsiteSearchLivestreams = KickWebsiteSearchLivestreams(),
)

@Serializable
class KickWebsiteSearchLivestreams(
    val tags: List<KickLivestream> = emptyList(),
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
class KickSearchChannel(
    val id: Long? = null,
    @SerialName("user_id")
    val userId: Long? = null,
    val slug: String? = null,
    @SerialName("playback_url")
    val playbackUrl: String? = null,
    @SerialName("followers_count")
    val followersCount: Int? = null,
    @JsonNames("is_live", "isLive")
    @SerialName("is_live")
    val isLive: Boolean? = null,
    val user: KickUser? = null,
)

@Serializable
class KickChatroom(
    val id: Long? = null,
    @SerialName("created_at")
    val createdAt: String? = null,
    val badges: List<KickChannelBadge>? = null,
    @SerialName("subscriber_badges")
    val subscriberBadges: List<KickChannelBadge>? = null,
    @SerialName("founder_badges")
    val founderBadges: List<KickChannelBadge>? = null,
)

@Serializable
class KickChannelBadge(
    val type: String? = null,
    @SerialName("badge_type")
    val badgeType: String? = null,
    val text: String? = null,
    val name: String? = null,
    val slug: String? = null,
    val count: Int? = null,
    val months: Int? = null,
    val level: Int? = null,
    val tier: Int? = null,
    val version: Int? = null,
    @SerialName("badge_image")
    val badgeImage: JsonElement? = null,
    @SerialName("badge_image_url")
    val badgeImageUrl: String? = null,
    val image: JsonElement? = null,
    @SerialName("image_url")
    val imageUrl: String? = null,
    val icon: JsonElement? = null,
    @SerialName("icon_url")
    val iconUrl: String? = null,
    val url: String? = null,
    val src: String? = null,
)

@Serializable
class KickUser(
    val id: Long? = null,
    val username: String? = null,
    val bio: String? = null,
    @SerialName("created_at")
    val createdAt: String? = null,
    val instagram: String? = null,
    val twitter: String? = null,
    val youtube: String? = null,
    val discord: String? = null,
    val tiktok: String? = null,
    val facebook: String? = null,
    val club: String? = null,
    @SerialName("profilepic")
    val profilePic: String? = null,
    @SerialName("profile_pic")
    val profilePicV2: String? = null,
    @SerialName("profile_picture")
    val profilePicture: String? = null,
    @SerialName("profilePic")
    val profilePicCamelCase: String? = null,
) {
    val profileImage: String?
        get() = profilePic?.takeIf { it.isNotBlank() }
            ?: profilePicV2?.takeIf { it.isNotBlank() }
            ?: profilePicture?.takeIf { it.isNotBlank() }
            ?: profilePicCamelCase?.takeIf { it.isNotBlank() }
}

@Serializable
class KickMessagesEnvelope(
    val data: KickMessagesData? = null,
)

@Serializable
class KickMessagesData(
    val messages: List<KickMessage> = emptyList(),
    val cursor: String? = null,
)

@Serializable
class KickMessage(
    val id: String? = null,
    @SerialName("chat_id")
    val chatId: Long? = null,
    @SerialName("chatroom_id")
    val chatroomId: Long? = null,
    @SerialName("user_id")
    val userId: Long? = null,
    val content: String? = null,
    val message: String? = null,
    val text: String? = null,
    val body: String? = null,
    val type: String? = null,
    @SerialName("created_at")
    val createdAt: String? = null,
    @SerialName("reply_to")
    val replyTo: JsonElement? = null,
    @SerialName("reply_to_message")
    val replyToMessage: JsonElement? = null,
    @SerialName("reply_to_message_id")
    val replyToMessageId: String? = null,
    @SerialName("parent_message_id")
    val parentMessageId: String? = null,
    @SerialName("thread_parent_id")
    val threadParentId: String? = null,
    @SerialName("thread_id")
    val threadId: String? = null,
    @SerialName("target_message_id")
    val targetMessageId: String? = null,
    @SerialName("message_id")
    val messageId: String? = null,
    @SerialName("target_id")
    val targetId: String? = null,
    @SerialName("deleted_message_id")
    val deletedMessageId: String? = null,
    @SerialName("duration")
    val duration: JsonElement? = null,
    @SerialName("duration_seconds")
    val durationSeconds: Long? = null,
    val metadata: JsonElement? = null,
    val target: JsonElement? = null,
    val user: JsonElement? = null,
    @SerialName("target_user")
    val targetUser: JsonElement? = null,
    @SerialName("banned_by")
    val bannedBy: JsonElement? = null,
    @SerialName("unbanned_by")
    val unbannedBy: JsonElement? = null,
    @SerialName("timed_out_by")
    val timedOutBy: JsonElement? = null,
    @SerialName("deleted_message")
    val deletedMessage: JsonElement? = null,
    val sender: KickMessageSender? = null,
)

@Serializable
class KickMessageSender(
    val id: Long? = null,
    val slug: String? = null,
    val username: String? = null,
    val role: String? = null,
    @SerialName("is_super_admin")
    val isSuperAdmin: Boolean? = null,
    @SerialName("is_verified")
    val isVerified: Boolean? = null,
    val verified: Boolean? = null,
    @SerialName("follower_badges")
    val followerBadges: List<String>? = null,
    @SerialName("is_founder")
    val isFounder: Boolean? = null,
    @SerialName("months_subscribed")
    val monthsSubscribed: Int? = null,
    @SerialName("subscriptions_count")
    val subscriptionsCount: Int? = null,
    @SerialName("quantity_gifted")
    val quantityGifted: Int? = null,
    val identity: KickMessageIdentity? = null,
)

@Serializable
class KickMessageIdentity(
    val color: String? = null,
    val badges: List<KickMessageBadge>? = null,
    @SerialName("badges_v2")
    val badgesV2: List<KickMessageBadge>? = null,
)

@Serializable
class KickMessageBadge(
    val type: String? = null,
    @SerialName("badge_type")
    val badgeType: String? = null,
    val text: String? = null,
    val name: String? = null,
    val slug: String? = null,
    val count: Int? = null,
    val months: Int? = null,
    val level: Int? = null,
    val tier: Int? = null,
    val version: Int? = null,
    val selected: Boolean? = null,
    val metadata: JsonElement? = null,
    val active: Boolean? = null,
    @SerialName("badge_image")
    val badgeImage: JsonElement? = null,
    @SerialName("badge_image_url")
    val badgeImageUrl: String? = null,
    @SerialName("badge_url")
    val badgeUrl: String? = null,
    @SerialName("image_url")
    val imageUrl: String? = null,
    @SerialName("icon_url")
    val iconUrl: String? = null,
    val url: String? = null,
    val src: String? = null,
    val image: JsonElement? = null,
    val icon: JsonElement? = null,
)

data class KickChatIdentityBadge(
    val key: String,
    val label: String,
    val isV2: Boolean,
    val isGlobal: Boolean,
    val isLocked: Boolean,
    val selected: Boolean,
    val imageUrl: String?,
)

data class KickChatIdentityState(
    val color: String,
    val badges: List<KickChatIdentityBadge>,
    val channelId: String = "",
    val userId: String = "",
    val hasExplicitColor: Boolean = true,
) {
    companion object {
        const val MAX_BADGES_PER_CATEGORY = 4

        val COLORS = listOf(
            "#00F1FF", "#4CFF75", "#55FFC7", "#6F87FF",
            "#AAA9FF", "#BDFF28", "#E26EFF", "#E4D88F",
            "#E5FFAB", "#FEA0CF", "#FF2C56", "#FF4117",
            "#FF55B3", "#FFA600", "#FFAE76", "#FFFFFF",
        )

        val ORDERED_GLOBAL_BADGES = listOf("trainwreckstv", "staff", "sidekick", "verified")
        val ORDERED_CHANNEL_BADGES = listOf("broadcaster", "moderator", "vip", "og", "subscriber", "founder", "sub_gifter")
        val GLOBAL_BADGE_ORDER: Map<String, Int> = ORDERED_GLOBAL_BADGES.withIndex().associate { it.value to it.index }
        val CHANNEL_BADGE_ORDER: Map<String, Int> = ORDERED_CHANNEL_BADGES.withIndex().associate { it.value to it.index }
        val LOCKED_BADGES = setOf("staff", "broadcaster", "moderator", "sidekick")
    }
}
