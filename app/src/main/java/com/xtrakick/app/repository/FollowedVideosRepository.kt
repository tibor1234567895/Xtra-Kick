package com.xtrakick.app.repository

import android.content.Context
import com.xtrakick.app.model.ui.LocalFollowChannel
import com.xtrakick.app.model.ui.Video
import com.xtrakick.app.repository.datasource.FollowedVideosDataSource
import com.xtrakick.app.util.KickApiHelper
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.lang.ref.WeakReference
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class FollowedVideosRepository @Inject constructor(
    @ApplicationContext context: Context,
    private val kickRepository: KickRepository,
    private val localFollows: LocalFollowChannelRepository,
    private val json: Json,
) {
    @Serializable
    private data class CachedPage(val videos: List<Video>, val nextCursor: String?, val savedAt: Long)

    private val cacheFile = File(context.cacheDir, "followed_videos.json")
    private val cacheMutex = Mutex()
    private var cache: MutableMap<String, CachedPage>? = null
    private var hasUnpersistedChanges = false
    @Volatile
    private var clearPending = false

    init {
        activeInstance = WeakReference(this)
    }

    internal fun clearMemoryCache() {
        clearPending = true
        if (cacheMutex.tryLock()) {
            try {
                if (!hasUnpersistedChanges) {
                    cache = null
                    clearPending = false
                }
            } finally {
                cacheMutex.unlock()
            }
        }
    }

    private suspend inline fun <T> withCacheLock(block: () -> T): T {
        val result = cacheMutex.withLock {
            try {
                block()
            } finally {
                if (clearPending && !hasUnpersistedChanges) {
                    cache = null
                    clearPending = false
                }
            }
        }
        if (clearPending) clearMemoryCache()
        return result
    }

    private fun readCache(): MutableMap<String, CachedPage> {
        return cache ?: run {
            val loaded = runCatching { json.decodeFromString<Map<String, CachedPage>>(cacheFile.readText()) }
                .getOrDefault(emptyMap()).toMutableMap()
            cache = loaded
            loaded
        }
    }

    suspend fun cachedVideos(): List<Video> = withContext(Dispatchers.IO) {
        val follows = localFollows.loadFollows().mapNotNull { it.userLogin?.lowercase() }.toSet()
        cachedVideosFor(follows)
    }

    private suspend fun cachedVideosFor(followLogins: Set<String>): List<Video> = withCacheLock {
        readCache().filterKeys { it in followLogins }.values.flatMap { it.videos }
            .filterNot { it.isLive }
            .distinctBy { it.uuid ?: it.id }
            .map { video ->
                Triple(
                    video,
                    video.uploadDate?.let(KickApiHelper::parseIso8601DateUTC) ?: Long.MIN_VALUE,
                    video.uuid ?: video.id.orEmpty(),
                )
            }
            .sortedWith(compareByDescending<Triple<Video, Long, String>> { it.second }.thenBy { it.third })
            .map { it.first }
    }

    data class PrefetchResult(
        val ran: Boolean,
        val partialFailure: Boolean,
    )

    suspend fun prefetchFollowedChannels(
        forceRefresh: Boolean,
        failureMessage: String,
        onProgress: suspend (List<Video>) -> Unit,
    ): PrefetchResult = withContext(Dispatchers.IO) {
        val follows = loadPrioritizedFollows()
            .filter { !it.userLogin.isNullOrBlank() }
            .distinctBy { it.userLogin!!.trim().lowercase() }
        if (follows.size < PROGRESS_EMIT_MIN_CHANNELS) {
            return@withContext PrefetchResult(ran = false, partialFailure = false)
        }
        val followLogins = follows.mapTo(HashSet(follows.size)) { it.userLogin!!.trim().lowercase() }
        val semaphore = Semaphore(FollowedVideosDataSource.MAX_CONCURRENT_REQUESTS)
        val progressMutex = Mutex()
        var completed = 0
        val results = try {
            coroutineScope {
                follows.map { follow ->
                    async {
                        semaphore.withPermit {
                            val ok = try {
                                !loadPage(follow, cursor = null, forceRefresh = forceRefresh, failureMessage = failureMessage).stale
                            } catch (error: CancellationException) {
                                throw error
                            } catch (_: Exception) {
                                false
                            }
                            val shouldEmit = progressMutex.withLock {
                                completed++
                                completed % PROGRESS_EMIT_BATCH_SIZE == 0 && completed < follows.size
                            }
                            if (shouldEmit) {
                                val snapshot = cachedVideosFor(followLogins).take(30)
                                if (snapshot.isNotEmpty()) onProgress(snapshot)
                            }
                            ok
                        }
                    }
                }.awaitAll()
            }
        } finally {
            withContext(NonCancellable) {
                persistCache()
            }
        }
        val failedCount = results.count { !it }
        PrefetchResult(
            ran = true,
            partialFailure = FollowedVideosDataSource.shouldReportPartialFailure(failedCount, results.size),
        )
    }

    fun pagingSource(
        forceRefresh: Boolean,
        onPartialFailure: (Boolean) -> Unit,
        failureMessage: String,
    ): FollowedVideosDataSource {
        return FollowedVideosDataSource(
            loadFollows = { loadPrioritizedFollows() },
            loadPage = { follow, cursor -> loadPage(follow, cursor, forceRefresh, failureMessage) },
            onPartialFailure = onPartialFailure,
            onInitialLoaded = { persistCache() },
            failureMessage = failureMessage,
        )
    }

    private suspend fun persistCache() = withContext(Dispatchers.IO) {
        val follows = localFollows.loadFollows().mapNotNull { it.userLogin?.trim()?.lowercase() }.toSet()
        withCacheLock {
            if (!hasUnpersistedChanges) return@withCacheLock
            val pages = readCache().filterKeys { it in follows }
            if (runCatching { cacheFile.writeText(json.encodeToString(pages)) }.isSuccess) {
                hasUnpersistedChanges = false
            }
        }
    }

    private suspend fun loadPrioritizedFollows(): List<LocalFollowChannel> = withContext(Dispatchers.IO) {
        val follows = localFollows.loadFollows()
        val latestByLogin = withCacheLock {
            readCache().mapValues { (_, cached) ->
                cached.videos.maxOfOrNull { video ->
                    video.uploadDate?.let(KickApiHelper::parseIso8601DateUTC) ?: Long.MIN_VALUE
                } ?: Long.MIN_VALUE
            }
        }
        follows.sortedByDescending { follow ->
            follow.userLogin?.trim()?.lowercase()?.let { latestByLogin[it] } ?: Long.MIN_VALUE
        }
    }

    private suspend fun loadPage(
        follow: LocalFollowChannel,
        cursor: String?,
        forceRefresh: Boolean,
        failureMessage: String,
    ): FollowedVideosDataSource.ChannelPage = withContext(Dispatchers.IO) {
        val login = follow.userLogin!!.trim().lowercase()
        val cached = if (cursor == null) withCacheLock { readCache()[login] } else null
        if (!forceRefresh && cached != null && System.currentTimeMillis() - cached.savedAt in 0..300_000L) {
            return@withContext FollowedVideosDataSource.ChannelPage(KickRepository.KickVideoPage(cached.videos, cached.nextCursor))
        }
        val pageLimit = if (cursor == null) INITIAL_CHANNEL_VIDEO_LIMIT else APPEND_CHANNEL_VIDEO_LIMIT
        val page = try {
            withTimeoutOrNull(CHANNEL_REQUEST_TIMEOUT_MS) {
                kickRepository.getChannelVideosPage(channelSlug = login, limit = pageLimit, cursor = cursor, forceRefresh = forceRefresh)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
        if (page == null) {
            if (cached != null) {
                return@withContext FollowedVideosDataSource.ChannelPage(KickRepository.KickVideoPage(cached.videos, cached.nextCursor), stale = true)
            }
            throw IOException(failureMessage)
        }
        page.videos.forEach { video ->
            if (video.profileImageUrl.isNullOrBlank()) video.profileImageUrl = follow.channelLogo
        }
        if (cursor == null) withCacheLock {
            readCache()[login] = CachedPage(page.videos, page.nextCursor, System.currentTimeMillis())
            hasUnpersistedChanges = true
        }
        FollowedVideosDataSource.ChannelPage(page)
    }

    companion object {
        private const val INITIAL_CHANNEL_VIDEO_LIMIT = 20
        private const val APPEND_CHANNEL_VIDEO_LIMIT = 30
        private const val CHANNEL_REQUEST_TIMEOUT_MS = 8_000L
        private const val PROGRESS_EMIT_BATCH_SIZE = 16
        private const val PROGRESS_EMIT_MIN_CHANNELS = 20

        @Volatile
        private var activeInstance: WeakReference<FollowedVideosRepository>? = null

        internal fun clearActiveMemoryCache() {
            activeInstance?.get()?.clearMemoryCache()
        }
    }
}
