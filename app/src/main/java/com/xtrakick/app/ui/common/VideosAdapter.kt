package com.xtrakick.app.ui.common

import android.content.Intent
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.widget.PopupMenu
import androidx.fragment.app.Fragment
import androidx.navigation.fragment.findNavController
import androidx.paging.PagingDataAdapter
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import coil3.asDrawable
import coil3.imageLoader
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.crossfade
import coil3.request.target
import coil3.request.transformations
import coil3.transform.CircleCropTransformation
import com.xtrakick.app.R
import com.xtrakick.app.databinding.FragmentVideosListItemBinding
import com.xtrakick.app.model.VideoPosition
import com.xtrakick.app.model.ui.Bookmark
import com.xtrakick.app.model.ui.Video
import com.xtrakick.app.ui.channel.ChannelPagerFragmentDirections
import com.xtrakick.app.ui.game.GameMediaFragmentDirections
import com.xtrakick.app.ui.game.GamePagerFragmentDirections
import com.xtrakick.app.ui.main.MainActivity
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.KickApiHelper
import com.xtrakick.app.util.prefs

internal fun sameVideoContent(a: Video, b: Video): Boolean =
    a.id == b.id &&
        a.channelId == b.channelId &&
        a.channelLogin == b.channelLogin &&
        a.channelName == b.channelName &&
        a.title == b.title &&
        a.uploadDate == b.uploadDate &&
        a.thumbnailUrl == b.thumbnailUrl &&
        a.viewCount == b.viewCount &&
        a.duration == b.duration &&
        a.source == b.source && a.url == b.url && a.type == b.type &&
        a.gameId == b.gameId && a.gameSlug == b.gameSlug && a.gameName == b.gameName &&
        a.profileImageUrl == b.profileImageUrl && a.animatedPreviewURL == b.animatedPreviewURL &&
        a.uuid == b.uuid && a.slug == b.slug && a.vodId == b.vodId && a.isLive == b.isLive &&
        a.videoRecordId == b.videoRecordId && a.startedAt == b.startedAt

