package com.xtrakick.app.ui.login

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.core.content.edit
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import androidx.lifecycle.lifecycleScope
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.xtrakick.app.BuildConfig
import com.xtrakick.app.R
import com.xtrakick.app.databinding.ActivityLoginBinding
import com.xtrakick.app.model.kick.auth.KickBackendExchangeRequest
import com.xtrakick.app.model.kick.auth.KickBackendRevokeRequest
import com.xtrakick.app.repository.AuthRepository
import com.xtrakick.app.repository.KickAuthRequestException
import com.xtrakick.app.repository.LocalFollowChannelRepository
import com.xtrakick.app.ui.common.BaseStateActivity
import com.xtrakick.app.ui.following.KickFollowImporter
import com.xtrakick.app.ui.settings.SettingsActivity
import com.xtrakick.app.util.AuthStateHelper
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.KickOAuthConfig
import com.xtrakick.app.util.KickPkceHelper
import com.xtrakick.app.util.applyTheme
import com.xtrakick.app.util.getAlertDialogBuilder
import com.xtrakick.app.util.prefs
import com.xtrakick.app.util.tokenPrefs
import com.xtrakick.app.service.FcmDeliveryWorker
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import org.json.JSONObject
import javax.inject.Inject

@AndroidEntryPoint
class LoginActivity : BaseStateActivity() {

    private data class PendingKickCallback(
        val code: String,
        val verifier: String,
        val redirectUri: String,
        val configuredScopes: String,
        val backendBaseUrl: String,
    )

    @Inject
    lateinit var authRepository: AuthRepository

    @Inject
    lateinit var kickRepository: com.xtrakick.app.repository.KickRepository

    @Inject
    lateinit var followImporter: KickFollowImporter

    @Inject
    lateinit var localFollowChannelRepository: LocalFollowChannelRepository

    private lateinit var binding: ActivityLoginBinding
    private var loginWebView: WebView? = null
    private var callbackHandled = false
    private var pendingKickCallback: PendingKickCallback? = null
    private var fallbackButtonHandler: Handler? = null
    private var fallbackButtonRunnable: Runnable? = null

    override fun onDestroy() {
        cancelDelayedFallbackButton()
        loginWebView?.let(::disposeLoginWebView)
        super.onDestroy()
    }

