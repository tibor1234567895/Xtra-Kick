package com.xtrakick.app.ui.chat

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.SystemClock
import android.os.CountDownTimer
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.text.format.DateUtils
import android.util.Log
import android.util.TypedValue
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.MultiAutoCompleteTextView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.PopupMenu
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.core.content.ContextCompat
import androidx.core.content.res.use
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.core.view.setPadding
import androidx.core.view.updateLayoutParams
import androidx.core.widget.addTextChangedListener
import androidx.core.view.doOnLayout
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.xtrakick.app.ui.view.SafeLinearLayoutManager
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.crossfade
import coil3.request.target
import coil3.request.transformations
import coil3.transform.CircleCropTransformation
import com.xtrakick.app.R
import com.xtrakick.app.BuildConfig
import com.xtrakick.app.databinding.FragmentChatBinding
import com.xtrakick.app.model.chat.ChatMessage
import com.xtrakick.app.model.chat.Chatter
import com.xtrakick.app.model.chat.Emote
import com.xtrakick.app.model.chat.KickGiftTrain
import com.xtrakick.app.model.chat.Prediction
import com.xtrakick.app.model.chat.RecentEmote
import com.xtrakick.app.model.chat.RoomState
import com.xtrakick.app.model.ui.Stream
import com.xtrakick.app.repository.KickRepository
import com.xtrakick.app.ui.channel.ChannelPagerFragmentDirections
import com.xtrakick.app.ui.common.BaseNetworkFragment
import com.xtrakick.app.ui.login.LoginActivity
import com.xtrakick.app.ui.main.MainActivity
import com.xtrakick.app.ui.multipov.MultiPovFragment
import com.xtrakick.app.ui.player.PlayerFragment
import com.xtrakick.app.ui.view.GridAutofitLayoutManager
import com.xtrakick.app.ui.view.AutoCompleteAdapter
import com.xtrakick.app.ui.view.SlashCommand
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.AuthStateHelper
import com.xtrakick.app.util.KickApiHelper
import com.xtrakick.app.util.chat.ChatAdapterUtils
import com.xtrakick.app.util.chat.ChatBackgroundUtils
import com.xtrakick.app.util.getAlertDialogBuilder
import com.xtrakick.app.util.prefs
import com.xtrakick.app.util.tokenPrefs
import com.google.android.material.color.MaterialColors
import com.google.android.material.snackbar.Snackbar
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.text.NumberFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.roundToInt
import javax.inject.Inject

@AndroidEntryPoint
class ChatFragment : BaseNetworkFragment(), MessageClickedDialog.OnButtonClickListener, ReplyClickedDialog.OnButtonClickListener {
    private var _binding: FragmentChatBinding? = null
    private val binding get() = _binding!!
    private val viewModel: ChatViewModel by viewModels()
    private var adapter: ChatAdapter? = null

    @Inject
    lateinit var kickRepository: KickRepository

    private val rewardsUiHelper by lazy {
        KickRewardsUiHelper(
            fragment = this,
            kickRepository = kickRepository,
            getNetworkLibrary = ::currentNetworkLibrary,
            getChannelLogin = ::currentChannelLogin,
            onRewardStateChanged = ::refreshKickRewardState,
        )
    }

    private val chatIdentityUiHelper by lazy {
        KickChatIdentityUiHelper(
            fragment = this,
            viewModel = viewModel,
            getChannelId = { arguments?.getString(KEY_CHANNEL_ID) },
            getChannelLogin = ::currentChannelLogin,
        )
    }

    private val pollPredictionUiHelper by lazy {
        KickPollPredictionUiHelper(
            fragment = this,
            kickRepository = kickRepository,
            viewModel = viewModel,
            getChannelLogin = ::currentChannelLogin,
            onRewardStateChanged = ::refreshKickRewardState,
        )
    }

    private val pinnedGiftUiHelper by lazy {
        ChatPinnedGiftUiHelper(
            fragment = this,
            viewModel = viewModel,
            getBinding = { _binding },
            getChatUrl = { requireArguments().getString(KEY_CHAT_URL) },
            onHeaderBadgesLayoutNeeded = ::updateHeaderBadgeLayout,
            onOpenPinnedHistory = { seed ->
                pinnedMessageDialogSeed = seed
                val isContentLive = requireArguments().getBoolean(KEY_IS_LIVE, false) && !isLiveRewound
                MessageClickedDialog.newInstance(
                    messagingEnabled && (_binding?.messageView?.isVisible ?: true),
                    requireArguments().getString(KEY_CHANNEL_ID),
                    requireArguments().getString(KEY_CHANNEL_LOGIN),
                    isLive = isContentLive,
                    seedMessage = seed,
                ).show(childFragmentManager, "messageDialog")
            },
        )
    }

    private var isChatTouched = false
    private var followChatTail = true

    // True while a programmatic tail-follow scroll (scrollChatToBottom) is in flight, so the
    // scroll-down pill is driven by user gestures only and never flashes from layout passes.
    private var programmaticTailScroll = false
    private val scrollDownButtonThresholdPx get() = 112.dp()

