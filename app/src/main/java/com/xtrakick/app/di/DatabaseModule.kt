package com.xtrakick.app.di

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.xtrakick.app.db.AppDatabase
import com.xtrakick.app.db.BookmarksDao
import com.xtrakick.app.db.LocalFollowsChannelDao
import com.xtrakick.app.db.LocalFollowsGameDao
import com.xtrakick.app.db.MutedChatUsersDao
import com.xtrakick.app.db.NotificationUsersDao
import com.xtrakick.app.db.RecentEmotesDao
import com.xtrakick.app.db.RecentSearchDao
import com.xtrakick.app.db.SavedFiltersDao
import com.xtrakick.app.db.ShownNotificationsDao
import com.xtrakick.app.db.SortChannelDao
import com.xtrakick.app.db.SortGameDao
import com.xtrakick.app.db.SubVodUrlDao
import com.xtrakick.app.db.VideoPositionsDao
import com.xtrakick.app.db.VideosDao
import com.xtrakick.app.db.VodBookmarkIgnoredUsersDao
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
class DatabaseModule {

    // No repository @Provides here. All 12 repositories already declare
    // `@Singleton class X @Inject constructor(...)`, and Dagger silently prefers a module
    // binding over the constructor — so the module was the live definition, the @Inject
    // constructors were dead, and the two could drift apart without a compile error.
    //
    // The DAO providers below are deliberately not @Singleton: AppDatabase is already a
    // singleton and Room caches each DAO inside the generated implementation, so scoping
    // them only added a DoubleCheck wrapper per DAO.

    // Process-lifetime scope for work that must outlive the screen that started it,
    // e.g. deleting a download's segment files after the Downloads list is closed.
    @Singleton
    @Provides
    fun providesApplicationScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Provides
    fun providesVideosDao(database: AppDatabase): VideosDao = database.videos()

    @Provides
    fun providesRecentEmotesDao(database: AppDatabase): RecentEmotesDao = database.recentEmotes()

    @Provides
    fun providesVideoPositions(database: AppDatabase): VideoPositionsDao = database.videoPositions()

    @Provides
    fun providesLocalFollowsChannelDao(database: AppDatabase): LocalFollowsChannelDao = database.localFollowsChannel()

    @Provides
    fun providesLocalFollowsGameDao(database: AppDatabase): LocalFollowsGameDao = database.localFollowsGame()

    @Provides
    fun providesBookmarksDao(database: AppDatabase): BookmarksDao = database.bookmarks()

    @Provides
    fun providesVodBookmarkIgnoredUsersDao(database: AppDatabase): VodBookmarkIgnoredUsersDao = database.vodBookmarkIgnoredUsers()

    @Provides
    fun providesMutedChatUsersDao(database: AppDatabase): MutedChatUsersDao = database.mutedChatUsers()

    @Provides
    fun providesSortChannelDao(database: AppDatabase): SortChannelDao = database.sortChannelDao()

    @Provides
    fun providesSortGameDao(database: AppDatabase): SortGameDao = database.sortGameDao()

    @Provides
    fun providesShownNotificationsDao(database: AppDatabase): ShownNotificationsDao = database.shownNotificationsDao()

    @Provides
    fun providesNotificationUsersDao(database: AppDatabase): NotificationUsersDao = database.notificationsDao()

    @Provides
    fun providesSavedFiltersDao(database: AppDatabase): SavedFiltersDao = database.savedFiltersDao()

    @Provides
    fun providesRecentSearchDao(database: AppDatabase): RecentSearchDao = database.recentSearchDao()

    @Provides
    fun providesSubVodUrlDao(database: AppDatabase): SubVodUrlDao = database.subVodUrls()

    @Singleton
    @Provides
    fun providesAppDatabase(application: Application): AppDatabase = buildDatabase(application, "database")

