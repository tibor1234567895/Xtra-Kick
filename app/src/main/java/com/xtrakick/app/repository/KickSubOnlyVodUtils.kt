package com.xtrakick.app.repository

/**
 * Helper utilities for Kick VOD recording identifiers.
 */
internal object KickSubOnlyVodUtils {

    /** True for slug-shaped recording ids (e.g. 01a04509-5a60-7e1b-acdb-983cab9b8a10). */
    fun isUuidShaped(value: String?): Boolean {
        val trimmed = value?.trim().takeUnless { it.isNullOrBlank() } ?: return false
        return trimmed.length >= 32 && trimmed.count { it == '-' } >= 4
    }
}
