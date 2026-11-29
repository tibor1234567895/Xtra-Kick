package com.xtrakick.app.ui.saved.bookmarks

import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.widget.PopupMenu
import androidx.fragment.app.Fragment
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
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
import com.xtrakick.app.model.ui.VodBookmarkIgnoredUser
import com.xtrakick.app.ui.channel.ChannelPagerFragmentDirections
import com.xtrakick.app.ui.game.GameMediaFragmentDirections
import com.xtrakick.app.ui.game.GamePagerFragmentDirections
import com.xtrakick.app.ui.main.MainActivity
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.KickApiHelper
import com.xtrakick.app.util.prefs
import java.io.File

class BookmarksAdapter(
    private val fragment: Fragment,
    private val refreshVideo: (String?) -> Unit,
    private val showDownloadDialog: (Video) -> Unit,
    private val vodIgnoreUser: (String) -> Unit,
    private val deleteVideo: (Bookmark) -> Unit,
) : ListAdapter<Bookmark, BookmarksAdapter.PagingViewHolder>(
    object : DiffUtil.ItemCallback<Bookmark>() {
        override fun areItemsTheSame(oldItem: Bookmark, newItem: Bookmark): Boolean =
            oldItem.id == newItem.id

        override fun areContentsTheSame(oldItem: Bookmark, newItem: Bookmark): Boolean = with(oldItem) {
            val sameChannel = userId == newItem.userId && userLogin == newItem.userLogin &&
                userName == newItem.userName && userLogo == newItem.userLogo
            val sameChannelType = userType == newItem.userType && userBroadcasterType == newItem.userBroadcasterType
            val sameCategory = gameId == newItem.gameId && gameSlug == newItem.gameSlug && gameName == newItem.gameName
            val sameVideo = videoId == newItem.videoId && type == newItem.type && duration == newItem.duration
            val sameDetails = title == newItem.title && createdAt == newItem.createdAt &&
                thumbnail == newItem.thumbnail && animatedPreviewURL == newItem.animatedPreviewURL
            sameChannel && sameChannelType && sameCategory && sameVideo && sameDetails
        }
    }) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PagingViewHolder {
        val binding = FragmentVideosListItemBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return PagingViewHolder(binding, fragment)
    }

    override fun onBindViewHolder(holder: PagingViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    private var positions: Map<String, VideoPosition> = emptyMap()

    fun setVideoPositions(positions: List<VideoPosition>) {
        val previous = this.positions
        this.positions = VideoPosition.index(positions)
        if (this.positions == previous || itemCount == 0) return
        notifyDataSetChanged()
    }

    private var ignored: List<VodBookmarkIgnoredUser>? = null

    fun setIgnoredUsers(list: List<VodBookmarkIgnoredUser>) {
        this.ignored = list
        if (itemCount != 0) {
            notifyDataSetChanged()
        }
    }

    inner class PagingViewHolder(
        private val binding: FragmentVideosListItemBinding,
        private val fragment: Fragment,
    ) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: Bookmark?) {
            with(binding) {
                if (item != null) {
                    val context = fragment.requireContext()
                    val channelListener: (View) -> Unit = {
                        fragment.findNavController().navigate(
                            ChannelPagerFragmentDirections.actionGlobalChannelPagerFragment(
                                channelId = item.userId,
                                channelLogin = item.userLogin,
                                channelName = item.userName,
                                channelLogo = item.userLogo,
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
                    val getDuration = item.duration?.let { KickApiHelper.getDuration(it) }
                    val position = VideoPosition.findPosition(positions, item.videoId)
                    val ignore = ignored?.find { it.userId == item.userId } != null
                    val userType = item.userType ?: item.userBroadcasterType
                    root.setOnClickListener {
                        (fragment.activity as MainActivity).startVideo(
                            Video(
                                id = item.videoId,
                                source = AppConstants.KICK,
                                channelId = item.userId,
                                channelLogin = item.userLogin,
                                channelName = item.userName,
                                profileImageUrl = item.userLogo,
                                gameId = item.gameId,
                                gameSlug = item.gameSlug,
                                gameName = item.gameName,
                                title = item.title,
                                uploadDate = item.createdAt,
                                thumbnailUrl = item.thumbnail,
                                type = item.type,
                                duration = item.duration,
                                animatedPreviewURL = item.animatedPreviewURL,
                            ), null
                        )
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
                    if (item.createdAt != null) {
                        val text = KickApiHelper.formatTimeString(context, item.createdAt)
                        if (text != null) {
                            date.visibility = View.VISIBLE
                            date.text = text
                        } else {
                            date.visibility = View.GONE
                        }
                    } else {
                        date.visibility = View.GONE
                    }
                    if (item.type?.lowercase() == "archive" && userType != null && item.createdAt != null && context.prefs().getBoolean(AppConstants.UI_BOOKMARK_TIME_LEFT, true) && !ignore) {
                        val time = KickApiHelper.getVodTimeLeft(context, item.createdAt,
                            when (userType.lowercase()) {
                                "" -> 14
                                "affiliate" -> 14
                                else -> 60
                            }
                        )
                        if (!time.isNullOrBlank()) {
                            views.visibility = View.VISIBLE
                            views.text = context.getString(R.string.vod_time_left, time)
                        } else {
                            views.visibility = View.GONE
                        }
                    } else {
                        views.visibility = View.GONE
                    }
                    if (getDuration != null) {
                        duration.visibility = View.VISIBLE
                        duration.text = DateUtils.formatElapsedTime(getDuration)
                    } else {
                        duration.visibility = View.GONE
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
                    val userLogo = item.userLogo
                    if (userLogo != null) {
                        userImage.visibility = View.VISIBLE
                        fragment.requireContext().imageLoader.enqueue(
                            ImageRequest.Builder(fragment.requireContext()).apply {
                                data(userLogo)
                                if (userLogo.startsWith("/")) {
                                    memoryCacheKey("$userLogo:${File(userLogo).lastModified()}")
                                }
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
                    val effectiveUserName = item.userName ?: item.userLogin
                    if (effectiveUserName != null) {
                        username.visibility = View.VISIBLE
                        username.text = if (item.userLogin != null && item.userName != null && !item.userLogin.equals(item.userName, true)) {
                            when (context.prefs().getString(AppConstants.UI_NAME_DISPLAY, "1")) {
                                "0" -> "${item.userName}(${item.userLogin})"
                                "1" -> item.userName
                                else -> item.userLogin
                            }
                        } else {
                            effectiveUserName
                        }
                        username.setOnClickListener(channelListener)
                    } else {
                        username.visibility = View.GONE
                        username.setOnClickListener(null)
                    }
                    if (position != null && getDuration != null && getDuration > 0L) {
                        progressBar.progress = (position / (getDuration * 10)).toInt()
                        progressBar.visibility = View.VISIBLE
                    } else {
                        progressBar.visibility = View.GONE
                    }
                    if (item.title != null) {
                        title.visibility = View.VISIBLE
                        title.text = item.title.trim()
                    } else {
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
                    options.setOnClickListener { it ->
                        PopupMenu(context, it).apply {
                            inflate(R.menu.bookmark_item)
                            if (!item.videoId.isNullOrBlank()) {
                                menu.findItem(R.id.refresh).isVisible = true
                                menu.findItem(R.id.download).isVisible = true
                            }
                            if (item.type?.lowercase() == "archive" && item.userId != null && context.prefs().getBoolean(AppConstants.UI_BOOKMARK_TIME_LEFT, true)) {
                                menu.findItem(R.id.vodIgnore).isVisible = true
                                if (ignore) {
                                    menu.findItem(R.id.vodIgnore).title = context.getString(R.string.vod_remove_ignore)
                                } else {
                                    menu.findItem(R.id.vodIgnore).title = context.getString(R.string.vod_ignore_user)
                                }
                            }
                            setOnMenuItemClickListener {
                                when (it.itemId) {
                                    R.id.delete -> deleteVideo(item)
                                    R.id.download -> showDownloadDialog(
                                        Video(
                                            id = item.videoId,
                                            source = AppConstants.KICK,
                                            channelId = item.userId,
                                            channelLogin = item.userLogin,
                                            channelName = item.userName,
                                            profileImageUrl = item.userLogo,
                                            gameId = item.gameId,
                                            gameName = item.gameName,
                                            title = item.title,
                                            uploadDate = item.createdAt,
                                            thumbnailUrl = item.thumbnail,
                                            type = item.type,
                                            duration = item.duration,
                                            animatedPreviewURL = item.animatedPreviewURL,
                                        )
                                    )
                                    R.id.vodIgnore -> item.userId?.let { id -> vodIgnoreUser(id) }
                                    R.id.refresh -> refreshVideo(item.videoId)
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
    }
}
