package com.xtrakick.app.repository

import androidx.paging.PagingConfig
import androidx.paging.PagingSource
import androidx.paging.PagingState
import com.xtrakick.app.model.ui.Clip
import com.xtrakick.app.model.ui.Game
import com.xtrakick.app.model.ui.User
import com.xtrakick.app.repository.datasource.ChannelClipsDataSource
import com.xtrakick.app.repository.datasource.ChannelSuggestedDataSource
import com.xtrakick.app.repository.datasource.ChannelVideosDataSource
import com.xtrakick.app.repository.datasource.GameClipsDataSource
import com.xtrakick.app.repository.datasource.GamesDataSource
import com.xtrakick.app.repository.datasource.PageDeduplicator
import com.xtrakick.app.repository.datasource.SearchChannelsDataSource
import com.xtrakick.app.repository.datasource.SearchGamesDataSource
import com.xtrakick.app.repository.datasource.SearchStreamsDataSource
import com.xtrakick.app.repository.datasource.loadSortedClipPage
import com.xtrakick.app.util.AppConstants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.Executors

@Config(application = android.app.Application::class)
@RunWith(RobolectricTestRunner::class)
class MediaPagingSourceTest {
    private val executor = Executors.newSingleThreadExecutor()
    private var status = 200
    private var repeatCursor = false
    private var overlapClipPages = false
    private var skippedCursorCycle = false
    private var endlessDuplicateClipPages = false
    private var overlapVideoPages = false
    private var emptyVideoPages = false
    private var videoRequestCount = 0
    private var directoryPages = emptyList<IntRange>()
    private var typesenseSearchMode = false
    private var eventCycleMode = false
    private var typesenseCategoryCalls = 0
    private var omitDates = false
    private var lastSortQuery: String? = null
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val url = chain.request().url
        if (url.encodedPath.endsWith("/clips")) {
            lastSortQuery = url.queryParameter("sort")
        }
        val cursor = url.queryParameter("cursor")
        if (endlessDuplicateClipPages && url.encodedPath.endsWith("/clips")) {
            val next = when (cursor) {
                null -> "d1"
                else -> "d${cursor.removePrefix("d").toInt() + 1}"
            }
            return@addInterceptor Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(status)
                .message("fixture")
                .body("""{"clips":[{"id":"a","title":"a","views":100,"created_at":"2026-11-02 10:00:00"}],"nextCursor":"$next"}"""
                    .toResponseBody("application/json".toMediaType()))
                .build()
        }
        if (skippedCursorCycle && url.encodedPath.endsWith("/clips")) {
            val (ids, next) = when (cursor) {
                null -> listOf("a" to 500) to "c1"
                "c1" -> listOf("a" to 500) to "c2"
                "c2" -> listOf("a" to 500, "b" to 400) to "c3"
                else -> listOf("c" to 300) to "c2"
            }
            val clipsJson = ids.joinToString(",") { (clipId, views) ->
                """{"id":"$clipId","title":"$clipId","views":$views,"created_at":"2026-11-02 10:00:00"}"""
            }
            return@addInterceptor Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(status)
                .message("fixture")
                .body("""{"clips":[$clipsJson],"nextCursor":"$next"}""".toResponseBody("application/json".toMediaType()))
                .build()
        }
        if (overlapClipPages && url.encodedPath.endsWith("/clips")) {
            val (ids, next) = when (cursor) {
                null -> listOf("a" to 587, "b" to 186) to "c1"
                "c1" -> listOf("a" to 587, "b" to 186) to "c2"
                "c2" -> listOf("a" to 587, "b" to 186, "c" to 139) to "c3"
                else -> listOf("a" to 587, "b" to 186, "d" to 112) to null
            }
            val clipsJson = ids.joinToString(",") { (clipId, views) ->
                """{"id":"$clipId","title":"$clipId","views":$views,"created_at":"2026-11-02 10:00:00"}"""
            }
            val nextJson = next?.let { "\"$it\"" } ?: "null"
            return@addInterceptor Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(status)
                .message("fixture")
                .body("""{"clips":[$clipsJson],"nextCursor":$nextJson}""".toResponseBody("application/json".toMediaType()))
                .build()
        }
        if (emptyVideoPages && url.encodedPath.endsWith("/videos")) {
            videoRequestCount++
            return@addInterceptor Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(status)
                .message("fixture")
                .body("""{"videos":[],"next_cursor":"v_next_$videoRequestCount"}""".toResponseBody("application/json".toMediaType()))
                .build()
        }
        if (overlapVideoPages && url.encodedPath.endsWith("/videos")) {
            val (ids, next) = when (cursor) {
                null -> listOf("v1", "v2") to "vc1"
                else -> listOf("v2", "v3") to null
            }
            val videosJson = ids.joinToString(",") { videoId ->
                """{"id":"$videoId","title":"$videoId","created_at":"2026-11-02 10:00:00"}"""
            }
            val nextJson = next?.let { "\"$it\"" } ?: "null"
            return@addInterceptor Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(status)
                .message("fixture")
                .body("""{"videos":[$videosJson],"next_cursor":$nextJson}""".toResponseBody("application/json".toMediaType()))
                .build()
        }
        val categories = url.encodedPath.contains("subcategories")
        if (directoryPages.isNotEmpty() && (categories || url.encodedPath.contains("livestreams"))) {
            val page = url.queryParameter("page")?.toIntOrNull() ?: 1
            val items = directoryPages[page - 1].joinToString(",") { id ->
                if (categories) {
                    """{"id":$id,"name":"game$id","slug":"game$id","viewers":100}"""
                } else {
                    val cid = 10 * id
                    """{"id":$cid,"channel_id":$cid,"session_title":"kick $cid","tags":["kick"],"channel":{"id":$cid,"slug":"channel$cid"}}"""
                }
            }
            val next = if (page < directoryPages.size) "\"https://kick.com/?page=${page + 1}\"" else "null"
            return@addInterceptor Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(status)
                .message("fixture")
                .body("""{"data":[$items],"next_page_url":$next}""".toResponseBody("application/json".toMediaType()))
                .build()
        }
        if (typesenseSearchMode && url.host.contains("search.kick.com")) {
            val reqBuffer = okio.Buffer()
            chain.request().body?.writeTo(reqBuffer)
            val reqBody = reqBuffer.readUtf8()
            val page2 = reqBody.contains("\"page\":2")
            val body = if (reqBody.contains("category_search")) {
                typesenseCategoryCalls++
                if (page2) {
                    """{"results":[{"found":25,"hits":[
                        {"document":{"id":"1","slug":"vrchat","name":"VRChat"}},
                        {"document":{"id":"1","name":"VRChat"}},
                        {"document":{"id":"3","slug":"dota","name":"Dota"}},
                        {"document":{"id":"3","slug":"dota-old","name":"Dota"}}
                    ]}]}"""
                } else {
                    """{"results":[{"found":25,"hits":[{"document":{"id":"1","slug":"vrchat","name":"VRChat"}}]}]}"""
                }
            } else {
                if (page2) {
                    """{"results":[{"found":25,"hits":[
                        {"document":{"id":"1","slug":"alpha","username":"Alpha"}},
                        {"document":{"id":"1","slug":"renamed","username":"Alpha"}},
                        {"document":{"id":"3","slug":"gamma","username":"Gamma"}},
                        {"document":{"id":"3","username":"Gamma"}}
                    ]}]}"""
                } else {
                    """{"results":[{"found":25,"hits":[{"document":{"id":"1","slug":"alpha","username":"Alpha"}}]}]}"""
                }
            }
            return@addInterceptor Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(status)
                .message("fixture")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }
        if (typesenseSearchMode && url.encodedPath.endsWith("/search")) {
            val body = """{
                "channels":[{"id":1,"slug":"alpha"},{"id":3},{"id":1,"slug":"old-alpha"},
                    {"id":2,"slug":"beta"},{"id":2,"slug":"beta"},{"id":4,"slug":"BETA"}],
                "categories":[{"id":1,"slug":"vrchat"},{"id":3,"slug":"old-dota"},{"id":1},
                    {"id":2,"slug":"valorant"},{"id":2,"slug":"valorant"},{"id":4,"slug":"VALORANT"}]
            }"""
            return@addInterceptor Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(status)
                .message("fixture")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }
        if (eventCycleMode && url.encodedPath.contains("/events/browse")) {
            val body = """{"data":{"events":[{"id":"ev1","title":"Kick Event","slug":"kick-event","phase":"live"}]}}"""
            return@addInterceptor Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(status)
                .message("fixture")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }
        if (eventCycleMode && url.encodedPath.contains("/events/ev1/streams")) {
            val (cid, next) = when (cursor) {
                null -> 10 to "ec1"
                "ec1" -> 20 to "ec2"
                else -> 10 to "ec1"
            }
            val body = """{"data":{"streams":[{"channel":{"id":$cid,"slug":"ch$cid"},"user":{"username":"ch$cid"},"livestream":{"id":"$cid","title":"ev","view_count":50}}],"next_cursor":"$next"}}"""
            return@addInterceptor Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(status)
                .message("fixture")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }
        val id = when (cursor) { null -> "first"; "second" -> "second"; else -> "third" }
        val next = if (cursor == null || repeatCursor) "second" else "third"
        val field = if (chain.request().url.encodedPath.endsWith("/clips")) "clips" else "videos"
        val day = when (id) { "first" -> "02"; "second" -> "04"; else -> "03" }
        val duration = when (id) { "first" -> 20; "second" -> 40; else -> 100 }
        val date = if (omitDates) "" else ",\"created_at\":\"2026-11-$day 10:00:00\""
        val items = if (field == "videos") (0 until 30).joinToString(",") { """{"id":"$id-$it","title":"$id"$date}""" }
            else """{"id":"$id","title":"$id","duration":$duration$date}"""
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(status).message("fixture")
            .body("""{"$field":[$items],"next_cursor":"$next"}""".toResponseBody("application/json".toMediaType())).build()
    }.build()
    private val context = RuntimeEnvironment.getApplication()
    private val json = Json { ignoreUnknownKeys = true }
    private val repository = KickRepository(context, client, null, executor, json,
        AuthRepository(null, null, executor, client, json), KickOfficialApiClient(context, client, json))

    private fun clipSources(sort: String? = null): List<PagingSource<String, Clip>> = listOf(
        ChannelClipsDataSource("1", "channel", sort, null, null, null, null, repository),
        GameClipsDataSource("1", "game", "Game", sort, null, null, null, null, repository)
    )

    private fun videos() = ChannelVideosDataSource("1", "channel", "all", "all", "time", repository)

    @After fun close() {
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdownNow()
        executor.shutdownNow()
    }

    @Test fun reloadingAnAppendKeyReturnsTheSameClipPage() = runBlocking {
        for (source in clipSources()) {
            val first = source.load(PagingSource.LoadParams.Refresh(null, 20, false)) as PagingSource.LoadResult.Page
            val key = first.nextKey!!
            val second = source.load(PagingSource.LoadParams.Append(key, 20, false)) as PagingSource.LoadResult.Page
            val reloaded = source.load(PagingSource.LoadParams.Append(key, 20, false)) as PagingSource.LoadResult.Page
            assertEquals(listOf("second"), second.data.map { it.id })
            assertEquals(second.data.map { it.id }, reloaded.data.map { it.id })
            val refreshed = source.load(PagingSource.LoadParams.Refresh(null, 20, false)) as PagingSource.LoadResult.Page
            assertEquals(listOf("first"), refreshed.data.map { it.id })
        }
    }

    @Test fun reloadingAnAppendKeyReturnsTheSameVideoPage() = runBlocking {
        val source = videos()
        val first = source.load(PagingSource.LoadParams.Refresh(null, 30, false)) as PagingSource.LoadResult.Page
        val key = first.nextKey!!
        val second = source.load(PagingSource.LoadParams.Append(key, 30, false)) as PagingSource.LoadResult.Page
        val reloaded = source.load(PagingSource.LoadParams.Append(key, 30, false)) as PagingSource.LoadResult.Page
        assertEquals(second.data.map { it.id }, reloaded.data.map { it.id })
        val refreshed = source.load(PagingSource.LoadParams.Refresh(null, 30, false)) as PagingSource.LoadResult.Page
        assertEquals(first.data.map { it.id }, refreshed.data.map { it.id })
    }

    @Test fun repeatedCursorsEndClipAndVideoPagination() = runBlocking {
        repeatCursor = true
        for (source in clipSources()) {
            val first = source.load(PagingSource.LoadParams.Refresh(null, 20, false)) as PagingSource.LoadResult.Page
            val second = source.load(PagingSource.LoadParams.Append(first.nextKey!!, 20, false)) as PagingSource.LoadResult.Page
            assertNull("A repeated cursor must not cause an endless append loop", second.nextKey)
        }
        val source = videos()
        val first = source.load(PagingSource.LoadParams.Refresh(null, 30, false)) as PagingSource.LoadResult.Page
        val second = source.load(PagingSource.LoadParams.Append(first.nextKey!!, 30, false)) as PagingSource.LoadResult.Page
        assertNull(second.nextKey)
    }

    @Test fun transientMediaFailuresRemainRetryable() = runBlocking {
        status = 503
        for (source in clipSources()) {
            assertTrue(source.load(PagingSource.LoadParams.Refresh(null, 20, false)) is PagingSource.LoadResult.Error)
        }
        assertTrue(videos().load(PagingSource.LoadParams.Refresh(null, 30, false)) is PagingSource.LoadResult.Error)
    }

    @Test fun clipsWithoutDatesRemainVisibleWhenNoDateRangeIsApplied() = runBlocking {
        omitDates = true
        for (source in clipSources()) {
            val page = source.load(PagingSource.LoadParams.Refresh(null, 20, false)) as PagingSource.LoadResult.Page
            assertEquals(listOf("first"), page.data.map { it.id })
        }
    }

    @Test fun clipSortOptionMapsToKickApiSortParameter() = runBlocking {
        for (source in clipSources(sort = "time")) {
            source.load(PagingSource.LoadParams.Refresh(null, 20, false)) as PagingSource.LoadResult.Page
            assertEquals("date", lastSortQuery)
        }
        for (source in clipSources(sort = "views")) {
            source.load(PagingSource.LoadParams.Refresh(null, 20, false)) as PagingSource.LoadResult.Page
            assertEquals("view", lastSortQuery)
        }
    }

    @Test fun recentClipSortingOrdersResultsAcrossServerPages() = runBlocking {
        for ((sort, expected) in listOf(
            "time" to listOf("second", "third", "first"),
            "duration" to listOf("third", "second", "first"),
        )) {
            for (source in clipSources(sort)) {
                val page = source.load(PagingSource.LoadParams.Refresh(null, 20, false)) as PagingSource.LoadResult.Page
                assertEquals(expected, page.data.map { it.id })
                assertEquals("date", lastSortQuery)
                assertNull(page.nextKey)
            }
        }
    }

    @Test fun overlappingClipPagesAreDeduplicatedAcrossAppends() = runBlocking {
        overlapClipPages = true
        for (source in clipSources(sort = "views")) {
            val first = source.load(PagingSource.LoadParams.Refresh(null, 20, false)) as PagingSource.LoadResult.Page
            assertEquals(listOf("a", "b"), first.data.map { it.id })
            assertEquals("c1", first.nextKey)

            // Cursor c1 returns only duplicates [a, b], so paging advances to c2 and emits [c]
            val second = source.load(PagingSource.LoadParams.Append("c1", 20, false)) as PagingSource.LoadResult.Page
            assertEquals(listOf("c"), second.data.map { it.id })
            assertEquals("c3", second.nextKey)

            val reloaded = source.load(PagingSource.LoadParams.Append("c1", 20, false)) as PagingSource.LoadResult.Page
            assertEquals(second.data.map { it.id }, reloaded.data.map { it.id })

            val third = source.load(PagingSource.LoadParams.Append("c3", 20, false)) as PagingSource.LoadResult.Page
            assertEquals(listOf("d"), third.data.map { it.id })
            assertNull(third.nextKey)
        }
    }

    @Test fun overlappingVideoPagesAreDeduplicatedAcrossAppends() = runBlocking {
        overlapVideoPages = true
        val source = videos()
        val first = source.load(PagingSource.LoadParams.Refresh(null, 2, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf("v1", "v2"), first.data.map { it.id })
        assertEquals("vc1", first.nextKey)

        val second = source.load(PagingSource.LoadParams.Append("vc1", 2, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf("v3"), second.data.map { it.id })
        assertNull(second.nextKey)

        val reloaded = source.load(PagingSource.LoadParams.Append("vc1", 2, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf("v3"), reloaded.data.map { it.id })

        overlapVideoPages = false
        emptyVideoPages = true
        videoRequestCount = 0
        val emptyPage = ChannelVideosDataSource("2", "empty_channel", "all", "all", "time", repository)
            .load(PagingSource.LoadParams.Refresh(null, 20, false)) as PagingSource.LoadResult.Page
        assertTrue(emptyPage.data.isEmpty())
        assertNull(emptyPage.nextKey)
        assertEquals("Empty video page must stop pagination after 1 request", 1, videoRequestCount)
    }

    @Test fun overlappingGameDirectoryPagesAreDeduplicatedAcrossAppends() = runBlocking {
        directoryPages = listOf(1..2, 2..3)
        val source = GamesDataSource(null, repository, listOf(AppConstants.KICK))
        val first = source.load(PagingSource.LoadParams.Refresh(null, 2, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf("1", "2"), first.data.map { it.gameId })
        assertEquals(2, first.nextKey)

        val second = source.load(PagingSource.LoadParams.Append(2, 2, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf("3"), second.data.map { it.gameId })
        assertNull(second.nextKey)

        val reloaded = source.load(PagingSource.LoadParams.Append(2, 2, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf("3"), reloaded.data.map { it.gameId })
    }

    @Test fun searchRefreshKeyDoesNotComputeSentinelPage9999() {
        val config = PagingConfig(pageSize = 20)
        val channelsState = PagingState(
            pages = listOf(PagingSource.LoadResult.Page(listOf(User(channelId = "1")), prevKey = null, nextKey = 10000)),
            anchorPosition = 0,
            config = config,
            leadingPlaceholderCount = 0,
        )
        assertNull(SearchChannelsDataSource("kick", repository, false).getRefreshKey(channelsState))

        val gamesState = PagingState(
            pages = listOf(PagingSource.LoadResult.Page(listOf(Game(gameId = "1")), prevKey = null, nextKey = 10000)),
            anchorPosition = 0,
            config = config,
            leadingPlaceholderCount = 0,
        )
        assertNull(SearchGamesDataSource("kick", repository, false).getRefreshKey(gamesState))
    }

    @Test fun getCategoryClipsFillsUniqueClipsAcrossOverlappingPages() = runBlocking {
        overlapClipPages = true
        val clips = repository.getCategoryClips("vrchat", limit = 4)
        assertEquals(listOf("a", "b", "c", "d"), clips.map { it.id })
        val channelClips = repository.getChannelClips("channel", limit = 4)
        assertEquals(listOf("a", "b", "c", "d"), channelClips.map { it.id })
    }

    @Test fun skippedIntermediateClipCursorCycleTerminatesAndEmptyPageCapStops() = runBlocking {
        skippedCursorCycle = true
        for (source in clipSources(sort = "views")) {
            val p1 = source.load(PagingSource.LoadParams.Refresh(null, 20, false)) as PagingSource.LoadResult.Page
            assertEquals(listOf("a"), p1.data.map { it.id })
            val p2 = source.load(PagingSource.LoadParams.Append(p1.nextKey!!, 20, false)) as PagingSource.LoadResult.Page
            assertEquals(listOf("b"), p2.data.map { it.id })
            assertEquals("c3", p2.nextKey)
            val p3 = source.load(PagingSource.LoadParams.Append("c3", 20, false)) as PagingSource.LoadResult.Page
            assertEquals(listOf("c"), p3.data.map { it.id })
            assertNull("Cycle back to skipped cursor c2 must terminate", p3.nextKey)
        }
        skippedCursorCycle = false
        endlessDuplicateClipPages = true
        for (source in clipSources(sort = "views")) {
            val p1 = source.load(PagingSource.LoadParams.Refresh(null, 20, false)) as PagingSource.LoadResult.Page
            val p2 = source.load(PagingSource.LoadParams.Append(p1.nextKey!!, 20, false)) as PagingSource.LoadResult.Page
            assertTrue(p2.data.isEmpty())
            assertNull("Hitting MAX_EMPTY_CLIP_PAGES with no new clips must terminate", p2.nextKey)
        }
    }

    @Test fun pageDeduplicatorIgnoresStaleAppendWriteAfterRefresh() {
        val dedup = PageDeduplicator<String>()
        val init = dedup.snapshot(PagingSource.LoadParams.Refresh(null, 20, false))
        dedup.record(init.generation, null, setOf("a"))

        val staleAppend = dedup.snapshot(PagingSource.LoadParams.Append("c1", 20, false))
        val refresh = dedup.snapshot(PagingSource.LoadParams.Refresh(null, 20, false))
        // Stale append finishes after refresh started — must be ignored
        dedup.record(staleAppend.generation, "c1", setOf("b"))
        dedup.record(refresh.generation, null, setOf("a"))

        val nextAppend = dedup.snapshot(PagingSource.LoadParams.Append("c1", 20, false))
        assertEquals(setOf("a"), nextAppend.priorIds)
    }

    @Test fun searchDataSourcesDeduplicateTypesenseWebsiteAndLegacyPages() = runBlocking {
        typesenseSearchMode = true
        val channels = SearchChannelsDataSource("kick", repository, useLegacyKickSearch = false)
        val ch1 = channels.load(PagingSource.LoadParams.Refresh(null, 20, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf("alpha"), ch1.data.map { it.channelLogin })
        assertEquals(2, ch1.nextKey)
        val ch2 = channels.load(PagingSource.LoadParams.Append(2, 20, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf("gamma"), ch2.data.map { it.channelLogin })
        val retry = channels.load(PagingSource.LoadParams.Append(2, 20, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf("3"), retry.data.map { it.channelId })
        val chWeb = channels.load(PagingSource.LoadParams.Append(ch2.nextKey!!, 20, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf("beta"), chWeb.data.map { it.channelLogin })
        val refresh = channels.load(PagingSource.LoadParams.Refresh(null, 20, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf("1"), refresh.data.map { it.channelId })

        val games = SearchGamesDataSource("val", repository, useLegacyKickSearch = false)
        val g1 = games.load(PagingSource.LoadParams.Refresh(null, 20, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf("vrchat"), g1.data.map { it.gameSlug })
        assertEquals(2, g1.nextKey)
        val g2 = games.load(PagingSource.LoadParams.Append(2, 20, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf("dota"), g2.data.map { it.gameSlug })
        val gWeb = games.load(PagingSource.LoadParams.Append(g2.nextKey!!, 20, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf("valorant"), gWeb.data.map { it.gameSlug })
        assertEquals("Website fallback must not re-fetch Typesense", 2, typesenseCategoryCalls)

        typesenseSearchMode = false
        directoryPages = listOf(1..2, 2..3)
        val legacyChannels = SearchChannelsDataSource("kick", repository, useLegacyKickSearch = true)
        val lc1 = legacyChannels.load(PagingSource.LoadParams.Refresh(null, 2, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf("10", "20"), lc1.data.map { it.channelId })
        val lc2 = legacyChannels.load(PagingSource.LoadParams.Append(lc1.nextKey!!, 2, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf("30"), lc2.data.map { it.channelId })
        val lc2Reload = legacyChannels.load(PagingSource.LoadParams.Append(lc1.nextKey!!, 2, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf("30"), lc2Reload.data.map { it.channelId })

        val legacyStreams = SearchStreamsDataSource("kick", repository, useLegacyKickSearch = true)
        val ls1 = legacyStreams.load(PagingSource.LoadParams.Refresh(null, 2, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf("10", "20"), ls1.data.map { it.channelId })
        val ls2 = legacyStreams.load(PagingSource.LoadParams.Append(ls1.nextKey!!, 2, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf("30"), ls2.data.map { it.channelId })

        val legacyGames = SearchGamesDataSource("a", repository, useLegacyKickSearch = true)
        val lg1 = legacyGames.load(PagingSource.LoadParams.Refresh(null, 2, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf("1", "2"), lg1.data.map { it.gameId })
        val lg2 = legacyGames.load(PagingSource.LoadParams.Append(lg1.nextKey!!, 2, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf("3"), lg2.data.map { it.gameId })

        val legacyState = PagingState(
            pages = listOf(PagingSource.LoadResult.Page(listOf(User(channelId = "1")), prevKey = null, nextKey = 6)),
            anchorPosition = 0,
            config = PagingConfig(pageSize = 20),
            leadingPlaceholderCount = 0,
        )
        assertNull(legacyChannels.getRefreshKey(legacyState))
    }

    @Test fun legacySearchKeepsEveryMatchWhenAnOverlapRequiresAnotherPage() = runBlocking {
        directoryPages = listOf(1..15, 15..29, 30..44)
        val channels = SearchChannelsDataSource("kick", repository, useLegacyKickSearch = true)
        val ch1 = channels.load(PagingSource.LoadParams.Refresh(null, 15, false)) as PagingSource.LoadResult.Page
        val ch2 = channels.load(PagingSource.LoadParams.Append(ch1.nextKey!!, 15, false)) as PagingSource.LoadResult.Page
        assertEquals((1..44).map { (10 * it).toString() }, (ch1.data + ch2.data).map { it.channelId })
        assertNull(ch2.nextKey)

        directoryPages = listOf(1..30, 30..59, 60..89)
        val games = SearchGamesDataSource("game", repository, useLegacyKickSearch = true)
        val g1 = games.load(PagingSource.LoadParams.Refresh(null, 30, false)) as PagingSource.LoadResult.Page
        val g2 = games.load(PagingSource.LoadParams.Append(g1.nextKey!!, 30, false)) as PagingSource.LoadResult.Page
        assertEquals((1..89).map { it.toString() }, (g1.data + g2.data).map { it.gameId })
        assertNull(g2.nextKey)
    }

    @Test fun legacyChannelSearchDoesNotSwitchProvidersOnDuplicateOnlyAppend() = runBlocking {
        typesenseSearchMode = true
        directoryPages = listOf(1..15, 1..1)
        val source = SearchChannelsDataSource("kick", repository, useLegacyKickSearch = true)
        val first = source.load(PagingSource.LoadParams.Refresh(null, 15, false)) as PagingSource.LoadResult.Page
        val last = source.load(PagingSource.LoadParams.Append(first.nextKey!!, 15, false)) as PagingSource.LoadResult.Page
        assertTrue(last.data.isEmpty())
        assertNull(last.nextKey)
    }

    @Test fun initialChannelFallbackKeepsUsingTypesenseUntilRefresh() = runBlocking {
        typesenseSearchMode = true
        directoryPages = listOf(IntRange.EMPTY)
        val source = SearchChannelsDataSource("kick", repository, useLegacyKickSearch = true)
        val first = source.load(PagingSource.LoadParams.Refresh(null, 15, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf("alpha"), first.data.map { it.channelLogin })
        directoryPages = listOf(1..1, 2..2)
        val second = source.load(PagingSource.LoadParams.Append(first.nextKey!!, 15, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf("gamma"), second.data.map { it.channelLogin })
        val refreshed = source.load(PagingSource.LoadParams.Refresh(null, 15, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf("10", "20"), refreshed.data.map { it.channelId })
    }

    @Test fun dateFilteredClipPagesKeepTheCursorUntilAMatchIsFound() = runBlocking {
        val deduplicator = PageDeduplicator<String>()
        suspend fun load(params: PagingSource.LoadParams<String>) =
            loadSortedClipPage(params, "views", "2026-11-01T00:00:00Z", null, deduplicator) { cursor, _, _ ->
                val page = cursor?.toInt() ?: 1
                val date = if (page < 6) "2026-10-30" else "2026-11-02"
                val clip = Clip(id = page.toString(), uploadDate = "${date}T00:00:00Z")
                KickRepository.KickClipPage(listOf(clip), if (page < 6) (page + 1).toString() else null)
            }
        val first = load(PagingSource.LoadParams.Refresh(null, 20, false))
        assertTrue(first.data.isEmpty())
        assertEquals("6", first.nextKey)
        val second = load(PagingSource.LoadParams.Append(first.nextKey!!, 20, false))
        assertEquals(listOf("6"), second.data.map { it.id })
        assertNull(second.nextKey)
    }

    @Test fun searchStreamsEventPaginationBreaksTwoStepCursorCycles() = runBlocking {
        eventCycleMode = true
        val source = SearchStreamsDataSource("kick", repository, useLegacyKickSearch = false)
        val p1 = source.load(PagingSource.LoadParams.Refresh(null, 20, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf("10"), p1.data.map { it.channelId })
        assertEquals("0:ec1", p1.nextKey)
        val p2 = source.load(PagingSource.LoadParams.Append("0:ec1", 20, false)) as PagingSource.LoadResult.Page
        assertEquals(listOf("20"), p2.data.map { it.channelId })
        assertEquals("0:ec2", p2.nextKey)
        val p3 = source.load(PagingSource.LoadParams.Append("0:ec2", 20, false)) as PagingSource.LoadResult.Page
        assertTrue(p3.data.isEmpty())
        assertNull("Two-step event cursor cycle must terminate", p3.nextKey)
    }

    @Test fun cancellationExceptionPropagatesFromGamesAndSuggestedSources() = runBlocking {
        val cancellingClient = OkHttpClient.Builder().addInterceptor {
            throw CancellationException("cancelled")
        }.build()
        val cancellingRepo = KickRepository(context, cancellingClient, null, executor, json,
            AuthRepository(null, null, executor, cancellingClient, json),
            KickOfficialApiClient(context, cancellingClient, json))
        try {
            var gamesCaught = false
            try {
                GamesDataSource(null, cancellingRepo, listOf(AppConstants.KICK))
                    .load(PagingSource.LoadParams.Refresh(null, 20, false))
            } catch (_: CancellationException) {
                gamesCaught = true
            }
            assertTrue("GamesDataSource must rethrow CancellationException", gamesCaught)
            var suggestedCaught = false
            try {
                ChannelSuggestedDataSource("channel", emptyMap(), cancellingRepo, false, null)
                    .load(PagingSource.LoadParams.Refresh(null, 20, false))
            } catch (_: CancellationException) {
                suggestedCaught = true
            }
            assertTrue("ChannelSuggestedDataSource must rethrow CancellationException", suggestedCaught)
            var searchChannelsCaught = false
            try {
                SearchChannelsDataSource("kick", cancellingRepo, useLegacyKickSearch = false)
                    .load(PagingSource.LoadParams.Append(10000, 20, false))
            } catch (_: CancellationException) {
                searchChannelsCaught = true
            }
            assertTrue("SearchChannelsDataSource website search must rethrow CancellationException", searchChannelsCaught)
            var searchGamesCaught = false
            try {
                SearchGamesDataSource("kick", cancellingRepo, useLegacyKickSearch = false)
                    .load(PagingSource.LoadParams.Append(10000, 20, false))
            } catch (_: CancellationException) {
                searchGamesCaught = true
            }
            assertTrue("SearchGamesDataSource website search must rethrow CancellationException", searchGamesCaught)
        } finally {
            cancellingClient.connectionPool.evictAll()
            cancellingClient.dispatcher.executorService.shutdownNow()
        }
    }
}
