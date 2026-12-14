package com.xtrakick.app.ui.chat

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.content.ContextCompat.getSystemService
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.xtrakick.app.R
import com.xtrakick.app.databinding.DialogChatMessageClickBinding
import com.xtrakick.app.model.chat.ChatMessage
import com.xtrakick.app.ui.common.CompactDialogs
import com.xtrakick.app.ui.view.SafeLinearLayoutManager
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.bundleOf
import com.xtrakick.app.util.chat.ChatAdapterUtils
import com.xtrakick.app.util.prefs
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@AndroidEntryPoint
class ReplyClickedDialog : BottomSheetDialogFragment() {

    interface OnButtonClickListener {
        fun onCreateReplyClickedChatAdapter(fallbackSeed: ChatMessage? = null): ReplyClickedChatAdapter?
        fun onBuildReplyHistoryCursor(timestampMs: Long?, isLive: Boolean): String?
        suspend fun onLoadReplyThreadHistory(
            selectedMessage: ChatMessage,
            knownThreadIds: Set<String>,
            cursor: String,
            isLive: Boolean,
            stopAtTimestampMs: Long?,
        ): ChatViewModel.ThreadPage
        fun onReplyClicked(replyId: String?, userLogin: String?, userName: String?, message: String?)
        fun onCopyMessageClicked(message: String)
        fun onViewProfileClicked(id: String?, login: String?, name: String?, channelLogo: String?)
    }

    companion object {
        private const val KEY_MESSAGING = "messaging"
        private const val KEY_IS_LIVE = "is_live"

        fun newInstance(
            messagingEnabled: Boolean,
            isLive: Boolean = true,
            seedMessage: ChatMessage? = null,
        ): ReplyClickedDialog {
            return ReplyClickedDialog().apply {
                arguments = bundleOf(
                    KEY_MESSAGING to messagingEnabled,
                    KEY_IS_LIVE to isLive,
                ).apply {
                    DialogChatRenderConfig.writeMessageSeed(this, seedMessage, includeReply = true)
                }
            }
        }
    }

    private var _binding: DialogChatMessageClickBinding? = null
    private val binding get() = _binding!!

    private lateinit var listener: OnButtonClickListener
    var adapter: ReplyClickedChatAdapter? = null
    private var isChatTouched = false
    private var messageLimit: Int? = null
    private var isLoadingHistory = false
    private var historyLoadFailed = false
    private var threadHistoryExhausted = false
    private var nextHistoryCursor: String? = null

