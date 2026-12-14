package com.xtrakick.app.ui.common

import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.paging.LoadState
import androidx.paging.PagingDataAdapter
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import androidx.room.Room
import com.xtrakick.app.R
import com.xtrakick.app.databinding.CommonRecyclerViewLayoutBinding
import com.xtrakick.app.databinding.SortBarBinding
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
import com.xtrakick.app.util.tokenPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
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

    @Test
    fun followedStreamsViewModelNormalizesTagToggleSortsAndDetectsAccountSwitch() {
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
        val vm = FollowedStreamsViewModel(context, localFollows, followedRepo, sortRepo)

        val s1 = Stream(channelId = "1", channelLogin = "alpha", viewerCount = 100, tags = listOf("Open-World"))
        val s2 = Stream(channelId = "2", channelLogin = "beta", viewerCount = 500, tags = listOf("FPS"))
        ReflectionHelpers.setField(vm, "allLoadedStreams", listOf(s1, s2))
        ReflectionHelpers.setField(vm, "loadedAccount", "acc-1")
        ReflectionHelpers.setField(vm, "lastRefreshedAt", System.currentTimeMillis())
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
