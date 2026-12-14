package com.xtrakick.app.ui.main

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.xtrakick.app.R
import com.xtrakick.app.model.kick.KickDropCampaignFull
import com.xtrakick.app.model.kick.KickDropRewardItem
import com.xtrakick.app.repository.KickRewardsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@HiltViewModel
class DropsViewModel @Inject constructor(
    private val rewardsRepository: KickRewardsRepository,
) : ViewModel() {

    private val _campaigns = MutableStateFlow<List<KickDropCampaignFull>>(emptyList())
    private val pending = MutableStateFlow<Set<Pair<String, String>>>(emptySet())
    private val confirmed = mutableSetOf<Pair<String, String>>()
    private var readAfterClaim = false

    val campaigns: StateFlow<List<KickDropCampaignFull>> = _campaigns.combine(pending) { list, active ->
        list.withClaims(active) { it.copy(claiming = true) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyList())

    private fun List<KickDropCampaignFull>.withClaims(
        keys: Set<Pair<String, String>>,
        update: (KickDropRewardItem) -> KickDropRewardItem,
    ): List<KickDropCampaignFull> {
        if (keys.isEmpty()) return this
        val campaignIds = keys.mapTo(mutableSetOf()) { it.first }
        return map { campaign ->
            if (campaign.id !in campaignIds) campaign else campaign.copy(
                rewards = campaign.rewards.map { reward ->
                    if ((campaign.id to reward.id) in keys) update(reward) else reward
                }
            )
        }
    }

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    /** String resource of the last load failure; null while showing data. */
    private val _errorRes = MutableStateFlow<Int?>(null)
    val errorRes: StateFlow<Int?> = _errorRes.asStateFlow()

    init {
        loadCampaigns()
    }

    fun loadCampaigns() {
        if (_isLoading.value) return
        _isLoading.value = true
        _errorRes.value = null

        viewModelScope.launch {
            try {
                val list = withContext(Dispatchers.IO) {
                    rewardsRepository.getAllDropCampaigns()
                }
                _campaigns.value = list.withClaims(confirmed) { it.copy(claimed = true) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _errorRes.value = if (rewardsRepository.canAttemptClaims()) {
                    R.string.drops_load_failed
                } else {
                    R.string.drops_login_required
                }
            } finally {
                _isLoading.value = false
                if (readAfterClaim) {
                    readAfterClaim = false
                    loadCampaigns()
                }
            }
        }
    }

    fun claimReward(
        campaign: KickDropCampaignFull,
        reward: KickDropRewardItem,
        onComplete: (success: Boolean) -> Unit,
    ) {
        val key = campaign.id to reward.id
        if (!reward.isClaimable || key in pending.value || key in confirmed) return
        pending.value += key
        viewModelScope.launch {
            val success = try {
                rewardsRepository.claimDropReward(reward.id, campaign.id)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A response can be lost after the server committed the claim.
                try {
                    rewardsRepository.getDropCampaigns().any { row ->
                        row.id == campaign.id && row.rewards.any { it.id == reward.id && it.claimed }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
            } finally {
                pending.value -= key
            }
            if (success) {
                confirmed += key
                _campaigns.value = _campaigns.value.withClaims(setOf(key)) { it.copy(claimed = true) }
            }
            if (_isLoading.value) readAfterClaim = true else loadCampaigns()
            onComplete(success)
        }
    }
}
