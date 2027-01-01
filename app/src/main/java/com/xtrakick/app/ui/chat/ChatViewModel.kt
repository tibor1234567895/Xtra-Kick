package com.xtrakick.app.ui.chat

import android.content.ContentResolver
import android.content.Context
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import androidx.core.content.edit
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.xtrakick.app.BuildConfig
import com.xtrakick.app.R
import com.xtrakick.app.model.chat.Badge
import com.xtrakick.app.model.chat.ChannelPointReward
import com.xtrakick.app.model.chat.ChannelPointsSummary
import com.xtrakick.app.model.chat.ChatMessage
import com.xtrakick.app.model.chat.Chatter
import com.xtrakick.app.model.chat.Emote
import com.xtrakick.app.model.chat.KickGiftTrain
import com.xtrakick.app.model.chat.KickGiftTrainSnapshot
import com.xtrakick.app.model.chat.NamePaint
import com.xtrakick.app.model.chat.Poll
import com.xtrakick.app.model.chat.PinnedGift
import com.xtrakick.app.model.chat.Prediction
import com.xtrakick.app.model.chat.Raid
import com.xtrakick.app.model.chat.RecentEmote
import com.xtrakick.app.model.chat.Reply
import com.xtrakick.app.model.chat.RoomState
import com.xtrakick.app.model.chat.StvBadge
import com.xtrakick.app.model.chat.StvUser
import com.xtrakick.app.model.chat.ChatBadge
import com.xtrakick.app.model.chat.ChatEmote
import com.xtrakick.app.model.chat.GiftedSubInfo
import com.xtrakick.app.model.chat.KicksDonation
import com.xtrakick.app.model.kick.KickChatIdentityBadge
import com.xtrakick.app.model.kick.KickChatIdentityState
import com.xtrakick.app.model.kick.KickMessage
import com.xtrakick.app.model.kick.KickOfficialReward
import com.xtrakick.app.repository.KickAuthRequestException
import com.xtrakick.app.repository.KickAccountMutedUsersStore
import com.xtrakick.app.repository.KickRepository
import com.xtrakick.app.repository.MutedChatUsersRepository
import com.xtrakick.app.repository.PlayerRepository
import com.xtrakick.app.repository.ShownNotificationsRepository
import com.xtrakick.app.util.AuthStateHelper
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.DiagnosticLogger
import com.xtrakick.app.util.KickApiHelper
import com.xtrakick.app.util.KickOAuthConfig
import com.xtrakick.app.util.WebSocketRuntime
import com.xtrakick.app.util.chat.ChatAdapterUtils
import com.xtrakick.app.util.chat.ChatListParityUtils
import com.xtrakick.app.util.chat.ChatReplyThreadUtils
import com.xtrakick.app.util.chat.ChatReplayPacing
import com.xtrakick.app.util.chat.KickCentrifugoChatWebSocket
import com.xtrakick.app.util.chat.KickChatSendErrorMapper
import com.xtrakick.app.util.chat.OptimisticChatTracker
import com.xtrakick.app.util.chat.StvEmotePrefetcher
import com.xtrakick.app.util.chat.StvEventApiUtils
import com.xtrakick.app.util.chat.StvEventApiWebSocket
import com.xtrakick.app.util.chat.WebSocketDisconnectUtils
import com.xtrakick.app.util.chat.matchesTargetMessageId
import com.xtrakick.app.util.m3u8.ReplayTimeline
import com.xtrakick.app.util.prefs
import com.xtrakick.app.util.tokenPrefs
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.LinkedHashSet
import java.util.Locale
import java.util.PriorityQueue
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.net.ssl.X509TrustManager
import kotlin.math.abs


internal fun <T> clearChatBuffers(rawMessages: MutableList<T>, visibleMessages: MutableList<T>): Int =
    synchronized(rawMessages) {
        synchronized(visibleMessages) {
            val visibleCount = visibleMessages.size
            visibleMessages.clear()
            rawMessages.clear()
            visibleCount
        }
    }

/** Seek target until the player converges to it; seekTo completes async and the
 *  pre-seek playhead would otherwise re-queue old chat. */
internal fun resolveAnchoredReplayPosition(
    rawPositionMs: Long,
    seekAnchorMs: Long?,
    anchorAgeMs: Long,
    convergenceMs: Long = 2_500L,
    maxAnchorAgeMs: Long = 3_000L
): Long {
    if (seekAnchorMs == null || anchorAgeMs > maxAnchorAgeMs) return rawPositionMs
    val deltaFromSeek = rawPositionMs - seekAnchorMs
    if (abs(deltaFromSeek) <= convergenceMs || deltaFromSeek in 0L..(anchorAgeMs + convergenceMs)) {
        return rawPositionMs
    }
    return seekAnchorMs
}

/** Newest messages strictly before the seek point, including the pre-start lookback. */
internal fun filterKickPreloadMessages(
    messages: List<ChatMessage>,
    playbackTimestampMs: Long,
    maxMessages: Int
): List<ChatMessage> {
    return messages
        .filter { it.timestamp == null || it.timestamp < playbackTimestampMs }
        .takeLast(maxMessages)
}

internal fun initialKickReplaySeekPosition(startTimeSeconds: Int, isClipReplay: Boolean): Long? =
    startTimeSeconds.takeIf { it > 0 && !isClipReplay }?.toLong()?.times(1000L)

internal fun shouldFetchKickHistoryPage(cursor: String?, minTimestampMs: Long?): Boolean {
    if (cursor == null) return false
    val cursorTimestampMs = cursor.toLongOrNull()?.div(1000L) ?: return true
    return minTimestampMs == null || cursorTimestampMs >= minTimestampMs / 1000L * 1000L
}

private val outgoingKickEmoteRegex = Regex("\\[emote:\\d+:[^\\]]+]|:([a-zA-Z0-9_-]+):|(?<!\\S)([a-zA-Z0-9_-]+)(?!\\S)")

internal fun buildKickEmoteTokenMap(emotes: List<Emote>): Map<String, String> {
    val tokensByName = HashMap<String, String>()
    emotes.forEach { emote ->
        if (emote.thirdParty) return@forEach
        val name = emote.name?.takeIf { it.isNotBlank() } ?: return@forEach
        val id = emote.kickId?.toLongOrNull()?.takeIf { it > 0 } ?: return@forEach
        tokensByName.putIfAbsent(name, "[emote:$id:$name]")
    }
    return tokensByName
}

internal fun encodeKickChatMessage(message: String, tokensByName: Map<String, String>): String {
    if (tokensByName.isEmpty()) return message
    return outgoingKickEmoteRegex.replace(message) { match ->
        val name = match.groups[1]?.value ?: match.groups[2]?.value ?: return@replace match.value
        tokensByName[name] ?: match.value
    }
}

internal fun encodeKickChatMessage(message: String, emotes: List<Emote>): String =
    encodeKickChatMessage(message, buildKickEmoteTokenMap(emotes))

