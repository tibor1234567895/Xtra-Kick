package com.xtrakick.app.ui.player

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.view.animation.Animation
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.RotateAnimation
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import com.xtrakick.app.ui.common.safeSetPictureInPictureParams
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.util.Log
import android.util.Rational
import android.util.TypedValue
import android.view.Display
import android.view.FocusFinder
import android.view.GestureDetector
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.RoundedCorner
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewPropertyAnimator
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.annotation.OptIn
import androidx.appcompat.widget.TooltipCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.graphics.Insets
import com.xtrakick.app.util.bundleOf
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.doOnLayout
import androidx.core.view.doOnPreDraw
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.TimeBar
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.RecyclerView
import com.xtrakick.app.R
import com.xtrakick.app.databinding.FragmentPlayerBinding
import com.xtrakick.app.model.chat.ChatMessage
import com.xtrakick.app.model.ui.Clip
import com.xtrakick.app.model.ui.OfflineVideo
import com.xtrakick.app.model.ui.Stream
import com.xtrakick.app.model.ui.Video
import com.xtrakick.app.repository.KickRepository
import com.xtrakick.app.repository.VodPlaybackFailure
import com.xtrakick.app.ui.channel.ChannelPagerFragmentDirections
import com.xtrakick.app.ui.channel.FollowChannelBottomSheet
import com.xtrakick.app.ui.chat.ChatAdapter
import com.xtrakick.app.ui.chat.ChatFragment
import com.xtrakick.app.ui.common.BaseNetworkFragment
import com.xtrakick.app.ui.common.RadioButtonDialogFragment
import com.xtrakick.app.ui.download.DownloadDialog
import com.xtrakick.app.ui.game.GameMediaFragmentDirections
import com.xtrakick.app.ui.game.GamePagerFragmentDirections
import com.xtrakick.app.ui.main.MainActivity
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.AuthStateHelper
import com.xtrakick.app.util.DiagnosticLogger
import com.xtrakick.app.util.KickApiHelper
import com.xtrakick.app.util.KickClipApi
import com.xtrakick.app.util.NotificationPermissionHelper
import com.xtrakick.app.util.getAlertDialogBuilder
import com.xtrakick.app.util.isKeyboardShown
import com.xtrakick.app.util.prefs
import com.xtrakick.app.util.safeGetBoolean
import com.xtrakick.app.util.tokenPrefs
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.color.MaterialColors
import com.google.android.material.timepicker.MaterialTimePicker
import com.google.android.material.timepicker.TimeFormat
import com.xtrakick.app.util.NetworkMonitor
import com.xtrakick.app.util.playerDefaultQuality
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

internal fun shouldArmHoldToSpeed(
    isMaximized: Boolean,
    available: Boolean,
    isVideoZoomed: Boolean,
    zoomGestureActive: Boolean,
    offlineOverlayVisible: Boolean,
    scrubbing: Boolean
): Boolean = isMaximized && available && !isVideoZoomed && !zoomGestureActive &&
    !offlineOverlayVisible && !scrubbing

internal const val CHAT_STATUS_BAR_SWIPE_ZONE_DP = 24f

internal fun shouldCancelChatForStatusBarSwipe(
    downX: Float,
    downY: Float,
    currentX: Float,
    currentY: Float,
    touchSlop: Float,
): Boolean {
    val dy = currentY - downY
    if (dy <= touchSlop) return false
    val dx = abs(currentX - downX)
    return dy > dx
}

internal fun shouldDisarmChatStatusBarSwipe(
    downX: Float,
    downY: Float,
    currentX: Float,
    currentY: Float,
    touchSlop: Float,
): Boolean {
    val dy = currentY - downY
    if (dy < -touchSlop) return true
    val dx = abs(currentX - downX)
    return dx > touchSlop && dx >= dy
}

internal fun formatHoldToSpeedLabel(factor: Float): String {
    val text = if (factor % 1f == 0f) factor.toInt().toString() else factor.toString()
    return "${text}x"
}

@OptIn(UnstableApi::class)
@AndroidEntryPoint
abstract class PlayerFragment : BaseNetworkFragment(), RadioButtonDialogFragment.OnSortOptionChanged {

    @Inject
    lateinit var networkMonitor: NetworkMonitor

    private var _binding: FragmentPlayerBinding? = null
    protected val binding get() = _binding!!
    protected val bindingOrNull get() = _binding
    protected val viewModel: PlayerViewModel by viewModels()
    protected var chatFragment: ChatFragment? = null
    private var refreshRateController: PlaybackRefreshRateController? = null

    /** Attached chat fragment; the cached field can reference a replaced instance. */
    protected fun activeChatFragment(): ChatFragment? {
        chatFragment?.takeIf { it.isAdded }?.let { return it }
        if (!isAdded) return null
        return childFragmentManager.findFragmentById(R.id.chatFragmentContainer) as? ChatFragment
    }

    /**
     * The chat child fragment's transaction may not have executed yet when the player
     * starts (initial live rewind during startup) — retry once it has attached.
     */
    protected fun startChatLiveRewind(effectiveStart: String?, targetPositionMs: Long) {
        val chat = activeChatFragment()
        if (chat != null) {
            chat.startLiveRewind(effectiveStart, targetPositionMs)
        } else {
            view?.post { activeChatFragment()?.startLiveRewind(effectiveStart, targetPositionMs) }
        }
    }

    protected var videoType: String? = null
    private var isPortrait = false
    var isMaximized = true
    private var isChatOpen = true
    private var isKeyboardShown = false
    private var resizeMode = 0
    private var chatWidthLandscape = 0
    /** 0 = fully closed, 1 = fully open. Scrubbed interactively in landscape fullscreen. */
    private var chatOpenProgress = 0f
    private var chatDragActive = false
    private var chatDragCandidate = false
    private var chatDragStartX = 0f
    private var chatDragStartY = 0f
    private var chatDragStartProgress = 0f
    private var chatProgressAnimator: ValueAnimator? = null
    /** Delayed orientation unlock after in-app minimize; cancelled if user maximizes again first. */
    private var unlockOrientationJob: Job? = null