    private fun cancelDelayedFallbackButton() {
        fallbackButtonRunnable?.let { fallbackButtonHandler?.removeCallbacks(it) }
        fallbackButtonHandler = null
        fallbackButtonRunnable = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applyTheme()

        if (intent.getBooleanExtra(AppConstants.LOGIN_LOGOUT_ONLY, false)) {
            logoutAndFinish()
            return
        }

        binding = ActivityLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            binding.root.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                topMargin = insets.top
                leftMargin = insets.left
                rightMargin = insets.right
                bottomMargin = insets.bottom
            }
            windowInsets
        }

        binding.textZoom.visibility = View.GONE
        binding.codeText.visibility = View.GONE
        binding.copyCode.visibility = View.GONE
        binding.openUrl.visibility = View.GONE
        binding.next.visibility = View.GONE
        binding.havingTrouble.setOnClickListener { startKickLoginExternal() }
        binding.openUrl.setOnClickListener { startKickLoginExternal() }
        binding.next.setOnClickListener { retryPendingKickCallback() }
        binding.googleLoginButton.setOnClickListener { startGoogleLogin() }
        binding.kickLoginButton.setOnClickListener { startKickLogin() }

        if (!tryHandleKickCallback(intent.data)) {
            showLoginOptions()
        }
    }

    /** Entry chooser: Google (native, no browser) or Kick (in-app WebView), external browser as fallback. */
    private fun showLoginOptions() {
        callbackHandled = false
        pendingKickCallback = null
        binding.loadingContainer.visibility = View.VISIBLE
        binding.progressBar.visibility = View.GONE
        binding.loadingTitle.text = getString(R.string.sign_in_title)
        binding.loadingSubtitle.visibility = View.GONE
        binding.webViewContainer.visibility = View.GONE
        binding.webProgressBar.visibility = View.GONE
        binding.codeText.visibility = View.GONE
        binding.copyCode.visibility = View.GONE
        binding.openUrl.visibility = View.GONE
        binding.next.visibility = View.GONE
        binding.googleLoginButton.visibility = if (BuildConfig.GOOGLE_WEB_CLIENT_ID.isNotBlank()) View.VISIBLE else View.GONE
        binding.kickLoginButton.visibility = View.VISIBLE
        binding.havingTrouble.visibility = View.VISIBLE
        binding.havingTrouble.text = getString(R.string.open_browser_login_recommended)
    }

    private fun hideLoginOptions() {
        binding.googleLoginButton.visibility = View.GONE
        binding.kickLoginButton.visibility = View.GONE
        binding.havingTrouble.visibility = View.GONE
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        tryHandleKickCallback(intent.data)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(webView: WebView) {
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        webView.setBackgroundColor(Color.TRANSPARENT)

        val defaultUa = webView.settings.userAgentString
        val cleanUa = defaultUa
            .replace(Regex(";\\s*wv"), "")
            .replace(Regex("Version/[0-9.]+\\s*"), "")
            .replace(Regex(";\\s*\\)"), ")")

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
            allowFileAccess = false
            allowContentAccess = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            mediaPlaybackRequiresUserGesture = true
            userAgentString = cleanUa
        }
        webView.isFocusable = true
        webView.isFocusableInTouchMode = true
        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                super.onProgressChanged(view, newProgress)
                if (webView !== loginWebView || callbackHandled) return
                if (newProgress < 100) {
                    binding.webProgressBar.visibility = View.VISIBLE
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        binding.webProgressBar.setProgress(newProgress, true)
                    } else {
                        binding.webProgressBar.progress = newProgress
                    }
                    if (newProgress >= 80) {
                        revealWebView(webView)
                    }
                } else {
                    binding.webProgressBar.visibility = View.GONE
                    revealWebView(webView)
                }
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (webView !== loginWebView || callbackHandled) return
                revealWebView(webView)
                binding.webProgressBar.visibility = View.GONE
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                return webView === loginWebView && request?.url?.let(::tryHandleKickCallback) == true
            }

            @Suppress("OVERRIDE_DEPRECATION")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                return webView === loginWebView && !url.isNullOrBlank() && tryHandleKickCallback(Uri.parse(url))
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                if (webView !== loginWebView) return true
                Log.w(TAG, "Login WebView renderer process gone didCrash=${detail?.didCrash()}")
                disposeLoginWebView(webView)
                if (callbackHandled) return true
                cancelDelayedFallbackButton()
                showLoginOptions()
                Toast.makeText(this@LoginActivity, R.string.kick_browser_fallback_webview, Toast.LENGTH_SHORT).show()
                return true
            }
        }
    }

    private fun disposeLoginWebView(webView: WebView) {
        loginWebView = null
        runCatching { (webView.parent as? ViewGroup)?.removeView(webView) }
        runCatching { webView.stopLoading() }
        runCatching { webView.destroy() }
    }

    private fun revealWebView(webView: WebView) {
        binding.loadingContainer.visibility = View.GONE
        if (webView.alpha < 1f) {
            webView.animate()
                .alpha(1f)
                .setDuration(200L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
    }

    private fun tryHandleKickCallback(uri: Uri?): Boolean {
        if (callbackHandled || uri == null || !isKickCallbackUri(uri)) {
            return false
        }
        val state = uri.getQueryParameter("state")
        val expectedState = tokenPrefs().getString(AppConstants.KICK_AUTH_STATE, null)
        if (state.isNullOrBlank() || expectedState.isNullOrBlank() || state != expectedState) {
            Toast.makeText(this, R.string.connection_error, Toast.LENGTH_LONG).show()
            finish()
            return true
        }
        callbackHandled = true

        val error = uri.getQueryParameter("error")
        if (!error.isNullOrBlank()) {
            Toast.makeText(this, error, Toast.LENGTH_LONG).show()
            finish()
            return true
        }

        val code = uri.getQueryParameter("code")
        val verifier = tokenPrefs().getString(AppConstants.KICK_PKCE_VERIFIER, null)

        if (code.isNullOrBlank() || verifier.isNullOrBlank()) {
            Toast.makeText(this, R.string.connection_error, Toast.LENGTH_LONG).show()
            finish()
            return true
        }

        val clientId = KickOAuthConfig.getClientId(this)
        val backendBaseUrl = KickOAuthConfig.getBackendBaseUrl(this)
        val redirectUri = KickOAuthConfig.getRedirectUri(this)
        val configuredScopes = KickOAuthConfig.getConfiguredScopes(this)

        if (clientId.isNullOrBlank() || backendBaseUrl.isNullOrBlank()) {
            Toast.makeText(this, R.string.kick_oauth_not_configured, Toast.LENGTH_LONG).show()
            startActivity(Intent(this, SettingsActivity::class.java))
            finish()
            return true
        }

        if (!KickOAuthConfig.hasRequiredScopes(configuredScopes)) {
            Toast.makeText(this, R.string.kick_oauth_scope_missing, Toast.LENGTH_LONG).show()
            finish()
            return true
        }

        pendingKickCallback = PendingKickCallback(
            code = code,
            verifier = verifier,
            redirectUri = redirectUri,
            configuredScopes = configuredScopes,
            backendBaseUrl = backendBaseUrl,
        )
        exchangePendingKickCallback(requireNotNull(pendingKickCallback))
        return true
    }

    private fun isKickCallbackUri(uri: Uri): Boolean {
        val customScheme = uri.scheme == "xtra" && uri.host == "kick-auth" && uri.path == "/callback"
        val localhostCompat = uri.scheme == "https" &&
            (uri.host == "localhost" || uri.host == "127.0.0.1") &&
            uri.path == "/callback"
        return customScheme || localhostCompat
    }

    private fun startKickLogin() {
        callbackHandled = false
        pendingKickCallback = null
        val url = prepareKickLoginUrl() ?: return
        showKickLoginInWebView(url)
    }

    private fun startKickLoginExternal() {
        callbackHandled = false
        pendingKickCallback = null
        val url = prepareKickLoginUrl() ?: return
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, R.string.kick_browser_fallback_webview, Toast.LENGTH_SHORT).show()
            showKickLoginInWebView(url)
        }
    }

    private fun prepareKickLoginUrl(): String? {
        val clientId = KickOAuthConfig.getClientId(this)
        val backendBaseUrl = KickOAuthConfig.getBackendBaseUrl(this)
        val redirectUri = KickOAuthConfig.getRedirectUri(this)
        val scopesRaw = KickOAuthConfig.getConfiguredScopes(this)
        val scopes = KickOAuthConfig.normalizeScopes(scopesRaw)

        if (clientId.isNullOrBlank() || backendBaseUrl.isNullOrBlank()) {
            Toast.makeText(this, R.string.kick_oauth_not_configured, Toast.LENGTH_LONG).show()
            startActivity(Intent(this, SettingsActivity::class.java))
            finish()
            return null
        }

        if (!KickOAuthConfig.hasRequiredScopes(scopes)) {
            Toast.makeText(this, R.string.kick_oauth_scope_missing, Toast.LENGTH_LONG).show()
            finish()
            return null
        }

        val verifier = KickPkceHelper.generateCodeVerifier()
        val state = KickPkceHelper.generateState()
        val challenge = KickPkceHelper.codeChallenge(verifier)
        tokenPrefs().edit {
            putString(AppConstants.KICK_PKCE_VERIFIER, verifier)
            putString(AppConstants.KICK_AUTH_STATE, state)
        }

        prefs().edit {
            putString(AppConstants.KICK_SCOPES, scopes)
            putString(AppConstants.KICK_REDIRECT_URI, redirectUri)
        }

        val url = KickPkceHelper.buildAuthorizeUrl(
            clientId = clientId,
            redirectUri = redirectUri,
            scopes = scopes,
            state = state,
            codeChallenge = challenge,
        )

        return url
    }

    private fun showKickLoginInWebView(url: String) {
        val webView = loginWebView ?: WebView(this).also {
            configureWebView(it)
            binding.webViewContainer.addView(it, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            loginWebView = it
        }
        hideLoginOptions()
        binding.loadingContainer.visibility = View.VISIBLE
        binding.loadingTitle.text = getString(R.string.loading_kick_login)
        binding.loadingSubtitle.visibility = View.GONE
        binding.webProgressBar.visibility = View.VISIBLE
        binding.webProgressBar.progress = 15
        webView.alpha = 0f
        binding.webViewContainer.visibility = View.VISIBLE
        binding.codeText.visibility = View.GONE
        binding.copyCode.visibility = View.GONE
        binding.openUrl.visibility = View.GONE
        binding.next.visibility = View.GONE

        // Delay showing "Having trouble?" button so users aren't distracted during fast loads
        cancelDelayedFallbackButton()
        val handler = Handler(Looper.getMainLooper())
        val runnable = Runnable {
            if (!isFinishing && !isDestroyed && !callbackHandled) {
                binding.havingTrouble.visibility = View.VISIBLE
            }
        }
        fallbackButtonHandler = handler
        fallbackButtonRunnable = runnable
        handler.postDelayed(runnable, 3500L)

        webView.loadUrl(url)
    }

    private fun showKickExchangeLoading() {
        hideLoginOptions()
        cancelDelayedFallbackButton()
        binding.webProgressBar.visibility = View.GONE
        binding.webViewContainer.visibility = View.GONE
        binding.codeText.visibility = View.GONE
        binding.copyCode.visibility = View.GONE
        binding.openUrl.visibility = View.GONE
        binding.next.visibility = View.GONE
        binding.havingTrouble.visibility = View.GONE
        binding.progressBar.visibility = View.VISIBLE
        binding.loadingContainer.visibility = View.VISIBLE
        binding.loadingTitle.text = getString(R.string.logging_in)
        binding.loadingSubtitle.text = getString(R.string.importing_kick_follows)
        binding.loadingSubtitle.visibility = View.VISIBLE
    }

    private fun showKickBackendOfflineError() {
        cancelDelayedFallbackButton()
        binding.loadingContainer.visibility = View.GONE
        binding.webProgressBar.visibility = View.GONE
        binding.webViewContainer.visibility = View.GONE
        binding.copyCode.visibility = View.GONE
        binding.codeText.text = getString(R.string.kick_oauth_backend_unreachable)
        binding.codeText.visibility = View.VISIBLE
        binding.openUrl.text = getString(R.string.open_browser_login_recommended)
        binding.openUrl.visibility = View.VISIBLE
        binding.next.text = getString(R.string.retry)
        binding.next.visibility = View.VISIBLE
        binding.havingTrouble.visibility = View.GONE
    }

    private fun retryPendingKickCallback() {
        val pending = pendingKickCallback ?: return
        exchangePendingKickCallback(pending)
    }

    private fun exchangePendingKickCallback(callback: PendingKickCallback) {
        showKickExchangeLoading()
        lifecycleScope.launch {
            try {
                val networkLibrary = prefs().getString(AppConstants.NETWORK_LIBRARY, "OkHttp")
                val tokenResponse = authRepository.exchangeKickAuthorizationCode(
                    networkLibrary = networkLibrary,
                    backendBaseUrl = callback.backendBaseUrl,
                    request = KickBackendExchangeRequest(
                        code = callback.code,
                        codeVerifier = callback.verifier,
                        redirectUri = callback.redirectUri,
                    ),
                )
                val accessToken = tokenResponse.accessToken?.takeIf { it.isNotBlank() }
                    ?: throw IllegalStateException("missing access token")
                val grantedScopes = tokenResponse.scope ?: callback.configuredScopes
                if (!KickOAuthConfig.hasRequiredScopes(grantedScopes)) {
                    throw IllegalStateException("missing scopes")
                }
                val refreshToken = tokenResponse.refreshToken
                val expiresIn = tokenResponse.expiresIn ?: 0L
                val expiresAt = if (expiresIn > 0L) (System.currentTimeMillis() / 1000L) + expiresIn else 0L
                val userResponse = authRepository.getKickCurrentUser(networkLibrary, accessToken)
                val user = userResponse.data.firstOrNull()
                // A successful-but-empty user response must not store tokens with a
                // null user ID: the session would read as logged out everywhere that
                // consumes KICK_USER_ID. Abort before anything is persisted.
                val userId = user?.id?.toString()
                    ?: throw IllegalStateException("missing kick user")
                val loginName = user.name ?: user.channelSlug ?: userId

                val previousUserId = tokenPrefs().getString(AppConstants.KICK_USER_ID, null)
                AuthStateHelper.clearLegacyWebAuth(this@LoginActivity)
                val websiteSessionCaptured = AuthStateHelper.captureKickWebsiteSession()
                Log.i(TAG, "Kick website session after OAuth callback present=$websiteSessionCaptured")
                tokenPrefs().edit {
                    if (previousUserId != userId) remove(AppConstants.KICK_CHAT_COLOR)
                    putString(AppConstants.KICK_ACCESS_TOKEN, accessToken)
                    putString(AppConstants.KICK_REFRESH_TOKEN, refreshToken)
                    putLong(AppConstants.KICK_ACCESS_TOKEN_EXPIRES_AT, expiresAt)
                    putString(AppConstants.KICK_TOKEN_TYPE, tokenResponse.tokenType)
                    remove(AppConstants.KICK_LOGIN_METHOD)
                    putString(AppConstants.KICK_USER_ID, userId)
                    putString(AppConstants.KICK_USER_LOGIN, loginName)
                    remove(AppConstants.KICK_AUTH_STATE)
                    remove(AppConstants.KICK_PKCE_VERIFIER)
                    putString(AppConstants.USER_ID, userId)
                    putString(AppConstants.USERNAME, loginName)
                }
                pendingKickCallback = null
                // Schedule follow import asynchronously and return to the app immediately with zero delay
                followImporter.schedulePostLoginImport(networkLibrary)
                AuthStateHelper.notifyAuthStateChanged(true)
                setResult(RESULT_OK)
                finish()
            } catch (e: Exception) {
                when {
                    e is IllegalStateException && e.message == "missing scopes" -> {
                        Toast.makeText(this@LoginActivity, R.string.kick_oauth_scope_missing, Toast.LENGTH_LONG).show()
                        finish()
                    }
                    e is IllegalStateException && e.message == "missing kick user" -> {
                        Toast.makeText(this@LoginActivity, R.string.kick_oauth_user_missing, Toast.LENGTH_LONG).show()
                        finish()
                    }
                    KickAuthRequestException.isBackendUnavailable(e) -> {
                        showKickBackendOfflineError()
                    }
                    else -> {
                        Toast.makeText(this@LoginActivity, R.string.connection_error, Toast.LENGTH_LONG).show()
                        finish()
                    }
                }
            }
        }
    }

    private fun logoutAndFinish() {
        getAlertDialogBuilder()
            .setTitle(R.string.logout_clear_follows_title)
            .setMessage(R.string.logout_clear_follows_message)
            .setPositiveButton(R.string.logout_follows_clear) { _, _ -> performLogout(clearLocalFollows = true) }
            .setNegativeButton(R.string.logout_follows_keep) { _, _ -> performLogout(clearLocalFollows = false) }
            .setOnCancelListener { performLogout(clearLocalFollows = false) }
            .show()
    }

    private fun performLogout(clearLocalFollows: Boolean) {
        lifecycleScope.launch {
            var revokeSucceeded = !AuthStateHelper.hasUnreadableKickSession(this@LoginActivity)
            val googleSession = tokenPrefs().getString(AppConstants.KICK_LOGIN_METHOD, null) ==
                AppConstants.KICK_LOGIN_METHOD_GOOGLE
            if (googleSession) {
                // The mobile-gateway token has no OAuth revoke endpoint; clearing it
                // locally is the complete logout.
                revokeSucceeded = true
            } else {
                try {
                    val networkLibrary = prefs().getString(AppConstants.NETWORK_LIBRARY, "OkHttp")
                    val backendBaseUrl = KickOAuthConfig.getBackendBaseUrl(this@LoginActivity)
                    val accessToken = tokenPrefs().getString(AppConstants.KICK_ACCESS_TOKEN, null)
                    val refreshToken = tokenPrefs().getString(AppConstants.KICK_REFRESH_TOKEN, null)

                    if (!backendBaseUrl.isNullOrBlank()) {
                        for ((token, hint) in listOf(accessToken to "access_token", refreshToken to "refresh_token")) {
                            if (token.isNullOrBlank()) continue
                            try {
                                authRepository.revokeKickToken(
                                    networkLibrary = networkLibrary,
                                    backendBaseUrl = backendBaseUrl,
                                    request = KickBackendRevokeRequest(token = token, tokenTypeHint = hint),
                                )
                            } catch (error: Exception) {
                                if (error is kotlinx.coroutines.CancellationException) throw error
                                revokeSucceeded = false
                            }
                        }
                    } else if (!accessToken.isNullOrBlank() || !refreshToken.isNullOrBlank()) {
                        revokeSucceeded = false
                    }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    revokeSucceeded = false
                    // Local state is still cleared below so the user isn't stuck, but don't claim
                    // the server-side revoke worked — the tokens may still be live at Kick.
                    Log.e(TAG, "Kick token revocation failed", e)
                }
            }
            if (clearLocalFollows) {
                localFollowChannelRepository.deleteAllFollows()
            } else {
                localFollowChannelRepository.clearKickFollows()
            }
            prefs().edit {
                remove(AppConstants.KICK_FOLLOW_MARK_DONE)
            }
            AuthStateHelper.clearUnexpectedLogoutNotice(this@LoginActivity)
            AuthStateHelper.clearKickAuth(this@LoginActivity)
            AuthStateHelper.clearLegacyWebAuth(this@LoginActivity)
            if (!BuildConfig.DEBUG) {
                FcmDeliveryWorker.enqueueTokenSync(this@LoginActivity, deduplicatePending = false)
            }
            followImporter.resetState()
            Toast.makeText(
                this@LoginActivity,
                if (revokeSucceeded) R.string.logout_success_toast else R.string.logout_revoke_failed_toast,
                Toast.LENGTH_SHORT,
            ).show()
            setResult(RESULT_OK)
            finish()
        }
    }

    /**
     * Native Google sign-in: Credential Manager yields a Google idToken, which is
     * exchanged for Kick's own mobile bearer — the same login the official Kick app
     * performs. No browser involved. Falls back to the Kick WebView login when
     * Google Play Services or the account picker is unavailable.
     */
    private fun startGoogleLogin() {
        if (BuildConfig.GOOGLE_WEB_CLIENT_ID.isBlank()) {
            Toast.makeText(this@LoginActivity, R.string.google_sign_in_failed, Toast.LENGTH_SHORT).show()
            showLoginOptions()
            return
        }
        hideLoginOptions()
        binding.loadingContainer.visibility = View.VISIBLE
        binding.progressBar.visibility = View.VISIBLE
        binding.loadingTitle.text = getString(R.string.logging_in)
        binding.loadingSubtitle.visibility = View.GONE
        lifecycleScope.launch {
            val idToken = try {
                val credentialManager = CredentialManager.create(this@LoginActivity)
                val googleIdOption = GetGoogleIdOption.Builder()
                    .setServerClientId(BuildConfig.GOOGLE_WEB_CLIENT_ID)
                    .setFilterByAuthorizedAccounts(false)
                    .setAutoSelectEnabled(false)
                    .build()
                val result = credentialManager.getCredential(
                    this@LoginActivity,
                    GetCredentialRequest.Builder()
                        .addCredentialOption(googleIdOption)
                        .build(),
                )
                val credential = result.credential
                if (credential !is CustomCredential ||
                    credential.type != GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
                ) {
                    throw IllegalStateException("unexpected credential type: ${credential.type}")
                }
                GoogleIdTokenCredential.createFrom(credential.data).idToken
            } catch (e: NoCredentialException) {
                Log.w(TAG, "No Google account available on this device", e)
                Toast.makeText(this@LoginActivity, R.string.google_sign_in_failed, Toast.LENGTH_LONG).show()
                showLoginOptions()
                return@launch
            } catch (e: GetCredentialException) {
                Log.w(TAG, "Google credential picker failed", e)
                if (e !is GetCredentialCancellationException) {
                    Toast.makeText(this@LoginActivity, R.string.google_sign_in_failed, Toast.LENGTH_LONG).show()
                }
                showLoginOptions()
                return@launch
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                // Most commonly NoClassDefFoundError on devices without Play Services,
                // or an unexpected credential payload from the framework.
                Log.w(TAG, "Google sign-in failed before token exchange", e)
                Toast.makeText(this@LoginActivity, R.string.google_sign_in_failed, Toast.LENGTH_LONG).show()
                showLoginOptions()
                return@launch
            }
            if (idToken.isBlank()) {
                Toast.makeText(this@LoginActivity, R.string.google_sign_in_failed, Toast.LENGTH_LONG).show()
                showLoginOptions()
                return@launch
            }
            try {
                val mobileToken = kickRepository.exchangeGoogleMobileLogin(idToken)
                val user = runCatching { kickRepository.getKickMobileUser(mobileToken) }.getOrNull()
                var userId = user?.optString("id")?.takeIf { it.isNotBlank() && it != "null" }
                var loginName = user?.optString("username")?.takeIf { it.isNotBlank() && it != "null" } ?: userId

                if (userId.isNullOrBlank() && loginName.isNullOrBlank()) {
                    val jwtClaims = runCatching {
                        val parts = mobileToken.split(".")
                        if (parts.size >= 2) {
                            val decoded = android.util.Base64.decode(parts[1], android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP)
                            JSONObject(String(decoded, Charsets.UTF_8))
                        } else null
                    }.getOrNull()
                    userId = jwtClaims?.optString("sub")?.takeIf { it.isNotBlank() && it != "null" }
                    loginName = jwtClaims?.optString("username")?.takeIf { it.isNotBlank() && it != "null" }
                        ?: jwtClaims?.optString("name")?.takeIf { it.isNotBlank() && it != "null" }
                        ?: userId
                }

                if (userId.isNullOrBlank() && loginName.isNullOrBlank()) {
                    Log.w(TAG, "Google login failed: unable to resolve user identity from token")
                    Toast.makeText(this@LoginActivity, R.string.google_sign_in_failed, Toast.LENGTH_LONG).show()
                    showLoginOptions()
                    return@launch
                }

                val previousUserId = tokenPrefs().getString(AppConstants.KICK_USER_ID, null)
                val previousLogin = tokenPrefs().getString(AppConstants.KICK_USER_LOGIN, null)
                AuthStateHelper.clearLegacyWebAuth(this@LoginActivity)
                // The mobile bearer is cookie-independent; drop any previous account's
                // website session so web requests can't mix accounts.
                AuthStateHelper.clearWebViewSession()
                tokenPrefs().edit {
                    if (previousUserId != userId || (userId.isNullOrBlank() && !previousLogin.equals(loginName, ignoreCase = true))) {
                        remove(AppConstants.KICK_CHAT_COLOR)
                    }
                    putString(AppConstants.KICK_ACCESS_TOKEN, mobileToken)
                    remove(AppConstants.KICK_REFRESH_TOKEN)
                    putLong(AppConstants.KICK_ACCESS_TOKEN_EXPIRES_AT, 0L)
                    putString(AppConstants.KICK_TOKEN_TYPE, "Bearer")
                    putString(AppConstants.KICK_LOGIN_METHOD, AppConstants.KICK_LOGIN_METHOD_GOOGLE)
                    putString(AppConstants.KICK_USER_ID, userId)
                    putString(AppConstants.KICK_USER_LOGIN, loginName)
                    putString(AppConstants.USER_ID, userId)
                    putString(AppConstants.USERNAME, loginName)
                }
                val networkLibrary = prefs().getString(AppConstants.NETWORK_LIBRARY, "OkHttp")
                followImporter.schedulePostLoginImport(networkLibrary)
                AuthStateHelper.notifyAuthStateChanged(true)
                setResult(RESULT_OK)
                finish()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Google idToken exchange with Kick failed", e)
                Toast.makeText(this@LoginActivity, R.string.connection_error, Toast.LENGTH_LONG).show()
                showLoginOptions()
            }
        }
    }

    private companion object {
        private const val TAG = "LoginActivity"
    }
}