    // Desired pill state; repeated calls with the same value must not restart the fade animation.
    private var scrollDownButtonShown = false
    private var lastMessageDialogOpenedAt = 0L
    private var lastReplyDialogOpenedAt = 0L
    private var showChatStatus = false
    private var recentEmotes = emptyList<RecentEmote>()
    private var quickEmotesAdapter: QuickEmotesAdapter? = null
    private var suppressQuickEmotesReorder = false
    private var inputEmoteRenderer: InputEmoteRenderer? = null
    private var delayBadgeActive = false
    private var roomModeBadgeText: String? = null
    private var lastRoomStateSignature: String? = null
    private var delayBadgeFirstShown = false
    private var raidCountdownTimer: CountDownTimer? = null
    private var giftTrainAdapter: GiftTrainCardsAdapter? = null
    private var giftTrainTimer: CountDownTimer? = null
    private val hideDelayBadgeRunnable = Runnable {
        _binding?.chatDelayText?.visibility = View.GONE
        updateHeaderBadgeLayout()
    }
    private val hideRoomModeBadgeRunnable = Runnable {
        _binding?.chatModeText?.apply {
            isSelected = false
            visibility = View.GONE
        }
        updateHeaderBadgeLayout()
    }
    private var messagingEnabled = false
    var isLiveRewound = false
    private var pinnedMessageDialogSeed: ChatMessage? = null
    private var tappedMessageDialogSeed: ChatMessage? = null
    private var tappedReplyDialogSeed: ChatMessage? = null
    private var channelPointsDialog: android.app.Dialog? = null
    private var rebuildingChannelPointsDialog = false
    private var skipNextResumeRewardsRefresh = false
    private var scrollToBottomQueued = false
    private var pendingScrollToBottomPosition: Int? = null
    private var panelAnimationsFrozen = false
    private var lifecycleAnimationsFrozen = false
    private var lastAppliedAnimationsFrozen: Boolean? = null
    private var lastRenderedChatMs = 0L
    private var renderBufferedScheduled = false
    private var hasPendingBufferedRender = false
    private val renderBufferedRunnable = Runnable {
        renderBufferedScheduled = false
        renderBufferedMessages()
    }
    private val chatPreferenceChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key in LIVE_CHAT_RENDER_SETTING_KEYS) {
            refreshLiveChatRenderSettings()
        }
        when (key) {
            AppConstants.CHAT_QUICK_EMOTES -> updateQuickEmotesBar()
            AppConstants.CHAT_QUICK_EMOTES_SIZE -> refreshQuickEmotes()
            AppConstants.CHAT_RENDER_INPUT_EMOTES -> inputEmoteRenderer?.setEnabled(
                messagingEnabled && requireContext().prefs().getBoolean(AppConstants.CHAT_RENDER_INPUT_EMOTES, true)
            )
            AppConstants.CHAT_IMAGE_QUALITY -> refreshQuickEmotes()
            AppConstants.CHAT_DISABLE_GIFT_TRAIN_BANNER -> viewModel.dismissGiftTrain()
            AppConstants.CHAT_DISABLE_PINNED_MESSAGES -> pinnedGiftUiHelper.renderPinnedGift()
            AppConstants.CHAT_SHOW_CHANNEL_POINTS_BUTTON -> renderChannelPointsButton()
        }
    }

    private var autoCompleteAdapter: AutoCompleteAdapter? = null
    private val spaceTokenizer = SpaceTokenizer()
    private var emoteSectionAdapter: EmoteSectionAdapter? = null
    private var emoteSearchQuery = ""
    private val emoteSectionExpansion = mutableMapOf<String, Boolean>()
    private val prewarmedEmoteUrls = ConcurrentHashMap.newKeySet<String>()
    private var pickerWarmupQueued = false
    private var pickerWarmupJob: Job? = null

    private val backPressedCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (_binding?.autoCompleteContainer?.isVisible == true) {
                hideAutoComplete()
                return
            }
            toggleEmoteMenu(false)
        }
    }

    private val messageDialog: MessageClickedDialog?
        get() = childFragmentManager.findFragmentByTag("messageDialog") as? MessageClickedDialog

    private val replyDialog: ReplyClickedDialog?
        get() = childFragmentManager.findFragmentByTag("replyDialog") as? ReplyClickedDialog

    private fun openRaidTarget(raid: com.xtrakick.app.model.chat.Raid) {
        (requireActivity() as? MainActivity)?.startStream(
            Stream(
                source = AppConstants.KICK,
                channelId = raid.targetId,
                channelLogin = raid.targetLogin,
                channelName = raid.targetName,
                profileImageUrl = raid.targetProfileImage,
            )
        )
    }

    private fun formatRaidTargetName(raid: com.xtrakick.app.model.chat.Raid): String? {
        return if (raid.targetLogin != null && !raid.targetLogin.equals(raid.targetName, true)) {
            when (requireContext().prefs().getString(AppConstants.UI_NAME_DISPLAY, "1")) {
                "0" -> "${raid.targetName}(${raid.targetLogin})"
                "1" -> raid.targetName
                else -> raid.targetLogin
            }
        } else {
            raid.targetName ?: raid.targetLogin
        }
    }

    private fun setRaidBannerText(raid: com.xtrakick.app.model.chat.Raid, secondsLeft: Int? = null) {
        val baseText = getString(
            R.string.raid_text,
            formatRaidTargetName(raid),
            raid.viewerCount ?: 0
        )
        binding.raidText.text = secondsLeft?.takeIf { it > 0 }?.let {
            "$baseText - switching in ${it}s"
        } ?: baseText
    }

    private fun dismissRaidBanner() {
        raidCountdownTimer?.cancel()
        raidCountdownTimer = null
        binding.raidLayout.visibility = View.GONE
        viewModel.raidClosed = true
    }

    private val chatLoginLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            val isLoggedIn = AuthStateHelper.isKickLoggedIn(requireContext())
            AuthStateHelper.notifyAuthStateChanged(isLoggedIn)
            updateMessagingState(isLoggedIn)
            if (isLoggedIn) {
                reconnect()
            }
        }
    }

    private fun configureRaidAction(raid: com.xtrakick.app.model.chat.Raid) {
        val autoSwitch = requireContext().prefs().getBoolean(AppConstants.CHAT_RAIDS_AUTO_SWITCH, true) && parentFragment is PlayerFragment
        val countdownActive = (raid.countdownSeconds ?: 0) > 0
        if (autoSwitch && countdownActive) {
            binding.raidAction.setText(R.string.raid_stay)
            binding.raidAction.setOnClickListener { dismissRaidBanner() }
        } else {
            binding.raidAction.setText(R.string.raid_join)
            binding.raidAction.setOnClickListener {
                dismissRaidBanner()
                openRaidTarget(raid)
            }
        }
    }

    private fun startRaidCountdown(raid: com.xtrakick.app.model.chat.Raid, seconds: Int) {
        raidCountdownTimer?.cancel()
        setRaidBannerText(raid, seconds)
        raidCountdownTimer = object : CountDownTimer(seconds * 1000L, 1000L) {
            override fun onTick(millisUntilFinished: Long) {
                setRaidBannerText(raid, ((millisUntilFinished + 999L) / 1000L).toInt())
            }

            override fun onFinish() {
                if (requireContext().prefs().getBoolean(AppConstants.CHAT_RAIDS_AUTO_SWITCH, true) && parentFragment is PlayerFragment) {
                    dismissRaidBanner()
                    openRaidTarget(raid)
                } else {
                    raidCountdownTimer = null
                    setRaidBannerText(raid)
                    configureRaidAction(raid)
                }
            }
        }.also { it.start() }
    }

    private fun renderGiftTrain(train: KickGiftTrain?) {
        val binding = _binding ?: return
        giftTrainTimer?.cancel()
        giftTrainTimer = null
        if (train == null) {
            binding.giftTrainLayout.visibility = View.GONE
            return
        }
        binding.giftTrainLayout.visibility = View.VISIBLE
        binding.giftTrainTitle.text = buildGiftTrainTitle(train)
        val nameColor = giftTrainNameColor(train)
        binding.giftTrainIcon.imageTintList = android.content.res.ColorStateList.valueOf(nameColor)
        binding.giftTrainProgress.progressTintList = android.content.res.ColorStateList.valueOf(nameColor)
        giftTrainAdapter?.submit(train.gifterName, train.giftees, nameColor)
        val durationMs = train.displayDurationMs
        val remainingMs = (train.lastUpdatedAtMs + durationMs - SystemClock.elapsedRealtime()).coerceIn(1L, durationMs)
        binding.giftTrainProgress.progress = ((remainingMs.toFloat() / durationMs) * binding.giftTrainProgress.max).toInt()
        giftTrainTimer = object : CountDownTimer(remainingMs, 100L) {
            override fun onTick(millisUntilFinished: Long) {
                val binding = _binding ?: return
                binding.giftTrainProgress.progress = ((millisUntilFinished.toFloat() / durationMs) * binding.giftTrainProgress.max).toInt()
            }

            override fun onFinish() {
                giftTrainTimer = null
                _binding?.giftTrainLayout?.visibility = View.GONE
            }
        }.also { it.start() }
    }

    private fun giftTrainNameColor(train: KickGiftTrain): Int = ChatAdapterUtils.getSavedColor(
        train.gifterColor ?: "#00E701",
        hashMapOf(),
        requireContext().prefs().getBoolean(AppConstants.CHAT_THEME_ADAPTED_USERNAME_COLOR, true),
        isLightTheme = false,
    )

    private fun buildGiftTrainTitle(train: KickGiftTrain): CharSequence {
        val binding = _binding ?: return ""
        val gifter = train.gifterName ?: binding.root.context.getString(R.string.kick_gift_train_someone)
        val text = if (train.totalGifted > 1) {
            binding.root.context.getString(R.string.kick_gift_train_banner, gifter, train.totalGifted)
        } else {
            binding.root.context.getString(R.string.kick_gift_train_banner_one, gifter)
        }
        return SpannableStringBuilder(text).apply {
            val start = text.indexOf(gifter)
            if (start >= 0) {
                setSpan(StyleSpan(Typeface.BOLD), start, start + gifter.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(ForegroundColorSpan(giftTrainNameColor(train)), start, start + gifter.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
    }

    private fun setupEmotePicker() {
        val binding = _binding ?: return
        if (emoteSectionAdapter == null) {
            emoteSectionAdapter = EmoteSectionAdapter(
                fragment = this,
                onToggle = ::toggleEmoteSection,
                onEmoteClick = ::appendEmote,
                onEmoteLongClick = { anchor, emote -> showEmoteActionsMenu(anchor, emote, fromQuickBar = false) },
                onClearRecent = ::confirmClearRecentEmotes,
                emoteQuality = requireContext().prefs().getString(AppConstants.CHAT_IMAGE_QUALITY, "4") ?: "4",
            )
        }
        binding.emoteSections.itemAnimator = null
        val columnWidth = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 52f, resources.displayMetrics).toInt()
        val gridLayoutManager = (binding.emoteSections.layoutManager as? GridAutofitLayoutManager)
            ?: GridAutofitLayoutManager(requireContext(), columnWidth)
        gridLayoutManager.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int {
                val adapter = emoteSectionAdapter ?: return gridLayoutManager.spanCount
                return adapter.getSpanSize(position, gridLayoutManager.spanCount)
            }
        }
        binding.emoteSections.layoutManager = gridLayoutManager
        binding.emoteSections.adapter = emoteSectionAdapter
        binding.emoteSections.setHasFixedSize(true)
        binding.emoteSections.setItemViewCacheSize(20)
        // setupEmotePicker re-runs on every messaging-state change; listeners stack.
        if (binding.emoteSections.tag == null) {
            binding.emoteSections.tag = true
            binding.emoteSections.addOnScrollListener(scrollActivityListener())
            viewLifecycleOwner.lifecycleScope.launch {
                EmoteImageLoader.warmingCacheEvents.collect {
                    emoteSectionAdapter?.notifyDataSetChanged()
                    delay(2_000)
                }
            }
        }
        if (binding.emoteSearch.tag == null) {
            binding.emoteSearch.setText(emoteSearchQuery)
            binding.emoteSearch.addTextChangedListener(onTextChanged = { text, _, _, _ ->
                val nextQuery = text?.toString().orEmpty()
                if (nextQuery != emoteSearchQuery) {
                    emoteSearchQuery = nextQuery
                    refreshEmotePickerSections()
                }
            })
            binding.emoteSearch.tag = true
        }
        refreshEmotePickerSections()
    }

    private fun toggleEmoteSection(section: EmotePickerSection) {
        if (emoteSearchQuery.isNotBlank()) return
        val expanded = emoteSectionExpansion[section.key] ?: section.expandedByDefault
        emoteSectionExpansion[section.key] = !expanded
        refreshEmotePickerSections()
    }

    private fun pinnedEmoteNames(): Set<String> =
        recentEmotes.mapNotNullTo(HashSet()) { if (it.isPinned) it.name else null }

    private fun refreshEmotePickerSections() {
        val adapter = emoteSectionAdapter ?: return
        val hasQuery = emoteSearchQuery.isNotBlank()
        val hasUnpinnedRecent = recentEmotes.any { !it.isPinned }
        adapter.pinnedEmoteNames = pinnedEmoteNames()
        val sections = viewModel.getEmotePickerSections(recentEmotes, emoteSearchQuery).map { section ->
            section.copy(
                expanded = if (hasQuery) true else emoteSectionExpansion[section.key] ?: section.expandedByDefault,
                showClearAction = !hasQuery && section.key == "recent" && hasUnpinnedRecent,
            )
        }
        adapter.submitSections(sections)
        queueEmotePickerWarmup(sections)
    }

    private fun queueEmotePickerWarmup(sections: List<EmotePickerSection>) {
        if (pickerWarmupQueued || sections.isEmpty()) return
        pickerWarmupQueued = true
        binding.emoteSections.post {
            pickerWarmupQueued = false
            if (_binding == null) return@post
            prewarmEmotePickerAssets(sections)
        }
    }

    private fun prewarmEmotePickerAssets(sections: List<EmotePickerSection>) {
        val context = context ?: return
        val appContext = context.applicationContext
        val connectivityManager = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (connectivityManager?.isActiveNetworkMetered == true) return
        val quality = appContext.prefs().getString(AppConstants.CHAT_IMAGE_QUALITY, "4") ?: "4"
        val warmupCandidates = buildList(36) {
            val seenNames = HashSet<String?>(36)
            for (sectionIndex in 0 until minOf(4, sections.size)) {
                val emotes = sections[sectionIndex].emotes
                val sectionLimit = minOf(if (sectionIndex == 0) 18 else 10, emotes.size)
                for (i in 0 until sectionLimit) {
                    val emote = emotes[i]
                    if (seenNames.add(emote.name)) {
                        val url = when (quality) {
                            "4" -> emote.url4x ?: emote.url3x ?: emote.url2x ?: emote.url1x
                            "3" -> emote.url3x ?: emote.url2x ?: emote.url1x
                            "2" -> emote.url2x ?: emote.url1x
                            else -> emote.url1x
                        }
                        if (url != null && url !in prewarmedEmoteUrls) {
                            add(url to emote.thirdParty)
                        }
                        if (size >= 36) break
                    }
                }
                if (size >= 36) break
            }
        }
        if (warmupCandidates.isEmpty()) return

        pickerWarmupJob?.cancel()
        pickerWarmupJob = viewLifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
            val loader = appContext.imageLoader
            for ((url, thirdParty) in warmupCandidates) {
                ensureActive()
                val alreadyCached = runCatching {
                    loader.diskCache?.openSnapshot(url)?.use { true } ?: false
                }.getOrDefault(false)
                if (alreadyCached) {
                    prewarmedEmoteUrls.add(url)
                } else {
                    runCatching {
                        loader.execute(EmoteImageLoader.buildWarmCacheRequest(appContext, url, thirdParty))
                    }.onSuccess {
                        prewarmedEmoteUrls.add(url)
                    }.onFailure { error ->
                        if (error is CancellationException) throw error
                    }
                }
            }
        }
    }

    private fun scheduleRenderBufferedMessages() {
        val binding = _binding ?: return
        if (panelAnimationsFrozen || lifecycleAnimationsFrozen) {
            hasPendingBufferedRender = true
            return
        }
        val now = SystemClock.uptimeMillis()
        val elapsed = now - lastRenderedChatMs
        if (elapsed >= CHAT_RENDER_COALESCE_MS) {
            if (renderBufferedScheduled) {
                binding.recyclerView.removeCallbacks(renderBufferedRunnable)
                renderBufferedScheduled = false
            }
            renderBufferedMessages()
        } else if (!renderBufferedScheduled) {
            renderBufferedScheduled = true
            binding.recyclerView.postDelayed(renderBufferedRunnable, CHAT_RENDER_COALESCE_MS - elapsed)
        }
    }

    private fun renderBufferedMessages() {
        val binding = _binding ?: return
        if (panelAnimationsFrozen || lifecycleAnimationsFrozen) {
            hasPendingBufferedRender = true
            return
        }
        val adapter = adapter ?: return
        if (renderBufferedScheduled) {
            binding.recyclerView.removeCallbacks(renderBufferedRunnable)
            renderBufferedScheduled = false
        }
        hasPendingBufferedRender = false
        lastRenderedChatMs = SystemClock.uptimeMillis()
        val snapshot = synchronized(viewModel.chatMessages) { viewModel.chatMessages.toList() }
        adapter.submitList(snapshot) {
            val active = _binding === binding && this.adapter === adapter && adapter.itemCount > 0 && !isChatTouched
            if (active && followChatTail) {
                scrollChatToBottom(adapter.itemCount - 1)
            } else if (active) {
                // Deferred so the measurement sees the layout this submit produces, not the stale one.
                binding.recyclerView.post {
                    if (_binding === binding && this.adapter === adapter && !isChatTouched && !programmaticTailScroll) {
                        val recyclerView = binding.recyclerView
                        if (recyclerView.canScrollVertically(1) && distanceFromBottom(recyclerView) >= scrollDownButtonThresholdPx) {
                            setScrollDownButtonVisible(true)
                        }
                    }
                }
            }
        }
    }

    private fun setScrollDownButtonVisible(visible: Boolean) {
        val btn = _binding?.btnDown ?: return
        if (visible == scrollDownButtonShown) return
        scrollDownButtonShown = visible
        btn.animate().cancel()
        if (visible) {
            btn.visibility = View.VISIBLE
            btn.scaleX = 0.8f
            btn.scaleY = 0.8f
            btn.alpha = 0f
            btn.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(160L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        } else {
            btn.animate()
                .alpha(0f)
                .scaleX(0.8f)
                .scaleY(0.8f)
                .setDuration(120L)
                .setInterpolator(DecelerateInterpolator())
                .withEndAction {
                    if (!scrollDownButtonShown) {
                        btn.visibility = View.GONE
                        btn.scaleX = 1f
                        btn.scaleY = 1f
                    }
                }
                .start()
        }
    }

    private fun scrollChatToBottom(position: Int) {
        val binding = _binding ?: return
        if (position < 0) return
        programmaticTailScroll = true
        pendingScrollToBottomPosition = position
        if (scrollToBottomQueued) return
        scrollToBottomQueued = true
        val recyclerView = binding.recyclerView
        recyclerView.post {
            val activeBinding = _binding ?: return@post
            scrollToBottomQueued = false
            val targetPosition = pendingScrollToBottomPosition ?: return@post
            pendingScrollToBottomPosition = null
            activeBinding.recyclerView.scrollToPosition(targetPosition)
            activeBinding.recyclerView.doOnLayout { view ->
                val laidOutRecyclerView = view as? RecyclerView
                if (laidOutRecyclerView != null && laidOutRecyclerView.canScrollVertically(1)) {
                    laidOutRecyclerView.scrollBy(0, laidOutRecyclerView.computeVerticalScrollRange())
                }
                programmaticTailScroll = false
            }
        }
    }

    private fun distanceFromBottom(recyclerView: RecyclerView): Int {
        return recyclerView.computeVerticalScrollRange() - recyclerView.computeVerticalScrollOffset() - recyclerView.computeVerticalScrollExtent()
    }

    private fun currentChannelLogin(): String? {
        return requireArguments().getString(KEY_CHANNEL_LOGIN)
    }

    private fun refreshKickRewardState() {
        val args = arguments ?: return
        if (!currentChatSource().equals(AppConstants.KICK, true) ||
            !args.getBoolean(KEY_IS_LIVE, false) ||
            isLiveRewound
        ) {
            return
        }
        viewModel.refreshKickChannelPointState(
            networkLibrary = requireContext().prefs().getString(AppConstants.NETWORK_LIBRARY, "OkHttp"),
            channelId = args.getString(KEY_CHANNEL_ID),
            channelLogin = currentChannelLogin(),
            verifyChannelLive = args.getBoolean(KEY_VERIFY_CHANNEL_LIVE, false),
        )
    }

    private fun currentChatSource(): String? {
        return requireArguments().getString(KEY_SOURCE)
    }

    private fun hasVisibleChannelPointState(): Boolean {
        val summary = viewModel.channelPointsSummary.value
        return summary.balance != null || summary.rewards.isNotEmpty() || summary.rewardsAvailable
    }

    private fun buildChannelPointsButtonText(): String {
        val summary = viewModel.channelPointsSummary.value
        val balanceText = summary.balance?.let { getString(R.string.channel_points_balance, NumberFormat.getInstance().format(it)) }
        val rewardCountText = if (summary.rewards.isNotEmpty()) {
            resources.getQuantityString(R.plurals.kick_reward_count, summary.rewards.size, summary.rewards.size)
        } else {
            null
        }
        return listOfNotNull(balanceText, rewardCountText).joinToString(" • ").ifBlank {
            getString(R.string.channel_points_rewards_title)
        }
    }

    private fun renderChannelPointsButton() {
        val binding = _binding ?: return
        val isKickChat = currentChatSource().equals(AppConstants.KICK, true)
        val showChannelPointsButton = requireContext().prefs().getBoolean(AppConstants.CHAT_SHOW_CHANNEL_POINTS_BUTTON, true)
        val visible = hasVisibleChannelPointState()
        binding.channelPointsButton.isGone = true
        binding.channelPointsInputButton.isVisible = isKickChat && showChannelPointsButton
        binding.channelPointsInputButton.alpha = 1f
        binding.channelPointsInputButton.contentDescription = buildChannelPointsButtonText()
        binding.channelPointsInputButton.setOnClickListener {
            if (visible) {
                refreshKickRewardState()
                showChannelPointRewardsDialog()
            } else {
                refreshKickRewardState()
                Toast.makeText(requireContext(), getString(R.string.channel_points_loading), Toast.LENGTH_SHORT).show()
            }
        }
        binding.channelPointsInputButton.setOnLongClickListener {
            if (currentChatSource().equals(AppConstants.KICK, true) &&
                rewardsUiHelper.isKickRewardsOwnerChannel() &&
                rewardsUiHelper.hasAnyKickScope("channel:rewards:read", "channel:rewards:write")
            ) {
                rewardsUiHelper.showKickChannelPointActionsDialog()
                true
            } else {
                false
            }
        }
    }

    private fun Int.dp(): Int = (this * resources.displayMetrics.density).roundToInt()

    private fun parseRewardBackgroundColor(color: String?): Int? {
        if (color.isNullOrBlank()) return null
        return runCatching { Color.parseColor(color) }.getOrNull()
    }

    private fun createViewerRewardTile(
        reward: com.xtrakick.app.model.chat.ChannelPointReward,
        tileWidth: Int,
        onClick: () -> Unit,
    ): View {
        val context = requireContext()
        val rewardColor = parseRewardBackgroundColor(reward.backgroundColor)
            ?: ContextCompat.getColor(context, R.color.accent)
        val tileBackground = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 12.dp().toFloat()
            setColor(rewardColor)
        }
        val title = reward.title ?: reward.prompt ?: reward.id ?: getString(R.string.channel_points_rewards_title)
        val metadata = buildList {
            if (reward.isUserInputRequired == true) add(getString(R.string.channel_points_reward_input_required))
            if (reward.isEnabled == false) add(getString(R.string.channel_points_reward_disabled))
        }.joinToString(" • ")
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = GridLayout.LayoutParams().apply {
                width = tileWidth
                height = GridLayout.LayoutParams.WRAP_CONTENT
                setMargins(0, 0, 8.dp(), 10.dp())
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED)
            }

            addView(FrameLayout(context).apply {
                background = tileBackground
                foreground = ContextCompat.getDrawable(context, android.R.drawable.list_selector_background)
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
                minimumHeight = tileWidth
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    tileWidth
                )

                addView(ImageView(context).apply {
                    setImageResource(R.drawable.ic_channel_points_black_24)
                    imageTintList = android.content.res.ColorStateList.valueOf(ColorUtils.setAlphaComponent(Color.BLACK, 215))
                    layoutParams = FrameLayout.LayoutParams(18.dp(), 18.dp()).apply {
                        topMargin = 10.dp()
                        gravity = android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL
                    }
                })

                addView(TextView(context).apply {
                    text = NumberFormat.getInstance().format(reward.cost ?: 0)
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    textSize = 12f
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = 11.dp().toFloat()
                        setColor(ColorUtils.setAlphaComponent(Color.BLACK, 130))
                    }
                    setPadding(10.dp(), 4.dp(), 10.dp(), 4.dp())
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = 10.dp()
                        gravity = android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL
                    }
                })

                if (reward.isUserInputRequired == true) {
                    addView(TextView(context).apply {
                        setText(R.string.chat_reward_input_required_abbreviation)
                        setTypeface(typeface, Typeface.BOLD)
                        setTextColor(Color.WHITE)
                        textSize = 10f
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            cornerRadius = 9.dp().toFloat()
                            setColor(ColorUtils.setAlphaComponent(Color.BLACK, 118))
                        }
                        setPadding(7.dp(), 3.dp(), 7.dp(), 3.dp())
                        layoutParams = FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.WRAP_CONTENT,
                            FrameLayout.LayoutParams.WRAP_CONTENT
                        ).apply {
                            rightMargin = 10.dp()
                            topMargin = 10.dp()
                            gravity = android.view.Gravity.TOP or android.view.Gravity.END
                        }
                    })
                }
            })

            addView(TextView(context).apply {
                text = title
                setTypeface(typeface, Typeface.BOLD)
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                minLines = 1
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(2.dp(), 6.dp(), 2.dp(), 0)
            })
        }
    }

    private fun getChannelPointsDialogPrediction(): Prediction? {
        return viewModel.prediction.value ?: viewModel.latestPrediction.value
    }

    private fun formatCompactPoints(value: Long): String {
        fun compact(amount: Double, suffix: String): String {
            val rounded = (amount * 10).roundToInt() / 10.0
            val text = if (rounded % 1.0 == 0.0) {
                rounded.toInt().toString()
            } else {
                rounded.toString()
            }
            return "$text$suffix"
        }
        return when {
            value >= 1_000_000_000L -> compact(value / 1_000_000_000.0, "B")
            value >= 1_000_000L -> compact(value / 1_000_000.0, "M")
            value >= 1_000L -> compact(value / 1_000.0, "K")
            else -> NumberFormat.getInstance().format(value)
        }
    }

    private fun buildChannelPointsPredictionStatusBadgeText(prediction: Prediction): String {
        return when {
            prediction.isActive() -> {
                val secondsLeft = (
                    if (viewModel.prediction.value?.id == prediction.id) {
                        viewModel.predictionSecondsLeft.value
                    } else {
                        null
                    }
                    ) ?: prediction.createdAt?.let { createdAt ->
                    prediction.predictionWindowSeconds?.let { duration ->
                        (((createdAt + (duration * 1000L)) - System.currentTimeMillis()) / 1000L).toInt()
                    }
                }
                if (secondsLeft != null && secondsLeft > 0) {
                    getString(R.string.remaining_time, DateUtils.formatElapsedTime(secondsLeft.toLong()))
                } else {
                    getString(R.string.channel_points_prediction_open)
                }
            }
            prediction.isLocked() -> getString(R.string.prediction_locked)
            prediction.isCanceled() -> getString(R.string.prediction_refunded)
            else -> formatPredictionFinishedAt(prediction)?.let {
                getString(R.string.channel_points_prediction_closed_at, it)
            } ?: getString(R.string.channel_points_prediction_closed)
        }
    }

    private fun formatPredictionOdds(returnRate: Double?): String? {
        if (returnRate == null || returnRate <= 0.0) return null
        val rounded = (returnRate * 10).roundToInt() / 10.0
        val text = if (rounded % 1.0 == 0.0) rounded.toInt().toString() else rounded.toString()
        return getString(R.string.channel_points_prediction_odds, text)
    }

    private fun predictionFinishedAt(prediction: Prediction): Long? {
        return prediction.endedAt ?: prediction.createdAt?.let { createdAt ->
            prediction.predictionWindowSeconds?.let { duration -> createdAt + (duration * 1000L) }
        }
    }

    private fun formatPredictionFinishedAt(prediction: Prediction): String? {
        val finishedAt = predictionFinishedAt(prediction) ?: return null
        return DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(finishedAt))
    }

    private fun buildChannelPointsPredictionSummaryText(prediction: Prediction): String? {
        val userVote = prediction.userVote ?: return null
        val stake = userVote.totalVoteAmount ?: return null
        val selectedOutcome = prediction.outcomes.orEmpty().firstOrNull { it.id == userVote.outcomeId }
        val payout = selectedOutcome?.returnRate
            ?.takeIf { it > 0.0 }
            ?.let { (stake * it).roundToInt() }
            ?.let { NumberFormat.getInstance().format(it) }
        return when {
            payout != null -> {
                getString(
                    R.string.channel_points_prediction_summary_full,
                    NumberFormat.getInstance().format(stake),
                    payout,
                )
            }
            else -> {
                getString(
                    R.string.channel_points_prediction_summary_basic,
                    NumberFormat.getInstance().format(stake),
                )
            }
        }
    }

    private fun buildResolvedPredictionResultText(prediction: Prediction): String? {
        if (!prediction.isResolved()) return null
        val userVote = prediction.userVote ?: return null
        val stake = userVote.totalVoteAmount ?: return null
        val selectedOutcome = prediction.outcomes.orEmpty().firstOrNull { it.id == userVote.outcomeId }
        val won = selectedOutcome?.isWinner == true || (prediction.winningOutcomeId != null && prediction.winningOutcomeId == userVote.outcomeId)
        return if (won) {
            val payout = selectedOutcome?.returnRate
                ?.takeIf { it > 0.0 }
                ?.let { (stake * it).roundToInt() }
                ?: stake
            getString(R.string.prediction_result_won, formatCompactPoints(payout.toLong()))
        } else {
            getString(R.string.prediction_result_lost, formatCompactPoints(stake.toLong()))
        }
    }

    private fun createChannelPointsPollCard(
        poll: com.xtrakick.app.model.chat.Poll,
        onTimerViewCreated: ((TextView) -> Unit)? = null,
        onProgressBarCreated: ((android.widget.ProgressBar) -> Unit)? = null,
    ): View {
        val context = requireContext()
        val cardSurface = MaterialColors.getColor(context, com.google.android.material.R.attr.colorSurfaceContainer, Color.DKGRAY)
        val rowSurface = MaterialColors.getColor(context, com.google.android.material.R.attr.colorSurfaceContainerHigh, Color.GRAY)
        val onSurface = MaterialColors.getColor(context, com.google.android.material.R.attr.colorOnSurface, Color.WHITE)
        val onSurfaceVariant = MaterialColors.getColor(context, com.google.android.material.R.attr.colorOnSurfaceVariant, Color.LTGRAY)
        val primaryColor = MaterialColors.getColor(context, androidx.appcompat.R.attr.colorPrimary, Color.WHITE)
        val trackColor = ColorUtils.setAlphaComponent(onSurface, 24)
        val titleText = poll.title?.takeIf { it.isNotBlank() }
            ?: getString(R.string.poll_title, "")
        val canVotePoll = currentChannelLogin() != null && poll.isActive() && poll.hasVoted != true
        val maxVotes = poll.choices.orEmpty().maxOfOrNull { it.totalVotes ?: 0 } ?: 0
        val winnerCount = poll.choices.orEmpty().count { (it.totalVotes ?: 0) == maxVotes && maxVotes > 0 }
        val totalVotes = max(poll.totalVotes ?: 0, 1)

        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 16.dp().toFloat()
                setColor(cardSurface)
            }
            setPadding(14.dp(), 14.dp(), 14.dp(), 14.dp())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = 14.dp()
            }

            val secondsLeft = viewModel.pollSecondsLeft.value
            val timerView = TextView(context).apply {
                isVisible = poll.isActive() && secondsLeft != null && secondsLeft > 0
                if (secondsLeft != null && secondsLeft > 0) {
                    text = getString(R.string.remaining_time, DateUtils.formatElapsedTime(secondsLeft.toLong()))
                }
                setTypeface(typeface, Typeface.BOLD)
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelMedium)
                setTextColor(primaryColor)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 10.dp().toFloat()
                    setColor(ColorUtils.setAlphaComponent(primaryColor, 32))
                }
                setPadding(8.dp(), 3.dp(), 8.dp(), 3.dp())
            }
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                addView(TextView(context).apply {
                    text = titleText
                    setTypeface(typeface, Typeface.BOLD)
                    setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleMedium)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                addView(timerView)
            })
            onTimerViewCreated?.invoke(timerView)

            if (canVotePoll) {
                addView(TextView(context).apply {
                    text = getString(R.string.kick_poll_tap_to_vote)
                    setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
                    setTextColor(onSurfaceVariant)
                    setPadding(0, 4.dp(), 0, 2.dp())
                })
            }

            poll.choices.orEmpty().forEachIndexed { index, choice ->
                val isSelected = poll.votedChoiceId != null && choice.id == poll.votedChoiceId
                val isUniqueWinner = !poll.isActive() && winnerCount == 1 && maxVotes > 0 && (choice.totalVotes ?: 0) == maxVotes
                val choiceClickable = canVotePoll && choice.id != null
                val percent = (((choice.totalVotes ?: 0).toLong() * 100.0) / totalVotes).roundToInt()
                val accent = pollPredictionUiHelper.outcomeAccentColor(index, primaryColor)

                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = 12.dp().toFloat()
                        if (isSelected || isUniqueWinner) {
                            setColor(ColorUtils.setAlphaComponent(accent, 34))
                            setStroke(1.dp(), ColorUtils.setAlphaComponent(accent, 150))
                        } else {
                            setColor(rowSurface)
                        }
                    }
                    setPadding(12.dp(), 10.dp(), 12.dp(), 10.dp())
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = 8.dp()
                    }
                    if (choiceClickable) {
                        isClickable = true
                        isFocusable = true
                        pollPredictionUiHelper.applySelectableRipple(this)
                        val choiceId = choice.id
                        setOnClickListener {
                            pollPredictionUiHelper.submitKickPollVote(choiceId)
                        }
                    }
                    addView(LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.CENTER_VERTICAL
                        addView(TextView(context).apply {
                            text = if (isUniqueWinner) {
                                getString(R.string.channel_points_prediction_outcome_winner_title, choice.title)
                            } else {
                                choice.title
                            }
                            setTypeface(typeface, if (isSelected || isUniqueWinner) Typeface.BOLD else Typeface.NORMAL)
                            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        })
                        addView(TextView(context).apply {
                            text = getString(R.string.channel_points_prediction_percent, percent)
                            setTypeface(typeface, Typeface.BOLD)
                            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelLarge)
                            setTextColor(if (isSelected || isUniqueWinner) accent else onSurface)
                            setPadding(8.dp(), 0, 0, 0)
                        })
                    })
                    addView(TextView(context).apply {
                        text = getString(
                            R.string.channel_points_prediction_votes_short,
                            choice.totalVotes?.let { NumberFormat.getInstance().format(it) } ?: "0"
                        )
                        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
                        setTextColor(onSurfaceVariant)
                        setPadding(0, 2.dp(), 0, 0)
                    })
                    addView(pollPredictionUiHelper.createProgressBarRow(percent, accent, trackColor))
                })
            }

            val countdownBar = pollPredictionUiHelper.createCountdownProgressBar(
                initialProgress = viewModel.pollProgress.value,
                trackColor = trackColor,
            )
            addView(countdownBar)
            onProgressBarCreated?.invoke(countdownBar)
        }
    }

    private fun createChannelPointsPredictionCard(
        prediction: Prediction,
        compact: Boolean = false,
        onStatusBadgeCreated: ((TextView) -> Unit)? = null,
        onProgressBarCreated: ((android.widget.ProgressBar) -> Unit)? = null,
    ): View {
        val context = requireContext()
        val cardSurface = MaterialColors.getColor(context, com.google.android.material.R.attr.colorSurfaceContainer, Color.DKGRAY)
        val rowSurface = MaterialColors.getColor(context, com.google.android.material.R.attr.colorSurfaceContainerHigh, Color.GRAY)
        val onSurface = MaterialColors.getColor(context, com.google.android.material.R.attr.colorOnSurface, Color.WHITE)
        val onSurfaceVariant = MaterialColors.getColor(context, com.google.android.material.R.attr.colorOnSurfaceVariant, Color.LTGRAY)
        val primaryColor = MaterialColors.getColor(context, androidx.appcompat.R.attr.colorPrimary, Color.WHITE)
        val trackColor = ColorUtils.setAlphaComponent(onSurface, 24)
        val titleText = prediction.title?.takeIf { it.isNotBlank() }
            ?: getString(R.string.channel_points_prediction_fallback_title)
        val summaryText = buildChannelPointsPredictionSummaryText(prediction)
        val totalPoints = prediction.outcomes.orEmpty().sumOf { it.totalPoints?.toLong() ?: 0L }
        val resolved = prediction.isResolved()
        val isActive = prediction.isActive()
        val selectedOutcomeId = prediction.userVote?.outcomeId

        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 16.dp().toFloat()
                setColor(cardSurface)
            }
            setPadding(14.dp(), 14.dp(), 14.dp(), 14.dp())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = 14.dp()
            }

            val statusBadgeView = TextView(context).apply {
                text = buildChannelPointsPredictionStatusBadgeText(prediction)
                setTypeface(typeface, Typeface.BOLD)
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelMedium)
                setTextColor(if (isActive) primaryColor else onSurfaceVariant)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 10.dp().toFloat()
                    setColor(if (isActive) ColorUtils.setAlphaComponent(primaryColor, 32) else rowSurface)
                }
                setPadding(8.dp(), 3.dp(), 8.dp(), 3.dp())
            }
            onStatusBadgeCreated?.invoke(statusBadgeView)

            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                addView(statusBadgeView)
                addView(View(context).apply {
                    layoutParams = LinearLayout.LayoutParams(0, 0, 1f)
                })
                addView(TextView(context).apply {
                    text = getString(R.string.channel_points_prediction_pool, formatCompactPoints(totalPoints))
                    setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelMedium)
                    setTextColor(onSurfaceVariant)
                })
            })

            addView(TextView(context).apply {
                text = titleText
                setTypeface(typeface, Typeface.BOLD)
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleMedium)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, 10.dp(), 0, 0)
            })

            summaryText?.let {
                addView(TextView(context).apply {
                    text = it
                    setTypeface(typeface, Typeface.BOLD)
                    setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelLarge)
                    setTextColor(primaryColor)
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = 10.dp().toFloat()
                        setColor(ColorUtils.setAlphaComponent(primaryColor, 26))
                    }
                    setPadding(10.dp(), 6.dp(), 10.dp(), 6.dp())
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = 8.dp()
                    }
                })
            }

            if (isActive && currentChannelLogin() != null) {
                addView(TextView(context).apply {
                    text = getString(R.string.kick_prediction_tap_to_bet)
                    setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
                    setTextColor(onSurfaceVariant)
                    setPadding(0, 8.dp(), 0, 2.dp())
                })
            }

            val outcomes = prediction.outcomes.orEmpty()
            val visibleOutcomes = if (compact && !isActive) {
                outcomes.filter { outcome ->
                    resolved && (outcome.isWinner == true || (prediction.winningOutcomeId != null && prediction.winningOutcomeId == outcome.id))
                }.ifEmpty {
                    outcomes.take(1)
                }
            } else {
                outcomes
            }
            val selectedStrokePx = (1.5f * resources.displayMetrics.density).roundToInt()
            visibleOutcomes.forEachIndexed { index, outcome ->
                val isSelected = selectedOutcomeId != null && outcome.id == selectedOutcomeId
                val isWinner = resolved && (outcome.isWinner == true || (prediction.winningOutcomeId != null && prediction.winningOutcomeId == outcome.id))
                val canTapOutcome = isActive && currentChannelLogin() != null && outcome.id != null
                val outcomeSelectable = canTapOutcome && (selectedOutcomeId == null || selectedOutcomeId == outcome.id)
                val percent = (((outcome.totalPoints ?: 0).toLong() * 100.0) / max(totalPoints, 1)).roundToInt()
                val accent = pollPredictionUiHelper.outcomeAccentColor(index, primaryColor)
                val details = listOfNotNull(
                    getString(R.string.channel_points_prediction_points_short, outcome.totalPoints?.let { NumberFormat.getInstance().format(it) }),
                    getString(R.string.channel_points_prediction_votes_short, outcome.totalUsers?.let { NumberFormat.getInstance().format(it) }),
                    formatPredictionOdds(outcome.returnRate),
                ).joinToString(" · ")

                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = 12.dp().toFloat()
                        when {
                            isWinner -> {
                                setColor(ColorUtils.setAlphaComponent(accent, 38))
                                setStroke(selectedStrokePx, ColorUtils.setAlphaComponent(accent, 190))
                            }
                            isSelected -> {
                                setColor(ColorUtils.setAlphaComponent(accent, 30))
                                setStroke(selectedStrokePx, ColorUtils.setAlphaComponent(accent, 175))
                            }
                            else -> {
                                setColor(rowSurface)
                            }
                        }
                    }
                    setPadding(12.dp(), 10.dp(), 12.dp(), 10.dp())
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = 8.dp()
                    }
                    if (canTapOutcome) {
                        isClickable = true
                        isFocusable = true
                        pollPredictionUiHelper.applySelectableRipple(this)
                        alpha = if (outcomeSelectable) 1f else 0.48f
                        setOnClickListener {
                            pollPredictionUiHelper.showKickPredictionVoteDialog(prediction, outcome)
                        }
                    }
                    addView(LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.CENTER_VERTICAL
                        addView(TextView(context).apply {
                            text = if (isWinner) {
                                getString(R.string.channel_points_prediction_outcome_winner_title, outcome.title)
                            } else {
                                outcome.title
                            }
                            setTypeface(typeface, if (isWinner || isSelected) Typeface.BOLD else Typeface.NORMAL)
                            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        })
                        addView(TextView(context).apply {
                            text = getString(R.string.channel_points_prediction_percent, percent)
                            setTypeface(typeface, Typeface.BOLD)
                            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelLarge)
                            setTextColor(if (isWinner || isSelected) accent else onSurface)
                            setPadding(8.dp(), 0, 0, 0)
                        })
                    })
                    addView(TextView(context).apply {
                        text = details
                        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
                        setTextColor(onSurfaceVariant)
                        setPadding(0, 2.dp(), 0, 0)
                    })
                    addView(pollPredictionUiHelper.createProgressBarRow(percent, accent, trackColor))
                })
            }

            val countdownBar = pollPredictionUiHelper.createCountdownProgressBar(
                initialProgress = viewModel.predictionProgress.value,
                trackColor = trackColor,
            )
            addView(countdownBar)
            onProgressBarCreated?.invoke(countdownBar)
        }
    }

    private fun showChannelPointRewardsDialog() {
        val context = requireContext()
        fun formatBalanceValue(balance: Int?): String =
            balance?.let { NumberFormat.getInstance().format(it) } ?: "?"

        fun getChannelPointsDialogPoll() =
            viewModel.poll.value ?: viewModel.latestPoll.value?.takeIf { it.isActive() }

        val rewards = viewModel.channelPointRewards.value
        val initialPrediction = getChannelPointsDialogPrediction()
        val initialPoll = getChannelPointsDialogPoll()
        val hasActivityPanel = initialPrediction != null || initialPoll != null
        val screenWidth = resources.displayMetrics.widthPixels
        val screenHeight = resources.displayMetrics.heightPixels
        val isWideViewport = screenWidth > screenHeight
        val useCompactPrediction = isWideViewport && hasActivityPanel
        val useWidePanels = useCompactPrediction && screenWidth >= 700.dp()
        val sheetHorizontalPadding = 16.dp()
        val tileGap = 8.dp()
        val landscapeHeightLimit = (screenHeight - 24.dp()).coerceAtLeast(240.dp())
        val landscapeScrollableHeight = (landscapeHeightLimit - 104.dp()).coerceAtLeast(160.dp())
        val dialogWidth = if (isWideViewport) {
            (screenWidth * 0.72f).roundToInt()
                .coerceAtLeast(520.dp())
                .coerceAtMost(screenWidth - 16.dp())
        } else {
            screenWidth
        }
        val tileColumns = 3
        val horizontalChrome = if (isWideViewport) 48.dp() else 0
        val rewardsWidth = if (useWidePanels) {
            ((dialogWidth - horizontalChrome - (sheetHorizontalPadding * 2) - 12.dp()) * 0.48f).roundToInt()
        } else {
            dialogWidth - horizontalChrome - (sheetHorizontalPadding * 2)
        }
        val tileWidth = (rewardsWidth - (tileGap * (tileColumns - 1)))
            .div(tileColumns)
            .coerceAtLeast(if (useWidePanels) 58.dp() else 72.dp())

        val onSurfaceVariant = MaterialColors.getColor(context, com.google.android.material.R.attr.colorOnSurfaceVariant, Color.LTGRAY)
        val primaryColor = MaterialColors.getColor(context, androidx.appcompat.R.attr.colorPrimary, Color.WHITE)
        val pillSurface = MaterialColors.getColor(context, com.google.android.material.R.attr.colorSurfaceContainerHigh, Color.DKGRAY)

        val dialogContent = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(sheetHorizontalPadding, if (isWideViewport) 14.dp() else 10.dp(), sheetHorizontalPadding, 16.dp())
        }

        if (!isWideViewport) {
            dialogContent.addView(View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 2.dp().toFloat()
                    setColor(ColorUtils.setAlphaComponent(onSurfaceVariant, 95))
                }
                layoutParams = LinearLayout.LayoutParams(36.dp(), 4.dp()).apply {
                    gravity = android.view.Gravity.CENTER_HORIZONTAL
                    bottomMargin = 14.dp()
                }
            })
        }

        val balanceValueView = TextView(context).apply {
            text = formatBalanceValue(viewModel.channelPointsBalance.value)
            setTypeface(typeface, Typeface.BOLD)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelLarge)
            setPadding(6.dp(), 0, 0, 0)
        }
        val balancePill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 16.dp().toFloat()
                setColor(pillSurface)
            }
            setPadding(10.dp(), 6.dp(), 12.dp(), 6.dp())
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_channel_points_black_24)
                imageTintList = android.content.res.ColorStateList.valueOf(primaryColor)
                layoutParams = LinearLayout.LayoutParams(16.dp(), 16.dp())
            })
            addView(balanceValueView)
        }

        dialogContent.addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, 14.dp())
            addView(TextView(context).apply {
                text = getString(R.string.channel_points_rewards_title)
                setTypeface(typeface, Typeface.BOLD)
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleLarge)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(balancePill)
        })

        val scrollContent = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        if (currentChatSource().equals(AppConstants.KICK, true) && AuthStateHelper.isKickLoggedIn(context)) {
            scrollContent.addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(14.dp(), 12.dp(), 14.dp(), 12.dp())
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 14.dp().toFloat()
                    setColor(pillSurface)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    bottomMargin = 12.dp()
                }
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    addView(TextView(context).apply {
                        text = getString(R.string.chat_identity_title)
                        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleSmall)
                        setTypeface(typeface, Typeface.BOLD)
                    })
                    addView(TextView(context).apply {
                        text = getString(R.string.chat_identity_subtitle)
                        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodySmall)
                        setTextColor(onSurfaceVariant)
                    })
                })
                addView(TextView(context).apply {
                    text = getString(R.string.chat_identity_edit)
                    setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelLarge)
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(primaryColor)
                    setPadding(12.dp(), 0, 0, 0)
                })
                setOnClickListener {
                    channelPointsDialog?.dismiss()
                    chatIdentityUiHelper.showChatIdentityDialog()
                }
            })
        }
        val content = LinearLayout(context).apply {
            orientation = if (useWidePanels) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val activitySlot = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = if (useWidePanels) {
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.08f)
            } else {
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            }
        }
        var activePollTimerView: TextView? = null
        var activePollProgressBar: android.widget.ProgressBar? = null
        var activePredictionStatusView: TextView? = null
        var activePredictionProgressBar: android.widget.ProgressBar? = null
        var activePredictionForMeta: Prediction? = null
        fun renderActivitySlot() {
            activitySlot.removeAllViews()
            activePollTimerView = null
            activePollProgressBar = null
            activePredictionStatusView = null
            activePredictionProgressBar = null
            activePredictionForMeta = null
            getChannelPointsDialogPoll()?.let { currentPoll ->
                activitySlot.addView(
                    createChannelPointsPollCard(
                        poll = currentPoll,
                        onTimerViewCreated = { timerView -> activePollTimerView = timerView },
                        onProgressBarCreated = { progressBar -> activePollProgressBar = progressBar },
                    )
                )
            }
            getChannelPointsDialogPrediction()?.let { currentPrediction ->
                activePredictionForMeta = currentPrediction
                activitySlot.addView(
                    createChannelPointsPredictionCard(
                        prediction = currentPrediction,
                        compact = useCompactPrediction && !useWidePanels,
                        onStatusBadgeCreated = { statusView -> activePredictionStatusView = statusView },
                        onProgressBarCreated = { progressBar -> activePredictionProgressBar = progressBar },
                    )
                )
            }
            activitySlot.isGone = activitySlot.childCount == 0
        }
        renderActivitySlot()
        content.addView(activitySlot)

        val rewardsContent = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            if (useWidePanels) {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    leftMargin = 12.dp()
                }
            }
        }
        val rewardsContainer = GridLayout(context).apply {
            columnCount = tileColumns
            useDefaultMargins = false
            alignmentMode = GridLayout.ALIGN_BOUNDS
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        rewardsContent.addView(rewardsContainer)
        content.addView(rewardsContent)
        scrollContent.addView(content)

        if (rewards.isEmpty()) {
            rewardsContainer.addView(TextView(context).apply {
                text = getString(R.string.channel_points_rewards_unavailable)
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                setTextColor(onSurfaceVariant)
                layoutParams = GridLayout.LayoutParams().apply {
                    width = GridLayout.LayoutParams.WRAP_CONTENT
                    columnSpec = GridLayout.spec(0, 2)
                }
            })
        }

        val isKickOwnerWithScopes = currentChatSource().equals(AppConstants.KICK, true) &&
            rewardsUiHelper.isKickRewardsOwnerChannel() &&
            rewardsUiHelper.hasAnyKickScope("channel:rewards:read", "channel:rewards:write")

        dialogContent.addView(ScrollView(context).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            layoutParams = if (isWideViewport) {
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, landscapeScrollableHeight)
            } else {
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            }
            addView(scrollContent)
        })

        val dialog: android.app.Dialog = if (isWideViewport) {
            val builder = context.getAlertDialogBuilder().setView(dialogContent)
            if (isKickOwnerWithScopes) {
                builder
                    .setPositiveButton(getString(R.string.kick_manage_rewards)) { _, _ ->
                        rewardsUiHelper.openRewardsManager()
                    }
                    .setNeutralButton(getString(R.string.kick_manage_redemptions)) { _, _ ->
                        rewardsUiHelper.openRedemptionsManager()
                    }
            }
            builder.show().also { shown ->
                shown.window?.setLayout(dialogWidth, landscapeHeightLimit)
            }
        } else {
            com.google.android.material.bottomsheet.BottomSheetDialog(context).apply {
                if (isKickOwnerWithScopes) {
                    scrollContent.addView(LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(0, 12.dp(), 0, 4.dp())
                        addView(com.google.android.material.button.MaterialButton(
                            context,
                            null,
                            com.google.android.material.R.attr.materialButtonTonalStyle,
                        ).apply {
                            text = getString(R.string.kick_manage_rewards)
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                                marginEnd = 6.dp()
                            }
                            setOnClickListener {
                                dismiss()
                                rewardsUiHelper.openRewardsManager()
                            }
                        })
                        addView(com.google.android.material.button.MaterialButton(
                            context,
                            null,
                            com.google.android.material.R.attr.materialButtonTonalStyle,
                        ).apply {
                            text = getString(R.string.kick_manage_redemptions)
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                                marginStart = 6.dp()
                            }
                            setOnClickListener {
                                dismiss()
                                rewardsUiHelper.openRedemptionsManager()
                            }
                        })
                    })
                }
                setContentView(dialogContent)
                behavior.skipCollapsed = true
                behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
                show()
            }
        }

        channelPointsDialog = dialog
        val liveUpdateJob = viewLifecycleOwner.lifecycleScope.launch {
            launch {
                viewModel.channelPointsBalance.collectLatest { balance ->
                    if (isAdded) balanceValueView.text = formatBalanceValue(balance)
                }
            }
            launch {
                var skippedInitial = false
                kotlinx.coroutines.flow.combine(
                    viewModel.prediction,
                    viewModel.latestPrediction,
                    viewModel.poll,
                    viewModel.latestPoll,
                ) { _, _, _, _ -> Unit }.collectLatest {
                    if (!skippedInitial) {
                        skippedInitial = true
                        return@collectLatest
                    }
                    if (isAdded) renderActivitySlot()
                }
            }
            launch {
                viewModel.predictionSecondsLeft.collectLatest {
                    val currentPrediction = activePredictionForMeta
                    if (isAdded && currentPrediction != null) {
                        activePredictionStatusView?.text = buildChannelPointsPredictionStatusBadgeText(currentPrediction)
                    }
                }
            }
            launch {
                viewModel.pollSecondsLeft.collectLatest { seconds ->
                    val timerView = activePollTimerView ?: return@collectLatest
                    if (!isAdded) return@collectLatest
                    val pollActive = getChannelPointsDialogPoll()?.isActive() == true
                    if (pollActive && seconds != null && seconds > 0) {
                        timerView.isVisible = true
                        timerView.text = getString(R.string.remaining_time, DateUtils.formatElapsedTime(seconds.toLong()))
                    } else {
                        timerView.isVisible = false
                    }
                }
            }
            launch {
                viewModel.pollProgress.collectLatest { fraction ->
                    val bar = activePollProgressBar ?: return@collectLatest
                    if (!isAdded) return@collectLatest
                    bar.isVisible = fraction != null
                    if (fraction != null) {
                        bar.progress = (fraction * 1000f).roundToInt().coerceIn(0, 1000)
                    }
                }
            }
            launch {
                viewModel.predictionProgress.collectLatest { fraction ->
                    val bar = activePredictionProgressBar ?: return@collectLatest
                    if (!isAdded) return@collectLatest
                    bar.isVisible = fraction != null
                    if (fraction != null) {
                        bar.progress = (fraction * 1000f).roundToInt().coerceIn(0, 1000)
                    }
                }
            }
        }
        dialog.setOnDismissListener {
            liveUpdateJob.cancel()
            if (channelPointsDialog === dialog) {
                channelPointsDialog = null
            }
        }
        if (rewards.isNotEmpty()) {
            rewards.forEach { reward ->
                rewardsContainer.addView(createViewerRewardTile(reward, tileWidth) {
                    dialog.dismiss()
                    showViewerKickRewardRedeemDialog(reward)
                })
            }
        }
        dialog.window?.decorView?.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (channelPointsDialog === dialog && (resources.displayMetrics.widthPixels > resources.displayMetrics.heightPixels) != isWideViewport) {
                rebuildChannelPointsDialogAfterLayoutChange()
            }
        }
    }

    private fun rebuildChannelPointsDialogAfterLayoutChange() {
        if (channelPointsDialog?.isShowing == true && !rebuildingChannelPointsDialog) {
            rebuildingChannelPointsDialog = true
            channelPointsDialog?.dismiss()
            _binding?.root?.post {
                rebuildingChannelPointsDialog = false
                if (_binding != null && isAdded) {
                    showChannelPointRewardsDialog()
                }
            }
        }
    }


    private fun showViewerKickRewardRedeemDialog(reward: com.xtrakick.app.model.chat.ChannelPointReward) {
        val channelLogin = currentChannelLogin() ?: return
        val rewardId = reward.id ?: return
        val rewardTitle = reward.title ?: reward.prompt ?: rewardId
        if (reward.isUserInputRequired == true) {
            val input = EditText(requireContext()).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                hint = getString(R.string.kick_reward_redeem_input_hint)
                minLines = 3
            }
            requireContext().getAlertDialogBuilder()
                .setTitle(rewardTitle)
                .setView(input)
                .setPositiveButton(getString(R.string.kick_reward_redeem)) { _, _ ->
                    redeemViewerKickReward(channelLogin, rewardId, rewardTitle, input.text?.toString())
                }
                .setNegativeButton(getString(R.string.close)) { _, _ ->
                    showChannelPointRewardsDialog()
                }
                .show()
        } else {
            requireContext().getAlertDialogBuilder()
                .setTitle(rewardTitle)
                .setMessage(getString(R.string.kick_reward_redeem_confirm, rewardTitle))
                .setPositiveButton(getString(R.string.kick_reward_redeem)) { _, _ ->
                    redeemViewerKickReward(channelLogin, rewardId, rewardTitle, null)
                }
                .setNegativeButton(getString(R.string.close)) { _, _ ->
                    showChannelPointRewardsDialog()
                }
                .show()
        }
    }

    private fun redeemViewerKickReward(
        channelLogin: String,
        rewardId: String,
        rewardTitle: String,
        userInput: String?,
    ) {
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                kickRepository.redeemKickWebReward(
                    channelSlug = channelLogin,
                    rewardId = rewardId,
                    userInput = userInput,
                )
            }.onSuccess {
                val ctx = context ?: return@onSuccess
                if (_binding == null) return@onSuccess
                Toast.makeText(ctx, ctx.getString(R.string.kick_reward_redeemed, rewardTitle), Toast.LENGTH_SHORT).show()
                refreshKickRewardState()
            }.onFailure(::showKickApiError)
        }
    }

    private fun updateHeaderBadgeLayout() {
        val binding = _binding ?: return
        val row = binding.chatHeaderBadges
        val applyLayout = {
            val density = resources.displayMetrics.density
            val minWidthPx = (HEADER_BADGE_MIN_WIDTH_DP * density).roundToInt()
            val horizontalMarginPx = (HEADER_BADGE_HORIZONTAL_MARGIN_DP * density).roundToInt()
            val siblingsWidth = listOf(binding.chatDelayText, binding.pinnedGiftRestore)
                .filter { it.visibility == View.VISIBLE }
                .sumOf { view ->
                    val layoutParams = view.layoutParams as? ViewGroup.MarginLayoutParams
                    view.width + (layoutParams?.leftMargin ?: 0) + (layoutParams?.rightMargin ?: 0)
                }
            val availableWidth = (row.width - siblingsWidth - horizontalMarginPx).coerceAtLeast(minWidthPx)
            if (binding.chatModeText.maxWidth != availableWidth) {
                binding.chatModeText.maxWidth = availableWidth
            }
        }
        if (row.width > 0) {
            applyLayout()
        } else {
            row.doOnLayout { applyLayout() }
        }
    }

    private fun renderRoomModeBadge() {
        val binding = _binding ?: return
        binding.chatModeText.text = roomModeBadgeText
        if (roomModeBadgeText == null) {
            binding.chatModeText.removeCallbacks(hideRoomModeBadgeRunnable)
            binding.chatModeText.isSelected = false
            binding.chatModeText.visibility = View.GONE
        }
        updateHeaderBadgeLayout()
        featureDebugLog("roomModeBadge visible=${binding.chatModeText.visibility == View.VISIBLE} text=${roomModeBadgeText ?: "-"}")
    }

    private fun buildRoomStateSignature(roomState: RoomState): String {
        return listOf(
            roomState.followers,
            roomState.slow,
            roomState.subs,
            roomState.emote,
            roomState.unique,
        ).joinToString(separator = "|") { it ?: "null" }
    }

    private fun isFeatureDebugLoggingEnabled(): Boolean {
        val ctx = context ?: return false
        return BuildConfig.DEBUG && ctx.prefs().getBoolean(AppConstants.DEBUG_KICK_CHAT_UI_LOGS, false)
    }

    private fun featureDebugLog(message: String) {
        if (isFeatureDebugLoggingEnabled()) {
            Log.d(FEATURE_LOG_TAG, message)
        }
    }

    private fun flashRoomModeBadge() {
        val b = _binding ?: return
        b.chatModeText.removeCallbacks(hideRoomModeBadgeRunnable)
        val visible = !roomModeBadgeText.isNullOrBlank()
        b.chatModeText.isSelected = visible
        b.chatModeText.visibility = if (visible) View.VISIBLE else View.GONE
        updateHeaderBadgeLayout()
        featureDebugLog("modeBadgeFlash visible=$visible text=${roomModeBadgeText ?: "-"}")
        if (visible) {
            b.chatModeText.postDelayed(hideRoomModeBadgeRunnable, HEADER_BADGE_FLASH_DURATION_MS)
        }
    }

    private fun flashHeaderBadges() {
        if (!roomModeBadgeText.isNullOrBlank()) {
            flashRoomModeBadge()
        }
        flashDelayBadge()
    }

    private fun buildRoomModeBadgeText(
        followers: String?,
        slow: String?,
        subs: String?,
        emote: String?,
        unique: String?,
    ): String? {
        val statuses = mutableListOf<String>()
        if (slow != null && slow != "0") {
            statuses += getString(
                R.string.chat_mode_slow,
                KickApiHelper.getDurationFromSeconds(requireContext(), slow)
            )
        }
        if (followers != null) {
            when (followers) {
                "-1" -> Unit
                "0" -> statuses += getString(R.string.chat_mode_followers_only)
                else -> statuses += getString(
                    R.string.chat_mode_followers_for,
                    KickApiHelper.getDurationFromSeconds(requireContext(), (followers.toInt() * 60).toString())
                )
            }
        }
        if (subs == "1") statuses += getString(R.string.chat_mode_subs_only)
        if (emote == "1") statuses += getString(R.string.chat_mode_emote_only)
        if (unique == "1") statuses += getString(R.string.chat_mode_unique)
        featureDebugLog("roomModes raw followers=$followers slow=$slow subs=$subs emote=$emote unique=$unique parsed=${statuses.joinToString(" | ").ifBlank { "-" }}")
        return statuses.takeIf { it.isNotEmpty() }?.joinToString(" • ")
    }

    private fun currentNetworkLibrary(): String? {
        return requireContext().prefs().getString(AppConstants.NETWORK_LIBRARY, "OkHttp")
    }

    private fun showKickApiError(error: Throwable) {
        if (error is kotlinx.coroutines.CancellationException) throw error
        val ctx = context ?: return
        if (_binding == null) return
        Toast.makeText(ctx, error.message ?: ctx.getString(R.string.connection_error), Toast.LENGTH_LONG).show()
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentChatBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        requireContext().prefs().registerOnSharedPreferenceChangeListener(chatPreferenceChangeListener)
        with(binding) {
            if (!requireContext().prefs().getBoolean(AppConstants.CHAT_DISABLE, false)) {
                val args = requireArguments()
                val channelId = args.getString(KEY_CHANNEL_ID)
                val channelLogin = args.getString(KEY_CHANNEL_LOGIN)
                val isLive = args.getBoolean(KEY_IS_LIVE)
                val accountLogin = requireContext().tokenPrefs().getString(AppConstants.KICK_USER_LOGIN, null)
                val isLoggedIn = AuthStateHelper.isKickLoggedIn(requireContext())
                val chatUrl = args.getString(KEY_CHAT_URL)
                val suppressReplayUnavailable = args.getBoolean(KEY_SUPPRESS_REPLAY_UNAVAILABLE)
                val kickReplayFallback = args.getBoolean(KEY_KICK_REPLAY_FALLBACK)
                if (isLive || (args.getString(KEY_VIDEO_ID) != null && args.getInt(KEY_START_TIME) != -1) || chatUrl != null || kickReplayFallback) {
                    val enableMessaging = isLive && isLoggedIn
                    val liveSettings = createLiveChatRenderSettings()
                    adapter = ChatAdapter(
                        initialMessages = viewModel.chatMessages,
                        localChatEmotes = viewModel.localChatEmotes,
                        thirdPartyEmotes = viewModel.thirdPartyEmotes,
                        globalBadges = viewModel.globalBadges,
                        channelBadges = viewModel.channelBadges,
                        namePaints = viewModel.namePaints,
                        stvBadges = viewModel.stvBadges,
                        personalEmoteSets = viewModel.personalEmoteSets,
                        stvUsers = viewModel.stvUsers,
                        enableTimestamps = liveSettings.enableTimestamps,
                        timestampFormat = liveSettings.timestampFormat,
                        firstMsgVisibility = liveSettings.firstMsgVisibility,
                        firstChatMsg = getString(R.string.chat_first),
                        redeemedChatMsg = getString(R.string.redeemed),
                        redeemedNoMsg = getString(R.string.user_redeemed),
                        rewardChatMsg = getString(R.string.chat_reward),
                        useRandomColors = liveSettings.useRandomColors,
                        useReadableColors = liveSettings.useReadableColors,
                        isLightTheme = requireContext().obtainStyledAttributes(intArrayOf(androidx.appcompat.R.attr.isLightTheme)).use {
                            it.getBoolean(0, false)
                        },
                        nameDisplay = requireContext().prefs().getString(AppConstants.UI_NAME_DISPLAY, "1"),
                        useBoldNames = liveSettings.useBoldNames,
                        showNamePaints = liveSettings.showNamePaints,
                        showStvBadges = liveSettings.showStvBadges,
                        showKickBadges = liveSettings.showKickBadges,
                        showPersonalEmotes = liveSettings.showPersonalEmotes,
                        enableAlternatingLineShadows = liveSettings.enableAlternatingLineShadows,
                        alternatingLineShadowStrength = liveSettings.alternatingLineShadowStrength,
                        showSystemMessageEmotes = liveSettings.showSystemMessageEmotes,
                        chatUrl = chatUrl,
                        getEmoteBytes = viewModel::getEmoteBytes,
                        fragment = this@ChatFragment,
                        backgroundColor = MaterialColors.getColor(requireView(), com.google.android.material.R.attr.colorSurface),
                        dialogBackgroundColor = MaterialColors.getColor(
                            requireView(),
                            if (requireContext().prefs().getBoolean(AppConstants.UI_THEME_MATERIAL3, true)) {
                                com.google.android.material.R.attr.colorSurfaceContainerLow
                            } else {
                                com.google.android.material.R.attr.colorSurface
                            }
                        ),
                        messageTextSize = liveSettings.messageTextSize,
                        emoteSize = liveSettings.emoteSize,
                        badgeSize = liveSettings.badgeSize,
                        emoteQuality = liveSettings.emoteQuality,
                        animateGifs = liveSettings.animateGifs,
                        animatedEmoteFps = liveSettings.animatedEmoteFps,
                        enableOverlayEmotes = liveSettings.enableOverlayEmotes,
                        channelId = channelId,
                        loggedInUser = if (enableMessaging) accountLogin else null,
                        messageClickListener = { channelId, tappedMessage ->
                            // Fragment transactions are async, so a multi-pointer palm burst can
                            // stack dialogs before the first one is findable by tag; the debounce
                            // closes that window. 400L matches the default long-press timeout.
                            val now = SystemClock.elapsedRealtime()
                            if (ChatAdapterUtils.hasUserIdentity(tappedMessage) &&
                                !isChatTouched &&
                                now - lastMessageDialogOpenedAt >= 400L &&
                                this@ChatFragment.childFragmentManager.findFragmentByTag("messageDialog") == null &&
                                this@ChatFragment.childFragmentManager.findFragmentByTag("replyDialog") == null
                            ) {
                                lastMessageDialogOpenedAt = now
                                (requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(editText.windowToken, 0)
                                editText.clearFocus()
                                tappedMessageDialogSeed = tappedMessage
                                val isContentLive = isLive && !isLiveRewound
                                val canMessage = isContentLive && messageView.isVisible && AuthStateHelper.isKickLoggedIn(requireContext())
                                MessageClickedDialog.newInstance(
                                    canMessage,
                                    channelId,
                                    requireArguments().getString(KEY_CHANNEL_LOGIN),
                                    isLive = isContentLive,
                                    seedMessage = tappedMessage,
                                ).show(this@ChatFragment.childFragmentManager, "messageDialog")
                            }
                        },
                        replyClickListener = { tappedMessage, fromDialog ->
                            val now = SystemClock.elapsedRealtime()
                            val allowed = (fromDialog || !isChatTouched) &&
                                now - lastReplyDialogOpenedAt >= 400L &&
                                this@ChatFragment.childFragmentManager.findFragmentByTag("replyDialog") == null
                            if (allowed) {
                                lastReplyDialogOpenedAt = now
                                (requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(editText.windowToken, 0)
                                editText.clearFocus()
                                tappedReplyDialogSeed = tappedMessage
                                val isContentLive = isLive && !isLiveRewound
                                val canMessage = isContentLive && messageView.isVisible && AuthStateHelper.isKickLoggedIn(requireContext())
                                ReplyClickedDialog.newInstance(
                                    messagingEnabled = canMessage,
                                    isLive = isContentLive,
                                    seedMessage = tappedMessage,
                                ).show(this@ChatFragment.childFragmentManager, "replyDialog")
                            }
                        },
                        replyModeClickListener = { tappedMessage ->
                            onReplyClicked(
                                tappedMessage.id,
                                tappedMessage.userLogin,
                                tappedMessage.userName,
                                tappedMessage.message,
                            )
                        },
                        imageClickListener = { url, name, format, isAnimated, source, thirdParty, emoteId ->
                            (requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(editText.windowToken, 0)
                            editText.clearFocus()
                            if (this@ChatFragment.childFragmentManager.findFragmentByTag("imageDialog") == null) {
                                ImageClickedDialog.newInstance(
                                    url = url,
                                    name = name,
                                    format = format,
                                    isAnimated = isAnimated,
                                    source = source,
                                    thirdParty = thirdParty,
                                    emoteId = emoteId,
                                    canInsertEmote = messagingEnabled,
                                ).show(this@ChatFragment.childFragmentManager, "imageDialog")
                            }
                        },
                        messageSpacingDp = liveSettings.messageSpacingDp,
                        dimPendingMessages = liveSettings.dimPendingMessages,
                    )
                    recyclerView.let {
                        it.adapter = adapter
                        it.itemAnimator = null
                        it.layoutManager = SafeLinearLayoutManager(context).apply { stackFromEnd = true }
                        it.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                                super.onScrollStateChanged(recyclerView, newState)
                                isChatTouched = newState != RecyclerView.SCROLL_STATE_IDLE
                                if (isChatTouched) onScrollActivity?.invoke()
                                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                                    programmaticTailScroll = false
                                } else if (newState == RecyclerView.SCROLL_STATE_IDLE && !programmaticTailScroll) {
                                    followChatTail = !recyclerView.canScrollVertically(1)
                                    if (!recyclerView.canScrollVertically(1)) {
                                        setScrollDownButtonVisible(false)
                                    } else if (distanceFromBottom(recyclerView) >= scrollDownButtonThresholdPx) {
                                        setScrollDownButtonVisible(true)
                                    }
                                }
                                if (showChatStatus && chatStatus.isGone) {
                                    chatStatus.visibility = View.VISIBLE
                                    chatStatus.postDelayed({ chatStatus.visibility = View.GONE }, 5000)
                                }
                                if ((!roomModeBadgeText.isNullOrBlank() && chatModeText.isGone) || (delayBadgeActive && chatDelayText.isGone)) {
                                    flashHeaderBadges()
                                }
                            }

                            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                                super.onScrolled(recyclerView, dx, dy)
                                // Follow-chat tail-scrolls are programmatic: they must not
                                // count as user activity or the 60 Hz cap never engages.
                                if (dy != 0 && !programmaticTailScroll) onScrollActivity?.invoke()
                                if (!recyclerView.canScrollVertically(1)) {
                                    setScrollDownButtonVisible(false)
                                } else if (!programmaticTailScroll && dy < 0 &&
                                    distanceFromBottom(recyclerView) >= scrollDownButtonThresholdPx
                                ) {
                                    setScrollDownButtonVisible(true)
                                }
                            }
                        })
                    }
                    isChatTouched = false
                    followChatTail = true
                    programmaticTailScroll = false
                    scrollDownButtonShown = false
                    scrollToBottomQueued = false
                    pendingScrollToBottomPosition = null
                    renderBufferedMessages()
                    pinnedGiftUiHelper.renderPinnedGift()
                    renderChannelPointsButton()
                    giftTrainAdapter = GiftTrainCardsAdapter()
                    binding.giftTrainCards.apply {
                        layoutManager = SafeLinearLayoutManager(requireContext(), LinearLayoutManager.HORIZONTAL, false)
                        adapter = giftTrainAdapter
                    }
                    binding.giftTrainClose.setOnClickListener {
                        viewModel.dismissGiftTrain()
                    }
                    pinnedGiftClose.setOnClickListener {
                        viewModel.dismissPinnedGift()
                    }
                    pinnedGiftExpand.setOnClickListener {
                        viewModel.togglePinnedGiftExpanded()
                    }
                    pinnedGiftRestore.setOnClickListener {
                        viewModel.restorePinnedGift()
                    }
                    btnDown.setOnClickListener {
                        hideAutoComplete()
                        recyclerView.stopScroll()
                        followChatTail = true
                        view.post {
                            if (_binding !== binding) return@post
                            val lastIndex = adapter?.itemCount?.minus(1) ?: -1
                            scrollChatToBottom(lastIndex)
                            setScrollDownButtonVisible(false)
                        }
                    }
                    childFragmentManager.setFragmentResultListener(
                        ImageClickedDialog.REQUEST_INSERT_EMOTE,
                        viewLifecycleOwner,
                    ) { _, bundle ->
                        val emoteName = bundle.getString(ImageClickedDialog.RESULT_EMOTE_NAME)
                            ?.takeIf { it.isNotBlank() }
                            ?: return@setFragmentResultListener
                        if (!messagingEnabled) return@setFragmentResultListener
                        viewModel.rememberSelectedKickEmote(
                            emoteName,
                            bundle.getString(ImageClickedDialog.RESULT_NATIVE_EMOTE_ID),
                        )
                        val current = editText.text
                        if (current.isNotEmpty() && !current.last().isWhitespace()) {
                            current.append(' ')
                        }
                        current.append(emoteName).append(' ')
                        editText.setSelection(editText.length())
                    }
                    editText.setOnFocusChangeListener { _, hasFocus ->
                        if (!hasFocus) {
                            hideAutoComplete()
                        } else {
                            updateAutoComplete(editText.text)
                        }
                    }
                    editText.addTextChangedListener(onTextChanged = { text, _, _, _ ->
                        if (text?.isNotBlank() == true) {
                            send.visibility = View.VISIBLE
                            clear.visibility = View.VISIBLE
                        } else {
                            send.visibility = View.GONE
                            clear.visibility = View.GONE
                        }
                        updateAutoComplete(text)
                    })
                    editText.setTokenizer(spaceTokenizer)
                    inputEmoteRenderer?.detach()
                    inputEmoteRenderer = InputEmoteRenderer(
                        fragment = this@ChatFragment,
                        editText = editText,
                        emoteQuality = requireContext().prefs().getString(AppConstants.CHAT_IMAGE_QUALITY, "4") ?: "4",
                        lookup = { viewModel.getEmoteLookupMap() },
                    ).also { it.attach() }
                    clear.setOnClickListener {
                        val text = editText.text.toString().trimEnd()
                        editText.setText(text.substring(0, max(text.lastIndexOf(' '), 0)))
                        editText.setSelection(editText.length())
                        hideAutoComplete()
                    }
                    clear.setOnLongClickListener {
                        editText.text.clear()
                        hideAutoComplete()
                        true
                    }
                    replyView.visibility = View.GONE
                    bindComposerSendListeners()
                    viewLifecycleOwner.lifecycleScope.launch {
                        viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.failedDraft.collect { draft ->
                                if (draft == null || draft.login != arguments?.getString(KEY_CHANNEL_LOGIN) ||
                                    draft.channelId != arguments?.getString(KEY_CHANNEL_ID)
                                ) return@collect
                                if (!viewModel.failedDraft.compareAndSet(draft, null)) return@collect
                                if (editText.text.isNotEmpty() || replyView.isVisible) {
                                    Snackbar.make(root, R.string.chat_draft_failed, Snackbar.LENGTH_LONG)
                                        .setAction(R.string.copy_message) {
                                            val clipboard = context?.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                                            clipboard?.setPrimaryClip(android.content.ClipData.newPlainText(null, draft.text))
                                        }.show()
                                    return@collect
                                }
                                editText.setText(draft.text)
                                editText.setSelection(editText.length())
                                if (draft.replyId != null) {
                                    replyText.text = draft.replyLabel
                                    replyView.visibility = View.VISIBLE
                                    replyClose.setOnClickListener { dismissActiveReply() }
                                    bindComposerSendListeners(draft.replyId)
                                }
                            }
                        }
                    }
                    emotes.setOnClickListener {
                        if (emoteMenu.isGone) {
                            toggleEmoteMenu(true)
                        } else {
                            toggleEmoteMenu(false)
                        }
                    }
                    if (BuildConfig.DEBUG) {
                        emotes.setOnLongClickListener {
                            viewModel.simulateGiftTrain()
                            true
                        }
                    }
                    btnGuestLoginChat.setOnClickListener {
                        chatLoginLauncher.launch(Intent(requireContext(), LoginActivity::class.java))
                    }

                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.recentEmotes.collectLatest {
                                recentEmotes = it
                                refreshEmotePickerSections()
                                refreshQuickEmotes()
                                inputEmoteRenderer?.refresh()
                            }
                        }
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.userEmotesUpdated.collectLatest {
                                refreshEmotePickerSections()
                                refreshQuickEmotes()
                                inputEmoteRenderer?.refresh()
                            }
                        }
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.thirdPartyEmotesUpdated.collectLatest {
                                refreshEmotePickerSections()
                                refreshQuickEmotes()
                                inputEmoteRenderer?.refresh()
                            }
                        }
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.kickEmoteGroups.collectLatest {
                                refreshEmotePickerSections()
                                refreshQuickEmotes()
                                inputEmoteRenderer?.refresh()
                            }
                        }
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            AuthStateHelper.authStateChanged.collectLatest { loggedIn ->
                                updateMessagingState(loggedIn)
                                if (loggedIn) {
                                    reconnect()
                                }
                            }
                        }
                    }

                    updateMessagingState(isLoggedIn)
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.channelPointsSummary.collectLatest {
                                renderChannelPointsButton()
                            }
                        }
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.kickViewerCount.collectLatest { update ->
                                if (update != null) {
                                    (parentFragment as? PlayerFragment)?.updateViewerCount(update.first, updatedAt = update.second)
                                }
                            }
                        }
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.roomState.collectLatest { roomState ->
                                if (roomState != null) {
                                    val roomStateSignature = buildRoomStateSignature(roomState)
                                    if (roomStateSignature == lastRoomStateSignature) {
                                        return@collectLatest
                                    }
                                    lastRoomStateSignature = roomStateSignature
                                    when (roomState.emote) {
                                        "0" -> textEmote.visibility = View.GONE
                                        "1" -> textEmote.visibility = View.VISIBLE
                                    }
                                    if (roomState.followers != null) {
                                        when (roomState.followers) {
                                            "-1" -> textFollowers.visibility = View.GONE
                                            "0" -> {
                                                textFollowers.text = getString(R.string.room_followers)
                                                textFollowers.visibility = View.VISIBLE
                                            }
                                            else -> {
                                                textFollowers.text = getString(
                                                    R.string.room_followers_min,
                                                    KickApiHelper.getDurationFromSeconds(requireContext(), (roomState.followers.toInt() * 60).toString())
                                                )
                                                textFollowers.visibility = View.VISIBLE
                                            }
                                        }
                                    }
                                    when (roomState.unique) {
                                        "0" -> textUnique.visibility = View.GONE
                                        "1" -> textUnique.visibility = View.VISIBLE
                                    }
                                    if (roomState.slow != null) {
                                        when (roomState.slow) {
                                            "0" -> textSlow.visibility = View.GONE
                                            else -> {
                                                textSlow.text = getString(
                                                    R.string.room_slow,
                                                    KickApiHelper.getDurationFromSeconds(requireContext(), roomState.slow)
                                                )
                                                textSlow.visibility = View.VISIBLE
                                            }
                                        }
                                    }
                                    when (roomState.subs) {
                                        "0" -> textSubs.visibility = View.GONE
                                        "1" -> textSubs.visibility = View.VISIBLE
                                    }
                                    val updatedRoomModeBadgeText = buildRoomModeBadgeText(
                                        followers = roomState.followers,
                                        slow = roomState.slow,
                                        subs = roomState.subs,
                                        emote = roomState.emote,
                                        unique = roomState.unique,
                                    )
                                    val roomModeChanged = roomModeBadgeText != updatedRoomModeBadgeText
                                    roomModeBadgeText = updatedRoomModeBadgeText
                                    if (roomModeChanged) {
                                        renderRoomModeBadge()
                                        if (!roomModeBadgeText.isNullOrBlank()) {
                                            flashRoomModeBadge()
                                        }
                                    }
                                    showChatStatus = false
                                    chatStatus.visibility = View.GONE
                                }
                            }
                        }
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.chatRestriction.collectLatest { restriction ->
                                editText.hint = restriction?.inputHint
                            }
                        }
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.reloadMessages.collectLatest {
                                if (it) {
                                    adapter?.let { adapter ->
                                        adapter.invalidateFormatting()
                                        adapter.notifyItemRangeChanged(0, adapter.itemCount, ChatAdapter.PAYLOAD_REFORMAT)
                                    }
                                    messageDialog?.adapter?.let { adapter ->
                                        adapter.invalidateFormatting()
                                        val size = synchronized(adapter.messages) {
                                            adapter.messages.size
                                        }
                                        adapter.notifyItemRangeChanged(0, size, ChatAdapter.PAYLOAD_REFORMAT)
                                    }
                                    replyDialog?.adapter?.let { adapter ->
                                        adapter.invalidateFormatting()
                                        val size = synchronized(adapter.messages) {
                                            adapter.messages.size
                                        }
                                        adapter.notifyItemRangeChanged(0, size, ChatAdapter.PAYLOAD_REFORMAT)
                                    }
                                    viewModel.reloadMessages.value = false
                                }
                            }
                        }
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.pinnedGift.collectLatest {
                                pinnedGiftUiHelper.renderPinnedGift()
                            }
                        }
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.pinnedGiftDismissed.collectLatest {
                                pinnedGiftUiHelper.renderPinnedGift()
                            }
                        }
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.pinnedGiftExpanded.collectLatest {
                                pinnedGiftUiHelper.renderPinnedGift()
                            }
                        }
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.giftTrain.collectLatest { train ->
                                renderGiftTrain(train)
                            }
                        }
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.hideRaid.collectLatest {
                                if (it) {
                                    dismissRaidBanner()
                                    viewModel.hideRaid.value = false
                                }
                            }
                        }
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.raid.collectLatest { raid ->
                                if (raid != null) {
                                    if (!viewModel.raidClosed) {
                                        if (raid.openStream) {
                                            if (requireContext().prefs().getBoolean(AppConstants.CHAT_RAIDS_AUTO_SWITCH, true) && parentFragment is PlayerFragment) {
                                                openRaidTarget(raid)
                                            }
                                            raidLayout.visibility = View.GONE
                                            viewModel.raidClosed = true
                                        } else {
                                            raidCountdownTimer?.cancel()
                                            raidCountdownTimer = null
                                            raidLayout.visibility = View.VISIBLE
                                            raidLayout.setOnClickListener { viewModel.raidClicked.value = raid }
                                            requireContext().imageLoader.enqueue(
                                                ImageRequest.Builder(requireContext()).apply {
                                                    data(raid.targetLogo)
                                                    if (requireContext().prefs().getBoolean(AppConstants.UI_ROUNDUSERIMAGE, true)) {
                                                        transformations(CircleCropTransformation())
                                                    }
                                                    crossfade(true)
                                                    target(raidImage)
                                                }.build()
                                            )
                                            raidClose.setOnClickListener {
                                                dismissRaidBanner()
                                            }
                                            configureRaidAction(raid)
                                            val countdownSeconds = raid.countdownSeconds
                                            if (countdownSeconds != null && countdownSeconds > 0) {
                                                startRaidCountdown(raid, countdownSeconds)
                                            } else {
                                                setRaidBannerText(raid)
                                            }
                                        }
                                    }
                                    viewModel.raid.value = null
                                }
                            }
                        }
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.raidClicked.collectLatest {
                                if (it != null) {
                                    raidCountdownTimer?.cancel()
                                    raidCountdownTimer = null
                                    openRaidTarget(it)
                                    viewModel.raidClicked.value = null
                                }
                            }
                        }
                    }
                    fun bindCountdownStatus(statusView: android.widget.TextView, seconds: Int?) {
                        if (seconds != null && seconds > 0) {
                            statusView.text = getString(R.string.remaining_time, DateUtils.formatElapsedTime(seconds.toLong()))
                            statusView.visibility = View.VISIBLE
                        } else {
                            statusView.text = ""
                            statusView.visibility = View.GONE
                        }
                    }
                    pollClose.setOnClickListener {
                        pollLayout.visibility = View.GONE
                        pollChoices.removeAllViews()
                        viewModel.dismissPoll()
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.poll.collectLatest { poll ->
                                if (poll == null || viewModel.pollClosed) {
                                    pollLayout.visibility = View.GONE
                                    pollChoices.removeAllViews()
                                    return@collectLatest
                                }
                                when {
                                    poll.isActive() -> {
                                        pollLayout.visibility = View.VISIBLE
                                        pollPredictionUiHelper.styleBannerCard(pollLayout, pollStatus, active = true)
                                        pollTitle.text = poll.title?.takeIf { it.isNotBlank() } ?: getString(R.string.poll_title, "")
                                        pollPredictionUiHelper.populatePollChoiceButtons(pollChoices, poll, clickable = true)
                                        bindCountdownStatus(pollStatus, viewModel.pollSecondsLeft.value)
                                    }
                                    poll.isEnded() -> {
                                        pollLayout.visibility = View.VISIBLE
                                        pollPredictionUiHelper.styleBannerCard(pollLayout, pollStatus, active = false)
                                        pollTitle.text = poll.title?.takeIf { it.isNotBlank() } ?: getString(R.string.poll_title, "")
                                        pollPredictionUiHelper.populatePollChoiceButtons(pollChoices, poll, clickable = false)
                                        pollStatus.text = ""
                                        pollStatus.visibility = View.GONE
                                    }
                                    else -> {
                                        pollLayout.visibility = View.GONE
                                        pollChoices.removeAllViews()
                                        pollStatus.text = ""
                                        viewModel.clearUnsupportedPoll()
                                    }
                                }
                            }
                        }
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.pollSecondsLeft.collectLatest { seconds ->
                                if (viewModel.poll.value?.isActive() == true) {
                                    bindCountdownStatus(pollStatus, seconds)
                                }
                                if (seconds != null && seconds <= 0) {
                                    viewModel.pollSecondsLeft.value = null
                                }
                            }
                        }
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.pollProgress.collectLatest { fraction ->
                                pollProgressBar.isVisible = fraction != null
                                if (fraction != null) {
                                    pollProgressBar.progress = (fraction * 1000f).roundToInt().coerceIn(0, 1000)
                                }
                            }
                        }
                    }
                    predictionClose.setOnClickListener {
                        predictionLayout.visibility = View.GONE
                        predictionOutcomes.removeAllViews()
                        viewModel.dismissPrediction()
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.prediction.collectLatest { prediction ->
                                if (prediction == null || viewModel.predictionClosed) {
                                    predictionLayout.visibility = View.GONE
                                    predictionOutcomes.removeAllViews()
                                    return@collectLatest
                                }
                                when {
                                    prediction.isActive() -> {
                                        predictionLayout.visibility = View.VISIBLE
                                        pollPredictionUiHelper.styleBannerCard(predictionLayout, predictionStatus, active = true)
                                        predictionTitle.text = prediction.title?.takeIf { it.isNotBlank() }
                                            ?: getString(R.string.channel_points_prediction_fallback_title)
                                        pollPredictionUiHelper.populatePredictionOutcomeButtons(predictionOutcomes, prediction, clickable = true)
                                        bindCountdownStatus(predictionStatus, viewModel.predictionSecondsLeft.value)
                                    }
                                    prediction.isLocked() -> {
                                        predictionLayout.visibility = View.VISIBLE
                                        pollPredictionUiHelper.styleBannerCard(predictionLayout, predictionStatus, active = false)
                                        predictionTitle.text = prediction.title?.takeIf { it.isNotBlank() }
                                            ?: getString(R.string.channel_points_prediction_fallback_title)
                                        pollPredictionUiHelper.populatePredictionOutcomeButtons(predictionOutcomes, prediction, clickable = false)
                                        predictionStatus.visibility = View.VISIBLE
                                        predictionStatus.text = getString(R.string.prediction_locked)
                                    }
                                    prediction.isCanceled() || prediction.isResolved() -> {
                                        predictionLayout.visibility = View.VISIBLE
                                        pollPredictionUiHelper.styleBannerCard(predictionLayout, predictionStatus, active = false)
                                        predictionTitle.text = prediction.title?.takeIf { it.isNotBlank() }
                                            ?: getString(R.string.channel_points_prediction_fallback_title)
                                        pollPredictionUiHelper.populatePredictionOutcomeButtons(predictionOutcomes, prediction, clickable = false)
                                        if (prediction.isResolved()) {
                                            val resultText = buildResolvedPredictionResultText(prediction)
                                            if (resultText != null) {
                                                predictionStatus.visibility = View.VISIBLE
                                                predictionStatus.text = resultText
                                            } else {
                                                predictionStatus.text = ""
                                                predictionStatus.visibility = View.GONE
                                            }
                                        } else {
                                            predictionStatus.visibility = View.VISIBLE
                                            predictionStatus.text = getString(R.string.prediction_refunded)
                                        }
                                    }
                                    else -> {
                                        predictionLayout.visibility = View.GONE
                                        predictionOutcomes.removeAllViews()
                                        predictionStatus.text = ""
                                        viewModel.clearUnsupportedPrediction()
                                    }
                                }
                            }
                        }
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.predictionSecondsLeft.collectLatest { seconds ->
                                if (viewModel.prediction.value?.isActive() == true) {
                                    bindCountdownStatus(predictionStatus, seconds)
                                }
                                if (seconds != null && seconds <= 0) {
                                    viewModel.predictionSecondsLeft.value = null
                                }
                            }
                        }
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.predictionProgress.collectLatest { fraction ->
                                predictionProgressBar.isVisible = fraction != null
                                if (fraction != null) {
                                    predictionProgressBar.progress = (fraction * 1000f).roundToInt().coerceIn(0, 1000)
                                }
                            }
                        }
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.newMessage.collect { result ->
                                showScrollingMessage(result.first)
                                scheduleRenderBufferedMessages()
                                messageDialog?.newMessage(result.first)
                                replyDialog?.newMessage(result.first)
                            }
                        }
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.addMessages.collect { result ->
                                renderBufferedMessages()
                                messageDialog?.addMessages(result.first)
                                replyDialog?.addMessages(result.first)
                                viewModel.clearAddMessagesReplay()
                            }
                        }
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.appendMessages.collect { result ->
                                renderBufferedMessages()
                                messageDialog?.appendMessages(result.first)
                                replyDialog?.addMessages(result.first)
                            }
                        }
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.removeMessages.collect {
                                (parentFragment as? PlayerFragment)?.clearScrollingChat()
                                renderBufferedMessages()
                            }
                        }
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.refreshMessages.collect { renderBufferedMessages() }
                        }
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.updateUserMessages.collectLatest { userId ->
                                adapter?.let { adapter ->
                                    adapter.currentList.forEachIndexed { index, message ->
                                        if (message.userId != null && message.userId == userId) {
                                            ChatAdapterUtils.invalidatePreparedMessage(message)
                                            adapter.notifyItemChanged(index, ChatAdapter.PAYLOAD_REFORMAT)
                                        }
                                    }
                                }
                                messageDialog?.updateUserMessages(userId)
                                replyDialog?.updateUserMessages(userId)
                            }
                        }
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.updateMessages.collect { (updatedMessages, confirmedSend) ->
                                confirmedSend?.let(::showScrollingMessage)
                                (parentFragment as? PlayerFragment)?.removeDeletedComments(updatedMessages)
                                updatedMessages.forEach { ChatAdapterUtils.invalidatePreparedMessage(it) }
                                renderBufferedMessages()
                                updatedMessages.forEach { message ->
                                    messageDialog?.updateMessage(message)
                                    replyDialog?.updateMessage(message)
                                }
                            }
                        }
                    }
                    if (chatUrl != null) {
                        viewModel.startReplay(
                            channelId = channelId,
                            channelLogin = channelLogin,
                            chatUrl = chatUrl,
                            getCurrentPosition = (parentFragment as PlayerFragment)::getChatPosition,
                            getCurrentSpeed = (parentFragment as PlayerFragment)::getCurrentSpeed,
                            kickReplayFallback = kickReplayFallback,
                            kickReplayStartTime = args.getString(KEY_KICK_REPLAY_START_TIME),
                            kickReplayUrl = args.getString(KEY_KICK_REPLAY_URL),
                            isClipReplay = args.getBoolean(KEY_IS_CLIP_REPLAY),
                            isPlaybackPlaying = (parentFragment as PlayerFragment)::isChatPlaybackPlaying
                        )
                    }
                } else {
                    if (!suppressReplayUnavailable) {
                        chatReplayUnavailable.visibility = View.VISIBLE
                    }
                }
            }
            val isPlayerContext = parentFragment is PlayerFragment || parentFragment is MultiPovFragment || (view.parent?.parent?.parent?.parent as? View)?.id == R.id.slidingLayout
            if (!isPlayerContext) {
                ViewCompat.setOnApplyWindowInsetsListener(view) { _, windowInsets ->
                    if (activity?.findViewById<LinearLayout>(R.id.navBarContainer)?.isVisible == false) {
                        val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
                        view.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                            bottomMargin = insets.bottom
                        }
                    }
                    WindowInsetsCompat.CONSUMED
                }
            }
        }
    }

    override fun initialize() {
        if (!requireContext().prefs().getBoolean(AppConstants.CHAT_DISABLE, false)) {
            lastRoomStateSignature = null
            val args = requireArguments()
            val channelId = args.getString(KEY_CHANNEL_ID)
            val channelLogin = args.getString(KEY_CHANNEL_LOGIN)
            skipNextResumeRewardsRefresh = !isResumed
            refreshKickRewardState()
            if (args.getBoolean(KEY_IS_LIVE)) {
                viewModel.startLive(requireContext().prefs().getString(AppConstants.NETWORK_LIBRARY, "OkHttp"), channelId, channelLogin, args.getString(KEY_CHANNEL_NAME), args.getString(KEY_STREAM_ID))
            } else {
                val videoId = args.getString(KEY_VIDEO_ID)
                val startTime = args.getInt(KEY_START_TIME)
                if ((videoId != null && startTime != -1) || args.getBoolean(KEY_KICK_REPLAY_FALLBACK)) {
                    viewModel.startReplay(
                        channelId = channelId,
                        channelLogin = channelLogin,
                        videoId = videoId,
                        startTime = startTime,
                        getCurrentPosition = (parentFragment as PlayerFragment)::getChatPosition,
                        getCurrentSpeed = (parentFragment as PlayerFragment)::getCurrentSpeed,
                        kickReplayFallback = args.getBoolean(KEY_KICK_REPLAY_FALLBACK),
                        kickReplayStartTime = args.getString(KEY_KICK_REPLAY_START_TIME),
                        kickReplayUrl = args.getString(KEY_KICK_REPLAY_URL),
                        isClipReplay = args.getBoolean(KEY_IS_CLIP_REPLAY),
                        isPlaybackPlaying = (parentFragment as PlayerFragment)::isChatPlaybackPlaying
                    )
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        lifecycleAnimationsFrozen = false
        applyAnimationFreezeState()
        if (hasPendingBufferedRender) {
            renderBufferedMessages()
        }
    }

    override fun onResume() {
        super.onResume()
        if (requireContext().prefs().getBoolean(AppConstants.CHAT_DISABLE, false)) return
        updateMessagingState()
        view?.post { renderBufferedMessages() }
        val args = requireArguments()
        val channelId = args.getString(KEY_CHANNEL_ID)
        val channelLogin = args.getString(KEY_CHANNEL_LOGIN)
        if (skipNextResumeRewardsRefresh) {
            skipNextResumeRewardsRefresh = false
        } else {
            refreshKickRewardState()
        }
        if (args.getBoolean(KEY_IS_LIVE) && !isLiveRewound) {
            viewModel.resumeLive(channelId, channelLogin)
        } else if (isLiveRewound) {
            val currentPos = (parentFragment as? PlayerFragment)?.getChatPosition() ?: 0L
            startLiveRewind(null, currentPos)
        } else {
            viewModel.resumeReplay(
                channelId = channelId,
                channelLogin = channelLogin,
                chatUrl = args.getString(KEY_CHAT_URL),
                startTime = args.getInt(KEY_START_TIME),
                getCurrentPosition = (parentFragment as PlayerFragment)::getChatPosition,
                getCurrentSpeed = (parentFragment as PlayerFragment)::getCurrentSpeed,
                kickReplayFallback = args.getBoolean(KEY_KICK_REPLAY_FALLBACK),
                kickReplayStartTime = args.getString(KEY_KICK_REPLAY_START_TIME),
                kickReplayUrl = args.getString(KEY_KICK_REPLAY_URL),
                isClipReplay = args.getBoolean(KEY_IS_CLIP_REPLAY),
                isPlaybackPlaying = (parentFragment as PlayerFragment)::isChatPlaybackPlaying
            )
        }
    }

    fun isActive(): Boolean? {
        return viewModel.isActive()
    }

    fun disconnect() {
        viewModel.disconnect()
    }

    fun updateMessagingState(isLoggedIn: Boolean? = null) {
        if (!isAdded || _binding == null) return
        val ctx = context ?: return
        val currentLoggedIn = isLoggedIn ?: AuthStateHelper.isKickLoggedIn(ctx)
        val args = arguments ?: return
        val isLive = args.getBoolean(KEY_IS_LIVE)
        val enableMessaging = isLive && !isLiveRewound && currentLoggedIn
        val isPlayerContext = parentFragment is PlayerFragment || parentFragment is MultiPovFragment || (view?.parent?.parent?.parent?.parent as? View)?.id == R.id.slidingLayout
        val accountLogin = ctx.tokenPrefs().getString(AppConstants.KICK_USER_LOGIN, null)

        with(binding) {
            adapter?.loggedInUser = if (enableMessaging) accountLogin else null

            if (enableMessaging) {
                guestLoginPromptView.visibility = View.GONE
                if (isPlayerContext && !ctx.prefs().getBoolean(AppConstants.KEY_CHAT_BAR_VISIBLE, true)) {
                    messageView.visibility = View.GONE
                    dismissActiveReply()
                } else {
                    messageView.visibility = View.VISIBLE
                }
                if (autoCompleteAdapter == null) {
                    autoCompleteAdapter = AutoCompleteAdapter(ctx) { item ->
                        insertAutoComplete(item)
                    }
                    autoCompleteRecyclerView.apply {
                        layoutManager = SafeLinearLayoutManager(ctx)
                        adapter = autoCompleteAdapter
                        addOnScrollListener(scrollActivityListener())
                    }
                    (autoCompleteContainer.parent as? View)?.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
                        if ((bottom - top) != (oldBottom - oldTop) && autoCompleteContainer.isVisible) {
                            updateAutoComplete(editText.text)
                        }
                    }
                }
                viewModel.loadRecentEmotes()
                setupEmotePicker()
                setupQuickEmotesBar()
                messagingEnabled = true
            } else {
                messageView.visibility = View.GONE
                dismissActiveReply()
                val isChatBarVisible = !isPlayerContext || ctx.prefs().getBoolean(AppConstants.KEY_CHAT_BAR_VISIBLE, true)
                guestLoginPromptView.visibility = if (isLive && !isLiveRewound && !currentLoggedIn && isChatBarVisible) View.VISIBLE else View.GONE
                messagingEnabled = false
            }
        }
        refreshQuickEmotes()
        inputEmoteRenderer?.setEnabled(messagingEnabled && ctx.prefs().getBoolean(AppConstants.CHAT_RENDER_INPUT_EMOTES, true))
        updateInputEmoteFreeze()
    }

    /**
     * Player/PoV hosts toggle the input row's visibility directly (bypassing
     * updateMessagingState), so they call this to re-sync the quick emotes bar
     * and the input span freeze state with the new visibility.
     */
    fun onChatBarVisibilityChanged() {
        refreshQuickEmotes()
        updateInputEmoteFreeze()
    }

    // Input spans decode otherwise-invisible animated emotes while the input row is
    // hidden (e.g. chat bar hidden in player context); freeze them like the bar.
    private fun updateInputEmoteFreeze() {
        val binding = _binding ?: return
        inputEmoteRenderer?.setAnimationsFrozen(
            !binding.messageView.isVisible || adapter?.animationsFrozen == true ||
                !viewLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        )
    }

    fun reconnect() {
        val channelLogin = requireArguments().getString(KEY_CHANNEL_LOGIN)
        if (channelLogin != null) {
            viewModel.autoReconnect = true
            refreshKickRewardState()
            updateMessagingState()
            viewModel.startLiveChat(requireArguments().getString(KEY_CHANNEL_ID), channelLogin)
            if (requireContext().prefs().getBoolean(AppConstants.CHAT_RECENT, true)) {
                viewModel.loadRecentMessages(
                    requireContext().prefs().getString(AppConstants.NETWORK_LIBRARY, "OkHttp"),
                    channelLogin,
                    requireArguments().getString(KEY_CHANNEL_ID)
                )
            }
        }
    }

    fun reloadEmotes() {
        viewModel.reloadEmotes(
            requireArguments().getString(KEY_CHANNEL_ID),
            requireArguments().getString(KEY_CHANNEL_LOGIN)
        )
    }

    fun startLiveRewind(streamStartTime: String?, targetPositionMs: Long) {
        if (!isAdded) return
        isLiveRewound = true
        updateMessagingState()
        val effectiveStart = streamStartTime ?: requireArguments().getString(KEY_STARTED_AT)
        if (!effectiveStart.isNullOrBlank()) {
            requireArguments().putString(KEY_STARTED_AT, effectiveStart)
        }
        val channelId = requireArguments().getString(KEY_CHANNEL_ID)
        val channelLogin = requireArguments().getString(KEY_CHANNEL_LOGIN) ?: return
        val channelName = requireArguments().getString(KEY_CHANNEL_NAME)
        val startTimeMs = effectiveStart?.let { KickApiHelper.parseIso8601DateUTC(it) } ?: 0L
        val getCurrentPosition = (parentFragment as? PlayerFragment)?.let { it::getChatPosition } ?: { targetPositionMs }
        val getCurrentSpeed = (parentFragment as? PlayerFragment)?.let { it::getCurrentSpeed } ?: { 1.0f }
        viewModel.startLiveRewindChat(
            channelId = channelId ?: "",
            channelLogin = channelLogin,
            channelName = channelName,
            replayStartTimeMs = startTimeMs,
            targetPositionMs = targetPositionMs,
            getCurrentPosition = getCurrentPosition,
            getCurrentSpeed = getCurrentSpeed,
            isPlaybackPlaying = { (parentFragment as? PlayerFragment)?.isChatPlaybackPlaying() == true },
        )
    }

    fun returnToLiveChat() {
        if (!isAdded) return
        isLiveRewound = false
        updateMessagingState()
        val channelId = requireArguments().getString(KEY_CHANNEL_ID)
        val channelLogin = requireArguments().getString(KEY_CHANNEL_LOGIN) ?: return
        val channelName = requireArguments().getString(KEY_CHANNEL_NAME)
        val streamId = requireArguments().getString(KEY_STREAM_ID)
        val networkLibrary = requireContext().prefs().getString(AppConstants.NETWORK_LIBRARY, "OkHttp")
        viewModel.returnToLiveChat(
            networkLibrary = networkLibrary,
            channelId = channelId,
            channelLogin = channelLogin,
            channelName = channelName,
            streamId = streamId
        )
        refreshKickRewardState()
    }

    fun startReplayChatLoad(seekPosition: Long? = null, forceNewSession: Boolean = false) {
        viewModel.startReplayChatLoad(seekPosition, forceNewSession)
    }

    fun updateKickReplayStartTime(startTime: String?) {
        arguments?.putString(KEY_KICK_REPLAY_START_TIME, startTime)
        if (isAdded) viewModel.updateKickReplayStartTime(startTime)
    }

    fun updateKickReplayUrl(url: String) {
        val args = arguments ?: return
        if (args.getString(KEY_KICK_REPLAY_URL) == url) return
        args.putString(KEY_KICK_REPLAY_URL, url)
        if (isAdded) viewModel.updateKickReplayUrl(url)
    }

    fun stopReplayChat() {
        viewModel.stopReplayChat()
    }

    /** Invoked on user scroll activity (used by the refresh-rate cap to boost). */
    var onScrollActivity: (() -> Unit)? = null

    private fun scrollActivityListener() = object : RecyclerView.OnScrollListener() {
        override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
            // Refresh per delta, not just per state change: a sustained drag or fling
            // outlasts the boost hold window and would drop back to the cap mid-scroll.
            if (dx != 0 || dy != 0) onScrollActivity?.invoke()
        }

        override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
            if (newState != RecyclerView.SCROLL_STATE_IDLE) onScrollActivity?.invoke()
        }
    }

    fun updatePosition(position: Long) {
        viewModel.updatePosition(position)
    }

    /** Defers rendering and stops animated emote decoding while the chat panel is invisible. */
    fun freezeEmoteAnimations() {
        panelAnimationsFrozen = true
        if (renderBufferedScheduled) {
            _binding?.recyclerView?.removeCallbacks(renderBufferedRunnable)
            renderBufferedScheduled = false
            hasPendingBufferedRender = true
        }
        applyAnimationFreezeState()
    }

    /** Resumes emote animations after [freezeEmoteAnimations]. */
    fun unfreezeEmoteAnimations() {
        panelAnimationsFrozen = false
        applyAnimationFreezeState()
        if (hasPendingBufferedRender && !lifecycleAnimationsFrozen) renderBufferedMessages()
    }

    private fun applyAnimationFreezeState() {
        val frozen = panelAnimationsFrozen || lifecycleAnimationsFrozen
        adapter?.animationsFrozen = frozen
        if (lastAppliedAnimationsFrozen == frozen) return
        lastAppliedAnimationsFrozen = frozen
        if (frozen) {
            inputEmoteRenderer?.setAnimationsFrozen(true)
            _binding?.let { EmoteImageLoader.freezeAll(it.root) }
            ChatAdapterUtils.stopIdleMasterEmotesNow()
        } else {
            val animateEmotes = context?.prefs()?.getBoolean(AppConstants.ANIMATED_EMOTES, true) ?: true
            _binding?.let {
                EmoteImageLoader.unfreezeAll(
                    it.root,
                    animateTextSpans = animateEmotes,
                    animateImageViews = animateEmotes,
                )
            }
            updateInputEmoteFreeze()
        }
    }

    private fun showScrollingMessage(message: ChatMessage) {
        adapter?.let { (parentFragment as? PlayerFragment)?.showScrollingMessage(message, it) }
    }

    internal fun openDanmakuMessage(message: ChatMessage) {
        if (!childFragmentManager.isStateSaved) adapter?.openDanmakuMessage(message)
    }

    fun seekTo(position: Long) {
        (parentFragment as? PlayerFragment)?.clearScrollingChat()
        viewModel.seekTo(position)
    }

    fun updateSpeed(speed: Float) {
        viewModel.updateSpeed(speed)
    }

    fun updateStreamId(id: String?) {
        viewModel.streamId = id
    }

    fun updateLiveLatency(ms: Long) {
        if (!isAdded) return
        viewModel.setLiveLatency(ms)
        val ctx = context ?: return
        val b = _binding ?: return
        val delayMode = ctx.prefs().getString(AppConstants.CHAT_DELAY_MODE, "0")
        val delayMs = when (delayMode) {
            "1" -> ms
            "2" -> ctx.prefs().getInt(AppConstants.CHAT_DELAY_CUSTOM_SECS, 5) * 1000L
            else -> 0L
        }
        if (delayMs > 0L) {
            val formatted = ctx.getString(R.string.chat_delay_indicator, "%.0f".format(delayMs / 1000.0))
            if (b.chatDelayText.text?.toString() != formatted) {
                b.chatDelayText.text = formatted
            }
            delayBadgeActive = true
            if (!delayBadgeFirstShown) {
                featureDebugLog("delayBadge active mode=$delayMode delayMs=$delayMs text=$formatted")
                delayBadgeFirstShown = true
                flashDelayBadge()
            }
        } else {
            val wasActive = delayBadgeActive || b.chatDelayText.visibility != View.GONE
            if (!wasActive) return
            delayBadgeActive = false
            delayBadgeFirstShown = false
            b.chatDelayText.removeCallbacks(hideDelayBadgeRunnable)
            b.chatDelayText.visibility = View.GONE
            updateHeaderBadgeLayout()
            featureDebugLog("delayBadge inactive mode=$delayMode")
        }
    }

    private fun flashDelayBadge() {
        val ctx = context ?: return
        val b = _binding ?: return
        if (!ctx.prefs().getBoolean(AppConstants.CHAT_SHOW_DELAY_INDICATOR, true)) {
            b.chatDelayText.visibility = View.GONE
            updateHeaderBadgeLayout()
            return
        }
        b.chatDelayText.removeCallbacks(hideDelayBadgeRunnable)
        b.chatDelayText.visibility = if (delayBadgeActive) View.VISIBLE else View.GONE
        updateHeaderBadgeLayout()
        featureDebugLog("badgeFlash delayVisible=${delayBadgeActive} modeVisible=${roomModeBadgeText != null} modeText=${roomModeBadgeText ?: "-"}")
        if (delayBadgeActive) {
            b.chatDelayText.postDelayed(hideDelayBadgeRunnable, HEADER_BADGE_FLASH_DURATION_MS)
        }
    }

    fun emoteMenuIsVisible() = _binding?.emoteMenu?.isVisible == true

    fun toggleEmoteMenu(enable: Boolean) {
        if (enable) {
            suppressQuickEmotesReorder = false
            hideAutoComplete()
            binding.emoteMenu.visibility = View.VISIBLE
            val animateEmotes = context?.prefs()?.getBoolean(AppConstants.ANIMATED_EMOTES, true) ?: true
            EmoteImageLoader.unfreezeAll(
                binding.emoteMenu,
                animateTextSpans = animateEmotes,
                animateImageViews = animateEmotes,
            )
        } else {
            EmoteImageLoader.freezeAll(binding.emoteMenu)
            binding.emoteMenu.visibility = View.GONE
        }
        updateQuickEmotesBar()
        toggleBackPressedCallback(enable)
    }

    fun toggleBackPressedCallback(enable: Boolean) {
        val shouldEnable = enable || _binding?.autoCompleteContainer?.isVisible == true
        if (shouldEnable) {
            if (!backPressedCallback.isEnabled) {
                backPressedCallback.isEnabled = true
                requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, backPressedCallback)
            }
        } else {
            backPressedCallback.isEnabled = false
            backPressedCallback.remove()
        }
    }

    fun appendEmote(emote: Emote) {
        suppressQuickEmotesReorder = false
        binding.editText.text.append(emote.name).append(' ')
    }

    private fun setupQuickEmotesBar() {
        val binding = _binding ?: return
        if (quickEmotesAdapter == null) {
            val prefs = requireContext().prefs()
            quickEmotesAdapter = QuickEmotesAdapter(
                fragment = this,
                onEmoteClick = ::onQuickEmoteClick,
                onEmoteLongClick = { anchor, emote -> showEmoteActionsMenu(anchor, emote, fromQuickBar = true) },
                emoteQuality = prefs.getString(AppConstants.CHAT_IMAGE_QUALITY, "4") ?: "4",
                emoteSizeDp = prefs.getInt(AppConstants.CHAT_QUICK_EMOTES_SIZE, QuickEmotesAdapter.DEFAULT_EMOTE_SIZE_DP),
            )
        }
        binding.quickEmotesBar.itemAnimator = null
        if (binding.quickEmotesBar.layoutManager == null) {
            binding.quickEmotesBar.layoutManager = LinearLayoutManager(requireContext(), LinearLayoutManager.HORIZONTAL, false)
            binding.quickEmotesBar.adapter = quickEmotesAdapter
            binding.quickEmotesBar.addOnScrollListener(scrollActivityListener())
        }
    }

    fun refreshQuickEmotes() {
        val prefs = if (isAdded) requireContext().prefs() else null
        val quality = prefs?.getString(AppConstants.CHAT_IMAGE_QUALITY, "4")
        if (quality != null) {
            quickEmotesAdapter?.emoteQuality = quality
            inputEmoteRenderer?.emoteQuality = quality
        }
        if (prefs != null) {
            quickEmotesAdapter?.emoteSizeDp = prefs.getInt(
                AppConstants.CHAT_QUICK_EMOTES_SIZE,
                QuickEmotesAdapter.DEFAULT_EMOTE_SIZE_DP,
            )
        }
        val adapter = quickEmotesAdapter ?: return
        adapter.pinnedEmoteNames = pinnedEmoteNames()
        val resolvedRecents = viewModel.getResolvedRecentEmotes(recentEmotes)
        val listToSubmit = if (suppressQuickEmotesReorder && adapter.currentList.isNotEmpty() && resolvedRecents.isNotEmpty()) {
            // Keep existing visual order while tapping quick emotes, but still refresh
            // resolved emote metadata if catalogs finish loading.
            val byName = resolvedRecents.associateBy { it.name }
            adapter.currentList.map { existing -> byName[existing.name] ?: existing }
        } else {
            resolvedRecents
        }
        val layoutManager = _binding?.quickEmotesBar?.layoutManager as? LinearLayoutManager
        val wasAtStart = !suppressQuickEmotesReorder &&
            (layoutManager == null || layoutManager.findFirstVisibleItemPosition() <= 1)
        // Visibility must be recomputed AFTER the async list diff commits, or the bar
        // stays hidden the first time recents become non-empty (stale currentList).
        adapter.submitList(listToSubmit) {
            updateQuickEmotesBar()
            if (wasAtStart) {
                _binding?.quickEmotesBar?.scrollToPosition(0)
            }
        }
    }

    private fun updateQuickEmotesBar() {
        val binding = _binding ?: return
        val show = isAdded && messagingEnabled &&
            binding.messageView.isVisible &&
            !emoteMenuIsVisible() &&
            requireContext().prefs().getBoolean(AppConstants.CHAT_QUICK_EMOTES, true) &&
            quickEmotesAdapter?.currentList?.isNotEmpty() == true
        if (show) {
            binding.quickEmotesBar.visibility = View.VISIBLE
            EmoteImageLoader.unfreezeAll(binding.quickEmotesBar)
        } else {
            EmoteImageLoader.freezeAll(binding.quickEmotesBar)
            binding.quickEmotesBar.visibility = View.GONE
        }
    }

    private fun onQuickEmoteClick(emote: Emote) {
        suppressQuickEmotesReorder = true
        if (requireContext().prefs().getBoolean(AppConstants.CHAT_QUICK_EMOTES_INSTANT, true)) {
            sendQuickEmote(emote)
        } else {
            binding.editText.text.append(emote.name).append(' ')
        }
    }

    private fun showEmoteActionsMenu(anchor: View, emote: Emote, fromQuickBar: Boolean) {
        if (!isAdded) return
        val emoteName = emote.name?.takeIf { it.isNotBlank() } ?: return
        val entry = recentEmotes.firstOrNull { it.name == emoteName }
        val isPinned = entry?.isPinned == true
        val firstPinnedName = if (isPinned) {
            recentEmotes.asSequence()
                .filter { it.isPinned }
                .minByOrNull { it.pinOrder ?: Int.MAX_VALUE }
                ?.name
        } else {
            null
        }
        val popup = PopupMenu(requireContext(), anchor)
        var nextId = 1
        val moveToFrontId = if (isPinned && emoteName != firstPinnedName) nextId++ else null
        val pinToggleId = nextId++
        val removeId = if (entry != null) nextId++ else null
        val clearId = if (fromQuickBar && recentEmotes.any { !it.isPinned }) nextId++ else null

        if (moveToFrontId != null) {
            popup.menu.add(0, moveToFrontId, 0, R.string.emote_move_to_front)
        }
        popup.menu.add(
            0,
            pinToggleId,
            1,
            if (isPinned) R.string.emote_unpin else R.string.emote_pin_to_start,
        )
        if (removeId != null) {
            popup.menu.add(0, removeId, 2, R.string.emote_remove_from_recent)
        }
        if (clearId != null) {
            popup.menu.add(0, clearId, 3, R.string.emote_recent_clear)
        }
        popup.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                moveToFrontId -> {
                    suppressQuickEmotesReorder = false
                    viewModel.movePinnedEmoteToFront(emoteName)
                    true
                }
                pinToggleId -> {
                    suppressQuickEmotesReorder = false
                    if (isPinned) {
                        viewModel.unpinRecentEmote(emoteName)
                    } else {
                        viewModel.pinRecentEmote(emoteName)
                    }
                    true
                }
                removeId -> {
                    suppressQuickEmotesReorder = false
                    viewModel.removeRecentEmote(emoteName)
                    true
                }
                clearId -> {
                    confirmClearRecentEmotes()
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun confirmClearRecentEmotes() {
        if (!isAdded) return
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.emote_recent_clear_title)
            .setMessage(R.string.emote_recent_clear_message)
            .setPositiveButton(R.string.emote_recent_clear) { _, _ ->
                suppressQuickEmotesReorder = false
                viewModel.clearUnpinnedRecentEmotes()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun sendQuickEmote(emote: Emote) {
        val binding = _binding ?: return
        val name = emote.name?.trim().orEmpty()
        if (name.isEmpty()) return
        val keepKeyboardOpen = requireContext().prefs().getBoolean(AppConstants.CHAT_KEEP_KEYBOARD_OPEN, false)
        with(binding) {
            hideAutoComplete()
            if (!keepKeyboardOpen) {
                (requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(editText.windowToken, 0)
                editText.clearFocus()
            }
            toggleEmoteMenu(false)
            dismissActiveReply()
            viewModel.send(
                message = name,
                replyId = null,
                networkLibrary = requireContext().prefs().getString(AppConstants.NETWORK_LIBRARY, "OkHttp"),
                channelId = requireArguments().getString(KEY_CHANNEL_ID),
                channelLogin = requireArguments().getString(KEY_CHANNEL_LOGIN),
                useApiCommands = requireContext().prefs().getBoolean(AppConstants.DEBUG_API_COMMANDS, true),
            )
            followChatTail = true
            scrollChatToBottom(synchronized(viewModel.chatMessages) { viewModel.chatMessages.lastIndex })
        }
    }

    private fun hideAutoComplete() {
        _binding?.autoCompleteContainer?.visibility = View.GONE
        autoCompleteAdapter?.setItems(emptyList())
        toggleBackPressedCallback(emoteMenuIsVisible())
    }

    fun dismissInputOverlays() {
        hideAutoComplete()
        if (emoteMenuIsVisible()) {
            toggleEmoteMenu(false)
        }
    }

    private fun updateAutoComplete(text: CharSequence?) {
        val binding = _binding ?: return
        if (text.isNullOrEmpty() || !binding.editText.hasFocus()) {
            hideAutoComplete()
            return
        }
        val cursor = binding.editText.selectionEnd.coerceAtLeast(0)
        val start = spaceTokenizer.findTokenStart(text, cursor)
        val token = if (cursor >= start) text.subSequence(start, cursor).toString() else ""
        if (token.isEmpty() || (token[0] != ':' && token[0] != '@' && token[0] != '/')) {
            hideAutoComplete()
            return
        }

        val prefix = token[0]
        val queryBody = if (prefix == ':' && token.endsWith(':') && token.length > 1) {
            token.substring(1, token.length - 1)
        } else {
            token.substring(1)
        }

        val list: List<Any?> = if (prefix == '/') {
            slashCommands
        } else {
            synchronized(viewModel.autoCompleteList) {
                viewModel.autoCompleteList.toList()
            }
        }
        val recentNames = if (prefix == ':') {
            recentEmotes.mapTo(HashSet()) { it.name.lowercase(Locale.ROOT) }
        } else {
            emptySet()
        }
        val matches = AutoCompleteAdapter.rankAndSort(list, prefix, queryBody, recentNames)
        if (matches.isEmpty()) {
            hideAutoComplete()
        } else {
            // Best match sits on the bottom, closest to the input, like the IME suggestion strip
            autoCompleteAdapter?.setItems(matches.asReversed())
            val density = resources.displayMetrics.density
            val rowHeight = (44 * density).toInt()
            val parentHeight = (binding.autoCompleteContainer.parent as? View)?.height ?: 0
            val topSafetyMargin = (8 * density).toInt()
            val maxAvailableHeight = if (parentHeight > 0) {
                (parentHeight - topSafetyMargin).coerceAtLeast(rowHeight)
            } else {
                (180 * density).toInt()
            }
            val defaultMaxHeight = (180 * density).toInt()
            val effectiveMaxHeight = minOf(defaultMaxHeight, maxAvailableHeight)
            val desiredHeight = matches.size * rowHeight + (1 * density).toInt()
            val targetHeight = minOf(desiredHeight, effectiveMaxHeight)

            binding.autoCompleteContainer.updateLayoutParams {
                height = targetHeight
            }
            binding.autoCompleteRecyclerView.scrollToPosition(matches.lastIndex)
            binding.autoCompleteContainer.visibility = View.VISIBLE
            toggleBackPressedCallback(true)
        }
    }

    private fun insertAutoComplete(item: Any) {
        val binding = _binding ?: return
        val text = binding.editText.text ?: return
        val cursor = binding.editText.selectionEnd.coerceAtLeast(0)
        val start = spaceTokenizer.findTokenStart(text, cursor)
        val end = spaceTokenizer.findTokenEnd(text, cursor)

        val replacement = when (item) {
            is Emote -> "${item.name.orEmpty()} "
            is Chatter -> "@${item.name.orEmpty()} "
            is SlashCommand -> "/${item.command} "
            else -> "${item.toString().removePrefix(":")} "
        }

        val safeStart = start.coerceIn(0, text.length)
        val safeEnd = end.coerceIn(safeStart, text.length)
        text.replace(safeStart, safeEnd, replacement)
        binding.editText.setSelection((safeStart + replacement.length).coerceAtMost(text.length))
        hideAutoComplete()
    }

    private fun sendMessage(replyId: String? = null): Boolean {
        val keepKeyboardOpen = requireContext().prefs().getBoolean(AppConstants.CHAT_KEEP_KEYBOARD_OPEN, false)
        suppressQuickEmotesReorder = false
        with(binding) {
            hideAutoComplete()
            if (!keepKeyboardOpen) {
                (requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(editText.windowToken, 0)
                editText.clearFocus()
            }
            toggleEmoteMenu(false)
            val text = editText.text.toString().trim()
            if (text.isEmpty()) return false
            val label = replyText.text.toString().takeIf { replyId != null }
            dismissActiveReply()
            editText.text.clear()
            viewModel.send(
                message = text,
                replyId = replyId,
                networkLibrary = requireContext().prefs().getString(AppConstants.NETWORK_LIBRARY, "OkHttp"),
                channelId = requireArguments().getString(KEY_CHANNEL_ID),
                channelLogin = requireArguments().getString(KEY_CHANNEL_LOGIN),
                useApiCommands = requireContext().prefs().getBoolean(AppConstants.DEBUG_API_COMMANDS, true),
                replyLabel = label,
            )
            val lastIndex = synchronized(viewModel.chatMessages) {
                viewModel.chatMessages.lastIndex
            }
            followChatTail = true
            scrollChatToBottom(lastIndex)
            return true
        }
    }

    override fun onCreateMessageClickedChatAdapter(fallbackSeed: ChatMessage?): MessageClickedChatAdapter? {
        val seed = pinnedMessageDialogSeed ?: tappedMessageDialogSeed ?: fallbackSeed
        pinnedMessageDialogSeed = null
        tappedMessageDialogSeed = null
        return adapter?.createMessageClickedChatAdapter(seed)
    }

    override fun onCreateReplyClickedChatAdapter(fallbackSeed: ChatMessage?): ReplyClickedChatAdapter? {
        val seed = tappedReplyDialogSeed ?: fallbackSeed
        tappedReplyDialogSeed = null
        return adapter?.createReplyClickedChatAdapter(seed, viewModel::visibleThreadMessage)
    }

    override fun onBuildReplyHistoryCursor(timestampMs: Long?, isLive: Boolean): String? {
        if (!requireArguments().getString(KEY_CHAT_URL).isNullOrBlank()) return null
        return viewModel.buildKickReplyHistoryCursor(timestampMs, isLive)
    }

    override suspend fun onLoadReplyThreadHistory(
        selectedMessage: ChatMessage,
        knownThreadIds: Set<String>,
        cursor: String,
        isLive: Boolean,
        stopAtTimestampMs: Long?,
    ): ChatViewModel.ThreadPage {
        if (!requireArguments().getString(KEY_CHAT_URL).isNullOrBlank()) {
            return ChatViewModel.ThreadPage(emptyList(), null)
        }
        return viewModel.loadKickReplyThreadHistory(
            channelId = requireArguments().getString(KEY_CHANNEL_ID),
            channelLogin = requireArguments().getString(KEY_CHANNEL_LOGIN),
            selectedMessage = selectedMessage,
            knownThreadIds = knownThreadIds,
            cursor = cursor,
            isLive = isLive,
            stopAtTimestampMs = stopAtTimestampMs,
        )
    }

    override fun onReplyClicked(replyId: String?, userLogin: String?, userName: String?, message: String?) {
        with(binding) {
            // The "Chat input toggle" (or messaging-off state) hides the input row; replying
            // without a composer is meaningless, so ignore reply requests entirely then.
            if (!messageView.isVisible) return
            if (!replyId.isNullOrBlank()) {
                messageDialog?.dismiss()
                replyView.visibility = View.VISIBLE
                replyText.text = message?.let {
                    val name = if (userName != null && userLogin != null && !userLogin.equals(userName, true)) {
                        when (requireContext().prefs().getString(AppConstants.UI_NAME_DISPLAY, "1")) {
                            "0" -> "${userName}(${userLogin})"
                            "1" -> userName
                            else -> userLogin
                        }
                    } else {
                        userName ?: userLogin
                    }.orEmpty()
                    getString(R.string.replying_to_message, name, message)
                } ?: run {
                    val name = userName ?: userLogin ?: ""
                    getString(R.string.replying_to_message, name, "")
                }
                replyClose.setOnClickListener { dismissActiveReply() }
                bindComposerSendListeners(replyId)
            }
            editText.apply {
                requestFocus()
                WindowCompat.getInsetsController(this@ChatFragment.requireActivity().window, this).show(WindowInsetsCompat.Type.ime())
            }
        }
    }

    private fun bindComposerSendListeners(replyId: String? = null) {
        val binding = _binding ?: return
        binding.send.setOnClickListener { sendMessage(replyId) }
        binding.editText.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_ENTER) {
                sendMessage(replyId)
            } else {
                false
            }
        }
        binding.editText.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendMessage(replyId)
                true
            } else {
                false
            }
        }
    }

    private fun dismissActiveReply() {
        val binding = _binding ?: return
        binding.replyView.visibility = View.GONE
        bindComposerSendListeners()
    }

    override fun onCopyMessageClicked(message: String) {
        if (!binding.messageView.isVisible) return
        messageDialog?.dismiss()
        binding.editText.setText(message)
    }

    override fun onViewProfileClicked(id: String?, login: String?, name: String?, channelLogo: String?) {
        messageDialog?.dismiss()
        findNavController().navigate(
            ChannelPagerFragmentDirections.actionGlobalChannelPagerFragment(
                channelId = id,
                channelLogin = login,
                channelName = name,
                channelLogo = channelLogo
            )
        )
        (parentFragment as? PlayerFragment)?.minimize() ?: (parentFragment as? MultiPovFragment)?.minimize()
    }

    override fun onNetworkRestored() {
        if (isResumed) {
            val args = requireArguments()
            val channelId = args.getString(KEY_CHANNEL_ID)
            val channelLogin = args.getString(KEY_CHANNEL_LOGIN)
            refreshKickRewardState()
            if (args.getBoolean(KEY_IS_LIVE) && !isLiveRewound) {
                viewModel.resumeLive(channelId, channelLogin)
            } else if (isLiveRewound) {
                val currentPos = (parentFragment as? PlayerFragment)?.getChatPosition() ?: 0L
                startLiveRewind(null, currentPos)
            } else {
                viewModel.resumeReplay(
                    channelId = channelId,
                    channelLogin = channelLogin,
                    chatUrl = args.getString(KEY_CHAT_URL),
                    startTime = args.getInt(KEY_START_TIME),
                    getCurrentPosition = (parentFragment as PlayerFragment)::getChatPosition,
                    getCurrentSpeed = (parentFragment as PlayerFragment)::getCurrentSpeed,
                    kickReplayFallback = args.getBoolean(KEY_KICK_REPLAY_FALLBACK),
                    kickReplayStartTime = args.getString(KEY_KICK_REPLAY_START_TIME),
                    kickReplayUrl = args.getString(KEY_KICK_REPLAY_URL),
                    isClipReplay = args.getBoolean(KEY_IS_CLIP_REPLAY),
                    isPlaybackPlaying = (parentFragment as PlayerFragment)::isChatPlaybackPlaying
                )
            }
        }
    }

    override fun onPause() {
        super.onPause()
        skipNextResumeRewardsRefresh = false
    }

    override fun onStop() {
        super.onStop()
        if (renderBufferedScheduled) {
            _binding?.recyclerView?.removeCallbacks(renderBufferedRunnable)
            renderBufferedScheduled = false
            hasPendingBufferedRender = true
        }
        lifecycleAnimationsFrozen = true
        applyAnimationFreezeState()
        // Battery optimization: always disconnect live chat when fragment not visible.
        // onResume will re-establish via resumeLive(). Previously kept socket alive
        // when PLAYER_KEEP_CHAT_OPEN was true, holding radio even with no visible chat.
        viewModel.stopLiveChat()
        viewModel.stopReplayChat()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        rebuildChannelPointsDialogAfterLayoutChange()
        pinnedGiftUiHelper.onConfigurationChanged()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        backPressedCallback.isEnabled = false
        requireContext().prefs().unregisterOnSharedPreferenceChangeListener(chatPreferenceChangeListener)
        raidCountdownTimer?.cancel()
        raidCountdownTimer = null
        giftTrainTimer?.cancel()
        giftTrainTimer = null
        giftTrainAdapter = null
        channelPointsDialog?.dismiss()
        channelPointsDialog = null
        chatIdentityUiHelper.dismiss()
        suppressQuickEmotesReorder = false
        _binding?.emoteSections?.adapter = null
        emoteSectionAdapter = null
        pickerWarmupJob?.cancel()
        pickerWarmupJob = null
        _binding?.recyclerView?.removeCallbacks(renderBufferedRunnable)
        renderBufferedScheduled = false
        hasPendingBufferedRender = false
        lastAppliedAnimationsFrozen = null
        _binding?.recyclerView?.adapter = null
        adapter = null
        ChatAdapterUtils.trimMemory()
        _binding?.autoCompleteRecyclerView?.adapter = null
        autoCompleteAdapter = null
        inputEmoteRenderer?.detach()
        inputEmoteRenderer = null
        quickEmotesAdapter = null
        pinnedGiftUiHelper.resetPinnedGiftUiState()
        _binding = null
    }

    private fun refreshLiveChatRenderSettings() {
        val adapter = adapter ?: return
        val changed = adapter.updateLiveSettings(createLiveChatRenderSettings())
        if (changed) {
            val size = adapter.itemCount
            if (size > 0) {
                adapter.notifyItemRangeChanged(0, size, ChatAdapter.PAYLOAD_REFORMAT)
            }
        }
    }

    private fun createLiveChatRenderSettings(): ChatAdapter.LiveSettings {
        val prefs = requireContext().prefs()
        val sizeModifier = prefs.getInt(AppConstants.CHAT_SIZE_MODIFIER, 100).toFloat() / 100f
        return ChatAdapter.LiveSettings(
            enableTimestamps = prefs.getBoolean(AppConstants.CHAT_TIMESTAMPS, false),
            timestampFormat = prefs.getString(AppConstants.CHAT_TIMESTAMP_FORMAT, "0"),
            firstMsgVisibility = prefs.getString(AppConstants.CHAT_FIRSTMSG_VISIBILITY, "0")?.toIntOrNull() ?: 0,
            useRandomColors = prefs.getBoolean(AppConstants.CHAT_RANDOMCOLOR, true),
            useReadableColors = prefs.getBoolean(AppConstants.CHAT_THEME_ADAPTED_USERNAME_COLOR, true),
            useBoldNames = prefs.getBoolean(AppConstants.CHAT_BOLDNAMES, false),
            showNamePaints = prefs.getBoolean(AppConstants.CHAT_SHOW_PAINTS, true),
            showStvBadges = prefs.getBoolean(AppConstants.CHAT_SHOW_STV_BADGES, true),
            showKickBadges = prefs.getBoolean(AppConstants.CHAT_SHOW_KICK_BADGES, true),
            showPersonalEmotes = prefs.getBoolean(AppConstants.CHAT_SHOW_PERSONAL_EMOTES, true),
            enableAlternatingLineShadows = prefs.getBoolean(AppConstants.CHAT_ALTERNATING_LINE_SHADOW, true),
            alternatingLineShadowStrength = prefs.getInt(
                AppConstants.CHAT_ALTERNATING_LINE_SHADOW_STRENGTH,
                ChatBackgroundUtils.DEFAULT_ALTERNATING_LINE_SHADOW_STRENGTH
            ),
            showSystemMessageEmotes = prefs.getBoolean(AppConstants.CHAT_SYSTEM_MESSAGE_EMOTES, true),
            messageTextSize = (prefs.getString(AppConstants.CHAT_TEXT_SIZE, "14")?.toFloatOrNull() ?: 14f) * sizeModifier,
            emoteSize = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                (prefs.getString(AppConstants.CHAT_EMOTE_SIZE, "29.5")?.toFloatOrNull() ?: 29.5f) * sizeModifier,
                resources.displayMetrics
            ).toInt().coerceAtLeast(1),
            badgeSize = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                (prefs.getString(AppConstants.CHAT_BADGE_SIZE, "18.5")?.toFloatOrNull() ?: 18.5f) * sizeModifier,
                resources.displayMetrics
            ).toInt().coerceAtLeast(1),
            emoteQuality = prefs.getString(AppConstants.CHAT_IMAGE_QUALITY, "4") ?: "4",
            animateGifs = prefs.getBoolean(AppConstants.ANIMATED_EMOTES, true),
            animatedEmoteFps = prefs.getString(AppConstants.CHAT_ANIMATED_EMOTE_FPS, "15")?.toIntOrNull()?.coerceIn(5, 60) ?: 15,
            enableOverlayEmotes = prefs.getBoolean(AppConstants.CHAT_ZEROWIDTH, true),
            messageSpacingDp = prefs.getInt(AppConstants.CHAT_MESSAGE_SPACING, ChatAdapter.DEFAULT_MESSAGE_SPACING_DP).coerceIn(0, 12),
            dimPendingMessages = prefs.getBoolean(AppConstants.CHAT_DIM_PENDING_MESSAGES, false),
        )
    }

    override fun onDestroy() {
        super.onDestroy()
    }

    class SpaceTokenizer : MultiAutoCompleteTextView.Tokenizer {

        override fun findTokenStart(text: CharSequence, cursor: Int): Int {
            var i = cursor

            while (i > 0 && text[i - 1] != ' ') {
                i--
            }
            while (i < cursor && text[i] == ' ') {
                i++
            }

            return i
        }

        override fun findTokenEnd(text: CharSequence, cursor: Int): Int {
            var i = cursor
            val len = text.length

            while (i < len) {
                if (text[i] == ' ') {
                    return i
                } else {
                    i++
                }
            }

            return len
        }

        override fun terminateToken(text: CharSequence): CharSequence {
            return "${if (text.startsWith(':')) text.substring(1) else text} "
        }
    }

    companion object {
        private const val FEATURE_LOG_TAG = "KickChatUi"
        private const val CHAT_RENDER_COALESCE_MS = 80L
        private const val HEADER_BADGE_FLASH_DURATION_MS = 6500L
        private const val HEADER_BADGE_HORIZONTAL_MARGIN_DP = 8
        private const val HEADER_BADGE_MIN_WIDTH_DP = 96
        private const val KEY_IS_LIVE = "isLive"
        private const val KEY_STARTED_AT = "startedAt"
        private const val KEY_CHANNEL_ID = "channel_id"
        private const val KEY_CHANNEL_LOGIN = "channel_login"
        private const val KEY_CHANNEL_NAME = "channel_name"
        private const val KEY_STREAM_ID = "streamId"
        private const val KEY_VIDEO_ID = "videoId"
        private const val KEY_CHAT_URL = "chatUrl"
        private const val KEY_START_TIME = "startTime"
        private const val KEY_SUPPRESS_REPLAY_UNAVAILABLE = "suppressReplayUnavailable"
        private const val KEY_KICK_REPLAY_FALLBACK = "kickReplayFallback"
        private const val KEY_KICK_REPLAY_START_TIME = "kickReplayStartTime"
        private const val KEY_KICK_REPLAY_URL = "kickReplayUrl"
        private const val KEY_IS_CLIP_REPLAY = "isClipReplay"
        private const val KEY_SOURCE = "source"
        private const val KEY_VERIFY_CHANNEL_LIVE = "verifyChannelLive"
        private val LIVE_CHAT_RENDER_SETTING_KEYS = setOf(
            AppConstants.CHAT_TIMESTAMPS,
            AppConstants.CHAT_TIMESTAMP_FORMAT,
            AppConstants.CHAT_FIRSTMSG_VISIBILITY,
            AppConstants.CHAT_RANDOMCOLOR,
            AppConstants.CHAT_THEME_ADAPTED_USERNAME_COLOR,
            AppConstants.CHAT_BOLDNAMES,
            AppConstants.CHAT_SHOW_PAINTS,
            AppConstants.CHAT_SHOW_STV_BADGES,
            AppConstants.CHAT_SHOW_KICK_BADGES,
            AppConstants.CHAT_SHOW_PERSONAL_EMOTES,
            AppConstants.CHAT_ALTERNATING_LINE_SHADOW,
            AppConstants.CHAT_ALTERNATING_LINE_SHADOW_STRENGTH,
            AppConstants.CHAT_SYSTEM_MESSAGE_EMOTES,
            AppConstants.CHAT_IMAGE_QUALITY,
            AppConstants.CHAT_SIZE_MODIFIER,
            AppConstants.CHAT_TEXT_SIZE,
            AppConstants.CHAT_EMOTE_SIZE,
            AppConstants.CHAT_BADGE_SIZE,
            AppConstants.CHAT_MESSAGE_SPACING,
            AppConstants.CHAT_DIM_PENDING_MESSAGES,
            AppConstants.ANIMATED_EMOTES,
            AppConstants.CHAT_ANIMATED_EMOTE_FPS,
            AppConstants.CHAT_ZEROWIDTH,
        )

        fun newInstance(
            channelId: String?,
            channelLogin: String?,
            channelName: String?,
            streamId: String?,
            source: String? = null,
            verifyChannelLive: Boolean = false,
        ): ChatFragment {
            return ChatFragment().apply {
                arguments = Bundle().apply {
                    putBoolean(KEY_IS_LIVE, true)
                    putString(KEY_CHANNEL_ID, channelId)
                    putString(KEY_CHANNEL_LOGIN, channelLogin)
                    putString(KEY_CHANNEL_NAME, channelName)
                    putString(KEY_STREAM_ID, streamId)
                    putString(KEY_SOURCE, source)
                    putBoolean(KEY_VERIFY_CHANNEL_LIVE, verifyChannelLive)
                }
            }
        }

        fun newInstance(
            channelId: String?,
            channelLogin: String?,
            videoId: String?,
            startTime: Int?,
            suppressReplayUnavailable: Boolean = false,
            kickReplayFallback: Boolean = false,
            kickReplayStartTime: String? = null,
            kickReplayUrl: String? = null,
            source: String? = null,
            isClipReplay: Boolean = false,
        ): ChatFragment {
            return ChatFragment().apply {
                arguments = Bundle().apply {
                    putBoolean(KEY_IS_LIVE, false)
                    putString(KEY_CHANNEL_ID, channelId)
                    putString(KEY_CHANNEL_LOGIN, channelLogin)
                    putString(KEY_VIDEO_ID, videoId)
                    putInt(KEY_START_TIME, (startTime ?: -1))
                    putBoolean(KEY_SUPPRESS_REPLAY_UNAVAILABLE, suppressReplayUnavailable)
                    putBoolean(KEY_KICK_REPLAY_FALLBACK, kickReplayFallback)
                    putString(KEY_KICK_REPLAY_START_TIME, kickReplayStartTime)
                    putString(KEY_KICK_REPLAY_URL, kickReplayUrl)
                    putBoolean(KEY_IS_CLIP_REPLAY, isClipReplay)
                    putString(KEY_SOURCE, source)
                }
            }
        }

        fun newLocalInstance(channelId: String?, channelLogin: String?, chatUrl: String?, startTime: Int? = null, source: String? = null): ChatFragment {
            return ChatFragment().apply {
                arguments = Bundle().apply {
                    putString(KEY_CHANNEL_ID, channelId)
                    putString(KEY_CHANNEL_LOGIN, channelLogin)
                    putString(KEY_CHAT_URL, chatUrl)
                    putInt(KEY_START_TIME, startTime ?: -1)
                    putString(KEY_SOURCE, source)
                }
            }
        }
    }
}
