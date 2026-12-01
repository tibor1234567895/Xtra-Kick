package com.xtrakick.app.ui.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerFragmentPipDismissTest {

    private fun close(
        lockedOrOff: Boolean = false,
        continueInBackground: Boolean = false,
        activityInPip: Boolean = false,
        changingConfigurations: Boolean = false,
        audioOnly: Boolean = false,
        genuinePip: Boolean = true,
        pipClosedPref: Boolean = false,
    ) = PlayerFragment.shouldClosePlaybackAfterPipDismiss(
        lockedOrOff = lockedOrOff,
        continueInBackground = continueInBackground,
        activityInPip = activityInPip,
        changingConfigurations = changingConfigurations,
        audioOnly = audioOnly,
        genuinePip = genuinePip,
        pipClosedPref = pipClosedPref,
    )

    @Test
    fun onStopWhilePipStillActiveDoesNotClose() {
        // Fragment replacement inside an active PiP session (e.g. raid auto-switch):
        // the outgoing fragment's onStop must not tear down the incoming player.
        assertFalse(close(activityInPip = true))
        assertFalse(close(activityInPip = true, pipClosedPref = true))
    }

    @Test
    fun pipActiveWithConfigurationChangeDoesNotClose() {
        assertFalse(close(activityInPip = true, changingConfigurations = true))
    }

    @Test
    fun pipActiveWithLockedScreenDoesNotClose() {
        assertFalse(close(activityInPip = true, lockedOrOff = true))
    }

    @Test
    fun dismissalAfterGenuinePipClosesByDefault() {
        assertTrue(close())
    }

    @Test
    fun dismissalWithPipClosedPrefKeepsPlayback() {
        assertFalse(close(pipClosedPref = true))
    }

    @Test
    fun momentaryPipDoesNotClose() {
        assertFalse(close(genuinePip = false))
    }

    @Test
    fun lockedScreenDoesNotClose() {
        assertFalse(close(lockedOrOff = true))
    }

    @Test
    fun backgroundContinueDoesNotClose() {
        assertFalse(close(continueInBackground = true))
    }

    @Test
    fun configurationChangeDoesNotClose() {
        assertFalse(close(changingConfigurations = true))
    }

    @Test
    fun audioOnlyDoesNotClose() {
        assertFalse(close(audioOnly = true))
    }
}
