package com.xtrakick.app.ui.channel.clips

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.navArgs
import androidx.paging.PagingDataAdapter
import androidx.recyclerview.widget.RecyclerView
import com.xtrakick.app.R
import com.xtrakick.app.databinding.CommonRecyclerViewLayoutBinding
import com.xtrakick.app.databinding.SortBarBinding
import com.xtrakick.app.model.ui.Clip
import com.xtrakick.app.model.ui.SortChannel
import com.xtrakick.app.ui.channel.ChannelPagerFragmentArgs
import com.xtrakick.app.ui.common.ClipsAdapter
import com.xtrakick.app.ui.common.FragmentHost
import com.xtrakick.app.ui.common.PagedListFragment
import com.xtrakick.app.ui.common.Scrollable
import com.xtrakick.app.ui.common.Sortable
import com.xtrakick.app.ui.common.VideosSortDialog
import com.xtrakick.app.ui.download.DownloadDialog
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

@AndroidEntryPoint
class ChannelClipsFragment : PagedListFragment(), Scrollable, Sortable, VideosSortDialog.OnFilter {

    private var _binding: CommonRecyclerViewLayoutBinding? = null
    private val binding get() = _binding!!
    private val args: ChannelPagerFragmentArgs by navArgs()
    private val viewModel: ChannelClipsViewModel by viewModels()
    private lateinit var pagingAdapter: PagingDataAdapter<Clip, out RecyclerView.ViewHolder>

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = CommonRecyclerViewLayoutBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val showDialog: (Clip) -> Unit = {
            DownloadDialog.newInstance(
                clipId = it.id,
                title = it.title,
                uploadDate = it.uploadDate,
                duration = it.duration,
                videoId = it.videoId,
                vodOffset = it.vodOffset,
                channelId = it.channelId,
                channelLogin = it.channelLogin,
                channelName = it.channelName,
                channelLogo = it.channelLogo,
                thumbnail = it.thumbnail,
                gameId = it.gameId,
                gameSlug = it.gameSlug,
                gameName = it.gameName,
            ).show(childFragmentManager, null)
        }
        pagingAdapter = ClipsAdapter(this, showDialog, showChannel = false, showGame = true)
        setAdapter(binding.recyclerView, pagingAdapter)
        ViewCompat.setOnApplyWindowInsetsListener(view) { _, windowInsets ->
            if (activity?.findViewById<LinearLayout>(R.id.navBarContainer)?.isVisible == false) {
                val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
                binding.recyclerView.updatePadding(bottom = insets.bottom)
            }
            WindowInsetsCompat.CONSUMED
        }
    }

    override fun initialize() {
        viewLifecycleOwner.lifecycleScope.launch {
            if (viewModel.filter.value == null) {
                val sortValues = args.channelId?.let { viewModel.getSortChannel(it) }
                val defaults = viewModel.getSortChannel("default")
                viewModel.setFilter(
                    sort = sortValues?.clipSort ?: defaults?.clipSort,
                    period = sortValues?.clipPeriod ?: defaults?.clipPeriod,
                )
            }
            // Recompute every time so the sort bar follows app-locale changes
            viewModel.sortText.value = getString(
                R.string.sort_and_period,
                getString(
                    when (viewModel.sort) {
                        VideosSortDialog.SORT_TIME -> R.string.clip_sort_date
                        VideosSortDialog.SORT_DURATION -> R.string.clip_sort_duration
                        else -> R.string.view_count
                    }
                ),
                getString(
                    when (viewModel.period) {
                        VideosSortDialog.PERIOD_DAY -> R.string.today
                        VideosSortDialog.PERIOD_WEEK -> R.string.this_week
                        VideosSortDialog.PERIOD_MONTH -> R.string.this_month
                        VideosSortDialog.PERIOD_ALL -> R.string.all_time
                        else -> R.string.this_week
                    }
                )
            )
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.flow.collectLatest { pagingData ->
                    pagingAdapter.submitData(pagingData)
                }
            }
        }
        initializeAdapter(binding, pagingAdapter)
    }

    override fun setupSortBar(sortBar: SortBarBinding, scope: CoroutineScope) {
        sortBar.root.visibility = View.VISIBLE
        sortBar.root.setOnClickListener {
            scope.launch {
                VideosSortDialog.newInstance(
                    sort = viewModel.sort,
                    period = viewModel.period,
                    saved = args.channelId?.let { viewModel.getSortChannel(it) }
                        ?.let { it.clipSort != null || it.clipPeriod != null } == true
                ).show(childFragmentManager, null)
            }
        }
        scope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.sortText.collectLatest {
                    sortBar.sortText.text = it
                }
            }
        }
    }

    override fun onChange(sort: String, sortText: CharSequence, period: String, periodText: CharSequence, type: String, typeText: CharSequence, languages: Array<String>, changed: Boolean, saveSort: Boolean, saveDefault: Boolean) {
        if ((parentFragment as? FragmentHost)?.currentFragment == this) {
            viewLifecycleOwner.lifecycleScope.launch {
                if (changed) {
                    binding.scrollTop.visibility = View.GONE
                    viewModel.setFilter(sort, period)
                    viewModel.sortText.value = getString(R.string.sort_and_period, sortText, periodText)
                }
                if (saveSort) {
                    args.channelId?.let { id ->
                        val item = viewModel.getSortChannel(id)?.apply {
                            clipSort = sort
                            clipPeriod = period
                        } ?: SortChannel(
                            id = id,
                            clipSort = sort,
                            clipPeriod = period
                        )
                        viewModel.saveSortChannel(item)
                    }
                }
                if (saveDefault) {
                    val item = viewModel.getSortChannel("default")?.apply {
                        clipSort = sort
                        clipPeriod = period
                    } ?: SortChannel(
                        id = "default",
                        clipSort = sort,
                        clipPeriod = period
                    )
                    viewModel.saveSortChannel(item)
                }
            }
        }
    }

    override fun deleteSavedSort() {
        if ((parentFragment as? FragmentHost)?.currentFragment == this) {
            viewLifecycleOwner.lifecycleScope.launch {
                args.channelId?.let { viewModel.getSortChannel(it) }?.let { viewModel.deleteSortChannel(it) }
            }
        }
    }

    override fun scrollToTop() {
        binding.recyclerView.scrollToPosition(0)
    }

    override fun onNetworkRestored() {
        pagingAdapter.retry()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
