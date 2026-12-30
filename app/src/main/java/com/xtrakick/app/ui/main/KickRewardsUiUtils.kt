package com.xtrakick.app.ui.main

import android.content.Context
import android.view.MenuItem
import com.google.android.material.color.MaterialColors
import com.xtrakick.app.R
import com.xtrakick.app.model.kick.KickDailyChallenge
import com.xtrakick.app.repository.KickRewardsPolicy
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.AuthStateHelper
import com.xtrakick.app.util.IncognitoMode
import com.xtrakick.app.util.prefs
import java.util.Locale

object KickRewardsUiUtils {
    fun updateDailyRewardMenu(context: Context, item: MenuItem, challenges: List<KickDailyChallenge>?) {
        item.isVisible = AuthStateHelper.isKickLoggedIn(context) &&
            context.prefs().getBoolean(AppConstants.KICK_DAILY_REWARDS_ENABLED, true)
        if (!item.isVisible) return

        val claimable = KickRewardsPolicy.hasClaimableChallenge(challenges)
        val paused = IncognitoMode.active(IncognitoMode.until.value)
        val title = context.getString(R.string.daily_reward_title)
        item.title = if (paused) "$title · ${context.getString(R.string.incognito_mode)}" else title
        val icon = when {
            paused && claimable -> R.drawable.ic_incognito_claimable
            paused -> R.drawable.ic_incognito_active
            claimable -> R.drawable.baseline_card_giftcard_claimable_24
            else -> R.drawable.baseline_card_giftcard_black_24
        }
        item.setIcon(icon)
        item.iconTintList = if (paused || claimable) null else {
            MaterialColors.getColorStateListOrNull(context, androidx.appcompat.R.attr.colorControlNormal)
        }
    }

    fun rarityColor(rarity: String?): Int = when (rarity?.lowercase(Locale.ROOT)) {
        "mythic" -> 0xFFEC4899.toInt()     // Pink / Magenta
        "legendary" -> 0xFFF59E0B.toInt()  // Amber / Gold
        "epic" -> 0xFFA855F7.toInt()       // Purple
        "rare" -> 0xFF38BDF8.toInt()       // Sky Blue
        "uncommon" -> 0xFF53FC18.toInt()   // Kick Green
        else -> 0xFF9E9E9E.toInt()         // Common / Grey
    }

    fun rarityLabel(rarity: String?): String {
        val raw = rarity?.trim()?.lowercase(Locale.ROOT) ?: return "Common"
        return raw.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
    }
}
