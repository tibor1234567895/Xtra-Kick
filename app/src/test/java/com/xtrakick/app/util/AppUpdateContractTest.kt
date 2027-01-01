package com.xtrakick.app.util

import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import com.xtrakick.app.BuildConfig
import com.xtrakick.app.db.AppDatabase
import com.xtrakick.app.repository.AuthRepository
import com.xtrakick.app.repository.KickAccountMutedUsersStore
import com.xtrakick.app.repository.KickOfficialApiClient
import com.xtrakick.app.repository.KickPublicApiRepository
import com.xtrakick.app.repository.KickRepository
import com.xtrakick.app.repository.LocalFollowChannelRepository
import com.xtrakick.app.repository.NotificationUsersRepository
import com.xtrakick.app.repository.OfflineRepository
import com.xtrakick.app.repository.PlayerRepository
import com.xtrakick.app.repository.RecentSearchRepository
import com.xtrakick.app.repository.ShownNotificationsRepository
import com.xtrakick.app.ui.main.MainActivity
import com.xtrakick.app.ui.main.MainViewModel
import com.xtrakick.app.ui.settings.SettingsViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.util.ReflectionHelpers
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Permanent behavioral contract for automatic and manual app update checks.
 *
 * Every invariant here guards a real-world failure mode (e.g. Android 12+ keeping
 * MainActivity/MainViewModel warm in RAM across days, frequency ordering, Remind Later
 * vs Skip, network failure recovery, and GitHub API rate-limit avoidance).
 */
@Config(application = android.app.Application::class)
@RunWith(RobolectricTestRunner::class)
class AppUpdateContractTest {
    private val context = RuntimeEnvironment.getApplication()
    private val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
    private val executor = Executors.newSingleThreadExecutor()
    private val json = Json { ignoreUnknownKeys = true }

    @Volatile private var versionStatusCode = 200
    @Volatile private var beforeVersionResponse: (() -> Unit)? = null
    @Volatile private var feedStatusCode = 200
    @Volatile private var throwNetworkError = false
    @Volatile private var remoteVersionCode = BuildConfig.VERSION_CODE
    @Volatile private var releaseTimestamp = "2027-01-01T12:00:00Z"
    @Volatile private var releaseTitle = "v2.56.0"

    private val requestedHosts = mutableListOf<String>()
    private var versionRequests = 0
    private var feedRequests = 0

    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        synchronized(requestedHosts) { requestedHosts += request.url.host }
        if (throwNetworkError) throw IOException("simulated offline")

        val path = request.url.encodedPath
        val isVersion = path.endsWith("release-version.json")
        val isFeed = path.startsWith("/repos/")
        if (isVersion) {
            versionRequests++
            beforeVersionResponse?.invoke()
        }
        if (isFeed) feedRequests++

