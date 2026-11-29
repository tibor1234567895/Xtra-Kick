package com.xtrakick.app.repository

import android.app.Application
import androidx.paging.PagingSource
import androidx.room.Room
import android.os.Looper
import androidx.lifecycle.ViewModelStore
import com.xtrakick.app.db.AppDatabase
import com.xtrakick.app.model.VideoPosition
import com.xtrakick.app.model.ui.LocalFollowChannel
import com.xtrakick.app.ui.following.videos.FollowedVideosViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class FollowedVideosRepositoryTest {
    private val context = RuntimeEnvironment.getApplication()
    private val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
    private val follows = LocalFollowChannelRepository(database.localFollowsChannel(), database)
    private val executor = Executors.newSingleThreadExecutor()
    private val json = Json { ignoreUnknownKeys = true }
    private val calls = AtomicInteger()
    private var fail = false
    private var linkedVideoBody: String? = null
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val login = chain.request().url.pathSegments.let { it[it.indexOf("channels") + 1] }
        if (chain.request().url.encodedPath.startsWith("/api/v2/channels/") && chain.request().url.encodedPath.endsWith("/videos")) calls.incrementAndGet()
        if (fail) throw IOException("offline")
        val body = linkedVideoBody ?: """[{"id":"$login-vod","source":"https://stream.kick.com/$login/master.m3u8",
            "start_time":"2026-11-29 12:00:00","duration":120000,
            "thumbnail":{"src":"https://images.kick.com/video_thumbnails/$login/720.webp"}},
            {"id":"$login-live","is_live":true,"duration":0,
            "source":"https://stream.kick.com/$login/live/master.m3u8"}]"""
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
            .body(body.toResponseBody("application/json".toMediaType())).build()
    }.build()
    private val auth = AuthRepository(null, null, executor, client, json)
    private val kick = KickRepository(context, client, null, executor, json, auth, KickOfficialApiClient(context, client, json))
    private val cacheFile = File(context.cacheDir, "followed_videos.json").apply { delete() }
    private val repository = FollowedVideosRepository(context, kick, follows, json)
    private val player = PlayerRepository(context, null, null, executor, client, json, kick,
        database.recentEmotes(), database.videoPositions())

    @After fun close() {
        database.close()
        executor.shutdownNow()
        cacheFile.delete()
    }

    @Test fun diskCacheSurvivesRepositoryRecreationAndIsFilteredToCurrentFollows() = runBlocking {
        follows.saveFollow(LocalFollowChannel(userLogin = "a"))
        follows.saveFollow(LocalFollowChannel(userLogin = "b"))
        val result = repository.pagingSource(false, {}, "failed").load(PagingSource.LoadParams.Refresh(null, 30, false))
            as PagingSource.LoadResult.Page
        assertEquals(2, result.data.size)
        assertEquals(2, calls.get())
        assertTrue(cacheFile.exists())
        assertTrue(cacheFile.readText().contains("b-live"))
        follows.deleteAllFollows()
        follows.saveFollow(LocalFollowChannel(userLogin = "b"))
        val reloaded = FollowedVideosRepository(context, kick, follows, json).cachedVideos()
        assertEquals(listOf("b-vod"), reloaded.map { it.id })
    }

    @Test fun explicitRefreshBypassesBothCachesAndFailedRefreshKeepsCachedVideos() = runBlocking {
        follows.saveFollow(LocalFollowChannel(userLogin = "a"))
        repository.pagingSource(false, {}, "failed").load(PagingSource.LoadParams.Refresh(null, 30, false))
        assertEquals(1, calls.get())
        repository.pagingSource(true, {}, "failed").load(PagingSource.LoadParams.Refresh(null, 30, false))
        assertEquals(2, calls.get())
        fail = true
        var partial = false
        val result = repository.pagingSource(true, { partial = it }, "failed")
            .load(PagingSource.LoadParams.Refresh(null, 30, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf("a-vod"), result.data.map { it.id })
        assertTrue(partial)
        assertTrue(calls.get() > 2)
    }

    @Test fun visibleFeedRefreshesAfterDelayedAccountImportAndLogoutKeepsLocalFollows() = runBlocking {
        val viewModel = FollowedVideosViewModel(context, repository, follows, player,
            BookmarksRepository(database.bookmarks(), database.videos()))
        val store = ViewModelStore().apply { put("videos", viewModel) }
        var emissions = 0
        val collector = launch(Dispatchers.Unconfined) { viewModel.videos.collect { emissions++ } }
        suspend fun awaitEmissionAfter(previous: Int) = withTimeout(5000) {
            while (emissions <= previous) {
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100))
                delay(10)
            }
        }
        try {
            awaitEmissionAfter(0)
            var previous = emissions
            follows.upsertLocalFollows(listOf(
                LocalFollowChannel(userLogin = "account", sourceMask = 2),
                LocalFollowChannel(userLogin = "local", sourceMask = 1),
            ))
            awaitEmissionAfter(previous)
            previous = emissions
            follows.clearKickFollows()
            awaitEmissionAfter(previous)
            assertEquals(listOf("local"), follows.loadFollows().map { it.userLogin })
        } finally {
            collector.cancel()
            store.clear()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun legacyNumericHistoryIsFoundWhenOpeningTheSameBroadcastThroughItsUuidLink() = runBlocking {
        val uuid = "ab50658c-3257-4bbc-a1a0-fa82a30c3f70"
        linkedVideoBody = """{
            "id":136551024,"uuid":"$uuid","live_stream_id":140853209,
            "livestream":{"id":140853209},
            "source":"https://stream.kick.com/vod/master.m3u8","duration":35443000
        }"""
        val video = kick.getVideoById(uuid)!!
        assertEquals("140853209", video.id)
        assertEquals("136551024", video.videoRecordId)
        for (oldId in listOf("140853209", "136551024")) {
            player.deleteVideoPositions()
            player.saveVideoPosition(VideoPosition(oldId, 579000, updatedAt = 0))
            assertEquals(579000L, player.getVideoPosition(video.id!!, video.uuid, video.videoRecordId)?.position)
            player.saveVideoPosition(VideoPosition(video.id, 600000, video.uuid), listOfNotNull(video.videoRecordId))
            assertEquals(600000L, player.getVideoPosition("140853209")?.position)
            assertEquals(600000L, player.getVideoPosition("136551024")?.position)
        }
    }
}
