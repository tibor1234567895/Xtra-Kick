package com.xtrakick.app.repository

import android.content.Context
import com.xtrakick.app.model.ui.LocalFollowChannel
import com.xtrakick.app.model.ui.Video
import com.xtrakick.app.repository.datasource.FollowedVideosDataSource
import com.xtrakick.app.util.KickApiHelper
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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

    private suspend fun cachedVideosFor(followLogins: Set<String>): List<Video> = cacheMutex.withLock {
        readCache().filterKeys { it in followLogins }.values.flatMap { it.videos }
            .filterNot { it.isLive }
            .distinctBy { it.uuid ?: it.id }.sortedWith(FollowedVideosDataSource.NEWEST_FIRST)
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
        val results = coroutineScope {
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
        persistCache(followLogins)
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

    private suspend fun persistCache(followLogins: Set<String>? = null) = withContext(Dispatchers.IO) {
        val follows = followLogins ?: localFollows.loadFollows().mapNotNull { it.userLogin?.lowercase() }.toSet()
        cacheMutex.withLock {
            val pages = readCache().filterKeys { it in follows }
            runCatching { cacheFile.writeText(json.encodeToString(pages)) }
        }
    }

    private suspend fun loadPrioritizedFollows(): List<LocalFollowChannel> = withContext(Dispatchers.IO) {
        val follows = localFollows.loadFollows()
        val latestByLogin = cacheMutex.withLock {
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
        val cached = if (cursor == null) cacheMutex.withLock { readCache()[login] } else null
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
        if (cursor == null) cacheMutex.withLock {
            readCache()[login] = CachedPage(page.videos, page.nextCursor, System.currentTimeMillis())
        }
        FollowedVideosDataSource.ChannelPage(page)
    }

    companion object {
        private const val INITIAL_CHANNEL_VIDEO_LIMIT = 20
        private const val APPEND_CHANNEL_VIDEO_LIMIT = 30
        private const val CHANNEL_REQUEST_TIMEOUT_MS = 8_000L
        private const val PROGRESS_EMIT_BATCH_SIZE = 16
        private const val PROGRESS_EMIT_MIN_CHANNELS = 20
    }
}