class VideosAdapter(
    private val fragment: Fragment,
    private val showDownloadDialog: (Video) -> Unit,
    private val saveBookmark: (Video) -> Unit,
    private val showGame: Boolean = true,
    private val showChannel: Boolean = true,
) : PagingDataAdapter<Video, VideosAdapter.PagingViewHolder>(
    object : DiffUtil.ItemCallback<Video>() {
        override fun areItemsTheSame(oldItem: Video, newItem: Video): Boolean =
            oldItem.id == newItem.id && oldItem.source == newItem.source

        override fun areContentsTheSame(oldItem: Video, newItem: Video): Boolean =
            sameVideoContent(oldItem, newItem)
    }) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PagingViewHolder {
        val binding = FragmentVideosListItemBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return PagingViewHolder(binding, fragment, showGame, showChannel)
    }

    override fun onBindViewHolder(holder: PagingViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    private var positionsById: Map<String, VideoPosition> = emptyMap()

    fun setVideoPositions(positions: List<VideoPosition>) {
        val previous = positionsById
        positionsById = VideoPosition.index(positions)
        if (positionsById == previous) return
        for (index in 0 until itemCount) {
            val item = peek(index) ?: continue
            val oldPosition = VideoPosition.findPosition(previous, item.id, item.uuid, item.videoRecordId)
            val newPosition = VideoPosition.findPosition(positionsById, item.id, item.uuid, item.videoRecordId)
            if (oldPosition != newPosition) notifyItemChanged(index)
        }
    }

    private var bookmarks: List<Bookmark>? = null

    fun setBookmarksList(list: List<Bookmark>) {
        this.bookmarks = list
    }

    inner class PagingViewHolder(
        private val binding: FragmentVideosListItemBinding,
        private val fragment: Fragment,
        private val showGame: Boolean,
        private val showChannel: Boolean,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: Video?) {
            with(binding) {
                if (item != null) {
                    val context = fragment.requireContext()
                    val durationSeconds = item.duration?.takeUnless { item.isLive }?.let { KickApiHelper.getDuration(it) }?.takeIf { it > 0L }
                    val progressDurationSeconds = durationSeconds ?: item.startedAt?.takeIf { item.isLive }
                        ?.let(KickApiHelper::parseIso8601DateUTC)
                        ?.let { (System.currentTimeMillis() - it) / 1000L }?.takeIf { it > 0L }
                    val position = VideoPosition.findPosition(positionsById, item.id, item.uuid, item.videoRecordId)
                    root.setOnClickListener {
                        val resume = position?.takeIf {
                            item.isLive && it > 0L && context.prefs().getBoolean(AppConstants.PLAYER_USE_VIDEOPOSITIONS, true)
                        }
                        (fragment.activity as MainActivity).startVideo(item, resume)
                    }
                    root.setOnLongClickListener { showDownloadDialog(item); true }
                    loadThumbnail(item.thumbnail, item.channelLogo)
                    if (item.uploadDate != null) {
                        val text = KickApiHelper.formatTimeString(context, item.uploadDate)
                        if (text != null) {
                            date.visibility = View.VISIBLE
                            date.text = text
                        } else {
                            date.visibility = View.GONE
                        }
                    } else {
                        date.visibility = View.GONE
                    }
                    if (item.viewCount != null) {
                        views.visibility = View.VISIBLE
                        val count = item.viewCount
                        views.text = context.resources.getQuantityString(
                            R.plurals.views,
                            count,
                            KickApiHelper.formatCount(count, context.prefs().getBoolean(AppConstants.UI_TRUNCATEVIEWCOUNT, true))
                        )
                    } else {
                        views.visibility = View.GONE
                    }
                    if (durationSeconds != null) {
                        duration.visibility = View.VISIBLE
                        duration.text = DateUtils.formatElapsedTime(durationSeconds)
                    } else {
                        duration.visibility = View.GONE
                    }
                    val typeLabel = if (item.isLive) context.getString(R.string.live) else KickApiHelper.getType(context, item.type)
                    if (typeLabel != null) {
                        type.visibility = View.VISIBLE
                        type.text = typeLabel
                    } else {
                        type.visibility = View.GONE
                    }
                    if (position != null && progressDurationSeconds != null) {
                        progressBar.progress = (position / (progressDurationSeconds * 10)).coerceIn(0L, 100L).toInt()
                        progressBar.visibility = View.VISIBLE
                    } else {
                        progressBar.visibility = View.GONE
                    }
                    if (showChannel) {
                        val channelListener: (View) -> Unit = {
                            fragment.findNavController().navigate(
                                ChannelPagerFragmentDirections.actionGlobalChannelPagerFragment(
                                    channelId = item.channelId,
                                    channelLogin = item.channelLogin,
                                    channelName = item.channelName,
                                    channelLogo = item.channelLogo,
                                )
                            )
                        }
                        if (item.channelLogo != null) {
                            userImage.visibility = View.VISIBLE
                            fragment.requireContext().imageLoader.enqueue(
                                ImageRequest.Builder(fragment.requireContext()).apply {
                                    data(item.channelLogo)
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
                    } else {
                        userImage.visibility = View.GONE
                        username.visibility = View.GONE
                    }
                    if (item.title != null && item.title != "") {
                        title.visibility = View.VISIBLE
                        title.text = item.title.trim()
                    } else {
                        title.visibility = View.GONE
                    }
                    val effectiveGameName = item.gameName ?: item.gameSlug
                    if (showGame && effectiveGameName != null) {
                        val gameListener: (View) -> Unit = {
                            val resolvedSlug = KickApiHelper.resolveEffectiveCategorySlug(item.gameSlug, effectiveGameName)
                            val resolvedId = KickApiHelper.sanitizeGameId(item.gameId, resolvedSlug)
                            fragment.findNavController().navigate(
                                if (context.prefs().getBoolean(AppConstants.UI_GAMEPAGER, true)) {
                                    GamePagerFragmentDirections.actionGlobalGamePagerFragment(
                                        gameId = resolvedId,
                                        gameSlug = resolvedSlug,
                                        gameName = effectiveGameName
                                    )
                                } else {
                                    GameMediaFragmentDirections.actionGlobalGameMediaFragment(
                                        gameId = resolvedId,
                                        gameSlug = resolvedSlug,
                                        gameName = effectiveGameName
                                    )
                                }
                            )
                        }
                        gameName.visibility = View.VISIBLE
                        gameName.text = effectiveGameName
                        gameName.setOnClickListener(gameListener)
                    } else {
                        gameName.visibility = View.GONE
                        gameName.setOnClickListener(null)
                    }
                    options.setOnClickListener { it ->
                        PopupMenu(context, it).apply {
                            inflate(R.menu.media_item)
                            if (!item.id.isNullOrBlank()) {
                                menu.findItem(R.id.bookmark).isVisible = true
                                if (bookmarks?.find { it.videoId == item.id } != null) {
                                    menu.findItem(R.id.bookmark).title = context.getString(R.string.remove_bookmark)
                                } else {
                                    menu.findItem(R.id.bookmark).title = context.getString(R.string.add_bookmark)
                                }
                            }
                            setOnMenuItemClickListener {
                                when (it.itemId) {
                                    R.id.download -> showDownloadDialog(item)
                                    R.id.bookmark -> saveBookmark(item)
                                    R.id.share -> {
                                        val shareId = item.uuid ?: item.slug ?: item.id
                                        val channelLogin = item.channelLogin?.takeIf { it.isNotBlank() }
                                        val shareUrl = when {
                                            !shareId.isNullOrBlank() && channelLogin != null -> "https://kick.com/$channelLogin/videos/$shareId"
                                            !shareId.isNullOrBlank() -> "https://kick.com/videos/$shareId"
                                            channelLogin != null -> "https://kick.com/$channelLogin"
                                            else -> null
                                        }
                                        if (shareUrl != null) {
                                            context.startActivity(Intent.createChooser(Intent().apply {
                                                action = Intent.ACTION_SEND
                                                putExtra(Intent.EXTRA_TEXT, shareUrl)
                                                item.title?.let {
                                                    putExtra(Intent.EXTRA_TITLE, it)
                                                }
                                                type = "text/plain"
                                            }, null))
                                        }
                                    }
                                    else -> menu.close()
                                }
                                true
                            }
                            show()
                        }
                    }
                }
            }
        }

        private fun loadThumbnail(url: String?, fallbackUrl: String?) {
            val context = fragment.requireContext()
            val imageView = binding.thumbnail
            if (url.isNullOrBlank()) {
                if (!fallbackUrl.isNullOrBlank()) {
                    loadThumbnailFallback(fallbackUrl)
                } else {
                    imageView.setImageDrawable(null)
                }
                return
            }
            context.imageLoader.enqueue(
                ImageRequest.Builder(context).apply {
                    data(url)
                    diskCachePolicy(CachePolicy.DISABLED)
                    crossfade(true)
                    target(
                        onStart = { placeholder ->
                            imageView.setImageDrawable(placeholder?.asDrawable(context.resources))
                        },
                        onSuccess = { result ->
                            imageView.setImageDrawable(result.asDrawable(context.resources))
                        },
                        onError = { error ->
                            if (!fallbackUrl.isNullOrBlank() && !fallbackUrl.equals(url, true)) {
                                loadThumbnailFallback(fallbackUrl)
                            } else {
                                imageView.setImageDrawable(error?.asDrawable(context.resources))
                            }
                        }
                    )
                }.build()
            )
        }

        private fun loadThumbnailFallback(url: String) {
            val context = fragment.requireContext()
            context.imageLoader.enqueue(
                ImageRequest.Builder(context).apply {
                    data(url)
                    diskCachePolicy(CachePolicy.DISABLED)
                    crossfade(true)
                    target(binding.thumbnail)
                }.build()
            )
        }
    }
}
