package com.xtrakick.app.util

import android.content.Context
import androidx.core.content.edit
import com.xtrakick.app.R

internal fun Context.playerDefaultQuality(cellular: Boolean): String {
    val key = if (cellular) AppConstants.PLAYER_DEFAULT_CELLULAR_QUALITY else AppConstants.PLAYER_DEFAULTQUALITY
    val prefs = prefs()
    val current = prefs.getString(key, null) ?: return "1080p60"
    if (current != "saved") return current.substringBefore(' ')

    // Convert a legacy shared selection once per network. Preserve explicit overrides.
    val remembered = prefs.getString(AppConstants.PLAYER_QUALITY, null)?.substringBefore(' ')
    val values = resources.getStringArray(R.array.playerQualityValues)
    val entries = resources.getStringArray(R.array.playerQualityEntries)
    val choice = values.firstOrNull { it == remembered }
        ?: values.getOrNull(entries.indexOfFirst { it == remembered })
        ?: "1080p60"
    prefs.edit { putString(key, choice) }
    return choice
}
