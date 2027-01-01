package com.xtrakick.app.ui.main

import android.app.ActivityOptions
import android.app.KeyguardManager
import android.app.PictureInPictureParams
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.util.Rational
import android.view.KeyEvent
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.content.edit
import androidx.core.content.res.use
import androidx.core.net.toUri
import androidx.core.os.LocaleListCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.fragment.app.FragmentTransaction
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withStarted
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.navigation.NavController
import androidx.navigation.fragment.NavHostFragment
import androidx.navigation.ui.NavigationUI
import androidx.navigation.ui.setupWithNavController
import com.xtrakick.app.R
import com.xtrakick.app.BuildConfig
import com.xtrakick.app.KickApp
import com.xtrakick.app.ui.following.KickFollowSync
import com.xtrakick.app.util.AppUpdateDialogHelper
import com.xtrakick.app.databinding.ActivityMainBinding
import com.xtrakick.app.model.kick.KickChannelLivestream
import com.xtrakick.app.model.ui.Clip
import com.xtrakick.app.model.ui.OfflineVideo
import com.xtrakick.app.model.ui.Stream
import com.xtrakick.app.model.ui.Video
import com.xtrakick.app.ui.channel.ChannelPagerFragmentDirections
import com.xtrakick.app.ui.login.LoginActivity
import com.xtrakick.app.ui.common.BaseStateActivity
import com.xtrakick.app.ui.common.safeSetPictureInPictureParams
import com.xtrakick.app.ui.common.CompactDialogs.constrainSheets
import com.xtrakick.app.ui.common.Scrollable
import com.xtrakick.app.ui.game.GameMediaFragmentDirections
import com.xtrakick.app.ui.game.GamePagerFragmentDirections
import com.xtrakick.app.ui.games.GamesFragmentDirections
import com.xtrakick.app.ui.multipov.MultiPovFragment
import com.xtrakick.app.ui.multipov.multiPovKey
import com.xtrakick.app.ui.player.IvsPlayerFragment
import com.xtrakick.app.ui.player.IvsPlayerService
import com.xtrakick.app.ui.player.KickLivePlayback
import com.xtrakick.app.ui.player.Media3Fragment
import com.xtrakick.app.ui.player.PlaybackService
import com.xtrakick.app.ui.player.PlayerFragment
import com.xtrakick.app.ui.top.TopStreamsFragmentDirections
import com.xtrakick.app.util.AuthStateHelper
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.DiagnosticLogger
import com.xtrakick.app.util.KickOAuthConfig
import com.xtrakick.app.util.KickApiHelper
import com.xtrakick.app.util.KickLink
import com.xtrakick.app.util.KickLinkRouter
import com.xtrakick.app.util.NotificationPermissionHelper
import com.xtrakick.app.util.applyTheme
import com.xtrakick.app.util.cancelLiveNotificationsPollingWork
import com.xtrakick.app.util.clearPendingUpdateDownload
import com.xtrakick.app.util.consumePendingUpdateDownloadIfPermitted
import com.xtrakick.app.util.enqueueLiveNotificationsPollingWork
import com.xtrakick.app.util.observeAppUpdateResults
import com.xtrakick.app.util.prefs
import com.xtrakick.app.util.savePendingUpdateDownload
import com.xtrakick.app.util.tokenPrefs
import com.google.android.material.color.MaterialColors
import com.xtrakick.app.repository.KickFollowActions
import com.xtrakick.app.repository.KickRepository
import com.xtrakick.app.repository.LocalFollowChannelRepository
import com.xtrakick.app.repository.ShownNotificationsRepository
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : BaseStateActivity() {

    companion object {
        private const val TAG = "MainActivity"
        private const val EXTRA_INTENT_HANDLED = "com.xtrakick.app.EXTRA_INTENT_HANDLED"
        const val KEY_VIDEO = "video"
        const val KEY_CHANNEL_ID = "stream_channel_id"
        const val KEY_CHANNEL_LOGIN = "stream_channel_login"
        const val KEY_CHANNEL_NAME = "channel_name"
        const val KEY_STREAM_SOURCE = "stream_source"
        const val KEY_OFFLINE_VIDEO_ID = "offline_video_id"
        const val KEY_AUDIO_ONLY = "key_audio_only"
        const val KEY_OPEN_CHAT = "key_open_chat"

        const val INTENT_LIVE_NOTIFICATION = "com.xtrakick.app.LIVE_NOTIFICATION"
        const val INTENT_OPEN_DOWNLOADS_TAB = "com.xtrakick.app.OPEN_DOWNLOADS_TAB"
        const val INTENT_OPEN_DOWNLOADED_VIDEO = "com.xtrakick.app.OPEN_DOWNLOADED_VIDEO"
        const val INTENT_OPEN_PLAYER = "com.xtrakick.app.OPEN_PLAYER"
        const val INTENT_START_AUDIO_ONLY = "com.xtrakick.app.START_AUDIO_ONLY"
        const val INTENT_PLAY_PAUSE_PLAYER = "com.xtrakick.app.PLAY_PAUSE_PLAYER"
        const val INTENT_MUTE_UNMUTE_PLAYER = "com.xtrakick.app.MUTE_UNMUTE_PLAYER"

        private fun Intent.safeBooleanExtra(key: String, default: Boolean = false): Boolean =
            runCatching { getBooleanExtra(key, default) }.getOrDefault(default)

        private fun Intent.safeIntExtra(key: String, default: Int = 0): Int =
            runCatching { getIntExtra(key, default) }.getOrDefault(default)

        private fun Intent.safeStringExtra(key: String): String? =
            runCatching { getStringExtra(key) }.getOrNull()

        private fun <T> Intent.safeParcelableExtra(key: String, clazz: Class<T>): T? =
            runCatching { IntentCompat.getParcelableExtra(this, key, clazz) }.getOrNull()

        internal fun parseLiveNotificationStream(intent: Intent): Stream? =
            intent.safeParcelableExtra(KEY_VIDEO, Stream::class.java)?.let { candidate ->
                Stream(
                    id = candidate.id,
                    source = AppConstants.KICK,
                    channelId = candidate.channelId,
                    channelLogin = candidate.channelLogin,
                    channelName = candidate.channelName,
                    playbackUrl = null,
                    gameId = candidate.gameId,
                    gameSlug = candidate.gameSlug,
                    gameName = candidate.gameName,
                    title = candidate.title,
                    viewerCount = candidate.viewerCount,
                    startedAt = candidate.startedAt,
                    thumbnailUrl = candidate.thumbnailUrl,
                    profileImageUrl = candidate.profileImageUrl,
                    tags = candidate.tags,
                    user = candidate.user,
                    eventTitle = candidate.eventTitle,
                )
            } ?: run {
                val channelLogin = intent.safeStringExtra(KEY_CHANNEL_LOGIN)
                    ?: intent.safeStringExtra("channel_login")
                    ?: intent.safeStringExtra("channelLogin")
                if (!channelLogin.isNullOrBlank()) {
                    Stream(
                        channelId = intent.safeStringExtra(KEY_CHANNEL_ID),
                        channelLogin = channelLogin,
                        channelName = intent.safeStringExtra(KEY_CHANNEL_NAME) ?: channelLogin,
                        source = intent.safeStringExtra(KEY_STREAM_SOURCE) ?: AppConstants.KICK,
                    )
                } else {
                    null
                }
            }

        internal fun hydrateLiveNotificationStream(
            stream: Stream,
            canonicalChannelId: String?,
            livestream: KickChannelLivestream?,
        ): Stream {
            val resolvedCategory = livestream?.category
            return Stream(
                id = livestream?.id?.toString()?.takeIf { it.isNotBlank() } ?: stream.id,
                source = stream.source,
                channelId = canonicalChannelId?.takeIf { it.isNotBlank() },
                channelLogin = stream.channelLogin,
                channelName = stream.channelName,
                playbackUrl = stream.playbackUrl,
                gameId = resolvedCategory?.id?.toString() ?: stream.gameId,
                gameSlug = resolvedCategory?.slug?.takeIf { it.isNotBlank() } ?: stream.gameSlug,
                gameName = resolvedCategory?.name?.takeIf { it.isNotBlank() } ?: stream.gameName,
                title = livestream?.title?.takeIf { it.isNotBlank() } ?: stream.title,
                viewerCount = livestream?.viewerCount ?: stream.viewerCount,
                startedAt = livestream?.createdAt?.takeIf { it.isNotBlank() } ?: stream.startedAt,
                thumbnailUrl = livestream?.thumbnail?.imageUrl?.takeIf { it.isNotBlank() } ?: stream.thumbnailUrl,
                profileImageUrl = stream.profileImageUrl,
                tags = livestream?.tags?.takeIf { it.isNotEmpty() } ?: stream.tags,
                user = stream.user,
                eventTitle = stream.eventTitle,
            )
        }

        internal fun parseOfflineVideoId(intent: Intent): Int? =
            intent.safeIntExtra(KEY_OFFLINE_VIDEO_ID, 0).takeIf { it > 0 }
                ?: intent.safeParcelableExtra(KEY_VIDEO, OfflineVideo::class.java)?.id?.takeIf { it > 0 }
    }

    private lateinit var binding: ActivityMainBinding
    private val viewModel: MainViewModel by viewModels()
    private lateinit var navController: NavController
    var playerFragment: PlayerFragment? = null
        private set
    var multiPovFragment: MultiPovFragment? = null
        private set
    var hasLockedScreenSinceLastPip: Boolean = false
    var hasUserLeaveHint: Boolean = false
        private set
    private var launchingSettings = false
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            lifecycleScope.launch {
                viewModel.checkNetworkStatus.value = true
            }
        }

        override fun onLost(network: Network) {
            lifecycleScope.launch {
                viewModel.checkNetworkStatus.value = true
            }
        }
    }
    private val pipActionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                INTENT_START_AUDIO_ONLY -> {
                    playerFragment?.clearPipDismissState()
                    playerFragment?.startAudioOnly()
                    moveTaskToBack(true)
                }
                INTENT_PLAY_PAUSE_PLAYER -> {
                    if (multiPovFragment != null) {
                        multiPovFragment?.togglePlayPause()
                    } else {
                        playerFragment?.playPause()
                    }
                }
                INTENT_MUTE_UNMUTE_PLAYER -> {
                    if (multiPovFragment != null) {
                        multiPovFragment?.toggleMute()
                    } else {
                        playerFragment?.toggleMute()
                    }
                }
                Intent.ACTION_SCREEN_OFF -> {
                    hasLockedScreenSinceLastPip = true
                }
            }
        }
    }
    @Inject
    lateinit var localFollowChannelRepository: LocalFollowChannelRepository

    @Inject
    lateinit var kickFollowSync: KickFollowSync
    @Inject
    lateinit var kickRepository: KickRepository
    @Inject
    lateinit var kickFollowActions: KickFollowActions
    @Inject
    lateinit var shownNotificationsRepository: ShownNotificationsRepository

    private lateinit var prefs: SharedPreferences
    private var updatePromptDialog: AlertDialog? = null
    private var updateDownloadDialog: AppUpdateDialogHelper.UpdateDownloadDialog? = null
    var settingsResultLauncher: ActivityResultLauncher<Intent>? = null
    var loginResultLauncher: ActivityResultLauncher<Intent>? = null
    var logoutResultLauncher: ActivityResultLauncher<Intent>? = null
    private val unknownAppSourcesLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val pending = consumePendingUpdateDownloadIfPermitted()
        if (pending != null) {
            viewModel.downloadUpdate(pending.first, pending.second)
        } else {
            clearPendingUpdateDownload()
        }
    }
    private val notificationPermissionLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { isGranted: Boolean ->
        if (isGranted) {
            viewModel.syncFcmSubscriptions()
        }
    }

    fun requestNotificationPermissionWithPrimer(forcePrompt: Boolean = false) {
        if (isFinishing || isDestroyed) return
        NotificationPermissionHelper.requestWithPrimerIfNeeded(
            this,
            notificationPermissionLauncher,
            forcePrompt = forcePrompt
        )
    }

    private fun logPlayerShell(message: String) {
        if (BuildConfig.DEBUG && prefs.getBoolean(AppConstants.DEBUG_PLAYER_SHELL_LOGS, false)) {
            Log.d(TAG, message)
        }
    }

    private var videoOpenJob: Job? = null

    //Lifecycle methods

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val player = supportFragmentManager.fragments
            .filterIsInstance<PlayerFragment>()
            .firstOrNull { it.view?.isShown == true }
        if (player != null && player.handleTvKeyEvent(event)) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportFragmentManager.constrainSheets()
        prefs = prefs()
        logLaunchShape("onCreate", intent)
        if (!isTaskRoot && isLauncherIntent(intent)) {
            DiagnosticLogger.w(TAG, "Finishing duplicate launcher task taskId=$taskId flags=${intent?.flags}")
            finish()
            return
        }
        observeAppUpdateResults()
        migrateSettings()
        // Release timestamps also handle reinstalling the same APK without showing it again.
        val lastInstallTime = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0)).lastUpdateTime
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).lastUpdateTime
        }
        if (tokenPrefs().getLong(AppConstants.UPDATE_LAST_INSTALL_TIME, 0L) != lastInstallTime) {
            tokenPrefs().edit {
                putLong(AppConstants.UPDATE_LAST_INSTALL_TIME, lastInstallTime)
                putLong(AppConstants.UPDATE_LAST_CHECKED, lastInstallTime)
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                localFollowChannelRepository.followsChanged.collectLatest {
                    com.xtrakick.app.ui.widget.LiveChannelsWidgetProvider.notifyDataChanged(this@MainActivity)
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                kickFollowActions.failures.collect { failures ->
                    if (failures.isEmpty()) return@collect
                    val activeAccountId = kickFollowActions.accountId()
                    failures.filter { it.accountId == activeAccountId }.forEach { action ->
                        Toast.makeText(this@MainActivity, getString(R.string.kick_follow_update_failed_channel, action.name ?: action.login), Toast.LENGTH_LONG).show()
                        kickFollowActions.dismissFailure(action)
                    }
                }
            }
        }
        observeGoogleSessionRecovery(kickRepository.googleRecovery, kickRepository::verifyGoogleSession) {
            loginResultLauncher?.launch(Intent(this, LoginActivity::class.java))
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                AuthStateHelper.authStateChanged.collectLatest { loggedIn ->
                    if (!kickRepository.googleRecovery.current()) kickRepository.googleRecovery.reset()
                    kickFollowActions.discardOtherAccounts()
                    kickFollowActions.resumePending()
                    kickFollowSync.requestSync()
                    if (loggedIn) {
                        viewModel.syncFcmSubscriptions()
                    }
                }
            }
        }
        applyTheme()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        maybeShowUnexpectedLogoutNotice()
        setNavBarColor(resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT)
        val ignoreCutouts = prefs.getBoolean(AppConstants.UI_DRAW_BEHIND_CUTOUTS, false)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, windowInsets ->
            val insets = if (ignoreCutouts) {
                windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            } else {
                windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime() or WindowInsetsCompat.Type.displayCutout())
            }
            binding.navHostFragment.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                leftMargin = insets.left
                rightMargin = insets.right
            }
            binding.navBarContainer.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                leftMargin = insets.left
                rightMargin = insets.right
            }
            windowInsets
        }
        settingsResultLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            launchingSettings = false
            if (result.resultCode == RESULT_OK) {
                recreate()
            }
        }
        loginResultLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK) {
                viewModel.startKickValidationIfNeeded(this)
                localFollowChannelRepository.notifyFollowsChanged()
                val navHostFragment = supportFragmentManager.findFragmentById(R.id.navHostFragment) as? NavHostFragment
                val navController = navHostFragment?.navController
                if (navController?.currentDestination?.id == R.id.followPagerFragment) {
                    navController.popBackStack(R.id.followPagerFragment, true)
                    navController.navigate(R.id.followPagerFragment)
                } else {
                    navController?.navigate(R.id.followPagerFragment)
                }
                lifecycleScope.launch {
                    kotlinx.coroutines.delay(600)
                    if (!isFinishing && !isDestroyed && NotificationPermissionHelper.shouldPromptContextual(this@MainActivity)) {
                        val hasFollows = runCatching {
                            localFollowChannelRepository.loadFollows().isNotEmpty()
                        }.getOrDefault(false)
                        if (hasFollows) {
                            requestNotificationPermissionWithPrimer()
                        }
                    }
                }
            }
        }
        logoutResultLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            prefs.edit().putBoolean(AppConstants.KEY_CHAT_BAR_VISIBLE, true).apply()
            viewModel.startKickValidationIfNeeded(this)
            localFollowChannelRepository.notifyFollowsChanged()
            val navHostFragment = supportFragmentManager.findFragmentById(R.id.navHostFragment) as? NavHostFragment
            val navController = navHostFragment?.navController
            navController?.currentDestination?.id?.let { destinationId ->
                navController.popBackStack(destinationId, true)
                navController.navigate(destinationId)
            }
        }

        var initialized = savedInstanceState != null
        val connectivityManager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        val networkCapabilities = connectivityManager.getNetworkCapabilities(connectivityManager.activeNetwork)
        val isNetworkAvailableOnCreate = networkCapabilities != null
                && networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                && networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        viewModel.isNetworkAvailable.value = isNetworkAvailableOnCreate
        if (isNetworkAvailableOnCreate) {
            viewModel.startKickValidationIfNeeded(this)
        } else if (!initialized) {
            initialized = true
            Toast.makeText(this, R.string.no_connection, Toast.LENGTH_SHORT).show()
        }
        checkForUpdatesIfOnline(networkCapabilities)
        initNavigation()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.checkNetworkStatus.collectLatest {
                    if (it) {
                        val connectivityManager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
                        val networkCapabilities = connectivityManager.getNetworkCapabilities(connectivityManager.activeNetwork)
                        val isNetworkAvailable = networkCapabilities != null
                                && networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                                && networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                        if (viewModel.isNetworkAvailable.value != isNetworkAvailable) {
                            viewModel.isNetworkAvailable.value = isNetworkAvailable
                            if (initialized) {
                                Toast.makeText(this@MainActivity, if (isNetworkAvailable) R.string.connection_restored else R.string.no_connection, Toast.LENGTH_SHORT).show()
                            } else {
                                initialized = true
                            }
                            if (isNetworkAvailable) {
                                viewModel.startKickValidationIfNeeded(this@MainActivity)
                                viewModel.checkUpdatesIfNeeded(bypassFailureCooldown = true)
                            }
                        }
                        viewModel.checkNetworkStatus.value = false
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.updateInfo.collectLatest { updateInfo ->
                    if (updateInfo != null) {
                        if (updatePromptDialog?.isShowing == true) return@collectLatest
                        updatePromptDialog = AppUpdateDialogHelper.showUpdateDialog(
                            context = this@MainActivity,
                            updateInfo = updateInfo,
                            onUpdate = {
                                if (BuildConfig.DEBUG || prefs.getBoolean(AppConstants.UPDATE_USE_BROWSER, false)) {
                                    try {
                                        val intent = Intent(Intent.ACTION_VIEW, updateInfo.downloadUrl.toUri()).apply {
                                            addCategory(Intent.CATEGORY_BROWSABLE)
                                        }
                                        startActivity(intent)
                                    } catch (e: ActivityNotFoundException) {
                                        Toast.makeText(this@MainActivity, R.string.no_browser_found, Toast.LENGTH_LONG).show()
                                    }
                                } else if (!packageManager.canRequestPackageInstalls()) {
                                    savePendingUpdateDownload(updateInfo.downloadUrl, updateInfo.size)
                                    Toast.makeText(
                                        this@MainActivity,
                                        R.string.update_install_permission_required,
                                        Toast.LENGTH_LONG
                                    ).show()
                                    try {
                                        unknownAppSourcesLauncher.launch(
                                            Intent(
                                                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                                Uri.fromParts("package", packageName, null)
                                            )
                                        )
                                    } catch (_: ActivityNotFoundException) {
                                        clearPendingUpdateDownload()
                                        viewModel.downloadUpdate(updateInfo.downloadUrl, updateInfo.size)
                                    }
                                } else {
                                    viewModel.downloadUpdate(updateInfo.downloadUrl, updateInfo.size)
                                }
                            },
                            onRemindLater = {},
                            onSkip = {
                                tokenPrefs().edit {
                                    putLong(AppConstants.UPDATE_SKIPPED_RELEASE_TIME, updateInfo.updatedAt)
                                    putLong(AppConstants.UPDATE_LAST_CHECKED, updateInfo.updatedAt)
                                }
                            },
                            onDismiss = { dismissed ->
                                if (updatePromptDialog === dismissed) {
                                    updatePromptDialog = null
                                    viewModel.consumeUpdateInfo()
                                }
                            }
                        )
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.updateDownloadProgress.collectLatest { progress ->
                    if (progress != null) {
                        val dialog = updateDownloadDialog
                            ?: AppUpdateDialogHelper.showDownloadDialog(this@MainActivity, progress) {
                                viewModel.cancelUpdateDownload()
                            }.also { updateDownloadDialog = it }
                        dialog.update(progress)
                    } else {
                        updateDownloadDialog?.dismiss()
                        updateDownloadDialog = null
                    }
                }
            }
        }
        connectivityManager.registerNetworkCallback(
            NetworkRequest.Builder().apply {
                addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            }.build(), networkCallback
        )
        isNetworkCallbackRegistered = true
        ContextCompat.registerReceiver(
            this,
            pipActionReceiver,
            IntentFilter().apply {
                addAction(INTENT_START_AUDIO_ONLY)
                addAction(INTENT_PLAY_PAUSE_PLAYER)
                addAction(INTENT_MUTE_UNMUTE_PLAYER)
                addAction(Intent.ACTION_SCREEN_OFF)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        isPipReceiverRegistered = true
        restorePlayerFragment()
        if (savedInstanceState == null) {
            handleIntent(intent)
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.sleepTimerExpired.collectLatest { deadline ->
                    if (viewModel.sleepTimerEndTime == deadline) {
                        viewModel.cancelSleepTimer()
                        playerFragment?.let {
                            it.minimize()
                            it.close()
                            closePlayer()
                        }
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.video.collectLatest { pair ->
                    val video = pair?.first
                    val offset = pair?.second
                    if (video != null) {
                        if (!video.id.isNullOrBlank()) {
                            playerFragment?.let {
                                it.minimize()
                                it.close()
                                closePlayer()
                            }
                            startVideo(video, offset, offset != null)
                        }
                        viewModel.video.value = null
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.videoLoadFailed.collectLatest { errorRes ->
                    if (errorRes != null) {
                        Toast.makeText(this@MainActivity, errorRes, Toast.LENGTH_LONG).show()
                        viewModel.videoLoadFailed.value = null
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.clip.collectLatest { clip ->
                    if (clip != null) {
                        if (!clip.id.isNullOrBlank()) {
                            startClip(clip)
                        }
                        viewModel.clip.value = null
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.clipLoadFailed.collectLatest { failed ->
                    if (failed) {
                        Toast.makeText(this@MainActivity, R.string.video_source_unavailable, Toast.LENGTH_LONG).show()
                        viewModel.clipLoadFailed.value = false
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.user.collectLatest { user ->
                    if (user != null) {
                        if (!user.channelId.isNullOrBlank() || !user.channelLogin.isNullOrBlank()) {
                            playerFragment?.minimize()
                            navController.navigate(
                                ChannelPagerFragmentDirections.actionGlobalChannelPagerFragment(
                                    channelId = user.channelId,
                                    channelLogin = user.channelLogin,
                                    channelName = user.channelName,
                                    channelLogo = user.channelLogo,
                                )
                            )
                        }
                        viewModel.user.value = null
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.game.collectLatest { pair ->
                    if (pair != null) {
                        val game = pair.first
                        val tag = pair.second
                        if (game != null) {
                            playerFragment?.minimize()
                            val resolvedSlug = KickApiHelper.resolveEffectiveCategorySlug(game.gameSlug, game.gameName)
                            val resolvedId = KickApiHelper.sanitizeGameId(game.gameId, resolvedSlug)
                            navController.navigate(
                                if (prefs.getBoolean(AppConstants.UI_GAMEPAGER, true)) {
                                    GamePagerFragmentDirections.actionGlobalGamePagerFragment(
                                        gameId = resolvedId,
                                        gameSlug = resolvedSlug,
                                        gameName = game.gameName,
                                        boxArt = game.boxArt,
                                        tags = tag?.let { arrayOf(it) },
                                    )
                                } else {
                                    GameMediaFragmentDirections.actionGlobalGameMediaFragment(
                                        gameId = resolvedId,
                                        gameSlug = resolvedSlug,
                                        gameName = game.gameName,
                                        boxArt = game.boxArt,
                                        tags = tag?.let { arrayOf(it) },
                                    )
                                }
                            )
                        }
                        viewModel.game.value = null
                    }
                }
            }
        }
        if (prefs.getBoolean(AppConstants.LIVE_NOTIFICATIONS_ENABLED, false) &&
            prefs.getBoolean(AppConstants.LIVE_NOTIFICATIONS_POLLING_BACKUP, false)
        ) {
            enqueueLiveNotificationsPollingWork(this, reenqueue = false)
        } else {
            cancelLiveNotificationsPollingWork(this)
        }
        if (prefs.getBoolean(AppConstants.REWARD_AUTO_CLAIM_ENABLED, false)) {
            RewardClaimScheduler.enable(this)
        } else {
            RewardClaimScheduler.disable(this)
        }
        if (!prefs.getBoolean(AppConstants.KEY_ONBOARDING_COMPLETED, false)) {
            WelcomeDialogFragment.showIfNeeded(this) {
                loginResultLauncher?.launch(Intent(this, LoginActivity::class.java))
            }
        }
    }

    private fun setNavBarColor(isPortrait: Boolean) {
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                window.isNavigationBarContrastEnforced = !isPortrait || !binding.navBarContainer.isVisible
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O -> {
                @Suppress("DEPRECATION")
                window.navigationBarColor = if (isPortrait && binding.navBarContainer.isVisible) {
                    Color.TRANSPARENT
                } else {
                    val isLightTheme = obtainStyledAttributes(intArrayOf(androidx.appcompat.R.attr.isLightTheme)).use {
                        it.getBoolean(0, false)
                    }
                    ContextCompat.getColor(this, if (!isLightTheme) R.color.darkScrim else R.color.lightScrim)
                }
            }
            else -> {
                val isLightTheme = obtainStyledAttributes(intArrayOf(androidx.appcompat.R.attr.isLightTheme)).use {
                    it.getBoolean(0, false)
                }
                @Suppress("DEPRECATION")
                if (!isLightTheme) {
                    window.navigationBarColor = if (isPortrait && binding.navBarContainer.isVisible) {
                        Color.TRANSPARENT
                    } else {
                        ContextCompat.getColor(this, R.color.darkScrim)
                    }
                }
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        setNavBarColor(newConfig.orientation == Configuration.ORIENTATION_PORTRAIT)
    }

    override fun onStart() {
        super.onStart()
        checkForUpdatesIfOnline()
    }

    private fun activeNetworkCapabilities(): NetworkCapabilities? {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        return cm.getNetworkCapabilities(cm.activeNetwork)
    }

    private fun checkForUpdatesIfOnline(
        capabilities: NetworkCapabilities? = activeNetworkCapabilities(),
        fromLauncher: Boolean = false,
    ) {
        viewModel.checkUpdatesIfNeeded(
            fromLauncher = fromLauncher,
            online = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true,
        )
    }

    override fun onResume() {
        super.onResume()
        consumePendingUpdateDownloadIfPermitted()?.let { (url, size) ->
            viewModel.downloadUpdate(url, size)
        }
        kickFollowSync.setFollowingVisible(navController.currentDestination?.id in listOf(R.id.followPagerFragment, R.id.followMediaFragment))
        kickFollowSync.requestSync()
        hasUserLeaveHint = false
        hasLockedScreenSinceLastPip = false
        playerFragment?.clearPipDismissState()
        launchingSettings = false
        reassertPipAutoEnterParams()
        logPlayerShell("onResume restoring existing playerFragment=${playerFragment?.javaClass?.simpleName}")
        restorePlayerFragment()
        multiPovFragment?.updatePictureInPictureParams()
    }

    /**
     * Repairs stale auto-enter PiP params on resume: params updates skipped while the activity
     * was past STARTED (safeSetPictureInPictureParams) could otherwise leave autoEnterEnabled=true
     * with no player open. When a player surface is open it owns the params (remote actions,
     * sourceRectHint, autoEnter) — reasserting here would strip them, so it skips.
     */
    private fun reassertPipAutoEnterParams() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            !packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
        ) {
            return
        }
        val playerOwnsParams = viewModel.isPlayerOpened && !hasLockedScreenSinceLastPip &&
            prefs.getBoolean(AppConstants.PLAYER_PICTURE_IN_PICTURE, true) &&
            (!viewModel.isMultiPovOpened || prefs.getBoolean(AppConstants.MULTIPOV_PIP_FOCUSED, true))
        if (playerOwnsParams) return
        safeSetPictureInPictureParams(
            PictureInPictureParams.Builder()
                .setAspectRatio(Rational(16, 9))
                .setAutoEnterEnabled(false)
                .setSeamlessResizeEnabled(true)
                .build()
        )
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) kickFollowSync.setFollowingVisible(false)
        if (!hasUserLeaveHint ||
            (getSystemService(POWER_SERVICE) as? PowerManager)?.isInteractive == false ||
            (getSystemService(KEYGUARD_SERVICE) as? KeyguardManager)?.isKeyguardLocked == true
        ) {
            hasLockedScreenSinceLastPip = true
        }
    }

    private fun maybeShowUnexpectedLogoutNotice() {
        if (!KickApp.showUnexpectedLogoutNoticeThisProcess && !AuthStateHelper.hasPendingUnexpectedLogoutNotice(this)) {
            return
        }
        KickApp.showUnexpectedLogoutNoticeThisProcess = false
        AuthStateHelper.clearUnexpectedLogoutNotice(this)
        if (!AuthStateHelper.isKickLoggedIn(this)) {
            Toast.makeText(this, R.string.token_expired, Toast.LENGTH_LONG).show()
            lifecycleScope.launch {
                localFollowChannelRepository.clearKickFollows()
                prefs.edit().remove(AppConstants.KICK_FOLLOW_MARK_DONE).apply()
            }
        }
    }

    private var isNetworkCallbackRegistered = false
    private var isPipReceiverRegistered = false

    override fun onDestroy() {
        val connectivityManager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        if (isNetworkCallbackRegistered) {
            try {
                connectivityManager.unregisterNetworkCallback(networkCallback)
            } catch (e: IllegalArgumentException) {
                DiagnosticLogger.w("MainActivity", "NetworkCallback unregister ignored: ${e.message}")
            } finally {
                isNetworkCallbackRegistered = false
            }
        }
        if (isPipReceiverRegistered) {
            try {
                unregisterReceiver(pipActionReceiver)
            } catch (e: IllegalArgumentException) {
                DiagnosticLogger.w("MainActivity", "PipReceiver unregister ignored: ${e.message}")
            } finally {
                isPipReceiverRegistered = false
            }
        }
        if (isFinishing && playerFragment?.shouldContinuePlaybackInBackground() != true) {
            playerFragment?.close()
        }
        val promptDialog = updatePromptDialog
        updatePromptDialog = null
        promptDialog?.dismiss()
        updateDownloadDialog?.dismiss()
        updateDownloadDialog = null
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        logLaunchShape("onNewIntent", intent)
        if (isLauncherIntent(intent)) {
            checkForUpdatesIfOnline(fromLauncher = true)
        }
        handleIntent(intent)
    }

    private fun isLauncherIntent(intent: Intent?): Boolean =
        intent?.action == Intent.ACTION_MAIN &&
            (intent.hasCategory(Intent.CATEGORY_LAUNCHER) || intent.hasCategory(Intent.CATEGORY_LEANBACK_LAUNCHER))

    private fun logLaunchShape(source: String, intent: Intent?) {
        // Lifecycle shape is useful in logcat while debugging launch tasks, but is not an
        // "important warning" for diagnostic file export (it dominated prior exports).
        DiagnosticLogger.i(
            TAG,
            "$source taskId=$taskId isTaskRoot=$isTaskRoot action=${intent?.action} " +
                "categories=${intent?.categories?.joinToString(",") ?: "-"} flags=${intent?.flags ?: 0} " +
                "dataHost=${intent?.data?.host ?: "-"}"
        )
    }

    private fun restartActivity() {
        finish()
        startActivity(
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            },
            ActivityOptions.makeCustomAnimation(this, 0, 0).toBundle()
        )
    }

    private fun isScreenInteractive(): Boolean {
        val powerManager = getSystemService(POWER_SERVICE) as? PowerManager
        if (powerManager?.isInteractive == false) return false
        val keyguardManager = getSystemService(KEYGUARD_SERVICE) as? KeyguardManager
        if (keyguardManager?.isKeyguardLocked == true) return false
        return true
    }

    override fun onUserLeaveHint() {
        hasUserLeaveHint = true
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE) &&
            prefs.getBoolean(AppConstants.PLAYER_PICTURE_IN_PICTURE, true)
        ) {
            if (!isInPictureInPictureMode && isScreenInteractive()) {
                try {
                    if (multiPovFragment?.canEnterPictureInPicture() == true) {
                        multiPovFragment?.enterFocusedPip()
                    } else if (playerFragment?.canEnterPictureInPicture() == true) {
                        playerFragment?.enterPictureInPicture()
                    }
                } catch (e: IllegalStateException) {
                    //device doesn't support PIP
                }
            }
        }
    }

    private fun handleIntent(intent: Intent?) {
        if (intent == null || intent.safeBooleanExtra(EXTRA_INTENT_HANDLED, false)) {
            return
        }
        when (intent.action) {
            Intent.ACTION_VIEW,
            INTENT_LIVE_NOTIFICATION,
            INTENT_OPEN_DOWNLOADS_TAB,
            INTENT_OPEN_DOWNLOADED_VIDEO,
            INTENT_OPEN_PLAYER -> runCatching { intent.putExtra(EXTRA_INTENT_HANDLED, true) }.onFailure {
                // On API < 33, mutating a bundle with a stale Parcelable triggers eager
                // unparceling and throws BadParcelableException; scrub and mark handled.
                intent.replaceExtras(Bundle().apply { putBoolean(EXTRA_INTENT_HANDLED, true) })
            }
        }
        when (intent.action) {
            Intent.ACTION_VIEW -> {
                val url = intent.data?.toString()
                if (url != null) {
                    when (val link = KickLinkRouter.parse(url)) {
                        is KickLink.Video -> {
                            viewModel.loadVideo(
                                videoId = link.videoId,
                                offset = link.offsetMs,
                                channelLogin = link.channelLogin,
                            )
                        }
                        is KickLink.Clip -> {
                            viewModel.loadClip(
                                clipId = link.clipId,
                                channelLogin = link.channelLogin,
                            )
                        }
                        is KickLink.Category -> {
                            viewModel.loadGame(
                                gameSlug = link.slug,
                                tag = link.tag,
                                networkLibrary = prefs.getString(AppConstants.NETWORK_LIBRARY, "OkHttp"),
                                kickWebHeaders = KickApiHelper.getKickWebHeaders(this),
                                kickPublicApiHeaders = KickApiHelper.getKickPublicApiHeaders(this),
                                enableIntegrity = prefs.getBoolean(AppConstants.ENABLE_INTEGRITY, false),
                            )
                        }
                        is KickLink.Tag -> {
                            playerFragment?.minimize()
                            navController.navigate(
                                TopStreamsFragmentDirections.actionGlobalTopFragment(
                                    tags = arrayOf(link.tag)
                                )
                            )
                        }
                        KickLink.DirectoryAll -> {
                            playerFragment?.minimize()
                            navController.navigate(
                                TopStreamsFragmentDirections.actionGlobalTopFragment()
                            )
                        }
                        KickLink.Directory -> {
                            playerFragment?.minimize()
                            navController.navigate(
                                GamesFragmentDirections.actionGlobalGamesFragment()
                            )
                        }
                        is KickLink.User -> {
                            viewModel.loadUser(
                                login = link.channelLogin,
                                networkLibrary = prefs.getString(AppConstants.NETWORK_LIBRARY, "OkHttp"),
                                kickWebHeaders = KickApiHelper.getKickWebHeaders(this),
                                kickPublicApiHeaders = KickApiHelper.getKickPublicApiHeaders(this),
                                enableIntegrity = prefs.getBoolean(AppConstants.ENABLE_INTEGRITY, false),
                            )
                        }
                        null -> {
                            // Unsupported or unroutable Kick URL
                        }
                    }
                }
            }
            INTENT_LIVE_NOTIFICATION -> {
                val stream = parseLiveNotificationStream(intent)
                if (stream != null) {
                    val login = stream.channelLogin?.trim()?.takeIf { it.isNotBlank() }
                    if (login != null) {
                        lifecycleScope.launch {
                            val cachedChannel = kickRepository.getCachedChannel(login)
                            var canonicalId = cachedChannel?.id?.toString()?.takeIf { it.isNotBlank() }
                            if (stream.profileImageUrl.isNullOrBlank()) {
                                stream.profileImageUrl = cachedChannel?.user?.profileImage
                                    ?: runCatching {
                                        localFollowChannelRepository.getFollow(canonicalId, login)?.channelLogo
                                    }.getOrNull()?.takeIf { it.isNotBlank() }
                            }
                            val livestream = if (stream.profileImageUrl.isNullOrBlank() || canonicalId.isNullOrBlank()) {
                                val channel = runCatching { kickRepository.getChannel(login) }.getOrNull()
                                channel?.id?.toString()?.takeIf { it.isNotBlank() }?.let { canonicalId = it }
                                channel?.user?.profileImage?.takeIf { it.isNotBlank() }?.let { stream.profileImageUrl = it }
                                channel?.livestream ?: runCatching { kickRepository.getChannelLivestream(login) }.getOrNull()
                            } else {
                                runCatching { kickRepository.getChannelLivestream(login) }.getOrNull()
                            }
                            val hydratedStream = hydrateLiveNotificationStream(stream, canonicalId, livestream)
                            hydratedStream.profileImageUrl?.takeIf { it.isNotBlank() }?.let { logo ->
                                val existing = runCatching { localFollowChannelRepository.getFollow(hydratedStream.channelId, login) }.getOrNull()
                                if (existing != null && existing.channelLogo != logo) {
                                    localFollowChannelRepository.upsertLocalFollow(hydratedStream.channelId, login, hydratedStream.channelName, logo)
                                }
                            }
                            if (livestream != null) {
                                val isAudioOnly = intent.safeBooleanExtra(KEY_AUDIO_ONLY, false)
                                startStream(hydratedStream)
                                if (isAudioOnly) {
                                    playerFragment?.startAudioOnly()
                                }
                            } else {
                                Toast.makeText(this@MainActivity, R.string.stream_ended, Toast.LENGTH_SHORT).show()
                                playerFragment?.minimize()
                                navController.navigate(
                                    ChannelPagerFragmentDirections.actionGlobalChannelPagerFragment(
                                        channelId = hydratedStream.channelId,
                                        channelLogin = login,
                                        channelName = hydratedStream.channelName,
                                        channelLogo = hydratedStream.channelLogo,
                                    )
                                )
                            }
                        }
                    }
                }
            }
            INTENT_OPEN_DOWNLOADS_TAB -> {
                binding.navBar.selectedItemId = if (prefs.getBoolean(AppConstants.UI_SAVEDPAGER, true)) {
                    R.id.savedPagerFragment
                } else {
                    R.id.savedMediaFragment
                }
            }
            INTENT_OPEN_DOWNLOADED_VIDEO -> {
                val offlineVideoId = parseOfflineVideoId(intent)
                if (offlineVideoId != null) {
                    lifecycleScope.launch {
                        viewModel.getOfflineVideoById(offlineVideoId)?.let { verified ->
                            startOfflineVideo(verified)
                        }
                    }
                }
            }
            INTENT_OPEN_PLAYER -> {
                multiPovFragment?.maximize()
                if (playerFragment != null) {
                    playerFragment?.maximize()
                } else {
                    PlaybackService.stopService(this)
                    IvsPlayerService.stopService(this)
                }
            }
        }
    }

//Navigation listeners

    fun startStream(
        stream: Stream,
        resolvedUrl: String? = null,
        forceStandardLiveEngine: Boolean = false,
        rewindUrl: String? = null,
        rewindPositionMs: Long? = null,
    ) {
        lifecycleScope.launch {
            val _ = runCatching {
                val startedAtMs = stream.startedAt?.takeUnless { it.isBlank() }
                    ?.let { KickApiHelper.parseIso8601DateUTC(it) }
                shownNotificationsRepository.markStreamSessionShown(
                    channelId = stream.channelId,
                    channelLogin = stream.channelLogin,
                    startedAtMs = startedAtMs,
                )
            }
        }
        closeMultiPovInternal()
        val effectiveResolvedUrl = when {
            !resolvedUrl.isNullOrBlank() -> resolvedUrl
            stream.source != AppConstants.KICK -> stream.playbackUrl
            else -> null
        }
        val fragment = if (rewindUrl != null) {
            createModernPlayerFragment(stream, effectiveResolvedUrl, forceStandardLiveEngine)
        } else {
            createStreamFragment(stream, effectiveResolvedUrl, forceStandardLiveEngine)
        }
        if (rewindUrl != null && rewindPositionMs != null) fragment.setInitialLiveRewind(rewindUrl, rewindPositionMs)
        startPlayer(fragment)
    }

    fun startMultiPov(
        streams: List<Stream>,
        resolvedUrls: Map<String, String> = emptyMap(),
        focusedKey: String? = null,
    ) {
        if (isFinishing || isDestroyed) return
        if (!prefs.getBoolean(AppConstants.MULTIPOV_ENABLED, true)) {
            streams.firstOrNull()?.let { stream ->
                startStream(stream, resolvedUrls[stream.multiPovKey()])
            }
            return
        }
        if (streams.isEmpty()) return
        playerFragment?.close()
        playerFragment = null
        PlaybackService.stopService(this)
        IvsPlayerService.stopService(this)
        closeMultiPovInternal()
        val fragment = MultiPovFragment.newInstance(
            streams = streams,
            resolvedUrls = resolvedUrls,
            focusedKey = focusedKey,
        )
        multiPovFragment = fragment
        supportFragmentManager.beginTransaction()
            .replace(R.id.playerContainer, fragment)
            .commit()
        viewModel.isPlayerOpened = true
        viewModel.isMultiPovOpened = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            val pipEnabled = !hasLockedScreenSinceLastPip &&
                prefs.getBoolean(AppConstants.PLAYER_PICTURE_IN_PICTURE, true) &&
                prefs.getBoolean(AppConstants.MULTIPOV_PIP_FOCUSED, true)
            safeSetPictureInPictureParams(
                PictureInPictureParams.Builder()
                    .setAutoEnterEnabled(pipEnabled)
                    .setSeamlessResizeEnabled(true)
                    .build()
            )
        }
    }

    fun expandMultiPovFocus(stream: Stream, resolvedUrl: String?) {
        closeMultiPovInternal()
        startStream(stream, resolvedUrl)
    }

    fun closeMultiPov() {
        closeMultiPovInternal()
        viewModel.isPlayerOpened = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            safeSetPictureInPictureParams(PictureInPictureParams.Builder().setAutoEnterEnabled(false).setSeamlessResizeEnabled(true).build())
        }
    }

    private fun closeMultiPovInternal() {
        val fragment = multiPovFragment
            ?: supportFragmentManager.findFragmentById(R.id.playerContainer) as? MultiPovFragment
        if (fragment != null) {
            supportFragmentManager.beginTransaction()
                .remove(fragment)
                .commitAllowingStateLoss()
        }
        multiPovFragment = null
        viewModel.isMultiPovOpened = false
    }

    fun launchSettings() {
        launchingSettings = true
        settingsResultLauncher?.launch(Intent(this, com.xtrakick.app.ui.settings.SettingsActivity::class.java))
    }

    fun navigateTo(destinationId: Int) {
        playerFragment?.minimize()
        navController.navigate(destinationId)
    }

    fun isLaunchingSettings(): Boolean = launchingSettings

    fun startVideo(video: Video, offset: Long?, ignoreSavedPosition: Boolean = false) {
        videoOpenJob?.cancel()
        val liveRecording = video.isLive && video.source == AppConstants.KICK
        if (!ignoreSavedPosition && liveRecording) {
            videoOpenJob = lifecycleScope.launch {
                // Resolving the live broadcast can take a moment on slow connections;
                // only surface a hint when it genuinely does.
                val slowResolveHint = launch {
                    kotlinx.coroutines.delay(1500L)
                    Toast.makeText(this@MainActivity, R.string.opening_stream, Toast.LENGTH_SHORT).show()
                }
                try {
                    val live = try {
                        kickRepository.resolveLiveVideo(video)
                    } catch (error: kotlinx.coroutines.CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        null
                    }
                    if (isFinishing || isDestroyed) return@launch
                    if (live != null) {
                        val recording = if (offset != null) {
                            try {
                                kickRepository.getLiveVodInfo(video.channelLogin.orEmpty(), live.id, live.startedAt)
                            } catch (error: kotlinx.coroutines.CancellationException) {
                                throw error
                            } catch (_: Exception) {
                                null
                            }
                        } else null
                        if (offset != null && recording == null) {
                            Toast.makeText(this@MainActivity, R.string.rewind_unavailable, Toast.LENGTH_SHORT).show()
                        }
                        startStream(live, rewindUrl = recording?.url, rewindPositionMs = offset)
                    } else {
                        startReplayVideo(video, offset, ignoreSavedPosition)
                    }
                } finally {
                    slowResolveHint.cancel()
                }
            }
            return
        }
        startReplayVideo(video, offset, ignoreSavedPosition)
    }

    private fun startReplayVideo(video: Video, offset: Long?, ignoreSavedPosition: Boolean) {
        closeMultiPovInternal()
        val fragment = Media3Fragment.newInstance(video, offset, ignoreSavedPosition)
        startPlayer(fragment)
    }

    fun startClip(clip: Clip) {
        closeMultiPovInternal()
        val fragment = Media3Fragment.newInstance(clip)
        startPlayer(fragment)
    }

    fun loadClip(clipId: String) {
        viewModel.loadClip(clipId)
    }

    fun startOfflineVideo(video: OfflineVideo) {
        val stillThere = runCatching { com.xtrakick.app.util.DownloadStorage.exists(this, video.url) }.getOrDefault(false)
        if (!stillThere) {
            Toast.makeText(this, getString(R.string.download_unavailable), Toast.LENGTH_SHORT).show()
            return
        }
        closeMultiPovInternal()
        val fragment = Media3Fragment.newInstance(video)
        startPlayer(fragment)
    }

    private fun createStreamFragment(stream: Stream, resolvedUrl: String?, forceStandardLiveEngine: Boolean): PlayerFragment {
        return if (KickLivePlayback.shouldUseIvs(
                streamSource = stream.source,
                enginePreference = prefs.getString(AppConstants.PLAYER_KICK_LIVE_ENGINE, KickLivePlayback.ENGINE_IVS),
                forceStandardEngine = forceStandardLiveEngine
            )
        ) {
            IvsPlayerFragment.newInstance(stream, resolvedUrl, forceStandardLiveEngine)
        } else {
            createModernPlayerFragment(stream, resolvedUrl, forceStandardLiveEngine)
        }
    }

    private fun createModernPlayerFragment(stream: Stream, resolvedUrl: String?, forceStandardLiveEngine: Boolean): PlayerFragment {
        return Media3Fragment.newInstance(stream, resolvedUrl, forceStandardLiveEngine)
    }

//Player methods

    private fun startPlayer(fragment: PlayerFragment) {
        videoOpenJob?.cancel()
        videoOpenJob = null
        if (isFinishing || isDestroyed) {
            logPlayerShell(
                "startPlayer ignored finishing=$isFinishing destroyed=$isDestroyed " +
                    "fragment=${fragment.javaClass.simpleName}"
            )
            return
        }
        logPlayerShell(
            "startPlayer fragment=${fragment.javaClass.simpleName} replacing=${playerFragment?.javaClass?.simpleName}"
        )
        // Enforce cross-engine mutual exclusivity: starting IVS stops Media3, starting Media3 stops IVS.
        if (fragment is IvsPlayerFragment) {
            PlaybackService.stopService(this)
        } else if (fragment is Media3Fragment) {
            IvsPlayerService.stopService(this)
        }
        closeMultiPovInternal()
        playerFragment?.close()
        playerFragment = fragment
        // Intent coroutines (handleIntent) can resume after the activity is already
        // stopped and state-saved; commit() would throw IllegalStateException there.
        supportFragmentManager.beginTransaction()
            .replace(R.id.playerContainer, fragment)
            .commitAllowingStateLoss()
        viewModel.isPlayerOpened = true
        viewModel.isMultiPovOpened = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE) &&
            prefs.getBoolean(AppConstants.PLAYER_PICTURE_IN_PICTURE, true)
        ) {
            val allowAutoEnter = !hasLockedScreenSinceLastPip
            safeSetPictureInPictureParams(
                PictureInPictureParams.Builder()
                    .setAspectRatio(Rational(16, 9))
                    .setAutoEnterEnabled(allowAutoEnter)
                    .setSeamlessResizeEnabled(true)
                    .build()
            )
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        hasLockedScreenSinceLastPip = false
    }

    fun closePlayer() {
        videoOpenJob?.cancel()
        videoOpenJob = null
        val containerFragment = supportFragmentManager.findFragmentById(R.id.playerContainer)
        if (containerFragment != null) {
            (containerFragment as? PlayerFragment)?.close()
            if (!supportFragmentManager.isDestroyed) {
                supportFragmentManager.beginTransaction()
                    .setTransition(FragmentTransaction.TRANSIT_FRAGMENT_FADE)
                    .remove(containerFragment)
                    .commitAllowingStateLoss()
            }
        }
        playerFragment?.close()
        playerFragment = null
        multiPovFragment = null
        PlaybackService.stopService(this)
        IvsPlayerService.stopService(this)
        viewModel.isPlayerOpened = false
        viewModel.isMultiPovOpened = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            safeSetPictureInPictureParams(PictureInPictureParams.Builder().setAutoEnterEnabled(false).setSeamlessResizeEnabled(true).build())
        }
        viewModel.cancelSleepTimer()
    }

    private fun restorePlayerFragment() {
        if (multiPovFragment == null) {
            multiPovFragment =
                supportFragmentManager.findFragmentById(R.id.playerContainer) as? MultiPovFragment
            if (multiPovFragment != null) {
                viewModel.isMultiPovOpened = true
                viewModel.isPlayerOpened = true
                logPlayerShell("restorePlayerFragment found MultiPovFragment")
            }
        }
        if (playerFragment == null) {
            playerFragment = supportFragmentManager.findFragmentById(R.id.playerContainer) as? PlayerFragment
            logPlayerShell("restorePlayerFragment found=${playerFragment?.javaClass?.simpleName}")
        } else {
            val fragment = playerFragment
            logPlayerShell(
                "restorePlayerFragment existing=${fragment?.javaClass?.simpleName} " +
                    "viewReady=${fragment?.view != null} isPlayerOpened=${viewModel.isPlayerOpened}"
            )
            // maximize() relayouts for the full window (showing chat in portrait),
            // which crushes the video surface to 0x0 inside the small PiP window —
            // black video after unlocking. The fragment manages PiP layout itself.
            val inPipMode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && isInPictureInPictureMode
            if (
                viewModel.isPlayerOpened &&
                fragment?.view != null &&
                fragment.secondViewIsHidden() &&
                !inPipMode &&
                prefs.getBoolean(AppConstants.PLAYER_PICTURE_IN_PICTURE, true)
            ) {
                logPlayerShell("restorePlayerFragment maximizing existing player")
                fragment.maximize()
            }
        }
    }

    fun setSleepTimer(duration: Long) {
        viewModel.scheduleSleepTimer(duration)
        (playerFragment as? IvsPlayerFragment)?.setServiceSleepTimer(duration)
    }

    fun getSleepTimerTimeLeft(): Long {
        return viewModel.sleepTimerEndTime - System.currentTimeMillis()
    }

    fun downloadStream(filesDir: String, id: String?, title: String?, startedAt: String?, channelId: String?, channelLogin: String?, channelName: String?, channelLogo: String?, thumbnail: String?, gameId: String?, gameSlug: String?, gameName: String?, downloadPath: String, quality: String, downloadChat: Boolean, downloadChatEmotes: Boolean, wifiOnly: Boolean) {
        viewModel.downloadStream(prefs.getString(AppConstants.NETWORK_LIBRARY, "OkHttp"), filesDir, id, title, startedAt, channelId, channelLogin, channelName, channelLogo, thumbnail, gameId, gameSlug, gameName, downloadPath, quality, downloadChat, downloadChatEmotes, wifiOnly)
    }

    fun downloadVideo(filesDir: String, id: String?, title: String?, uploadDate: String?, type: String?, channelId: String?, channelLogin: String?, channelName: String?, channelLogo: String?, thumbnail: String?, gameId: String?, gameSlug: String?, gameName: String?, url: String, downloadPath: String, quality: String, from: Long, to: Long, downloadChat: Boolean, downloadChatEmotes: Boolean, playlistToFile: Boolean, wifiOnly: Boolean) {
        viewModel.downloadVideo(prefs.getString(AppConstants.NETWORK_LIBRARY, "OkHttp"), filesDir, id, title, uploadDate, type, channelId, channelLogin, channelName, channelLogo, thumbnail, gameId, gameSlug, gameName, url, downloadPath, quality, from, to, downloadChat, downloadChatEmotes, playlistToFile, wifiOnly)
    }

    fun downloadClip(filesDir: String, clipId: String?, title: String?, uploadDate: String?, duration: Double?, videoId: String?, vodOffset: Int?, channelId: String?, channelLogin: String?, channelName: String?, channelLogo: String?, thumbnail: String?, gameId: String?, gameSlug: String?, gameName: String?, url: String, downloadPath: String, quality: String, downloadChat: Boolean, downloadChatEmotes: Boolean, playlistToFile: Boolean, wifiOnly: Boolean) {
        viewModel.downloadClip(prefs.getString(AppConstants.NETWORK_LIBRARY, "OkHttp"), filesDir, clipId, title, uploadDate, duration, videoId, vodOffset, channelId, channelLogin, channelName, channelLogo, thumbnail, gameId, gameSlug, gameName, url, downloadPath, quality, downloadChat, downloadChatEmotes, playlistToFile, wifiOnly)
    }

    fun popFragment() {
        navController.navigateUp()
    }

    private fun initNavigation() {
        navController = (supportFragmentManager.findFragmentById(R.id.navHostFragment) as NavHostFragment).navController
        navController.addOnDestinationChangedListener { _, destination, _ ->
            kickFollowSync.setFollowingVisible(
                destination.id in listOf(R.id.followPagerFragment, R.id.followMediaFragment)
            )
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) kickFollowSync.requestSync()
        }
        val tabList = prefs.getString(AppConstants.UI_NAVIGATION_TAB_LIST, null).let { tabPref ->
            val defaultTabs = AppConstants.DEFAULT_NAVIGATION_TAB_LIST.split(',')
            if (tabPref != null) {
                val list = tabPref.split(',').filter { item ->
                    defaultTabs.find { it.first() == item.first() } != null
                }.toMutableList()
                defaultTabs.forEachIndexed { index, item ->
                    if (list.find { it.first() == item.first() } == null) {
                        list.add(index, item)
                    }
                }
                list
            } else defaultTabs
        }
        navController.setGraph(navController.navInflater.inflate(R.navigation.nav_graph).also {
            val startOnFollowed = prefs.getString(AppConstants.UI_STARTONFOLLOWED, "1")?.toIntOrNull() ?: 1
            val isLoggedIn = com.xtrakick.app.util.AuthStateHelper.isKickLoggedIn(this)
            val defaultItem = tabList.find { it.split(':')[1] != "0" }?.split(':')[0] ?: "1"
            when {
                (isLoggedIn && startOnFollowed < 2) || (!isLoggedIn && startOnFollowed == 0) || defaultItem == "2" -> {
                    if (prefs.getBoolean(AppConstants.UI_FOLLOWPAGER, true)) {
                        it.setStartDestination(R.id.followPagerFragment)
                    } else {
                        it.setStartDestination(R.id.followMediaFragment)
                    }
                }
                defaultItem == "0" -> it.setStartDestination(R.id.rootGamesFragment)
                defaultItem == "3" -> {
                    if (prefs.getBoolean(AppConstants.UI_SAVEDPAGER, true)) {
                        it.setStartDestination(R.id.savedPagerFragment)
                    } else {
                        it.setStartDestination(R.id.savedMediaFragment)
                    }
                }
            }
        }, null)
        binding.navBar.apply {
            if (!prefs.getBoolean(AppConstants.UI_THEME_BOTTOM_NAV_COLOR, true) && prefs.getBoolean(AppConstants.UI_THEME_MATERIAL3, true)) {
                setBackgroundColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurface))
            }
            if (tabList.any { it.split(':')[2] != "0" }) {
                tabList.forEach {
                    val split = it.split(':')
                    val key = split[0]
                    val enabled = split[2] != "0"
                    if (enabled) {
                        when (key) {
                            "0" -> menu.add(Menu.NONE, R.id.rootGamesFragment, Menu.NONE, R.string.games).setIcon(R.drawable.ic_games_black_24dp)
                            "1" -> menu.add(Menu.NONE, R.id.rootTopFragment, Menu.NONE, R.string.popular).setIcon(R.drawable.ic_trending_up_black_24dp)
                            "2" -> {
                                if (prefs.getBoolean(AppConstants.UI_FOLLOWPAGER, true)) {
                                    menu.add(Menu.NONE, R.id.followPagerFragment, Menu.NONE, R.string.following).setIcon(R.drawable.ic_favorite_black_24dp)
                                } else {
                                    menu.add(Menu.NONE, R.id.followMediaFragment, Menu.NONE, R.string.following).setIcon(R.drawable.ic_favorite_black_24dp)
                                }
                            }
                            "3" -> {
                                if (prefs.getBoolean(AppConstants.UI_SAVEDPAGER, true)) {
                                    menu.add(Menu.NONE, R.id.savedPagerFragment, Menu.NONE, R.string.saved).setIcon(R.drawable.ic_file_download_black_24dp)
                                } else {
                                    menu.add(Menu.NONE, R.id.savedMediaFragment, Menu.NONE, R.string.saved).setIcon(R.drawable.ic_file_download_black_24dp)
                                }
                            }
                        }
                    }
                }
            } else {
                binding.navBarContainer.visibility = View.GONE
            }
            setupWithNavController(navController)
            setOnItemSelectedListener {
                NavigationUI.onNavDestinationSelected(it, navController)
                return@setOnItemSelectedListener true
            }
            setOnItemReselectedListener {
                if (!navController.popBackStack(it.itemId, false)) {
                    val currentFragment = supportFragmentManager.findFragmentById(R.id.navHostFragment)?.childFragmentManager?.fragments?.getOrNull(0)
                    if (currentFragment is Scrollable) {
                        currentFragment.scrollToTop()
                    }
                }
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun migrateSettings() {
        val version = prefs.getInt(AppConstants.SETTINGS_VERSION, 0).let {
            if (it == 0 && !prefs.getBoolean(AppConstants.FIRST_LAUNCH2, true)) {
                when {
                    !prefs.getBoolean(AppConstants.FIRST_LAUNCH9, true) -> 8
                    !prefs.getBoolean(AppConstants.FIRST_LAUNCH8, true) -> 7
                    !prefs.getBoolean(AppConstants.FIRST_LAUNCH7, true) -> 6
                    !prefs.getBoolean(AppConstants.FIRST_LAUNCH6, true) -> 5
                    !prefs.getBoolean(AppConstants.FIRST_LAUNCH5, true) -> 4
                    !prefs.getBoolean(AppConstants.FIRST_LAUNCH3, true) -> 3
                    !prefs.getBoolean(AppConstants.FIRST_LAUNCH1, true) -> 2
                    else -> 1
                }
            } else {
                it
            }
        }
        if (version < 1) {
            prefs.edit {
                putInt(AppConstants.LANDSCAPE_CHAT_WIDTH, 30)
                if (resources.getBoolean(R.bool.isTablet)) {
                    putString(AppConstants.PORTRAIT_COLUMN_COUNT, "2")
                    putString(AppConstants.LANDSCAPE_COLUMN_COUNT, "3")
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    putString(AppConstants.THEME, "4")
                }
            }
        }
        if (version < 4) {
            // Stop seeding Twitch client IDs into GQL prefs. Clear known Twitch defaults when no token.
            prefs.edit {
                val knownTwitchClientIds = setOf(
                    "kd1unb4b3q4t58fwlpcbzcbnm76a8fp",
                    "ue6666qo983tsx6so1t0vnawi233wa",
                )
                val currentClientId = prefs().getString(AppConstants.GQL_CLIENT_ID2, null)
                if (currentClientId in knownTwitchClientIds && prefs().getString(AppConstants.GQL_TOKEN2, null).isNullOrBlank()) {
                    remove(AppConstants.GQL_CLIENT_ID2)
                }
            }
        }
        if (version < 5) {
            prefs.edit {
                if (prefs.getString(AppConstants.PLAYER_PROXY, "1")?.toIntOrNull() == 0) {
                    putBoolean(AppConstants.PLAYER_STREAM_PROXY, true)
                }
            }
        }
        if (version < 6) {
            prefs.edit {
                when {
                    MediaCodecSelector.DEFAULT.getDecoderInfos(MimeTypes.VIDEO_H265, false, false).none { it.hardwareAccelerated } -> {
                        putString(AppConstants.TOKEN_SUPPORTED_CODECS, "h264")
                    }
                    MediaCodecSelector.DEFAULT.getDecoderInfos(MimeTypes.VIDEO_AV1, false, false).none { it.hardwareAccelerated } -> {
                        putString(AppConstants.TOKEN_SUPPORTED_CODECS, "h265,h264")
                    }
                }
            }
        }
        if (version < 7) {
            prefs.edit {
                if (prefs.getString(AppConstants.UI_CUTOUTMODE, "0") == "1") {
                    putBoolean(AppConstants.UI_DRAW_BEHIND_CUTOUTS, true)
                }
            }
        }
        if (version < 8) {
            tokenPrefs().edit {
                putString(AppConstants.USER_ID, prefs.getString(AppConstants.USER_ID, null))
                putString(AppConstants.USERNAME, prefs.getString(AppConstants.USERNAME, null))
                putString(AppConstants.TOKEN, prefs.getString(AppConstants.TOKEN, null))
                putString(AppConstants.GQL_TOKEN2, prefs.getString(AppConstants.GQL_TOKEN2, null))
                putString(AppConstants.GQL_HEADERS, prefs.getString(AppConstants.GQL_HEADERS, null))
                putLong(AppConstants.INTEGRITY_EXPIRATION, prefs.getLong(AppConstants.INTEGRITY_EXPIRATION, 0))
            }
            prefs.edit {
                remove(AppConstants.USER_ID)
                remove(AppConstants.USERNAME)
                remove(AppConstants.TOKEN)
                remove(AppConstants.GQL_TOKEN)
                remove(AppConstants.GQL_TOKEN2)
                remove(AppConstants.GQL_HEADERS)
                remove(AppConstants.INTEGRITY_EXPIRATION)
            }
        }
        if (version < 9) {
            prefs.edit {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                    putBoolean(AppConstants.CHAT_USE_WEBP, false)
                }
            }
        }
        if (version < 10) {
            viewModel.deleteOldImages()
            prefs.edit {
                prefs.getString(AppConstants.PLAYER_BACKGROUND_PLAYBACK, "0")?.let {
                    if (it == "1") {
                        putBoolean(AppConstants.PLAYER_PICTURE_IN_PICTURE, false)
                    } else if (it == "2") {
                        putBoolean(AppConstants.PLAYER_PICTURE_IN_PICTURE, false)
                        putBoolean(AppConstants.PLAYER_BACKGROUND_AUDIO, false)
                    }
                }
            }
        }
        if (version < 11) {
            prefs.edit {
                val tabs = prefs.getStringSet(AppConstants.UI_NAVIGATION_TABS, null)?.toSortedSet()
                val defaultPage = prefs.getString(AppConstants.UI_DEFAULT_PAGE, null)
                if (tabs != null || defaultPage != null) {
                    val set = tabs ?: setOf("0", "1", "2", "3")
                    val default = defaultPage ?: "1"
                    val list = "0:${if (default == "0") "1" else "0"}:${if (set.contains("0")) "1" else "0"}," +
                            "1:${if (default == "1") "1" else "0"}:${if (set.contains("1")) "1" else "0"}," +
                            "2:${if (default == "2") "1" else "0"}:${if (set.contains("2")) "1" else "0"}," +
                            "3:${if (default == "3") "1" else "0"}:${if (set.contains("3")) "1" else "0"}"
                    putString(AppConstants.UI_NAVIGATION_TAB_LIST, list)
                }
                val defaultFollowPage = prefs.getString(AppConstants.UI_FOLLOW_DEFAULT_PAGE, null)
                if (defaultFollowPage != null) {
                    val list = "0:${if (defaultFollowPage == "3") "1" else "0"}:1," +
                            "1:${if (defaultFollowPage == "0") "1" else "0"}:1," +
                            "2:${if (defaultFollowPage == "2") "1" else "0"}:1"
                    putString(AppConstants.UI_FOLLOWING_TABS, list)
                }
                val defaultSavedPage = prefs.getString(AppConstants.UI_SAVED_DEFAULT_PAGE, null)
                if (defaultSavedPage != null) {
                    val list = "0:${if (defaultSavedPage == "0") "1" else "0"}:1," +
                            "1:${if (defaultSavedPage == "1") "1" else "0"}:1"
                    putString(AppConstants.UI_SAVED_TABS, list)
                }
            }
        }
        if (version < 12) {
            prefs.edit {
                if (!prefs.getBoolean("ui_theme_rounded_corners", true)) {
                    putString(AppConstants.UI_THEME_ROUNDED_CORNERS, "2")
                }
                putInt(AppConstants.SETTINGS_VERSION, 12)
            }
        }
        if (version < 13) {
            val currentKickRedirect = prefs.getString(AppConstants.KICK_REDIRECT_URI, null)
            val currentKickScopes = prefs.getString(AppConstants.KICK_SCOPES, null)
            val legacyUserId = tokenPrefs().getString(AppConstants.USER_ID, null)
            val legacyUserLogin = tokenPrefs().getString(AppConstants.USERNAME, null)
            val currentKickUserId = tokenPrefs().getString(AppConstants.KICK_USER_ID, null)
            val currentKickUserLogin = tokenPrefs().getString(AppConstants.KICK_USER_LOGIN, null)
            prefs.edit {
                if (currentKickRedirect.isNullOrBlank() || currentKickRedirect == "https://localhost/callback") {
                    putString(AppConstants.KICK_REDIRECT_URI, KickOAuthConfig.DEFAULT_REDIRECT_URI)
                }
                if (currentKickScopes.isNullOrBlank()) {
                    putString(AppConstants.KICK_SCOPES, "user:read chat:write")
                }
                putString(AppConstants.API_LOGIN, AppConstants.KICK)
                putInt(AppConstants.SETTINGS_VERSION, 13)
            }
            tokenPrefs().edit {
                if (currentKickUserId.isNullOrBlank()) {
                    putString(AppConstants.KICK_USER_ID, legacyUserId)
                }
                if (currentKickUserLogin.isNullOrBlank()) {
                    putString(AppConstants.KICK_USER_LOGIN, legacyUserLogin)
                }
                remove(AppConstants.TOKEN)
                remove(AppConstants.GQL_HEADERS)
                remove(AppConstants.GQL_TOKEN)
                remove(AppConstants.GQL_TOKEN2)
                remove(AppConstants.GQL_TOKEN_WEB)
                remove(AppConstants.INTEGRITY_EXPIRATION)
            }
        }
        if (version < 14) {
            prefs.edit {
                val currentKickRedirect = prefs.getString(AppConstants.KICK_REDIRECT_URI, null)
                if (currentKickRedirect.isNullOrBlank() || currentKickRedirect == "https://localhost/callback") {
                    putString(AppConstants.KICK_REDIRECT_URI, KickOAuthConfig.DEFAULT_REDIRECT_URI)
                }
                remove(AppConstants.KICK_CLIENT_SECRET)
                putInt(AppConstants.SETTINGS_VERSION, 14)
            }
        }
        if (version < 15) {
            prefs.edit {
                putBoolean(AppConstants.CHAT_SHOW_CLEARMSG, true)
                putInt(AppConstants.SETTINGS_VERSION, 15)
            }
        }
        if (version < 16) {
            // Releases built before the fork rename shipped the upstream update check URL and
            // it got persisted on those installs. Drop it so the built-in default applies again.
            prefs.edit {
                if (prefs.getString(AppConstants.UPDATE_URL, null)?.contains("crackededed") == true) {
                    remove(AppConstants.UPDATE_URL)
                }
                putInt(AppConstants.SETTINGS_VERSION, 16)
            }
        }
        if (version < 17) {
            // The UI language setting was removed (only English resources ship). Reset any
            // per-app locale left over from older installs so the system default applies again.
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.getEmptyLocaleList())
            prefs.edit {
                remove("ui_language")
                putInt(AppConstants.SETTINGS_VERSION, 17)
            }
        }
    }
}
