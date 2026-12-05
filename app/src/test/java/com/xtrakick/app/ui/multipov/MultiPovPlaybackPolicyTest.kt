package com.xtrakick.app.ui.multipov

import androidx.lifecycle.Lifecycle
import com.xtrakick.app.ui.multipov.MultiPovFragment.Companion.BackgroundAction
import com.xtrakick.app.ui.multipov.MultiPovFragment.Companion.PipExitAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiPovPlaybackPolicyTest {

    private fun resolveBackground(
        inPip: Boolean = false,
        genuinePipDismiss: Boolean = false,
        screenLockedOrOff: Boolean = false,
        backgroundAudioAllowed: Boolean = true,
        backgroundAudioLockedAllowed: Boolean = true,
        backgroundAudioPipClosedAllowed: Boolean = false,
        backgroundAudioPipLockedAllowed: Boolean = true,
        pauseInactiveOnBackground: Boolean = true,
        hasFocusedSlot: Boolean = true,
    ): BackgroundAction = MultiPovFragment.resolveMultiPovBackgroundAction(
        inPip = inPip,
        genuinePipDismiss = genuinePipDismiss,
        screenLockedOrOff = screenLockedOrOff,
        backgroundAudioAllowed = backgroundAudioAllowed,
        backgroundAudioLockedAllowed = backgroundAudioLockedAllowed,
        backgroundAudioPipClosedAllowed = backgroundAudioPipClosedAllowed,
        backgroundAudioPipLockedAllowed = backgroundAudioPipLockedAllowed,
        pauseInactiveOnBackground = pauseInactiveOnBackground,
        hasFocusedSlot = hasFocusedSlot,
    )

    @Test
    fun keepScreenOnPolicyTracksMaximizedActiveNonPipPlaybackAndPausedPref() {
        assertTrue(MultiPovFragment.shouldKeepScreenOn(isMaximized = true, inPip = false, hasActivePlayback = true, keepScreenOnWhenPaused = false))
        assertFalse(MultiPovFragment.shouldKeepScreenOn(isMaximized = true, inPip = false, hasActivePlayback = false, keepScreenOnWhenPaused = false))
        assertTrue(MultiPovFragment.shouldKeepScreenOn(isMaximized = true, inPip = false, hasActivePlayback = false, keepScreenOnWhenPaused = true))
        assertFalse(MultiPovFragment.shouldKeepScreenOn(isMaximized = false, inPip = false, hasActivePlayback = true, keepScreenOnWhenPaused = true))
        assertFalse(MultiPovFragment.shouldKeepScreenOn(isMaximized = true, inPip = true, hasActivePlayback = true, keepScreenOnWhenPaused = true))
    }

    @Test
    fun pipActiveHonorsScreenLockAndPipDismissEvaluatesClosedAndLockedPrefs() {
        assertEquals(BackgroundAction.NONE, resolveBackground(inPip = true, screenLockedOrOff = false, backgroundAudioPipLockedAllowed = false))
        assertEquals(BackgroundAction.PAUSE_ALL_IMMEDIATELY, resolveBackground(inPip = true, screenLockedOrOff = true, backgroundAudioPipLockedAllowed = false))
        assertEquals(BackgroundAction.PAUSE_SECONDARIES_AFTER_GRACE, resolveBackground(inPip = true, screenLockedOrOff = true, backgroundAudioPipLockedAllowed = true, pauseInactiveOnBackground = true))
        assertEquals(BackgroundAction.DETACH_SECONDARY_SURFACES, resolveBackground(inPip = true, screenLockedOrOff = true, backgroundAudioPipLockedAllowed = true, pauseInactiveOnBackground = false))

        assertEquals(BackgroundAction.PAUSE_ALL_IMMEDIATELY, resolveBackground(genuinePipDismiss = true, backgroundAudioPipClosedAllowed = false, pauseInactiveOnBackground = false))
        assertEquals(BackgroundAction.DETACH_SECONDARY_SURFACES, resolveBackground(genuinePipDismiss = true, screenLockedOrOff = true, backgroundAudioAllowed = false, backgroundAudioLockedAllowed = false, backgroundAudioPipLockedAllowed = true, pauseInactiveOnBackground = false))
    }

    @Test
    fun backgroundStopHonorsBackgroundAudioPrefLockStateAndMissingFocus() {
        assertEquals(BackgroundAction.PAUSE_ALL_AFTER_GRACE, resolveBackground(backgroundAudioAllowed = false, pauseInactiveOnBackground = false))
        assertEquals(BackgroundAction.PAUSE_ALL_AFTER_GRACE, resolveBackground(hasFocusedSlot = false, pauseInactiveOnBackground = false))
        assertEquals(BackgroundAction.PAUSE_ALL_IMMEDIATELY, resolveBackground(genuinePipDismiss = true, hasFocusedSlot = false, backgroundAudioPipClosedAllowed = true))
        assertEquals(BackgroundAction.PAUSE_SECONDARIES_AFTER_GRACE, resolveBackground(screenLockedOrOff = true, backgroundAudioAllowed = false, backgroundAudioLockedAllowed = true, pauseInactiveOnBackground = true))
        assertEquals(BackgroundAction.DETACH_SECONDARY_SURFACES, resolveBackground(backgroundAudioAllowed = true, backgroundAudioLockedAllowed = false, pauseInactiveOnBackground = false))
    }

    @Test
    fun pipExitActionDefersDismissOnStartedAndHandlesStoppedDismissOnApi26To29() {
        assertEquals(PipExitAction.RESTORE_FOREGROUND, MultiPovFragment.resolvePipExitAction(Lifecycle.State.RESUMED))
        assertEquals(PipExitAction.DEFER_TO_ON_STOP_OR_RESUME, MultiPovFragment.resolvePipExitAction(Lifecycle.State.STARTED))
        assertEquals(PipExitAction.HANDLE_STOPPED_DISMISS, MultiPovFragment.resolvePipExitAction(Lifecycle.State.CREATED))
        assertEquals(PipExitAction.HANDLE_STOPPED_DISMISS, MultiPovFragment.resolvePipExitAction(Lifecycle.State.INITIALIZED))
    }

    @Test
    fun shouldExecuteGracePauseAllowsLockInPipAndRejectsUnlockedPip() {
        assertTrue(MultiPovFragment.shouldExecuteGracePause(inPip = false, screenLockedOrOff = false))
        assertTrue(MultiPovFragment.shouldExecuteGracePause(inPip = false, screenLockedOrOff = true))
        assertFalse(MultiPovFragment.shouldExecuteGracePause(inPip = true, screenLockedOrOff = false))
        assertTrue(MultiPovFragment.shouldExecuteGracePause(inPip = true, screenLockedOrOff = true))
    }
}
