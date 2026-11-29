package com.xtrakick.app.ui.following.videos

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.paging.LoadState
import com.google.android.material.snackbar.Snackbar
import com.xtrakick.app.R
import com.xtrakick.app.databinding.CommonRecyclerViewLayoutBinding
import com.xtrakick.app.ui.common.PagedListFragment
import com.xtrakick.app.ui.common.Scrollable
import com.xtrakick.app.ui.common.VideosAdapter
import com.xtrakick.app.ui.download.DownloadDialog
import com.xtrakick.app.ui.following.KickFollowSync
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.prefs
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class FollowedVideosFragment : PagedListFragment(), Scrollable {
    @Inject lateinit var followSync: KickFollowSync
    private val viewModel: FollowedVideosViewModel by viewModels()
    private var _binding: CommonRecyclerViewLayoutBinding? = null
    private val binding get() = _binding!!
    private lateinit var videosAdapter: VideosAdapter
    private var failureSnackbar: Snackbar? = null

    override var enableNetworkCheck = false

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = CommonRecyclerViewLayoutBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        videosAdapter = VideosAdapter(this, { video ->
            DownloadDialog.newInstance(
                id = video.id, title = video.title, uploadDate = video.uploadDate, duration = video.duration,
                videoType = video.type, animatedPreviewUrl = video.animatedPreviewURL,
                channelId = video.channelId, channelLogin = video.channelLogin, channelName = video.channelName,
                channelLogo = video.channelLogo, thumbnail = video.thumbnail,
                gameId = video.gameId, gameSlug = video.gameSlug, gameName = video.gameName,
            ).show(childFragmentManager, null)
        }, viewModel::saveBookmark)
        setAdapter(binding.recyclerView, videosAdapter)
        initializeAdapter(binding, videosAdapter)
        binding.swipeRefresh.setOnRefreshListener { refreshContent() }
        viewLifecycleOwner.lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.videos.collectLatest { videosAdapter.submitData(it) } }
                launch { viewModel.bookmarks.collectLatest { videosAdapter.setBookmarksList(it) } }
                launch {
                    viewModel.positions.collectLatest {
                        videosAdapter.setVideoPositions(if (requireContext().prefs().getBoolean(AppConstants.PLAYER_USE_VIDEOPOSITIONS, true)) it else emptyList())
                    }
                }
                launch {
                    viewModel.partialFailure.collectLatest { partial ->
                        if (partial) showFailure(R.string.followed_videos_partial_failure) else failureSnackbar?.dismiss()
                    }
                }
                launch {
                    videosAdapter.loadStateFlow.collectLatest { state ->
                        if (state.refresh is LoadState.Error) showFailure(R.string.videos_load_failed)
                    }
                }
            }
        }
    }

    override fun initialize() {
        viewModel.refreshIfFollowsChanged()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && _binding != null) viewModel.refreshIfFollowsChanged()
    }

    private fun showFailure(message: Int) {
        failureSnackbar?.dismiss()
        failureSnackbar = Snackbar.make(binding.root, message, Snackbar.LENGTH_INDEFINITE)
            .setAction(R.string.retry) { refreshContent() }.also { it.show() }
    }

    override fun refreshContent() {
        if (_binding == null) return
        failureSnackbar?.dismiss()
        requestScrollToTopOnNextRefresh()
        viewLifecycleOwner.lifecycleScope.launch {
            followSync.applyPendingNow()
            viewModel.refresh()
        }
    }

    override fun scrollToTop() { binding.recyclerView.scrollToPosition(0) }
    override fun onNetworkRestored() { videosAdapter.retry() }

    override fun onDestroyView() {
        failureSnackbar?.dismiss()
        failureSnackbar = null
        super.onDestroyView()
        _binding = null
    }
}
