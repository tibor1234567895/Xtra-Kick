package com.xtrakick.app.repository

import android.content.Context
import com.xtrakick.app.model.PendingKickFollow
import com.xtrakick.app.model.ui.LocalFollowChannel
import com.xtrakick.app.service.KickFollowWorker
import com.xtrakick.app.util.AppConstants
import com.xtrakick.app.util.AuthStateHelper
import com.xtrakick.app.util.DiagnosticLogger
import com.xtrakick.app.util.tokenPrefs
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class KickFollowActions @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val follows: LocalFollowChannelRepository,
    private val kick: KickRepository,
    private val applicationScope: CoroutineScope,
    private val notifications: NotificationUsersRepository,
) {
    private val processing = Mutex()
    private var verifiedSession: Pair<String, String>? = null
    val failures get() = follows.pendingKickFollows.failures()

    fun accountId(): String? = context.tokenPrefs().getString(AppConstants.KICK_USER_ID, null)
        ?.takeIf { AuthStateHelper.isKickLoggedIn(context) && it.isNotBlank() }

    fun prepare() = kick.prepareKickAccountFollow()

    suspend fun refreshFollowState(item: LocalFollowChannel) {
        val login = item.userLogin?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotBlank) ?: return
        val account = accountId() ?: return
        val credential = kick.kickFollowCredentialKey() ?: return
        val version = follows.changeVersion
        if (!kick.hasKickAccountFollowCapability() || follows.pendingKickFollows.hasPending(login)) return
        if (kick.getKickAccountFollowState(login) != true) return
        follows.cacheKickFollow(item) {
            follows.changeVersion == version && accountId() == account && kick.kickFollowCredentialKey() == credential
        }
    }

    suspend fun follow(item: LocalFollowChannel, onKick: Boolean) = withContext(NonCancellable + Dispatchers.IO) {
        if (onKick) enqueue(item, true) else follows.saveFollow(item)
    }

    suspend fun unfollow(item: LocalFollowChannel, kickDefault: Boolean): Boolean = withContext(NonCancellable + Dispatchers.IO) {
        val existing = follows.getFollow(item.userId, item.userLogin)
        val onKick = existing?.isKickFollow ?: kickDefault
        if (onKick) enqueue(existing ?: item, false) else existing?.let { follows.deleteFollow(it) }
        onKick
    }

    private suspend fun enqueue(item: LocalFollowChannel, following: Boolean) {
        val account = requireNotNull(accountId()) { "Kick login is required" }
        check(kick.hasKickAccountFollowCapability()) { "Kick website login is required" }
        discardOtherAccounts()
        val action = follows.stageKickFollow(account, item, following)
        DiagnosticLogger.i("KickFollowActions", "Follow intent saved: ${action.login}, following=$following")
        try {
            KickFollowWorker.enqueue(context).result.get(10, TimeUnit.SECONDS)
        } catch (error: Exception) {
            follows.failKickFollow(action, permanent = true)
            throw IOException("Unable to schedule Kick follow update", error)
        }
    }

    fun resumePending() {
        applicationScope.launch {
            try {
                if (follows.pendingKickFollows.pending().isNotEmpty()) KickFollowWorker.enqueue(context)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                DiagnosticLogger.w("KickFollowActions", "Unable to reschedule pending follow updates")
            }
        }
    }

    suspend fun discardOtherAccounts() {
        val account = accountId()
        follows.pendingKickFollows.pending().filter { it.accountId != account }.forEach { follows.discardKickFollow(it, account) }
    }

    suspend fun dismissFailure(action: PendingKickFollow) {
        follows.pendingKickFollows.remove(action.accountId, action.login, action.revision)
    }

    suspend fun drain(): Boolean = processing.withLock {
        discardOtherAccounts()
        var pending = follows.pendingKickFollows.pending()
        while (pending.isNotEmpty()) {
            var retry = false
            for (saved in pending) {
                val action = follows.pendingKickFollows.get(saved.accountId, saved.login)?.takeUnless { it.failed }
                if (action != null) {
                    if (accountId() != action.accountId) follows.discardKickFollow(action, accountId())
                    else retry = !deliver(action) || retry
                }
            }
            if (retry) return@withLock false
            pending = follows.pendingKickFollows.pending()
        }
        true
    }

    private suspend fun deliver(action: PendingKickFollow): Boolean = try {
        verifyAccount(action.accountId)
        if (accountId() == action.accountId) {
            check(kick.setKickAccountFollow(action.login, action.following)) { "Kick rejected follow update" }
            if (accountId() == action.accountId) {
                if (!action.following) notifications.disableNotificationsForChannel(listOf(action.channelId, action.login))
                follows.finishKickFollow(action)
                DiagnosticLogger.i("KickFollowActions", "Follow intent confirmed: ${action.login}, following=${action.following}")
            }
        }
        true
    } catch (error: CancellationException) {
        throw error
    } catch (error: KickWebResponseException) {
        val rejected = error.statusCode in 400..499 && error.statusCode !in setOf(408, 429)
        recordFailure(action, rejected || action.attempts >= 4)
    } catch (_: IOException) {
        recordFailure(action, action.attempts >= 4)
    } catch (_: Exception) {
        recordFailure(action, permanent = true)
    }

    private suspend fun verifyAccount(account: String) {
        val credential = kick.kickFollowCredentialKey()
            ?: throw IOException("Kick follow session is unavailable or changed")
        val identity = account to credential
        if (verifiedSession == identity) return
        val websiteAccount = kick.getKickWebUserId()
        val changed = accountId() != account || kick.kickFollowCredentialKey() != credential
        if (websiteAccount == null || changed) throw IOException("Kick follow session is unavailable or changed")
        check(websiteAccount == account) { "Kick follow account changed" }
        verifiedSession = identity
    }

    private suspend fun recordFailure(action: PendingKickFollow, permanent: Boolean): Boolean {
        if (accountId() != action.accountId) return true
        if (follows.pendingKickFollows.get(action.accountId, action.login)?.revision != action.revision) return true
        follows.failKickFollow(action, permanent)
        DiagnosticLogger.w("KickFollowActions", "Follow update failed for ${action.login}; retry=${!permanent}")
        return permanent
    }
}
