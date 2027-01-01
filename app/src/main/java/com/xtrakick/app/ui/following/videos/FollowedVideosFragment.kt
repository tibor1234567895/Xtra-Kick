package com.xtrakick.app.ui.following.videos

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.coordinatorlayout.widget.CoordinatorLayout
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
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
    private var activeFailureMessage: Int? = null
    private var pendingAttachListener: View.OnAttachStateChangeListener? = null
    private var videosCollection: Job? = null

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
                vodId = video.vodId, videoUuid = video.uuid,
            ).show(childFragmentManager, null)
        }, viewModel::saveBookmark)
        setAdapter(binding.recyclerView, videosAdapter)
        initializeAdapter(binding, videosAdapter)
        binding.swipeRefresh.setOnRefreshListener { refreshContent() }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                try {
                    combine(viewModel.partialFailure, videosAdapter.loadStateFlow) { partial, state ->
                        resolveFollowedVideosFailureMessage(partial, state.refresh)
                    }.distinctUntilChanged().collectLatest { message ->
                        activeFailureMessage = message
                        syncFailureSnackbar()
                    }
                } finally {
                    dismissFailureSnackbar()
                }
            }
        }
    }

    override fun initialize() {
        if (isHidden || _binding == null) return
        viewModel.refreshIfFollowsChanged()
        viewModel.activateTab()
        if (videosCollection != null) return
        videosCollection = viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.videos.collectLatest { videosAdapter.submitData(it) } }
                launch { viewModel.bookmarks.collectLatest { videosAdapter.setBookmarksList(it) } }
                launch {
                    viewModel.positions.collectLatest {
                        videosAdapter.setVideoPositions(if (requireContext().prefs().getBoolean(AppConstants.PLAYER_USE_VIDEOPOSITIONS, true)) it else emptyList())
                    }
                }
            }
        }
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (hidden) {
            videosCollection?.cancel()
            videosCollection = null
            dismissFailureSnackbar()
        } else if (_binding != null) {
            initialize()
            syncFailureSnackbar()
        }
    }

    private fun syncFailureSnackbar() {
        val message = activeFailureMessage
        val root = _binding?.root
        if (message == null || root == null) {
            dismissFailureSnackbar()
            return
        }
        if (!isResumed || isHidden) {
            dismissFailureSnackbar()
            return
        }
        if (!root.isAttachedToWindow) {
            dismissFailureSnackbar()
            val listener = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    clearPendingAttachListener()
                    syncFailureSnackbar()
                }

                override fun onViewDetachedFromWindow(v: View) = Unit
            }
            pendingAttachListener = listener
            root.addOnAttachStateChangeListener(listener)
            return
        }
        if (!hasSuitableSnackbarParent(root)) {
            dismissFailureSnackbar()
            return
        }
        dismissFailureSnackbar()
        failureSnackbar = Snackbar.make(root, message, Snackbar.LENGTH_INDEFINITE)
            .setAction(R.string.retry) { refreshContent() }.also { it.show() }
    }

    private fun clearPendingAttachListener() {
        val listener = pendingAttachListener ?: return
        _binding?.root?.removeOnAttachStateChangeListener(listener)
        pendingAttachListener = null
    }

    private fun dismissFailureSnackbar() {
        clearPendingAttachListener()
        failureSnackbar?.dismiss()
        failureSnackbar = null
    }

    override fun refreshContent() {
        if (_binding == null) return
        activeFailureMessage = null
        dismissFailureSnackbar()
        requestScrollToTopOnNextRefresh()
        viewLifecycleOwner.lifecycleScope.launch {
            followSync.applyPendingNow()
            viewModel.refresh()
        }
    }

    override fun scrollToTop() { binding.recyclerView.scrollToPosition(0) }
    override fun onNetworkRestored() { videosAdapter.retry() }

    override fun onDestroyView() {
        videosCollection = null
        dismissFailureSnackbar()
        activeFailureMessage = null
        super.onDestroyView()
        _binding = null
    }
}

internal fun resolveFollowedVideosFailureMessage(partialFailure: Boolean, refreshState: LoadState): Int? = when {
    refreshState is LoadState.Error -> R.string.videos_load_failed
    partialFailure -> R.string.followed_videos_partial_failure
    else -> null
}

internal fun hasSuitableSnackbarParent(view: View): Boolean {
    var current: View? = view
    while (current != null) {
        if (current is CoordinatorLayout || current is FrameLayout) return true
        current = current.parent as? View
    }
    return false
}
