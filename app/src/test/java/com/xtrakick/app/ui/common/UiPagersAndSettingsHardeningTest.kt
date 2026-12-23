package com.xtrakick.app.ui.common

import android.app.Application
import android.content.DialogInterface
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.fragment.app.Fragment
import androidx.appcompat.app.AlertDialog
import com.xtrakick.app.repository.GoogleSessionRecovery
import com.xtrakick.app.ui.main.observeGoogleSessionRecovery
import androidx.fragment.app.FragmentActivity
import androidx.paging.LoadState
import androidx.paging.PagingDataAdapter
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import androidx.room.Room
import com.xtrakick.app.R
import com.xtrakick.app.databinding.CommonRecyclerViewLayoutBinding
import com.xtrakick.app.databinding.SortBarBinding
import androidx.lifecycle.viewModelScope
import com.xtrakick.app.db.AppDatabase
import com.xtrakick.app.model.ui.Stream
import com.xtrakick.app.repository.AuthRepository
import com.xtrakick.app.repository.FollowedLiveStreamsRepository
import com.xtrakick.app.repository.KickOfficialApiClient
import com.xtrakick.app.repository.KickPublicApiRepository
import com.xtrakick.app.repository.KickRepository
import com.xtrakick.app.repository.LocalFollowChannelRepository
import com.xtrakick.app.repository.SortChannelRepository
import com.xtrakick.app.ui.following.streams.FollowedStreamsSortDialog
import com.xtrakick.app.ui.following.streams.FollowedStreamsViewModel
import com.xtrakick.app.ui.settings.pipSettingKeys
import com.xtrakick.app.ui.settings.settingAvailable
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.prefs
import com.xtrakick.app.util.tokenPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.IOException
import java.util.concurrent.Executors

@Config(application = Application::class)
@RunWith(RobolectricTestRunner::class)
class UiPagersAndSettingsHardeningTest {

    private val context = RuntimeEnvironment.getApplication()
    private val json = Json { ignoreUnknownKeys = true }
    private val executor = Executors.newSingleThreadExecutor()
    private val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
        .allowMainThreadQueries()
        .build()

    @After
    fun tearDown() {
        database.close()
        executor.shutdownNow()
    }

    class FakeSortablePage(private val label: String) : Fragment(), Sortable {
        var boundScope: CoroutineScope? = null

        override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
            FrameLayout(requireContext())

        override fun setupSortBar(sortBar: SortBarBinding, scope: CoroutineScope) {
            boundScope = scope
            sortBar.root.visibility = View.VISIBLE
            sortBar.sortText.text = label
            sortBar.root.setOnClickListener { }
        }
    }

    class FakePagedListFragment : PagedListFragment() {
        override fun initialize() = Unit
        override fun onNetworkRestored() = Unit

        fun triggerShowLoadResult(
            binding: CommonRecyclerViewLayoutBinding,
            adapter: PagingDataAdapter<*, *>,
            refresh: LoadState,
            emptyText: CharSequence,
        ) {
            binding.showLoadResult(adapter, refresh, emptyText)
        }
    }

