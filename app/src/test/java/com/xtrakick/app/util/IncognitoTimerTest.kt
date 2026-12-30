package com.xtrakick.app.util

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import com.xtrakick.app.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class IncognitoTimerTest {
    private val app = RuntimeEnvironment.getApplication()
    private val main = shadowOf(Looper.getMainLooper())

    @After
    fun reset() {
        IncognitoMode.setUntil(app, 0L)
        WebSocketRuntime.isAppInForeground = false
    }

    @Test
    fun restoredTimerExpiresOnceInForeground() {
        WebSocketRuntime.isAppInForeground = true
        IncognitoMode.pauseFor(app, 30)
        main.idleFor(Duration.ofMinutes(10))
        IncognitoMode.restore(app)
        main.idleFor(Duration.ofMinutes(20))
        assertEquals(0L, IncognitoMode.storage(app).getLong(IncognitoMode.KEY, -1))
        assertEquals(0L, IncognitoMode.until.value)
        assertEquals(1, ShadowToast.shownToastCount())
        assertEquals(app.getString(R.string.incognito_ended), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun rebootUsesRemainingWallTimeInsteadOfOldUptime() {
        val prefs = IncognitoMode.storage(app)
        prefs.edit()
            .putLong(IncognitoMode.KEY, SystemClock.elapsedRealtime() + 3_600_000L)
            .putInt("incognito_boot", -2)
            .putLong("incognito_wall_end", System.currentTimeMillis() + 10_000L)
            .apply()
        IncognitoMode.restore(app)
        main.idleFor(Duration.ofSeconds(5))
        assertTrue(IncognitoMode.active(IncognitoMode.until.value))
        main.idleFor(Duration.ofSeconds(6))
        assertEquals(0L, IncognitoMode.until.value)
    }

    @Test
    fun unavailableBootCountFallsBackToWallClockInsteadOfStaleUptime() {
        val prefs = IncognitoMode.storage(app)
        prefs.edit()
            .putLong(IncognitoMode.KEY, SystemClock.elapsedRealtime() + 3_600_000L)
            .putInt("incognito_boot", -1)
            .putLong("incognito_wall_end", System.currentTimeMillis() + 5_000L)
            .apply()
        IncognitoMode.restore(app)
        main.idleFor(Duration.ofSeconds(6))
        assertEquals(0L, IncognitoMode.until.value)
    }

    @Test
    fun replacementAndManualResumeAreSilent() {
        WebSocketRuntime.isAppInForeground = true
        IncognitoMode.pauseFor(app, 30)
        IncognitoMode.setUntil(app, IncognitoMode.MANUAL)
        main.idleFor(Duration.ofHours(1))
        assertEquals(IncognitoMode.MANUAL, IncognitoMode.until.value)
        IncognitoMode.setUntil(app, 0L)
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test
    fun expiryInBackgroundAndRestoringExpiredPauseAreSilent() {
        WebSocketRuntime.isAppInForeground = false
        IncognitoMode.pauseFor(app, 60)
        main.idleFor(Duration.ofHours(1))
        assertEquals(0L, IncognitoMode.until.value)
        WebSocketRuntime.isAppInForeground = true
        IncognitoMode.pauseFor(app, 30)
        IncognitoMode.storage(app).edit().putLong(IncognitoMode.KEY, SystemClock.elapsedRealtime() - 1).apply()
        IncognitoMode.restore(app)
        assertEquals(0L, IncognitoMode.until.value)
        assertEquals(0, ShadowToast.shownToastCount())
    }

    @Test
    fun zeroMinutePauseIsSilentAndReplacementIsNotClobberedByOldTimer() {
        WebSocketRuntime.isAppInForeground = true
        IncognitoMode.pauseFor(app, 0)
        assertEquals(0L, IncognitoMode.until.value)
        assertEquals(0, ShadowToast.shownToastCount())

        // Start a 1-minute pause, advance right up to expiry, replace with MANUAL, then idle past original expiry
        IncognitoMode.pauseFor(app, 1)
        main.idleFor(Duration.ofSeconds(59))
        IncognitoMode.setUntil(app, IncognitoMode.MANUAL)
        main.idleFor(Duration.ofMinutes(2))
        assertEquals(IncognitoMode.MANUAL, IncognitoMode.until.value)
        assertEquals(IncognitoMode.MANUAL, IncognitoMode.storage(app).getLong(IncognitoMode.KEY, 0L))
        assertEquals(0, ShadowToast.shownToastCount())
    }
}
