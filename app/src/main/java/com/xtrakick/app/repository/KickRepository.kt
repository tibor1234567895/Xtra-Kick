package com.xtrakick.app.repository

import android.content.Context
import android.net.Uri
import android.util.AndroidRuntimeException
import android.util.Base64
import android.util.Log
import android.webkit.CookieManager
import androidx.webkit.WebViewCompat
import java.io.File
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.xtrakick.app.R
import com.xtrakick.app.BuildConfig
import com.xtrakick.app.model.chat.Badge
import com.xtrakick.app.model.chat.ChannelPointReward
import com.xtrakick.app.model.chat.ChatEmote
import com.xtrakick.app.model.chat.ChatMessage
import com.xtrakick.app.model.chat.Emote
import com.xtrakick.app.model.chat.GiftedSubInfo
import com.xtrakick.app.model.chat.KickGiftTrainSnapshot
import com.xtrakick.app.model.chat.KicksDonation
import com.xtrakick.app.model.chat.PinnedGift
import com.xtrakick.app.model.chat.Poll
import com.xtrakick.app.model.chat.Prediction
import com.xtrakick.app.model.chat.Reply
import com.xtrakick.app.model.chat.RoomState
import com.xtrakick.app.model.kick.KickCategory
import com.xtrakick.app.model.kick.KickBrowseResponse
import com.xtrakick.app.model.kick.KickBrowsePage
import com.xtrakick.app.model.kick.KickBrowseLivestream
import com.xtrakick.app.model.kick.KickBrowseLanguageCodes
import com.xtrakick.app.model.kick.KickChannelBadge
import com.xtrakick.app.model.kick.KickChannelResponse
import com.xtrakick.app.model.kick.KickChatIdentityBadge
import com.xtrakick.app.model.kick.KickChatIdentityState
import com.xtrakick.app.model.kick.KickChannelLink
import com.xtrakick.app.model.kick.KickChannelLivestream
import com.xtrakick.app.model.kick.KickLiveNotificationEvent
import com.xtrakick.app.model.kick.KickLivestream
import com.xtrakick.app.model.kick.KickLivestreamsResponse
import com.xtrakick.app.model.kick.KickChannelMoveEvent
import com.xtrakick.app.model.kick.KickRealtimeChannelPointsUpdate
import com.xtrakick.app.model.kick.KickMessage
import com.xtrakick.app.model.kick.KickMessageBadge
import com.xtrakick.app.model.kick.KickMessageIdentity
import com.xtrakick.app.model.kick.KickMessageSender
import com.xtrakick.app.model.kick.KickMessagesData
import com.xtrakick.app.model.kick.KickMessagesEnvelope
import com.xtrakick.app.model.kick.KickOfficialChannel
import com.xtrakick.app.model.kick.KickOfficialChannelFollowedEvent
import com.xtrakick.app.model.kick.KickOfficialChannelSubscriptionEvent
import com.xtrakick.app.model.kick.KickOfficialChannelSubscriptionGiftsEvent
import com.xtrakick.app.model.kick.KickOfficialChatMessageSentEvent
import com.xtrakick.app.model.kick.KickOfficialEventBadge
import com.xtrakick.app.model.kick.KickOfficialEventUser
import com.xtrakick.app.model.kick.KickOfficialKicksGiftedEvent
import com.xtrakick.app.model.kick.KickOfficialLivestreamMetadataUpdatedEvent
import com.xtrakick.app.model.kick.KickOfficialLivestreamStatusUpdatedEvent
import com.xtrakick.app.model.kick.KickOfficialModerationBannedEvent
import com.xtrakick.app.model.kick.KickOfficialPostChatMessageRequest
import com.xtrakick.app.model.kick.KickOfficialReward
import com.xtrakick.app.model.kick.KickOfficialRewardCreateRequest
import com.xtrakick.app.model.kick.KickOfficialRewardRedemptionUpdatedEvent
import com.xtrakick.app.model.kick.KickOfficialRewardUpdateRequest
import com.xtrakick.app.model.kick.KickOfficialModerationBanRequest
import com.xtrakick.app.model.kick.KickOfficialModerationDeleteBanRequest
import com.xtrakick.app.model.kick.KickRewardRedemptionActionFailure
import com.xtrakick.app.model.kick.KickRewardRedemptionsPage
import com.xtrakick.app.model.kick.KickEventSubscription
import com.xtrakick.app.model.kick.KickEvent
import com.xtrakick.app.model.kick.KickEventStream
import com.xtrakick.app.model.kick.KickEventsResponse
import com.xtrakick.app.model.kick.KickEventStreamsResponse
import com.xtrakick.app.model.kick.KickEventStreamsData
import com.xtrakick.app.model.kick.KickEventSubscriptionCreateResult
import com.xtrakick.app.model.kick.KickEventSubscriptionRequestItem
import com.xtrakick.app.model.kick.KickSearchChannel
import com.xtrakick.app.model.kick.KickSubcategoriesResponse
import com.xtrakick.app.model.kick.KickSubcategory
import com.xtrakick.app.model.kick.KickThumbnail
import com.xtrakick.app.model.kick.KickWebsiteSearchResponse
import com.xtrakick.app.model.kick.KickMultiSearchRequest
import com.xtrakick.app.model.kick.KickMultiSearchResponse
import com.xtrakick.app.model.kick.KickTypesenseQuery
import com.xtrakick.app.model.kick.KickTypesenseResult
import com.xtrakick.app.model.kick.auth.KickChatSendResponse
import com.xtrakick.app.model.kick.auth.KickChatSendData
import com.xtrakick.app.model.kick.auth.KickBackendRefreshRequest
import com.xtrakick.app.model.ui.ChannelViewerList
import com.xtrakick.app.model.ui.Clip
import com.xtrakick.app.model.ui.Game
import com.xtrakick.app.model.ui.KickMutedUser
import com.xtrakick.app.model.ui.Stream
import com.xtrakick.app.model.ui.User
import com.xtrakick.app.model.ui.Video
import com.xtrakick.app.model.ui.findVod
import com.xtrakick.app.util.AuthStateHelper
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.IncognitoMode
import com.xtrakick.app.util.DiagnosticLogger
import com.xtrakick.app.util.KickOAuthConfig
import com.xtrakick.app.util.KickApiHelper
import com.xtrakick.app.util.KickClipApi
import com.xtrakick.app.util.RouletteAnimationAssets
import com.xtrakick.app.util.getByteArrayCronetCallback
import com.xtrakick.app.util.m3u8.ReplayTimeline
import com.xtrakick.app.util.prefs
import com.xtrakick.app.util.tokenPrefs
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import com.xtrakick.app.util.NetworkUtils.boundedString
import com.xtrakick.app.util.NetworkUtils.useCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.chromium.net.CronetEngine
import org.chromium.net.apihelpers.UploadDataProviders
import org.json.JSONObject
import java.io.IOException
import java.lang.ref.WeakReference
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class KickRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val okHttpClient: OkHttpClient,
    private val cronetEngine: Lazy<CronetEngine>?,
    private val cronetExecutor: ExecutorService,
    private val json: Json,
    private val authRepository: AuthRepository,
    private val kickOfficialApiClient: KickOfficialApiClient,
    private val kickFollowWebView: KickFollowWebView = KickFollowWebView(context),
    private val subVodStore: SubVodStore? = null,
    private val subVodBackendClient: SubVodBackendClient? = null,
) {
    data class KickEmoteGroup(
        val id: String,
        val title: String,
        val emotes: List<Emote>,
    )

    private data class KickClipPageResult(
        val clips: List<Clip>,
        val nextCursor: String? = null,
        val nextPageUrl: String? = null,
    )

    data class KickClipPage(
        val clips: List<Clip>,
        val nextCursor: String? = null,
    )

    data class KickVideoPage(
        val videos: List<Video>,
        val nextCursor: String? = null,
    )

    data class KickFollowedChannel(
        val login: String,
        val name: String? = null,
        val profilePicture: String? = null,
    )

    data class KickFollowedChannelsPage(
        val channels: List<KickFollowedChannel>,
        val nextCursor: String? = null,
    )

    data class KickUserCardDetails(
        val createdAt: String? = null,
        val followingSince: String? = null,
    )

    data class KickChannelUserRelationship(
        val followingSince: String? = null,
        val subscribedFor: Int = 0,
        val isModerator: Boolean = false,
        val isChannelOwner: Boolean = false,
        val isBanned: Boolean = false,
        val banReason: String? = null,
    )

    private enum class KickModerationType {
        NONE,
        DELETE_MESSAGE,
        CLEAR_CHAT,
        TIMEOUT,
        BAN,
        UNBAN,
        UNTIMEOUT,
    }

    private enum class KickBadgeSource(val priority: Int) {
        MESSAGE_DIRECT(4),
        CATALOG_CACHE(3),
    }

    private data class KickResolvedUser(
        val id: String? = null,
        val login: String? = null,
        val name: String? = null,
    )

    private val tag = "KickRepository"
    private val badgeDebugTag = "KickBadgeDebug"
    private val featureDebugTag = "KickFeatureDebug"
    private val pointsDebugTag = "KickPointsDebug"
    private val pinnedDebugTag = "KickPinnedDebug"
    internal val kickWebUserAgent: String by lazy(LazyThreadSafetyMode.PUBLICATION) {
        // Query WebView package version via PackageManager instead of WebSettings.getDefaultUserAgent(),
        // which eagerly initializes libwebviewchromium + Chromium threads + a sandboxed renderer process.
        // Uses Chrome's reduced Android UA tokens ("Android 10; K") so non-ASCII OEM Build.MODEL values
        // can never violate OkHttp header validation.
        val rawVersion = runCatching {
            WebViewCompat.getCurrentWebViewPackage(context)?.versionName
        }.getOrNull()?.trim()
        val chromeVersion = rawVersion
            ?.takeIf { Regex("""^\d+(\.\d+){1,3}$""").matches(it) }
            ?: "145.0.0.0"
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$chromeVersion Mobile Safari/537.36"
    }
    private val kickWebChromiumMajor by lazy {
        Regex("Chrome/(\\d+)").find(kickWebUserAgent)?.groupValues?.getOrNull(1) ?: "145"
    }
    private val realtimeEventParsers = KickRealtimeEventParsers(json)
    private val emoteRegex = Regex("\\[emote:(\\d+):([^\\]]+)]")
    private val BADGE_SUFFIX_BADGES_REGEX = Regex("_badges?$")
    private val BADGE_SUFFIX_BADGE_DIGITS_REGEX = Regex("_badge_?\\d*$")
    private val BADGE_SUFFIX_V_DIGITS_REGEX = Regex("_v\\d+$")
    private val BADGE_SUFFIX_DIGITS_REGEX = Regex("_\\d+$")
    private val kickLegacyBadgeFallbackBaseUrl = "https://www.kickdatabase.com/kickBadges/"
    private val kickBadgeCacheKey = "kick_badge_url_cache_v1"
    private val kickBadgeCacheTtlMs = 24L * 60L * 60L * 1000L
    private val kickBadgeCachePersistDebounceMs = 500L
    private val maxPersistedBadgeUrls = 2_000
    private val maxPersistedBadgeRefreshGates = 500
    private val channelCacheTtlMs = 180_000L
    private val livestreamCacheTtlMs = 30_000L
    private val searchCacheTtlMs = 60_000L
    private val kickSubscriberAccessCacheTtlMs = 60_000L
    private val kickEmoteCatalogCacheTtlMs = 60_000L
    private val kickBadgeUrls = ConcurrentHashMap<String, String>()
    private val kickBadgeScopeLastUsed = ConcurrentHashMap<String, Long>()
    private val channelCache = boundedCache<Pair<Long, KickChannelResponse>>(maxEntries = 64)
    private val channelLivestreamCache = boundedCache<Pair<Long, KickChannelLivestream?>>(maxEntries = 128)
    private val websiteSearchCache = boundedCache<Pair<Long, KickWebsiteSearchResponse>>(maxEntries = 64)
    private val typesenseSearchCache = boundedCache<Pair<Long, KickTypesenseResult>>(maxEntries = 64)
    private val videoPagesCache = boundedCache<Pair<Long, KickVideoPage>>(maxEntries = 64)
    private val webChannelVideosCache = boundedCache<Pair<Long, List<WebVideoMetadata>>>(maxEntries = 64)
    private val categorySlugById = boundedCache<String>(maxEntries = 512)
    private val categorySlugByName = boundedCache<String>(maxEntries = 512)
    private val categoryIdBySlug = boundedCache<String>(maxEntries = 512)
    private val categoryIdByName = boundedCache<String>(maxEntries = 512)
    private val categoryTagsById = boundedCache<List<String>>(maxEntries = 512)
    private val categoryTagsBySlug = boundedCache<List<String>>(maxEntries = 512)
    private val categoryTagsByName = boundedCache<List<String>>(maxEntries = 512)
    private val channelEventCache = boundedCache<Pair<Long, String?>>(maxEntries = 128)
    private val _channelEventTitles = MutableStateFlow<Map<String, String?>>(emptyMap())
    val channelEventTitles = _channelEventTitles.asStateFlow()
    private val channelEventCacheTtlMs = TimeUnit.MINUTES.toMillis(5)
    @Volatile
    private var searchEventsCache: Pair<Long, List<KickEvent>>? = null
    private val directoryEventMutex = Mutex()
    @Volatile
    private var browseLanguageCodes: List<String>? = null
    private val eventStreamsCache = boundedCache<Pair<Long, List<KickEventStream>>>(maxEntries = 64)
    private val kickSubscriberAccessCache = boundedCache<Pair<Long, Boolean>>(maxEntries = 128)
    private val kickEmoteCatalogCache = boundedCache<Pair<Long, JsonArray>>(maxEntries = 64)
    private val kickInlineBadgeSanitizedCache = boundedCache<String>(maxEntries = 256)
    private val kickBadgeCatalogRefreshAt = ConcurrentHashMap<String, Long>()
    private val inFlightBadgeCatalogs = mutableMapOf<String, CompletableDeferred<BadgeCatalog?>>()
    private val badgeCatalogPermits = Semaphore(2)
    private val channelPointRewardsCache = boundedCache<Pair<Long, ChannelPointRewardsResult>>(maxEntries = 64)
    private val playbackUrlCache = boundedCache<Pair<Long, LivePlaybackSource>>(maxEntries = 64)
    private val kickBadgeSourceStats = ConcurrentHashMap<KickBadgeSource, Int>()
    private val clipDownloadUrlCache = boundedCache<String>(maxEntries = 256)
    private val normalizedBadgeTypeCache = boundedCache<String>(maxEntries = 128)
    private val kickChannelSpecificBadgeTypes = setOf("subscriber", "founder", "sub_gifter")
    private val kickSubscriberBoolKeys = setOf(
        "is_subscribed",
        "subscribed",
        "is_subscriber",
        "subscriber",
        "subscription_active",
        "is_subscription_active",
        "viewer_is_subscribed",
    )
    private val kickSubscriberStatusKeys = setOf("subscription_status", "subscriber_status", "status")
    private val scopedBadgeAliases by lazy {
        buildMap {
            for (type in listOf("subscriber", "sub_gifter")) {
                for (alias in kickBadgeTypeCandidates(type)) put(alias, type)
            }
        }
    }
    private val moderationTargetIdKeys = listOf(
        "target_message_id",
        "message_id",
        "target_id",
        "messageId",
        "targetId",
        "deleted_message_id",
        "deletedMessageId",
        "deleted_id"
    )
    private val moderationNestedObjectKeys = listOf(
        "message", "target_message", "deleted_message", "target", "data", "payload", "metadata"
    )
    private val kickUlidRandom = SecureRandom()
    private val inFlightChannelRequests = mutableMapOf<String, CompletableDeferred<KickChannelResponse>>()
    private val inFlightChannelLivestreamRequests = mutableMapOf<String, CompletableDeferred<KickChannelLivestream?>>()
    private val inFlightChannelMeRequests = mutableMapOf<String, CompletableDeferred<String?>>()
    private val inFlightVideoPageRequests = mutableMapOf<String, CompletableDeferred<String?>>()
    private val inFlightWebChannelVideosRequests = mutableMapOf<String, CompletableDeferred<List<WebVideoMetadata>>>()
    private val badgeCacheScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val livestreamPrefetchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Kick's daily-reward stage videos (idle/unbox/background) are shipped on static.kick.com
    // as immutable files; prefetching them at cold start keeps the claim animation instant.
    private val stageAssetPrefetchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val channelPointRewardsCacheTtlMs = 60_000L
    private val badgePersistScheduled = java.util.concurrent.atomic.AtomicBoolean(false)
    private val badgeCacheDiskLock = Any()

    private fun isKickBadgeDebugEnabled(): Boolean {
        return BuildConfig.DEBUG && context.prefs().getBoolean(AppConstants.DEBUG_KICK_BADGE_LOGS, false)
    }

    private fun isKickFeatureDebugEnabled(): Boolean {
        return BuildConfig.DEBUG && context.prefs().getBoolean(AppConstants.DEBUG_KICK_FEATURE_LOGS, false)
    }

    private fun isKickRecentChatDebugEnabled(): Boolean {
        if (!BuildConfig.DEBUG) {
            return false
        }
        val prefs = context.prefs()
        return prefs.getBoolean(AppConstants.DEBUG_KICK_REALTIME_CHAT, false) || prefs.getBoolean(AppConstants.DEBUG_KICK_CLIP_CHAT, false)
    }

    private fun isKickAuthDebugEnabled(): Boolean {
        return context.prefs().getBoolean(AppConstants.DEBUG_NETWORK_LOGS, false)
    }

    // Auth responses carry tokens, and kotlinx serialization errors embed the raw JSON
    // ("JSON input: {...}") — strip that before the message reaches the diagnostic export.
    private fun sanitizeAuthError(error: Exception): String {
        return error.message?.substringBefore("JSON input:")?.take(200) ?: error.javaClass.simpleName
    }

    // Completed once the persisted badge cache (URLs + refresh gates) is restored; started
    // lazily on first badge/channel access so cold start on Home does not parse the disk cache.
    private val badgeCacheRestoreStarted = java.util.concurrent.atomic.AtomicBoolean(false)
    private val badgeCacheRestoreBarrier = CompletableDeferred<Unit>()

    private fun ensureBadgeCacheRestoreStarted() {
        if (badgeCacheRestoreStarted.compareAndSet(false, true)) {
            badgeCacheScope.launch {
                val _ = runCatching { restoreKickBadgeCacheFromDisk() }
            }.invokeOnCompletion { badgeCacheRestoreBarrier.complete(Unit) }
        }
    }

    private suspend fun awaitBadgeCacheRestored() {
        ensureBadgeCacheRestoreStarted()
        badgeCacheRestoreBarrier.await()
    }

    init {
        activeInstance = WeakReference(this)
        stageAssetPrefetchScope.launch {
            val _ = runCatching { RouletteAnimationAssets.ensureDailyAnimationAssetsCached(context, okHttpClient) }
        }
    }

    internal fun trimMemory(clearAll: Boolean) {
        websiteSearchCache.clear()
        typesenseSearchCache.clear()
        videoPagesCache.clear()
        webChannelVideosCache.clear()
        eventStreamsCache.clear()
        searchEventsCache = null
        if (clearAll) {
            channelCache.clear()
            channelLivestreamCache.clear()
            channelEventCache.clear()
            kickEmoteCatalogCache.clear()
            kickSubscriberAccessCache.clear()
            channelPointRewardsCache.clear()
            playbackUrlCache.clear()
            kickInlineBadgeSanitizedCache.clear()
            clipDownloadUrlCache.clear()
            categoryTagsById.clear()
            categoryTagsBySlug.clear()
            categoryTagsByName.clear()
            reportedLiveStreamKeys.clear()
        }
    }

    private data class KickCurrentUser(
        val id: String?,
        val login: String?,
    )

    data class KickIdentity(
        val id: String? = null,
        val login: String? = null,
    )

    data class ChannelPointRewardsResult(
        val rewards: List<ChannelPointReward> = emptyList(),
        val available: Boolean = false,
        val balance: Int? = null,
    )

    data class PinnedGiftUpdate(
        val pinnedGift: PinnedGift? = null,
        val cleared: Boolean = false,
    )

    data class KickRealtimeParsedEvent(
        val chatMessage: ChatMessage,
        val chatMessages: List<ChatMessage> = emptyList(),
        val clearTargetUserId: String? = null,
        val clearTargetUserLogin: String? = null,
        val clearTargetUserName: String? = null,
        val giftTrain: KickGiftTrainSnapshot? = null,
    ) {
        val allChatMessages: List<ChatMessage>
            get() = if (chatMessages.isNotEmpty()) chatMessages else listOf(chatMessage)
    }

    private fun ChannelPointRewardsResult.merge(other: ChannelPointRewardsResult): ChannelPointRewardsResult {
        val mergedRewards = LinkedHashMap<String, ChannelPointReward>()
        rewards.forEach { reward ->
            val key = reward.id ?: "${reward.title.orEmpty()}|${reward.cost ?: -1}"
            mergedRewards[key] = reward
        }
        other.rewards.forEach { reward ->
            val key = reward.id ?: "${reward.title.orEmpty()}|${reward.cost ?: -1}"
            mergedRewards[key] = reward
        }
        return ChannelPointRewardsResult(
            rewards = mergedRewards.values.sortedWith(compareBy<ChannelPointReward> { it.cost ?: Int.MAX_VALUE }.thenBy { it.title.orEmpty() }),
            available = available || other.available,
            balance = balance ?: other.balance,
        )
    }

    private suspend fun resolveKickCurrentUser(accessToken: String): KickCurrentUser? {
        if (AuthStateHelper.isKickGoogleSession(context)) {
            val mobileUser = runCatching {
                getKickMobileUser(accessToken)
            }.getOrNull()
            if (mobileUser != null) {
                val userId = mobileUser.optString("id").takeIf { it.isNotBlank() && it != "null" }
                val login = mobileUser.optString("username").takeIf { it.isNotBlank() && it != "null" } ?: userId
                return KickCurrentUser(
                    id = userId,
                    login = login,
                )
            }
        }
        val user = runCatching {
            kickOfficialApiClient.getUsers(accessToken).firstOrNull()
        }.getOrNull() ?: return null
        return KickCurrentUser(
            id = user.userId?.toString(),
            login = user.channelSlug ?: user.name,
        )
    }

    suspend fun ensureKickCurrentUserIdentity(): KickIdentity? {
        val prefs = context.tokenPrefs()
        val cachedId = prefs.getString(AppConstants.KICK_USER_ID, null)?.takeIf { it.isNotBlank() }
        val cachedLogin = prefs.getString(AppConstants.KICK_USER_LOGIN, null)?.takeIf { it.isNotBlank() }
        if (!cachedId.isNullOrBlank() || !cachedLogin.isNullOrBlank()) {
            return KickIdentity(
                id = cachedId,
                login = cachedLogin,
            )
        }
        val accessToken = prefs.getString(AppConstants.KICK_ACCESS_TOKEN, null)?.takeIf { it.isNotBlank() } ?: return null
        val resolved = resolveKickCurrentUser(accessToken) ?: return null
        if (!resolved.id.isNullOrBlank() || !resolved.login.isNullOrBlank()) {
            prefs.edit {
                resolved.id?.takeIf { it.isNotBlank() }?.let { putString(AppConstants.KICK_USER_ID, it) }
                resolved.login?.takeIf { it.isNotBlank() }?.let { putString(AppConstants.KICK_USER_LOGIN, it) }
            }
        }
        return KickIdentity(
            id = resolved.id?.takeIf { it.isNotBlank() },
            login = resolved.login?.takeIf { it.isNotBlank() },
        )
    }

    private val kickRefreshMutex = Mutex()

    private fun <V> boundedCache(maxEntries: Int = 256): MutableMap<String, V> = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, V>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, V>?): Boolean = size > maxEntries
        }
    )

    private fun accountCacheKey(): String = context.tokenPrefs().let {
        it.getString(AppConstants.KICK_USER_ID, null)
            ?: it.getString(AppConstants.KICK_USER_LOGIN, null).orEmpty()
    }

    internal data class KickWebSession(
        val cookies: String?,
        val bearer: String?,
        val account: String,
        val generation: Long,
        val authCookies: String = extractKickAuthCookies(cookies),
    ) {
        fun sameAuthSession(other: KickWebSession): Boolean =
            generation == other.generation &&
                account == other.account &&
                bearer == other.bearer &&
                authCookies == other.authCookies
    }

    private val authCacheGeneration = AtomicLong()

    private fun kickWebSession(): KickWebSession {
        val generation = authCacheGeneration.get()
        val cookies = getKickCookieHeader()
        return KickWebSession(cookies, resolveKickWebSessionBearer(cookies, AuthStateHelper.getKickBearerToken(context)), accountCacheKey(), generation)
    }

    private fun subscriberAccessKey(slug: String, session: KickWebSession): String? {
        if (session.bearer == null || session.account.isBlank()) return null
        return "${authScopedCacheKey(session)}|$slug"
    }

    private fun authScopedCacheKey(session: KickWebSession = kickWebSession()): String {
        val credentials = listOfNotNull(session.bearer, session.authCookies.takeIf { it.isNotEmpty() }).joinToString("\n")
        val digest = if (credentials.isBlank()) "none" else MessageDigest.getInstance("SHA-256").digest(credentials.toByteArray())
            .toHexString()
        return "${session.generation}|${session.account}|$digest"
    }

    private fun clearAuthScopedMemoryCaches() {
        authCacheGeneration.incrementAndGet()
        kickSubscriberAccessCache.clear()
        kickEmoteCatalogCache.clear()
        channelPointRewardsCache.clear()
        playbackUrlCache.clear()
        browserFollowToken = null
        webClipFallbackToken = null
        cachedKickWebUserId = null
    }

    suspend fun getKickPublicApiHeadersWithRefresh(
        networkLibrary: String?,
        forceRefresh: Boolean = false,
        expectedAccessToken: String? = null,
        propagateFailure: Boolean = false,
    ): Map<String, String> {
        val observedToken = expectedAccessToken ?: context.tokenPrefs().getString(AppConstants.KICK_ACCESS_TOKEN, null)
        val headers = KickApiHelper.getKickPublicApiHeaders(context)
        if (!forceRefresh && !headers[AppConstants.HEADER_TOKEN].isNullOrBlank()) {
            return headers
        }

        return kickRefreshMutex.withLock {
            val tokenPrefs = context.tokenPrefs()
            if (tokenPrefs.getString(AppConstants.KICK_ACCESS_TOKEN, null) != observedToken) {
                return@withLock KickApiHelper.getKickPublicApiHeaders(context)
            }
            if (AuthStateHelper.isKickGoogleSession(context)) {
                return@withLock headers
            }
            val refreshToken = tokenPrefs.getString(AppConstants.KICK_REFRESH_TOKEN, null)?.takeIf { it.isNotBlank() }
            if (refreshToken.isNullOrBlank()) {
                if (isKickAuthDebugEnabled()) {
                    DiagnosticLogger.w(tag, "Kick public API headers missing token and no refresh token available")
                }
                if (propagateFailure) {
                    // Nothing to refresh with: the OAuth session is unusable. Marked
                    // synthetic so callers force a re-login instead of treating this
                    // like a retryable backend failure.
                    throw KickAuthRequestException.HttpFailure(401, synthetic = true)
                }
                return headers
            }

            val backendBaseUrl = KickOAuthConfig.getBackendBaseUrl(context)
            if (backendBaseUrl.isNullOrBlank()) {
                if (isKickAuthDebugEnabled()) {
                    DiagnosticLogger.w(tag, "Kick public API headers missing token and backend base URL is unavailable")
                }
                if (propagateFailure) {
                    throw IOException("Kick OAuth backend URL unavailable")
                }
                return headers
            }

            try {
                if (isKickAuthDebugEnabled()) {
                    val reason = if (forceRefresh) "forced" else "missing_token"
                    Log.i(tag, "Kick public API headers attempting refresh reason=$reason")
                }
                val now = System.currentTimeMillis() / 1000L
                val refresh = authRepository.refreshKickToken(
                    networkLibrary = networkLibrary,
                    backendBaseUrl = backendBaseUrl,
                    request = KickBackendRefreshRequest(
                        refreshToken = refreshToken,
                    ),
                )
                val newAccessToken = refresh.accessToken?.takeIf { it.isNotBlank() }
                if (tokenPrefs.getString(AppConstants.KICK_REFRESH_TOKEN, null) != refreshToken ||
                    tokenPrefs.getString(AppConstants.KICK_ACCESS_TOKEN, null) != observedToken
                ) {
                    return@withLock KickApiHelper.getKickPublicApiHeaders(context)
                }
                if (newAccessToken.isNullOrBlank()) {
                    DiagnosticLogger.w(tag, "Kick token refresh returned blank access token")
                    if (propagateFailure) {
                        throw IOException("Kick token refresh returned blank access token")
                    }
                    headers
                } else {
                    tokenPrefs.edit {
                        putString(AppConstants.KICK_ACCESS_TOKEN, newAccessToken)
                        putString(AppConstants.KICK_REFRESH_TOKEN, refresh.refreshToken ?: refreshToken)
                        // 0 means "no expiry" (mirrors the login path): a blank/absent
                        // expires_in must not stamp an already-past expiry that makes
                        // the fresh token instantly look stale.
                        val expiresIn = refresh.expiresIn ?: 0L
                        putLong(AppConstants.KICK_ACCESS_TOKEN_EXPIRES_AT, if (expiresIn > 0L) now + expiresIn else 0L)
                        putString(AppConstants.KICK_TOKEN_TYPE, refresh.tokenType)
                    }
                    com.xtrakick.app.KickApp.invalidateKickImageHeaderCacheIfInitialized()
                    val refreshedHeaders = KickApiHelper.getKickPublicApiHeaders(context)
                    if (refreshedHeaders[AppConstants.HEADER_TOKEN].isNullOrBlank()) {
                        DiagnosticLogger.w(tag, "Kick token refresh completed but headers missing token")
                    } else if (isKickAuthDebugEnabled()) {
                        Log.i(tag, "Kick token refresh completed for public API headers outcome=ok")
                    }
                    refreshedHeaders
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // Log out only when the session is truly revoked (explicit
                // invalid_grant rejection or nothing to refresh with). Signature,
                // clock and transport failures are retryable and must keep tokens:
                // a phone with a wrong clock must not lose its login.
                if (KickAuthRequestException.isSessionUnusable(e) &&
                    tokenPrefs.getString(AppConstants.KICK_REFRESH_TOKEN, null) == refreshToken &&
                    tokenPrefs.getString(AppConstants.KICK_ACCESS_TOKEN, null) == observedToken
                ) {
                    AuthStateHelper.markUnexpectedLogout(context)
                    AuthStateHelper.clearKickAuth(context)
                    AuthStateHelper.clearLegacyWebAuth(context)
                }
                DiagnosticLogger.w(tag, "Kick token refresh failed for public API headers: ${sanitizeAuthError(e)}")
                if (propagateFailure) throw e
                headers
            }
        }
    }

    suspend fun getLivestreams(
        page: Int,
        limit: Int,
        sort: String? = null,
        subcategory: String? = null,
        awaitEventMetadata: Boolean = false,
    ): KickLivestreamsResponse {
        val query = mutableMapOf<String, String>().apply {
            put("page", page.toString())
            put("limit", limit.toString())
            sort?.takeIf { it.isNotBlank() }?.let { put("sort", it) }
            subcategory?.takeIf { it.isNotBlank() }?.let { put("subcategory", it) }
        }
        val response = get<KickLivestreamsResponse>("https://kick.com/stream/livestreams/en${encodeQuery(query)}")
        if (awaitEventMetadata) cacheDirectoryEvents(response.data) else scheduleDirectoryEvents(response.data)
        return response
    }

    internal suspend fun getBrowseLanguageCodes(): List<String> =
        browseLanguageCodes ?: get<KickBrowseLanguageCodes>(
            "https://web.kick.com/api/v1/livestreams/language-codes"
        ).data.also { if (it.isNotEmpty()) browseLanguageCodes = it }

    suspend fun getLanguageFilteredLivestreams(
        categoryId: String?, languages: Collection<String>, after: String?, limit: Int,
        awaitEventMetadata: Boolean = false,
    ): KickBrowsePage? {
        val supported = getBrowseLanguageCodes()
        val codes = languages.flatMap { language ->
            val code = when (language.uppercase(Locale.ROOT)) {
                "TL" -> "fil"
                else -> language.replace('_', '-').lowercase(Locale.ROOT)
            }
            supported.filter { it.equals(code, true) || it.startsWith("$code-", true) }
        }.distinct()
        if (codes.isEmpty()) return null
        val url = "https://web.kick.com/api/v1/livestreams".toHttpUrlOrNull()!!.newBuilder()
            .addQueryParameter("limit", limit.coerceIn(1, 100).toString())
            .addQueryParameter("sort", "viewer_count_desc")
        categoryId?.takeIf { it.isNotBlank() }?.let { url.addQueryParameter("category_id", it) }
        codes.forEach { url.addQueryParameter("language", it) }
        after?.let { url.addQueryParameter("after", it) }
        val response = get<KickBrowseResponse>(url.build().toString()).data
        val legacy = response.livestreams.map { it.toLegacyLivestream() }
        if (awaitEventMetadata) cacheDirectoryEvents(legacy, codes.toSet()) else scheduleDirectoryEvents(legacy, codes.toSet())
        return response
    }

    fun toStream(item: KickBrowseLivestream): Stream = toStream(item.toLegacyLivestream()).also { it.id = item.id }

    private fun scheduleDirectoryEvents(streams: List<KickLivestream>, languages: Set<String>? = null) {
        livestreamPrefetchScope.launch {
            try {
                cacheDirectoryEvents(streams, languages)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w("KickRepository", "Directory event metadata unavailable", error)
            }
        }
    }

    private fun publishChannelEventTitles() {
        _channelEventTitles.value = synchronized(channelEventCache) {
            channelEventCache.mapValues { it.value.second }
        }
    }

    private suspend fun cacheDirectoryEvents(streams: List<KickLivestream>, languages: Set<String>? = null) = directoryEventMutex.withLock {
        if (streams.isEmpty()) return@withLock
        val categoryIds = streams.flatMap { it.categories.orEmpty() }.mapNotNull { it.id }.toSet()
        val events = getSearchEvents().filter {
            it.phase == "live" && it.numLivestreams > 0 && it.category?.id in categoryIds &&
                (languages.isNullOrEmpty() || it.languages.isEmpty() || it.languages.any { code ->
                    languages.any { it.equals(code, true) || it.substringBefore('-').equals(code.substringBefore('-'), true) }
                })
        }
        val semaphore = Semaphore(4)
        val memberships = coroutineScope {
            events.map { event ->
                async {
                    semaphore.withPermit {
                        val members = getAllEventStreams(event.id).mapNotNull { it.channel.id?.toString() }.toSet()
                        event.title to members
                    }
                }
            }.awaitAll()
        }
        val titlesByChannel = mutableMapOf<String, String>()
        memberships.forEach { (title, members) -> members.forEach { titlesByChannel.putIfAbsent(it, title) } }
        streams.forEach { stream ->
            val id = (stream.channel?.id ?: stream.channelId)?.toString() ?: return@forEach
            channelEventCache[id] = System.currentTimeMillis() to titlesByChannel[id]
        }
        publishChannelEventTitles()
    }

    private suspend fun getAllEventStreams(eventId: String): List<KickEventStream> {
        eventStreamsCache[eventId]?.let { (cachedAt, streams) ->
            if (System.currentTimeMillis() - cachedAt <= searchCacheTtlMs) return streams
        }
        val streams = mutableListOf<KickEventStream>()
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val page = getEventStreams(eventId, cursor)
            streams += page.streams
            cursor = page.nextCursor?.takeIf { it.isNotBlank() && cursors.add(it) }
        } while (cursor != null)
        return streams.toList().also { eventStreamsCache[eventId] = System.currentTimeMillis() to it }
    }

    suspend fun getEventFilterStreams(tags: Collection<String>): List<Stream>? {
        if (tags.isEmpty()) return null
        val liveEvents = try {
            getSearchEvents().filter { it.phase == "live" }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return null
        }
        val events = tags.map { tag ->
            liveEvents.find { it.title.equals(tag.trim(), true) || it.slug.equals(tag.trim(), true) } ?: return null
        }.distinctBy { it.id }
        return events.flatMap { event ->
            toEventStreams(event, getAllEventStreams(event.id))
        }.distinctBy { it.channelId ?: it.channelLogin }
    }

    fun toEventStreams(event: KickEvent, items: List<KickEventStream>): List<Stream> {
        val streams = items.map { KickWebsiteSearchMapper.toStream(event, it) }
        streams.forEach { stream -> stream.channelId?.let {
            channelEventCache[it] = System.currentTimeMillis() to event.title
        } }
        publishChannelEventTitles()
        return streams
    }

    fun hasCachedEventFilter(tags: Collection<String>): Boolean = searchEventsCache?.second.orEmpty().any { event ->
        event.phase == "live" && tags.any { event.title.equals(it.trim(), true) || event.slug.equals(it.trim(), true) }
    }

    suspend fun getSubcategories(page: Int, limit: Int): KickSubcategoriesResponse {
        return get("https://kick.com/api/v1/subcategories${encodeQuery(mapOf("page" to page.toString(), "limit" to limit.toString()))}")
    }

    suspend fun getSubcategory(slug: String): KickSubcategory? {
        val normalized = slug.trim()
        if (normalized.isBlank()) return null
        return try {
            get<KickSubcategory>("https://kick.com/api/v1/subcategories/${urlEncode(normalized)}").also { sub ->
                cacheCategorySlug(sub.id?.toString(), sub.name, sub.slug)
                cacheCategoryTags(sub.id?.toString(), sub.slug, sub.name, sub.tags)
            }
        } catch (_: Exception) {
            null
        }
    }

    suspend fun searchWebsite(query: String): KickWebsiteSearchResponse {
        val normalizedQuery = query.trim()
        val cacheKey = normalizedQuery.lowercase(Locale.ROOT)
        val now = System.currentTimeMillis()
        websiteSearchCache[cacheKey]?.let { (cachedAt, cachedResponse) ->
            if (now - cachedAt <= searchCacheTtlMs) {
                return cachedResponse
            }
        }
        return get<KickWebsiteSearchResponse>(
            url = KickWebsiteSearchRequest.buildUrl(normalizedQuery),
            isKickWeb = true
        ).also { response ->
            websiteSearchCache[cacheKey] = System.currentTimeMillis() to response
        }
    }

    suspend fun searchTypesenseChannels(
        query: String,
        page: Int = 1,
        perPage: Int = 20,
    ): KickTypesenseResult {
        return searchTypesense(preset = "channel_search", query = query, page = page, perPage = perPage)
    }

    suspend fun searchTypesenseCategories(
        query: String,
        page: Int = 1,
        perPage: Int = 20,
    ): KickTypesenseResult {
        return searchTypesense(preset = "category_search", query = query, page = page, perPage = perPage)
    }

    fun cacheCategorySlug(id: String?, name: String?, slug: String?) {
        val cleanSlug = slug?.trim()?.takeIf { it.isNotBlank() } ?: return
        val cleanId = id?.trim()?.takeIf { it.isNotBlank() }
        val cleanName = name?.trim()?.takeIf { it.isNotBlank() }
        val lowerSlug = cleanSlug.lowercase(Locale.ROOT)
        val lowerName = cleanName?.lowercase(Locale.ROOT)

        val isMismatchedParentId = cleanId != null && cleanId in KickApiHelper.PARENT_CATEGORY_IDS &&
            lowerSlug !in KickApiHelper.PARENT_CATEGORY_SLUGS

        if (cleanId != null && !isMismatchedParentId) {
            categorySlugById[cleanId] = cleanSlug
            categoryIdBySlug[lowerSlug] = cleanId
        }
        if (lowerName != null) {
            categorySlugByName[lowerName] = cleanSlug
            if (cleanId != null && !isMismatchedParentId) {
                categoryIdByName[lowerName] = cleanId
            }
        }
    }

    fun getCachedCategorySlug(id: String?): String? {
        return id?.trim()?.takeIf { it.isNotBlank() }?.let { categorySlugById[it] }
    }

    fun getCachedCategorySlugByName(name: String?): String? {
        return name?.trim()?.takeIf { it.isNotBlank() }?.let { categorySlugByName[it.lowercase(Locale.ROOT)] }
    }

    fun getCachedCategoryId(slug: String?, name: String? = null): String? {
        slug?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }?.let { categoryIdBySlug[it] }?.let { return it }
        name?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }?.let { categoryIdByName[it] }?.let { return it }
        return null
    }

    suspend fun resolveCategoryId(slug: String?, name: String?): String? {
        getCachedCategoryId(slug, name)?.let { return it }

        val cleanSlug = slug?.trim()?.takeIf { it.isNotBlank() }
        val cleanName = name?.trim()?.takeIf { it.isNotBlank() }

        if (cleanSlug != null || cleanName != null) {
            val typesenseResult = runCatching {
                if (cleanSlug != null) {
                    searchTypesense(preset = "category_search", query = "*", filterBy = "slug:=$cleanSlug", page = 1, perPage = 1)
                } else {
                    searchTypesense(preset = "category_search", query = cleanName!!, page = 1, perPage = 1)
                }
            }.getOrNull()

            val doc = typesenseResult?.hits?.firstOrNull()?.document
            val foundId = doc?.id?.trim()?.takeIf { it.isNotBlank() }
            if (foundId != null) {
                cacheCategorySlug(foundId, doc.name ?: cleanName, doc.slug ?: cleanSlug)
                return foundId
            }
        }
        return null
    }

    fun getOrInferCachedCategorySlug(id: String?, name: String?): String? {
        val cached = getCachedCategorySlug(id) ?: getCachedCategorySlugByName(name)
        if (!cached.isNullOrBlank()) return cached
        val inferred = KickApiHelper.toCategorySlug(name) ?: return null
        cacheCategorySlug(id, name, inferred)
        return inferred
    }

    suspend fun resolveCategorySlug(gameId: String?, gameName: String?): String? {
        val cached = getCachedCategorySlug(gameId) ?: getCachedCategorySlugByName(gameName)
        if (!cached.isNullOrBlank()) return cached

        val cleanName = gameName?.trim()
        val cleanId = gameId?.trim()

        if (!cleanId.isNullOrBlank() || !cleanName.isNullOrBlank()) {
            val typesenseResult = runCatching {
                if (!cleanId.isNullOrBlank()) {
                    searchTypesense(preset = "category_search", query = "*", filterBy = "id:=$cleanId", page = 1, perPage = 1)
                } else {
                    searchTypesense(preset = "category_search", query = cleanName!!, page = 1, perPage = 1)
                }
            }.getOrNull()

            val doc = typesenseResult?.hits?.firstOrNull()?.document
            val foundSlug = doc?.slug?.trim()?.takeIf { it.isNotBlank() }
            if (foundSlug != null) {
                cacheCategorySlug(doc.id ?: cleanId, doc.name ?: cleanName, foundSlug)
                return foundSlug
            }
        }

        val fallbackSlug = KickApiHelper.toCategorySlug(cleanName)
        if (!fallbackSlug.isNullOrBlank()) {
            cacheCategorySlug(cleanId, cleanName, fallbackSlug)
        }
        return fallbackSlug
    }

    fun cacheCategoryTags(id: String?, slug: String?, name: String?, tags: List<String>?) {
        val cleanTags = tags?.filter { it.isNotBlank() }?.takeIf { it.isNotEmpty() } ?: return
        id?.trim()?.takeIf { it.isNotBlank() }?.let { categoryTagsById[it] = cleanTags }
        slug?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }?.let { categoryTagsBySlug[it] = cleanTags }
        name?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }?.let { categoryTagsByName[it] = cleanTags }
    }

    fun getCachedCategoryTags(id: String?, slug: String?, name: String? = null): List<String>? {
        id?.trim()?.takeIf { it.isNotBlank() }?.let { categoryTagsById[it] }?.let { return it }
        slug?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }?.let { categoryTagsBySlug[it] }?.let { return it }
        name?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }?.let { categoryTagsByName[it] }?.let { return it }
        return null
    }

    suspend fun resolveCategoryTags(id: String?, slug: String?, name: String? = null): List<String>? {
        getCachedCategoryTags(id, slug, name)?.let { return it }
        val resolvedSlug = slug ?: getCachedCategorySlug(id) ?: getCachedCategorySlugByName(name)
        if (!resolvedSlug.isNullOrBlank()) {
            return getSubcategory(resolvedSlug)?.tags
        }
        return null
    }

    fun getCachedChannelEventTitle(channelId: String?): String? {
        val cleanId = channelId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return channelEventCache[cleanId]?.second
    }

    suspend fun getChannelEventTitle(channelId: String?): String? = withContext(Dispatchers.IO) {
        val id = channelId?.trim()?.takeIf { it.isNotEmpty() } ?: return@withContext null
        val now = System.currentTimeMillis()
        channelEventCache[id]?.let { (cachedAt, eventTitle) ->
            if (now - cachedAt <= channelEventCacheTtlMs) {
                return@withContext eventTitle
            }
        }
        runCatching {
            val response = getRaw("https://web.kick.com/api/v1/channels/$id/event")
            val element = json.parseToJsonElement(response)
            val dataObj = (element as? JsonObject)?.objOrNull("data")
            val phase = dataObj?.primitiveOrNull("phase")
            val title = if (phase == "live" || phase == "upcoming") {
                dataObj.primitiveOrNull("title")
            } else null
            channelEventCache[id] = now to title
            publishChannelEventTitles()
            title
        }.getOrElse {
            if (it is CancellationException) throw it
            channelEventCache[id] = now to null
            null
        }
    }

    suspend fun getSearchEvents(): List<KickEvent> {
        searchEventsCache?.let { (cachedAt, events) ->
            if (System.currentTimeMillis() - cachedAt <= searchCacheTtlMs) return events
        }
        val response = get<KickEventsResponse>("https://web.kick.com/api/v1/events/browse")
        searchEventsCache = System.currentTimeMillis() to response.data.events
        return response.data.events
    }

    suspend fun getEventStreams(eventId: String, cursor: String?): KickEventStreamsData {
        val query = cursor?.let { encodeQuery(mapOf("cursor" to it)) }.orEmpty()
        return get<KickEventStreamsResponse>(
            "https://web.kick.com/api/v1/events/${urlEncode(eventId)}/streams$query"
        ).data
    }

    private suspend fun searchTypesense(
        preset: String,
        query: String,
        page: Int,
        perPage: Int,
        filterBy: String? = null,
    ): KickTypesenseResult {
        val normalizedQuery = query.trim()
        if (normalizedQuery.isBlank() && filterBy.isNullOrBlank()) {
            return KickTypesenseResult()
        }
        val cacheKey = "$preset:$page:$perPage:${filterBy.orEmpty()}:${normalizedQuery.lowercase(Locale.ROOT)}"
        val now = System.currentTimeMillis()
        typesenseSearchCache[cacheKey]?.let { (cachedAt, cachedResult) ->
            if (now - cachedAt <= searchCacheTtlMs) {
                return cachedResult
            }
        }
        val request = KickMultiSearchRequest(
            searches = listOf(
                KickTypesenseQuery(
                    preset = preset,
                    q = normalizedQuery,
                    page = page,
                    perPage = perPage,
                    filterBy = filterBy,
                )
            )
        )
        val bodyJson = json.encodeToString(KickMultiSearchRequest.serializer(), request)
        val response = executeTypesenseMultiSearch(bodyJson)
        val result = response.results.firstOrNull() ?: KickTypesenseResult()
        typesenseSearchCache[cacheKey] = System.currentTimeMillis() to result
        return result
    }

    private suspend fun executeTypesenseMultiSearch(bodyJson: String): KickMultiSearchResponse = withContext(Dispatchers.IO) {
        val url = "https://search.kick.com/multi_search"
        val request = Request.Builder()
            .url(url)
            // gitleaks:allow — Kick's public client-side search key, same one kick.com sends in browsers; ships in every APK
            .header("X-Typesense-Api-Key", "nXIMW0iEN6sMujFYjFuhdrSwVow3pDQu")
            .header("Content-Type", "application/json")
            .post(bodyJson.toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull()))
            .build()
        okHttpClient.newCall(request).useCancellable { response ->
            if (!response.isSuccessful) {
                throw IOException("Typesense search failed (${response.code})")
            }
            val raw = response.body.boundedString()
            json.decodeFromString(KickMultiSearchResponse.serializer(), raw)
        }
    }

    suspend fun getFollowedChannelsWebPage(cursor: String? = null, requireComplete: Boolean = false): KickFollowedChannelsPage = withContext(Dispatchers.IO) {
        val url = buildString {
            append("https://kick.com/api/v2/channels/followed-page")
            if (!cursor.isNullOrBlank()) {
                append("?cursor=")
                append(urlEncode(cursor))
            }
        }
        if (BuildConfig.DEBUG) {
            Log.i(tag, "Kick follow import request url=$url cursor=${cursor ?: "<initial>"}")
        }
        KickFollowSnapshot.parsePage(executeKickWebSessionRequest(url), requireComplete).also { page ->
            Log.i(tag, "Kick follow import response channels=${page.channels.size} hasNextPage=${page.nextCursor != null}")
        }
    }

    suspend fun getFollowedChannelsWithStoredAuth(networkLibrary: String?): List<KickFollowedChannel> = withContext(Dispatchers.IO) {
        val collected = LinkedHashMap<String, KickFollowedChannel>()
        var cursor: String? = null
        do {
            val page = try {
                getFollowedChannelsWebPage(cursor)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                val authHeader = getKickPublicApiHeadersWithRefresh(networkLibrary)[AppConstants.HEADER_TOKEN]
                    ?.takeIf { it.isNotBlank() }
                    ?: throw error
                getFollowedChannelsAuthorizedPage(authHeader = authHeader, cursor = cursor)
            }
            page.channels.forEach { channel ->
                val key = channel.login.trim().lowercase(Locale.ROOT)
                if (key.isNotBlank()) {
                    collected[key] = channel
                }
            }
            val nextCursor = page.nextCursor?.takeIf { it.isNotBlank() }
            cursor = nextCursor?.takeIf { it != cursor }
        } while (!cursor.isNullOrBlank())
        collected.values.toList()
    }

    suspend fun getFollowedChannelsForSync(networkLibrary: String?, expectedAccountId: String): List<KickFollowedChannel> = withContext(Dispatchers.IO) {
        val credential = kickFollowCredentialKey()
        val websiteMatches = try {
            credential != null && getKickWebUserId() == expectedAccountId && kickFollowCredentialKey() == credential
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            false
        }
        if (websiteMatches) {
            val channels = KickFollowSnapshot.collect { cursor -> getFollowedChannelsWebPage(cursor, requireComplete = true) }
            if (kickFollowCredentialKey() != credential || getKickWebUserId() != expectedAccountId || kickFollowCredentialKey() != credential) {
                throw IOException("Kick follow session changed")
            }
            channels
        } else {
            val authHeader = getKickPublicApiHeadersWithRefresh(networkLibrary)[AppConstants.HEADER_TOKEN]
                ?.takeIf { it.isNotBlank() } ?: throw IOException("Kick follow login unavailable")
            val user = resolveKickCurrentUser(authHeader.removePrefix("Bearer "))
            if (user?.id != expectedAccountId) throw IOException("Kick follow account mismatch")
            KickFollowSnapshot.collect { cursor -> getFollowedChannelsAuthorizedPage(authHeader, cursor, requireComplete = true) }
        }
    }

    private fun googleMobileToken(): String? = if (AuthStateHelper.isKickGoogleSession(context)) {
        context.tokenPrefs().getString(AppConstants.KICK_ACCESS_TOKEN, null)?.takeIf { it.isNotBlank() }
    } else null

    internal val googleRecovery = GoogleSessionRecovery(::googleMobileToken)

    internal fun isAnonymousKickUserResponse(raw: String): Boolean = when (val user = json.parseToJsonElement(raw)) {
        is JsonObject -> user.isEmpty() || (user.size == 1 && user["id"] == JsonNull)
        is JsonArray -> user.isEmpty()
        JsonNull -> true
        else -> false
    }

    private suspend fun <T> accountRead(url: String, bearer: String? = null, parse: (String) -> T): T {
        if (bearer != null) return accountReadWithBearer(url, bearer, parse)
        val candidates = followedLiveBearers()
        if (candidates.isEmpty()) return accountReadWithBearer(url, null, parse)
        var lastUnauthorized: KickWebResponseException? = null
        for (candidate in candidates) {
            try {
                return accountReadWithBearer(url, candidate, parse)
            } catch (e: KickWebResponseException) {
                if (e.statusCode != 401) throw e
                lastUnauthorized = e
            }
        }
        throw checkNotNull(lastUnauthorized)
    }

    private suspend fun <T> accountReadWithBearer(url: String, bearer: String?, parse: (String) -> T): T {
        val token = googleMobileToken()?.takeIf { bearer == "Bearer $it" }
        val headers = if (bearer == null) emptyMap() else mapOf("Authorization" to bearer)
        return try {
            parse(executeKickWebSessionRequest(url, extraHeaders = headers)).also {
                if (token != null) googleRecovery.record(token, unauthorized = false)
            }
        } catch (e: KickWebResponseException) {
            if (token != null && e.statusCode == 401) googleRecovery.record(token, unauthorized = true)
            throw e
        }
    }

    internal suspend fun verifyGoogleSession() = googleRecovery.verify { token ->
        try {
            getKickMobileUser(token)
            false
        } catch (_: TimeoutCancellationException) {
            false
        } catch (e: CancellationException) {
            throw e
        } catch (e: KickAuthRequestException.HttpFailure) {
            e.statusCode == 401
        } catch (_: Exception) {
            false
        }
    }

    internal fun followedLiveBearers(): List<String> = buildList {
        val expectedAccountId = context.tokenPrefs().getString(AppConstants.KICK_USER_ID, null)?.trim()?.takeIf { it.isNotEmpty() }
        val cookies = getKickCookieHeader()
        val sessionToken = AuthStateHelper.extractKickSessionToken(cookies)
        val cachedWebUserId = kickFollowCredentialKey(cookies)?.let { key ->
            cachedKickWebUserId?.takeIf { it.first == key }?.second
        }
        val cookieMismatched = expectedAccountId != null && cachedWebUserId != null && cachedWebUserId != expectedAccountId
        if (sessionToken != null && !cookieMismatched) {
            add("Bearer $sessionToken")
        }
        if (AuthStateHelper.isKickGoogleSession(context)) {
            AuthStateHelper.getKickBearerToken(context)?.takeIf { it !in this }?.let(::add)
        }
    }

    internal data class FollowedLiveResponse(val items: List<Stream>, val complete: Boolean)

    internal fun followedLiveBearerMatchesAccount(bearer: String, account: String): Boolean {
        if (googleMobileToken()?.let { bearer == "Bearer $it" } == true) return true
        if (account.isBlank()) return false
        val cookies = getKickCookieHeader()
        val session = AuthStateHelper.extractKickSessionToken(cookies) ?: return false
        if (bearer != "Bearer $session") return false
        val verified = cachedKickWebUserId ?: return false
        return verified.second == account && verified.first == kickFollowCredentialKey(cookies)
    }

    internal suspend fun getUserLiveFollowedStreams(bearer: String): FollowedLiveResponse = withContext(Dispatchers.IO) {
        val root = accountRead("https://kick.com/api/v1/user/livestreams", bearer) {
            json.parseToJsonElement(it) as? JsonArray ?: throw IOException("Invalid Kick live followed response")
        }
        val parsed = root.mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            val channel = item.objOrNull("channel")
            val channelUser = channel?.objOrNull("user")
            val category = item.arrayOrNull("categories")?.firstOrNull() as? JsonObject
            val categoryId = category?.firstLongOrNull("id", "category_id")?.toString()
            val categoryName = category?.primitiveOrNull("name")
            val categorySlug = category?.primitiveOrNull("slug")
                ?: categoryId?.let { getCachedCategorySlug(it) }
                ?: KickApiHelper.toCategorySlug(categoryName)
            val thumbnail = item.objOrNull("thumbnail")
            cacheCategorySlug(categoryId, categoryName, categorySlug)

            val rawTags = item.arrayOrNull("tags")?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            val rawCategoryTags = category?.arrayOrNull("tags")?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            cacheCategoryTags(categoryId, categorySlug, categoryName, rawCategoryTags)
            val lang = item.primitiveOrNull("language")
            val isMature = item.booleanOrNull("is_mature") == true
            val baseTags = buildList {
                lang?.takeIf { it.isNotBlank() }?.let(::add)
                if (isMature) add("18+")
                rawTags?.filter { it.isNotBlank() }?.let(::addAll)
            }.distinct()

            val channelId = item.firstLongOrNull("channel_id")?.toString()
                ?: channel?.firstLongOrNull("id")?.toString()
            val streamChannelLogin = channel?.primitiveOrNull("slug")
                ?: item.primitiveOrNull("channel_slug")
                ?: channelUser?.primitiveOrNull("username")?.lowercase(Locale.ROOT)
                ?: channel?.primitiveOrNull("username")?.lowercase(Locale.ROOT)
            val streamChannelName = channelUser?.primitiveOrNull("username")
                ?: channel?.primitiveOrNull("name")
                ?: channel?.primitiveOrNull("username")
                ?: item.primitiveOrNull("channel_name")
                ?: channel?.primitiveOrNull("slug")
                ?: streamChannelLogin
            val streamProfileImage = channelUser?.primitiveOrNull("profile_pic")
                ?: channelUser?.primitiveOrNull("profile_picture")
                ?: channelUser?.primitiveOrNull("profilepic")
                ?: channelUser?.primitiveOrNull("profilePic")
                ?: channel?.primitiveOrNull("profile_picture")
                ?: channel?.primitiveOrNull("profile_pic")
                ?: channel?.primitiveOrNull("profilepic")
                ?: channel?.primitiveOrNull("profilePic")
            val streamThumbnail = thumbnail?.primitiveOrNull("src")
                ?: thumbnail?.primitiveOrNull("url")
                ?: item.primitiveOrNull("thumbnail_url")
                ?: item.primitiveOrNull("thumbnail")

            Stream(
                id = item.firstLongOrNull("id")?.toString(),
                source = AppConstants.KICK,
                channelId = channelId,
                channelLogin = streamChannelLogin,
                channelName = streamChannelName,
                playbackUrl = channel?.primitiveOrNull("playback_url") ?: item.primitiveOrNull("playback_url"),
                gameId = categoryId,
                gameSlug = categorySlug,
                gameName = categoryName,
                title = item.primitiveOrNull("session_title") ?: item.primitiveOrNull("title"),
                viewerCount = item.intOrNull("viewer_count") ?: item.intOrNull("viewers"),
                startedAt = normalizeDate(item.primitiveOrNull("start_time") ?: item.primitiveOrNull("created_at")),
                thumbnailUrl = streamThumbnail,
                profileImageUrl = streamProfileImage,
                tags = baseTags.ifEmpty { null },
            ).takeIf { !it.channelLogin.isNullOrBlank() || !it.channelId.isNullOrBlank() }
        }

        val streams = coroutineScope {
            parsed.map { stream ->
                async {
                    val eventTitle = stream.channelId?.let { getChannelEventTitle(it) }
                    if (!eventTitle.isNullOrBlank()) {
                        stream.eventTitle = eventTitle
                        stream.tags = buildList {
                            add(eventTitle)
                            stream.tags?.let { addAll(it) }
                        }.distinct()
                    }
                    stream
                }
            }.awaitAll()
        }
        // Live follows are joined by login. An unmatchable row cannot establish that a follow is offline.
        FollowedLiveResponse(streams, parsed.size == root.size && parsed.all { !it.channelLogin.isNullOrBlank() })
    }

    fun getCachedChannel(channelSlugOrId: String): KickChannelResponse? {
        val normalizedKey = channelSlugOrId.trim().lowercase(Locale.ROOT)
        return channelCache[normalizedKey]?.second
    }

    suspend fun getChannelLinks(channelSlug: String): List<KickChannelLink> {
        return get("https://kick.com/api/v2/channels/${urlEncode(channelSlug.trim())}/links")
    }

    suspend fun getChannel(
        channelSlug: String,
        prefetchBadgeCatalog: Boolean = true,
        forceRefresh: Boolean = false,
    ): KickChannelResponse {
        val channel = loadChannel(channelSlug, forceRefresh)
        if (prefetchBadgeCatalog) {
            badgeCacheScope.launch { prefetchKickBadgeCatalog(channel, forceRefresh = false) }
        }
        return channel
    }

    private suspend fun loadChannel(channelSlug: String, forceRefresh: Boolean): KickChannelResponse {
        val normalizedKey = channelSlug.trim().lowercase(Locale.ROOT)
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            channelCache[normalizedKey]?.let { (cachedAt, cachedChannel) ->
                if (now - cachedAt <= channelCacheTtlMs) {
                    return cachedChannel
                }
            }
        }
        return coalesceChannelRequest(inFlightChannelRequests, normalizedKey) {
            val decoded = json.decodeFromString<KickChannelResponse>(
                getRaw("https://kick.com/api/v2/channels/${urlEncode(channelSlug)}")
            )
            decoded.also { channel ->
                val cachedAt = System.currentTimeMillis()
                channelCache[normalizedKey] = cachedAt to channel
                channel.slug?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }?.let { channelCache[it] = cachedAt to channel }
                channel.id?.toString()?.takeIf { it.isNotBlank() }?.let { channelCache[it] = cachedAt to channel }
                val livestream = channel.livestream
                channelLivestreamCache[normalizedKey] = cachedAt to livestream
                channel.slug?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }?.let { channelLivestreamCache[it] = cachedAt to livestream }
                channel.id?.toString()?.takeIf { it.isNotBlank() }?.let { channelLivestreamCache[it] = cachedAt to livestream }
                if (livestream != null) {
                    val chId = channel.id?.toString() ?: (channel.userId ?: channel.user?.id)?.toString()
                    if (chId != null) {
                        livestreamPrefetchScope.launch {
                            val _ = runCatching { getChannelEventTitle(chId) }
                        }
                    }
                }
                val changed = cacheKickBadgeUrls(channel)
                if (changed) {
                    schedulePersistBadgeCache()
                }
            }
        }
    }

    private fun getFollowedChannelsAuthorizedPage(authHeader: String, cursor: String?, requireComplete: Boolean = false): KickFollowedChannelsPage {
        val url = buildString {
            append(if (requireComplete) "https://kick.com/api/v2/channels/followed-page" else "https://kick.com/api/v2/channels/followed")
            if (!cursor.isNullOrBlank()) {
                append("?cursor=")
                append(urlEncode(cursor))
            }
        }
        val requestBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Android) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/145.0.0.0 Mobile Safari/537.36")
            .header("Origin", "https://kick.com")
            .header("Referer", "https://kick.com/")
            .header("Accept", "application/json, text/plain, */*")
            .header("x-kick-platform", "web")
            .header(AppConstants.HEADER_TOKEN, authHeader)
        return okHttpClient.newCall(requestBuilder.build()).execute().use { response ->
            val body = response.body.boundedString()
            if (!response.isSuccessful) {
                throw IOException("Kick followed auth request failed (${response.code}) for $url: ${body.take(200)}")
            }
            KickFollowSnapshot.parsePage(body, requireComplete)
        }
    }

    suspend fun getUserCardDetails(
        channelSlug: String?,
        userSlug: String,
        knownCreatedAt: String? = null,
    ): KickUserCardDetails = withContext(Dispatchers.IO) {
        val normalizedUserSlug = userSlug.trim()
        if (normalizedUserSlug.isBlank()) return@withContext KickUserCardDetails()

        val contextSlug = channelSlug?.trim()?.takeIf { it.isNotBlank() } ?: normalizedUserSlug
        val card = runCatching {
            json.parseToJsonElement(
                getRaw(
                    "https://kick.com/api/v2/channels/${urlEncode(contextSlug)}/users/${urlEncode(normalizedUserSlug)}",
                    isKickWeb = true,
                )
            ).jsonObject
        }.getOrNull()
        val createdAt = knownCreatedAt ?: (card?.firstPrimitiveOrNull("created_at", "createdAt")
            ?: card?.objOrNull("user")?.firstPrimitiveOrNull("created_at", "createdAt"))?.let(::normalizeDate)
        val followingSince = if (contextSlug.equals(normalizedUserSlug, true)) null else {
            (card?.firstPrimitiveOrNull("following_since", "followed_at", "followedAt")
                ?: card?.objOrNull("user")?.firstPrimitiveOrNull("following_since", "followed_at", "followedAt"))?.let(::normalizeDate)
        }

        KickUserCardDetails(
            createdAt = createdAt,
            followingSince = followingSince
        )
    }

    /**
     * Returns null when the relationship could not be fetched (network failure, non-JSON
     * response). Callers must not read a null result as "not following".
     */
    suspend fun getChannelUserRelationship(
        channelSlug: String,
        userSlug: String,
    ): KickChannelUserRelationship? = withContext(Dispatchers.IO) {
        val normalizedChannelSlug = channelSlug.trim()
        val normalizedUserSlug = userSlug.trim()
        if (normalizedChannelSlug.isBlank() || normalizedUserSlug.isBlank()) {
            return@withContext KickChannelUserRelationship()
        }
        if (normalizedChannelSlug.equals(normalizedUserSlug, ignoreCase = true)) {
            return@withContext KickChannelUserRelationship(
                isChannelOwner = true,
                isModerator = true,
            )
        }
        runCatching {
            val root = json.parseToJsonElement(
                getRaw(
                    "https://kick.com/api/v2/channels/${urlEncode(normalizedChannelSlug)}/users/${urlEncode(normalizedUserSlug)}",
                    isKickWeb = true
                )
            ).jsonObject
            val followingSince = (root.firstPrimitiveOrNull("following_since", "followed_at", "followedAt")
                ?: root.objOrNull("user")?.firstPrimitiveOrNull("following_since", "followed_at", "followedAt"))
                ?.let(::normalizeDate)
            val subscribedFor = root.intOrNull("subscribed_for")
                ?: root.objOrNull("user")?.intOrNull("subscribed_for") ?: 0
            val isModerator = root.firstBooleanOrNull("is_moderator", "isModerator") ?: false
            val isChannelOwner = root.firstBooleanOrNull("is_channel_owner", "isChannelOwner") ?: false
            val bannedObj = root.objOrNull("banned")
            val isBanned = bannedObj != null || root.firstBooleanOrNull("banned") == true
            val banReason = bannedObj?.firstPrimitiveOrNull("reason", "text")

            KickChannelUserRelationship(
                followingSince = followingSince,
                subscribedFor = subscribedFor,
                isModerator = isModerator,
                isChannelOwner = isChannelOwner,
                isBanned = isBanned,
                banReason = banReason,
            )
        }.getOrNull()
    }

    suspend fun canAccessKickSubscriberEmotes(channelSlug: String): Boolean = withContext(Dispatchers.IO) {
        val normalizedSlug = channelSlug.trim()
        if (normalizedSlug.isBlank()) return@withContext false
        val session = kickWebSession()
        if (!hasUsableKickWebsiteSession()) return@withContext false
        val currentLogin = context.tokenPrefs().getString(AppConstants.KICK_USER_LOGIN, null)?.takeIf { it.isNotBlank() }
            ?: context.tokenPrefs().getString(AppConstants.USERNAME, null)?.takeIf { it.isNotBlank() }
        if (currentLogin.equals(normalizedSlug, ignoreCase = true)) {
            return@withContext kickWebSession().sameAuthSession(session)
        }
        val cacheKey = subscriberAccessKey(normalizedSlug.lowercase(Locale.ROOT), session)
        cacheKey?.let(kickSubscriberAccessCache::get)?.let { (cachedAt, cachedValue) ->
            if (System.currentTimeMillis() - cachedAt <= kickSubscriberAccessCacheTtlMs) {
                return@withContext cachedValue && kickWebSession().sameAuthSession(session)
            }
        }
        val raw = fetchKickChannelMe(normalizedSlug, session) ?: return@withContext false
        val root = runCatching { json.parseToJsonElement(raw) }.getOrNull() ?: return@withContext false
        parseKickSubscriberAccess(root)
    }

    private fun parseKickSubscriberAccess(root: JsonElement): Boolean =
        findBooleanRecursive(root, kickSubscriberBoolKeys) == true ||
            findPrimitiveRecursive(root, kickSubscriberStatusKeys)?.equals("active", ignoreCase = true) == true

    suspend fun loadKickNativeEmoteGroups(
        channelSlug: String,
        includeCurrentChannelSubscriberEmotes: Boolean,
    ): List<KickEmoteGroup> = withContext(Dispatchers.IO) {
        val normalizedSlug = channelSlug.trim()
        if (normalizedSlug.isBlank()) {
            return@withContext emptyList()
        }
        val normalizedCurrentSlug = normalizedSlug.lowercase(Locale.ROOT)
        val cacheScope = authScopedCacheKey()
        val cacheKey = "$cacheScope|$normalizedCurrentSlug"
        val cached = kickEmoteCatalogCache[cacheKey]?.takeIf { (cachedAt, _) ->
            System.currentTimeMillis() - cachedAt <= kickEmoteCatalogCacheTtlMs
        }?.second
        val root = cached ?: fetchKickEmoteCatalog(normalizedSlug) ?: return@withContext emptyList()
        if (cacheScope != authScopedCacheKey()) return@withContext emptyList()
        if (cached == null) kickEmoteCatalogCache[cacheKey] = System.currentTimeMillis() to root
        val groups = mutableListOf<KickEmoteGroup>()
        root.forEachIndexed { index, groupElement ->
            val group = groupElement as? JsonObject ?: return@forEachIndexed
            val groupSlug = group.firstPrimitiveOrNull("slug")?.trim()?.lowercase(Locale.ROOT)
            val rawTitle = group.firstPrimitiveOrNull("name")
                ?: group.objOrNull("user")?.firstPrimitiveOrNull("username")
                ?: group.firstPrimitiveOrNull("slug")
                ?: "Kick ${index + 1}"
            val groupId = group.firstPrimitiveOrNull("slug", "id")?.takeIf { it.isNotBlank() } ?: rawTitle
            val isCurrentChannelGroup = groupSlug == normalizedCurrentSlug
            val emotes = group.arrayOrNull("emotes").orEmpty()
            val deduped = LinkedHashMap<String, Emote>()
            emotes.forEach { emoteElement ->
                val emote = emoteElement as? JsonObject ?: return@forEach
                val id = emote.firstPrimitiveOrNull("id")?.takeIf { it.isNotBlank() } ?: return@forEach
                val name = emote.firstPrimitiveOrNull("name")?.takeIf { it.isNotBlank() } ?: return@forEach
                val subscribersOnly = emote["subscribers_only"]?.asBooleanOrNull() == true
                if (subscribersOnly && isCurrentChannelGroup && !includeCurrentChannelSubscriberEmotes) {
                    return@forEach
                }
                deduped.putIfAbsent(
                    name,
                    Emote(
                        name = name,
                        kickId = id,
                        url1x = "https://files.kick.com/emotes/$id/fullsize",
                        url2x = "https://files.kick.com/emotes/$id/fullsize",
                        url3x = "https://files.kick.com/emotes/$id/fullsize",
                        url4x = "https://files.kick.com/emotes/$id/fullsize",
                        isAnimated = true,
                    )
                )
            }
            if (deduped.isNotEmpty()) {
                groups += KickEmoteGroup(
                    id = groupId,
                    title = rawTitle,
                    emotes = deduped.values.toList(),
                )
            }
        }
        groups.sortedWith(
            compareBy<KickEmoteGroup> { group ->
                when {
                    group.id.equals(normalizedCurrentSlug, ignoreCase = true) -> 0
                    group.id.equals("Collectibles", ignoreCase = true) || group.title.equals("Collectibles", ignoreCase = true) -> 1
                    group.title.equals("Global", ignoreCase = true) -> 3
                    group.title.equals("Emojis", ignoreCase = true) || group.id.equals("Emoji", ignoreCase = true) -> 4
                    else -> 2
                }
            }.thenBy { it.title.lowercase(Locale.ROOT) }
        )
    }

    private suspend fun fetchKickEmoteCatalog(slug: String): JsonArray? {
        val url = "https://kick.com/emotes/${urlEncode(slug)}"
        val root = runCatching {
            json.parseToJsonElement(executeKickWebSessionRequest(url, requireAuth = false))
        }.recoverCatching {
            if (it is CancellationException) throw it
            json.parseToJsonElement(getRaw(url, isKickWeb = true))
        }.onFailure {
            if (it is CancellationException) throw it
        }.getOrNull()
        return (root as? JsonArray) ?: (root as? JsonObject)?.arrayOrNull("data")
    }

    fun clearKickEmoteGroupsCache() {
        kickEmoteCatalogCache.clear()
    }

    suspend fun getChannelPointRewards(
        channelSlug: String?,
        channelId: String? = null,
        forceRefresh: Boolean = false,
    ): ChannelPointRewardsResult {
        val requestCacheScope = authScopedCacheKey()
        val cacheKey = listOfNotNull(
            requestCacheScope,
            channelId?.trim()?.takeIf { it.isNotBlank() },
            channelSlug?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }
        ).joinToString("|")
        if (!forceRefresh) {
            channelPointRewardsCache[cacheKey]?.let { (cachedAt, cached) ->
                if (System.currentTimeMillis() - cachedAt <= channelPointRewardsCacheTtlMs) {
                    return cached
                }
            }
        }
        val hasKickWebsiteSession = hasKickWebsiteSessionCookie()
        // Reading the user's points balance requires a genuine kick.com website session
        // (a session_token cookie set by an actual kick.com login, e.g. via
        // Follow-import or a dedicated login). A cookie presence alone is not enough — and an
        // OAuth/integrity `auth-token` cookie is NOT a session and always 401s /points: /me and
        // /points. Gate balance probes on the real-session check so we never spam anonymous 401s.
        val hasRealSession = hasKickWebsiteSession
        val normalizedChannelSlug = channelSlug?.trim()?.takeIf { it.isNotBlank() }
        val normalizedChannelId = channelId?.trim()?.takeIf { it.isNotBlank() }
        val candidates = KickApiCandidateUtils.buildChannelPointRewardCandidates(
            channelSlug = normalizedChannelSlug,
            channelId = normalizedChannelId,
            hasKickWebsiteSession = hasRealSession,
            privateWebAuthUsable = hasRealSession,
        )
        Log.i(
            pointsDebugTag,
            "channel points fetch started slug=${normalizedChannelSlug ?: "<none>"} id=${normalizedChannelId ?: "<none>"} websiteSession=$hasKickWebsiteSession candidates=${candidates.size}",
        )
        var best = ChannelPointRewardsResult()
        for (url in candidates) {
            Log.i(pointsDebugTag, "channel points trying url=$url")
            if (isKickFeatureDebugEnabled()) {
                val cookieHeader = getKickCookieHeader()
                val cookieNames = cookieHeader
                    ?.split(';')
                    ?.map { it.substringBefore('=').trim() }
                    ?.joinToString(",")
                    .orEmpty()
                val auth = cookieHeader?.let { extractKickWebAuthToken(it) }?.takeIf { it.isNotBlank() } != null
                val xsrf = cookieHeader?.let { extractKickXsrfToken(it) }?.takeIf { it.isNotBlank() } != null
                Log.d(pointsDebugTag, "probe-auth url=$url cookies=[$cookieNames] auth=$auth xsrf=$xsrf")
            }
            val rawResult = runCatching {
                executeKickWebSessionRequest(url)
            }
            val raw = rawResult.getOrNull()
            if (raw == null) {
                Log.i(pointsDebugTag, "channel points request failed url=$url error=${rawResult.exceptionOrNull()?.message ?: "unknown"}")
                if (isKickFeatureDebugEnabled()) {
                    Log.d(
                        pointsDebugTag,
                        "rewards url=$url failed=${rawResult.exceptionOrNull()?.message ?: "unknown"}"
                    )
                }
                continue
            }
            val trimmed = raw.trimStart()
            if (trimmed.startsWith("<!DOCTYPE html", ignoreCase = true) || trimmed.startsWith("<html", ignoreCase = true)) {
                if (isKickFeatureDebugEnabled()) {
                    Log.d(pointsDebugTag, "rewards url=$url ignored=html-shell")
                }
                continue
            }
            val root = runCatching { json.parseToJsonElement(raw) }.getOrNull()
            val result = root?.let(::parseChannelPointRewardsResponse)
                ?: runCatching { parseChannelPointRewardsResponse(raw) }.getOrNull()
                ?: continue
            Log.i(
                pointsDebugTag,
                "channel points parsed url=$url balance=${result.balance ?: "null"} rewards=${result.rewards.size} available=${result.available}",
            )
            if (isKickFeatureDebugEnabled()) {
                Log.d(
                    pointsDebugTag,
                    "rewards url=$url topLevel=${summarizeTopLevelKeys(root)} rewards=${result.rewards.size} available=${result.available} balance=${result.balance ?: "null"} balanceKeys=${findBalanceKeyPaths(root).take(6)} sample=${extractRewardsSample(root)} raw=${raw.compactDebugSnippet()}"
                )
            }
            best = best.merge(result)
            if (KickApiCandidateUtils.shouldStopChannelPointFetch(best.rewards.size, best.available)) {
                break
            }
        }
        if (requestCacheScope != authScopedCacheKey()) return ChannelPointRewardsResult()
        return best.also { result ->
            Log.i(
                pointsDebugTag,
                "channel points fetch finished slug=${normalizedChannelSlug ?: "<none>"} id=${normalizedChannelId ?: "<none>"} balance=${result.balance ?: "null"} rewards=${result.rewards.size} available=${result.available}",
            )
            channelPointRewardsCache[cacheKey] = System.currentTimeMillis() to result
        }
    }

    suspend fun getKickEventSubscriptions(
        networkLibrary: String?,
        broadcasterUserId: Long? = null,
    ): List<KickEventSubscription> = withContext(Dispatchers.IO) {
        val accessToken = requireKickAccessToken(networkLibrary)
        kickOfficialApiClient.getEventSubscriptions(accessToken, broadcasterUserId)
    }

    suspend fun createKickEventSubscriptions(
        networkLibrary: String?,
        events: List<KickEventSubscriptionRequestItem>,
        broadcasterUserId: Long? = null,
        method: String = "webhook",
    ): List<KickEventSubscriptionCreateResult> = withContext(Dispatchers.IO) {
        KickOfficialApiValidationUtils.validateEventSubscriptionCreate(events)
        val accessToken = requireKickAccessToken(networkLibrary)
        kickOfficialApiClient.createEventSubscriptions(
            accessToken = accessToken,
            events = events,
            broadcasterUserId = broadcasterUserId,
            method = method,
        )
    }

    suspend fun deleteKickEventSubscriptions(
        networkLibrary: String?,
        ids: List<String>,
    ) = withContext(Dispatchers.IO) {
        val normalizedIds = ids.map(String::trim).filter(String::isNotBlank)
        require(normalizedIds.isNotEmpty()) { "Select at least one event subscription." }
        val accessToken = requireKickAccessToken(networkLibrary)
        kickOfficialApiClient.deleteEventSubscriptions(accessToken, normalizedIds)
    }

    suspend fun deleteOfficialChatMessage(
        networkLibrary: String?,
        messageId: String,
    ) = withContext(Dispatchers.IO) {
        val normalizedMessageId = messageId.trim()
        require(normalizedMessageId.isNotBlank()) { "Message id is required." }
        val accessToken = requireKickAccessToken(networkLibrary)
        kickOfficialApiClient.deleteChatMessage(accessToken, normalizedMessageId)
    }

    suspend fun banOfficialUser(
        networkLibrary: String?,
        broadcasterUserId: Long,
        targetUserId: Long,
        // Kick official API POST /public/v1/moderation/bans: duration is in MINUTES (1..10080).
        durationMinutes: Int? = null,
        reason: String? = null,
    ) = withContext(Dispatchers.IO) {
        val accessToken = requireKickAccessToken(networkLibrary)
        kickOfficialApiClient.postModerationBan(
            accessToken = accessToken,
            request = KickOfficialModerationBanRequest(
                broadcasterUserId = broadcasterUserId,
                userId = targetUserId,
                duration = durationMinutes,
                reason = reason?.trim()?.takeIf { it.isNotBlank() },
            )
        )
    }

    suspend fun unbanOfficialUser(
        networkLibrary: String?,
        broadcasterUserId: Long,
        targetUserId: Long,
    ) = withContext(Dispatchers.IO) {
        val accessToken = requireKickAccessToken(networkLibrary)
        kickOfficialApiClient.deleteModerationBan(
            accessToken = accessToken,
            request = KickOfficialModerationDeleteBanRequest(
                broadcasterUserId = broadcasterUserId,
                userId = targetUserId,
            )
        )
    }

    suspend fun getOfficialChannels(
        networkLibrary: String?,
        broadcasterUserIds: List<Long>? = null,
        slugs: List<String>? = null,
    ): List<KickOfficialChannel> = withContext(Dispatchers.IO) {
        val accessToken = requireKickAccessToken(networkLibrary)
        kickOfficialApiClient.getChannels(
            accessToken = accessToken,
            broadcasterUserIds = broadcasterUserIds,
            slugs = slugs,
        )
    }

    suspend fun resolveUserIdBySlug(networkLibrary: String?, slug: String): Long? = withContext(Dispatchers.IO) {
        val normalizedSlug = slug.trim().removePrefix("@").lowercase(Locale.ROOT)
        if (normalizedSlug.isBlank()) return@withContext null
        val token = runCatching { requireKickAccessToken(networkLibrary) }.getOrNull()
        if (!token.isNullOrBlank()) {
            runCatching {
                kickOfficialApiClient.getChannels(accessToken = token, slugs = listOf(normalizedSlug))
                    .firstOrNull()?.broadcasterUserId
            }.getOrNull()?.let { return@withContext it }
        }
        runCatching {
            val channel = getChannel(normalizedSlug)
            channel.userId ?: channel.user?.id ?: channel.id
        }.getOrNull()
    }

    suspend fun deleteKickChatMessage(
        chatroomId: String,
        messageId: String,
    ) = withContext(Dispatchers.IO) {
        val cid = chatroomId.trim().takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("chatroomId is required")
        val mid = messageId.trim().takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("messageId is required")
        val url = "https://kick.com/api/v2/chatrooms/$cid/messages/$mid"
        if (AuthStateHelper.isKickGoogleSession(context)) {
            val mobileToken = context.tokenPrefs().getString(AppConstants.KICK_ACCESS_TOKEN, null)
                ?.removePrefix("Bearer ")?.trim()?.takeIf { it.isNotBlank() }
                ?: throw IOException("Kick login is required.")
            val request = createKickMobileRequestBuilder(url, mobileToken)
                .delete()
                .build()
            okHttpClient.newCall(request).execute().use { response ->
                if (response.code == 401) throw KickAuthRequestException.HttpFailure(401)
                if (!response.isSuccessful && response.code != 404) {
                    throw IOException(parseKickMobileError(response.code, response.body.boundedString()))
                }
            }
        } else {
            executeKickWebSessionRequest(url, method = "DELETE")
        }
    }

    suspend fun banKickChannelUser(
        channelSlug: String,
        targetUsername: String,
        permanent: Boolean = true,
        durationMinutes: Int? = null,
        reason: String? = null,
    ) = withContext(Dispatchers.IO) {
        val slug = channelSlug.trim().takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("channelSlug is required")
        val username = targetUsername.trim().takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("targetUsername is required")
        val payload = JSONObject().apply {
            put("banned_username", username)
            put("permanent", permanent)
            if (!reason.isNullOrBlank()) {
                put("reason", reason)
            }
            if (!permanent && durationMinutes != null && durationMinutes > 0) {
                // kick.com web sends duration in MINUTES (its Timeout listener posts {duration: minutes}).
                put("duration", durationMinutes)
            }
        }.toString()
        val url = "https://kick.com/api/v2/channels/${urlEncode(slug)}/bans"
        if (AuthStateHelper.isKickGoogleSession(context)) {
            val mobileToken = context.tokenPrefs().getString(AppConstants.KICK_ACCESS_TOKEN, null)
                ?.removePrefix("Bearer ")?.trim()?.takeIf { it.isNotBlank() }
                ?: throw IOException("Kick login is required.")
            val request = createKickMobileRequestBuilder(url, mobileToken)
                .header("Content-Type", "application/json")
                .post(payload.toRequestBody("application/json".toMediaTypeOrNull()))
                .build()
            okHttpClient.newCall(request).execute().use { response ->
                if (response.code == 401) throw KickAuthRequestException.HttpFailure(401)
                if (!response.isSuccessful) {
                    throw IOException(parseKickMobileError(response.code, response.body.boundedString()))
                }
            }
        } else {
            executeKickWebSessionRequest(url, body = payload, post = true)
        }
    }

    /**
     * Executes a native Kick chat command (what kick.com web runs when you type a
     * "/" command in chat), e.g. command="slow", parameter="on 30".
     * Endpoint and payload verified against kick.com web frontend:
     * POST api/v2/channels/{slug}/chat-commands, JSON {command: "<word>", parameter?: "<rest>"}.
     */
    suspend fun sendKickChatCommand(
        channelSlug: String,
        command: String,
        parameter: String? = null,
    ) = withContext(Dispatchers.IO) {
        val slug = channelSlug.trim().takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("channelSlug is required")
        val commandName = command.trim().removePrefix("/").lowercase().takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("command is required")
        val payload = JSONObject().apply {
            put("command", commandName)
            if (!parameter.isNullOrBlank()) {
                put("parameter", parameter)
            }
        }.toString()
        val url = "https://kick.com/api/v2/channels/${urlEncode(slug)}/chat-commands"
        if (AuthStateHelper.isKickGoogleSession(context)) {
            val mobileToken = context.tokenPrefs().getString(AppConstants.KICK_ACCESS_TOKEN, null)
                ?.removePrefix("Bearer ")?.trim()?.takeIf { it.isNotBlank() }
                ?: throw IOException("Kick login is required.")
            val request = createKickMobileRequestBuilder(url, mobileToken)
                .header("Content-Type", "application/json")
                .post(payload.toRequestBody("application/json".toMediaTypeOrNull()))
                .build()
            okHttpClient.newCall(request).execute().use { response ->
                if (response.code == 401) throw KickAuthRequestException.HttpFailure(401)
                if (!response.isSuccessful) {
                    val errorBody = response.body.boundedString()
                    if (BuildConfig.DEBUG) {
                        Log.i(tag, "chat-commands HTTP ${response.code} payload=$payload body=${errorBody.take(600)}")
                    }
                    throw IOException(kickChatCommandHttpError(response.code, errorBody))
                }
            }
        } else {
            executeKickWebSessionRequest(url, body = payload, post = true)
        }
    }

    private fun kickChatCommandHttpError(responseCode: Int, responseBody: String): String {
        return runCatching {
            val root = JSONObject(responseBody)
            val message = root.optString("message")
            val errors = root.optJSONObject("errors")
            val details = errors?.let { json ->
                json.keys().asSequence().mapNotNull { key ->
                    val value = json.optJSONArray(key)?.let { array ->
                        (0 until array.length()).joinToString(", ") { index -> array.optString(index) }
                    } ?: json.optString(key).takeIf { it.isNotBlank() }
                    value?.let { "$key: $it" }
                }.joinToString("; ")
            }
            buildString {
                append("HTTP $responseCode")
                if (message.isNotBlank()) append(" - $message")
                if (!details.isNullOrBlank()) append(" [$details]")
            }
        }.getOrNull() ?: "HTTP $responseCode: $responseBody"
    }

    /**
     * Updates channel chat modes (emote-only, sub-only, followers-only, slow mode).
     * Verified from kick.com web: PATCH api/v1/channels/{channelId}/chat/settings
     * with nested objects; emotes_only_mode / subscribers_only_mode carry {"enabled"},
     * slow_mode and followers_only_mode also carry duration_seconds (followers
     * seconds = minutes*60, or 1 when minutes are 0 — exactly what web sends).
     */
    suspend fun updateKickChatSettings(
        channelId: String,
        emotesMode: Boolean? = null,
        subscribersMode: Boolean? = null,
        followersMode: Boolean? = null,
        followingMinDurationMinutes: Int? = null,
        slowMode: Boolean? = null,
        messageIntervalSeconds: Int? = null,
    ) = withContext(Dispatchers.IO) {
        val id = channelId.trim().takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("channelId is required")
        val payload = JSONObject().apply {
            emotesMode?.let { put("emotes_only_mode", JSONObject().put("enabled", it)) }
            subscribersMode?.let { put("subscribers_only_mode", JSONObject().put("enabled", it)) }
            followersMode?.let {
                val minutes = followingMinDurationMinutes ?: 0
                val seconds = if (minutes > 0) minutes * 60 else 1
                put(
                    "followers_only_mode",
                    JSONObject().put("enabled", it).put("duration_seconds", seconds),
                )
            }
            slowMode?.let {
                put(
                    "slow_mode",
                    JSONObject().put("enabled", it).put("duration_seconds", messageIntervalSeconds ?: 1),
                )
            }
        }
        require(payload.length() > 0) { "chat settings payload is empty" }
        Log.i(tag, "chat settings PATCH payload=$payload")
        executeKickWebSessionRequest(
            url = "https://web.kick.com/api/v1/channels/${urlEncode(id)}/chat/settings",
            body = payload.toString(),
            method = "PATCH",
        ).let { }
    }

    /**
     * Sets the live stream title. Verified from kick.com web: PATCH
     * api/v2/channels/{slug}/stream-info with {"stream_title": "..."}. Requires a live stream.
     */
    suspend fun updateKickStreamTitle(
        channelSlug: String,
        streamTitle: String,
    ) = withContext(Dispatchers.IO) {
        val slug = channelSlug.trim().takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("channelSlug is required")
        val title = streamTitle.trim().takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("streamTitle is required")
        val payload = JSONObject().apply { put("stream_title", title) }.toString()
        val url = "https://kick.com/api/v2/channels/${urlEncode(slug)}/stream-info"
        if (AuthStateHelper.isKickGoogleSession(context)) {
            val mobileToken = context.tokenPrefs().getString(AppConstants.KICK_ACCESS_TOKEN, null)
                ?.removePrefix("Bearer ")?.trim()?.takeIf { it.isNotBlank() }
                ?: throw IOException("Kick login is required.")
            val request = createKickMobileRequestBuilder(url, mobileToken)
                .header("Content-Type", "application/json")
                .patch(payload.toRequestBody("application/json".toMediaTypeOrNull()))
                .build()
            okHttpClient.newCall(request).execute().use { response ->
                if (response.code == 401) throw KickAuthRequestException.HttpFailure(401)
                if (!response.isSuccessful) {
                    throw IOException(kickChatCommandHttpError(response.code, response.body.boundedString()))
                }
            }
        } else {
            executeKickWebSessionRequest(url, body = payload, method = "PATCH")
        }.let { }
    }

    /**
     * Adds or removes a community role (moderator, vip, og). Verified from kick.com web:
     * POST api/internal/v1/channels/{slug}/community/{role}s {"username": ...} to add,
     * DELETE api/internal/v1/channels/{slug}/community/{role}s/{username} to remove.
     */
    private fun kickCommunityRole(role: String): String {
        return role.trim().lowercase().takeIf { it == "moderator" || it == "vip" || it == "og" }
            ?: throw IllegalArgumentException("unsupported community role")
    }

    suspend fun addKickChannelCommunityRole(
        channelSlug: String,
        role: String,
        username: String,
    ) = withContext(Dispatchers.IO) {
        val slug = channelSlug.trim().takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("channelSlug is required")
        val normalizedRole = kickCommunityRole(role)
        val target = username.trim().removePrefix("@")
        require(target.isNotBlank()) { "username is required" }
        val payload = JSONObject().apply { put("username", target) }.toString()
        val url = "https://kick.com/api/internal/v1/channels/${urlEncode(slug)}/community/${normalizedRole}s"
        if (AuthStateHelper.isKickGoogleSession(context)) {
            val mobileToken = context.tokenPrefs().getString(AppConstants.KICK_ACCESS_TOKEN, null)
                ?.removePrefix("Bearer ")?.trim()?.takeIf { it.isNotBlank() }
                ?: throw IOException("Kick login is required.")
            val request = createKickMobileRequestBuilder(url, mobileToken)
                .header("Content-Type", "application/json")
                .post(payload.toRequestBody("application/json".toMediaTypeOrNull()))
                .build()
            okHttpClient.newCall(request).execute().use { response ->
                if (response.code == 401) throw KickAuthRequestException.HttpFailure(401)
                if (!response.isSuccessful) {
                    throw IOException(kickChatCommandHttpError(response.code, response.body.boundedString()))
                }
            }
        } else {
            executeKickWebSessionRequest(url, body = payload, post = true)
        }.let { }
    }

    suspend fun removeKickChannelCommunityRole(
        channelSlug: String,
        role: String,
        username: String,
    ) = withContext(Dispatchers.IO) {
        val slug = channelSlug.trim().takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("channelSlug is required")
        val normalizedRole = kickCommunityRole(role)
        val target = username.trim().removePrefix("@")
        require(target.isNotBlank()) { "username is required" }
        val url = "https://kick.com/api/internal/v1/channels/${urlEncode(slug)}/community/${normalizedRole}s/${urlEncode(target)}"
        if (AuthStateHelper.isKickGoogleSession(context)) {
            val mobileToken = context.tokenPrefs().getString(AppConstants.KICK_ACCESS_TOKEN, null)
                ?.removePrefix("Bearer ")?.trim()?.takeIf { it.isNotBlank() }
                ?: throw IOException("Kick login is required.")
            val request = createKickMobileRequestBuilder(url, mobileToken)
                .delete()
                .build()
            okHttpClient.newCall(request).execute().use { response ->
                if (response.code == 401) throw KickAuthRequestException.HttpFailure(401)
                if (!response.isSuccessful && response.code != 404) {
                    throw IOException(kickChatCommandHttpError(response.code, response.body.boundedString()))
                }
            }
        } else {
            executeKickWebSessionRequest(url, method = "DELETE")
        }.let { }
    }

    suspend fun unbanKickChannelUser(
        channelSlug: String,
        targetUserIdOrUsername: String,
    ) = withContext(Dispatchers.IO) {
        val slug = channelSlug.trim().takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("channelSlug is required")
        val target = targetUserIdOrUsername.trim().takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("target is required")
        val url = "https://kick.com/api/v2/channels/${urlEncode(slug)}/bans/${urlEncode(target)}"
        if (AuthStateHelper.isKickGoogleSession(context)) {
            val mobileToken = context.tokenPrefs().getString(AppConstants.KICK_ACCESS_TOKEN, null)
                ?.removePrefix("Bearer ")?.trim()?.takeIf { it.isNotBlank() }
                ?: throw IOException("Kick login is required.")
            val request = createKickMobileRequestBuilder(url, mobileToken)
                .delete()
                .build()
            okHttpClient.newCall(request).execute().use { response ->
                if (response.code == 401) throw KickAuthRequestException.HttpFailure(401)
                if (!response.isSuccessful && response.code != 404) {
                    throw IOException(parseKickMobileError(response.code, response.body.boundedString()))
                }
            }
        } else {
            executeKickWebSessionRequest(url, method = "DELETE")
        }
    }

    private fun createKickMobileRequestBuilder(url: String, mobileToken: String): Request.Builder {
        val cleanToken = mobileToken.removePrefix("Bearer ").trim()
        return Request.Builder()
            .url(url)
            .header("User-Agent", KICK_MOBILE_USER_AGENT)
            .header("Accept", "application/json")
            .header("Authorization", "Bearer $cleanToken")
            .header("x-app-platform", "Android")
            .header("x-app-version", KICK_MOBILE_APP_VERSION)
            .header("x-kick-app", "mobile")
            .header("x-req-trace", "1e3c5f7a9b2d4c8f918a723eafbd10d2")
    }

    private fun parseKickMobileError(responseCode: Int, responseBody: String): String {
        return runCatching {
            JSONObject(responseBody).optString("message").takeIf { it.isNotBlank() }
        }.getOrNull() ?: "HTTP $responseCode: $responseBody"
    }

    suspend fun getOfficialChannelRewards(networkLibrary: String?): List<KickOfficialReward> = withContext(Dispatchers.IO) {
        val accessToken = requireKickAccessToken(networkLibrary)
        kickOfficialApiClient.getChannelRewards(accessToken)
    }

    suspend fun createOfficialChannelReward(
        networkLibrary: String?,
        input: KickOfficialRewardCreateRequest,
    ): KickOfficialReward = withContext(Dispatchers.IO) {
        KickOfficialApiValidationUtils.validateCreateReward(input)
        val accessToken = requireKickAccessToken(networkLibrary)
        kickOfficialApiClient.createChannelReward(accessToken, input)
    }

    suspend fun updateOfficialChannelReward(
        networkLibrary: String?,
        rewardId: String,
        input: KickOfficialRewardUpdateRequest,
    ): KickOfficialReward = withContext(Dispatchers.IO) {
        KickOfficialApiValidationUtils.validateUpdateReward(input)
        val accessToken = requireKickAccessToken(networkLibrary)
        kickOfficialApiClient.updateChannelReward(accessToken, rewardId, input)
    }

    suspend fun deleteOfficialChannelReward(
        networkLibrary: String?,
        rewardId: String,
    ) = withContext(Dispatchers.IO) {
        val accessToken = requireKickAccessToken(networkLibrary)
        kickOfficialApiClient.deleteChannelReward(accessToken, rewardId)
    }

    suspend fun getOfficialRewardRedemptions(
        networkLibrary: String?,
        rewardId: String? = null,
        status: String? = null,
        ids: List<String>? = null,
        cursor: String? = null,
    ): KickRewardRedemptionsPage = withContext(Dispatchers.IO) {
        val normalizedIds = ids?.map(String::trim)?.filter(String::isNotBlank).orEmpty()
        require(normalizedIds.isEmpty() || (rewardId.isNullOrBlank() && status.isNullOrBlank() && cursor.isNullOrBlank())) {
            "Redemption id lookups cannot be combined with other filters."
        }
        status?.let {
            require(it in KickOfficialApiValidationUtils.REDEMPTION_STATUSES) {
                "Unsupported redemption status."
            }
        }
        val accessToken = requireKickAccessToken(networkLibrary)
        kickOfficialApiClient.getRewardRedemptions(
            accessToken = accessToken,
            rewardId = rewardId,
            status = status,
            ids = normalizedIds,
            cursor = cursor,
        )
    }

    suspend fun acceptOfficialRewardRedemptions(
        networkLibrary: String?,
        ids: List<String>,
    ): List<KickRewardRedemptionActionFailure> = withContext(Dispatchers.IO) {
        val normalizedIds = ids.map(String::trim).filter(String::isNotBlank)
        KickOfficialApiValidationUtils.validateRedemptionActionIds(normalizedIds)
        val accessToken = requireKickAccessToken(networkLibrary)
        kickOfficialApiClient.acceptRewardRedemptions(accessToken, normalizedIds)
    }

    suspend fun rejectOfficialRewardRedemptions(
        networkLibrary: String?,
        ids: List<String>,
    ): List<KickRewardRedemptionActionFailure> = withContext(Dispatchers.IO) {
        val normalizedIds = ids.map(String::trim).filter(String::isNotBlank)
        KickOfficialApiValidationUtils.validateRedemptionActionIds(normalizedIds)
        val accessToken = requireKickAccessToken(networkLibrary)
        kickOfficialApiClient.rejectRewardRedemptions(accessToken, normalizedIds)
    }

    fun parsePinnedGiftUpdate(eventName: String?, messageJson: String): PinnedGiftUpdate? {
        return KickFeatureParsingUtils.parsePinnedGiftUpdate(eventName, messageJson)
    }

    fun parseRealtimeRoomStateUpdate(eventName: String?, messageJson: String): RoomState? {
        val root = runCatching { json.parseToJsonElement(messageJson) }.getOrNull() ?: return null
        val roomState = parseKickRoomState(root) ?: return null
        if (roomState.emote == null &&
            roomState.followers == null &&
            roomState.unique == null &&
            roomState.slow == null &&
            roomState.subs == null
        ) {
            return null
        }
        if (isKickFeatureDebugEnabled()) {
            Log.d(featureDebugTag, "roomState realtime event=${eventName ?: "null"} parsed=${roomState.toDebugString()}")
        }
        return roomState
    }

    fun shouldRefreshRoomStateFromRealtimeEvent(eventName: String?, messageJson: String): Boolean {
        return realtimeEventParsers.shouldRefreshRoomStateFromRealtimeEvent(eventName, messageJson)
    }

    fun parseKickRealtimeEvent(
        eventName: String?,
        messageJson: String,
        chatScopeId: String? = null,
    ): KickRealtimeParsedEvent? {
        val normalizedEvent = eventName?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (normalizedEvent.isBlank()) {
            return null
        }
        return when (normalizedEvent) {
            "chat.message.sent" -> {
                val event = decodeKickOfficialRealtimePayload<KickOfficialChatMessageSentEvent>(messageJson) ?: return null
                val kickMessage = officialChatEventToKickMessage(event)
                KickRealtimeParsedEvent(
                    chatMessage = toChatMessage(kickMessage, eventName, chatScopeId)
                )
            }
            "chatmessageevent", "app\\events\\chatmessageevent" -> {
                val message = runCatching { json.decodeFromString<KickMessage>(messageJson) }.getOrNull() ?: return null
                KickRealtimeParsedEvent(chatMessage = toChatMessage(message, eventName, chatScopeId))
            }
            "channel.subscription.gifts" -> {
                val event = decodeKickOfficialRealtimePayload<KickOfficialChannelSubscriptionGiftsEvent>(messageJson) ?: return null
                val gifter = event.gifter ?: event.subscriber
                val gifterName = gifter?.username ?: gifter?.channelSlug ?: return null
                val gifteeNames = event.giftees.mapNotNull { it.username?.takeIf(String::isNotBlank) ?: it.channelSlug?.takeIf(String::isNotBlank) }
                val (communityMsg, allMessages) = buildKickSubscriptionGiftMessages(
                    gifterName = gifterName,
                    gifterColor = gifter?.identity?.usernameColor,
                    gifterUserId = gifter?.userId?.toString(),
                    gifterUserLogin = gifter?.channelSlug,
                    gifteeNames = gifteeNames,
                    giftCount = gifteeNames.size.coerceAtLeast(1),
                    createdAt = event.createdAt,
                    rawPayload = messageJson,
                )
                KickRealtimeParsedEvent(
                    chatMessage = communityMsg,
                    chatMessages = allMessages,
                    giftTrain = event.toGiftTrainSnapshot(),
                )
            }
            "channel.subscription.new" -> {
                val event = decodeKickOfficialRealtimePayload<KickOfficialChannelSubscriptionEvent>(messageJson) ?: return null
                val subscriberName = event.subscriber?.username ?: event.subscriber?.channelSlug ?: return null
                val message = if ((event.duration ?: 0) > 1) {
                    context.getString(R.string.kick_subscribed_for_months_notice, subscriberName, event.duration ?: 1)
                } else {
                    context.getString(R.string.kick_subscribed_notice, subscriberName)
                }
                KickRealtimeParsedEvent(chatMessage = createKickNoticeMessage(message, event.createdAt))
            }
            "channel.subscription.renewal" -> {
                val event = decodeKickOfficialRealtimePayload<KickOfficialChannelSubscriptionEvent>(messageJson) ?: return null
                val subscriberName = event.subscriber?.username ?: event.subscriber?.channelSlug ?: return null
                val message = if ((event.duration ?: 0) > 1) {
                    context.getString(R.string.kick_renewed_sub_for_months_notice, subscriberName, event.duration ?: 1)
                } else {
                    context.getString(R.string.kick_renewed_sub_notice, subscriberName)
                }
                KickRealtimeParsedEvent(chatMessage = createKickNoticeMessage(message, event.createdAt))
            }
            "channel.followed" -> {
                val event = decodeKickOfficialRealtimePayload<KickOfficialChannelFollowedEvent>(messageJson) ?: return null
                val followerName = event.follower?.username ?: event.follower?.channelSlug ?: return null
                val broadcasterName = event.broadcaster?.username ?: event.broadcaster?.channelSlug ?: return null
                KickRealtimeParsedEvent(
                    chatMessage = createKickNoticeMessage(
                        context.getString(R.string.kick_followed_notice, followerName, broadcasterName),
                        event.createdAt,
                    )
                )
            }
            "moderation.banned" -> {
                val event = decodeKickOfficialRealtimePayload<KickOfficialModerationBannedEvent>(messageJson) ?: return null
                val kickMessage = officialModerationEventToKickMessage(event)
                val targetUser = event.bannedUser
                KickRealtimeParsedEvent(
                    chatMessage = toChatMessage(kickMessage, eventName, chatScopeId),
                    clearTargetUserId = targetUser?.userId?.toString(),
                    clearTargetUserLogin = targetUser?.channelSlug,
                    clearTargetUserName = targetUser?.username,
                )
            }
            "channel.reward.redemption.updated" -> {
                val event = decodeKickOfficialRealtimePayload<KickOfficialRewardRedemptionUpdatedEvent>(messageJson) ?: return null
                val reward = event.reward ?: return null
                val redeemer = event.redeemer ?: return null
                KickRealtimeParsedEvent(
                    chatMessage = ChatMessage(
                        userId = redeemer.userId?.toString(),
                        userLogin = redeemer.channelSlug,
                        userName = redeemer.username,
                        message = event.redemption?.userInput?.takeIf { it.isNotBlank() },
                        reward = ChannelPointReward(
                            id = reward.id,
                            title = reward.title,
                            cost = reward.cost,
                            backgroundColor = reward.backgroundColor,
                            isEnabled = reward.isEnabled,
                            isUserInputRequired = reward.isUserInputRequired,
                            prompt = reward.description,
                        ),
                        timestamp = event.redemption?.redeemedAt?.let(KickApiHelper::parseIso8601DateUTC),
                        fullMsg = messageJson,
                    )
                )
            }
            "rewardredeemedevent" -> {
                val root = runCatching { json.parseToJsonElement(messageJson).jsonObject }.getOrNull() ?: return null
                val rewardTitle = root.primitiveOrNull("reward_title") ?: return null
                val userId = root.primitiveOrNull("user_id")
                val channelId = root.primitiveOrNull("channel_id")
                val username = root.primitiveOrNull("username")
                val userInput = root.primitiveOrNull("user_input")?.takeIf { it.isNotBlank() }
                val backgroundColor = root.primitiveOrNull("reward_background_color")
                val systemMessage = username?.let { context.getString(R.string.user_redeemed, it, rewardTitle) }
                    ?: context.getString(R.string.redeemed, rewardTitle)
                KickRealtimeParsedEvent(
                    chatMessage = ChatMessage(
                        id = buildString {
                            append("kick_reward_redeemed:")
                            append(userId ?: "unknown")
                            append(':')
                            append(rewardTitle)
                            append(':')
                            append(channelId ?: "unknown")
                        },
                        userId = userId,
                        userName = username,
                        message = userInput,
                        systemMsg = systemMessage,
                        msgId = "kick_usernotice",
                        reward = ChannelPointReward(
                            title = rewardTitle,
                            backgroundColor = backgroundColor,
                        ),
                        fullMsg = messageJson,
                    )
                )
            }
            "livestream.status.updated" -> {
                val event = decodeKickOfficialRealtimePayload<KickOfficialLivestreamStatusUpdatedEvent>(messageJson) ?: return null
                val title = event.title ?: event.broadcaster?.username ?: return null
                val message = if (event.isLive == true) {
                    context.getString(R.string.kick_livestream_started_notice, title)
                } else {
                    context.getString(R.string.kick_livestream_ended_notice, title)
                }
                KickRealtimeParsedEvent(
                    chatMessage = createKickNoticeMessage(message, event.startedAt ?: event.endedAt)
                )
            }
            "livestream.metadata.updated" -> {
                val event = decodeKickOfficialRealtimePayload<KickOfficialLivestreamMetadataUpdatedEvent>(messageJson) ?: return null
                val title = event.metadata?.title ?: event.broadcaster?.username ?: return null
                val category = event.metadata?.category?.name
                val message = if (!category.isNullOrBlank()) {
                    context.getString(R.string.kick_livestream_metadata_notice_with_category, title, category)
                } else {
                    context.getString(R.string.kick_livestream_metadata_notice, title)
                }
                KickRealtimeParsedEvent(chatMessage = createKickNoticeMessage(message))
            }
            "kicks.gifted" -> {
                val event = decodeKickOfficialRealtimePayload<KickOfficialKicksGiftedEvent>(messageJson) ?: return null
                val senderName = event.sender?.username ?: event.sender?.channelSlug ?: return null
                val amount = (event.giftedAmount ?: event.amount)?.takeIf { it > 0 } ?: return null
                val recipientName = event.recipient?.username ?: event.recipient?.channelSlug
                val donorMessage = event.message ?: event.content
                val chatMessage = buildKickKicksDonationMessage(
                    senderName = senderName,
                    senderColor = event.sender?.identity?.usernameColor,
                    senderUserId = event.sender?.userId?.toString(),
                    senderUserLogin = event.sender?.channelSlug,
                    amount = amount,
                    recipientName = recipientName,
                    donorMessage = donorMessage,
                    createdAt = event.createdAt,
                    rawPayload = messageJson,
                )
                KickRealtimeParsedEvent(chatMessage = chatMessage)
            }
            "kicksgifted" -> {
                val root = runCatching { json.parseToJsonElement(messageJson).jsonObject }.getOrNull() ?: return null
                val sender = (root["sender"] as? JsonObject)
                val gift = (root["gift"] as? JsonObject)
                val senderName = sender?.primitiveOrNull("username")
                    ?: sender?.primitiveOrNull("channel_slug")
                    ?: sender?.primitiveOrNull("slug")
                    ?: return null
                val amount = (gift?.firstLongOrNull("amount", "gift_amount", "kicks")
                    ?: root.firstLongOrNull("amount", "gifted_amount", "kicks"))?.takeIf { it > 0 }
                    ?: return null
                val donorMessage = root.firstPrimitiveOrNull("message", "content", "pinned_message")
                    ?: gift?.firstPrimitiveOrNull("message", "content")
                val userColor = sender?.firstPrimitiveOrNull("username_color", "color")
                    ?: (sender?.get("identity") as? JsonObject)?.firstPrimitiveOrNull("username_color", "color")
                val recipient = (root["recipient"] as? JsonObject)
                val recipientName = recipient?.primitiveOrNull("username") ?: recipient?.primitiveOrNull("slug")
                val createdAt = root.primitiveOrNull("created_at")
                val senderId = sender?.firstPrimitiveOrNull("id", "user_id")
                val chatMessage = buildKickKicksDonationMessage(
                    senderName = senderName,
                    senderColor = userColor,
                    senderUserId = senderId,
                    senderUserLogin = sender?.firstPrimitiveOrNull("slug", "channel_slug"),
                    amount = amount,
                    recipientName = recipientName,
                    donorMessage = donorMessage,
                    createdAt = createdAt,
                    rawPayload = messageJson,
                )
                KickRealtimeParsedEvent(chatMessage = chatMessage)
            }
            "giftedsubscriptionsevent",
            "app\\events\\giftedsubscriptionsevent",
            "luckuserswhogotgiftsubscriptionsevent",
            "luckyuserswhogotgiftsubscriptionsevent",
            "app\\events\\luckyuserswhogotgiftsubscriptionsevent" -> {
                val root = runCatching { json.parseToJsonElement(messageJson).jsonObject }.getOrNull() ?: return null
                val gifterName = root.firstPrimitiveOrNull("gifter_username", "gifterUsername", "username") ?: return null
                val gifterColor = root.firstPrimitiveOrNull("gifter_color", "username_color", "color")
                    ?: (root["gifter"] as? JsonObject)?.firstPrimitiveOrNull("username_color", "color")
                val giftedUsernames = root.arrayOrNull("gifted_usernames")
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
                    ?: root.arrayOrNull("usernames")
                        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank) }
                        .orEmpty()
                val giftCount = giftedUsernames.size.coerceAtLeast(
                    root.firstLongOrNull("count", "gifted_count", "gifts_count", "quantity")?.toInt() ?: 1
                )
                val (communityMsg, allMessages) = buildKickSubscriptionGiftMessages(
                    gifterName = gifterName,
                    gifterColor = gifterColor,
                    gifteeNames = giftedUsernames,
                    giftCount = giftCount,
                    createdAt = root.primitiveOrNull("created_at"),
                    rawPayload = messageJson,
                )
                KickRealtimeParsedEvent(
                    chatMessage = communityMsg,
                    chatMessages = allMessages,
                    giftTrain = KickGiftTrainSnapshot(
                        gifterName = gifterName,
                        giftees = giftedUsernames,
                        gifterColor = gifterColor,
                    ),
                )
            }
            "subscriptionevent",
            "app\\events\\subscriptionevent" -> {
                val root = runCatching { json.parseToJsonElement(messageJson).jsonObject }.getOrNull() ?: return null
                val username = root.firstPrimitiveOrNull("username", "subscriber_username") ?: return null
                val months = root.firstLongOrNull("months", "duration", "months_subscribed")?.toInt()
                val message = if (months != null && months > 1) {
                    context.getString(R.string.kick_subscribed_for_months_notice, username, months)
                } else {
                    context.getString(R.string.kick_subscribed_notice, username)
                }
                KickRealtimeParsedEvent(chatMessage = createKickNoticeMessage(message, root.primitiveOrNull("created_at")))
            }
            "streamerislive",
            "app\\events\\streamerislive" -> {
                val root = runCatching { json.parseToJsonElement(messageJson).jsonObject }.getOrNull() ?: return null
                val livestream = root.objOrNull("livestream") ?: root
                val title = livestream.firstPrimitiveOrNull("session_title", "title", "slug") ?: return null
                KickRealtimeParsedEvent(
                    chatMessage = createKickNoticeMessage(
                        context.getString(R.string.kick_livestream_started_notice, title),
                        livestream.primitiveOrNull("created_at") ?: root.primitiveOrNull("created_at")
                    )
                )
            }
            "stopstreambroadcast",
            "app\\events\\stopstreambroadcast" -> {
                val root = runCatching { json.parseToJsonElement(messageJson).jsonObject }.getOrNull() ?: return null
                val livestream = root.objOrNull("livestream") ?: root
                val title = livestream.firstPrimitiveOrNull("session_title", "title")
                    ?: livestream.objOrNull("channel")?.firstPrimitiveOrNull("slug", "username", "id")
                    ?: return null
                KickRealtimeParsedEvent(
                    chatMessage = createKickNoticeMessage(
                        context.getString(R.string.kick_livestream_ended_notice, title),
                        livestream.primitiveOrNull("created_at") ?: root.primitiveOrNull("created_at")
                    )
                )
            }
            "streamhostevent",
            "streamhostedevent",
            "app\\events\\streamhostevent",
            "app\\events\\streamhostedevent" -> {
                val root = runCatching { json.parseToJsonElement(messageJson).jsonObject }.getOrNull() ?: return null
                val messageObject = root["message"] as? JsonObject
                val userObject = root["user"] as? JsonObject
                val hostUsername = root.primitiveOrNull("host_username")
                    ?: root.primitiveOrNull("hostUsername")
                    ?: userObject?.primitiveOrNull("username")
                    ?: userObject?.primitiveOrNull("channel_slug")
                    ?: return null
                val viewerCount = root.firstLongOrNull("number_viewers", "numberOfViewers")
                    ?: messageObject?.firstLongOrNull("numberOfViewers", "number_viewers")
                val message = if (viewerCount != null && viewerCount > 0) {
                    "$hostUsername hosted with $viewerCount viewers"
                } else {
                    "$hostUsername hosted the stream"
                }
                KickRealtimeParsedEvent(
                    chatMessage = createKickNoticeMessage(
                        message,
                        root.primitiveOrNull("created_at") ?: messageObject?.primitiveOrNull("createdAt")
                    )
                )
            }
            else -> null
        }
    }

    fun parseKickChannelMoveEvent(eventName: String?, messageJson: String): KickChannelMoveEvent? {
        return realtimeEventParsers.parseKickChannelMoveEvent(eventName, messageJson)
    }

    fun parseKickRealtimeChannelPointsUpdate(eventName: String?, messageJson: String): KickRealtimeChannelPointsUpdate? {
        return realtimeEventParsers.parseKickRealtimeChannelPointsUpdate(eventName, messageJson)
    }

    fun parseKickRealtimePredictionUpdate(eventName: String?, messageJson: String): Prediction? {
        return realtimeEventParsers.parseKickRealtimePredictionUpdate(eventName, messageJson)
    }

    fun parseKickRealtimePollUpdate(eventName: String?, messageJson: String): Poll? {
        return realtimeEventParsers.parseKickRealtimePollUpdate(eventName, messageJson)
    }

    fun parseKickLiveNotificationEvent(eventName: String?, messageJson: String): KickLiveNotificationEvent? {
        return realtimeEventParsers.parseKickLiveNotificationEvent(eventName, messageJson)
    }

    /** Viewer count pushed via `App\Events\LivestreamUpdated` (official `useViewCountWSHandler`). */
    fun parseKickLivestreamViewerCount(eventName: String?, messageJson: String): Int? {
        return realtimeEventParsers.parseKickLivestreamViewerCount(eventName, messageJson)
    }

    fun isKickLivestreamOfflineEvent(eventName: String?, messageJson: String): Boolean {
        return realtimeEventParsers.isLivestreamOfflineEvent(eventName, messageJson)
    }

    suspend fun getKickWebPoll(channelSlug: String): Poll? = withContext(Dispatchers.IO) {
        val normalizedChannelSlug = channelSlug.trim().takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("channel slug is required")
        val url = "https://kick.com/api/v2/channels/${urlEncode(normalizedChannelSlug)}/polls"
        realtimeEventParsers.parseKickWebPollResponse(executeKickWebSessionRequest(url, requireAuth = false))
    }

    suspend fun voteKickWebPoll(
        channelSlug: String,
        choiceId: Int,
    ): Poll? = withContext(Dispatchers.IO) {
        val normalizedChannelSlug = channelSlug.trim().takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("channel slug is required")
        val url = "https://kick.com/api/v2/channels/${urlEncode(normalizedChannelSlug)}/polls/vote"
        val body = buildJsonObject {
            put("id", JsonPrimitive(choiceId))
        }.toString()
        realtimeEventParsers.parseKickWebPollResponse(executeKickWebSessionRequest(url, body, post = true))
    }

    suspend fun voteKickWebPrediction(
        channelSlug: String,
        outcomeId: String,
        amount: Int,
    ): Prediction? = withContext(Dispatchers.IO) {
        val normalizedChannelSlug = channelSlug.trim().takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("channel slug is required")
        val normalizedOutcomeId = outcomeId.trim().takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("outcome id is required")
        require(amount >= 10) { "prediction amount must be at least 10" }
        val url = "https://kick.com/api/v2/channels/${urlEncode(normalizedChannelSlug)}/predictions/vote"
        val body = buildJsonObject {
            put("amount", JsonPrimitive(amount))
            put("outcome_id", JsonPrimitive(normalizedOutcomeId))
        }.toString()
        realtimeEventParsers.parseKickWebPredictionResponse(executeKickWebSessionRequest(url, body, post = true))
    }

    suspend fun getLatestKickPrediction(channelSlug: String): Prediction? = withContext(Dispatchers.IO) {
        val normalizedChannelSlug = channelSlug.trim().takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("channel slug is required")
        val url = "https://kick.com/api/v2/channels/${urlEncode(normalizedChannelSlug)}/predictions/latest"
        realtimeEventParsers.parseKickWebPredictionResponse(executeKickWebSessionRequest(url))
    }

    /** True when the WebView jar holds a website session cookie (no login fallback). */
    fun hasKickWebsiteSessionCookieOnly(): Boolean {
        val cookies = getKickCookieHeader()
        return cookies?.let {
            AuthStateHelper.extractKickSessionToken(it)?.isNotBlank() == true ||
                extractKickWebAuthToken(it)?.isNotBlank() == true
        } == true
    }

    /** True when the app has a usable website session token or active Kick login. */
    fun hasUsableKickWebsiteSession(): Boolean {
        return hasKickWebsiteSessionCookieOnly() || AuthStateHelper.isKickLoggedIn(context)
    }

    /**
     * True when the app has a session capable of calling Kick website/mobile account endpoints
     * (e.g. follow/unfollow on kick.com). Requires either active website cookies or a Google mobile session.
     * OAuth-only sessions cannot authenticate against private kick.com web endpoints.
     */
    fun hasKickAccountFollowCapability(): Boolean {
        return hasKickWebsiteSessionCookieOnly() || AuthStateHelper.isKickGoogleSession(context)
    }

    /**
     * True when the session can call Kick's clip-creation endpoints. Same capability
     * class as [hasKickAccountFollowCapability]: clip initiate/finalize are private
     * kick.com endpoints (`authenticated: true` in the official app), which OAuth-only
     * sessions cannot authenticate against.
     */
    fun hasKickClipCapability(): Boolean {
        return hasKickWebsiteSessionCookieOnly() || AuthStateHelper.isKickGoogleSession(context)
    }

    /**
     * Clip endpoints live on mobile.kick.com (the official app's `subdomain: 'mobile'`
     * APIRequest routes) and are rejected by kick.com web with 404, so clip calls use
     * the mobile request shape: KickMobile UA + x-app-platform headers + Bearer. The
     * bearer is the Google mobile token when present, otherwise the website session
     * token, which mobile.kick.com accepts as a credential like kick.com does.
     */
    private fun toWebClipUrl(url: String): String =
        url.replaceFirst("https://mobile.kick.com/", "https://web.kick.com/")

    private suspend fun executeKickClipRequest(url: String, body: String): String = withContext(Dispatchers.IO) {
        val mobileToken = if (AuthStateHelper.isKickGoogleSession(context)) {
            context.tokenPrefs().getString(AppConstants.KICK_ACCESS_TOKEN, null)
                ?.removePrefix("Bearer ")?.trim()?.takeIf { it.isNotBlank() }
        } else {
            null
        }
        val sessionToken = getKickCookieHeader()?.let { AuthStateHelper.extractKickSessionToken(it) }
        val token = mobileToken ?: sessionToken
            ?: throw IOException("Kick login is required.")
        var triedWebFallback = false
        if (sessionToken != null && webClipFallbackToken == sessionToken) {
            triedWebFallback = true
            try {
                return@withContext executeKickWebSessionRequest(toWebClipUrl(url), body = body, post = true)
            } catch (e: KickWebResponseException) {
                if (e.statusCode != 401 && e.statusCode != 403) throw e
                webClipFallbackToken = null
                if (mobileToken == null) throw e
            }
        }
        val request = createKickMobileRequestBuilder(url, token)
            .header("Content-Type", "application/json")
            .post(body.toRequestBody("application/json".toMediaTypeOrNull()))
            .build()
        val result = okHttpClient.newCall(request).useCancellable { response ->
            val responseBody = response.body.boundedString()
            if (response.isSuccessful) {
                return@useCancellable responseBody
            }
            val canRetryOnWeb = sessionToken != null && !triedWebFallback
            if (canRetryOnWeb && response.code == 429 && responseBody.isBlank()) {
                return@useCancellable null
            }
            DiagnosticLogger.w("KickRepository", "Clip request to $url failed (${response.code})")
            if (BuildConfig.DEBUG) {
                DiagnosticLogger.w("KickRepository", "Clip request failure body: $responseBody")
            }
            throw KickWebResponseException(response.code, responseBody, "Kick request failed (${response.code}) for $url")
        }
        if (result != null) return@withContext result
        DiagnosticLogger.i("KickRepository", "Kick mobile clip rejected by protection; retrying on web.kick.com")
        executeKickWebSessionRequest(toWebClipUrl(url), body = body, post = true)
            .also { webClipFallbackToken = sessionToken }
    }

    /**
     * Resolves the active livestream's `vod_id` (UUID string) from Kick's channel info endpoint
     * (`GET /api/v2/channels/{slug}/info`). The official app passes this exact `vod_id` as the
     * `video_id` when initiating a clip on a live stream. Returns null if the channel is offline,
     * or if the broadcaster has disabled VODs.
     */
    suspend fun getLivestreamVodId(channelSlug: String): String? = withContext(Dispatchers.IO) {
        val normalized = channelSlug.trim().lowercase(Locale.ROOT)
        if (normalized.isBlank()) return@withContext null
        val url = "https://kick.com/api/v2/channels/${urlEncode(normalized)}/info"
        val raw = runCatching {
            if (hasUsableKickWebsiteSession()) {
                executeKickWebSessionRequest(url)
            } else {
                getRaw(url, isKickWeb = true)
            }
        }.getOrNull() ?: return@withContext null
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return@withContext null
        val livestream = root.optJSONObject("livestream") ?: return@withContext null
        livestream.optString("vod_id").takeIf { it.isNotBlank() && it != "null" }
    }

    data class LiveVodInfo(
        val url: String,
        val startedAt: String? = null,
        val livestreamId: String? = null,
        val isLive: Boolean = false,
        val durationMs: Long? = null,
    )

    suspend fun getLiveVodInfo(
        channelSlug: String,
        livestreamId: String? = null,
        startedAt: String? = null,
        includeDuration: Boolean = false,
    ): LiveVodInfo? = withContext(Dispatchers.IO) {
        val normalized = channelSlug.trim().lowercase(Locale.ROOT)
        if (normalized.isBlank()) return@withContext null
        val videos = getChannelVideosPage(normalized, limit = 5, enrichThumbnails = false, forceRefresh = true)
            ?.videos.orEmpty()
        val matched = if (livestreamId.isNullOrBlank()) {
            val expectedStart = startedAt?.let(KickApiHelper::parseIso8601DateUTC)
            if (expectedStart != null) {
                // Same-broadcast timestamps can jitter by a few hundred milliseconds across
                // endpoints; under one second still counts as the same stream.
                videos.singleOrNull { video ->
                    val recordingStart = (video.startedAt ?: video.uploadDate)?.let(KickApiHelper::parseIso8601DateUTC)
                    video.isLive && recordingStart != null &&
                        kotlin.math.abs(recordingStart - expectedStart) < 1_000L
                }
            } else {
                // Stream metadata not populated yet: the channel's single live recording
                // is the current broadcast.
                videos.singleOrNull { it.isLive }
            }
        } else {
            videos.firstOrNull { it.id == livestreamId }
                ?: videos.firstOrNull { it.uuid == livestreamId || it.slug == livestreamId || it.videoRecordId == livestreamId }
        } ?: return@withContext null
        val url = matched.url?.takeIf { it.isNotBlank() }
            ?: matched.id?.let { resolveWebVideo(it, normalized, matched.channelId)?.url }
            ?: return@withContext null
        val durationMs = if (includeDuration) {
            val master = getRaw(url, isKickWeb = true)
            val variant = com.xtrakick.app.util.m3u8.PlaylistUtils.parseVariantUrls(master, url).values.firstOrNull()
            val media = if (variant != null) getRaw(variant, isKickWeb = true) else master
            (com.xtrakick.app.util.m3u8.PlaylistUtils.parseMediaPlaylist(media.byteInputStream())
                .segments.sumOf { it.duration.toDouble() } * 1000).toLong()
        } else null
        LiveVodInfo(url, matched.startedAt ?: matched.uploadDate, matched.id, matched.isLive, durationMs)
    }

    private fun String?.takeIngestionVodId(): String? =
        this?.trim()?.takeIf { UUID_V7_REGEX.matches(it) }

    /**
     * Resolves Kick's backend media ingestion `vod_id` (UUIDv7)
     * required by `POST /api/v1/clips`.
     * Kick's clipping worker indexes this ingest `vod_id`, NOT the legacy numeric/v4 UUID.
     */
    suspend fun getVodIngestionId(
        videoUuid: String?,
        videoId: String?,
        channelLogin: String?,
        preloadedListedVideo: Video? = null,
    ): String? = withContext(Dispatchers.IO) {
        videoUuid.takeIngestionVodId()?.let { return@withContext it }
        videoId.takeIngestionVodId()?.let { return@withContext it }
        preloadedListedVideo?.vodId.takeIngestionVodId()?.let { return@withContext it }
        val targetUuid = videoUuid?.trim()?.takeIf { it.isNotBlank() }
        val targetId = videoId?.trim()?.takeIf { it.isNotBlank() }
        val needles = listOfNotNull(targetId, targetUuid)
        val login = channelLogin?.trim()?.takeIf { it.isNotBlank() }
        if (needles.isEmpty() || login == null) return@withContext null

        val listed = preloadedListedVideo ?: runCatching { getChannelVideos(login, limit = 50) }
            .onFailure { if (it is CancellationException) throw it }
            .getOrDefault(emptyList())
            .findVod(videoId = targetId, videoUuid = targetUuid)
        listed?.vodId.takeIngestionVodId()?.let { return@withContext it }
        val channelId = listed?.channelId?.trim()?.takeIf { it.isNotBlank() && it.all(Char::isDigit) }
            ?: runCatching { getChannel(login, prefetchBadgeCatalog = false).id?.toString() }
                .onFailure { if (it is CancellationException) throw it }
                .getOrNull()
            ?: return@withContext null
        val webVideos = getWebChannelVideos(channelId)
        val matched = webVideos.firstOrNull { web -> needles.any { it.equals(web.id, ignoreCase = true) } }
            ?: listed?.let { webVideos.matchWebVideo(it.startedAt ?: it.uploadDate, it.title, it.duration) }
        val resolved = matched?.id?.takeIf { it.isNotBlank() }
            ?: if (listed?.isLive == true) {
                runCatching { getLivestreamVodId(login) }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrNull()
            } else {
                null
            }
        resolved?.takeIf { it.isNotBlank() }?.also { ingestVodId ->
            DiagnosticLogger.i("KickRepository", "Resolved VOD ingestion id: $ingestVodId for ${targetId ?: targetUuid}")
        }
    }

    /**
     * Starts a temporary server-side clip around the live position via
     * `POST /api/v1/clips` (official app flow). The returned temporary clip exposes a
     * `preview_url` of the recently recorded stream plus its `source_duration`; nothing
     * is persisted until [finalizeKickClip] is called.
     */
    suspend fun initiateKickClip(videoId: String, positionSeconds: Long? = null): KickClipApi.TemporaryClip = withContext(Dispatchers.IO) {
        if (!hasKickClipCapability()) {
            throw IOException("Kick login is required.")
        }
        val body = KickClipApi.buildInitiateClipBody(videoId, positionSeconds)
        if (BuildConfig.DEBUG) {
            DiagnosticLogger.i("KickRepository", "POST /api/v1/clips body: $body")
        }
        val raw = executeKickClipRequest("https://mobile.kick.com/api/v1/clips", body)
        KickClipApi.parseTemporaryClip(raw)
            ?: throw IOException("Kick clip initiate response was missing the temporary clip")
    }

    /** Persists a temporary clip via `POST /api/v1/clips/{clipId}/finalize`. */
    suspend fun finalizeKickClip(
        clipId: String,
        title: String?,
        startSeconds: Int,
        durationSeconds: Int,
        channelLogin: String? = null,
    ): KickClipApi.FinalizedClip = withContext(Dispatchers.IO) {
        val normalizedClipId = clipId.trim().takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("clipId is required")
        val effectiveTitle = title?.trim()?.takeIf { it.isNotBlank() } ?: "Clip"
        val body = KickClipApi.buildFinalizeClipBody(effectiveTitle, startSeconds, durationSeconds)
        val raw = executeKickClipRequest(
            "https://mobile.kick.com/api/v1/clips/${urlEncode(normalizedClipId)}/finalize",
            body,
        )
        KickClipApi.parseFinalizedClip(raw, normalizedClipId, effectiveTitle, channelLogin)
    }

    /**
     * Validates a Kick mobile bearer and returns the raw user object from
     * `GET /api/v1/user` (the official app's startup validation endpoint).
     * Null when the token is rejected.
     */
    suspend fun getKickMobileUser(bearerToken: String): JSONObject? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("https://kick.com/api/v1/user")
            .header("User-Agent", KICK_MOBILE_USER_AGENT)
            .header("Accept", "application/json")
            .header("Authorization", "Bearer $bearerToken")
            .build()
        okHttpClient.newCall(request).useCancellable { response ->
            if (response.code == 401) {
                throw KickAuthRequestException.HttpFailure(401)
            }
            if (response.code == 403 || response.code == 404) {
                return@useCancellable null
            }
            if (!response.isSuccessful) {
                throw IOException("Kick user fetch failed (${response.code})")
            }
            val body = response.body.boundedString()
            if (runCatching { isAnonymousKickUserResponse(body) }.getOrDefault(false)) {
                throw KickAuthRequestException.HttpFailure(401)
            }
            runCatching { JSONObject(body) }.getOrElse {
                throw IOException("Malformed JSON response from Kick user endpoint")
            }
        }
    }

    @Volatile private var browserFollowToken: String? = null
    @Volatile private var webClipFallbackToken: String? = null
    @Volatile private var cachedKickWebUserId: Pair<String, String>? = null

    internal fun kickFollowCredentialKey(cookies: String? = getKickCookieHeader()): String? {
        val bearer = cookies?.let(AuthStateHelper::extractKickSessionToken)
            ?: cookies?.let(::extractKickWebAuthToken)
            ?: AuthStateHelper.getKickBearerToken(context)
            ?: return null
        val authCookies = extractKickAuthCookies(cookies)
        return "${authCacheGeneration.get()}\n$bearer\n$authCookies"
    }

    private suspend fun fetchKickChannelMe(channelSlug: String, session: KickWebSession = kickWebSession()): String? {
        val normalizedSlug = channelSlug.lowercase(Locale.ROOT)
        if (session.bearer == null) return null
        val cacheKey = subscriberAccessKey(normalizedSlug, session)
        val inFlightKey = cacheKey ?: "${authScopedCacheKey(session)}|$normalizedSlug"
        val result = coalesceChannelRequest(inFlightChannelMeRequests, inFlightKey) {
            try {
                if (!kickWebSession().sameAuthSession(session)) return@coalesceChannelRequest null
                executeKickWebSessionRequest(
                    "https://kick.com/api/v2/channels/${urlEncode(channelSlug)}/me",
                    session = session,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(tag, "fetchKickChannelMe failed for $channelSlug: ${e.message}")
                null
            }
        }
        if (!kickWebSession().sameAuthSession(session)) return null
        if (result != null && cacheKey != null) {
            runCatching { json.parseToJsonElement(result) }.getOrNull()?.let { root ->
                kickSubscriberAccessCache[cacheKey] = System.currentTimeMillis() to parseKickSubscriberAccess(root)
            }
        }
        return result
    }

    suspend fun setKickAccountFollow(channelSlug: String, follow: Boolean): Boolean = withContext(Dispatchers.IO) {
        val slug = channelSlug.trim().takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("channel slug is required")
        val method = if (follow) "POST" else "DELETE"
        DiagnosticLogger.i(tag, "Executing Kick account follow request: $method for $slug")
        val websiteToken = getKickCookieHeader()?.let(AuthStateHelper::extractKickSessionToken)
        val raw = try {
            try {
                if (follow && websiteToken != null && browserFollowToken == websiteToken) {
                    kickFollowWebView.execute(slug, true, websiteToken)
                } else {
                    executeKickWebSessionRequest(
                        "https://kick.com/api/v2/channels/${urlEncode(slug)}/follow",
                        method = method,
                    )
                }
            } catch (e: KickWebResponseException) {
                if (websiteToken == null || (follow && browserFollowToken == websiteToken)) throw e
                if (e.statusCode != 429 || !e.responseBody.isNullOrBlank()) throw e
                DiagnosticLogger.i(tag, "Kick follow rejected by browser protection; trying website request")
                kickFollowWebView.execute(slug, follow, websiteToken).also {
                    if (follow) browserFollowToken = websiteToken
                }
            }
        } catch (e: KickWebResponseException) {
            if (e.statusCode == 422) {
                val body = e.responseBody.orEmpty()
                val isAlreadyFollowing = body.contains("already following", ignoreCase = true)
                val isNotFollowing = body.contains("not following", ignoreCase = true)
                if ((follow && isAlreadyFollowing) || (!follow && isNotFollowing)) {
                    DiagnosticLogger.i(tag, "Kick account $method for $slug returned 422 ($body) -> target follow state is already satisfied")
                    return@withContext true
                }
            }
            throw e
        }
        if (raw.isBlank()) {
            // The endpoint answers with an empty 2xx body on success, and non-2xx already
            // threw above — an empty body here is therefore a real success.
            DiagnosticLogger.i(tag, "Kick account $method for $slug returned empty 2xx body -> success")
            return@withContext true
        }
        val trimmed = raw.trim()
        val primitiveFlag = when (trimmed.lowercase(Locale.ROOT)) {
            "true", "1", "success", "ok", "followed" -> true
            "false", "0", "error", "failed" -> false
            else -> null
        }
        if (primitiveFlag != null) {
            DiagnosticLogger.i(tag, "Kick account $method for $slug returned primitive flag: $primitiveFlag")
            return@withContext primitiveFlag
        }
        val root = runCatching { JSONObject(raw) }.getOrElse {
            // Never default an unreadable body to "followed": that is exactly the silent
            // false success this method's contract is meant to prevent.
            throw IOException("Malformed JSON from Kick follow endpoint for $slug")
        }
        // Only an explicit negative counts as a failure — the endpoint has been observed
        // returning an empty envelope, `{status: true}`, and string statuses such as
        // "followed". A flag-less body is a successful write.
        val asFlag: (Any?) -> Boolean? = { value ->
            when (value) {
                is Boolean -> value
                is Number -> value.toInt() != 0
                is String -> when (value.trim().lowercase(Locale.ROOT)) {
                    "true", "1", "success", "ok", "followed" -> true
                    "false", "0", "error", "failed" -> false
                    else -> null
                }
                else -> null
            }
        }
        val applied = listOf("status", "success")
            .firstNotNullOfOrNull { asFlag(root.opt(it)) }
            ?: listOf("is_following", "followed")
                .firstNotNullOfOrNull { asFlag(root.opt(it)) }?.let { it == follow }
            ?: true
        DiagnosticLogger.i(tag, "Kick account $method for $slug parsed status: $applied (raw: $raw)")
        applied
    }

    /**
     * Kick-side follow state for the logged-in account via
     * `GET /api/v2/channels/{slug}/me` (`is_following`). Null when unavailable.
     */
    suspend fun getKickAccountFollowState(channelSlug: String): Boolean? = withContext(Dispatchers.IO) {
        val slug = channelSlug.trim().takeIf { it.isNotBlank() } ?: return@withContext null
        val raw = fetchKickChannelMe(slug) ?: return@withContext null
        runCatching {
            val root = JSONObject(raw)
            val target = root.optJSONObject("data") ?: root
            when {
                target.has("is_following") -> target.optBoolean("is_following")
                target.has("following") -> target.optBoolean("following")
                target.has("subscription") && !target.isNull("subscription") -> true
                else -> null
            }
        }.getOrNull()
    }

    /**
     * Lists the logged-in Kick account's muted users via `GET /api/v2/silenced-users` —
     * the website's own endpoint, also used by the official app (verified in the
     * 40.31.0 bundle). Each entry carries the numeric user id and username.
     */
    suspend fun getKickAccountMutedUsers(): List<KickMutedUser> = withContext(Dispatchers.IO) {
        val array = accountRead("https://kick.com/api/v2/silenced-users") { raw ->
            val root = runCatching { JSONObject(raw) }.getOrElse {
                throw IOException("Malformed JSON from Kick silenced-users endpoint")
            }
            root.optJSONArray("data")
                ?: throw IOException("Kick silenced-users response was missing a data array")
        }
        buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val id = item.optString("id").takeIf { it.isNotBlank() } ?: continue
                add(KickMutedUser(id = id, username = item.optString("username").takeIf { it.isNotBlank() }))
            }
        }
    }

    /**
     * Mutes/unmutes a user on the logged-in Kick account via
     * `POST /api/v2/silenced-users` with `{"user_id": <id>}` (mute) and
     * `DELETE /api/v2/silenced-users/{id}` (unmute) — the website's own endpoints.
     * A 2xx response means applied; failures throw so callers can distinguish
     * account-side outcomes.
     */
    suspend fun setKickAccountMutedUser(userId: String, mute: Boolean): Boolean = withContext(Dispatchers.IO) {
        val normalizedId = userId.trim().takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("user id is required")
        DiagnosticLogger.i(tag, "Executing Kick account mute request: ${if (mute) "POST" else "DELETE"} for $normalizedId")
        if (mute) {
            // The endpoint takes a numeric id; fall back to the raw string for anything else.
            val payload = JSONObject().apply {
                put("user_id", normalizedId.toLongOrNull() ?: normalizedId)
            }.toString()
            executeKickWebSessionRequest(
                "https://kick.com/api/v2/silenced-users",
                body = payload,
            )
        } else {
            executeKickWebSessionRequest(
                "https://kick.com/api/v2/silenced-users/${urlEncode(normalizedId)}",
                method = "DELETE",
            )
        }
        true
    }

    /** Fetches the short-lived bearer used by Kick's viewer watch WebSocket. */
    internal suspend fun getKickViewerSocketToken(): String {
        val raw = executeKickWebSessionRequest(
            "https://websockets.kick.com/viewer/v1/token",
            extraHeaders = mapOf("X-CLIENT-TOKEN" to KICK_VIEWER_CLIENT_TOKEN),
        )
        return JSONObject(raw)
            .optJSONObject("data")
            ?.optString("token")
            ?.takeIf { it.isNotBlank() }
            ?: throw IOException("Kick viewer socket token was missing from the response")
    }

    suspend fun redeemKickWebReward(
        channelSlug: String,
        rewardId: String,
        userInput: String? = null,
    ) = withContext(Dispatchers.IO) {
        val normalizedChannelSlug = channelSlug.trim().takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("channel slug is required")
        val normalizedRewardId = rewardId.trim().takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("reward id is required")
        val transactionId = generateKickTransactionId()
        val normalizedUserInput = userInput?.trim()?.takeIf { it.isNotBlank() }
        val body = buildJsonObject {
            put("transaction_id", JsonPrimitive(transactionId))
            normalizedUserInput?.let { put("user_input", JsonPrimitive(it)) }
        }.toString()
        val url = "https://kick.com/api/v2/channels/${urlEncode(normalizedChannelSlug)}/rewards/${urlEncode(normalizedRewardId)}/redeem"
        Log.i(pointsDebugTag, "channel points redeem started slug=$normalizedChannelSlug rewardId=$normalizedRewardId transactionId=$transactionId")
        executeKickWebSessionRequest(url, body, post = true)
        Log.i(pointsDebugTag, "channel points redeem succeeded slug=$normalizedChannelSlug rewardId=$normalizedRewardId")
    }

    suspend fun getKickWebUserId(allowCache: Boolean = false): String? = withContext(Dispatchers.IO) {
        val session = kickWebSession()
        val credential = kickFollowCredentialKey(session.cookies)
        if (allowCache && credential != null) {
            cachedKickWebUserId?.takeIf { it.first == credential && kickWebSession().sameAuthSession(session) }?.second?.let { return@withContext it }
        }
        val root = try {
            json.parseToJsonElement(executeKickWebSessionRequest("https://kick.com/api/v1/user", session = session)) as? JsonObject
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (!kickWebSession().sameAuthSession(session)) return@withContext null
        val id = (root?.get("id") as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
        if (credential != null && id != null) {
            cachedKickWebUserId = credential to id
        }
        id
    }

    private fun kickChatIdentityUrl(channelId: String, userId: String): Pair<String, String> {
        val normalizedChannelId = channelId.trim().takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("channel id is required")
        val normalizedUserId = userId.trim().takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("user id is required")
        val url = "https://kick.com/api/v2/channels/${urlEncode(normalizedChannelId)}/users/${urlEncode(normalizedUserId)}/identity"
        return normalizedChannelId to url
    }

    suspend fun getKickChatIdentity(
        channelId: String,
        userId: String,
        chatScopeId: String? = null,
    ): KickChatIdentityState {
        val (normalizedChannelId, url) = kickChatIdentityUrl(channelId, userId)
        val raw = executeKickWebSessionRequest(url, method = "GET")
        return parseKickChatIdentityResponse(
            raw = raw,
            chatScopeId = chatScopeId ?: normalizedChannelId,
            channelId = normalizedChannelId,
            userId = userId.trim(),
        )
    }

    internal fun buildKickChatIdentityUpdateBody(
        badgesV1: List<String>,
        badgesV2: List<String>,
        color: String,
    ): String {
        return buildJsonObject {
            put("badges", JsonArray(badgesV1.map { JsonPrimitive(it) }))
            put(
                "badges_v2",
                JsonArray(badgesV2.map { name -> buildJsonObject { put("name", JsonPrimitive(name)) } })
            )
            put("color", JsonPrimitive(color))
        }.toString()
    }

    suspend fun updateKickChatIdentity(
        channelId: String,
        userId: String,
        badgesV1: List<String>,
        badgesV2: List<String>,
        color: String,
    ) {
        val (_, url) = kickChatIdentityUrl(channelId, userId)
        val body = buildKickChatIdentityUpdateBody(badgesV1, badgesV2, color)
        executeKickWebSessionRequest(url, body = body, method = "PUT")
    }

    private fun extractDirectKickBadgeUrl(badge: KickMessageBadge): String? {
        return badge.badgeImageUrl
            ?: extractImageUrl(badge.badgeImage)
            ?: badge.imageUrl
            ?: extractImageUrl(badge.image)
            ?: badge.iconUrl
            ?: extractImageUrl(badge.icon)
            ?: badge.badgeUrl
            ?: badge.src
            ?: badge.url
    }

    internal fun parseKickChatIdentityResponse(
        raw: String,
        chatScopeId: String? = null,
        channelId: String = "",
        userId: String = "",
    ): KickChatIdentityState {
        val root = runCatching { json.parseToJsonElement(raw) }.getOrNull() as? JsonObject
        val dataObj = root?.get("data") as? JsonObject
        val identityObj = (dataObj?.get("identity") as? JsonObject)
            ?: (root?.get("identity") as? JsonObject)
            ?: dataObj
            ?: root
        val hasIdentityFields = identityObj != null &&
            ("color" in identityObj || "badges" in identityObj || "badges_v2" in identityObj)
        val identity = if (hasIdentityFields) {
            runCatching { json.decodeFromJsonElement<KickMessageIdentity>(identityObj) }.getOrNull()
        } else {
            null
        } ?: throw IOException("Invalid chat identity response")
        val explicitColor = identity.color?.trim()?.takeIf { it.isNotBlank() }
        val color = explicitColor ?: KickChatIdentityState.COLORS.first()

        val seen = HashSet<String>()
        val badges = mutableListOf<KickChatIdentityBadge>()

        fun resolveUrl(badge: KickMessageBadge, key: String): String? {
            val version = resolveKickBadgeVersion(badge)
            val normalized = normalizeKickBadgeType(key)
            if (prefersInlineKickBadgeArt(normalized)) {
                resolveKickInlineBadgeUrl(normalized, version)?.let { return it }
            }
            val direct = extractDirectKickBadgeUrl(badge)
            if (!direct.isNullOrBlank()) return direct
            return resolveKickBadgeUrl(key, version, chatScopeId)
                ?: resolveKickInlineBadgeUrl(normalized, version)
        }

        fun formatLabel(badge: KickMessageBadge, key: String): String {
            return badge.text?.trim()?.takeIf { it.isNotBlank() }
                ?: key.replace('_', ' ').replace('-', ' ')
                    .split(' ')
                    .filter { it.isNotBlank() }
                    .joinToString(" ") { part ->
                        part.replaceFirstChar { ch ->
                            if (ch.isLowerCase()) ch.titlecase(Locale.ROOT) else ch.toString()
                        }
                    }
        }

        identity.badgesV2.orEmpty().forEach { badge ->
            val key = (badge.name ?: badge.type)?.trim()?.takeIf { it.isNotBlank() } ?: return@forEach
            val normKey = key.lowercase(Locale.ROOT)
            if (!seen.add(normKey)) return@forEach
            val isLocked = normKey in KickChatIdentityState.LOCKED_BADGES
            val isGlobal = normKey !in KickChatIdentityState.CHANNEL_BADGE_ORDER
            badges += KickChatIdentityBadge(
                key = key,
                label = formatLabel(badge, key),
                isV2 = true,
                isGlobal = isGlobal,
                isLocked = isLocked,
                selected = isLocked || badge.selected == true || badge.active == true,
                imageUrl = resolveUrl(badge, key),
            )
        }

        identity.badges.orEmpty().forEach { badge ->
            val key = badge.type?.trim()?.takeIf { it.isNotBlank() } ?: return@forEach
            val normKey = key.lowercase(Locale.ROOT)
            if (!seen.add(normKey)) return@forEach
            val isLocked = normKey in KickChatIdentityState.LOCKED_BADGES
            val isGlobal = normKey in KickChatIdentityState.GLOBAL_BADGE_ORDER
            badges += KickChatIdentityBadge(
                key = key,
                label = formatLabel(badge, key),
                isV2 = false,
                isGlobal = isGlobal,
                isLocked = isLocked,
                selected = isLocked || badge.active == true || badge.selected == true,
                imageUrl = resolveUrl(badge, key),
            )
        }

        val sortedBadges = badges.sortedWith(
            compareBy<KickChatIdentityBadge>(
                { !it.isGlobal },
                {
                    val norm = it.key.lowercase(Locale.ROOT)
                    val orderMap = if (it.isGlobal) {
                        KickChatIdentityState.GLOBAL_BADGE_ORDER
                    } else {
                        KickChatIdentityState.CHANNEL_BADGE_ORDER
                    }
                    orderMap[norm] ?: Int.MAX_VALUE
                },
                { it.label.lowercase(Locale.ROOT) },
            )
        )

        return KickChatIdentityState(
            color = color,
            badges = sortedBadges,
            channelId = channelId,
            userId = userId,
            hasExplicitColor = explicitColor != null,
        )
    }

    private inline fun <reified T> decodeKickOfficialRealtimePayload(messageJson: String): T? {
        runCatching { json.decodeFromString<T>(messageJson) }.getOrNull()?.let { return it }
        val root = runCatching { json.parseToJsonElement(messageJson) }.getOrNull() ?: return null
        val candidates = buildList<JsonElement> {
            add(root)
            (root as? JsonObject)?.let { obj ->
                obj["data"]?.let(::add)
                obj["message"]?.let(::add)
                obj["payload"]?.let(::add)
                (obj["payload"] as? JsonObject)?.get("data")?.let(::add)
                listOf("data", "message", "payload").forEach { key ->
                    val raw = (obj[key] as? JsonPrimitive)?.contentOrNull ?: return@forEach
                    runCatching { json.parseToJsonElement(raw) }.getOrNull()?.let(::add)
                }
            }
        }
        return candidates.firstNotNullOfOrNull { candidate ->
            runCatching { json.decodeFromJsonElement<T>(candidate) }.getOrNull()
        }
    }

    fun parseChannelPointRewardsResponse(raw: String): ChannelPointRewardsResult {
        return KickFeatureParsingUtils.parseChannelPointRewardsResponse(raw, json)
    }

    fun parseChannelPointRewardsResponse(root: JsonElement): ChannelPointRewardsResult {
        return KickFeatureParsingUtils.parseChannelPointRewardsResponse(root)
    }

    suspend fun getInitialPinnedGift(
        channelSlug: String?,
        channelId: String? = null,
    ): PinnedGiftUpdate? {
        val slug = channelSlug?.trim()?.takeIf { it.isNotBlank() }
        val id = channelId?.trim()?.takeIf { it.isNotBlank() }
        val candidateSlug = slug ?: id ?: return null

        val chatroomRaw = runCatching { getChannelChatroomRaw(candidateSlug) }.getOrNull() ?: return null
        val update = runCatching {
            parsePinnedGiftUpdate(
                eventName = "initial_state",
                messageJson = chatroomRaw,
            )
        }.getOrNull()
        return update?.takeIf { it.pinnedGift != null || it.cleared }
    }

    // v2 chatroom raw response, reused across the room-state and chatroom-candidate
    // lookups that both fire at chat start (they would otherwise hit the same
    // endpoint twice within a second).
    private data class ChatroomRawCache(val key: String, val fetchedAtMs: Long, val raw: String)
    private var chatroomRawCache: ChatroomRawCache? = null
    // Guards check-then-fetch on the single-slot cache: two concurrent callers at chat
    // start would otherwise both miss and hit the same endpoint within milliseconds.
    private val chatroomRawMutex = Mutex()

    private suspend fun getChannelChatroomRaw(channelSlug: String, forceRefresh: Boolean = false): String = chatroomRawMutex.withLock {
        val normalizedKey = channelSlug.trim().lowercase(Locale.ROOT)
        val now = System.currentTimeMillis()
        chatroomRawCache?.let { (cachedKey, cachedAt, cachedRaw) ->
            if (!forceRefresh && cachedKey == normalizedKey && now - cachedAt <= 15_000L) {
                return cachedRaw
            }
        }
        val encoded = urlEncode(channelSlug.trim())
        val raw = getRaw("https://kick.com/api/v2/channels/$encoded/chatroom", isKickWeb = true)
        chatroomRawCache = ChatroomRawCache(normalizedKey, now, raw)
        raw
    }

    suspend fun resolveDedicatedChatroomCandidates(channelOrId: String): List<String> {
        val candidate = channelOrId.trim()
        if (candidate.isBlank()) {
            return emptyList()
        }
        fun extractIds(raw: String): List<String> {
            val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return emptyList()
            return listOfNotNull(
                root.primitiveOrNull("id"),
                root.primitiveOrNull("channel_id"),
                root.primitiveOrNull("user_id"),
                (root["chatroom"] as? JsonObject)?.primitiveOrNull("id"),
                (root["chatroom"] as? JsonObject)?.primitiveOrNull("channel_id"),
                (root["chatroom"] as? JsonObject)?.primitiveOrNull("user_id"),
                (root["data"] as? JsonObject)?.primitiveOrNull("id"),
                (root["data"] as? JsonObject)?.primitiveOrNull("channel_id"),
                (root["data"] as? JsonObject)?.primitiveOrNull("user_id"),
            ).map(String::trim).filter(String::isNotBlank)
        }
        val results = linkedSetOf<String>()
        runCatching { getChannelChatroomRaw(candidate) }.getOrNull()?.let { raw -> results += extractIds(raw) }
        return results.toList()
    }

    suspend fun getChatHistoryId(channelSlug: String): String? {
        val slug = channelSlug.trim().takeIf { it.isNotBlank() } ?: return null
        return runCatching {
            getChannel(slug, prefetchBadgeCatalog = false).id?.toString()
        }.onFailure { if (it is CancellationException) throw it }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    suspend fun getInitialRoomState(channelSlug: String?, channelId: String?, forceRefresh: Boolean = false): RoomState? {
        val normalizedSlug = channelSlug?.trim()?.takeIf { it.isNotBlank() }
            ?: channelId?.trim()?.takeIf { it.isNotBlank() } ?: return null

        val raw = runCatching {
            getChannelChatroomRaw(normalizedSlug, forceRefresh)
        }.onFailure {
            if (it is CancellationException) throw it
        }.getOrNull() ?: runCatching {
            getRaw("https://kick.com/api/v2/channels/${urlEncode(normalizedSlug)}", isKickWeb = true)
        }.onFailure {
            if (it is CancellationException) throw it
        }.getOrNull() ?: return null

        val root = runCatching { json.parseToJsonElement(raw) }.getOrNull()
        return parseKickRoomState(root)
    }

    suspend fun getChannelLivestream(
        channelSlug: String,
        forceRefresh: Boolean = false,
        expectedLivestreamId: Long? = null,
    ): KickChannelLivestream? {
        val normalizedKey = channelSlug.trim().lowercase(Locale.ROOT)
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            channelLivestreamCache[normalizedKey]?.let { (cachedAt, cachedLivestream) ->
                val matchesExpected = expectedLivestreamId == null || expectedLivestreamId == cachedLivestream?.id
                if (cachedLivestream != null && matchesExpected && now - cachedAt <= livestreamCacheTtlMs) {
                    return cachedLivestream
                }
            }
        }
        return coalesceChannelRequest(inFlightChannelLivestreamRequests, normalizedKey) {
            val livestream = parseChannelLivestream(
                json.parseToJsonElement(
                    getRaw(
                        url = "https://kick.com/api/v2/channels/${urlEncode(channelSlug)}/livestream",
                        isKickWeb = true
                    )
                )
            )
            livestream.also {
                val cachedAt = System.currentTimeMillis()
                if (livestream != null) {
                    channelLivestreamCache[normalizedKey] = cachedAt to livestream
                } else {
                    channelLivestreamCache.remove(normalizedKey)
                }
            }
        }
    }

    fun prefetchChannelLivestreams(channelSlugs: List<String>, forceRefresh: Boolean = false) {
        channelSlugs
            .asSequence()
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotBlank() }
            .distinct()
            .forEach { channelSlug ->
                livestreamPrefetchScope.launch {
                    val _ = runCatching {
                        getChannelLivestream(channelSlug, forceRefresh = forceRefresh)
                    }
                }
            }
    }

    suspend fun getChannelVideos(channelSlug: String, channelId: String? = null, limit: Int = 30): List<Video> {
        var cursor: String? = null
        val collected = mutableListOf<Video>()
        do {
            val page = getChannelVideosPage(
                channelSlug = channelSlug,
                channelId = channelId,
                limit = limit,
                cursor = cursor,
                enrichThumbnails = false,
            ) ?: break
            collected += page.videos
            cursor = page.nextCursor
        } while (!cursor.isNullOrBlank() && collected.size < limit)
        return collected.distinctBy { it.id }.take(limit)
    }

    suspend fun getChannelVideosPage(
        channelSlug: String,
        channelId: String? = null,
        limit: Int = 30,
        cursor: String? = null,
        enrichThumbnails: Boolean = true,
        forceRefresh: Boolean = false,
    ): KickVideoPage? {
        val normalizedSlug = channelSlug.trim().lowercase(Locale.ROOT)
        fun cachedChannel(): KickChannelResponse? =
            channelCache[normalizedSlug]?.second
                ?: channelId?.trim()?.takeIf { it.isNotBlank() }?.let { channelCache[it]?.second }

        val pageSize = limit.coerceIn(20, 100)
        val session = kickWebSession()
        val cacheScope = authScopedCacheKey(session)
        val pageKey = "$cacheScope|$normalizedSlug:$channelId:$pageSize:${cursor.orEmpty()}"
        val cacheKey = "$pageKey:$enrichThumbnails"
        fun lookupCachedPage(): KickVideoPage? {
            val now = System.currentTimeMillis()
            fun freshPage(key: String) = videoPagesCache[key]
                ?.takeIf { (cachedAt, _) -> now - cachedAt <= livestreamCacheTtlMs }?.second
            val page = freshPage(cacheKey)
                ?: (if (!enrichThumbnails) freshPage("$pageKey:true") else null)
                ?: return null
            if (!session.sameAuthSession(kickWebSession())) return null
            val cachedLogo = cachedChannel()?.user?.profileImage?.takeIf { it.isNotBlank() }
            if (cachedLogo != null) {
                page.videos.forEach { video ->
                    if (video.profileImageUrl.isNullOrBlank()) {
                        video.profileImageUrl = cachedLogo
                    }
                }
            }
            return page
        }
        if (!forceRefresh) {
            lookupCachedPage()?.let { return it }
        }

        val targetUrl = buildKickUrl(
            baseUrl = "https://kick.com/api/v2/channels/${urlEncode(channelSlug)}/videos",
            extraQuery = buildMap {
                if (cursor.isNullOrBlank()) {
                    put("page", "1")
                    put("limit", pageSize.toString())
                } else {
                    put("cursor", cursor)
                }
            }
        )

        val raw = coalesceChannelRequest(inFlightVideoPageRequests, "$cacheScope|$targetUrl") {
            try {
                getRaw(targetUrl, isKickWeb = true, session = session)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                null
            }
        }
        if (raw != null && session.sameAuthSession(kickWebSession())) {
            val root = runCatching { json.parseToJsonElement(raw) }.getOrNull()
            val arrays = root?.let(::extractVideoArrays).orEmpty()
            if (root != null && arrays.isNotEmpty()) {
                val cached = cachedChannel()
                val login = cached?.slug ?: channelSlug
                val channelName = cached?.user?.username ?: cached?.slug ?: channelSlug
                val channelLogo = cached?.user?.profileImage
                val webThumbnails = if (enrichThumbnails) {
                    getWebThumbnailsForPage(arrays, cached?.id?.toString() ?: channelId)
                } else emptyList()
                val parsed = parseVideos(
                    arrays = arrays,
                    channelId = channelId,
                    channelLogin = login,
                    channelName = channelName,
                    channelLogo = channelLogo,
                    webThumbnails = webThumbnails,
                )
                if (!session.sameAuthSession(kickWebSession())) return null
                return KickVideoPage(
                    // Kick may ignore the requested page size; its cursor covers the whole response.
                    videos = parsed.map { it.video },
                    nextCursor = (root as? JsonObject)?.let(::extractNextCursor)
                ).also { videoPagesCache[cacheKey] = System.currentTimeMillis() to it }
            }
        }

        return null
    }

    private fun String?.toNumericIdOrNull(): String? =
        this?.trim()?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }

    private fun JsonObject.isLiveFlag(): Boolean =
        primitiveOrNull("is_live").equals("true", ignoreCase = true)

    private fun extractRawVideoThumbnail(item: JsonObject): String? =
        extractImageUrl(item.objOrNull("thumbnail"))
            ?: item.primitiveOrNull("preview_thumbnail_url")
            ?: item.primitiveOrNull("thumbnail_url")

    private fun JsonObject.needsVodThumbnail(thumbnail: String? = extractRawVideoThumbnail(this)): Boolean =
        !isLiveFlag() && (
            thumbnail.isNullOrBlank() || KickApiHelper.isStaticKickChannelThumbnailUrl(thumbnail) ||
                thumbnail.startsWith("https://files.kick.com/images/default-thumbnail", ignoreCase = true)
            )

    private suspend fun getWebThumbnailsForPage(
        arrays: List<JsonArray>,
        fallbackChannelId: String?,
    ): List<WebVideoMetadata> {
        val videos = arrays.asSequence().flatMap { it.asSequence() }.filterIsInstance<JsonObject>()
        if (videos.none { it.needsVodThumbnail() }) return emptyList()
        val numericChannelId = videos.firstNotNullOfOrNull { it.primitiveOrNull("channel_id").toNumericIdOrNull() }
            ?: fallbackChannelId.toNumericIdOrNull()
            ?: return emptyList()
        return getWebChannelVideos(numericChannelId)
    }

    private data class WebVideoMetadata(
        val id: String,
        val startTimeMillis: Long,
        val title: String?,
        val durationSeconds: Long?,
        val thumbnailUrl: String?,
        val isLive: Boolean,
        val channelLogin: String?,
        val channelName: String?,
    )

    private fun List<WebVideoMetadata>.matchWebVideo(
        startTime: String?,
        title: String?,
        durationSeconds: String?,
    ): WebVideoMetadata? {
        if (isEmpty()) return null
        val startTimeMillis = startTime?.let(KickApiHelper::parseIso8601DateUTC) ?: return null
        val exactMatches = filter { it.startTimeMillis == startTimeMillis }
        if (exactMatches.isNotEmpty()) return exactMatches.singleOrNull()
        val expectedTitle = title?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val duration = durationSeconds?.toLongOrNull() ?: return null
        return singleOrNull {
            kotlin.math.abs(it.startTimeMillis - startTimeMillis) <= 120_000L &&
                expectedTitle.equals(it.title, ignoreCase = true) &&
                it.durationSeconds != null && kotlin.math.abs(it.durationSeconds - duration) <= 5L
        }
    }

    private fun parseWebVideoMetadata(obj: JsonObject): WebVideoMetadata? {
        val thumb = extractImageUrl(obj.objOrNull("thumbnail"))
            ?.takeUnless(KickApiHelper::isStaticKickChannelThumbnailUrl)
        val startTimeMillis = normalizeDate(obj.primitiveOrNull("start_time") ?: obj.primitiveOrNull("created_at"))
            ?.let(KickApiHelper::parseIso8601DateUTC) ?: return null
        val channel = obj.objOrNull("channel")
        return WebVideoMetadata(
            id = obj.primitiveOrNull("id") ?: return null,
            startTimeMillis = startTimeMillis,
            title = (obj.primitiveOrNull("title") ?: obj.primitiveOrNull("session_title"))?.trim(),
            durationSeconds = obj.firstLongOrNull("duration_seconds", "length_seconds", "duration")
                ?.takeIf { it >= 0L },
            thumbnailUrl = thumb,
            isLive = obj.isLiveFlag(),
            channelLogin = channel?.primitiveOrNull("slug"),
            channelName = channel?.primitiveOrNull("username"),
        )
    }

    private suspend fun getWebChannelVideo(numericChannelId: String, videoId: String): WebVideoMetadata? {
        val url = "https://web.kick.com/api/v1/channels/${urlEncode(numericChannelId)}/videos/${urlEncode(videoId)}"
        val raw = try {
            getRaw(url, isKickWeb = true)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return null
        }
        val root = runCatching { json.parseToJsonElement(raw) }.getOrNull()
        val obj = (root as? JsonObject)?.objOrNull("data") ?: root as? JsonObject ?: return null
        return parseWebVideoMetadata(obj)
    }

    private suspend fun getWebChannelVideos(numericChannelId: String): List<WebVideoMetadata> {
        val session = kickWebSession()
        val cacheKey = "${authScopedCacheKey(session)}|$numericChannelId"
        fun cachedVideos(): List<WebVideoMetadata>? = webChannelVideosCache[cacheKey]?.let { (cachedAt, cached) ->
            if (System.currentTimeMillis() - cachedAt <= livestreamCacheTtlMs) {
                cached
            } else null
        }
        val videos = cachedVideos() ?: coalesceChannelRequest(inFlightWebChannelVideosRequests, cacheKey) {
            cachedVideos()?.let { return@coalesceChannelRequest it }
            val url = "https://web.kick.com/api/v1/channels/${urlEncode(numericChannelId)}/videos"
            val raw = try {
                getRaw(url, isKickWeb = true, session = session)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                return@coalesceChannelRequest emptyList()
            }
            val root = runCatching { json.parseToJsonElement(raw) }.getOrNull() as? JsonObject
                ?: return@coalesceChannelRequest emptyList()
            val data = root.arrayOrNull("data") ?: return@coalesceChannelRequest emptyList()
            val entries = data.mapNotNull { element ->
                (element as? JsonObject)?.let(::parseWebVideoMetadata)
            }
            if (session.sameAuthSession(kickWebSession())) {
                webChannelVideosCache[cacheKey] = System.currentTimeMillis() to entries
            }
            entries
        }
        return videos.takeIf { session.sameAuthSession(kickWebSession()) }.orEmpty()
    }

    suspend fun getChannelClips(channelSlug: String, channelId: String? = null, limit: Int = 20): List<Clip> =
        collectUniqueClips(limit) { cursor ->
            getChannelClipsPage(
                channelSlug = channelSlug,
                channelId = channelId,
                limit = limit,
                cursor = cursor,
            )
        }

    suspend fun getChannelClipsPage(
        channelSlug: String,
        channelId: String? = null,
        limit: Int = 20,
        sort: String? = null,
        time: String? = null,
        cursor: String? = null,
    ): KickClipPage? {
        val cached = getCachedChannel(channelSlug)
            ?: channelId?.takeIf { it.isNotBlank() }?.let(::getCachedChannel)
        val login = cached?.slug ?: channelSlug
        val channelName = cached?.user?.username ?: cached?.slug ?: channelSlug
        val channelLogo = cached?.user?.profileImage
        val pageSize = limit.coerceIn(20, 100)
        val resolvedSort = resolveKickClipSort(sort)
        val resolvedTime = when (time?.trim()?.lowercase(Locale.ROOT)) {
            "day", "today" -> "day"
            "week" -> "week"
            "month" -> "month"
            "all" -> "all"
            else -> null
        }

        val targetUrl = buildKickUrl(
            baseUrl = "https://kick.com/api/v2/channels/${urlEncode(channelSlug)}/clips",
            extraQuery = buildMap {
                put("sort", resolvedSort)
                resolvedTime?.let { put("time", it) }
                if (cursor.isNullOrBlank()) {
                    put("page", "1")
                    put("limit", pageSize.toString())
                } else {
                    put("cursor", cursor)
                }
            }
        )

        val clipsPage = collectClipPages(
            initialUrls = listOf(targetUrl),
            limit = pageSize,
            maxPages = 1,
            channelId = channelId,
            channelLogin = login,
            channelName = channelName,
            channelLogo = channelLogo,
        )
        if (clipsPage != null) {
            return clipsPage
        }

        return null
    }

    suspend fun getCategoryClips(
        categorySlug: String,
        gameId: String? = null,
        gameName: String? = null,
        limit: Int = 20,
        time: String? = null,
    ): List<Clip> = collectUniqueClips(limit) { cursor ->
        getCategoryClipsPage(
            categorySlug = categorySlug,
            gameId = gameId,
            gameName = gameName,
            limit = limit,
            time = time,
            cursor = cursor,
        )
    }

    private suspend fun collectUniqueClips(
        limit: Int,
        fetchPage: suspend (cursor: String?) -> KickClipPage?,
    ): List<Clip> {
        var cursor: String? = null
        val collected = linkedMapOf<String, Clip>()
        val visitedCursors = mutableSetOf<String?>(null)
        var pagesFetched = 0
        var hasMore = true
        while (hasMore && collected.size < limit && pagesFetched < 10) {
            val page = fetchPage(cursor)
            if (page == null) {
                hasMore = false
            } else {
                pagesFetched++
                page.clips.forEach { clip ->
                    val id = clip.id ?: return@forEach
                    collected.putIfAbsent(id, clip)
                }
                cursor = page.nextCursor?.takeIf {
                    it.isNotBlank() && page.clips.isNotEmpty() && visitedCursors.add(it)
                }
                hasMore = cursor != null
            }
        }
        return collected.values.take(limit)
    }

    suspend fun getCategoryClipsPage(
        categorySlug: String,
        gameId: String? = null,
        gameName: String? = null,
        limit: Int = 20,
        sort: String? = null,
        time: String? = null,
        cursor: String? = null,
    ): KickClipPage? {
        val normalizedSlug = categorySlug.trim().lowercase(Locale.ROOT)
        if (normalizedSlug.isBlank()) return null

        val pageSize = limit.coerceIn(20, 100)
        val resolvedSort = resolveKickClipSort(sort)
        val resolvedTime = when (time?.trim()?.lowercase(Locale.ROOT)) {
            "day", "today" -> "day"
            "week" -> "week"
            "month" -> "month"
            "all" -> "all"
            else -> null
        }
        val targetUrl = buildPagedKickUrl(
            baseUrl = "https://kick.com/api/v2/categories/${urlEncode(normalizedSlug)}/clips",
            page = 1,
            limit = pageSize,
            extraQuery = buildMap {
                put("sort", resolvedSort)
                resolvedTime?.let { put("time", it) }
                cursor?.let { put("cursor", it) }
            },
        )
        return collectClipPages(
            initialUrls = listOf(targetUrl),
            limit = pageSize,
            maxPages = 1,
            gameId = gameId,
            gameSlug = normalizedSlug,
            gameName = gameName,
        )
    }

    private fun resolveKickClipSort(sort: String?): String = when (sort?.trim()?.lowercase(Locale.ROOT)) {
        "time", "date" -> "date"
        else -> "view"
    }

    private suspend fun collectClipPages(
        initialUrls: List<String>,
        limit: Int,
        maxPages: Int,
        channelId: String? = null,
        channelLogin: String? = null,
        channelName: String? = null,
        channelLogo: String? = null,
        gameId: String? = null,
        gameSlug: String? = null,
        gameName: String? = null,
    ): KickClipPage? {
        val attemptedInitialUrls = mutableSetOf<String>()
        initialUrls.forEach { initialUrl ->
            if (!attemptedInitialUrls.add(initialUrl)) return@forEach
            val visitedPageUrls = mutableSetOf<String>()
            val collected = linkedMapOf<String, Clip>()
            var currentUrl: String? = initialUrl
            var pageCount = 0
            var nextCursor: String? = null
            while (!currentUrl.isNullOrBlank() && visitedPageUrls.add(currentUrl) && pageCount < maxPages && collected.size < limit) {
                val page = loadClipPage(
                    url = currentUrl,
                    limit = limit,
                    channelId = channelId,
                    channelLogin = channelLogin,
                    channelName = channelName,
                    channelLogo = channelLogo,
                    gameId = gameId,
                    gameSlug = gameSlug,
                    gameName = gameName,
                ) ?: break
                if (page.clips.isEmpty()) return KickClipPage(emptyList(), page.nextCursor)
                page.clips.forEach { clip ->
                    clip.id?.let { id ->
                        if (collected[id] == null) {
                            collected[id] = clip
                        }
                    }
                }
                nextCursor = page.nextCursor
                val nextExplicit = page.nextPageUrl
                currentUrl = when {
                    !nextExplicit.isNullOrBlank() -> resolveKickPageUrl(nextExplicit)
                    else -> buildNextPageUrl(currentUrl, pageCount + 2).takeIf { nextCandidate ->
                        nextCandidate != currentUrl && !visitedPageUrls.contains(nextCandidate)
                    }
                }
                if (page.clips.isEmpty()) {
                    currentUrl = null
                }
                pageCount++
            }
            if (collected.isNotEmpty()) {
                return KickClipPage(
                    clips = collected.values.take(limit),
                    nextCursor = nextCursor
                )
            }
        }
        return null
    }

    private suspend fun loadClipPage(
        url: String,
        limit: Int,
        channelId: String? = null,
        channelLogin: String? = null,
        channelName: String? = null,
        channelLogo: String? = null,
        gameId: String? = null,
        gameSlug: String? = null,
        gameName: String? = null,
    ): KickClipPageResult? {
        val root = try {
            json.parseToJsonElement(getRaw(url, isKickWeb = true))
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return null
        }
        if (extractClipArrays(root).isEmpty()) return null
        val parsed = parseClips(
            roots = listOf(root),
            channelId = channelId,
            channelLogin = channelLogin,
            channelName = channelName,
            channelLogo = channelLogo,
            gameId = gameId,
            gameSlug = gameSlug,
            gameName = gameName,
            limit = limit
        )
        val nextCursor = (root as? JsonObject)?.let(::extractNextCursor)
        val nextPageUrl = (root as? JsonObject)?.let { extractNextPageUrl(it, url) }
        return KickClipPageResult(
            clips = parsed,
            nextCursor = nextCursor,
            nextPageUrl = nextPageUrl
        )
    }

    private fun extractNextPageUrl(root: JsonObject, currentUrl: String): String? {
        return root.firstPrimitiveOrNull("next_page_url", "nextPageUrl")
            ?: root.objOrNull("pagination")?.firstPrimitiveOrNull("next_page_url", "nextPageUrl", "next")
            ?: root.objOrNull("meta")?.firstPrimitiveOrNull("next_page_url", "nextPageUrl", "next")
            ?: root.objOrNull("links")?.firstPrimitiveOrNull("next", "next_page_url")
            ?: root.objOrNull("data")?.firstPrimitiveOrNull("next_page_url", "nextPageUrl")
            ?: root.objOrNull("data")?.objOrNull("pagination")?.firstPrimitiveOrNull("next_page_url", "nextPageUrl", "next")
            ?: root.objOrNull("data")?.objOrNull("links")?.firstPrimitiveOrNull("next", "next_page_url")
            ?: root.objOrNull("status")?.firstPrimitiveOrNull("next_page_url", "nextPageUrl")
            ?: root.objOrNull("status")?.objOrNull("pagination")?.firstPrimitiveOrNull("next_page_url", "nextPageUrl", "next")
            ?: root.objOrNull("status")?.objOrNull("links")?.firstPrimitiveOrNull("next", "next_page_url")
            ?: extractCursorNextPageUrl(root, currentUrl)
    }

    private fun extractNextCursor(root: JsonObject): String? {
        return root.firstPrimitiveOrNull("cursor", "next_cursor", "nextCursor")
            ?: root.objOrNull("data")?.firstPrimitiveOrNull("cursor", "next_cursor", "nextCursor")
            ?: root.objOrNull("status")?.firstPrimitiveOrNull("cursor", "next_cursor", "nextCursor")
            ?: root.objOrNull("pagination")?.firstPrimitiveOrNull("cursor", "next_cursor", "nextCursor")
    }

    private fun extractCursorNextPageUrl(root: JsonObject, currentUrl: String): String? {
        val cursor = root.firstPrimitiveOrNull("cursor", "next_cursor", "nextCursor")
            ?: root.objOrNull("data")?.firstPrimitiveOrNull("cursor", "next_cursor", "nextCursor")
            ?: root.objOrNull("status")?.firstPrimitiveOrNull("cursor", "next_cursor", "nextCursor")
            ?: root.objOrNull("pagination")?.firstPrimitiveOrNull("cursor", "next_cursor", "nextCursor")
        if (cursor.isNullOrBlank()) return null
        val builder = currentUrl.toHttpUrlOrNull()?.newBuilder() ?: return null
        builder.setQueryParameter("cursor", cursor)
        return builder.build().toString()
    }

    private fun buildKickUrl(baseUrl: String, extraQuery: Map<String, String> = emptyMap()): String {
        val builder = baseUrl.toHttpUrlOrNull()?.newBuilder() ?: return baseUrl
        extraQuery.forEach { (key, value) ->
            builder.setQueryParameter(key, value)
        }
        return builder.build().toString()
    }

    private fun buildPagedKickUrl(baseUrl: String, page: Int, limit: Int, extraQuery: Map<String, String> = emptyMap()): String {
        val builder = baseUrl.toHttpUrlOrNull()?.newBuilder() ?: return baseUrl
        builder.setQueryParameter("page", page.toString())
        builder.setQueryParameter("limit", limit.toString())
        extraQuery.forEach { (key, value) ->
            builder.setQueryParameter(key, value)
        }
        return builder.build().toString()
    }

    private fun buildNextPageUrl(currentUrl: String, nextPage: Int): String? {
        val builder = currentUrl.toHttpUrlOrNull()?.newBuilder() ?: return null
        builder.setQueryParameter("page", nextPage.toString())
        if (builder.build().queryParameter("limit").isNullOrBlank()) {
            builder.setQueryParameter("limit", "100")
        }
        return builder.build().toString()
    }

    private fun resolveKickPageUrl(value: String): String {
        return if (value.startsWith("http://", ignoreCase = true) || value.startsWith("https://", ignoreCase = true)) {
            value
        } else {
            "https://kick.com${if (value.startsWith('/')) value else "/$value"}"
        }
    }

    private data class ParsedKickVideo(val video: Video, val hasBroadcastId: Boolean)

    private fun JsonObject.kickVodBroadcastId(): String? =
        objOrNull("livestream")?.primitiveOrNull("id")
            ?: primitiveOrNull("livestream_id")
            ?: primitiveOrNull("live_stream_id")

    private fun preferVodFallback(current: Video?, candidateId: String?): Boolean =
        current == null || (current.id.toNumericIdOrNull() == null && candidateId.toNumericIdOrNull() != null)

    private fun playableLinkedVideo(video: Video, requestedId: String, fallback: Video? = null): Video? {
        val url = video.url?.takeIf { it.isNotBlank() } ?: fallback?.url ?: return null
        val recordId = video.videoRecordId ?: fallback?.videoRecordId
            ?: fallback?.id.toNumericIdOrNull()?.takeUnless { it == video.id }
        val uuid = video.uuid ?: fallback?.uuid ?: requestedId.takeIf(KickSubOnlyVodUtils::isUuidShaped)
        if (fallback == null && recordId == video.videoRecordId && uuid == video.uuid) return video
        return Video(
            id = video.id,
            source = video.source,
            url = url,
            channelId = video.channelId ?: fallback?.channelId,
            channelLogin = video.channelLogin ?: fallback?.channelLogin,
            channelName = video.channelName ?: fallback?.channelName,
            title = video.title ?: fallback?.title,
            uploadDate = video.uploadDate ?: fallback?.uploadDate,
            thumbnailUrl = video.thumbnailUrl ?: fallback?.thumbnailUrl,
            viewCount = video.viewCount ?: fallback?.viewCount,
            type = video.type,
            duration = video.duration ?: fallback?.duration,
            gameId = video.gameId ?: fallback?.gameId,
            gameSlug = video.gameSlug ?: fallback?.gameSlug,
            gameName = video.gameName ?: fallback?.gameName,
            profileImageUrl = video.profileImageUrl ?: fallback?.profileImageUrl,
            animatedPreviewURL = video.animatedPreviewURL ?: fallback?.animatedPreviewURL,
            uuid = uuid,
            slug = video.slug ?: fallback?.slug,
            vodId = video.vodId ?: fallback?.vodId,
            isLive = video.isLive,
            videoRecordId = recordId,
            startedAt = video.startedAt ?: fallback?.startedAt,
        )
    }

    private fun parseVideos(
        arrays: List<JsonArray>,
        channelId: String?,
        channelLogin: String?,
        channelName: String?,
        channelLogo: String?,
        webThumbnails: List<WebVideoMetadata> = emptyList(),
    ): List<ParsedKickVideo> {
        return arrays.asSequence().flatMap { it.asSequence() }
            .mapNotNull { element ->
                val item = element as? JsonObject ?: return@mapNotNull null
                val broadcastId = item.kickVodBroadcastId()
                val id = broadcastId ?: item.primitiveOrNull("id")
                    ?: item.primitiveOrNull("video_id")
                    ?: return@mapNotNull null
                val uuid = item.objOrNull("video")?.primitiveOrNull("uuid")
                    ?: item.primitiveOrNull("uuid")
                val slug = item.primitiveOrNull("slug")
                val title = item.primitiveOrNull("session_title")
                    ?: item.primitiveOrNull("title")
                    ?: item.primitiveOrNull("name")
                val createdAt = item.primitiveOrNull("created_at")
                    ?: item.primitiveOrNull("start_time")
                    ?: item.primitiveOrNull("published_at")
                val startTime = normalizeDate(item.primitiveOrNull("start_time"))
                val uploadDate = normalizeDate(createdAt)
                val videoUrl = extractKickVideoUrl(item)
                val duration = videoDurationSeconds(item)
                val rawThumbnail = extractRawVideoThumbnail(item)
                val thumbnail = if (item.needsVodThumbnail(rawThumbnail)) {
                    webThumbnails.matchWebVideo(
                        startTime = startTime ?: uploadDate,
                        title = title,
                        durationSeconds = duration,
                    )?.thumbnailUrl ?: KickApiHelper.deriveIvsVodThumbnailUrl(videoUrl) ?: rawThumbnail
                } else {
                    rawThumbnail
                }
                val viewCount = item.intOrNull("views")
                    ?: item.intOrNull("view_count")
                    ?: item.intOrNull("viewer_count")
                val category = item.arrayOrNull("categories")?.firstNotNullOfOrNull { categoryElement ->
                    (categoryElement as? JsonObject)?.let { categoryObject ->
                        Triple(
                            categoryObject.primitiveOrNull("id"),
                            categoryObject.primitiveOrNull("slug"),
                            categoryObject.primitiveOrNull("name"),
                        )
                    }
                } ?: item.objOrNull("category")?.let { categoryObject ->
                    Triple(
                        categoryObject.primitiveOrNull("id"),
                        categoryObject.primitiveOrNull("slug"),
                        categoryObject.primitiveOrNull("name"),
                    )
                }
                val itemChannel = item.objOrNull("channel")
                    ?: item.objOrNull("livestream")?.objOrNull("channel")
                val itemUser = item.objOrNull("user")
                    ?: itemChannel?.objOrNull("user")
                val videoChannelId = item.primitiveOrNull("channel_id")
                    ?: itemChannel?.primitiveOrNull("id")
                    ?: channelId
                val videoChannelLogin = item.primitiveOrNull("channel_slug")
                    ?: itemChannel?.primitiveOrNull("slug")
                    ?: itemChannel?.primitiveOrNull("username")?.lowercase(Locale.ROOT)
                    ?: itemUser?.primitiveOrNull("username")?.lowercase(Locale.ROOT)
                    ?: channelLogin
                val videoChannelName = item.primitiveOrNull("channel_name")
                    ?: itemChannel?.primitiveOrNull("username")
                    ?: itemUser?.primitiveOrNull("username")
                    ?: itemChannel?.primitiveOrNull("name")
                    ?: channelName
                    ?: videoChannelLogin
                val videoChannelLogo = item.primitiveOrNull("channel_profile_pic")
                    ?: itemChannel?.primitiveOrNull("profile_picture")
                    ?: itemChannel?.primitiveOrNull("profile_pic")
                    ?: itemChannel?.primitiveOrNull("profilepic")
                    ?: itemChannel?.primitiveOrNull("profilePic")
                    ?: itemUser?.primitiveOrNull("profile_pic")
                    ?: itemUser?.primitiveOrNull("profile_picture")
                    ?: itemUser?.primitiveOrNull("profilepic")
                    ?: itemUser?.primitiveOrNull("profilePic")
                    ?: channelLogo
                val ingestVodId = item.objOrNull("livestream")?.primitiveOrNull("vod_id")
                    ?: item.primitiveOrNull("vod_id")
                val video = Video(
                    id = id,
                    source = AppConstants.KICK,
                    url = videoUrl,
                    channelId = videoChannelId,
                    channelLogin = videoChannelLogin,
                    channelName = videoChannelName,
                    title = title,
                    uploadDate = uploadDate,
                    thumbnailUrl = thumbnail,
                    viewCount = viewCount,
                    type = "ARCHIVE",
                    isLive = item.isLiveFlag(),
                    videoRecordId = item.objOrNull("video")?.primitiveOrNull("id")
                        ?: item.primitiveOrNull("video_id")?.takeUnless { it == id }
                        ?: item.primitiveOrNull("id")?.takeUnless { it == id },
                    duration = duration,
                    gameId = category?.first,
                    gameSlug = category?.second,
                    gameName = category?.third,
                    profileImageUrl = videoChannelLogo,
                    uuid = uuid,
                    slug = slug,
                    vodId = ingestVodId,
                    startedAt = startTime,
                )
                ParsedKickVideo(video, broadcastId != null)
            }
            .distinctBy { it.video.id }
            .sortedByDescending { it.video.uploadDate }
            .toList()
    }

    private fun parseClips(
        roots: List<JsonElement>,
        channelId: String? = null,
        channelLogin: String? = null,
        channelName: String? = null,
        channelLogo: String? = null,
        gameId: String? = null,
        gameSlug: String? = null,
        gameName: String? = null,
        limit: Int,
    ): List<Clip> {
        val arrays = roots.asSequence().flatMap { root ->
            extractClipArrays(root).asSequence()
        }
        return arrays.flatMap { array -> array.asSequence() }
            .mapNotNull { element ->
                val item = element as? JsonObject ?: return@mapNotNull null
                val id = item.primitiveOrNull("slug")
                    ?: item.primitiveOrNull("id")
                    ?: item.primitiveOrNull("clip_id")
                    ?: return@mapNotNull null
                val title = item.primitiveOrNull("title")
                    ?: item.primitiveOrNull("session_title")
                    ?: item.primitiveOrNull("name")
                val createdAt = item.primitiveOrNull("created_at")
                    ?: item.primitiveOrNull("published_at")
                    ?: item.objOrNull("clip")?.primitiveOrNull("created_at")
                    ?: item.objOrNull("clip")?.primitiveOrNull("published_at")
                    ?: item.objOrNull("video")?.primitiveOrNull("created_at")
                    ?: item.objOrNull("video")?.primitiveOrNull("published_at")
                val replayStartTime = item.clipReplayStartTime(createdAt)
                val thumbnail = extractImageUrl(item.objOrNull("thumbnail"))
                    ?: item.primitiveOrNull("thumbnail_url")
                    ?: item.primitiveOrNull("preview_thumbnail_url")
                val viewCount = item.intOrNull("views_count")
                    ?: item.intOrNull("views")
                    ?: item.intOrNull("view_count")
                    ?: item.intOrNull("viewer_count")
                val duration = item.intOrNull("duration_seconds")?.toDouble()
                    ?: item.intOrNull("duration")?.toDouble()
                    ?: item.intOrNull("clip_duration")?.toDouble()
                val vodOffset = item.clipVodOffset()
                val clipUrl = item.primitiveOrNull("playback_url")
                    ?: item.primitiveOrNull("video_url")
                    ?: item.primitiveOrNull("clip_url")
                    ?: item.objOrNull("video")?.primitiveOrNull("url")
                    ?: item.objOrNull("clip")?.primitiveOrNull("url")
                val videoId = item.primitiveOrNull("video_id")
                    ?: item.objOrNull("vod")?.primitiveOrNull("id")
                    ?: item.objOrNull("video")?.primitiveOrNull("id")
                val category = item.arrayOrNull("categories")?.firstNotNullOfOrNull { categoryElement ->
                    (categoryElement as? JsonObject)?.let { categoryObject ->
                        Triple(
                            categoryObject.primitiveOrNull("id"),
                            categoryObject.primitiveOrNull("slug"),
                            categoryObject.primitiveOrNull("name"),
                        )
                    }
                } ?: item.objOrNull("category")?.let { categoryObject ->
                    Triple(
                        categoryObject.primitiveOrNull("id"),
                        categoryObject.primitiveOrNull("slug"),
                        categoryObject.primitiveOrNull("name"),
                    )
                }
                val itemChannel = item.objOrNull("channel")
                val itemChannelUser = itemChannel?.objOrNull("user")
                val clipChannelId = item.primitiveOrNull("channel_id")
                    ?: itemChannel?.primitiveOrNull("id")
                    ?: channelId
                val clipChannelLogin = item.primitiveOrNull("channel_slug")
                    ?: itemChannel?.primitiveOrNull("slug")
                    ?: itemChannel?.primitiveOrNull("username")?.lowercase(Locale.ROOT)
                    ?: itemChannelUser?.primitiveOrNull("username")?.lowercase(Locale.ROOT)
                    ?: channelLogin
                val clipChannelName = item.primitiveOrNull("channel_name")
                    ?: itemChannel?.primitiveOrNull("username")
                    ?: itemChannelUser?.primitiveOrNull("username")
                    ?: itemChannel?.primitiveOrNull("name")
                    ?: channelName
                    ?: clipChannelLogin
                val clipProfileImage = itemChannel?.primitiveOrNull("profile_picture")
                    ?: itemChannel?.primitiveOrNull("profile_pic")
                    ?: itemChannel?.primitiveOrNull("profile_image")
                    ?: itemChannelUser?.primitiveOrNull("profile_image")
                    ?: itemChannelUser?.primitiveOrNull("profile_pic")
                    ?: itemChannelUser?.primitiveOrNull("profile_picture")
                    ?: item.primitiveOrNull("channel_profile_pic")
                    ?: channelLogo

                val itemCreator = item.objOrNull("creator")
                val clipCreatorId = item.primitiveOrNull("user_id")
                    ?: itemCreator?.primitiveOrNull("id")
                val clipCreatorLogin = itemCreator?.primitiveOrNull("slug")
                    ?: itemCreator?.primitiveOrNull("username")?.lowercase(Locale.ROOT)
                val clipCreatorName = itemCreator?.primitiveOrNull("username")
                    ?: itemCreator?.primitiveOrNull("name")
                    ?: clipCreatorLogin
                val clipCreatorProfileImage = itemCreator?.primitiveOrNull("profile_picture")
                    ?: itemCreator?.primitiveOrNull("profile_pic")
                    ?: itemCreator?.primitiveOrNull("profile_image")
                Clip(
                    id = id,
                    channelId = clipChannelId,
                    channelLogin = clipChannelLogin,
                    channelName = clipChannelName,
                    clipUrl = clipUrl,
                    replayStartTime = normalizeDate(replayStartTime),
                    videoId = videoId,
                    vodOffset = vodOffset,
                    gameId = category?.first ?: gameId,
                    gameSlug = category?.second ?: gameSlug,
                    gameName = category?.third ?: gameName,
                    title = title,
                    viewCount = viewCount,
                    uploadDate = normalizeDate(createdAt),
                    thumbnailUrl = thumbnail,
                    duration = duration,
                    profileImageUrl = clipProfileImage,
                    creatorId = clipCreatorId,
                    creatorLogin = clipCreatorLogin,
                    creatorName = clipCreatorName,
                    creatorProfileImageUrl = clipCreatorProfileImage,
                )
            }
            .distinctBy { it.id }
            .sortedWith(
                compareByDescending<Clip> { it.viewCount ?: -1 }
                    .thenByDescending { it.uploadDate }
            )
            .take(limit)
            .toList()
    }

    private fun JsonObject.clipReplayStartTime(fallback: String?): String? =
        primitiveOrNull("started_at")
            ?: primitiveOrNull("start_time")
            ?: primitiveOrNull("clip_start_time")
            ?: objOrNull("clip")?.primitiveOrNull("started_at")
            ?: objOrNull("clip")?.primitiveOrNull("start_time")
            ?: objOrNull("video")?.primitiveOrNull("started_at")
            ?: objOrNull("video")?.primitiveOrNull("start_time")
            ?: fallback

    private fun JsonObject.clipVodOffset(): Int? =
        intOrNull("vod_starts_at")
            ?: intOrNull("video_offset")
            ?: intOrNull("vod_offset")
            ?: objOrNull("video")?.intOrNull("offset")
            ?: objOrNull("video")?.intOrNull("video_offset")

    suspend fun getRecentMessages(channelOrChatroomId: String): KickMessagesData {
        val raw = getRaw("https://kick.com/api/v2/channels/${urlEncode(channelOrChatroomId)}/messages")
        val root = runCatching { json.parseToJsonElement(raw) }.getOrElse { error ->
            throw error
        }
        return parseKickMessagesData(root, raw).also { parsed ->
            if (parsed.messages.isEmpty() && isKickRecentChatDebugEnabled()) {
                Log.w(
                    "KickRecentChat",
                    "empty recent source=$channelOrChatroomId body=${raw.take(600).replace('\n', ' ')}"
                )
            }
        }
    }

    suspend fun getChatHistory(channelOrChatroomId: String, startTime: String, cursor: String? = null, requireCompletePage: Boolean = false): KickMessagesData {
        val query = if (!cursor.isNullOrBlank()) {
            "cursor=${urlEncode(cursor)}"
        } else {
            "start_time=${urlEncode(startTime)}"
        }
        val url = "https://web.kick.com/api/v1/chat/${urlEncode(channelOrChatroomId)}/history?$query"
        val raw = getRaw(url, isKickWeb = true)
        awaitBadgeCacheRestored()
        val root = json.parseToJsonElement(raw)
        return parseChatHistoryPage(root, raw, requireCompletePage).also { parsed ->
            if (parsed.messages.isEmpty() && isKickRecentChatDebugEnabled()) {
                Log.w(
                    "KickRecentChat",
                    "empty history source=$channelOrChatroomId start=$startTime cursor=${cursor ?: "-"} body=${raw.take(600).replace('\n', ' ')}"
                )
            }
        }
    }

    suspend fun getLiveChatHistory(channelOrChatroomId: String): KickMessagesData {
        val url = "https://web.kick.com/api/v1/chat/${urlEncode(channelOrChatroomId)}/history"
        val raw = getRaw(url, isKickWeb = true)
        awaitBadgeCacheRestored()
        val root = json.parseToJsonElement(raw)
        return parseChatHistoryPage(root, raw).also { parsed ->
            if (parsed.messages.isEmpty() && isKickRecentChatDebugEnabled()) {
                Log.d(
                    "KickRecentChat",
                    "empty live history source=$channelOrChatroomId body=${raw.take(600).replace('\n', ' ')}"
                )
            }
        }
    }

    private fun parseChatHistoryPage(root: JsonElement, raw: String, requireCompletePage: Boolean = false): KickMessagesData {
        val envelope = root as? JsonObject
        val data = envelope?.get("data")
        val rows = root as? JsonArray
            ?: envelope?.get("messages") as? JsonArray
            ?: (data as? JsonObject)?.get("messages") as? JsonArray
            ?: data as? JsonArray
            ?: throw IOException("Kick chat history response has no message list")
        val page = parseKickMessagesData(root, raw)
        val incomplete = requireCompletePage && (rows.size != page.messages.size ||
            page.messages.any { it.createdAt?.let(KickApiHelper::parseIso8601DateUTC) == null })
        if (incomplete || (rows.isNotEmpty() && page.messages.isEmpty())) {
            throw IOException("Unreadable Kick chat history page")
        }
        return page
    }

    internal suspend fun resolveNumericChannelId(channelId: String?, channelLogin: String?): String? {
        val login = channelLogin?.trim()?.takeIf { it.isNotBlank() }
        val cached = login?.let { getCachedChannel(it)?.id?.toString() }
        if (!cached.isNullOrBlank()) return cached
        if (login != null) {
            val fetched = runCatching { getChannel(login, prefetchBadgeCatalog = false) }.getOrNull()?.id?.toString()
            if (!fetched.isNullOrBlank()) return fetched
        }
        return channelId?.trim()?.takeIf { it.isNotBlank() }
    }

    /**
     * Requires a logged-in web session. Bots are skipped — the consumer is
     * @-mention autocomplete, which only wants human participants.
     */
    suspend fun getActiveChatters(channelId: String, channelLogin: String? = null): List<String> = withContext(Dispatchers.IO) {
        val targetId = resolveNumericChannelId(channelId, channelLogin) ?: channelId
        val raw = runCatching {
            executeKickWebSessionRequest(
                "https://web.kick.com/api/v1/channels/${urlEncode(targetId)}/chat/active-chatters"
            )
        }.getOrElse {
            if (targetId != channelId && channelId.isNotBlank()) {
                executeKickWebSessionRequest(
                    "https://web.kick.com/api/v1/channels/${urlEncode(channelId)}/chat/active-chatters"
                )
            } else throw it
        }
        parseActiveChattersResponse(raw)
    }

    suspend fun getChannelViewerList(channelId: String?, channelLogin: String? = null): ChannelViewerList = withContext(Dispatchers.IO) {
        val login = channelLogin?.trim()?.takeIf { it.isNotBlank() }
        // The active-chatters endpoint is keyed by the numeric channel id, so ensure
        // we resolve it from channelLogin if available (e.g. when channelId is broadcaster user id).
        val cid = resolveNumericChannelId(channelId, login)
        if (cid.isNullOrBlank()) {
            val fallbackList = if (!login.isNullOrBlank()) listOf(login) else emptyList()
            return@withContext ChannelViewerList(
                broadcasters = fallbackList,
                moderators = emptyList(),
                vips = emptyList(),
                viewers = emptyList(),
                count = fallbackList.size,
                ogs = emptyList(),
            )
        }

        val fetch = suspend { targetCid: String ->
            val url = "https://web.kick.com/api/v1/channels/${urlEncode(targetCid)}/chat/active-chatters"
            runCatching {
                executeKickWebSessionRequest(url)
            }.getOrElse {
                runCatching {
                    getRaw(url, isKickWeb = true)
                }.getOrNull()
            }
        }

        var raw = fetch(cid)
        if (raw.isNullOrBlank() && !channelId.isNullOrBlank() && channelId != cid) {
            raw = fetch(channelId)
        }

        if (raw.isNullOrBlank()) {
            val fallbackList = if (!login.isNullOrBlank()) listOf(login) else emptyList()
            return@withContext ChannelViewerList(
                broadcasters = fallbackList,
                moderators = emptyList(),
                vips = emptyList(),
                viewers = emptyList(),
                count = fallbackList.size,
                ogs = emptyList(),
            )
        }

        parseChannelViewerListResponse(raw, fallbackBroadcaster = login)
    }

    data class KickCentrifugoChatConnection(
        val wsUrl: String?,
        /** Client id sent in the connection request — must be reused when minting the connection token. */
        val clientId: String,
        /** Provider names the server reports for this channel (e.g. pusher, centrifugo). */
        val providers: List<String>,
    )

    suspend fun getCentrifugoChatConnection(channelId: String?): KickCentrifugoChatConnection? {
        val cid = channelId?.trim()?.takeIf { it.isNotBlank() } ?: return null
        return runCatching {
            val clientId = UUID.randomUUID().toString()
            val url = "https://web.kick.com/api/v1/realtime/channels/${urlEncode(cid)}/chat/connection"
            val payload = JSONObject().apply {
                put("client", JSONObject().apply {
                    put("id", clientId)
                    put("type", "web")
                })
                put("capabilities", JSONObject().apply {
                    put("accepted_providers", org.json.JSONArray().apply {
                        put(JSONObject().apply { put("provider", "centrifugo") })
                    })
                })
            }.toString()
            val raw = executeKickWebSessionRequest(url, payload, post = true, requireAuth = false)
            val root = JSONObject(raw)
            val connections = root.optJSONObject("data")?.optJSONArray("connections")
            var wsUrl: String? = null
            val providers = mutableListOf<String>()
            if (connections != null) {
                for (i in 0 until connections.length()) {
                    val conn = connections.optJSONObject(i) ?: continue
                    val provider = conn.optString("provider")
                    if (provider.isNotBlank()) providers += provider
                    if (provider.equals("centrifugo", ignoreCase = true) && wsUrl.isNullOrBlank()) {
                        wsUrl = conn.optJSONObject("credentials")?.optString("url")
                    }
                }
            }
            KickCentrifugoChatConnection(
                wsUrl = wsUrl?.takeIf { it.isNotBlank() },
                clientId = clientId,
                providers = providers,
            )
        }.onFailure {
            if (it is CancellationException) throw it
            DiagnosticLogger.wIfForeground("KickCentrifugo", "failed to resolve Centrifugo chat connection: ${it.message}")
        }.getOrNull()
    }

    suspend fun getCentrifugoToken(clientId: String? = null): String? {
        return runCatching {
            // The token must be minted for the same client id that was sent in the
            // connection request, otherwise the Centrifugo server cannot bind it.
            val boundClientId = clientId?.trim()?.takeIf { it.isNotBlank() }
                ?: UUID.randomUUID().toString()
            val url = "https://web.kick.com/api/v1/realtime/auth/connection"
            val payload = JSONObject().apply {
                put("client_id", boundClientId)
            }.toString()
            val raw = executeKickWebSessionRequest(url, payload, post = true, requireAuth = false)
            val root = JSONObject(raw)
            root.optJSONObject("data")?.optString("token")?.takeIf { it.isNotBlank() }
        }.onFailure {
            if (it is CancellationException) throw it
            DiagnosticLogger.wIfForeground("KickCentrifugo", "failed to fetch Centrifugo token: ${it.message}")
        }.getOrNull()
    }

    /** Best-effort per-subscription token (official app mints one per channel via realtime/auth/channel). */
    suspend fun getCentrifugoChannelToken(channel: String): String? {
        return runCatching {
            val url = "https://web.kick.com/api/v1/realtime/auth/channel"
            val payload = JSONObject().apply {
                put("channel", channel)
            }.toString()
            val raw = executeKickWebSessionRequest(url, payload, post = true, requireAuth = false)
            val root = JSONObject(raw)
            root.optJSONObject("data")?.optString("token")?.takeIf { it.isNotBlank() }
        }.onFailure {
            if (it is CancellationException) throw it
            DiagnosticLogger.wIfForeground("KickCentrifugo", "failed to fetch Centrifugo channel token: ${it.message}")
        }.getOrNull()
    }

    private fun parseKickMessagesData(root: JsonElement, raw: String): KickMessagesData {
        fun decodeMessagesArray(element: JsonElement?): List<KickMessage>? {
            val array = element as? JsonArray ?: return null
            return runCatching {
                array.mapNotNull { item ->
                    runCatching { json.decodeFromJsonElement(KickMessage.serializer(), item) }.getOrNull()
                }
            }.getOrNull()
        }

        val rootObject = root as? JsonObject
        val dataElement = rootObject?.get("data")
        val dataObject = dataElement as? JsonObject
        val topLevelMessages = decodeMessagesArray(rootObject?.get("messages"))
        val nestedMessages = decodeMessagesArray(dataObject?.get("messages"))
        val directMessages = decodeMessagesArray(dataElement)
        val rootArrayMessages = decodeMessagesArray(root)
        val cursor = (dataObject?.get("cursor") as? JsonPrimitive)?.contentOrNull
            ?: (rootObject?.get("cursor") as? JsonPrimitive)?.contentOrNull

        return when {
            rootArrayMessages != null -> KickMessagesData(messages = rootArrayMessages)
            topLevelMessages != null -> KickMessagesData(messages = topLevelMessages, cursor = cursor)
            nestedMessages != null -> KickMessagesData(messages = nestedMessages, cursor = cursor)
            directMessages != null -> KickMessagesData(messages = directMessages, cursor = cursor)
            else -> runCatching {
                dataObject?.let { json.decodeFromJsonElement<KickMessagesData>(it) }
                    ?: json.decodeFromString<KickMessagesEnvelope>(raw).data
                    ?: KickMessagesData()
            }.getOrElse {
                KickMessagesData()
            }
        }
    }

    /**
     * Resolve a Kick clip by slug/id from Kick web APIs (not Twitch GQL).
     */
    suspend fun getClip(clipIdOrSlug: String): Clip? = withContext(Dispatchers.IO) {
        val id = clipIdOrSlug.trim().takeIf { it.isNotBlank() } ?: return@withContext null
        val encoded = urlEncode(id)
        val candidates = listOf(
            "https://web.kick.com/api/v1/clips/$encoded",
            "https://kick.com/api/v2/clips/$encoded",
        )
        for (url in candidates) {
            val root = runCatching { json.parseToJsonElement(getRaw(url, isKickWeb = true)) }.getOrNull() ?: continue
            parseClips(roots = listOf(root), limit = 1).firstOrNull()?.let { return@withContext it }
            val obj = root as? JsonObject ?: continue
            val data = obj.objOrNull("data") ?: obj.objOrNull("clip") ?: obj
            val clipUrl = data.primitiveOrNull("playback_url")
                ?: data.primitiveOrNull("video_url")
                ?: data.primitiveOrNull("clip_url")
                ?: data.objOrNull("video")?.primitiveOrNull("url")
                ?: data.objOrNull("clip")?.primitiveOrNull("url")
            val category = data.objOrNull("category")
            if (!clipUrl.isNullOrBlank() || !data.primitiveOrNull("id").isNullOrBlank() || !data.primitiveOrNull("slug").isNullOrBlank()) {
                val rawCreatedAt = data.primitiveOrNull("created_at")
                    ?: data.primitiveOrNull("published_at")
                val itemChannel = data.objOrNull("channel")
                val itemCreator = data.objOrNull("creator")
                val clipChannelId = data.primitiveOrNull("channel_id")
                    ?: itemChannel?.primitiveOrNull("id")
                val clipChannelLogin = data.primitiveOrNull("channel_slug")
                    ?: itemChannel?.primitiveOrNull("slug")
                    ?: itemChannel?.primitiveOrNull("username")?.lowercase(Locale.ROOT)
                val clipChannelName = data.primitiveOrNull("channel_name")
                    ?: itemChannel?.primitiveOrNull("username")
                    ?: itemChannel?.objOrNull("user")?.primitiveOrNull("username")
                    ?: itemChannel?.primitiveOrNull("name")
                    ?: clipChannelLogin
                val clipProfileImage = itemChannel?.primitiveOrNull("profile_picture")
                    ?: itemChannel?.primitiveOrNull("profile_pic")
                    ?: itemChannel?.primitiveOrNull("profile_image")
                    ?: itemChannel?.objOrNull("user")?.primitiveOrNull("profile_pic")
                    ?: itemChannel?.objOrNull("user")?.primitiveOrNull("profile_picture")
                val clipCreatorId = data.primitiveOrNull("user_id")
                    ?: itemCreator?.primitiveOrNull("id")
                val clipCreatorLogin = itemCreator?.primitiveOrNull("slug")
                    ?: itemCreator?.primitiveOrNull("username")?.lowercase(Locale.ROOT)
                val clipCreatorName = itemCreator?.primitiveOrNull("username")
                    ?: itemCreator?.primitiveOrNull("name")
                    ?: clipCreatorLogin
                val clipCreatorProfileImage = itemCreator?.primitiveOrNull("profile_picture")
                    ?: itemCreator?.primitiveOrNull("profile_pic")
                    ?: itemCreator?.primitiveOrNull("profile_image")

                return@withContext Clip(
                    id = data.primitiveOrNull("slug") ?: data.primitiveOrNull("id") ?: id,
                    channelId = clipChannelId,
                    channelLogin = clipChannelLogin,
                    channelName = clipChannelName,
                    clipUrl = clipUrl,
                    replayStartTime = normalizeDate(data.clipReplayStartTime(rawCreatedAt)),
                    videoId = data.primitiveOrNull("video_id")
                        ?: data.objOrNull("vod")?.primitiveOrNull("id")
                        ?: data.objOrNull("video")?.primitiveOrNull("id"),
                    title = data.primitiveOrNull("title"),
                    viewCount = data.intOrNull("views_count") ?: data.intOrNull("views") ?: data.intOrNull("view_count"),
                    uploadDate = normalizeDate(rawCreatedAt),
                    duration = data.intOrNull("duration")?.toDouble() ?: data.intOrNull("duration_seconds")?.toDouble(),
                    vodOffset = data.clipVodOffset(),
                    thumbnailUrl = extractImageUrl(data.objOrNull("thumbnail"))
                        ?: data.primitiveOrNull("thumbnail_url"),
                    profileImageUrl = clipProfileImage,
                    gameId = category?.primitiveOrNull("id"),
                    gameSlug = category?.primitiveOrNull("slug"),
                    gameName = category?.primitiveOrNull("name"),
                    creatorId = clipCreatorId,
                    creatorLogin = clipCreatorLogin,
                    creatorName = clipCreatorName,
                    creatorProfileImageUrl = clipCreatorProfileImage,
                )
            }
        }
        null
    }

    data class KickClipQuality(
        val name: String,
        val codec: String?,
        val bitrate: Int? = null,
        val url: String,
    )

    data class KickClipPlayback(
        val sourceUrl: String?,
        val qualities: List<KickClipQuality> = emptyList(),
    )

    /**
     * Resolve Kick clip playback from Kick web APIs: clips are hosted as a
     * self-contained playlist/asset on clips.kick.com. They do not have multi-quality ladders.
     */
    suspend fun getClipPlayback(clipIdOrSlug: String): KickClipPlayback? = withContext(Dispatchers.IO) {
        val clip = getClip(clipIdOrSlug) ?: return@withContext null
        val sourceUrl = clip.clipUrl?.takeIf { it.isNotBlank() } ?: return@withContext null
        KickClipPlayback(sourceUrl, emptyList())
    }

    /**
     * Resolve Kick's prepared clip MP4 via the authenticated download endpoint
     * (the same one the web Download button uses, without watermark/outro).
     * Returns null when logged out, when the session is rejected, or when the
     * response carries no MP4 — callers fall back to the source HLS download.
     */
    suspend fun getClipDownloadUrl(clipIdOrSlug: String): String? = withContext(Dispatchers.IO) {
        val id = clipIdOrSlug.trim().takeIf { it.isNotBlank() } ?: return@withContext null
        clipDownloadUrlCache[id]?.let { return@withContext it }
        val raw = runCatching {
            executeKickWebSessionRequest("https://kick.com/api/v2/clips/${urlEncode(id)}/download")
        }.getOrNull() ?: return@withContext null
        val root = runCatching { json.parseToJsonElement(raw) }.getOrNull()
        // Preferred: an explicit .mp4. Otherwise the endpoint's own download
        // URL as-is — it need not carry an extension (signed links).
        val candidate = root?.let { findMp4Url(it) }
            ?: (root as? JsonObject)?.let { obj ->
                listOf("download_url", "url", "video_url").firstNotNullOfOrNull { key ->
                    (obj[key] as? JsonPrimitive)?.contentOrNull
                        ?.takeIf { it.startsWith("http", ignoreCase = true) }
                }
            }
        if (candidate == null) {
            val keys = (root as? JsonObject)?.keys?.joinToString(",") ?: root?.javaClass?.simpleName
            DiagnosticLogger.i(tag, "clip download endpoint returned no usable URL (keys=$keys)")
            return@withContext null
        }
        DiagnosticLogger.i(tag, "clip download endpoint url shape: ${redactedUrlShape(candidate)}")
        if (!isDownloadableFileUrl(candidate)) {
            DiagnosticLogger.i(tag, "clip download endpoint url rejected by HEAD check")
            return@withContext null
        }
        DiagnosticLogger.i(tag, "clip download endpoint resolved a prepared file")
        clipDownloadUrlCache[id] = candidate
        candidate
    }

    private fun redactedUrlShape(url: String): String {
        return runCatching {
            val uri = Uri.parse(url)
            val path = uri.path?.takeLast(40).orEmpty()
            val params = uri.queryParameterNames.joinToString(",")
            "${uri.host}$path[$params]"
        }.getOrDefault("<unparseable>")
    }

    private fun isDownloadableFileUrl(url: String): Boolean {
        // Reject login pages / HTML shells, accept everything else: the
        // download endpoint's own URL is authoritative for the file itself.
        // An inconclusive HEAD (exception, no content type) still accepts —
        // the worker follows redirects and the file plays or it doesn't.
        return runCatching {
            okHttpClient.newCall(Request.Builder().url(url).head().build()).execute().use { response ->
                if (!response.isSuccessful) return false
                val contentType = response.header("Content-Type").orEmpty()
                contentType.isBlank() ||
                        !contentType.startsWith("text/", ignoreCase = true) ||
                        contentType.contains("mp4", ignoreCase = true)
            }
        }.getOrDefault(true)
    }

    private fun findMp4Url(element: JsonElement): String? {
        when (element) {
            is JsonPrimitive -> {
                val text = element.contentOrNull ?: return null
                if (text.startsWith("http", ignoreCase = true) &&
                    text.substringBefore('?').endsWith(".mp4", ignoreCase = true)
                ) {
                    return text
                }
            }
            is JsonObject -> {
                // Prefer explicit download/url fields before a blind scan.
                val preferred = element.entries
                    .sortedBy { (key, _) ->
                        when {
                            key.contains("download", ignoreCase = true) -> 0
                            key.contains("video", ignoreCase = true) -> 1
                            key.contains("url", ignoreCase = true) -> 2
                            else -> 3
                        }
                    }
                for ((_, value) in preferred) {
                    findMp4Url(value)?.let { return it }
                }
            }
            is JsonArray -> {
                for (value in element) {
                    findMp4Url(value)?.let { return it }
                }
            }
        }
        return null
    }

    internal suspend fun getVodDownloadUrl(
        videoId: String?,
        channelLogin: String?,
        channelId: String?,
        vodId: String? = null,
        videoUuid: String? = null,
    ): String? {
        if (videoId.isNullOrBlank() && vodId.isNullOrBlank() && videoUuid.isNullOrBlank()) return null
        val lookupId = vodId?.takeIf { it.isNotBlank() } ?: videoId?.takeIf { it.isNotBlank() } ?: videoUuid!!
        val canonicalLookupId = vodId.takeIngestionVodId()
            ?: videoId.takeIngestionVodId()
            ?: videoUuid.takeIngestionVodId()
        if (canonicalLookupId != null) {
            requestDirectVodPlaybackUrl(canonicalLookupId)?.let { return it }
            (resolveSubOnlyVod(
                videoId = canonicalLookupId,
                channelLogin = channelLogin,
                videoUuid = videoUuid,
            ) as? VodResolution.Hit)?.url?.let { return it }
        }
        val listedVideo = if (!channelLogin.isNullOrBlank()) {
            runCatching {
                getChannelVideos(channelLogin, channelId, 100).findVod(videoId, vodId, videoUuid)
            }.onFailure { if (it is CancellationException) throw it }.getOrNull()
        } else {
            null
        }
        if (!listedVideo?.url.isNullOrBlank()) return listedVideo.url
        val listedCanonicalId = listedVideo?.vodId?.takeIngestionVodId()
        if (listedCanonicalId != null && listedCanonicalId != canonicalLookupId) {
            requestDirectVodPlaybackUrl(listedCanonicalId)?.let { return it }
        }
        if (canonicalLookupId == null && listedCanonicalId == null) {
            val playbackUrl = try {
                getVideoById(
                    videoId = lookupId,
                    channelSlugOrId = channelLogin ?: channelId,
                    channelId = channelId,
                    allowChannelListScan = channelLogin.isNullOrBlank(),
                    preloadedListedVideo = listedVideo,
                )?.url
            } catch (error: CancellationException) {
                throw error
            } catch (_: IOException) {
                null
            }
            if (!playbackUrl.isNullOrBlank()) return playbackUrl
        }
        if (canonicalLookupId != null && (listedCanonicalId == null || listedCanonicalId == canonicalLookupId)) {
            return null
        }
        return (resolveSubOnlyVod(
            videoId = listedCanonicalId ?: lookupId,
            channelLogin = channelLogin ?: listedVideo?.channelLogin,
            listedVideo = listedVideo,
            videoUuid = videoUuid,
        ) as? VodResolution.Hit)?.url
    }

    /**
     * Resolve a Kick VOD/video by id from Kick web APIs (not Twitch GQL).
     */
    suspend fun getVideoById(
        videoId: String,
        channelSlugOrId: String? = null,
        channelId: String? = null,
        allowChannelListScan: Boolean = true,
        preloadedListedVideo: Video? = null,
    ): Video? = withContext(Dispatchers.IO) {
        val id = videoId.trim().takeIf { it.isNotBlank() } ?: return@withContext null
        val encoded = urlEncode(id)
        val trimmedChannel = channelSlugOrId?.trim()?.takeIf { it.isNotBlank() }
        val explicitChannelId = channelId?.trim()?.takeIf { it.isNotBlank() && it.all { ch -> ch.isDigit() } }
        val isNumericChannel = trimmedChannel?.all { it.isDigit() } == true
        val channelLoginFallback = if (isNumericChannel) null else trimmedChannel
        val resolvedChannelId = explicitChannelId ?: when {
            isNumericChannel -> trimmedChannel
            trimmedChannel != null -> runCatching {
                getChannel(trimmedChannel, prefetchBadgeCatalog = false).id?.toString()
            }.getOrNull()
            else -> null
        }
        val currentVideo = try {
            resolveWebVideo(id, channelLoginFallback, resolvedChannelId, allowChannelListScan, preloadedListedVideo)
        } catch (error: CancellationException) {
            throw error
        } catch (_: IOException) {
            null
        }
        if (currentVideo != null) return@withContext currentVideo
        val candidates = listOfNotNull(
            resolvedChannelId?.let { "https://web.kick.com/api/v1/channels/${urlEncode(it)}/videos/$encoded" },
        )
        var fallbackVideo: Video? = null
        var broadcastVideo: Video? = null
        for (url in candidates) {
            val root = runCatching { json.parseToJsonElement(getRaw(url, isKickWeb = true)) }.getOrNull() ?: continue
            val parsed = parseVideos(
                arrays = extractVideoArrays(root),
                channelId = resolvedChannelId,
                channelLogin = channelLoginFallback,
                channelName = null,
                channelLogo = null,
            )
            val knownUuid = id.takeIf(KickSubOnlyVodUtils::isUuidShaped) ?: fallbackVideo?.uuid ?: broadcastVideo?.uuid
            val compatible = parsed.filter { it.video.uuid == null || knownUuid == null || it.video.uuid.equals(knownUuid, true) }
            val broadcasts = compatible.filter { it.hasBroadcastId }
            val describedBroadcast = broadcasts.firstOrNull { knownUuid != null && knownUuid.equals(it.video.uuid, true) }
                ?: broadcasts.singleOrNull()
            describedBroadcast?.let { broadcastVideo = it.video }
            compatible.firstOrNull {
                !it.hasBroadcastId && !it.video.url.isNullOrBlank() && preferVodFallback(fallbackVideo, it.video.id)
            }?.let { fallbackVideo = playableLinkedVideo(it.video, id, fallbackVideo) }
            broadcastVideo?.let { playableLinkedVideo(it, id, fallbackVideo) }?.let { return@withContext it }
            val obj = (root as? JsonObject)?.objOrNull("data") ?: root as? JsonObject ?: continue
            val broadcastId = obj.kickVodBroadcastId()
            val resolvedId = broadcastId ?: obj.primitiveOrNull("id") ?: obj.primitiveOrNull("video_id") ?: id
            val uuid = obj.objOrNull("video")?.primitiveOrNull("uuid") ?: obj.primitiveOrNull("uuid")
            if (uuid != null && knownUuid != null && !uuid.equals(knownUuid, true)) continue
            if (broadcastId == null && !preferVodFallback(fallbackVideo, resolvedId)) continue
            val resolvedUrl = extractKickVideoUrl(obj)
            if (broadcastId == null && resolvedUrl.isNullOrBlank()) continue
            val livestream = obj.objOrNull("livestream")
            val channel = obj.objOrNull("channel") ?: livestream?.objOrNull("channel")
            val user = channel?.objOrNull("user") ?: obj.objOrNull("user")
            val channelLoginResolved = channel?.primitiveOrNull("slug")
                ?: user?.primitiveOrNull("username")?.lowercase(Locale.ROOT)
                ?: obj.primitiveOrNull("channel_slug")
                ?: channelLoginFallback
            val channelNameResolved = user?.primitiveOrNull("username")
                ?: channel?.primitiveOrNull("name")
                ?: channel?.primitiveOrNull("username")
                ?: obj.primitiveOrNull("channel_name")
                ?: channelLoginResolved
            val channelLogoResolved = user?.primitiveOrNull("profile_pic")
                ?: user?.primitiveOrNull("profile_picture")
                ?: channel?.primitiveOrNull("profile_picture")
                ?: channel?.primitiveOrNull("profile_pic")
            val category = obj.objOrNull("category")
                ?: livestream?.objOrNull("category")
                ?: obj.arrayOrNull("categories")?.firstNotNullOfOrNull { it as? JsonObject }
                ?: livestream?.arrayOrNull("categories")?.firstNotNullOfOrNull { it as? JsonObject }
            val resolvedVideo = Video(
                id = resolvedId,
                source = AppConstants.KICK,
                url = resolvedUrl,
                channelId = channel?.primitiveOrNull("id") ?: obj.primitiveOrNull("channel_id")
                    ?: livestream?.primitiveOrNull("channel_id") ?: resolvedChannelId,
                channelLogin = channelLoginResolved,
                channelName = channelNameResolved,
                title = obj.primitiveOrNull("session_title")
                    ?: obj.primitiveOrNull("title")
                    ?: livestream?.primitiveOrNull("session_title")
                    ?: livestream?.primitiveOrNull("title"),
                uploadDate = normalizeDate(obj.primitiveOrNull("created_at") ?: obj.primitiveOrNull("start_time")
                    ?: livestream?.primitiveOrNull("start_time") ?: livestream?.primitiveOrNull("created_at")),
                thumbnailUrl = extractImageUrl(obj.objOrNull("thumbnail"))
                    ?: extractImageUrl(livestream?.objOrNull("thumbnail"))
                    ?: obj.primitiveOrNull("thumbnail_url")
                    ?: obj.primitiveOrNull("preview_thumbnail_url"),
                viewCount = obj.intOrNull("views") ?: obj.intOrNull("view_count") ?: obj.intOrNull("viewer_count")
                    ?: livestream?.intOrNull("viewer_count"),
                type = "ARCHIVE",
                isLive = obj.isLiveFlag() || livestream?.isLiveFlag() == true,
                videoRecordId = obj.objOrNull("video")?.primitiveOrNull("id")
                    ?: obj.primitiveOrNull("video_id")?.takeUnless { it == resolvedId }
                    ?: obj.primitiveOrNull("id")?.takeUnless { it == resolvedId },
                duration = videoDurationSeconds(obj) ?: livestream?.let(::videoDurationSeconds),
                gameId = category?.primitiveOrNull("id"),
                gameSlug = category?.primitiveOrNull("slug"),
                gameName = category?.primitiveOrNull("name"),
                profileImageUrl = channelLogoResolved,
                uuid = uuid ?: resolvedId.takeIf { KickSubOnlyVodUtils.isUuidShaped(it) },
                slug = obj.primitiveOrNull("slug") ?: livestream?.primitiveOrNull("slug"),
                vodId = obj.primitiveOrNull("vod_id") ?: livestream?.primitiveOrNull("vod_id")
                    ?: resolvedId.takeIf { KickSubOnlyVodUtils.isUuidShaped(it) },
                startedAt = normalizeDate(obj.primitiveOrNull("start_time") ?: livestream?.primitiveOrNull("start_time")),
            )
            if (broadcastId != null) {
                broadcastVideo = resolvedVideo
            } else {
                fallbackVideo = playableLinkedVideo(resolvedVideo, id, fallbackVideo)
            }
            broadcastVideo?.let { playableLinkedVideo(it, id, fallbackVideo) }?.let { return@withContext it }
        }
        fallbackVideo
    }

    private data class VodPlayback(val url: String, val channelId: String?)

    internal suspend fun refreshVodPlaybackUrl(
        vodId: String?,
        videoId: String?,
        videoUuid: String?,
        channelLogin: String?,
        channelId: String?,
    ): String? = withContext(Dispatchers.IO) {
        // The playback endpoint takes the ingestion ID, not the legacy video UUID.
        val ingestionId = vodId.takeIngestionVodId() ?: videoId.takeIngestionVodId() ?: videoUuid.takeIngestionVodId()
        if (ingestionId != null) {
            requestVodPlayback(ingestionId)?.url?.let { return@withContext it }
        } else {
            val id = videoId ?: videoUuid ?: return@withContext null
            getVideoById(id, channelLogin ?: channelId, channelId)?.url?.let { return@withContext it }
        }
        val canonicalId = ingestionId
            ?: getVodIngestionId(videoUuid = videoUuid, videoId = videoId ?: videoUuid, channelLogin = channelLogin)
                ?.takeIngestionVodId()
            ?: return@withContext null
        subVodStore?.invalidate(canonicalId)
        val reResolved = (resolveSubOnlyVod(
            videoId = canonicalId,
            channelLogin = channelLogin,
            videoUuid = videoUuid,
            bypassNegativeCache = true,
        ) as? VodResolution.Hit)?.url
        if (reResolved == null) {
            subVodStore?.pruneExpired()
        }
        reResolved
    }

    internal suspend fun requestDirectVodPlaybackUrl(vodId: String): String? = withContext(Dispatchers.IO) {
        val canonical = vodId.takeIngestionVodId() ?: return@withContext null
        requestVodPlayback(canonical)?.url
    }

    private suspend fun requestVodPlayback(id: String): VodPlayback? {
        if (!KickSubOnlyVodUtils.isUuidShaped(id)) return null
        val payload = """{"video_player":{"player":{}},"video_session":{},"user_session":{"non_personalised_ads":true}}"""
        val raw = try {
            executeKickWebSessionRequest(
                "https://web.kick.com/api/v1/stream/${urlEncode(id)}/playback",
                body = payload,
                requireAuth = false,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (_: IOException) {
            return null
        }
        val root = try {
            json.parseToJsonElement(raw) as? JsonObject
        } catch (_: kotlinx.serialization.SerializationException) {
            null
        } ?: return null
        val url = root.objOrNull("playback_url")?.primitiveOrNull("vod")
            ?.let(::normalizeKickVideoUrl) ?: return null
        return VodPlayback(url, root.objOrNull("video_session")?.primitiveOrNull("creator_id"))
    }

    private suspend fun resolveWebVideo(
        id: String,
        channelLogin: String?,
        channelId: String?,
        allowChannelListScan: Boolean = true,
        preloadedListedVideo: Video? = null,
    ): Video? {
        val legacyVideos = if (preloadedListedVideo == null && allowChannelListScan) {
            channelLogin?.let { getChannelVideos(it, channelId, limit = 50) }.orEmpty()
        } else {
            emptyList()
        }
        val listed = preloadedListedVideo ?: legacyVideos.findVod(id)
        val directPlayback = if (listed == null && channelId == null) requestVodPlayback(id) else null
        val actualChannelId = listed?.channelId ?: channelId ?: directPlayback?.channelId ?: return null
        val videos = getWebChannelVideos(actualChannelId)
        val metadata = videos.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: listed?.let {
            videos.matchWebVideo(it.startedAt ?: it.uploadDate, it.title, it.duration)
        } ?: getWebChannelVideo(actualChannelId, id) ?: return null
        val playback = directPlayback ?: requestVodPlayback(metadata.id) ?: return null
        val canonical = listed ?: legacyVideos.singleOrNull {
            (it.startedAt ?: it.uploadDate)?.let(KickApiHelper::parseIso8601DateUTC) == metadata.startTimeMillis
        }
        val startedAt = java.time.Instant.ofEpochMilli(metadata.startTimeMillis).toString()
        val video = Video(
            id = canonical?.id ?: metadata.id,
            source = AppConstants.KICK,
            url = playback.url,
            channelId = actualChannelId,
            channelLogin = metadata.channelLogin ?: channelLogin,
            channelName = metadata.channelName,
            title = metadata.title,
            uploadDate = startedAt,
            startedAt = startedAt,
            thumbnailUrl = metadata.thumbnailUrl,
            duration = metadata.durationSeconds?.toString(),
            type = "ARCHIVE",
            isLive = metadata.isLive,
            uuid = canonical?.uuid ?: metadata.id,
            videoRecordId = canonical?.videoRecordId,
            vodId = metadata.id,
        )
        return playableLinkedVideo(video, id, canonical)
    }

    suspend fun resolveLiveVideo(video: Video): Stream? {
        val login = video.channelLogin?.takeIf { it.isNotBlank() } ?: return null
        val channel = getChannel(login, forceRefresh = true)
        val live = channel.livestream ?: return null
        val selectedStart = video.startedAt?.let(KickApiHelper::parseIso8601DateUTC)
        val isSelectedBroadcast = video.id == live.id?.toString() ||
            (video.id?.toLongOrNull() == null && selectedStart != null &&
                selectedStart == live.createdAt?.let(KickApiHelper::parseIso8601DateUTC))
        return if (isSelectedBroadcast) toStream(channel) else null
    }

    // Subscriber-only replays withhold playback_url on every web API, but the IVS
    // recording behind them is unauthenticated (see KickSubOnlyVodUtils).
    private val vodFallbackDebugTag = "KickVodFallback"
    private val reportedLiveStreamKeys = ConcurrentHashMap<String, Long>()
    private val inFlightSubVodLookups = ConcurrentHashMap<String, Deferred<VodResolution>>()

    private fun logVodFallback(stage: String, detail: String) {
        if (isKickFeatureDebugEnabled()) {
            Log.d(vodFallbackDebugTag, "stage=$stage $detail")
        }
    }

    internal fun isCanonicalIngestionVodId(value: String?): Boolean = value.takeIngestionVodId() != null

    internal fun inFlightSubVodLookupCount(): Int = inFlightSubVodLookups.size

    /**
     * Shared sub-only VOD resolver used by player, deep links, downloads, and 403/404 refresh.
     * Enforces canonical UUIDv7 ingestion IDs, checks LRU -> Room (relative TTL) -> signed backend,
     * and returns a typed [VodResolution].
     */
    suspend fun resolveSubOnlyVod(
        videoId: String,
        channelLogin: String? = null,
        listedVideo: Video? = null,
        videoUuid: String? = null,
        bypassNegativeCache: Boolean = false,
    ): VodResolution = withContext(Dispatchers.IO) {
        val client = subVodBackendClient
        if (client == null || !client.isConfigured() || !communityVodsEnabled()) {
            return@withContext VodResolution.Miss(VodPlaybackFailure.Generic)
        }
        val canonicalId = videoId.takeIngestionVodId()
            ?: listedVideo?.vodId?.takeIngestionVodId()
            ?: videoUuid?.takeIngestionVodId()
            ?: getVodIngestionId(
                videoUuid = videoUuid ?: listedVideo?.uuid,
                videoId = videoId,
                channelLogin = channelLogin ?: listedVideo?.channelLogin,
                preloadedListedVideo = listedVideo,
            )?.takeIngestionVodId()
            ?: return@withContext VodResolution.Miss(VodPlaybackFailure.Generic)

        val normalizedId = canonicalId.lowercase(Locale.ROOT)
        if (bypassNegativeCache) {
            subVodStore?.clearNegative(normalizedId)
        }

        if (subVodStore?.isExpired(normalizedId) == true) {
            return@withContext VodResolution.Miss(VodPlaybackFailure.Expired)
        }

        subVodStore?.getPositive(normalizedId)?.let { cached ->
            logVodFallback("cache_hit", "id=$normalizedId source=${cached.source}")
            return@withContext VodResolution.Hit(cached.url, cached.source, normalizedId)
        }

        subVodStore?.getNegative(normalizedId)?.let { neg ->
            logVodFallback("neg_cache", "id=$normalizedId retryable=${neg.retryable}")
            return@withContext VodResolution.Miss(VodPlaybackFailure.NotCaptured(neg.retryable))
        }

        // Single-flight on a repo-owned SupervisorJob scope so one caller's cancellation
        // cannot cancel sibling waiters sharing the same in-flight lookup. LAZY + putIfAbsent
        // + invokeOnCompletion guarantees the map entry is inserted before start and always
        // cleaned up without re-entrant ConcurrentHashMap mutation.
        val created = badgeCacheScope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                when (val result = client.lookup(normalizedId)) {
                    is SubVodBackendClient.LookupResult.Hit -> {
                        subVodStore?.putPositive(
                            videoId = normalizedId,
                            url = result.url,
                            expiresAt = result.expiresAt,
                            expiresInSec = result.expiresInSec,
                            source = result.source,
                        )
                        logVodFallback("backend_hit", "id=$normalizedId source=${result.source}")
                        VodResolution.Hit(result.url, result.source, normalizedId)
                    }
                    is SubVodBackendClient.LookupResult.NotCaptured -> {
                        val ttlMs = if (result.retryAfterSec != null) {
                            ((result.retryAfterSec + 2L) * 1000L).coerceAtMost(SubVodStore.MAX_NEGATIVE_TTL_MS)
                        } else {
                            SubVodStore.MAX_NEGATIVE_TTL_MS
                        }
                        val retryable = result.retryAfterSec != null
                        subVodStore?.putNegative(normalizedId, ttlMs, retryable)
                        VodResolution.Miss(VodPlaybackFailure.NotCaptured(retryable))
                    }
                    SubVodBackendClient.LookupResult.Expired -> {
                        subVodStore?.markExpired(normalizedId)
                        VodResolution.Miss(VodPlaybackFailure.Expired)
                    }
                    SubVodBackendClient.LookupResult.Invalid -> {
                        VodResolution.Miss(VodPlaybackFailure.Generic)
                    }
                    SubVodBackendClient.LookupResult.Timeout,
                    SubVodBackendClient.LookupResult.Offline -> {
                        VodResolution.Miss(VodPlaybackFailure.Offline)
                    }
                    SubVodBackendClient.LookupResult.Unavailable -> {
                        VodResolution.Miss(VodPlaybackFailure.BackendUnavailable)
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                VodResolution.Miss(VodPlaybackFailure.Generic)
            }
        }
        val existing = inFlightSubVodLookups.putIfAbsent(normalizedId, created)
        val deferred = if (existing == null) {
            created.invokeOnCompletion {
                inFlightSubVodLookups.remove(normalizedId, created)
            }
            created.start()
            created
        } else {
            created.cancel()
            existing
        }
        val resolution = deferred.await()
        if (communityVodsEnabled()) resolution else VodResolution.Miss(VodPlaybackFailure.Generic)
    }

    private fun communityVodsEnabled() = context.prefs().getBoolean(AppConstants.COMMUNITY_VODS, true)

    /**
     * Opt-in, fire-and-forget live stream report triggered ONLY at player commit
     * (`PlayerViewModel.loadStreamResult` / `PlayerFragment.loadStream`). Debounced once per broadcast per process.
     */
    fun reportLiveStreamForSubVod(
        channelSlug: String,
        livestreamId: String?,
        vodId: String?,
    ) {
        val client = subVodBackendClient ?: return
        if (!client.isConfigured() || client.isPaused()) return
        if (!communityVodsEnabled() || IncognitoMode.isActive(context)) return
        val normalizedSlug = channelSlug.trim().lowercase(Locale.ROOT)
        if (normalizedSlug.isBlank()) return
        val canonicalVodId = vodId.takeIngestionVodId()?.lowercase(Locale.ROOT)
        val broadcastId = livestreamId?.trim()?.takeIf { it.isNotBlank() } ?: canonicalVodId
        val debounceKey = broadcastId ?: "slug:$normalizedSlug"
        val nowMs = System.nanoTime() / 1_000_000L
        val untilMs = if (broadcastId != null) Long.MAX_VALUE else nowMs + 60_000L
        if (reportedLiveStreamKeys.size > 500) {
            reportedLiveStreamKeys.clear()
        }
        val existingUntil = reportedLiveStreamKeys[debounceKey]
        if (existingUntil != null && nowMs < existingUntil) return
        val replaced = if (existingUntil == null) {
            reportedLiveStreamKeys.putIfAbsent(debounceKey, untilMs) == null
        } else {
            reportedLiveStreamKeys.replace(debounceKey, existingUntil, untilMs)
        }
        if (!replaced) return
        badgeCacheScope.launch {
            var reported = false
            try {
                if (communityVodsEnabled() && !IncognitoMode.isActive(context)) {
                    reported = client.reportLiveStream(normalizedSlug, canonicalVodId)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            } finally {
                if (!reported) {
                    reportedLiveStreamKeys.remove(debounceKey, untilMs)
                }
            }
        }
    }

    internal suspend fun getVodReplayTimeline(url: String): ReplayTimeline? = withContext(Dispatchers.IO) {
        loadReplayPlaylist(url)?.let { ReplayTimeline.parse(it) }
    }

    private fun loadReplayPlaylist(url: String): String? {
        val normalizedUrl = url.trim()
        if (normalizedUrl.isBlank()) return null
        val playlistUrl = when {
            normalizedUrl.substringBefore('?').endsWith(".m3u8", ignoreCase = true) -> normalizedUrl
            normalizedUrl.endsWith("/") -> "${normalizedUrl}playlist.m3u8"
            else -> "$normalizedUrl/playlist.m3u8"
        }
        val playlistText = loadPlaylistText(playlistUrl) ?: return null
        for (raw in playlistText.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("#EXTINF:", ignoreCase = true)) return playlistText
            if (!line.startsWith('#') && line.substringBefore('?').endsWith(".m3u8", ignoreCase = true)) {
                return loadPlaylistText(resolvePlaylistUrl(playlistUrl, line))
            }
        }
        return null
    }

    suspend fun getClipPlaylistStartTimeMs(clipUrl: String): Long? = withContext(Dispatchers.IO) {
        val mediaPlaylistText = loadReplayPlaylist(clipUrl) ?: return@withContext null
        val firstProgramDateTime = mediaPlaylistText
            .lineSequence()
            .firstOrNull { it.startsWith("#EXT-X-PROGRAM-DATE-TIME:", ignoreCase = true) }
            ?.substringAfter(':')
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: return@withContext null
        return@withContext runCatching {
            normalizeDate(firstProgramDateTime)?.let { normalized ->
                KickApiHelper.parseIso8601DateUTC(normalized)
            }
        }.getOrNull()
    }

    private fun loadPlaylistText(playlistUrl: String): String? {
        okHttpClient.newCall(
            Request.Builder()
                .url(playlistUrl)
                .header("User-Agent", "Mozilla/5.0 (Android) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/145.0.0.0 Mobile Safari/537.36")
                .header("Accept", "application/x-mpegURL,text/plain,*/*")
                .build()
        ).execute().use { response ->
            if (!response.isSuccessful) {
                return null
            }
            return response.body.boundedString()
        }
    }

    private fun resolvePlaylistUrl(baseUrl: String, url: String): String {
        return runCatching { URI(baseUrl).resolve(url).toString() }.getOrElse { url }
    }

    suspend fun sendChatMessage(
        accessToken: String,
        broadcasterUserId: Long,
        content: String,
        replyToMessageId: String? = null,
        chatroomId: String? = null,
    ): KickChatSendResponse = withContext(Dispatchers.IO) {
        if (AuthStateHelper.isKickGoogleSession(context)) {
            val resolvedChatroomId = chatroomId?.trim()?.takeIf { it.isNotBlank() }
                ?: resolveDedicatedChatroomCandidates(broadcasterUserId.toString()).firstOrNull()
                ?: broadcasterUserId.toString()
            return@withContext sendKickMobileChatMessage(
                bearerToken = accessToken,
                chatroomId = resolvedChatroomId,
                content = content,
                replyToMessageId = replyToMessageId,
            )
        }
        val response = kickOfficialApiClient.postChatMessage(
            accessToken = accessToken,
            request = KickOfficialPostChatMessageRequest(
                broadcasterUserId = broadcasterUserId,
                content = content,
                replyToMessageId = replyToMessageId,
                type = "user",
            )
        )
        return@withContext when {
            response == null -> KickChatSendResponse()
            response is JsonObject && response["data"] != null -> json.decodeFromJsonElement(response)
            else -> KickChatSendResponse(
                data = json.decodeFromJsonElement(response)
            )
        }
    }

    suspend fun sendKickMobileChatMessage(
        bearerToken: String,
        chatroomId: String,
        content: String,
        replyToMessageId: String? = null,
    ): KickChatSendResponse = withContext(Dispatchers.IO) {
        val payload = JSONObject().apply {
            put("chatroomId", chatroomId.toLongOrNull() ?: chatroomId)
            put("content", content.trim())
            put("type", "message")
            if (!replyToMessageId.isNullOrBlank()) {
                put("metadata", JSONObject().apply {
                    put("original_message", JSONObject().apply {
                        put("id", replyToMessageId)
                    })
                })
            }
        }.toString()
        val request = createKickMobileRequestBuilder("https://kick.com/api/v2/messages/send/$chatroomId", bearerToken)
            .header("Content-Type", "application/json")
            .post(payload.toRequestBody("application/json".toMediaTypeOrNull()))
            .build()
        okHttpClient.newCall(request).execute().use { response ->
            val responseBody = response.body.boundedString()
            if (!response.isSuccessful) {
                if (response.code == 401 || (response.code == 403 && responseBody.contains("not authenticated", ignoreCase = true))) {
                    throw KickAuthRequestException.HttpFailure(401)
                }
                throw IOException(parseKickMobileError(response.code, responseBody))
            }
            val root = runCatching { JSONObject(responseBody) }.getOrNull()
            val dataObj = root?.optJSONObject("data")
            val messageId = dataObj?.optString("id")?.takeIf { it.isNotBlank() }
                ?: dataObj?.optString("message_id")?.takeIf { it.isNotBlank() }
            KickChatSendResponse(
                data = KickChatSendData(
                    isSent = true,
                    messageId = messageId,
                ),
                status = root?.optString("status"),
                message = root?.optString("message"),
            )
        }
    }

    fun toStream(item: KickLivestream, gameId: String? = null, gameSlug: String? = null, gameName: String? = null): Stream {
        val category = item.categories?.firstOrNull()
        val resolvedSlug = gameSlug ?: category?.slug
        val resolvedId = gameId ?: category?.id?.toString()
        val resolvedName = gameName ?: category?.name
        cacheCategorySlug(resolvedId, resolvedName, resolvedSlug)
        item.categories?.forEach { cat ->
            cacheCategoryTags(cat.id?.toString(), cat.slug, cat.name, cat.tags)
        }
        val channelLogin = item.channel?.slug ?: item.channel?.user?.username?.lowercase(Locale.ROOT)
        val channelId = item.channel?.id?.toString() ?: item.channelId?.toString()
        val eventTitle = channelId?.let { getCachedChannelEventTitle(it) }
        val combinedTags = buildList {
            eventTitle?.takeIf { it.isNotBlank() }?.let(::add)
            item.language?.takeIf { it.isNotBlank() }?.let(::add)
            if (item.isMature == true) add("18+")
            item.tags?.filter { it.isNotBlank() }?.let(::addAll)
        }.distinct().ifEmpty { null }
        return Stream(
            id = item.id?.toString(),
            source = AppConstants.KICK,
            channelId = channelId,
            channelLogin = channelLogin,
            channelName = item.channel?.user?.username ?: item.channel?.slug ?: channelLogin,
            playbackUrl = item.channel?.playbackUrl,
            gameId = resolvedId,
            gameSlug = resolvedSlug,
            gameName = resolvedName,
            title = item.title,
            viewerCount = item.viewerCount,
            startedAt = normalizeDate(item.createdAt),
            thumbnailUrl = item.thumbnail?.imageUrl,
            profileImageUrl = item.channel?.user?.profileImage,
            tags = combinedTags,
            eventTitle = eventTitle,
        )
    }

    fun toStream(channel: KickChannelResponse, livestreamOverride: KickChannelLivestream? = null): Stream {
        val livestream = livestreamOverride ?: channel.livestream
        val fallback = channel.livestream?.takeIf {
            livestream?.id == null || it.id == null || livestream.id == it.id
        }
        val category = livestream?.category ?: fallback?.category
        val catId = category?.id?.toString()
        val catSlug = category?.slug
        val catName = category?.name
        cacheCategorySlug(catId, catName, catSlug)
        category?.let { cat ->
            cacheCategoryTags(cat.id?.toString(), cat.slug, cat.name, cat.tags)
        }
        // Canonical key must be the broadcaster user id so the polling fallback road shares
        // dedupe rows and notification ids with the public-API road and the FCM/chat event road.
        val canonicalChannelId = (channel.userId ?: channel.user?.id ?: channel.id)?.toString()
        val eventTitle = channel.id?.toString()?.let { getCachedChannelEventTitle(it) }
            ?: canonicalChannelId?.let { getCachedChannelEventTitle(it) }
        val combinedTags = buildList {
            eventTitle?.takeIf { it.isNotBlank() }?.let(::add)
            (livestream?.language ?: fallback?.language)?.takeIf { it.isNotBlank() }?.let(::add)
            if ((livestream?.isMature ?: fallback?.isMature) == true) add("18+")
            (livestream?.tags ?: fallback?.tags)?.filter { it.isNotBlank() }?.let(::addAll)
        }.distinct().ifEmpty { null }
        val rawThumbnail = livestream?.thumbnail?.imageUrl ?: fallback?.thumbnail?.imageUrl
        val resolvedThumbnail = rawThumbnail
            ?.takeIf { it.isNotBlank() }
            ?.takeUnless { it.contains("://stream.kick.com/", ignoreCase = true) }
            ?.takeUnless { it.startsWith("https://files.kick.com/images/default-thumbnail", ignoreCase = true) }
            ?: channel.id?.toString()?.takeIf { livestream != null }?.let(KickApiHelper::buildKickChannelThumbnailUrl)
        return Stream(
            id = (livestream?.id ?: fallback?.id)?.toString(),
            source = AppConstants.KICK,
            channelId = canonicalChannelId,
            channelLogin = channel.slug,
            channelName = channel.user?.username ?: channel.slug,
            playbackUrl = livestream?.playbackUrl ?: fallback?.playbackUrl
                ?: channel.playbackUrl?.takeIf { livestream != null },
            gameId = catId,
            gameSlug = catSlug,
            gameName = catName,
            title = livestream?.title ?: fallback?.title,
            viewerCount = livestream?.viewerCount ?: fallback?.viewerCount,
            startedAt = normalizeDate(livestream?.createdAt ?: fallback?.createdAt),
            thumbnailUrl = resolvedThumbnail,
            profileImageUrl = channel.user?.profileImage,
            tags = combinedTags,
            eventTitle = eventTitle,
            vodId = (livestream?.vodId ?: fallback?.vodId).takeIngestionVodId(),
        )
    }

    fun toUser(channel: KickChannelResponse, createdAt: String? = channel.user?.createdAt): User {
        val lastBroadcastIso = channel.livestream?.createdAt?.let { normalizeDate(it) }
            ?: channel.previousLivestreams?.firstOrNull()?.createdAt?.let { normalizeDate(it) }
        return User(
            channelId = channel.id?.toString(),
            channelLogin = channel.slug,
            channelName = channel.user?.username ?: channel.slug,
            profileImageUrl = channel.user?.profileImage,
            followersCount = channel.followersCount,
            bannerImageURL = channel.bannerUrl,
            createdAt = createdAt?.let(::normalizeDate),
            lastBroadcast = lastBroadcastIso,
            isLive = channel.livestream != null
        )
    }

    fun toGame(item: KickSubcategory): Game {
        cacheCategorySlug(item.id?.toString(), item.name, item.slug)
        cacheCategoryTags(item.id?.toString(), item.slug, item.name, item.tags)
        return KickWebsiteSearchMapper.toGame(item)
    }

    fun toUser(item: KickSearchChannel): User {
        return KickWebsiteSearchMapper.toUser(item)
    }

    private fun officialChatEventToKickMessage(event: KickOfficialChatMessageSentEvent): KickMessage {
        return KickMessage(
            id = event.messageId,
            chatroomId = event.chatroomId,
            content = event.content,
            createdAt = event.createdAt,
            replyTo = event.repliesTo?.let(::encodeOfficialReplyInfo),
            replyToMessage = event.repliesTo?.let(::encodeOfficialReplyInfo),
            replyToMessageId = event.repliesTo?.messageId,
            sender = event.sender?.let(::toKickMessageSender),
        )
    }

    private fun officialGiftEventToKickMessage(event: KickOfficialChannelSubscriptionGiftsEvent): KickMessage {
        val gifter = event.gifter ?: event.subscriber
        val firstGiftee = event.giftees.firstOrNull()
        return KickMessage(
            id = "kick_subscription_gifts:${gifter?.userId ?: "unknown"}:${event.createdAt ?: "0"}",
            createdAt = event.createdAt,
            type = "subscription_gifts",
            sender = gifter?.let(::toKickMessageSender),
            targetUser = firstGiftee?.let(::encodeOfficialEventUser),
            metadata = buildJsonObject {
                put("event", JsonPrimitive("channel.subscription.gifts"))
                put("gifted_count", JsonPrimitive(event.giftees.size.coerceAtLeast(1)))
            },
        )
    }

    private fun KickOfficialChannelSubscriptionGiftsEvent.toGiftTrainSnapshot(): KickGiftTrainSnapshot {
        val gifter = gifter ?: subscriber
        val gifteeNames = giftees.mapNotNull { it.username?.takeIf(String::isNotBlank) ?: it.channelSlug?.takeIf(String::isNotBlank) }
        return KickGiftTrainSnapshot(
            gifterName = gifter?.username?.takeIf(String::isNotBlank) ?: gifter?.channelSlug?.takeIf(String::isNotBlank),
            giftees = gifteeNames,
            gifterColor = gifter?.identity?.usernameColor,
        )
    }

    private fun officialModerationEventToKickMessage(event: KickOfficialModerationBannedEvent): KickMessage {
        val createdAt = event.metadata?.createdAt?.let(::normalizeDate)?.let(KickApiHelper::parseIso8601DateUTC)
        val expiresAt = event.metadata?.expiresAt?.let(::normalizeDate)?.let(KickApiHelper::parseIso8601DateUTC)
        val durationSeconds = if (createdAt != null && expiresAt != null && expiresAt > createdAt) {
            ((expiresAt - createdAt) / 1000L).coerceAtLeast(0L)
        } else {
            null
        }
        return KickMessage(
            id = "kick_moderation:${event.bannedUser?.userId ?: "unknown"}:${event.metadata?.createdAt ?: "0"}",
            createdAt = event.metadata?.createdAt,
            type = "moderation_banned",
            sender = event.moderator?.let(::toKickMessageSender),
            targetUser = event.bannedUser?.let(::encodeOfficialEventUser),
            metadata = buildJsonObject {
                put("event", JsonPrimitive("moderation.banned"))
                event.metadata?.reason?.takeIf { it.isNotBlank() }?.let { put("reason", JsonPrimitive(it)) }
                durationSeconds?.let { put("duration_seconds", JsonPrimitive(it)) }
                put("permanent", JsonPrimitive(durationSeconds == null))
            },
        )
    }

    private fun toKickMessageSender(user: KickOfficialEventUser): KickMessageSender {
        return KickMessageSender(
            id = user.userId,
            slug = user.channelSlug,
            username = user.username,
            isVerified = user.isVerified,
            verified = user.isVerified,
            identity = user.identity?.let { identity ->
                KickMessageIdentity(
                    color = identity.usernameColor,
                    badges = identity.badges.map(::toKickMessageBadge)
                )
            }
        )
    }

    private fun toKickMessageBadge(badge: KickOfficialEventBadge): KickMessageBadge {
        return KickMessageBadge(
            type = badge.type,
            text = badge.text,
            count = badge.count,
        )
    }

    private fun encodeOfficialReplyInfo(replyInfo: com.xtrakick.app.model.kick.KickOfficialReplyInfo): JsonObject {
        return buildJsonObject {
            replyInfo.messageId?.let { put("id", JsonPrimitive(it)) }
            replyInfo.messageId?.let { put("message_id", JsonPrimitive(it)) }
            replyInfo.content?.let { put("content", JsonPrimitive(it)) }
            replyInfo.sender?.let { put("sender", encodeOfficialEventUser(it)) }
        }
    }

    private fun encodeOfficialEventUser(user: KickOfficialEventUser): JsonObject {
        return buildJsonObject {
            user.userId?.let { put("id", JsonPrimitive(it)) }
            user.channelSlug?.takeIf { it.isNotBlank() }?.let { put("slug", JsonPrimitive(it)) }
            user.username?.takeIf { it.isNotBlank() }?.let { put("username", JsonPrimitive(it)) }
        }
    }

    private fun createKickNoticeMessage(message: String, createdAt: String? = null): ChatMessage {
        return ChatMessage(
            id = "kick_notice:${message.hashCode()}:${createdAt.orEmpty()}",
            systemMsg = message,
            msgId = "kick_usernotice",
            timestamp = normalizeDate(createdAt)?.let(KickApiHelper::parseIso8601DateUTC),
            fullMsg = message,
        )
    }

    private fun buildKickKicksDonationMessage(
        senderName: String,
        senderColor: String?,
        senderUserId: String? = null,
        senderUserLogin: String? = null,
        amount: Long,
        recipientName: String? = null,
        donorMessage: String? = null,
        createdAt: String?,
        rawPayload: String,
    ): ChatMessage {
        val fallbackNotice = if (!recipientName.isNullOrBlank()) {
            context.getString(R.string.kick_kicks_gifted_notice, senderName, amount, recipientName)
        } else {
            context.getString(R.string.kick_kicks_gifted_notice_without_recipient, senderName, amount)
        }
        val (cleanedMessage, extractedEmotes) = donorMessage?.takeIf(String::isNotBlank)?.let(::extractContentAndEmotes) ?: (null to null)
        return ChatMessage(
            id = "kick_kicks:${senderUserId ?: senderName}:${createdAt.orEmpty()}:${amount}",
            userId = senderUserId,
            userLogin = senderUserLogin,
            userName = senderName,
            color = senderColor,
            message = cleanedMessage,
            emotes = extractedEmotes,
            systemMsg = fallbackNotice,
            msgId = "kick_usernotice",
            fullMsg = rawPayload,
            timestamp = normalizeDate(createdAt)?.let(KickApiHelper::parseIso8601DateUTC),
            kicksDonation = KicksDonation(
                amount = amount,
                message = cleanedMessage,
                recipientName = recipientName,
                senderName = senderName,
                senderColor = senderColor,
            ),
        )
    }

    private fun buildKickSubscriptionGiftMessages(
        gifterName: String,
        gifterColor: String?,
        gifterUserId: String? = null,
        gifterUserLogin: String? = null,
        gifteeNames: List<String>,
        giftCount: Int,
        createdAt: String?,
        rawPayload: String,
    ): Pair<ChatMessage, List<ChatMessage>> {
        val count = giftCount.coerceAtLeast(gifteeNames.size.coerceAtLeast(1))
        val fallbackNotice = when {
            count > 1 -> context.getString(R.string.kick_gifted_subs, gifterName, count)
            gifteeNames.isNotEmpty() -> context.getString(R.string.kick_gifted_sub_to, gifterName, gifteeNames.first())
            else -> context.getString(R.string.kick_gifted_sub, gifterName)
        }
        val baseTime = normalizeDate(createdAt)?.let(KickApiHelper::parseIso8601DateUTC) ?: System.currentTimeMillis()

        val communityMsg = ChatMessage(
            id = "kick_gifted_community:${gifterUserId ?: gifterName}:${createdAt.orEmpty()}:${count}",
            userId = gifterUserId,
            userLogin = gifterUserLogin,
            userName = gifterName,
            color = gifterColor,
            systemMsg = fallbackNotice,
            msgId = "kick_usernotice",
            fullMsg = rawPayload,
            timestamp = baseTime,
            giftedSubInfo = GiftedSubInfo(
                gifterName = gifterName,
                gifterColor = gifterColor,
                count = count,
                gifteeNames = gifteeNames,
                isCommunityGift = true,
            ),
        )

        val maxIndividualCards = 10
        val individualCards = gifteeNames.take(maxIndividualCards).mapIndexed { index, giftee ->
            ChatMessage(
                id = "kick_gifted_individual:${gifterUserId ?: gifterName}:${giftee}:${createdAt.orEmpty()}:${index}",
                userId = gifterUserId,
                userLogin = gifterUserLogin,
                userName = gifterName,
                color = gifterColor,
                systemMsg = context.getString(R.string.kick_gifted_sub_to, gifterName, giftee),
                msgId = "kick_usernotice",
                fullMsg = rawPayload,
                timestamp = baseTime + index + 1L,
                giftedSubInfo = GiftedSubInfo(
                    gifterName = gifterName,
                    gifterColor = gifterColor,
                    count = 1,
                    gifteeName = giftee,
                    isCommunityGift = false,
                ),
            )
        }

        val allMessages = if (count > 1 && individualCards.isNotEmpty()) {
            listOf(communityMsg) + individualCards
        } else if (count == 1 && gifteeNames.isNotEmpty()) {
            individualCards
        } else {
            listOf(communityMsg)
        }

        return communityMsg to allMessages
    }

    fun toChatMessage(
        message: KickMessage,
        eventName: String? = null,
        chatScopeId: String? = null,
    ): ChatMessage {
        val moderationType = resolveKickModerationType(message, eventName)
        val deletedMessageObject = message.deletedMessage.asJsonObjectOrNull()
        val targetUser = extractKickTargetUser(message)
        val actorUser = extractKickModeratorUser(message)
        val rawContent = message.content ?: message.message ?: message.text ?: message.body ?: extractKickMessageContent(deletedMessageObject)
        val (content, extractedEmotes) = extractContentAndEmotes(rawContent)
        val identityBadges = selectedKickIdentityBadges(message.sender?.identity)
        val syntheticBadges = syntheticKickBadgesFromSender(message.sender)
        val allBadges = mergeKickMessageBadges(
            existingBadges = identityBadges,
            syntheticBadges = syntheticBadges,
            resolveType = ::resolveKickBadgeType,
            normalizeType = ::normalizeKickBadgeType,
        )
        val effectiveChatScopeId = (chatScopeId?.trim()?.takeIf { it.isNotBlank() }
            ?: message.chatroomId?.toString()
            ?: message.chatId?.toString())?.let(::normalizeKickBadgeScope)
        val dedupedBadges = LinkedHashMap<String, Pair<KickBadgeSource, Badge>>()
        allBadges.forEach { badge ->
            val type = resolveKickBadgeType(badge) ?: return@forEach
            val normalizedType = normalizeKickBadgeType(type)
            val channelSpecificBadge = isKickChannelSpecificBadgeType(normalizedType)
            val version = resolveKickBadgeVersion(badge)
            val preferInlineArt = prefersInlineKickBadgeArt(normalizedType)
            val directImageUrl = extractDirectKickBadgeUrl(badge)
            if (!preferInlineArt && !directImageUrl.isNullOrBlank()) {
                kickBadgeTypeCandidates(type, forCache = true).forEach { candidate ->
                    if (isKickChannelSpecificBadgeType(candidate)) {
                        if (effectiveChatScopeId != null) {
                            cacheKickBadgeUrlIfAbsent("kick:chat:$effectiveChatScopeId:$candidate:default", directImageUrl)
                        } else {
                            cacheKickBadgeUrlIfAbsent("kick:$candidate:default", directImageUrl)
                        }
                    } else {
                        kickBadgeUrls["kick:$candidate:$version"] = directImageUrl
                        cacheKickBadgeUrlIfAbsent("kick:$candidate:default", directImageUrl)
                    }
                }
            }
            val catalogImageUrl = if (preferInlineArt) {
                null
            } else {
                resolveKickBadgeUrl(type, version, effectiveChatScopeId)
            }
            val inlineImageUrl = if (preferInlineArt || (directImageUrl.isNullOrBlank() && catalogImageUrl.isNullOrBlank())) {
                resolveKickInlineBadgeUrl(normalizedType, version)
            } else {
                null
            }
            val selection = selectKickBadgeUrl(
                isChannelSpecific = channelSpecificBadge,
                directImageUrl = if (preferInlineArt) null else directImageUrl,
                catalogImageUrl = catalogImageUrl,
                inlineImageUrl = inlineImageUrl
            )
            val usedInlineFallback = selection.source == KickBadgeUrlSourcePreference.INLINE_FALLBACK
            val source = when (selection.source) {
                KickBadgeUrlSourcePreference.MESSAGE_DIRECT -> KickBadgeSource.MESSAGE_DIRECT
                KickBadgeUrlSourcePreference.CATALOG_CACHE -> KickBadgeSource.CATALOG_CACHE
                KickBadgeUrlSourcePreference.INLINE_FALLBACK -> KickBadgeSource.CATALOG_CACHE
                null -> null
            } ?: return@forEach
            recordKickBadgeSource(source)
            val resolvedImageUrl = selection.imageUrl
            if (resolvedImageUrl.isNullOrBlank() && isKickBadgeDebugEnabled()) {
                Log.w(
                    tag,
                    "Missing kick badge URL. type=$type normalized=$normalizedType version=$version text=${badge.text} rawUrlCandidates=${listOf(badge.badgeImageUrl, badge.badgeImage, badge.imageUrl, badge.image, badge.iconUrl, badge.icon, badge.badgeUrl, badge.src, badge.url)}"
                )
            }
            if (resolvedImageUrl.isNullOrBlank()) {
                return@forEach
            }
            if (isKickBadgeDebugEnabled() && normalizedType in setOf("moderator", "vip", "verified", "og", "founder", "sub_gifter", "subscriber", "broadcaster", "staff")) {
                Log.d(
                    badgeDebugTag,
                    "messageBadge type=$type normalized=$normalizedType version=$version source=${source.name} inlineFallback=$usedInlineFallback resolved=true"
                )
            }
            val displayText = badge.text?.takeIf { it.isNotBlank() } ?: type.replace('_', ' ').uppercase(Locale.ROOT)
            val resolvedBadge = Badge(
                setId = "kick:$normalizedType",
                version = version,
                title = displayText,
                url1x = resolvedImageUrl,
                url2x = resolvedImageUrl,
                url3x = resolvedImageUrl,
                url4x = resolvedImageUrl,
            )
            val dedupeKey = "${resolvedBadge.setId}|${resolvedBadge.version}"
            val existing = dedupedBadges[dedupeKey]
            if (existing == null || source.priority > existing.first.priority) {
                dedupedBadges[dedupeKey] = source to resolvedBadge
            }
        }
        val badges = dedupedBadges.values.map { it.second }.takeIf { it.isNotEmpty() }
        val reply = extractKickReply(message)
        val targetLogin = targetUser?.login
        val targetName = targetUser?.name
        val targetUserId = targetUser?.id
        val actorLogin = actorUser?.login ?: message.sender?.slug ?: message.sender?.username?.lowercase(Locale.ROOT)
        val actorName = actorUser?.name ?: message.sender?.username
        val actorUserId = actorUser?.id ?: message.sender?.id?.toString() ?: message.userId?.toString()
        val targetDisplayName = targetName ?: targetLogin
        val actorDisplayName = actorName ?: actorLogin
        val moderationInlineMsg = when (moderationType) {
            KickModerationType.TIMEOUT -> {
                val durationSeconds = extractKickModerationDurationSeconds(message, eventName)
                if (targetDisplayName != null && durationSeconds != null) {
                    if (actorDisplayName != null) {
                        "$targetDisplayName was timed out by $actorDisplayName for ${KickApiHelper.getDurationFromSeconds(context, durationSeconds.toString())}"
                    } else {
                        "$targetDisplayName was timed out for ${KickApiHelper.getDurationFromSeconds(context, durationSeconds.toString())}"
                    }
                } else if (targetDisplayName != null) {
                    if (actorDisplayName != null) {
                        "$targetDisplayName was timed out by $actorDisplayName"
                    } else {
                        "$targetDisplayName was timed out"
                    }
                } else {
                    null
                }
            }
            KickModerationType.BAN -> targetDisplayName?.let {
                if (actorDisplayName != null) {
                    "$it was banned by $actorDisplayName"
                } else {
                    "$it was banned"
                }
            }
            KickModerationType.UNBAN -> targetDisplayName?.let {
                if (actorDisplayName != null) {
                    "$it was unbanned by $actorDisplayName"
                } else {
                    "$it was unbanned"
                }
            }
            KickModerationType.UNTIMEOUT -> targetDisplayName?.let {
                if (actorDisplayName != null) {
                    "$it was untimed out by $actorDisplayName"
                } else {
                    "$it was untimed out"
                }
            }
            else -> null
        }
        val moderationSystemMsg = when (moderationType) {
            KickModerationType.CLEAR_CHAT -> ContextCompat.getString(context, R.string.chat_clear)
            KickModerationType.TIMEOUT,
            KickModerationType.BAN,
            KickModerationType.UNBAN,
            KickModerationType.UNTIMEOUT -> moderationInlineMsg
            else -> null
        }
        val systemMsg = moderationSystemMsg ?: extractKickSubscriptionNotice(message, eventName, targetUser)
        val effectiveUserId = if (moderationSystemMsg != null) {
            null
        } else if (moderationInlineMsg != null) {
            actorUserId
        } else {
            message.sender?.id?.toString() ?: message.userId?.toString() ?: targetUserId
        }
        val effectiveUserLogin = if (moderationSystemMsg != null) {
            null
        } else if (moderationInlineMsg != null) {
            actorLogin
        } else {
            message.sender?.slug ?: message.sender?.username?.lowercase(Locale.ROOT) ?: targetLogin
        }
        val effectiveUserName = if (moderationSystemMsg != null) {
            null
        } else if (moderationInlineMsg != null) {
            actorName
        } else {
            message.sender?.username ?: targetName
        }
        val effectiveMessage = when {
            moderationType == KickModerationType.DELETE_MESSAGE -> content
            moderationSystemMsg != null -> null
            moderationInlineMsg != null -> moderationInlineMsg
            else -> content?.takeIf { systemMsg == null }
        }
        return ChatMessage(
            id = message.id,
            userId = effectiveUserId,
            userLogin = effectiveUserLogin,
            userName = effectiveUserName,
            message = effectiveMessage,
            color = message.sender?.identity?.color,
            badges = badges,
            emotes = extractedEmotes,
            systemMsg = systemMsg,
            msgId = when (moderationType) {
                KickModerationType.DELETE_MESSAGE -> "kick_clearmsg"
                KickModerationType.CLEAR_CHAT,
                KickModerationType.TIMEOUT,
                KickModerationType.BAN,
                KickModerationType.UNBAN,
                KickModerationType.UNTIMEOUT -> if (moderationInlineMsg != null) null else "kick_moderation"
                KickModerationType.NONE -> null
            },
            reply = reply,
            timestamp = normalizeDate(message.createdAt)?.let { KickApiHelper.parseIso8601DateUTC(it) },
            fullMsg = rawContent ?: content ?: message.type ?: eventName
        )
    }

    fun getKickModerationTargetUserInfo(message: KickMessage): Triple<String?, String?, String?> {
        val user = extractKickTargetUser(message)
        return Triple(user?.id, user?.login, user?.name)
    }

    private fun resolveKickBadgeType(badge: KickMessageBadge): String? {
        return kickMessageBadgeType(badge)
    }

    private fun resolveKickBadgeVersion(badge: KickMessageBadge): String {
        return kickMessageBadgeVersion(badge)
    }

    private fun syntheticKickBadgesFromSender(
        sender: KickMessageSender?,
    ): List<KickMessageBadge> {
        if (sender == null) return emptyList()
        val synthetic = mutableListOf<KickMessageBadge>()

        fun addSynthetic(badge: KickMessageBadge) {
            synthetic += badge
        }

        sender.role?.takeIf { it.isNotBlank() }?.let { role ->
            addSynthetic(KickMessageBadge(
                type = role,
                text = role.replace('_', ' ').replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
            ))
        }
        if (sender.isVerified == true || sender.verified == true) {
            addSynthetic(KickMessageBadge(type = "verified", text = "Verified"))
        }
        if (sender.isSuperAdmin == true) {
            addSynthetic(KickMessageBadge(type = "staff", text = "Staff"))
        }
        sender.followerBadges.orEmpty().forEach { followerBadge ->
            followerBadge.takeIf { it.isNotBlank() }?.let { label ->
                addSynthetic(KickMessageBadge(type = label, text = label))
            }
        }
        if (sender.isFounder == true) {
            addSynthetic(KickMessageBadge(
                type = "founder",
                text = "Founder",
                count = sender.monthsSubscribed
            ))
        }
        sender.quantityGifted?.takeIf { it > 0 }?.let { giftedCount ->
            addSynthetic(KickMessageBadge(
                type = "sub_gifter",
                text = "Sub Gifter",
                count = giftedCount
            ))
        }
        return synthetic
    }

    fun isKickSingleMessageDelete(message: KickMessage, eventName: String? = null): Boolean {
        return resolveKickModerationType(message, eventName) == KickModerationType.DELETE_MESSAGE
    }

    fun extractTargetMessageIdFromRawJson(rawPayload: String): String? {
        val root = runCatching { JSONObject(rawPayload) }.getOrNull() ?: return null
        fun findIdInObject(obj: JSONObject?): String? {
            if (obj == null) return null
            for (key in moderationTargetIdKeys) {
                val candidate = obj.optString(key).takeIf { it.isNotBlank() }
                if (candidate != null) return candidate
            }
            return null
        }

        findIdInObject(root)?.let { return it }

        for (key in moderationNestedObjectKeys) {
            val nested = root.optJSONObject(key)
            if (nested != null) {
                findIdInObject(nested)?.let { return it }
                if (key in setOf("message", "target_message", "deleted_message")) {
                    val id = nested.optString("id").takeIf { it.isNotBlank() }
                        ?: nested.optString("uuid").takeIf { it.isNotBlank() }
                    if (id != null) return id
                }
            }
        }

        val dataStr = root.optString("data").takeIf { it.isNotBlank() }
        if (dataStr != null && dataStr.startsWith("{")) {
            val dataObj = runCatching { JSONObject(dataStr) }.getOrNull()
            if (dataObj != null) {
                findIdInObject(dataObj)?.let { return it }
                for (key in listOf("message", "target_message", "deleted_message")) {
                    val nested = dataObj.optJSONObject(key)
                    if (nested != null) {
                        findIdInObject(nested)?.let { return it }
                        val id = nested.optString("id").takeIf { it.isNotBlank() }
                            ?: nested.optString("uuid").takeIf { it.isNotBlank() }
                        if (id != null) return id
                    }
                }
            }
        }

        return null
    }

    fun getKickModerationTargetMessageId(message: KickMessage, rawPayload: String? = null): String? {
        val metadata = message.metadata.asJsonObjectOrNull()
        val deletedMessage = message.deletedMessage.asJsonObjectOrNull()
        val rawTargetId = rawPayload?.let(::extractTargetMessageIdFromRawJson)
        return firstNonBlank(
            rawTargetId,
            message.targetMessageId,
            message.messageId,
            message.targetId,
            message.deletedMessageId,
            deletedMessage?.firstPrimitiveOrNull("id", "message_id", "target_message_id", "uuid", "target_id"),
            metadata?.firstPrimitiveOrNull("target_message_id", "message_id", "deleted_message_id", "target_id"),
            metadata?.firstObjectOrNull("target_message")?.firstPrimitiveOrNull("id", "message_id", "uuid", "target_id"),
            metadata?.firstObjectOrNull("deleted_message")?.firstPrimitiveOrNull("id", "message_id", "uuid", "target_id"),
            metadata?.firstObjectOrNull("message")?.firstPrimitiveOrNull("id", "message_id", "uuid", "target_id"),
            // Kick MessageDeletedEvent can place the deleted chat message id directly on the event object itself.
            message.id
        )
    }

    private fun extractKickReply(message: KickMessage): Reply? {
        val metadata = message.metadata.asJsonObjectOrNull()
        val hasReplyMetadata = metadata?.let {
            it.firstObjectOrNull("reply", "reply_to", "reply_to_message", "parent_message", "replied_to_message", "original_message", "reply_parent", "thread_parent") != null ||
                it.firstPrimitiveOrNull("thread_parent_id", "parent_message_id", "reply_to_message_id") != null
        } == true
        val hasExplicitReplyFields = message.replyToMessage != null ||
            message.replyTo != null ||
            !message.replyToMessageId.isNullOrBlank() ||
            !message.parentMessageId.isNullOrBlank()
        val isReplyType = message.type.equals("reply", ignoreCase = true)
        val hasParent = hasExplicitReplyFields || !message.threadParentId.isNullOrBlank()
        if (!isReplyType && !hasParent && !hasReplyMetadata) {
            return null
        }
        val replyObject = listOfNotNull(
            message.replyToMessage.asJsonObjectOrNull(),
            message.replyTo.asJsonObjectOrNull(),
            metadata?.firstObjectOrNull("reply", "reply_to", "reply_to_message", "parent_message", "replied_to_message", "original_message"),
            metadata?.firstObjectOrNull("reply_parent", "thread_parent")
        ).firstOrNull()
        val threadParentId = firstNonBlank(
            message.replyToMessageId,
            message.parentMessageId,
            replyObject?.firstPrimitiveOrNull("thread_parent_id", "thread_id", "parent_message_id", "reply_to_message_id", "id", "message_id", "uuid"),
            metadata?.firstPrimitiveOrNull("thread_parent_id", "thread_id", "parent_message_id", "reply_to_message_id"),
            metadata?.firstObjectOrNull("thread_parent")?.firstPrimitiveOrNull("id", "message_id", "uuid"),
            metadata?.firstObjectOrNull("parent_message")?.firstPrimitiveOrNull("id", "message_id", "uuid"),
            message.threadParentId,
            message.threadId
        ) ?: return null
        val senderObject = replyObject?.firstObjectOrNull("sender", "user")
            ?: metadata?.firstObjectOrNull("original_sender", "sender", "user")
            ?: message.replyToMessage.asJsonObjectOrNull()?.firstObjectOrNull("sender", "user")
            ?: message.replyTo.asJsonObjectOrNull()?.firstObjectOrNull("sender", "user")
            ?: replyObject
        val replyUser = extractUserFromObject(senderObject)
        val userLogin = replyUser?.login
            ?: senderObject?.firstPrimitiveOrNull("user_login", "username", "slug", "login")
            ?: metadata?.firstPrimitiveOrNull("original_sender_username", "original_sender_slug", "original_user_login")
        val userName = replyUser?.name
            ?: senderObject?.firstPrimitiveOrNull("display_name", "user_name", "name")
            ?: metadata?.firstPrimitiveOrNull("original_sender_name", "original_display_name", "original_sender_username")
            ?: userLogin

        val rawReplyContent = extractKickRawContent(replyObject)
        val (replyContent, replyEmotes) = extractContentAndEmotes(rawReplyContent)
        return Reply(
            threadParentId = threadParentId,
            userId = if (senderObject === replyObject) replyObject?.firstPrimitiveOrNull("user_id") else replyUser?.id,
            userLogin = userLogin,
            userName = userName,
            message = replyContent,
            emotes = replyEmotes
        )
    }

    private fun extractKickTargetUser(message: KickMessage): KickResolvedUser? {
        val metadata = message.metadata.asJsonObjectOrNull()
        val candidates = listOfNotNull(
            message.user.asJsonObjectOrNull(),
            message.targetUser.asJsonObjectOrNull(),
            message.target.asJsonObjectOrNull(),
            message.deletedMessage.asJsonObjectOrNull()?.firstObjectOrNull("sender", "user", "target_user"),
            metadata?.firstObjectOrNull("target_user", "target", "user", "subject", "banned_user", "timed_out_user", "affected_user", "recipient", "member"),
            metadata?.firstObjectOrNull("deleted_message")?.firstObjectOrNull("sender", "user", "target_user"),
            metadata?.firstObjectOrNull("ban")?.firstObjectOrNull("user", "target_user", "banned_user"),
            metadata?.firstObjectOrNull("timeout")?.firstObjectOrNull("user", "target_user", "timed_out_user")
        )
        candidates.firstNotNullOfOrNull(::extractUserFromObject)?.let { return it }

        val id = firstNonBlank(
            findPrimitiveRecursive(message.metadata, setOf("target_user_id", "banned_user_id", "timed_out_user_id", "affected_user_id", "user_id")),
            findPrimitiveRecursive(message.targetUser, setOf("target_user_id", "banned_user_id", "timed_out_user_id", "affected_user_id", "user_id")),
            findPrimitiveRecursive(message.target, setOf("target_user_id", "banned_user_id", "timed_out_user_id", "affected_user_id", "user_id"))
        )
        val login = firstNonBlank(
            findPrimitiveRecursive(message.metadata, setOf("target_user_login", "target_login", "banned_user_login", "timed_out_user_login", "affected_user_login", "user_login", "login", "slug")),
            findPrimitiveRecursive(message.metadata, setOf("target_user_username", "target_username", "banned_user_username", "timed_out_user_username", "affected_user_username", "username"))?.lowercase(Locale.ROOT),
            findPrimitiveRecursive(message.targetUser, setOf("target_user_login", "target_login", "banned_user_login", "timed_out_user_login", "affected_user_login", "user_login", "login", "slug")),
            findPrimitiveRecursive(message.target, setOf("target_user_login", "target_login", "banned_user_login", "timed_out_user_login", "affected_user_login", "user_login", "login", "slug"))
        )
        val name = firstNonBlank(
            findPrimitiveRecursive(message.metadata, setOf("target_user_name", "target_name", "banned_user_name", "banned_user_username", "timed_out_user_name", "timed_out_user_username", "affected_user_name", "affected_user_username", "display_name", "username", "name")),
            findPrimitiveRecursive(message.targetUser, setOf("target_user_name", "target_name", "banned_user_name", "timed_out_user_name", "affected_user_name", "display_name", "username", "name")),
            findPrimitiveRecursive(message.target, setOf("target_user_name", "target_name", "banned_user_name", "timed_out_user_name", "affected_user_name", "display_name", "username", "name"))
        )
        return if (id.isNullOrBlank() && login.isNullOrBlank() && name.isNullOrBlank()) {
            null
        } else {
            KickResolvedUser(id = id, login = login, name = name)
        }
    }

    private fun extractKickModeratorUser(message: KickMessage): KickResolvedUser? {
        val metadata = message.metadata.asJsonObjectOrNull()
        val candidates = listOfNotNull(
            message.bannedBy.asJsonObjectOrNull(),
            message.unbannedBy.asJsonObjectOrNull(),
            message.timedOutBy.asJsonObjectOrNull(),
            message.sender?.let {
                buildJsonObject {
                    it.id?.let { id -> put("id", JsonPrimitive(id)) }
                    it.slug?.let { slug -> put("slug", JsonPrimitive(slug)) }
                    it.username?.let { username -> put("username", JsonPrimitive(username)) }
                }
            }.takeIf { it?.isNotEmpty() == true },
            metadata?.firstObjectOrNull("banned_by", "unbanned_by", "timed_out_by", "moderated_by", "actor", "moderator"),
            message.target.asJsonObjectOrNull()?.firstObjectOrNull("banned_by", "unbanned_by", "timed_out_by", "moderated_by", "actor", "moderator"),
            message.targetUser.asJsonObjectOrNull()?.firstObjectOrNull("banned_by", "unbanned_by", "timed_out_by", "moderated_by", "actor", "moderator")
        )
        return candidates.firstNotNullOfOrNull(::extractUserFromObject)
    }

    private fun extractUserFromObject(obj: JsonObject?): KickResolvedUser? {
        obj ?: return null
        val nestedUser = obj.firstObjectOrNull("user", "sender")
        val source = nestedUser ?: obj
        val id = source.firstPrimitiveOrNull("id", "user_id", "target_user_id")
        val login = source.firstPrimitiveOrNull("slug", "login", "user_login")
            ?: source.firstPrimitiveOrNull("username")?.lowercase(Locale.ROOT)
        val name = source.firstPrimitiveOrNull("username", "display_name", "user_name", "name")
        if (id.isNullOrBlank() && login.isNullOrBlank() && name.isNullOrBlank()) {
            return null
        }
        return KickResolvedUser(id = id, login = login, name = name)
    }

    internal fun extractContentAndEmotes(rawContent: String?): Pair<String?, List<ChatEmote>?> {
        if (rawContent.isNullOrEmpty() || !rawContent.contains("[emote:")) {
            return rawContent to null
        }
        val extractedEmotes = mutableListOf<ChatEmote>()
        val sb = StringBuilder(rawContent.length + 8)
        var lastIndex = 0
        var currentCodePointCount = 0
        emoteRegex.findAll(rawContent).forEach { matchResult ->
            val start = matchResult.range.first
            val end = matchResult.range.last + 1
            if (start > lastIndex) {
                val segment = rawContent.substring(lastIndex, start)
                sb.append(segment)
                currentCodePointCount += segment.codePointCount(0, segment.length)
            }
            val id = matchResult.groups[1]?.value ?: ""
            val name = matchResult.groups[2]?.value ?: ""

            if (sb.isNotEmpty() && !sb.last().isWhitespace()) {
                sb.append(' ')
                currentCodePointCount += 1
            }

            val emoteBegin = currentCodePointCount
            val nameCodePoints = name.codePointCount(0, name.length)
            val emoteEnd = emoteBegin + nameCodePoints - 1
            val url = "https://files.kick.com/emotes/$id/fullsize"
            extractedEmotes.add(
                ChatEmote(
                    id = id,
                    name = name,
                    url1x = url,
                    url2x = url,
                    url3x = url,
                    url4x = url,
                    begin = emoteBegin,
                    end = emoteEnd
                )
            )
            sb.append(name)
            currentCodePointCount += nameCodePoints

            if (end < rawContent.length && !rawContent[end].isWhitespace()) {
                sb.append(' ')
                currentCodePointCount += 1
            }

            lastIndex = end
        }
        if (lastIndex < rawContent.length) {
            sb.append(rawContent.substring(lastIndex))
        }
        val processedContent = sb.toString()
        return processedContent to extractedEmotes.takeIf { it.isNotEmpty() }
    }

    private fun extractKickRawContent(obj: JsonObject?): String? {
        obj ?: return null
        return firstNonBlank(
            obj.firstPrimitiveOrNull("content", "message", "text", "body"),
            obj.firstObjectOrNull("message")?.firstPrimitiveOrNull("content", "message", "text", "body"),
            obj.firstObjectOrNull("content")?.firstPrimitiveOrNull("text", "body", "message")
        )
    }

    private fun extractKickMessageContent(obj: JsonObject?): String? {
        val raw = extractKickRawContent(obj) ?: return null
        return extractContentAndEmotes(raw).first
    }

    private fun extractKickModerationDurationSeconds(message: KickMessage, eventName: String? = null): Long? {
        val metadata = message.metadata.asJsonObjectOrNull()
        val durationObject = message.duration.asJsonObjectOrNull()
        val explicitSeconds = listOfNotNull(
            message.durationSeconds,
            durationObject?.firstLongOrNull("seconds", "duration", "duration_seconds"),
            metadata?.firstLongOrNull("duration_seconds", "duration", "seconds"),
            metadata?.firstLongOrNull("timeout", "timeout_seconds", "expires_in", "ban_duration", "length"),
            metadata?.firstObjectOrNull("duration")?.firstLongOrNull("seconds", "duration"),
            metadata?.firstObjectOrNull("timeout")?.firstLongOrNull("seconds", "duration", "duration_seconds", "expires_in"),
            metadata?.firstObjectOrNull("ban")?.firstLongOrNull("seconds", "duration", "duration_seconds", "expires_in"),
            findLongRecursive(message.metadata, setOf("duration_seconds", "timeout_seconds", "expires_in", "ban_duration", "length", "seconds")),
            findLongRecursive(message.target, setOf("duration_seconds", "timeout_seconds", "expires_in", "ban_duration", "length", "seconds")),
            findLongRecursive(message.targetUser, setOf("duration_seconds", "timeout_seconds", "expires_in", "ban_duration", "length", "seconds"))
        ).firstOrNull { it >= 0L }
        if (explicitSeconds != null) {
            return explicitSeconds
        }
        val rawDuration = message.duration.asLongOrNull()
        val normalizedEvent = eventName?.lowercase(Locale.ROOT).orEmpty()
        return when {
            rawDuration == null || rawDuration < 0L -> null
            normalizedEvent.contains("userbannedevent") -> rawDuration * 60L
            else -> rawDuration
        }
    }

    private fun extractKickSubscriptionNotice(message: KickMessage, eventName: String?, targetUser: KickResolvedUser?): String? {
        val metadata = message.metadata.asJsonObjectOrNull()
        val normalized = buildList {
            eventName?.let(::add)
            message.type?.let(::add)
            metadata?.firstPrimitiveOrNull("type", "event", "action", "name")?.let(::add)
        }
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotBlank() }
            .joinToString("|")
        if (normalized.isBlank()) {
            return null
        }
        val senderName = message.sender?.username ?: message.sender?.slug ?: message.userId?.toString()
        if (senderName.isNullOrBlank()) {
            return null
        }
        if (normalized.contains("gift") && normalized.contains("sub")) {
            val giftCount = extractKickGiftCount(message)
            val targetName = targetUser?.name ?: targetUser?.login
            return when {
                giftCount != null && giftCount > 1L -> {
                    ContextCompat.getString(context, R.string.kick_gifted_subs).format(senderName, giftCount)
                }
                !targetName.isNullOrBlank() -> {
                    ContextCompat.getString(context, R.string.kick_gifted_sub_to).format(senderName, targetName)
                }
                else -> {
                    ContextCompat.getString(context, R.string.kick_gifted_sub).format(senderName)
                }
            }
        }
        return null
    }

    private fun extractKickGiftCount(message: KickMessage): Long? {
        val metadata = message.metadata.asJsonObjectOrNull()
        return listOfNotNull(
            metadata?.firstLongOrNull("gifted_count", "gifts_count", "gift_count", "count", "quantity", "amount", "total"),
            metadata?.firstObjectOrNull("gift", "gifts", "subscription", "subscriptions")?.firstLongOrNull("count", "quantity", "amount", "total"),
            message.target.asJsonObjectOrNull()?.firstLongOrNull("count", "quantity", "amount", "total"),
            message.targetUser.asJsonObjectOrNull()?.firstLongOrNull("count", "quantity", "amount", "total")
        ).firstOrNull { it > 0L }
    }

    private fun resolveKickModerationType(message: KickMessage, eventName: String?): KickModerationType {
        val metadata = message.metadata.asJsonObjectOrNull()
        val permanent = listOfNotNull(
            (message.target as? JsonObject)?.get("permanent") as? JsonPrimitive,
            (message.targetUser as? JsonObject)?.get("permanent") as? JsonPrimitive,
            metadata?.get("permanent") as? JsonPrimitive
        ).firstNotNullOfOrNull {
            it.contentOrNull?.trim()?.lowercase(Locale.ROOT)?.let { value ->
                when (value) {
                    "true" -> true
                    "false" -> false
                    else -> null
                }
            }
        }
        val hasFiniteDuration = extractKickModerationDurationSeconds(message)?.let { it > 0L } == true
        val normalized = buildList {
            eventName?.let(::add)
            message.type?.let(::add)
            metadata?.firstPrimitiveOrNull("type", "event", "action", "name")?.let(::add)
        }
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotBlank() }
            .joinToString("|")
        if (normalized.isBlank()) {
            return KickModerationType.NONE
        }
        return when {
            listOf("deleted", "delete", "clearmsg", "message_removed", "message_deleted").any { normalized.contains(it) } -> KickModerationType.DELETE_MESSAGE
            listOf("clear_chat", "chat_cleared", "messages_cleared", "clearchat").any { normalized.contains(it) } -> KickModerationType.CLEAR_CHAT
            listOf("untimeout", "timed_in", "timeout_removed").any { normalized.contains(it) } -> KickModerationType.UNTIMEOUT
            listOf("unban", "ban_removed").any { normalized.contains(it) } -> KickModerationType.UNBAN
            (normalized.contains("userbannedevent") || normalized.contains("banned")) && (permanent == false || hasFiniteDuration) -> KickModerationType.TIMEOUT
            (normalized.contains("userunbannedevent") || normalized.contains("unbanned")) && permanent == false -> KickModerationType.UNTIMEOUT
            listOf("timeout", "timed_out").any { normalized.contains(it) } -> KickModerationType.TIMEOUT
            listOf("banned", "ban").any { normalized.contains(it) } -> KickModerationType.BAN
            else -> KickModerationType.NONE
        }
    }

    private fun firstNonBlank(vararg values: String?): String? {
        return values.firstOrNull { !it.isNullOrBlank() }?.trim()
    }

    fun matchesQuery(item: KickLivestream, query: String): Boolean {
        val value = query.trim().lowercase(Locale.ROOT)
        if (value.isBlank()) return true
        return item.title?.contains(value, true) == true ||
                item.channel?.slug?.contains(value, true) == true ||
                item.channel?.user?.username?.contains(value, true) == true ||
                item.categories?.any { category ->
                    category.name?.contains(value, true) == true || category.slug?.contains(value, true) == true
                } == true
    }

    fun matchesQuery(item: KickSubcategory, query: String): Boolean {
        val value = query.trim().lowercase(Locale.ROOT)
        if (value.isBlank()) return true
        return item.name?.contains(value, true) == true || item.slug?.contains(value, true) == true
    }

    fun getPlayableUrl(channel: KickChannelResponse): String? {
        return channel.livestream?.playbackUrl ?: channel.playbackUrl?.takeIf { channel.livestream != null }
    }

    private suspend fun getChannelPlaybackUrl(channelSlug: String, session: KickWebSession): String? {
        val normalizedSlug = channelSlug.trim().lowercase(Locale.ROOT)
        if (normalizedSlug.isBlank()) return null
        val url = "https://kick.com/api/v2/channels/${urlEncode(normalizedSlug)}/playback-url"
        val raw = requestWatchData(url, session) ?: return null
        return parsePlaybackUrlResponse(raw)
    }

    fun isWatchTrackingEnabled(): Boolean {
        val prefs = context.prefs()
        return IncognitoMode.trackingEnabled(
            prefs.getBoolean(AppConstants.KICK_DAILY_REWARDS_ENABLED, true),
            IncognitoMode.storage(context).getLong(IncognitoMode.KEY, 0L),
        )
    }

    private fun playbackCacheKey(channelSlug: String, tracking: Boolean, cacheScope: String = authScopedCacheKey()): String =
        "$cacheScope|$tracking|${channelSlug.trim().lowercase(Locale.ROOT)}"

    data class LivePlaybackSource(
        val url: String,
        val livestreamId: String?,
        val startedAt: String?,
        val vodId: String? = null,
    )

    private fun getCachedLivePlayback(
        channelSlug: String,
        tracking: Boolean = isWatchTrackingEnabled(),
        cacheScope: String = authScopedCacheKey(),
    ): LivePlaybackSource? {
        if (channelSlug.isBlank()) return null
        val key = playbackCacheKey(channelSlug, tracking, cacheScope)
        val cached = playbackUrlCache[key] ?: return null
        if (System.currentTimeMillis() - cached.first < PLAYBACK_URL_CACHE_TTL_MS) {
            return cached.second
        }
        playbackUrlCache.remove(key)
        return null
    }

    private fun cacheLivePlayback(
        channelSlug: String,
        url: String,
        livestream: KickChannelLivestream?,
        tracking: Boolean,
        requestCacheScope: String,
        requireMatchingSession: Boolean = false,
    ): LivePlaybackSource? {
        val sessionMatches = requestCacheScope == authScopedCacheKey()
        if (requireMatchingSession && !sessionMatches) return null
        val source = LivePlaybackSource(
            url = url,
            livestreamId = livestream?.id?.toString(),
            startedAt = livestream?.createdAt,
            vodId = livestream?.vodId?.takeIngestionVodId(),
        )
        if (sessionMatches && tracking == isWatchTrackingEnabled()) {
            val key = playbackCacheKey(channelSlug, tracking, requestCacheScope)
            playbackUrlCache[key] = System.currentTimeMillis() to source
        }
        return source
    }

    fun prefetchPlaybackUrl(channelSlug: String) {
        val normalizedSlug = channelSlug.trim().lowercase(Locale.ROOT)
        if (normalizedSlug.isBlank() || getCachedLivePlayback(normalizedSlug) != null) return
        badgeCacheScope.launch {
            val _ = runCatching {
                getPlaybackUrl(normalizedSlug, forceRefresh = false)
            }
        }
    }

    suspend fun getPlaybackUrl(channelSlug: String, forceRefresh: Boolean = false): String? =
        resolveLivePlayback(channelSlug, forceRefresh)?.url

    suspend fun resolveLivePlayback(
        channelSlug: String,
        forceRefresh: Boolean = false,
        expectedLivestreamId: String? = null,
        expectedStartedAt: String? = null,
    ): LivePlaybackSource? = coroutineScope {
        val normalizedSlug = channelSlug.trim().lowercase(Locale.ROOT)
        if (normalizedSlug.isBlank()) return@coroutineScope null

        val expectedStart = expectedStartedAt?.let(KickApiHelper::parseIso8601DateUTC)
        val expectsBroadcast = !expectedLivestreamId.isNullOrBlank() || expectedStart != null
        val tracking = isWatchTrackingEnabled()
        var session = kickWebSession()
        var requestCacheScope = authScopedCacheKey(session)
        if (!forceRefresh) {
            val cached = getCachedLivePlayback(normalizedSlug, tracking, requestCacheScope)
            if (cached != null) {
                val matchesExpected = when {
                    !expectsBroadcast -> true
                    !expectedLivestreamId.isNullOrBlank() && cached.livestreamId != null -> expectedLivestreamId == cached.livestreamId
                    else -> expectedStart != null && expectedStart == cached.startedAt?.let(KickApiHelper::parseIso8601DateUTC)
                }
                val trackingValid = !tracking || isWatchTrackingEnabled()
                if (matchesExpected && trackingValid && requestCacheScope == authScopedCacheKey()) {
                    return@coroutineScope cached
                }
            }
            if (requestCacheScope != authScopedCacheKey()) {
                session = kickWebSession()
                requestCacheScope = authScopedCacheKey(session)
            }
        }

        val isRewardsEligible = tracking && hasUsableKickWebsiteSession()
        val refreshMetadata = forceRefresh || expectsBroadcast || isRewardsEligible

        val authenticatedUrlDeferred = if (isRewardsEligible) {
            async {
                try {
                    getChannelPlaybackUrl(normalizedSlug, session)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            }
        } else null

        val livestreamDeferred = async {
            runCatching { getChannelLivestream(normalizedSlug, forceRefresh = refreshMetadata) }
        }

        val livestreamResult = livestreamDeferred.await()
        val livestream = livestreamResult.getOrNull()

        if (livestream != null) {
            if (authenticatedUrlDeferred != null) {
                val authenticatedUrl = authenticatedUrlDeferred.await()
                val sessionUnchanged = requestCacheScope == authScopedCacheKey()
                if (!authenticatedUrl.isNullOrBlank() && isWatchTrackingEnabled() && sessionUnchanged) {
                    cacheLivePlayback(
                        normalizedSlug,
                        authenticatedUrl,
                        livestream,
                        tracking,
                        requestCacheScope,
                        requireMatchingSession = true,
                    )?.let { return@coroutineScope it }
                }
            }
            val fallbackUrl = livestream.playbackUrl?.takeIf { it.isNotBlank() }
            return@coroutineScope fallbackUrl?.let { cacheLivePlayback(normalizedSlug, it, livestream, tracking, requestCacheScope) }
        }

        authenticatedUrlDeferred?.cancel()

        if (livestreamResult.isSuccess) {
            // Kick answered with no active stream — the channel is offline.
            // The channel-level playback_url is a stale token that 403/404s forever.
            playbackUrlCache.remove(playbackCacheKey(normalizedSlug, true, requestCacheScope))
            playbackUrlCache.remove(playbackCacheKey(normalizedSlug, false, requestCacheScope))
            return@coroutineScope null
        }

        val livestreamException = livestreamResult.exceptionOrNull()
        if (livestreamException is CancellationException) throw livestreamException

        // Livestream request itself failed — fall back to the channel endpoint.
        val channelResult = runCatching { getChannel(normalizedSlug, forceRefresh = refreshMetadata) }
        val channelException = channelResult.exceptionOrNull()
        if (channelException is CancellationException) throw channelException

        val channel = channelResult.getOrNull()
        val playableUrl = channel?.let(::getPlayableUrl)?.takeIf { it.isNotBlank() }
        if (playableUrl != null) {
            return@coroutineScope cacheLivePlayback(normalizedSlug, playableUrl, channel.livestream, tracking, requestCacheScope)
        }

        // If both resolution attempts failed due to network / IO exceptions, propagate the
        // network failure so callers can distinguish between an offline stream and a network drop.
        if (livestreamResult.isFailure && channelResult.isFailure) {
            val networkException = livestreamException ?: channelException
            if (networkException is IOException) {
                throw networkException
            }
        }
        return@coroutineScope null
    }

    suspend fun pingCurrentViewers(livestreamId: String): String? {
        val normalizedId = livestreamId.trim()
        if (normalizedId.isBlank()) return null
        return requestWatchData("https://kick.com/current-viewers?ids[]=${urlEncode(normalizedId)}")
    }

    private suspend fun requestWatchData(url: String, session: KickWebSession = kickWebSession()): String? {
        currentCoroutineContext().ensureActive()
        if (!isWatchTrackingEnabled() || !session.sameAuthSession(kickWebSession())) return null
        val response = try {
            executeKickWebSessionRequest(url, watchRequest = true, session = session)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            if (!isWatchTrackingEnabled() || !session.sameAuthSession(kickWebSession())) return null
            try {
                getRaw(url, isKickWeb = true, watchRequest = true, session = session)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
        return response?.takeIf { isWatchTrackingEnabled() && session.sameAuthSession(kickWebSession()) }
    }

    companion object {
        @Volatile
        private var activeInstance: WeakReference<KickRepository>? = null

        internal fun trimActiveMemory(clearAll: Boolean) {
            activeInstance?.get()?.trimMemory(clearAll)
        }

        internal fun clearActiveAuthScopedMemoryCaches() {
            activeInstance?.get()?.clearAuthScopedMemoryCaches()
        }

        internal fun videoDurationSeconds(video: JsonObject): String? {
            val seconds = video.firstLongOrNull("duration_seconds", "length_seconds")
            val duration = seconds ?: video.firstLongOrNull("duration")?.takeIf { it >= 0L }?.div(1000L)
            return duration?.takeIf { it >= 0L }?.toString()
        }

        private const val PLAYBACK_URL_CACHE_TTL_MS = 120_000L
        private const val KICK_MOBILE_APP_VERSION = "40.35.8"
        private const val KICK_MOBILE_USER_AGENT =
            "KickMobile/$KICK_MOBILE_APP_VERSION (com.kick.mobile; platform: android; build:60007008)"
        private val UUID_V7_REGEX =
            Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-7[0-9a-fA-F]{3}-[89abAB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}$")
        private val KICK_AUTH_IDENTITY_COOKIE_NAMES = setOf("session_token", "auth-token")

        private fun extractKickAuthCookies(cookies: String?): String =
            cookies?.splitToSequence(';')
                ?.map(String::trim)
                ?.filter { it.substringBefore('=').lowercase(Locale.ROOT) in KICK_AUTH_IDENTITY_COOKIE_NAMES }
                ?.sorted()
                ?.joinToString(";")
                .orEmpty()

        /** Fixed client token the official app sends as X-CLIENT-TOKEN on the viewer socket token fetch. */
        private val KICK_VIEWER_CLIENT_TOKEN = BuildConfig.KICK_VIEWER_CLIENT_TOKEN

        internal fun extractKickVideoUrl(item: JsonObject): String? {
            val directUrl = item.primitiveOrNull("playback_url")
                ?: item.primitiveOrNull("recording_url")
                ?: item.primitiveOrNull("playlist_url")
                ?: item.primitiveOrNull("hls_url")
                ?: item.primitiveOrNull("video_url")
                ?: item.primitiveOrNull("source")
                ?: item.objOrNull("source")?.primitiveOrNull("url")
                ?: item.objOrNull("video")?.primitiveOrNull("url")
                ?: item.objOrNull("video")?.primitiveOrNull("recording_url")
                ?: item.objOrNull("video")?.primitiveOrNull("playback_url")
                ?: item.objOrNull("livestream")?.primitiveOrNull("playback_url")
                ?: item.objOrNull("livestream")?.primitiveOrNull("recording_url")
                ?: item.objOrNull("livestream")?.primitiveOrNull("source")
            return normalizeKickVideoUrl(directUrl)
        }

        internal fun normalizeKickVideoUrl(url: String?): String? {
            val normalizedUrl = url?.trim().takeUnless { it.isNullOrBlank() } ?: return null
            val path = normalizedUrl.substringBefore('?').substringBefore('#')
            return when {
                path.endsWith(".m3u8", ignoreCase = true) -> normalizedUrl
                normalizedUrl.contains("kick.com", ignoreCase = true) &&
                        (normalizedUrl.contains("hls", ignoreCase = true) ||
                                normalizedUrl.contains("stream", ignoreCase = true)) -> {
                    normalizedUrl.toHttpUrlOrNull()?.newBuilder()?.addPathSegment("playlist.m3u8")?.build()?.toString()
                        ?: normalizedUrl
                }
                else -> normalizedUrl
            }
        }

        fun parseActiveChattersResponse(rawJson: String): List<String> {
            if (rawJson.isBlank()) return emptyList()
            val root = runCatching { Json.Default.parseToJsonElement(rawJson).jsonObject }.getOrNull()
                ?: return emptyList()
            val data = root["data"] as? JsonObject ?: return emptyList()
            val names = ArrayList<String>()
            for (group in listOf("chatters", "moderators", "vips", "ogs")) {
                val entries = data[group] as? JsonArray ?: continue
                for (entry in entries) {
                    val username = (entry as? JsonObject)?.get("username") as? JsonPrimitive ?: continue
                    val name = username.contentOrNull
                    if (!name.isNullOrBlank()) names.add(name)
                }
            }
            return names
        }

        fun parseChannelViewerListResponse(
            rawJson: String,
            fallbackBroadcaster: String? = null,
        ): ChannelViewerList {
            val fallbackList = if (!fallbackBroadcaster.isNullOrBlank()) listOf(fallbackBroadcaster) else emptyList()
            if (rawJson.isBlank()) {
                return ChannelViewerList(
                    broadcasters = fallbackList,
                    moderators = emptyList(),
                    vips = emptyList(),
                    viewers = emptyList(),
                    count = fallbackList.size,
                    ogs = emptyList(),
                )
            }
            val root = runCatching { Json.Default.parseToJsonElement(rawJson).jsonObject }.getOrNull()
                ?: return ChannelViewerList(
                    broadcasters = fallbackList,
                    moderators = emptyList(),
                    vips = emptyList(),
                    viewers = emptyList(),
                    count = fallbackList.size,
                    ogs = emptyList(),
                )
            val data = root["data"] as? JsonObject ?: root

            fun extractNames(element: JsonElement?): List<String> {
                val names = LinkedHashSet<String>()
                when (element) {
                    is JsonArray -> {
                        for (item in element) {
                            when (item) {
                                is JsonObject -> {
                                    val u = (item["username"] as? JsonPrimitive)?.contentOrNull
                                        ?: (item["slug"] as? JsonPrimitive)?.contentOrNull
                                        ?: (item["name"] as? JsonPrimitive)?.contentOrNull
                                    if (!u.isNullOrBlank()) names.add(u)
                                }
                                is JsonPrimitive -> {
                                    item.contentOrNull?.takeIf { it.isNotBlank() }?.let { names.add(it) }
                                }
                                else -> Unit
                            }
                        }
                    }
                    is JsonObject -> {
                        val u = (element["username"] as? JsonPrimitive)?.contentOrNull
                            ?: (element["slug"] as? JsonPrimitive)?.contentOrNull
                        if (!u.isNullOrBlank()) names.add(u)
                    }
                    is JsonPrimitive -> {
                        element.contentOrNull?.takeIf { it.isNotBlank() }?.let { names.add(it) }
                    }
                    else -> Unit
                }
                return names.toList()
            }

            val broadcasters = LinkedHashSet<String>()
            broadcasters.addAll(extractNames(data["broadcaster"] ?: data["broadcasters"]))
            if (broadcasters.isEmpty() && !fallbackBroadcaster.isNullOrBlank()) {
                broadcasters.add(fallbackBroadcaster)
            }

            val seen = java.util.TreeSet<String>(String.CASE_INSENSITIVE_ORDER)
            seen.addAll(broadcasters)

            val moderators = extractNames(data["moderators"]).filter { seen.add(it) }
            val vips = extractNames(data["vips"]).filter { seen.add(it) }
            val ogs = extractNames(data["ogs"]).filter { seen.add(it) }
            val viewers = extractNames(data["chatters"] ?: data["viewers"]).filter { seen.add(it) }

            val parsedCount = (data["total_count"] as? JsonPrimitive)?.intOrNull
                ?: (data["count"] as? JsonPrimitive)?.intOrNull
                ?: (data["total"] as? JsonPrimitive)?.intOrNull
                ?: (data["chatter_count"] as? JsonPrimitive)?.intOrNull
                ?: (root["total_count"] as? JsonPrimitive)?.intOrNull
                ?: (root["count"] as? JsonPrimitive)?.intOrNull
            val totalCount = parsedCount ?: seen.size

            return ChannelViewerList(
                broadcasters = broadcasters.toList(),
                moderators = moderators,
                vips = vips,
                viewers = viewers,
                count = totalCount,
                ogs = ogs,
            )
        }

        fun parsePlaybackUrlResponse(rawJson: String): String? {
            if (rawJson.isBlank()) return null
            return runCatching {
                val root = JSONObject(rawJson)
                fun candidate(value: String?): String? {
                    val trimmed = value?.trim().orEmpty()
                    return if (trimmed.isNotBlank() && trimmed != "null" && (trimmed.startsWith("http://") || trimmed.startsWith("https://"))) {
                        trimmed
                    } else {
                        null
                    }
                }
                val dataObj = root.optJSONObject("data")
                candidate(root.optString("playback_url"))
                    ?: candidate(dataObj?.optString("playback_url"))
                    ?: candidate(root.optString("url"))
                    ?: candidate(dataObj?.optString("url"))
                    ?: candidate(root.optString("playlist_url"))
                    ?: candidate(dataObj?.optString("playlist_url"))
                    ?: candidate(root.optString("hls_url"))
                    ?: candidate(dataObj?.optString("hls_url"))
                    ?: candidate(root.optString("playbackUrl"))
                    ?: candidate(dataObj?.optString("playbackUrl"))
                    ?: candidate(root.optString("data"))
            }.getOrNull()
        }
    }

    fun getChatroomId(channel: KickChannelResponse): String? {
        return channel.chatroom?.id?.toString()
    }

    private fun extractKickChannelScopeIds(channel: KickChannelResponse): List<String> {
        return listOfNotNull(
            channel.chatroom?.id?.let { "chatroom:$it" },
            channel.id?.let { "channel:$it" },
            channel.slug?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }?.let { "login:$it" },
            (channel.userId ?: channel.user?.id)?.let { "user:$it" },
        ).distinct()
    }

    private fun normalizeKickBadgeScope(scope: String): String {
        val normalized = scope.trim().lowercase(Locale.ROOT)
        return when {
            ':' in normalized -> normalized
            normalized.toLongOrNull() != null -> "chatroom:$normalized"
            else -> "login:$normalized"
        }
    }

    private data class BadgeArtwork(val type: String, val version: String, val url: String)
    private data class BadgeCatalog(val badges: List<BadgeArtwork>, val complete: Boolean)

    private fun badgeArtwork(type: String, version: String, url: String): BadgeArtwork? {
        val image = url.trim()
        if (isFallbackBadgeUrl(image)) return null
        if (!image.startsWith("data:image/", ignoreCase = true) && image.toHttpUrlOrNull() == null) return null
        return BadgeArtwork(normalizeKickBadgeType(type), version, image)
    }

    internal fun cacheKickBadgeUrls(channel: KickChannelResponse): Boolean {
        val scopeIds = extractKickChannelScopeIds(channel)
        val now = System.currentTimeMillis()
        scopeIds.forEach { scopeId -> kickBadgeScopeLastUsed[scopeId] = now }
        val badges = mutableListOf<BadgeArtwork>()
        fun collect(items: List<KickChannelBadge>?, collectionType: String? = null) {
            for (badge in items.orEmpty()) {
                val type = collectionType
                    ?: badge.type?.trim()?.takeIf { it.isNotBlank() }
                    ?: badge.name?.trim()?.takeIf { it.isNotBlank() }
                    ?: badge.slug?.trim()?.takeIf { it.isNotBlank() }
                    ?: badge.badgeType?.trim()?.takeIf { it.isNotBlank() }
                    ?: badge.text?.trim()?.takeIf { it.isNotBlank() }
                    ?: if (badge.months != null) "subscriber" else continue
                val version = (badge.count ?: badge.months ?: badge.level ?: badge.tier ?: badge.version ?: 1).toString()
                val imageUrl = badge.badgeImageUrl
                    ?: extractImageUrl(badge.badgeImage)
                    ?: badge.imageUrl
                    ?: extractImageUrl(badge.image)
                    ?: badge.iconUrl
                    ?: extractImageUrl(badge.icon)
                    ?: badge.src
                    ?: badge.url
                    ?: continue
                badgeArtwork(type, version, imageUrl)?.let(badges::add)
            }
        }
        collect(channel.subscriberBadges, "subscriber")
        collect(channel.founderBadges)
        collect(channel.badges)
        collect(channel.chatroom?.subscriberBadges, "subscriber")
        collect(channel.chatroom?.founderBadges)
        collect(channel.chatroom?.badges)
        return cacheBadgeArtwork(badges, scopeIds)
    }

    private fun cacheBadgeArtwork(badges: List<BadgeArtwork>, scopeIds: List<String>): Boolean {
        ensureBadgeCacheRestoreStarted()
        var changed = false
        fun cache(prefix: String, badge: BadgeArtwork) {
            if (kickBadgeUrls.put("$prefix:${badge.version}", badge.url) != badge.url) changed = true
            if (cacheKickBadgeUrlIfAbsent("$prefix:default", badge.url)) changed = true
        }
        for (badge in badges) {
            for (candidate in kickBadgeTypeCandidates(badge.type, forCache = true)) {
                if (prefersInlineKickBadgeArt(candidate)) continue
                if (isKickChannelSpecificBadgeType(candidate) && scopeIds.isNotEmpty()) {
                    for (scope in scopeIds) cache("kick:chat:$scope:$candidate", badge)
                } else {
                    cache("kick:$candidate", badge)
                }
            }
        }
        return changed
    }

    internal fun resolveKickBadgeUrl(type: String, version: String, chatScopeId: String? = null): String? {
        ensureBadgeCacheRestoreStarted()
        val channelSpecific = isKickChannelSpecificBadgeType(type)
        val normalizedScopeId = chatScopeId?.takeIf { it.isNotBlank() }?.let(::normalizeKickBadgeScope)
        kickBadgeTypeCandidates(type, forCache = normalizedScopeId != null && channelSpecific).forEach { candidate ->
            if (normalizedScopeId != null) {
                kickBadgeUrls["kick:chat:$normalizedScopeId:$candidate:$version"]?.takeIf { !isFallbackBadgeUrl(it) }?.let { return it }
                if (channelSpecific) {
                    resolveClosestChannelScopedBadgeUrl(normalizedScopeId, candidate, version)?.let { return it }
                }
                kickBadgeUrls["kick:chat:$normalizedScopeId:$candidate:default"]?.takeIf { !isFallbackBadgeUrl(it) }?.let { return it }
            }
            if (channelSpecific && normalizedScopeId != null) {
                return@forEach
            }
            kickBadgeUrls["kick:$candidate:$version"]?.takeIf { !isFallbackBadgeUrl(it) }?.let { return it }
            kickBadgeUrls["kick:$candidate:1"]?.takeIf { !isFallbackBadgeUrl(it) }?.let { return it }
            kickBadgeUrls["kick:$candidate:default"]?.takeIf { !isFallbackBadgeUrl(it) }?.let { return it }
        }
        // The platform founder badge was cached under the plain "founder" key by older builds.
        if (isKickPlatformFounderBadge(type)) {
            kickBadgeUrls["kick:founder:$version"]?.takeIf { !isFallbackBadgeUrl(it) }?.let { return it }
            kickBadgeUrls["kick:founder:1"]?.takeIf { !isFallbackBadgeUrl(it) }?.let { return it }
            kickBadgeUrls["kick:founder:default"]?.takeIf { !isFallbackBadgeUrl(it) }?.let { return it }
            return "https://ext.cdn.kick.com/chat/badges/kick_founder22_2a2d3875-276e-4d87-ab63-d7578d2e10c0.png"
        }
        return null
    }

    private fun isFallbackBadgeUrl(url: String): Boolean {
        return url.startsWith(kickLegacyBadgeFallbackBaseUrl, ignoreCase = true)
    }

    private fun isKickChannelSpecificBadgeType(type: String): Boolean {
        return try {
            normalizeKickBadgeType(type) in kickChannelSpecificBadgeTypes
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Kick renders the channel founder badge from bundled artwork; the badge catalog and
     * chat payloads only carry the global platform founder badge (`kick_founder22`), so the
     * inline gold artwork must always win for channel founder badges.
     */
    private fun prefersInlineKickBadgeArt(normalizedType: String): Boolean {
        return normalizedType == "founder"
    }

    private fun isKickPlatformFounderBadge(type: String): Boolean {
        return try {
            normalizeKickBadgeType(type) == "kick_founder"
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Older builds cached the global platform founder badge under channel-scoped founder
     * keys, so those entries render the wrong artwork for channel founder badges.
     */
    private fun isStaleChannelFounderBadgeKey(key: String): Boolean {
        return key.startsWith("kick:chat:") && key.contains(":founder:")
    }

    private fun resolveClosestChannelScopedBadgeUrl(chatScopeId: String, candidate: String, requestedVersion: String): String? {
        val requested = requestedVersion.toIntOrNull() ?: return null
        val prefix = "kick:chat:$chatScopeId:$candidate:"
        var closestTier: Int? = null
        var closestUrl: String? = null
        for ((key, url) in kickBadgeUrls) {
            if (!key.startsWith(prefix) || url.isBlank() || isFallbackBadgeUrl(url)) continue
            val tier = key.substring(prefix.length).toIntOrNull() ?: continue
            val best = closestTier
            val better = when {
                best == null -> true
                best > requested -> tier < best
                else -> tier <= requested && tier > best
            }
            if (better) {
                closestTier = tier
                closestUrl = url
            }
        }
        return closestUrl
    }

    internal fun resolveKickInlineBadgeUrl(normalizedType: String, version: String? = null): String? {
        val dataUri = KickInlineBadgeData.forBadge(normalizedType, version) ?: return null
        val cacheKey = if (version != null) "$normalizedType:$version" else normalizedType
        kickInlineBadgeSanitizedCache[cacheKey]?.let { return it }
        val sanitized = sanitizeKickInlineBadgeDataUri(dataUri)
        kickInlineBadgeSanitizedCache[cacheKey] = sanitized
        return sanitized
    }

    private fun sanitizeKickInlineBadgeDataUri(dataUri: String): String {
        val prefix = "data:image/svg+xml;base64,"
        if (!dataUri.startsWith(prefix)) {
            return dataUri
        }
        val encoded = dataUri.removePrefix(prefix)
        val decodedSvg = runCatching {
            String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)
        }.getOrNull() ?: return dataUri
        val sanitizedSvg = decodedSvg
            .replace("clipPath=", "clip-path=")
            .replace("stopColor=", "stop-color=")
            .replace("stopOpacity=", "stop-opacity=")
            .replace("fillOpacity=", "fill-opacity=")
            .replace("strokeOpacity=", "stroke-opacity=")
            .replace("strokeWidth=", "stroke-width=")
            .replace("fillRule=", "fill-rule=")
            .replace("clipRule=", "clip-rule=")
            .replace("colorInterpolationFilters=", "color-interpolation-filters=")
        if (sanitizedSvg == decodedSvg) {
            return dataUri
        }
        val reEncoded = Base64.encodeToString(sanitizedSvg.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        return prefix + reEncoded
    }

    private fun recordKickBadgeSource(source: KickBadgeSource) {
        val updated = synchronized(kickBadgeSourceStats) {
            val next = (kickBadgeSourceStats[source] ?: 0) + 1
            kickBadgeSourceStats[source] = next
            next
        }
        if (isKickBadgeDebugEnabled() && updated % 50 == 0) {
            val snapshot = synchronized(kickBadgeSourceStats) {
                kickBadgeSourceStats.entries.joinToString(",") { "${it.key.name}=${it.value}" }
            }
            Log.d(badgeDebugTag, "badge source counters $snapshot")
        }
    }

    private fun kickBadgeTypeCandidates(type: String, forCache: Boolean = false): List<String> {
        val normalized = try {
            normalizeKickBadgeType(type)
        } catch (_: Exception) {
            type.trim().lowercase(Locale.ROOT).replace('-', '_').replace(' ', '_').trim('_').ifBlank { "unknown" }
        }
        // Scoped aliases resolve through the same canonical key. Storing all of them crowds out other tiers.
        if (forCache && normalized in kickChannelSpecificBadgeTypes) return listOf(normalized)
        return linkedSetOf<String>().apply {
            add(normalized)
            when (normalized) {
                "subscriber" -> {
                    add("sub")
                    add("subscription")
                    add("subscribers")
                }
                "founder" -> {
                    add("founders")
                    add("founding")
                }
                "sub_gifter" -> {
                    add("gifter")
                    add("gift_sub")
                    add("gift_subscriber")
                    add("subscriber_gifter")
                    add("subscription_gifter")
                    add("subgift")
                    add("sub_gift")
                }
                "moderator" -> {
                    add("mod")
                    add("mods")
                    add("channel_moderator")
                    add("chat_moderator")
                }
                "broadcaster" -> {
                    add("host")
                    add("channel_host")
                    add("streamer")
                    add("owner")
                }
                "verified" -> {
                    add("verification")
                    add("verified_user")
                    add("is_verified")
                }
                "vip" -> {
                    add("vips")
                    add("channel_vip")
                }
                "staff" -> {
                    add("admin")
                    add("super_admin")
                    add("kick_staff")
                }
                "og" -> {
                    add("original")
                }
            }
        }.toList()
    }

    internal fun normalizeKickBadgeType(type: String): String {
        normalizedBadgeTypeCache[type]?.let { return it }
        val normalized = try {
            type.trim()
                .lowercase(Locale.ROOT)
                .replace('-', '_')
                .replace(' ', '_')
                .removePrefix("badge_")
                .replace(BADGE_SUFFIX_BADGES_REGEX, "")
                .replace(BADGE_SUFFIX_BADGE_DIGITS_REGEX, "")
                .replace(BADGE_SUFFIX_V_DIGITS_REGEX, "")
                .replace(BADGE_SUFFIX_DIGITS_REGEX, "")
                .trim('_')
        } catch (_: Exception) {
            type.trim().lowercase(Locale.ROOT).replace('-', '_').replace(' ', '_').trim('_')
        }
        // Kick's platform founder badge ("kick_founder22") is a global badge and must
        // not collapse into a channel's founder badge ("founder").
        val resolved = if (normalized.startsWith("kick_founder")) {
            "kick_founder"
        } else {
            when (normalized) {
                "sub", "subscription", "subscribers" -> "subscriber"
                "subgift", "sub_gift", "gift_sub", "gift_subscriber", "subscriber_gifter", "subscription_gifter", "gifter" -> "sub_gifter"
                "mod", "mods", "channel_moderator", "chat_moderator" -> "moderator"
                "host", "channel_host", "streamer", "owner" -> "broadcaster"
                "verification", "verified_user", "is_verified" -> "verified"
                "vips", "channel_vip" -> "vip"
                "kick_staff", "admin", "super_admin" -> "staff"
                "founders", "founding" -> "founder"
                "og", "original" -> "og"
                else -> when {
                    normalized.contains("moderator") -> "moderator"
                    normalized.contains("broadcaster") || normalized.contains("host") || normalized.contains("streamer") -> "broadcaster"
                    normalized.contains("staff") || normalized.contains("admin") -> "staff"
                    normalized.contains("vip") -> "vip"
                    normalized.contains("verified") -> "verified"
                    normalized.contains("founder") -> "founder"
                    normalized.contains("gift") && normalized.contains("sub") -> "sub_gifter"
                    normalized.contains("gifter") -> "sub_gifter"
                    normalized.contains("sub") -> "subscriber"
                    else -> normalized
                }
            }
        }
        normalizedBadgeTypeCache[type] = resolved
        return resolved
    }

    private suspend fun fetchKickBadgeCatalog(slug: String): BadgeCatalog {
        val encodedSlug = urlEncode(slug)
        val chatroomUrl = "https://kick.com/api/v2/channels/$encodedSlug/chatroom"
        val badges = mutableListOf<BadgeArtwork>()
        val requiredTiers = mutableSetOf<String>()
        suspend fun fetch(url: String): Boolean {
            try {
                val body = if (url == chatroomUrl) getChannelChatroomRaw(slug) else getRaw(url)
                val root = json.parseToJsonElement(body)
                if (root is JsonObject) {
                    val error = root["error"]
                    if (error != null && error !is JsonNull && error != JsonPrimitive(false)) return false
                    if (root["success"] == JsonPrimitive(false)) return false
                }
                val before = badges.size
                collectBadgeArtwork(root, badges, requiredTiers)
                val tiers = (root as? JsonObject)?.get("subscriber_badges") as? JsonArray
                if (tiers?.any { it !is JsonObject } == true) return false
                return badges.size > before || tiers != null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isKickBadgeDebugEnabled()) Log.d(badgeDebugTag, "prefetch catalog skip $url: ${e.message}")
                return false
            }
        }
        fun hasRequiredTiers() = requiredTiers.isEmpty() || badges.asSequence().filter { it.type == "subscriber" }
            .map { it.version }.toSet().containsAll(requiredTiers)

        val infoAvailable = fetch("https://kick.com/api/v2/channels/$encodedSlug/info")
        fetch(chatroomUrl)
        var complete = infoAvailable && badges.isNotEmpty() && hasRequiredTiers()
        if (!complete) {
            fetch("https://kick.com/api/v1/$encodedSlug/chatroom")
            val mirrorAvailable = fetch("https://kick.com/api/v1/channels/$encodedSlug")
            complete = (infoAvailable || mirrorAvailable) && hasRequiredTiers()
        }
        // A partially available v1 mirror can fill missing tiers without replacing valid v2 art.
        val artwork = badges.distinctBy { it.type to it.version }
        return BadgeCatalog(artwork, complete)
    }

    private val badgeImageKeys = setOf("badge_image", "image", "icon", "badge")

    private fun collectBadgeArtwork(root: JsonElement, badges: MutableList<BadgeArtwork>, requiredTiers: MutableSet<String>) {
        fun stringValue(obj: JsonObject, keys: List<String>): String? {
            keys.forEach { key ->
                (obj[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let { return it }
            }
            return null
        }

        fun intValue(obj: JsonObject, keys: List<String>): Int? {
            keys.forEach { key ->
                val primitive = obj[key] as? JsonPrimitive ?: return@forEach
                primitive.intOrNull?.let { return it }
                primitive.contentOrNull?.toIntOrNull()?.let { return it }
            }
            return null
        }

        fun walk(element: JsonElement, path: List<String>) {
            when (element) {
                is JsonObject -> {
                    var cachedBadge = false
                    if (path.any { it.contains("badge") } || element.keys.any { it.contains("badge", true) }) {
                        val collection = path.lastOrNull()
                        val type = if (collection == "subscriber_badges") "subscriber" else {
                            stringValue(element, listOf("type", "name", "slug", "badge_type", "text"))
                                ?: inferKickBadgeTypeFromJsonPath(path)
                        }
                        val version = (intValue(element, listOf("count", "months", "level", "tier", "version")) ?: 1).toString()
                        when (collection) {
                            "subscriber_badges" -> requiredTiers.add(version)
                            "badges" -> if (type != null && normalizeKickBadgeType(type) == "subscriber") {
                                requiredTiers.add(version)
                            }
                        }
                        val imageUrl = stringValue(element, listOf("badge_image_url", "badge_url", "image_url", "icon_url", "url", "src"))
                            ?: extractImageUrl(element["badge_image"])
                            ?: extractImageUrl(element["image"])
                            ?: extractImageUrl(element["icon"])
                            ?: extractImageUrl(element["badge"])
                        if (!type.isNullOrBlank() && !imageUrl.isNullOrBlank()) {
                            badgeArtwork(type, version, imageUrl)?.let {
                                badges.add(it)
                                cachedBadge = true
                            }
                        }
                    }
                    element.forEach { (key, value) ->
                        if (value is JsonPrimitive) return@forEach
                        // The nested image has no month count. Parsing it as another badge overwrites tier 1.
                        if (cachedBadge && key in badgeImageKeys) return@forEach
                        walk(value, path + key.lowercase(Locale.ROOT))
                    }
                }
                is JsonArray -> element.forEach { child -> walk(child, path) }
                else -> Unit
            }
        }

        walk(root, emptyList())
    }

    private fun extractImageUrl(element: JsonElement?): String? {
        return when (element) {
            null -> null
            is JsonPrimitive -> element.contentOrNull?.takeIf { it.isNotBlank() }
            is JsonObject -> {
                listOf(
                    "4x", "4", "3x", "3", "2x", "2", "1x", "1",
                    "fullsize", "medium", "small", "large", "thumbnail", "thumb", "original",
                    "src", "url", "image_url", "badge_image_url", "icon", "icon_url"
                ).forEach { key ->
                    val value = (element[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                    if (!value.isNullOrBlank()) {
                        return value
                    }
                }
                listOf("srcset", "responsive").forEach { key ->
                    val value = (element[key] as? JsonPrimitive)?.contentOrNull
                        ?.let(::extractUrlFromImageSet)
                    if (!value.isNullOrBlank()) {
                        return value
                    }
                }
                element.values.forEach { value ->
                    extractImageUrl(value)?.let { return it }
                }
                null
            }
            is JsonArray -> {
                element.forEach { value ->
                    extractImageUrl(value)?.let { return it }
                }
                null
            }
        }
    }

    private fun cacheKickBadgeUrlIfAbsent(key: String, imageUrl: String): Boolean =
        kickBadgeUrls.putIfAbsent(key, imageUrl) == null

    internal fun parseChannelLivestream(root: JsonElement): KickChannelLivestream? {
        val payload = when (root) {
            is JsonObject -> root.objOrNull("data")
                ?: root.firstObjectOrNull("livestream", "stream")
                ?: root
            else -> null
        } ?: return null

        fun JsonObject.readTags(): List<String>? =
            (arrayOrNull("tags") ?: arrayOrNull("custom_tags"))?.mapNotNull {
                (it as? JsonPrimitive)?.takeIf { tag -> tag.isString }?.contentOrNull
                    ?.trim()?.takeIf { tag -> tag.isNotBlank() }
            }?.distinct()

        val categoryObject = payload.firstObjectOrNull("category", "subcategory")
            ?: payload.arrayOrNull("categories")?.firstOrNull()?.asJsonObjectOrNull()
        val category = categoryObject?.let {
            KickCategory(
                id = it.firstLongOrNull("id"),
                name = it.firstPrimitiveOrNull("name", "title"),
                slug = it.firstPrimitiveOrNull("slug"),
                tags = it.readTags(),
            )
        }

        val thumbnail = payload.objOrNull("thumbnail")?.let {
            KickThumbnail(
                src = it.primitiveOrNull("src"),
                url = it.firstPrimitiveOrNull("url", "image_url", "thumbnail_url", "preview_thumbnail_url"),
                srcset = it.primitiveOrNull("srcset"),
                responsive = it.primitiveOrNull("responsive"),
            )
        } ?: payload.firstPrimitiveOrNull("thumbnail_url", "preview_thumbnail_url", "poster", "poster_url")?.let {
            KickThumbnail(url = it)
        }

        return KickChannelLivestream(
            id = payload.firstLongOrNull("id", "livestream_id"),
            createdAt = payload.firstPrimitiveOrNull("created_at", "start_time", "started_at"),
            title = payload.firstPrimitiveOrNull("session_title", "title", "name"),
            viewerCount = payload.intOrNull("viewer_count")
                ?: payload.intOrNull("viewers")
                ?: payload.intOrNull("viewers_count"),
            playbackUrl = payload.firstPrimitiveOrNull("playback_url", "playlist_url", "hls_url"),
            thumbnail = thumbnail,
            category = category,
            tags = payload.readTags(),
            language = payload.firstPrimitiveOrNull("language", "language_code"),
            isMature = payload.firstBooleanOrNull("is_mature"),
            vodId = payload.firstPrimitiveOrNull("vod_id"),
        )
    }

    private fun extractUrlFromImageSet(value: String): String? {
        return value.split(',')
            .asSequence()
            .map { candidate -> candidate.trim().substringBefore(' ').trim() }
            .firstOrNull { candidate -> candidate.isNotBlank() }
    }

    // Chat downloads need to await a fresh catalog. Live views can reuse a recent successful refresh.
    internal suspend fun prefetchKickBadgeCatalog(channel: KickChannelResponse, forceRefresh: Boolean = true) {
        val slug = channel.slug?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val scopes = extractKickChannelScopeIds(channel)
        val key = channel.id?.let { "channel:$it" } ?: "login:${slug.lowercase(Locale.ROOT)}"
        awaitBadgeCacheRestored()

        fun fresh(): Boolean {
            if (forceRefresh) return false
            val now = System.currentTimeMillis()
            return scopes.all { scope ->
                val refreshed = kickBadgeCatalogRefreshAt[scope] ?: return@all false
                now - refreshed in 0L until kickBadgeCacheTtlMs
            }
        }

        // A shared fetch may serve callers with different chatroom or user metadata.
        while (!fresh()) {
            var owner = false
            val catalog = coalesceChannelRequest(inFlightBadgeCatalogs, key) {
                badgeCatalogPermits.withPermit {
                    if (fresh()) return@withPermit null
                    owner = true
                    fetchKickBadgeCatalog(slug).also { applyBadgeCatalog(it, scopes) }
                }
            } ?: continue
            if (!owner) applyBadgeCatalog(catalog, scopes)
            return
        }
    }

    private fun applyBadgeCatalog(catalog: BadgeCatalog, scopes: List<String>) {
        val changed = cacheBadgeArtwork(catalog.badges, scopes)
        if (catalog.complete) {
            val now = System.currentTimeMillis()
            for (scope in scopes) kickBadgeCatalogRefreshAt[scope] = now
        }
        if (changed || catalog.complete) schedulePersistBadgeCache()
    }

    private fun schedulePersistBadgeCache() {
        if (!badgePersistScheduled.compareAndSet(false, true)) return
        badgeCacheScope.launch {
            delay(kickBadgeCachePersistDebounceMs)
            // Clear before writing so mutations arriving during disk I/O schedule one follow-up persist.
            badgePersistScheduled.set(false)
            persistKickBadgeCacheToDisk()
        }
    }

    private fun kickBadgeCacheFile(): File = File(context.cacheDir, "$kickBadgeCacheKey.json")

    private fun canonicalScopedBadgeKey(key: String): String {
        if (!key.startsWith("kick:chat:")) return key
        val prefix = key.substringBeforeLast(':')
        val alias = prefix.substringAfterLast(':')
        val type = scopedBadgeAliases[alias] ?: return key
        return if (alias == type) key else "${prefix.substringBeforeLast(':')}:$type:${key.substringAfterLast(':')}"
    }

    internal fun extractBadgeScopeLookupKeys(key: String): Pair<String, String>? {
        if (!key.startsWith("kick:chat:")) return null
        val rest = key.removePrefix("kick:chat:")
        val firstColon = rest.indexOf(':')
        if (firstColon <= 0) return null
        val prefix = rest.substring(0, firstColon)
        return when (prefix) {
            "channel", "chatroom", "login", "user" -> {
                val remainder = rest.substring(firstColon + 1)
                val id = remainder.substringBefore(':').takeIf { it.isNotBlank() } ?: return null
                "$prefix:$id" to id
            }
            else -> prefix to prefix
        }
    }

    private fun resolveBadgeEntryRecency(
        key: String,
        snapshotRefresh: Map<String, Long>,
        snapshotScopeLastUsed: Map<String, Long>,
    ): Long {
        val (scopedKey) = extractBadgeScopeLookupKeys(key) ?: return 0L
        return maxOf(snapshotScopeLastUsed[scopedKey] ?: 0L, snapshotRefresh[scopedKey] ?: 0L)
    }

    private fun selectBoundedBadgeUrls(
        snapshotUrls: Map<String, String>,
        snapshotRefresh: Map<String, Long>,
        snapshotScopeLastUsed: Map<String, Long>,
        limit: Int,
    ): Map<String, String> {
        if (snapshotUrls.size <= limit) return snapshotUrls
        val result = LinkedHashMap<String, String>(limit)
        // Always retain global/canonical badge URLs first, then keep the most recently used channels.
        snapshotUrls.forEach { (key, value) ->
            if (!key.startsWith("kick:chat:")) {
                result[key] = value
            }
        }
        val remainingSlots = (limit - result.size).coerceAtLeast(0)
        if (remainingSlots > 0) {
            snapshotUrls.entries
                .asSequence()
                .filter { it.key.startsWith("kick:chat:") }
                .map { it to resolveBadgeEntryRecency(it.key, snapshotRefresh, snapshotScopeLastUsed) }
                .sortedByDescending { it.second }
                .take(remainingSlots)
                .forEach { (entry, _) -> result[entry.key] = entry.value }
        }
        return result
    }

    internal fun persistKickBadgeCacheToDisk(): Boolean = synchronized(badgeCacheDiskLock) {
        val rawRefresh = kickBadgeCatalogRefreshAt.toMap()
        val snapshotScopeLastUsed = kickBadgeScopeLastUsed.toMap()
        val snapshotUrls = kickBadgeUrls.toMap()
        val boundedUrls = selectBoundedBadgeUrls(snapshotUrls, rawRefresh, snapshotScopeLastUsed, maxPersistedBadgeUrls)
        // URLs can be shared by unrelated channels. Only invalidate the scope whose entry was lost.
        val evictedRefreshKeys = HashSet<String>()
        if (boundedUrls.size < snapshotUrls.size) {
            for (key in snapshotUrls.keys) {
                if (key !in boundedUrls) {
                    extractBadgeScopeLookupKeys(key)?.first?.let(evictedRefreshKeys::add)
                }
            }
        }
        val snapshotRefresh = if (evictedRefreshKeys.isEmpty() && rawRefresh.size <= maxPersistedBadgeRefreshGates) {
            rawRefresh
        } else {
            rawRefresh.entries.asSequence()
                .filter { it.key !in evictedRefreshKeys }
                .sortedByDescending { it.value }
                .take(maxPersistedBadgeRefreshGates)
                .associate { it.key to it.value }
        }
        // Safely evict only keys present in the snapshot so concurrent insertions are never dropped.
        if (snapshotUrls.size > maxPersistedBadgeUrls * 2) {
            val retainedKeys = boundedUrls.keys
            for (key in snapshotUrls.keys) {
                if (key !in retainedKeys) {
                    kickBadgeUrls.remove(key, snapshotUrls.getValue(key))
                }
            }
        }
        if (evictedRefreshKeys.isNotEmpty() || rawRefresh.size > maxPersistedBadgeRefreshGates * 2) {
            val retainedGates = snapshotRefresh.keys
            for (key in rawRefresh.keys) {
                if (key !in retainedGates) {
                    kickBadgeCatalogRefreshAt.remove(key, rawRefresh.getValue(key))
                }
            }
        }
        if (snapshotScopeLastUsed.size > maxPersistedBadgeRefreshGates * 4) {
            val retainedScopes = snapshotScopeLastUsed.entries
                .sortedByDescending { it.value }
                .take(maxPersistedBadgeRefreshGates * 2)
                .mapTo(HashSet()) { it.key }
            for (key in snapshotScopeLastUsed.keys) {
                if (key !in retainedScopes) {
                    kickBadgeScopeLastUsed.remove(key)
                }
            }
        }
        val payload = buildJsonObject {
            put("entries", buildJsonObject {
                boundedUrls.forEach { (key, value) ->
                    put(key, JsonPrimitive(value))
                }
            })
            put("refreshed", buildJsonObject {
                snapshotRefresh.forEach { (key, value) ->
                    put(key, JsonPrimitive(value))
                }
            })
        }.toString()
        val target = kickBadgeCacheFile()
        val temp = File(target.parentFile, "${target.name}.tmp")
        runCatching {
            target.parentFile?.mkdirs()
            temp.writeText(payload)
            try {
                java.nio.file.Files.move(
                    temp.toPath(),
                    target.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                java.nio.file.Files.move(
                    temp.toPath(),
                    target.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            }
        }.onFailure {
            val _ = runCatching { temp.delete() }
            if (isKickBadgeDebugEnabled()) {
                Log.w(badgeDebugTag, "persist badge cache failed: ${it.message}")
            }
        }.isSuccess
    }

    internal fun restoreKickBadgeCacheFromDisk() {
        badgeCacheRestoreStarted.set(true)
        synchronized(badgeCacheDiskLock) {
            val legacyRaw = context.prefs().getString(kickBadgeCacheKey, null)
            val raw = legacyRaw ?: runCatching {
                kickBadgeCacheFile().takeIf { it.isFile }?.readText()
            }.getOrNull() ?: return@synchronized
            runCatching {
                JSONObject(raw)
            }.onSuccess { root ->
                val entries = root.optJSONObject("entries")
                fun storedUrl(obj: JSONObject, k: String): String? {
                    if (obj.isNull(k)) return null
                    return obj.optString(k, "").takeIf { it.isNotBlank() && !isFallbackBadgeUrl(it) }
                }
                if (entries != null) {
                    entries.keys().forEach { key ->
                        if (isStaleChannelFounderBadgeKey(key)) return@forEach
                        val url = storedUrl(entries, key) ?: return@forEach
                        val canonical = canonicalScopedBadgeKey(key)
                        val canonicalUrl = storedUrl(entries, canonical)
                        if (canonical == key || (canonicalUrl != null && canonicalUrl != url)) {
                            kickBadgeUrls.putIfAbsent(key, url)
                        } else {
                            val existing = kickBadgeUrls.putIfAbsent(canonical, url)
                            if (existing != null && existing != url) kickBadgeUrls.putIfAbsent(key, url)
                        }
                    }
                }
                val refreshed = root.optJSONObject("refreshed")
                if (refreshed != null) {
                    refreshed.keys().forEach { key ->
                        if (key == "app_open_web" || key.startsWith("web:")) return@forEach
                        val rawVal = refreshed.opt(key)
                        val ts = when (rawVal) {
                            is Number -> rawVal.toLong()
                            is String -> rawVal.toLongOrNull()
                            else -> null
                        } ?: return@forEach
                        if (ts > 0L) {
                            // Old gates covered only the channel ID or slug, never an unrelated room or user.
                            val scope = when {
                                ':' in key -> key
                                key.toLongOrNull() != null -> "channel:$key"
                                else -> "login:$key"
                            }
                            kickBadgeCatalogRefreshAt[scope] = ts
                        }
                    }
                }
                if (legacyRaw != null && persistKickBadgeCacheToDisk()) {
                    // Only remove legacy SharedPreferences entry once the cache file write is confirmed.
                    context.prefs().edit().remove(kickBadgeCacheKey).apply()
                }
            }.onFailure {
                if (legacyRaw != null) {
                    context.prefs().edit().remove(kickBadgeCacheKey).apply()
                }
                if (isKickBadgeDebugEnabled()) {
                    Log.w(badgeDebugTag, "restore badge cache failed: ${it.message}")
                }
            }
        }
        badgeCacheRestoreBarrier.complete(Unit)
    }

    private suspend inline fun <reified T> get(url: String, isKickWeb: Boolean = false): T = withContext(Dispatchers.IO) {
        okHttpClient.newCall(
            createRequestBuilder(url, isKickWeb).build()
        ).useCancellable { response ->
            if (!response.isSuccessful) {
                throw IOException("Kick request failed (${response.code}) for $url")
            }
            val body = response.body.boundedString()
            json.decodeFromString<T>(body)
        }
    }

    private suspend fun getRaw(
        url: String,
        isKickWeb: Boolean = false,
        watchRequest: Boolean = false,
        session: KickWebSession? = null,
    ): String = withContext(Dispatchers.IO) {
        val activeSession = if (isKickWeb) session ?: kickWebSession() else null
        val request = createRequestBuilder(url, isKickWeb, activeSession).build()
        if (watchRequest && !isWatchTrackingEnabled()) return@withContext ""
        okHttpClient.newCall(request).useCancellable { response ->
            if (!response.isSuccessful) {
                throw IOException("Kick request failed (${response.code}) for $url")
            }
            // Kick issues XSRF-TOKEN / auth cookies via Set-Cookie on web responses. Our OkHttp
            // client has its own cookie handling and does NOT write back into the WebView's
            // CookieManager, so without this the XSRF-TOKEN cookie never lands in the jar —
            // and session-gated endpoints (e.g. /points, /me) reject the request (401). Harvest
            // and persist them so the next kick.com web call carries the full session.
            if (isKickWeb && activeSession != null && activeSession.sameAuthSession(kickWebSession())) {
                persistWebResponseCookies(response.headers("Set-Cookie"))
            }
            response.body.boundedString()
        }
    }

    internal fun resolveKickWebSessionBearer(cookies: String?, oauthBearer: String?): String? {
        val raw = cookies?.let { AuthStateHelper.extractKickSessionToken(it) }?.let { "Bearer $it" }
            ?: oauthBearer?.takeIf { it.isNotBlank() }
            ?: cookies?.let { extractKickWebAuthToken(it) }?.let { "Bearer $it" }
        return raw?.trim()?.takeIf { it.isNotEmpty() }?.let {
            if (it.startsWith("Bearer ", ignoreCase = true)) it else "Bearer $it"
        }
    }

    internal suspend fun executeKickWebSessionRequest(
        url: String,
        body: String? = null,
        post: Boolean = body != null,
        extraHeaders: Map<String, String> = emptyMap(),
        method: String = if (post) "POST" else "GET",
        requireAuth: Boolean = true,
        watchRequest: Boolean = false,
        session: KickWebSession? = null,
    ): String {
        val activeSession = session ?: kickWebSession()
        val bearer = activeSession.bearer
        val explicitAuth = extraHeaders.keys.any { it.equals("Authorization", ignoreCase = true) }
        if (requireAuth && !explicitAuth && bearer == null) {
            throw IOException("Kick login is required.")
        }
        val engine = try {
            cronetEngine?.get()
        } catch (t: Throwable) {
            DiagnosticLogger.w(tag, "Failed to resolve CronetEngine, falling back to OkHttp", t)
            null
        } ?: return executeKickWebSessionRequestWithOkHttp(url, body, post, extraHeaders, method, watchRequest, activeSession)
        if (watchRequest && !isWatchTrackingEnabled()) return ""
        return executeKickWebSessionRequestWithCronet(
            engine = engine,
            url = url,
            body = body,
            post = post,
            extraHeaders = extraHeaders,
            method = method,
            watchRequest = watchRequest,
            explicitAuth = explicitAuth,
            session = activeSession,
        )
    }

    private suspend fun executeKickWebSessionRequestWithCronet(
        engine: CronetEngine,
        url: String,
        body: String?,
        post: Boolean,
        extraHeaders: Map<String, String>,
        method: String,
        watchRequest: Boolean,
        explicitAuth: Boolean,
        session: KickWebSession,
    ): String {
        val (cookies, bearer) = session
        DiagnosticLogger.i(tag, "executeKickWebSessionRequest [Cronet] $method $url")
        val response = try {
            withTimeout(15_000L) {
                suspendCancellableCoroutine<Pair<org.chromium.net.UrlResponseInfo, ByteArray>> { continuation ->
                    val builder = engine.newUrlRequestBuilder(
                        url,
                        getByteArrayCronetCallback(continuation),
                        cronetExecutor,
                    )
                        .addHeader("User-Agent", kickWebUserAgent)
                        .addHeader("Accept", "application/json, text/plain, */*")
                        .addHeader("Origin", "https://kick.com")
                        .addHeader("Referer", buildKickWebReferer(url))
                        .addHeader("x-app-platform", "web")
                    if (!explicitAuth && bearer != null) {
                        builder.addHeader("Authorization", bearer)
                    }
                    extraHeaders.forEach { (name, value) -> builder.addHeader(name, value) }
                    if (cookies != null) {
                        builder.addHeader("Cookie", cookies)
                        extractKickXsrfToken(cookies)?.let { builder.addHeader("X-XSRF-TOKEN", it) }
                    }
                    if (method != "GET") {
                        builder.setHttpMethod(method)
                        if (post || body != null || method == "POST") {
                            builder
                                .addHeader("Content-Type", "application/json")
                                .setUploadDataProvider(UploadDataProviders.create(body.orEmpty().toByteArray()), cronetExecutor)
                        }
                    }
                    val request = builder.build()
                    continuation.invokeOnCancellation { request.cancel() }
                    request.start()
                }
            }
        } catch (e: TimeoutCancellationException) {
            // withTimeout's own timeout surfaces as TimeoutCancellationException, which is a
            // stalled Cronet request rather than a caller cancellation: fall back to OkHttp
            // instead of rethrowing it as if the download had been cancelled.
            Log.w(tag, "Cronet web session request timed out for $url, falling back to OkHttp: ${e.message}")
            return executeKickWebSessionRequestWithOkHttp(url, body, post, extraHeaders, method, watchRequest, session)
        } catch (e: CancellationException) {
            // A real caller cancellation must propagate untouched so the scope stays cancelled.
            throw e
        } catch (e: Exception) {
            Log.w(tag, "Cronet web session request failed for $url, falling back to OkHttp: ${e.message}")
            return executeKickWebSessionRequestWithOkHttp(url, body, post, extraHeaders, method, watchRequest, session)
        }
        val statusCode = response.first.httpStatusCode
        val raw = String(response.second, Charsets.UTF_8)
        DiagnosticLogger.i(tag, "executeKickWebSessionRequest [Cronet] $method $url status=$statusCode")
        if (statusCode in 200..299) return raw
        if (statusCode in 400..499) {
            // A 4xx is the server's final answer for these credentials and headers —
            // OkHttp would send the same request and get the same error, so throw
            // instead of doubling every client failure (e.g. 401s) across transports.
            throw KickWebResponseException(statusCode, raw, "Kick request failed ($statusCode) for $url")
        }
        Log.w(tag, "Cronet web session request failed for $url ($statusCode), falling back to OkHttp")
        return executeKickWebSessionRequestWithOkHttp(url, body, post, extraHeaders, method, watchRequest, session)
    }

    private suspend fun executeKickWebSessionRequestWithOkHttp(
        url: String,
        body: String?,
        post: Boolean,
        extraHeaders: Map<String, String> = emptyMap(),
        method: String = if (post) "POST" else "GET",
        watchRequest: Boolean,
        session: KickWebSession,
    ): String {
        DiagnosticLogger.i(tag, "executeKickWebSessionRequestWithOkHttp $method $url")
        return withContext(Dispatchers.IO) {
            val builder = createRequestBuilder(url, isKickWeb = true, session = session)
            extraHeaders.forEach { (name, value) -> builder.header(name, value) }
            when {
                method != "GET" && (post || body != null || method == "POST") -> {
                    builder.header("Content-Type", "application/json")
                        .method(method, body.orEmpty().toRequestBody("application/json".toMediaTypeOrNull()))
                }
                method != "GET" -> builder.method(method, null)
            }
            if (watchRequest && !isWatchTrackingEnabled()) return@withContext ""
            okHttpClient.newCall(builder.build()).useCancellable { response ->
                DiagnosticLogger.i(tag, "executeKickWebSessionRequestWithOkHttp $method $url status=${response.code}")
                val bodyString = response.body.boundedString()
                if (!response.isSuccessful) {
                    throw KickWebResponseException(response.code, bodyString, "Kick request failed (${response.code}) for $url")
                }
                bodyString
            }
        }
    }

    private fun persistWebResponseCookies(setCookies: List<String>) {
        if (setCookies.isEmpty()) return
        val cookieManager = websiteCookieManager() ?: return
        setCookies.forEach { raw ->
            val entry = raw
                .substringBefore(';')
                .trim()
                .takeIf { it.contains('=') && it.isNotBlank() }
                ?: return@forEach
            val name = entry.substringBefore('=').trim()
            if (name.isBlank() || name.equals("path", true)) return@forEach
            try {
                cookieManager.setCookie("https://kick.com", raw)
            } catch (_: Exception) {
                // best-effort; a failed write here should never break the response
            }
        }
        com.xtrakick.app.KickApp.invalidateKickImageHeaderCacheIfInitialized()
    }

    private suspend fun requireKickAccessToken(networkLibrary: String?): String {
        val headers = getKickPublicApiHeadersWithRefresh(networkLibrary)
        return headers[AppConstants.HEADER_TOKEN]
            ?.removePrefix("Bearer ")
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: throw IOException("Kick login is required.")
    }

    private fun createRequestBuilder(
        url: String,
        isKickWeb: Boolean = false,
        session: KickWebSession? = null,
    ): Request.Builder {
        return Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Android) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/145.0.0.0 Mobile Safari/537.36")
            .header("Accept", "application/json")
            .apply {
                if (isKickWeb) {
                    header("User-Agent", kickWebUserAgent)
                    header("sec-ch-ua", "\"Chromium\";v=\"$kickWebChromiumMajor\", \"Not=A?Brand\";v=\"24\", \"Google Chrome\";v=\"$kickWebChromiumMajor\"")
                    header("sec-ch-ua-mobile", "?1")
                    header("sec-ch-ua-platform", "\"Android\"")
                    header("Origin", "https://kick.com")
                    header("Referer", buildKickWebReferer(url))
                    header("Accept", "application/json, text/plain, */*")
                    header("x-app-platform", "web")
                    val (cookies, bearer) = session ?: kickWebSession()
                    if (cookies != null) {
                        header("Cookie", cookies)
                        extractKickXsrfToken(cookies)?.let { xsrfToken ->
                            header("X-XSRF-TOKEN", xsrfToken)
                        }
                    }
                    bearer?.let { header("Authorization", it) }
                }
            }
    }

    private fun getKickCookieHeader(): String? {
        val cookieManager = websiteCookieManager() ?: return null
        val headers = sequenceOf("https://kick.com", "https://web.kick.com")
            .mapNotNull { url -> runCatching { cookieManager.getCookie(url) }.getOrNull()?.takeIf { it.isNotBlank() } }
            .toList()
        return AuthStateHelper.selectKickWebsiteCookieHeader(*headers.toTypedArray())
    }

    internal fun cancelBackgroundScopesForTests() {
        badgeCacheScope.cancel()
        livestreamPrefetchScope.cancel()
        stageAssetPrefetchScope.cancel()
    }

    private fun websiteCookieManager(): CookieManager? = try {
        CookieManager.getInstance()
    } catch (_: AndroidRuntimeException) {
        // Android throws this when no usable WebView provider is installed.
        null
    }

    private fun hasKickWebsiteSessionCookie(): Boolean {
        return hasUsableKickWebsiteSession()
    }

    private fun extractKickXsrfToken(cookieHeader: String): String? {
        return cookieHeader
            .split(';')
            .asSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("XSRF-TOKEN=", ignoreCase = true) }
            ?.substringAfter('=')
            ?.takeIf { it.isNotBlank() }
            ?.let { token ->
                runCatching { URLDecoder.decode(token, Charsets.UTF_8.name()) }.getOrDefault(token)
            }
    }

    private fun extractKickWebAuthToken(cookieHeader: String): String? {
        val rawCookieValue = cookieHeader
            .split(';')
            .asSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("auth-token=", ignoreCase = true) }
            ?.substringAfter('=')
            ?.takeIf { it.isNotBlank() }
            ?: AuthStateHelper.extractKickSessionToken(cookieHeader)
            ?: return null
        val decoded = runCatching { URLDecoder.decode(rawCookieValue, Charsets.UTF_8.name()) }.getOrDefault(rawCookieValue)
        return decoded.takeIf { it.isNotBlank() }
    }

    private val KICK_CHANNEL_API_REFERER_REGEX = Regex("""https://kick\.com/api/v\d+/channels/([^/?]+)/""")
    private val ROOM_STATE_KEY_NORMALIZE_REGEX = Regex("[^a-z0-9]")
    private val WHITESPACE_COLLAPSE_REGEX = Regex("\\s+")

    private fun buildKickWebReferer(url: String): String {
        val channelSlug = KICK_CHANNEL_API_REFERER_REGEX
            .find(url)
            ?.groupValues
            ?.getOrNull(1)
            ?.takeIf { it.isNotBlank() }
        return when {
            url.contains("/followed-page") -> "https://kick.com/following/channels"
            !channelSlug.isNullOrBlank() -> "https://kick.com/$channelSlug"
            else -> "https://kick.com/"
        }
    }

    private fun generateKickTransactionId(): String {
        val alphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
        val timestamp = System.currentTimeMillis()
        val chars = CharArray(26)
        var value = timestamp
        for (index in 9 downTo 0) {
            chars[index] = alphabet[(value % 32L).toInt()]
            value /= 32L
        }
        for (index in 10 until 26) {
            chars[index] = alphabet[kickUlidRandom.nextInt(32)]
        }
        return String(chars)
    }

    internal fun normalizeDate(input: String?): String? {
        if (input.isNullOrBlank()) return null
        return when {
            input.contains('T') -> if (input.endsWith("Z") || input.contains("+")) input else "${input}Z"
            else -> input.replace(' ', 'T') + "Z"
        }
    }

    private fun urlEncode(value: String): String {
        return URLEncoder.encode(value, Charsets.UTF_8.name())
    }

    private fun JsonElement?.asJsonObjectOrNull(): JsonObject? {
        return when (this) {
            is JsonObject -> this
            is JsonPrimitive -> contentOrNull
                ?.takeIf { it.isNotBlank() }
                ?.let { raw ->
                    runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
                }
            else -> null
        }
    }

    private fun RoomState.toDebugString(): String {
        return "emote=${emote ?: "null"},followers=${followers ?: "null"},unique=${unique ?: "null"},slow=${slow ?: "null"},subs=${subs ?: "null"}"
    }

    private fun Map<String, JsonPrimitive>.toDebugString(): String {
        return entries.joinToString(separator = ",") { (key, value) ->
            "$key=${value.contentOrNull ?: value.toString()}"
        }
    }

    private fun MutableMap<String, JsonPrimitive>.putIfPrimitiveAbsent(canonical: String, value: JsonElement?) {
        if (canonical in this || value !is JsonPrimitive) return
        this[canonical] = value
    }

    private fun parseKickRoomState(root: JsonElement?): RoomState? {
        if (root == null) return null

        val values = linkedMapOf<String, JsonPrimitive>()
        val toggleModeKeys = setOf(
            "emote_mode",
            "follower_mode",
            "slow_mode",
            "subscriber_mode",
            "unique_chat_mode",
        )
        val targetKeys = mapOf(
            "emote_mode" to "emote_mode",
            "emotemode" to "emote_mode",
            "emotes_mode" to "emote_mode",
            "emotesmode" to "emote_mode",
            "emoteonly" to "emote_mode",
            "follower_mode" to "follower_mode",
            "followermode" to "follower_mode",
            "followers_mode" to "follower_mode",
            "followersmode" to "follower_mode",
            "follower_mode_duration_minutes" to "follower_mode_duration_minutes",
            "followermodedurationminutes" to "follower_mode_duration_minutes",
            "followers_only_min_duration" to "follower_mode_duration_minutes",
            "following_min_duration" to "follower_mode_duration_minutes",
            "followingminduration" to "follower_mode_duration_minutes",
            "min_duration" to "follower_mode_duration_minutes",
            "minduration" to "follower_mode_duration_minutes",
            "slow_mode" to "slow_mode",
            "slowmode" to "slow_mode",
            "slow_mode_wait_time_seconds" to "slow_mode_wait_time_seconds",
            "slowmodewaittimeseconds" to "slow_mode_wait_time_seconds",
            "slow_mode_wait_time" to "slow_mode_wait_time_seconds",
            "message_interval" to "slow_mode_wait_time_seconds",
            "messageinterval" to "slow_mode_wait_time_seconds",
            "subscriber_mode" to "subscriber_mode",
            "subscribermode" to "subscriber_mode",
            "subscribers_mode" to "subscriber_mode",
            "subscribersmode" to "subscriber_mode",
            "subs_only" to "subscriber_mode",
            "submode" to "subscriber_mode",
            "unique_chat_mode" to "unique_chat_mode",
            "uniquechatmode" to "unique_chat_mode",
            "r9k" to "unique_chat_mode",
            "emote-only" to "emote_mode",
            "followers-only" to "follower_mode",
            "subs-only" to "subscriber_mode",
        )

        fun normalize(key: String): String {
            return key.lowercase(Locale.ROOT).replace(ROOM_STATE_KEY_NORMALIZE_REGEX, "")
        }

        fun captureCanonicalValue(canonical: String, value: JsonElement) {
            when (value) {
                is JsonPrimitive -> values.putIfPrimitiveAbsent(canonical, value)
                is JsonObject -> {
                    if (canonical in toggleModeKeys) {
                        values.putIfPrimitiveAbsent(canonical, value["enabled"])
                    }
                    when (canonical) {
                        "follower_mode", "follower_mode_duration_minutes" -> {
                            values.putIfPrimitiveAbsent(
                                "follower_mode_duration_minutes",
                                value["min_duration"] ?: value["duration"]
                            )
                        }
                        "slow_mode", "slow_mode_wait_time_seconds" -> {
                            values.putIfPrimitiveAbsent(
                                "slow_mode_wait_time_seconds",
                                value["message_interval"] ?: value["wait_time"] ?: value["duration_seconds"]
                            )
                        }
                    }
                }
                else -> Unit
            }
        }

        fun walk(element: JsonElement) {
            when (element) {
                is JsonObject -> {
                    element.forEach { (key, value) ->
                        val normalized = normalize(key)
                        val canonical = targetKeys[normalized]
                        if (canonical != null && canonical !in values) {
                            captureCanonicalValue(canonical, value)
                        }
                        if (value is JsonObject || value is JsonArray) {
                            walk(value)
                        }
                    }
                }
                is JsonArray -> element.forEach(::walk)
                else -> Unit
            }
        }

        fun JsonPrimitive.asBooleanOrNull(): Boolean? {
            return when (contentOrNull?.trim()?.lowercase(Locale.ROOT)) {
                "1", "true", "on", "enabled" -> true
                "0", "false", "off", "disabled" -> false
                else -> null
            }
        }

        fun JsonPrimitive.asIntOrNull(): Int? {
            return intOrNull ?: contentOrNull?.trim()?.toIntOrNull()
        }

        walk(root)
        if (values.isEmpty()) return null
        if (isKickFeatureDebugEnabled()) {
            Log.d(featureDebugTag, "roomState matchedFields=${values.toDebugString()}")
        }

        val emoteEnabled = values["emote_mode"]?.asBooleanOrNull()
        val followerEnabled = values["follower_mode"]?.asBooleanOrNull()
        val followerDuration = values["follower_mode_duration_minutes"]?.asIntOrNull()
        val slowEnabled = values["slow_mode"]?.asBooleanOrNull()
        val slowDuration = values["slow_mode_wait_time_seconds"]?.asIntOrNull()
        val subscriberEnabled = values["subscriber_mode"]?.asBooleanOrNull()
        val uniqueEnabled = values["unique_chat_mode"]?.asBooleanOrNull()
        if (isKickFeatureDebugEnabled() && slowEnabled == true && slowDuration == null) {
            Log.d(
                featureDebugTag,
                "roomState slowModeMissingDuration keys=${findInterestingKeyPaths(root, setOf("slow", "wait", "interval", "rate", "message")).take(16)} snippets=${extractInterestingKeySnippets(root, setOf("slow", "wait", "interval", "rate", "message"))}"
            )
        }

        return RoomState(
            emote = when (emoteEnabled) {
                true -> "1"
                false -> "0"
                null -> null
            },
            followers = when (followerEnabled) {
                true -> (followerDuration ?: 0).toString()
                false -> "-1"
                null -> null
            },
            unique = when (uniqueEnabled) {
                true -> "1"
                false -> "0"
                null -> null
            },
            slow = when {
                slowEnabled == true -> (slowDuration ?: 0).toString()
                slowEnabled == false -> "0"
                else -> null
            },
            subs = when (subscriberEnabled) {
                true -> "1"
                false -> "0"
                null -> null
            }
        )
    }

    private fun summarizeTopLevelKeys(root: JsonElement?): String {
        val obj = root as? JsonObject ?: return "n/a"
        return obj.keys.take(12).joinToString(",")
    }

    private fun findBalanceKeyPaths(root: JsonElement?): List<String> {
        return findInterestingKeyPaths(
            root,
            setOf("balance", "points", "currency", "wallet")
        )
    }

    private fun extractKeySnippet(root: JsonElement?, targetKey: String): String {
        val normalized = targetKey.lowercase(Locale.ROOT)

        fun find(element: JsonElement?): JsonElement? {
            return when (element) {
                is JsonObject -> {
                    element.entries.firstOrNull { it.key.lowercase(Locale.ROOT) == normalized }?.value
                        ?: element.values.firstNotNullOfOrNull(::find)
                }
                is JsonArray -> element.firstNotNullOfOrNull(::find)
                else -> null
            }
        }

        return find(root)
            ?.toString()
            ?.replace(WHITESPACE_COLLAPSE_REGEX, " ")
            ?.trim()
            ?.take(220)
            ?: "null"
    }

    private fun extractRewardsSample(root: JsonElement?): String {
        val sample = when (root) {
            is JsonObject -> {
                when (val data = root["data"]) {
                    is JsonArray -> data.firstOrNull()?.toString()
                    is JsonObject -> data.toString()
                    else -> null
                } ?: root.entries.firstOrNull { !it.key.equals("message", true) }?.value?.toString()
            }
            is JsonArray -> root.firstOrNull()?.toString()
            else -> null
        }
        return sample
            ?.replace(WHITESPACE_COLLAPSE_REGEX, " ")
            ?.trim()
            ?.take(220)
            ?: "null"
    }

    private fun extractInterestingKeySnippets(root: JsonElement?, fragments: Set<String>): String {
        if (root == null) return "null"
        val snippets = linkedMapOf<String, String>()

        fun walk(element: JsonElement, path: List<String>) {
            when (element) {
                is JsonObject -> {
                    element.forEach { (key, value) ->
                        val lower = key.lowercase(Locale.ROOT)
                        val nextPath = path + key
                        if (fragments.any { lower.contains(it) } && snippets.size < 12) {
                            snippets[nextPath.joinToString(".")] = value.toString()
                                .replace(WHITESPACE_COLLAPSE_REGEX, " ")
                                .trim()
                                .take(120)
                        }
                        if (snippets.size < 12) {
                            walk(value, nextPath)
                        }
                    }
                }
                is JsonArray -> {
                    element.forEachIndexed { index, child ->
                        if (snippets.size < 12) {
                            walk(child, path + "[$index]")
                        }
                    }
                }
                else -> Unit
            }
        }

        walk(root, emptyList())
        return snippets.entries.joinToString(separator = ",") { (path, value) -> "$path=$value" }
            .ifBlank { "null" }
    }

    private fun String.compactDebugSnippet(limit: Int = 260): String {
        return replace(WHITESPACE_COLLAPSE_REGEX, " ")
            .trim()
            .take(limit)
    }

    private fun JsonElement?.asLongOrNull(): Long? {
        val primitive = this as? JsonPrimitive ?: return null
        return primitive.longOrNull ?: primitive.contentOrNull?.toLongOrNull()
    }

    private fun findPrimitiveRecursive(root: JsonElement?, targetKeys: Set<String>): String? {
        val normalizedKeys = targetKeys.map { it.lowercase(Locale.ROOT) }.toSet()
        fun search(element: JsonElement?): String? {
            return when (element) {
                is JsonObject -> {
                    element.entries.firstNotNullOfOrNull { (key, value) ->
                        val normalizedKey = key.lowercase(Locale.ROOT)
                        when {
                            normalizedKey in normalizedKeys -> (value as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                            else -> search(value)
                        }
                    }
                }
                is JsonArray -> element.firstNotNullOfOrNull(::search)
                else -> null
            }
        }
        return search(root)
    }

    private fun findLongRecursive(root: JsonElement?, targetKeys: Set<String>): Long? {
        val normalizedKeys = targetKeys.map { it.lowercase(Locale.ROOT) }.toSet()
        fun search(element: JsonElement?): Long? {
            return when (element) {
                is JsonObject -> {
                    element.entries.firstNotNullOfOrNull { (key, value) ->
                        val normalizedKey = key.lowercase(Locale.ROOT)
                        when {
                            normalizedKey in normalizedKeys -> value.asLongOrNull()
                            else -> search(value)
                        }
                    }
                }
                is JsonArray -> element.firstNotNullOfOrNull(::search)
                else -> null
            }
        }
        return search(root)
    }

    private fun findBooleanRecursive(root: JsonElement?, targetKeys: Set<String>): Boolean? {
        val normalizedKeys = targetKeys.map { it.lowercase(Locale.ROOT) }.toSet()
        fun search(element: JsonElement?): Boolean? {
            return when (element) {
                is JsonObject -> {
                    element.entries.firstNotNullOfOrNull { (key, value) ->
                        val normalizedKey = key.lowercase(Locale.ROOT)
                        when {
                            normalizedKey in normalizedKeys -> value.asBooleanOrNull()
                                ?: (value as? JsonObject)?.let { nested ->
                                    nested["active"].asBooleanOrNull()
                                        ?: nested["enabled"].asBooleanOrNull()
                                        ?: nested["subscribed"].asBooleanOrNull()
                                }
                            else -> search(value)
                        }
                    }
                }
                is JsonArray -> element.firstNotNullOfOrNull(::search)
                else -> null
            }
        }
        return search(root)
    }

    private fun extractVideoArrays(root: JsonElement): List<JsonArray> {
        return when (root) {
            is JsonArray -> listOf(root)
            is JsonObject -> buildList {
                root.arrayOrNull("previous_livestreams")?.let(::add)
                root.arrayOrNull("past_livestreams")?.let(::add)
                root.arrayOrNull("livestreams")?.let(::add)
                root.arrayOrNull("videos")?.let(::add)
                root.arrayOrNull("vods")?.let(::add)
                root.arrayOrNull("replays")?.let(::add)
                root.objOrNull("data")?.arrayOrNull("videos")?.let(::add)
                root.objOrNull("data")?.arrayOrNull("vods")?.let(::add)
                root.objOrNull("data")?.arrayOrNull("livestreams")?.let(::add)
                root.objOrNull("status")?.arrayOrNull("videos")?.let(::add)
            }
            else -> emptyList()
        }
    }

    private fun extractClipArrays(root: JsonElement): List<JsonArray> {
        return when (root) {
            is JsonArray -> listOf(root)
            is JsonObject -> buildList {
                root.arrayOrNull("clips")?.let(::add)
                root.arrayOrNull("data")?.let(::add)
                root.arrayOrNull("items")?.let(::add)
                root.objOrNull("data")?.arrayOrNull("clips")?.let(::add)
                root.objOrNull("status")?.arrayOrNull("clips")?.let(::add)
            }
            else -> emptyList()
        }
    }

    private fun encodeQuery(query: Map<String, String>): String {
        val url = "https://kick.com/".toHttpUrlOrNull() ?: return ""
        val builder = url.newBuilder()
        query.forEach { (key, value) ->
            builder.addQueryParameter(key, value)
        }
        return builder.build().query?.let { "?$it" } ?: ""
    }
}

open class KickWebResponseException(
    val statusCode: Int,
    val responseBody: String?,
    message: String = "Kick request failed ($statusCode)",
) : IOException(message)


internal suspend fun <T> coalesceChannelRequest(
    requests: MutableMap<String, CompletableDeferred<T>>,
    key: String,
    fetch: suspend () -> T,
): T {
    while (true) {
        val own = CompletableDeferred<T>()
        val pending = synchronized(requests) { requests.getOrPut(key) { own } }
        if (pending !== own) {
            try {
                return pending.await()
            } catch (_: CancellationException) {
                currentCoroutineContext().ensureActive()
                continue
            }
        }

        try {
            return fetch().also { own.complete(it) }
        } catch (failure: Throwable) {
            // Release the slot before waking waiters so they can retry an abandoned request.
            synchronized(requests) { requests.remove(key, own) }
            own.completeExceptionally(failure)
            throw failure
        } finally {
            synchronized(requests) { requests.remove(key, own) }
        }
    }
}
