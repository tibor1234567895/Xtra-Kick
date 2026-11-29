package com.xtrakick.app.repository

import android.content.Context
import com.xtrakick.app.model.ui.LocalFollowChannel
import com.xtrakick.app.model.ui.Video
import com.xtrakick.app.repository.datasource.FollowedVideosDataSource
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
        cacheMutex.withLock {
            readCache().filterKeys { it in follows }.values.flatMap { it.videos }
                .filterNot { it.isLive }
                .distinctBy { it.uuid ?: it.id }.sortedWith(FollowedVideosDataSource.NEWEST_FIRST)
        }
    }

    fun pagingSource(forceRefresh: Boolean, onPartialFailure: (Boolean) -> Unit, failureMessage: String): FollowedVideosDataSource {
        return FollowedVideosDataSource(
            loadFollows = { localFollows.loadFollows() },
            loadPage = { follow, cursor -> loadPage(follow, cursor, forceRefresh, failureMessage) },
            onPartialFailure = onPartialFailure,
            onInitialLoaded = {
                withContext(Dispatchers.IO) {
                    cacheMutex.withLock {
                        val follows = localFollows.loadFollows().mapNotNull { it.userLogin?.lowercase() }.toSet()
                        val pages = readCache().filterKeys { it in follows }
                        runCatching { cacheFile.writeText(json.encodeToString(pages)) }
                    }
                }
            },
            failureMessage = failureMessage,
        )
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
        val page = try {
            withTimeoutOrNull(15_000L) {
                kickRepository.getChannelVideosPage(channelSlug = login, limit = 100, cursor = cursor, forceRefresh = forceRefresh)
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
}
