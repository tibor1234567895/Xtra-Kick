package com.xtrakick.app.repository

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KickSubOnlyVodUtilsTest {

    @Test
    fun isUuidShaped_distinguishesSlugFromNumericId() {
        assertTrue(KickSubOnlyVodUtils.isUuidShaped("01a04509-5a60-7e1b-acdb-983cab9b8a10"))
        assertFalse(KickSubOnlyVodUtils.isUuidShaped("124377995"))
        assertFalse(KickSubOnlyVodUtils.isUuidShaped(null))
        assertFalse(KickSubOnlyVodUtils.isUuidShaped("  "))
    }
}