@HiltViewModel
class ChatViewModel @Inject constructor(
    @param:ApplicationContext private val applicationContext: Context,
    private val kickRepository: KickRepository,
    private val mutedChatUsersRepository: MutedChatUsersRepository,
    private val kickAccountMutedUsersStore: KickAccountMutedUsersStore,
    private val playerRepository: PlayerRepository,
    private val shownNotificationsRepository: ShownNotificationsRepository,
    private val trustManager: X509TrustManager?,
    private val json: Json,
    applicationScope: CoroutineScope,
) : ViewModel() {

    internal val chatIdentitySaveScope = CoroutineScope(applicationScope.coroutineContext + Dispatchers.Main.immediate)
    private val chatIdentitySaveMutex = Mutex()

    internal data class MessageUpdate(val messages: List<ChatMessage>, val confirmedSend: ChatMessage? = null)

    data class ChatRestriction(
        val reason: KickChatSendErrorMapper.Reason,
        val message: String,
        val inputHint: String,
    )

    val integrity = MutableStateFlow<String?>(null)
    val chatRestriction = MutableStateFlow<ChatRestriction?>(null)
    val channelUserRelationship = MutableStateFlow<KickRepository.KickChannelUserRelationship?>(null)
    private var kickUserRelationshipJob: Job? = null
    @Volatile
    private var isFetchingUserRelationship = false
    private var currentChatChannelName: String? = null
    private var currentChatChannelLogin: String? = null

    private var kickCentrifugoChatWebSocket: KickCentrifugoChatWebSocket? = null
    @Volatile
    private var currentKickChatroomId: String? = null
    private var chatReadJob: Job? = null
    private var recentMessagesJob: Job? = null
    @Volatile
    private var chatSessionGeneration = 0L
    @Volatile
    private var channelPointStateGeneration = 0L
    private var stvEventApi: StvEventApiWebSocket? = null
    private var stvEventApiJob: Job? = null
    private var stvUserId: String? = null
    private var stvLastPresenceUpdate: Long? = null
    private val slashCommandDispatcher = KickSlashCommandDispatcher(
        context = applicationContext,
        kickRepository = kickRepository,
        scope = viewModelScope,
        emitMessage = { message -> onMessage(message) },
        onDisconnect = { disconnect() },
        resolveChatroomId = { channelId, channelLogin ->
            currentKickChatroomId
                ?: channelId?.let { getCachedKickRealtimeChatroomId(it, channelLogin) }
                ?: resolveKickRealtimeChatroomId(channelId.orEmpty(), channelLogin.orEmpty())
        },
        sendMessageFallback = { message, networkLibrary, channelId, channelLogin ->
            sendMessage(message, networkLibrary, channelId, channelLogin)
        },
    )
    private val allEmotes = LinkedHashSet<String>()
    private val bannerDismissalStore = ChatBannerDismissalStore(applicationContext)
    @Volatile
    private var activeBannerChannelScope: String? = null
    private var channelPointStateJob: Job? = null
    private var usedRaidId: String? = null
    private var usedPollId: String? = null
    private var pollTimeoutJob: Job? = null
    private var usedPredictionId: String? = null
    private var predictionTimeoutJob: Job? = null
    private var predictionTimeoutPhase: String? = null
    private var kickChatJob: Job? = null
    private val kickMessageIds = LinkedHashSet<String>()
    private val recentDeletedMessageIds = Collections.synchronizedSet(LinkedHashSet<String>())

    private fun recordDeletedMessageId(id: String?) {
        if (id.isNullOrBlank()) return
        val normalized = id.trim().lowercase(Locale.ROOT)
        synchronized(recentDeletedMessageIds) {
            recentDeletedMessageIds.add(id)
            recentDeletedMessageIds.add(normalized)
            while (recentDeletedMessageIds.size > 500) {
                val it = recentDeletedMessageIds.iterator()
                if (it.hasNext()) {
                    val _ = it.next()
                    it.remove()
                } else break
            }
        }
    }

    private fun isMessageIdDeleted(id: String?): Boolean {
        if (id.isNullOrBlank()) return false
        val normalized = id.trim().lowercase(Locale.ROOT)
        synchronized(recentDeletedMessageIds) {
            if (recentDeletedMessageIds.contains(id) || recentDeletedMessageIds.contains(normalized)) {
                return true
            }
            return recentDeletedMessageIds.any { matchesTargetMessageId(id, it) }
        }
    }

    private val kickBroadcasterUserIds = ConcurrentHashMap<String, Long>()
    private val optimisticChatTracker = OptimisticChatTracker()
    @Volatile
    private var kickEmoteTokenMap: Map<String, String> = emptyMap()
    private val selectedKickEmoteTokens = mutableMapOf<String, String>()
    private val ownIdentityLock = Any()
    private var cachedOwnKickColor: String? = null
    private var cachedOwnKickBadges: List<Badge>? = null
    private var cachedOwnKickUserName: String? = null
    private var cachedOwnIdentityChannelScope: String? = null
    private var cachedOwnIdentityAccountKey: String? = null
    private var ownIdentityRevision: Long = 0L
    private var cachedOwnIdentityHasAuthoritativeSource: Boolean = false
    private val cachedOwnKickColorByChannel = HashMap<String, String>()
    private var kickReplayFallbackEnabled = false
    private var kickReplayIsClip = false
    private var kickReplayIsPlaying: () -> Boolean = { false }
    private var kickReplaySpeed: () -> Float? = { null }
    private var kickReplayFallbackChannelId: String? = null
    private var kickReplayFallbackChannelLogin: String? = null
    private var kickReplayFallbackStartTimeMs: Long? = null
    private var kickReplayFallbackUrl: String? = null
    private var clipPlaylistStartMs: Long? = null
    private var activeReplayTimeline: ReplayTimeline? = null
    private var activeKickReplayOriginMs: Long? = null
    private var vodTimelineUrl: String? = null
    private var vodTimeline: Deferred<ReplayTimeline?>? = null
    private var vodTimelineRetries = 0
    private var kickReplayFallbackGetCurrentPosition: (() -> Long?)? = null
    private var kickReplaySessionKey: String? = null
    private var kickReplayLastPlaybackPositionMs: Long? = null
    private var kickInitialRoomStateLoaded = false
    private var kickRealtimeLastDisconnectMessage: String? = null
    private var kickRealtimeLastDisconnectAtMs: Long = 0L
    private var kickRealtimeReconnectAttempt = 0
    private var kickReplayMessageSources: List<String>? = null
    private var intentionalChatDisconnectUntilMs: Long = 0L
    private var lastLiveDisconnectElapsedRealtimeMs: Long = 0L
    private val kickReplayPreloadWindowMs = 1L * 60L * 1000L
    private val kickReplayPreloadFallbackWindowsMs = listOf(
        30L * 60L * 1000L,
        60L * 60L * 1000L,
        3L * 60L * 60L * 1000L,
        6L * 60L * 60L * 1000L,
    )
    private val kickReplayPreloadMaxMessages = 200
    private val kickReplayPollIntervalMs = 1_000L
    private val kickReplayEmitIntervalMs = 150L
    private val kickReplayEmitLeadMs = 500L
    private val kickReplayLargeSeekThresholdMs = 20_000L
    private val kickReplayBackwardSeekGraceMs = 1_000L

    private fun isKickReplaySeek(newPositionMs: Long, previousPositionMs: Long?): Boolean {
        if (previousPositionMs == null) return false
        return newPositionMs < previousPositionMs - kickReplayBackwardSeekGraceMs ||
            newPositionMs - previousPositionMs > kickReplayLargeSeekThresholdMs
    }

    /**
     * How far behind the playhead the queue may fall before pacing is abandoned.
     *
     * Preloads and seeks drop a large backlog into the queue at once, and that backlog has to go
     * out immediately - pacing it would leave chat permanently trailing the video. Only the steady
     * state, where the head of the queue is roughly at the playhead, gets spread out.
     */
    private val kickReplayCatchupThresholdMs = 6_000L

    /** Messages released per emit tick while a deep backlog (preload or seek) drains. */
    private val kickReplayBacklogReleasePerTick = 12

    /**
     * How far ahead of the playhead the pending queue should stay stocked.
     *
     * The timeline poll used to pull a single page per second, which on a busy channel is about a
     * second of chat. Any slow response then left the pacer with nothing to release, showing up as
     * a multi-second freeze rather than a smooth stream. Keeping a buffer this deep means a late
     * response is invisible.
     */
    private val kickReplayTargetLookaheadMs = 30_000L
    private val kickReplayLowBufferThresholdMs = 12_000L

    /** Pages to pull per timeline poll while the buffer is below [kickReplayTargetLookaheadMs]. */
    private val kickReplayTimelineMaxPages = 6

    /** Newest timestamp ever queued, i.e. how far ahead history has been fetched. */
    private var kickReplayQueuedThroughMs: Long? = null

    /** Timestamp bucket currently being spread, or null when none is in flight. */
    private var kickReplayPacingBucketMs: Long? = null

    /** Messages to release per tick for [kickReplayPacingBucketMs]. */
    private var kickReplayPacingPerTick = 1
    private val kickRealtimeChatroomIdPrefix = "kick_realtime_chatroom_id"
    private val verifiedKickChatroomIds = mutableMapOf<String, Pair<Long, String>>()
    private val kickPreferredMessageSourcePrefix = "kick_preferred_message_source"
    private val kickReplayPendingMessages = PriorityQueue(
        11,
        compareBy<ChatMessage> { it.timestamp ?: Long.MIN_VALUE }
            .thenBy { kickMessageKey(it) }
    )
    private val kickReplayPendingKeys = LinkedHashSet<String>()
    private val kickReplayBucketCounts = mutableMapOf<Long, Int>()
    private val kickReplayChatDebugTag = "KickReplayChatDebug"
    private val kickReplayChatRequestSeq = AtomicLong(0L)
    /**
     * Bumped on every replay job launch and stop; superseded jobs abort before touching
     * buffers, queues or flows. Cancel alone is not enough: a job suspended in an emit
     * can resume after the new session cleared the lists and re-insert pre-seek messages.
     */
    private val kickReplayGeneration = AtomicLong(0L)
    var autoReconnect = true

    private var chatReplayManagerLocal: ChatReplayManagerLocal? = null

    val recentEmotes by lazy { playerRepository.loadRecentEmotesFlow() }
    val hasRecentEmotes = MutableStateFlow(false)
    val kickEmoteGroups = MutableStateFlow<List<KickRepository.KickEmoteGroup>>(emptyList())
    val userEmotes = mutableListOf<Emote>()
    private var loadedUserEmotes = false
    val localChatEmotes = mutableListOf<ChatEmote>()
    val thirdPartyEmotes = mutableListOf<Emote>()
    val globalBadges: MutableList<ChatBadge> = ChatAdapterUtils.IndexedMutableList { it.setId.removePrefix("kick:") to it.version }
    val channelBadges: MutableList<ChatBadge> = ChatAdapterUtils.IndexedMutableList { it.setId.removePrefix("kick:") to it.version }

    val roomState = MutableStateFlow<RoomState?>(null)
    val raid = MutableStateFlow<Raid?>(null)
    val raidClicked = MutableStateFlow<Raid?>(null)
    var raidClosed = false
    val poll = MutableStateFlow<Poll?>(null)
    val latestPoll = MutableStateFlow<Poll?>(null)
    private var lastPollSnapshot: Poll? = null
    var pollClosed = false
    val pollSecondsLeft = MutableStateFlow<Int?>(null)
    val pollProgress = MutableStateFlow<Float?>(null)
    private var pollTotalSeconds: Int = 0
    var pollTimer: Job? = null
    val prediction = MutableStateFlow<Prediction?>(null)
    val latestPrediction = MutableStateFlow<Prediction?>(null)
    private var currentPrediction: Prediction? = null
    var predictionClosed = false
    val predictionSecondsLeft = MutableStateFlow<Int?>(null)
    val predictionProgress = MutableStateFlow<Float?>(null)
    var predictionTimerJob: Job? = null
    var predictionTimer: Job?
        get() = predictionTimerJob
        set(value) { predictionTimerJob = value }
    var streamId: String? = null
    private val rewardList = mutableListOf<ChatMessage>()
    private var lastPinnedGiftId: String? = null
    private val giftTrainAggregator = GiftTrainAggregator()
    private var giftTrainExpiryJob: Job? = null
    val namePaints: MutableList<NamePaint> = ChatAdapterUtils.IndexedMutableList { it.id }
    val stvBadges: MutableList<StvBadge> = ChatAdapterUtils.IndexedMutableList { it.id }
    val personalEmoteSets = mutableMapOf<String, List<Emote>>()
    val stvUsers: MutableList<StvUser> = ChatAdapterUtils.IndexedMutableList { it.userId }
    var channelStvEmoteSetId: String? = null
    private var channelStvEmoteLoadJob: Job? = null
    private var nativeEmoteLoadJob: Job? = null
    private var globalStvEmoteLoadJob: Job? = null
    private var channelStvEmoteRevision = 0
    var userStvEmoteSetId: String? = null
    private var currentKickEmoteChannelLogin: String? = null

    val reloadMessages = MutableStateFlow(false)
    val hideRaid = MutableStateFlow(false)
    val pinnedGift = MutableStateFlow<PinnedGift?>(null)
    val pinnedGiftDismissed = MutableStateFlow(false)
    val pinnedGiftExpanded = MutableStateFlow(false)
    val giftTrain = MutableStateFlow<KickGiftTrain?>(null)
    val channelPointsBalance = MutableStateFlow<Int?>(null)
    val channelPointRewards = MutableStateFlow<List<ChannelPointReward>>(emptyList())
    val channelPointRewardsAvailable = MutableStateFlow(false)
    val channelPointsSummary = MutableStateFlow(ChannelPointsSummary())

    val newMessage = MutableSharedFlow<Triple<ChatMessage, Int, Int>>(extraBufferCapacity = 64)
    val addMessages = MutableSharedFlow<Pair<List<ChatMessage>, Int>>(replay = 1, extraBufferCapacity = 1)
    val appendMessages = MutableSharedFlow<Pair<List<ChatMessage>, Int>>()
    val removeMessages = MutableSharedFlow<Int>()
    val updateUserMessages = MutableSharedFlow<String>()
    internal val updateMessages = MutableSharedFlow<MessageUpdate>(extraBufferCapacity = 16)
    val liveLatencyMs = MutableStateFlow(0L)
    val kickViewerCount = MutableStateFlow<Pair<Int, Long>?>(null)

    fun setLiveLatency(ms: Long) {
        liveLatencyMs.value = ms
    }

    private fun effectiveDelayMs(): Long {
        return when (applicationContext.prefs().getString(AppConstants.CHAT_DELAY_MODE, "0")) {
            "1" -> liveLatencyMs.value
            "2" -> applicationContext.prefs().getInt(AppConstants.CHAT_DELAY_CUSTOM_SECS, 5) * 1000L
            else -> 0L
        }
    }

    fun dismissPinnedGift() {
        bannerDismissalStore.markPinnedGiftDismissed(pinnedGift.value, activeBannerChannelScope)
        pinnedGiftDismissed.value = true
    }

    fun restorePinnedGift() {
        pinnedGift.value?.let {
            bannerDismissalStore.clearPinnedGiftDismissed(it, activeBannerChannelScope)
            pinnedGiftDismissed.value = false
        }
    }

    fun togglePinnedGiftExpanded() {
        pinnedGiftExpanded.value = !pinnedGiftExpanded.value
    }

    private fun clearPinnedGift() {
        pinnedGift.value = null
        pinnedGiftDismissed.value = false
        pinnedGiftExpanded.value = false
        lastPinnedGiftId = null
    }

    private fun updatePinnedGift(nextPinnedGift: PinnedGift?) {
        if (nextPinnedGift == null) {
            clearPinnedGift()
            return
        }
        val isReplacement = lastPinnedGiftId != nextPinnedGift.id
        val persistedDismissed = bannerDismissalStore.isPinnedGiftDismissed(nextPinnedGift, activeBannerChannelScope)
        if (persistedDismissed) {
            pinnedGiftDismissed.value = true
            pinnedGiftExpanded.value = false
        } else if (isReplacement) {
            pinnedGiftDismissed.value = false
            pinnedGiftExpanded.value = false
        }
        lastPinnedGiftId = nextPinnedGift.id
        pinnedGift.value = nextPinnedGift
    }

    fun dismissGiftTrain() {
        giftTrainExpiryJob?.cancel()
        giftTrainExpiryJob = null
        giftTrainAggregator.clear()
        giftTrain.value = null
    }

    private val giftTrainSimulatorGiftees = listOf("kkosu", "CJPJAM", "itnog", "ftschrissy", "porkneck", "aayush_mb", "Mrchow289", "jormas23")
    private val giftTrainSimulatorGifters = listOf("rembbu", "llnahiara")
    private var giftTrainSimulatorPressCount = 0

    /** Debug-only: injects fake gifted-subs events so the banner can be previewed without a real gift. Presses alternate gifters to exercise overlapping trains. */
    fun simulateGiftTrain() {
        if (!BuildConfig.DEBUG) return
        val press = giftTrainSimulatorPressCount++
        val gifter = giftTrainSimulatorGifters[press % giftTrainSimulatorGifters.size]
        val batch = List(5) { giftTrainSimulatorGiftees[(press * 5 + it) % giftTrainSimulatorGiftees.size] }
        updateGiftTrain(KickGiftTrainSnapshot(gifterName = gifter, giftees = batch, gifterColor = "#00E701"))

        val now = System.currentTimeMillis()
        viewModelScope.launch {
            if (press % 2 == 1) {
                val kicksMsg = ChatMessage(
                    id = "sim_kicks_$now",
                    userName = gifter,
                    color = "#FF4444",
                    message = "Let's go!! W stream!",
                    timestamp = now,
                    kicksDonation = KicksDonation(
                        amount = 1000L,
                        message = "Let's go!! W stream!",
                        senderName = gifter,
                        senderColor = "#FF4444",
                    )
                )
                emitKickMessages(listOf(kicksMsg))
            } else {
                val community = ChatMessage(
                    id = "sim_gift_community_$now",
                    userName = gifter,
                    color = "#00E701",
                    timestamp = now,
                    giftedSubInfo = GiftedSubInfo(
                        gifterName = gifter,
                        gifterColor = "#00E701",
                        count = batch.size,
                        gifteeNames = batch,
                        isCommunityGift = true,
                    )
                )
                val individual = batch.mapIndexed { idx, giftee ->
                    ChatMessage(
                        id = "sim_gift_indiv_${now}_$idx",
                        userName = gifter,
                        color = "#00E701",
                        timestamp = now + idx + 1,
                        giftedSubInfo = GiftedSubInfo(
                            gifterName = gifter,
                            gifterColor = "#00E701",
                            count = 1,
                            gifteeName = giftee,
                            isCommunityGift = false,
                        )
                    )
                }
                emitKickMessages(listOf(community) + individual)
            }
        }
    }

    private fun updateGiftTrain(snapshot: KickGiftTrainSnapshot) {
        if (applicationContext.prefs().getBoolean(AppConstants.CHAT_DISABLE_GIFT_TRAIN_BANNER, false)) return
        viewModelScope.launch {
            val trains = giftTrainAggregator.onGiftEvent(snapshot, SystemClock.elapsedRealtime())
            giftTrain.value = trains.maxByOrNull(KickGiftTrain::lastUpdatedAtMs)
            scheduleGiftTrainExpiry()
        }
    }

    private fun scheduleGiftTrainExpiry() {
        giftTrainExpiryJob?.cancel()
        val current = giftTrain.value ?: return
        val delayMs = (current.lastUpdatedAtMs + current.displayDurationMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        giftTrainExpiryJob = viewModelScope.launch {
            delay(delayMs)
            val trains = giftTrainAggregator.prune(SystemClock.elapsedRealtime())
            giftTrain.value = trains.maxByOrNull(KickGiftTrain::lastUpdatedAtMs)
            if (trains.isNotEmpty()) {
                scheduleGiftTrainExpiry()
            }
        }
    }

    private fun updateChannelPointsSummary() {
        channelPointsSummary.value = ChannelPointsSummary(
            balance = channelPointsBalance.value,
            rewards = channelPointRewards.value,
            rewardsAvailable = channelPointRewardsAvailable.value
        )
    }

    private fun updateChannelPointsBalance(balance: Int?) {
        channelPointsBalance.value = balance
        updateChannelPointsSummary()
    }

    private fun updateChannelPointRewards(rewards: List<ChannelPointReward>, available: Boolean) {
        channelPointRewards.value = rewards
        channelPointRewardsAvailable.value = available
        updateChannelPointsSummary()
    }

    private fun getKickAccountId(): String? {
        return applicationContext.tokenPrefs().getString(AppConstants.KICK_USER_ID, null)?.takeIf { it.isNotBlank() }
            ?: applicationContext.tokenPrefs().getString(AppConstants.USER_ID, null)?.takeIf { it.isNotBlank() }
    }

    private fun getKickAccountLogin(): String? {
        return applicationContext.tokenPrefs().getString(AppConstants.KICK_USER_LOGIN, null)?.takeIf { it.isNotBlank() }
            ?: applicationContext.tokenPrefs().getString(AppConstants.USERNAME, null)?.takeIf { it.isNotBlank() }
    }

    fun getKickDisplayUsername(): String? = getKickAccountLogin()

    private suspend fun resolveKickIdentityTargets(
        channelId: String?,
        channelLogin: String?,
    ): Pair<String, String> {
        val slugOrId = checkNotNull(
            channelLogin?.trim()?.takeIf { it.isNotBlank() }
                ?: channelId?.trim()?.takeIf { it.isNotBlank() }
        ) { "Channel unavailable" }
        val resolvedChannelId = checkNotNull(
            runCatching { kickRepository.getChannel(slugOrId).id?.toString() }.getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: channelId?.trim()?.takeIf { it.isNotBlank() && it.all(Char::isDigit) }
        ) { "Channel ID unavailable" }
        val resolvedUserId = checkNotNull(
            getKickAccountId()?.trim()?.takeIf { it.isNotBlank() && it.all(Char::isDigit) }
                ?: kickRepository.getKickWebUserId()
        ) { "Kick account unavailable" }
        return resolvedChannelId to resolvedUserId
    }

    suspend fun loadKickChatIdentity(
        channelId: String?,
        channelLogin: String?,
    ): KickChatIdentityState = withContext(Dispatchers.IO) {
        val expectedAccountKey = synchronized(ownIdentityLock) { currentOwnIdentityAccountKey() }
        val (resolvedChannelId, resolvedUserId) = resolveKickIdentityTargets(channelId, channelLogin)
        val chatScopeId = currentKickChatroomId
            ?: channelId?.trim()?.takeIf { it.isNotBlank() }
            ?: resolvedChannelId
        kickRepository.getKickChatIdentity(
            channelId = resolvedChannelId,
            userId = resolvedUserId,
            chatScopeId = chatScopeId,
        ).also { state ->
            cacheOwnIdentityFromState(
                state = state,
                channelScope = normalizeChannelScope(channelLogin, resolvedChannelId),
                expectedAccountKey = expectedAccountKey,
            )
        }
    }

    suspend fun saveKickChatIdentity(
        resolvedChannelId: String,
        resolvedUserId: String,
        badgesV1: List<String>,
        badgesV2: List<String>,
        color: String,
        selectedBadges: List<KickChatIdentityBadge>? = null,
        channelLogin: String? = null,
        expectedAccountKey: String? = currentOwnIdentityAccountKey(),
    ): Unit = withContext(Dispatchers.IO) {
        chatIdentitySaveMutex.withLock {
            check(expectedAccountKey != null && currentOwnIdentityAccountKey() == expectedAccountKey) { "Chat account changed" }
            kickRepository.updateKickChatIdentity(
                channelId = resolvedChannelId,
                userId = resolvedUserId,
                badgesV1 = badgesV1,
                badgesV2 = badgesV2,
                color = color,
            )
            val targetScope = normalizeChannelScope(channelLogin, resolvedChannelId)
            synchronized(ownIdentityLock) {
                val activeAccount = currentOwnIdentityAccountKey()
                if (activeAccount != expectedAccountKey) return@withContext
                val effectiveScope = targetScope
                    ?: cachedOwnIdentityChannelScope
                    ?: normalizeChannelScope(activeBannerChannelScope)
                syncOwnIdentityScopeLocked(cachedOwnIdentityChannelScope ?: effectiveScope)
                if (isActiveChannelScopeLocked(effectiveScope)) {
                    if (selectedBadges != null) {
                        cachedOwnKickBadges = toOwnBadges(selectedBadges)
                    }
                    cachedOwnIdentityHasAuthoritativeSource = true
                    ownIdentityRevision++
                }
                applyOwnColorLocked(expectedAccountKey, effectiveScope, color)
            }
        }
    }

    val userEmotesUpdated = MutableSharedFlow<Unit>()
    val thirdPartyEmotesUpdated = MutableSharedFlow<Unit>()

    private var messageLimit = 600
    // ArrayDeque, not ArrayList: both lists are trimmed from the head on every message once the
    // channel is busy enough to sit at messageLimit, and removing index 0 from an ArrayList
    // copies the remaining 600 elements each time. ArrayDeque drops the head in constant time
    // and still gives the adapter O(1) indexed access.
    private val rawChatMessages = ArrayDeque<ChatMessage>()
    val chatMessages = ArrayDeque<ChatMessage>()
    val refreshMessages = MutableSharedFlow<Unit>(replay = 1, extraBufferCapacity = 1)
    val autoCompleteList = mutableListOf<Any?>()
    private val chatters = ConcurrentHashMap<String, Chatter>()
    @Volatile
    private var mutedUserKeys = emptySet<String>()
    @Volatile
    private var accountMutedUserKeys = emptySet<String>()
    @Volatile
    private var kickLivePollingFallbackActive = false
    init {
        viewModelScope.launch {
            mutedChatUsersRepository.loadUsersFlow().collectLatest { users ->
                mutedUserKeys = buildMutedUserKeys(users)
                rebuildVisibleMessages()
            }
        }
        viewModelScope.launch {
            kickAccountMutedUsersStore.users.collectLatest { users ->
                accountMutedUserKeys = buildAccountMutedUserKeys(users)
                rebuildVisibleMessages()
            }
        }
        viewModelScope.launch {
            // Pull the account's silenced users so mutes made on the web or other
            // devices also filter this chat, like the official app. Failures
            // (logged out, offline) leave the local mutes in charge.
            if (kickRepository.hasKickAccountFollowCapability()) {
                val _ = runCatching { kickAccountMutedUsersStore.refreshIfStale() }
            }
        }
        viewModelScope.launch {
            playerRepository.resolutionChangeFlow.collect { res ->
                DiagnosticLogger.i("ChatStatus", "resolution auto changed suppressed from chat: $res")
            }
        }
        viewModelScope.launch {
            playerRepository.qualityChangeFlow.collect { message ->
                DiagnosticLogger.i("ChatStatus", "quality auto changed suppressed from chat: $message")
            }
        }
    }

    fun loadKickUserRelationship(channelLogin: String?, channelName: String? = null) {
        if (!channelLogin.isNullOrBlank()) {
            currentChatChannelLogin = channelLogin
        }
        if (!channelName.isNullOrBlank()) {
            currentChatChannelName = channelName
        }
        val targetLogin = currentChatChannelLogin?.trim()?.takeIf { it.isNotBlank() } ?: return
        val userSlug = getKickAccountLogin()?.trim()?.takeIf { it.isNotBlank() }
        val isLoggedIn = !userSlug.isNullOrBlank() && com.xtrakick.app.util.AuthStateHelper.isKickLoggedIn(applicationContext)
        if (!isLoggedIn) {
            channelUserRelationship.value = null
            evaluateChatRestriction(targetLogin, currentChatChannelName)
            return
        }
        kickUserRelationshipJob?.cancel()
        val sessionGeneration = chatSessionGeneration
        isFetchingUserRelationship = true
        kickUserRelationshipJob = viewModelScope.launch {
            val rel = try {
                kickRepository.getChannelUserRelationship(targetLogin, userSlug)
            } finally {
                isFetchingUserRelationship = false
            }
            if (sessionGeneration == chatSessionGeneration) {
                channelUserRelationship.value = rel
                evaluateChatRestriction(targetLogin, currentChatChannelName)
            }
        }
    }

    private fun evaluateChatRestriction(channelLogin: String?, channelName: String?) {
        val currentRoomState = roomState.value
        val relationship = channelUserRelationship.value
        val userLogin = getKickAccountLogin()
        val isLoggedIn = !userLogin.isNullOrBlank() && com.xtrakick.app.util.AuthStateHelper.isKickLoggedIn(applicationContext)

        if (isLoggedIn && (isFetchingUserRelationship || relationship == null)) {
            // Relationship still loading, or the last fetch failed (e.g. mid WiFi-to-data
            // switch) and came back null. A missing relationship must never be read as
            // "not following" — defer the restriction until a fetch succeeds.
            return
        }

        val restriction: ChatRestriction? = when {
            relationship?.isBanned == true -> {
                val reason = relationship.banReason?.takeIf { it.isNotBlank() }
                val msg = if (reason != null) {
                    applicationContext.getString(R.string.chat_banned_with_reason, reason)
                } else {
                    applicationContext.getString(R.string.chat_banned)
                }
                ChatRestriction(
                    reason = KickChatSendErrorMapper.Reason.FORBIDDEN,
                    message = msg,
                    inputHint = applicationContext.getString(R.string.chat_banned)
                )
            }
            relationship?.isModerator == true || relationship?.isChannelOwner == true -> {
                null
            }
            currentRoomState?.subs == "1" && (relationship?.subscribedFor ?: 0) <= 0 -> {
                ChatRestriction(
                    reason = KickChatSendErrorMapper.Reason.SUBSCRIBERS_ONLY,
                    message = applicationContext.getString(R.string.irc_notice_msg_subsonly),
                    inputHint = applicationContext.getString(R.string.chat_mode_subs_only)
                )
            }
            currentRoomState?.followers != null && currentRoomState.followers != "-1" -> {
                val reqMinutes = currentRoomState.followers.toIntOrNull() ?: 0
                val reqDurationSeconds = (reqMinutes * 60).toString()
                val reqDurationStr = KickApiHelper.getDurationFromSeconds(applicationContext, reqDurationSeconds) ?: "${reqMinutes}m"
                if (!isLoggedIn || relationship?.followingSince.isNullOrBlank()) {
                    val msg = if (reqMinutes > 0) {
                        applicationContext.getString(R.string.irc_notice_msg_followersonly, reqDurationStr)
                    } else {
                        applicationContext.getString(R.string.irc_notice_msg_followersonly_zero)
                    }
                    val hint = if (reqMinutes > 0) {
                        applicationContext.getString(R.string.chat_mode_followers_for, reqDurationStr)
                    } else {
                        applicationContext.getString(R.string.chat_mode_followers_only)
                    }
                    ChatRestriction(
                        reason = KickChatSendErrorMapper.Reason.FOLLOWERS_ONLY,
                        message = msg,
                        inputHint = hint
                    )
                } else {
                    val followedAtMs = KickApiHelper.parseIso8601DateUTC(relationship.followingSince)
                    if (followedAtMs != null && reqMinutes > 0) {
                        // Clock skew can make followingSince land in the future; a negative
                        // elapsed would fabricate a "wait even longer" restriction.
                        val elapsedMinutes = (((System.currentTimeMillis() - followedAtMs) / 60000L).toInt()).coerceAtLeast(0)
                        if (elapsedMinutes < reqMinutes) {
                            val remainingMinutes = reqMinutes - elapsedMinutes
                            val remainingSeconds = (remainingMinutes * 60).toString()
                            val remainingDurationStr = KickApiHelper.getDurationFromSeconds(applicationContext, remainingSeconds) ?: "${remainingMinutes}m"
                            val elapsedSeconds = (elapsedMinutes * 60).toString()
                            val elapsedDurationStr = KickApiHelper.getDurationFromSeconds(applicationContext, elapsedSeconds) ?: "${elapsedMinutes}m"
                            val msg = applicationContext.getString(R.string.irc_notice_msg_followersonly_followed, reqDurationStr, elapsedDurationStr)
                            val hint = applicationContext.getString(R.string.kick_chat_send_followers_wait, remainingDurationStr)
                            ChatRestriction(
                                reason = KickChatSendErrorMapper.Reason.FOLLOWERS_ONLY,
                                message = msg,
                                inputHint = hint
                            )
                        } else {
                            null
                        }
                    } else {
                        null
                    }
                }
            }
            currentRoomState?.emote == "1" -> {
                ChatRestriction(
                    reason = KickChatSendErrorMapper.Reason.EMOTES_ONLY,
                    message = applicationContext.getString(R.string.irc_notice_msg_emoteonly),
                    inputHint = applicationContext.getString(R.string.room_emote)
                )
            }
            else -> null
        }

        chatRestriction.value = restriction

    }

    private fun loadKickInitialRoomStateIfNeeded(channelId: String?, channelLogin: String?, forceRefresh: Boolean = false) {
        if (channelLogin.isNullOrBlank()) {
            return
        }
        if (!forceRefresh && kickInitialRoomStateLoaded && roomState.value != null) {
            return
        }
        kickInitialRoomStateLoaded = true
        val sessionGeneration = chatSessionGeneration
        viewModelScope.launch {
            runCatching { kickRepository.getInitialRoomState(channelLogin, channelId) }.getOrNull()?.let {
                if (sessionGeneration == chatSessionGeneration) {
                    roomState.value = it
                    evaluateChatRestriction(channelLogin, currentChatChannelName)
                }
            }
        }
    }

    private fun buildMutedUserKeys(users: List<com.xtrakick.app.model.ui.MutedChatUser>): Set<String> {
        return buildSet {
            users.forEach { user ->
                user.userId?.trim()?.takeIf { it.isNotEmpty() }?.let { add("id:$it") }
                user.userLogin?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }?.let { add("login:$it") }
                user.userName?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }?.let { add("name:$it") }
            }
        }
    }

    private fun buildAccountMutedUserKeys(users: List<com.xtrakick.app.model.ui.KickMutedUser>): Set<String> {
        return buildSet {
            users.forEach { user ->
                user.id.trim().takeIf { it.isNotEmpty() }?.let { add("id:$it") }
                user.username?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }?.let {
                    add("login:$it")
                    add("name:$it")
                }
            }
        }
    }

    private fun isMutedUser(userId: String?, userLogin: String?, userName: String?): Boolean {
        return isMutedUserByKeys(userId, userLogin, userName, mutedUserKeys) ||
            isMutedUserByKeys(userId, userLogin, userName, accountMutedUserKeys)
    }

    private fun isMutedUserByKeys(
        userId: String?,
        userLogin: String?,
        userName: String?,
        keys: Set<String>,
    ): Boolean {
        if (keys.isEmpty()) return false
        return (!userId.isNullOrBlank() && keys.contains("id:$userId")) ||
            (!userLogin.isNullOrBlank() && keys.contains("login:${userLogin.lowercase(Locale.ROOT)}")) ||
            (!userName.isNullOrBlank() && keys.contains("name:${userName.lowercase(Locale.ROOT)}"))
    }

    internal fun visibleThreadMessage(message: ChatMessage): ChatMessage? {
        if (isMutedMessage(message)) return null
        val visible = applyKnownDeletion(message)
        val quote = visible.reply ?: return visible
        if (isMutedUser(quote.userId, quote.userLogin, quote.userName) || isMessageIdDeleted(quote.threadParentId)) {
            return visible.copyContent(reply = Reply(threadParentId = quote.threadParentId))
        }
        return visible
    }

    private fun isMutedMessage(message: ChatMessage): Boolean {
        return isMutedUser(message.userId, message.userLogin, message.userName)
    }

    private suspend fun rebuildVisibleMessages() {
        synchronized(rawChatMessages) {
            synchronized(chatMessages) {
                chatMessages.clear()
                chatMessages.addAll(rawChatMessages.filterNot(::isMutedMessage))
            }
        }
        refreshMessages.emit(Unit)
    }

    fun startLive(networkLibrary: String?, channelId: String?, channelLogin: String?, channelName: String?, streamId: String?) {
        if (kickChatJob == null && channelLogin != null) {
            messageLimit = applicationContext.prefs().getInt(AppConstants.CHAT_LIMIT, 600)
            this.streamId = streamId
            kickLivePollingFallbackActive = false
            kickInitialRoomStateLoaded = false
            synchronized(channelBadges) {
                channelBadges.clear()
            }
            synchronized(globalBadges) {
                globalBadges.clear()
            }
            currentChatChannelName = channelName
            currentChatChannelLogin = channelLogin
            activeBannerChannelScope = channelLogin.trim().lowercase(Locale.ROOT)
            loadKickUserRelationship(channelLogin, channelName)
            startLiveChat(channelId, channelLogin)
            addChatter(channelName)
            loadEmotes(channelId, channelLogin)
            if (applicationContext.prefs().getBoolean(AppConstants.CHAT_RECENT, true)) {
                loadRecentMessages(networkLibrary, channelLogin, channelId)
            }
            val isLoggedIn = com.xtrakick.app.util.AuthStateHelper.isKickLoggedIn(applicationContext)
            if (isLoggedIn) {
                loadUserEmotes(channelId)
                loadActiveChatters(channelId, channelLogin)
            }
        }
    }

    fun startReplay(
        channelId: String?,
        channelLogin: String?,
        chatUrl: String? = null,
        videoId: String? = null,
        startTime: Int = 0,
        getCurrentPosition: () -> Long?,
        getCurrentSpeed: () -> Float?,
        kickReplayFallback: Boolean = false,
        kickReplayStartTime: String? = null,
        kickReplayUrl: String? = null,
        isClipReplay: Boolean = false,
        isPlaybackPlaying: () -> Boolean = { true },
    ) {
        if (chatReplayManagerLocal == null) {
            cancelChannelPointStateRefresh()
            clearPollState(resetUsedId = true)
            clearPredictionState(resetUsedId = true)
            messageLimit = applicationContext.prefs().getInt(AppConstants.CHAT_LIMIT, 600)
            kickInitialRoomStateLoaded = false
            if (chatUrl == null) {
                synchronized(channelBadges) {
                    channelBadges.clear()
                }
                synchronized(globalBadges) {
                    globalBadges.clear()
                }
            }
            // Replay chat (downloaded VOD or network replay) must not adopt the
            // channel's current LIVE room state — a followers-only notice from today's
            // live stream has no meaning over a past VOD.
            if (chatUrl == null && videoId == null && !kickReplayFallback) {
                loadKickInitialRoomStateIfNeeded(channelId, channelLogin)
            }
            startReplayChat(startTime, chatUrl, getCurrentPosition, getCurrentSpeed, channelId, channelLogin, kickReplayFallback, kickReplayStartTime, kickReplayUrl, isClipReplay, isPlaybackPlaying)
            if (videoId != null || kickReplayFallback) {
                loadEmotes(channelId, channelLogin)
            }
        }
    }

    fun resumeLive(channelId: String?, channelLogin: String?) {
        if (channelLogin != null && autoReconnect && !kickLivePollingFallbackActive && chatReadJob?.isActive != true) {
            val wasDisconnected = lastLiveDisconnectElapsedRealtimeMs > 0L
            val disconnectDurationMs = if (wasDisconnected) {
                SystemClock.elapsedRealtime() - lastLiveDisconnectElapsedRealtimeMs
            } else 0L
            lastLiveDisconnectElapsedRealtimeMs = 0L
            if (wasDisconnected && disconnectDurationMs > LIVE_STALE_RESUME_THRESHOLD_MS) {
                viewModelScope.launch {
                    clearChatMessages()
                    startLiveChat(channelId, channelLogin)
                    if (applicationContext.prefs().getBoolean(AppConstants.CHAT_RECENT, true)) {
                        val networkLibrary = applicationContext.prefs().getString(AppConstants.NETWORK_LIBRARY, "OkHttp")
                        loadRecentMessages(networkLibrary, channelLogin, channelId)
                    }
                }
            } else {
                startLiveChat(channelId, channelLogin)
            }
        }
    }

    fun resumeReplay(
        channelId: String?,
        channelLogin: String?,
        chatUrl: String?,
        startTime: Int,
        getCurrentPosition: () -> Long?,
        getCurrentSpeed: () -> Float?,
        kickReplayFallback: Boolean = false,
        kickReplayStartTime: String? = null,
        kickReplayUrl: String? = null,
        isClipReplay: Boolean = false,
        isPlaybackPlaying: () -> Boolean = { true },
    ) {
        if (kickReplayFallback) {
            val sessionStartTimeMs = kickReplayFallbackStartTimeMs
                ?: kickReplayStartTime?.let { KickApiHelper.parseIso8601DateUTC(it) }
                ?: 0L
            val sessionKey = "$channelId|$sessionStartTimeMs"
            if (kickChatJob?.isActive != true) {
                if (kickReplayFallbackEnabled && kickReplaySessionKey == sessionKey) {
                    val currentPos = kickReplayLastPlaybackPositionMs ?: getCurrentPosition()?.coerceAtLeast(0L)
                    startReplayChatLoad(seekPosition = currentPos, forceNewSession = false)
                } else {
                    startReplayChat(startTime, chatUrl, getCurrentPosition, getCurrentSpeed, channelId, channelLogin, true, kickReplayStartTime, kickReplayUrl, isClipReplay, isPlaybackPlaying)
                }
            }
            return
        }
        if (chatReplayManagerLocal?.isActive == false) {
            startReplayChat(startTime, chatUrl, getCurrentPosition, getCurrentSpeed, channelId, channelLogin, kickReplayFallback, kickReplayStartTime, kickReplayUrl, isClipReplay, isPlaybackPlaying)
        }
    }

    override fun onCleared() {
        cancelChannelPointStateRefresh()
        stopLiveChat()
        stopReplayChat()
        clearPollState(resetUsedId = true)
        clearPredictionState(resetUsedId = true)
    }

    private fun loadEmotes(channelId: String?, channelLogin: String?) {
        channelStvEmoteLoadJob?.cancel()
        nativeEmoteLoadJob?.cancel()
        globalStvEmoteLoadJob?.cancel()
        val normalizedChannelLogin = channelLogin?.trim()?.lowercase(Locale.ROOT)
        if (currentKickEmoteChannelLogin != normalizedChannelLogin) selectedKickEmoteTokens.clear()
        currentKickEmoteChannelLogin = normalizedChannelLogin
        val networkLibrary = applicationContext.prefs().getString(AppConstants.NETWORK_LIBRARY, "OkHttp")
        val animateGifs = applicationContext.prefs().getBoolean(AppConstants.ANIMATED_EMOTES, true)
        val useWebp = applicationContext.prefs().getBoolean(AppConstants.CHAT_USE_WEBP, true)
        synchronized(thirdPartyEmotes) {
            if (chatReplayManagerLocal == null && thirdPartyEmotes.none { it.localData != null }) {
                thirdPartyEmotes.clear()
            }
        }
        kickEmoteGroups.value = emptyList()
        rebuildKickEmoteTokenMap()
        if (!channelLogin.isNullOrBlank()) {
            nativeEmoteLoadJob = viewModelScope.launch {
                suspend fun publish(groups: List<KickRepository.KickEmoteGroup>) {
                    kickEmoteGroups.value = groups
                    val emotes = groups.flatMap { it.emotes }
                    if (emotes.isNotEmpty()) {
                        appendToThirdPartyEmotes(emotes)
                        appendToAutoCompleteList(emotes)
                        appendToAllEmotes(emotes.mapNotNull { it.name })
                        reloadMessages.value = true
                        thirdPartyEmotesUpdated.emit(Unit)
                    }
                    rebuildKickEmoteTokenMap()
                }
                try {
                    val subscriberAccess = async {
                        runCatching { kickRepository.canAccessKickSubscriberEmotes(channelLogin) }.getOrElse {
                            if (it is CancellationException) throw it
                            false
                        }
                    }
                    val publicGroups = kickRepository.loadKickNativeEmoteGroups(channelLogin, includeCurrentChannelSubscriberEmotes = false)
                    publish(publicGroups)
                    if (isKickRecentChatDebugEnabled()) {
                        Log.d("KickRecentChat", "public Kick emote groups channel=$channelLogin count=${publicGroups.size}")
                    }
                    if (subscriberAccess.await()) {
                        val subscriberGroups = kickRepository.loadKickNativeEmoteGroups(channelLogin, includeCurrentChannelSubscriberEmotes = true)
                        if (subscriberGroups != publicGroups) publish(subscriberGroups)
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                }
            }
        }
        synchronized(globalBadges) {
            if (chatReplayManagerLocal == null && globalBadges.none { it.localData != null }) {
                globalBadges.clear()
            }
        }
        synchronized(channelBadges) {
            if (chatReplayManagerLocal == null && channelBadges.none { it.localData != null }) {
                channelBadges.clear()
            }
        }
        if (applicationContext.prefs().getBoolean(AppConstants.CHAT_ENABLE_STV, true)) {
            val saved = savedGlobalStvEmotes
            if (!saved.isNullOrEmpty()) {
                appendToThirdPartyEmotes(saved)
                if (!reloadMessages.value) {
                    reloadMessages.value = true
                }
                viewModelScope.launch {
                    thirdPartyEmotesUpdated.emit(Unit)
                }
                appendToAutoCompleteList(saved)
                appendToAllEmotes(saved.mapNotNull { it.name })
            } else {
                globalStvEmoteLoadJob = viewModelScope.launch {
                    val cached = playerRepository.loadCachedGlobalStvEmotes(useWebp)
                    if (cached.isNotEmpty()) {
                        applyStvEmotes(cached, Emote.GLOBAL_STV)
                        if (isKickRecentChatDebugEnabled()) {
                            Log.d("KickRecentChat", "global 7TV cache emotes=${cached.size}")
                        }
                    }
                    val refreshed = playerRepository.loadGlobalStvEmotes(networkLibrary, useWebp)
                    savedGlobalStvEmotes = refreshed.ifEmpty { cached }
                    if (refreshed.isNotEmpty() && !sameStvEmotes(cached, refreshed)) {
                        applyStvEmotes(refreshed, Emote.GLOBAL_STV)
                    }
                }
            }
            if (!channelId.isNullOrBlank()) {
                channelStvEmoteLoadJob = viewModelScope.launch {
                    val started = SystemClock.elapsedRealtime()
                    val revision = channelStvEmoteRevision
                    val cachedBroadcasterId = channelLogin?.let { kickRepository.getCachedChannel(it)?.userId }
                        ?.toString()?.takeUnless { it == channelId }
                    val cached = playerRepository.loadCachedStvChannelEmotes(channelId, useWebp)
                        ?: cachedBroadcasterId?.let { playerRepository.loadCachedStvChannelEmotes(it, useWebp) }
                    if (cached != null && revision == channelStvEmoteRevision) {
                        applyChannelStvEmotes(cached.first, cached.second)
                        if (isKickRecentChatDebugEnabled()) {
                            Log.d("KickRecentChat", "7TV cache channel=$channelLogin emotes=${cached.second.size} elapsedMs=${SystemClock.elapsedRealtime() - started}")
                        }
                    }
                    val refreshed = loadStvChannelEmotes(networkLibrary, channelId, channelLogin, useWebp)
                    if (revision == channelStvEmoteRevision &&
                        (refreshed.first != null || refreshed.second.isNotEmpty()) &&
                        (cached == null || cached.first != refreshed.first || !sameStvEmotes(cached.second, refreshed.second))
                    ) {
                        applyChannelStvEmotes(refreshed.first, refreshed.second)
                        if (isKickRecentChatDebugEnabled()) {
                            Log.d("KickRecentChat", "7TV refresh channel=$channelLogin emotes=${refreshed.second.size} elapsedMs=${SystemClock.elapsedRealtime() - started}")
                        }
                    }
                }
            }
        }
    }

    private fun sameStvEmotes(cached: List<Emote>, refreshed: List<Emote>): Boolean {
        if (cached.size != refreshed.size) return false
        return cached.indices.all { i ->
            val before = cached[i]
            val after = refreshed[i]
            before.name == after.name && before.url1x == after.url1x && before.url2x == after.url2x &&
                before.url3x == after.url3x && before.url4x == after.url4x && before.format == after.format &&
                before.isAnimated == after.isAnimated && before.isOverlayEmote == after.isOverlayEmote
        }
    }

    private suspend fun applyChannelStvEmotes(setId: String?, emotes: List<Emote>) {
        channelStvEmoteSetId = setId
        applyStvEmotes(emotes, Emote.CHANNEL_STV)
    }

    private suspend fun applyStvEmotes(emotes: List<Emote>, source: Int) {
        synchronized(thirdPartyEmotes) {
            thirdPartyEmotes.removeAll { it.source == source && it.localData == null }
            appendToThirdPartyEmotes(emotes)
        }
        synchronized(autoCompleteList) {
            autoCompleteList.removeAll { it is Emote && it.source == source && it.localData == null }
            appendToAutoCompleteList(emotes)
        }
        appendToAllEmotes(emotes.mapNotNull { it.name })
        reloadMessages.value = true
        thirdPartyEmotesUpdated.emit(Unit)
        StvEmotePrefetcher.prefetch(applicationContext, viewModelScope, emotes)
    }

    private fun appendToAutoCompleteList(items: Collection<Any?>) {
        if (items.isEmpty()) return
        synchronized(autoCompleteList) {
            val existing = autoCompleteList.toHashSet()
            items.forEach {
                if (it != null && existing.add(it)) {
                    autoCompleteList.add(it)
                }
            }
        }
    }

    private fun appendToAllEmotes(names: Collection<String?>) {
        if (names.isEmpty()) return
        synchronized(allEmotes) {
            names.forEach { name ->
                if (!name.isNullOrBlank()) {
                    allEmotes.add(name)
                }
            }
        }
    }

    private fun appendToThirdPartyEmotes(emotes: Collection<Emote>) {
        if (emotes.isEmpty()) return
        synchronized(thirdPartyEmotes) {
            val existingNames = thirdPartyEmotes.mapNotNullTo(hashSetOf()) { it.name }
            var addedAny = false
            for (emote in emotes) {
                val name = emote.name
                if (name != null && existingNames.add(name)) {
                    thirdPartyEmotes.add(emote)
                    addedAny = true
                }
            }
            if (addedAny) {
                thirdPartyEmotes.sortBy { it.source }
            }
        }
    }

    fun getPrimaryKickEmoteGroup(): KickRepository.KickEmoteGroup? {
        val currentLogin = currentKickEmoteChannelLogin ?: return kickEmoteGroups.value.firstOrNull()
        return kickEmoteGroups.value.firstOrNull { group ->
            group.id.equals(currentLogin, ignoreCase = true)
        } ?: kickEmoteGroups.value.firstOrNull()
    }

    fun getCurrentKickEmoteGroup(): KickRepository.KickEmoteGroup? {
        val currentLogin = currentKickEmoteChannelLogin ?: return null
        return kickEmoteGroups.value.firstOrNull { group ->
            group.id.equals(currentLogin, ignoreCase = true)
        }
    }

    fun getSevenTvEmotes(): List<Emote> {
        val personalEmotes = userStvEmoteSetId?.let { setId ->
            synchronized(personalEmoteSets) {
                personalEmoteSets[setId]
            }
        } ?: emptyList()
        return (personalEmotes + synchronized(thirdPartyEmotes) {
            thirdPartyEmotes.filter { it.thirdParty }
        }).distinctBy { it.name }
    }

    fun getEmoteLookupMap(): Map<String, Emote> {
        val userEmotesCopy = synchronized(userEmotes) { userEmotes.toList() }
        return ChatEmotePickerUtils.buildEmoteLookupMap(
            userEmotes = userEmotesCopy,
            kickEmoteGroups = kickEmoteGroups.value,
            sevenTvEmotes = getSevenTvEmotes(),
        )
    }

    fun getResolvedRecentEmotes(recentEmotes: List<RecentEmote>): List<Emote> =
        ChatEmotePickerUtils.resolveRecentEmotes(recentEmotes, getEmoteLookupMap())

    fun getEmotePickerSections(recentEmotes: List<RecentEmote>, query: String): List<EmotePickerSection> =
        ChatEmotePickerUtils.buildEmotePickerSections(
            context = applicationContext,
            resolvedRecentEmotes = if (query.isBlank()) getResolvedRecentEmotes(recentEmotes) else emptyList(),
            kickEmoteGroups = kickEmoteGroups.value,
            currentKickGroup = getCurrentKickEmoteGroup(),
            sevenTvEmotes = getSevenTvEmotes(),
            query = query,
        )

    /**
     * Kick has no per-user emote set endpoint, so this only clears whatever a previous
     * session left behind. The Twitch loader that used to follow was unreachable.
     */
    private fun loadUserEmotes(channelId: String?) {
        synchronized(userEmotes) {
            userEmotes.clear()
        }
        loadedUserEmotes = false
    }

    fun loadRecentEmotes() {
        viewModelScope.launch {
            hasRecentEmotes.value = playerRepository.loadRecentEmotes().isNotEmpty()
        }
    }

    fun pinRecentEmote(name: String) {
        viewModelScope.launch {
            playerRepository.pinRecentEmote(name)
        }
    }

    fun unpinRecentEmote(name: String) {
        viewModelScope.launch {
            playerRepository.unpinRecentEmote(name)
        }
    }

    fun movePinnedEmoteToFront(name: String) {
        viewModelScope.launch {
            playerRepository.movePinnedEmoteToFront(name)
        }
    }

    fun removeRecentEmote(name: String) {
        viewModelScope.launch {
            playerRepository.removeRecentEmote(name)
        }
    }

    fun clearUnpinnedRecentEmotes() {
        viewModelScope.launch {
            playerRepository.clearUnpinnedRecentEmotes()
        }
    }

    fun getEmoteBytes(chatUrl: String, localData: Pair<Long, Int>): ByteArray? {
        if (localData.first < 0 || localData.second !in 1..(8 * 1024 * 1024)) {
            return null
        }
        return runCatching {
            (if (chatUrl.toUri().scheme == ContentResolver.SCHEME_CONTENT) {
                applicationContext.contentResolver.openInputStream(chatUrl.toUri())?.bufferedReader()
            } else {
                FileInputStream(File(chatUrl)).bufferedReader()
            })?.use { fileReader ->
                val buffer = CharArray(localData.second)
                var remaining = localData.first
                while (remaining > 0) {
                    val skipped = fileReader.skip(remaining)
                    if (skipped > 0) remaining -= skipped
                    else if (fileReader.read() == -1) return null
                    else remaining--
                }
                var offset = 0
                while (offset < buffer.size) {
                    val count = fileReader.read(buffer, offset, buffer.size - offset)
                    if (count == -1) return null
                    offset += count
                }
                Base64.decode(buffer.concatToString(), Base64.NO_WRAP or Base64.NO_PADDING)
            }
        }.getOrNull()
    }

    fun reloadEmotes(channelId: String?, channelLogin: String?) {
        savedGlobalBadges = null
        savedGlobalStvEmotes = null
        // An explicit reload must refetch 7TV, not replay the memory cache's
        // 6h global / 60min channel TTLs.
        playerRepository.clearStvMemoryCache()
        loadEmotes(channelId, channelLogin)
    }

    fun loadRecentMessages(networkLibrary: String?, channelLogin: String, channelId: String?): Job {
        recentMessagesJob?.cancel()
        val preloadScope = normalizeChannelScope(channelLogin, channelId)
        val (expectedAccountKey, preloadStartRevision) = synchronized(ownIdentityLock) {
            currentOwnIdentityAccountKey() to ownIdentityRevision
        }
        return viewModelScope.launch {
            val debugKickRealtimeChat = isKickRecentChatDebugEnabled()
            try {
                val list = if (!channelId.isNullOrBlank()) {
                    val kickMessageSources = resolveKickMessageSources(channelId, channelLogin)
                    if (debugKickRealtimeChat) {
                        Log.d("KickRecentChat", "preload start channelId=$channelId channelLogin=$channelLogin sources=$kickMessageSources")
                    }
                    val verifiedSource = kickRepository.getCachedChannel(channelLogin)?.id?.toString()
                    val liveHistorySources = verifiedSource?.let { listOf(it) } ?: kickMessageSources.distinct()
                    if (debugKickRealtimeChat) {
                        Log.d(
                            "KickRecentChat",
                            "preload live history primary channelId=$channelId channelLogin=$channelLogin sources=$liveHistorySources"
                        )
                    }
                    val fetchedMessages = fetchKickLiveHistoryMessages(
                        messageSources = liveHistorySources,
                        channelId = channelId,
                        channelLogin = channelLogin,
                        acceptVerifiedEmpty = true,
                    ) ?: run {
                        if (debugKickRealtimeChat) {
                            Log.d(
                                "KickRecentChat",
                                "preload recent fallback channelId=$channelId channelLogin=$channelLogin sources=$kickMessageSources"
                            )
                        }
                        fetchKickMessages(
                            messageSources = liveHistorySources,
                            channelId = channelId,
                            channelLogin = channelLogin
                        ).ifEmpty {
                            val historyStartTime = formatIso8601Utc(
                                System.currentTimeMillis() - 5L * 60L * 1000L
                            )
                            if (debugKickRealtimeChat) {
                                Log.d("KickRecentChat", "preload history fallback channelId=$channelId channelLogin=$channelLogin start=$historyStartTime")
                            }
                            fetchKickHistoryMessages(
                                messageSources = kickMessageSources,
                                startTime = historyStartTime,
                                channelId = channelId,
                                channelLogin = channelLogin,
                                debugPhase = "live_preload",
                                maxPages = 2
                            )
                        }
                    }
                    val displayMessages = buildKickDisplayMessages(fetchedMessages)
                    if (debugKickRealtimeChat) {
                        Log.w(
                            "KickRecentChat",
                            "preload result channelId=$channelId channelLogin=$channelLogin fetched=${fetchedMessages.size} display=${displayMessages.size}"
                        )
                    }
                    if (debugKickRealtimeChat) {
                        Log.d(
                            "KickRecentChat",
                            "sources=$kickMessageSources fetched=${fetchedMessages.size} display=${displayMessages.size} channelId=$channelId channelLogin=$channelLogin"
                        )
                    }
                    displayMessages.lastOrNull { !it.isReply && isOwnChatIdentityMessage(it) }?.let { ownMsg ->
                        cacheOwnIdentityFromMessage(
                            message = ownMsg,
                            channelScope = preloadScope,
                            fromHistory = true,
                            expectedAccountKey = expectedAccountKey,
                            expectedRevision = preloadStartRevision,
                        )
                    }
                    displayMessages
                        .onEach { message ->
                            if (!message.isReply) {
                                message.id?.let { id ->
                                    synchronized(kickMessageIds) {
                                        kickMessageIds.add(id)
                                    }
                                }
                            }
                        }
                        .toMutableList()
                } else emptyList()
                if (list.isNotEmpty()) {
                    synchronized(rawChatMessages) {
                        val left = messageLimit - rawChatMessages.size
                        if (left > 0) {
                            val items = list.takeLast(left)
                            rawChatMessages.addAll(0, items)
                            val visibleItems = items.filterNot(::isMutedMessage)
                            synchronized(chatMessages) {
                                chatMessages.addAll(0, visibleItems)
                                Pair(visibleItems, chatMessages.lastIndex)
                            }
                        } else null
                    }.let {
                        if (it != null && it.first.isNotEmpty()) {
                            if (debugKickRealtimeChat) {
                                Log.w(
                                    "KickRecentChat",
                                    "preload emit channelId=$channelId channelLogin=$channelLogin added=${it.first.size} total=${synchronized(chatMessages) { chatMessages.size }}"
                                )
                            }
                            if (debugKickRealtimeChat) {
                                Log.d(
                                    "KickRecentChat",
                                    "emit added=${it.first.size} lastIndex=${it.second} total=${synchronized(chatMessages) { chatMessages.size }}"
                                )
                            }
                            addMessages.emit(it)
                        }
                    }
                } else if (debugKickRealtimeChat) {
                    Log.d("KickRecentChat", "no recent messages emitted for channelId=$channelId channelLogin=$channelLogin")
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (debugKickRealtimeChat) {
                    Log.w("KickRecentChat", "loadRecentMessages failed channelId=$channelId channelLogin=$channelLogin", e)
                }
            }
        }.also { recentMessagesJob = it }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun clearAddMessagesReplay() {
        addMessages.resetReplayCache()
    }

    private suspend fun resolveKickMessageSources(channelId: String, channelLogin: String): List<String> {
        val channel = runCatching { kickRepository.getChannel(channelLogin) }.getOrNull()
            ?: runCatching { kickRepository.getChannel(channelId) }.getOrNull()
        val resolvedChatroomIds = linkedSetOf<String>().apply {
            getCachedKickRealtimeChatroomId(channelId, channelLogin)?.let(::add)
            if (channel?.id == null) {
                runCatching { kickRepository.resolveDedicatedChatroomCandidates(channelLogin) }.getOrNull().orEmpty().forEach(::add)
            }
            kickRepository.getChatroomId(channel ?: return@apply)?.takeIf { it.isNotBlank() }?.let(::add)
        }
        return LinkedHashSet<String>().apply {
            channel?.id?.toString()?.takeIf { it.isNotBlank() }?.let(::add)
            getCachedKickPreferredMessageSource(channelId, channelLogin)?.let(::add)
            addAll(resolvedChatroomIds)
            channel?.userId?.toString()?.takeIf { it.isNotBlank() }?.let(::add)
            channel?.user?.id?.toString()?.takeIf { it.isNotBlank() }?.let(::add)
            add(channelId)
            add(channelLogin)
        }.filter { it.isNotBlank() }
    }

    private fun getKickRealtimeChatroomPreferenceKeys(channelId: String?, channelLogin: String?): List<String> {
        return buildList {
            channelId?.trim()?.takeIf { it.isNotBlank() }?.let { add("$kickRealtimeChatroomIdPrefix:id:${it.lowercase(Locale.ROOT)}") }
            channelLogin?.trim()?.takeIf { it.isNotBlank() }?.let { add("$kickRealtimeChatroomIdPrefix:login:${it.lowercase(Locale.ROOT)}") }
        }
    }

    private fun getCachedKickRealtimeChatroomId(channelId: String?, channelLogin: String?): String? {
        val prefs = applicationContext.prefs()
        return getKickRealtimeChatroomPreferenceKeys(channelId, channelLogin)
            .asSequence()
            .mapNotNull { key -> prefs.getString(key, null)?.trim() }
            .firstOrNull { it.isNotBlank() }
    }

    private fun cacheKickRealtimeChatroomId(chatroomId: String, channelId: String?, channelLogin: String?) {
        val normalizedChatroomId = chatroomId.trim()
        if (normalizedChatroomId.isBlank()) {
            return
        }
        val keys = getKickRealtimeChatroomPreferenceKeys(channelId, channelLogin)
        if (keys.isEmpty()) {
            return
        }
        applicationContext.prefs().edit().apply {
            keys.forEach { key -> putString(key, normalizedChatroomId) }
        }.apply()
    }

    private fun getKickMessageSourcePreferenceKeys(channelId: String?, channelLogin: String?): List<String> {
        return buildList {
            channelId?.trim()?.takeIf { it.isNotBlank() }?.let { add("$kickPreferredMessageSourcePrefix:id:${it.lowercase(Locale.ROOT)}") }
            channelLogin?.trim()?.takeIf { it.isNotBlank() }?.let { add("$kickPreferredMessageSourcePrefix:login:${it.lowercase(Locale.ROOT)}") }
        }
    }

    private fun getCachedKickPreferredMessageSource(channelId: String?, channelLogin: String?): String? {
        val prefs = applicationContext.prefs()
        return getKickMessageSourcePreferenceKeys(channelId, channelLogin)
            .asSequence()
            .mapNotNull { key -> prefs.getString(key, null)?.trim() }
            .firstOrNull { it.isNotBlank() }
    }

    private fun cacheKickPreferredMessageSource(source: String, channelId: String?, channelLogin: String?) {
        val normalizedSource = source.trim()
        if (normalizedSource.isBlank()) {
            return
        }
        val keys = getKickMessageSourcePreferenceKeys(channelId, channelLogin)
        if (keys.isEmpty()) {
            return
        }
        val prefs = applicationContext.prefs()
        prefs.edit().apply {
            keys.forEach { key -> putString(key, normalizedSource) }
        }.apply()
    }

    private suspend fun resolveKickRealtimeChatroomId(
        channelId: String,
        channelLogin: String,
        confirmedChatroomId: String? = null,
    ): String {
        val login = channelLogin.trim().lowercase(Locale.ROOT)
        val verifiedKey = if (login.isNotEmpty()) "login:$login" else "id:$channelId"
        if (confirmedChatroomId != null) {
            verifiedKickChatroomIds[verifiedKey] = SystemClock.elapsedRealtime() to confirmedChatroomId
            cacheKickRealtimeChatroomId(confirmedChatroomId, channelId, channelLogin)
            return confirmedChatroomId
        }
        verifiedKickChatroomIds[verifiedKey]?.let { (verifiedAt, id) ->
            if (SystemClock.elapsedRealtime() - verifiedAt <= 5 * 60_000L) return id
        }
        val cached = getCachedKickRealtimeChatroomId(channelId, channelLogin)
        val fresh = runCatching { kickRepository.resolveDedicatedChatroomCandidates(channelLogin) }.getOrNull().orEmpty().firstOrNull()
            ?: runCatching { kickRepository.resolveDedicatedChatroomCandidates(channelId) }.getOrNull().orEmpty().firstOrNull()
            ?: runCatching { kickRepository.getChannel(channelLogin) }.getOrNull()?.let(kickRepository::getChatroomId)
        // Prefer a freshly resolved dedicated chatroom id: a cached value may be a
        // poisoned fallback (channel/user id cached after a transient failure).
        // Subscribing to chatrooms.{channelId}.v2 yields zero messages (e.g. Asmongold
        // channel 13809 vs chatroom 13808), which presents as "no incoming chat"
        // on one device while another device with a correct cache works fine.
        val resolvedChatroomId = fresh?.takeIf { it.isNotBlank() }
            ?: cached?.takeIf { it.isNotBlank() && !it.equals(channelId, ignoreCase = true) }
            ?: cached?.takeIf { it.isNotBlank() }
            ?: channelId
        cacheKickRealtimeChatroomId(resolvedChatroomId, channelId, channelLogin)
        return resolvedChatroomId
    }

    private suspend fun resolveKickBroadcasterUserId(channelId: String?, channelLogin: String?): Long? {
        val channelIdValue = channelId?.trim().takeUnless { it.isNullOrBlank() }
        val channelLoginValue = channelLogin?.trim().takeUnless { it.isNullOrBlank() }
        val candidates = linkedSetOf<String>().apply {
            channelLoginValue?.let(::add)
            channelIdValue?.let(::add)
        }
        candidates.forEach { candidate ->
            kickBroadcasterUserIds[candidate]?.let { return it }
            val resolved = try {
                kickRepository.getChannel(candidate).let { it.userId ?: it.user?.id }
            } catch (_: Exception) {
                null
            }
            if (resolved != null) {
                kickBroadcasterUserIds[candidate] = resolved
                channelIdValue?.let { kickBroadcasterUserIds[it] = resolved }
                channelLoginValue?.let { kickBroadcasterUserIds[it] = resolved }
                return resolved
            }
        }
        return null
    }

    private suspend fun getKickAccessTokenForChatSend(
        forceRefresh: Boolean = false,
        expectedAccessToken: String? = null,
        propagateFailure: Boolean = false,
    ): String? {
        if (AuthStateHelper.isKickGoogleSession(applicationContext)) {
            if (forceRefresh) {
                return null
            }
            val token = applicationContext.tokenPrefs().getString(AppConstants.KICK_ACCESS_TOKEN, null)
                ?.trim()
                ?.takeIf { it.isNotBlank() }
            if (token.isNullOrBlank() && propagateFailure) {
                throw KickAuthRequestException.HttpFailure(401, synthetic = true)
            }
            return token
        }
        val networkLibrary = applicationContext.prefs().getString(AppConstants.NETWORK_LIBRARY, "OkHttp")
        val headers = kickRepository.getKickPublicApiHeadersWithRefresh(
            networkLibrary = networkLibrary,
            forceRefresh = forceRefresh,
            expectedAccessToken = expectedAccessToken,
            propagateFailure = propagateFailure,
        )
        return headers[AppConstants.HEADER_TOKEN]
            ?.removePrefix("Bearer ")
            ?.trim()
            ?.takeIf { it.isNotBlank() }
    }

    private suspend fun loadStvChannelEmotes(networkLibrary: String?, channelId: String, channelLogin: String?, useWebp: Boolean): Pair<String?, List<Emote>> {
        val broadcasterId = resolveKickBroadcasterUserId(channelId, channelLogin)?.toString()
        val candidates = LinkedHashSet<String>().apply {
            broadcasterId?.let(::add)
            channelId.trim().takeIf { it.isNotBlank() }?.let(::add)
            // 7TV's /v3/users/KICK/{id} endpoint indexes numeric Kick IDs; only fall back
            // to the channel slug when no numeric candidate is available.
            if (none { it.all(Char::isDigit) }) {
                channelLogin?.trim()?.takeIf { it.isNotBlank() }?.let(::add)
            }
        }
        for (candidate in candidates) {
            val result = playerRepository.loadStvEmotes(
                networkLibrary, candidate, useWebp,
                preferGraphQl = candidate == broadcasterId,
                cacheChannelId = channelId,
                useDiskFallback = false,
            )
            if (result.first != null || result.second.isNotEmpty()) return result
        }
        return playerRepository.loadCachedStvChannelEmotes(channelId, useWebp) ?: (null to emptyList())
    }

    private fun addKickInlineEmotes(rawMessage: String?): Boolean {
        if (rawMessage.isNullOrBlank()) return false
        val parsed = KICK_INLINE_EMOTE_REGEX.findAll(rawMessage).mapNotNull { match ->
            val id = match.groupValues.getOrNull(1)?.trim()
            val name = match.groupValues.getOrNull(2)?.trim()
            if (!id.isNullOrBlank() && !name.isNullOrBlank()) {
                Emote(
                    name = name,
                    kickId = id,
                    url1x = "https://files.kick.com/emotes/${id}/fullsize",
                    url2x = "https://files.kick.com/emotes/${id}/fullsize",
                    url3x = "https://files.kick.com/emotes/${id}/fullsize",
                    url4x = "https://files.kick.com/emotes/${id}/fullsize",
                    format = "gif",
                    isAnimated = true
                )
            } else null
        }.toList()
        if (parsed.isEmpty()) return false
        var added = false
        synchronized(thirdPartyEmotes) {
            val existingNames = thirdPartyEmotes.mapNotNull { it.name }.toHashSet()
            parsed.forEach { emote ->
                val name = emote.name
                if (name != null && existingNames.add(name)) {
                    thirdPartyEmotes.add(emote)
                    added = true
                }
            }
        }
        return added
    }

    fun rememberSelectedKickEmote(name: String, id: String?) {
        val numericId = id?.toLongOrNull()?.takeIf { it > 0 } ?: return
        if (name.isBlank() || name.any { it.isWhitespace() || it in "[]:" }) return
        selectedKickEmoteTokens[name] = "[emote:$numericId:$name]"
        rebuildKickEmoteTokenMap()
    }

    private fun rebuildKickEmoteTokenMap() {
        val combined = HashMap<String, String>()
        kickEmoteGroups.value.forEach { group ->
            group.emotes.forEach { emote ->
                if (!emote.thirdParty) {
                    val name = emote.name?.takeIf { it.isNotBlank() } ?: return@forEach
                    val id = emote.kickId?.toLongOrNull()?.takeIf { it > 0 } ?: return@forEach
                    combined.putIfAbsent(name, "[emote:$id:$name]")
                }
            }
        }
        combined.putAll(selectedKickEmoteTokens)
        kickEmoteTokenMap = combined
    }

    private data class KickClipEmitStats(
        val total: Int,
        val emitted: Int,
        val deduped: Int,
    )

    private data class KickClipQueueStats(
        val total: Int,
        val queued: Int,
        val alreadyEmitted: Int,
        val alreadyQueued: Int,
    )

    private data class KickRealtimeMessage(
        val eventName: String?,
        val message: KickMessage,
        val aiModerated: Boolean = false,
    )

    private fun isKickReplayChatDebugEnabled(): Boolean {
        return BuildConfig.DEBUG && applicationContext.prefs().getBoolean(AppConstants.DEBUG_KICK_CLIP_CHAT, false)
    }

    private fun isKickRecentChatDebugEnabled(): Boolean {
        if (!BuildConfig.DEBUG) {
            return false
        }
        val prefs = applicationContext.prefs()
        return prefs.getBoolean(AppConstants.DEBUG_KICK_REALTIME_CHAT, false) || prefs.getBoolean(AppConstants.DEBUG_KICK_CLIP_CHAT, false)
    }

    private inline fun logKickReplayChat(stage: String, sessionKey: String?, message: () -> String) {
        if (!isKickReplayChatDebugEnabled()) return
        Log.i(kickReplayChatDebugTag, "stage=$stage session=${sessionKey ?: "-"} ${message()}")
    }

    private fun messageRangeSummary(messages: List<ChatMessage>): String {
        if (messages.isEmpty()) return "range=empty"
        return "range=${messages.firstOrNull()?.timestamp ?: "null"}..${messages.lastOrNull()?.timestamp ?: "null"}"
    }

    private fun kickMessageKey(message: ChatMessage): String {
        if (message.isReply) {
            val parentId = message.replyParent?.id ?: message.reply?.threadParentId
            return "reply:${parentId ?: "unknown"}:${message.reply?.userLogin}:${message.reply?.message}"
        }
        return message.id ?: "${message.timestamp}:${message.userName}:${message.message}"
    }

    private fun findReplyParentMessage(reply: Reply?, additionalMessages: List<ChatMessage> = emptyList()): ChatMessage? {
        val threadParentId = reply?.threadParentId?.takeIf { it.isNotBlank() } ?: return null
        return additionalMessages
            .asReversed()
            .firstOrNull { !it.isReply && it.id == threadParentId }
            ?: synchronized(chatMessages) {
                chatMessages
                    .asReversed()
                    .firstOrNull { !it.isReply && it.id == threadParentId }
            }
    }

    private fun buildReplyPreviewMessage(
        message: ChatMessage,
        additionalMessages: List<ChatMessage> = emptyList(),
        replyParent: ChatMessage? = findReplyParentMessage(message.reply, additionalMessages),
    ): ChatMessage? {
        val reply = message.reply?.takeIf { !it.threadParentId.isNullOrBlank() } ?: return null
        val previewMessage = replyParent?.message ?: reply.message ?: replyParent?.systemMsg ?: return null
        val previewEmotes = replyParent?.emotes ?: reply.emotes
        val effectiveReplyParent = replyParent ?: ChatMessage(
            id = reply.threadParentId,
            userId = reply.userId,
            userLogin = reply.userLogin,
            userName = reply.userName,
            message = previewMessage,
            emotes = previewEmotes,
            timestamp = message.timestamp,
        )
        if (isMutedMessage(effectiveReplyParent) || isMessageIdDeleted(reply.threadParentId)) return null
        val previewReply = Reply(
            threadParentId = reply.threadParentId,
            userId = effectiveReplyParent.userId,
            userLogin = effectiveReplyParent.userLogin,
            userName = effectiveReplyParent.userName,
            message = previewMessage,
            emotes = previewEmotes,
        )
        return ChatMessage(
            reply = previewReply,
            isReply = true,
            replyParent = effectiveReplyParent,
            emotes = previewEmotes,
            timestamp = message.timestamp,
            fullMsg = message.fullMsg
        )
    }

    private fun buildKickDisplayMessages(messages: List<ChatMessage>): List<ChatMessage> {
        val parentsById = LinkedHashMap<String, ChatMessage>()
        synchronized(chatMessages) {
            for (msg in chatMessages) {
                val id = msg.id
                if (!msg.isReply && id != null) {
                    parentsById[id] = msg
                }
            }
        }
        for (msg in messages) {
            val id = msg.id
            if (!msg.isReply && id != null) {
                parentsById[id] = msg
            }
        }
        return buildList {
            messages.forEach { message ->
                buildReplyPreviewMessage(message, replyParent = parentsById[message.reply?.threadParentId])?.let(::add)
                add(message)
            }
        }
    }

    private fun resetKickReplayPendingQueue() {
        kickReplayPendingMessages.clear()
        kickReplayPendingKeys.clear()
        kickReplayBucketCounts.clear()
        kickReplayPacingBucketMs = null
        kickReplayPacingPerTick = 1
        kickReplayQueuedThroughMs = null
    }

    private fun kickReplayPerTickForBucket(bucketTimestampMs: Long): Int {
        val bucketSize = kickReplayBucketCounts[bucketTimestampMs] ?: 0
        return ChatReplayPacing.perTickRelease(bucketSize, kickReplayEmitIntervalMs)
    }

    private fun queueKickReplayMessages(messages: List<ChatMessage>, section: ReplayTimeline.Section): KickClipQueueStats {
        var queued = 0
        var alreadyEmitted = 0
        var alreadyQueued = 0
        messages.forEach { message ->
            if (message.timestamp != null && !section.accepts(message.timestamp)) {
                return@forEach
            }
            val key = kickMessageKey(message)
            val seen = synchronized(kickMessageIds) { kickMessageIds.contains(key) }
            if (seen) {
                alreadyEmitted += 1
                return@forEach
            }
            if (!kickReplayPendingKeys.add(key)) {
                alreadyQueued += 1
                return@forEach
            }
            kickReplayPendingMessages.offer(message)
            message.timestamp?.let { timestamp ->
                kickReplayBucketCounts[timestamp] = (kickReplayBucketCounts[timestamp] ?: 0) + 1
                if (timestamp > (kickReplayQueuedThroughMs ?: Long.MIN_VALUE)) {
                    kickReplayQueuedThroughMs = timestamp
                }
            }
            queued += 1
        }
        return KickClipQueueStats(
            total = messages.size,
            queued = queued,
            alreadyEmitted = alreadyEmitted,
            alreadyQueued = alreadyQueued
        )
    }

    private suspend fun emitDueKickReplayMessages(cutoffTimestampMs: Long, replayStartTimeMs: Long): KickClipEmitStats {
        if (kickReplayPendingMessages.isEmpty()) {
            return KickClipEmitStats(total = 0, emitted = 0, deduped = 0)
        }
        // Kick reports comment times as whole seconds, so every message from the same second falls
        // due on the same tick. Releasing the whole bucket at once is what made replay lurch a
        // screenful at a time and scroll most of it past unread; spread it over the ticks that
        // cover that second instead. Buckets more than kickReplayCatchupThresholdMs behind the
        // playhead are a backlog from a preload or seek and still go out smoothly paced.
        val headTimestamp = kickReplayPendingMessages.peek()?.timestamp
        val paced = headTimestamp != null &&
            cutoffTimestampMs - headTimestamp <= kickReplayCatchupThresholdMs
        val perTick = if (paced) {
            if (headTimestamp != kickReplayPacingBucketMs) {
                kickReplayPacingBucketMs = headTimestamp
                kickReplayPacingPerTick = kickReplayPerTickForBucket(headTimestamp)
            }
            kickReplayPacingPerTick
        } else {
            kickReplayBacklogReleasePerTick
        }

        val due = mutableListOf<ChatMessage>()
        while (kickReplayPendingMessages.isNotEmpty() && due.size < perTick) {
            val next = kickReplayPendingMessages.peek() ?: break
            val nextTimestamp = next.timestamp
            if (nextTimestamp != null && nextTimestamp > cutoffTimestampMs) {
                break
            }
            // Deliberately not stopping at a bucket boundary. Doing that drained a second in
            // about six ticks and then idled until the next second came into range, which read
            // as a pause on every cycle. Flowing straight into the next eligible bucket keeps
            // the stream continuous; the release rate is re-derived below when the bucket
            // changes, so a busier second still gets a bigger allowance.
            if (paced && nextTimestamp != null && nextTimestamp != kickReplayPacingBucketMs) {
                kickReplayPacingBucketMs = nextTimestamp
                kickReplayPacingPerTick = kickReplayPerTickForBucket(nextTimestamp)
            }
            kickReplayPendingMessages.poll()
            nextTimestamp?.let { timestamp ->
                val remaining = (kickReplayBucketCounts[timestamp] ?: 1) - 1
                if (remaining == 0) kickReplayBucketCounts.remove(timestamp) else kickReplayBucketCounts[timestamp] = remaining
            }
            kickReplayPendingKeys.remove(kickMessageKey(next))
            due += next
        }
        if (due.isEmpty()) {
            return KickClipEmitStats(total = 0, emitted = 0, deduped = 0)
        }
        return emitKickMessages(due, replayStartTimeMs)
    }

    private fun mapKickMessages(rawMessages: List<KickMessage>, chatScopeId: String? = null): List<ChatMessage> {
        val nameDisplay = applicationContext.prefs().getString(AppConstants.UI_NAME_DISPLAY, "1")
        val showClearMsg = applicationContext.prefs().getBoolean(AppConstants.CHAT_SHOW_CLEARMSG, true)
        val showClearChat = applicationContext.prefs().getBoolean(AppConstants.CHAT_SHOW_CLEARCHAT, true)
        val mappedMessages = mutableListOf<ChatMessage>()
        rawMessages.forEach { rawMessage ->
            val chatMessage = kickRepository.toChatMessage(rawMessage, chatScopeId = chatScopeId)
            when {
                kickRepository.isKickSingleMessageDelete(rawMessage) -> {
                    if (!showClearMsg) {
                        return@forEach
                    }
                    val targetId = kickRepository.getKickModerationTargetMessageId(rawMessage)
                    val deletedMessageIndex = targetId?.let { id -> mappedMessages.indexOfLast { matchesTargetMessageId(it.id, id) } } ?: -1
                    val deletedMessage = when {
                        deletedMessageIndex != -1 -> createDeletedMessage(mappedMessages[deletedMessageIndex]).also { mappedMessages[deletedMessageIndex] = it }
                        else -> targetId?.let { id ->
                            synchronized(chatMessages) {
                                chatMessages.findLast { matchesTargetMessageId(it.id, id) }
                            }
                        }
                    }
                    if (deletedMessageIndex != -1) {
                        return@forEach
                    }
                    val hasUserOrContent = !chatMessage.userName.isNullOrBlank() ||
                        !chatMessage.userLogin.isNullOrBlank() ||
                        !chatMessage.message.isNullOrBlank()
                    if (deletedMessage != null) {
                        mappedMessages += getClearMessage(chatMessage, deletedMessage, nameDisplay)
                    } else if (hasUserOrContent) {
                        mappedMessages += getClearMessage(chatMessage, null, nameDisplay)
                    }
                }
                chatMessage.msgId == "kick_moderation" -> {
                    if (showClearChat) {
                        mappedMessages += chatMessage
                    }
                }
                !chatMessage.message.isNullOrBlank() || !chatMessage.systemMsg.isNullOrBlank() -> {
                    mappedMessages += chatMessage
                }
            }
        }
        return mappedMessages
    }

    private suspend fun fetchKickMessages(
        messageSources: List<String>,
        channelId: String? = null,
        channelLogin: String? = null
    ): List<ChatMessage> {
        val debugKickRealtimeChat = BuildConfig.DEBUG && applicationContext.prefs().getBoolean(AppConstants.DEBUG_KICK_REALTIME_CHAT, false)
        val resolvedScope = currentKickChatroomId ?: channelLogin?.let { "login:$it" } ?: channelId?.let { "channel:$it" }
        for (source in messageSources) {
            try {
                val response = kickRepository.getRecentMessages(source)
                val rawMessages = response.messages
                val rawCount = rawMessages.size
                val messages = mapKickMessages(rawMessages, resolvedScope ?: source)
                    .sortedBy { it.timestamp }
                if (debugKickRealtimeChat) {
                    Log.d("KickRecentChat", "source=$source rawCount=$rawCount mappedCount=${messages.size}")
                }
                if (rawCount == 0) {
                    continue
                }
                var newKickEmotesAdded = false
                messages.forEach { message ->
                    if (addKickInlineEmotes(message.fullMsg)) {
                        newKickEmotesAdded = true
                    }
                }
                if (newKickEmotesAdded) {
                    synchronized(thirdPartyEmotes) {
                        thirdPartyEmotes.sortBy { it.source }
                    }
                    if (!reloadMessages.value) {
                        reloadMessages.value = true
                    }
                    thirdPartyEmotesUpdated.emit(Unit)
                }
                if (messages.isNotEmpty()) {
                    cacheKickPreferredMessageSource(source, channelId, channelLogin)
                    return messages
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (debugKickRealtimeChat) {
                    Log.d("KickRecentChat", "source=$source fetch failed", e)
                }
            }
        }
        return emptyList()
    }

    private suspend fun fetchKickHistoryMessages(
        messageSources: List<String>,
        startTime: String,
        channelId: String? = null,
        channelLogin: String? = null,
        debugSessionKey: String? = null,
        debugPhase: String = "timeline",
        maxPages: Int = 1,
        throwOnTotalFailure: Boolean = false,
        initialCursor: String? = null,
        minTimestampMs: Long? = null,
    ): List<ChatMessage> {
        var lastError: Exception? = null
        var hadSuccessfulResponse = false
        for (source in messageSources) {
            try {
                val collected = mutableListOf<ChatMessage>()
                var newKickEmotesAdded = false
                var cursor: String? = initialCursor
                var page = 0
                val seenCursors = mutableSetOf<String>()
                do {
                    val requestCursor = cursor
                    val requestId = kickReplayChatRequestSeq.incrementAndGet()
                    logKickReplayChat(
                        stage = "request",
                        sessionKey = debugSessionKey
                    ) {
                        "id=$requestId phase=$debugPhase source=$source startTime=$startTime cursor=${requestCursor ?: "-"} page=${page + 1}"
                    }
                    val response = kickRepository.getChatHistory(source, startTime, requestCursor)
                    hadSuccessfulResponse = true
                    val rawMessages = response.messages
                    val rawCount = rawMessages.size
                    val messages = mapKickMessages(rawMessages, currentKickChatroomId ?: currentChatChannelLogin?.let { "login:$it" } ?: "channel:$source")
                        .sortedBy { it.timestamp }
                    logKickReplayChat(
                        stage = "response",
                        sessionKey = debugSessionKey
                    ) {
                        "id=$requestId phase=$debugPhase source=$source raw=$rawCount mapped=${messages.size} cursor=${response.cursor ?: "-"} page=${page + 1} ${messageRangeSummary(messages)}"
                    }
                    messages.forEach { message ->
                        if (addKickInlineEmotes(message.fullMsg)) {
                            newKickEmotesAdded = true
                        }
                    }
                    collected += messages
                    cursor = response.cursor?.takeIf { it.isNotBlank() && it != requestCursor && seenCursors.add(it) }
                    page += 1
                } while (shouldFetchKickHistoryPage(cursor, minTimestampMs) && page < maxPages && collected.size < kickReplayPreloadMaxMessages)
                if (newKickEmotesAdded) {
                    synchronized(thirdPartyEmotes) {
                        thirdPartyEmotes.sortBy { it.source }
                    }
                    if (!reloadMessages.value) {
                        reloadMessages.value = true
                    }
                    thirdPartyEmotesUpdated.emit(Unit)
                }
                val dedupedMessages = collected
                    .distinctBy(::kickMessageKey)
                    .sortedBy { it.timestamp }
                if (dedupedMessages.isNotEmpty()) {
                    cacheKickPreferredMessageSource(source, channelId, channelLogin)
                    return dedupedMessages
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                logKickReplayChat(
                    stage = "request_error",
                    sessionKey = debugSessionKey
                ) {
                    "phase=$debugPhase source=$source error=${e::class.java.simpleName}:${e.message}"
                }
                lastError = e
            }
        }
        if (hadSuccessfulResponse || !throwOnTotalFailure) {
            return emptyList()
        }
        if (lastError != null) {
            throw lastError
        }
        return emptyList()
    }

    private suspend fun fetchKickPreloadHistoryMessages(
        messageSources: List<String>,
        playbackTimestampMs: Long,
        channelId: String,
        channelLogin: String,
        debugSessionKey: String,
        maxPages: Int,
    ): List<ChatMessage> {
        val syntheticCursor = (playbackTimestampMs * 1000L).toString()
        var messages = filterKickPreloadMessages(
            fetchKickHistoryMessages(
                messageSources = messageSources,
                startTime = "",
                channelId = channelId,
                channelLogin = channelLogin,
                debugSessionKey = debugSessionKey,
                debugPhase = "preload_fast",
                maxPages = maxPages,
                initialCursor = syntheticCursor,
                minTimestampMs = playbackTimestampMs - kickReplayPreloadWindowMs,
            ),
            playbackTimestampMs = playbackTimestampMs,
            maxMessages = kickReplayPreloadMaxMessages
        )

        if (messages.isEmpty()) {
            val fallbackStartTime = formatIso8601Utc((playbackTimestampMs - kickReplayPreloadWindowMs).coerceAtLeast(0L))
            logKickReplayChat(stage = "preload_fast_fallback", sessionKey = debugSessionKey) {
                "fallback to startTime=$fallbackStartTime"
            }
            messages = filterKickPreloadMessages(
                fetchKickHistoryMessages(
                    messageSources = messageSources,
                    startTime = fallbackStartTime,
                    channelId = channelId,
                    channelLogin = channelLogin,
                    debugSessionKey = debugSessionKey,
                    debugPhase = "preload_fallback",
                    maxPages = maxPages,
                    minTimestampMs = playbackTimestampMs - kickReplayPreloadWindowMs,
                ),
                playbackTimestampMs = playbackTimestampMs,
                maxMessages = kickReplayPreloadMaxMessages
            )
        }

        logKickReplayChat(stage = "preload_fast", sessionKey = debugSessionKey) {
            "${messageRangeSummary(messages)} total=${messages.size}"
        }
        return messages
    }

    private suspend fun fetchKickLiveHistoryMessages(
        messageSources: List<String>,
        channelId: String? = null,
        channelLogin: String? = null,
        acceptVerifiedEmpty: Boolean = false,
    ): List<ChatMessage>? {
        val debugKickRealtimeChat = isKickRecentChatDebugEnabled()
        val verifiedSource = channelLogin?.let { kickRepository.getCachedChannel(it)?.id?.toString() }
        for (source in messageSources) {
            try {
                val response = kickRepository.getLiveChatHistory(source)
                val rawMessages = response.messages
                val rawCount = rawMessages.size
                val messages = mapKickMessages(rawMessages, currentKickChatroomId ?: currentChatChannelLogin?.let { "login:$it" } ?: "channel:$source")
                    .sortedBy { it.timestamp }
                if (debugKickRealtimeChat) {
                    Log.d(
                        "KickRecentChat",
                        "live history source=$source rawCount=$rawCount mappedCount=${messages.size}"
                    )
                }
                if (rawCount == 0) {
                    if (acceptVerifiedEmpty && source == verifiedSource) return emptyList()
                    continue
                }
                var newKickEmotesAdded = false
                messages.forEach { message ->
                    if (addKickInlineEmotes(message.fullMsg)) {
                        newKickEmotesAdded = true
                    }
                }
                if (newKickEmotesAdded) {
                    synchronized(thirdPartyEmotes) {
                        thirdPartyEmotes.sortBy { it.source }
                    }
                    if (!reloadMessages.value) {
                        reloadMessages.value = true
                    }
                    thirdPartyEmotesUpdated.emit(Unit)
                }
                if (messages.isNotEmpty()) {
                    cacheKickPreferredMessageSource(source, channelId, channelLogin)
                    return messages
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (debugKickRealtimeChat) {
                    Log.d("KickRecentChat", "live history source=$source fetch failed", e)
                }
            }
        }
        return null
    }

    data class ThreadPage(
        val messages: List<ChatMessage>,
        val nextCursor: String?,
        val hadError: Boolean = false,
        val unmatchedReplies: List<ChatMessage> = emptyList(),
    )

    suspend fun loadKickReplyThreadHistory(
        channelId: String?,
        channelLogin: String?,
        selectedMessage: ChatMessage,
        knownThreadIds: Set<String> = emptySet(),
        cursor: String,
        isLive: Boolean = true,
        stopAtTimestampMs: Long? = null,
    ): ThreadPage {
        val seedIds = ChatReplyThreadUtils.seedIdsFor(selectedMessage, knownThreadIds)
        if (seedIds.isEmpty()) return ThreadPage(emptyList(), null)
        // Offline downloaded chat files have no live cursor history; VODs without an epoch start
        // time cannot translate relative ms offsets into UTC Kick history cursors.
        val replayStartMs = if (!isLive) resolveKickReplayHistoryOriginMs() else null
        if (!isLive && replayStartMs == null) return ThreadPage(emptyList(), null)

        val source = channelLogin?.takeIf { it.isNotBlank() }?.let { kickRepository.getChatHistoryId(it) }
            ?: channelId?.takeIf { it.isNotBlank() } ?: return ThreadPage(emptyList(), cursor, hadError = true)

        val timeline = activeReplayTimeline.takeUnless { isLive || kickReplayIsClip }
        val effectiveStopAtUtcMs = stopAtTimestampMs?.let { ts ->
            if (replayStartMs != null) replayHistoryUtc(ts, replayStartMs, timeline) else ts
        }

        val fetchedRaw = mutableListOf<ChatMessage>()
        val seen = mutableSetOf<String>()
        var next: String? = cursor
        var reachedRootBound = false
        var failedCursor: String? = null
        var firstError: Exception? = null

        // Follow the server cursor across dense windows instead of advancing by six hours.
        while (next != null && seen.size < 4) {
            val request = next
            seen.add(request)
            val page = try {
                kickRepository.getChatHistory(source, "", request)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failedCursor = request
                firstError = e
                break
            }
            val rawPage = mapKickMessages(page.messages, currentKickChatroomId ?: "channel:$source")
            val mapped = if (timeline == null) rawPage else rawPage.filter { row ->
                row.timestamp?.let { timeline.sectionForTimestamp(it) != null } ?: true
            }
            fetchedRaw += mapped
            val candidateNext = page.cursor?.takeIf { it.isNotBlank() && page.messages.isNotEmpty() }
            if (candidateNext != null && candidateNext in seen) {
                if (fetchedRaw.isEmpty()) return ThreadPage(emptyList(), request, hadError = true)
                next = null
                break
            }
            next = candidateNext

            // Stop early once we have scanned strictly past a known resolved root timestamp
            // (preserving same-second messages) or resolved every parent link up to a real root.
            val oldestPageUtcMs = rawPage.mapNotNull { it.timestamp }.minOrNull()
            if (effectiveStopAtUtcMs != null && oldestPageUtcMs != null && oldestPageUtcMs < effectiveStopAtUtcMs) {
                reachedRootBound = true
                next = null
                break
            }
            val probe = ChatReplyThreadUtils.resolveThread(
                candidates = fetchedRaw.distinctBy(::kickMessageKey),
                selectedMessage = null,
                extraSeedIds = seedIds,
                includeSyntheticRoot = false,
            )
            val resolvedRoot = probe.messages.firstOrNull()
            if (resolvedRoot != null &&
                resolvedRoot.reply?.threadParentId.isNullOrBlank() &&
                !ChatReplyThreadUtils.hasUnresolvedParent(probe.messages)
            ) {
                val rootUtcMs = resolvedRoot.timestamp
                if (rootUtcMs != null && (oldestPageUtcMs == null || oldestPageUtcMs <= rootUtcMs)) {
                    reachedRootBound = true
                    next = null
                    break
                }
            }
        }

        val normalized = if (replayStartMs != null) {
            fetchedRaw.map { row ->
                val section = row.timestamp?.let { timeline?.sectionForTimestamp(it) }
                if (section == null) row.withRelativeReplayTimestamp(replayStartMs)
                else row.copyContent(timestamp = (requireNotNull(row.timestamp) - section.originMs).coerceAtLeast(section.startMs))
            }
        } else {
            fetchedRaw
        }
        val visibleRows = normalized.mapNotNull(::visibleThreadMessage)
        val filtered = ChatReplyThreadUtils.resolveThread(
            candidates = visibleRows.distinctBy(::kickMessageKey),
            selectedMessage = null,
            extraSeedIds = seedIds,
            includeSyntheticRoot = false,
        ).messages
        if (firstError != null && filtered.isEmpty()) {
            throw firstError
        }
        val resultCursor = when {
            reachedRootBound -> null
            firstError != null -> failedCursor
            else -> next
        }
        // Descendants can precede their connecting parent by several batches.
        val matched = filtered.toHashSet()
        val unmatched = if (resultCursor == null) emptyList() else visibleRows.filter {
            !it.isReply && !it.reply?.threadParentId.isNullOrBlank() && it !in matched
        }
        return ThreadPage(filtered, resultCursor, hadError = firstError != null, unmatchedReplies = unmatched)
    }

    private fun resolveKickReplayHistoryOriginMs(): Long? =
        activeKickReplayOriginMs?.takeIf { it > 0L }
            ?: clipPlaylistStartMs?.takeIf { kickReplayIsClip && it > 0L }
            ?: kickReplayFallbackStartTimeMs?.takeIf { it > 0L }

    private fun replayHistoryUtc(positionMs: Long, fallback: Long, timeline: ReplayTimeline?): Long =
        if (positionMs >= 100_000_000_000L) positionMs
        else timeline?.sectionAt(positionMs)?.timestampAt(positionMs) ?: (fallback + positionMs)

    internal fun buildKickReplyHistoryCursor(timestampMs: Long?, isLive: Boolean): String? {
        if (isLive) {
            val epochMs = timestampMs?.takeIf { it >= 100_000_000_000L } ?: System.currentTimeMillis()
            return ((epochMs + 1L) * 1000L).toString()
        }
        val replayStartMs = resolveKickReplayHistoryOriginMs() ?: return null
        val relativeMs = timestampMs ?: return null
        val utcMs = replayHistoryUtc(relativeMs, replayStartMs, activeReplayTimeline.takeUnless { kickReplayIsClip })
        return ((utcMs + 1L) * 1000L).toString()
    }

    /**
     * Appends [messages] as one block, reported with a single [appendMessages] emission.
     *
     * For backlogs: the history that fills the screen after a seek or at the start of a session.
     * Pushing those through [onMessage] one at a time makes the list insert and scroll to the
     * bottom once per message, so the whole backlog visibly scrolls past - several screenfuls of
     * chat racing by - instead of simply already being there when the video resumes.
     */
    private suspend fun appendChatMessagesInBulk(messages: List<ChatMessage>, replaceMessages: Boolean = false) {
        if (messages.isEmpty() && !replaceMessages) return
        var needsFullRefresh = replaceMessages
        val appended = synchronized(rawChatMessages) {
            if (replaceMessages) clearChatBuffers(rawChatMessages, chatMessages)
            val items = messages.takeLast(messageLimit)
            if (!replaceMessages && rawChatMessages.size + items.size > messageLimit) {
                val overflow = (rawChatMessages.size + items.size) - messageLimit
                val evictedCount = overflow.coerceAtMost(rawChatMessages.size)
                if (evictedCount > 0) {
                    val evicted = ArrayList(rawChatMessages.subList(0, evictedCount))
                    rawChatMessages.subList(0, evictedCount).clear()
                    synchronized(chatMessages) {
                        var visibleEvicted = 0
                        for (msg in evicted) {
                            if (visibleEvicted < chatMessages.size && chatMessages[visibleEvicted] === msg) {
                                visibleEvicted++
                            }
                        }
                        if (visibleEvicted > 0) {
                            chatMessages.subList(0, visibleEvicted).clear()
                        } else if (chatMessages.size + items.size > messageLimit) {
                            val chatOverflow = (chatMessages.size + items.size - messageLimit).coerceAtMost(chatMessages.size)
                            if (chatOverflow > 0) chatMessages.subList(0, chatOverflow).clear()
                        }
                    }
                    needsFullRefresh = true
                }
            }
            if (items.isNotEmpty()) {
                rawChatMessages.addAll(items)
                val visibleItems = items.filterNot(::isMutedMessage)
                synchronized(chatMessages) {
                    val insertStart = chatMessages.size
                    chatMessages.addAll(visibleItems)
                    if (chatMessages.size > messageLimit) {
                        chatMessages.subList(0, chatMessages.size - messageLimit).clear()
                        needsFullRefresh = true
                    }
                    ChatListParityUtils.ensureVisualParitySlots(chatMessages)
                    visibleItems to insertStart
                }
            } else null
        }
        if (needsFullRefresh) {
            refreshMessages.emit(Unit)
        } else {
            appended?.takeIf { it.first.isNotEmpty() }?.let { appendMessages.emit(it) }
        }
    }

    private fun isOwnIncomingMessage(message: ChatMessage): Boolean {
        if (message.isReply) return false
        val ownId = getKickAccountId()?.trim()?.takeIf { it.isNotBlank() }
        val msgId = message.userId?.trim()?.takeIf { it.isNotBlank() }
        if (ownId != null && msgId != null) return ownId == msgId
        val ownLogin = getKickAccountLogin()?.trim()?.takeIf { it.isNotBlank() } ?: return false
        val msgLogin = (message.userLogin ?: message.userName)?.trim()?.takeIf { it.isNotBlank() } ?: return false
        return ownLogin.equals(msgLogin, ignoreCase = true)
    }

    private fun normalizeChannelScope(channelLogin: String?, channelId: String? = null): String? =
        (channelLogin?.trim()?.takeIf { it.isNotBlank() } ?: channelId?.trim()?.takeIf { it.isNotBlank() })
            ?.lowercase(Locale.ROOT)

    internal fun currentOwnIdentityAccountKey(): String? =
        getKickAccountId()?.trim()?.takeIf { it.isNotBlank() }
            ?: getKickAccountLogin()?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }

    private fun readPersistedOwnKickColor(accountKey: String?): String? {
        if (accountKey.isNullOrBlank()) return null
        val stored = applicationContext.tokenPrefs()
            .getString(AppConstants.KICK_CHAT_COLOR, null)
            ?: return null
        val sep = stored.indexOf('|')
        if (sep <= 0 || stored.substring(0, sep) != accountKey) return null
        return stored.substring(sep + 1).trim().takeIf { it.isNotBlank() }
    }

    private fun persistOwnKickColorLocked(accountKey: String, color: String) {
        val encoded = "$accountKey|$color"
        val prefs = applicationContext.tokenPrefs()
        if (prefs.getString(AppConstants.KICK_CHAT_COLOR, null) == encoded) return
        prefs.edit {
            putString(AppConstants.KICK_CHAT_COLOR, encoded)
        }
    }

    private fun isActiveChannelScopeLocked(channelScope: String?): Boolean =
        channelScope == null || cachedOwnIdentityChannelScope == null || channelScope == cachedOwnIdentityChannelScope

    private fun syncOwnIdentityScopeLocked(channelScope: String?): String? {
        val accountKey = currentOwnIdentityAccountKey()
        if (accountKey == null || accountKey != cachedOwnIdentityAccountKey) {
            cachedOwnKickColor = null
            cachedOwnKickBadges = null
            cachedOwnKickUserName = null
            cachedOwnKickColorByChannel.clear()
            cachedOwnIdentityHasAuthoritativeSource = false
            ownIdentityRevision++
            cachedOwnIdentityAccountKey = accountKey
            cachedOwnIdentityChannelScope = channelScope
            if (accountKey != null) {
                cachedOwnKickColor = readPersistedOwnKickColor(accountKey)
            }
            return accountKey
        }
        if (channelScope != null && channelScope != cachedOwnIdentityChannelScope) {
            cachedOwnIdentityChannelScope = channelScope
            cachedOwnKickBadges = null
            cachedOwnIdentityHasAuthoritativeSource = false
            ownIdentityRevision++
            cachedOwnKickColor = cachedOwnKickColorByChannel[channelScope] ?: readPersistedOwnKickColor(accountKey)
        } else if (cachedOwnKickColor == null) {
            cachedOwnKickColor = channelScope?.let { cachedOwnKickColorByChannel[it] } ?: readPersistedOwnKickColor(accountKey)
        }
        return accountKey
    }

    private fun applyOwnColorLocked(accountKey: String, channelScope: String?, rawColor: String?) {
        val normalized = rawColor?.trim()?.takeIf { it.isNotBlank() } ?: return
        if (channelScope != null) {
            cachedOwnKickColorByChannel[channelScope] = normalized
        }
        if (isActiveChannelScopeLocked(channelScope)) {
            cachedOwnKickColor = normalized
        }
        persistOwnKickColorLocked(accountKey, normalized)
    }

    private fun toOwnBadges(
        badges: List<KickChatIdentityBadge>,
        onlySelected: Boolean = false,
    ): List<Badge>? =
        badges.mapNotNull { badge ->
            if (onlySelected && !badge.selected) return@mapNotNull null
            val url = badge.imageUrl?.trim()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val key = badge.key.trim().lowercase(Locale.ROOT).takeIf { it.isNotBlank() } ?: return@mapNotNull null
            Badge(
                setId = "kick:$key",
                version = "1",
                title = badge.label,
                url1x = url,
                url2x = url,
                url3x = url,
                url4x = url,
            )
        }.takeIf { it.isNotEmpty() }

    private fun cacheOwnIdentityFromState(
        state: KickChatIdentityState,
        channelScope: String?,
        expectedAccountKey: String? = null,
        expectedRevision: Long? = null,
    ) {
        synchronized(ownIdentityLock) {
            val activeAccount = currentOwnIdentityAccountKey()
            if (activeAccount == null || (expectedAccountKey != null && activeAccount != expectedAccountKey)) return
            if (expectedRevision != null && ownIdentityRevision != expectedRevision) return
            syncOwnIdentityScopeLocked(cachedOwnIdentityChannelScope ?: channelScope)
            val explicitColor = if (state.hasExplicitColor) state.color else null
            if (isActiveChannelScopeLocked(channelScope)) {
                cachedOwnKickBadges = toOwnBadges(state.badges, onlySelected = true)
                cachedOwnIdentityHasAuthoritativeSource = true
                ownIdentityRevision++
            }
            applyOwnColorLocked(activeAccount, channelScope, explicitColor)
        }
    }

    private fun isOwnChatIdentityMessage(message: ChatMessage): Boolean =
        isOwnIncomingMessage(message) &&
            message.systemMsg == null &&
            message.msgId == null &&
            message.kicksDonation == null &&
            message.giftedSubInfo == null &&
            message.reward == null

    private fun cacheOwnIdentityFromMessage(
        message: ChatMessage,
        channelScope: String? = null,
        fromHistory: Boolean = false,
        expectedAccountKey: String? = null,
        expectedRevision: Long? = null,
    ) {
        if (!isOwnChatIdentityMessage(message)) return
        synchronized(ownIdentityLock) {
            val activeAccount = currentOwnIdentityAccountKey()
            if (activeAccount == null || (expectedAccountKey != null && activeAccount != expectedAccountKey)) return
            val effectiveScope = channelScope
                ?: cachedOwnIdentityChannelScope
                ?: normalizeChannelScope(activeBannerChannelScope)
            if (expectedRevision != null && ownIdentityRevision != expectedRevision) return
            if (effectiveScope != null && cachedOwnIdentityChannelScope != null && effectiveScope != cachedOwnIdentityChannelScope) {
                return
            }
            if (fromHistory && cachedOwnIdentityHasAuthoritativeSource) return
            syncOwnIdentityScopeLocked(effectiveScope)
            cachedOwnKickBadges = message.badges
            message.userName?.trim()?.takeIf { it.isNotBlank() }?.let { cachedOwnKickUserName = it }
            if (!fromHistory) {
                cachedOwnIdentityHasAuthoritativeSource = true
                ownIdentityRevision++
            }
            applyOwnColorLocked(activeAccount, effectiveScope, message.color)
        }
    }

    // HTTP and the live echo can arrive in either order. Only the first usable confirmation is new.
    private fun ChatMessage.isConfirmedSend(localId: String): Boolean =
        !isPending && !isDeleted && !id.isNullOrBlank() && id != localId &&
            (!userName.isNullOrBlank() || !userLogin.isNullOrBlank())

    private suspend fun reconcileOptimisticEcho(
        entry: OptimisticChatTracker.Entry,
        serverMessage: ChatMessage,
    ) {
        val wasDeleted = synchronized(rawChatMessages) {
            rawChatMessages.any { (it.id == entry.localId || it.id == entry.serverMessageId) && it.isDeleted }
        }
        val confirmedMessage = if (wasDeleted) createDeletedMessage(serverMessage) else serverMessage
        val replyPreview = buildReplyPreviewMessage(confirmedMessage)
        fun matchesPending(candidate: ChatMessage): Boolean =
            !candidate.isReply && (
                candidate.id == entry.localId ||
                    (entry.serverMessageId != null && candidate.id == entry.serverMessageId)
                )
        fun matchesPendingReply(candidate: ChatMessage): Boolean =
            candidate.isReply && entry.replyPreviewLocalId != null && candidate.id == entry.replyPreviewLocalId

        var confirmedSend: ChatMessage? = null
        val inPlaceUpdates = synchronized(rawChatMessages) {
            synchronized(chatMessages) {
                val updated = mutableListOf<ChatMessage>()
                val visibleIdx = chatMessages.indexOfLast(::matchesPending)
                if (visibleIdx != -1) {
                    val previous = chatMessages[visibleIdx]
                    if (!previous.isConfirmedSend(entry.localId) && confirmedMessage.isConfirmedSend(entry.localId)) {
                        confirmedSend = confirmedMessage
                    }
                    confirmedMessage.visualParitySlot = previous.visualParitySlot
                    chatMessages[visibleIdx] = confirmedMessage
                    updated += confirmedMessage

                    val visibleReplyIdx = if (entry.replyPreviewLocalId != null) {
                        chatMessages.indexOfLast(::matchesPendingReply)
                    } else {
                        -1
                    }
                    if (visibleReplyIdx != -1) {
                        val existingReply = chatMessages[visibleReplyIdx]
                        val confirmedReply = (
                            replyPreview ?: existingReply.copyContent(
                                timestamp = confirmedMessage.timestamp,
                                isPending = false,
                            )
                        ).also { it.visualParitySlot = existingReply.visualParitySlot }
                        chatMessages[visibleReplyIdx] = confirmedReply
                        updated += confirmedReply
                    }
                }

                val rawIdx = rawChatMessages.indexOfLast(::matchesPending)
                if (rawIdx != -1) rawChatMessages[rawIdx] = confirmedMessage
                if (entry.replyPreviewLocalId != null) {
                    val rawReplyIdx = rawChatMessages.indexOfLast(::matchesPendingReply)
                    if (rawReplyIdx != -1) {
                        rawChatMessages[rawReplyIdx] = replyPreview ?: rawChatMessages[rawReplyIdx].copyContent(
                            timestamp = confirmedMessage.timestamp,
                            isPending = false,
                        )
                    }
                }
                updated
            }
        }
        if (inPlaceUpdates.isNotEmpty()) {
            updateMessages.emit(MessageUpdate(inPlaceUpdates, confirmedSend))
        }
    }

    private fun insertOptimisticMessage(content: String, replyId: String?): String? {
        if (chatReplayManagerLocal != null || content.isBlank()) return null
        val accountLogin = getKickAccountLogin()
        val accountId = getKickAccountId()
        if (accountLogin.isNullOrBlank() && accountId.isNullOrBlank()) return null
        val (displayText, inlineEmotes) = kickRepository.extractContentAndEmotes(content)
        if (displayText.isNullOrBlank()) return null
        val (optimisticUserName, optimisticColor, optimisticBadges) = synchronized(ownIdentityLock) {
            val activeScope = cachedOwnIdentityChannelScope ?: normalizeChannelScope(activeBannerChannelScope)
            val accountKey = syncOwnIdentityScopeLocked(activeScope)
            Triple(
                cachedOwnKickUserName ?: accountLogin,
                cachedOwnKickColor ?: readPersistedOwnKickColor(accountKey),
                cachedOwnKickBadges,
            )
        }

        val uuid = UUID.randomUUID().toString()
        val localId = "pending:$uuid"
        val delayMs = effectiveDelayMs()
        val replyParent = replyId?.takeIf { it.isNotBlank() }?.let { id ->
            findReplyParentMessage(Reply(threadParentId = id))
        }
        val optimisticReply = replyId?.takeIf { it.isNotBlank() }?.let { id ->
            Reply(
                threadParentId = id,
                userLogin = replyParent?.userLogin,
                userName = replyParent?.userName,
                message = replyParent?.message ?: replyParent?.systemMsg,
                emotes = replyParent?.emotes,
            )
        }
        val optimisticMessage = ChatMessage(
            id = localId,
            userId = accountId,
            userLogin = accountLogin?.lowercase(Locale.ROOT),
            userName = optimisticUserName,
            message = displayText,
            color = optimisticColor,
            emotes = inlineEmotes,
            badges = optimisticBadges,
            reply = optimisticReply,
            timestamp = System.currentTimeMillis(),
            fullMsg = content,
            isPending = true,
        )
        val rawPreview = buildReplyPreviewMessage(optimisticMessage, replyParent = replyParent)
        val replyPreviewLocalId = if (rawPreview != null) "pending_reply:$uuid" else null
        val pendingPreview = rawPreview?.copyContent(id = replyPreviewLocalId, isPending = true)

        optimisticChatTracker.retainVisibleEntries(synchronized(rawChatMessages) {
            rawChatMessages.mapNotNullTo(HashSet()) { it.id }
        })
        optimisticChatTracker.register(
            localId = localId,
            replyPreviewLocalId = replyPreviewLocalId,
            rawDisplayContent = displayText,
            userId = accountId,
            userLogin = accountLogin,
            delayMs = delayMs,
            replyToMessageId = replyId,
            emoteIds = inlineEmotes.orEmpty().mapNotNull { it.id },
        )

        val emittedEvents = synchronized(rawChatMessages) {
            synchronized(chatMessages) {
                buildList {
                    val toInsert = buildList {
                        if (pendingPreview != null) add(pendingPreview)
                        add(optimisticMessage)
                    }
                    toInsert.forEach { msg ->
                        rawChatMessages.add(msg)
                        var removeCount = 0
                        while (rawChatMessages.size > messageLimit) {
                            val removed = rawChatMessages.removeFirst()
                            if (!isMutedMessage(removed)) removeCount++
                        }
                        repeat(removeCount.coerceAtMost(chatMessages.size)) {
                            chatMessages.removeFirst()
                        }
                        chatMessages.add(msg)
                        ChatListParityUtils.assignSlotForAppendedMessage(chatMessages)
                        if (newMessage.subscriptionCount.value > 0) {
                            add(Triple(msg, chatMessages.lastIndex, removeCount))
                        }
                    }
                }
            }
        }
        emittedEvents.forEach { event ->
            if (!newMessage.tryEmit(event)) {
                viewModelScope.launch { refreshMessages.emit(Unit) }
            }
        }
        return localId
    }

    private suspend fun confirmOptimisticInPlace(
        entry: OptimisticChatTracker.Entry,
        sessionGeneration: Long,
    ) {
        if (sessionGeneration != chatSessionGeneration) return
        val deletedByServerId = isMessageIdDeleted(entry.serverMessageId)
        var confirmedSend: ChatMessage? = null
        val updated = synchronized(rawChatMessages) {
            synchronized(chatMessages) {
                val updates = mutableListOf<ChatMessage>()
                val visibleIdx = chatMessages.indexOfLast { !it.isReply && it.id == entry.localId }
                if (visibleIdx != -1) {
                    val existing = chatMessages[visibleIdx]
                    val confirmed = existing.copyContent(
                        id = entry.serverMessageId ?: existing.id,
                        isDeleted = existing.isDeleted || deletedByServerId,
                        isPending = false,
                    ).also { it.visualParitySlot = existing.visualParitySlot }
                    confirmedSend = confirmed.takeIf { it.isConfirmedSend(entry.localId) }
                    chatMessages[visibleIdx] = confirmed
                    updates += confirmed
                }
                if (entry.replyPreviewLocalId != null) {
                    val replyIdx = chatMessages.indexOfLast { it.isReply && it.id == entry.replyPreviewLocalId }
                    if (replyIdx != -1) {
                        val existingReply = chatMessages[replyIdx]
                        val confirmedReply = existingReply.copyContent(isPending = false)
                            .also { it.visualParitySlot = existingReply.visualParitySlot }
                        chatMessages[replyIdx] = confirmedReply
                        updates += confirmedReply
                    }
                }
                val rawIdx = rawChatMessages.indexOfLast { !it.isReply && it.id == entry.localId }
                if (rawIdx != -1) {
                    val existing = rawChatMessages[rawIdx]
                    rawChatMessages[rawIdx] = existing.copyContent(
                        id = entry.serverMessageId ?: existing.id,
                        isDeleted = existing.isDeleted || deletedByServerId,
                        isPending = false,
                    )
                }
                if (entry.replyPreviewLocalId != null) {
                    val rawReplyIdx = rawChatMessages.indexOfLast { it.isReply && it.id == entry.replyPreviewLocalId }
                    if (rawReplyIdx != -1) {
                        rawChatMessages[rawReplyIdx] = rawChatMessages[rawReplyIdx].copyContent(isPending = false)
                    }
                }
                updates
            }
        }
        if (updated.isNotEmpty()) {
            updateMessages.emit(MessageUpdate(updated, confirmedSend))
        }
    }

    private suspend fun handleOptimisticHttpSuccess(
        localId: String?,
        serverMessageId: String?,
        sessionGeneration: Long,
    ) {
        if (localId == null || sessionGeneration != chatSessionGeneration) return
        when (val action = optimisticChatTracker.onHttpSuccess(localId, serverMessageId)) {
            is OptimisticChatTracker.HttpConfirmAction.ConfirmInPlaceNow -> {
                confirmOptimisticInPlace(action.entry, sessionGeneration)
            }
            is OptimisticChatTracker.HttpConfirmAction.RemoveDuplicate -> {
                removeOptimisticEntry(action.entry)
            }
            OptimisticChatTracker.HttpConfirmAction.AlreadyReconciled, null -> Unit
        }
        publishDeferredOptimisticEchoes(sessionGeneration)
    }

    private suspend fun rollbackOptimisticMessage(localId: String?, sessionGeneration: Long) {
        if (localId == null || sessionGeneration != chatSessionGeneration) return
        optimisticChatTracker.onHttpFailure(localId)?.let { removeOptimisticEntry(it) }
        publishDeferredOptimisticEchoes(sessionGeneration)
    }

    private suspend fun publishDeferredOptimisticEchoes(sessionGeneration: Long) {
        if (sessionGeneration != chatSessionGeneration) return
        for (echo in optimisticChatTracker.drainDeferredEchoes()) {
            if (sessionGeneration != chatSessionGeneration) return
            publishOptimisticEcho(echo)
        }
    }

    private suspend fun publishOptimisticEcho(echo: OptimisticChatTracker.EchoResolution) {
        val currentMessage = applyKnownDeletion(echo.message)
        if (echo.entry != null) {
            reconcileOptimisticEcho(echo.entry, currentMessage)
        } else {
            buildReplyPreviewMessage(currentMessage)?.let { onMessage(it) }
            onMessage(currentMessage)
        }
    }

    private fun applyKnownDeletion(message: ChatMessage): ChatMessage =
        if (!message.isDeleted && isMessageIdDeleted(message.id)) createDeletedMessage(message) else message

    private suspend fun removeOptimisticEntry(entry: OptimisticChatTracker.Entry) {
        val removed = synchronized(rawChatMessages) {
            synchronized(chatMessages) {
                val rawRemoved = rawChatMessages.removeAll {
                    it.id == entry.localId || (entry.replyPreviewLocalId != null && it.id == entry.replyPreviewLocalId)
                }
                val visibleRemoved = chatMessages.removeAll {
                    it.id == entry.localId || (entry.replyPreviewLocalId != null && it.id == entry.replyPreviewLocalId)
                }
                rawRemoved || visibleRemoved
            }
        }
        if (removed) {
            refreshMessages.emit(Unit)
        }
    }

    /**
     * @param asBulk route the surviving messages through [appendChatMessagesInBulk] instead of
     *   emitting them one by one. Use for backlogs, never for messages arriving in step with
     *   playback - those need to appear individually to read as a live stream of chat.
     */
    private suspend fun emitKickMessages(
        messages: List<ChatMessage>,
        replayStartTimeMs: Long? = null,
        asBulk: Boolean = false,
        replaceMessages: Boolean = false,
    ): KickClipEmitStats {
        var emitted = 0
        var deduped = 0
        val bulk = if (asBulk) mutableListOf<ChatMessage>() else null
        val replayGeneration = replayStartTimeMs?.let { kickReplayGeneration.get() }
        messages.forEach { message ->
            val key = message.id ?: "${message.timestamp}:${message.userName}:${message.message}"
            val shouldEmit = synchronized(kickMessageIds) {
                val isNew = kickMessageIds.add(key)
                if (kickMessageIds.size > 5000) {
                    kickMessageIds.iterator().apply {
                        if (hasNext()) {
                            val _ = next()
                            remove()
                        }
                    }
                }
                isNew
            }
            if (shouldEmit) {
                val displayMessage = if (replayStartTimeMs != null) {
                    message.withRelativeReplayTimestamp(replayStartTimeMs)
                } else {
                    message
                }
                if (bulk == null && replayStartTimeMs == null) {
                    cacheOwnIdentityFromMessage(displayMessage)
                    optimisticChatTracker.matchIncomingEcho(displayMessage)?.let { publishOptimisticEcho(it) }
                } else if (bulk != null) {
                    if (replayStartTimeMs == null) {
                        cacheOwnIdentityFromMessage(displayMessage)
                    }
                    val effectiveMessage = applyKnownDeletion(displayMessage)
                    buildReplyPreviewMessage(effectiveMessage)?.let { bulk += it }
                    bulk += effectiveMessage
                } else {
                    val effectiveMessage = applyKnownDeletion(displayMessage)
                    ChatReplayPacing.awaitPlayback(kickReplayIsPlaying)
                    buildReplyPreviewMessage(effectiveMessage)?.let { onMessage(it, replayGeneration) }
                    ChatReplayPacing.awaitPlayback(kickReplayIsPlaying)
                    onMessage(effectiveMessage, replayGeneration)
                }
                addChatter(displayMessage.userName)
                emitted += 1
            } else {
                deduped += 1
            }
        }
        if (bulk != null) {
            appendChatMessagesInBulk(bulk, replaceMessages)
        }
        return KickClipEmitStats(
            total = messages.size,
            emitted = emitted,
            deduped = deduped
        )
    }

    /**
     * Builds the room-mode change notice from Kick's full-state chatroom update event.
     * Returns null for partial events, the state baseline, or when no chat mode changed,
     * so the message exists only when Kick itself confirmed the change.
     */
    private fun roomStateChangeMessage(eventName: String?, previous: RoomState?, updated: RoomState): ChatMessage? {
        if (eventName?.contains("ChatroomUpdatedEvent", ignoreCase = true) != true) return null
        if (previous == null || !hasRoomModeChange(previous, updated)) return null
        val modes = roomModeStatuses(updated).joinToString(" • ").ifBlank {
            applicationContext.getString(R.string.chat_modes_none)
        }
        return ChatMessage(
            id = "kick_room_modes:" + System.currentTimeMillis(),
            systemMsg = applicationContext.getString(R.string.chat_modes_updated, modes),
        )
    }

    private fun hasRoomModeChange(previous: RoomState, updated: RoomState): Boolean {
        return (updated.slow != null && updated.slow != previous.slow) ||
            (updated.followers != null && updated.followers != previous.followers) ||
            (updated.subs != null && updated.subs != previous.subs) ||
            (updated.emote != null && updated.emote != previous.emote) ||
            (updated.unique != null && updated.unique != previous.unique)
    }

    // Mirrors the header badge semantics from ChatFragment.buildRoomModeBadgeText.
    private fun roomModeStatuses(roomState: RoomState): List<String> {
        val statuses = mutableListOf<String>()
        if (roomState.slow != null && roomState.slow != "0") {
            statuses += applicationContext.getString(
                R.string.chat_mode_slow,
                KickApiHelper.getDurationFromSeconds(applicationContext, roomState.slow)
            )
        }
        when (roomState.followers) {
            null, "-1" -> Unit
            "0" -> statuses += applicationContext.getString(R.string.chat_mode_followers_only)
            else -> statuses += applicationContext.getString(
                R.string.chat_mode_followers_for,
                KickApiHelper.getDurationFromSeconds(applicationContext, (roomState.followers.toInt() * 60).toString())
            )
        }
        if (roomState.subs == "1") statuses += applicationContext.getString(R.string.chat_mode_subs_only)
        if (roomState.emote == "1") statuses += applicationContext.getString(R.string.chat_mode_emote_only)
        if (roomState.unique == "1") statuses += applicationContext.getString(R.string.chat_mode_unique)
        return statuses
    }

    private fun ChatMessage.withRelativeReplayTimestamp(replayStartTimeMs: Long): ChatMessage {
        val relativeTimestamp = timestamp?.let { (it - replayStartTimeMs).coerceAtLeast(0L) }
        return copyContent(timestamp = relativeTimestamp)
    }

    private suspend fun clearChatMessages(): Int {
        optimisticChatTracker.clear()
        val size = clearChatBuffers(rawChatMessages, chatMessages)
        if (size > 0) {
            removeMessages.emit(size)
        }
        return size
    }

    private fun seedKickMessageIdsFromCurrentMessages() {
        synchronized(kickMessageIds) {
            kickMessageIds.clear()
            synchronized(rawChatMessages) {
                rawChatMessages.forEach { message ->
                    val key = message.id ?: "${message.timestamp}:${message.userName}:${message.message}"
                    kickMessageIds.add(key)
                }
            }
            while (kickMessageIds.size > 5000) {
                kickMessageIds.iterator().apply {
                    if (hasNext()) {
                        val _ = next()
                        remove()
                    }
                }
            }
        }
    }

    private fun markIntentionalChatDisconnect() {
        intentionalChatDisconnectUntilMs = SystemClock.elapsedRealtime() + 5_000L
    }

    private fun shouldSuppressIntentionalChatDisconnect(message: String?): Boolean {
        if (SystemClock.elapsedRealtime() > intentionalChatDisconnectUntilMs) {
            return false
        }
        val normalized = message?.lowercase(Locale.ROOT).orEmpty()
        return normalized.contains("software caused connection abort") ||
            normalized.contains("socket closed") ||
            normalized.contains("connection reset") ||
            normalized.contains("broken pipe")
    }

    // Keep an in-flight playlist read across rapid seeks, but never reuse it for another recording.
    private fun vodTimelineFor(url: String, retry: Boolean = false): Deferred<ReplayTimeline?> {
        if (url != vodTimelineUrl) {
            vodTimelineRetries = 0
        } else if (!retry) {
            vodTimeline?.let { return it }
        }
        vodTimeline?.cancel()
        vodTimelineUrl = url
        return viewModelScope.async {
            try {
                kickRepository.getVodReplayTimeline(url)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }.also { vodTimeline = it }
    }

    private fun cancelReplayPhase(sessionKey: String, phase: String, cause: CancellationException): Nothing {
        logKickReplayChat(stage = "cancelled", sessionKey = sessionKey) { "phase=$phase" }
        throw cause
    }

    private fun startKickReplayChat(
        channelId: String,
        channelLogin: String,
        channelName: String?,
        replayStartTimeMs: Long,
        kickReplayUrl: String?,
        getCurrentPosition: () -> Long?,
        showClipStartMarker: Boolean = true,
        forceNewSession: Boolean = false,
        seekPosition: Long? = null,
        preserveMessages: Boolean = false,
    ) {
        val previousPlaybackPositionMs = kickReplayLastPlaybackPositionMs
        val currentPlaybackPositionMs = seekPosition
            ?: (getCurrentPosition()?.coerceAtLeast(0L)?.takeIf { it > 0L } ?: previousPlaybackPositionMs ?: 0L)
        val sessionKey = "$channelId|$replayStartTimeMs"
        val isSeek = isKickReplaySeek(currentPlaybackPositionMs, previousPlaybackPositionMs)
        val isNewSession = forceNewSession || isSeek || kickReplaySessionKey != sessionKey
        logKickReplayChat(stage = "session_start", sessionKey = sessionKey) {
            "channelId=$channelId channelLogin=$channelLogin replayStartMs=$replayStartTimeMs " +
                "isNewSession=$isNewSession currentPositionMs=$currentPlaybackPositionMs previousPositionMs=$previousPlaybackPositionMs " +
                "isSeek=$isSeek forceNewSession=$forceNewSession preserveMessages=$preserveMessages"
        }
        val isDifferentSession = kickReplaySessionKey != sessionKey
        if (isDifferentSession) {
            kickReplayMessageSources = null
            clipPlaylistStartMs = null
        }
        kickReplaySessionKey = sessionKey
        kickReplayLastPlaybackPositionMs = currentPlaybackPositionMs
        stopLiveChat()
        resetKickReplayPendingQueue()
        val replaceExistingMessages = isNewSession && !preserveMessages
        if (replaceExistingMessages) {
            synchronized(kickMessageIds) {
                kickMessageIds.clear()
            }
        } else {
            seedKickMessageIdsFromCurrentMessages()
        }
        addChatter(channelName)
        val myGeneration = kickReplayGeneration.incrementAndGet()
        kickChatJob?.cancel()
        kickChatJob = viewModelScope.launch {
            fun ensureCurrentGeneration() {
                if (myGeneration != kickReplayGeneration.get()) throw CancellationException()
            }
            val jobStartElapsedMs = SystemClock.elapsedRealtime()
            ensureCurrentGeneration()
            val messageSources = async {
                kickReplayMessageSources ?: resolveKickMessageSources(channelId, channelLogin)
                    .map { it.trim() }
                    .filter { source -> source.isNotBlank() && source.all(Char::isDigit) }
                    .ifEmpty { listOf(channelId.trim()) }
            }
            val vodUrl = kickReplayUrl?.takeIf { !kickReplayIsClip && it.substringBefore('?').endsWith(".m3u8", true) }
            val timeline = vodUrl?.let { vodTimelineFor(it).await() }
            ensureCurrentGeneration()
            if (kickReplayIsClip && kickReplayUrl != null && clipPlaylistStartMs == null) {
                val clipStart = runCatching { kickRepository.getClipPlaylistStartTimeMs(kickReplayUrl) }.getOrNull()
                ensureCurrentGeneration()
                clipPlaylistStartMs = clipStart
            }
            val initialPlaybackPositionMs = if (seekPosition != null) {
                currentPlaybackPositionMs
            } else {
                resolveInitialKickReplayPlaybackPosition(
                    currentPlaybackPositionMs = currentPlaybackPositionMs,
                    getCurrentPosition = getCurrentPosition,
                    sessionKey = sessionKey
                )
            }
            val clipStartMs = clipPlaylistStartMs.takeIf { kickReplayIsClip }
            val section = timeline?.sectionAt(initialPlaybackPositionMs)
                ?: ReplayTimeline.Section(0, clipStartMs ?: replayStartTimeMs)
            activeReplayTimeline = timeline
            activeKickReplayOriginMs = section.originMs.takeIf { it > 0L }
            val initialPlaybackTimestampMs = section.timestampAt(initialPlaybackPositionMs)
            logKickReplayChat(stage = "replay_clock", sessionKey = sessionKey) {
                "playlist=${timeline != null} sectionMs=${section.startMs} positionMs=$initialPlaybackPositionMs playbackTs=$initialPlaybackTimestampMs"
            }
            
            val kickMessageSources = messageSources.await()
            ensureCurrentGeneration()
            kickReplayMessageSources = kickMessageSources
            
            logKickReplayChat(stage = "sources", sessionKey = sessionKey) {
                "values=${kickMessageSources.joinToString(",")}"
            }
            if (isNewSession) {
                ensureCurrentGeneration()
                val justAfterGap = section.startMs > 0 && initialPlaybackPositionMs - section.startMs < 1_000
                val preloadMessages = try {
                    fetchKickPreloadHistoryMessages(
                        messageSources = kickMessageSources,
                        playbackTimestampMs = initialPlaybackTimestampMs,
                        channelId = channelId,
                        channelLogin = channelLogin,
                        debugSessionKey = sessionKey,
                        maxPages = if (justAfterGap) 1 else 4
                    )
                } catch (e: CancellationException) {
                    cancelReplayPhase(sessionKey, "preload", e)
                } catch (e: Exception) {
                    logKickReplayChat(stage = "error", sessionKey = sessionKey) {
                        "phase=preload error=${e::class.java.simpleName}:${e.message}"
                    }
                    emptyList()
                }
                ensureCurrentGeneration()
                val initialMessages = preloadMessages.filterTo(mutableListOf()) {
                    section.startMs == 0L || it.timestamp?.let(section::accepts) == true
                }
                if (showClipStartMarker) {
                    initialMessages += ChatMessage(
                        id = "kick_clip_start:$sessionKey",
                        systemMsg = ContextCompat.getString(applicationContext, R.string.chat_clip_replay_starts)
                    )
                    logKickReplayChat(stage = "marker", sessionKey = sessionKey) {
                        "type=clip_chat_start"
                    }
                }
                val stats = emitKickMessages(
                    initialMessages,
                    section.originMs,
                    asBulk = true,
                    replaceMessages = replaceExistingMessages,
                )
                logKickReplayChat(stage = "emit", sessionKey = sessionKey) {
                    "phase=preload startPositionMs=$initialPlaybackPositionMs playbackTs=$initialPlaybackTimestampMs " +
                        "${messageRangeSummary(preloadMessages)} total=${stats.total} emitted=${stats.emitted} deduped=${stats.deduped}"
                }
            }
            // Emitting and polling run as separate coroutines on purpose. They used to share one
            // loop, which awaited fetchKickHistoryMessages inline, so every poll stalled emission
            // for as long as the request took: chat came out as a few evenly spaced batches and
            // then a long gap once a second, with the gap being the network round trip. Splitting
            // them keeps the release cadence at kickReplayEmitIntervalMs regardless of how slow
            // the timeline request is.
            //
            // Both loops touch kickReplayPendingMessages and the pacing state, and both stay on
            // this scope's main dispatcher, so they interleave only at suspension points - none of
            // which sit inside the queue reads and writes.
            var activeSeekAnchorMs: Long? = seekPosition
            fun replayPosition(rawPosition: Long): Long {
                val position = activeSeekAnchorMs?.let { anchor ->
                    val ageMs = SystemClock.elapsedRealtime() - jobStartElapsedMs
                    val resolved = resolveAnchoredReplayPosition(rawPosition, anchor, ageMs)
                    if (resolved == rawPosition) activeSeekAnchorMs = null
                    resolved
                } ?: rawPosition
                // Crossing a recording gap invalidates buffered messages and in-flight requests,
                // while natural forward gap crossing keeps existing visible chat scrollback intact.
                val seeked = isKickReplaySeek(position, kickReplayLastPlaybackPositionMs)
                if (position !in section || seeked) {
                    startReplayChatLoad(position, forceNewSession = true, preserveMessages = !seeked)
                    ensureCurrentGeneration()
                }
                kickReplayLastPlaybackPositionMs = position
                return position
            }
            coroutineScope {
                if (vodUrl != null && timeline == null) launch {
                    // Keep metadata-based chat running while recovering a failed playlist read.
                    while (vodTimelineRetries < 2) {
                        delay(if (vodTimelineRetries == 0) 5_000L else 30_000L)
                        ChatReplayPacing.awaitPlayback(kickReplayIsPlaying, kickReplayPollIntervalMs)
                        ensureCurrentGeneration()
                        vodTimelineRetries++
                        if (vodTimelineFor(vodUrl, retry = true).await() != null) {
                            ensureCurrentGeneration()
                            restartKickReplayAtPlayer()
                            break
                        }
                    }
                }
                launch {
                    while (currentCoroutineContext().isActive) {
                        try {
                            ensureCurrentGeneration()
                            ChatReplayPacing.awaitPlayback(kickReplayIsPlaying, kickReplayEmitIntervalMs)
                            ensureCurrentGeneration()
                            val rawPosition = getCurrentPosition()?.coerceAtLeast(0L)
                            if (rawPosition == null) {
                                delay(kickReplayEmitIntervalMs)
                                continue
                            }
                            val position = replayPosition(rawPosition)
                            val playbackTimestampMs = section.timestampAt(position)
                            val dueStats = emitDueKickReplayMessages(playbackTimestampMs + kickReplayEmitLeadMs, section.originMs)
                            if (dueStats.total > 0) {
                                logKickReplayChat(stage = "emit_due", sessionKey = sessionKey) {
                                    "rawPositionMs=$rawPosition positionMs=$position playbackTs=$playbackTimestampMs total=${dueStats.total} emitted=${dueStats.emitted} deduped=${dueStats.deduped} pending=${kickReplayPendingMessages.size}"
                                }
                            }
                        } catch (e: CancellationException) {
                            cancelReplayPhase(sessionKey, "emit", e)
                        } catch (e: Exception) {
                            logKickReplayChat(stage = "error", sessionKey = sessionKey) {
                                "phase=emit error=${e::class.java.simpleName}:${e.message}"
                            }
                        }
                        delay(ChatReplayPacing.replayTickMs(kickReplayEmitIntervalMs, kickReplaySpeed()))
                    }
                }
                launch {
                    while (currentCoroutineContext().isActive) {
                        try {
                            ensureCurrentGeneration()
                            ChatReplayPacing.awaitPlayback(kickReplayIsPlaying, kickReplayPollIntervalMs)
                            ensureCurrentGeneration()
                            val rawPosition = getCurrentPosition()?.coerceAtLeast(0L)
                            if (rawPosition == null) {
                                delay(kickReplayPollIntervalMs)
                                continue
                            }
                            val position = replayPosition(rawPosition)
                            val playbackTimestampMs = section.timestampAt(position)
                            // Fetch from the deepest point already buffered rather than from the
                            // playhead, so each poll extends the buffer instead of re-requesting
                            // the window we are currently playing out.
                            val bufferedThroughMs = maxOf(kickReplayQueuedThroughMs ?: playbackTimestampMs, playbackTimestampMs)
                            val bufferedAheadMs = bufferedThroughMs - playbackTimestampMs
                            // Rewind one bucket before re-requesting. A page can end part way
                            // through a second, and if the endpoint treats start_time as exclusive,
                            // resuming exactly at the last message would drop the rest of that
                            // second. The overlap costs one redundant second per poll, which
                            // queueKickReplayMessages already discards by message id.
                            val fetchFromMs = (bufferedThroughMs - ChatReplayPacing.SPREAD_WINDOW_MS)
                                .coerceAtLeast(playbackTimestampMs)
                            val startTime = formatIso8601Utc(fetchFromMs)
                            logKickReplayChat(stage = "timeline_tick", sessionKey = sessionKey) {
                                "positionMs=$position startTime=$startTime bufferedAheadMs=$bufferedAheadMs pending=${kickReplayPendingMessages.size}"
                            }
                            if (bufferedAheadMs >= kickReplayTargetLookaheadMs) {
                                // Deep enough already; skipping the request keeps the poll rate off
                                // Kick's API when there is nothing to gain.
                                delay(kickReplayPollIntervalMs)
                                continue
                            }
                            val timelineMessages = fetchKickHistoryMessages(
                                messageSources = kickMessageSources,
                                startTime = startTime,
                                channelId = channelId,
                                channelLogin = channelLogin,
                                debugSessionKey = sessionKey,
                                debugPhase = "timeline",
                                maxPages = kickReplayTimelineMaxPages,
                                minTimestampMs = playbackTimestampMs,
                            )
                            ensureCurrentGeneration()
                            val queueStats = queueKickReplayMessages(timelineMessages, section)
                            if (queueStats.queued > 0 || queueStats.alreadyQueued > 0) {
                                logKickReplayChat(stage = "queue", sessionKey = sessionKey) {
                                    "phase=timeline ${messageRangeSummary(timelineMessages)} total=${queueStats.total} queued=${queueStats.queued} alreadyEmitted=${queueStats.alreadyEmitted} alreadyQueued=${queueStats.alreadyQueued} pending=${kickReplayPendingMessages.size}"
                                }
                            }
                            val nextDelay = if (bufferedAheadMs < kickReplayLowBufferThresholdMs && queueStats.queued > 0) {
                                250L
                            } else {
                                kickReplayPollIntervalMs
                            }
                            delay(nextDelay)
                        } catch (e: CancellationException) {
                            cancelReplayPhase(sessionKey, "timeline", e)
                        } catch (e: Exception) {
                            logKickReplayChat(stage = "error", sessionKey = sessionKey) {
                                "phase=timeline error=${e::class.java.simpleName}:${e.message}"
                            }
                            delay(kickReplayPollIntervalMs)
                        }
                    }
                }
            }
            logKickReplayChat(stage = "session_end", sessionKey = sessionKey) {
                "reason=job_inactive"
            }
        }
    }

    private fun getClearMessage(
        chatMessage: ChatMessage,
        deletedMessage: ChatMessage?,
        nameDisplay: String?,
        deletedBy: String? = null,
    ): ChatMessage {
        val login = deletedMessage?.userLogin ?: chatMessage.userLogin
        val userName = if (deletedMessage?.userName != null && login != null && !login.equals(deletedMessage.userName, true)) {
            when (nameDisplay) {
                "0" -> "${deletedMessage.userName}(${login})"
                "1" -> deletedMessage.userName
                else -> login
            }
        } else {
            deletedMessage?.userName ?: login
        }
        val deletedText = deletedMessage?.message ?: chatMessage.message
        val message = if (!deletedBy.isNullOrBlank()) {
            if (deletedText.isNullOrBlank()) {
                ContextCompat.getString(applicationContext, R.string.chat_clearmsg_by_generic).format(deletedBy)
            } else {
                ContextCompat.getString(applicationContext, R.string.chat_clearmsg_by).format(deletedBy, deletedText)
            }
        } else if (userName.isNullOrBlank() && deletedText.isNullOrBlank()) {
            ContextCompat.getString(applicationContext, R.string.chat_clearmsg_generic)
        } else {
            ContextCompat.getString(applicationContext, R.string.chat_clearmsg).format(
                userName ?: ContextCompat.getString(applicationContext, R.string.pinned_gift_unknown_user),
                deletedText ?: ""
            )
        }
        val messageIndex = message.indexOf(": ") + 2
        return ChatMessage(
            userId = deletedMessage?.userId,
            userLogin = login,
            userName = deletedMessage?.userName,
            systemMsg = message,
            emotes = deletedMessage?.emotes?.map {
                ChatEmote(
                    id = it.id,
                    begin = it.begin + messageIndex,
                    end = it.end + messageIndex
                )
            },
            timestamp = chatMessage.timestamp,
            fullMsg = chatMessage.fullMsg
        )
    }

    private fun createDeletedMessage(chatMessage: ChatMessage): ChatMessage = chatMessage.copyContent(isDeleted = true)

    private suspend fun markMessageDeleted(targetId: String?, fallbackMessage: ChatMessage? = null): ChatMessage? {
        if (!targetId.isNullOrBlank()) {
            recordDeletedMessageId(targetId)
        }
        synchronized(rawChatMessages) {
            fun sameRawUser(candidate: ChatMessage): Boolean {
                return fallbackMessage != null && (
                    (!fallbackMessage.userId.isNullOrBlank() && candidate.userId == fallbackMessage.userId) ||
                        (!fallbackMessage.userLogin.isNullOrBlank() && candidate.userLogin.equals(fallbackMessage.userLogin, true)) ||
                        (!fallbackMessage.userName.isNullOrBlank() && candidate.userName.equals(fallbackMessage.userName, true))
                    )
            }

            val rawIndex = when {
                !targetId.isNullOrBlank() -> rawChatMessages.indexOfLast { matchesTargetMessageId(it.id, targetId) }
                fallbackMessage != null -> rawChatMessages.indexOfLast { candidate ->
                    !candidate.isDeleted &&
                        candidate.message == fallbackMessage.message &&
                        sameRawUser(candidate)
                }
                else -> -1
            }.takeIf { it != -1 } ?: when {
                fallbackMessage != null && !fallbackMessage.message.isNullOrBlank() -> rawChatMessages.indexOfLast { candidate ->
                    !candidate.isDeleted && candidate.message == fallbackMessage.message
                }
                fallbackMessage != null -> rawChatMessages.indexOfLast { candidate ->
                    !candidate.isDeleted && sameRawUser(candidate)
                }
                else -> -1
            }
            if (rawIndex != -1) {
                rawChatMessages[rawIndex] = createDeletedMessage(rawChatMessages[rawIndex])
            }
        }
        val update = synchronized(chatMessages) {
            fun sameUser(candidate: ChatMessage): Boolean {
                return fallbackMessage != null && (
                    (!fallbackMessage.userId.isNullOrBlank() && candidate.userId == fallbackMessage.userId) ||
                        (!fallbackMessage.userLogin.isNullOrBlank() && candidate.userLogin.equals(fallbackMessage.userLogin, true)) ||
                        (!fallbackMessage.userName.isNullOrBlank() && candidate.userName.equals(fallbackMessage.userName, true))
                    )
            }

            val index = when {
                !targetId.isNullOrBlank() -> chatMessages.indexOfLast { matchesTargetMessageId(it.id, targetId) }
                fallbackMessage != null -> chatMessages.indexOfLast { candidate ->
                    !candidate.isDeleted &&
                        candidate.message == fallbackMessage.message &&
                        sameUser(candidate)
                }
                else -> -1
            }.takeIf { it != -1 } ?: when {
                fallbackMessage != null && !fallbackMessage.message.isNullOrBlank() -> chatMessages.indexOfLast { candidate ->
                    !candidate.isDeleted && candidate.message == fallbackMessage.message
                }
                fallbackMessage != null -> chatMessages.indexOfLast { candidate ->
                    !candidate.isDeleted && sameUser(candidate)
                }
                else -> -1
            }
            if (index == -1) {
                null
            } else {
                val updatedMessage = createDeletedMessage(chatMessages[index])
                chatMessages[index] = updatedMessage
                index to updatedMessage
            }
        }
        update?.let { updateMessages.emit(MessageUpdate(listOf(it.second))) }
        return update?.second
    }

    private suspend fun markUserMessagesDeleted(userId: String?, userLogin: String?, userName: String?) {
        fun shouldDelete(message: ChatMessage): Boolean =
            !message.isReply && !message.isDeleted && (
                (!userId.isNullOrBlank() && message.userId == userId) ||
                    (!userLogin.isNullOrBlank() && message.userLogin.equals(userLogin, true)) ||
                    (!userName.isNullOrBlank() && message.userName.equals(userName, true))
                )

        optimisticChatTracker.markDeferredMessagesDeleted(::shouldDelete)
        synchronized(rawChatMessages) {
            rawChatMessages.replaceAll { message ->
                if (shouldDelete(message)) createDeletedMessage(message) else message
            }
        }
        val updates = synchronized(chatMessages) {
            chatMessages.mapIndexedNotNull { index, message ->
                if (shouldDelete(message)) {
                    val updatedMessage = createDeletedMessage(message)
                    chatMessages[index] = updatedMessage
                    updatedMessage
                } else {
                    null
                }
            }
        }
        if (updates.isNotEmpty()) {
            updateMessages.emit(MessageUpdate(updates))
        }
    }

    suspend fun onMessage(message: ChatMessage, replayGeneration: Long? = null) {
        val delayMs = effectiveDelayMs()
        if (delayMs > 0L) {
            val sessionGeneration = chatSessionGeneration
            viewModelScope.launch {
                delay(delayMs)
                if (replayGeneration != null) {
                    ChatReplayPacing.awaitPlayback(isPlaying = {
                        replayGeneration != kickReplayGeneration.get() || kickReplayIsPlaying()
                    })
                    if (replayGeneration != kickReplayGeneration.get()) return@launch
                }
                if (sessionGeneration == chatSessionGeneration) processMessage(message)
            }
        } else {
            processMessage(message)
        }
    }

    private suspend fun processMessage(message: ChatMessage) {
        val effectiveMessage = applyKnownDeletion(message)
        synchronized(rawChatMessages) {
            rawChatMessages.add(effectiveMessage)
            var removeCount = 0
            while (rawChatMessages.size > messageLimit) {
                val removed = rawChatMessages.removeFirst()
                if (!isMutedMessage(removed)) {
                    removeCount++
                }
            }
            synchronized(chatMessages) {
                repeat(removeCount.coerceAtMost(chatMessages.size)) {
                    chatMessages.removeFirst()
                }
                val visibleMessage = effectiveMessage.takeUnless(::isMutedMessage)
                if (visibleMessage != null) {
                    chatMessages.add(visibleMessage)
                    // Assign the row's alternating-shadow slot here, while we know it is the one
                    // message at the tail without one. Leaving it to bind time made every bind
                    // pay for a full sweep of the list looking for unassigned slots.
                    ChatListParityUtils.assignSlotForAppendedMessage(chatMessages)
                }
                if (newMessage.subscriptionCount.value > 0 && visibleMessage != null) {
                    Triple(visibleMessage, chatMessages.lastIndex, removeCount)
                } else {
                    null
                }
            }
        }?.let {
            newMessage.emit(it)
        }
    }

    /**
     * The channel owner's own 7TV paint/badge otherwise only arrives through EventApi deltas,
     * so a fresh chat session rendered no streamer flair until some cosmetic event happened to
     * fire. Fetch the equipped style up front and hydrate missing definitions via the public
     * GQL endpoint. Chatters also arrive from deltas; the bulk active-chatters
     * roster is fetched separately in loadActiveChatters.
     */
    private fun hydrateStvChannelCosmetics(channelId: String?) {
        val id = channelId?.takeIf { it.isNotBlank() } ?: return
        val prefs = applicationContext.prefs()
        val showPaints = prefs.getBoolean(AppConstants.CHAT_SHOW_PAINTS, true)
        val showBadges = prefs.getBoolean(AppConstants.CHAT_SHOW_STV_BADGES, true)
        if (!showPaints && !showBadges) return
        val networkLibrary = prefs.getString(AppConstants.NETWORK_LIBRARY, "OkHttp")
        viewModelScope.launch(Dispatchers.IO) {
            val (paintId, badgeId) = runCatching { playerRepository.loadStvChannelStyle(networkLibrary, id) }.getOrNull()
                ?: return@launch
            val wantPaint = showPaints && !paintId.isNullOrBlank()
            val wantBadge = showBadges && !badgeId.isNullOrBlank()
            if (!wantPaint && !wantBadge) return@launch
            val missingPaint = wantPaint && synchronized(namePaints) {
                ChatAdapterUtils.lookupNamePaint(namePaints, paintId) == null
            }
            val missingBadge = wantBadge && synchronized(stvBadges) {
                ChatAdapterUtils.lookupStvBadge(stvBadges, badgeId) == null
            }
            if (missingPaint || missingBadge) {
                runCatching {
                    playerRepository.loadStvCosmetics(
                        paintIds = if (missingPaint) listOf(paintId) else emptyList(),
                        badgeIds = if (missingBadge) listOf(badgeId) else emptyList(),
                    )
                }.getOrNull()?.let { defs ->
                    StvEventApiUtils.hydrateFromGql(defs, prefs.getBoolean(AppConstants.CHAT_USE_WEBP, true)).forEach { result ->
                        when (result) {
                            is StvEventApiUtils.Cosmetic.Paint -> if (wantPaint && result.paint.id == paintId) {
                                synchronized(namePaints) {
                                    namePaints.removeAll { it.id == result.paint.id }
                                    namePaints.add(result.paint)
                                }
                            }
                            is StvEventApiUtils.Cosmetic.Badge -> if (wantBadge && result.badge.id == badgeId) {
                                synchronized(stvBadges) {
                                    stvBadges.removeAll { it.id == result.badge.id }
                                    stvBadges.add(result.badge)
                                }
                            }
                        }
                    }
                }
            }
            val changed = synchronized(stvUsers) {
                val existing = ChatAdapterUtils.lookupStvUser(stvUsers, id)
                if (existing != null) {
                    var touched = false
                    if (existing.paintId.isNullOrBlank() && wantPaint) {
                        existing.paintId = paintId
                        touched = true
                    }
                    if (existing.badgeId.isNullOrBlank() && wantBadge) {
                        existing.badgeId = badgeId
                        touched = true
                    }
                    touched
                } else {
                    stvUsers.add(StvUser(
                        userId = id,
                        paintId = paintId?.takeIf { wantPaint },
                        badgeId = badgeId?.takeIf { wantBadge },
                    ))
                    true
                }
            }
            if (changed) {
                updateUserMessages.emit(id)
            }
        }
    }

    fun startLiveChat(channelId: String?, channelLogin: String) {
        stopLiveChat()
        activeBannerChannelScope = channelLogin.trim().lowercase(Locale.ROOT)
        val channelScope = normalizeChannelScope(channelLogin, channelId)
        val (prefetchAccountKey, prefetchStartRevision) = synchronized(ownIdentityLock) {
            syncOwnIdentityScopeLocked(channelScope) to ownIdentityRevision
        }
        kickViewerCount.value = null
        val sessionGeneration = chatSessionGeneration
        val networkLibrary = applicationContext.prefs().getString(AppConstants.NETWORK_LIBRARY, "OkHttp")
        val accountId = getKickAccountId()
        val isLoggedIn = com.xtrakick.app.util.AuthStateHelper.isKickLoggedIn(applicationContext)
        val showUserNotice = applicationContext.prefs().getBoolean(AppConstants.CHAT_SHOW_USERNOTICE, true)
        val showClearMsg = applicationContext.prefs().getBoolean(AppConstants.CHAT_SHOW_CLEARMSG, true)
        val showClearChat = applicationContext.prefs().getBoolean(AppConstants.CHAT_SHOW_CLEARCHAT, true)
        val notifyKickPoints = applicationContext.prefs().getBoolean(AppConstants.CHAT_POINTS_NOTIFY, true)
        val showPolls = applicationContext.prefs().getBoolean(AppConstants.CHAT_POLLS_SHOW, true)
        val showPredictions = applicationContext.prefs().getBoolean(AppConstants.CHAT_PREDICTIONS_SHOW, true)
        val nameDisplay = applicationContext.prefs().getString(AppConstants.UI_NAME_DISPLAY, "1")
        val showWebSocketDebugInfo = applicationContext.prefs().getBoolean(AppConstants.DEBUG_WEBSOCKET_INFO, false)
        if (showWebSocketDebugInfo) {
            Log.d("WebSocketRuntime", "connect chat snapshot=${WebSocketRuntime.snapshot()}")
        }
        val debugKickRealtimeChat = BuildConfig.DEBUG && applicationContext.prefs().getBoolean(AppConstants.DEBUG_KICK_REALTIME_CHAT, false)
        seedKickMessageIdsFromCurrentMessages()
        viewModelScope.launch {
            runCatching { kickRepository.getInitialPinnedGift(channelLogin, channelId) }.getOrNull()?.let { update ->
                if (sessionGeneration != chatSessionGeneration) return@launch
                if (update.cleared) {
                    clearPinnedGift()
                } else {
                    updatePinnedGift(update.pinnedGift)
                }
            }
        }
        loadKickInitialRoomStateIfNeeded(channelId, channelLogin)
        loadKickUserRelationship(channelLogin, currentChatChannelName)
        hydrateStvChannelCosmetics(channelId)
        chatReadJob = viewModelScope.launch {
            val resolvedChannel = runCatching {
                kickRepository.getChannel(channelLogin)
            }.recoverCatching { error ->
                if (error is CancellationException) throw error
                channelId?.takeIf { it.isNotBlank() }?.let { fallbackChannelId ->
                    kickRepository.getChannel(fallbackChannelId)
                } ?: throw error
            }.getOrNull()
            currentCoroutineContext().ensureActive()
            (resolvedChannel?.userId ?: resolvedChannel?.user?.id)?.let { broadcasterUserId ->
                channelLogin.trim().takeIf { it.isNotBlank() }?.let { kickBroadcasterUserIds[it] = broadcasterUserId }
                channelId?.trim()?.takeIf { it.isNotBlank() }?.let { kickBroadcasterUserIds[it] = broadcasterUserId }
                resolvedChannel?.id?.toString()?.takeIf { it.isNotBlank() }?.let { kickBroadcasterUserIds[it] = broadcasterUserId }
                resolvedChannel?.slug?.trim()?.takeIf { it.isNotBlank() }?.let { kickBroadcasterUserIds[it] = broadcasterUserId }
            }
            val effectiveChannelId = resolvedChannel?.id?.toString()?.takeIf { it.isNotBlank() }
                ?: channelId?.takeIf { it.isNotBlank() }
            val livestreamId = resolvedChannel?.livestream?.id?.toString()?.takeIf { it.isNotBlank() }
                ?: runCatching { kickRepository.getChannelLivestream(channelLogin)?.id?.toString() }.getOrNull()?.takeIf { it.isNotBlank() }
            val categoryId = resolvedChannel?.livestream?.category?.id?.toString()?.takeIf { it.isNotBlank() }
            val fallbackId = effectiveChannelId ?: channelLogin
            val confirmedChatroomId = resolvedChannel?.let(kickRepository::getChatroomId)
            val kickChatroomId = if (!effectiveChannelId.isNullOrBlank() || confirmedChatroomId != null) {
                resolveKickRealtimeChatroomId(effectiveChannelId.orEmpty(), channelLogin, confirmedChatroomId)
            } else {
                fallbackId
            }
            currentKickChatroomId = kickChatroomId
            if (debugKickRealtimeChat) {
                Log.d("KickRealtimeChat", "resolved chatroomId=$kickChatroomId channelId=$effectiveChannelId channelLogin=$channelLogin confirmedByChannel=${confirmedChatroomId != null}")
            }
            if (!isActive || sessionGeneration != chatSessionGeneration) {
                return@launch
            }
            if (isLoggedIn && kickRepository.hasKickAccountFollowCapability() && !effectiveChannelId.isNullOrBlank()) {
                launch(Dispatchers.IO) {
                    val resolvedUserId = accountId?.trim()?.takeIf { it.isNotBlank() && it.all(Char::isDigit) }
                        ?: runCatchingPreserveCancellation { kickRepository.getKickWebUserId() }.getOrNull()
                        ?: return@launch
                    val state = runCatchingPreserveCancellation {
                        kickRepository.getKickChatIdentity(
                            channelId = effectiveChannelId,
                            userId = resolvedUserId,
                            chatScopeId = kickChatroomId,
                        )
                    }.getOrNull() ?: return@launch
                    if (sessionGeneration == chatSessionGeneration) {
                        cacheOwnIdentityFromState(
                            state = state,
                            channelScope = normalizeChannelScope(channelLogin, effectiveChannelId),
                            expectedAccountKey = prefetchAccountKey,
                            expectedRevision = prefetchStartRevision,
                        )
                    }
                }
            }
            val kickCentrifugoListener = KickCentrifugoChatListener(
                channelLogin,
                effectiveChannelId,
                nameDisplay,
                showUserNotice,
                showClearMsg,
                showClearChat,
                notifyKickPoints,
                showPolls,
                showPredictions,
                debugKickRealtimeChat,
                sessionGeneration
            )
            // Resolve the realtime provider config up front so the server decides
            // whether Centrifugo runs at all (mirrors the official app's realtime
            // provider-config flow). Centrifugo stays advisory-only: on config failure
            // it still starts as before, but a config that lists only other providers
            // skips it entirely.
            var centrifugoConnection = runCatching {
                kickRepository.getCentrifugoChatConnection(effectiveChannelId)
            }.getOrNull()
            val centrifugoEnabledByServer = centrifugoConnection == null ||
                centrifugoConnection.providers.isEmpty() ||
                centrifugoConnection.providers.any { it.equals("centrifugo", ignoreCase = true) }

            val hasKickWebsiteSession = kickRepository.hasUsableKickWebsiteSession()
            val publicChannelNames = if (!categoryId.isNullOrBlank()) listOf("drops_category_$categoryId") else emptyList()
            val privateChannelNames = if (hasKickWebsiteSession) {
                KickCentrifugoChatWebSocket.buildPrivateChannelNames(accountId, livestreamId)
            } else {
                emptyList()
            }

            var initialCentrifugoConnection = centrifugoConnection
            kickCentrifugoChatWebSocket = KickCentrifugoChatWebSocket(
                chatroomId = kickChatroomId,
                channelId = effectiveChannelId,
                publicChannelNames = publicChannelNames,
                privateChannelNames = privateChannelNames,
                fetchConnectionUrl = {
                    val initial = initialCentrifugoConnection
                    if (initial != null) {
                        initialCentrifugoConnection = null
                        initial.wsUrl
                    } else {
                        val refreshed = kickRepository.getCentrifugoChatConnection(effectiveChannelId)
                        if (refreshed != null) centrifugoConnection = refreshed
                        (refreshed ?: centrifugoConnection)?.wsUrl
                    }
                },
                // The connection token must be minted for the client id used in the
                // connection request, so reuse it instead of generating a fresh UUID.
                fetchAuthToken = { kickRepository.getCentrifugoToken(centrifugoConnection?.clientId) },
                fetchChannelToken = { channelName -> kickRepository.getCentrifugoChannelToken(channelName) },
                trustManager = trustManager,
                listener = kickCentrifugoListener,
                debugLogging = debugKickRealtimeChat
            )
            val centrifugoJob = if (centrifugoEnabledByServer) {
                kickCentrifugoChatWebSocket?.connect(this)
            } else {
                if (debugKickRealtimeChat) {
                    Log.d("KickRealtimeChat", "centrifugo skipped: server provider config excludes it")
                }
                null
            }

            listOfNotNull(centrifugoJob).joinAll()
        }
        updateChannelPointsBalance(null)
        updateChannelPointRewards(emptyList(), false)
        val showNamePaints = applicationContext.prefs().getBoolean(AppConstants.CHAT_SHOW_PAINTS, true)
        val showStvBadges = applicationContext.prefs().getBoolean(AppConstants.CHAT_SHOW_STV_BADGES, true)
        val showPersonalEmotes = applicationContext.prefs().getBoolean(AppConstants.CHAT_SHOW_PERSONAL_EMOTES, true)
        val stvLiveUpdates = applicationContext.prefs().getBoolean(AppConstants.CHAT_STV_LIVE_UPDATES, true)
        if ((showNamePaints || showStvBadges || showPersonalEmotes || stvLiveUpdates) && !channelId.isNullOrBlank()) {
            val useWebp = applicationContext.prefs().getBoolean(AppConstants.CHAT_USE_WEBP, true)
            stvEventApi = StvEventApiWebSocket(
                channelId = channelId,
                trustManager = trustManager,
                listener = StvEventApiListener(useWebp, showNamePaints, showStvBadges, showPersonalEmotes, stvLiveUpdates, networkLibrary, isLoggedIn, accountId, channelId, showWebSocketDebugInfo, sessionGeneration)
            )
            stvEventApiJob = stvEventApi?.connect(viewModelScope)
            if (isLoggedIn && !accountId.isNullOrBlank()) {
                viewModelScope.launch {
                    try {
                        stvUserId = playerRepository.getStvUser(networkLibrary, accountId).takeIf { !it.isNullOrBlank() }
                    } catch (e: Exception) {

                    }
                }
            }
        }
    }

    fun refreshKickChannelPointState(
        networkLibrary: String?,
        channelId: String?,
        channelLogin: String?,
        forceRefresh: Boolean = false,
        verifyChannelLive: Boolean = false,
    ) {
        loadKickChannelPointState(networkLibrary, channelId, channelLogin, forceRefresh, verifyChannelLive)
    }

    private inline fun <T> runCatchingPreserveCancellation(block: () -> T): Result<T> =
        runCatching(block).onFailure { if (it is CancellationException) throw it }

    private fun cancelChannelPointStateRefresh() {
        channelPointStateGeneration++
        channelPointStateJob?.cancel()
        channelPointStateJob = null
    }

    private fun loadKickChannelPointState(
        networkLibrary: String?,
        channelId: String?,
        channelLogin: String?,
        forceRefresh: Boolean = false,
        verifyChannelLive: Boolean = false,
    ) {
        if (channelLogin.isNullOrBlank()) {
            cancelChannelPointStateRefresh()
            updateChannelPointsBalance(null)
            updateChannelPointRewards(emptyList(), false)
            latestPoll.value = null
            latestPrediction.value = null
            return
        }
        val expectedGeneration = ++channelPointStateGeneration
        channelPointStateJob?.cancel()
        val normalizedScope = channelLogin.trim().lowercase(Locale.ROOT)
        activeBannerChannelScope = normalizedScope
        channelPointStateJob = viewModelScope.launch {
            val cachedChannel = kickRepository.getCachedChannel(channelLogin)
            val shouldRefreshChannel = forceRefresh ||
                verifyChannelLive ||
                streamId.isNullOrBlank() ||
                cachedChannel?.livestream?.id?.toString() != streamId
            val channelState = runCatchingPreserveCancellation {
                kickRepository.getChannel(channelLogin, prefetchBadgeCatalog = false, forceRefresh = shouldRefreshChannel)
            }.getOrNull()
            if (expectedGeneration != channelPointStateGeneration || kickReplayFallbackEnabled) return@launch
            val isChannelLive = when {
                channelState != null -> channelState.livestream != null
                verifyChannelLive -> false
                !streamId.isNullOrBlank() -> true
                else -> false
            }
            val streamStartedAtMs = channelState?.livestream?.createdAt
                ?.takeUnless { it.isBlank() }
                ?.let(KickApiHelper::parseIso8601DateUTC)
            runCatchingPreserveCancellation {
                kickRepository.getKickWebPoll(channelLogin)
            }.onSuccess { fetchedPoll ->
                if (expectedGeneration != channelPointStateGeneration || kickReplayFallbackEnabled) return@launch
                if (fetchedPoll == null) {
                    latestPoll.value = null
                    if (poll.value?.isActive() == true) {
                        clearPollState(resetUsedId = true)
                    }
                } else {
                    latestPoll.value = fetchedPoll
                    val matchesActivePoll = fetchedPoll.id != null && poll.value?.id == fetchedPoll.id
                    if (fetchedPoll.isActive() || matchesActivePoll) {
                        applyPollUpdate(fetchedPoll)
                    }
                }
            }
            runCatchingPreserveCancellation {
                kickRepository.getLatestKickPrediction(channelLogin)
            }.onSuccess { fetchedPrediction ->
                if (expectedGeneration != channelPointStateGeneration || kickReplayFallbackEnabled) return@launch
                if (fetchedPrediction != null) {
                    latestPrediction.value = fetchedPrediction
                    val canOpenOffline = fetchedPrediction.isActive() || fetchedPrediction.endedAt != null
                    if ((isChannelLive || canOpenOffline) &&
                        shouldOpenPredictionFromRefresh(fetchedPrediction, streamStartedAtMs)
                    ) {
                        applyPredictionUpdate(fetchedPrediction)
                    }
                }
            }
            val fallbackResult = runCatchingPreserveCancellation {
                kickRepository.getChannelPointRewards(
                    channelSlug = channelLogin,
                    channelId = channelId,
                    forceRefresh = forceRefresh,
                )
            }.getOrNull()
            val isOwnerChannel = getKickAccountLogin()?.equals(channelLogin, ignoreCase = true) == true
            val configuredScopes = applicationContext.prefs().getString(AppConstants.KICK_SCOPES, null)
            val canReadOfficialRewards = isOwnerChannel &&
                (
                    KickOAuthConfig.hasScopes(configuredScopes, setOf("channel:rewards:read")) ||
                        KickOAuthConfig.hasScopes(configuredScopes, setOf("channel:rewards:write"))
                    )
            val officialRewards = if (canReadOfficialRewards) {
                runCatchingPreserveCancellation { kickRepository.getOfficialChannelRewards(networkLibrary) }
                    .getOrDefault(emptyList())
                    .map(::toChannelPointReward)
            } else {
                emptyList()
            }
            if (expectedGeneration != channelPointStateGeneration || kickReplayFallbackEnabled) return@launch
            val mergedRewards = LinkedHashMap<String, ChannelPointReward>()
            fallbackResult?.rewards.orEmpty().forEach { reward ->
                val key = reward.id ?: "${reward.title.orEmpty()}|${reward.cost ?: -1}"
                mergedRewards[key] = reward
            }
            officialRewards.forEach { reward ->
                val key = reward.id ?: "${reward.title.orEmpty()}|${reward.cost ?: -1}"
                val existing = mergedRewards[key]
                mergedRewards[key] = if (existing == null) {
                    reward
                } else {
                    existing.copy(
                        title = reward.title ?: existing.title,
                        cost = reward.cost ?: existing.cost,
                        backgroundColor = reward.backgroundColor ?: existing.backgroundColor,
                        isEnabled = reward.isEnabled ?: existing.isEnabled,
                        isUserInputRequired = reward.isUserInputRequired ?: existing.isUserInputRequired,
                        prompt = reward.prompt ?: existing.prompt,
                    )
                }
            }
            fallbackResult?.balance?.let(::updateChannelPointsBalance)
            updateChannelPointRewards(
                rewards = mergedRewards.values.toList(),
                available = fallbackResult?.available == true || officialRewards.isNotEmpty()
            )
        }
    }

    private fun toChannelPointReward(reward: KickOfficialReward): ChannelPointReward {
        return ChannelPointReward(
            id = reward.id,
            title = reward.title,
            cost = reward.cost,
            backgroundColor = reward.backgroundColor,
            isEnabled = reward.isEnabled,
            isUserInputRequired = reward.isUserInputRequired,
            prompt = reward.description,
        )
    }

    fun stopLiveChat() {
        lastLiveDisconnectElapsedRealtimeMs = SystemClock.elapsedRealtime()
        chatSessionGeneration++
        failedDraft.value = null
        markIntentionalChatDisconnect()
        if (applicationContext.prefs().getBoolean(AppConstants.DEBUG_WEBSOCKET_INFO, false)) {
            Log.d("WebSocketRuntime", "disconnect chat snapshot(before)=${WebSocketRuntime.snapshot()}")
        }
        kickChatJob?.cancel()
        kickChatJob = null
        val readJob = chatReadJob
        chatReadJob = null
        readJob?.cancel()
        val eventJob = stvEventApiJob
        stvEventApiJob = null
        eventJob?.cancel()
        synchronized(kickMessageIds) {
            kickMessageIds.clear()
        }
        synchronized(recentDeletedMessageIds) {
            recentDeletedMessageIds.clear()
        }
        optimisticChatTracker.clear()
        val centrifugoSocket = kickCentrifugoChatWebSocket
        if (centrifugoSocket != null) {
            MainScope().launch(Dispatchers.IO) {
                centrifugoSocket.disconnect(readJob)
            }
        }
        kickCentrifugoChatWebSocket = null
        currentKickChatroomId = null
        val eventSocket = stvEventApi
        stvEventApi = null
        if (eventSocket != null) {
            MainScope().launch(Dispatchers.IO) {
                eventSocket.disconnect(eventJob)
            }
        }
        if (applicationContext.prefs().getBoolean(AppConstants.DEBUG_WEBSOCKET_INFO, false)) {
            Log.d("WebSocketRuntime", "disconnect chat snapshot(after)=${WebSocketRuntime.snapshot()}")
        }
    }

    fun isActive(): Boolean {
        if (!autoReconnect) {
            return false
        }
        return kickLivePollingFallbackActive || kickChatJob?.isActive == true || chatReadJob?.isActive == true
    }

    fun disconnect() {
        recentMessagesJob?.cancel()
        cancelChannelPointStateRefresh()
        stopLiveChat()
        kickReplaySessionKey = null
        usedRaidId = null
        raidClosed = true
        clearPollState(resetUsedId = true)
        clearPredictionState(resetUsedId = true)
        viewModelScope.launch {
            clearChatBuffers(rawChatMessages, chatMessages).let {
                removeMessages.emit(it)
            }
            onMessage(ChatMessage(systemMsg = ContextCompat.getString(applicationContext, R.string.disconnected)))
        }
        if (!hideRaid.value) {
            hideRaid.value = true
        }
        clearPinnedGift()
        updateChannelPointsBalance(null)
        updateChannelPointRewards(emptyList(), false)
        roomState.value = RoomState("0", "-1", "0", "0", "0")
        kickInitialRoomStateLoaded = false
        kickUserRelationshipJob?.cancel()
        isFetchingUserRelationship = false
        channelUserRelationship.value = null
        chatRestriction.value = null
        autoReconnect = false
    }

    private inner class KickCentrifugoChatListener(
        private val channelLogin: String,
        private val channelId: String?,
        private val nameDisplay: String?,
        private val showUserNotice: Boolean,
        private val showClearMsg: Boolean,
        private val showClearChat: Boolean,
        private val notifyPoints: Boolean,
        private val showPolls: Boolean,
        private val showPredictions: Boolean,
        private val debugLogging: Boolean,
        private val sessionGeneration: Long,
    ) : KickCentrifugoChatWebSocket.Listener {
        override suspend fun onConnect() {
            if (sessionGeneration != chatSessionGeneration) return
            kickRealtimeReconnectAttempt = 0
            DiagnosticLogger.i("KickRealtimeChat", "connected to $channelLogin suppressed from chat timeline")
        }

        override suspend fun onChatEvent(eventName: String, channelName: String?, messageJson: String) {
            if (sessionGeneration != chatSessionGeneration) return
            kickRepository.parseKickLivestreamViewerCount(eventName, messageJson)?.let { count ->
                kickViewerCount.value = count to SystemClock.elapsedRealtime()
                return
            }
            val normalizedEvent = eventName.trim().lowercase(Locale.ROOT)
            if (kickRepository.isKickLivestreamOfflineEvent(eventName, messageJson)) {
                withContext(Dispatchers.Main.immediate) {
                    if (sessionGeneration == chatSessionGeneration) {
                        clearLiveEngagementOnOffline()
                        refreshKickChannelPointState(
                            applicationContext.prefs().getString(AppConstants.NETWORK_LIBRARY, "OkHttp"),
                            channelId,
                            channelLogin,
                            verifyChannelLive = true,
                        )
                    }
                }
                return
            }
            if (normalizedEvent == "polldeleteevent" || normalizedEvent == "app\\events\\polldeleteevent") {
                val parsedDelete = kickRepository.parseKickRealtimePollUpdate(eventName, messageJson)
                withContext(Dispatchers.Main.immediate) {
                    if (sessionGeneration == chatSessionGeneration) {
                        handlePollDeleteEvent(parsedDelete)
                    }
                }
                return
            }
            kickRepository.parseKickLiveNotificationEvent(eventName, messageJson)?.let { liveEvent ->
                viewModelScope.launch {
                    shownNotificationsRepository.showLiveNotificationFromEvent(
                        context = applicationContext,
                        event = liveEvent,
                        source = ShownNotificationsRepository.EVENT_SOURCE_CHAT,
                    )
                }
                return
            }
            kickRepository.parseKickRealtimeChannelPointsUpdate(eventName, messageJson)?.let { pointsUpdate ->
                val currentAccountId = getKickAccountId()
                val isCurrentUser = currentAccountId.isNullOrBlank() || pointsUpdate.userId.isNullOrBlank() || currentAccountId == pointsUpdate.userId
                val isCurrentChannel = channelId.isNullOrBlank() || pointsUpdate.channelId.isNullOrBlank() || channelId == pointsUpdate.channelId
                if (isCurrentUser && isCurrentChannel) {
                    updateChannelPointsBalance(pointsUpdate.balance)
                    if (notifyPoints && pointsUpdate.reason.equals("EARNED", ignoreCase = true) && (pointsUpdate.points ?: 0) > 0) {
                        DiagnosticLogger.i("KickRealtimeChat", "channel points earned suppressed from chat: ${pointsUpdate.points}")
                    }
                }
            }
            if (showPolls) {
                kickRepository.parseKickRealtimePollUpdate(eventName, messageJson)?.let { parsedPoll ->
                    withContext(Dispatchers.Main.immediate) {
                        if (sessionGeneration == chatSessionGeneration) {
                            applyPollUpdate(parsedPoll)
                        }
                    }
                    return
                }
            }
            if (showPredictions) {
                kickRepository.parseKickRealtimePredictionUpdate(eventName, messageJson)?.let { parsedPrediction ->
                    withContext(Dispatchers.Main.immediate) {
                        if (sessionGeneration == chatSessionGeneration) {
                            applyPredictionUpdate(parsedPrediction)
                        }
                    }
                    return
                }
            }
            if (normalizedEvent == "chatroomclearevent" || normalizedEvent == "app\\events\\chatroomclearevent") {
                if (showClearChat) {
                    clearChatMessages()
                    emitKickMessages(
                        listOf(
                            ChatMessage(
                                id = "kick_clear_chat:${messageJson.hashCode()}",
                                systemMsg = ContextCompat.getString(applicationContext, R.string.chat_clear),
                                msgId = "kick_moderation",
                                fullMsg = messageJson,
                            )
                        )
                    )
                }
                return
            }
            kickRepository.parseKickChannelMoveEvent(eventName, messageJson)?.let { moveEvent ->
                if (showUserNotice) {
                    emitKickMessages(
                        listOf(
                            ChatMessage(
                                id = moveEvent.raid.raidId ?: "kick_move:${moveEvent.message.hashCode()}",
                                systemMsg = moveEvent.message,
                                msgId = "kick_usernotice",
                                fullMsg = moveEvent.rawPayload,
                            )
                        )
                    )
                }
                if (!moveEvent.raid.raidId.isNullOrBlank() && moveEvent.raid.raidId != usedRaidId) {
                    usedRaidId = moveEvent.raid.raidId
                    raidClosed = false
                }
                raid.value = moveEvent.raid
                return
            }
            kickRepository.parsePinnedGiftUpdate(eventName, messageJson)?.let { update ->
                withContext(Dispatchers.Main.immediate) {
                    if (sessionGeneration == chatSessionGeneration) {
                        if (update.cleared) {
                            clearPinnedGift()
                        } else {
                            updatePinnedGift(update.pinnedGift)
                        }
                    }
                }
            }
            val shouldRefreshRoomState = kickRepository.shouldRefreshRoomStateFromRealtimeEvent(eventName, messageJson)
            kickRepository.parseRealtimeRoomStateUpdate(eventName, messageJson)?.let { updatedRoomState ->
                val previousRoomState = roomState.value
                roomState.value = updatedRoomState
                evaluateChatRestriction(channelLogin, currentChatChannelName)
                // Kick sends the full-state event only on real changes: the notice is
                // Kick's own confirmation, covering browser and other-mod changes too.
                roomStateChangeMessage(eventName, previousRoomState, updatedRoomState)?.let { notice ->
                    emitKickMessages(listOf(notice))
                }
            }
            if (shouldRefreshRoomState) {
                loadKickInitialRoomStateIfNeeded(channelId, channelLogin, forceRefresh = true)
            }
            val activeScopeId = currentKickChatroomId ?: "login:$channelLogin"
            kickRepository.parseKickRealtimeEvent(eventName, messageJson, chatScopeId = activeScopeId)?.let { parsedEvent ->
                parsedEvent.giftTrain?.let(::updateGiftTrain)
                if (!parsedEvent.clearTargetUserId.isNullOrBlank() ||
                    !parsedEvent.clearTargetUserLogin.isNullOrBlank() ||
                    !parsedEvent.clearTargetUserName.isNullOrBlank()
                ) {
                    markUserMessagesDeleted(
                        parsedEvent.clearTargetUserId,
                        parsedEvent.clearTargetUserLogin,
                        parsedEvent.clearTargetUserName
                    )
                }
                val rawMessages = parsedEvent.allChatMessages
                val messagesToEmit = rawMessages.filter { msg ->
                    if (msg.msgId == "kick_usernotice" && !showUserNotice) return@filter false
                    if (msg.msgId == "kick_moderation" && !showClearChat) return@filter false
                    if (msg.message.isNullOrBlank() &&
                        msg.systemMsg.isNullOrBlank() &&
                        msg.msgId == null &&
                        msg.kicksDonation == null &&
                        msg.giftedSubInfo == null
                    ) {
                        return@filter false
                    }
                    true
                }
                if (messagesToEmit.isEmpty()) {
                    return
                }
                var emotesUpdated = false
                messagesToEmit.forEach { msg ->
                    if (addKickInlineEmotes(msg.fullMsg)) {
                        emotesUpdated = true
                    }
                }
                if (emotesUpdated) {
                    thirdPartyEmotesUpdated.emit(Unit)
                }
                emitKickMessages(messagesToEmit)
                return
            }
            val realtimeMessage = parseKickRealtimeMessage(eventName, messageJson) ?: run {
                logUnsupportedKickRealtimeEvent(eventName, channelName, messageJson)
                return
            }
            val kickMessage = realtimeMessage.message
            val chatMessage = kickRepository.toChatMessage(
                message = kickMessage,
                eventName = realtimeMessage.eventName,
                chatScopeId = currentKickChatroomId ?: "login:$channelLogin",
            )
            if (kickRepository.isKickSingleMessageDelete(kickMessage, realtimeMessage.eventName)) {
                if (!showClearMsg) {
                    return
                }
                val targetId = kickRepository.getKickModerationTargetMessageId(kickMessage, messageJson)
                val deletedMessage = markMessageDeleted(targetId, chatMessage)
                if (deletedMessage == null) {
                    val hasUserOrContent = !chatMessage.userName.isNullOrBlank() ||
                        !chatMessage.userLogin.isNullOrBlank() ||
                        !chatMessage.message.isNullOrBlank()
                    if (hasUserOrContent) {
                        val deletedBy = if (realtimeMessage.aiModerated) {
                            ContextCompat.getString(applicationContext, R.string.kick_automod)
                        } else {
                            null
                        }
                        onMessage(getClearMessage(chatMessage, null, nameDisplay, deletedBy))
                    }
                }
                return
            }
            when (realtimeMessage.eventName) {
                "App\\Events\\UserBannedEvent" -> {
                    val (targetUserId, targetUserLogin, targetUserName) = kickRepository.getKickModerationTargetUserInfo(kickMessage)
                    if (!targetUserId.isNullOrBlank() || !targetUserLogin.isNullOrBlank() || !targetUserName.isNullOrBlank()) {
                        markUserMessagesDeleted(targetUserId, targetUserLogin, targetUserName)
                    }
                }
            }
            if (chatMessage.message.isNullOrBlank() && chatMessage.systemMsg.isNullOrBlank() && chatMessage.msgId == null) {
                return
            }
            if (chatMessage.msgId == "kick_usernotice" && !showUserNotice) {
                return
            }
            if (chatMessage.msgId == "kick_moderation" && !showClearChat) {
                return
            }
            var newKickEmotesAdded = false
            if (addKickInlineEmotes(chatMessage.fullMsg)) {
                newKickEmotesAdded = true
            }
            if (newKickEmotesAdded) {
                thirdPartyEmotesUpdated.emit(Unit)
            }
            emitKickMessages(listOf(chatMessage))
        }

        private fun logUnsupportedKickRealtimeEvent(eventName: String, channelName: String?, messageJson: String) {
            if (!debugLogging) return
            DiagnosticLogger.w(
                "KickRealtimeChat",
                "unsupported event=$eventName channel=${channelName ?: "<none>"} payload=${messageJson.take(300)}"
            )
        }

        override suspend fun onDisconnect(message: String, fullMsg: String?) {
            if (sessionGeneration != chatSessionGeneration) return
            if (shouldSuppressIntentionalChatDisconnect(message)) {
                return
            }
            val isHostResolutionFailure = WebSocketDisconnectUtils.isHostResolutionFailure(message)
            val isTransientGatewayFailure = WebSocketDisconnectUtils.isTransientGatewayFailure(message)
            val isTransportError = !isHostResolutionFailure &&
                WebSocketDisconnectUtils.isTransportError(message)
            if (isTransientGatewayFailure) {
                DiagnosticLogger.w(
                    "KickRealtimeChat",
                    "transient gateway disconnect channel=$channelLogin attempt=${kickRealtimeReconnectAttempt + 1} message=$message"
                )
            }
            val shouldEmitDisconnect = shouldEmitKickRealtimeDisconnect(message)
            if (!isHostResolutionFailure && !isTransientGatewayFailure && !isTransportError && shouldEmitDisconnect) {
                onMessage(
                    ChatMessage(
                        systemMsg = ContextCompat.getString(applicationContext, R.string.chat_disconnect).format(channelLogin, message),
                        fullMsg = fullMsg
                    )
                )
            } else if ((isTransientGatewayFailure || isTransportError) && shouldEmitDisconnect) {
                onMessage(ChatMessage(systemMsg = ContextCompat.getString(applicationContext, R.string.chat_reconnecting).format(channelLogin), fullMsg = fullMsg))
            }
            if (!channelLogin.isBlank() && autoReconnect && !isHostResolutionFailure) {
                val delayMs = if (isTransientGatewayFailure) {
                    kickRealtimeReconnectAttempt = (kickRealtimeReconnectAttempt + 1).coerceAtMost(5)
                    1000L * kickRealtimeReconnectAttempt
                } else {
                    3000L
                }
                viewModelScope.launch {
                    delay(delayMs)
                    if (sessionGeneration == chatSessionGeneration && autoReconnect && chatReadJob?.isActive != true) {
                        startLiveChat(channelId, channelLogin)
                    }
                }
            }
        }
    }

    fun dismissPoll() {
        val target = poll.value ?: lastPollSnapshot ?: usedPollId?.let {
            Poll(id = it, title = null, status = null, choices = null, totalVotes = null, remainingMilliseconds = null)
        }
        bannerDismissalStore.markPollDismissed(target, activeBannerChannelScope)
        hideDismissedPollBannerOnly()
    }

    private fun hideDismissedPollBannerOnly() {
        pollTimeoutJob?.cancel()
        pollClosed = true
        poll.value = null
        if (latestPoll.value?.isActive() != true) {
            pollTimer?.cancel()
            pollSecondsLeft.value = null
            pollProgress.value = null
            pollTotalSeconds = 0
        }
    }

    fun dismissPrediction() {
        val target = currentPrediction ?: prediction.value ?: usedPredictionId?.let {
            Prediction(id = it, createdAt = null, endedAt = null, outcomes = null, predictionWindowSeconds = null, status = null, title = null, winningOutcomeId = null)
        }
        bannerDismissalStore.markPredictionHidden(
            target,
            ChatBannerDismissalStore.LEVEL_DISMISSED,
            activeBannerChannelScope,
        )
        resetPredictionBannerDisplay()
    }

    fun clearUnsupportedPoll() = clearPollState(resetUsedId = false)

    fun clearUnsupportedPrediction() = resetPredictionBannerDisplay()

    private fun clearLiveEngagementOnOffline() {
        if (poll.value != null || latestPoll.value != null) {
            clearPollState(resetUsedId = true)
        }
        val activeOrLocked = prediction.value?.let { it.isActive() || it.isLocked() } == true
        if (activeOrLocked) {
            usedPredictionId = null
            resetPredictionBannerDisplay()
        }
    }

    private fun handlePollDeleteEvent(parsedDelete: Poll?) {
        val hasPayloadIdentity = parsedDelete != null &&
            (!parsedDelete.id.isNullOrBlank() || !parsedDelete.title.isNullOrBlank())
        val target = if (hasPayloadIdentity) {
            parsedDelete
        } else {
            lastPollSnapshot ?: poll.value ?: usedPollId?.let {
                Poll(id = it, title = null, status = "DELETED", choices = null, totalVotes = null, remainingMilliseconds = 0)
            }
        }
        bannerDismissalStore.markPollDismissed(target, activeBannerChannelScope)
        clearPollState(resetUsedId = false)
        latestPoll.value = null
        lastPollSnapshot = null
    }

    private fun shouldOpenPredictionFromRefresh(prediction: Prediction, streamStartedAtMs: Long?): Boolean {
        if (isPredictionFromPreviousStream(prediction, streamStartedAtMs)) return false
        val matchesCurrent = prediction.id != null && currentPrediction?.id == prediction.id
        return when {
            prediction.isActive() -> true
            prediction.isLocked() -> !isStaleLockedPrediction(prediction) || matchesCurrent
            else -> matchesCurrent
        }
    }

    private fun isPredictionFromPreviousStream(prediction: Prediction, streamStartedAtMs: Long?): Boolean {
        val createdAt = prediction.createdAt ?: return false
        val startedAt = streamStartedAtMs ?: return false
        return createdAt < startedAt - PREVIOUS_STREAM_PREDICTION_SKEW_MS
    }

    private fun isStaleLockedPrediction(
        prediction: Prediction,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val lockedAtMs = prediction.endedAt
            ?: prediction.createdAt?.let { created ->
                prediction.predictionWindowSeconds?.let { window -> created + window * 1000L }
            }
            ?: return false
        return nowMs - lockedAtMs > LOCKED_PREDICTION_BANNER_MAX_AGE_MS
    }

    private fun matchesExistingEntity(
        existingId: String?,
        existingTitle: String?,
        incomingId: String?,
        incomingTitle: String?,
        allowBlindNullMatch: Boolean = false,
    ): Boolean {
        val normIncomingId = incomingId?.trim()?.takeIf { it.isNotBlank() }
        val normExistingId = existingId?.trim()?.takeIf { it.isNotBlank() }
        if (normIncomingId != null && normExistingId != null) {
            return normIncomingId == normExistingId
        }
        if (normIncomingId == null) {
            val normIncomingTitle = incomingTitle?.trim()?.takeIf { it.isNotBlank() }
            val normExistingTitle = existingTitle?.trim()?.takeIf { it.isNotBlank() }
            if (normIncomingTitle != null && normExistingTitle != null) {
                return normIncomingTitle.equals(normExistingTitle, ignoreCase = true)
            }
            if (allowBlindNullMatch && (normIncomingTitle == null || normExistingTitle == null)) {
                return true
            }
        }
        return false
    }

    private fun resetPredictionBannerDisplay() {
        predictionTimerJob?.cancel()
        predictionTimeoutJob?.cancel()
        predictionTimeoutPhase = null
        predictionSecondsLeft.value = null
        predictionProgress.value = null
        predictionClosed = true
        prediction.value = null
    }

    private fun restartPredictionCountdown(predictionUpdate: Prediction) {
        predictionTimerJob?.cancel()
        predictionTimeoutJob?.cancel()
        predictionTimeoutPhase = null
        val createdAt = predictionUpdate.createdAt
        val windowSeconds = predictionUpdate.predictionWindowSeconds
        if (createdAt == null || windowSeconds == null) {
            predictionSecondsLeft.value = null
            predictionProgress.value = null
            return
        }
        val totalSeconds = windowSeconds.coerceAtLeast(1)
        val secondsLeft = (((createdAt + (windowSeconds * 1000L)) - System.currentTimeMillis()) / 1000L).toInt()
        if (secondsLeft <= 0) {
            predictionSecondsLeft.value = null
            predictionProgress.value = null
            return
        }
        predictionSecondsLeft.value = secondsLeft
        predictionProgress.value = (secondsLeft.toFloat() / totalSeconds).coerceIn(0f, 1f)
        predictionTimerJob = viewModelScope.launch {
            while (isActive) {
                delay(1000L)
                val seconds = predictionSecondsLeft.value ?: break
                val next = seconds - 1
                predictionSecondsLeft.value = next
                predictionProgress.value = (next.toFloat() / totalSeconds).coerceIn(0f, 1f)
                if (next <= 0) break
            }
        }
    }

    private fun applyPredictionUpdate(predictionUpdate: Prediction) {
        if (!applicationContext.prefs().getBoolean(AppConstants.CHAT_PREDICTIONS_SHOW, true)) {
            clearPredictionState(resetUsedId = true)
            latestPrediction.value = predictionUpdate
            return
        }
        val matchedExisting = currentPrediction?.takeIf { existing ->
            matchesExistingEntity(
                existingId = existing.id,
                existingTitle = existing.title,
                incomingId = predictionUpdate.id,
                incomingTitle = predictionUpdate.title,
                allowBlindNullMatch = prediction.value != null,
            )
        }
        val mergedPrediction = matchedExisting?.let { existing ->
            Prediction(
                id = predictionUpdate.id ?: existing.id,
                createdAt = predictionUpdate.createdAt ?: existing.createdAt,
                endedAt = predictionUpdate.endedAt ?: existing.endedAt,
                outcomes = predictionUpdate.outcomes ?: existing.outcomes,
                predictionWindowSeconds = predictionUpdate.predictionWindowSeconds ?: existing.predictionWindowSeconds,
                status = predictionUpdate.status ?: existing.status,
                title = predictionUpdate.title ?: existing.title,
                winningOutcomeId = predictionUpdate.winningOutcomeId ?: existing.winningOutcomeId,
                userVote = predictionUpdate.userVote ?: existing.userVote,
            )
        } ?: predictionUpdate

        val scope = activeBannerChannelScope
        currentPrediction = mergedPrediction
        latestPrediction.value = mergedPrediction

        if (bannerDismissalStore.isPredictionHidden(mergedPrediction, scope)) {
            mergedPrediction.id?.let { usedPredictionId = it }
            resetPredictionBannerDisplay()
            return
        }
        bannerDismissalStore.clearSupersededPredictionTitle(mergedPrediction, scope)

        val isNewPrediction = if (mergedPrediction.id != null) {
            mergedPrediction.id != usedPredictionId
        } else {
            matchedExisting == null
        }
        val becameTerminalAfterLockedTimeout = !isNewPrediction &&
            (mergedPrediction.isResolved() || mergedPrediction.isCanceled()) &&
            bannerDismissalStore.wasLockedAutoHiddenOnly(mergedPrediction, scope) &&
            predictionClosed
        if (isNewPrediction || becameTerminalAfterLockedTimeout) {
            usedPredictionId = mergedPrediction.id
            predictionClosed = false
            predictionTimeoutJob?.cancel()
            predictionTimeoutPhase = null
        }

        if (predictionClosed) {
            prediction.value = null
            return
        }

        if (mergedPrediction.isActive()) {
            if (isNewPrediction || predictionTimerJob?.isActive != true) {
                restartPredictionCountdown(mergedPrediction)
            }
        } else {
            predictionTimerJob?.cancel()
            predictionSecondsLeft.value = null
            if (mergedPrediction.isLocked() || mergedPrediction.isCanceled() || mergedPrediction.isResolved()) {
                startPredictionTimeout(mergedPrediction)
            } else {
                predictionTimeoutJob?.cancel()
                predictionTimeoutPhase = null
                predictionProgress.value = null
            }
        }
        prediction.value = mergedPrediction
    }

    private fun clearPollState(resetUsedId: Boolean) {
        if (resetUsedId) {
            usedPollId = null
            lastPollSnapshot = null
            latestPoll.value = null
        }
        pollTimer?.cancel()
        pollTimeoutJob?.cancel()
        pollSecondsLeft.value = null
        pollProgress.value = null
        pollTotalSeconds = 0
        pollClosed = true
        poll.value = null
    }

    private fun clearPredictionState(resetUsedId: Boolean) {
        if (resetUsedId) usedPredictionId = null
        currentPrediction = null
        latestPrediction.value = null
        resetPredictionBannerDisplay()
    }

    private fun applyPollUpdate(pollUpdate: Poll) {
        val showPolls = applicationContext.prefs().getBoolean(AppConstants.CHAT_POLLS_SHOW, true)
        if (!showPolls || pollUpdate.status.equals("DELETED", ignoreCase = true)) {
            if (pollUpdate.status.equals("DELETED", ignoreCase = true)) {
                handlePollDeleteEvent(pollUpdate)
            } else {
                clearPollState(resetUsedId = true)
            }
            return
        }
        val existingSource = poll.value ?: lastPollSnapshot
        val matchedExisting = existingSource?.takeIf { existing ->
            matchesExistingEntity(
                existingId = existing.id,
                existingTitle = existing.title,
                incomingId = pollUpdate.id,
                incomingTitle = pollUpdate.title,
                allowBlindNullMatch = poll.value != null,
            )
        }
        val mergedPoll = matchedExisting?.let { existing ->
            Poll(
                id = pollUpdate.id ?: existing.id,
                title = pollUpdate.title ?: existing.title,
                status = pollUpdate.status ?: existing.status,
                choices = pollUpdate.choices ?: existing.choices,
                totalVotes = pollUpdate.totalVotes ?: existing.totalVotes,
                remainingMilliseconds = pollUpdate.remainingMilliseconds ?: existing.remainingMilliseconds,
                durationMilliseconds = pollUpdate.durationMilliseconds ?: existing.durationMilliseconds,
                resultDisplayMilliseconds = pollUpdate.resultDisplayMilliseconds ?: existing.resultDisplayMilliseconds,
                hasVoted = pollUpdate.hasVoted ?: existing.hasVoted,
                votedChoiceId = pollUpdate.votedChoiceId ?: existing.votedChoiceId,
            )
        } ?: pollUpdate

        val scope = activeBannerChannelScope
        if (bannerDismissalStore.isPollDismissed(mergedPoll, scope)) {
            mergedPoll.id?.let { usedPollId = it }
            val currentLatestPoll = latestPoll.value
            val updatedActiveLatest = currentLatestPoll?.isActive() == true &&
                matchesExistingEntity(currentLatestPoll.id, currentLatestPoll.title, mergedPoll.id, mergedPoll.title)
            if (updatedActiveLatest) {
                latestPoll.value = mergedPoll
                if (mergedPoll.isActive() && (pollUpdate.remainingMilliseconds != null || pollTimer?.isActive != true)) {
                    restartPollCountdown(mergedPoll)
                }
            }
            hideDismissedPollBannerOnly()
            return
        }
        bannerDismissalStore.clearSupersededPollTitle(mergedPoll, scope)
        lastPollSnapshot = mergedPoll
        latestPoll.value = mergedPoll
        val isNewPoll = if (mergedPoll.id != null) {
            mergedPoll.id != usedPollId
        } else {
            matchedExisting == null
        }
        val shouldResetTimer = pollUpdate.remainingMilliseconds != null || isNewPoll
        if (isNewPoll) {
            usedPollId = mergedPoll.id
            pollTotalSeconds = 0
            pollClosed = false
            pollTimeoutJob?.cancel()
        }
        if (mergedPoll.isActive()) {
            if (shouldResetTimer) restartPollCountdown(mergedPoll)
        } else {
            pollTimer?.cancel()
            pollSecondsLeft.value = null
            if (!mergedPoll.isEnded()) {
                pollProgress.value = null
            }
        }
        if (pollClosed) {
            poll.value = null
            return
        }
        poll.value = mergedPoll
        if (mergedPoll.isEnded()) {
            startPollTimeout(
                delayMs = mergedPoll.resultDisplayMilliseconds?.toLong() ?: 20_000L
            )
        }
    }

    fun applyOptimisticPollVote(choiceId: Int, serverPoll: Poll?) {
        if (serverPoll != null) {
            applyPollUpdate(
                Poll(
                    id = serverPoll.id,
                    title = serverPoll.title,
                    status = serverPoll.status,
                    choices = serverPoll.choices,
                    totalVotes = serverPoll.totalVotes,
                    remainingMilliseconds = serverPoll.remainingMilliseconds,
                    durationMilliseconds = serverPoll.durationMilliseconds,
                    resultDisplayMilliseconds = serverPoll.resultDisplayMilliseconds,
                    hasVoted = serverPoll.hasVoted ?: true,
                    votedChoiceId = serverPoll.votedChoiceId ?: choiceId,
                )
            )
            return
        }
        val existing = poll.value ?: latestPoll.value ?: return
        val updatedChoices = existing.choices?.map { choice ->
            if (choice.id == choiceId) {
                Poll.PollChoice(
                    id = choice.id,
                    title = choice.title,
                    totalVotes = (choice.totalVotes ?: 0) + 1,
                )
            } else {
                choice
            }
        }
        val updatedTotal = updatedChoices?.sumOf { it.totalVotes ?: 0 } ?: ((existing.totalVotes ?: 0) + 1)
        applyPollUpdate(
            Poll(
                id = existing.id,
                title = existing.title,
                status = existing.status,
                choices = updatedChoices,
                totalVotes = updatedTotal,
                remainingMilliseconds = null,
                durationMilliseconds = existing.durationMilliseconds,
                resultDisplayMilliseconds = existing.resultDisplayMilliseconds,
                hasVoted = true,
                votedChoiceId = choiceId,
            )
        )
    }

    fun applyOptimisticPredictionBet(outcomeId: String, amount: Int, serverPrediction: Prediction?) {
        channelPointsBalance.value?.let { current ->
            updateChannelPointsBalance((current - amount).coerceAtLeast(0))
        }
        val base = serverPrediction ?: currentPrediction ?: latestPrediction.value ?: return
        val existingVote = (currentPrediction ?: latestPrediction.value)
            ?.takeIf { it.id == base.id }
            ?.userVote
        val resolvedUserVote = serverPrediction?.userVote ?: Prediction.UserVote(
            outcomeId = outcomeId,
            totalVoteAmount = (existingVote?.takeIf { it.outcomeId == outcomeId }?.totalVoteAmount ?: 0) + amount,
        )
        val resolvedOutcomes = if (serverPrediction?.outcomes != null) {
            serverPrediction.outcomes
        } else {
            val isFirstBet = existingVote?.outcomeId == null
            base.outcomes?.map { outcome ->
                if (outcome.id == outcomeId) {
                    Prediction.PredictionOutcome(
                        id = outcome.id,
                        title = outcome.title,
                        totalPoints = (outcome.totalPoints ?: 0) + amount,
                        totalUsers = (outcome.totalUsers ?: 0) + if (isFirstBet) 1 else 0,
                        returnRate = outcome.returnRate,
                        isWinner = outcome.isWinner,
                    )
                } else {
                    outcome
                }
            }
        }
        applyPredictionUpdate(
            Prediction(
                id = base.id,
                createdAt = base.createdAt,
                endedAt = base.endedAt,
                outcomes = resolvedOutcomes,
                predictionWindowSeconds = base.predictionWindowSeconds,
                status = base.status,
                title = base.title,
                winningOutcomeId = base.winningOutcomeId,
                userVote = resolvedUserVote,
            )
        )
    }

    private fun finishPollCountdown(sourcePoll: Poll) {
        val completedPoll = sourcePoll.copyCompleted()
        lastPollSnapshot = completedPoll
        latestPoll.value = completedPoll
        if (!pollClosed && !bannerDismissalStore.isPollDismissed(completedPoll, activeBannerChannelScope)) {
            poll.value = completedPoll
            startPollTimeout(
                delayMs = completedPoll.resultDisplayMilliseconds?.toLong() ?: 20_000L
            )
        }
    }

    private fun restartPollCountdown(pollUpdate: Poll) {
        val secondsLeft = (pollUpdate.remainingMilliseconds ?: 0) / 1000
        pollTimer?.cancel()
        if (secondsLeft <= 0) {
            pollSecondsLeft.value = null
            pollProgress.value = null
            finishPollCountdown(pollUpdate)
            return
        }
        val declaredTotal = (pollUpdate.durationMilliseconds ?: 0) / 1000
        pollTotalSeconds = maxOf(pollTotalSeconds, declaredTotal, secondsLeft)
        pollSecondsLeft.value = secondsLeft
        pollProgress.value = (secondsLeft.toFloat() / pollTotalSeconds).coerceIn(0f, 1f)
        pollTimer = viewModelScope.launch {
            while (isActive) {
                delay(1000)
                val seconds = pollSecondsLeft.value ?: break
                if (seconds <= 1) {
                    pollSecondsLeft.value = null
                    pollProgress.value = if (pollClosed) null else 0f
                    finishPollCountdown(poll.value ?: latestPoll.value ?: pollUpdate)
                    break
                } else {
                    val next = seconds - 1
                    pollSecondsLeft.value = next
                    if (pollTotalSeconds > 0) {
                        pollProgress.value = (next.toFloat() / pollTotalSeconds).coerceIn(0f, 1f)
                    }
                }
            }
        }
    }

    private fun Poll.copyCompleted(): Poll {
        return Poll(
            id = id,
            title = title,
            status = "COMPLETED",
            choices = choices,
            totalVotes = totalVotes,
            remainingMilliseconds = 0,
            durationMilliseconds = durationMilliseconds,
            resultDisplayMilliseconds = resultDisplayMilliseconds,
            hasVoted = hasVoted,
            votedChoiceId = votedChoiceId,
        )
    }

    private fun shouldEmitKickRealtimeDisconnect(message: String): Boolean {
        val now = System.currentTimeMillis()
        val normalized = WebSocketDisconnectUtils.normalizeDisconnectReason(message)
        val sameAsLast = kickRealtimeLastDisconnectMessage == normalized
        val recent = now - kickRealtimeLastDisconnectAtMs < 15_000L
        if (sameAsLast && recent) {
            return false
        }
        kickRealtimeLastDisconnectMessage = normalized
        kickRealtimeLastDisconnectAtMs = now
        return true
    }

    private fun parseKickRealtimeMessage(eventName: String?, messageJson: String): KickRealtimeMessage? {
        fun decodeCandidate(raw: String?): KickMessage? {
            if (raw.isNullOrBlank()) return null
            return runCatching { json.decodeFromString<KickMessage>(raw) }.getOrNull()
        }
        val directAiModerated = runCatching { JSONObject(messageJson) }.getOrNull()?.optBoolean("aiModerated", false) == true
        decodeCandidate(messageJson)?.let { return KickRealtimeMessage(eventName, it, directAiModerated) }
        val root = runCatching { JSONObject(messageJson) }.getOrNull() ?: return null
        val candidates = mutableListOf<String>()
        var aiModerated = root.optBoolean("aiModerated", false)
        fun addObj(obj: JSONObject?) {
            if (obj != null) candidates.add(obj.toString())
        }
        addObj(root)
        root.optJSONObject("data")?.let {
            aiModerated = aiModerated || it.optBoolean("aiModerated", false)
            addObj(it)
        }
        root.optJSONObject("message")?.let {
            aiModerated = aiModerated || it.optBoolean("aiModerated", false)
            addObj(it)
        }
        root.optJSONObject("payload")?.let {
            aiModerated = aiModerated || it.optBoolean("aiModerated", false)
            addObj(it)
        }
        val dataRaw = root.opt("data")
        if (dataRaw is String) {
            runCatching { JSONObject(dataRaw) }.getOrNull()?.let {
                aiModerated = aiModerated || it.optBoolean("aiModerated", false)
                addObj(it)
            }
            val arr = runCatching { JSONArray(dataRaw) }.getOrNull()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    addObj(arr.optJSONObject(i))
                }
            }
        }
        val payload = root.optJSONObject("payload")
        payload?.optJSONObject("data")?.let {
            aiModerated = aiModerated || it.optBoolean("aiModerated", false)
            addObj(it)
        }
        for (candidate in candidates) {
            decodeCandidate(candidate)?.let { return KickRealtimeMessage(eventName, it, aiModerated) }
        }
        return null
    }

    private inner class StvEventApiListener(
        private val useWebp: Boolean,
        private val showNamePaints: Boolean,
        private val showStvBadges: Boolean,
        private val showPersonalEmotes: Boolean,
        private val stvLiveUpdates: Boolean,
        private val networkLibrary: String?,
        private val isLoggedIn: Boolean,
        private val accountId: String?,
        private val channelId: String?,
        private val showWebSocketDebugInfo: Boolean,
        private val sessionGeneration: Long,
    ) : StvEventApiWebSocket.Listener {
        override suspend fun onConnect() {
            if (sessionGeneration != chatSessionGeneration) return
            if (showWebSocketDebugInfo) {
                onMessage(ChatMessage(systemMsg = ContextCompat.getString(applicationContext, R.string.websocket_connected).format("7TV Event API")))
            }
        }

        override suspend fun onEmoteSetUpdate(body: JSONObject) {
            if (sessionGeneration != chatSessionGeneration) return
            val result = StvEventApiUtils.parseEmoteSetUpdate(body, useWebp, channelStvEmoteSetId)
            if (result != null) {
                if (result.channelSet) {
                    if (stvLiveUpdates) {
                        channelStvEmoteRevision++
                        val removedEmotes = (result.removed + result.updated.map { it.first }).map { it.name }
                        val newEmotes = result.added + result.updated.map { it.second }
                        synchronized(thirdPartyEmotes) {
                            thirdPartyEmotes.removeAll { it.name in removedEmotes }
                            thirdPartyEmotes.addAll(newEmotes)
                        }
                        if (!reloadMessages.value) {
                            reloadMessages.value = true
                        }
                        viewModelScope.launch {
                            thirdPartyEmotesUpdated.emit(Unit)
                        }
                        synchronized(allEmotes) {
                            allEmotes.removeAll { it in removedEmotes }
                            allEmotes.addAll(newEmotes.filter { it.name !in allEmotes }.mapNotNull { it.name })
                        }
                    }
                } else {
                    if (showPersonalEmotes) {
                        val removedEmotes = (result.removed + result.updated.map { it.first }).map { it.name }
                        synchronized(personalEmoteSets) {
                            val existingSet = personalEmoteSets[result.setId]?.filter { it.name !in removedEmotes } ?: emptyList()
                            personalEmoteSets.remove(result.setId)
                            val set = existingSet + result.added + result.updated.map { it.second }
                            val indexedSet = ChatAdapterUtils.IndexedMutableList<Emote, String> { emote ->
                                emote.name?.takeIf(String::isNotBlank)
                            }.apply {
                                addAll(set)
                                keyMap()
                            }
                            personalEmoteSets[result.setId] = indexedSet
                        }
                        if (isLoggedIn && !accountId.isNullOrBlank() && result.setId == userStvEmoteSetId) {
                            viewModelScope.launch {
                                thirdPartyEmotesUpdated.emit(Unit)
                            }
                        }
                    }
                }
            }
        }

        override suspend fun onCosmetic(body: JSONObject) {
            if (sessionGeneration != chatSessionGeneration) return
            val result = StvEventApiUtils.parseCosmetic(body, useWebp)
            if (result != null) {
                when (result) {
                    is StvEventApiUtils.Cosmetic.Paint -> {
                        if (showNamePaints) {
                            synchronized(namePaints) {
                                result.paint.id?.let { id ->
                                    ChatAdapterUtils.lookupNamePaint(namePaints, id)?.let { namePaints.remove(it) }
                                }
                                namePaints.add(result.paint)
                            }
                        }
                    }
                    is StvEventApiUtils.Cosmetic.Badge -> {
                        if (showStvBadges) {
                            synchronized(stvBadges) {
                                ChatAdapterUtils.lookupStvBadge(stvBadges, result.badge.id)?.let { stvBadges.remove(it) }
                                stvBadges.add(result.badge)
                            }
                        }
                    }
                }
            }
        }

        override suspend fun onEntitlement(body: JSONObject) {
            if (sessionGeneration != chatSessionGeneration) return
            val result = StvEventApiUtils.parseEntitlement(body)
            if (result != null) {
                when (result) {
                    is StvEventApiUtils.Entitlement.Paint -> {
                        if (showNamePaints) {
                            synchronized(stvUsers) {
                                val user = ChatAdapterUtils.lookupStvUser(stvUsers, result.userId)
                                if (user != null) {
                                    if (user.paintId != result.paintId) {
                                        user.paintId = result.paintId
                                        true
                                    } else false
                                } else {
                                    stvUsers.add(StvUser(
                                        userId = result.userId,
                                        paintId = result.paintId
                                    ))
                                    true
                                }
                            }.let {
                                if (it) {
                                    updateUserMessages.emit(result.userId)
                                }
                            }
                        }
                    }
                    is StvEventApiUtils.Entitlement.Badge -> {
                        if (showStvBadges) {
                            synchronized(stvUsers) {
                                val user = ChatAdapterUtils.lookupStvUser(stvUsers, result.userId)
                                if (user != null) {
                                    if (user.badgeId != result.badgeId) {
                                        user.badgeId = result.badgeId
                                        true
                                    } else false
                                } else {
                                    stvUsers.add(StvUser(
                                        userId = result.userId,
                                        badgeId = result.badgeId
                                    ))
                                    true
                                }
                            }.let {
                                if (it) {
                                    updateUserMessages.emit(result.userId)
                                }
                            }
                        }
                    }
                    is StvEventApiUtils.Entitlement.EmoteSet -> {
                        if (showPersonalEmotes) {
                            synchronized(stvUsers) {
                                val user = ChatAdapterUtils.lookupStvUser(stvUsers, result.userId)
                                if (user != null) {
                                    if (user.emoteSetId != result.setId) {
                                        user.emoteSetId = result.setId
                                        true
                                    } else false
                                } else {
                                    stvUsers.add(StvUser(
                                        userId = result.userId,
                                        emoteSetId = result.setId
                                    ))
                                    true
                                }
                            }.let {
                                if (it) {
                                    updateUserMessages.emit(result.userId)
                                }
                            }
                            if (isLoggedIn && !accountId.isNullOrBlank() && result.userId == accountId) {
                                userStvEmoteSetId = result.setId
                                viewModelScope.launch {
                                    thirdPartyEmotesUpdated.emit(Unit)
                                }
                            }
                        }
                    }
                }
            }
        }

        override suspend fun onUpdatePresence(sessionId: String) {
            if (sessionGeneration != chatSessionGeneration) return
            onUpdatePresence(networkLibrary, sessionId, channelId, true)
        }

        override suspend fun onDisconnect(message: String, fullMsg: String?) {
            if (sessionGeneration != chatSessionGeneration) return
            if (showWebSocketDebugInfo) {
                onMessage(ChatMessage(
                    systemMsg = ContextCompat.getString(applicationContext, R.string.websocket_disconnected).format("7TV Event API", message),
                    fullMsg = fullMsg
                ))
            }
        }
    }

    private suspend fun onChatMessage(message: ChatMessage, networkLibrary: String?, isLoggedIn: Boolean, accountId: String?, channelId: String?) {
        onMessage(message)
        addChatter(message.userName)
        if (isLoggedIn && !accountId.isNullOrBlank() && message.userId == accountId) {
            onUpdatePresence(networkLibrary, null, channelId, false)
        }
    }

    private fun addChatter(displayName: String?) {
        tryAddChatter(chatters, autoCompleteList, displayName)
    }

    /**
     * The delta-built chatter list only contains people who chatted since the
     * stream was opened, so seed @-mention autocomplete with the active roster
     * up front. Best-effort: a failure just leaves the delta-built list in place.
     */
    private fun loadActiveChatters(channelId: String?, channelLogin: String? = null) {
        if (channelId.isNullOrBlank()) return
        viewModelScope.launch {
            runCatching {
                kickRepository.getActiveChatters(channelId, channelLogin)
            }.onSuccess { names ->
                names.forEach { addChatter(it) }
            }.onFailure {
                if (isKickRecentChatDebugEnabled()) {
                    Log.d("KickRecentChat", "active chatters fetch failed channelId=$channelId", it)
                }
            }
        }
    }

    private fun onUpdatePresence(networkLibrary: String?, sessionId: String?, channelId: String?, self: Boolean) {
        stvUserId?.let { stvUserId ->
            if (stvUserId.isNotBlank() && !channelId.isNullOrBlank() && (self && !sessionId.isNullOrBlank() || !self) &&
                stvLastPresenceUpdate?.let { (System.currentTimeMillis() - it) > 10000 } != false) {
                stvLastPresenceUpdate = System.currentTimeMillis()
                viewModelScope.launch {
                    try {
                        playerRepository.sendStvPresence(networkLibrary, stvUserId, channelId, sessionId, self)
                    } catch (e: Exception) {

                    }
                }
            }
        }
    }

    fun startPollTimeout(delayMs: Long = 20_000L) {
        if (pollTimeoutJob?.isActive == true) return
        val targetPoll = poll.value ?: lastPollSnapshot
        val totalMs = delayMs.coerceAtLeast(1_000L)
        pollProgress.value = 1f
        pollTimeoutJob = viewModelScope.launch {
            val startedAt = SystemClock.elapsedRealtime()
            while (isActive) {
                val elapsed = SystemClock.elapsedRealtime() - startedAt
                val remaining = (totalMs - elapsed).coerceAtLeast(0L)
                pollProgress.value = (remaining.toFloat() / totalMs).coerceIn(0f, 1f)
                if (remaining <= 0L) break
                delay(250L.coerceAtMost(remaining))
            }
            if (!isActive) return@launch
            val currentPoll = poll.value ?: lastPollSnapshot
            val stillSamePoll = targetPoll == null || currentPoll == null ||
                matchesExistingEntity(targetPoll.id, targetPoll.title, currentPoll.id, currentPoll.title)
            if (stillSamePoll) {
                bannerDismissalStore.markPollDismissed(targetPoll ?: currentPoll, activeBannerChannelScope)
                pollProgress.value = null
                pollClosed = true
                poll.value = null
            }
        }
    }

    fun startPredictionTimeout(targetPrediction: Prediction? = currentPrediction ?: prediction.value) {
        val activeTarget = targetPrediction ?: currentPrediction ?: prediction.value
        val phase = when {
            activeTarget?.isResolved() == true || activeTarget?.isCanceled() == true -> PREDICTION_TIMEOUT_PHASE_TERMINAL
            activeTarget?.isLocked() == true -> PREDICTION_TIMEOUT_PHASE_LOCKED
            else -> PREDICTION_TIMEOUT_PHASE_TERMINAL
        }
        if (predictionTimeoutJob?.isActive == true && predictionTimeoutPhase == phase) return
        predictionTimeoutJob?.cancel()
        predictionTimeoutPhase = phase
        val totalMs = 20_000L
        predictionProgress.value = 1f
        predictionTimeoutJob = viewModelScope.launch {
            val startedAt = SystemClock.elapsedRealtime()
            while (isActive) {
                val elapsed = SystemClock.elapsedRealtime() - startedAt
                val remaining = (totalMs - elapsed).coerceAtLeast(0L)
                predictionProgress.value = (remaining.toFloat() / totalMs).coerceIn(0f, 1f)
                if (remaining <= 0L) break
                delay(250L.coerceAtMost(remaining))
            }
            if (!isActive) return@launch
            val current = currentPrediction ?: prediction.value
            val stillSamePrediction = activeTarget == null || current == null ||
                matchesExistingEntity(activeTarget.id, activeTarget.title, current.id, current.title)
            if (stillSamePrediction) {
                val level = if (phase == PREDICTION_TIMEOUT_PHASE_LOCKED) {
                    ChatBannerDismissalStore.LEVEL_LOCKED
                } else {
                    ChatBannerDismissalStore.LEVEL_TERMINAL
                }
                bannerDismissalStore.markPredictionHidden(activeTarget ?: current, level, activeBannerChannelScope)
                predictionProgress.value = null
                predictionTimeoutPhase = null
                predictionClosed = true
                prediction.value = null
            }
        }
    }

    data class FailedDraft(val text: String, val replyId: String?, val replyLabel: String?, val channelId: String?, val login: String?)
    val failedDraft = MutableStateFlow<FailedDraft?>(null)

    fun send(
        message: CharSequence,
        replyId: String?,
        networkLibrary: String?,
        channelId: String?,
        channelLogin: String?,
        useApiCommands: Boolean,
        replyLabel: String? = null,
    ) {
        val command = message.trimStart().takeWhile { !it.isWhitespace() }.toString()
        if (command.equals("/w", true) || command.equals("/whisper", true)) {
            viewModelScope.launch {
                onMessage(ChatMessage(systemMsg = applicationContext.getString(R.string.irc_notice_unavailable_command, command)))
            }
            return
        }
        if (replyId != null) {
            sendMessage(message, networkLibrary, channelId, channelLogin, replyId, replyLabel)
        } else if (useApiCommands && message.startsWith("/")) {
            try {
                slashCommandDispatcher.dispatch(message, networkLibrary, channelId, channelLogin)
            } catch (error: Exception) {
                viewModelScope.launch {
                    onMessage(ChatMessage(systemMsg = applicationContext.getString(R.string.chat_send_msg_error, formatKickChatSendError(error))))
                }
            }
        } else if (!useApiCommands && (message.toString() == "/dc" || message.toString() == "/disconnect")) {
            disconnect()
        } else {
            sendMessage(message, networkLibrary, channelId, channelLogin, replyLabel = replyLabel)
        }
    }

    private fun sendMessage(message: CharSequence, networkLibrary: String?, channelId: String?, channelLogin: String?, replyId: String? = null, replyLabel: String? = null) {
        val content = encodeKickChatMessage(message.toString(), kickEmoteTokenMap)
        val sessionGeneration = chatSessionGeneration
        viewModelScope.launch {
            if (sessionGeneration != chatSessionGeneration) return@launch
            val optimisticLocalId = insertOptimisticMessage(content, replyId)
            suspend fun recoverDraft() {
                rollbackOptimisticMessage(optimisticLocalId, sessionGeneration)
                if (sessionGeneration == chatSessionGeneration) {
                    failedDraft.value = FailedDraft(message.toString(), replyId, replyLabel, channelId, channelLogin)
                }
            }
            try {
                // NOTE: chatRestriction is advisory only (input hint + timeline notice).
                // Never hard-block sends on local follow/sub/ban state: the relationship
                // fetch returns an empty default on any network failure, which previously
                // false-blocked legitimate sends (e.g. long-time followers). The server
                // is authoritative and its errors are mapped via formatKickChatSendError.
                val chatroomId = currentKickChatroomId
                    ?: channelId?.let { getCachedKickRealtimeChatroomId(it, channelLogin) }
                    ?: resolveKickRealtimeChatroomId(channelId.orEmpty(), channelLogin.orEmpty())
                val tokenPrefs = applicationContext.tokenPrefs()
                val tokenBeforeSend = tokenPrefs.getString(AppConstants.KICK_ACCESS_TOKEN, null)
                val refreshBeforeSend = tokenPrefs.getString(AppConstants.KICK_REFRESH_TOKEN, null)
                val accessToken = try {
                    getKickAccessTokenForChatSend(propagateFailure = true)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    logChatSendFailure(e, "token", content)
                    recoverDraft()
                    if (KickAuthRequestException.isBackendUnavailable(e)) {
                        emitChatSendError(applicationContext.getString(R.string.kick_oauth_backend_unreachable), sessionGeneration)
                    } else if (KickAuthRequestException.isSessionUnusable(e)) {
                        clearChatAuthIfCurrent(tokenBeforeSend, refreshBeforeSend)
                        emitChatSendError(applicationContext.getString(R.string.token_expired), sessionGeneration)
                    } else {
                        // Retryable refresh failure (signature/clock error, transport):
                        // keep the session and surface the error without logging out.
                        emitChatSendError(formatKickChatSendError(e), sessionGeneration)
                    }
                    return@launch
                }
                val broadcasterId = resolveKickBroadcasterUserId(channelId, channelLogin)
                if (!accessToken.isNullOrBlank() && broadcasterId != null) {
                    runCatchingPreserveCancellation {
                        kickRepository.sendChatMessage(accessToken, broadcasterId, content, replyId, chatroomId)
                    }.onSuccess { response ->
                        if (response.data?.isSent == false) {
                            recoverDraft()
                            reportKickChatSendFailure(IOException(response.message ?: "Message rejected"), channelLogin, channelId, sessionGeneration, sentContent = content)
                            return@launch
                        }
                        handleOptimisticHttpSuccess(optimisticLocalId, response.data?.messageId, sessionGeneration)
                    }.onFailure { initialError ->
                        if (initialError.message?.contains("(401)", ignoreCase = true) == true ||
                            (initialError is KickAuthRequestException.HttpFailure && initialError.statusCode == 401)
                        ) {
                            logChatSendFailure(initialError, "initial", content)
                            val refreshBeforeRetry = tokenPrefs.getString(AppConstants.KICK_REFRESH_TOKEN, null)
                            var refreshFailureMessage: String? = null
                            val retryToken = runCatchingPreserveCancellation {
                                getKickAccessTokenForChatSend(
                                    forceRefresh = true,
                                    expectedAccessToken = accessToken,
                                    propagateFailure = true,
                                )
                            }.getOrElse { refreshError ->
                                logChatSendFailure(refreshError, "refresh", content)
                                refreshFailureMessage = when {
                                    KickAuthRequestException.isBackendUnavailable(refreshError) ->
                                        applicationContext.getString(R.string.kick_oauth_backend_unreachable)
                                    KickAuthRequestException.isSessionUnusable(refreshError) -> {
                                        clearChatAuthIfCurrent(accessToken, refreshBeforeRetry)
                                        applicationContext.getString(R.string.token_expired)
                                    }
                                    // Retryable refresh failure: keep the session.
                                    else -> formatKickChatSendError(refreshError)
                                }
                                null
                            }
                            if (!retryToken.isNullOrBlank()) {
                                val retryRefreshToken = tokenPrefs.getString(AppConstants.KICK_REFRESH_TOKEN, null)
                                runCatchingPreserveCancellation {
                                    kickRepository.sendChatMessage(retryToken, broadcasterId, content, replyId, chatroomId)
                                }.onSuccess { retryResponse ->
                                    if (retryResponse.data?.isSent == false) {
                                        recoverDraft()
                                        reportKickChatSendFailure(IOException(retryResponse.message ?: "Message rejected"), channelLogin, channelId, sessionGeneration, sentContent = content)
                                        return@launch
                                    }
                                    handleOptimisticHttpSuccess(optimisticLocalId, retryResponse.data?.messageId, sessionGeneration)
                                }.onFailure { retryError ->
                                    logChatSendFailure(retryError, "retry", content)
                                    if (retryError.message?.contains("(401)", ignoreCase = true) == true ||
                                        (retryError is KickAuthRequestException.HttpFailure && retryError.statusCode == 401)
                                    ) {
                                        clearChatAuthIfCurrent(retryToken, retryRefreshToken)
                                    }
                                    recoverDraft()
                                    reportKickChatSendFailure(retryError, channelLogin, channelId, sessionGeneration, sentContent = content)
                                }
                            } else {
                                // The refresh either threw (message captured above, logout
                                // already applied when the session was truly revoked) or a
                                // Google session returned null: its mobile token is dead.
                                if (refreshFailureMessage == null) {
                                    clearChatAuthIfCurrent(accessToken, refreshBeforeRetry)
                                    refreshFailureMessage = applicationContext.getString(R.string.token_expired)
                                }
                                recoverDraft()
                                emitChatSendError(refreshFailureMessage, sessionGeneration)
                            }
                        } else {
                            logChatSendFailure(initialError, "initial", content)
                            recoverDraft()
                            reportKickChatSendFailure(initialError, channelLogin, channelId, sessionGeneration, sentContent = content)
                        }
                    }
                } else {
                    recoverDraft()
                    val reason = if (accessToken.isNullOrBlank()) {
                        applicationContext.getString(R.string.token_expired)
                    } else {
                        "missing kick broadcaster user id"
                    }
                    emitChatSendError(reason, sessionGeneration)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                recoverDraft()
                emitChatSendError(formatKickChatSendError(e), sessionGeneration)
            }
        }
        val usedEmotes = hashSetOf<RecentEmote>()
        val currentTime = System.currentTimeMillis()
        synchronized(allEmotes) {
            message.split(' ').forEach { word ->
                if (word in allEmotes) {
                    usedEmotes.add(RecentEmote(word, currentTime))
                }
            }
        }
        if (usedEmotes.isNotEmpty()) {
            viewModelScope.launch {
                playerRepository.insertRecentEmotes(usedEmotes)
            }
        }
    }

    private fun clearChatAuthIfCurrent(accessToken: String?, refreshToken: String?) {
        val prefs = applicationContext.tokenPrefs()
        if (prefs.getString(AppConstants.KICK_ACCESS_TOKEN, null) != accessToken ||
            prefs.getString(AppConstants.KICK_REFRESH_TOKEN, null) != refreshToken
        ) return
        AuthStateHelper.markUnexpectedLogout(applicationContext)
        AuthStateHelper.clearKickAuth(applicationContext)
        AuthStateHelper.clearLegacyWebAuth(applicationContext)
    }

    private fun logChatSendFailure(error: Throwable, stage: String, content: String) {
        if (error is CancellationException) throw error
        val status = (error as? KickAuthRequestException.HttpFailure)?.statusCode
            ?: Regex("""\((\d{3})\)""").find(error.message.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
        val loginMethod = if (AuthStateHelper.isKickGoogleSession(applicationContext)) "google" else "oauth"
        val restriction = chatRestriction.value?.reason?.name?.lowercase(Locale.ROOT) ?: "none"
        DiagnosticLogger.w(
            "KickChatSend",
            "stage=$stage status=${status ?: "unknown"} login=$loginMethod nativeEmote=${KICK_INLINE_EMOTE_REGEX.containsMatchIn(content)} restriction=$restriction",
        )
    }

    private suspend fun reportKickChatSendFailure(
        error: Throwable,
        channelLogin: String?,
        channelId: String?,
        sessionGeneration: Long,
        sentContent: String? = null,
    ) {
        if (error is CancellationException) throw error
        if (sessionGeneration != chatSessionGeneration) return
        val previousState = roomState.value
        val reason = KickChatSendErrorMapper.classify(error.message, previousState)
        val subscriberModeConfirmed = if (reason == KickChatSendErrorMapper.Reason.SUBSCRIBERS_ONLY) {
            val refreshedState = withTimeoutOrNull(3_000) {
                kickRepository.getInitialRoomState(channelLogin, channelId, forceRefresh = true)
            }
            if (sessionGeneration != chatSessionGeneration) return
            val latestState = roomState.value
            if (latestState === previousState && refreshedState != null) {
                roomState.value = refreshedState
                evaluateChatRestriction(channelLogin, currentChatChannelName)
            }
            val confirmedState = if (latestState === previousState) refreshedState else latestState
            confirmedState?.subs == "1"
        } else false
        val message = if (reason == KickChatSendErrorMapper.Reason.FORBIDDEN) {
            val specificDetail = extractKickErrorMessage(error)
                ?.takeUnless { it.equals("Forbidden", ignoreCase = true) }
            val restrictionTargetsCurrentChannel = channelLogin.isNullOrBlank() ||
                currentChatChannelLogin.isNullOrBlank() ||
                channelLogin.equals(currentChatChannelLogin, ignoreCase = true)
            val verifiedRestriction = if (specificDetail == null && restrictionTargetsCurrentChannel) {
                evaluateChatRestriction(channelLogin ?: currentChatChannelLogin, currentChatChannelName)
                chatRestriction.value
                    ?.takeIf { channelUserRelationship.value != null }
                    ?.takeUnless {
                        it.reason == KickChatSendErrorMapper.Reason.EMOTES_ONLY &&
                            sentContent != null &&
                            sentContent.replace(KICK_INLINE_EMOTE_REGEX, "").isBlank()
                    }
                    ?.message
            } else {
                null
            }
            specificDetail ?: verifiedRestriction ?: applicationContext.getString(R.string.kick_chat_send_forbidden)
        } else {
            formatKickChatSendError(error, reason, subscriberModeConfirmed)
        }
        emitChatSendError(message, sessionGeneration)
    }

    private suspend fun emitChatSendError(errorText: String, sessionGeneration: Long) {
        if (sessionGeneration != chatSessionGeneration) return
        processMessage(ChatMessage(systemMsg = applicationContext.getString(R.string.chat_send_msg_error, errorText)))
    }

    private fun formatKickChatSendError(
        error: Throwable,
        reason: KickChatSendErrorMapper.Reason = KickChatSendErrorMapper.classify(error.message, roomState.value),
        subscriberModeConfirmed: Boolean = false,
    ): String {
        return when (reason) {
            KickChatSendErrorMapper.Reason.TOKEN_EXPIRED -> applicationContext.getString(R.string.token_expired)
            KickChatSendErrorMapper.Reason.FOLLOWERS_ONLY -> {
                val followersDurationMinutes = roomState.value?.followers?.toIntOrNull()?.takeIf { it > 0 }
                if (followersDurationMinutes != null) {
                    val durationStr = KickApiHelper.getDurationFromSeconds(applicationContext, (followersDurationMinutes * 60).toString()) ?: "${followersDurationMinutes}m"
                    applicationContext.getString(
                        R.string.kick_chat_send_followers_for,
                        durationStr
                    )
                } else {
                    applicationContext.getString(R.string.kick_chat_send_followers_only)
                }
            }
            KickChatSendErrorMapper.Reason.SUBSCRIBERS_ONLY -> applicationContext.getString(
                if (subscriberModeConfirmed) R.string.irc_notice_msg_subsonly else R.string.kick_chat_send_forbidden
            )
            KickChatSendErrorMapper.Reason.EMOTES_ONLY -> applicationContext.getString(R.string.irc_notice_msg_emoteonly)
            KickChatSendErrorMapper.Reason.SLOW_MODE -> applicationContext.getString(
                R.string.irc_notice_msg_slowmode,
                roomState.value?.slow?.takeIf { it != "0" } ?: "0"
            )
            KickChatSendErrorMapper.Reason.BOT_PROTECTION -> applicationContext.getString(R.string.kick_chat_send_bot_protection)
            KickChatSendErrorMapper.Reason.RATE_LIMITED -> applicationContext.getString(R.string.irc_notice_msg_ratelimit)
            KickChatSendErrorMapper.Reason.FORBIDDEN -> {
                extractKickErrorMessage(error)
                    ?.takeUnless { it.equals("Forbidden", ignoreCase = true) }
                    ?: applicationContext.getString(R.string.kick_chat_send_forbidden)
            }
            KickChatSendErrorMapper.Reason.GENERIC -> {
                extractKickErrorMessage(error)
                    ?: error.message
                        ?.takeUnless { it.contains('{') || it.contains("Kick request failed", ignoreCase = true) }
                        ?.take(180)
                    ?: applicationContext.getString(R.string.kick_chat_send_forbidden)
            }
        }
    }

    private fun extractKickErrorMessage(error: Throwable): String? {
        val msg = error.message ?: return null
        return runCatching {
            val jsonStart = msg.indexOf('{')
            val jsonEnd = msg.lastIndexOf('}')
            if (jsonStart in 0 until jsonEnd) {
                val jsonStr = msg.substring(jsonStart, jsonEnd + 1)
                val obj = JSONObject(jsonStr)
                obj.optString("message").takeIf { it.isNotBlank() }
                    ?: obj.optString("error").takeIf { it.isNotBlank() }
            } else null
        }.getOrNull()
    }

    private fun startReplayChat(
        startTime: Int,
        chatUrl: String?,
        getCurrentPosition: () -> Long?,
        getCurrentSpeed: () -> Float?,
        channelId: String?,
        channelLogin: String?,
        kickReplayFallback: Boolean = false,
        kickReplayStartTime: String? = null,
        kickReplayUrl: String? = null,
        isClipReplay: Boolean = false,
        isPlaybackPlaying: () -> Boolean = { true },
    ) {
        stopReplayChat()
        kickReplayIsClip = isClipReplay
        kickReplayIsPlaying = isPlaybackPlaying
        kickReplaySpeed = getCurrentSpeed
        if (!chatUrl.isNullOrBlank()) {
            logKickReplayChat(stage = "fallback_disabled", sessionKey = kickReplaySessionKey) {
                "reason=chat_url_present"
            }
            kickReplayFallbackEnabled = false
            kickReplayFallbackChannelId = null
            kickReplayFallbackChannelLogin = null
            kickReplayFallbackStartTimeMs = null
            kickReplayFallbackGetCurrentPosition = null
            kickReplaySessionKey = null
            kickReplayLastPlaybackPositionMs = null
            chatReplayManagerLocal = ChatReplayManagerLocal(
                getCurrentPosition = getCurrentPosition,
                getCurrentSpeed = getCurrentSpeed,
                coroutineScope = viewModelScope,
                listener = ChatReplayListener(),
                isPlaybackPlaying = isPlaybackPlaying,
            )
            readChatFile(chatUrl, channelId, channelLogin, startTime.takeIf { it >= 0 })
        } else {
            if (kickReplayFallback && !channelId.isNullOrBlank() && !channelLogin.isNullOrBlank()) {
                logKickReplayChat(stage = "fallback_enabled", sessionKey = null) {
                    "channelId=$channelId channelLogin=$channelLogin replayStart=$kickReplayStartTime"
                }
                kickReplayFallbackEnabled = true
                kickReplayFallbackChannelId = channelId
                kickReplayFallbackChannelLogin = channelLogin
                kickReplayFallbackStartTimeMs = kickReplayStartTime
                    ?.let { KickApiHelper.parseIso8601DateUTC(it) }
                kickReplayFallbackUrl = kickReplayUrl
                kickReplayFallbackGetCurrentPosition = getCurrentPosition
                val startTimeMs = kickReplayFallbackStartTimeMs ?: 0L
                val initialSeekPosition = initialKickReplaySeekPosition(startTime, isClipReplay)
                startKickReplayChat(
                    channelId = channelId,
                    channelLogin = channelLogin,
                    channelName = channelLogin,
                    replayStartTimeMs = startTimeMs,
                    kickReplayUrl = kickReplayUrl,
                    getCurrentPosition = getCurrentPosition,
                    showClipStartMarker = isClipReplay,
                    seekPosition = initialSeekPosition
                )
                return
            }
            logKickReplayChat(stage = "fallback_disabled", sessionKey = kickReplaySessionKey) {
                "reason=kick_replay_not_applicable"
            }
            kickReplayFallbackEnabled = false
            kickReplayFallbackChannelId = null
            kickReplayFallbackChannelLogin = null
            kickReplayFallbackStartTimeMs = null
            kickReplayFallbackUrl = null
            kickReplayFallbackGetCurrentPosition = null
            kickReplaySessionKey = null
            kickReplayLastPlaybackPositionMs = null
        }
    }

    private fun restartKickReplayAtPlayer() {
        val position = kickReplayFallbackGetCurrentPosition?.invoke() ?: kickReplayLastPlaybackPositionMs ?: 0L
        startReplayChatLoad(position.coerceAtLeast(0L), forceNewSession = true)
    }

    fun updateKickReplayUrl(url: String) {
        if (!kickReplayFallbackEnabled || kickReplayIsClip || kickReplayFallbackUrl == url) return
        kickReplayFallbackUrl = url
        restartKickReplayAtPlayer()
    }

    fun updateKickReplayStartTime(startTime: String?) {
        val newTimeMs = startTime?.let { KickApiHelper.parseIso8601DateUTC(it) } ?: return
        if (kickReplayFallbackStartTimeMs == newTimeMs) return
        kickReplayFallbackStartTimeMs = newTimeMs
        if (kickReplayFallbackEnabled) restartKickReplayAtPlayer()
    }

    fun startReplayChatLoad(
        seekPosition: Long? = null,
        forceNewSession: Boolean = false,
        preserveMessages: Boolean = false,
    ) {
        if (kickReplayFallbackEnabled) {
            val channelId = kickReplayFallbackChannelId
            val channelLogin = kickReplayFallbackChannelLogin
            // Mirror startReplayChat: missing/unparseable start time falls back to 0L and
            // the resolved clip playlist start wins anyway. Requiring non-null here turned
            // every seek into a silent no-op for dateless clips while initial load worked.
            val replayStartTimeMs = kickReplayFallbackStartTimeMs ?: 0L
            val kickReplayUrl = kickReplayFallbackUrl
            val getCurrentPosition = kickReplayFallbackGetCurrentPosition
            if (
                !channelId.isNullOrBlank() &&
                !channelLogin.isNullOrBlank() &&
                getCurrentPosition != null &&
                (seekPosition != null || kickChatJob?.isActive != true)
            ) {
                if (seekPosition != null && kickChatJob?.isActive == true && kickReplayLastPlaybackPositionMs == seekPosition && !forceNewSession) {
                    return
                }
                logKickReplayChat(stage = "startReplayChatLoad", sessionKey = kickReplaySessionKey) {
                    "restarting_fallback channelId=$channelId seekPosition=$seekPosition forceNewSession=$forceNewSession preserveMessages=$preserveMessages"
                }
                startKickReplayChat(
                    channelId = channelId,
                    channelLogin = channelLogin,
                    channelName = channelLogin,
                    replayStartTimeMs = replayStartTimeMs,
                    kickReplayUrl = kickReplayUrl,
                    getCurrentPosition = getCurrentPosition,
                    showClipStartMarker = kickReplayIsClip && (seekPosition == null || seekPosition == 0L),
                    forceNewSession = forceNewSession,
                    seekPosition = seekPosition,
                    preserveMessages = preserveMessages,
                )
            }
        } else {
            chatReplayManagerLocal?.startLoad()
        }
    }

    fun startLiveRewindChat(
        channelId: String,
        channelLogin: String,
        channelName: String?,
        replayStartTimeMs: Long,
        targetPositionMs: Long,
        getCurrentPosition: () -> Long?,
        getCurrentSpeed: () -> Float? = { 1.0f },
        isPlaybackPlaying: () -> Boolean = { true },
    ) {
        logKickReplayChat(stage = "startLiveRewindChat", sessionKey = null) {
            "channelId=$channelId channelLogin=$channelLogin targetPos=$targetPositionMs startTime=$replayStartTimeMs"
        }
        cancelChannelPointStateRefresh()
        stopReplayChat()
        stopLiveChat()
        clearPollState(resetUsedId = true)
        clearPredictionState(resetUsedId = true)
        kickReplayFallbackEnabled = true
        kickReplayIsPlaying = isPlaybackPlaying
        kickReplaySpeed = getCurrentSpeed
        kickReplayFallbackChannelId = channelId
        kickReplayFallbackChannelLogin = channelLogin
        kickReplayFallbackStartTimeMs = replayStartTimeMs
        kickReplayFallbackUrl = null
        kickReplayFallbackGetCurrentPosition = getCurrentPosition
        startKickReplayChat(
            channelId = channelId,
            channelLogin = channelLogin,
            channelName = channelName ?: channelLogin,
            replayStartTimeMs = replayStartTimeMs,
            kickReplayUrl = null,
            getCurrentPosition = getCurrentPosition,
            showClipStartMarker = false,
            forceNewSession = true,
            seekPosition = targetPositionMs
        )
    }

    fun returnToLiveChat(
        networkLibrary: String?,
        channelId: String?,
        channelLogin: String?,
        channelName: String?,
        streamId: String?,
    ) {
        logKickReplayChat(stage = "returnToLiveChat", sessionKey = kickReplaySessionKey) {
            "channelId=$channelId channelLogin=$channelLogin"
        }
        stopReplayChat()
        kickReplayFallbackEnabled = false
        kickReplayFallbackChannelId = null
        kickReplayFallbackChannelLogin = null
        kickReplayFallbackStartTimeMs = null
        kickReplayFallbackUrl = null
        kickReplayFallbackGetCurrentPosition = null
        kickReplaySessionKey = null
        kickReplayLastPlaybackPositionMs = null
        this.streamId = streamId
        currentChatChannelName = channelName
        currentChatChannelLogin = channelLogin
        activeBannerChannelScope = channelLogin?.trim()?.lowercase(Locale.ROOT)
        viewModelScope.launch {
            clearChatMessages()
            if (!channelLogin.isNullOrBlank()) {
                startLiveChat(channelId, channelLogin)
                if (applicationContext.prefs().getBoolean(AppConstants.CHAT_RECENT, true)) {
                    loadRecentMessages(networkLibrary, channelLogin, channelId)
                }
            }
            refreshMessages.emit(Unit)
        }
    }

    fun stopReplayChat() {
        kickReplayGeneration.incrementAndGet()
        vodTimeline?.cancel()
        vodTimeline = null
        vodTimelineUrl = null
        vodTimelineRetries = 0
        activeReplayTimeline = null
        activeKickReplayOriginMs = null
        if (kickReplayFallbackEnabled) {
            val hadKickChatJob = kickChatJob != null
            if (hadKickChatJob) {
                logKickReplayChat(stage = "stopReplayChat", sessionKey = kickReplaySessionKey) {
                    "cancelKickChatJob=true"
                }
            }
            kickChatJob?.cancel()
            kickChatJob = null
            resetKickReplayPendingQueue()
            lastSeekToPositionMs = null
            lastSeekToTimeMs = 0L
        } else {
            chatReplayManagerLocal?.stop()
        }
    }

    fun updatePosition(position: Long) {
        if (kickReplayFallbackEnabled) {
            val prev = kickReplayLastPlaybackPositionMs
            if (prev != null && isKickReplaySeek(position, prev)) {
                startReplayChatLoad(position, forceNewSession = true)
            }
        }
        chatReplayManagerLocal?.updatePosition(position)
    }

    private var lastSeekToPositionMs: Long? = null
    private var lastSeekToTimeMs: Long = 0L

    fun seekTo(position: Long) {
        val now = SystemClock.elapsedRealtime()
        if (lastSeekToPositionMs == position && (now - lastSeekToTimeMs) < 300L && kickChatJob?.isActive == true) {
            return
        }
        lastSeekToPositionMs = position
        lastSeekToTimeMs = now
        if (kickReplayFallbackEnabled) {
            logKickReplayChat(stage = "seekTo", sessionKey = kickReplaySessionKey) {
                "position=$position"
            }
            startReplayChatLoad(position, forceNewSession = true)
        }
        chatReplayManagerLocal?.updatePosition(position)
    }

    fun updateSpeed(speed: Float) {
        chatReplayManagerLocal?.updateSpeed(speed)
    }

    private suspend fun resolveInitialKickReplayPlaybackPosition(
        currentPlaybackPositionMs: Long,
        getCurrentPosition: () -> Long?,
        sessionKey: String,
    ): Long {
        if (currentPlaybackPositionMs > 0L) {
            return currentPlaybackPositionMs
        }
        repeat(10) {
            delay(150L)
            val resolvedPosition = getCurrentPosition()?.coerceAtLeast(0L) ?: 0L
            if (resolvedPosition > 0L) {
                logKickReplayChat(stage = "initial_position_resolved", sessionKey = sessionKey) {
                    "from=$currentPlaybackPositionMs to=$resolvedPosition"
                }
                return resolvedPosition
            }
        }
        return currentPlaybackPositionMs
    }

    private fun formatIso8601Utc(timestampMs: Long): String {
        // Kick's history API requires milliseconds in the timestamp (e.g. 2026-04-30T17:06:00.000Z).
        // Without milliseconds the VOD history endpoint returns empty results.
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            val instant = java.time.Instant.ofEpochMilli(timestampMs)
            val seconds = instant.epochSecond
            val millis = instant.nano / 1_000_000
            val base = java.time.Instant.ofEpochSecond(seconds).toString() // e.g. 2026-04-30T17:06:00Z
            if (base.endsWith("Z")) {
                base.dropLast(1) + "." + millis.toString().padStart(3, '0') + "Z"
            } else {
                base
            }
        } else {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.format(Date(timestampMs))
        }
    }

    private inner class ChatReplayListener : ChatReplayManagerLocal.Listener {
        override suspend fun onChatMessage(message: ChatMessage) {
            onMessage(message)
        }

        override suspend fun onChatMessages(messages: List<ChatMessage>) {
            appendChatMessagesInBulk(messages)
        }

        override suspend fun clearMessages() {
            clearChatBuffers(rawChatMessages, chatMessages).let {
                removeMessages.emit(it)
            }
        }
    }

    private fun readChatFile(url: String, channelId: String?, channelLogin: String?, fallbackStartTimeSeconds: Int? = null) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val parsed = OfflineChatFileReader.read(
                    context = applicationContext,
                    kickRepository = kickRepository,
                    url = url,
                    fallbackStartTimeSeconds = fallbackStartTimeSeconds,
                    buildReplyPreview = ::buildReplyPreviewMessage,
                    createDeletedMessage = ::createDeletedMessage,
                    createClearMessage = { msg, deleted, display -> getClearMessage(msg, deleted, display) },
                )
                synchronized(localChatEmotes) {
                    localChatEmotes.clear()
                    localChatEmotes.addAll(parsed.chatEmotes)
                }
                synchronized(channelBadges) {
                    channelBadges.clear()
                    channelBadges.addAll(parsed.channelBadges)
                }
                synchronized(thirdPartyEmotes) {
                    thirdPartyEmotes.clear()
                    thirdPartyEmotes.addAll(parsed.emotes)
                }
                if (parsed.emotes.isEmpty()) {
                    viewModelScope.launch {
                        loadEmotes(channelId, channelLogin)
                    }
                }
                if (parsed.messages.isNotEmpty()) {
                    viewModelScope.launch {
                        chatReplayManagerLocal?.setMessages(parsed.messages, parsed.startTimeMs)
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        private const val LIVE_STALE_RESUME_THRESHOLD_MS = 60_000L
        private const val LOCKED_PREDICTION_BANNER_MAX_AGE_MS = 5 * 60 * 1000L
        private const val PREVIOUS_STREAM_PREDICTION_SKEW_MS = 60_000L
        private const val PREDICTION_TIMEOUT_PHASE_LOCKED = "locked"
        private const val PREDICTION_TIMEOUT_PHASE_TERMINAL = "terminal"
        internal const val MAX_CHATTERS = 5_000

        internal fun tryAddChatter(
            chatters: ConcurrentHashMap<String, Chatter>,
            autoCompleteList: MutableList<Any?>,
            displayName: String?,
            maxChatters: Int = MAX_CHATTERS,
        ): Boolean {
            if (displayName.isNullOrBlank() || chatters.size >= maxChatters) return false
            val chatter = Chatter(displayName)
            if (chatters.putIfAbsent(displayName, chatter) != null) return false
            synchronized(autoCompleteList) {
                autoCompleteList.add(chatter)
            }
            return true
        }
        private val KICK_INLINE_EMOTE_REGEX = Regex("\\[emote:(\\d+):([^\\]]+)]")
        private var savedEmoteSets: List<String>? = null
        private var savedUserEmotes: List<ChatEmote>? = null
        private var savedGlobalBadges: List<ChatBadge>? = null
        private var savedGlobalStvEmotes: List<Emote>? = null
    }
}
