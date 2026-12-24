package com.xtrakick.app.repository

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.xtrakick.app.model.ui.LocalFollowChannel
import com.xtrakick.app.model.ui.Stream
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.AuthStateHelper
import com.xtrakick.app.util.DiagnosticLogger
import com.xtrakick.app.util.KickApiHelper
import com.xtrakick.app.util.prefs
import com.xtrakick.app.util.tokenPrefs
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Shared loader for "Following → Live".
 *
 * Fast path: batched Public API livestream lookups (by broadcaster id).
 * Fallback: batched user-id resolve + livestreams.
 * Last resort (optional): per-channel Kick web API — avoid for MultiPOV picker.
 *
 * Cache is shared with [com.xtrakick.app.ui.following.streams.FollowedStreamsViewModel]
 * so MultiPOV add-stream can open instantly after a Following visit.
 */
@Singleton
class FollowedLiveStreamsRepository @Inject constructor(
    @param:ApplicationContext private val applicationContext: Context,
    private val localFollowsChannel: LocalFollowChannelRepository,
    private val kickPublicApiRepository: KickPublicApiRepository,
    private val kickRepository: KickRepository,
    private val json: Json,
) {
    companion object {
        private const val TAG = "FollowedLiveRepo"
        const val CACHE_KEY = "followed_streams_cache_v1"
        internal const val BROADCASTER_ID_CACHE_KEY = "kick_broadcaster_id_cache_v2"
        const val CACHE_TTL_MS = 45_000L
        private const val FALLBACK_CACHE_AGE_MS = 24 * 60 * 60 * 1000L
        // /public/v1/livestreams caps broadcaster_user_id params at 50 per request (400 above).
        private const val LIVESTREAM_BATCH_SIZE = 50
        private const val USER_LOOKUP_BATCH_SIZE = 100
        private const val PUBLIC_API_PARALLELISM = 3
        private const val PER_CHANNEL_BATCH_SIZE = 4
        private const val OFFICIAL_401_RETRY_COOLDOWN_MS = 2 * 60_000L
    }

    @Serializable
    private data class CachedFollowedStream(
        val id: String? = null,
        val source: String? = null,
        val channelId: String? = null,
        val channelLogin: String? = null,
        val channelName: String? = null,
        val playbackUrl: String? = null,
        val gameId: String? = null,
        val gameSlug: String? = null,
        val gameName: String? = null,
        val title: String? = null,
        val viewerCount: Int? = null,
        val startedAt: String? = null,
        val thumbnailUrl: String? = null,
        val profileImageUrl: String? = null,
        val tags: List<String>? = null,
        val eventTitle: String? = null,
    ) {
        fun toStream(): Stream {
            val resolvedGameSlug = KickApiHelper.resolveEffectiveCategorySlug(gameSlug, gameName)
            val resolvedGameId = KickApiHelper.sanitizeGameId(gameId, resolvedGameSlug)
            return Stream(
                id = id,
                source = source,
                channelId = channelId,
                channelLogin = channelLogin,
                channelName = channelName,
                playbackUrl = playbackUrl,
                gameId = resolvedGameId,
                gameSlug = resolvedGameSlug,
                gameName = gameName,
                title = title,
                viewerCount = viewerCount,
                startedAt = startedAt,
                thumbnailUrl = thumbnailUrl,
                profileImageUrl = profileImageUrl,
                tags = tags,
                eventTitle = eventTitle,
            )
        }
    }

    @Serializable
    private data class CachePayload(
        val cachedAt: Long = 0L,
        val items: List<CachedFollowedStream> = emptyList(),
        val account: String? = null,
        val complete: Boolean = true,
    )

    data class LoadResult(
        val items: List<Stream>,
        val fromCache: Boolean,
        val networkSucceeded: Boolean = true,
        val hasPartialResults: Boolean = false,
    )

    internal data class LiveCache(
        val account: String,
        val cachedAt: Long,
        val items: List<Stream>,
        val complete: Boolean = true,
    )
    @Volatile private var liveCache: LiveCache? = null
    @Volatile private var recentPartial: LiveCache? = null
    @Volatile private var progressiveCache: LiveCache? = null

    /**
     * @param forceRefresh ignore TTL cache
     * @param allowPerChannelFallback only for Following tab completeness; MultiPOV should leave false
     * @param onPartial optional progressive updates (Following tab UI)
     */
    suspend fun loadLiveFollowed(
        forceRefresh: Boolean = false,
        allowPerChannelFallback: Boolean = false,
        onPartial: (List<Stream>) -> Unit = {},
    ): LoadResult {
        val account = accountKey()
        fun publish(items: List<Stream>) {
            if (account != accountKey()) throw CancellationException("Following account changed")
            onPartial(items)
        }
        if (!forceRefresh && (!allowPerChannelFallback || lastLoadAllowedFallback)) {
            freshCacheIo(requireComplete = allowPerChannelFallback)?.let {
                publish(it)
                prefetchTopStreams(it)
                return LoadResult(it, true)
            }
        }
        val observedGeneration = if (allowPerChannelFallback) completeLoadGeneration else loadGeneration
        return loadMutex.withLock {
            val currentGeneration = if (allowPerChannelFallback) completeLoadGeneration else loadGeneration
            val cacheAllowed = !forceRefresh || observedGeneration != currentGeneration
            val fallbackSatisfied = !allowPerChannelFallback || lastLoadAllowedFallback
            if (cacheAllowed && fallbackSatisfied) {
                freshCacheIo(requireComplete = allowPerChannelFallback)?.let {
                    publish(it)
                    prefetchTopStreams(it)
                    return@withLock LoadResult(it, true)
                }
            }
            if (account != accountKey()) throw CancellationException("Following account changed")
            try {
                loadLiveFollowedUncached(allowPerChannelFallback, account, forceRefresh) { items ->
                    if (items.isNotEmpty()) progressiveCache = LiveCache(account, System.currentTimeMillis(), items, complete = false)
                    publish(items)
                }
            } finally {
                progressiveCache = null
            }.also {
                if (account != accountKey()) throw CancellationException("Following account changed")
            }
        }
    }

    internal val loadMutex = Mutex()
    private val rejectedBearers = HashMap<Int, Long>()
    private val partialLiveUntil = HashMap<Pair<String, String>, Long>()
    @Volatile private var loadGeneration = 0L
    @Volatile private var completeLoadGeneration = 0L
    @Volatile private var lastLoadAllowedFallback = false
    @Volatile private var prefetchBlockedUntil = 0L

    private suspend fun loadLiveFollowedUncached(
        allowPerChannelFallback: Boolean,
        account: String,
        forceRefresh: Boolean,
        onPartial: (List<Stream>) -> Unit,
    ): LoadResult {

        val follows = localFollowsChannel.loadFollows()
        if (follows.isEmpty()) {
            persistCache(emptyList(), account, complete = true)
            lastLoadAllowedFallback = true
            loadGeneration++
            completeLoadGeneration++
            onPartial(emptyList())
            return LoadResult(items = emptyList(), fromCache = false)
        }

        val savedLogins = follows.mapNotNull { it.userLogin?.trim()?.lowercase(Locale.ROOT) }.toHashSet()

        val resolved = LinkedHashMap<String, Stream>()

        fun putStream(stream: Stream) {
            val key = stream.cacheKey()
            val existing = resolved[key]
            resolved[key] = if (existing != null) {
                Stream(
                    id = existing.id ?: stream.id,
                    source = existing.source ?: stream.source,
                    channelId = existing.channelId ?: stream.channelId,
                    channelLogin = existing.channelLogin ?: stream.channelLogin,
                    channelName = existing.channelName ?: stream.channelName,
                    playbackUrl = existing.playbackUrl ?: stream.playbackUrl,
                    gameId = existing.gameId ?: stream.gameId,
                    gameSlug = existing.gameSlug ?: stream.gameSlug,
                    gameName = existing.gameName ?: stream.gameName,
                    title = existing.title ?: stream.title,
                    viewerCount = stream.viewerCount ?: existing.viewerCount,
                    startedAt = existing.startedAt ?: stream.startedAt,
                    thumbnailUrl = existing.thumbnailUrl?.takeIf { hasUsableThumbnail(it) } ?: stream.thumbnailUrl,
                    profileImageUrl = existing.profileImageUrl ?: stream.profileImageUrl,
                    tags = existing.tags ?: stream.tags,
                    eventTitle = existing.eventTitle ?: stream.eventTitle,
                    user = existing.user ?: stream.user,
                )
            } else {
                stream
            }
        }

        var sawRateLimit = false
        var websiteRateLimited = false
        var anyNetworkSucceeded = false
        var officialCoversKickFollows = false

        val nowElapsed = SystemClock.elapsedRealtime()
        val candidateBearers = kickRepository.followedLiveBearers().filter { bearer ->
            val retryAt = rejectedBearers[bearer.hashCode()]
            retryAt == null || nowElapsed >= retryAt
        }
        for (bearer in candidateBearers) {
            val bearerHash = bearer.hashCode()
            val retryNext = try {
                val response = withTimeoutOrNull(30_000L) { kickRepository.getUserLiveFollowedStreams(bearer) }
                    ?: throw java.io.IOException("Followed-live request timed out")
                val officialLive = response.items.filter { it.channelLogin?.trim()?.lowercase(Locale.ROOT) in savedLogins }
                val matchesAccount = kickRepository.followedLiveBearerMatchesAccount(bearer, account)
                rejectedBearers.remove(bearerHash)
                officialLive.forEach(::putStream)
                val liveLogins = officialLive.mapNotNull { it.channelLogin?.trim()?.lowercase(Locale.ROOT) }
                if (matchesAccount && liveLogins.isNotEmpty() && account.isNotEmpty()) {
                    localFollowsChannel.markKickFollows(liveLogins) { account == accountKey() }
                }
                if (officialLive.isNotEmpty()) {
                    onPartial(resolved.values.toList().sortedByViewersDesc())
                }
                officialCoversKickFollows = matchesAccount && response.complete
                anyNetworkSucceeded = anyNetworkSucceeded || officialCoversKickFollows || officialLive.isNotEmpty()
                !officialCoversKickFollows
            } catch (error: CancellationException) {
                throw error
            } catch (error: KickWebResponseException) {
                if (error.statusCode == 401) {
                    rejectedBearers[bearerHash] = SystemClock.elapsedRealtime() + OFFICIAL_401_RETRY_COOLDOWN_MS
                }
                websiteRateLimited = error.statusCode == 429
                if (websiteRateLimited) blockPlaybackPrefetch()
                diagnosticWarn("Official followed-live path failed: ${failureDetail(error)}")
                error.statusCode == 401
            } catch (error: Exception) {
                websiteRateLimited = error.isRateLimit()
                if (websiteRateLimited) blockPlaybackPrefetch()
                diagnosticWarn("Official followed-live path failed: ${failureDetail(error)}")
                false
            }
            if (!retryNext) break
        }

        val alreadyResolvedLogins = hashSetOf<String>()
        val alreadyResolvedIds = hashSetOf<String>()
        for (stream in resolved.values) {
            stream.channelLogin?.trim()?.lowercase(Locale.ROOT)?.let(alreadyResolvedLogins::add)
            stream.channelId?.trim()?.let(alreadyResolvedIds::add)
        }
        val unresolvedFollows = follows.filter { follow ->
            val login = follow.userLogin?.trim()?.lowercase(Locale.ROOT)
            val id = follow.userId?.trim()
            (login == null || login !in alreadyResolvedLogins) && (id == null || id !in alreadyResolvedIds)
        }
        // Google mobile-login sessions hold a mobile-gateway token that api.kick.com's
        // OAuth-armed public API always rejects with 401 — skip those arms instead of
        // burning two guaranteed-failed calls per refresh.
        val googleSession = AuthStateHelper.isKickGoogleSession(applicationContext)
        val fast = if (googleSession || unresolvedFollows.isEmpty()) {
            null
        } else {
            try {
                withTimeoutOrNull(30_000L) { loadFromPublicApi(unresolvedFollows) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (error.isRateLimit()) {
                    sawRateLimit = true
                    blockPlaybackPrefetch()
                }
                diagnosticWarn("Fast followed-live path failed: ${failureDetail(error)}")
                null
            }
        }
        if (fast != null) anyNetworkSucceeded = true
        fast?.items?.forEach(::putStream)
        if (fast != null && resolved.isNotEmpty()) {
            onPartial(resolved.values.toList().sortedByViewersDesc())
        }

        val unresolvedAfterFast = fast?.unresolved ?: unresolvedFollows
        val attemptBulk = !googleSession && !sawRateLimit && unresolvedAfterFast.isNotEmpty()
        val bulk = if (!attemptBulk) {
            null
        } else {
            try {
                withTimeoutOrNull(30_000L) { loadFromBulkFallback(unresolvedAfterFast) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (error.isRateLimit()) {
                    sawRateLimit = true
                    blockPlaybackPrefetch()
                }
                diagnosticWarn("Bulk followed-live fallback failed: ${failureDetail(error)}")
                null
            }
        }
        if (bulk != null) anyNetworkSucceeded = true
        bulk?.items?.forEach(::putStream)
        if (bulk != null && bulk.items.isNotEmpty()) {
            onPartial(resolved.values.toList().sortedByViewersDesc())
        }

        val unresolvedAfterBulk = bulk?.unresolved ?: unresolvedAfterFast
        val unverified = unresolvedAfterBulk.toMutableSet()
        val previous = if (unverified.isEmpty()) null else withContext(Dispatchers.IO) {
            cachedSnapshot(FALLBACK_CACHE_AGE_MS)?.takeIf { it.account == account }
        }
        if (previous != null && !previous.complete) restorePartialLive(previous)
        val required = if (officialCoversKickFollows && unresolvedAfterBulk.isNotEmpty()) {
            requiredFollowChecks(unresolvedAfterBulk, account, previous?.takeIf { it.complete }?.items.orEmpty())
        } else {
            unresolvedAfterBulk.toSet()
        }
        if (allowPerChannelFallback && unresolvedAfterBulk.isNotEmpty()) {
            if (sawRateLimit || websiteRateLimited) {
                diagnosticWarn("Skipping per-channel fallback: kick API is rate limiting")
            } else {
                val orderedUnresolved = if (required.isNotEmpty() && required.size < unresolvedAfterBulk.size) {
                    val (first, rest) = unresolvedAfterBulk.partition { it in required }
                    first + rest
                } else {
                    unresolvedAfterBulk
                }
                val resolvedIds = ConcurrentHashMap<String, String>()
                val enrichmentLimited = AtomicBoolean()
                for ((offset, batch) in orderedUnresolved.chunked(PER_CHANNEL_BATCH_SIZE).withIndex()) {
                    currentCoroutineContext().ensureActive()
                    if (offset > 0) delay(250L)
                    val batchResults = coroutineScope {
                        batch.map { follow ->
                            async {
                                try {
                                    withTimeoutOrNull(10_000L) {
                                        Result.success(loadStreamForFollow(follow, forceRefresh, resolvedIds, enrichmentLimited))
                                    } ?: Result.failure(java.io.IOException("Per-channel follow refresh timed out"))
                                } catch (error: CancellationException) {
                                    throw error
                                } catch (error: Exception) {
                                    if (error.isRateLimit()) blockPlaybackPrefetch()
                                    Result.failure(error)
                                }
                            }
                        }.awaitAll()
                    }
                    var batchSucceeded = false
                    batchResults.forEachIndexed { index, result ->
                        result.onSuccess { stream ->
                            batchSucceeded = true
                            unverified.remove(batch[index])
                            stream?.let(::putStream)
                        }
                    }
                    if (batchSucceeded) {
                        anyNetworkSucceeded = true
                        onPartial(resolved.values.toList().sortedByViewersDesc())
                    }
                    if (enrichmentLimited.get() || batchResults.any { it.exceptionOrNull()?.isRateLimit() == true }) {
                        diagnosticWarn("Stopping per-channel fallback after rate limit")
                        break
                    }
                }
                if (resolvedIds.isNotEmpty()) withContext(Dispatchers.IO) {
                    val cache = loadBroadcasterIdCache()
                    if (resolvedIds.any { (login, id) -> cache[login] != id }) {
                        cache.putAll(resolvedIds)
                        persistBroadcasterIdCache(cache)
                    }
                }
            }
        }

        val finalItems = resolved.values.toList().sortedByViewersDesc()
        // A failed optional lookup need not show a warning, but it never completes a scan.
        val bulkFailed = attemptBulk && (bulk == null || bulk.partialFailure)
        val failedRequiredCheck = (allowPerChannelFallback || sawRateLimit || bulkFailed) && unverified.any { it in required }
        val success = anyNetworkSucceeded && !failedRequiredCheck
        val completeCoverage = unverified.isEmpty()
        if (account != accountKey()) throw CancellationException("Following account changed")
        // Even a failed refresh can display verified live rows. Only successful results enter the cache.
        if (!completeCoverage) rememberPartialLive(account, finalItems, unverified)
        if (success) {
            if (completeCoverage || previous?.complete != true) {
                persistCache(finalItems, account, complete = completeCoverage)
                lastLoadAllowedFallback = completeCoverage
                if (completeCoverage) completeLoadGeneration++
            } else {
                recentPartial = LiveCache(account, System.currentTimeMillis(), finalItems, complete = false)
            }
            loadGeneration++
            onPartial(finalItems)
            prefetchTopStreams(finalItems)
        }
        return LoadResult(
            items = finalItems,
            fromCache = false,
            networkSucceeded = success,
            hasPartialResults = !success && finalItems.isNotEmpty(),
        )
    }

    private fun restorePartialLive(previous: LiveCache) {
        val age = System.currentTimeMillis() - previous.cachedAt
        if (age !in 0L until CACHE_TTL_MS) return
        val expiry = SystemClock.elapsedRealtime() + (CACHE_TTL_MS - age)
        for (stream in previous.items) {
            val login = stream.channelLogin?.trim()?.lowercase(Locale.ROOT) ?: continue
            partialLiveUntil.putIfAbsent(previous.account to login, expiry)
        }
    }

    // A widget refresh can skip a just-seen channel. Keep its original expiry until it is checked.
    private fun rememberPartialLive(account: String, items: List<Stream>, unverified: Set<LocalFollowChannel>) {
        val now = SystemClock.elapsedRealtime()
        val skipped = unverified.mapNotNullTo(HashSet()) { it.userLogin?.trim()?.lowercase(Locale.ROOT) }
        partialLiveUntil.entries.removeAll { (key, expiry) ->
            key.first != account || key.second !in skipped || expiry <= now
        }
        for (stream in items) {
            val login = stream.channelLogin?.trim()?.lowercase(Locale.ROOT) ?: continue
            partialLiveUntil[account to login] = now + CACHE_TTL_MS
        }
    }

    private suspend fun requiredFollowChecks(
        follows: List<LocalFollowChannel>,
        account: String,
        previous: List<Stream>,
    ): Set<LocalFollowChannel> {
        val liveLogins = previous.mapNotNullTo(HashSet()) { it.channelLogin?.trim()?.lowercase(Locale.ROOT) }
        val liveIds = previous.mapNotNullTo(HashSet()) { it.channelId }
        val pending = localFollowsChannel.pendingKickFollows.pending().asSequence()
            .filter { it.accountId == account && it.following }
            .mapTo(HashSet()) { it.login }
        val now = SystemClock.elapsedRealtime()
        return follows.filterTo(HashSet()) { follow ->
            val login = follow.userLogin?.trim()?.lowercase(Locale.ROOT)
            follow.sourceMask != AppConstants.FOLLOW_SOURCE_MASK_KICK ||
                login.isNullOrEmpty() || login in pending || login in liveLogins || follow.userId in liveIds ||
                (partialLiveUntil[account to login] ?: 0L) > now
        }
    }

    private fun Throwable.httpStatusCode(): Int? = when (this) {
        is KickPublicApiRepository.KickPublicApiHttpException -> statusCode
        is KickWebResponseException -> statusCode
        else -> message?.takeIf { it.startsWith("Kick request failed (") }
            ?.substringAfter("Kick request failed (")
            ?.substringBefore(')')
            ?.toIntOrNull()
    }

    private fun Throwable.isRateLimit() = httpStatusCode() == 429

    private fun Throwable.isChannelNotFound() = httpStatusCode().let { it == 404 || it == 410 }

    internal var enablePrefetchTopStreams: Boolean = true

    private fun blockPlaybackPrefetch() {
        prefetchBlockedUntil = SystemClock.elapsedRealtime() + CACHE_TTL_MS
    }

    private fun prefetchTopStreams(items: List<Stream>) {
        if (!enablePrefetchTopStreams || SystemClock.elapsedRealtime() < prefetchBlockedUntil) return
        items.take(2).forEach { stream ->
            stream.channelLogin?.let { kickRepository.prefetchPlaybackUrl(it) }
        }
    }

    fun peekCache(maxAgeMs: Long = CACHE_TTL_MS): List<Stream> = freshCache(maxAgeMs).orEmpty()

    private fun accountKey(): String = applicationContext.tokenPrefs().getString(AppConstants.KICK_USER_ID, null).orEmpty()

    internal suspend fun hasFollows() = localFollowsChannel.loadFollows().isNotEmpty()

    private fun freshCache(maxAgeMs: Long = CACHE_TTL_MS, requireComplete: Boolean = false) =
        freshSnapshot(maxAgeMs, requireComplete)?.items

    private fun selectSnapshot(cached: LiveCache?, account: String, maxAgeMs: Long, requireComplete: Boolean): LiveCache? {
        if (requireComplete) return cached?.takeIf { it.complete }
        val partial = recentPartial?.takeIf {
            it.account == account && System.currentTimeMillis() - it.cachedAt in 0..minOf(maxAgeMs, CACHE_TTL_MS)
        }
        // A fast refresh that skipped every follow cannot establish that everyone went offline.
        return partial?.takeIf { it.items.isNotEmpty() } ?: cached ?: partial
    }

    private suspend fun freshCacheIo(maxAgeMs: Long = CACHE_TTL_MS, requireComplete: Boolean = false): List<Stream>? {
        val account = accountKey()
        val now = System.currentTimeMillis()
        val cached = liveCache?.takeIf { it.account == account && now - it.cachedAt in 0..maxAgeMs }
        selectSnapshot(cached, account, maxAgeMs, requireComplete)?.let { return it.items }
        return withContext(Dispatchers.IO) { freshCache(maxAgeMs, requireComplete) }
    }

    internal fun freshSnapshot(maxAgeMs: Long = CACHE_TTL_MS, requireComplete: Boolean = false) =
        selectSnapshot(cachedSnapshot(maxAgeMs), accountKey(), maxAgeMs, requireComplete)
            ?: progressiveCache?.takeIf {
                !requireComplete && it.account == accountKey() && System.currentTimeMillis() - it.cachedAt in 0..maxAgeMs
            }

    internal fun cachedSnapshot(maxAgeMs: Long): LiveCache? {
        val account = accountKey()
        val now = System.currentTimeMillis()
        liveCache?.let {
            if (it.account == account && now - it.cachedAt in 0..maxAgeMs) return it
        }
        val payload = applicationContext.prefs().getString(CACHE_KEY, null)
            ?.let { encoded -> runCatching { json.decodeFromString<CachePayload>(encoded) }.getOrNull() }
            ?: return null
        if (payload.account != account || now - payload.cachedAt !in 0..maxAgeMs) return null
        return LiveCache(account, payload.cachedAt, payload.items.map { it.toStream() }.sortedByViewersDesc(), payload.complete)
            .also { liveCache = it }
    }

    private data class PartialResult(
        val items: List<Stream>,
        val unresolved: List<LocalFollowChannel>,
        val partialFailure: Boolean = false,
    )

    private suspend fun loadFromPublicApi(follows: List<LocalFollowChannel>): PartialResult? {
        val networkLibrary = applicationContext.prefs().getString(AppConstants.NETWORK_LIBRARY, "OkHttp")
        val headers = kickRepository.getKickPublicApiHeadersWithRefresh(networkLibrary)
        if (headers[AppConstants.HEADER_TOKEN].isNullOrBlank()) {
            diagnosticWarn("Fast path skipped: missing auth token")
            return null
        }
        val broadcasterIdsByLogin = withContext(Dispatchers.IO) { loadBroadcasterIdCache() }
        val followsByBroadcasterId = follows
            .mapNotNull { follow ->
                val login = follow.userLogin?.takeIf { it.isNotBlank() }?.lowercase(Locale.ROOT)
                val resolvedId = login?.let { broadcasterIdsByLogin[it] }
                resolvedId?.let { id -> id to follow }
            }
            .toMap()
        if (followsByBroadcasterId.isEmpty()) {
            debugInfo("Fast path skipped: no cached broadcaster ids")
            return null
        }

        val resolved = LinkedHashMap<String, Stream>()
        coroutineScope {
            followsByBroadcasterId.keys
                .chunked(LIVESTREAM_BATCH_SIZE)
                .chunked(PUBLIC_API_PARALLELISM)
                .forEach { requestWindow ->
                    currentCoroutineContext().ensureActive()
                    requestWindow.map { ids ->
                        async {
                            kickPublicApiRepository.getLivestreams(
                                networkLibrary = networkLibrary,
                                headers = headers,
                                broadcasterUserIds = ids,
                            )
                        }
                    }.awaitAll().forEach { response ->
                        response.data.forEach { stream ->
                            val follow = stream.broadcasterUserId?.toString()?.let(followsByBroadcasterId::get)
                            val mapped = stream.toUiStream(follow)
                            resolved[mapped.cacheKey()] = mapped
                        }
                    }
                }
        }

        val known = followsByBroadcasterId.values.toSet()
        return PartialResult(
            items = resolved.values.toList().sortedByViewersDesc(),
            unresolved = follows.filter { it !in known },
        )
    }

    private suspend fun loadFromBulkFallback(follows: List<LocalFollowChannel>): PartialResult? {
        if (follows.isEmpty()) return PartialResult(emptyList(), emptyList())

        val networkLibrary = applicationContext.prefs().getString(AppConstants.NETWORK_LIBRARY, "OkHttp")
        val headers = kickRepository.getKickPublicApiHeadersWithRefresh(networkLibrary)
        if (headers[AppConstants.HEADER_TOKEN].isNullOrBlank()) {
            diagnosticWarn("Bulk fallback skipped: missing auth token")
            return null
        }
        val followByLogin = follows
            .mapNotNull { follow ->
                follow.userLogin
                    ?.takeIf { it.isNotBlank() }
                    ?.lowercase(Locale.ROOT)
                    ?.let { login -> login to follow }
            }
            .toMap(LinkedHashMap())
        if (followByLogin.isEmpty()) {
            return null
        }

        val broadcasterIdCache = withContext(Dispatchers.IO) { loadBroadcasterIdCache() }
        val followsByBroadcasterId = LinkedHashMap<String, LocalFollowChannel>()
        var cacheChanged = false

        followByLogin.forEach { (login, follow) ->
            val cachedId = broadcasterIdCache[login]
            if (cachedId != null) {
                followsByBroadcasterId[cachedId] = follow
            }
        }

        val loginsToFetch = followByLogin.keys.filter { login ->
            broadcasterIdCache[login] == null
        }

        var anyLookupSucceeded = false
        var anyLookupFailed = false
        if (loginsToFetch.isNotEmpty()) {
            coroutineScope {
                loginsToFetch
                    .chunked(50)
                    .chunked(PUBLIC_API_PARALLELISM)
                    .forEach { requestWindow ->
                        currentCoroutineContext().ensureActive()
                        requestWindow.map { slugs ->
                            async {
                                try {
                                    Result.success(
                                        kickRepository.getOfficialChannels(
                                            networkLibrary = networkLibrary,
                                            slugs = slugs,
                                        )
                                    )
                                } catch (error: CancellationException) {
                                    throw error
                                } catch (error: Exception) {
                                    if (error.isRateLimit()) throw error
                                    Result.failure(error)
                                }
                            }
                        }.awaitAll().forEach { lookupResult ->
                            val channels = lookupResult.getOrNull()
                            if (channels == null) {
                                anyLookupFailed = true
                                return@forEach
                            }
                            anyLookupSucceeded = true
                            channels.forEach { ch ->
                                val login = ch.slug?.takeIf { it.isNotBlank() }?.lowercase(Locale.ROOT) ?: return@forEach
                                val broadcasterId = ch.broadcasterUserId?.toString() ?: return@forEach
                                val follow = followByLogin[login] ?: return@forEach
                                followsByBroadcasterId[broadcasterId] = follow
                                if (broadcasterIdCache[login] != broadcasterId) {
                                    broadcasterIdCache[login] = broadcasterId
                                    cacheChanged = true
                                }
                            }
                        }
                    }
            }
        }

        if (cacheChanged) {
            withContext(Dispatchers.IO) { persistBroadcasterIdCache(broadcasterIdCache) }
        }
        if (followsByBroadcasterId.isEmpty()) {
            return if (anyLookupSucceeded) PartialResult(emptyList(), follows, partialFailure = anyLookupFailed) else null
        }

        val resolved = LinkedHashMap<String, Stream>()
        coroutineScope {
            followsByBroadcasterId.keys
                .chunked(LIVESTREAM_BATCH_SIZE)
                .chunked(PUBLIC_API_PARALLELISM)
                .forEach { requestWindow ->
                    currentCoroutineContext().ensureActive()
                    requestWindow.map { ids ->
                        async {
                            kickPublicApiRepository.getLivestreams(
                                networkLibrary = networkLibrary,
                                headers = headers,
                                broadcasterUserIds = ids,
                            )
                        }
                    }.awaitAll().forEach { response ->
                        response.data.forEach { stream ->
                            val follow = stream.broadcasterUserId?.toString()?.let(followsByBroadcasterId::get)
                            val mapped = stream.toUiStream(follow)
                            resolved[mapped.cacheKey()] = mapped
                        }
                    }
                }
        }

        val resolvedFollows = followsByBroadcasterId.values.toSet()
        return PartialResult(
            items = resolved.values.toList().sortedByViewersDesc(),
            unresolved = follows.filter { it !in resolvedFollows },
            partialFailure = anyLookupFailed,
        )
    }

    private suspend fun loadFollowChannel(slug: String, hasLogin: Boolean, forceRefresh: Boolean) = try {
        kickRepository.getChannel(slug, prefetchBadgeCatalog = false, forceRefresh = forceRefresh)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        if (hasLogin && e.isChannelNotFound()) null else throw e
    }

    private suspend fun loadStreamForFollow(
        follow: LocalFollowChannel,
        forceRefresh: Boolean,
        resolvedIds: MutableMap<String, String>,
        enrichmentLimited: AtomicBoolean,
    ): Stream? {
        val login = follow.userLogin?.takeIf { it.isNotBlank() }
        val slug = login ?: follow.userId?.takeIf { it.isNotBlank() } ?: return null
        val channel = loadFollowChannel(slug, login != null, forceRefresh) ?: return null
        val slugKey = (channel.slug ?: login)?.trim()?.lowercase(Locale.ROOT)
        val broadcasterId = channel.userId ?: channel.user?.id
        if (!slugKey.isNullOrEmpty() && broadcasterId != null) resolvedIds[slugKey] = broadcasterId.toString()
        val freshLogo = channel.user?.profileImage
        if (!freshLogo.isNullOrBlank() && freshLogo != follow.channelLogo) {
            try {
                localFollowsChannel.updateCachedLogo(follow, freshLogo)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
        val livestream = channel.livestream ?: return null
        val needsEnrichment = !hasUsableThumbnail(livestream.thumbnail?.imageUrl) || livestream.category == null
        val enriched = if (login != null && !enrichmentLimited.get() && needsEnrichment) {
            try {
                kickRepository.getChannelLivestream(login, forceRefresh = true) ?: livestream
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e.isRateLimit()) {
                    blockPlaybackPrefetch()
                    enrichmentLimited.set(true)
                }
                livestream
            }
        } else {
            livestream
        }
        return kickRepository.toStream(channel, enriched)
    }

    private fun com.xtrakick.app.model.kick.api.livestream.Livestream.toUiStream(
        follow: LocalFollowChannel?,
    ): Stream {
        val rawCatId = category?.id?.toString()
        val catName = category?.name
        val catSlug = kickRepository.getOrInferCachedCategorySlug(rawCatId, catName)
        val catId = KickApiHelper.sanitizeGameId(rawCatId, catSlug)
            ?: kickRepository.getCachedCategoryId(catSlug, catName)
            ?: rawCatId
        val chId = broadcasterUserId?.toString() ?: follow?.userId ?: channelId?.toString()
        val eventTitle = chId?.let { kickRepository.getCachedChannelEventTitle(it) }
        val combinedTags = buildList {
            eventTitle?.takeIf { it.isNotBlank() }?.let(::add)
            language?.takeIf { it.isNotBlank() }?.let(::add)
            customTags?.filter { it.isNotBlank() }?.let(::addAll)
        }.distinct().ifEmpty { null }
        return Stream(
            id = null,
            source = AppConstants.KICK,
            channelId = chId,
            channelLogin = slug ?: follow?.userLogin,
            channelName = follow?.userName ?: slug,
            playbackUrl = null,
            gameId = catId,
            gameSlug = catSlug,
            gameName = catName,
            title = streamTitle,
            viewerCount = viewerCount,
            startedAt = startedAt,
            thumbnailUrl = thumbnail,
            profileImageUrl = profilePicture ?: follow?.channelLogo,
            tags = combinedTags,
            eventTitle = eventTitle,
        )
    }

    private suspend fun persistCache(items: List<Stream>, account: String, complete: Boolean = true) {
        if (account != accountKey()) throw CancellationException("Following account changed")
        val payload = CachePayload(
            account = account,
            cachedAt = System.currentTimeMillis(),
            items = items.map {
                CachedFollowedStream(
                    id = it.id,
                    source = it.source,
                    channelId = it.channelId,
                    channelLogin = it.channelLogin,
                    channelName = it.channelName,
                    playbackUrl = it.playbackUrl,
                    gameId = it.gameId,
                    gameSlug = it.gameSlug,
                    gameName = it.gameName,
                    title = it.title,
                    viewerCount = it.viewerCount,
                    startedAt = it.startedAt,
                    thumbnailUrl = it.thumbnailUrl,
                    profileImageUrl = it.profileImageUrl,
                    tags = it.tags,
                    eventTitle = it.eventTitle,
                )
            },
            complete = complete,
        )
        withContext(Dispatchers.IO) {
            if (account != accountKey()) throw CancellationException("Following account changed")
            liveCache = LiveCache(account, payload.cachedAt, items, complete)
            recentPartial = null
            if (complete) partialLiveUntil.clear()
            applicationContext.prefs().edit()
                .putString(CACHE_KEY, json.encodeToString(payload))
                .apply()
        }
    }

    private fun loadBroadcasterIdCache(): MutableMap<String, String> {
        val raw = applicationContext.prefs().getString(BROADCASTER_ID_CACHE_KEY, null)
            ?.takeIf { it.isNotBlank() }
            ?: return linkedMapOf()
        return runCatching {
            val root = JSONObject(raw)
            buildMap {
                root.keys().forEach { key ->
                    val value = root.optString(key).takeIf { it.isNotBlank() } ?: return@forEach
                    put(key.lowercase(Locale.ROOT), value)
                }
            }.toMutableMap()
        }.getOrDefault(linkedMapOf())
    }

    private fun persistBroadcasterIdCache(cache: Map<String, String>) {
        applicationContext.prefs().edit()
            .putString(BROADCASTER_ID_CACHE_KEY, JSONObject(cache as Map<*, *>).toString())
            .apply()
    }

    private fun Stream.cacheKey(): String {
        val slug = channelLogin?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        if (slug != null) return "slug:$slug"
        val chId = channelId?.trim()?.takeIf { it.isNotEmpty() }
        if (chId != null) return "id:$chId"
        val stId = id?.trim()?.takeIf { it.isNotEmpty() }
        if (stId != null) return "stream:$stId"
        return "${channelName.orEmpty().trim().lowercase(Locale.ROOT)}:${startedAt.orEmpty()}"
    }

    private fun List<Stream>.sortedByViewersDesc(): List<Stream> {
        val name = compareBy<Stream, String>(String.CASE_INSENSITIVE_ORDER) {
            it.channelName ?: it.channelLogin ?: ""
        }
        return sortedWith(compareByDescending<Stream> { it.viewerCount ?: 0 }.then(name))
    }

    private fun hasUsableThumbnail(url: String?): Boolean {
        val resolved = url?.takeIf { it.isNotBlank() }
            ?.let { KickApiHelper.getTemplateUrl(it, "video") }
            ?: return false
        return !resolved.contains("://stream.kick.com/", ignoreCase = true) &&
            !resolved.startsWith("https://files.kick.com/images/default-thumbnail", ignoreCase = true)
    }

    private fun isNetworkDebugEnabled(): Boolean {
        return applicationContext.prefs().getBoolean(AppConstants.DEBUG_NETWORK_LOGS, false)
    }

    private fun debugInfo(message: String) {
        if (isNetworkDebugEnabled()) Log.i(TAG, message)
    }

    // Failure-path warnings always reach the diagnostic export (rare events, worth the
    // rotation budget); failureDetail keeps messages compact and secret-free.
    private fun diagnosticWarn(message: String) {
        DiagnosticLogger.w(TAG, message.take(200))
    }

    private fun failureDetail(error: Exception): String {
        return error.message?.substringBefore("JSON input:")?.take(200)
            ?: error.javaClass.simpleName
    }
}