    override fun onAttach(context: Context) {
        super.onAttach(context)
        listener = parentFragment as OnButtonClickListener
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = DialogChatMessageClickBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        DialogChatRenderConfig.writeMessageSeed(outState, adapter?.selectedMessage, includeReply = true)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val fallbackSeed = DialogChatRenderConfig.readMessageSeed(savedInstanceState, requireThreadIdentity = true)
            ?: DialogChatRenderConfig.readMessageSeed(arguments, requireThreadIdentity = true)
        adapter = listener.onCreateReplyClickedChatAdapter(fallbackSeed)
        val createdAdapter = adapter
        if (createdAdapter == null || createdAdapter.selectedMessage == null) {
            dismissAllowingStateLoss()
            return
        }

        val behavior = BottomSheetBehavior.from(view.parent as View)
        behavior.skipCollapsed = true
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
        with(binding) {
            replyHeaderLayout.isVisible = true
            replyCloseButton.setOnClickListener { dismiss() }
            userLayout.visibility = View.GONE
            primaryActionLayout.visibility = View.GONE
            historyHeaderLayout.visibility = View.GONE
            historyDate.visibility = View.GONE
            applyResponsiveRecyclerHeight()

            recyclerView.let {
                it.adapter = createdAdapter
                it.itemAnimator = null
                it.layoutManager = SafeLinearLayoutManager(context)
                it.setOnTouchListener { _, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> behavior.isDraggable = false
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> behavior.isDraggable = true
                    }
                    false
                }
                it.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                    override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                        super.onScrollStateChanged(recyclerView, newState)
                        isChatTouched = newState == RecyclerView.SCROLL_STATE_DRAGGING
                    }

                    override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                        super.onScrolled(recyclerView, dx, dy)
                        if (historyLoadFailed) return
                        val firstVisible = (recyclerView.layoutManager as? LinearLayoutManager)?.findFirstVisibleItemPosition() ?: return
                        if (dy < 0 && firstVisible <= 3) {
                            requestMoreHistory()
                        }
                    }
                })
            }

            createdAdapter.messageClickListener = { selectedMessage, previousSelectedMessage ->
                updateButtons(selectedMessage)
                previousSelectedMessage?.let { previous ->
                    val previousIndex = synchronized(createdAdapter.messages) {
                        createdAdapter.messages.indexOf(previous).takeIf { it != -1 }
                    }
                    previousIndex?.let(createdAdapter::notifyItemChanged)
                }
            }

            createdAdapter.selectedMessage?.let { selectedMessage ->
                updateButtons(selectedMessage)
                val selectedIndex = synchronized(createdAdapter.messages) {
                    createdAdapter.messages.indexOf(selectedMessage).takeIf { it != -1 }
                }
                selectedIndex?.let(binding.recyclerView::scrollToPosition)

                val isLive = arguments?.getBoolean(KEY_IS_LIVE, true) ?: true
                val shouldFetchInitialHistory = shouldRunInitialHistoryFetch(createdAdapter, selectedMessage, isLive)
                if (shouldFetchInitialHistory) {
                    val anchorTs = createdAdapter.historyAnchorTimestamp()
                    nextHistoryCursor = listener.onBuildReplyHistoryCursor(anchorTs, isLive)
                    if (nextHistoryCursor != null) {
                        requestMoreHistory()
                    } else {
                        threadHistoryExhausted = true
                    }
                } else {
                    threadHistoryExhausted = true
                }
                if (threadHistoryExhausted) createdAdapter.finishHistory()
            }
        }
    }

    private fun shouldRunInitialHistoryFetch(
        chatAdapter: ReplyClickedChatAdapter,
        selectedMessage: ChatMessage,
        isLive: Boolean,
    ): Boolean {
        if (chatAdapter.hasUnresolvedParent()) return true
        // If the root itself was selected (no parent) and we already have it, there cannot be older
        // replies before the root message.
        val rootTs = chatAdapter.resolvedRootTimestamp()
        if (rootTs != null && selectedMessage.reply?.threadParentId.isNullOrBlank()) {
            return false
        }
        return isLive
    }

    private fun applyResponsiveRecyclerHeight() {
        val dm = resources.displayMetrics
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val maxPx = if (isLandscape) {
            (180f * dm.density).toInt()
        } else {
            (dm.heightPixels * 0.40f).toInt()
                .coerceIn((200f * dm.density).toInt(), (360f * dm.density).toInt())
        }
        binding.recyclerView.maxHeightPx = maxPx
    }

    override fun onStart() {
        super.onStart()
        dialog?.let { dlg ->
            CompactDialogs.applySheetConstraints(dlg, resources)
        }
    }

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

    private fun requestMoreHistory() {
        val currentAdapter = adapter ?: return
        val selectedMessage = currentAdapter.selectedMessage ?: return
        if (isLoadingHistory || threadHistoryExhausted) return
        val cursor = nextHistoryCursor ?: return
        val isLive = arguments?.getBoolean(KEY_IS_LIVE, true) ?: true
        val stopAtTs = currentAdapter.resolvedRootTimestamp()

        isLoadingHistory = true
        historyLoadFailed = false
        showHistoryLoading()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val page = listener.onLoadReplyThreadHistory(
                    selectedMessage = selectedMessage,
                    knownThreadIds = currentAdapter.currentThreadIds(),
                    cursor = cursor,
                    isLive = isLive,
                    stopAtTimestampMs = stopAtTs,
                )
                if (this@ReplyClickedDialog.adapter !== currentAdapter) {
                    return@launch
                }
                addMessages(page.messages, history = page)
                nextHistoryCursor = page.nextCursor
                if (page.hadError) {
                    historyLoadFailed = true
                    threadHistoryExhausted = false
                    showHistoryAction(R.string.load_failed_retry)
                } else {
                    historyLoadFailed = false
                    val rootTs = currentAdapter.resolvedRootTimestamp()
                    val rootCursor = rootTs?.let { listener.onBuildReplyHistoryCursor(it, isLive) }?.toLongOrNull()
                    val nextCursorNum = page.nextCursor?.toLongOrNull()
                    val passedResolvedRoot = !currentAdapter.hasUnresolvedParent() &&
                        rootCursor != null &&
                        nextCursorNum != null &&
                        nextCursorNum <= rootCursor
                    threadHistoryExhausted = page.nextCursor == null || passedResolvedRoot
                    if (threadHistoryExhausted) {
                        nextHistoryCursor = null
                        currentAdapter.finishHistory()
                        hideHistoryControls()
                    } else {
                        showHistoryAction(R.string.load_older_replies)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (this@ReplyClickedDialog.adapter === currentAdapter && _binding != null) {
                    historyLoadFailed = true
                    showHistoryAction(R.string.load_failed_retry)
                }
            } finally {
                isLoadingHistory = false
            }
        }
    }

    private fun showHistoryLoading() {
        val b = _binding ?: return
        b.replyHistoryControlLayout.isVisible = true
        b.replyHistoryProgress.isVisible = true
        b.loadOlderRepliesButton.isVisible = false
    }

    private fun showHistoryAction(label: Int) {
        val b = _binding ?: return
        b.replyHistoryControlLayout.isVisible = true
        b.replyHistoryProgress.isVisible = false
        b.loadOlderRepliesButton.apply {
            setText(label)
            isVisible = true
            setOnClickListener { requestMoreHistory() }
        }
    }

    private fun hideHistoryControls() {
        val b = _binding ?: return
        b.replyHistoryProgress.isVisible = false
        b.loadOlderRepliesButton.isVisible = false
        b.replyHistoryControlLayout.isVisible = false
    }

    private fun updateButtons(chatMessage: ChatMessage) {
        val b = _binding ?: return
        with(b) {
            val messagingEnabled = requireArguments().getBoolean(KEY_MESSAGING)
            val hasIdentity = ChatAdapterUtils.hasUserIdentity(chatMessage)
            if (messagingEnabled && hasIdentity) {
                val canReply = !chatMessage.id.isNullOrBlank() &&
                    !chatMessage.isPending &&
                    !chatMessage.id.startsWith("pending")
                if (canReply) {
                    reply.visibility = View.VISIBLE
                    reply.setOnClickListener {
                        listener.onReplyClicked(chatMessage.id, chatMessage.userLogin, chatMessage.userName, chatMessage.message)
                        dismiss()
                    }
                } else {
                    reply.visibility = View.GONE
                    reply.setOnClickListener(null)
                }
                if (!chatMessage.message.isNullOrBlank()) {
                    copyMessage.visibility = View.VISIBLE
                    copyMessage.setOnClickListener {
                        listener.onCopyMessageClicked(chatMessage.message)
                        dismiss()
                    }
                } else {
                    copyMessage.visibility = View.GONE
                    copyMessage.setOnClickListener(null)
                }
            } else {
                reply.visibility = View.GONE
                reply.setOnClickListener(null)
                copyMessage.visibility = View.GONE
                copyMessage.setOnClickListener(null)
            }

            val clipboard = getSystemService(requireContext(), ClipboardManager::class.java)
            if (!chatMessage.message.isNullOrBlank()) {
                copyClip.visibility = View.VISIBLE
                copyClip.setOnClickListener {
                    clipboard?.setPrimaryClip(ClipData.newPlainText("label", chatMessage.message))
                    Toast.makeText(requireContext(), R.string.message_copied, Toast.LENGTH_SHORT).show()
                    dismiss()
                }
            } else {
                copyClip.visibility = View.GONE
                copyClip.setOnClickListener(null)
            }

            val showFullMsg = requireContext().prefs().getBoolean(AppConstants.DEBUG_CHAT_FULLMSG, false) &&
                !chatMessage.fullMsg.isNullOrBlank()
            if (showFullMsg) {
                copyFullMsg.visibility = View.VISIBLE
                copyFullMsg.setOnClickListener {
                    clipboard?.setPrimaryClip(ClipData.newPlainText("label", chatMessage.fullMsg))
                    dismiss()
                }
            } else {
                copyFullMsg.visibility = View.GONE
                copyFullMsg.setOnClickListener(null)
            }

            if (hasIdentity) {
                val targetLogin = chatMessage.userLogin?.takeIf { it.isNotBlank() }
                    ?: chatMessage.userName?.takeIf { it.isNotBlank() }
                val targetName = chatMessage.userName?.takeIf { it.isNotBlank() } ?: targetLogin
                viewProfile.visibility = View.VISIBLE
                viewProfile.setOnClickListener {
                    listener.onViewProfileClicked(chatMessage.userId, targetLogin, targetName, null)
                    dismiss()
                }
            } else {
                viewProfile.visibility = View.GONE
                viewProfile.setOnClickListener(null)
            }

            translateMessage.visibility = View.GONE
            translateMessageSelectLanguage.visibility = View.GONE
        }
    }

    fun updateUserMessages(userId: String) {
        val currentAdapter = adapter ?: return
        val indices = synchronized(currentAdapter.messages) {
            currentAdapter.messages.mapIndexedNotNull { index, message ->
                if (message.userId != null && message.userId == userId) index else null
            }
        }
        indices.forEach(currentAdapter::notifyItemChanged)
    }

    fun updateMessage(message: ChatMessage) {
        val currentAdapter = adapter ?: return
        if (currentAdapter.updateMessage(message)) {
            currentAdapter.selectedMessage?.let(::updateButtons)
        }
    }

    private fun resolveMessageLimit(): Int =
        messageLimit ?: (context?.prefs()?.getInt(AppConstants.CHAT_LIMIT, 600) ?: 600).also { messageLimit = it }

    fun newMessage(message: ChatMessage) {
        val currentAdapter = adapter ?: return
        val limit = resolveMessageLimit()
        val result = currentAdapter.applyLiveMessage(message, limit) ?: return
        when (result) {
            is ReplyClickedChatAdapter.LiveUpdateResult.Changed -> {
                if (result.selectedUpgraded) {
                    currentAdapter.selectedMessage?.let(::updateButtons)
                }
            }
            is ReplyClickedChatAdapter.LiveUpdateResult.Inserted -> {
                if (result.selectedChanged) {
                    currentAdapter.selectedMessage?.let(::updateButtons)
                }
                if (!isChatTouched && !shouldShowButton()) {
                    _binding?.recyclerView?.scrollToPosition(result.index)
                }
            }
        }
    }

    fun addMessages(messages: List<ChatMessage>, history: ChatViewModel.ThreadPage? = null) {
        val currentAdapter = adapter ?: return
        val limit = resolveMessageLimit()
        val lm = _binding?.recyclerView?.layoutManager as? LinearLayoutManager
        val anchorIndex = lm?.findFirstVisibleItemPosition()?.takeIf { it != RecyclerView.NO_POSITION }
        val anchorMessage = anchorIndex?.let { idx ->
            synchronized(currentAdapter.messages) { currentAdapter.messages.getOrNull(idx) }
        }
        val anchorTop = anchorIndex?.let { lm.findViewByPosition(it)?.top } ?: 0
        val wasAtBottom = !isChatTouched && !shouldShowButton()
        val previousSelected = currentAdapter.selectedMessage

        val changed = if (history != null) currentAdapter.mergeHistory(history, limit) else currentAdapter.mergeMessages(messages, limit)
        if (changed) {
            if (currentAdapter.selectedMessage !== previousSelected) {
                currentAdapter.selectedMessage?.let(::updateButtons)
            }
            val b = _binding ?: return
            if (history != null && anchorMessage != null) {
                val newIndex = synchronized(currentAdapter.messages) {
                    currentAdapter.messages.indexOf(anchorMessage)
                }
                if (newIndex >= 0) {
                    lm.scrollToPositionWithOffset(newIndex, anchorTop)
                }
            } else if (wasAtBottom) {
                val lastIndex = synchronized(currentAdapter.messages) { currentAdapter.messages.lastIndex }
                if (lastIndex >= 0) {
                    b.recyclerView.scrollToPosition(lastIndex)
                }
            }
        }
    }

    private fun shouldShowButton(): Boolean {
        return _binding?.recyclerView?.canScrollVertically(1) == true
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding?.recyclerView?.adapter = null
        adapter?.messageClickListener = null
        adapter = null
        isLoadingHistory = false
        historyLoadFailed = false
        threadHistoryExhausted = false
        nextHistoryCursor = null
        _binding = null
    }
}
