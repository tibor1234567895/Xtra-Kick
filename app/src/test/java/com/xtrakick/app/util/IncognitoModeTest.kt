package com.xtrakick.app.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IncognitoModeTest {
    @Test
    fun timedPauseResumesAtDeadline() {
        assertFalse(IncognitoMode.trackingEnabled(true, 1000, 999))
        assertTrue(IncognitoMode.trackingEnabled(true, 1000, 1000))
        assertTrue(IncognitoMode.trackingEnabled(true, 1000, 1001))
    }

    @Test
    fun manualPauseLastsUntilCleared() {
        assertFalse(IncognitoMode.trackingEnabled(true, IncognitoMode.MANUAL, Long.MAX_VALUE - 1))
        assertTrue(IncognitoMode.trackingEnabled(true, 0, 1000))
    }

    @Test
    fun expiryAndManualResumeRespectPermanentOptOut() {
        assertFalse(IncognitoMode.trackingEnabled(false, 1000, 1001))
        assertFalse(IncognitoMode.trackingEnabled(false, 0, 1001))
    }
}
