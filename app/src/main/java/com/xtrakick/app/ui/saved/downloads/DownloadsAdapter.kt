package com.xtrakick.app.ui.saved.downloads

import android.content.ContentResolver
import android.text.format.DateUtils
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.appcompat.widget.PopupMenu
import androidx.core.net.toUri
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.navigation.fragment.findNavController
import androidx.paging.PagingDataAdapter
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import coil3.imageLoader
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.crossfade
import coil3.request.target
import coil3.request.transformations
import coil3.transform.CircleCropTransformation
import com.xtrakick.app.R
import com.xtrakick.app.databinding.FragmentDownloadsListItemBinding
import com.xtrakick.app.model.ui.OfflineVideo
import com.xtrakick.app.ui.channel.ChannelPagerFragmentDirections
import com.xtrakick.app.ui.game.GameMediaFragmentDirections
import com.xtrakick.app.ui.game.GamePagerFragmentDirections
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.KickApiHelper
import com.xtrakick.app.util.prefs
import java.io.File
import kotlin.math.min

class DownloadsAdapter(
    private val fragment: Fragment,
    private val checkDownloadStatus: (OfflineVideo) -> Unit,
    private val stopDownload: (OfflineVideo) -> Unit,
    private val resumeDownload: (OfflineVideo) -> Unit,
    private val convertVideo: (OfflineVideo) -> Unit,
    private val moveVideo: (OfflineVideo) -> Unit,
    private val updateChatUrl: (OfflineVideo) -> Unit,
    private val redownloadChat: (OfflineVideo) -> Unit,
    private val shareVideo: (OfflineVideo) -> Unit,
    private val openInFolder: (OfflineVideo) -> Unit,
    private val deleteVideo: (OfflineVideo) -> Unit,
    private val openVideo: (OfflineVideo, () -> Boolean) -> Unit,
) : PagingDataAdapter<OfflineVideo, DownloadsAdapter.PagingViewHolder>(
    object : DiffUtil.ItemCallback<OfflineVideo>() {
        override fun areItemsTheSame(oldItem: OfflineVideo, newItem: OfflineVideo): Boolean {
            return oldItem.id == newItem.id
        }

        override fun areContentsTheSame(oldItem: OfflineVideo, newItem: OfflineVideo): Boolean {
            return false //bug, oldItem and newItem are sometimes the same
        }
    }) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PagingViewHolder {
        val binding = FragmentDownloadsListItemBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return PagingViewHolder(binding, fragment)
    }

    override fun onBindViewHolder(holder: PagingViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    inner class PagingViewHolder(
        private val binding: FragmentDownloadsListItemBinding,
        private val fragment: Fragment,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: OfflineVideo?) {
            with(binding) {
                if (item != null) {
                    val context = fragment.requireContext()
                    val channelListener: (View) -> Unit = {
                        fragment.findNavController().navigate(
                            ChannelPagerFragmentDirections.actionGlobalChannelPagerFragment(
                                channelId = item.channelId,
                                channelLogin = item.channelLogin,
                                channelName = item.channelName,
                                channelLogo = item.channelLogo,
                                updateLocal = true
                            )
                        )
                    }
                    val gameListener: (View) -> Unit = {
                        val resolvedSlug = KickApiHelper.resolveEffectiveCategorySlug(item.gameSlug, item.gameName)
                        val resolvedId = KickApiHelper.sanitizeGameId(item.gameId, resolvedSlug)
                        fragment.findNavController().navigate(
                            if (context.prefs().getBoolean(AppConstants.UI_GAMEPAGER, true)) {
                                GamePagerFragmentDirections.actionGlobalGamePagerFragment(
                                    gameId = resolvedId,
                                    gameSlug = resolvedSlug,
                                    gameName = item.gameName
                                )
                            } else {
                                GameMediaFragmentDirections.actionGlobalGameMediaFragment(
                                    gameId = resolvedId,
                                    gameSlug = resolvedSlug,
                                    gameName = item.gameName
                                )
                            }
                        )
                    }
                    root.setOnClickListener {
                        openVideo(item) {
                            val position = bindingAdapterPosition
                            position in 0 until itemCount && peek(position)?.let { row ->
                                row.id == item.id && row.url == item.url && row.status == item.status
                            } == true && root.isAttachedToWindow
                        }
                    }
                    root.setOnLongClickListener { deleteVideo(item); true }
                    fragment.requireContext().imageLoader.enqueue(
                        ImageRequest.Builder(fragment.requireContext()).apply {
                            data(item.thumbnail)
                            diskCachePolicy(CachePolicy.DISABLED)
                            crossfade(true)
                            target(thumbnail)
                        }.build()
                    )
                    item.uploadDate?.let {
                        date.visibility = View.VISIBLE
                        date.text = context.getString(R.string.uploaded_date, KickApiHelper.formatTime(context, it))
                    } ?: run {
                        date.visibility = View.GONE
                    }
                    if (item.downloadDate != null) {
                        downloadDate.visibility = View.VISIBLE
                        downloadDate.text = context.getString(R.string.download_added_date, KickApiHelper.formatTime(context, item.downloadDate))
                    } else {
                        downloadDate.visibility = View.GONE
                    }
                    if (item.type != null) {
                        val text = KickApiHelper.getType(context, item.type)
                        if (text != null) {
                            type.visibility = View.VISIBLE
                            type.text = text
                        } else {
                            type.visibility = View.GONE
                        }
                    } else {
                        type.visibility = View.GONE
                    }
                    if (item.channelLogo != null) {
                        userImage.visibility = View.VISIBLE
                        fragment.requireContext().imageLoader.enqueue(
                            ImageRequest.Builder(fragment.requireContext()).apply {
                                data(item.channelLogo)
                                memoryCacheKey("${item.channelLogo}:${File(item.channelLogo!!).lastModified()}")
                                diskCachePolicy(CachePolicy.DISABLED)
                                if (context.prefs().getBoolean(AppConstants.UI_ROUNDUSERIMAGE, true)) {
                                    transformations(CircleCropTransformation())
                                }
                                crossfade(true)
                                target(userImage)
                            }.build()
                        )
                        userImage.setOnClickListener(channelListener)
                    } else {
                        userImage.visibility = View.GONE
                    }
                    val effectiveChannelName = item.channelName ?: item.channelLogin
                    if (effectiveChannelName != null) {
                        username.visibility = View.VISIBLE
                        username.text = if (item.channelLogin != null && item.channelName != null && !item.channelLogin.equals(item.channelName, true)) {
                            when (context.prefs().getString(AppConstants.UI_NAME_DISPLAY, "1")) {
                                "0" -> "${item.channelName}(${item.channelLogin})"
                                "1" -> item.channelName
                                else -> item.channelLogin
                            }
                        } else {
                            effectiveChannelName
                        }
                        username.setOnClickListener(channelListener)
                    } else {
                        username.visibility = View.GONE
                        username.setOnClickListener(null)
                    }
                    item.name?.let {
                        title.visibility = View.VISIBLE
                        title.text = it.trim()
                    } ?: run {
                        title.visibility = View.GONE
                    }
                    val effectiveGameName = item.gameName ?: item.gameSlug
                    if (effectiveGameName != null) {
                        gameName.visibility = View.VISIBLE
                        gameName.text = effectiveGameName
                        gameName.setOnClickListener(gameListener)
                    } else {
                        gameName.visibility = View.GONE
                        gameName.setOnClickListener(null)
                    }
                    item.duration?.let { itemDuration ->
                        duration.visibility = View.VISIBLE
                        duration.text = DateUtils.formatElapsedTime(itemDuration / 1000L)
                        item.sourceStartPosition?.let { sourceStartPosition ->
                            sourceStart.visibility = View.VISIBLE
                            sourceStart.text = context.getString(R.string.source_vod_start, DateUtils.formatElapsedTime(sourceStartPosition / 1000L))
                            sourceEnd.visibility = View.VISIBLE
                            sourceEnd.text = context.getString(R.string.source_vod_end, DateUtils.formatElapsedTime((sourceStartPosition + itemDuration) / 1000L))
                        } ?: run {
                            sourceStart.visibility = View.GONE
                            sourceEnd.visibility = View.GONE
                        }
                        if (context.prefs().getBoolean(AppConstants.PLAYER_USE_VIDEOPOSITIONS, true) && item.lastWatchPosition != null && itemDuration > 0L) {
                            progressBar.progress = (item.lastWatchPosition!!.toFloat() / itemDuration * 100).toInt()
                            progressBar.visibility = View.VISIBLE
                        } else {
                            progressBar.visibility = View.GONE
                        }
                    } ?: run {
                        duration.visibility = View.GONE
                        sourceStart.visibility = View.GONE
                        sourceEnd.visibility = View.GONE
                        progressBar.visibility = View.GONE
                    }
                    if (sourceEnd.isVisible && sourceStart.isVisible) {
                        val params = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        )
                        val margin = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 5f, context.resources.displayMetrics).toInt()
                        params.setMargins(0, margin, 0, 0)
                        sourceEnd.layoutParams = params
                    }
                    if (type.isVisible && (sourceStart.isVisible || sourceEnd.isVisible)) {
                        val params = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        )
                        val margin = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 5f, context.resources.displayMetrics).toInt()
                        params.setMargins(0, margin, 0, 0)
                        type.layoutParams = params
                    }
                    options.setOnClickListener {
                        PopupMenu(context, it).apply {
                            inflate(R.menu.offline_item)
                            when (item.status) {
                                OfflineVideo.STATUS_DOWNLOADING, OfflineVideo.STATUS_BLOCKED, OfflineVideo.STATUS_QUEUED, OfflineVideo.STATUS_QUEUED_WIFI, OfflineVideo.STATUS_WAITING_FOR_STREAM -> {
                                    menu.findItem(R.id.stopDownload).isVisible = true
                                }
                                OfflineVideo.STATUS_PAUSED, OfflineVideo.STATUS_FAILED, OfflineVideo.STATUS_PENDING -> {
                                    if (item.live) {
                                        menu.findItem(R.id.stopDownload).isVisible = true
                                    }
                                    menu.findItem(R.id.resumeDownload).isVisible = true
                                }
                                else -> {
                                    menu.findItem(R.id.moveVideo).apply {
                                        isVisible = true
                                        title = context.getString(
                                            if (item.url?.toUri()?.scheme == ContentResolver.SCHEME_CONTENT) {
                                                R.string.move_to_app_storage
                                            } else {
                                                R.string.move_to_shared_storage
                                            }
                                        )
                                    }
                                    if (item.url?.endsWith(".m3u8") == true) {
                                        menu.findItem(R.id.convertVideo).isVisible = true
                                    }
                                    menu.findItem(R.id.updateChatUrl).isVisible = true
                                    if (!item.live) {
                                        menu.findItem(R.id.redownloadChat).isVisible = true
                                    }
                                    if (item.url?.toUri()?.scheme == ContentResolver.SCHEME_CONTENT) {
                                        menu.findItem(R.id.shareVideo).isVisible = true
                                    }
                                    if (item.url != null) {
                                        menu.findItem(R.id.openInFolder).isVisible = true
                                    }
                                }
                            }
                            setOnMenuItemClickListener {
                                when (it.itemId) {
                                    R.id.stopDownload -> stopDownload(item)
                                    R.id.resumeDownload -> resumeDownload(item)
                                    R.id.convertVideo -> convertVideo(item)
                                    R.id.moveVideo -> moveVideo(item)
                                    R.id.updateChatUrl -> updateChatUrl(item)
                                    R.id.redownloadChat -> redownloadChat(item)
                                    R.id.shareVideo -> shareVideo(item)
                                    R.id.openInFolder -> openInFolder(item)
                                    R.id.delete -> deleteVideo(item)
                                    else -> menu.close()
                                }
                                true
                            }
                            show()
                        }
                    }
                    if (item.status == OfflineVideo.STATUS_DOWNLOADED) {
                        val chatIssue = when {
                            item.chatProgress == OfflineVideo.CHAT_UNAVAILABLE -> R.string.chat_replay_unavailable
                            item.chatProgress == OfflineVideo.CHAT_FAILED -> R.string.chat_download_failed
                            item.downloadChat && !item.live && item.chatProgress < item.maxChatProgress -> R.string.chat_download_incomplete
                            else -> null
                        }
                        status.visibility = if (chatIssue == null) View.GONE else View.VISIBLE
                        chatDownloadProgress.visibility = View.GONE
                        downloadProgress.text = chatIssue?.let { context.getString(it) }
                    } else {
                        val videoPercent = if (item.maxProgress > 0) {
                            ((item.progress.toFloat() / item.maxProgress) * 100f).toInt().coerceIn(0, 100)
                        } else {
                            0
                        }
                        val chatPercent = if (item.maxChatProgress > 0) {
                            min(((item.chatProgress.toFloat() / item.maxChatProgress) * 100f).toInt(), 100).coerceAtLeast(0)
                        } else {
                            0
                        }
                        val chatText = when {
                            item.chatProgress == OfflineVideo.CHAT_UNAVAILABLE ->
                                context.getString(R.string.chat_replay_unavailable)
                            item.chatProgress == OfflineVideo.CHAT_FAILED ->
                                context.getString(R.string.chat_download_failed)
                            item.maxChatProgress >= 2 && item.chatProgress == item.maxChatProgress - 1 ->
                                context.getString(R.string.chat_finalizing)
                            else ->
                                context.getString(R.string.chat_downloading_progress, chatPercent)
                        }
                        val videoComplete = item.maxProgress > 0 && item.progress >= item.maxProgress
                        val chatPending = item.downloadChat && item.chatProgress < item.maxChatProgress
                        downloadProgress.text = when (item.status) {
                            OfflineVideo.STATUS_DOWNLOADING -> {
                                if (!item.live && videoComplete && chatPending) {
                                    chatText
                                } else if (item.live) {
                                    context.getString(R.string.downloading)
                                } else if (item.bytes > 0) {
                                    context.getString(R.string.video_download_size_progress, videoPercent, item.bytes / 1_000_000.0)
                                } else {
                                    context.getString(R.string.downloading_progress, videoPercent)
                                }
                            }
                            OfflineVideo.STATUS_PAUSED -> context.getString(R.string.download_paused)
                            OfflineVideo.STATUS_FAILED -> context.getString(R.string.download_failed)
                            OfflineVideo.STATUS_MOVING -> context.getString(R.string.download_moving, videoPercent)
                            OfflineVideo.STATUS_DELETING, OfflineVideo.STATUS_DELETING_COMPLETED ->
                                context.getString(R.string.download_deleting, videoPercent)
                            OfflineVideo.STATUS_CONVERTING -> context.getString(R.string.download_converting, videoPercent)
                            OfflineVideo.STATUS_BLOCKED -> context.getString(R.string.download_queued)
                            OfflineVideo.STATUS_QUEUED -> context.getString(R.string.download_queued)
                            OfflineVideo.STATUS_QUEUED_WIFI -> context.getString(R.string.download_blocked_wifi)
                            OfflineVideo.STATUS_WAITING_FOR_STREAM -> context.getString(R.string.download_waiting_for_stream)
                            else -> context.getString(R.string.download_pending)
                        }
                        if (item.downloadChat && item.status == OfflineVideo.STATUS_DOWNLOADING && !item.live && item.progress < item.maxProgress) {
                            chatDownloadProgress.visibility = View.VISIBLE
                            chatDownloadProgress.text = chatText
                        } else {
                            chatDownloadProgress.visibility = View.GONE
                        }
                        status.visibility = View.VISIBLE
                        val active = when (item.status) {
                            OfflineVideo.STATUS_PENDING -> !item.live
                            OfflineVideo.STATUS_DOWNLOADING, OfflineVideo.STATUS_BLOCKED,
                            OfflineVideo.STATUS_QUEUED, OfflineVideo.STATUS_QUEUED_WIFI,
                            OfflineVideo.STATUS_WAITING_FOR_STREAM -> true
                            else -> false
                        }
                        if (active) {
                            checkDownloadStatus(item)
                        }
                    }
                }
            }
        }
    }
}