    internal fun buildDatabase(application: Context, name: String): AppDatabase =
        Room.databaseBuilder(application, AppDatabase::class.java, name)
            .addMigrations(
                object : Migration(9, 10) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("DELETE FROM emotes")
                    }
                },
                object : Migration(10, 11) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("ALTER TABLE videos ADD COLUMN videoId TEXT DEFAULT null")
                    }
                },
                object : Migration(11, 12) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS local_follows_games (game_id TEXT NOT NULL, game_name TEXT, boxArt TEXT, PRIMARY KEY (game_id))")
                    }
                },
                object : Migration(12, 13) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS videos1 (url TEXT NOT NULL, source_url TEXT NOT NULL, source_start_position INTEGER, name TEXT, channel_id TEXT, channel_login TEXT, channel_name TEXT, channel_logo TEXT, thumbnail TEXT, gameId TEXT, gameName TEXT, duration INTEGER, upload_date INTEGER, download_date INTEGER NOT NULL, last_watch_position INTEGER, progress INTEGER NOT NULL, max_progress INTEGER NOT NULL, status INTEGER NOT NULL, type TEXT, videoId TEXT, id INTEGER NOT NULL, is_vod INTEGER NOT NULL, PRIMARY KEY (id))")
                        db.execSQL("INSERT INTO videos1 (url, source_url, source_start_position, name, channel_id, channel_login, channel_name, channel_logo, thumbnail, gameId, gameName, duration, upload_date, download_date, last_watch_position, progress, max_progress, status, type, videoId, id, is_vod) SELECT url, source_url, source_start_position, name, channel_id, channel_login, channel_name, channel_logo, thumbnail, gameId, gameName, duration, upload_date, download_date, last_watch_position, progress, max_progress, status, type, videoId, id, is_vod FROM videos")
                        db.execSQL("DROP TABLE videos")
                        db.execSQL("ALTER TABLE videos1 RENAME TO videos")
                    }
                },
                object : Migration(13, 14) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS videos1 (url TEXT NOT NULL, source_url TEXT, source_start_position INTEGER, name TEXT, channel_id TEXT, channel_login TEXT, channel_name TEXT, channel_logo TEXT, thumbnail TEXT, gameId TEXT, gameName TEXT, duration INTEGER, upload_date INTEGER, download_date INTEGER, last_watch_position INTEGER, progress INTEGER NOT NULL, max_progress INTEGER NOT NULL, status INTEGER, type TEXT, videoId TEXT, is_bookmark INTEGER, userType TEXT, id INTEGER NOT NULL, is_vod INTEGER NOT NULL, PRIMARY KEY (id))")
                        db.execSQL("INSERT INTO videos1 (url, source_url, source_start_position, name, channel_id, channel_login, channel_name, channel_logo, thumbnail, gameId, gameName, duration, upload_date, download_date, last_watch_position, progress, max_progress, status, type, videoId, id, is_vod) SELECT url, source_url, source_start_position, name, channel_id, channel_login, channel_name, channel_logo, thumbnail, gameId, gameName, duration, upload_date, download_date, last_watch_position, progress, max_progress, status, type, videoId, id, is_vod FROM videos")
                        db.execSQL("DROP TABLE videos")
                        db.execSQL("ALTER TABLE videos1 RENAME TO videos")
                        db.execSQL("CREATE TABLE IF NOT EXISTS vod_bookmark_ignored_users (user_id TEXT NOT NULL, PRIMARY KEY (user_id))")
                    }
                },
                object : Migration(14, 15) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS videos1 (url TEXT NOT NULL, source_url TEXT, source_start_position INTEGER, name TEXT, channel_id TEXT, channel_login TEXT, channel_name TEXT, channel_logo TEXT, thumbnail TEXT, gameId TEXT, gameName TEXT, duration INTEGER, upload_date INTEGER, download_date INTEGER, last_watch_position INTEGER, progress INTEGER NOT NULL, max_progress INTEGER NOT NULL, status INTEGER NOT NULL, type TEXT, videoId TEXT, id INTEGER NOT NULL, is_vod INTEGER NOT NULL, PRIMARY KEY (id))")
                        db.execSQL("INSERT OR IGNORE INTO videos1 (url, source_url, source_start_position, name, channel_id, channel_login, channel_name, channel_logo, thumbnail, gameId, gameName, duration, upload_date, download_date, last_watch_position, progress, max_progress, status, type, videoId, id, is_vod) SELECT url, source_url, source_start_position, name, channel_id, channel_login, channel_name, channel_logo, thumbnail, gameId, gameName, duration, upload_date, download_date, last_watch_position, progress, max_progress, status, type, videoId, id, is_vod FROM videos")
                        db.execSQL("DROP TABLE videos")
                        db.execSQL("ALTER TABLE videos1 RENAME TO videos")
                        db.execSQL("CREATE TABLE IF NOT EXISTS bookmarks (id TEXT NOT NULL, userId TEXT, userLogin TEXT, userName TEXT, userLogo TEXT, gameId TEXT, gameName TEXT, title TEXT, createdAt TEXT, thumbnail TEXT, type TEXT, duration TEXT, PRIMARY KEY (id))")
                    }
                },
                object : Migration(15, 16) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("ALTER TABLE bookmarks ADD COLUMN userType TEXT DEFAULT null")
                        db.execSQL("ALTER TABLE bookmarks ADD COLUMN userBroadcasterType TEXT DEFAULT null")
                    }
                },
                object : Migration(16, 17) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS sort_channel (id TEXT NOT NULL, saveSort INTEGER, videoSort TEXT, videoType TEXT, clipPeriod TEXT, PRIMARY KEY (id))")
                        db.execSQL("CREATE TABLE IF NOT EXISTS sort_game (id TEXT NOT NULL, saveSort INTEGER, videoSort TEXT, videoPeriod TEXT, videoType TEXT, videoLanguageIndex INTEGER, clipPeriod TEXT, clipLanguageIndex INTEGER, PRIMARY KEY (id))")
                    }
                },
                object : Migration(17, 18) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS recent_emotes1 (name TEXT NOT NULL, url1x TEXT, url2x TEXT, url3x TEXT, url4x TEXT, used_at INTEGER NOT NULL, PRIMARY KEY (name))")
                        db.execSQL("INSERT INTO recent_emotes1 (name, url1x, used_at) SELECT name, url, used_at FROM recent_emotes")
                        db.execSQL("DROP TABLE recent_emotes")
                        db.execSQL("ALTER TABLE recent_emotes1 RENAME TO recent_emotes")
                    }
                },
                object : Migration(18, 19) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS bookmarks1 (videoId TEXT, userId TEXT, userLogin TEXT, userName TEXT, userType TEXT, userBroadcasterType TEXT, userLogo TEXT, gameId TEXT, gameName TEXT, title TEXT, createdAt TEXT, thumbnail TEXT, type TEXT, duration TEXT, animatedPreviewURL TEXT, id INTEGER NOT NULL, PRIMARY KEY (id))")
                        db.execSQL("INSERT INTO bookmarks1 (videoId, userId, userLogin, userName, userType, userBroadcasterType, userLogo, gameId, gameName, title, createdAt, thumbnail, type, duration) SELECT id, userId, userLogin, userName, userType, userBroadcasterType, userLogo, gameId, gameName, title, createdAt, thumbnail, type, duration FROM bookmarks")
                        db.execSQL("DROP TABLE bookmarks")
                        db.execSQL("ALTER TABLE bookmarks1 RENAME TO bookmarks")
                        db.execSQL("CREATE TABLE IF NOT EXISTS local_follows1 (userId TEXT, userLogin TEXT, userName TEXT, channelLogo TEXT, id INTEGER NOT NULL, PRIMARY KEY (id))")
                        db.execSQL("INSERT INTO local_follows1 (userId, userLogin, userName, channelLogo) SELECT user_id, user_login, user_name, channelLogo FROM local_follows")
                        db.execSQL("DROP TABLE local_follows")
                        db.execSQL("ALTER TABLE local_follows1 RENAME TO local_follows")
                        db.execSQL("CREATE TABLE IF NOT EXISTS local_follows_games1 (gameId TEXT, gameName TEXT, boxArt TEXT, id INTEGER NOT NULL, PRIMARY KEY (id))")
                        db.execSQL("INSERT INTO local_follows_games1 (gameId, gameName, boxArt) SELECT game_id, game_name, boxArt FROM local_follows_games")
                        db.execSQL("DROP TABLE local_follows_games")
                        db.execSQL("ALTER TABLE local_follows_games1 RENAME TO local_follows_games")
                        db.execSQL("CREATE TABLE IF NOT EXISTS requests1 (offline_video_id INTEGER NOT NULL, url TEXT NOT NULL, path TEXT NOT NULL, video_id TEXT, video_type TEXT, segment_from INTEGER, segment_to INTEGER, PRIMARY KEY (offline_video_id), FOREIGN KEY('offline_video_id') REFERENCES videos('id') ON DELETE CASCADE)")
                        db.execSQL("INSERT INTO requests1 (offline_video_id, url, path, video_id, segment_from, segment_to) SELECT offline_video_id, url, path, video_id, segment_from, segment_to FROM requests")
                        db.execSQL("DROP TABLE requests")
                        db.execSQL("ALTER TABLE requests1 RENAME TO requests")
                    }
                },
                object : Migration(19, 20) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS recent_emotes1 (name TEXT NOT NULL, used_at INTEGER NOT NULL, PRIMARY KEY (name))")
                        db.execSQL("INSERT INTO recent_emotes1 (name, used_at) SELECT name, used_at FROM recent_emotes")
                        db.execSQL("DROP TABLE recent_emotes")
                        db.execSQL("ALTER TABLE recent_emotes1 RENAME TO recent_emotes")
                    }
                },
                object : Migration(20, 21) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS requests1 (offline_video_id INTEGER NOT NULL, url TEXT NOT NULL, path TEXT NOT NULL, PRIMARY KEY (offline_video_id), FOREIGN KEY('offline_video_id') REFERENCES videos('id') ON DELETE CASCADE)")
                        db.execSQL("INSERT INTO requests1 (offline_video_id, url, path) SELECT offline_video_id, url, path FROM requests")
                        db.execSQL("DROP TABLE requests")
                        db.execSQL("ALTER TABLE requests1 RENAME TO requests")
                    }
                },
                object : Migration(21, 22) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS videos1 (url TEXT NOT NULL, source_url TEXT, source_start_position INTEGER, name TEXT, channel_id TEXT, channel_login TEXT, channel_name TEXT, channel_logo TEXT, thumbnail TEXT, gameId TEXT, gameSlug TEXT, gameName TEXT, duration INTEGER, upload_date INTEGER, download_date INTEGER, last_watch_position INTEGER, progress INTEGER NOT NULL, max_progress INTEGER NOT NULL, status INTEGER NOT NULL, type TEXT, videoId TEXT, id INTEGER NOT NULL, is_vod INTEGER NOT NULL, PRIMARY KEY (id))")
                        db.execSQL("INSERT INTO videos1 (url, source_url, source_start_position, name, channel_id, channel_login, channel_name, channel_logo, thumbnail, gameId, gameName, duration, upload_date, download_date, last_watch_position, progress, max_progress, status, type, videoId, id, is_vod) SELECT url, source_url, source_start_position, name, channel_id, channel_login, channel_name, channel_logo, thumbnail, gameId, gameName, duration, upload_date, download_date, last_watch_position, progress, max_progress, status, type, videoId, id, is_vod FROM videos")
                        db.execSQL("DROP TABLE videos")
                        db.execSQL("ALTER TABLE videos1 RENAME TO videos")
                        db.execSQL("CREATE TABLE IF NOT EXISTS bookmarks1 (videoId TEXT, userId TEXT, userLogin TEXT, userName TEXT, userType TEXT, userBroadcasterType TEXT, userLogo TEXT, gameId TEXT, gameSlug TEXT, gameName TEXT, title TEXT, createdAt TEXT, thumbnail TEXT, type TEXT, duration TEXT, animatedPreviewURL TEXT, id INTEGER NOT NULL, PRIMARY KEY (id))")
                        db.execSQL("INSERT INTO bookmarks1 (videoId, userId, userLogin, userName, userType, userBroadcasterType, userLogo, gameId, gameName, title, createdAt, thumbnail, type, duration, animatedPreviewURL, id) SELECT videoId, userId, userLogin, userName, userType, userBroadcasterType, userLogo, gameId, gameName, title, createdAt, thumbnail, type, duration, animatedPreviewURL, id FROM bookmarks")
                        db.execSQL("DROP TABLE bookmarks")
                        db.execSQL("ALTER TABLE bookmarks1 RENAME TO bookmarks")
                        db.execSQL("CREATE TABLE IF NOT EXISTS local_follows_games1 (gameId TEXT, gameSlug TEXT, gameName TEXT, boxArt TEXT, id INTEGER NOT NULL, PRIMARY KEY (id))")
                        db.execSQL("INSERT INTO local_follows_games1 (gameId, gameName, boxArt, id) SELECT gameId, gameName, boxArt, id FROM local_follows_games")
                        db.execSQL("DROP TABLE local_follows_games")
                        db.execSQL("ALTER TABLE local_follows_games1 RENAME TO local_follows_games")
                    }
                },
                object : Migration(22, 23) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS videos1 (url TEXT NOT NULL, source_url TEXT, source_start_position INTEGER, name TEXT, channel_id TEXT, channel_login TEXT, channel_name TEXT, channel_logo TEXT, thumbnail TEXT, gameId TEXT, gameSlug TEXT, gameName TEXT, duration INTEGER, upload_date INTEGER, download_date INTEGER, last_watch_position INTEGER, progress INTEGER NOT NULL, max_progress INTEGER NOT NULL, downloadPath TEXT, fromTime INTEGER, toTime INTEGER, status INTEGER NOT NULL, type TEXT, videoId TEXT, quality TEXT, id INTEGER NOT NULL, is_vod INTEGER NOT NULL, PRIMARY KEY (id))")
                        db.execSQL("INSERT INTO videos1 (url, source_url, source_start_position, name, channel_id, channel_login, channel_name, channel_logo, thumbnail, gameId, gameSlug, gameName, duration, upload_date, download_date, last_watch_position, progress, max_progress, status, type, videoId, id, is_vod) SELECT url, source_url, source_start_position, name, channel_id, channel_login, channel_name, channel_logo, thumbnail, gameId, gameSlug, gameName, duration, upload_date, download_date, last_watch_position, progress, max_progress, status, type, videoId, id, is_vod FROM videos")
                        db.execSQL("DROP TABLE videos")
                        db.execSQL("ALTER TABLE videos1 RENAME TO videos")
                    }
                },
                object : Migration(23, 24) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS videos1 (url TEXT NOT NULL, source_url TEXT, source_start_position INTEGER, name TEXT, channel_id TEXT, channel_login TEXT, channel_name TEXT, channel_logo TEXT, thumbnail TEXT, gameId TEXT, gameSlug TEXT, gameName TEXT, duration INTEGER, upload_date INTEGER, download_date INTEGER, last_watch_position INTEGER, progress INTEGER NOT NULL, max_progress INTEGER NOT NULL, downloadPath TEXT, fromTime INTEGER, toTime INTEGER, status INTEGER NOT NULL, type TEXT, videoId TEXT, quality TEXT, downloadChat INTEGER, downloadChatEmotes INTEGER, chatProgress INTEGER, chatUrl TEXT, id INTEGER NOT NULL, is_vod INTEGER NOT NULL, PRIMARY KEY (id))")
                        db.execSQL("INSERT INTO videos1 (url, source_url, source_start_position, name, channel_id, channel_login, channel_name, channel_logo, thumbnail, gameId, gameSlug, gameName, duration, upload_date, download_date, last_watch_position, progress, max_progress, downloadPath, fromTime, toTime, status, type, videoId, quality, id, is_vod) SELECT url, source_url, source_start_position, name, channel_id, channel_login, channel_name, channel_logo, thumbnail, gameId, gameSlug, gameName, duration, upload_date, download_date, last_watch_position, progress, max_progress, downloadPath, fromTime, toTime, status, type, videoId, quality, id, is_vod FROM videos")
                        db.execSQL("DROP TABLE videos")
                        db.execSQL("ALTER TABLE videos1 RENAME TO videos")
                    }
                },
                object : Migration(24, 25) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("DROP TABLE requests")
                        db.execSQL("CREATE TABLE IF NOT EXISTS videos1 (url TEXT, source_url TEXT, source_start_position INTEGER, name TEXT, channel_id TEXT, channel_login TEXT, channel_name TEXT, channel_logo TEXT, thumbnail TEXT, gameId TEXT, gameSlug TEXT, gameName TEXT, duration INTEGER, upload_date INTEGER, download_date INTEGER, last_watch_position INTEGER, progress INTEGER NOT NULL, max_progress INTEGER NOT NULL, bytes INTEGER NOT NULL, downloadPath TEXT, fromTime INTEGER, toTime INTEGER, status INTEGER NOT NULL, type TEXT, videoId TEXT, clipId TEXT, quality TEXT, downloadChat INTEGER NOT NULL, downloadChatEmotes INTEGER NOT NULL, chatProgress INTEGER NOT NULL, maxChatProgress INTEGER NOT NULL, chatBytes INTEGER NOT NULL, chatOffsetSeconds INTEGER NOT NULL, chatUrl TEXT, playlistToFile INTEGER NOT NULL, id INTEGER NOT NULL, PRIMARY KEY (id))")
                        db.execSQL("INSERT INTO videos1 (url, source_url, source_start_position, name, channel_id, channel_login, channel_name, channel_logo, thumbnail, gameId, gameSlug, gameName, duration, upload_date, download_date, last_watch_position, progress, max_progress, bytes, downloadPath, fromTime, toTime, status, type, videoId, quality, downloadChat, downloadChatEmotes, chatProgress, maxChatProgress, chatBytes, chatOffsetSeconds, chatUrl, playlistToFile, id) SELECT url, source_url, source_start_position, name, channel_id, channel_login, channel_name, channel_logo, thumbnail, gameId, gameSlug, gameName, duration, upload_date, download_date, last_watch_position, progress, max_progress, 0, downloadPath, fromTime, toTime, status, type, videoId, quality, 0, 0, 0, 100, 0, 0, chatUrl, 0, id FROM videos")
                        db.execSQL("DROP TABLE videos")
                        db.execSQL("ALTER TABLE videos1 RENAME TO videos")
                    }
                },
                object : Migration(25, 26) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS videos1 (url TEXT, source_url TEXT, source_start_position INTEGER, name TEXT, channel_id TEXT, channel_login TEXT, channel_name TEXT, channel_logo TEXT, thumbnail TEXT, gameId TEXT, gameSlug TEXT, gameName TEXT, duration INTEGER, upload_date INTEGER, download_date INTEGER, last_watch_position INTEGER, progress INTEGER NOT NULL, max_progress INTEGER NOT NULL, bytes INTEGER NOT NULL, downloadPath TEXT, fromTime INTEGER, toTime INTEGER, status INTEGER NOT NULL, type TEXT, videoId TEXT, clipId TEXT, quality TEXT, downloadChat INTEGER NOT NULL, downloadChatEmotes INTEGER NOT NULL, chatProgress INTEGER NOT NULL, maxChatProgress INTEGER NOT NULL, chatBytes INTEGER NOT NULL, chatOffsetSeconds INTEGER NOT NULL, chatUrl TEXT, playlistToFile INTEGER NOT NULL, live INTEGER NOT NULL, lastSegmentUrl TEXT, id INTEGER NOT NULL, PRIMARY KEY (id))")
                        db.execSQL("INSERT INTO videos1 (url, source_url, source_start_position, name, channel_id, channel_login, channel_name, channel_logo, thumbnail, gameId, gameSlug, gameName, duration, upload_date, download_date, last_watch_position, progress, max_progress, bytes, downloadPath, fromTime, toTime, status, type, videoId, quality, downloadChat, downloadChatEmotes, chatProgress, maxChatProgress, chatBytes, chatOffsetSeconds, chatUrl, playlistToFile, live, id) SELECT url, source_url, source_start_position, name, channel_id, channel_login, channel_name, channel_logo, thumbnail, gameId, gameSlug, gameName, duration, upload_date, download_date, last_watch_position, progress, max_progress, bytes, downloadPath, fromTime, toTime, status, type, videoId, quality, downloadChat, downloadChatEmotes, chatProgress, maxChatProgress, chatBytes, chatOffsetSeconds, chatUrl, playlistToFile, 0, id FROM videos")
                        db.execSQL("DROP TABLE videos")
                        db.execSQL("ALTER TABLE videos1 RENAME TO videos")
                    }
                },
                object : Migration(26, 27) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS shown_notifications (channelId TEXT NOT NULL, startedAt INTEGER NOT NULL, PRIMARY KEY (channelId))")
                    }
                },
                object : Migration(27, 28) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS notifications (channelId TEXT NOT NULL, PRIMARY KEY (channelId))")
                    }
                },
                object : Migration(28, 29) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS translate_all_messages (channelId TEXT NOT NULL, PRIMARY KEY (channelId))")
                    }
                },
                object : Migration(29, 30) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS sort_game1 (id TEXT NOT NULL, saveSort INTEGER, videoSort TEXT, videoPeriod TEXT, videoType TEXT, videoLanguages TEXT, clipPeriod TEXT, clipLanguages TEXT, PRIMARY KEY (id))")
                        db.execSQL("INSERT INTO sort_game1 (id, saveSort, videoSort, videoPeriod, videoType, clipPeriod) SELECT id, saveSort, videoSort, videoPeriod, videoType, clipPeriod FROM sort_game")
                        db.execSQL("DROP TABLE sort_game")
                        db.execSQL("ALTER TABLE sort_game1 RENAME TO sort_game")
                    }
                },
                object : Migration(30, 31) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS sort_game1 (id TEXT NOT NULL, streamSort TEXT, streamTags TEXT, streamLanguages TEXT, videoSort TEXT, videoPeriod TEXT, videoType TEXT, videoLanguages TEXT, clipPeriod TEXT, clipLanguages TEXT, PRIMARY KEY (id))")
                        db.execSQL("INSERT INTO sort_game1 (id, videoSort, videoPeriod, videoType, videoLanguages, clipPeriod, clipLanguages) SELECT id, videoSort, videoPeriod, videoType, videoLanguages, clipPeriod, clipLanguages FROM sort_game WHERE saveSort=1")
                        db.execSQL("DROP TABLE sort_game")
                        db.execSQL("ALTER TABLE sort_game1 RENAME TO sort_game")
                        db.execSQL("CREATE TABLE IF NOT EXISTS sort_channel1 (id TEXT NOT NULL, videoSort TEXT, videoType TEXT, clipPeriod TEXT, PRIMARY KEY (id))")
                        db.execSQL("INSERT INTO sort_channel1 (id, videoSort, videoType, clipPeriod) SELECT id, videoSort, videoType, clipPeriod FROM sort_channel WHERE saveSort=1")
                        db.execSQL("DROP TABLE sort_channel")
                        db.execSQL("ALTER TABLE sort_channel1 RENAME TO sort_channel")
                    }
                },
                object : Migration(31, 32) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS filters (id INTEGER NOT NULL, gameId TEXT, gameSlug TEXT, gameName TEXT, tags TEXT, languages TEXT, PRIMARY KEY (id))")
                    }
                },
                object : Migration(32, 33) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS recent_search (id INTEGER NOT NULL, query TEXT NOT NULL, type TEXT NOT NULL, lastSearched INTEGER NOT NULL, PRIMARY KEY (id))")
                    }
                },
                object : Migration(33, 34) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("ALTER TABLE local_follows ADD COLUMN sourceMask INTEGER NOT NULL DEFAULT 1")
                    }
                },
                object : Migration(34, 35) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("DROP TABLE IF EXISTS translate_all_messages")
                    }
                },
                object : Migration(35, 36) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS muted_chat_users (userId TEXT, userLogin TEXT, userName TEXT, id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL)")
                    }
                },
                object : Migration(36, 37) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_videos_url` ON `videos` (`url`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_videos_videoId` ON `videos` (`videoId`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_videos_channel_id` ON `videos` (`channel_id`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_videos_channel_login_live_status` ON `videos` (`channel_login`, `live`, `status`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_videos_status` ON `videos` (`status`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_bookmarks_videoId` ON `bookmarks` (`videoId`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_bookmarks_userId` ON `bookmarks` (`userId`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_local_follows_userId` ON `local_follows` (`userId`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_local_follows_userLogin` ON `local_follows` (`userLogin`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_local_follows_games_gameId` ON `local_follows_games` (`gameId`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_local_follows_games_gameSlug` ON `local_follows_games` (`gameSlug`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_muted_chat_users_userId` ON `muted_chat_users` (`userId`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_muted_chat_users_userLogin` ON `muted_chat_users` (`userLogin`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_recent_search_type_lastSearched` ON `recent_search` (`type`, `lastSearched`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_recent_emotes_used_at` ON `recent_emotes` (`used_at`)")
                    }
                },
                object : Migration(37, 38) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        addColumnIfMissing(db, "sort_channel", "clipSort", "TEXT DEFAULT NULL")
                        addColumnIfMissing(db, "sort_game", "clipSort", "TEXT DEFAULT NULL")
                    }
                },
                object : Migration(38, 39) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE `video_positions_new` (`id` TEXT NOT NULL, `position` INTEGER NOT NULL, `uuid` TEXT, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))")
                        db.execSQL("INSERT INTO `video_positions_new` (`id`, `position`, `updatedAt`) SELECT CAST(`id` AS TEXT), `position`, 0 FROM `video_positions`")
                        db.execSQL("DROP TABLE `video_positions`")
                        db.execSQL("ALTER TABLE `video_positions_new` RENAME TO `video_positions`")
                        db.execSQL("CREATE INDEX `index_video_positions_uuid` ON `video_positions` (`uuid`)")
                    }
                },
                object : Migration(39, 40) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS `video_position_aliases` (`alias` TEXT NOT NULL, `videoId` TEXT NOT NULL, PRIMARY KEY(`alias`))")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_video_position_aliases_videoId` ON `video_position_aliases` (`videoId`)")
                        db.execSQL("INSERT OR REPLACE INTO `video_position_aliases` (`alias`, `videoId`) SELECT `id`, `id` FROM `video_positions`")
                        db.execSQL("INSERT OR REPLACE INTO `video_position_aliases` (`alias`, `videoId`) SELECT `uuid`, `id` FROM `video_positions` WHERE `uuid` IS NOT NULL")
                    }
                },
                object : Migration(40, 41) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        addColumnIfMissing(db, "recent_emotes", "pin_order", "INTEGER DEFAULT NULL")
                    }
                },
                object : Migration(41, 42) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS `pending_kick_follows` (`accountId` TEXT NOT NULL, `login` TEXT NOT NULL, `channelId` TEXT NOT NULL, `name` TEXT, `logo` TEXT, `following` INTEGER NOT NULL, `previousSourceMask` INTEGER NOT NULL, `revision` TEXT NOT NULL, `attempts` INTEGER NOT NULL, `failed` INTEGER NOT NULL, PRIMARY KEY(`accountId`, `login`))")
                    }
                },
                object : Migration(42, 43) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        db.execSQL("CREATE TABLE IF NOT EXISTS `sub_vod_urls` (`videoId` TEXT NOT NULL, `url` TEXT NOT NULL, `expiresAt` INTEGER NOT NULL, `expiresInSec` INTEGER NOT NULL, `fetchedAtMs` INTEGER NOT NULL, `localExpiresAtMs` INTEGER NOT NULL, `source` TEXT NOT NULL, PRIMARY KEY(`videoId`))")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_sub_vod_urls_localExpiresAtMs` ON `sub_vod_urls` (`localExpiresAtMs`)")
                    }
                },
                object : Migration(43, 44) {
                    override fun migrate(db: SupportSQLiteDatabase) {
                        // Early v43 builds indexed server expiry instead of storing local expiry.
                        db.query("SELECT * FROM sub_vod_urls LIMIT 0").use {
                            if (it.getColumnIndex("localExpiresAtMs") >= 0) return
                        }
                        db.execSQL("ALTER TABLE sub_vod_urls ADD COLUMN localExpiresAtMs INTEGER NOT NULL DEFAULT 0")
                        db.execSQL("UPDATE sub_vod_urls SET localExpiresAtMs = fetchedAtMs + expiresInSec * 1000")
                        db.execSQL("DROP INDEX IF EXISTS index_sub_vod_urls_expiresAt")
                        db.execSQL("CREATE INDEX index_sub_vod_urls_localExpiresAtMs ON sub_vod_urls(localExpiresAtMs)")
                    }
                },
            )
            // Migrations start at version 9, and schemas/ still holds snapshots for 1, 2 and 8.
            // A database at any of those versions would throw on first open. No installed base
            // can actually be there (the applicationId has never matched upstream), so wipe
            // rather than crash.
            .fallbackToDestructiveMigrationFrom(dropAllTables = true, 1, 2, 3, 4, 5, 6, 7, 8)
            .build()

    private fun addColumnIfMissing(db: SupportSQLiteDatabase, table: String, column: String, definition: String) {
        db.query("PRAGMA table_info(`$table`)").use { cursor ->
            val nameIdx = cursor.getColumnIndex("name")
            if (nameIdx >= 0) {
                while (cursor.moveToNext()) {
                    if (cursor.getString(nameIdx) == column) return
                }
            }
        }
        db.execSQL("ALTER TABLE `$table` ADD COLUMN `$column` $definition")
    }
}
