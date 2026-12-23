package com.xtrakick.app.repository

import com.xtrakick.app.db.LocalFollowsChannelDao
import com.xtrakick.app.db.AppDatabase
import androidx.room.withTransaction
import com.xtrakick.app.model.ui.LocalFollowChannel
import com.xtrakick.app.model.PendingKickFollow
import com.xtrakick.app.util.AppConstants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import java.util.UUID

@Singleton
class LocalFollowChannelRepository @Inject constructor(
    private val localFollowsChannelDao: LocalFollowsChannelDao,
    private val database: AppDatabase,
) {

    private val _followsChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val followsChanged: SharedFlow<Unit> = _followsChanged.asSharedFlow()
    private val revision = AtomicLong()
    val changeVersion: Long get() = revision.get()

    val pendingKickFollows get() = database.pendingKickFollows()

    fun observeFollowing(login: String) = localFollowsChannelDao.observeFollowing(login.lowercase(Locale.ROOT))

    fun observeKickFollowPending(login: String) = pendingKickFollows.observePending(login.lowercase(Locale.ROOT))

    suspend fun stageKickFollow(accountId: String, item: LocalFollowChannel, following: Boolean): PendingKickFollow = withContext(Dispatchers.IO) {
        val action = database.withTransaction {
            val login = requireNotNull(item.userLogin?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotBlank))
            val existing = findExistingFollow(item.userId, login)
            val pending = pendingKickFollows.get(accountId, login)?.takeUnless { it.failed }
            val action = PendingKickFollow(accountId, login, item.userId ?: login,
                item.userName ?: existing?.userName, item.channelLogo ?: existing?.channelLogo, following,
                pending?.previousSourceMask ?: existing?.sourceMask ?: 0, UUID.randomUUID().toString())
            pendingKickFollows.put(action)
            if (following) {
                upsertLocalFollowInternal(action.channelId, login, action.name, action.logo, AppConstants.FOLLOW_SOURCE_MASK_KICK)
            } else {
                existing?.let { localFollowsChannelDao.delete(it) }
            }
            action
        }
        notifyFollowsChanged()
        action
    }

    suspend fun finishKickFollow(action: PendingKickFollow) = withContext(Dispatchers.IO) {
        val confirmed = database.withTransaction {
            val current = pendingKickFollows.get(action.accountId, action.login) ?: return@withTransaction false
            if (current.revision == action.revision) {
                pendingKickFollows.remove(action.accountId, action.login, action.revision)
            } else {
                val confirmedMask = if (action.following) {
                    current.previousSourceMask or AppConstants.FOLLOW_SOURCE_MASK_KICK
                } else {
                    0
                }
                val updated = current.copy(previousSourceMask = confirmedMask)
                pendingKickFollows.put(updated)
                if (updated.failed) {
                    restoreKickFollow(updated)
                }
            }
            // Invalidate snapshots before removal of the pending guard becomes visible.
            revision.incrementAndGet()
            true
        }
        if (confirmed) _followsChanged.tryEmit(Unit)
    }

    suspend fun discardKickFollow(action: PendingKickFollow, activeAccountId: String?) = withContext(Dispatchers.IO) {
        database.withTransaction {
            if (pendingKickFollows.get(action.accountId, action.login)?.revision != action.revision) return@withTransaction
            val anotherAccountHasIntent = activeAccountId?.let { pendingKickFollows.get(it, action.login) }?.failed == false
            if (!anotherAccountHasIntent) {
                val existing = findExistingFollow(action.channelId, action.login)
                val localMask = (action.previousSourceMask or (existing?.sourceMask ?: 0)) and AppConstants.FOLLOW_SOURCE_MASK_LOCAL
                when {
                    localMask == 0 -> existing?.let { localFollowsChannelDao.delete(it) }
                    existing != null -> {
                        existing.sourceMask = localMask
                        localFollowsChannelDao.update(existing)
                    }
                    else -> upsertLocalFollowInternal(action.channelId, action.login, action.name, action.logo, localMask)
                }
            }
            pendingKickFollows.remove(action.accountId, action.login, action.revision)
        }
        notifyFollowsChanged()
    }

    suspend fun failKickFollow(action: PendingKickFollow, permanent: Boolean) = withContext(Dispatchers.IO) {
        var changed = false
        database.withTransaction {
            val current = pendingKickFollows.get(action.accountId, action.login) ?: return@withTransaction
            if (current.revision != action.revision) return@withTransaction
            pendingKickFollows.put(current.copy(attempts = current.attempts + 1, failed = permanent))
            if (permanent) {
                restoreKickFollow(current)
                changed = true
            }
        }
        if (changed) notifyFollowsChanged()
    }

    private fun restoreKickFollow(action: PendingKickFollow) {
        val existing = findExistingFollow(action.channelId, action.login)
        val mask = action.previousSourceMask or ((existing?.sourceMask ?: 0) and AppConstants.FOLLOW_SOURCE_MASK_LOCAL)
        if (mask == 0) {
            existing?.let { localFollowsChannelDao.delete(it) }
        } else if (existing != null) {
            existing.sourceMask = mask
            localFollowsChannelDao.update(existing)
        } else {
            upsertLocalFollowInternal(action.channelId, action.login, action.name, action.logo, mask)
        }
    }

    fun notifyFollowsChanged() {
        revision.incrementAndGet()
        _followsChanged.tryEmit(Unit)
    }

    internal suspend fun cacheKickFollow(item: LocalFollowChannel, canApply: () -> Boolean): Boolean = withContext(Dispatchers.IO) {
        val login = item.userLogin?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotBlank)
            ?: return@withContext false
        try {
            val saved = database.withTransaction {
                if (!canApply() || pendingKickFollows.hasPending(login)) return@withTransaction false
                upsertLocalFollowInternal(item.userId, login, item.userName, item.channelLogo, AppConstants.FOLLOW_SOURCE_MASK_KICK)
                if (!canApply()) throw FollowSyncChanged()
                true
            }
            if (saved) notifyFollowsChanged()
            saved
        } catch (_: FollowSyncChanged) {
            false
        }
    }

    suspend fun reconcileKickFollows(items: List<LocalFollowChannel>, canApply: () -> Boolean): Boolean = withContext(Dispatchers.IO) {
        var changed = false
        try {
            val applied = database.withTransaction {
                if (!canApply()) return@withTransaction false
                val existing = dedupeFollows(localFollowsChannelDao.getAll())
                val pendingLogins = pendingKickFollows.pending().mapTo(HashSet()) { it.login }
                val byLogin = existing.mapNotNull { item ->
                    item.userLogin?.trim()?.lowercase(Locale.ROOT)?.let { it to item }
                }.toMap()
                val incoming = items.associateBy { it.userLogin?.trim()?.lowercase(Locale.ROOT) }
                require(null !in incoming && "" !in incoming) { "Missing synced Kick login" }
                items.forEach { item ->
                    val login = item.userLogin?.trim()?.lowercase(Locale.ROOT)
                    if (login in pendingLogins) return@forEach
                    val saved = byLogin[login]
                    if (saved == null) {
                        item.sourceMask = AppConstants.FOLLOW_SOURCE_MASK_KICK
                        localFollowsChannelDao.insert(item)
                        changed = true
                    } else {
                        val name = item.userName?.takeIf { it.isNotBlank() } ?: saved.userName
                        val logo = item.channelLogo?.takeIf { it.isNotBlank() } ?: saved.channelLogo
                        val mask = saved.sourceMask or AppConstants.FOLLOW_SOURCE_MASK_KICK
                        if (name != saved.userName || logo != saved.channelLogo || mask != saved.sourceMask) {
                            saved.userName = name
                            saved.channelLogo = logo
                            saved.sourceMask = mask
                            localFollowsChannelDao.update(saved)
                            changed = true
                        }
                    }
                }
                existing.forEach { item ->
                    val login = item.userLogin?.trim()?.lowercase(Locale.ROOT)
                    if (login in pendingLogins) return@forEach
                    if (item.isKickFollow && login !in incoming) {
                        if ((item.sourceMask and AppConstants.FOLLOW_SOURCE_MASK_LOCAL) != 0) {
                            item.sourceMask = item.sourceMask and AppConstants.FOLLOW_SOURCE_MASK_KICK.inv()
                            localFollowsChannelDao.update(item)
                        } else {
                            localFollowsChannelDao.delete(item)
                        }
                        changed = true
                    }
                }
                if (!canApply()) throw FollowSyncChanged()
                true
            }
            if (applied && changed) notifyFollowsChanged()
            applied
        } catch (_: FollowSyncChanged) {
            false
        }
    }

    private class FollowSyncChanged : RuntimeException()

    suspend fun loadFollows() = withContext(Dispatchers.IO) {
        database.withTransaction { dedupeFollows(localFollowsChannelDao.getAll()) }
    }

    suspend fun getFollow(userId: String?, userLogin: String?) = withContext(Dispatchers.IO) {
        database.withTransaction { findExistingFollow(userId, userLogin) }
    }

    internal suspend fun updateCachedLogo(follow: LocalFollowChannel, logo: String) = withContext(Dispatchers.IO) {
        database.withTransaction {
            val current = findExistingFollow(follow.userId, follow.userLogin) ?: return@withTransaction
            if (current.channelLogo == follow.channelLogo) {
                current.channelLogo = logo
                localFollowsChannelDao.update(current)
            }
        }
    }

    suspend fun saveFollow(item: LocalFollowChannel) = withContext(Dispatchers.IO) {
        upsertLocalFollow(item.userId, item.userLogin, item.userName, item.channelLogo, item.sourceMask)
    }

    suspend fun deleteFollow(item: LocalFollowChannel) = withContext(Dispatchers.IO) {
        removeLocalFollow(item.userId, item.userLogin)
    }

    suspend fun updateFollow(item: LocalFollowChannel) = withContext(Dispatchers.IO) {
        localFollowsChannelDao.update(item)
        notifyFollowsChanged()
    }

    suspend fun deleteAllFollows() = withContext(Dispatchers.IO) {
        localFollowsChannelDao.deleteAll()
        notifyFollowsChanged()
    }

    suspend fun clearKickFollows() = withContext(Dispatchers.IO) {
        val changed = database.withTransaction {
            val existing = dedupeFollows(localFollowsChannelDao.getAll())
            var modified = false
            existing.forEach { item ->
                if (item.isKickFollow) {
                    if ((item.sourceMask and AppConstants.FOLLOW_SOURCE_MASK_LOCAL) != 0) {
                        item.sourceMask = item.sourceMask and AppConstants.FOLLOW_SOURCE_MASK_KICK.inv()
                        localFollowsChannelDao.update(item)
                    } else {
                        localFollowsChannelDao.delete(item)
                    }
                    modified = true
                }
            }
            modified
        }
        if (changed) {
            notifyFollowsChanged()
        }
    }

    suspend fun upsertLocalFollow(
        userId: String?,
        userLogin: String?,
        userName: String?,
        channelLogo: String? = null,
        sourceMask: Int? = null,
    ) = withContext(Dispatchers.IO) {
        database.withTransaction { upsertLocalFollowInternal(userId, userLogin, userName, channelLogo, sourceMask) }
        notifyFollowsChanged()
    }

    suspend fun upsertLocalFollows(items: List<LocalFollowChannel>) = withContext(Dispatchers.IO) {
        database.withTransaction {
            val existing = dedupeFollows(localFollowsChannelDao.getAll())
            val byId = existing.mapNotNull { item -> item.userId?.let { it to item } }.toMap().toMutableMap()
            val byLogin = existing.mapNotNull { item -> item.userLogin?.lowercase()?.let { it to item } }.toMap().toMutableMap()
            items.forEach { item ->
                if (item.userId.isNullOrBlank() && item.userLogin.isNullOrBlank()) return@forEach
                val saved = item.userId?.let(byId::get) ?: item.userLogin?.lowercase()?.let(byLogin::get)
                val result = if (saved == null) {
                    LocalFollowChannel(item.userId, item.userLogin, item.userName, item.channelLogo, item.sourceMask).also {
                        it.id = localFollowsChannelDao.insert(it).toInt()
                    }
                } else {
                    saved.apply {
                        userId = item.userId?.takeIf { it.isNotBlank() } ?: userId
                        userLogin = item.userLogin?.takeIf { it.isNotBlank() } ?: userLogin
                        userName = item.userName?.takeIf { it.isNotBlank() } ?: userName
                        channelLogo = item.channelLogo?.takeIf { it.isNotBlank() } ?: channelLogo
                        sourceMask = sourceMask or item.sourceMask
                    }.also(localFollowsChannelDao::update)
                }
                result.userId?.let { byId[it] = result }
                result.userLogin?.lowercase()?.let { byLogin[it] = result }
            }
        }
        if (items.isNotEmpty()) {
            notifyFollowsChanged()
        }
    }

    internal suspend fun markKickFollows(logins: Collection<String>, canApply: () -> Boolean) = withContext(Dispatchers.IO) {
        val normalized = logins.mapNotNull { it.trim().takeIf(String::isNotBlank)?.lowercase(Locale.ROOT) }.toSet()
        if (normalized.isEmpty()) return@withContext
        database.withTransaction {
            if (!canApply()) throw CancellationException("Following account changed")
            val toUpdate = localFollowsChannelDao.getAll().filter {
                !it.isKickFollow && it.userLogin?.trim()?.lowercase(Locale.ROOT) in normalized
            }
            toUpdate.forEach { it.sourceMask = it.sourceMask or AppConstants.FOLLOW_SOURCE_MASK_KICK }
            if (toUpdate.isNotEmpty()) localFollowsChannelDao.updateAll(toUpdate)
            if (!canApply()) throw CancellationException("Following account changed")
        }
    }

    private fun upsertLocalFollowInternal(
        userId: String?,
        userLogin: String?,
        userName: String?,
        channelLogo: String? = null,
        sourceMask: Int? = null,
    ) {
        val normalizedUserId = userId?.takeIf { it.isNotBlank() }
        val normalizedUserLogin = userLogin?.takeIf { it.isNotBlank() }
        if (normalizedUserId == null && normalizedUserLogin == null) return
        val existing = findExistingFollow(normalizedUserId, normalizedUserLogin)
        if (existing == null) {
            localFollowsChannelDao.insert(
                LocalFollowChannel(
                    userId = normalizedUserId,
                    userLogin = normalizedUserLogin,
                    userName = userName,
                    channelLogo = channelLogo,
                    sourceMask = sourceMask ?: AppConstants.FOLLOW_SOURCE_MASK_LOCAL,
                )
            )
        } else {
            existing.userId = normalizedUserId ?: existing.userId
            existing.userLogin = normalizedUserLogin ?: existing.userLogin
            existing.userName = userName?.takeIf { it.isNotBlank() } ?: existing.userName
            existing.channelLogo = channelLogo?.takeIf { it.isNotBlank() } ?: existing.channelLogo
            if (sourceMask != null) {
                existing.sourceMask = existing.sourceMask or sourceMask
            }
            localFollowsChannelDao.update(existing)
        }
    }

    suspend fun removeLocalFollow(userId: String?, userLogin: String?) = withContext(Dispatchers.IO) {
        database.withTransaction {
        findExistingFollow(userId?.takeIf { it.isNotBlank() }, userLogin?.takeIf { it.isNotBlank() })?.let { existing ->
            localFollowsChannelDao.delete(existing)
            notifyFollowsChanged()
        }
        }
    }

    private fun findExistingFollow(userId: String?, userLogin: String?): LocalFollowChannel? {
        val matches = localFollowsChannelDao.getByUserIdOrLogin(
            userId?.takeIf { it.isNotBlank() },
            userLogin?.takeIf { it.isNotBlank() }
        )
        return dedupeFollows(matches).firstOrNull()
    }

    private fun dedupeFollows(items: List<LocalFollowChannel>): List<LocalFollowChannel> {
        if (items.isEmpty()) return items

        val deduped = ArrayList<LocalFollowChannel>()
        val seenIds = HashMap<String, LocalFollowChannel>()
        val seenLogins = HashMap<String, LocalFollowChannel>()

        items.forEach { item ->
            val idKey = item.userId?.trim()?.takeIf { it.isNotEmpty() }
            val loginKey = item.userLogin?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            val existing = idKey?.let(seenIds::get) ?: loginKey?.let(seenLogins::get)

            if (existing == null) {
                deduped += item
                idKey?.let { seenIds[it] = item }
                loginKey?.let { seenLogins[it] = item }
            } else {
                val mergedId = existing.userId ?: item.userId
                val mergedLogin = existing.userLogin ?: item.userLogin
                val mergedName = existing.userName?.takeIf { it.isNotBlank() } ?: item.userName?.takeIf { it.isNotBlank() } ?: existing.userName
                val mergedLogo = existing.channelLogo?.takeIf { it.isNotBlank() } ?: item.channelLogo?.takeIf { it.isNotBlank() } ?: existing.channelLogo
                val mergedSourceMask = existing.sourceMask or item.sourceMask

                var changed = false
                if (existing.userId != mergedId) {
                    existing.userId = mergedId
                    changed = true
                }
                if (existing.userLogin != mergedLogin) {
                    existing.userLogin = mergedLogin
                    changed = true
                }
                if (existing.userName != mergedName) {
                    existing.userName = mergedName
                    changed = true
                }
                if (existing.channelLogo != mergedLogo) {
                    existing.channelLogo = mergedLogo
                    changed = true
                }
                if (existing.sourceMask != mergedSourceMask) {
                    existing.sourceMask = mergedSourceMask
                    changed = true
                }

                if (changed) {
                    localFollowsChannelDao.update(existing)
                }

                idKey?.let { seenIds[it] = existing }
                loginKey?.let { seenLogins[it] = existing }
                localFollowsChannelDao.delete(item)
            }
        }

        return deduped
    }
}