    private var activePointerId = -1
    private var lastX = 0f
    private var lastY = 0f
    private var velocityTracker: VelocityTracker? = null
    private var isTap = false
    private var tapEventTime = 0L
    private var startTranslationX = 0f
    private var startTranslationY = 0f
    private var statusBarSwipe = false
    private var chatStatusBarSwipeCandidate = false
    private var chatStatusBarSwipeCancelled = false
    private var chatStatusBarSwipePointerId = MotionEvent.INVALID_POINTER_ID
    private var chatStatusBarSwipeDownX = 0f
    private var chatStatusBarSwipeDownY = 0f
    private var isAnimating = false
    private var moveAnimation: ViewPropertyAnimator? = null
    protected var useController = true
    protected var controllerAutoHide = true
    private var controllerHideOnTouch = true
    private val controllerHideAction = Runnable {
        if (view != null) {
            hideController()
            if (isTvDevice()) {
                bindingOrNull?.dragView?.requestFocus()
            }
        }
    }
    private var controllerIsAnimating = false
    private var controllerAnimation: ViewPropertyAnimator? = null
    private var controllerTapDetector: GestureDetector? = null
    private var backgroundColor: Int? = null
    private var backgroundVisible = false
    private var wasInPictureInPictureMode = false
    private var pipEnteredAtMs: Long = 0L
    private var isScreenOff = false
    private var screenReceiverRegistered = false
    protected var lastBackgroundPauseAtMs: Long = 0L
    protected var hasLockedScreenSinceLastPip = false
    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    isScreenOff = true
                    hasLockedScreenSinceLastPip = true
                    (activity as? MainActivity)?.hasLockedScreenSinceLastPip = true
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        activity?.let { act ->
                            if (act.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
                                act.safeSetPictureInPictureParams(
                                    PictureInPictureParams.Builder()
                                        .setAspectRatio(Rational(16, 9))
                                        .setAutoEnterEnabled(false)
                                        .setSeamlessResizeEnabled(true)
                                        .build()
                                )
                            }
                        }
                    }
                    // Late SCREEN_OFF can arrive after onStop already paused for
                    // "unlocked PiP" (PIP_CLOSED=false). If locked prefs would keep
                    // playing, resume in background instead of staying silent.
                    if (isAdded && view != null && !isResumed) {
                        val sincePause = SystemClock.uptimeMillis() - lastBackgroundPauseAtMs
                        if (lastBackgroundPauseAtMs > 0L && sincePause in 0..15_000L) {
                            try {
                                if (shouldContinuePlaybackInBackground()) {
                                    lastBackgroundPauseAtMs = 0L
                                    onScreenOffWhileStopped()
                                }
                            } catch (_: Exception) {
                            }
                        }
                    }
                }
                Intent.ACTION_SCREEN_ON -> isScreenOff = false
            }
        }
    }
    private var videoZoom: VideoZoomController? = null
    private var videoZoomFillHintActive = false
    private var videoZoomFillMode = false
    private var videoZoomFillHintAnimation: ViewPropertyAnimator? = null
    private var keyboardGlobalLayoutListener: android.view.ViewTreeObserver.OnGlobalLayoutListener? = null
    private var keyboardGlobalLayoutObserver: android.view.ViewTreeObserver? = null
    private var keyboardLayoutView: View? = null
    private val keyboardLayoutAttachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) {
            keyboardGlobalLayoutListener?.let { listener ->
                removeKeyboardLayoutObserver()
                view.viewTreeObserver.apply {
                    removeOnGlobalLayoutListener(listener)
                    addOnGlobalLayoutListener(listener)
                    keyboardGlobalLayoutObserver = this
                }
            }
        }

        override fun onViewDetachedFromWindow(view: View) {
            removeKeyboardLayoutObserver()
        }
    }
    private var videoZoomIndicatorAnimation: ViewPropertyAnimator? = null
    private var holdToSpeedActive = false
    private var holdToSpeedPreviousSpeed: Float? = null
    private var holdToSpeedDownX = -1f
    private var holdToSpeedDownY = -1f
    private val holdToSpeedEngageAction = Runnable { engageHoldToSpeed() }
    protected var previousNetworkType: NetworkMonitor.NetworkType? = null
    protected var automaticQualityChangeInProgress = false

    protected lateinit var prefs: SharedPreferences

    private val backPressedCallback = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            val hideControlsFirst = isMaximized &&
                bindingOrNull?.playerControls?.root?.isVisible == true &&
                isTvDevice()
            if (hideControlsFirst) {
                hideController()
                bindingOrNull?.dragView?.requestFocus()
                return
            }
            // TVs have no mini-player: back closes the player like YouTube or Netflix,
            // instead of shrinking it over the browse screen.
            if (isMaximized && isTvDevice()) {
                (activity as? MainActivity)?.closePlayer()
                return
            }
            minimize()
        }
    }

    protected var activePlaybackUrl: String? = null

    fun setInitialLiveRewind(url: String, positionMs: Long) {
        requireArguments().putString(KEY_INITIAL_REWIND_URL, url)
        requireArguments().putLong(KEY_INITIAL_REWIND_POSITION, positionMs.coerceAtLeast(0L))
    }

    open fun startStream(url: String?) { clearPipDismissState() }
    open fun startVideo(url: String?, playbackPosition: Long?, multivariantPlaylist: Boolean) { clearPipDismissState() }
    open fun startClip(url: String?) { clearPipDismissState() }
    open fun currentPlaybackUrl(): String? = activePlaybackUrl
    open fun startOfflineVideo(url: String?, position: Long) { clearPipDismissState() }
    open fun getCurrentPosition(): Long? = null
    open fun getCurrentSpeed(): Float? = null
    open fun isPlaybackPlaying(): Boolean = false
    private var chatOnlyPositionMs: Long? = null
    private var chatOnlyStartedAtMs = 0L
    private var chatOnlySpeed = 1f

    protected fun startChatOnlyClock(position: Long = getCurrentPosition() ?: 0L) {
        chatOnlyPositionMs = position.coerceAtLeast(0L)
        chatOnlyStartedAtMs = SystemClock.elapsedRealtime()
        chatOnlySpeed = getCurrentSpeed() ?: 1f
    }

    fun getChatPosition(): Long? {
        val position = chatOnlyPositionMs
        if (viewModel.quality != CHAT_ONLY_QUALITY || position == null) return getCurrentPosition()
        val current = position + ((SystemClock.elapsedRealtime() - chatOnlyStartedAtMs) * chatOnlySpeed).toLong()
        if (videoType == STREAM) return current
        val duration = getDuration()?.takeIf { it > 0L } ?: return current
        return current.coerceAtMost(duration)
    }

    internal fun removeDeletedComments(messages: List<ChatMessage>) {
        bindingOrNull?.scrollingChat?.removeDeleted(messages)
    }

    private fun refreshScrollingChat() {
        val overlay = bindingOrNull?.scrollingChat ?: return
        overlay.isVisible = ScrollingChatSettings.isEnabled(prefs) && !prefs.getBoolean(AppConstants.CHAT_DISABLE, false)
        if (overlay.isVisible) overlay.configure(ScrollingChatSettings.read(prefs)) else overlay.clear()
    }

    internal fun clearScrollingChat() {
        bindingOrNull?.scrollingChat?.clear()
    }

    private fun scrollingChatActive(): Boolean =
        bindingOrNull?.scrollingChat?.isVisible == true && isResumed &&
            activity?.isInPictureInPictureMode == false && canEnterPictureInPicture() &&
            bindingOrNull?.offlineOverlay?.isVisible == false

    internal fun showScrollingMessage(message: ChatMessage, adapter: ChatAdapter) {
        if (isMaximized && scrollingChatActive() && isPlaybackPlaying()) {
            binding.scrollingChat.offer(message, adapter = adapter)
        }
    }

    fun isChatPlaybackPlaying(): Boolean =
        isMaximized &&
            (bindingOrNull?.chatLayout?.isVisible == true || scrollingChatActive()) &&
            ((viewModel.quality == CHAT_ONLY_QUALITY && chatOnlyPositionMs != null) || isPlaybackPlaying())

    protected fun seekChatOnly(position: Long): Boolean {
        if (chatOnlyPositionMs == null || viewModel.quality != CHAT_ONLY_QUALITY) return false
        startChatOnlyClock(position)
        if (isAdded) activeChatFragment()?.seekTo(position)
        return true
    }

    protected fun stopChatOnlyClock(): Long? = getChatPosition().also { chatOnlyPositionMs = null }
    open fun getCurrentVolume(): Float? = null
    open fun playPause() {}

    private var stackableSkipState: StackableSkipState? = null
    private val executePendingSkipAction = Runnable { commitPendingSkip() }

    open fun getDuration(): Long? = null
    open fun executeRawRewind() {}
    open fun executeRawFastForward() {}

    fun isSkipPending(): Boolean = stackableSkipState != null

    private fun handleStackableSkip(isForward: Boolean) {
        val stepSec = (if (isForward) {
            prefs.getString(AppConstants.PLAYER_FORWARD, "10")?.toLongOrNull() ?: 10L
        } else {
            prefs.getString(AppConstants.PLAYER_REWIND, "10")?.toLongOrNull() ?: 10L
        }).coerceAtLeast(1L)
        val stepMs = stepSec * 1000L

        val currentPos = getCurrentPosition() ?: 0L
        val nextState = calculateStackableSkip(
            currentState = stackableSkipState,
            currentPlaybackPositionMs = currentPos,
            isForward = isForward,
            stepMs = stepMs
        )

        stackableSkipState = nextState
        val b = _binding ?: return

        b.playerControls.root.removeCallbacks(executePendingSkipAction)

        val defaultRewind = prefs.getString(AppConstants.PLAYER_REWIND, "10")?.toLongOrNull() ?: 10L
        val defaultForward = prefs.getString(AppConstants.PLAYER_FORWARD, "10")?.toLongOrNull() ?: 10L

        if (nextState == null) {
            resetSkipButtonLabels()
            updateProgress()
            rescheduleHideController()
            return
        }

        val targetPosition = nextState.targetPositionClamped(getDuration())
        b.playerControls.position.text = DateUtils.formatElapsedTime(targetPosition / 1000)
        b.playerControls.progressBar.setPosition(targetPosition)

        b.playerControls.rewind.text = formatSkipButtonLabel(
            accumulatedDeltaMs = nextState.accumulatedDeltaMs,
            defaultSeconds = defaultRewind,
            isForwardButton = false
        )
        b.playerControls.fastForward.text = formatSkipButtonLabel(
            accumulatedDeltaMs = nextState.accumulatedDeltaMs,
            defaultSeconds = defaultForward,
            isForwardButton = true
        )

        val badgeText = formatSkipBadgeLabel(nextState.accumulatedDeltaMs)
        if (nextState.accumulatedDeltaMs > 0L) {
            b.playerControls.fastForwardBadge.text = badgeText
            b.playerControls.fastForwardBadge.visibility = View.VISIBLE
            b.playerControls.rewindBadge.visibility = View.GONE
        } else {
            b.playerControls.rewindBadge.text = badgeText
            b.playerControls.rewindBadge.visibility = View.VISIBLE
            b.playerControls.fastForwardBadge.visibility = View.GONE
        }

        b.playerControls.root.removeCallbacks(controllerHideAction)
        b.playerControls.root.postDelayed(executePendingSkipAction, SKIP_STACK_DEBOUNCE_MS)
    }

    protected fun commitPendingSkip() {
        val b = _binding ?: return
        b.playerControls.root.removeCallbacks(executePendingSkipAction)
        val state = stackableSkipState
        stackableSkipState = null
        resetSkipButtonLabels()
        if (state != null) {
            seek(state.targetPositionClamped(getDuration()))
        }
        rescheduleHideController()
    }

    protected fun cancelPendingSkip() {
        val b = _binding ?: return
        b.playerControls.root.removeCallbacks(executePendingSkipAction)
        val wasPending = stackableSkipState != null
        stackableSkipState = null
        resetSkipButtonLabels()
        if (wasPending) {
            updateProgress()
        }
    }

    private fun resetSkipButtonLabels() {
        val b = _binding ?: return
        val defaultRewind = prefs.getString(AppConstants.PLAYER_REWIND, "10")?.toLongOrNull() ?: 10L
        val defaultForward = prefs.getString(AppConstants.PLAYER_FORWARD, "10")?.toLongOrNull() ?: 10L
        b.playerControls.rewind.text = "%d".format(defaultRewind)
        b.playerControls.fastForward.text = "%d".format(defaultForward)
        b.playerControls.rewindBadge.visibility = View.GONE
        b.playerControls.fastForwardBadge.visibility = View.GONE
    }

    open fun rewind() {
        if (videoType == STREAM && !viewModel.isLiveRewound) {
            executeRawRewind()
        } else {
            handleStackableSkip(isForward = false)
        }
    }

    open fun fastForward() {
        if (videoType == STREAM && !viewModel.isLiveRewound) {
            executeRawFastForward()
        } else {
            handleStackableSkip(isForward = true)
        }
    }

    open fun seek(position: Long) {}
    open fun seekToLivePosition() {}
    open fun switchLiveToVod(vodUrl: String, targetPositionMs: Long, startedAtStr: String? = null) {}
    open fun returnLiveEdge() {}
    open fun setPlaybackSpeed(speed: Float) {
        if (chatOnlyPositionMs != null && viewModel.quality == CHAT_ONLY_QUALITY) {
            val position = getChatPosition() ?: 0L
            startChatOnlyClock(position)
            chatOnlySpeed = speed
        }
    }
    open fun updateChannelLogo(logo: String?) {}

    open fun updateStreamMetadata(streamId: String?, startedAt: String?) {}

    open fun getLiveBehindOffsetMs(): Long = 0L

    protected fun prepareReturnToLive(): String? {
        viewModel.isLiveRewound = false
        val latest = viewModel.stream.value
        if (latest != null &&
            isDifferentFromCurrentBroadcast(latest.id, latest.startedAt) &&
            !isOlderStreamMetadata(latest.startedAt)
        ) {
            return null
        }
        return viewModel.liveStreamUrl ?: requireArguments().getString(KEY_RESOLVED_STREAM_URL)
    }

    private fun isOlderStreamMetadata(startedAt: String?): Boolean {
        val incomingStart = startedAt?.let(KickApiHelper::parseIso8601DateUTC) ?: return false
        val currentStart = requireArguments().getString(KEY_STARTED_AT)?.let(KickApiHelper::parseIso8601DateUTC)
        return currentStart != null && incomingStart < currentStart
    }

    private fun isDifferentFromCurrentBroadcast(streamId: String?, startedAt: String?): Boolean =
        isDifferentLivestream(
            requireArguments().getString(KEY_STREAM_ID),
            requireArguments().getString(KEY_STARTED_AT)?.let(KickApiHelper::parseIso8601DateUTC),
            streamId,
            startedAt?.let(KickApiHelper::parseIso8601DateUTC),
        )

    private fun applyLiveStreamMetadata(stream: Stream) {
        val args = requireArguments()
        val previousId = args.getString(KEY_STREAM_ID)
        val incomingId = stream.id?.takeIf { it.isNotBlank() }
        if (isDifferentFromCurrentBroadcast(incomingId, stream.startedAt) || isOlderStreamMetadata(stream.startedAt)) return

        incomingId?.let { chatFragment?.updateStreamId(it) }
        val streamId = incomingId ?: previousId
        val previousStart = args.getString(KEY_STARTED_AT)
        val startedAt = stream.startedAt?.takeIf { it.isNotBlank() } ?: previousStart
        if (streamId == previousId && startedAt == previousStart) return
        args.putString(KEY_STREAM_ID, streamId)
        args.putString(KEY_STARTED_AT, startedAt)
        updateStreamMetadata(streamId, startedAt)
    }

    private fun startResolvedLiveSource(source: KickRepository.LivePlaybackSource) {
        val args = requireArguments()
        val previousId = args.getString(KEY_STREAM_ID)
        val previousStart = args.getString(KEY_STARTED_AT)
        val isSameBroadcast = hasMatchingLivestreamIdentity(
            previousId,
            previousStart?.let(KickApiHelper::parseIso8601DateUTC),
            source.livestreamId,
            source.startedAt?.let(KickApiHelper::parseIso8601DateUTC),
        )
        // An id-less source (livestream lookup failed, channel fallback) cannot prove a
        // different broadcast: keep the previously known identity instead of destroying it.
        val sourceHasIdentity = source.livestreamId != null || source.startedAt != null
        val streamId = source.livestreamId ?: previousId.takeIf { isSameBroadcast || !sourceHasIdentity }
        args.putString(KEY_STREAM_ID, streamId)
        args.putString(KEY_STARTED_AT, source.startedAt ?: previousStart.takeIf { isSameBroadcast || !sourceHasIdentity })
        args.putString(KEY_RESOLVED_STREAM_URL, source.url)
        args.putString(KEY_VOD_ID, source.vodId ?: args.getString(KEY_VOD_ID).takeIf { isSameBroadcast || !sourceHasIdentity })
        streamId?.let { chatFragment?.updateStreamId(it) }
        startStream(source.url)
    }

    /** Hold-for-2x is only meaningful where speed does not fight the live edge. */
    open fun isHoldToSpeedAvailable(): Boolean =
        videoType == VIDEO || videoType == CLIP || videoType == OFFLINE_VIDEO || viewModel.isLiveRewound

    private fun engageHoldToSpeed() {
        holdToSpeedDownX = -1f
        if (!canEngageHoldToSpeed()) {
            return
        }
        val factor = holdToSpeedFactor()
        val current = getCurrentSpeed() ?: 1f
        if (factor <= current + 0.01f) {
            return
        }
        holdToSpeedPreviousSpeed = current
        holdToSpeedActive = true
        isTap = false
        chatDragActive = false
        chatDragCandidate = false
        if (_binding != null) {
            binding.slidingLayout.translationY = 0f
            binding.slidingLayout.translationX = 0f
            if (binding.playerControls.root.isVisible) {
                hideController()
            }
        }
        setPlaybackSpeed(factor)
        binding.dragView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        showHoldToSpeedIndicator(formatHoldToSpeedLabel(factor))
    }

    private fun canEngageHoldToSpeed(): Boolean {
        if (holdToSpeedActive || !isAdded || _binding == null) return false
        return shouldArmHoldToSpeed(isMaximized, isHoldToSpeedAvailable(), isVideoZoomed(), videoZoom?.gestureActive == true, binding.offlineOverlay.isVisible, binding.playerControls.progressBar.isPressed)
    }

    private fun disengageHoldToSpeed() {
        _binding?.dragView?.removeCallbacks(holdToSpeedEngageAction)
        holdToSpeedDownX = -1f
        if (!holdToSpeedActive) {
            return
        }
        holdToSpeedActive = false
        setPlaybackSpeed(holdToSpeedPreviousSpeed ?: 1f)
        holdToSpeedPreviousSpeed = null
        _binding?.dragView?.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        hideHoldToSpeedIndicator()
    }

    private fun holdToSpeedFactor(): Float =
        prefs.getString(AppConstants.PLAYER_HOLD_TO_SPEED, "2.0")?.toFloatOrNull()
            ?.takeIf { it > 0f }?.coerceIn(1.25f, 4f) ?: 2f

    private fun showHoldToSpeedIndicator(label: String) {
        val indicator = _binding?.speedIndicator ?: return
        indicator.text = label
        indicator.contentDescription = label
        indicator.visibility = View.VISIBLE
        indicator.animate().setListener(null)
        indicator.animate().cancel()
        indicator.alpha = 1f
    }

    private fun hideHoldToSpeedIndicator() {
        _binding?.speedIndicator?.apply {
            animate().setListener(null)
            animate().cancel()
            animate().alpha(0f).setDuration(120L).setListener(
                object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        visibility = View.GONE
                    }
                }
            )
        }
    }
    protected var lastPipPlaying: Boolean = true
    private var preMuteVolume: Float? = null
    protected var isVolumeReduced: Boolean = false

    private fun getPipReducedVolume(): Float =
        prefs.getInt(AppConstants.PIP_REDUCED_VOLUME_LEVEL, 0).coerceIn(0, 50) / 100f

    private fun isVolumeDuckedOrMuted(currentVol: Float): Boolean =
        isVolumeReduced || currentVol <= 0f

    open fun toggleMute() {
        val currentVol = getCurrentVolume() ?: (prefs.getInt(AppConstants.PLAYER_VOLUME, 100) / 100f)
        val targetVol = getPipReducedVolume().let { duck ->
            if (duck > 0f && currentVol <= duck) 0f else duck
        }

        if (isVolumeDuckedOrMuted(currentVol)) {
            isVolumeReduced = false
            val savedVol = prefs.getInt(AppConstants.PLAYER_VOLUME, 100).toFloat() / 100f
            val restore = preMuteVolume?.takeIf { it > 0f }
                ?: prefs.getFloat(AppConstants.PLAYER_PRE_MUTE_VOLUME, -1f).takeIf { it > 0f }
                ?: savedVol.takeIf { it > 0f }
                ?: 1f
            preMuteVolume = null
            changeVolume(restore)
        } else {
            isVolumeReduced = true
            preMuteVolume = currentVol
            prefs.edit { putFloat(AppConstants.PLAYER_PRE_MUTE_VOLUME, currentVol) }
            changeVolume(targetVol)
        }
    }

    open fun changeVolume(volume: Float, fromUser: Boolean = false, persistPref: Boolean = true) {
        if (fromUser) {
            preMuteVolume = null
            isVolumeReduced = false
        }
        if (persistPref && !isVolumeReduced && volume > 0f) {
            prefs.edit { putFloat(AppConstants.PLAYER_PRE_MUTE_VOLUME, volume) }
        }
        updateVolumeButtonVisual(volume)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && activity?.isInPictureInPictureMode == true) {
            // IVS applies volume asynchronously on the service executor; reading it
            // back here can return the old value, so pass the intended volume through.
            setPipActions(isPlaybackPlaying(), volume)
        }
    }

    fun updateVolumeButtonVisual(volumeFraction: Float? = getCurrentVolume()) {
        if (_binding == null) return
        val vol = volumeFraction ?: (prefs.getInt(AppConstants.PLAYER_VOLUME, 100) / 100f)
        binding.playerControls.volume.setImageResource(PlayerVolumeDialog.getVolumeIconRes(vol))
    }
    open fun updateProgress() {}
    open fun toggleAudioCompressor() {}
    open fun setSubtitlesButton() {}
    open fun toggleSubtitles(enabled: Boolean) {}
    open fun showSubtitleSelection() {}
    open fun showPlaylistTags(mediaPlaylist: Boolean) {}
    open fun changeQuality(selectedQuality: String?) {}
    open fun startAudioOnly() {
        clearPipDismissState()
    }
    open fun downloadVideo() {}
    open fun close() {
        clearVideoReturn()
        isVolumeReduced = false
        preMuteVolume = null
    }

    open fun getVideoStats(): com.xtrakick.app.model.ui.VideoStatsInfo? = null

    private var videoStatsActiveInSession = false

    fun isVideoStatsVisible(): Boolean = videoStatsActiveInSession

    private val updateVideoStatsAction = object : Runnable {
        override fun run() {
            val binding = _binding ?: return
            if (!binding.videoStatsOverlay.isVisible) return
            val stats = getVideoStats()
            binding.videoStatsOverlay.updateStats(stats)
            binding.videoStatsOverlay.removeCallbacks(this)
            binding.videoStatsOverlay.postDelayed(this, 1000L)
        }
    }

    fun showVideoStatsOverlay(show: Boolean) {
        videoStatsActiveInSession = show
        val binding = _binding ?: return
        val shouldDisplay = show && isMaximized && !requireActivity().isInPictureInPictureMode
        binding.videoStatsOverlay.isVisible = shouldDisplay
        binding.videoStatsOverlay.removeCallbacks(updateVideoStatsAction)
        if (shouldDisplay) {
            binding.videoStatsOverlay.updateStats(getVideoStats())
            binding.videoStatsOverlay.postDelayed(updateVideoStatsAction, 1000L)
        }
    }

    fun toggleVideoStats() {
        showVideoStatsOverlay(!videoStatsActiveInSession)
    }

    internal fun restoreVolumeReductionState(savedInstanceState: Bundle?) {
        savedInstanceState?.let {
            isVolumeReduced = it.getBoolean(KEY_IS_VOLUME_REDUCED, false)
            if (it.containsKey(KEY_PRE_MUTE_VOLUME)) {
                preMuteVolume = it.getFloat(KEY_PRE_MUTE_VOLUME)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        videoType = requireArguments().getString(KEY_TYPE)
        if (videoType == OFFLINE_VIDEO) {
            enableNetworkCheck = false
        }
        super.onCreate(savedInstanceState)
        restoreVolumeReductionState(savedInstanceState)
        val activity = requireActivity()
        prefs = activity.prefs()
        isPortrait = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        activity.onBackPressedDispatcher.addCallback(this, backPressedCallback)
        WindowCompat.getInsetsController(
            requireActivity().window,
            requireActivity().window.decorView
        ).systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentPlayerBinding.inflate(inflater, container, false)
        if (!screenReceiverRegistered) {
            screenReceiverRegistered = try {
                ContextCompat.registerReceiver(
                    requireContext(),
                    screenStateReceiver,
                    IntentFilter().apply {
                        addAction(Intent.ACTION_SCREEN_OFF)
                        addAction(Intent.ACTION_SCREEN_ON)
                    },
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
                true
            } catch (_: Exception) {
                false
            }
        }
        return binding.root
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        eagerLoadStream()
        with(binding) {
            val ignoreCutouts = prefs.getBoolean(AppConstants.UI_DRAW_BEHIND_CUTOUTS, false)
            val cornerPadding = prefs.getBoolean(AppConstants.PLAYER_ROUNDED_CORNER_PADDING, false)
            ViewCompat.setOnApplyWindowInsetsListener(view) { _, windowInsets ->
                val insets = if (!isPortrait && ignoreCutouts) {
                    windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
                } else {
                    windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime() or WindowInsetsCompat.Type.displayCutout())
                }
                if (isPortrait) {
                    slidingLayout.updatePadding(left = 0, top = insets.top, right = 0)
                } else {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cornerPadding) {
                        val rootWindowInsets = view.rootView?.rootWindowInsets
                        val topLeft = rootWindowInsets?.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)
                        val topRight = rootWindowInsets?.getRoundedCorner(RoundedCorner.POSITION_TOP_RIGHT)
                        val bottomLeft = rootWindowInsets?.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_LEFT)
                        val bottomRight = rootWindowInsets?.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_RIGHT)
                        val leftRadius = max(topLeft?.radius ?: 0, bottomLeft?.radius ?: 0)
                        val rightRadius = max(topRight?.radius ?: 0, bottomRight?.radius ?: 0)
                        if (ignoreCutouts) {
                            slidingLayout.updatePadding(left = leftRadius, top = 0, right = rightRadius)
                        } else {
                            val cutoutInsets = windowInsets.getInsets(WindowInsetsCompat.Type.displayCutout())
                            slidingLayout.updatePadding(left = max(cutoutInsets.left, leftRadius), top = 0, right = max(cutoutInsets.right, rightRadius))
                        }
                    } else {
                        if (ignoreCutouts) {
                            slidingLayout.updatePadding(left = 0, top = 0, right = 0)
                        } else {
                            val cutoutInsets = windowInsets.getInsets(WindowInsetsCompat.Type.displayCutout())
                            slidingLayout.updatePadding(left = cutoutInsets.left, top = 0, right = cutoutInsets.right)
                        }
                    }
                }
                chatLayout.updatePadding(bottom = insets.bottom)
                WindowInsetsCompat.CONSUMED
            }
            if (prefs.getBoolean(AppConstants.PLAYER_KEEP_SCREEN_ON_WHEN_PAUSED, false)) {
                view.keepScreenOn = true
            }
            if (isMaximized) {
                enableBackground()
            } else {
                disableBackground()
            }
            isChatOpen = shouldShowLandscapeChat()
            ensureChatWidthLandscape()
            chatOpenProgress = if (isChatOpen) 1f else 0f
            resizeMode = prefs.getInt(AppConstants.ASPECT_RATIO_LANDSCAPE, AspectRatioFrameLayout.RESIZE_MODE_FIT)
            aspectRatioFrameLayout.setAspectRatioListener { targetAspectRatio, _, _ ->
                playerLayout.videoAspectRatio = targetAspectRatio
            }
            aspectRatioFrameLayout.setAspectRatio(16f / 9f)
            initLayout()
            videoStatsOverlay.onCloseRequested = {
                showVideoStatsOverlay(false)
            }
            changePlayerMode()
            setupTvKeyHandling()
            val viewConfiguration = ViewConfiguration.get(requireContext())
            val touchSlop = viewConfiguration.scaledTouchSlop
            val touchSlopRange = -touchSlop.toFloat()..touchSlop.toFloat()
            val longPressTimeout = ViewConfiguration.getLongPressTimeout()
            val moveFreely = prefs.getBoolean(AppConstants.PLAYER_MOVE_FREELY, false)
            val doubleTap = prefs.getBoolean(AppConstants.PLAYER_DOUBLETAP, true) && !prefs.getBoolean(AppConstants.CHAT_DISABLE, false)
            val chatFlingVelocity = 600f

            val controllerTapDetector = createControllerTapDetector(this, doubleTap)
            this@PlayerFragment.controllerTapDetector = controllerTapDetector

            val zoomController = VideoZoomController(
                requireContext(),
                object : VideoZoomController.Host {
                    override fun getZoomView(): View? = _binding?.let { getVideoZoomView() }

                    override fun getViewportSize(): Pair<Int, Int> {
                        val b = _binding ?: return 0 to 0
                        return b.playerLayout.width to b.playerLayout.height
                    }

                    override fun getZoomViewOriginInViewport(): Pair<Float, Float> =
                        getVideoSurfaceLeft() to getVideoSurfaceTop()

                    override fun onZoomActiveChanged(active: Boolean) {
                        if (active) {
                            _binding?.aspectRatioFrameLayout?.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                        }
                    }

                    override fun onZoomChanged(scale: Float, translationX: Float, translationY: Float) {
                        syncNonZoomVideoViews(scale, translationX, translationY)
                    }

                    override fun onScaleBegin(detector: ScaleGestureDetector) {
                        if (videoZoomFillMode) {
                            videoZoomFillMode = false
                            restoreVideoResizeMode()
                        }
                        activePointerId = -1
                        val cancel = MotionEvent.obtain(
                            detector.eventTime,
                            detector.eventTime,
                            MotionEvent.ACTION_CANCEL,
                            detector.focusX,
                            detector.focusY,
                            0
                        )
                        playerControls.root.dispatchTouchEvent(cancel)
                        cancel.recycle()
                        videoZoom?.let { showVideoZoomIndicator(it.formatScale(), false) }
                    }

                    override fun onScaleChanged(scale: Float) {
                        updateVideoZoomFillHint()
                        videoZoom?.let { showVideoZoomIndicator(it.formatScale(), false) }
                    }

                    override fun onScaleEnd(gestureStartScale: Float, finalScale: Float): Boolean {
                        when {
                            videoZoomFillHintActive -> snapVideoZoomToFill()
                            gestureStartScale > VideoZoomController.MIN_SCALE + VideoZoomController.EPSILON &&
                                finalScale <= VideoZoomController.MIN_SCALE + VideoZoomController.RESET_TOLERANCE -> resetVideoZoom(true)
                            finalScale <= VideoZoomController.MIN_SCALE + VideoZoomController.EPSILON -> resetVideoZoom(false)
                            else -> {
                                videoZoom?.clampAndApply()
                                updateVideoZoomFillHint(false)
                                videoZoom?.let { showVideoZoomIndicator(it.formatScale(), true) }
                            }
                        }
                        return true
                    }
                }
            )
            videoZoom = zoomController

            fun canInteractiveChatDrag(): Boolean {
                return !isPortrait &&
                    isMaximized &&
                    !prefs.getBoolean(AppConstants.CHAT_DISABLE, false) &&
                    chatWidthLandscape > 0
            }

            // Decided once per DOWN; re-checking per MOVE would redo
            // getLocationOnScreen at 60Hz for a deterministic answer.
            var chatDownOnTimeline = false

            fun isTimelineTouch(rawX: Float, rawY: Float): Boolean {
                if (!playerControls.root.isVisible) return false
                val bar = playerControls.progressBar
                if (!bar.isVisible) return false
                // Live streams hide the timeline; no conflict there.
                if (bar.width <= 0 || bar.height <= 0) return false
                val loc = IntArray(2)
                bar.getLocationOnScreen(loc)
                if (loc[0] == 0 && loc[1] == 0) return false
                // TimeBar is a thin strip; expand generously so fat-finger scrubs
                // starting just above/below it still count as timeline touches.
                val expansionH = touchSlop * 2
                val expansionV = (touchSlop * 3 + TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP, 16f, resources.displayMetrics
                )).toInt()
                val left = loc[0] - expansionH
                val right = loc[0] + bar.width + expansionH
                val top = loc[1] - expansionV
                val bottom = loc[1] + bar.height + expansionV
                return rawX >= left && rawX <= right && rawY >= top && rawY <= bottom
            }

            fun beginChatDragIfNeeded(event: MotionEvent, pointerIndex: Int): Boolean {
                if (!chatDragCandidate || chatDragActive || !canInteractiveChatDrag()) {
                    return false
                }
                // Timeline scrub owns its gesture: never steal a scrub that already
                // started, or one whose DOWN landed on the timeline strip.
                if (chatDownOnTimeline || playerControls.progressBar.isPressed) {
                    chatDragCandidate = false
                    return false
                }
                // Use raw/screen coords so resizing/translating the player mid-drag can't
                // feed back into the pointer position and cause jitter.
                val rawX = event.rawX
                val rawY = event.rawY
                val dx = rawX - chatDragStartX
                val dy = rawY - chatDragStartY
                if (!dx.isFinite() || !dy.isFinite()) return false
                if (abs(dx) <= touchSlop && abs(dy) <= touchSlop) {
                    return false
                }
                // Prefer horizontal intent so vertical minimize still works.
                if (abs(dx) < abs(dy) * 1.2f) {
                    chatDragCandidate = false
                    return false
                }
                chatDragActive = true
                chatDragCandidate = false
                isTap = false
                chatProgressAnimator?.cancel()
                chatDragStartProgress = chatOpenProgress
                chatDragStartX = rawX
                velocityTracker?.clear()
                if (velocityTracker == null) {
                    velocityTracker = VelocityTracker.obtain()
                }
                velocityTracker?.addMovement(event)
                // Don't leave the controller half-pressed when we steal the gesture.
                if (playerControls.root.isVisible) {
                    val cancel = MotionEvent.obtain(
                        event.downTime,
                        event.eventTime,
                        MotionEvent.ACTION_CANCEL,
                        event.x,
                        event.y,
                        event.metaState
                    )
                    playerControls.root.dispatchTouchEvent(cancel)
                    cancel.recycle()
                }
                // One layout pass to prepare, then scrub with transforms only.
                prepareChatDragLayout()
                applyChatOpenProgress(chatOpenProgress, finalize = false)
                return true
            }

            fun updateChatDrag(event: MotionEvent, pointerIndex: Int) {
                val dx = event.rawX - chatDragStartX
                if (!dx.isFinite() || chatWidthLandscape <= 0) return
                // Drag left (negative dx) opens; drag right closes.
                val progress = chatDragStartProgress - (dx / chatWidthLandscape.toFloat())
                applyChatOpenProgress(progress, finalize = false)
                velocityTracker?.addMovement(event)
            }

            fun endChatDrag(event: MotionEvent) {
                velocityTracker?.addMovement(event)
                velocityTracker?.computeCurrentVelocity(1000)
                val velocityX = velocityTracker?.xVelocity ?: 0f
                velocityTracker?.recycle()
                velocityTracker = null
                val shouldOpen = when {
                    velocityX < -chatFlingVelocity -> true
                    velocityX > chatFlingVelocity -> false
                    else -> chatOpenProgress >= 0.5f
                }
                settleChatOpen(shouldOpen, animate = true)
                chatDragActive = false
                chatDragCandidate = false
            }

            fun downAction(event: MotionEvent) {
                moveAnimation?.cancel()
                chatProgressAnimator?.cancel()
                isTap = true
                tapEventTime = event.eventTime
                if (isMaximized) {
                    chatDragActive = false
                    chatDragCandidate = canInteractiveChatDrag() && event.rawX.isFinite() && event.rawY.isFinite()
                    chatDragStartX = event.rawX
                    chatDragStartY = event.rawY
                    chatDragStartProgress = chatOpenProgress
                    // DOWN landed on the timeline scrub strip; let the TimeBar
                    // own this gesture so horizontal seeks don't toggle chat.
                    chatDownOnTimeline = chatDragCandidate &&
                        isTimelineTouch(chatDragStartX, chatDragStartY)
                    if (chatDownOnTimeline) {
                        chatDragCandidate = false
                    }
                    if (offlineOverlay.isVisible) {
                        offlineOverlay.dispatchTouchEvent(event)
                    } else if (playerControls.root.isVisible) {
                        playerControls.root.dispatchTouchEvent(event)
                    } else {
                        controllerTapDetector.onTouchEvent(event)
                    }
                    if (event.actionMasked == MotionEvent.ACTION_DOWN &&
                        shouldArmHoldToSpeed(isMaximized, isHoldToSpeedAvailable(), isVideoZoomed(), zoomController.gestureActive, offlineOverlay.isVisible, playerControls.progressBar.isPressed)
                    ) {
                        holdToSpeedDownX = event.x
                        holdToSpeedDownY = event.y
                        dragView.postDelayed(holdToSpeedEngageAction, longPressTimeout.toLong())
                    }
                } else {
                    chatDragActive = false
                    chatDragCandidate = false
                    chatDownOnTimeline = false
                    velocityTracker?.clear()
                    if (velocityTracker == null) {
                        velocityTracker = VelocityTracker.obtain()
                    }
                    val downObtain = MotionEvent.obtain(
                        event.downTime,
                        event.eventTime,
                        event.action,
                        slidingLayout.translationX,
                        slidingLayout.translationY,
                        event.metaState
                    )
                    velocityTracker?.addMovement(downObtain)
                    downObtain.recycle()
                    startTranslationX = slidingLayout.translationX
                    startTranslationY = slidingLayout.translationY
                }
            }

            fun upAction(event: MotionEvent) {
                val wasHoldToSpeed = holdToSpeedActive
                disengageHoldToSpeed()
                if (isMaximized) {
                    if (wasHoldToSpeed) {
                        if (slidingLayout.translationY != 0f || slidingLayout.translationX != 0f) {
                            slidingLayout.translationY = 0f
                            slidingLayout.translationX = 0f
                        }
                        return
                    }
                    if (chatDragActive) {
                        endChatDrag(event)
                        // Keep player docked; chat scrub owns this gesture.
                        if (slidingLayout.translationY !in touchSlopRange) {
                            moveAnimation = slidingLayout.animate().apply {
                                translationX(0f)
                                translationY(0f)
                                setDuration(200L)
                                setInterpolator(DecelerateInterpolator())
                                start()
                            }
                        }
                        return
                    }
                    chatDragCandidate = false
                    if (playerControls.progressBar.isPressed) {
                        playerControls.root.dispatchTouchEvent(event)
                    } else {
                        if (slidingLayout.translationY in touchSlopRange) {
                            if (offlineOverlay.isVisible) {
                                offlineOverlay.dispatchTouchEvent(event)
                            } else if (playerControls.root.isVisible) {
                                playerControls.root.dispatchTouchEvent(event)
                            } else {
                                controllerTapDetector.onTouchEvent(event)
                            }
                        } else if (offlineOverlay.isVisible) {
                            val cancel = MotionEvent.obtain(
                                event.downTime,
                                event.eventTime,
                                MotionEvent.ACTION_CANCEL,
                                event.x,
                                event.y,
                                event.metaState
                            )
                            offlineOverlay.dispatchTouchEvent(cancel)
                            cancel.recycle()
                        }
                        val minimizeThreshold = slidingLayout.height / 5
                        if (slidingLayout.translationY < minimizeThreshold) {
                            moveAnimation = slidingLayout.animate().apply {
                                translationX(0f)
                                translationY(0f)
                                setDuration(250L)
                                setInterpolator(DecelerateInterpolator(1.2f))
                                setListener(
                                    object : AnimatorListenerAdapter() {
                                        override fun onAnimationEnd(animation: Animator) {
                                            setListener(null)
                                            if (this@PlayerFragment.view != null && slidingLayout.translationY < touchSlop) {
                                                enableBackground()
                                            }
                                        }
                                    }
                                )
                                start()
                            }
                        } else {
                            minimize()
                        }
                    }
                } else {
                    val upObtain = MotionEvent.obtain(
                        event.downTime,
                        event.eventTime,
                        event.action,
                        slidingLayout.translationX,
                        slidingLayout.translationY,
                        event.metaState
                    )
                    velocityTracker?.addMovement(upObtain)
                    upObtain.recycle()
                    velocityTracker?.computeCurrentVelocity(1000)
                    val xVelocity = velocityTracker?.xVelocity ?: 0f
                    velocityTracker?.recycle()
                    velocityTracker = null

                    val dismissThreshold = (slidingLayout.width * slidingLayout.scaleX) * 0.35f
                    val deltaX = slidingLayout.translationX - startTranslationX
                    val shouldDismissRight = xVelocity > 800f || (xVelocity > -200f && deltaX > dismissThreshold)
                    val shouldDismissLeft = xVelocity < -800f || (xVelocity < 200f && deltaX < -dismissThreshold)

                    when {
                        shouldDismissRight || shouldDismissLeft -> {
                            isAnimating = true
                            moveAnimation?.cancel()
                            val direction = if (shouldDismissRight) 1f else -1f
                            val targetX = slidingLayout.translationX + direction * ((slidingLayout.width * slidingLayout.scaleX) + 80f)
                            moveAnimation = slidingLayout.animate().apply {
                                translationX(targetX)
                                alpha(0f)
                                setDuration(180L)
                                setInterpolator(DecelerateInterpolator(1.2f))
                                setListener(object : AnimatorListenerAdapter() {
                                    override fun onAnimationEnd(animation: Animator) {
                                        setListener(null)
                                        isAnimating = false
                                        moveAnimation = null
                                        close()
                                        (activity as? MainActivity)?.closePlayer()
                                    }
                                })
                                start()
                            }
                        }
                        else -> {
                            if (isTap && (event.eventTime - tapEventTime) < longPressTimeout) {
                                maximize()
                            } else {
                                if (moveFreely) {
                                    val windowInsets = ViewCompat.getRootWindowInsets(requireView())
                                    val insets = windowInsets?.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                                    val scaledXDiff = (slidingLayout.width * (1f - slidingLayout.scaleX)) / 2
                                    val scaledYDiff = (slidingLayout.height * (1f - slidingLayout.scaleY)) / 2
                                    val minX = 0f - scaledXDiff - ((insets?.left ?: 0) * slidingLayout.scaleX) + (insets?.left ?: 0)
                                    val minY = 0f - scaledYDiff - ((insets?.top ?: 0) * slidingLayout.scaleY) + (insets?.top ?: 0)
                                    val maxX = 0f - scaledXDiff - ((insets?.left ?: 0) * slidingLayout.scaleX) + slidingLayout.width - (playerLayout.width * slidingLayout.scaleX) - (insets?.right ?: 0)
                                    val maxY = 0f - scaledYDiff - ((insets?.top ?: 0) * slidingLayout.scaleY) + slidingLayout.height - (playerLayout.height * slidingLayout.scaleY) - (insets?.bottom ?: 0)
                                    val newX = when {
                                        slidingLayout.translationX < minX -> minX
                                        slidingLayout.translationX > maxX -> maxX
                                        else -> null
                                    }
                                    val newY = when {
                                        slidingLayout.translationY < minY -> minY
                                        slidingLayout.translationY > maxY -> maxY
                                        else -> null
                                    }
                                    if (newX != null || newY != null) {
                                        moveAnimation = slidingLayout.animate().apply {
                                            newX?.let { translationX(it) }
                                            newY?.let { translationY(it) }
                                            alpha(1f)
                                            setDuration(200L)
                                            setInterpolator(DecelerateInterpolator(1.2f))
                                            setListener(object : AnimatorListenerAdapter() {
                                                override fun onAnimationEnd(animation: Animator) {
                                                    setListener(null)
                                                    moveAnimation = null
                                                }
                                            })
                                            start()
                                        }
                                    }
                                } else {
                                    val (x, y) = getMinimizedTranslation(slidingLayout.scaleX, slidingLayout.scaleY)
                                    moveAnimation = slidingLayout.animate().apply {
                                        translationX(x)
                                        translationY(y)
                                        alpha(1f)
                                        setDuration(200L)
                                        setInterpolator(DecelerateInterpolator(1.2f))
                                        setListener(object : AnimatorListenerAdapter() {
                                            override fun onAnimationEnd(animation: Animator) {
                                                setListener(null)
                                                moveAnimation = null
                                            }
                                        })
                                        start()
                                    }
                                }
                            }
                        }
                    }
                }
            }

            dragView.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN && moveAnimation != null) {
                    moveAnimation?.cancel()
                    moveAnimation = null
                    isAnimating = false
                }
                if (!isAnimating) {
                    if (event.pointerCount > 1 || zoomController.gestureActive) {
                        if (chatDragActive) {
                            // Multi-touch cancels interactive chat scrub mid-gesture.
                            endChatDrag(event)
                        }
                        chatDragCandidate = false
                        zoomController.scaleDetector.onTouchEvent(event)
                        isTap = false
                        activePointerId = -1
                        return@setOnTouchListener true
                    }
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            activePointerId = event.getPointerId(0)
                            val x = event.x
                            val y = event.y
                            lastX = x * slidingLayout.scaleX
                            lastY = y * slidingLayout.scaleY
                            zoomController.beginPan(x, y)
                            statusBarSwipe = !isPortrait && y <= 100
                            if (isVideoZoomed()) {
                                isTap = true
                                tapEventTime = event.eventTime
                                moveAnimation?.cancel()
                                if (playerControls.root.isVisible) {
                                    playerControls.root.dispatchTouchEvent(event)
                                } else {
                                    controllerTapDetector.onTouchEvent(event)
                                }
                            } else {
                                downAction(event)
                            }
                        }
                        MotionEvent.ACTION_POINTER_DOWN -> {
                            disengageHoldToSpeed()
                            if (activePointerId == -1) {
                                val pointerIndex = event.actionIndex
                                val pointerId = event.getPointerId(pointerIndex)
                                val x = event.getX(pointerIndex)
                                val y = event.getY(pointerIndex)
                                if (x in 0f..playerLayout.width.toFloat() && y in 0f..playerLayout.height.toFloat()) {
                                    activePointerId = pointerId
                                    lastX = x * slidingLayout.scaleX
                                    lastY = y * slidingLayout.scaleY
                                    statusBarSwipe = !isPortrait && y <= 100
                                    downAction(event)
                                }
                            }
                        }
                        MotionEvent.ACTION_MOVE -> {
                            if (isMaximized && isVideoZoomed()) {
                                if (playerControls.root.isVisible) {
                                    playerControls.root.dispatchTouchEvent(event)
                                }
                                if (!playerControls.progressBar.isPressed && activePointerId != -1) {
                                    val pointerIndex = event.findPointerIndex(activePointerId)
                                    if (pointerIndex != -1) {
                                        zoomController.panBy(
                                            event.getX(pointerIndex),
                                            event.getY(pointerIndex),
                                            touchSlop,
                                        )
                                    }
                                }
                            } else if (isMaximized) {
                                val pointerIndex = if (activePointerId != -1) {
                                    event.findPointerIndex(activePointerId)
                                } else {
                                    -1
                                }
                                if (pointerIndex != -1) {
                                    if (holdToSpeedActive) {
                                        return@setOnTouchListener true
                                    }
                                    if (holdToSpeedDownX >= 0f && !holdToSpeedActive) {
                                        val dx = event.getX(pointerIndex) - holdToSpeedDownX
                                        val dy = event.getY(pointerIndex) - holdToSpeedDownY
                                        if (dx * dx + dy * dy > touchSlop * touchSlop) {
                                            dragView.removeCallbacks(holdToSpeedEngageAction)
                                            holdToSpeedDownX = -1f
                                        }
                                    }
                                    if (!chatDragActive) {
                                        beginChatDragIfNeeded(event, pointerIndex)
                                    }
                                    if (chatDragActive) {
                                        updateChatDrag(event, pointerIndex)
                                    } else {
                                        if (offlineOverlay.isVisible) {
                                            offlineOverlay.dispatchTouchEvent(event)
                                        } else {
                                            playerControls.root.dispatchTouchEvent(event)
                                        }
                                        if (!playerControls.progressBar.isPressed && !statusBarSwipe) {
                                            val y = event.getY(pointerIndex)
                                            val translationY = y - lastY
                                            if (slidingLayout.translationY + translationY < 0) {
                                                slidingLayout.translationY = 0f
                                                lastY = y
                                            } else {
                                                slidingLayout.translationY += translationY
                                                lastY = y - translationY
                                            }
                                            if (slidingLayout.translationY < touchSlop) {
                                                if (!backgroundVisible) {
                                                    enableBackground()
                                                }
                                            } else {
                                                if (offlineOverlay.isVisible) {
                                                    val cancel = MotionEvent.obtain(
                                                        event.downTime,
                                                        event.eventTime,
                                                        MotionEvent.ACTION_CANCEL,
                                                        event.x,
                                                        event.y,
                                                        event.metaState
                                                    )
                                                    offlineOverlay.dispatchTouchEvent(cancel)
                                                    cancel.recycle()
                                                }
                                                if (backgroundVisible) {
                                                    disableBackground()
                                                }
                                            }
                                        }
                                    }
                                } else {
                                    if (offlineOverlay.isVisible) {
                                        offlineOverlay.dispatchTouchEvent(event)
                                    } else {
                                        playerControls.root.dispatchTouchEvent(event)
                                    }
                                }
                            } else {
                                if (activePointerId != -1) {
                                    val pointerIndex = event.findPointerIndex(activePointerId)
                                    if (pointerIndex != -1) {
                                        val x = event.getX(pointerIndex) * slidingLayout.scaleX
                                        val y = event.getY(pointerIndex) * slidingLayout.scaleY
                                        val translationX = x - lastX
                                        val translationY = y - lastY
                                        slidingLayout.translationX += translationX
                                        if (moveFreely) {
                                            slidingLayout.translationY += translationY
                                        }
                                        lastX = x - translationX
                                        lastY = y - translationY
                                        val moveObtain = MotionEvent.obtain(
                                            event.downTime,
                                            event.eventTime,
                                            event.action,
                                            slidingLayout.translationX,
                                            slidingLayout.translationY,
                                            event.metaState
                                        )
                                        velocityTracker?.addMovement(moveObtain)
                                        moveObtain.recycle()
                                        if (isTap && ((startTranslationX - slidingLayout.translationX) !in touchSlopRange || (startTranslationY - slidingLayout.translationY) !in touchSlopRange)) {
                                            isTap = false
                                        }
                                    }
                                }
                            }
                        }
                        MotionEvent.ACTION_POINTER_UP -> {
                            val pointerIndex = event.actionIndex
                            val pointerId = event.getPointerId(pointerIndex)
                            if (pointerId == activePointerId) {
                                var newId = -1
                                for (i in 0 until event.pointerCount) {
                                    val id = event.getPointerId(i)
                                    if (id != activePointerId) {
                                        val x = event.getX(i)
                                        val y = event.getY(i)
                                        if (x in 0f..playerLayout.width.toFloat() && y in 0f..playerLayout.height.toFloat()) {
                                            newId = id
                                            lastX = x * slidingLayout.scaleX
                                            lastY = y * slidingLayout.scaleY
                                            break
                                        }
                                    }
                                }
                                if (newId == -1) {
                                    upAction(event)
                                }
                                activePointerId = newId
                            }
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            if (isVideoZoomed()) {
                                if (playerControls.root.isVisible) {
                                    playerControls.root.dispatchTouchEvent(event)
                                } else if (!zoomController.panMoved && isTap && (event.eventTime - tapEventTime) < longPressTimeout) {
                                    controllerTapDetector.onTouchEvent(event)
                                }
                                activePointerId = -1
                            } else {
                                upAction(event)
                                activePointerId = -1
                            }
                        }
                    }
                }
                true
            }
            val chatStatusBarSwipeZonePx = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                CHAT_STATUS_BAR_SWIPE_ZONE_DP,
                resources.displayMetrics
            )
            fun disarmChatStatusBarSwipe() {
                chatStatusBarSwipeCandidate = false
                chatStatusBarSwipePointerId = MotionEvent.INVALID_POINTER_ID
            }
            chatTouchView.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        chatStatusBarSwipeCandidate = !isPortrait && event.y <= chatStatusBarSwipeZonePx
                        chatStatusBarSwipeCancelled = false
                        chatStatusBarSwipePointerId = if (chatStatusBarSwipeCandidate) {
                            event.getPointerId(0)
                        } else {
                            MotionEvent.INVALID_POINTER_ID
                        }
                        chatStatusBarSwipeDownX = event.x
                        chatStatusBarSwipeDownY = event.y
                        chatLinearLayout.dispatchTouchEvent(event)
                    }
                    MotionEvent.ACTION_POINTER_DOWN -> {
                        // System status-bar pull is single-finger; never cancel a multi-touch gesture.
                        disarmChatStatusBarSwipe()
                        if (!chatStatusBarSwipeCancelled) {
                            chatLinearLayout.dispatchTouchEvent(event)
                        }
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (!chatStatusBarSwipeCancelled) {
                            val pointerIndex = if (chatStatusBarSwipeCandidate) {
                                event.findPointerIndex(chatStatusBarSwipePointerId)
                            } else {
                                -1
                            }
                            if (chatStatusBarSwipeCandidate && pointerIndex < 0) {
                                disarmChatStatusBarSwipe()
                                chatLinearLayout.dispatchTouchEvent(event)
                            } else if (
                                chatStatusBarSwipeCandidate &&
                                shouldCancelChatForStatusBarSwipe(
                                    downX = chatStatusBarSwipeDownX,
                                    downY = chatStatusBarSwipeDownY,
                                    currentX = event.getX(pointerIndex),
                                    currentY = event.getY(pointerIndex),
                                    touchSlop = touchSlop.toFloat(),
                                )
                            ) {
                                chatStatusBarSwipeCancelled = true
                                val cancelEvent = MotionEvent.obtain(event).apply {
                                    action = MotionEvent.ACTION_CANCEL
                                }
                                try {
                                    chatLinearLayout.dispatchTouchEvent(cancelEvent)
                                } finally {
                                    cancelEvent.recycle()
                                }
                            } else {
                                if (
                                    chatStatusBarSwipeCandidate &&
                                    shouldDisarmChatStatusBarSwipe(
                                        downX = chatStatusBarSwipeDownX,
                                        downY = chatStatusBarSwipeDownY,
                                        currentX = event.getX(pointerIndex),
                                        currentY = event.getY(pointerIndex),
                                        touchSlop = touchSlop.toFloat(),
                                    )
                                ) {
                                    disarmChatStatusBarSwipe()
                                }
                                chatLinearLayout.dispatchTouchEvent(event)
                            }
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        val wasCancelled = chatStatusBarSwipeCancelled
                        disarmChatStatusBarSwipe()
                        chatStatusBarSwipeCancelled = false
                        if (!wasCancelled) {
                            chatLinearLayout.dispatchTouchEvent(event)
                        }
                    }
                    else -> {
                        if (!chatStatusBarSwipeCancelled) {
                            chatLinearLayout.dispatchTouchEvent(event)
                        }
                    }
                }
                true
            }
            zoomIndicator.setOnClickListener {
                if (isVideoZoomActive()) {
                    rescheduleHideController()
                    resetVideoZoom(true)
                }
            }
            with(playerControls) {
                root.setOnTouchListener { _, event ->
                    controllerTapDetector.onTouchEvent(event)
                }
                playPause.setOnClickListener {
                    showController(force = true)
                    playPause()
                }
                rewind.text = String.format(Locale.getDefault(), "%d", (prefs.getString(AppConstants.PLAYER_REWIND, "10")?.toLongOrNull() ?: 10))
                rewind.setOnClickListener {
                    showController(force = true)
                    rewind()
                }
                fastForward.text = String.format(Locale.getDefault(), "%d", (prefs.getString(AppConstants.PLAYER_FORWARD, "10")?.toLongOrNull() ?: 10))
                fastForward.setOnClickListener {
                    showController(force = true)
                    fastForward()
                }
                progressBar.addListener(
                    object : TimeBar.OnScrubListener {
                        override fun onScrubStart(timeBar: TimeBar, position: Long) {
                            cancelPendingSkip()
                            binding.playerControls.position.text = DateUtils.formatElapsedTime(position / 1000)
                            binding.playerControls.root.removeCallbacks(controllerHideAction)
                        }

                        override fun onScrubMove(timeBar: TimeBar, position: Long) {
                            binding.playerControls.position.text = DateUtils.formatElapsedTime(position / 1000)
                        }

                        override fun onScrubStop(timeBar: TimeBar, position: Long, canceled: Boolean) {
                            if (!canceled) {
                                if (viewModel.isLiveRewound) {
                                    val dur = getDuration() ?: 0L
                                    if (dur > 0L && position >= dur - 5000L) {
                                        returnLiveEdge()
                                        context?.let {
                                            Toast.makeText(it, R.string.syncing_to_live, Toast.LENGTH_SHORT).show()
                                        }
                                        return
                                    }
                                }
                                seek(position)
                            } else {
                                if (controllerAutoHide && controllerHideOnTouch) {
                                    binding.playerControls.root.postDelayed(controllerHideAction, 3000)
                                }
                            }
                        }
                    }
                )
                position.text = DateUtils.formatElapsedTime(0)
                duration.text = DateUtils.formatElapsedTime(0)
                subtitleView.setUserDefaultStyle()
                subtitleView.setUserDefaultTextSize()
                val channelLogin = requireArguments().getString(KEY_CHANNEL_LOGIN)?.trim()?.takeIf { it.isNotBlank() }
                val channelName = requireArguments().getString(KEY_CHANNEL_NAME)?.trim()?.takeIf { it.isNotBlank() }
                val displayName = if (!channelLogin.isNullOrBlank() && !channelName.isNullOrBlank() && !channelLogin.equals(channelName, true)) {
                    when (prefs.getString(AppConstants.UI_NAME_DISPLAY, "1")) {
                        "0" -> "${channelName}(${channelLogin})"
                        "1" -> channelName
                        else -> channelLogin
                    }
                } else {
                    channelName ?: channelLogin
                }
                updateChannelName(channelLogin, channelName)
                val onViewerListClick = View.OnClickListener {
                    if (prefs.getBoolean(AppConstants.PLAYER_VIEWERLIST, true)) {
                        showController(force = true)
                        showViewerList()
                    }
                }
                viewersLayout.setOnClickListener(onViewerListClick)
                viewersLayoutBottom.setOnClickListener(onViewerListClick)
                val titleText = requireArguments().getString(KEY_TITLE)
                if (!titleText.isNullOrBlank() && prefs.getBoolean(AppConstants.PLAYER_TITLE, true)) {
                    title.visibility = View.VISIBLE
                    title.text = titleText
                    title.setOnClickListener {
                        showController(force = true)
                        title.maxLines = if (title.maxLines <= 2) 6 else 2
                    }
                    title.setOnLongClickListener {
                        context?.let { ctx ->
                            val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            clipboard?.setPrimaryClip(ClipData.newPlainText("Stream Title", title.text))
                            Toast.makeText(ctx, ctx.getString(R.string.copied_username, title.text), Toast.LENGTH_SHORT).show()
                        }
                        true
                    }
                }
                val gameName = requireArguments().getString(KEY_GAME_NAME)
                if (!gameName.isNullOrBlank() && prefs.getBoolean(AppConstants.PLAYER_CATEGORY, true)) {
                    category.visibility = View.VISIBLE
                    category.text = gameName
                    category.setOnClickListener {
                        val initialSlug = KickApiHelper.resolveEffectiveCategorySlug(
                            requireArguments().getString(KEY_GAME_SLUG),
                            gameName
                        )
                        val resolvedId = KickApiHelper.sanitizeGameId(
                            requireArguments().getString(KEY_GAME_ID),
                            initialSlug
                        )
                        findNavController().navigate(
                            if (prefs.getBoolean(AppConstants.UI_GAMEPAGER, true)) {
                                GamePagerFragmentDirections.actionGlobalGamePagerFragment(
                                    gameId = resolvedId,
                                    gameSlug = initialSlug,
                                    gameName = gameName
                                )
                            } else {
                                GameMediaFragmentDirections.actionGlobalGameMediaFragment(
                                    gameId = resolvedId,
                                    gameSlug = initialSlug,
                                    gameName = gameName
                                )
                            }
                        )
                        minimize()
                    }
                }
                val hasMinimize = prefs.getBoolean(AppConstants.PLAYER_MINIMIZE, true)
                if (hasMinimize) {
                    minimize.visibility = View.VISIBLE
                    minimize.setOnClickListener { minimize() }
                }
                streamInfoLayout.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                    marginStart = TypedValue.applyDimension(
                        TypedValue.COMPLEX_UNIT_DIP,
                        if (hasMinimize) 55f else 10f,
                        resources.displayMetrics
                    ).toInt()
                }
                if (prefs.getBoolean(AppConstants.PLAYER_VOLUMEBUTTON, true)) {
                    volume.visibility = View.VISIBLE
                    updateVolumeButtonVisual()
                    volume.setOnClickListener {
                        showController(force = true)
                        showVolumeDialog()
                    }
                }
                if (prefs.getBoolean(AppConstants.PLAYER_SETTINGS, true)) {
                    quality.visibility = View.VISIBLE
                    quality.setOnClickListener {
                        showController(force = true)
                        showQualityDialog()
                    }
                }
                if (prefs.getBoolean(AppConstants.PLAYER_MODE, false)) {
                    audioOnly.visibility = View.VISIBLE
                    audioOnly.setOnClickListener {
                        showController(force = true)
                        if (viewModel.quality == AUDIO_ONLY_QUALITY) {
                            changeQuality(viewModel.previousQuality)
                        } else {
                            changeQuality(AUDIO_ONLY_QUALITY)
                        }
                        changePlayerMode()
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && prefs.getBoolean(AppConstants.PLAYER_AUDIO_COMPRESSOR_BUTTON, true)) {
                    audioCompressor.visibility = View.VISIBLE
                    if (prefs.getBoolean(AppConstants.PLAYER_AUDIO_COMPRESSOR, false)) {
                        audioCompressor.setImageResource(R.drawable.baseline_audio_compressor_on_24dp)
                    } else {
                        audioCompressor.setImageResource(R.drawable.baseline_audio_compressor_off_24dp)
                    }
                    audioCompressor.setOnClickListener {
                        toggleAudioCompressor()
                    }
                }
                if (prefs.getBoolean(AppConstants.PLAYER_MENU, true)) {
                    menu.visibility = View.VISIBLE
                    menu.setOnClickListener {
                        PlayerSettingsDialog.newInstance(
                            videoType = videoType,
                            speedText = getCurrentSpeed()?.let { speed ->
                                prefs.getString(AppConstants.PLAYER_SPEED_LIST, "0.25\n0.5\n0.75\n1.0\n1.25\n1.5\n1.75\n2.0\n3.0\n4.0\n8.0")
                                    ?.split("\n")?.find { it == speed.toString() }
                            },
                        ).show(childFragmentManager, "closeOnPip")
                    }
                }
                if ((videoType == STREAM || videoType == VIDEO) && viewModel.hasKickClipCapability() && prefs.getBoolean(AppConstants.PLAYER_CLIP, true)) {
                    clip.visibility = View.VISIBLE
                    clip.setOnClickListener {
                        showClipCreator()
                    }
                }
                offlineChannelButton.setOnClickListener {
                    val channelId = requireArguments().getString(KEY_CHANNEL_ID)
                    val channelLogin = requireArguments().getString(KEY_CHANNEL_LOGIN)
                    if (!channelId.isNullOrBlank() || !channelLogin.isNullOrBlank()) {
                        minimize()
                        (activity as? MainActivity)?.closePlayer()
                        findNavController().navigate(
                            ChannelPagerFragmentDirections.actionGlobalChannelPagerFragment(
                                channelId = channelId,
                                channelLogin = channelLogin,
                                channelName = requireArguments().getString(KEY_CHANNEL_NAME),
                                channelLogo = requireArguments().getString(KEY_CHANNEL_LOGO),
                            )
                        )
                    }
                }
                if (videoType == STREAM) {
                    offlineRetryButton.setOnClickListener {
                        hideOfflineOverlay()
                        playerLoading.buffering = true
                        loadStream(forceRefresh = true)
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.streamError.collectLatest { errorResId ->
                                if (errorResId != null) {
                                    showOfflineOverlay(errorResId)
                                }
                            }
                        }
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.streamResult.collectLatest { source ->
                                if (source == null) return@collectLatest
                                if (!viewModel.isLiveRewound) startResolvedLiveSource(source)
                                viewModel.streamResult.value = null
                            }
                        }
                    }
                    if (com.xtrakick.app.util.AuthStateHelper.isKickLoggedIn(requireContext())) {
                        if (prefs.getBoolean(AppConstants.PLAYER_CHATBARTOGGLE, false) && !prefs.getBoolean(AppConstants.CHAT_DISABLE, false)) {
                            toggleChatInput.visibility = View.VISIBLE
                            toggleChatInput.setOnClickListener {
                                showController(force = true)
                                toggleChatBar()
                            }
                        }
                        val layoutListener = android.view.ViewTreeObserver.OnGlobalLayoutListener {
                            val b = _binding ?: return@OnGlobalLayoutListener
                            if (b.slidingLayout.isKeyboardShown) {
                                if (!isKeyboardShown) {
                                    isKeyboardShown = true
                                    if (!isPortrait) {
                                        b.chatLayout.updateLayoutParams { width = (b.slidingLayout.width / 1.8f).toInt() }
                                        showStatusBar()
                                    }
                                }
                            } else {
                                if (isKeyboardShown) {
                                    isKeyboardShown = false
                                    b.chatLayout.clearFocus()
                                    if (!isPortrait) {
                                        b.chatLayout.updateLayoutParams { width = chatWidthLandscape }
                                        if (isMaximized) {
                                            hideStatusBar()
                                        }
                                    }
                                }
                            }
                        }
                        setKeyboardLayoutListener(slidingLayout, layoutListener)
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.stream.collectLatest { stream ->
                                if (stream != null) {
                                    val logo = stream.channelLogo
                                    if (!logo.isNullOrBlank() &&
                                        !KickApiHelper.isDefaultProfilePicture(logo) &&
                                        requireArguments().getString(KEY_CHANNEL_LOGO) != logo
                                    ) {
                                        requireArguments().putString(KEY_CHANNEL_LOGO, logo)
                                        updateChannelLogo(logo)
                                    }
                                    if (!stream.channelLogin.isNullOrBlank() && requireArguments().getString(KEY_CHANNEL_LOGIN) != stream.channelLogin) {
                                        requireArguments().putString(KEY_CHANNEL_LOGIN, stream.channelLogin)
                                    }
                                    if (!stream.channelName.isNullOrBlank() && requireArguments().getString(KEY_CHANNEL_NAME) != stream.channelName) {
                                        requireArguments().putString(KEY_CHANNEL_NAME, stream.channelName)
                                    }
                                    updateChannelName(stream.channelLogin, stream.channelName)
                                    applyLiveStreamMetadata(stream)
                                    updateViewerCount(stream.viewerCount)
                                    if (prefs.getBoolean(AppConstants.CHAT_DISABLE, false) ||
                                        title.text.isNullOrBlank() ||
                                        category.text.isNullOrBlank()
                                    ) {
                                        updateStreamInfo(stream.title, stream.gameId, stream.gameSlug, stream.gameName)
                                    }
                                    if (prefs.getBoolean(AppConstants.PLAYER_SHOW_UPTIME, true) &&
                                        !uptimeLayout.isVisible
                                    ) {
                                        requireArguments().getString(KEY_STARTED_AT)?.let { date ->
                                            KickApiHelper.parseIso8601DateUTC(date)?.let { startedAtMs ->
                                                updateUptime(startedAtMs)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.viewerCountUpdate.collectLatest { count ->
                                if (count != null) {
                                    updateViewerCount(count)
                                }
                            }
                        }
                    }
                    if (prefs.getBoolean(AppConstants.PLAYER_RESTART, true)) {
                        restart.visibility = View.VISIBLE
                        restart.setOnClickListener {
                        showController(force = true)
                        restartPlayer()
                    }
                        updateRestartButtonUi()
                    }
                    rewindLive.setOnClickListener {
                        showController(force = true)
                        showRewindLiveDialog()
                    }
                    TooltipCompat.setTooltipText(rewindLive, getString(R.string.rewind_live_stream))
                    rewindLive.contentDescription = getString(R.string.rewind_live_stream)
                    if (prefs.getBoolean(AppConstants.PLAYER_REWIND_LIVE, false)) {
                        rewindLive.visibility = View.VISIBLE
                    }

                    seekLive.setOnClickListener {
                        showController(force = true)
                        seekToLivePosition()
                    }
                    TooltipCompat.setTooltipText(seekLive, getString(R.string.seek_to_live))
                    seekLive.contentDescription = getString(R.string.seek_to_live)
                    if (prefs.getBoolean(AppConstants.PLAYER_SEEKLIVE, false)) {
                        seekLive.visibility = View.VISIBLE
                    }
                    if (prefs.getBoolean(AppConstants.PLAYER_SHOW_UPTIME, true)) {
                        requireArguments().getString(KEY_STARTED_AT)?.let {
                            KickApiHelper.parseIso8601DateUTC(it)?.let { startedAtMs ->
                                updateUptime(startedAtMs)
                            }
                        }
                    }
                    if (prefs.getBoolean(AppConstants.PLAYER_SHOW_LATENCY, true)) {
                        latencyLayout.visibility = View.VISIBLE
                        latencyLayout.setOnClickListener {
                            showController(force = true)
                            seekToLivePosition()
                        }
                    }
                    rewind.visibility = View.GONE
                    fastForward.visibility = View.GONE
                    position.visibility = View.GONE
                    bottomLayout.visibility = View.GONE
                    progressBar.visibility = View.GONE
                    duration.visibility = View.GONE
                    updateStreamInfo(
                        requireArguments().getString(KEY_TITLE),
                        requireArguments().getString(KEY_GAME_ID),
                        requireArguments().getString(KEY_GAME_SLUG),
                        requireArguments().getString(KEY_GAME_NAME)
                    )
                    updateViewerCount(requireArguments().getInt(KEY_VIEWER_COUNT).takeIf { it != -1 })
                } else {
                    if (prefs.getBoolean(AppConstants.PLAYER_SPEEDBUTTON, true)) {
                        speed.visibility = View.VISIBLE
                        speed.setOnClickListener {
                    showController(force = true)
                    showSpeedDialog()
                }
                    }
                }
                if (videoType == VIDEO || videoType == CLIP) {
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.resolvedChannelLogo.collectLatest { logo ->
                                if (!logo.isNullOrBlank() &&
                                    !KickApiHelper.isDefaultProfilePicture(logo) &&
                                    requireArguments().getString(KEY_CHANNEL_LOGO) != logo
                                ) {
                                    requireArguments().putString(KEY_CHANNEL_LOGO, logo)
                                    updateChannelLogo(logo)
                                }
                            }
                        }
                    }
                }
                if (videoType == VIDEO) {
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.videoResult.collectLatest {
                                if (it != null) {
                                    hideOfflineOverlay()
                                    viewModel.qualities = emptyMap()
                                    viewModel.quality = null
                                    viewModel.updateQualities = true
                                    startVideo(it, viewModel.playbackPosition, true)
                                    viewModel.videoResult.value = null
                                }
                            }
                        }
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.videoUploadDate.collectLatest { date ->
                                if (!date.isNullOrBlank()) {
                                    chatFragment?.updateKickReplayStartTime(date)
                                }
                            }
                        }
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.videoError.collectLatest {
                                if (it != null) {
                                    playerLoading.buffering = false
                                    Toast.makeText(requireContext(), it, Toast.LENGTH_LONG).show()
                                    viewModel.videoError.value = null
                                }
                            }
                        }
                    }
                    offlineRetryButton.setOnClickListener {
                        hideOfflineOverlay()
                        playerLoading.buffering = true
                        viewModel.loadVideo(
                            networkLibrary = requireContext().prefs().getString(AppConstants.NETWORK_LIBRARY, "OkHttp"),
                            kickWebHeaders = KickApiHelper.getKickWebHeaders(requireContext()),
                            videoId = requireArguments().getString(KEY_VIDEO_ID),
                            videoSource = requireArguments().getString(KEY_VIDEO_SOURCE),
                            channelId = requireArguments().getString(KEY_CHANNEL_ID),
                            channelLogin = requireArguments().getString(KEY_CHANNEL_LOGIN),
                            playerType = prefs.getString(AppConstants.TOKEN_PLAYERTYPE_VIDEO, "channel_home_live"),
                            supportedCodecs = prefs.getString(AppConstants.TOKEN_SUPPORTED_CODECS, "av1,h265,h264"),
                            enableIntegrity = prefs.getBoolean(AppConstants.ENABLE_INTEGRITY, false),
                            videoUuid = requireArguments().getString(KEY_VIDEO_UUID),
                            vodId = requireArguments().getString(KEY_VOD_ID),
                            bypassNegativeCache = true,
                        )
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.vodPlaybackFailure.collectLatest { failure ->
                                if (failure != null) {
                                    val msgRes = when (failure) {
                                        is VodPlaybackFailure.NotCaptured,
                                        VodPlaybackFailure.Expired -> R.string.sub_vod_unavailable
                                        VodPlaybackFailure.Offline -> R.string.no_connection
                                        VodPlaybackFailure.BackendUnavailable,
                                        VodPlaybackFailure.Generic -> R.string.video_source_unavailable
                                    }
                                    val hasChannel = !requireArguments().getString(KEY_CHANNEL_ID).isNullOrBlank() ||
                                        !requireArguments().getString(KEY_CHANNEL_LOGIN).isNullOrBlank()
                                    showOfflineOverlay(
                                        messageResId = msgRes,
                                        showRetry = failure.canRetry,
                                        showChannel = hasChannel,
                                    )
                                }
                            }
                        }
                    }
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.savedPosition.collectLatest {
                                if (it != null) {
                                    playVideo((prefs.getString(AppConstants.TOKEN_SKIP_VIDEO_ACCESS_TOKEN, "2")?.toIntOrNull() ?: 2) <= 1, it)
                                    viewModel.savedPosition.value = null
                                }
                            }
                        }
                    }
                    if (requireContext().prefs().getBoolean(AppConstants.PLAYER_MENU_BOOKMARK, true)) {
                        viewLifecycleOwner.lifecycleScope.launch {
                            repeatOnLifecycle(Lifecycle.State.STARTED) {
                                viewModel.isBookmarked.collectLatest {
                                    if (it != null) {
                                        (childFragmentManager.findFragmentByTag("closeOnPip") as? PlayerSettingsDialog?)?.setBookmarkText(it)
                                        viewModel.isBookmarked.value = null
                                    }
                                }
                            }
                        }
                    }
                }
                if (videoType == CLIP) {
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.clipUrls.collectLatest { map ->
                                if (map != null) {
                                    val supportedCodecs = prefs.getString(AppConstants.TOKEN_SUPPORTED_CODECS, "av1,h265,h264")?.split(',') ?: emptyList()
                                    val filtered = map.filterNot {
                                        it.key.second?.substringBefore('.').let { codec ->
                                            (codec == "av01" && !supportedCodecs.contains("av1")) || ((codec == "hev1" || codec == "hvc1") && !supportedCodecs.contains("h265"))
                                        }
                                    }
                                    val hideCodecs = filtered.all {
                                        it.key.second?.substringBefore('.').let { codec ->
                                            codec == "avc1" || codec == "mp4a" || codec.isNullOrBlank()
                                        }
                                    }
                                    val map = mutableMapOf<String, Pair<String, String?>>()
                                    filtered.forEach {
                                        val quality = it.key.first.let { quality ->
                                            val quality = if (quality == "source") {
                                                getString(R.string.source)
                                            } else {
                                                quality
                                            }
                                            if (hideCodecs) {
                                                quality
                                            } else {
                                                val codec = it.key.second?.substringBefore('.').let { codec ->
                                                    when {
                                                        codec == "av01" -> "AV1"
                                                        codec == "hev1" || codec == "hvc1" -> "H.265"
                                                        codec == "avc1" || codec.isNullOrBlank() -> "H.264"
                                                        else -> it
                                                    }
                                                }
                                                "$quality $codec"
                                            }
                                        }
                                        map[it.key.first] = Pair(quality, it.value)
                                    }
                                    map.put(AUDIO_ONLY_QUALITY, Pair(getString(R.string.audio_only), null))
                                    viewModel.qualities = map.toList()
                                        .sortedByDescending {
                                            it.first.substringAfter("p", "").takeWhile { it.isDigit() }.toIntOrNull()
                                        }
                                        .sortedByDescending {
                                            it.first.substringBefore("p", "").takeWhile { it.isDigit() }.toIntOrNull()
                                        }
                                        .sortedByDescending {
                                            it.first == "source"
                                        }
                                        .toMap()
                                    setDefaultQuality()
                                    changePlayerMode()
                                    val quality = viewModel.qualities.entries.find { it.key == viewModel.quality }
                                    val targetUrl = quality?.value?.second ?: viewModel.qualities.values.firstOrNull()?.second
                                    if (!targetUrl.isNullOrBlank() && (currentPlaybackUrl() == null || (targetUrl != currentPlaybackUrl() && targetUrl != requireArguments().getString(KEY_URL)))) {
                                        activePlaybackUrl = targetUrl
                                        startClip(targetUrl)
                                    }
                                    viewModel.clipUrls.value = null
                                }
                            }
                        }
                    }
                    val videoId = requireArguments().getString(KEY_VIDEO_ID)
                    if (!videoId.isNullOrBlank()) {
                        binding.watchVideo.visibility = View.VISIBLE
                        binding.watchVideo.setOnClickListener {
                            viewLifecycleOwner.lifecycleScope.launch {
                                val vodOffsetSeconds = requireArguments().getInt(KEY_VOD_OFFSET).takeIf { it != -1 }
                                val currentPos = getCurrentPosition() ?: 0L
                                val clipDurationMs = requireArguments().getDouble(KEY_DURATION, 0.0).takeIf { it > 0.0 }?.let { (it * 1000.0).toLong() }
                                val offset = vodOffsetSeconds?.let { sec ->
                                    val baseOffsetMs = sec.toLong() * 1000L
                                    if (clipDurationMs != null && currentPos >= clipDurationMs - 2000L) {
                                        baseOffsetMs
                                    } else {
                                        baseOffsetMs + currentPos
                                    }
                                } ?: 0L

                                val clipStartTimeStr = requireArguments().getString(KEY_CLIP_REPLAY_START_TIME)
                                    ?: requireArguments().getString(KEY_UPLOAD_DATE)
                                val vodStartTime = if (!clipStartTimeStr.isNullOrBlank() && vodOffsetSeconds != null) {
                                    val clipStartMs = KickApiHelper.parseIso8601DateUTC(clipStartTimeStr)
                                    if (clipStartMs != null && clipStartMs > 0L) {
                                        val vodStartMs = clipStartMs - (vodOffsetSeconds.toLong() * 1000L)
                                        runCatching { java.time.Instant.ofEpochMilli(vodStartMs).toString() }.getOrDefault(clipStartTimeStr)
                                    } else {
                                        clipStartTimeStr
                                    }
                                } else {
                                    clipStartTimeStr
                                }

                                (requireActivity() as MainActivity).startVideo(
                                    Video(
                                        id = videoId,
                                        source = requireArguments().getString(KEY_VIDEO_SOURCE) ?: AppConstants.KICK,
                                        channelId = requireArguments().getString(KEY_CHANNEL_ID),
                                        channelLogin = requireArguments().getString(KEY_CHANNEL_LOGIN),
                                        channelName = requireArguments().getString(KEY_CHANNEL_NAME),
                                        title = requireArguments().getString(KEY_TITLE),
                                        uploadDate = vodStartTime,
                                        profileImageUrl = requireArguments().getString(KEY_PROFILE_IMAGE_URL),
                                        animatedPreviewURL = requireArguments().getString(KEY_VIDEO_ANIMATED_PREVIEW),
                                        gameId = requireArguments().getString(KEY_GAME_ID),
                                        gameSlug = requireArguments().getString(KEY_GAME_SLUG),
                                        gameName = requireArguments().getString(KEY_GAME_NAME),
                                        uuid = videoId,
                                        vodId = requireArguments().getString(KEY_VOD_ID) ?: videoId,
                                    ),
                                    offset,
                                    true
                                )
                            }
                        }
                    }
                } else {
                    if (prefs.getBoolean(AppConstants.PLAYER_SLEEP, false)) {
                        sleepTimer.visibility = View.VISIBLE
                        sleepTimer.setOnClickListener { showSleepTimerDialog() }
                    }
                }
                if (videoType == OFFLINE_VIDEO) {
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.savedOfflineVideoPosition.collectLatest {
                                if (it != null) {
                                    val url = requireArguments().getString(KEY_URL)
                                    viewModel.qualities = mapOf(
                                        "source" to Pair(getString(R.string.source), url),
                                        AUDIO_ONLY_QUALITY to Pair(getString(R.string.audio_only), null)
                                    )
                                    setDefaultQuality()
                                    changePlayerMode()
                                    startOfflineVideo(url, it)
                                    viewModel.savedOfflineVideoPosition.value = null
                                }
                            }
                        }
                    }
                } else {
                    quality.isEnabled = false
                    quality.setColorFilter(Color.GRAY)
                    download.isEnabled = false
                    download.setColorFilter(Color.GRAY)
                    audioOnly.isEnabled = false
                    audioOnly.setColorFilter(Color.GRAY)
                    viewLifecycleOwner.lifecycleScope.launch {
                        repeatOnLifecycle(Lifecycle.State.STARTED) {
                            viewModel.loaded.collectLatest {
                                if (it) {
                                    quality.isEnabled = true
                                    quality.setColorFilter(Color.WHITE)
                                    download.isEnabled = true
                                    download.setColorFilter(Color.WHITE)
                                    audioOnly.isEnabled = true
                                    audioOnly.setColorFilter(Color.WHITE)
                                    setQualityText()
                                }
                            }
                        }
                    }
                    if (prefs.getBoolean(AppConstants.PLAYER_DOWNLOAD, false)) {
                        download.visibility = View.VISIBLE
                        download.setOnClickListener { showDownloadDialog() }
                    }
                    val setting = prefs.getString(AppConstants.UI_FOLLOW_BUTTON, "0")?.toIntOrNull() ?: 0
                    if (prefs.getBoolean(AppConstants.PLAYER_FOLLOW, true) && (setting == 0 || setting == 1)) {
                        follow.visibility = View.VISIBLE
                        val executeSaveFollow = { kickFollow: Boolean ->
                            viewModel.saveFollowChannel(
                                requireContext().tokenPrefs().getString(AppConstants.USER_ID, null),
                                requireArguments().getString(KEY_CHANNEL_ID),
                                requireArguments().getString(KEY_CHANNEL_LOGIN),
                                requireArguments().getString(KEY_CHANNEL_NAME),
                                setting,
                                false,
                                requireArguments().getString(KEY_STARTED_AT),
                                requireContext().prefs().getString(AppConstants.NETWORK_LIBRARY, "OkHttp"),
                                KickApiHelper.getKickWebHeaders(requireContext(), true),
                                requireContext().prefs().getBoolean(AppConstants.ENABLE_INTEGRITY, false),
                                kickFollow = kickFollow,
                                channelLogo = requireArguments().getString(KEY_CHANNEL_LOGO),
                            )
                        }
                        val myUsername = requireContext().tokenPrefs().getString(AppConstants.USERNAME, null)?.trim()
                        val channelLoginArg = requireArguments().getString(KEY_CHANNEL_LOGIN)?.trim()
                        val channelNameArg = requireArguments().getString(KEY_CHANNEL_NAME)?.trim()
                        val isOwnChannel = !myUsername.isNullOrBlank() && (
                            channelLoginArg?.equals(myUsername, ignoreCase = true) == true ||
                            channelNameArg?.equals(myUsername, ignoreCase = true) == true
                        )
                        val showFollowChoiceBottomSheet = {
                            childFragmentManager.setFragmentResultListener(FollowChannelBottomSheet.REQUEST_KEY, viewLifecycleOwner) { _, bundle ->
                                val kickFollow = bundle.getBoolean(FollowChannelBottomSheet.RESULT_KICK_FOLLOW, true)
                                executeSaveFollow(kickFollow)
                            }
                            FollowChannelBottomSheet.newInstance(displayName, isOwnChannel).show(childFragmentManager, "follow_sheet")
                        }
                        follow.setOnClickListener {
                            viewModel.isFollowing.value?.let {
                                val kickFollow = com.xtrakick.app.util.AuthStateHelper.isKickLoggedIn(requireContext())
                                if (it) {
                                    requireContext().getAlertDialogBuilder()
                                        .setMessage(getString(R.string.unfollow_channel, displayName))
                                        .setNegativeButton(getString(R.string.no), null)
                                        .setPositiveButton(getString(R.string.yes)) { _, _ ->
                                            viewModel.deleteFollowChannel(
                                                requireContext().tokenPrefs().getString(AppConstants.USER_ID, null),
                                                requireArguments().getString(KEY_CHANNEL_ID),
                                                requireArguments().getString(KEY_CHANNEL_LOGIN),
                                                setting,
                                                requireContext().prefs().getString(AppConstants.NETWORK_LIBRARY, "OkHttp"),
                                                KickApiHelper.getKickWebHeaders(requireContext(), true),
                                                requireContext().prefs().getBoolean(AppConstants.ENABLE_INTEGRITY, false),
                                                kickFollow = kickFollow,
                                            )
                                        }
                                        .show()
                                } else {
                                    val isKickLoggedIn = com.xtrakick.app.util.AuthStateHelper.isKickLoggedIn(requireContext())
                                    val isRemembered = prefs.getBoolean(AppConstants.FOLLOW_MODE_REMEMBERED, false)
                                    if (isOwnChannel) {
                                        executeSaveFollow(false)
                                        Toast.makeText(requireContext(), R.string.following_own_channel_locally, Toast.LENGTH_SHORT).show()
                                    } else if (!isKickLoggedIn) {
                                        executeSaveFollow(false)
                                    } else if (isRemembered) {
                                        executeSaveFollow(prefs.getString(AppConstants.UI_FOLLOW_BUTTON, "0") == "0")
                                    } else {
                                        showFollowChoiceBottomSheet()
                                    }
                                }
                            }
                        }
                        follow.setOnLongClickListener {
                            if (com.xtrakick.app.util.AuthStateHelper.isKickLoggedIn(requireContext()) && viewModel.isFollowing.value != true) {
                                showFollowChoiceBottomSheet()
                                true
                            } else false
                        }
                        viewLifecycleOwner.lifecycleScope.launch {
                            repeatOnLifecycle(Lifecycle.State.STARTED) {
                                viewModel.isFollowing.collectLatest {
                                    if (it != null) {
                                        val wasFollowing = follow.tag as? Boolean
                                        follow.tag = it
                                        follow.contentDescription = getString(if (it) R.string.unfollow else R.string.follow)
                                        updateChatOnlyInfo()
                                        if (viewModel.followSyncing.value) return@collectLatest
                                        if (it) {
                                            follow.setImageResource(R.drawable.baseline_favorite_black_24)
                                            if (wasFollowing == false) {
                                                follow.animate().cancel()
                                                follow.scaleX = 0.8f
                                                follow.scaleY = 0.8f
                                                follow.animate()
                                                    .scaleX(1.22f)
                                                    .scaleY(1.22f)
                                                    .setDuration(120L)
                                                    .setInterpolator(DecelerateInterpolator())
                                                    .withEndAction {
                                                        follow.animate().scaleX(1f).scaleY(1f).setDuration(100L).start()
                                                    }
                                                    .start()
                                            }
                                        } else {
                                            follow.setImageResource(R.drawable.baseline_favorite_border_black_24)
                                        }
                                    }
                                }
                            }
                        }
                        viewLifecycleOwner.lifecycleScope.launch {
                            repeatOnLifecycle(Lifecycle.State.STARTED) {
                                viewModel.followSyncing.collectLatest { syncing ->
                                    if (syncing) {
                                        startFollowSpin(follow)
                                        follow.setImageResource(R.drawable.ic_follow_sync_24)
                                    } else {
                                        follow.clearAnimation()
                                        follow.setImageResource(
                                            if (viewModel.isFollowing.value == true) R.drawable.baseline_favorite_black_24
                                            else R.drawable.baseline_favorite_border_black_24
                                        )
                                    }
                                    updateChatOnlyInfo()
                                }
                            }
                        }
                        viewLifecycleOwner.lifecycleScope.launch {
                            repeatOnLifecycle(Lifecycle.State.STARTED) {
                                viewModel.followsChanged.collectLatest {
                                    refreshFollowStatus()
                                }
                            }
                        }
                        viewLifecycleOwner.lifecycleScope.launch {
                            repeatOnLifecycle(Lifecycle.State.STARTED) {
                                AuthStateHelper.authStateChanged.collectLatest { loggedIn ->
                                    val chatBarToggleEnabled = prefs.getBoolean(AppConstants.PLAYER_CHATBARTOGGLE, false) && !prefs.getBoolean(AppConstants.CHAT_DISABLE, false)
                                    toggleChatInput.isVisible = loggedIn && chatBarToggleEnabled
                                    refreshFollowStatus()
                                }
                            }
                        }
                        viewLifecycleOwner.lifecycleScope.launch {
                            repeatOnLifecycle(Lifecycle.State.STARTED) {
                                viewModel.follow.collectLatest { pair ->
                                    if (pair != null) {
                                        val errorMessage = pair.second
                                        if (errorMessage != null) {
                                            Toast.makeText(requireContext(), errorMessage, Toast.LENGTH_SHORT).show()
                                        } else if (pair.first && !NotificationPermissionHelper.hasPermission(requireContext())) {
                                            (activity as? MainActivity)?.requestNotificationPermissionWithPrimer()
                                        }
                                        viewModel.follow.value = null
                                    }
                                }
                            }
                        }
                    }
                }
            }
            val currentChatFragment = (childFragmentManager.findFragmentById(R.id.chatFragmentContainer) as? ChatFragment)
            if (currentChatFragment != null && videoType != CLIP) {
                chatFragment = currentChatFragment
            } else {
                val fragment = when (videoType) {
                    STREAM -> ChatFragment.newInstance(
                        requireArguments().getString(KEY_CHANNEL_ID),
                        requireArguments().getString(KEY_CHANNEL_LOGIN),
                        requireArguments().getString(KEY_CHANNEL_NAME),
                        requireArguments().getString(KEY_STREAM_ID),
                        requireArguments().getString(KEY_STREAM_SOURCE)
                    )
                    VIDEO -> {
                        val initialOffsetMs = requireArguments().getLong(KEY_OFFSET).takeIf { it > 0L }
                        ChatFragment.newInstance(
                            channelId = requireArguments().getString(KEY_CHANNEL_ID),
                            channelLogin = requireArguments().getString(KEY_CHANNEL_LOGIN),
                            videoId = requireArguments().getString(KEY_VIDEO_ID),
                            startTime = initialOffsetMs?.let { (it / 1000L).toInt() } ?: 0,
                            suppressReplayUnavailable = requireArguments().getString(KEY_VIDEO_SOURCE).equals(AppConstants.KICK, true),
                            kickReplayFallback = requireArguments().getString(KEY_VIDEO_SOURCE).equals(AppConstants.KICK, true),
                            kickReplayStartTime = requireArguments().getString(KEY_UPLOAD_DATE),
                            kickReplayUrl = activePlaybackUrl ?: requireArguments().getString(KEY_URL),
                            source = requireArguments().getString(KEY_VIDEO_SOURCE)
                        )
                    }
                    CLIP -> run {
                        val clipUrl = requireArguments().getString(KEY_URL)
                        val isKickClip = requireArguments().getString(KEY_VIDEO_SOURCE).equals(AppConstants.KICK, true) ||
                                clipUrl?.contains("clips.kick.com", ignoreCase = true) == true ||
                                clipUrl?.contains("kick.com", ignoreCase = true) == true
                        ChatFragment.newInstance(
                            requireArguments().getString(KEY_CHANNEL_ID),
                            requireArguments().getString(KEY_CHANNEL_LOGIN),
                            requireArguments().getString(KEY_VIDEO_ID),
                            requireArguments().getInt(KEY_VOD_OFFSET).takeIf { it != -1 },
                            isKickClip,
                            isKickClip,
                            requireArguments().getString(KEY_CLIP_REPLAY_START_TIME) ?: requireArguments().getString(KEY_UPLOAD_DATE),
                            clipUrl,
                            source = requireArguments().getString(KEY_VIDEO_SOURCE) ?: AppConstants.KICK,
                            isClipReplay = true
                        )
                    }
                    OFFLINE_VIDEO -> ChatFragment.newLocalInstance(
                        requireArguments().getString(KEY_CHANNEL_ID),
                        requireArguments().getString(KEY_CHANNEL_LOGIN),
                        requireArguments().getString(KEY_CHAT_URL),
                        requireArguments().getInt(KEY_OFFLINE_CHAT_START_TIME, -1).takeIf { it != -1 },
                        requireArguments().getString(KEY_VIDEO_SOURCE)
                    )
                    else -> null
                }
                if (fragment != null) {
                    childFragmentManager.beginTransaction().replace(R.id.chatFragmentContainer, fragment).commit()
                }
                chatFragment = fragment
            }
            chatFragment?.onScrollActivity = { onScrollActivity() }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                networkMonitor.networkType.collect { type ->
                    onNetworkTypeChanged(type)
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun initLayout() {
        with(binding) {
            playerLayout.isMinimized = !isMaximized
            if (isPortrait) {
                requireActivity().window.decorView.setOnSystemUiVisibilityChangeListener(null)
                showStatusBar()
                chatProgressAnimator?.cancel()
                playerLayout.translationX = 0f
                chatLayout.translationX = 0f
                playerLayout.updateLayoutParams<FrameLayout.LayoutParams> {
                    width = ViewGroup.LayoutParams.MATCH_PARENT
                    height = ViewGroup.LayoutParams.MATCH_PARENT
                    marginEnd = 0
                }
                chatLayout.updateLayoutParams<FrameLayout.LayoutParams> {
                    width = ViewGroup.LayoutParams.MATCH_PARENT
                    height = ViewGroup.LayoutParams.MATCH_PARENT
                    gravity = Gravity.BOTTOM
                }
                chatLayout.visibility = if (isMaximized) View.VISIBLE else View.GONE
                // Rotations land here without going through applyChatOpenProgress:
                // match emote animation state to the final visibility.
                if (isMaximized) {
                    activeChatFragment()?.unfreezeEmoteAnimations()
                } else {
                    activeChatFragment()?.freezeEmoteAnimations()
                }
                aspectRatioFrameLayout.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                if (videoZoomFillMode) {
                    aspectRatioFrameLayout.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                }
                aspectRatioFrameLayout.updateLayoutParams<FrameLayout.LayoutParams> {
                    gravity = Gravity.NO_GRAVITY
                }
                playerLayout.isPortrait = true
                chatLayout.isPortrait = true
                with(playerControls) {
                    if (prefs.getBoolean(AppConstants.PLAYER_FULLSCREEN, true)) {
                        fullscreen.visibility = View.VISIBLE
                        fullscreen.setImageResource(R.drawable.baseline_fullscreen_black_24)
                        fullscreen.contentDescription = getString(R.string.fullscreen)
                        fullscreen.setOnClickListener {
                            requireActivity().requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                        }
                    }
                    aspectRatio.visibility = View.GONE
                    toggleChat.visibility = View.GONE
                    if (prefs.getBoolean(AppConstants.PLAYER_SHOW_LATENCY, true) && !latencyText.text.isNullOrBlank()) {
                        latencyLayout.visibility = View.VISIBLE
                    } else {
                        latencyLayout.visibility = View.GONE
                    }
                    updateChannelName(
                        requireArguments().getString(KEY_CHANNEL_LOGIN),
                        requireArguments().getString(KEY_CHANNEL_NAME)
                    )
                }
            } else {
                requireActivity().window.decorView.setOnSystemUiVisibilityChangeListener {
                    if (!isKeyboardShown && isMaximized && activity != null) {
                        hideStatusBar()
                    }
                }
                if (isMaximized) {
                    hideStatusBar()
                    // After rotate while maximized (e.g. leave portrait PiP restore into landscape),
                    // always rebuild landscape chat from the user preference — not the temporary
                    // hideChatLayout() state used while minimized.
                    restoreLandscapeChatIfNeeded()
                } else {
                    showStatusBar()
                    chatProgressAnimator?.cancel()
                    playerLayout.translationX = 0f
                    chatLayout.translationX = 0f
                    playerLayout.updateLayoutParams<FrameLayout.LayoutParams> {
                        width = ViewGroup.LayoutParams.MATCH_PARENT
                        height = ViewGroup.LayoutParams.MATCH_PARENT
                        marginEnd = 0
                    }
                    chatLayout.updateLayoutParams<FrameLayout.LayoutParams> {
                        width = chatWidthLandscape
                        height = ViewGroup.LayoutParams.MATCH_PARENT
                        gravity = Gravity.END
                    }
                    activeChatFragment()?.freezeEmoteAnimations()
                    chatLayout.visibility = View.GONE
                }
                aspectRatioFrameLayout.resizeMode = if (isMaximized) resizeMode else AspectRatioFrameLayout.RESIZE_MODE_FIT
                if (videoZoomFillMode) {
                    aspectRatioFrameLayout.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                }
                aspectRatioFrameLayout.updateLayoutParams<FrameLayout.LayoutParams> {
                    gravity = Gravity.CENTER
                }
                playerLayout.isPortrait = false
                chatLayout.isPortrait = false
                with(playerControls) {
                    if (prefs.getBoolean(AppConstants.PLAYER_FULLSCREEN, true)) {
                        fullscreen.visibility = View.VISIBLE
                        fullscreen.setImageResource(R.drawable.baseline_fullscreen_exit_black_24)
                        fullscreen.contentDescription = getString(R.string.exit_fullscreen)
                        fullscreen.setOnClickListener {
                            requireActivity().requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                            requireActivity().requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                        }
                    }
                    if (prefs.getBoolean(AppConstants.PLAYER_ASPECT, true)) {
                        aspectRatio.visibility = View.VISIBLE
                        aspectRatio.setOnClickListener { setResizeMode() }
                    }
                    if (prefs.getBoolean(AppConstants.PLAYER_CHATTOGGLE, true) && !prefs.getBoolean(AppConstants.CHAT_DISABLE, false)) {
                        toggleChat.visibility = View.VISIBLE
                        if (isChatOpen) {
                            toggleChat.setImageResource(R.drawable.baseline_speaker_notes_off_black_24)
                            toggleChat.setOnClickListener { hideChat() }
                        } else {
                            toggleChat.setImageResource(R.drawable.baseline_speaker_notes_black_24)
                            toggleChat.setOnClickListener { showChat() }
                        }
                    }
                    if (prefs.getBoolean(AppConstants.PLAYER_SHOW_LATENCY, true) && !latencyText.text.isNullOrBlank()) {
                        latencyLayout.visibility = View.VISIBLE
                    }
                    updateViewerCount(lastViewerCount)
                }
            }
            if (!isMaximized) {
                val (minimizedScaleX, minimizedScaleY) = getScaleValues()
                slidingLayout.scaleX = minimizedScaleX
                slidingLayout.scaleY = minimizedScaleY
                slidingLayout.doOnPreDraw {
                    val (minimizedScaleX, minimizedScaleY) = getScaleValues()
                    val (x, y) = getMinimizedTranslation(minimizedScaleX, minimizedScaleY)
                    slidingLayout.translationX = x
                    slidingLayout.translationY = y
                }
            }
        }
        updateChatOnlyLayout(restoreVideoLayout = false)
    }

    protected fun updateChatOnlyLayout(restoreVideoLayout: Boolean = true) {
        val binding = _binding ?: return
        val wasChatOnly = binding.chatOnlyHeader.isVisible
        val chatOnly = viewModel.quality == CHAT_ONLY_QUALITY && isMaximized
        binding.chatOnlyHeader.isVisible = chatOnly
        binding.chatOnlyDivider.isVisible = chatOnly
        binding.playerLayout.isVisible = !chatOnly
        if (chatOnly) {
            if (chatOnlyPositionMs == null) startChatOnlyClock()
            chatProgressAnimator?.cancel()
            activeChatFragment()?.unfreezeEmoteAnimations()
            binding.chatLayout.isPortrait = false
            binding.chatLayout.translationX = 0f
            binding.chatLayout.isVisible = true
            binding.chatLayout.updateLayoutParams<FrameLayout.LayoutParams> {
                width = ViewGroup.LayoutParams.MATCH_PARENT
                height = ViewGroup.LayoutParams.MATCH_PARENT
                gravity = Gravity.NO_GRAVITY
            }
            binding.chatOnlyChannel.text = arguments?.getString(KEY_CHANNEL_NAME)
                ?: arguments?.getString(KEY_CHANNEL_LOGIN)
            binding.chatOnlyWatch.setOnClickListener {
                exitChatOnly()
            }
            binding.chatOnlyHeader.onDrag = { distance ->
                binding.chatLinearLayout.animate().cancel()
                binding.chatLinearLayout.translationY = (distance * 0.5f).coerceAtMost(96 * resources.displayMetrics.density)
            }
            binding.chatOnlyHeader.onRelease = { complete ->
                if (complete) exitChatOnly() else {
                    binding.chatLinearLayout.animate().translationY(0f).setDuration(180).start()
                }
            }
            binding.chatOnlySettings.setOnClickListener { binding.playerControls.quality.performClick() }
            binding.chatOnlyChannel.setOnClickListener { binding.playerControls.channel.performClick() }
            binding.chatOnlyCategory.setOnClickListener { binding.playerControls.category.performClick() }
            binding.chatOnlyViewers.setOnClickListener {
                if (prefs.getBoolean(AppConstants.PLAYER_VIEWERLIST, true)) showViewerList()
            }
            binding.chatOnlyFollow.setOnClickListener { binding.playerControls.follow.performClick() }
            binding.chatOnlyFollow.setOnLongClickListener { binding.playerControls.follow.performLongClick() }
            binding.chatOnlyMenu.setOnClickListener { binding.playerControls.menu.performClick() }
            updateChatOnlyInfo()
        } else if (wasChatOnly && restoreVideoLayout) {
            binding.chatOnlyUptime.stop()
            initLayout()
        }
    }

    private fun exitChatOnly() {
        val binding = _binding ?: return
        binding.chatLinearLayout.animate().cancel()
        changeQuality(viewModel.previousQuality?.takeUnless { it == CHAT_ONLY_QUALITY || it == AUDIO_ONLY_QUALITY } ?: AUTO_QUALITY)
        binding.chatLinearLayout.animate().translationY(0f).setDuration(220).start()
        binding.playerLayout.alpha = 0f
        binding.playerLayout.animate().alpha(1f).setDuration(220).start()
    }

    private fun updateChatOnlyInfo() {
        val binding = _binding ?: return
        if (!binding.chatOnlyHeader.isVisible) return
        val controls = binding.playerControls
        binding.chatOnlyTitle.text = controls.title.text
        binding.chatOnlyTitle.isVisible = controls.title.isVisible && !controls.title.text.isNullOrBlank()
        binding.chatOnlyCategory.text = controls.category.text
        binding.chatOnlyCategory.isVisible = controls.category.isVisible && !controls.category.text.isNullOrBlank()
        val count = lastViewerCount ?: viewModel.stream.value?.viewerCount
        binding.chatOnlyViewers.isVisible = count != null
        binding.chatOnlyViewers.text = count?.let {
            resources.getQuantityString(R.plurals.viewers, it, KickApiHelper.formatCount(it, prefs.getBoolean(AppConstants.UI_TRUNCATEVIEWCOUNT, true)))
        }
        binding.chatOnlyUptime.visibility = if (controls.uptimeLayout.isVisible) View.VISIBLE else View.INVISIBLE
        if (controls.uptimeLayout.isVisible) {
            binding.chatOnlyUptime.base = controls.uptimeTimer.base
            binding.chatOnlyUptime.start()
        } else binding.chatOnlyUptime.stop()
        binding.chatOnlyFollow.isVisible = controls.follow.isVisible
        if (viewModel.followSyncing.value) {
            binding.chatOnlyFollow.setImageResource(R.drawable.ic_follow_sync_24)
            startFollowSpin(binding.chatOnlyFollow)
        } else {
            binding.chatOnlyFollow.clearAnimation()
            binding.chatOnlyFollow.setImageResource(
                if (viewModel.isFollowing.value == true) R.drawable.baseline_favorite_black_24 else R.drawable.baseline_favorite_border_black_24
            )
        }
    }

    private fun startFollowSpin(view: View) {
        view.clearAnimation()
        val spin = RotateAnimation(0f, -360f, RotateAnimation.RELATIVE_TO_SELF, 0.5f, RotateAnimation.RELATIVE_TO_SELF, 0.5f)
        spin.duration = 1000L
        spin.interpolator = LinearInterpolator()
        spin.repeatCount = Animation.INFINITE
        view.startAnimation(spin)
    }

    fun setResizeMode() {
        resizeMode = (resizeMode + 1).let { if (it < 5) it else 0 }
        if (isVideoZoomActive()) {
            resetVideoZoom(showIndicator = false)
        }
        binding.aspectRatioFrameLayout.resizeMode = resizeMode
        prefs.edit { putInt(AppConstants.ASPECT_RATIO_LANDSCAPE, resizeMode) }
    }

    fun showSleepTimerDialog() {
        if (requireContext().prefs().getBoolean(AppConstants.SLEEP_TIMER_USE_TIME_PICKER, false)) {
            if (((activity as? MainActivity)?.getSleepTimerTimeLeft() ?: 0) > 0L) {
                requireContext().getAlertDialogBuilder()
                    .setMessage(getString(R.string.stop_sleep_timer_message))
                    .setPositiveButton(getString(R.string.yes)) { _, _ ->
                        onSleepTimerChanged(-1L, 0, 0)
                    }
                    .setNegativeButton(getString(R.string.no), null)
                    .show()
            } else {
                val savedValue = requireContext().prefs().getInt(AppConstants.SLEEP_TIMER_TIME, 15)
                val picker = MaterialTimePicker.Builder()
                    .setTimeFormat(if (DateFormat.is24HourFormat(requireContext())) TimeFormat.CLOCK_24H else TimeFormat.CLOCK_12H)
                    .setInputMode(MaterialTimePicker.INPUT_MODE_CLOCK)
                    .setHour(savedValue / 60)
                    .setMinute(savedValue % 60)
                    .build()
                picker.addOnPositiveButtonClickListener {
                    val minutes = KickApiHelper.getMinutesLeft(picker.hour, picker.minute)
                    onSleepTimerChanged(minutes * 60_000L, minutes / 60, minutes % 60)
                    requireContext().prefs().edit {
                        putInt(AppConstants.SLEEP_TIMER_TIME, picker.hour * 60 + picker.minute)
                    }
                }
                picker.show(childFragmentManager, null)
            }
        } else {
            SleepTimerDialog.newInstance((activity as? MainActivity)?.getSleepTimerTimeLeft() ?: 0).show(childFragmentManager, null)
        }
    }

    open fun resolveQualityDialogItems(): List<String> {
        return viewModel.qualities.values.map { it.first }
    }

    fun showQualityDialog() {
        if (videoType == STREAM && !viewModel.qualities.containsKey(CHAT_ONLY_QUALITY)) {
            viewModel.qualities = viewModel.qualities + (CHAT_ONLY_QUALITY to (getString(R.string.chat_only) to null))
        }
        if (viewModel.qualities.isNotEmpty()) {
            RadioButtonDialogFragment.newInstance(
                requestCode = REQUEST_CODE_QUALITY,
                labels = resolveQualityDialogItems(),
                tags = null,
                checkedIndex = viewModel.qualities.keys.indexOf(viewModel.quality),
                allowReselect = true
            ).show(childFragmentManager, "closeOnPip")
        }
    }

    fun showSpeedDialog() {
        val speed = getCurrentSpeed()
        if (speed != null) {
            val speedList = prefs.getString(AppConstants.PLAYER_SPEED_LIST, "0.25\n0.5\n0.75\n1.0\n1.25\n1.5\n1.75\n2.0\n3.0\n4.0\n8.0")?.split("\n")
            if (speedList != null) {
                RadioButtonDialogFragment.newInstance(
                    REQUEST_CODE_SPEED,
                    speedList,
                    null,
                    speedList.indexOf(speed.toString())
                ).show(childFragmentManager, "closeOnPip")
            }
        }
    }

    fun showVolumeDialog() {
        PlayerVolumeDialog.newInstance(getCurrentVolume()).show(childFragmentManager, "closeOnPip")
    }

    fun showViewerList() {
        val cid = requireArguments().getString(KEY_CHANNEL_ID) ?: viewModel.stream.value?.channelId
        val login = requireArguments().getString(KEY_CHANNEL_LOGIN) ?: viewModel.stream.value?.channelLogin ?: requireArguments().getString(KEY_CHANNEL_NAME)
        val name = requireArguments().getString(KEY_CHANNEL_NAME) ?: viewModel.stream.value?.channelName ?: login
        PlayerViewerListDialog.newInstance(
            channelId = cid,
            channelLogin = login,
            channelName = name,
        ).show(childFragmentManager, "closeOnPip")
    }

    fun toggleChatBar() {
        with(binding) {
            val messageView = requireView().findViewById<View>(R.id.messageView)
            val guestPrompt = requireView().findViewById<View>(R.id.guestLoginPromptView)
            val isGuest = !AuthStateHelper.isKickLoggedIn(requireContext())
            val targetView = if (isGuest) guestPrompt else messageView
            if (targetView != null) {
                if (targetView.isVisible) {
                    if (!isGuest) {
                        (requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(chatLayout.windowToken, 0)
                        chatLayout.clearFocus()
                        if (videoType == STREAM && chatFragment?.emoteMenuIsVisible() == true) {
                            chatFragment?.toggleEmoteMenu(false)
                        }
                    }
                    targetView.visibility = View.GONE
                    prefs.edit { putBoolean(AppConstants.KEY_CHAT_BAR_VISIBLE, false) }
                } else {
                    targetView.visibility = View.VISIBLE
                    prefs.edit { putBoolean(AppConstants.KEY_CHAT_BAR_VISIBLE, true) }
                }
                chatFragment?.onChatBarVisibilityChanged()
            } else {
                val current = prefs.getBoolean(AppConstants.KEY_CHAT_BAR_VISIBLE, true)
                prefs.edit { putBoolean(AppConstants.KEY_CHAT_BAR_VISIBLE, !current) }
            }
        }
    }

    fun hideChat() {
        settleChatOpen(open = false, animate = true)
    }

    fun showChat() {
        settleChatOpen(open = true, animate = true)
    }

    private fun hideChatLayout() {
        // Visual-only hide (minimize / system PiP). Does not change isChatOpen / prefs.
        applyChatOpenProgress(0f, finalize = true)
    }

    private fun settleChatOpen(open: Boolean, animate: Boolean) {
        isChatOpen = open
        prefs.edit { putBoolean(AppConstants.KEY_CHAT_OPENED, open) }
        updateChatToggleButton(open)
        if (animate) {
            animateChatOpenProgressTo(if (open) 1f else 0f)
        } else {
            applyChatOpenProgress(if (open) 1f else 0f, finalize = true)
        }
        if (open) {
            scrollChatToBottomIfFollowing()
        }
    }

    /** User preference for landscape chat (not the temporary hide used by minimize/PiP). */
    private fun shouldShowLandscapeChat() =
        prefs.getBoolean(AppConstants.KEY_CHAT_OPENED, true) && !prefs.getBoolean(AppConstants.CHAT_DISABLE, false)

    private fun ensureChatWidthLandscape() {
        val metrics = resources.displayMetrics
        val screenWidth = max(metrics.widthPixels, metrics.heightPixels)
        var percent = prefs.getInt(AppConstants.LANDSCAPE_CHAT_WIDTH, 30)
        if (percent > 100) {
            // Legacy raw pixel migration: convert old pixel value to percentage
            percent = ((percent * 100f) / screenWidth).roundToInt().coerceIn(10, 80)
            prefs.edit { putInt(AppConstants.LANDSCAPE_CHAT_WIDTH, percent) }
        } else if (percent <= 0) {
            percent = 30
        }
        chatWidthLandscape = (screenWidth * (percent / 100f)).roundToInt()
    }

    private fun restoreLandscapeChatIfNeeded(onlyIfChanged: Boolean = false) {
        if (!isAdded || _binding == null || isPortrait) return
        val open = shouldShowLandscapeChat()
        if (onlyIfChanged && open == isChatOpen) return
        isChatOpen = open
        ensureChatWidthLandscape()
        updateChatToggleButton(open)
        applyChatOpenProgress(if (open) 1f else 0f, finalize = true)
        if (open) scrollChatToBottomIfFollowing()
    }

    private fun updateChatToggleButton(open: Boolean) {
        if (!prefs.getBoolean(AppConstants.PLAYER_CHATTOGGLE, true) || prefs.getBoolean(AppConstants.CHAT_DISABLE, false)) {
            return
        }
        if (!isAdded || _binding == null || isPortrait) {
            return
        }
        binding.playerControls.toggleChat.apply {
            visibility = View.VISIBLE
            if (open) {
                setImageResource(R.drawable.baseline_speaker_notes_off_black_24)
                setOnClickListener { hideChat() }
            } else {
                setImageResource(R.drawable.baseline_speaker_notes_black_24)
                setOnClickListener { showChat() }
            }
        }
    }

    private fun scrollChatToBottomIfFollowing() {
        if (!isAdded || view == null) {
            return
        }
        if (requireView().findViewById<Button>(R.id.btnDown)?.isVisible == false) {
            requireView().findViewById<RecyclerView>(R.id.recyclerView)?.let { recyclerView ->
                recyclerView.adapter?.itemCount?.let { recyclerView.scrollToPosition(it - 1) }
            }
        }
    }

    /**
     * Ensures chat has the correct landscape size/gravity once. Player stays left-anchored
     * (never translated); open amount uses marginEnd + chat translation like the original animation.
     */
    private fun prepareChatDragLayout() {
        if (_binding == null || chatWidthLandscape <= 0) {
            return
        }
        val width = chatWidthLandscape
        with(binding) {
            // Never leave a leftover translation from the bad transform-only path.
            playerLayout.translationX = 0f
            val chatLp = chatLayout.layoutParams as? FrameLayout.LayoutParams
            if (chatLp == null ||
                chatLp.width != width ||
                chatLp.height != ViewGroup.LayoutParams.MATCH_PARENT ||
                chatLp.gravity != Gravity.END
            ) {
                chatLayout.updateLayoutParams<FrameLayout.LayoutParams> {
                    this.width = width
                    height = ViewGroup.LayoutParams.MATCH_PARENT
                    gravity = Gravity.END
                }
            }
            if (chatLayout.visibility != View.VISIBLE) {
                chatLayout.visibility = View.VISIBLE
            }
        }
    }

    /**
     * Landscape chat open progress: 0 = closed, 1 = fully open.
     *
     * Matches original visual model:
     * - player stays left-aligned and shrinks from the right via marginEnd
     * - chat slides in from the right via translationX
     *
     * Finger tracking uses rawX (screen space) so resizing the player does not feed back
     * into the drag coordinate system.
     */
    private fun applyChatOpenProgress(progress: Float, finalize: Boolean) {
        if (!progress.isFinite()) return
        if (_binding == null) {
            return
        }
        val width = chatWidthLandscape
        if (width <= 0) {
            chatOpenProgress = if (isChatOpen) 1f else 0f
            return
        }
        val p = progress.coerceIn(0f, 1f)
        chatOpenProgress = p
        val margin = (width * p).roundToInt().coerceIn(0, width)
        val chatTranslation = (width - margin).toFloat()

        if (finalize && p > 0f) {
            activeChatFragment()?.unfreezeEmoteAnimations()
        }

        with(binding) {
            // Always clear any player translation (regression guard).
            playerLayout.translationX = 0f

            if (p <= 0f && finalize) {
                activeChatFragment()?.freezeEmoteAnimations()
                (requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                    .hideSoftInputFromWindow(chatLayout.windowToken, 0)
                chatLayout.clearFocus()
                chatLayout.translationX = 0f
                chatLayout.visibility = View.GONE
                val playerLp = playerLayout.layoutParams as? FrameLayout.LayoutParams
                if (playerLp == null ||
                    playerLp.width != ViewGroup.LayoutParams.MATCH_PARENT ||
                    playerLp.marginEnd != 0
                ) {
                    playerLayout.updateLayoutParams<FrameLayout.LayoutParams> {
                        this.width = ViewGroup.LayoutParams.MATCH_PARENT
                        height = ViewGroup.LayoutParams.MATCH_PARENT
                        marginEnd = 0
                    }
                }
                return
            }

            prepareChatDragLayout()
            chatLayout.translationX = chatTranslation
            chatLayout.visibility = View.VISIBLE

            val playerLp = playerLayout.layoutParams as? FrameLayout.LayoutParams
            if (playerLp == null ||
                playerLp.width != ViewGroup.LayoutParams.MATCH_PARENT ||
                playerLp.marginEnd != margin
            ) {
                playerLayout.updateLayoutParams<FrameLayout.LayoutParams> {
                    this.width = ViewGroup.LayoutParams.MATCH_PARENT
                    height = ViewGroup.LayoutParams.MATCH_PARENT
                    marginEnd = margin
                }
            }
        }
    }

    private fun animateChatOpenProgressTo(target: Float) {
        if (!target.isFinite()) return
        if (_binding == null) {
            return
        }
        val clampedTarget = target.coerceIn(0f, 1f)
        chatProgressAnimator?.cancel()
        if (chatWidthLandscape <= 0 || isPortrait) {
            applyChatOpenProgress(clampedTarget, finalize = true)
            return
        }
        val start = chatOpenProgress
        if (abs(start - clampedTarget) < 0.001f) {
            applyChatOpenProgress(clampedTarget, finalize = true)
            return
        }
        applyChatOpenProgress(start, finalize = false)

        val durationMs = (220f * abs(clampedTarget - start)).toLong().coerceIn(120L, 250L)
        chatProgressAnimator = ValueAnimator.ofFloat(start, clampedTarget).apply {
            duration = durationMs
            interpolator = DecelerateInterpolator(1.2f)
            addUpdateListener { va ->
                applyChatOpenProgress(va.animatedValue as Float, finalize = false)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    chatProgressAnimator = null
                    applyChatOpenProgress(clampedTarget, finalize = true)
                }

                override fun onAnimationCancel(animation: Animator) {
                    chatProgressAnimator = null
                }
            })
            start()
        }
    }

    open fun resolveQualityDisplayText(): String? {
        return viewModel.qualities[viewModel.quality]?.first
    }

    fun setQualityText() {
        (childFragmentManager.findFragmentByTag("closeOnPip") as? PlayerSettingsDialog?)?.setQuality(
            resolveQualityDisplayText()
        )
    }

    private var lastViewerCount: Int? = null

    fun updateViewerCount(viewerCount: Int?, updatedAt: Long? = null) {
        if (updatedAt != null && viewerCount != null) viewModel.onWebSocketViewerCount(updatedAt)
        lastViewerCount = viewerCount
        with(binding.playerControls) {
            val isBottom = prefs.getString(
                AppConstants.PLAYER_VIEWER_COUNT_POSITION,
                AppConstants.PLAYER_VIEWER_COUNT_POSITION_TOP
            ) == AppConstants.PLAYER_VIEWER_COUNT_POSITION_BOTTOM

            val activeLayout = if (isBottom) viewersLayoutBottom else viewersLayout
            val inactiveLayout = if (isBottom) viewersLayout else viewersLayoutBottom
            val activeText = if (isBottom) viewersTextBottom else viewersText
            val inactiveText = if (isBottom) viewersText else viewersTextBottom
            val activeIcon = if (isBottom) viewersIconBottom else viewersIcon
            val inactiveIcon = if (isBottom) viewersIcon else viewersIconBottom

            inactiveLayout.visibility = View.GONE
            inactiveText.text = null
            inactiveIcon.visibility = View.GONE

            if (viewerCount != null) {
                val formatted = KickApiHelper.formatCount(
                    viewerCount,
                    prefs.getBoolean(AppConstants.UI_TRUNCATEVIEWCOUNT, true)
                )
                val showIcon = prefs.getBoolean(AppConstants.PLAYER_VIEWERICON, true)
                activeText.text = formatted
                activeIcon.visibility = if (showIcon) View.VISIBLE else View.GONE
                activeLayout.visibility = View.VISIBLE
            } else {
                activeLayout.visibility = View.GONE
                activeText.text = null
                activeIcon.visibility = View.GONE
            }
        }
        updateChatOnlyInfo()
    }

    fun updateLiveStatus(live: Boolean, serverTime: Long?, channelLogin: String?) {
        if (channelLogin == requireArguments().getString(KEY_CHANNEL_LOGIN)) {
            if (live) {
                restartPlayer()
            }
            updateUptime(serverTime?.times(1000))
        }
    }

    private fun updateUptime(uptimeMs: Long?) {
        with(binding.playerControls) {
            uptimeTimer.stop()
            if (uptimeMs != null && prefs.getBoolean(AppConstants.PLAYER_SHOW_UPTIME, true)) {
                uptimeLayout.visibility = View.VISIBLE
                uptimeTimer.base = SystemClock.elapsedRealtime() + uptimeMs - System.currentTimeMillis()
                uptimeTimer.start()
                if (prefs.getBoolean(AppConstants.PLAYER_VIEWERICON, true)) {
                    uptimeIcon.visibility = View.VISIBLE
                } else {
                    uptimeIcon.visibility = View.GONE
                }
            } else {
                uptimeLayout.visibility = View.GONE
            }
        }
        updateChatOnlyInfo()
    }

    fun updateLatency(liveOffsetMs: Long?, targetOffsetMs: Long? = null) {
        with(binding.playerControls) {
            if (liveOffsetMs != null && prefs.getBoolean(AppConstants.PLAYER_SHOW_LATENCY, true)) {
                if (latencyLayout.visibility != View.VISIBLE) {
                    latencyLayout.visibility = View.VISIBLE
                }
                if (root.isVisible) {
                    val seconds = liveOffsetMs / 1000.0
                    val formatted = if (targetOffsetMs != null && !isPortrait) {
                        "~%.1fs / %.1fs".format(seconds, targetOffsetMs / 1000.0)
                    } else {
                        "~%.1fs".format(seconds)
                    }
                    if (latencyText.text.toString() != formatted) {
                        latencyText.text = formatted
                    }
                }
            } else if (latencyLayout.visibility != View.GONE) {
                latencyLayout.visibility = View.GONE
            }
        }
        chatFragment?.updateLiveLatency(liveOffsetMs ?: 0L)
    }

    fun updateStreamInfo(title: String?, gameId: String?, gameSlug: String?, gameName: String?) {
        binding.playerControls.title.apply {
            if (!title.isNullOrBlank() && prefs.getBoolean(AppConstants.PLAYER_TITLE, true)) {
                text = title.trim()
                visibility = View.VISIBLE
            } else {
                text = null
                visibility = View.GONE
            }
        }
        val effectiveSlug = KickApiHelper.resolveEffectiveCategorySlug(gameSlug, gameName)
        val sanitizedId = KickApiHelper.sanitizeGameId(gameId, effectiveSlug)
        val _ = runCatching {
            requireArguments().apply {
                sanitizedId?.takeIf { it.isNotBlank() }?.let { putString(KEY_GAME_ID, it) }
                effectiveSlug?.takeIf { it.isNotBlank() }?.let { putString(KEY_GAME_SLUG, it) }
                gameName?.takeIf { it.isNotBlank() }?.let { putString(KEY_GAME_NAME, it) }
            }
        }
        binding.playerControls.category.apply {
            if (!gameName.isNullOrBlank() && prefs.getBoolean(AppConstants.PLAYER_CATEGORY, true)) {
                text = gameName
                visibility = View.VISIBLE
                setOnClickListener {
                    findNavController().navigate(
                        if (prefs.getBoolean(AppConstants.UI_GAMEPAGER, true)) {
                            GamePagerFragmentDirections.actionGlobalGamePagerFragment(
                                gameId = sanitizedId,
                                gameSlug = effectiveSlug,
                                gameName = gameName
                            )
                        } else {
                            GameMediaFragmentDirections.actionGlobalGameMediaFragment(
                                gameId = sanitizedId,
                                gameSlug = effectiveSlug,
                                gameName = gameName
                            )
                        }
                    )
                    minimize()
                }
            } else {
                text = null
                visibility = View.GONE
            }
        }
        updateChatOnlyInfo()
    }

    fun updateChannelName(channelLogin: String?, channelName: String?) {
        val effectiveLogin = channelLogin?.trim()?.takeIf { it.isNotBlank() }
        val effectiveName = channelName?.trim()?.takeIf { it.isNotBlank() }
        val displayName = if (!effectiveLogin.isNullOrBlank() && !effectiveName.isNullOrBlank() && !effectiveLogin.equals(effectiveName, true)) {
            when (prefs.getString(AppConstants.UI_NAME_DISPLAY, "1")) {
                "0" -> "${effectiveName}(${effectiveLogin})"
                "1" -> effectiveName
                else -> effectiveLogin
            }
        } else {
            effectiveName ?: effectiveLogin
        }
        binding.playerControls.channel.apply {
            if (prefs.getBoolean(AppConstants.PLAYER_CHANNEL, true) && !displayName.isNullOrBlank()) {
                text = displayName
                visibility = View.VISIBLE
                setOnClickListener {
                    val navChannelId = requireArguments().getString(KEY_CHANNEL_ID)
                    val navChannelLogin = requireArguments().getString(KEY_CHANNEL_LOGIN) ?: effectiveLogin ?: effectiveName
                    val navChannelName = requireArguments().getString(KEY_CHANNEL_NAME) ?: effectiveName ?: effectiveLogin
                    findNavController().navigate(
                        ChannelPagerFragmentDirections.actionGlobalChannelPagerFragment(
                            channelId = navChannelId,
                            channelLogin = navChannelLogin,
                            channelName = navChannelName,
                        )
                    )
                    minimize()
                }
            } else {
                visibility = View.GONE
            }
        }
        updateChatOnlyInfo()
    }

    fun restartPlayer() {
        if (viewModel.quality != CHAT_ONLY_QUALITY) {
            val shouldRetryPreferredKickEngine =
                videoType == STREAM &&
                    requireArguments().getString(KEY_STREAM_SOURCE).equals(AppConstants.KICK, true) &&
                    requireArguments().getBoolean(KEY_FORCE_STANDARD_LIVE_ENGINE)
            if (shouldRetryPreferredKickEngine) {
                requireArguments().putBoolean(KEY_FORCE_STANDARD_LIVE_ENGINE, false)
                updateRestartButtonUi()
                (activity as? MainActivity)?.startStream(
                    stream = getCurrentStream(),
                    resolvedUrl = requireArguments().getString(KEY_RESOLVED_STREAM_URL),
                    forceStandardLiveEngine = false
                ) ?: loadStream(forceRefresh = true)
            } else {
                loadStream(forceRefresh = true)
            }
        }
    }

    fun showRewindLiveDialog() {
        val isRewound = viewModel.isLiveRewound
        val options = mutableListOf<Pair<String, Long>>()
        if (isRewound) {
            options.add(getString(R.string.return_to_live_stream) to Long.MAX_VALUE)
            options.add(getString(R.string.rewind_rel_30_seconds) to 30L)
            options.add(getString(R.string.rewind_rel_minute) to 60L)
            options.add(getString(R.string.rewind_rel_2_minutes) to 120L)
            options.add(getString(R.string.rewind_rel_5_minutes) to 300L)
            options.add(getString(R.string.rewind_rel_10_minutes) to 600L)
            options.add(getString(R.string.rewind_rel_15_minutes) to 900L)
            options.add(getString(R.string.rewind_rel_30_minutes) to 1800L)
        } else {
            options.add(getString(R.string.rewind_last_30_seconds) to 30L)
            options.add(getString(R.string.rewind_last_minute) to 60L)
            options.add(getString(R.string.rewind_last_2_minutes) to 120L)
            options.add(getString(R.string.rewind_last_5_minutes) to 300L)
            options.add(getString(R.string.rewind_last_10_minutes) to 600L)
            options.add(getString(R.string.rewind_last_15_minutes) to 900L)
            options.add(getString(R.string.rewind_last_30_minutes) to 1800L)
        }
        options.add(getString(R.string.rewind_from_beginning) to -1L)

        val itemTitles = options.map { it.first }.toTypedArray()
        requireContext().getAlertDialogBuilder()
            .setTitle(R.string.rewind_live_stream)
            .setItems(itemTitles) { _, which ->
                val seconds = options[which].second
                if (seconds == Long.MAX_VALUE) {
                    seekToLivePosition()
                } else {
                    rewindLiveStream(seconds)
                }
            }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    fun rewindLiveStream(rewindSeconds: Long) {
        if (viewModel.isLiveRewound) {
            val currentPos = getChatPosition() ?: 0L
            val targetPositionMs = if (rewindSeconds < 0L) {
                0L
            } else {
                (currentPos - rewindSeconds * 1000L).coerceAtLeast(0L)
            }
            seek(targetPositionMs)
            return
        }

        val channelSlug = requireArguments().getString(KEY_CHANNEL_LOGIN)?.trim()?.takeIf { it.isNotBlank() } ?: return
        val streamId = requireArguments().getString(KEY_STREAM_ID)
        val startedAtStr = requireArguments().getString(KEY_STARTED_AT)
        val currentLiveUrl = requireArguments().getString(KEY_RESOLVED_STREAM_URL)
        playerLoading.buffering = true
        viewLifecycleOwner.lifecycleScope.launch {
            val vodInfo = viewModel.getLiveVodInfo(channelSlug, streamId, startedAtStr)
            if (viewModel.isLiveRewound || currentLiveUrl != requireArguments().getString(KEY_RESOLVED_STREAM_URL)) {
                return@launch
            }
            if (vodInfo?.livestreamId.isNullOrBlank() || isDifferentFromCurrentBroadcast(streamId, startedAtStr)) {
                playerLoading.buffering = false
                context?.let {
                    Toast.makeText(it, R.string.rewind_unavailable, Toast.LENGTH_SHORT).show()
                }
                return@launch
            }
            val matchedVod = requireNotNull(vodInfo)
            val effectiveStartedAt = sequenceOf(startedAtStr, matchedVod.startedAt)
                .filterNotNull()
                .firstOrNull { (KickApiHelper.parseIso8601DateUTC(it) ?: 0L) > 0L }
            val targetPositionMs = liveRewindTargetPosition(
                rewindSeconds,
                effectiveStartedAt?.let { KickApiHelper.parseIso8601DateUTC(it) },
                System.currentTimeMillis(),
                getDuration(),
            )
            if (targetPositionMs == null) {
                playerLoading.buffering = false
                context?.let { Toast.makeText(it, R.string.rewind_unavailable, Toast.LENGTH_SHORT).show() }
                return@launch
            }
            requireArguments().putString(KEY_STREAM_ID, matchedVod.livestreamId)
            requireArguments().putString(KEY_STARTED_AT, effectiveStartedAt)
            updateStreamMetadata(streamId = matchedVod.livestreamId, startedAt = effectiveStartedAt)
            switchLiveToVod(matchedVod.url, targetPositionMs, effectiveStartedAt)
        }
    }

    fun updateLiveRewindUi(isRewound: Boolean) {
        if (_binding == null) return
        with(binding.playerControls) {
            val originalTitle = requireArguments().getString(KEY_TITLE)
            if (isRewound) {
                bottomLayout.visibility = View.VISIBLE
                progressBar.visibility = View.VISIBLE
                position.visibility = View.VISIBLE
                duration.visibility = View.VISIBLE
                rewind.visibility = View.VISIBLE
                fastForward.visibility = View.VISIBLE
                seekLive.visibility = View.VISIBLE
                if (!originalTitle.isNullOrBlank() && prefs.safeGetBoolean(AppConstants.PLAYER_TITLE, true)) {
                    title.text = "$originalTitle • ${getString(R.string.recording)}"
                    title.visibility = View.VISIBLE
                }
            } else {
                bottomLayout.visibility = View.GONE
                progressBar.visibility = View.GONE
                position.visibility = View.GONE
                duration.visibility = View.GONE
                rewind.visibility = View.GONE
                fastForward.visibility = View.GONE
                seekLive.visibility = if (prefs.safeGetBoolean(AppConstants.PLAYER_SEEKLIVE, false)) View.VISIBLE else View.GONE
                if (!originalTitle.isNullOrBlank() && prefs.safeGetBoolean(AppConstants.PLAYER_TITLE, true)) {
                    title.text = originalTitle
                    title.visibility = View.VISIBLE
                }
            }
        }
    }

    protected fun retryKickStreamWithFreshResolvedUrl(reason: String = "403 recovery"): Boolean {
        return reloadKickStreamWithFreshResolvedUrl(
            stalePlaybackUrl = requireArguments().getString(KEY_RESOLVED_STREAM_URL),
            reason = reason,
            delayMs = 1500L
        )
    }

    open fun showOfflineOverlay(
        messageResId: Int = R.string.stream_ended,
        showRetry: Boolean = true,
        showChannel: Boolean = true,
    ) {
        clearScrollingChat()
        if (_binding == null) return
        if (isVideoZoomActive()) {
            resetVideoZoom(showIndicator = false)
        }
        val isOffline = networkMonitor.networkType.value == NetworkMonitor.NetworkType.NONE
        val effectiveResId = if (isOffline) R.string.no_connection else messageResId
        clearVideoReturn()
        playerLoading.buffering = false
        binding.offlineText.setText(effectiveResId)
        binding.offlineIcon.contentDescription = getString(effectiveResId)
        binding.offlineRetryButton.visibility = if (showRetry) View.VISIBLE else View.GONE
        binding.offlineChannelButton.visibility = if (showChannel) View.VISIBLE else View.GONE
        binding.offlineOverlay.visibility = View.VISIBLE
        hideController(force = true)
        binding.playerControls.root.visibility = View.GONE
        binding.playerControls.root.alpha = 0f
        if (isTvDevice()) {
            when {
                showRetry -> binding.offlineRetryButton.requestFocus()
                showChannel -> binding.offlineChannelButton.requestFocus()
            }
        }
    }

    open fun hideOfflineOverlay() {
        if (_binding == null) return
        binding.offlineOverlay.visibility = View.GONE
    }

    protected fun reloadKickStreamWithFreshResolvedUrl(
        stalePlaybackUrl: String? = requireArguments().getString(KEY_RESOLVED_STREAM_URL),
        reason: String,
        delayMs: Long = 0L
    ): Boolean {
        if (!isAdded) {
            return false
        }
        val isKickStream =
            videoType == STREAM &&
                requireArguments().getString(KEY_STREAM_SOURCE).equals(AppConstants.KICK, true)
        val hasChannelLogin = requireArguments().getString(KEY_CHANNEL_LOGIN)?.isNotBlank() == true
        if (!isKickStream || !hasChannelLogin || !viewModel.shouldRetryKickStreamWithFreshUrl()) {
            return false
        }
        requireArguments().putString(KEY_RESOLVED_STREAM_URL, null)
        viewModel.streamResult.value = null
        // Keep real recovery signals (IVS/HTTP/403) as warnings; idle refresh is routine.
        val logAsWarning = reason.contains("error", ignoreCase = true) ||
            reason.contains("403", ignoreCase = true) ||
            reason.contains("http", ignoreCase = true)
        val refreshMessage =
            "Kick stream $reason: forcing fresh playback URL channel=${requireArguments().getString(KEY_CHANNEL_LOGIN)} " +
                "hadStaleUrl=${!stalePlaybackUrl.isNullOrBlank()} customProxy=${viewModel.useCustomProxy}"
        if (logAsWarning) {
            DiagnosticLogger.w("PlayerFragment", refreshMessage)
        } else {
            DiagnosticLogger.i("PlayerFragment", refreshMessage)
        }
        viewLifecycleOwner.lifecycleScope.launch {
            if (delayMs > 0L) {
                delay(delayMs)
            }
            try {
                DiagnosticLogger.i(
                    "PlayerFragment",
                    "Kick stream $reason: loading fresh URL channel=${requireArguments().getString(KEY_CHANNEL_LOGIN)}"
                )
                loadStream(forceRefresh = true, stalePlaybackUrl = stalePlaybackUrl)
            } catch (e: Exception) {
                DiagnosticLogger.e("PlayerFragment", "Kick stream $reason failed", e)
            }
        }
        return true
    }

    private fun updateRestartButtonUi() {
        val isRetryIvsAction =
            videoType == STREAM &&
                requireArguments().getString(KEY_STREAM_SOURCE).equals(AppConstants.KICK, true) &&
                requireArguments().getBoolean(KEY_FORCE_STANDARD_LIVE_ENGINE)
        val description = if (isRetryIvsAction) {
            getString(R.string.retry_ivs)
        } else {
            getString(R.string.restart_player)
        }
        binding.playerControls.restart.contentDescription = description
        TooltipCompat.setTooltipText(binding.playerControls.restart, description)
    }

    fun openMultiPov() {
        if (videoType != STREAM) return
        val stream = getCurrentStream()
        val resolvedUrl = requireArguments().getString(KEY_RESOLVED_STREAM_URL)
        val key = (stream.channelId ?: stream.channelLogin ?: stream.id ?: stream.channelName.orEmpty()).lowercase()
        val urls = buildMap {
            resolvedUrl?.takeIf { it.isNotBlank() }?.let { put(key, it) }
                ?: stream.playbackUrl?.takeIf { it.isNotBlank() }?.let { put(key, it) }
        }
        (activity as? MainActivity)?.startMultiPov(
            streams = listOf(stream),
            resolvedUrls = urls,
            focusedKey = key,
        )
    }

    fun checkBookmark() {
        requireArguments().getString(KEY_VIDEO_ID)?.let { viewModel.checkBookmark(it) }
    }

    fun saveBookmark() {
        viewModel.saveBookmark(
            filesDir = requireContext().filesDir.path,
            networkLibrary = requireContext().prefs().getString(AppConstants.NETWORK_LIBRARY, "OkHttp"),
            kickPublicApiHeaders = KickApiHelper.getKickPublicApiHeaders(requireContext()),
            kickWebHeaders = KickApiHelper.getKickWebHeaders(requireContext()),
            videoId = requireArguments().getString(KEY_VIDEO_ID),
            title = requireArguments().getString(KEY_TITLE),
            uploadDate = requireArguments().getString(KEY_UPLOAD_DATE),
            duration = requireArguments().getString(KEY_DURATION),
            type = requireArguments().getString(KEY_VIDEO_TYPE),
            animatedPreviewUrl = requireArguments().getString(KEY_VIDEO_ANIMATED_PREVIEW),
            channelId = requireArguments().getString(KEY_CHANNEL_ID),
            channelLogin = requireArguments().getString(KEY_CHANNEL_LOGIN),
            channelName = requireArguments().getString(KEY_CHANNEL_NAME),
            channelLogo = requireArguments().getString(KEY_CHANNEL_LOGO),
            thumbnail = requireArguments().getString(KEY_THUMBNAIL),
            gameId = requireArguments().getString(KEY_GAME_ID),
            gameSlug = requireArguments().getString(KEY_GAME_SLUG),
            gameName = requireArguments().getString(KEY_GAME_NAME),
        )
    }

    protected fun setDefaultQuality() {
        viewModel.quality = resolvePreferredQualityForCurrentNetwork()
    }

    protected open fun onNetworkTypeChanged(type: NetworkMonitor.NetworkType) {
        handleDefaultNetworkTypeChanged(type)
    }

    private fun handleDefaultNetworkTypeChanged(type: NetworkMonitor.NetworkType) {
        val previous = previousNetworkType
        previousNetworkType = type
        retryStreamIfNetworkRestored(previous, type)
        if (previous == null || previous == type) return
        if (type == NetworkMonitor.NetworkType.OTHER || type == NetworkMonitor.NetworkType.NONE || type == NetworkMonitor.NetworkType.UNKNOWN) return
        if (previous == NetworkMonitor.NetworkType.OTHER || previous == NetworkMonitor.NetworkType.NONE || previous == NetworkMonitor.NetworkType.UNKNOWN) return
        val isCellular = type == NetworkMonitor.NetworkType.CELLULAR
        val preferredQuality = resolvePreferredQuality(isCellular) ?: return
        if (preferredQuality != viewModel.quality) {
            runAutomaticQualityChange {
                changeQuality(preferredQuality)
            }
            logAutomaticQualityChange(preferredQuality, type)
        }
    }

    protected fun retryStreamIfNetworkRestored(previous: NetworkMonitor.NetworkType?, current: NetworkMonitor.NetworkType) {
        if (videoType != STREAM) return
        val isRestored = (previous == NetworkMonitor.NetworkType.NONE || previous == NetworkMonitor.NetworkType.UNKNOWN) &&
            (current == NetworkMonitor.NetworkType.WIFI || current == NetworkMonitor.NetworkType.CELLULAR)
        if (!isRestored) return

        if (_binding != null && binding.offlineOverlay.isVisible) {
            val isNoConnectionError = binding.offlineText.text == getString(R.string.no_connection)
            if (isNoConnectionError) {
                DiagnosticLogger.i("PlayerFragment", "Network restored ($current): automatically retrying stream load")
                hideOfflineOverlay()
                playerLoading.buffering = true
                loadStream(forceRefresh = true)
            }
        }
    }

    protected fun runAutomaticQualityChange(block: () -> Unit) {
        automaticQualityChangeInProgress = true
        try {
            block()
        } finally {
            automaticQualityChangeInProgress = false
        }
    }

    protected fun logAutomaticQualityChange(qualityKey: String?, type: NetworkMonitor.NetworkType? = null) {
        val qualityName = viewModel.qualities[qualityKey]?.first ?: qualityKey ?: return
        val typeName = type?.let { networkMonitor.formatNetworkType(it) }
        viewModel.qualityChangeFlow.tryEmit(
            if (typeName != null) {
                "$typeName -> $qualityName"
            } else {
                qualityName
            }
        )
    }

    protected fun isActiveNetworkCellular(): Boolean {
        return networkMonitor.isCellular
    }

    protected fun resolvePreferredQualityForCurrentNetwork(): String? {
        return resolvePreferredQuality(networkMonitor.isCellular)
            ?: viewModel.qualities.entries.firstOrNull()?.key
    }

    protected fun resolveConfiguredQualityPreference(cellular: Boolean): String? {
        return requireContext().playerDefaultQuality(cellular)
    }

    protected fun resolvePreferredQuality(cellular: Boolean): String? {
        val resolvedPreference = resolveConfiguredQualityPreference(cellular)
        return when {
            resolvedPreference == AUTO_QUALITY -> AUTO_QUALITY.takeIf { viewModel.qualities.containsKey(it) }
            resolvedPreference.equals("Source", ignoreCase = true) ->
                viewModel.qualities.keys.firstOrNull { it !in NON_VIDEO_QUALITY_KEYS }
            resolvedPreference == AUDIO_ONLY_QUALITY -> AUDIO_ONLY_QUALITY.takeIf { viewModel.qualities.containsKey(it) }
            resolvedPreference == CHAT_ONLY_QUALITY -> CHAT_ONLY_QUALITY.takeIf { viewModel.qualities.containsKey(it) }
            else -> findQuality(resolvedPreference)
        }
    }

    protected fun isVideoQuality(quality: String?): Boolean = quality != null && quality !in NON_VIDEO_QUALITY_KEYS

    private fun findQuality(targetQualityString: String?): String? {
        return KickLivePlayback.selectQualityKey(
            targetQualityString = targetQualityString,
            availableKeys = viewModel.qualities.keys,
            excludedKeys = NON_VIDEO_QUALITY_KEYS,
        )
    }

    fun changePlayerMode() {
        val videoEnabled = canEnterPictureInPicture()
        if (!videoEnabled) clearScrollingChat()
        if (!videoEnabled && !viewModel.restoreQuality) clearVideoReturn()
        updateChatOnlyLayout()
        with(binding) {
            if (videoEnabled) {
                audioOnlyBadge.isVisible = false
                if (!controllerHideOnTouch && !controllerIsAnimating && controllerAutoHide && !binding.playerControls.progressBar.isPressed) {
                    playerControls.root.postDelayed(controllerHideAction, 3000)
                }
                controllerHideOnTouch = true
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    requireActivity().packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE) &&
                    prefs.getBoolean(AppConstants.PLAYER_PICTURE_IN_PICTURE, true)
                ) {
                    setPipActions(isPlaybackPlaying())
                }
            } else {
                val audioOnly = viewModel.quality == AUDIO_ONLY_QUALITY
                audioOnlyBadge.isVisible = audioOnly
                if (audioOnly) {
                    // Controls on tap with auto-hide, like video modes — a pinned
                    // overlay forces 50 fps redraws for no visual benefit.
                    controllerHideOnTouch = true
                    rescheduleHideController()
                    updateProgress()
                } else {
                    controllerHideOnTouch = false
                    showController(true)
                    updateProgress()
                }
                requireView().keepScreenOn = !audioOnly && viewModel.quality != CHAT_ONLY_QUALITY
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    requireActivity().packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
                ) {
                    requireActivity().safeSetPictureInPictureParams(
                        PictureInPictureParams.Builder()
                            .setAspectRatio(Rational(16, 9))
                            .setAutoEnterEnabled(false)
                            .setSeamlessResizeEnabled(true)
                            .build()
                    )
                }
            }
        }
    }

    private fun createControllerTapDetector(viewBinding: FragmentPlayerBinding, doubleTap: Boolean): GestureDetector =
        GestureDetector(viewBinding.root.context, object : GestureDetector.SimpleOnGestureListener() {
            private fun toggleController(event: MotionEvent): Boolean {
                if (_binding !== viewBinding || viewBinding.offlineOverlay.isVisible) return false
                if (viewBinding.playerControls.root.isVisible) {
                    if (controllerHideOnTouch) hideController()
                } else {
                    if (scrollingChatActive()) {
                        val overlay = viewBinding.scrollingChat
                        val position = IntArray(2)
                        overlay.getLocationOnScreen(position)
                        overlay.messageAt(event.rawX - position[0], event.rawY - position[1], event.eventTime)?.let {
                            activeChatFragment()?.openDanmakuMessage(it)
                            return true
                        }
                    }
                    showController()
                    updateProgress()
                }
                return true
            }

            override fun onSingleTapUp(e: MotionEvent): Boolean =
                (!doubleTap || isPortrait) && toggleController(e)

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean =
                doubleTap && !isPortrait && toggleController(e)

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (_binding !== viewBinding) return false
                if (!doubleTap || isPortrait || !isMaximized) return false
                if (viewBinding.chatLayout.isVisible) hideChat() else showChat()
                return true
            }
        })

    protected fun rescheduleHideController() {
        val binding = _binding ?: return
        if (controllerAutoHide && controllerHideOnTouch && !binding.playerControls.progressBar.isPressed) {
            binding.playerControls.root.removeCallbacks(controllerHideAction)
            binding.playerControls.root.postDelayed(controllerHideAction, 3000)
        }
    }

    /** Whether the current device is an Android TV / leanback device. */
    private fun isTvDevice(): Boolean =
        context?.packageManager?.hasSystemFeature(PackageManager.FEATURE_LEANBACK) == true

    private fun setupTvKeyHandling() {
        if (!isTvDevice()) {
            return
        }
        val b = _binding ?: return
        b.dragView.isFocusable = true
        b.dragView.isFocusableInTouchMode = true
        b.dragView.requestFocus()
        fun attachFocusReschedule(view: View) {
            if (view.isFocusable) {
                view.setOnFocusChangeListener { _, hasFocus ->
                    if (hasFocus) rescheduleHideController()
                }
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) attachFocusReschedule(view.getChildAt(i))
            }
        }
        attachFocusReschedule(b.playerControls.root)
    }

    /**
     * Single D-pad entry point for the maximized player. Follows TV player
     * conventions: center = play/pause, left/right = seek, up/down = control bar,
     * with focus contained inside the player chrome instead of escaping into
     * the screen behind the player.
     */
    fun handleTvKeyEvent(event: KeyEvent): Boolean {
        if (!isTvDevice() || !isMaximized || event.action != KeyEvent.ACTION_DOWN) {
            return false
        }
        val b = _binding ?: return false
        if (b.offlineOverlay.isVisible || !b.playerLayout.isVisible) {
            return false
        }
        val controlFocused = b.playerControls.root.findFocus()?.isShown == true
        return when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER -> {
                if (controlFocused) {
                    return false
                }
                if (event.repeatCount > 0) {
                    return true
                }
                showController(force = true)
                playPause()
                true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if (event.repeatCount > 0) {
                    return true
                }
                showController(force = true)
                playPause()
                true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                if (event.repeatCount > 0 || isPlaybackPlaying()) {
                    return true
                }
                showController(force = true)
                playPause()
                true
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                if (event.repeatCount > 0 || !isPlaybackPlaying()) {
                    return true
                }
                showController(force = true)
                playPause()
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> tvHandleHorizontal(b, forward = false)
            KeyEvent.KEYCODE_DPAD_RIGHT -> tvHandleHorizontal(b, forward = true)
            KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            KeyEvent.KEYCODE_MEDIA_REWIND,
            KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD -> {
                showController(force = true)
                rewind()
                true
            }
            KeyEvent.KEYCODE_MEDIA_NEXT,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
            KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD -> {
                showController(force = true)
                fastForward()
                true
            }
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_MENU -> {
                if (controlFocused) {
                    tvMoveFocus(b, if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) View.FOCUS_DOWN else View.FOCUS_UP)
                } else {
                    showController(force = true)
                    focusFirstTvControl(b)
                }
                true
            }
            else -> false
        }
    }

    private fun tvHandleHorizontal(b: FragmentPlayerBinding, forward: Boolean): Boolean {
        if (b.playerControls.progressBar.hasFocus()) {
            return false
        }
        val controlFocused = b.playerControls.root.findFocus()?.isShown == true
        if (controlFocused) {
            return tvMoveFocus(b, if (forward) View.FOCUS_RIGHT else View.FOCUS_LEFT)
        }
        showController(force = true)
        if (forward) {
            fastForward()
        } else {
            rewind()
        }
        return true
    }

    /** Moves focus, but only to another control inside the player chrome. */
    private fun tvMoveFocus(b: FragmentPlayerBinding, direction: Int): Boolean {
        val controls = b.playerControls.root
        FocusFinder.getInstance().findNextFocus(controls, controls.findFocus(), direction)?.requestFocus()
        return true
    }

    private fun focusFirstTvControl(b: FragmentPlayerBinding): Boolean =
        listOf(
            b.playerControls.playPause,
            b.playerControls.quality,
            b.playerControls.menu,
            b.playerControls.fullscreen,
            b.playerControls.rewindLive,
            b.playerControls.rewind,
            b.playerControls.fastForward,
            b.playerControls.volume,
        ).firstOrNull { it.isShown }?.requestFocus() == true

    protected fun showController(force: Boolean = false) {
        val binding = _binding ?: return
        if (binding.offlineOverlay.isVisible) {
            return
        }
        if (force) {
            controllerAnimation?.setListener(null)
            controllerAnimation?.cancel()
            controllerIsAnimating = false
            binding.playerControls.root.removeCallbacks(controllerHideAction)
            binding.playerControls.root.alpha = 1f
            binding.playerControls.root.visibility = View.VISIBLE
            updateProgress()
            syncZoomIndicatorWithController(show = true, animate = false)
            rescheduleHideController()
            return
        }
        if (!binding.playerControls.root.isVisible || controllerIsAnimating) {
            controllerAnimation?.setListener(null)
            controllerAnimation?.cancel()
            binding.playerControls.root.removeCallbacks(controllerHideAction)
            syncZoomIndicatorWithController(show = true, animate = true)
            controllerAnimation = binding.playerControls.root.animate().apply {
                alpha(1f)
                setDuration(200L)
                setInterpolator(DecelerateInterpolator())
                setListener(
                    object : AnimatorListenerAdapter() {
                        override fun onAnimationStart(animation: Animator) {
                            if (_binding !== binding) return
                            controllerIsAnimating = true
                            binding.playerControls.root.visibility = View.VISIBLE
                            updateProgress()
                        }

                        override fun onAnimationEnd(animation: Animator) {
                            setListener(null)
                            if (_binding !== binding) return
                            controllerIsAnimating = false
                            rescheduleHideController()
                        }
                    }
                )
                start()
            }
        } else {
            rescheduleHideController()
        }
    }

    private fun hideController(force: Boolean = false) {
        val binding = _binding ?: return
        binding.playerControls.root.removeCallbacks(controllerHideAction)
        if (force) {
            controllerAnimation?.setListener(null)
            controllerAnimation?.cancel()
            controllerIsAnimating = false
            binding.playerControls.root.alpha = 0f
            binding.playerControls.root.visibility = View.GONE
            syncZoomIndicatorWithController(show = false, animate = false)
            return
        }
        if (binding.playerControls.root.isVisible || controllerIsAnimating) {
            controllerAnimation?.setListener(null)
            controllerAnimation?.cancel()
            syncZoomIndicatorWithController(show = false, animate = true)
            controllerAnimation = binding.playerControls.root.animate().apply {
                alpha(0f)
                setDuration(150L)
                setInterpolator(DecelerateInterpolator())
                setListener(
                    object : AnimatorListenerAdapter() {
                        override fun onAnimationStart(animation: Animator) {
                            if (_binding !== binding) return
                            controllerIsAnimating = true
                        }

                        override fun onAnimationEnd(animation: Animator) {
                            setListener(null)
                            if (_binding !== binding) return
                            controllerIsAnimating = false
                            binding.playerControls.root.visibility = View.GONE
                        }
                    }
                )
                start()
            }
        }
    }

    private fun showStatusBar() {
        val window = activity?.window ?: return
        WindowCompat.getInsetsController(
            window,
            window.decorView
        ).show(WindowInsetsCompat.Type.systemBars())
    }

    private fun hideStatusBar() {
        val window = activity?.window ?: return
        WindowCompat.getInsetsController(
            window,
            window.decorView
        ).hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun enableBackground() {
        backgroundVisible = true
        binding.playerBackground.setBackgroundColor(
            if (isPortrait) {
                backgroundColor ?: MaterialColors.getColor(binding.playerBackground, com.google.android.material.R.attr.colorSurface).also { backgroundColor = it }
            } else {
                Color.BLACK
            }
        )
        binding.playerBackground.isClickable = true
    }

    private fun disableBackground() {
        backgroundVisible = false
        binding.playerBackground.setBackgroundColor(Color.TRANSPARENT)
        binding.playerBackground.isClickable = false
    }

    private fun getScaleValues(): Pair<Float, Float> {
        return if (isPortrait) {
            0.5f to 0.5f
        } else {
            0.3f to 0.3f
        }
    }

    private fun getMinimizedTranslation(scaleX: Float, scaleY: Float): Pair<Float, Float> {
        val (_, insets, navBarHeight) = getMinimizeInsets(requireView())
        val metrics = resources.displayMetrics
        with(binding) {
            val scaledXDiff = (slidingLayout.width * (1f - scaleX)) / 2
            val scaledYDiff = (slidingLayout.height * (1f - scaleY)) / 2
            val newX = slidingLayout.width - (insets?.right ?: 0) - (playerLayout.width * scaleX) - (TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 20f, metrics) * scaleX)
            val newY = slidingLayout.height - navBarHeight - (playerLayout.height * scaleY) - (TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 30f, metrics) * scaleY)
            val x = 0f - scaledXDiff - ((insets?.left ?: 0) * scaleX) + newX
            val y = 0f - scaledYDiff - ((insets?.top ?: 0) * scaleY) + newY
            return x to y
        }
    }

    fun getIsPortrait() = isPortrait

    private fun getMinimizeInsets(view: View): Triple<WindowInsetsCompat?, Insets?, Int> {
        val windowInsets = ViewCompat.getRootWindowInsets(view)
        val insets = windowInsets?.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        val keyboardInsets = windowInsets?.getInsets(WindowInsetsCompat.Type.ime())?.bottom?.let { if (it > 0) it - (insets?.bottom ?: 0) else it } ?: 0
        val navBarHeight = view.rootView.findViewById<LinearLayout>(R.id.navBarContainer)?.height?.takeIf { it > 0 }?.let { it - keyboardInsets } ?: (insets?.bottom ?: 0)
        return Triple(windowInsets, insets, navBarHeight)
    }

    fun reloadEmotes() = chatFragment?.reloadEmotes()

    fun isActive() = chatFragment?.isActive()

    fun disconnect() = chatFragment?.disconnect()

    fun reconnect() = chatFragment?.reconnect()

    fun secondViewIsHidden() = _binding?.let { !it.chatLayout.isVisible && isMaximized } == true

    fun canEnterPictureInPicture(): Boolean {
        return viewModel.quality != AUDIO_ONLY_QUALITY && viewModel.quality != CHAT_ONLY_QUALITY
    }

    fun enterPictureInPicture(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        val act = activity ?: return false
        if (!act.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return false
        if (!canEnterPictureInPicture()) return false
        if (isScreenLockedOrOff()) return false
        return try {
            val builder = PictureInPictureParams.Builder().apply {
                setAspectRatio(Rational(16, 9))
                val videoView = _binding?.aspectRatioFrameLayout
                if (videoView != null && videoView.isAttachedToWindow && videoView.isShown) {
                    val rect = Rect()
                    videoView.getGlobalVisibleRect(rect)
                    if (!rect.isEmpty) {
                        setSourceRectHint(rect)
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setSeamlessResizeEnabled(true)
                    setAutoEnterEnabled(false)
                }
            }
            val params = builder.build()
            var entered = act.enterPictureInPictureMode(params)
            if (!entered && !act.isInPictureInPictureMode && !isScreenLockedOrOff()) {
                Log.d("PlayerFragment", "Retrying enterPictureInPictureMode to clear potential OEM intercept")
                entered = act.enterPictureInPictureMode(params)
            }
            if (entered || act.isInPictureInPictureMode) {
                hasLockedScreenSinceLastPip = false
                (act as? MainActivity)?.hasLockedScreenSinceLastPip = false
            }
            entered
        } catch (_: IllegalStateException) {
            false
        }
    }

    protected fun isScreenLockedOrOff(): Boolean {
        if (isScreenOff) return true
        val mainAct = activity as? MainActivity
        if (mainAct != null && !mainAct.hasUserLeaveHint && !isResumed && !isGenuinePip()) {
            return true
        }
        val context = context ?: return false
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (powerManager?.isInteractive == false) return true
        val keyguardManager = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (keyguardManager?.isKeyguardLocked == true) return true
        @Suppress("DEPRECATION")
        if (keyguardManager?.inKeyguardRestrictedInputMode() == true) return true
        try {
            if (keyguardManager?.isDeviceLocked == true) return true
        } catch (_: Exception) {
        }
        val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                context.display
            } catch (_: Exception) {
                null
            }
        } else {
            @Suppress("DEPRECATION")
            (context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)?.defaultDisplay
        }
        return display?.state != null && display.state != Display.STATE_ON
    }

    protected fun noteBackgroundPause() {
        lastBackgroundPauseAtMs = SystemClock.uptimeMillis()
    }

    protected open fun onScreenOffWhileStopped() {
    }

    protected fun isGenuinePip(): Boolean =
        wasInPictureInPictureMode && pipEnteredAtMs > 0L && (SystemClock.uptimeMillis() - pipEnteredAtMs >= MIN_PIP_DURATION_MS)

    internal fun shouldContinuePlaybackInBackground(): Boolean {
        if ((activity as? MainActivity)?.isLaunchingSettings() == true) {
            return true
        }
        val isLockedOrOff = isScreenLockedOrOff()
        val inGenuinePip = isGenuinePip()

        if (inGenuinePip) {
            return if (isLockedOrOff) {
                prefs.getBoolean(AppConstants.PLAYER_BACKGROUND_AUDIO_PIP_LOCKED, true)
            } else {
                prefs.getBoolean(AppConstants.PLAYER_BACKGROUND_AUDIO_PIP_CLOSED, false)
            }
        }
        if (viewModel.quality == AUDIO_ONLY_QUALITY) {
            return true
        }
        if (prefs.getBoolean(AppConstants.PLAYER_BACKGROUND_AUDIO, true)) {
            return true
        }
        return isLockedOrOff && prefs.getBoolean(AppConstants.PLAYER_BACKGROUND_AUDIO_LOCKED, true)
    }

    protected fun shouldClosePlaybackAfterPipDismiss(): Boolean {
        val act = activity ?: return false
        return shouldClosePlaybackAfterPipDismiss(
            lockedOrOff = isScreenLockedOrOff(),
            continueInBackground = shouldContinuePlaybackInBackground(),
            activityInPip = act.isInPictureInPictureMode,
            changingConfigurations = act.isChangingConfigurations,
            audioOnly = viewModel.quality == AUDIO_ONLY_QUALITY,
            genuinePip = isGenuinePip(),
            pipClosedPref = prefs.getBoolean(AppConstants.PLAYER_BACKGROUND_AUDIO_PIP_CLOSED, false),
        )
    }

    fun clearPipDismissState() {
        wasInPictureInPictureMode = false
        pipEnteredAtMs = 0L
    }

    protected fun setPipActions(playing: Boolean, volumeOverride: Float? = null) {
        lastPipPlaying = playing
        val act = activity ?: return
        val ctx = context ?: return
        if (!isAdded || isDetached) return
        if (!act.isInPictureInPictureMode && !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            act.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE) &&
            prefs.getBoolean(AppConstants.PLAYER_PICTURE_IN_PICTURE, true)
        ) {
            act.safeSetPictureInPictureParams(
                PictureInPictureParams.Builder().apply {
                    setAspectRatio(Rational(16, 9))
                    val videoView = _binding?.aspectRatioFrameLayout
                    if (videoView != null && videoView.isAttachedToWindow && videoView.isShown) {
                        val rect = Rect()
                        videoView.getGlobalVisibleRect(rect)
                        if (!rect.isEmpty) {
                            setSourceRectHint(rect)
                        }
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        setSeamlessResizeEnabled(true)
                        // Each update replaces params, so re-assert auto-enter.
                        val inPip = act.isInPictureInPictureMode
                        val hasLocked = hasLockedScreenSinceLastPip || (act as? MainActivity)?.hasLockedScreenSinceLastPip == true
                        val allowAutoEnter = !inPip && canEnterPictureInPicture() && !hasLocked
                        setAutoEnterEnabled(allowAutoEnter)
                    }
                    val actions = mutableListOf<RemoteAction>()

                    if (prefs.getBoolean(AppConstants.PIP_SHOW_AUDIO_ONLY, true)) {
                        actions.add(
                            RemoteAction(
                                Icon.createWithResource(ctx, R.drawable.baseline_audiotrack_black_24),
                                getString(R.string.audio_only),
                                getString(R.string.audio_only),
                                PendingIntent.getBroadcast(
                                    ctx,
                                    REQUEST_CODE_AUDIO_ONLY,
                                    Intent(MainActivity.INTENT_START_AUDIO_ONLY).setPackage(ctx.packageName),
                                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                                )
                            )
                        )
                    }

                    actions.add(
                        if (playing) {
                            RemoteAction(
                                Icon.createWithResource(ctx, R.drawable.baseline_pause_black_48),
                                getString(R.string.pause),
                                getString(R.string.pause),
                                PendingIntent.getBroadcast(
                                    ctx,
                                    REQUEST_CODE_PAUSE,
                                    Intent(MainActivity.INTENT_PLAY_PAUSE_PLAYER).setPackage(ctx.packageName),
                                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                                )
                            )
                        } else {
                            RemoteAction(
                                Icon.createWithResource(ctx, R.drawable.baseline_play_arrow_black_48),
                                getString(R.string.resume),
                                getString(R.string.resume),
                                PendingIntent.getBroadcast(
                                    ctx,
                                    REQUEST_CODE_PLAY,
                                    Intent(MainActivity.INTENT_PLAY_PAUSE_PLAYER).setPackage(ctx.packageName),
                                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                                )
                            )
                        }
                    )

                    if (prefs.getBoolean(AppConstants.PIP_SHOW_MUTE, true)) {
                        val targetVol = getPipReducedVolume()
                        val currentVol = volumeOverride ?: getCurrentVolume() ?: (prefs.getInt(AppConstants.PLAYER_VOLUME, 100) / 100f)
                        val isLowered = isVolumeDuckedOrMuted(currentVol)

                        val iconRes = PlayerVolumeDialog.getVolumeIconRes(currentVol)
                        val actionTitle = when {
                            isLowered -> if (targetVol == 0f) getString(R.string.unmute) else getString(R.string.restore_volume)
                            else -> if (targetVol == 0f) getString(R.string.mute) else getString(R.string.lower_volume)
                        }
                        actions.add(
                            RemoteAction(
                                Icon.createWithResource(ctx, iconRes),
                                actionTitle,
                                actionTitle,
                                PendingIntent.getBroadcast(
                                    ctx,
                                    if (isLowered) REQUEST_CODE_UNMUTE else REQUEST_CODE_MUTE,
                                    Intent(MainActivity.INTENT_MUTE_UNMUTE_PLAYER).setPackage(ctx.packageName),
                                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                                )
                            )
                        )
                    }

                    setActions(actions)
                }.build()
            )
        }
    }

    override fun onResume() {
        super.onResume()
        refreshScrollingChat()
        videoReturnPending = false
        isScreenOff = false
        hasLockedScreenSinceLastPip = false
        (activity as? MainActivity)?.hasLockedScreenSinceLastPip = false
        val isInPIPMode = activity?.isInPictureInPictureMode == true
        if (isInPIPMode) {
            if (isPortrait) {
                activeChatFragment()?.freezeEmoteAnimations()
                binding.chatLayout.visibility = View.GONE
            } else {
                hideChatLayout()
            }
            useController = false
        } else {
            clearPipDismissState()
            if (isMaximized) restoreLandscapeChatIfNeeded(onlyIfChanged = true)
            setPipActions(isPlaybackPlaying())
        }
        applyRefreshRateCap()
    }

    /** Lazy controller access; prefs arrive with the activity in [onAttach]. */
    private fun refreshRateController(): PlaybackRefreshRateController {
        return refreshRateController ?: PlaybackRefreshRateController(
            prefs = { requireContext().prefs() }
        ).also { refreshRateController = it }
    }

    /** Cap only applies maximized; a docked mini player browses at the native rate. */
    private fun applyRefreshRateCap() {
        activity?.window?.let { refreshRateController().onPlayerActive(it, minimized = !isMaximized) }
    }

    private fun onScrollActivity() {
        val window = activity?.window ?: return
        refreshRateController().onScrollActivity(window)
    }

    fun refreshFollowStatus() {
        if (!isAdded || isDetached) return
        val args = arguments ?: return
        if (args.getString(KEY_TYPE) != OFFLINE_VIDEO) {
            val ctx = context ?: return
            viewModel.isFollowingChannel(
                ctx.tokenPrefs().getString(AppConstants.USER_ID, null),
                args.getString(KEY_CHANNEL_ID),
                args.getString(KEY_CHANNEL_LOGIN),
                prefs.getString(AppConstants.UI_FOLLOW_BUTTON, "0")?.toIntOrNull() ?: 0,
                ctx.prefs().getString(AppConstants.NETWORK_LIBRARY, "OkHttp"),
                KickApiHelper.getKickWebHeaders(ctx, true),
                KickApiHelper.getKickPublicApiHeaders(ctx),
                force = true,
            )
        }
    }

    override fun initialize() {
        if (requireArguments().getString(KEY_TYPE) != OFFLINE_VIDEO) {
            refreshFollowStatus()
            if (videoType == VIDEO || videoType == CLIP) {
                val currentLogo = requireArguments().getString(KEY_CHANNEL_LOGO)
                if (currentLogo.isNullOrBlank() || KickApiHelper.isDefaultProfilePicture(currentLogo)) {
                    viewModel.resolveChannelLogo(
                        channelLogin = requireArguments().getString(KEY_CHANNEL_LOGIN),
                        channelId = requireArguments().getString(KEY_CHANNEL_ID),
                    )
                }
            }
        }
    }

    protected fun startPlayer() {
        showVideoStatsOverlay(false)
        viewModel.started = true
        when (videoType) {
            STREAM -> {
                viewModel.useCustomProxy = prefs.getBoolean(AppConstants.PLAYER_STREAM_PROXY, false)
                val rewindUrl = requireArguments().getString(KEY_INITIAL_REWIND_URL)
                if (rewindUrl != null) {
                    val position = requireArguments().getLong(KEY_INITIAL_REWIND_POSITION)
                    requireArguments().remove(KEY_INITIAL_REWIND_URL)
                    requireArguments().remove(KEY_INITIAL_REWIND_POSITION)
                    viewModel.pendingVideoSeek = true
                    switchLiveToVod(rewindUrl, position, requireArguments().getString(KEY_STARTED_AT))
                } else {
                    loadStream()
                }
                viewModel.loadStream(
                    channelId = requireArguments().getString(KEY_CHANNEL_ID),
                    channelLogin = requireArguments().getString(KEY_CHANNEL_LOGIN),
                    viewerCount = requireArguments().getInt(KEY_VIEWER_COUNT).takeIf { it != -1 },
                    loop = requireContext().prefs().getBoolean(AppConstants.CHAT_DISABLE, false) ||
                            (requireContext().prefs().getBoolean(AppConstants.CHAT_POINTS_COLLECT, true) &&
                                    !requireContext().tokenPrefs().getString(AppConstants.USER_ID, null).isNullOrBlank() &&
                                    com.xtrakick.app.util.AuthStateHelper.isKickLoggedIn(requireContext())),
                    networkLibrary = requireContext().prefs().getString(AppConstants.NETWORK_LIBRARY, "OkHttp"),
                    kickPublicApiHeaders = KickApiHelper.getKickPublicApiHeaders(requireContext()),
                    kickWebHeaders = KickApiHelper.getKickWebHeaders(requireContext()),
                    enableIntegrity = requireContext().prefs().getBoolean(AppConstants.ENABLE_INTEGRITY, false),
                    expectedStreamId = requireArguments().getString(KEY_STREAM_ID),
                    expectedStartedAt = requireArguments().getString(KEY_STARTED_AT),
                )
            }
            VIDEO -> {
                val skipAccessToken = (prefs.getString(AppConstants.TOKEN_SKIP_VIDEO_ACCESS_TOKEN, "2")?.toIntOrNull() ?: 2) <= 1
                val explicitOffset = requireArguments().getLong(KEY_OFFSET).takeIf { it != -1L }
                val ignoreSaved = requireArguments().getBoolean(KEY_IGNORE_SAVED_POSITION)
                if (ignoreSaved || explicitOffset != null) {
                    viewModel.pendingVideoSeek = true
                    requireArguments().putBoolean(KEY_IGNORE_SAVED_POSITION, false)
                    requireArguments().putLong(KEY_OFFSET, -1)
                    playVideo(skipAccessToken, explicitOffset ?: 0L)
                } else if (prefs.getBoolean(AppConstants.PLAYER_USE_VIDEOPOSITIONS, true)) {
                    val id = requireArguments().getString(KEY_VIDEO_ID)?.takeIf { it.isNotBlank() }
                    if (id != null) {
                        viewModel.getVideoPosition(id, requireArguments().getString(KEY_VIDEO_UUID), requireArguments().getString(KEY_VIDEO_RECORD_ID))
                    } else {
                        playVideo(skipAccessToken, 0L)
                    }
                } else {
                    playVideo(skipAccessToken, 0L)
                }
            }
            CLIP -> {
                val clipUrl = requireArguments().getString(KEY_URL)
                if (!clipUrl.isNullOrBlank()) {
                    viewModel.qualities = mapOf(
                        "source" to Pair(getString(R.string.source), clipUrl),
                        AUDIO_ONLY_QUALITY to Pair(getString(R.string.audio_only), null)
                    )
                    setDefaultQuality()
                    changePlayerMode()
                    activePlaybackUrl = clipUrl
                    startClip(clipUrl)
                }
                if (clipUrl.isNullOrBlank()) {
                    viewModel.loadClip(
                        networkLibrary = requireContext().prefs().getString(AppConstants.NETWORK_LIBRARY, "OkHttp"),
                        kickWebHeaders = KickApiHelper.getKickWebHeaders(requireContext()),
                        id = requireArguments().getString(KEY_CLIP_ID),
                        enableIntegrity = requireContext().prefs().getBoolean(AppConstants.ENABLE_INTEGRITY, false),
                    )
                }
            }
            OFFLINE_VIDEO -> {
                if (prefs.getBoolean(AppConstants.PLAYER_USE_VIDEOPOSITIONS, true)) {
                    viewModel.getOfflineVideoPosition(requireArguments().getInt(KEY_OFFLINE_VIDEO_ID))
                } else {
                    viewLifecycleOwner.lifecycleScope.launch {
                        viewModel.savedOfflineVideoPosition.value = 0
                    }
                }
            }
        }
    }

    protected fun eagerLoadStream() {
        if (videoType != STREAM) return
        val channelLogin = requireArguments().getString(KEY_CHANNEL_LOGIN) ?: return
        if (!requireArguments().getString(KEY_RESOLVED_STREAM_URL).isNullOrBlank()) return

        val useCustomProxy = prefs.getBoolean(AppConstants.PLAYER_STREAM_PROXY, false)
        val proxyUrl = prefs.getString(AppConstants.PLAYER_PROXY_URL, "")
        if (useCustomProxy && !proxyUrl.isNullOrBlank()) {
            val proxyResolved = proxyUrl.replace("\$channel", channelLogin)
            requireArguments().putString(KEY_RESOLVED_STREAM_URL, proxyResolved)
            return
        }

        viewModel.loadStreamResult(
            channelLogin = channelLogin,
            expectedLivestreamId = requireArguments().getString(KEY_STREAM_ID),
            expectedStartedAt = requireArguments().getString(KEY_STARTED_AT),
        )
    }

    private fun loadStream(forceRefresh: Boolean = false, stalePlaybackUrl: String? = null) {
        viewModel.isLiveRewound = false
        viewModel.liveStreamUrl = null
        updateLiveRewindUi(false)
        activeChatFragment()?.let {
            if (it.isLiveRewound) {
                it.returnToLiveChat()
            }
        }
        clearFreezeFrame()
        if (forceRefresh) {
            hideOfflineOverlay()
        }
        if (!forceRefresh) {
            requireArguments().getString(KEY_RESOLVED_STREAM_URL)?.takeIf { it.isNotBlank() }?.let { resolvedUrl ->
                hideOfflineOverlay()
                startStream(resolvedUrl)
                viewModel.reportLiveStreamForSubVod(
                    channelLogin = requireArguments().getString(KEY_CHANNEL_LOGIN),
                    livestreamId = requireArguments().getString(KEY_STREAM_ID),
                    vodId = requireArguments().getString(KEY_VOD_ID),
                )
                return
            }
        }
        requireArguments().getString(KEY_CHANNEL_LOGIN)?.let { channelLogin ->
            val proxyUrl = prefs.getString(AppConstants.PLAYER_PROXY_URL, "")
            if (!forceRefresh && viewModel.useCustomProxy && !proxyUrl.isNullOrBlank()) {
                DiagnosticLogger.w(
                    "PlayerFragment",
                    "Kick stream load: using custom proxy channel=$channelLogin"
                )
                startStream(proxyUrl.replace("\$channel", channelLogin))
            } else {
                if (viewModel.useCustomProxy) {
                    DiagnosticLogger.w(
                        "PlayerFragment",
                        "Kick stream load: disabling custom proxy for forceRefresh=$forceRefresh channel=$channelLogin"
                    )
                    viewModel.useCustomProxy = false
                }
                if (forceRefresh) {
                    DiagnosticLogger.i(
                        "PlayerFragment",
                        "Kick stream load: requesting resolved URL channel=$channelLogin staleUrlPresent=${!stalePlaybackUrl.isNullOrBlank()}"
                    )
                }
                viewModel.loadStreamResult(
                    channelLogin = channelLogin,
                    forceRefresh = forceRefresh,
                    stalePlaybackUrl = stalePlaybackUrl,
                    expectedLivestreamId = requireArguments().getString(KEY_STREAM_ID),
                    expectedStartedAt = requireArguments().getString(KEY_STARTED_AT),
                )
            }
        }
    }

    protected fun playVideo(skipAccessToken: Boolean, playbackPosition: Long?) {
        // start from the beginning when the saved position is at (or past) the end
        val position = playbackPosition?.let { saved ->
            val durationMs = requireArguments().getString(KEY_DURATION)?.let { KickApiHelper.getDuration(it) }?.times(1000L)
            if (durationMs != null && durationMs > 0 && saved >= durationMs) 0L else saved
        }
        requireArguments().getString(KEY_URL)?.takeIf { it.isNotBlank() }?.let { directUrl ->
            val isHlsPlaylist = directUrl.contains(".m3u8", ignoreCase = true)
            if (isHlsPlaylist) {
                viewModel.qualities = emptyMap()
                viewModel.quality = null
                viewModel.updateQualities = true
                startVideo(directUrl, position, true)
            } else {
                viewModel.qualities = mapOf(
                    "source" to Pair(getString(R.string.source), directUrl),
                    AUDIO_ONLY_QUALITY to Pair(getString(R.string.audio_only), null)
                )
                setDefaultQuality()
                changePlayerMode()
                startVideo(directUrl, position, false)
            }
            return
        }
        if (skipAccessToken && !requireArguments().getString(KEY_VIDEO_ANIMATED_PREVIEW).isNullOrBlank()) {
            requireArguments().getString(KEY_VIDEO_ANIMATED_PREVIEW)?.let { preview ->
                val qualityMap = KickApiHelper.getVideoUrlMapFromPreview(preview, requireArguments().getString(KEY_VIDEO_TYPE), viewModel.backupQualities)
                val map = mutableMapOf<String, Pair<String, String?>>()
                qualityMap.forEach {
                    when (it.key) {
                        "source" -> map[it.key] = Pair(getString(R.string.source), it.value)
                        "audio_only" -> map[it.key] = Pair(getString(R.string.audio_only), it.value)
                        else -> map[it.key] = Pair(it.key, it.value)
                    }
                }
                map.put(AUDIO_ONLY_QUALITY, map.remove(AUDIO_ONLY_QUALITY) //move audio option to bottom
                    ?: Pair(getString(R.string.audio_only), null))
                val qualities = map.toList()
                    .sortedByDescending {
                        it.first.substringAfter("p", "").takeWhile { it.isDigit() }.toIntOrNull()
                    }
                    .sortedByDescending {
                        it.first.substringBefore("p", "").takeWhile { it.isDigit() }.toIntOrNull()
                    }
                    .sortedByDescending {
                        it.first == "source"
                    }
                    .toMap()
                viewModel.qualities = qualities
                viewModel.quality = qualities.keys.firstOrNull()
                qualities.values.firstOrNull()?.second
            }?.let { url ->
                startVideo(url, position, false)
            }
        } else {
            viewModel.playbackPosition = position
            viewModel.loadVideo(
                networkLibrary = requireContext().prefs().getString(AppConstants.NETWORK_LIBRARY, "OkHttp"),
                kickWebHeaders = KickApiHelper.getKickWebHeaders(requireContext()),
                videoId = requireArguments().getString(KEY_VIDEO_ID),
                videoSource = requireArguments().getString(KEY_VIDEO_SOURCE),
                channelId = requireArguments().getString(KEY_CHANNEL_ID),
                channelLogin = requireArguments().getString(KEY_CHANNEL_LOGIN),
                playerType = prefs.getString(AppConstants.TOKEN_PLAYERTYPE_VIDEO, "channel_home_live"),
                supportedCodecs = prefs.getString(AppConstants.TOKEN_SUPPORTED_CODECS, "av1,h265,h264"),
                enableIntegrity = prefs.getBoolean(AppConstants.ENABLE_INTEGRITY, false),
                videoUuid = requireArguments().getString(KEY_VIDEO_UUID),
                vodId = requireArguments().getString(KEY_VOD_ID),
            )
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        with(binding) {
            resetVideoZoom(false)
            isPortrait = newConfig.orientation == Configuration.ORIENTATION_PORTRAIT
            if (isMaximized) {
                enableBackground()
            } else {
                disableBackground()
            }
            val isInPIPMode = activity?.isInPictureInPictureMode == true
            if (!isInPIPMode) {
                (requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(chatLayout.windowToken, 0)
                chatLayout.clearFocus()
                initLayout()
            }
            (childFragmentManager.findFragmentByTag("closeOnPip") as? PlayerSettingsDialog?)?.dismiss()
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean) {
        if (isInPictureInPictureMode) {
            clearScrollingChat()
            clearVideoReturn()
        }
        hasLockedScreenSinceLastPip = false
        (activity as? MainActivity)?.hasLockedScreenSinceLastPip = false
        if (isInPictureInPictureMode) {
            wasInPictureInPictureMode = true
            pipEnteredAtMs = SystemClock.uptimeMillis()
        }
        // Enter is disarmed by setPipActions below; re-arm on exit so the
        // next Home press still PiPs.
        if (!isInPictureInPictureMode && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            canEnterPictureInPicture() && prefs.getBoolean(AppConstants.PLAYER_PICTURE_IN_PICTURE, true)
        ) {
            setPipActions(isPlaybackPlaying())
        }
        with(binding) {
            if (isInPictureInPictureMode) {
                playerLayout.isMinimized = false
                resetVideoZoom(false)
                if (!isMaximized) {
                    isMaximized = true
                    applyRefreshRateCap()
                    backPressedCallback.isEnabled = true
                    if (videoType == STREAM && chatFragment?.emoteMenuIsVisible() == true) {
                        chatFragment?.toggleBackPressedCallback(true)
                    }
                    slidingLayout.translationX = 0f
                    slidingLayout.translationY = 0f
                    slidingLayout.scaleX = 1f
                    slidingLayout.scaleY = 1f
                }
                if (isPortrait) {
                    activeChatFragment()?.freezeEmoteAnimations()
                    chatLayout.visibility = View.GONE
                } else {
                    hideChatLayout()
                }
                useController = false
                controllerAnimation?.cancel()
                binding.playerControls.root.alpha = 0f
                binding.playerControls.root.visibility = View.GONE
                // player dialog
                (childFragmentManager.findFragmentByTag("closeOnPip") as? BottomSheetDialogFragment)?.dismiss()
                // player chat message dialog
                (chatFragment?.childFragmentManager?.findFragmentByTag("messageDialog") as? BottomSheetDialogFragment)?.dismiss()
                (chatFragment?.childFragmentManager?.findFragmentByTag("replyDialog") as? BottomSheetDialogFragment)?.dismiss()
                (chatFragment?.childFragmentManager?.findFragmentByTag("imageDialog") as? BottomSheetDialogFragment)?.dismiss()
                videoStatsOverlay.visibility = View.GONE
                videoStatsOverlay.removeCallbacks(updateVideoStatsAction)
                setPipActions(isPlaybackPlaying())
            } else {
                useController = true
                if (prefs.getBoolean(AppConstants.PIP_UNMUTE_ON_FULLSCREEN, false) && isVolumeReduced) {
                    toggleMute()
                }
                // System PiP hides chat while active; restore the user's landscape preference on exit.
                if (isMaximized && !isPortrait) {
                    restoreLandscapeChatIfNeeded()
                }
                if (isMaximized && isPortrait) {
                    chatLayout.visibility = View.VISIBLE
                    activeChatFragment()?.unfreezeEmoteAnimations()
                }
                if (isMaximized && videoStatsActiveInSession) {
                    videoStatsOverlay.visibility = View.VISIBLE
                    videoStatsOverlay.updateStats(getVideoStats())
                    videoStatsOverlay.removeCallbacks(updateVideoStatsAction)
                    videoStatsOverlay.postDelayed(updateVideoStatsAction, 1000L)
                }
            }
        }
    }

    internal val playerLoading = PlayerLoadingIndicator { _binding?.bufferingIndicator?.isVisible = it }
    private var videoReturnPending = false

    protected fun clearVideoReturn() {
        videoReturnPending = false
        playerLoading.stopWaiting()
    }

    override fun onPause() {
        clearScrollingChat()
        super.onPause()
        videoReturnPending = videoType == STREAM && bindingOrNull?.playerSurface?.isShown == true &&
            canEnterPictureInPicture() && isPlaybackPlaying() && !isGenuinePip() && shouldContinuePlaybackInBackground()
    }

    override fun onStop() {
        playerLoading.stopWaiting()
        super.onStop()
        if (isScreenLockedOrOff()) {
            hasLockedScreenSinceLastPip = true
            (activity as? MainActivity)?.hasLockedScreenSinceLastPip = true
        }
        unlockOrientationJob?.cancel()
        unlockOrientationJob = null

        _binding?.videoStatsOverlay?.removeCallbacks(updateVideoStatsAction)
        _binding?.playerControls?.root?.removeCallbacks(controllerHideAction)
    }

    private fun isVideoZoomed() = videoZoom?.isZoomed() == true
    private fun isVideoZoomActive() = isVideoZoomed() || videoZoomFillMode

    private fun restoreVideoResizeMode() {
        _binding?.aspectRatioFrameLayout?.resizeMode = if (isPortrait || !isMaximized) {
            AspectRatioFrameLayout.RESIZE_MODE_FIT
        } else {
            resizeMode
        }
    }

    protected var lastPausedTimestampMs: Long = 0L
    private var isFreezeFrameCaptureInProgress = false
    private var freezeFrameCaptureGeneration = 0L

    protected fun captureFreezeFrame() {
        val binding = _binding ?: return
        if (isFreezeFrameCaptureInProgress) return
        val generation = ++freezeFrameCaptureGeneration
        isFreezeFrameCaptureInProgress = true
        binding.playerSurface.copyVideoFrame { _, bitmap ->
            if (_binding !== binding || generation != freezeFrameCaptureGeneration) return@copyVideoFrame
            isFreezeFrameCaptureInProgress = false
            if (bitmap != null) {
                binding.playerFreezeFrame.setImageBitmap(bitmap)
                binding.playerFreezeFrame.isVisible = true
            }
        }
    }

    protected fun clearFreezeFrame() {
        freezeFrameCaptureGeneration++
        isFreezeFrameCaptureInProgress = false
        lastPausedTimestampMs = 0L
        _binding?.let { b ->
            b.playerFreezeFrame.isVisible = false
            b.playerFreezeFrame.setImageDrawable(null)
        }
    }

    protected fun noteStreamPaused() {
        lastPausedTimestampMs = SystemClock.uptimeMillis()
    }

    protected fun isPausedLiveStreamStale(staleThresholdMs: Long = 30_000L): Boolean =
        videoType == STREAM &&
            lastPausedTimestampMs > 0L &&
            (SystemClock.uptimeMillis() - lastPausedTimestampMs) >= staleThresholdMs

    private fun syncNonZoomVideoViews(scale: Float, translationX: Float, translationY: Float) {
        val binding = _binding ?: return
        val zoomView = getVideoZoomView()
        listOf(
            binding.aspectRatioFrameLayout,
            binding.playerSurface,
            binding.playerTexture,
            binding.playerFreezeFrame
        ).forEach { view ->
            if (view == zoomView) return@forEach
            view.pivotX = 0f
            view.pivotY = 0f
            if (zoomView == binding.playerSurface && view == binding.playerFreezeFrame) {
                view.scaleX = scale
                view.scaleY = scale
                view.translationX = translationX
                view.translationY = translationY
            } else {
                view.scaleX = VideoZoomController.MIN_SCALE
                view.scaleY = VideoZoomController.MIN_SCALE
                view.translationX = 0f
                view.translationY = 0f
            }
        }
    }

    private fun getVideoSurfaceLeft(): Float {
        val binding = _binding ?: return 0f
        return binding.aspectRatioFrameLayout.left + getVideoZoomView().left.toFloat()
    }

    private fun getVideoSurfaceTop(): Float {
        val binding = _binding ?: return 0f
        return binding.aspectRatioFrameLayout.top + getVideoZoomView().top.toFloat()
    }

    private fun getVideoZoomView(): View {
        val binding = _binding ?: return requireView()
        return when {
            binding.playerTexture.isVisible -> binding.playerTexture
            binding.playerSurface.isVisible -> binding.playerSurface
            else -> binding.aspectRatioFrameLayout
        }
    }

    private fun snapVideoZoomToFill() {
        videoZoomFillMode = true
        binding.aspectRatioFrameLayout.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        videoZoom?.reset(notifyActive = false)
        updateVideoZoomFillHint(false)
        showVideoZoomIndicator(getString(R.string.zoomed_to_fill), true)
    }

    private fun resetVideoZoom(showIndicator: Boolean) {
        videoZoomFillMode = false
        restoreVideoResizeMode()
        videoZoom?.reset(notifyActive = false)
        updateVideoZoomFillHint(false)
        cancelZoomIndicatorAnimation()
        if (showIndicator) {
            showVideoZoomIndicator(getString(R.string.original), true)
        } else {
            _binding?.zoomIndicator?.apply {
                alpha = 0f
                visibility = View.GONE
            }
        }
    }

    private fun performVideoZoomFillHaptic() {
        _binding?.dragView?.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }

    private fun updateVideoZoomFillHint(active: Boolean = isVideoZoomInFillHintZone()) {
        val binding = _binding ?: return
        if (active == videoZoomFillHintActive) {
            return
        }
        videoZoomFillHintActive = active
        if (active) {
            performVideoZoomFillHaptic()
        }
        videoZoomFillHintAnimation?.cancel()
        binding.zoomFillHint.animate().setListener(null)
        binding.zoomFillHint.animate().cancel()
        if (active) {
            updateVideoZoomFillHintBounds()
            binding.zoomFillHint.visibility = View.VISIBLE
            binding.zoomFillHint.alpha = VIDEO_ZOOM_FILL_HINT_ALPHA
        } else {
            videoZoomFillHintAnimation = binding.zoomFillHint.animate()
                .alpha(0f)
                .setDuration(120L)
                .setListener(
                    object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: Animator) {
                            binding.zoomFillHint.visibility = View.GONE
                            videoZoomFillHintAnimation = null
                        }
                    }
                )
        }
    }

    private fun updateVideoZoomFillHintBounds() {
        val binding = _binding ?: return
        val viewportWidth = binding.playerLayout.width
        val viewportHeight = binding.playerLayout.height
        val videoView = getVideoZoomView()
        val videoLeft = getVideoSurfaceLeft()
        val videoTop = getVideoSurfaceTop()
        val videoRight = videoLeft + videoView.width
        val videoBottom = videoTop + videoView.height
        if (viewportWidth <= 0 || viewportHeight <= 0 || videoRight <= videoLeft || videoBottom <= videoTop) {
            return
        }
        binding.zoomFillHint.setVideoBounds(videoLeft, videoTop, videoRight, videoBottom)
    }

    private fun isVideoZoomInFillHintZone(): Boolean {
        val currentScale = videoZoom?.scale ?: VideoZoomController.MIN_SCALE
        return !videoZoomFillMode &&
            currentScale in (VideoZoomController.MIN_SCALE + VideoZoomController.EPSILON)..VIDEO_ZOOM_FILL_ZONE_MAX_SCALE
    }

    private fun cancelZoomIndicatorAnimation() {
        val indicator = _binding?.zoomIndicator ?: return
        indicator.removeCallbacks(hideVideoZoomIndicatorAction)
        videoZoomIndicatorAnimation?.apply {
            setListener(null)
            cancel()
        }
        videoZoomIndicatorAnimation = null
    }

    private val hideVideoZoomIndicatorAction = Runnable {
        _binding?.zoomIndicator?.let { indicator ->
            if (_binding?.playerControls?.root?.isVisible == true && isVideoZoomActive()) {
                return@Runnable
            }
            cancelZoomIndicatorAnimation()
            videoZoomIndicatorAnimation = indicator.animate()
                .alpha(0f)
                .setDuration(180L)
                .setListener(
                    object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: Animator) {
                            indicator.visibility = View.GONE
                            videoZoomIndicatorAnimation = null
                        }
                    }
                )
        }
    }

    private fun showVideoZoomIndicator(text: String, delayedHide: Boolean) {
        val indicator = _binding?.zoomIndicator ?: return
        cancelZoomIndicatorAnimation()
        indicator.text = text
        indicator.alpha = 1f
        indicator.visibility = View.VISIBLE
        val keepWithController = _binding?.playerControls?.root?.isVisible == true && isVideoZoomActive()
        if (delayedHide && !keepWithController) {
            indicator.postDelayed(hideVideoZoomIndicatorAction, VIDEO_ZOOM_INDICATOR_HIDE_DELAY_MS)
        }
    }

    private fun syncZoomIndicatorWithController(show: Boolean, animate: Boolean = false) {
        val binding = _binding ?: return
        val indicator = binding.zoomIndicator

        if (show && isVideoZoomActive()) {
            val text = when {
                videoZoomFillMode -> getString(R.string.zoomed_to_fill)
                else -> videoZoom?.formatScale().orEmpty()
            }
            if (text.isNotBlank()) {
                cancelZoomIndicatorAnimation()
                indicator.text = text
                indicator.visibility = View.VISIBLE
                if (animate) {
                    videoZoomIndicatorAnimation = indicator.animate()
                        .alpha(1f)
                        .setDuration(200L)
                        .setInterpolator(DecelerateInterpolator())
                        .setListener(
                            object : AnimatorListenerAdapter() {
                                override fun onAnimationEnd(animation: Animator) {
                                    videoZoomIndicatorAnimation = null
                                }
                            }
                        )
                } else {
                    indicator.alpha = 1f
                }
            }
        } else if (!show && videoZoom?.gestureActive != true && indicator.isVisible) {
            cancelZoomIndicatorAnimation()
            if (animate) {
                videoZoomIndicatorAnimation = indicator.animate()
                    .alpha(0f)
                    .setDuration(150L)
                    .setInterpolator(DecelerateInterpolator())
                    .setListener(
                        object : AnimatorListenerAdapter() {
                            override fun onAnimationEnd(animation: Animator) {
                                indicator.visibility = View.GONE
                                videoZoomIndicatorAnimation = null
                            }
                        }
                    )
            } else {
                indicator.alpha = 0f
                indicator.visibility = View.GONE
            }
        }
    }

    protected fun savePosition() {
        when (videoType) {
            STREAM -> {
                if (prefs.getBoolean(AppConstants.PLAYER_USE_VIDEOPOSITIONS, true)) {
                    saveLiveStreamPosition()
                }
            }
            VIDEO -> {
                if (prefs.getBoolean(AppConstants.PLAYER_USE_VIDEOPOSITIONS, true)) {
                    requireArguments().getString(KEY_VIDEO_ID)?.takeIf { it.isNotBlank() }?.let { id ->
                        getChatPosition()?.let { position ->
                            viewModel.saveVideoPosition(id, position, requireArguments().getString(KEY_VIDEO_UUID), requireArguments().getString(KEY_VIDEO_RECORD_ID))
                        }
                    }
                }
            }
            OFFLINE_VIDEO -> {
                if (prefs.getBoolean(AppConstants.PLAYER_USE_VIDEOPOSITIONS, true)) {
                    getChatPosition()?.let { position ->
                        viewModel.saveOfflineVideoPosition(requireArguments().getInt(KEY_OFFLINE_VIDEO_ID), position)
                    }
                }
            }
        }
    }

    private fun saveLiveStreamPosition() {
        val streamId = requireArguments().getString(KEY_STREAM_ID)?.takeIf { it.isNotBlank() } ?: return
        val position = when {
            viewModel.isLiveRewound -> getChatPosition()?.takeIf { it >= 0L }
            isPlaybackPlaying() -> {
                val startedAtMs = requireArguments().getString(KEY_STARTED_AT)
                    ?.let { KickApiHelper.parseIso8601DateUTC(it) }
                    ?: 0L
                resolveLiveVodPositionMs(
                    startedAtMs = startedAtMs,
                    nowMs = System.currentTimeMillis(),
                    behindLiveMs = getLiveBehindOffsetMs(),
                )
            }
            else -> null
        } ?: return
        viewModel.saveVideoPosition(streamId, position, allowBeforeLoaded = true)
    }

    fun minimize() {
        if (isTvDevice()) {
            (activity as? MainActivity)?.closePlayer()
            return
        }
        if (viewModel.quality == CHAT_ONLY_QUALITY) {
            (activity as? MainActivity)?.closePlayer()
            return
        }
        disengageHoldToSpeed()
        with(binding) {
            resetVideoZoom(false)
            isMaximized = false
            clearScrollingChat()
            playerLayout.isMinimized = true
            aspectRatioFrameLayout.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            if (videoType == STREAM && chatFragment?.emoteMenuIsVisible() == true) {
                chatFragment?.toggleBackPressedCallback(false)
            }
            backPressedCallback.isEnabled = false
            useController = false
            hideController(true)
            videoStatsOverlay.visibility = View.GONE
            videoStatsOverlay.removeCallbacks(updateVideoStatsAction)
            applyRefreshRateCap()
            fun animate() {
                val (minimizedScaleX, minimizedScaleY) = getScaleValues()
                val (x, y) = getMinimizedTranslation(minimizedScaleX, minimizedScaleY)
                slidingLayout.animate().apply {
                    translationX(x)
                    translationY(y)
                    scaleX(minimizedScaleX)
                    scaleY(minimizedScaleY)
                    setDuration(250L)
                    setInterpolator(DecelerateInterpolator(1.2f))
                    setListener(
                        object : AnimatorListenerAdapter() {
                            override fun onAnimationStart(animation: Animator) {
                                isAnimating = true
                                if (view != null) {
                                    disableBackground()
                                }
                            }

                            override fun onAnimationEnd(animation: Animator) {
                                isAnimating = false
                                setListener(null)
                                activePointerId = -1
                            }
                        }
                    )
                    start()
                }
            }
            if (isPortrait) {
                activeChatFragment()?.freezeEmoteAnimations()
                chatLayout.visibility = View.GONE
                slidingLayout.doOnLayout {
                    animate()
                }
            } else {
                showStatusBar()
                // Hide chat only for the mini-player chrome. Keep isChatOpen / KEY_CHAT_OPENED intact
                // so maximize can restore the user's landscape chat preference.
                hideChatLayout()
                slidingLayout.doOnPreDraw {
                    animate()
                }
                val activity = requireActivity()
                unlockOrientationJob?.cancel()
                unlockOrientationJob = activity.lifecycleScope.launch {
                    delay(500L)
                    // Skip if the user already maximized again — unlocking orientation mid-restore
                    // was collapsing landscape chat via configuration/layout races.
                    if (!isMaximized && isAdded) {
                        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    }
                    unlockOrientationJob = null
                }
            }
        }
    }

    fun maximize() {
        with(binding) {
            unlockOrientationJob?.cancel()
            unlockOrientationJob = null
            isMaximized = true
            if (isTvDevice()) {
                dragView.requestFocus()
            }
            playerLayout.isMinimized = false
            restoreVideoResizeMode()
            applyRefreshRateCap()
            backPressedCallback.isEnabled = true
            if (videoType == STREAM && chatFragment?.emoteMenuIsVisible() == true) {
                chatFragment?.toggleBackPressedCallback(true)
            }
            useController = true
            if (!controllerHideOnTouch) {
                showController(true)
            } else if (videoType == STREAM) {
                updateProgress()
            }
            if (isPortrait) {
                activeChatFragment()?.unfreezeEmoteAnimations()
                chatLayout.visibility = View.VISIBLE
            } else {
                hideStatusBar()
                restoreLandscapeChatIfNeeded()
            }
            slidingLayout.animate().apply {
                translationX(0f)
                translationY(0f)
                scaleX(1f)
                scaleY(1f)
                setDuration(250L)
                setInterpolator(DecelerateInterpolator(1.2f))
                setListener(
                    object : AnimatorListenerAdapter() {
                        override fun onAnimationStart(animation: Animator) {
                            isAnimating = true
                        }

                        override fun onAnimationEnd(animation: Animator) {
                            isAnimating = false
                            setListener(null)
                            if (view != null) {
                                enableBackground()
                                // Re-apply after the mini-player scale animation so chat width/margins
                                // match the restored full-size landscape layout.
                                if (!isPortrait && isMaximized) {
                                    restoreLandscapeChatIfNeeded()
                                }
                                if (isMaximized && videoStatsActiveInSession && !requireActivity().isInPictureInPictureMode) {
                                    videoStatsOverlay.visibility = View.VISIBLE
                                    videoStatsOverlay.updateStats(getVideoStats())
                                    videoStatsOverlay.removeCallbacks(updateVideoStatsAction)
                                    videoStatsOverlay.postDelayed(updateVideoStatsAction, 1000L)
                                }
                            }
                            activePointerId = -1
                        }
                    }
                )
                start()
            }
        }
    }

    fun share() {
        val text = when (videoType) {
            STREAM -> {
                requireArguments().getString(KEY_CHANNEL_LOGIN)?.takeIf { it.isNotBlank() }?.let { channelLogin ->
                    "https://kick.com/$channelLogin"
                }
            }
            VIDEO -> {
                val identifier = requireArguments().getString(KEY_VIDEO_UUID)?.takeIf { it.isNotBlank() }
                    ?: requireArguments().getString(KEY_VIDEO_ID)?.takeIf { it.isNotBlank() }
                identifier?.let { videoId ->
                    val position = getCurrentPosition()?.takeIf { it > 0L }?.let { position ->
                        val totalSeconds = position / 1000
                        String.format(Locale.US, "?t=%02dh%02dm%02ds", totalSeconds / 3600, (totalSeconds % 3600) / 60, totalSeconds % 60)
                    } ?: ""
                    val channelLogin = requireArguments().getString(KEY_CHANNEL_LOGIN)?.takeIf { it.isNotBlank() }
                    if (channelLogin != null) {
                        "https://kick.com/$channelLogin/videos/$videoId$position"
                    } else {
                        "https://kick.com/videos/$videoId$position"
                    }
                }
            }
            CLIP -> {
                requireArguments().getString(KEY_CLIP_ID)?.takeIf { it.isNotBlank() }?.let { clipId ->
                    val channelLogin = requireArguments().getString(KEY_CHANNEL_LOGIN)?.takeIf { it.isNotBlank() }
                    if (channelLogin != null) {
                        "https://kick.com/$channelLogin/clips/$clipId"
                    } else {
                        "https://kick.com/clips/$clipId"
                    }
                }
            }
            else -> null
        }
        if (!text.isNullOrBlank()) {
            startActivity(
                Intent.createChooser(
                    Intent().apply {
                        action = Intent.ACTION_SEND
                        putExtra(Intent.EXTRA_TEXT, text)
                        putExtra(Intent.EXTRA_TITLE, requireArguments().getString(KEY_TITLE))
                        type = "text/plain"
                    },
                    null,
                )
            )
        }
    }

    fun showDownloadDialog() {
        if (viewModel.loaded.value) {
            when (videoType) {
                STREAM -> {
                    val qualities = viewModel.qualities.filter { !it.value.second.isNullOrBlank() }
                    DownloadDialog.newInstance(
                        id = requireArguments().getString(KEY_STREAM_ID),
                        title = requireArguments().getString(KEY_TITLE),
                        startedAt = requireArguments().getString(KEY_STARTED_AT),
                        channelId = requireArguments().getString(KEY_CHANNEL_ID),
                        channelLogin = requireArguments().getString(KEY_CHANNEL_LOGIN),
                        channelName = requireArguments().getString(KEY_CHANNEL_NAME),
                        channelLogo = requireArguments().getString(KEY_CHANNEL_LOGO),
                        thumbnail = requireArguments().getString(KEY_THUMBNAIL),
                        gameId = requireArguments().getString(KEY_GAME_ID),
                        gameSlug = requireArguments().getString(KEY_GAME_SLUG),
                        gameName = requireArguments().getString(KEY_GAME_NAME),
                        qualityKeys = qualities.keys.toTypedArray(),
                        qualityNames = qualities.map { it.value.first }.toTypedArray(),
                        qualityUrls = qualities.mapNotNull { it.value.second }.toTypedArray(),
                    ).show(childFragmentManager, null)
                }
                VIDEO -> {
                    downloadVideo()
                }
                CLIP -> {
                    val qualities = viewModel.qualities.filter { !it.value.second.isNullOrBlank() }
                    DownloadDialog.newInstance(
                        clipId = requireArguments().getString(KEY_CLIP_ID),
                        title = requireArguments().getString(KEY_TITLE),
                        uploadDate = requireArguments().getString(KEY_UPLOAD_DATE),
                        duration = requireArguments().getDouble(KEY_DURATION),
                        videoId = requireArguments().getString(KEY_VIDEO_ID),
                        vodOffset = requireArguments().getInt(KEY_VOD_OFFSET),
                        channelId = requireArguments().getString(KEY_CHANNEL_ID),
                        channelLogin = requireArguments().getString(KEY_CHANNEL_LOGIN),
                        channelName = requireArguments().getString(KEY_CHANNEL_NAME),
                        channelLogo = requireArguments().getString(KEY_CHANNEL_LOGO),
                        thumbnail = requireArguments().getString(KEY_THUMBNAIL),
                        gameId = requireArguments().getString(KEY_GAME_ID),
                        gameSlug = requireArguments().getString(KEY_GAME_SLUG),
                        gameName = requireArguments().getString(KEY_GAME_NAME),
                        qualityKeys = qualities.keys.toTypedArray(),
                        qualityNames = qualities.map { it.value.first }.toTypedArray(),
                        qualityUrls = qualities.mapNotNull { it.value.second }.toTypedArray(),
                    ).show(childFragmentManager, null)
                }
            }
        }
    }

    fun getPlayerViewModel(): PlayerViewModel = viewModel

    fun hasClipCreationCapability(): Boolean = viewModel.hasKickClipCapability()

    /**
     * Official-app flow: opens the clip editor sheet immediately in loading state,
     * which initiates the server-side temporary clip while displaying responsive feedback.
     * Pauses the live player while the sheet is open; the sheet resumes it on dismiss.
     */
    fun showClipCreator() {
        if (videoType != STREAM && videoType != VIDEO) return
        val channelLogin = requireArguments().getString(KEY_CHANNEL_LOGIN)?.takeIf { it.isNotBlank() }.orEmpty()
        val directVodId = if (videoType == VIDEO) {
            viewModel.currentVideoVodId?.takeIf { it.isNotBlank() }
                ?: requireArguments().getString(KEY_VOD_ID)?.takeIf { it.isNotBlank() }
                ?: requireArguments().getString(KEY_VIDEO_UUID)?.takeIf { it.isNotBlank() }
                ?: requireArguments().getString(KEY_VIDEO_ID)?.takeIf { it.isNotBlank() }
        } else {
            null
        }
        if (videoType == STREAM && channelLogin.isBlank()) return
        if (videoType == VIDEO && directVodId.isNullOrBlank()) return

        val positionSeconds = if (videoType == VIDEO || viewModel.isLiveRewound) {
            val posMs = getCurrentPosition() ?: 0L
            (posMs / 1000L).coerceAtLeast(0L)
        } else {
            null
        }
        pausePlaybackForOverlay()
        ClipCreatorSheet.newInstance(
            channelLogin = channelLogin,
            vodId = directVodId,
            positionSeconds = positionSeconds,
        ).show(childFragmentManager, ClipCreatorSheet.TAG)
    }

    fun openCreatedClip(clipId: String) {
        (activity as? MainActivity)?.loadClip(clipId)
    }

    open fun pausePlaybackForOverlay() {}

    open fun resumePlaybackAfterOverlay() {}

    fun onSleepTimerChanged(durationMs: Long, hours: Int, minutes: Int) {
        if (durationMs > 0L) {
            Toast.makeText(
                requireContext(),
                when {
                    hours == 0 -> getString(
                        R.string.playback_will_stop,
                        resources.getQuantityString(R.plurals.minutes, minutes, minutes)
                    )
                    minutes == 0 -> getString(
                        R.string.playback_will_stop,
                        resources.getQuantityString(R.plurals.hours, hours, hours)
                    )
                    else -> getString(
                        R.string.playback_will_stop_hours_minutes,
                        resources.getQuantityString(R.plurals.hours, hours, hours),
                        resources.getQuantityString(R.plurals.minutes, minutes, minutes)
                    )
                },
                Toast.LENGTH_LONG
            ).show()
        } else if (((activity as? MainActivity)?.getSleepTimerTimeLeft() ?: 0) > 0L) {
            Toast.makeText(requireContext(), R.string.timer_canceled, Toast.LENGTH_LONG).show()
        }
        (activity as? MainActivity)?.setSleepTimer(durationMs)
    }

    override fun onChange(requestCode: Int, index: Int, text: CharSequence, tag: Int?) {
        when (requestCode) {
            REQUEST_CODE_QUALITY -> {
                changeQuality(viewModel.qualities.keys.elementAtOrNull(index))
                changePlayerMode()
                setQualityText()
            }
            REQUEST_CODE_SPEED -> {
                prefs.getString(AppConstants.PLAYER_SPEED_LIST, "0.25\n0.5\n0.75\n1.0\n1.25\n1.5\n1.75\n2.0\n3.0\n4.0\n8.0")?.split("\n")?.let { speeds ->
                    speeds.getOrNull(index)?.toFloatOrNull()?.let { speed ->
                        setPlaybackSpeed(speed)
                        prefs.edit { putFloat(AppConstants.PLAYER_SPEED, speed) }
                        (childFragmentManager.findFragmentByTag("closeOnPip") as? PlayerSettingsDialog?)?.setSpeed(speed.toString())
                    }
                }
            }
        }
    }

    protected fun getStreamArguments(item: Stream): Bundle {
        return bundleOf(
            KEY_TYPE to STREAM,
            KEY_STREAM_ID to item.id,
            KEY_VOD_ID to item.vodId,
            KEY_STREAM_SOURCE to item.source,
            KEY_TITLE to item.title,
            KEY_VIEWER_COUNT to (item.viewerCount ?: -1),
            KEY_STARTED_AT to item.startedAt,
            KEY_CHANNEL_ID to item.channelId,
            KEY_CHANNEL_LOGIN to item.channelLogin,
            KEY_CHANNEL_NAME to item.channelName,
            KEY_CHANNEL_LOGO to item.channelLogo,
            KEY_THUMBNAIL to item.thumbnail,
            KEY_GAME_ID to item.gameId,
            KEY_GAME_SLUG to item.gameSlug,
            KEY_GAME_NAME to item.gameName,
        )
    }

    protected fun getStreamArguments(item: Stream, resolvedUrl: String?, forceStandardLiveEngine: Boolean): Bundle {
        return getStreamArguments(item).apply {
            putString(KEY_RESOLVED_STREAM_URL, resolvedUrl)
            putBoolean(KEY_FORCE_STANDARD_LIVE_ENGINE, forceStandardLiveEngine)
        }
    }

    protected fun getCurrentStream() = Stream(
        id = requireArguments().getString(KEY_STREAM_ID),
        source = requireArguments().getString(KEY_STREAM_SOURCE),
        channelId = requireArguments().getString(KEY_CHANNEL_ID),
        channelLogin = requireArguments().getString(KEY_CHANNEL_LOGIN),
        channelName = requireArguments().getString(KEY_CHANNEL_NAME),
        gameId = requireArguments().getString(KEY_GAME_ID),
        gameSlug = requireArguments().getString(KEY_GAME_SLUG),
        gameName = requireArguments().getString(KEY_GAME_NAME),
        title = requireArguments().getString(KEY_TITLE),
        viewerCount = requireArguments().getInt(KEY_VIEWER_COUNT).takeIf { it != -1 },
        startedAt = requireArguments().getString(KEY_STARTED_AT),
        thumbnailUrl = requireArguments().getString(KEY_THUMBNAIL),
        profileImageUrl = requireArguments().getString(KEY_CHANNEL_LOGO),
        vodId = requireArguments().getString(KEY_VOD_ID),
    )

    protected fun getVideoArguments(item: Video, offset: Long?, ignoreSavedPosition: Boolean): Bundle {
        return bundleOf(
            KEY_TYPE to VIDEO,
            KEY_VIDEO_ID to item.id,
            KEY_VIDEO_UUID to (item.uuid ?: item.slug),
            KEY_VIDEO_RECORD_ID to item.videoRecordId,
            KEY_VOD_ID to item.vodId,
            KEY_VIDEO_SOURCE to (item.source ?: AppConstants.KICK),
            KEY_TITLE to item.title,
            KEY_UPLOAD_DATE to item.uploadDate,
            KEY_DURATION to item.duration,
            KEY_OFFSET to (offset ?: -1L),
            KEY_IGNORE_SAVED_POSITION to ignoreSavedPosition,
            KEY_VIDEO_TYPE to item.type,
            KEY_VIDEO_ANIMATED_PREVIEW to item.animatedPreviewURL,
            KEY_URL to item.url,
            KEY_CHANNEL_ID to item.channelId,
            KEY_CHANNEL_LOGIN to item.channelLogin,
            KEY_CHANNEL_NAME to item.channelName,
            KEY_CHANNEL_LOGO to item.channelLogo,
            KEY_THUMBNAIL to item.thumbnail,
            KEY_GAME_ID to item.gameId,
            KEY_GAME_SLUG to item.gameSlug,
            KEY_GAME_NAME to item.gameName,
        )
    }

    protected fun getClipArguments(item: Clip): Bundle {
        return bundleOf(
            KEY_TYPE to CLIP,
            KEY_CLIP_ID to item.id,
            KEY_TITLE to item.title,
            KEY_UPLOAD_DATE to item.uploadDate,
            KEY_DURATION to item.duration,
            KEY_VIDEO_ID to item.videoId,
            KEY_VOD_ID to item.videoId,
            KEY_VIDEO_ANIMATED_PREVIEW to item.videoAnimatedPreviewURL,
            KEY_VOD_OFFSET to (item.vodOffset ?: -1),
            KEY_CLIP_REPLAY_START_TIME to item.replayStartTime,
            KEY_CHANNEL_ID to item.channelId,
            KEY_CHANNEL_LOGIN to item.channelLogin,
            KEY_CHANNEL_NAME to item.channelName,
            KEY_PROFILE_IMAGE_URL to item.profileImageUrl,
            KEY_CHANNEL_LOGO to item.channelLogo,
            KEY_THUMBNAIL to item.thumbnail,
            KEY_URL to item.clipUrl,
            KEY_GAME_ID to item.gameId,
            KEY_GAME_SLUG to item.gameSlug,
            KEY_GAME_NAME to item.gameName,
            KEY_VIDEO_SOURCE to AppConstants.KICK,
            KEY_CREATOR_ID to item.creatorId,
            KEY_CREATOR_LOGIN to item.creatorLogin,
            KEY_CREATOR_NAME to item.creatorName,
        )
    }

    protected fun getOfflineVideoArguments(item: OfflineVideo): Bundle {
        return bundleOf(
            KEY_TYPE to OFFLINE_VIDEO,
            KEY_OFFLINE_VIDEO_ID to item.id,
            KEY_TITLE to item.name,
            KEY_URL to item.url,
            KEY_CHAT_URL to item.chatUrl,
            KEY_OFFLINE_CHAT_START_TIME to (item.sourceStartPosition?.div(1000L)?.toInt() ?: -1),
            KEY_CHANNEL_ID to item.channelId,
            KEY_CHANNEL_LOGIN to item.channelLogin,
            KEY_CHANNEL_NAME to item.channelName,
            KEY_CHANNEL_LOGO to item.channelLogo,
            KEY_GAME_ID to item.gameId,
            KEY_GAME_SLUG to item.gameSlug,
            KEY_GAME_NAME to item.gameName,
        )
    }

    override fun onStart() {
        super.onStart()
        val inPip = activity?.isInPictureInPictureMode == true
        if (videoReturnPending && !inPip) playerLoading.waitForVideo(binding.playerSurface)
        videoReturnPending = false
        if (!inPip) {
            hasLockedScreenSinceLastPip = false
            (activity as? MainActivity)?.hasLockedScreenSinceLastPip = false
            clearPipDismissState()
        } else if (!wasInPictureInPictureMode) {
            // Created (or recreated) while the activity is already in PiP — e.g. the
            // raid auto-switch — so the PiP-entered callback never fires for this
            // fragment. Apply the entered state for dismissal and layout parity.
            wasInPictureInPictureMode = true
            pipEnteredAtMs = SystemClock.uptimeMillis()
            if (isPortrait) {
                activeChatFragment()?.freezeEmoteAnimations()
                binding.chatLayout.visibility = View.GONE
            } else {
                hideChatLayout()
            }
            useController = false
            binding.playerControls.root.alpha = 0f
            binding.playerControls.root.visibility = View.GONE
        }
        if (videoStatsActiveInSession && isMaximized && !requireActivity().isInPictureInPictureMode) {
            _binding?.videoStatsOverlay?.visibility = View.VISIBLE
            _binding?.videoStatsOverlay?.removeCallbacks(updateVideoStatsAction)
            _binding?.videoStatsOverlay?.post(updateVideoStatsAction)
        }
    }

    private fun setKeyboardLayoutListener(view: View, listener: android.view.ViewTreeObserver.OnGlobalLayoutListener) {
        clearKeyboardLayoutListener()
        keyboardLayoutView = view
        keyboardGlobalLayoutListener = listener
        view.addOnAttachStateChangeListener(keyboardLayoutAttachListener)
        view.viewTreeObserver.apply {
            addOnGlobalLayoutListener(listener)
            keyboardGlobalLayoutObserver = this
        }
    }

    private fun removeKeyboardLayoutObserver() {
        keyboardGlobalLayoutListener?.let { listener ->
            keyboardGlobalLayoutObserver?.takeIf { it.isAlive }?.removeOnGlobalLayoutListener(listener)
        }
        keyboardGlobalLayoutObserver = null
    }

    private fun clearKeyboardLayoutListener() {
        keyboardLayoutView?.removeOnAttachStateChangeListener(keyboardLayoutAttachListener)
        removeKeyboardLayoutObserver()
        keyboardLayoutView = null
        keyboardGlobalLayoutListener = null
    }

    override fun onDestroyView() {
        clearVideoReturn()
        playerLoading.buffering = false
        val now = SystemClock.uptimeMillis()
        val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        controllerTapDetector?.onTouchEvent(cancel)
        cancel.recycle()
        controllerTapDetector = null
        _binding?.playerControls?.root?.removeCallbacks(controllerHideAction)
        controllerAnimation?.setListener(null)
        controllerAnimation?.cancel()
        controllerAnimation = null
        controllerIsAnimating = false
        moveAnimation?.setListener(null)
        moveAnimation?.cancel()
        moveAnimation = null
        chatProgressAnimator?.removeAllListeners()
        chatProgressAnimator?.removeAllUpdateListeners()
        chatProgressAnimator?.cancel()
        chatProgressAnimator = null
        velocityTracker?.recycle()
        velocityTracker = null
        chatDragActive = false
        chatDragCandidate = false
        unlockOrientationJob?.cancel()
        unlockOrientationJob = null
        @Suppress("DEPRECATION")
        activity?.window?.decorView?.setOnSystemUiVisibilityChangeListener(null)
        activity?.window?.let { refreshRateController?.onPlayerInactive(it) }
        cancelPendingSkip()
        disengageHoldToSpeed()
        if (screenReceiverRegistered) {
            try {
                requireContext().unregisterReceiver(screenStateReceiver)
            } catch (_: Exception) {}
            screenReceiverRegistered = false
        }
        isScreenOff = false
        videoStatsActiveInSession = false
        videoZoomFillHintAnimation?.cancel()
        videoZoomFillHintAnimation = null
        videoZoomIndicatorAnimation?.cancel()
        videoZoomIndicatorAnimation = null
        _binding?.zoomIndicator?.removeCallbacks(hideVideoZoomIndicatorAction)
        videoZoom = null
        clearKeyboardLayoutListener()
        _binding?.videoStatsOverlay?.removeCallbacks(updateVideoStatsAction)
        clearFreezeFrame()
        super.onDestroyView()
        _binding = null
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_IS_VOLUME_REDUCED, isVolumeReduced)
        preMuteVolume?.let { outState.putFloat(KEY_PRE_MUTE_VOLUME, it) }
    }

    companion object {
        private const val KEY_IS_VOLUME_REDUCED = "is_volume_reduced"
        private const val KEY_PRE_MUTE_VOLUME = "pre_mute_volume"
        internal fun liveRewindTargetPosition(
            rewindSeconds: Long,
            startedAtMs: Long?,
            nowMs: Long,
            durationMs: Long?,
        ): Long? {
            if (rewindSeconds < 0L) return 0L
            val duration = if (startedAtMs != null && startedAtMs > 0L && startedAtMs <= nowMs) {
                nowMs - startedAtMs
            } else {
                durationMs?.takeIf { it > 0L } ?: return null
            }
            return (duration - rewindSeconds * 1000L).coerceAtLeast(0L)
        }

        internal fun shouldClosePlaybackAfterPipDismiss(
            lockedOrOff: Boolean,
            continueInBackground: Boolean,
            activityInPip: Boolean,
            changingConfigurations: Boolean,
            audioOnly: Boolean,
            genuinePip: Boolean,
            pipClosedPref: Boolean,
        ): Boolean {
            if (lockedOrOff || continueInBackground) return false
            // PiP still active means the fragment is being replaced (raid/intent
            // auto-switch), not dismissed — a real dismissal exits PiP before onStop.
            if (activityInPip) return false
            if (changingConfigurations) return false
            if (audioOnly) return false
            // Only genuine PiP sessions (active >= MIN_PIP_DURATION_MS) can be dismissed.
            // A momentary auto-enter PiP transition when locking the screen is not genuine PiP.
            if (!genuinePip) return false
            return !pipClosedPref
        }

        protected const val AUTO_QUALITY = "auto"
        protected const val AUDIO_ONLY_QUALITY = "audio_only"
        protected const val CHAT_ONLY_QUALITY = "chat_only"
        private val NON_VIDEO_QUALITY_KEYS = setOf(AUTO_QUALITY, AUDIO_ONLY_QUALITY, CHAT_ONLY_QUALITY)

        private const val SKIP_STACK_DEBOUNCE_MS = 600L
        private const val MIN_PIP_DURATION_MS = 500L
        private const val REQUEST_CODE_QUALITY = 0
        private const val REQUEST_CODE_SPEED = 1
        private const val REQUEST_CODE_AUDIO_ONLY = 2
        private const val REQUEST_CODE_PAUSE = 3
        private const val REQUEST_CODE_PLAY = 4
        private const val REQUEST_CODE_MUTE = 5
        private const val REQUEST_CODE_UNMUTE = 6
        private const val VIDEO_ZOOM_FILL_ZONE_MAX_SCALE = 1.4f
        private const val VIDEO_ZOOM_FILL_HINT_ALPHA = 0.4f
        private const val VIDEO_ZOOM_INDICATOR_HIDE_DELAY_MS = 1500L
        internal const val STREAM = "stream"
        internal const val VIDEO = "video"
        internal const val CLIP = "clip"
        internal const val OFFLINE_VIDEO = "offlineVideo"

        protected const val KEY_TYPE = "type"
        protected const val KEY_STREAM_ID = "streamId"
        protected const val KEY_STREAM_SOURCE = "streamSource"
        protected const val KEY_RESOLVED_STREAM_URL = "resolvedStreamUrl"
        protected const val KEY_FORCE_STANDARD_LIVE_ENGINE = "forceStandardLiveEngine"
        protected const val KEY_VIDEO_ID = "videoId"
        protected const val KEY_VIDEO_UUID = "videoUuid"
        protected const val KEY_VIDEO_RECORD_ID = "videoRecordId"
        protected const val KEY_VOD_ID = "vodId"
        protected const val KEY_VIDEO_SOURCE = "videoSource"
        protected const val KEY_CLIP_REPLAY_START_TIME = "clipReplayStartTime"
        protected const val KEY_CLIP_ID = "clipId"
        protected const val KEY_OFFLINE_VIDEO_ID = "offlineVideoId"
        protected const val KEY_TITLE = "title"
        protected const val KEY_VIEWER_COUNT = "viewerCount"
        protected const val KEY_STARTED_AT = "startedAt"
        protected const val KEY_UPLOAD_DATE = "uploadDate"
        protected const val KEY_DURATION = "duration"
        protected const val KEY_OFFSET = "offset"
        private const val KEY_INITIAL_REWIND_URL = "initialRewindUrl"
        private const val KEY_INITIAL_REWIND_POSITION = "initialRewindPosition"
        protected const val KEY_IGNORE_SAVED_POSITION = "ignoreSavedPosition"
        protected const val KEY_VIDEO_TYPE = "videoType"
        protected const val KEY_VIDEO_ANIMATED_PREVIEW = "videoAnimatedPreview"
        protected const val KEY_VOD_OFFSET = "vodOffset"
        protected const val KEY_URL = "url"
        protected const val KEY_CHAT_URL = "chatUrl"
        protected const val KEY_OFFLINE_CHAT_START_TIME = "offlineChatStartTime"
        protected const val KEY_CHANNEL_ID = "channelId"
        protected const val KEY_CHANNEL_LOGIN = "channelLogin"
        protected const val KEY_CHANNEL_NAME = "channelName"
        protected const val KEY_PROFILE_IMAGE_URL = "profileImageUrl"
        protected const val KEY_CHANNEL_LOGO = "channelLogo"
        protected const val KEY_THUMBNAIL = "thumbnail"
        protected const val KEY_GAME_ID = "gameId"
        protected const val KEY_GAME_SLUG = "gameSlug"
        protected const val KEY_GAME_NAME = "gameName"
        protected const val KEY_CREATOR_ID = "creatorId"
        protected const val KEY_CREATOR_LOGIN = "creatorLogin"
        protected const val KEY_CREATOR_NAME = "creatorName"
    }

}