        val code = when {
            isVersion -> versionStatusCode
            isFeed -> feedStatusCode
            else -> 200
        }
        val body = when {
            isVersion && code == 200 -> """{"versionCode":$remoteVersionCode}"""
            isFeed && code == 200 -> """{
                "name":"$releaseTitle",
                "published_at":"$releaseTimestamp",
                "body":"- Stability improvements",
                "assets":[
                    {
                        "name":"app-release.apk",
                        "size":14000000,
                        "updated_at":"$releaseTimestamp",
                        "browser_download_url":"https://github.com/tibor1234567895/Xtra-Kick/releases/download/latest/app-release.apk"
                    }
                ]
            }"""
            else -> """{"message":"error"}"""
        }
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code == 200) "OK" else "ERR")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()
    }.build()

    private val auth = AuthRepository(null, null, executor, client, json)
    private val kick = KickRepository(context, client, null, executor, json, auth, KickOfficialApiClient(context, client, json))
        .also { it.cancelBackgroundScopesForTests() }
    private val publicApi = KickPublicApiRepository(null, null, executor, client, json)
    private val player = PlayerRepository(
        context, null, null, executor, client, json, kick,
        database.recentEmotes(), database.videoPositions(),
    )
    private val offline = OfflineRepository(database.videos(), database.localFollowsChannel(), database.bookmarks())
    private val stores = mutableListOf<ViewModelStore>()

    private fun newMainViewModel(): MainViewModel {
        val vm = MainViewModel(
            context, publicApi, kick, player, offline, auth,
            client, json, dagger.Lazy { error("Unused FCM") }, KickAccountMutedUsersStore(kick),
        )
        stores += ViewModelStore().apply { put("main", vm) }
        return vm
    }

    private fun newSettingsViewModel(): SettingsViewModel {
        val localFollows = LocalFollowChannelRepository(database.localFollowsChannel(), database)
        val notificationUsers = NotificationUsersRepository(
            context, database.notificationsDao(), kick, dagger.Lazy { error("Unused FCM") },
        )
        val shownNotifications = ShownNotificationsRepository(
            context, database.shownNotificationsDao(), kick, publicApi, notificationUsers, localFollows,
        )
        val vm = SettingsViewModel(
            context, player, offline, RecentSearchRepository(database.recentSearchDao()),
            shownNotifications, notificationUsers, database, null, null, executor, client, json,
        )
        stores += ViewModelStore().apply { put("settings", vm) }
        return vm
    }

    private suspend fun awaitChildren(vm: androidx.lifecycle.ViewModel) = withTimeout(5_000) {
        val job = vm.viewModelScope.coroutineContext[Job]!!
        job.children.toList().joinAll()
    }

    private fun resetCounters() {
        versionRequests = 0
        feedRequests = 0
        synchronized(requestedHosts) { requestedHosts.clear() }
    }

    private fun configureAutoUpdate(
        enabled: Boolean = true,
        frequency: String = "0",
        lastInstallTime: Long = 1_700_000_000_000L,
        lastCheckTimestamp: Long = 0L,
        skippedReleaseTime: Long = 0L,
        updateUrl: String? = null,
    ) {
        context.prefs().edit().clear()
            .putBoolean(AppConstants.UPDATE_CHECK_ENABLED, enabled)
            .putBoolean(AppConstants.UPDATE_CHECK_FREQUENCY_MIGRATED, true)
            .putString(AppConstants.UPDATE_CHECK_FREQUENCY, frequency)
            .apply {
                if (updateUrl != null) putString(AppConstants.UPDATE_URL, updateUrl)
            }
            .commit()
        context.tokenPrefs().edit().clear()
            .putLong(AppConstants.UPDATE_LAST_INSTALL_TIME, lastInstallTime)
            .putLong(AppConstants.UPDATE_LAST_CHECK_TIMESTAMP, lastCheckTimestamp)
            .putLong(AppConstants.UPDATE_SKIPPED_RELEASE_TIME, skippedReleaseTime)
            .commit()
    }

    @After
    fun tearDown() {
        stores.forEach { it.clear() }
        shadowOf(Looper.getMainLooper()).idle()
        context.prefs().edit().clear().commit()
        context.tokenPrefs().edit().clear().commit()
        database.close()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdownNow()
        executor.shutdownNow()
    }

    /**
     * Regression guard for GitHub Issue #203:
     * With "On every startup" ("0"), Android 12+ keeps MainActivity/MainViewModel warm in
     * RAM across days. Returning to the app later must re-check automatically and surface
     * new releases instead of staying suppressed for the lifetime of the process.
     */
    @Test
    fun everyStartupRechecksInWarmProcessAfterIntervalAndFindsNewRelease() = runBlocking {
        configureAutoUpdate(frequency = "0")
        val vm = newMainViewModel()
        val t0 = 1_800_000_000_000L

        // Initial launch: up-to-date via lightweight release-version.json (0 GitHub API calls).
        vm.checkUpdatesIfNeeded(now = t0, elapsedRealtimeMs = 1_000L)
        awaitChildren(vm)
        assertEquals(1, versionRequests)
        assertEquals(0, feedRequests)
        assertNull(vm.updateInfo.replayCache.singleOrNull())

        // Quick foreground resumes (returning from Settings / brief app switch) must not spam.
        vm.checkUpdatesIfNeeded(now = t0 + 60_000L, elapsedRealtimeMs = 61_000L)
        awaitChildren(vm)
        vm.checkUpdatesIfNeeded(
            now = t0 + MainViewModel.STARTUP_RECHECK_INTERVAL_MS - 1_000L,
            elapsedRealtimeMs = MainViewModel.STARTUP_RECHECK_INTERVAL_MS,
        )
        awaitChildren(vm)
        assertEquals(1, versionRequests)

        // A new release ships while the process stays warm in memory; returning after the
        // recheck interval (or days later) must detect and emit it automatically.
        remoteVersionCode = BuildConfig.VERSION_CODE + 1
        val later = t0 + MainViewModel.STARTUP_RECHECK_INTERVAL_MS
        vm.checkUpdatesIfNeeded(now = later, elapsedRealtimeMs = MainViewModel.STARTUP_RECHECK_INTERVAL_MS + 1_000L)
        awaitChildren(vm)

        assertEquals(2, versionRequests)
        assertEquals(1, feedRequests)
        val emitted = vm.updateInfo.replayCache.singleOrNull()
        assertNotNull("Warm-process 'On every startup' check must emit new release", emitted)
        assertEquals(releaseTitle, emitted?.releaseTitle)
    }

    @Test
    fun launcherIntentRechecksAnExistingActivityWithoutWaitingForAnotherOnStart() = runBlocking {
        configureAutoUpdate(frequency = "0")
        val vm = newMainViewModel()
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val capabilities = ShadowNetworkCapabilities.newInstance()
        shadowOf(capabilities).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(connectivity).setNetworkCapabilities(connectivity.activeNetwork, capabilities)
        val activity = Robolectric.buildActivity(MainActivity::class.java)
        ReflectionHelpers.setField(activity.get(), "viewModel\$delegate", lazyOf(vm))

        vm.checkUpdatesIfNeeded()
        awaitChildren(vm)
        assertEquals(1, versionRequests)
        remoteVersionCode = BuildConfig.VERSION_CODE + 1

        activity.newIntent(Intent(Intent.ACTION_MAIN))
        awaitChildren(vm)
        assertEquals("A non-launcher intent must not bypass the interval", 1, versionRequests)

        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        activity.newIntent(launcherIntent)
        awaitChildren(vm)
        assertEquals(2, versionRequests)
        assertEquals(1, feedRequests)
        assertEquals(releaseTitle, vm.updateInfo.replayCache.singleOrNull()?.releaseTitle)

        vm.consumeUpdateInfo()
        context.prefs().edit().putString(AppConstants.UPDATE_CHECK_FREQUENCY, "1").commit()
        activity.newIntent(launcherIntent)
        awaitChildren(vm)
        assertEquals("A launcher tap must respect the daily schedule", 2, versionRequests)
        assertNull(vm.updateInfo.replayCache.singleOrNull())

        context.prefs().edit()
            .putString(AppConstants.UPDATE_CHECK_FREQUENCY, "0")
            .putBoolean(AppConstants.UPDATE_CHECK_ENABLED, false)
            .commit()
        activity.newIntent(launcherIntent)
        awaitChildren(vm)
        assertEquals("A launcher tap must respect disabled auto-updates", 2, versionRequests)
    }

    @Test
    fun warmLauncherCheckSurvivesOfflineStartAndFailedRetryWithinTheForegroundInterval() = runBlocking {
        configureAutoUpdate()
        val vm = newMainViewModel()
        val t0 = 1_800_000_000_000L
        vm.checkUpdatesIfNeeded(now = t0, elapsedRealtimeMs = 1_000L)
        awaitChildren(vm)
        remoteVersionCode++

        vm.checkUpdatesIfNeeded(fromLauncher = true, online = false, now = t0 + 1_000L, elapsedRealtimeMs = 2_000L)
        awaitChildren(vm)
        assertEquals(1, versionRequests)

        feedStatusCode = 503
        vm.checkUpdatesIfNeeded(bypassFailureCooldown = true, now = t0 + 2_000L, elapsedRealtimeMs = 3_000L)
        awaitChildren(vm)
        assertEquals(1, feedRequests)
        assertEquals(t0, context.tokenPrefs().getLong(AppConstants.UPDATE_LAST_CHECK_TIMESTAMP, 0L))

        feedStatusCode = 200
        vm.checkUpdatesIfNeeded(now = t0 + 3_000L, elapsedRealtimeMs = 4_000L)
        awaitChildren(vm)
        assertEquals(1, feedRequests)
        val retry = 2_000L + MainViewModel.FAILED_UPDATE_CHECK_RETRY_MS
        vm.checkUpdatesIfNeeded(now = t0 + retry, elapsedRealtimeMs = 1_000L + retry)
        awaitChildren(vm)
        assertEquals(2, feedRequests)
        assertEquals(releaseTitle, vm.updateInfo.replayCache.singleOrNull()?.releaseTitle)
    }

    @Test
    fun launcherAndReconnectDuringPendingVersionRequestShareItsSuccess() = runBlocking {
        configureAutoUpdate()
        val vm = newMainViewModel()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        beforeVersionResponse = {
            started.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        remoteVersionCode++
        vm.checkUpdatesIfNeeded()
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            vm.checkUpdatesIfNeeded(fromLauncher = true)
            vm.checkUpdatesIfNeeded(bypassFailureCooldown = true)
        } finally {
            release.countDown()
        }
        awaitChildren(vm)
        assertEquals(1, versionRequests)
        assertEquals(1, feedRequests)
        assertEquals(releaseTitle, vm.updateInfo.replayCache.singleOrNull()?.releaseTitle)
    }

    @Test
    fun launcherAndForegroundChecksTogetherFindOneUpdateAfterRecentSuccess() = runBlocking {
        configureAutoUpdate()
        val vm = newMainViewModel()
        vm.checkUpdatesIfNeeded()
        awaitChildren(vm)
        remoteVersionCode++

        vm.checkUpdatesIfNeeded()
        vm.checkUpdatesIfNeeded(fromLauncher = true)
        vm.checkUpdatesIfNeeded()
        awaitChildren(vm)
        assertEquals(2, versionRequests)
        assertEquals(1, feedRequests)
        assertEquals(releaseTitle, vm.updateInfo.replayCache.singleOrNull()?.releaseTitle)
    }

    /**
     * Invariant: every more-frequent schedule must re-check at least as soon as every
     * less-frequent schedule in a warm process ("0" <= "1" <= "7" <= "30").
     */
    @Test
    fun warmProcessFrequencyScheduleIsStrictlyMonotonic() = runBlocking {
        val t0 = 1_800_000_000_000L
        val expectedDueMs = listOf(
            "0" to MainViewModel.STARTUP_RECHECK_INTERVAL_MS,
            "1" to 1L * DAY_MS,
            "7" to 7L * DAY_MS,
            "30" to 30L * DAY_MS,
        )
        for (i in 0 until expectedDueMs.lastIndex) {
            assertTrue(
                "Expected ${expectedDueMs[i].first} to recheck no later than ${expectedDueMs[i + 1].first}",
                expectedDueMs[i].second <= expectedDueMs[i + 1].second,
            )
        }

        for ((frequency, intervalMs) in expectedDueMs) {
            resetCounters()
            configureAutoUpdate(frequency = frequency)
            val vm = newMainViewModel()

            // Initial check runs at t0.
            vm.checkUpdatesIfNeeded(now = t0, elapsedRealtimeMs = 1_000L)
            awaitChildren(vm)
            assertEquals("Initial check failed for frequency=$frequency", 1, versionRequests)

            // 1 second before interval must not re-check.
            vm.checkUpdatesIfNeeded(now = t0 + intervalMs - 1_000L, elapsedRealtimeMs = intervalMs)
            awaitChildren(vm)
            assertEquals("Premature re-check for frequency=$frequency", 1, versionRequests)

            // Exactly at interval must re-check without recreating ViewModel.
            vm.checkUpdatesIfNeeded(now = t0 + intervalMs, elapsedRealtimeMs = intervalMs + 1_000L)
            awaitChildren(vm)
            assertEquals("Missed warm re-check for frequency=$frequency", 2, versionRequests)
        }
    }

    @Test
    fun coldStartAlwaysChecksImmediatelyOnEveryStartupFrequency() = runBlocking {
        val t0 = 1_800_000_000_000L
        // Even if a previous process checked 30 seconds ago, a fresh cold start checks immediately.
        configureAutoUpdate(frequency = "0", lastCheckTimestamp = t0 - 30_000L)
        val vm = newMainViewModel()

        vm.checkUpdatesIfNeeded(now = t0, elapsedRealtimeMs = 1_000L)
        awaitChildren(vm)
        assertEquals(1, versionRequests)
    }

    @Test
    fun remindLaterRePromptsNextDueCheckWhileSkipSuppressesOnlySkippedReleaseAndManualBypassesSkip() = runBlocking {
        val t0 = 1_800_000_000_000L
        remoteVersionCode = BuildConfig.VERSION_CODE + 1
        releaseTimestamp = "2027-01-01T12:00:00Z"
        releaseTitle = "v2.56.0"
        configureAutoUpdate(frequency = "0")
        val vm = newMainViewModel()

        // First prompt appears.
        vm.checkUpdatesIfNeeded(now = t0, elapsedRealtimeMs = 1_000L)
        awaitChildren(vm)
        val firstUpdate = vm.updateInfo.replayCache.singleOrNull()
        assertNotNull(firstUpdate)

        // User taps "At next check" -> clears replay cache without writing skippedReleaseTime.
        vm.consumeUpdateInfo()
        assertNull(vm.updateInfo.replayCache.singleOrNull())

        // Quick resume does not re-pop immediately.
        vm.checkUpdatesIfNeeded(now = t0 + 5 * 60_000L, elapsedRealtimeMs = 5 * 60_000L + 1_000L)
        awaitChildren(vm)
        assertNull(vm.updateInfo.replayCache.singleOrNull())

        // Warm return after recheck interval re-prompts because user chose "At next check".
        val t1 = t0 + MainViewModel.STARTUP_RECHECK_INTERVAL_MS
        vm.checkUpdatesIfNeeded(now = t1, elapsedRealtimeMs = MainViewModel.STARTUP_RECHECK_INTERVAL_MS + 1_000L)
        awaitChildren(vm)
        assertEquals("v2.56.0", vm.updateInfo.replayCache.singleOrNull()?.releaseTitle)

        // User taps "Skip this update" -> auto-check suppresses v2.56.0.
        vm.consumeUpdateInfo()
        context.tokenPrefs().edit()
            .putLong(AppConstants.UPDATE_SKIPPED_RELEASE_TIME, firstUpdate!!.updatedAt)
            .commit()
        val t2 = t1 + MainViewModel.STARTUP_RECHECK_INTERVAL_MS
        vm.checkUpdatesIfNeeded(now = t2, elapsedRealtimeMs = 2 * MainViewModel.STARTUP_RECHECK_INTERVAL_MS + 1_000L)
        awaitChildren(vm)
        assertNull("Skipped release must not re-prompt automatically", vm.updateInfo.replayCache.singleOrNull())

        // Manual check in Settings must still find the skipped release.
        val settingsVm = newSettingsViewModel()
        settingsVm.checkUpdates(
            OFFICIAL_UPDATE_FEED,
            context.tokenPrefs().getLong(AppConstants.UPDATE_LAST_INSTALL_TIME, 0L),
        )
        awaitChildren(settingsVm)
        val manualResult = settingsVm.updateCheckResult.replayCache.singleOrNull()
        assertTrue(
            "Manual check must surface skipped release, got $manualResult",
            manualResult is AppUpdateCheckResult.UpdateAvailable && manualResult.info.releaseTitle == "v2.56.0",
        )

        // A newer release ships -> auto-check MUST surface it even though v2.56.0 was skipped.
        remoteVersionCode = BuildConfig.VERSION_CODE + 2
        releaseTimestamp = "2027-01-02T12:00:00Z"
        releaseTitle = "v2.57.0"
        val t3 = t2 + MainViewModel.STARTUP_RECHECK_INTERVAL_MS
        vm.checkUpdatesIfNeeded(now = t3, elapsedRealtimeMs = 3 * MainViewModel.STARTUP_RECHECK_INTERVAL_MS + 1_000L)
        awaitChildren(vm)
        assertEquals("v2.57.0", vm.updateInfo.replayCache.singleOrNull()?.releaseTitle)
    }

    @Test
    fun networkFailureDoesNotLockOutAutoUpdatesAndRecoversAfterCooldownOrReconnect() = runBlocking {
        val t0 = 1_800_000_000_000L
        remoteVersionCode = BuildConfig.VERSION_CODE + 1
        configureAutoUpdate(frequency = "0")
        val vm = newMainViewModel()

        // Network offline during launch -> fails without stamping timestamp or session flag.
        throwNetworkError = true
        vm.checkUpdatesIfNeeded(now = t0, elapsedRealtimeMs = 10_000L)
        awaitChildren(vm)
        assertEquals(0L, context.tokenPrefs().getLong(AppConstants.UPDATE_LAST_CHECK_TIMESTAMP, 0L))
        assertNull(vm.updateInfo.replayCache.singleOrNull())

        // Retry within cooldown without reconnect bypass is throttled.
        throwNetworkError = false
        val requestsAfterFailure = versionRequests
        vm.checkUpdatesIfNeeded(now = t0 + 10_000L, elapsedRealtimeMs = 20_000L)
        awaitChildren(vm)
        assertEquals(requestsAfterFailure, versionRequests)

        // After FAILED_UPDATE_CHECK_RETRY_MS elapses, normal onStart() retries and succeeds.
        val afterCooldown = 10_000L + MainViewModel.FAILED_UPDATE_CHECK_RETRY_MS
        vm.checkUpdatesIfNeeded(now = t0 + MainViewModel.FAILED_UPDATE_CHECK_RETRY_MS, elapsedRealtimeMs = afterCooldown)
        awaitChildren(vm)
        assertNotNull("Auto-update check must recover after failure cooldown", vm.updateInfo.replayCache.singleOrNull())
        assertEquals(
            t0 + MainViewModel.FAILED_UPDATE_CHECK_RETRY_MS,
            context.tokenPrefs().getLong(AppConstants.UPDATE_LAST_CHECK_TIMESTAMP, 0L),
        )

        // Separate session: network reconnect (bypassFailureCooldown=true) must recover immediately
        // without waiting for FAILED_UPDATE_CHECK_RETRY_MS.
        resetCounters()
        configureAutoUpdate(frequency = "0")
        val reconnectVm = newMainViewModel()
        throwNetworkError = true
        reconnectVm.checkUpdatesIfNeeded(now = t0, elapsedRealtimeMs = 10_000L)
        awaitChildren(reconnectVm)
        assertNull(reconnectVm.updateInfo.replayCache.singleOrNull())

        throwNetworkError = false
        reconnectVm.checkUpdatesIfNeeded(
            bypassFailureCooldown = true,
            now = t0 + 2_000L,
            elapsedRealtimeMs = 12_000L,
        )
        awaitChildren(reconnectVm)
        assertNotNull(
            "Network reconnect with bypassFailureCooldown=true must recover immediately",
            reconnectVm.updateInfo.replayCache.singleOrNull(),
        )
        assertEquals(t0 + 2_000L, context.tokenPrefs().getLong(AppConstants.UPDATE_LAST_CHECK_TIMESTAMP, 0L))
    }

    @Test
    fun disabledAutoUpdateMakesZeroRequestsAndUntrustedUrlFallsBackToOfficialFeed() = runBlocking {
        val t0 = 1_800_000_000_000L
        configureAutoUpdate(enabled = false, frequency = "0")
        val vm = newMainViewModel()

        vm.checkUpdatesIfNeeded(bypassFailureCooldown = true, now = t0, elapsedRealtimeMs = 1_000L)
        vm.checkUpdatesIfNeeded(bypassFailureCooldown = true, now = t0 + 10 * DAY_MS, elapsedRealtimeMs = 10 * DAY_MS)
        awaitChildren(vm)
        assertEquals(0, versionRequests)
        assertEquals(0, feedRequests)

        // Re-enable with tampered URL -> must only contact official GitHub hosts.
        resetCounters()
        configureAutoUpdate(enabled = true, frequency = "0", updateUrl = "https://evil.example.com/update.json")
        vm.checkUpdatesIfNeeded(now = t0, elapsedRealtimeMs = 1_000L)
        awaitChildren(vm)
        assertEquals(1, versionRequests)
        assertTrue(
            "Untrusted host contacted: $requestedHosts",
            requestedHosts.none { it == "evil.example.com" } && requestedHosts.any { it == "github.com" },
        )
    }

    @Test
    fun forwardClockSkewSelfHealsForEveryFrequencyAndMissingVersionFileFallsBackToApi() = runBlocking {
        val t0 = 1_800_000_000_000L
        for (frequency in listOf("0", "1", "7", "30")) {
            resetCounters()
            configureAutoUpdate(frequency = frequency, lastCheckTimestamp = t0 + 365L * DAY_MS)
            val vm = newMainViewModel()
            vm.checkUpdatesIfNeeded(now = t0, elapsedRealtimeMs = 1_000L)
            awaitChildren(vm)
            assertEquals("Clock skew did not self-heal for frequency=$frequency", 1, versionRequests)
            assertEquals(t0, context.tokenPrefs().getLong(AppConstants.UPDATE_LAST_CHECK_TIMESTAMP, 0L))
        }

        // If release-version.json returns 404, updater falls back to GitHub release API
        // without stalling (when release-version.json is absent from release assets or 404s
        // on debug builds / timestamp fallback).
        resetCounters()
        versionStatusCode = 404
        remoteVersionCode = BuildConfig.VERSION_CODE + 1
        configureAutoUpdate(frequency = "0")
        val vm = newMainViewModel()
        vm.checkUpdatesIfNeeded(now = t0, elapsedRealtimeMs = 1_000L)
        awaitChildren(vm)
        assertEquals(1, versionRequests)
        assertEquals(1, feedRequests)
        assertNotNull("Updater must fall back cleanly when release-version.json 404s", vm.updateInfo.replayCache.singleOrNull())
    }

    companion object {
        private const val DAY_MS = 86_400_000L
    }
}
