package com.xtrakick.app.ui.chat

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import android.text.format.DateUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat.getSystemService
import com.xtrakick.app.util.bundleOf
import androidx.core.view.isVisible
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.fragment.app.setFragmentResultListener
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.xtrakick.app.ui.view.SafeLinearLayoutManager
import coil3.imageLoader
import coil3.asImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import coil3.request.target
import coil3.request.transformations
import coil3.transform.CircleCropTransformation
import com.xtrakick.app.R
import com.xtrakick.app.databinding.DialogChatMessageClickBinding
import com.xtrakick.app.model.chat.Badge
import com.xtrakick.app.model.chat.ChatMessage
import com.xtrakick.app.model.ui.User
import com.xtrakick.app.ui.common.CompactDialogs
import com.xtrakick.app.ui.channel.FollowChannelBottomSheet
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.AuthStateHelper
import com.xtrakick.app.util.KickApiHelper
import com.xtrakick.app.util.chat.ChatListParityUtils
import com.xtrakick.app.util.prefs
import com.xtrakick.app.util.tokenPrefs
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@AndroidEntryPoint
class MessageClickedDialog : BottomSheetDialogFragment() {

    private data class SubscriptionDetail(
        val text: String,
    )

    companion object {
        private const val KEY_MESSAGING = "messaging"
        private const val KEY_CHANNEL_ID = "channelId"
        private const val KEY_CHANNEL_LOGIN = "channelLogin"
        private const val KEY_IS_LIVE = "is_live"

        fun newInstance(
            messagingEnabled: Boolean,
            channelId: String?,
            channelLogin: String?,
            isLive: Boolean = true,
            seedMessage: ChatMessage? = null,
        ): MessageClickedDialog {
            return MessageClickedDialog().apply {
                arguments = bundleOf(
                    KEY_MESSAGING to messagingEnabled,
                    KEY_CHANNEL_ID to channelId,
                    KEY_CHANNEL_LOGIN to channelLogin,
                    KEY_IS_LIVE to isLive,
                ).apply {
                    DialogChatRenderConfig.writeMessageSeed(this, seedMessage, includeReply = false)
                }
            }
        }

        internal fun formatHistoryTimestamp(timestamp: Long, locale: Locale = Locale.getDefault()): String {
            if (timestamp < 100_000_000_000L) {
                val totalSeconds = (timestamp / 1000L).coerceAtLeast(0L)
                val hours = totalSeconds / 3600
                val minutes = (totalSeconds % 3600) / 60
                val seconds = totalSeconds % 60
                return if (hours > 0) {
                    String.format(locale, "%d:%02d:%02d", hours, minutes, seconds)
                } else {
                    String.format(locale, "%02d:%02d", minutes, seconds)
                }
            }
            return SimpleDateFormat("EEEE, MMMM d, yyyy", locale).format(Date(timestamp))
        }
    }

    interface OnButtonClickListener {
        fun onCreateMessageClickedChatAdapter(fallbackSeed: ChatMessage? = null): MessageClickedChatAdapter?
        fun onReplyClicked(replyId: String?, userLogin: String?, userName: String?, message: String?)
        fun onCopyMessageClicked(message: String)
        fun onViewProfileClicked(id: String?, login: String?, name: String?, channelLogo: String?)
    }

    private var _binding: DialogChatMessageClickBinding? = null
    private var requestedAvatarUrl: String? = null
    private var requestedBannerUrl: String? = null
    private val binding get() = _binding!!
    private val viewModel: MessageClickedViewModel by viewModels()

    private lateinit var listener: OnButtonClickListener
    var adapter: MessageClickedChatAdapter? = null
    private var isChatTouched = false
    private var messageLimit: Int? = null
    private var pendingReplyPreview: ChatMessage? = null

    override fun onAttach(context: Context) {
        super.onAttach(context)
        listener = parentFragment as OnButtonClickListener
    }

