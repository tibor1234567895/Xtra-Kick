package com.xtrakick.app.qa

import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.util.regex.Pattern
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppFunctionalTest {
    private val app = TestApp()
    private val documentsUi = Pattern.compile("com\\.(?:android|google\\.android)\\.documentsui")

    @get:Rule
    val screenshot = failureScreenshot(app)

    @Test
    fun importedVideoPlaysOfflineAndSurvivesFullscreenAndPictureInPicture() {
        stage("Import")
        app.requireOffline()
        app.launchHome()
        app.openDownloads()
        app.requireObject(app.id("nothingHere"))

        openImportPicker()
        app.device.pressBack()
        app.requireObject(app.id("nothingHere"))

        openImportPicker()
        val fixture = By.text("xtrakick-qa-playback.mp4").pkg(documentsUi)
        val document = app.device.findObject(fixture) ?: run {
            clickRetryingStale(By.desc("Show roots").pkg(documentsUi))
            val downloads = By.text("Downloads").pkg(documentsUi)
            clickRetryingStale(downloads)
            // DocumentsUI can expose the row before the drawer finishes opening.
            val drawer = By.text("Open from").pkg(documentsUi)
            if (!app.device.wait(Until.gone(drawer), 2_000L) && !app.device.hasObject(fixture)) {
                clickRetryingStale(downloads)
            }
            check(app.device.wait(Until.gone(drawer), TestApp.UI_TIMEOUT_MS)) { "Downloads drawer did not close" }
            app.requireObject(fixture)
        }
        try {
            document.click()
        } catch (_: StaleObjectException) {
            clickRetryingStale(fixture)
        }

        val importedVideo = app.requireObject(app.id("title").hasAncestor(app.id("recyclerView")))
        // Moving video keeps accessibility busy. Keep the normal idle wait for the document picker.
        Configurator.getInstance().waitForIdleTimeout = 300L
        importedVideo.click()
        stage("Playback")
        requireControl(app.id("duration").text("00:30").hasAncestor(app.id("playerControls")))
        requireControl(app.id("position").text(Pattern.compile("00:(?:0[1-9]|[12][0-9])")))
        clickControlUntil(app.id("playPause").desc(app.string("pause"))) {
            app.device.hasObject(app.id("playPause").desc(app.string("resume")))
        }

        stage("Fullscreen")
        val fullscreen = app.id("fullscreen").desc(app.string("fullscreen"))
        val exitFullscreen = app.id("fullscreen").desc(app.string("exit_fullscreen"))
        clickControlUntil(fullscreen) { app.device.displayWidth > app.device.displayHeight }
        clickControlUntil(exitFullscreen) { app.device.displayWidth < app.device.displayHeight }

        clickControlUntil(app.id("playPause").desc(app.string("resume"))) {
            app.device.hasObject(app.id("playPause").desc(app.string("pause")))
        }
        checkPictureInPicture()
        // The 30-second fixture may finish playing during PiP on slower emulators, switching Pause to Resume/Replay.
        requireControl(app.id("playPause"))
    }

    private fun openImportPicker() {
        app.openOverflow()
        app.requireObject(app.label("import_files")).click()
        app.requireObject(By.pkg(documentsUi).depth(0))
    }

    private fun clickRetryingStale(selector: BySelector) {
        repeat(3) { attempt ->
            try {
                app.requireObject(selector).click()
                return
            } catch (error: StaleObjectException) {
                if (attempt == 2) throw error
                app.device.waitForIdle(1_000L)
            }
        }
    }

    private fun dismissImmersivePrompt() {
        app.dismissSystemDialogs()
        runCatching {
            app.device.findObject(By.res("android", "ok").text(GOT_IT_PATTERN))?.click()
                ?: app.device.findObject(By.text(GOT_IT_PATTERN))?.click()
        }.onFailure { if (it !is StaleObjectException) throw it }
    }

    private fun tapVideoGestureSurface(maxWaitMs: Long) {
        if (maxWaitMs <= 0L) return
        try {
            val video = app.device.findObject(app.id("dragView"))
                ?: app.device.wait(Until.findObject(app.id("dragView")), maxWaitMs)
                ?: return
            val bounds = video.visibleBounds
            if (bounds.width() > 0 && bounds.height() > 0) {
                // Tap the video gesture surface away from the central play/pause button.
                app.device.click(bounds.centerX(), bounds.top + bounds.height() / 4)
            }
        } catch (_: StaleObjectException) {
        }
    }

    private fun requireControl(selector: BySelector, timeoutMs: Long = TestApp.UI_TIMEOUT_MS): UiObject2 {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        // Let auto-shown controls settle briefly after open/rotate/PiP-exit before tapping,
        // avoiding a tap that toggles freshly appeared controls off.
        dismissImmersivePrompt()
        app.device.wait(Until.findObject(selector), minOf(1_000L, timeoutMs))?.let { return it }
        while (true) {
            val remaining = deadline - SystemClock.uptimeMillis()
            if (remaining <= 0L) break
            dismissImmersivePrompt()
            app.device.findObject(selector)?.let { return it }
            if (!app.device.hasObject(app.id("playPause"))) {
                tapVideoGestureSurface(minOf(1_500L, remaining))
            }
            val waitMs = (deadline - SystemClock.uptimeMillis()).coerceIn(0L, 1_500L)
            if (waitMs > 0L) {
                app.device.wait(Until.findObject(selector), waitMs)?.let { return it }
            }
        }
        throw AssertionError("Missing player control: $selector")
    }

    private fun clickControlUntil(
        selector: BySelector,
        timeoutMs: Long = TestApp.UI_TIMEOUT_MS,
        postCondition: () -> Boolean,
    ) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            if (postCondition()) return
            val remaining = (deadline - SystemClock.uptimeMillis()).coerceAtLeast(1_000L)
            try {
                requireControl(selector, timeoutMs = minOf(3_500L, remaining)).click()
            } catch (_: StaleObjectException) {
            } catch (e: AssertionError) {
                if (postCondition()) return
                throw e
            }
            if (app.device.wait(Condition<UiDevice, Boolean> {
                    postCondition()
                }, minOf(2_500L, (deadline - SystemClock.uptimeMillis()).coerceAtLeast(500L))) == true
            ) {
                return
            }
        }
        if (postCondition()) return
        throw AssertionError("Control click did not satisfy expected state for: $selector")
    }

    private fun stage(name: String) {
        app.instrumentation.sendStatus(2, Bundle().apply { putString("stream", "Playback stage: $name\n") })
    }

    private fun checkPictureInPicture() {
        if (!app.context.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            app.instrumentation.sendStatus(2, Bundle().apply {
                putString("stream", "PiP check unsupported on this system image\n")
            })
            return
        }

        stage("Enter PiP")
        app.device.executeShellCommand("input keyevent KEYCODE_HOME")
        app.await("The offline player did not enter picture-in-picture") { hasPinnedActivity() }
        stage("Exit PiP")
        // am start -W can block indefinitely during PiP exit. Wait for the actual
        // expanded player and reissue once if the system consumed the intent mid-transition.
        val expand = "am start -n ${TestApp.APP_PACKAGE}/com.xtrakick.app.ui.main.MainActivity"
        val expanded = Condition<UiDevice, Boolean> {
            !hasPinnedActivity() && app.device.hasObject(app.id("playerLayout"))
        }
        app.device.executeShellCommand(expand)
        if (app.device.wait(expanded, 3_000L) != true) {
            app.device.executeShellCommand(expand)
            check(app.device.wait(expanded, TestApp.UI_TIMEOUT_MS) == true) {
                "The offline player did not leave picture-in-picture"
            }
        }
    }

    private fun hasPinnedActivity(): Boolean {
        // Android 8 calls the pinned root "Stack #4:"; later releases report mode=pinned / PinnedStack.
        val component = "${TestApp.APP_PACKAGE}/"
        val tasks = app.device.executeShellCommand("dumpsys activity activities")
        var inPinnedSection = false
        var pinnedIndent = Int.MAX_VALUE
        for (line in tasks.lineSequence()) {
            val indent = line.indexOfFirst { !it.isWhitespace() }.let { if (it < 0) Int.MAX_VALUE else it }
            val legacyPinned = Build.VERSION.SDK_INT <= 27 && line.trimStart().startsWith("Stack #4:") &&
                !line.contains("mode=", ignoreCase = true)
            if (legacyPinned || PINNED_HEADER.containsMatchIn(line)) {
                inPinnedSection = true
                pinnedIndent = indent
            } else if (inPinnedSection && indent <= pinnedIndent && SECTION_BOUNDARY.containsMatchIn(line)) {
                inPinnedSection = false
            }
            if (inPinnedSection && component in line) return true
        }
        return false
    }

    private companion object {
        val PINNED_HEADER = Regex("""(?:windowing)?mode=pinned\b|\bPinnedStack\b""", RegexOption.IGNORE_CASE)
        // Android 8–10 print mBounds and isSleeping at the same indent as the stack.
        val SECTION_BOUNDARY = Regex("""^\s*(?:Display #|Stack #|RootTask #|TaskDisplayArea\b|\* Task\{)""")
        private val GOT_IT_PATTERN: Pattern = Pattern.compile("got it", Pattern.CASE_INSENSITIVE)
    }
}
