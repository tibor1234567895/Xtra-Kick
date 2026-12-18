package com.xtrakick.app.qa

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RenderingTest {
    private val app = TestApp()

    @get:Rule
    val screenshot = failureScreenshot(app)

    @Test
    fun aboutMarkdownAndVideoSurfaceSurviveBackgroundReturn() {
        app.requireOffline()
        val component = "${TestApp.APP_PACKAGE}/com.xtrakick.app.qa.RenderingActivity"
        val launch = "am start -n $component"
        app.device.executeShellCommand(launch)
        app.requireObject(By.text(Pattern.compile("About\\s+welcome\\s+See schedule")).pkg(TestApp.APP_PACKAGE))
        val first = By.text("First buffer").pkg(TestApp.APP_PACKAGE)
        app.requireObject(first)
        val stopped = CountDownLatch(1)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = stopped.countDown()
        }
        val context = app.instrumentation.context
        val filter = IntentFilter("${TestApp.APP_PACKAGE}.RENDERING_STOPPED")
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        try {
            app.device.pressHome()
            check(stopped.await(TestApp.UI_TIMEOUT_MS, TimeUnit.MILLISECONDS)) { "Rendering activity did not stop" }
            check(app.device.wait(Until.gone(first), TestApp.UI_TIMEOUT_MS))
        } finally {
            context.unregisterReceiver(receiver)
        }
        app.device.executeShellCommand(launch)
        app.requireObject(By.text("Video restored").pkg(TestApp.APP_PACKAGE))
        app.device.pressBack()
    }
}