    override fun onCreateView(inflater: android.view.LayoutInflater, container: android.view.ViewGroup?, savedInstanceState: Bundle?): android.view.View {
        _binding = DialogChatMessageClickBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        DialogChatRenderConfig.writeMessageSeed(outState, adapter?.selectedMessage, includeReply = false)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onViewCreated(view: android.view.View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val fallbackSeed = DialogChatRenderConfig.readMessageSeed(savedInstanceState, requireThreadIdentity = false)
            ?: DialogChatRenderConfig.readMessageSeed(arguments, requireThreadIdentity = false)
        adapter = listener.onCreateMessageClickedChatAdapter(fallbackSeed)
        if (adapter == null || adapter?.selectedMessage == null) {
            dismissAllowingStateLoss()
            return
        }

        val behavior = BottomSheetBehavior.from(view.parent as android.view.View)
        behavior.skipCollapsed = true
        behavior.state = BottomSheetBehavior.STATE_EXPANDED

        binding.replyHeaderLayout.isVisible = false
        binding.closeButton.setOnClickListener { dismiss() }
        binding.closeButtonInline.setOnClickListener { dismiss() }
        binding.copyClip.setOnClickListener {
            val message = adapter?.selectedMessage?.message ?: return@setOnClickListener
            getSystemService(requireContext(), ClipboardManager::class.java)
                ?.setPrimaryClip(ClipData.newPlainText("label", message))
            Toast.makeText(requireContext(), R.string.message_copied, Toast.LENGTH_SHORT).show()
            dismiss()
        }
        binding.copyFullMsg.setOnClickListener {
            val fullMsg = adapter?.selectedMessage?.fullMsg ?: return@setOnClickListener
            getSystemService(requireContext(), ClipboardManager::class.java)
                ?.setPrimaryClip(ClipData.newPlainText("label", fullMsg))
            dismiss()
        }

        applyResponsiveRecyclerHeight()
        binding.recyclerView.let {
            it.adapter = adapter
            it.itemAnimator = null
            it.layoutManager = SafeLinearLayoutManager(context)
            it.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_MOVE -> behavior.isDraggable = false
                    android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> behavior.isDraggable = true
                }
                false
            }
            it.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                    super.onScrollStateChanged(recyclerView, newState)
                    isChatTouched = newState == RecyclerView.SCROLL_STATE_DRAGGING
                }
            })
        }

        adapter?.let { chatAdapter ->
            chatAdapter.messageClickListener = { selectedMessage, previousSelectedMessage ->
                updateButtons(selectedMessage)
                previousSelectedMessage?.let { previous ->
                    val previousIndex = synchronized(chatAdapter.messages) {
                        chatAdapter.messages.indexOf(previous).takeIf { it != -1 }
                    }
                    previousIndex?.let(chatAdapter::notifyItemChanged)
                }
            }
            chatAdapter.selectedMessage?.let { selectedMessage ->
                val selectedIndex = synchronized(chatAdapter.messages) {
                    chatAdapter.messages.indexOf(selectedMessage).takeIf { it != -1 }
                }
                selectedIndex?.let(binding.recyclerView::scrollToPosition)
                bindSelectedMessage(selectedMessage)
            }
        }

        observeState()
    }

    private fun observeState() {
        viewLifecycleOwner.lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collectLatest(::renderState)
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.events.collectLatest {
                    Toast.makeText(requireContext(), it, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun bindSelectedMessage(selectedMessage: ChatMessage) {
        val selectedUserId = selectedMessage.userId?.takeIf { it.isNotBlank() }
        val selectedUserLogin = selectedMessage.userLogin?.takeIf { it.isNotBlank() }
            ?: selectedMessage.userName?.takeIf { it.isNotBlank() }
        val selectedUserName = selectedMessage.userName?.takeIf { it.isNotBlank() } ?: selectedUserLogin
        if (selectedUserId.isNullOrBlank() && selectedUserLogin.isNullOrBlank()) {
            binding.viewProfile.visibility = android.view.View.GONE
            binding.followButton.isEnabled = false
            binding.muteButton.isEnabled = false
            binding.userLayout.visibility = android.view.View.GONE
            return
        }

        updateButtons(selectedMessage)
        renderFallbackHeader(selectedMessage)
        binding.viewProfile.visibility = android.view.View.VISIBLE
        binding.viewProfile.setOnClickListener {
            listener.onViewProfileClicked(selectedUserId, selectedUserLogin, selectedUserName, null)
            dismiss()
        }

        val isKickPref = (requireContext().prefs().getString(AppConstants.API_PREFS_STREAMS, null) ?: AppConstants.DEFAULT_API_PREFS_STREAMS)
            .split(',')
            .any { item ->
                val split = item.split(':')
                split.getOrNull(0) == AppConstants.KICK && split.getOrNull(1) != "0"
            }
        val targetId = requireArguments().getString(KEY_CHANNEL_ID)
        viewModel.loadUser(
            channelId = selectedUserId,
            channelLogin = selectedUserLogin,
            channelName = selectedUserName,
            targetId = if (selectedUserId != targetId) targetId else null,
            targetLogin = requireArguments().getString(KEY_CHANNEL_LOGIN),
            networkLibrary = requireContext().prefs().getString(AppConstants.NETWORK_LIBRARY, "OkHttp"),
            kickWebHeaders = KickApiHelper.getKickWebHeaders(requireContext()),
            kickPublicApiHeaders = KickApiHelper.getKickPublicApiHeaders(requireContext()),
            enableIntegrity = requireContext().prefs().getBoolean(AppConstants.ENABLE_INTEGRITY, false),
            isKick = isKickPref
        )
    }

    private fun renderFallbackHeader(chatMessage: ChatMessage) {
        viewModel.getCachedUser(chatMessage.userLogin ?: chatMessage.userName)?.let { user ->
            updateUserLayout(user)
            return
        }
        binding.userLayout.visibility = android.view.View.VISIBLE
        binding.userName.text = chatMessage.userName ?: chatMessage.userLogin ?: getString(R.string.view_profile)
        binding.userName.visibility = android.view.View.VISIBLE
        binding.messagePreview.text = chatMessage.message ?: chatMessage.systemMsg ?: ""
        binding.messagePreview.isVisible = false

        requestedAvatarUrl = null
        requestedBannerUrl = null
        for (imageView in listOf(binding.userImage, binding.bannerImage)) {
            requireContext().imageLoader.enqueue(
                ImageRequest.Builder(requireContext()).data(null).target(imageView).build()
            )
        }
        binding.bannerContainer.layoutParams.height = (100 * resources.displayMetrics.density).toInt()
        binding.bannerImage.isVisible = false
        binding.bannerScrim.isVisible = false
        binding.closeButton.isVisible = true
        binding.closeButtonInline.isVisible = false
        binding.userImage.visibility = View.INVISIBLE
        binding.avatarLoading.isVisible = true
        binding.userImage.setOnClickListener {
            listener.onViewProfileClicked(chatMessage.userId, chatMessage.userLogin, chatMessage.userName, null)
            dismiss()
        }

        renderDetails(null, chatMessage)
    }

    private fun renderState(state: MessageClickedUiState) {
        state.user?.let(::updateUserLayout)
        binding.followButton.text = if (state.isFollowing) getString(R.string.following) else getString(R.string.follow)
        binding.followButton.isEnabled = state.canFollow && !state.isFollowActionInProgress && !state.isFollowSyncing
        if (state.isFollowSyncing) {
            binding.followButton.setIconResource(R.drawable.ic_follow_sync_24)
        } else if (binding.followButton.icon != null) {
            binding.followButton.icon = null
        }
        binding.muteButton.text = if (state.isMuted) getString(R.string.muted) else getString(R.string.mute)
        binding.muteButton.isEnabled = !state.isMuteActionInProgress

        val displayName = state.user?.channelName ?: adapter?.selectedMessage?.userName ?: adapter?.selectedMessage?.userLogin
        binding.followButton.setOnClickListener {
            if (state.isFollowing) {
                viewModel.unfollow(displayName)
                return@setOnClickListener
            }
            if (!state.isKickTarget) return@setOnClickListener
            val selectedMessage = adapter?.selectedMessage
            val targetLogin = selectedMessage?.userLogin?.takeIf { it.isNotBlank() }
            val targetName = selectedMessage?.userName?.takeIf { it.isNotBlank() } ?: targetLogin
            val myUsername = requireContext().tokenPrefs().getString(AppConstants.USERNAME, null)?.trim()
            val isOwnChannel = !myUsername.isNullOrBlank() && (
                targetLogin?.trim()?.equals(myUsername, ignoreCase = true) == true ||
                targetName?.trim()?.equals(myUsername, ignoreCase = true) == true
            )
            val defaultKick = (requireContext().prefs().getString(AppConstants.UI_FOLLOW_BUTTON, "0")?.toIntOrNull() ?: 0) == 0
            val isRemembered = requireContext().prefs().getBoolean(AppConstants.FOLLOW_MODE_REMEMBERED, false)
            when {
                isOwnChannel -> {
                    viewModel.follow(kickFollow = false, displayName)
                    Toast.makeText(requireContext(), R.string.following_own_channel_locally, Toast.LENGTH_SHORT).show()
                }
                !AuthStateHelper.isKickLoggedIn(requireContext()) -> viewModel.follow(kickFollow = false, displayName)
                isRemembered -> viewModel.follow(kickFollow = defaultKick, displayName)
                else -> showFollowChoiceSheet(displayName)
            }
        }
        binding.muteButton.setOnClickListener {
            viewModel.toggleMute()
            adapter?.applyMutedState(!state.isMuted)
            updateHistoryVisibility()
        }
        updateHistoryVisibility()
    }

    private fun showFollowChoiceSheet(displayName: String?) {
        childFragmentManager.setFragmentResultListener(FollowChannelBottomSheet.REQUEST_KEY, viewLifecycleOwner) { _, bundle ->
            viewModel.follow(bundle.getBoolean(FollowChannelBottomSheet.RESULT_KICK_FOLLOW, true), displayName)
        }
        FollowChannelBottomSheet.newInstance(displayName).show(childFragmentManager, "follow_sheet")
    }

    private fun updateButtons(chatMessage: ChatMessage) {
        with(binding) {
            val hasIdentity = com.xtrakick.app.util.chat.ChatAdapterUtils.hasUserIdentity(chatMessage)
            if (requireArguments().getBoolean(KEY_MESSAGING) && hasIdentity) {
                if (!chatMessage.id.isNullOrBlank() && !chatMessage.isPending && !chatMessage.id.startsWith("pending")) {
                    reply.visibility = android.view.View.VISIBLE
                    reply.setOnClickListener {
                        listener.onReplyClicked(chatMessage.id, chatMessage.userLogin, chatMessage.userName, chatMessage.message)
                        dismiss()
                    }
                } else {
                    reply.visibility = android.view.View.GONE
                    reply.setOnClickListener(null)
                }
                if (!chatMessage.message.isNullOrBlank()) {
                    copyMessage.visibility = android.view.View.VISIBLE
                    copyMessage.setOnClickListener {
                        listener.onCopyMessageClicked(chatMessage.message)
                        dismiss()
                    }
                } else {
                    copyMessage.visibility = android.view.View.GONE
                    copyMessage.setOnClickListener(null)
                }
            } else {
                reply.visibility = android.view.View.GONE
                reply.setOnClickListener(null)
                copyMessage.visibility = android.view.View.GONE
                copyMessage.setOnClickListener(null)
            }
            copyClip.isVisible = !chatMessage.message.isNullOrBlank()
            copyFullMsg.isVisible = requireContext().prefs().getBoolean(AppConstants.DEBUG_CHAT_FULLMSG, false) &&
                !chatMessage.fullMsg.isNullOrBlank()
            translateMessage.visibility = android.view.View.GONE
            translateMessageSelectLanguage.visibility = android.view.View.GONE
            historyDate.text = chatMessage.timestamp?.let(::formatHistoryDate).orEmpty()
            historyDate.isVisible = historyDate.text.isNotBlank()
        }
    }

    private fun updateBanner(bannerUrl: String?) {
        val hasBanner = !bannerUrl.isNullOrBlank()
        with(binding) {
            bannerContainer.isVisible = true
            if (hasBanner) {
                bannerContainer.layoutParams.height = (100 * resources.displayMetrics.density).toInt()
                bannerImage.isVisible = true
                bannerScrim.isVisible = true
                closeButton.isVisible = true
                closeButtonInline.isVisible = false
                if (requestedBannerUrl != bannerUrl) {
                    requestedBannerUrl = bannerUrl
                    requireContext().imageLoader.enqueue(
                        ImageRequest.Builder(requireContext())
                            .data(bannerUrl)
                            .placeholder(bannerImage.drawable?.asImage())
                            .error(bannerImage.drawable?.asImage())
                            .crossfade(false)
                            .target(bannerImage)
                            .build()
                    )
                }
            } else {
                requestedBannerUrl = null
                bannerContainer.layoutParams.height = android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                bannerImage.isVisible = false
                bannerScrim.isVisible = false
                closeButton.isVisible = false
                closeButtonInline.isVisible = true
            }
        }
    }

    private fun updateAvatar(url: String) {
        if (requestedAvatarUrl == url) return
        requestedAvatarUrl = url
        val currentBinding = _binding ?: return
        requireContext().imageLoader.enqueue(
            ImageRequest.Builder(requireContext())
                .data(url)
                .placeholder(currentBinding.userImage.drawable?.asImage())
                .error(currentBinding.userImage.drawable?.asImage())
                .crossfade(false)
                .listener(
                    onSuccess = { _, _ -> _binding?.avatarLoading?.isVisible = false },
                    onError = { _, _ -> _binding?.avatarLoading?.isVisible = false },
                )
                .transformations(CircleCropTransformation())
                .target(currentBinding.userImage)
                .build()
        )
    }

    private fun updateUserLayout(user: User) {
        with(binding) {
            userLayout.visibility = android.view.View.VISIBLE
            val bannerUrl = user.bannerUrl ?: user.bannerImageURL
                ?: KickApiHelper.getDefaultBanner(user.channelId, user.channelLogin ?: user.channelName)
            updateBanner(bannerUrl)

            val logoUrl = user.channelLogo
                ?: KickApiHelper.getDefaultProfilePicture(user.channelId, user.channelLogin ?: user.channelName)
            userImage.visibility = android.view.View.VISIBLE
            updateAvatar(logoUrl)
            userImage.setOnClickListener {
                listener.onViewProfileClicked(user.channelId, user.channelLogin, user.channelName, logoUrl)
                dismiss()
            }
            userName.text = when {
                !user.channelLogin.isNullOrBlank() && !user.channelName.isNullOrBlank() && !user.channelLogin.equals(user.channelName, true) -> {
                    when (requireContext().prefs().getString(AppConstants.UI_NAME_DISPLAY, "1")) {
                        "0" -> "${user.channelName}(${user.channelLogin})"
                        "1" -> user.channelName
                        else -> user.channelLogin
                    }
                }
                else -> user.channelName ?: user.channelLogin
            }
            messagePreview.text = adapter?.selectedMessage?.message ?: adapter?.selectedMessage?.systemMsg ?: ""
            messagePreview.isVisible = false
            renderDetails(user, adapter?.selectedMessage)
            userName.setOnClickListener {
                listener.onViewProfileClicked(user.channelId, user.channelLogin, user.channelName, logoUrl)
                dismiss()
            }
        }
    }

    private fun updateHistoryVisibility() {
        val b = _binding ?: return
        val hasMessages = adapter?.let { chatAdapter ->
            synchronized(chatAdapter.messages) { chatAdapter.messages.isNotEmpty() }
        } == true
        val isLive = arguments?.getBoolean(KEY_IS_LIVE, true) ?: true
        b.historyHeaderLayout.isVisible = hasMessages
        b.liveLabel.isVisible = isLive
        b.messageLayout.isVisible = hasMessages
        b.historyDate.isVisible = hasMessages && !b.historyDate.text.isNullOrBlank()
    }

    private fun applyResponsiveRecyclerHeight() {
        val dm = resources.displayMetrics
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val maxPx = if (isLandscape) {
            (150f * dm.density).toInt()
        } else {
            (dm.heightPixels * 0.28f).toInt()
                .coerceIn((160f * dm.density).toInt(), (260f * dm.density).toInt())
        }
        binding.recyclerView.maxHeightPx = maxPx
    }

    private fun formatHistoryDate(timestamp: Long): String = formatHistoryTimestamp(timestamp)

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (_binding != null) {
            applyResponsiveRecyclerHeight()
        }
        dialog?.let { dlg ->
            val sheet = CompactDialogs.applySheetConstraints(dlg, resources) ?: return
            val behavior = BottomSheetBehavior.from(sheet)
            sheet.post {
                if (isAdded) {
                    behavior.state = BottomSheetBehavior.STATE_EXPANDED
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        dialog?.let { dlg ->
            CompactDialogs.applySheetConstraints(dlg, resources)
        }
    }

    fun updateUserMessages(userId: String) {
        adapter?.let { chatAdapter ->
            synchronized(chatAdapter.messages) {
                chatAdapter.messages.mapIndexedNotNull { index, message ->
                    if (message.userId != null && message.userId == userId) index else null
                }
            }.forEach(chatAdapter::notifyItemChanged)
        }
    }

    fun updateMessage(message: ChatMessage) {
        val chatAdapter = adapter ?: return
        if (chatAdapter.updateMessage(message) && _binding != null) {
            chatAdapter.selectedMessage?.let(::updateButtons)
        }
    }

    private fun resolveMessageLimit(): Int =
        messageLimit ?: (context?.prefs()?.getInt(AppConstants.CHAT_LIMIT, 600) ?: 600).also { messageLimit = it }

    fun newMessage(message: ChatMessage) {
        if (message.isReply) {
            pendingReplyPreview = message
            return
        }
        val preview = pendingReplyPreview?.takeIf { ChatListParityUtils.belongsToReplyPreview(it, message) }
        pendingReplyPreview = null
        val chatAdapter = adapter ?: return
        val previousSelected = chatAdapter.selectedMessage
        val limit = resolveMessageLimit()
        val lastIndex = chatAdapter.appendLiveMessage(message, preview, limit)
        if (chatAdapter.selectedMessage !== previousSelected && _binding != null) {
            chatAdapter.selectedMessage?.let(::refreshSelectedMessageDetails)
        }
        if (lastIndex != null) {
            if (!isChatTouched && !shouldShowButton()) {
                _binding?.recyclerView?.scrollToPosition(lastIndex)
            }
            updateHistoryVisibility()
        }
    }

    fun addMessages(messages: List<ChatMessage>) {
        val chatAdapter = adapter ?: return
        val previousSelected = chatAdapter.selectedMessage
        val limit = resolveMessageLimit()
        if (chatAdapter.prependMessages(messages, limit)) {
            if (chatAdapter.selectedMessage !== previousSelected && _binding != null) {
                chatAdapter.selectedMessage?.let(::refreshSelectedMessageDetails)
            }
            val lastIndex = chatAdapter.itemCount - 1
            if (lastIndex >= 0 && !isChatTouched && !shouldShowButton()) {
                _binding?.recyclerView?.scrollToPosition(lastIndex)
            }
            updateHistoryVisibility()
        }
    }

    fun appendMessages(messages: List<ChatMessage>) {
        val chatAdapter = adapter ?: return
        val previousSelected = chatAdapter.selectedMessage
        val limit = resolveMessageLimit()
        val lastIndex = chatAdapter.appendMessages(messages, limit)
        if (chatAdapter.selectedMessage !== previousSelected && _binding != null) {
            chatAdapter.selectedMessage?.let(::refreshSelectedMessageDetails)
        }
        if (lastIndex != null) {
            if (!isChatTouched && !shouldShowButton()) {
                _binding?.recyclerView?.scrollToPosition(lastIndex)
            }
            updateHistoryVisibility()
        }
    }

    private fun refreshSelectedMessageDetails(selected: ChatMessage) {
        updateButtons(selected)
        renderDetails(viewModel.uiState.value.user, selected)
    }

    private fun shouldShowButton(): Boolean {
        return _binding?.recyclerView?.canScrollVertically(1) == true
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding?.recyclerView?.adapter = null
        adapter?.messageClickListener = null
        adapter = null
        requestedAvatarUrl = null
        requestedBannerUrl = null
        pendingReplyPreview = null
        _binding = null
    }

    private fun renderDetails(user: User?, chatMessage: ChatMessage?) {
        val displayedBadges = buildDisplayedBadges(chatMessage)
        val createdText = user?.createdAt?.let(::formatAccountDetail).orEmpty()
        val followedText = user?.followedAt?.let(::formatAccountDetail).orEmpty()
        val subscriptionText = buildSubscriptionDetail(chatMessage?.badges.orEmpty())?.text.orEmpty()

        binding.userCreated.text = createdText
        binding.userCreatedRow.isVisible = createdText.isNotBlank()
        binding.userFollowed.text = followedText
        binding.userFollowedRow.isVisible = followedText.isNotBlank()
        binding.userSubscribed.text = subscriptionText
        binding.userSubscribedRow.isVisible = subscriptionText.isNotBlank()
        binding.metaLayout.isVisible = binding.userCreatedRow.isVisible || binding.userFollowedRow.isVisible || binding.userSubscribedRow.isVisible

        renderBadges(displayedBadges)
    }

    private fun buildDisplayedBadges(chatMessage: ChatMessage?): List<Badge> {
        val messageBadges = chatMessage?.badges.orEmpty()
        val stvBadge = adapter?.resolveSelectedStvBadge()?.let(::stvBadgeToDisplayBadge)
        return if (stvBadge == null) {
            messageBadges
        } else {
            buildList(messageBadges.size + 1) {
                addAll(messageBadges)
                add(stvBadge)
            }
        }
    }

    private fun formatAccountDetail(isoDate: String): String? {
        val formatted = KickApiHelper.formatTimeString(requireContext(), isoDate) ?: isoDate
        val timestamp = KickApiHelper.parseIso8601DateUTC(isoDate)
        val relative = timestamp?.let(::formatDaysAgo)
        return if (!relative.isNullOrBlank()) "$formatted • $relative" else formatted
    }

    private fun formatDaysAgo(timestamp: Long): String? {
        if (timestamp <= 0L) return null
        val diff = System.currentTimeMillis() - timestamp
        if (diff < 0L) return null
        val days = diff / DateUtils.DAY_IN_MILLIS
        return when (days) {
            0L -> "today"
            1L -> "1 day ago"
            else -> "$days days ago"
        }
    }

    private fun buildSubscriptionDetail(badges: List<Badge>): SubscriptionDetail? {
        val founderBadge = badges.firstOrNull { normalizedBadgeId(it) == "founder" }
        val subscriberBadge = badges.firstOrNull { normalizedBadgeId(it) == "subscriber" }
        val fallbackBadge = badges.firstOrNull(::looksSubscriptionRelated)
        return when {
            founderBadge != null -> {
                val duration = extractBadgeDuration(founderBadge)
                SubscriptionDetail(
                    duration?.let { getString(R.string.founder_badge_duration, it) }
                        ?: prettifyBadgeName(founderBadge.title ?: founderBadge.setId)
                )
            }
            subscriberBadge != null -> {
                val duration = extractBadgeDuration(subscriberBadge)
                SubscriptionDetail(
                    duration?.let { getString(R.string.subscribed_for_duration, it) }
                        ?: prettifyBadgeName(subscriberBadge.title ?: subscriberBadge.setId)
                )
            }
            fallbackBadge != null -> {
                extractBadgeDuration(fallbackBadge)?.let {
                    SubscriptionDetail(getString(R.string.subscription_history_duration, it))
                }
            }
            else -> null
        }
    }

    private fun extractBadgeDuration(badge: Badge): String? {
        val months = badge.version.toIntOrNull()?.takeIf { it > 0 }
            ?: Regex("(\\d+)").find(badge.title.orEmpty())?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }
        return months?.let(::formatMonths)
    }

    private fun formatMonths(months: Int): String {
        return "$months months"
    }

    private fun buildBadgeLabel(badge: Badge): String {
        return buildBadgeDisplayLabel(badge)
    }

    private fun looksSubscriptionRelated(badge: Badge): Boolean {
        return looksSubscriptionRelatedBadge(badge)
    }

    private fun normalizedBadgeId(badge: Badge): String {
        return normalizeDisplayBadgeId(badge.setId)
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    private fun renderBadges(badges: List<Badge>) {
        val distinctBadges = badges
            .distinctBy { "${it.setId.lowercase(Locale.ROOT)}:${it.version}" }
            .filter { it.url4x != null || it.url3x != null || it.url2x != null || it.url1x != null }

        binding.badgesContainer.removeAllViews()
        binding.badgesLayout.isVisible = distinctBadges.isNotEmpty()
        binding.badgeSelectedName.text = ""
        binding.badgeSelectedName.isVisible = false
        binding.badgesScroll.isFillViewport = distinctBadges.size > 4
        if (distinctBadges.isEmpty()) return

        distinctBadges.forEach { badge ->
            binding.badgesContainer.addView(createBadgeIcon(badge))
        }
    }

    private fun createBadgeIcon(badge: Badge): LinearLayout {
        val context = requireContext()
        val imageUrl = badge.url4x ?: badge.url3x ?: badge.url2x ?: badge.url1x
        val badgeName = buildBadgeLabel(badge)
        return LinearLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply {
                marginEnd = dp(2)
            }
            gravity = Gravity.CENTER
            background = context.getDrawable(android.R.color.transparent)
            isClickable = true
            isFocusable = true
            contentDescription = badgeName
            setOnClickListener {
                binding.badgeSelectedName.text = badgeName
                binding.badgeSelectedName.isVisible = true
            }
            addView(ImageView(context).apply {
                layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
                scaleType = ImageView.ScaleType.FIT_CENTER
                if (!imageUrl.isNullOrBlank()) {
                    context.imageLoader.enqueue(
                        ImageRequest.Builder(context)
                            .data(imageUrl)
                            .size(dp(22), dp(22))
                            .crossfade(true)
                            .target(this)
                            .build()
                    )
                }
            })
        }
    }
}
