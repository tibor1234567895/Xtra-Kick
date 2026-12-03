package com.xtrakick.app.ui.login

import android.app.Application
import android.net.Uri
import android.view.View
import android.webkit.WebResourceRequest
import android.webkit.WebView
import com.xtrakick.app.R
import com.xtrakick.app.databinding.ActivityLoginBinding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@Config(application = Application::class)
@RunWith(RobolectricTestRunner::class)
class LoginActivityTest {
    private fun activity(): LoginActivity = Robolectric.buildActivity(LoginActivity::class.java).get().apply {
        setTheme(R.style.DarkTheme)
        LoginActivity::class.java.getDeclaredField("binding").apply { isAccessible = true }
            .set(this, ActivityLoginBinding.inflate(layoutInflater))
    }

    @Test fun loginOptionsShowKickAndBrowserFallback() {
        val activity = activity()
        LoginActivity::class.java.getDeclaredMethod("showLoginOptions").apply { isAccessible = true }.invoke(activity)
        val binding = LoginActivity::class.java.getDeclaredField("binding").apply { isAccessible = true }
            .get(activity) as ActivityLoginBinding
        assertEquals(View.VISIBLE, binding.kickLoginButton.visibility)
        assertEquals(View.VISIBLE, binding.havingTrouble.visibility)
    }

    @Test fun googleAuthorizationStaysInWebViewWithoutLaunchingExternalBrowser() {
        val activity = activity()
        val binding = LoginActivity::class.java.getDeclaredField("binding").apply { isAccessible = true }
            .get(activity) as ActivityLoginBinding
        LoginActivity::class.java.getDeclaredMethod("showKickLoginInWebView", String::class.java)
            .apply { isAccessible = true }
            .invoke(activity, "https://id.kick.com/oauth/authorize")
        val webView = binding.webViewContainer.getChildAt(0) as WebView
        val googleAuthUrl =
            "https://accounts.google.com/o/oauth2/v2/auth" +
                "?client_id=kick-google-client" +
                "&redirect_uri=https://kick.com/social/google/callback" +
                "&response_type=code&state=google-state"
        val request = object : WebResourceRequest {
            override fun getUrl(): Uri = Uri.parse(googleAuthUrl)
            override fun isForMainFrame(): Boolean = true
            override fun isRedirect(): Boolean = false
            override fun hasGesture(): Boolean = false
            override fun getMethod(): String = "GET"
            override fun getRequestHeaders(): MutableMap<String, String> = mutableMapOf()
        }
        assertFalse(webView.webViewClient.shouldOverrideUrlLoading(webView, request))
        @Suppress("DEPRECATION")
        assertFalse(webView.webViewClient.shouldOverrideUrlLoading(webView, googleAuthUrl))
        assertNull(Shadows.shadowOf(activity).nextStartedActivity)
    }

    @Test fun retryCreatesANewWebViewAfterRendererExit() {
        val activity = Robolectric.buildActivity(LoginActivity::class.java).get().apply { setTheme(R.style.DarkTheme) }
        val binding = ActivityLoginBinding.inflate(activity.layoutInflater)
        LoginActivity::class.java.getDeclaredField("binding").apply { isAccessible = true }.set(activity, binding)
        val showLogin = LoginActivity::class.java.getDeclaredMethod("showKickLoginInWebView", String::class.java)
            .apply { isAccessible = true }

        showLogin.invoke(activity, "https://kick.com/first")
        val firstView = binding.webViewContainer.getChildAt(0) as WebView
        assertTrue(firstView.webViewClient.onRenderProcessGone(firstView, null))
        assertNull(firstView.parent)
        assertEquals(0, binding.webViewContainer.childCount)

        val retryUrl = "https://kick.com/retry"
        showLogin.invoke(activity, retryUrl)
        val retryView = binding.webViewContainer.getChildAt(0) as WebView
        assertNotSame(firstView, retryView)
        assertEquals(retryUrl, Shadows.shadowOf(retryView).lastLoadedUrl)
    }
}