    @Test
    fun sessionRecoveryDialogSurvivesPauseAndOnlyExplicitLoginLaunchesOnce() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java)
        controller.get().setTheme(R.style.BaseDarkTheme)
        controller.setup()
        val main = shadowOf(Looper.getMainLooper())
        val recovery = GoogleSessionRecovery { "credential" }
        var launches = 0
        fun dialog() = org.robolectric.shadows.ShadowDialog.getLatestDialog() as AlertDialog
        try {
            controller.get().observeGoogleSessionRecovery(recovery, { recovery.verify { true } }) { launches++ }
            repeat(2) { recovery.record("credential", unauthorized = true) }
            main.idle()
            val first = dialog()
            assertTrue(first.isShowing)
            controller.pause()
            main.idle()
            assertFalse(first.isShowing)
            controller.resume()
            main.idle()
            assertTrue(dialog().isShowing)
            dialog().cancel()
            main.idle()
            assertEquals(0, launches)
            assertEquals(GoogleSessionRecovery.State.IDLE, recovery.state.value)
            recovery.reset()
            recovery.record("credential", unauthorized = true, identityCheck = true)
            main.idle()
            dialog().getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            main.idle()
            assertEquals(1, launches)
            assertEquals(GoogleSessionRecovery.State.IDLE, recovery.state.value)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun sessionRecoveryPositiveTapResetsStateWhenTokenChangedBeforeClick() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java)
        controller.get().setTheme(R.style.BaseDarkTheme)
        controller.setup()
        val main = shadowOf(Looper.getMainLooper())
        var activeToken: String? = "old-token"
        val recovery = GoogleSessionRecovery { activeToken }
        var launches = 0
        try {
            controller.get().observeGoogleSessionRecovery(recovery, {}) { launches++ }
            recovery.record("old-token", unauthorized = true, identityCheck = true)
            main.idle()
            val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as AlertDialog
            assertTrue(dialog.isShowing)
            activeToken = "new-token"
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            main.idle()
            assertEquals(0, launches)
            assertEquals(GoogleSessionRecovery.State.IDLE, recovery.state.value)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun sortableBindPageCancelsPreviousSupervisorScopeAndClearsBarOnNull() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java)
        controller.get().setTheme(R.style.BaseDarkTheme)
        controller.setup()
        val activity = controller.get()
        try {
            val host = FrameLayout(activity).apply { id = 42424 }
            activity.setContentView(host)
            val pageA = FakeSortablePage("Sort A")
            val pageB = FakeSortablePage("Sort B")
            activity.supportFragmentManager.beginTransaction()
                .add(host.id, pageA, "a")
                .add(host.id, pageB, "b")
                .commitNow()

            val sortBar = SortBarBinding.inflate(activity.layoutInflater)
            sortBar.bindPage(pageA)
            val scopeA = checkNotNull(pageA.boundScope)
            assertTrue(scopeA.isActive)
            assertEquals("Sort A", sortBar.sortText.text.toString())
            assertEquals(View.VISIBLE, sortBar.root.visibility)

            sortBar.bindPage(pageB)
            val scopeB = checkNotNull(pageB.boundScope)
            assertFalse("Binding page B must cancel page A's scope", scopeA.isActive)
            assertTrue(scopeB.isActive)
            assertEquals("Sort B", sortBar.sortText.text.toString())

            sortBar.bindPage(null)
            assertFalse("Binding null must cancel active page scope", scopeB.isActive)
            assertNull(sortBar.sortText.tag as? Job)
            assertEquals(View.GONE, sortBar.root.visibility)
            assertEquals("", sortBar.sortText.text.toString())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun followedStreamsViewModel(pauseLoad: Boolean = false): FollowedStreamsViewModel {
        val client = OkHttpClient.Builder().addInterceptor { throw IOException("offline") }.build()
        val kickRepo = KickRepository(
            context, client, null, executor, json,
            AuthRepository(null, null, executor, client, json),
            KickOfficialApiClient(context, client, json),
        )
        val publicApi = KickPublicApiRepository(null, null, executor, client, json)
        val localFollows = LocalFollowChannelRepository(database.localFollowsChannel(), database)
        val followedRepo = FollowedLiveStreamsRepository(context, localFollows, publicApi, kickRepo, json)
        val sortRepo = SortChannelRepository(database.sortChannelDao())
        if (pauseLoad) {
            assertTrue(followedRepo.loadMutex.tryLock())
        }
        return FollowedStreamsViewModel(context, localFollows, followedRepo, sortRepo)
    }

    private fun withPausedLoad(test: (FollowedStreamsViewModel) -> Unit) {
        val vm = followedStreamsViewModel(pauseLoad = true)
        try {
            test(vm)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    private fun cacheStream(login: String, ageMs: Long) {
        val timestamp = System.currentTimeMillis() - ageMs
        context.tokenPrefs().edit().putString(AppConstants.KICK_USER_ID, "acc-1").commit()
        context.prefs().edit().putString(
            FollowedLiveStreamsRepository.CACHE_KEY,
            """{"account":"acc-1","cachedAt":$timestamp,"items":[{"channelLogin":"$login"}]}""",
        ).commit()
    }

    @Test
    fun accountSwitchDuringActiveInitialLoadRestartsWithoutBlankScreen() {
        context.tokenPrefs().edit().putString(AppConstants.KICK_USER_ID, "acc-a").commit()
        val vm = followedStreamsViewModel(pauseLoad = true)
        val mutex = vm.followedLiveStreamsRepository.loadMutex
        try {
            vm.refresh()
            assertTrue(vm.uiState.value.isInitialLoading)
            context.tokenPrefs().edit().putString(AppConstants.KICK_USER_ID, "acc-b").commit()
            mutex.unlock()
            shadowOf(Looper.getMainLooper()).idle()
            // After acc-a cancels due to account change, finally restarts load for acc-b instead of leaving blank screen.
            assertTrue(vm.uiState.value.hasLoadedOnce || vm.uiState.value.isInitialLoading)
            assertFalse(!vm.uiState.value.isInitialLoading && !vm.uiState.value.showEmpty && vm.uiState.value.items.isEmpty())
        } finally {
            if (mutex.isLocked) mutex.unlock()
            vm.viewModelScope.cancel()
        }
    }

    @Test
    fun shouldRefreshFollowedOnReturnRefreshesOnAccountChangeEvenWhenSettingDisabled() {
        assertTrue(
            com.xtrakick.app.ui.following.streams.FollowedStreamsFragment.shouldRefreshFollowedOnReturn(
                accountChanged = true,
                refreshOnReturn = false,
                hasLoadedOnce = false,
            ),
        )
        assertFalse(
            com.xtrakick.app.ui.following.streams.FollowedStreamsFragment.shouldRefreshFollowedOnReturn(
                accountChanged = false,
                refreshOnReturn = false,
                hasLoadedOnce = true,
            ),
        )
        assertTrue(
            com.xtrakick.app.ui.following.streams.FollowedStreamsFragment.shouldRefreshFollowedOnReturn(
                accountChanged = false,
                refreshOnReturn = true,
                hasLoadedOnce = true,
            ),
        )
    }

    @Test
    fun followsChangedDuringInitialLoadKeepsSpinnerWithoutFlashingEmpty() {
        withPausedLoad { vm ->
            val main = shadowOf(Looper.getMainLooper())
            main.idle()
            vm.refresh()
            assertTrue(vm.uiState.value.isInitialLoading)
            assertFalse(vm.uiState.value.showEmpty)
            vm.localFollowsChannel.notifyFollowsChanged()
            main.idleFor(600, java.util.concurrent.TimeUnit.MILLISECONDS)
            assertTrue(vm.uiState.value.isInitialLoading)
            assertFalse(vm.uiState.value.showEmpty)
            assertFalse(vm.uiState.value.hasLoadedOnce)
            vm.updateStateForGeneration(2L, listOf(Stream(channelLogin = "live")), partial = false)
            assertEquals("live", vm.uiState.value.items.single().channelLogin)
        }
    }

    @Test
    fun activeTagFilterWithZeroMatchesDoesNotRegressToInitialLoadingAfterFailure() {
        withPausedLoad { vm ->
            vm.refresh()
            vm.updateStateForGeneration(1L, listOf(Stream(channelLogin = "alpha", tags = listOf("FPS"))), partial = false)
            vm.setTagFilters(setOf("RPG"))
            assertTrue(vm.uiState.value.items.isEmpty())
            assertTrue(vm.uiState.value.showEmpty)
            vm.finishRefresh(1L, FollowedLiveStreamsRepository.LoadResult(emptyList(), fromCache = false, networkSucceeded = false))
            assertTrue(vm.uiState.value.refreshFailed)
            vm.refresh(silent = true)
            assertTrue(vm.uiState.value.hasLoadedOnce)
            assertFalse(vm.uiState.value.isInitialLoading)
            assertTrue(vm.uiState.value.showEmpty)
        }
    }

    @Test
    fun expiredFollowedStreamsStayHiddenWhileLoadingAndAfterTimeout() {
        cacheStream("ended", 46_000L)
        withPausedLoad { vm ->
            vm.refresh()
            assertTrue(vm.uiState.value.items.isEmpty())
            assertTrue(vm.uiState.value.isInitialLoading)
            assertFalse(vm.uiState.value.showEmpty)
            shadowOf(Looper.getMainLooper()).idleFor(31, java.util.concurrent.TimeUnit.SECONDS)
            assertTrue(vm.uiState.value.refreshFailed)
            assertTrue(vm.uiState.value.showEmpty)
        }
    }

    @Test
    fun returningAfterExpiryDropsRetainedRowsEvenDuringAnActiveLoad() {
        cacheStream("ended", 5_000L)
        withPausedLoad { vm ->
            vm.refresh()
            assertFalse(vm.maybeRefreshIfStale())
            vm.lastRefreshedAt = System.currentTimeMillis() - 46_000L
            cacheStream("ended", 46_000L)
            assertTrue(vm.maybeRefreshIfStale())
            assertTrue(vm.uiState.value.items.isEmpty())
            assertTrue(vm.uiState.value.isInitialLoading)
        }
    }

    @Test
    fun incompletePullPublishesVerifiedRowsOnceAndReportsFailure() {
        cacheStream("old", 2_000L)
        withPausedLoad { vm ->
            val fresh = listOf(Stream(channelLogin = "new"))
            vm.refresh(isPullToRefresh = true)
            vm.updateStateForGeneration(1L, fresh, partial = true)
            assertEquals("old", vm.uiState.value.items.single().channelLogin)
            vm.finishRefresh(1L, FollowedLiveStreamsRepository.LoadResult(
                fresh, fromCache = false, networkSucceeded = false, hasPartialResults = true,
            ))
            assertEquals(fresh, vm.uiState.value.items)
            assertTrue(vm.uiState.value.refreshFailed)
            assertFalse(vm.uiState.value.isRefreshing)
            vm.refresh(isPullToRefresh = true)
            vm.finishRefresh(2L, FollowedLiveStreamsRepository.LoadResult(
                emptyList(), fromCache = false, networkSucceeded = false,
            ))
            assertEquals(fresh, vm.uiState.value.items)
        }
    }

    @Test
    fun appliedFollowNotificationDoesNotRestartThePullThatAlreadyIncludesIt() {
        withPausedLoad { vm ->
            val main = shadowOf(Looper.getMainLooper())
            main.idle()
            vm.localFollowsChannel.notifyFollowsChanged()
            vm.refresh(isPullToRefresh = true)
            main.idleFor(600, java.util.concurrent.TimeUnit.MILLISECONDS)
            assertTrue(vm.uiState.value.isRefreshing)
            vm.updateStateForGeneration(1L, listOf(Stream(channelLogin = "live")), partial = false)
            assertEquals("live", vm.uiState.value.items.single().channelLogin)
        }
    }

    @Test
    fun returningDuringPullDropsExpiredRowsWithoutRestartingProgress() {
        cacheStream("ended", 5_000L)
        withPausedLoad { vm ->
            vm.refresh(isPullToRefresh = true)
            val latest = listOf(Stream(channelLogin = "live"))
            vm.updateStateForGeneration(1L, latest, partial = true)
            vm.lastRefreshedAt = System.currentTimeMillis() - 46_000L
            assertTrue(vm.maybeRefreshIfStale())
            assertTrue(vm.uiState.value.items.isEmpty())
            assertTrue(vm.uiState.value.isRefreshing)
            vm.updateStateForGeneration(1L, latest, partial = false)
            assertEquals(latest, vm.uiState.value.items)
        }
    }

    @Test
    fun lateProgressDuringSilentLoadStillBoundsSpinnerAfterReturn() {
        cacheStream("ended", 5_000L)
        withPausedLoad { vm ->
            val main = shadowOf(Looper.getMainLooper())
            vm.refresh(silent = true)
            main.idleFor(40, java.util.concurrent.TimeUnit.SECONDS)
            vm.updateStateForGeneration(1L, emptyList(), partial = true)
            vm.lastRefreshedAt = System.currentTimeMillis() - 46_000L
            assertTrue(vm.maybeRefreshIfStale())
            assertTrue(vm.uiState.value.isInitialLoading)
            main.idleFor(31, java.util.concurrent.TimeUnit.SECONDS)
            assertFalse(vm.uiState.value.isInitialLoading)
            assertTrue(vm.uiState.value.refreshFailed)
        }
    }

    @Test
    fun offlineBatchesExtendTheTimeoutUntilProgressStops() {
        withPausedLoad { vm ->
            vm.refresh()
            val main = shadowOf(Looper.getMainLooper())
            repeat(3) {
                main.idleFor(21, java.util.concurrent.TimeUnit.SECONDS)
                vm.updateStateForGeneration(1L, emptyList(), partial = true)
                vm.refresh(silent = true)
                assertTrue(vm.uiState.value.isInitialLoading)
                assertFalse(vm.uiState.value.refreshFailed)
            }
            main.idleFor(31, java.util.concurrent.TimeUnit.SECONDS)
            assertTrue(vm.uiState.value.refreshFailed)
            vm.updateStateForGeneration(1L, listOf(Stream(channelLogin = "late")), partial = false)
            assertFalse(vm.uiState.value.refreshFailed)
            assertEquals("late", vm.uiState.value.items.single().channelLogin)
        }
    }

    @Test
    fun pullDuringStartupTimesOutAndSilentRetryRecoversWithoutFalseEmptyState() {
        withPausedLoad { vm ->
            vm.refresh()
            vm.refresh(isPullToRefresh = true)
            shadowOf(Looper.getMainLooper()).idleFor(31, java.util.concurrent.TimeUnit.SECONDS)
            assertTrue(vm.uiState.value.refreshFailed)
            assertTrue(vm.uiState.value.showEmpty)
            vm.refresh(silent = true)
            assertTrue(vm.uiState.value.isInitialLoading)
            assertFalse(vm.uiState.value.showEmpty)
            vm.updateStateForGeneration(2L, listOf(Stream(channelLogin = "late")), partial = false)
            assertTrue(vm.uiState.value.items.isEmpty())
            vm.updateStateForGeneration(3L, listOf(Stream(channelLogin = "live")), partial = true)
            assertFalse(vm.uiState.value.refreshFailed)
            assertEquals("live", vm.uiState.value.items.single().channelLogin)
        }
    }

    @Test
    fun pullKeepsRowsStableAcrossBatchesAndCacheExpiryUntilCompletion() {
        withPausedLoad { vm ->
            val streams = listOf("a", "b", "c").map { Stream(channelLogin = it) }
            vm.refresh()
            vm.updateStateForGeneration(1L, streams.take(2), partial = true)
            assertEquals(streams.take(2), vm.uiState.value.items)
            vm.refresh(isPullToRefresh = true)
            val refreshing = vm.uiState.value
            assertTrue(refreshing.isRefreshing)
            vm.updateStateForGeneration(2L, streams.takeLast(2), partial = true)
            assertEquals(refreshing, vm.uiState.value)
            vm.lastRefreshedAt = System.currentTimeMillis() - 46_000L
            vm.updateStateForGeneration(2L, streams.takeLast(2), partial = true)
            assertEquals(refreshing, vm.uiState.value)
            vm.updateStateForGeneration(2L, streams, partial = true)
            assertEquals(refreshing, vm.uiState.value)
            vm.updateStateForGeneration(2L, streams.take(1), partial = false)
            assertFalse(vm.uiState.value.isRefreshing)
            assertEquals("a", vm.uiState.value.items.single().channelLogin)
            vm.refresh(isPullToRefresh = true)
            vm.updateStateForGeneration(3L, emptyList(), partial = false)
            assertTrue(vm.uiState.value.showEmpty)
            vm.refresh()
            assertTrue(vm.uiState.value.items.isEmpty())
        }
    }

    @Test
    fun freshFollowedStreamsAppearImmediatelyAndPullDoesNotRestoreOlderRows() {
        cacheStream("current", 5_000L)
        withPausedLoad { vm ->
            vm.refresh()
            assertEquals("current", vm.uiState.value.items.single().channelLogin)
            cacheStream("older", 35_000L)
            vm.refresh(isPullToRefresh = true)
            assertEquals("current", vm.uiState.value.items.single().channelLogin)
            assertTrue(vm.uiState.value.isRefreshing)
        }
    }

    @Test
    fun followedStreamsViewModelNormalizesTagToggleSortsAndDetectsAccountSwitch() {
        val vm = followedStreamsViewModel()

        val s1 = Stream(channelId = "1", channelLogin = "alpha", viewerCount = 100, tags = listOf("Open-World"))
        val s2 = Stream(channelId = "2", channelLogin = "beta", viewerCount = 500, tags = listOf("FPS"))
        ReflectionHelpers.setField(vm, "allLoadedStreams", listOf(s1, s2))
        ReflectionHelpers.setField(vm, "loadedAccount", "acc-1")
        vm.lastRefreshedAt = System.currentTimeMillis()
        context.tokenPrefs().edit().putString(AppConstants.KICK_USER_ID, "acc-1").commit()

        vm.setSort(FollowedStreamsSortDialog.SORT_VIEWERS, persist = false)
        assertEquals(listOf("2", "1"), vm.uiState.value.items.map { it.channelId })

        // Adding "Open World" matches "Open-World", and toggling "Open-World" removes instead of duplicating.
        vm.toggleTagFilter("Open World")
        assertEquals(listOf("1"), vm.uiState.value.items.map { it.channelId })
        vm.toggleTagFilter("Open-World")
        assertTrue(vm.activeTags.value.isEmpty())
        assertEquals(listOf("2", "1"), vm.uiState.value.items.map { it.channelId })

        // Account switch within the 30s staleness window triggers refresh immediately.
        val currentState = vm.uiState.value.copy(hasLoadedOnce = true)
        ReflectionHelpers.getField<kotlinx.coroutines.flow.MutableStateFlow<FollowedStreamsViewModel.FollowedStreamsUiState>>(vm, "_uiState").value = currentState
        assertFalse(vm.maybeRefreshIfStale(minAgeMs = 30_000L))
        context.tokenPrefs().edit().putString(AppConstants.KICK_USER_ID, "acc-2").commit()
        assertTrue(vm.maybeRefreshIfStale(minAgeMs = 30_000L))
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun pagedListShowLoadResultDeduplicatesErrorAndTogglesRetryClickability() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java)
        controller.get().setTheme(R.style.BaseDarkTheme)
        controller.setup()
        val activity = controller.get()
        try {
            val host = FrameLayout(activity).apply { id = 43434 }
            activity.setContentView(host)
            val fragment = FakePagedListFragment()
            activity.supportFragmentManager.beginTransaction().add(host.id, fragment, "paged").commitNow()
            val binding = CommonRecyclerViewLayoutBinding.inflate(activity.layoutInflater, host, true)
            val adapter = object : PagingDataAdapter<String, RecyclerView.ViewHolder>(
                object : DiffUtil.ItemCallback<String>() {
                    override fun areItemsTheSame(oldItem: String, newItem: String) = oldItem == newItem
                    override fun areContentsTheSame(oldItem: String, newItem: String) = oldItem == newItem
                }
            ) {
                override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
                    object : RecyclerView.ViewHolder(View(parent.context)) {}
                override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) = Unit
            }

            val err1 = LoadState.Error(IOException("net"))
            fragment.triggerShowLoadResult(binding, adapter, err1, "Nothing here")
            assertEquals(activity.getString(R.string.load_failed_retry), binding.nothingHere.text.toString())
            assertTrue(binding.nothingHere.isClickable)

            // Transitioning back to NotLoading clears error state and restores empty text.
            fragment.triggerShowLoadResult(binding, adapter, LoadState.NotLoading(endOfPaginationReached = false), "Nothing here")
            assertEquals("Nothing here", binding.nothingHere.text.toString())
            assertFalse(binding.nothingHere.isClickable)
            assertNull(ReflectionHelpers.getField<LoadState.Error?>(fragment, "lastShownRefreshError"))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.R])
    fun settingAvailableGatesApi31AndPipSettingsByRuntimeCapabilities() {
        // On API 30 (R), API 31+ keys must be unavailable while API 28+ keys remain available.
        assertFalse(context.settingAvailable("action_open_supported_links"))
        assertFalse(context.settingAvailable(AppConstants.PLAYER_ROUNDED_CORNER_PADDING))
        assertTrue(context.settingAvailable(AppConstants.UI_DRAW_BEHIND_CUTOUTS))

        // PiP keys track PackageManager.FEATURE_PICTURE_IN_PICTURE.
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE, false)
        pipSettingKeys.forEach { key -> assertFalse(context.settingAvailable(key)) }
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE, true)
        pipSettingKeys.forEach { key -> assertTrue(context.settingAvailable(key)) }
    }
}
