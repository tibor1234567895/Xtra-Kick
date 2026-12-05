package com.xtrakick.app.ui.player

/**
 * Coordinates Kick viewer watch presence across all actively playing MultiPOV slots.
 *
 * Keying sessions by slot key keeps sockets alive across focus switches (no duplicate
 * sockets or racing channel_disconnect frames) while guaranteeing exactly one 120s
 * /gamification/challenges rewards poller runs whenever any Kick slot is playing.
 */
class MultiPovWatchCoordinator(
    private val sessionFactory: (key: String, initialPollRewards: Boolean) -> MultiPovWatchSession,
) {
    data class Target(
        val key: String,
        val channelId: String?,
        val livestreamId: String?,
        val channelLogin: String?,
    )

    private val lock = Any()
    private val sessions = linkedMapOf<String, MultiPovWatchSession>()
    private var pollingKey: String? = null

    fun sync(targets: List<Target>) {
        if (targets.isEmpty()) {
            clear()
            return
        }
        val desired = linkedMapOf<String, Target>()
        targets.forEach { desired[it.key] = it }

        val removed = mutableListOf<MultiPovWatchSession>()
        val updates = mutableListOf<Triple<MultiPovWatchSession, Target, Boolean>>()
        synchronized(lock) {
            val iterator = sessions.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (entry.key !in desired) {
                    removed.add(entry.value)
                    iterator.remove()
                }
            }
            val nextPollingKey = pollingKey?.takeIf { it in desired } ?: desired.keys.first()
            pollingKey = nextPollingKey
            desired.forEach { (key, target) ->
                val poll = key == nextPollingKey
                val session = sessions.getOrPut(key) { sessionFactory(key, poll) }
                updates.add(Triple(session, target, poll))
            }
        }
        removed.forEach { it.stopAndRelease() }
        updates.forEach { (session, target, poll) ->
            session.setPollRewards(poll)
            session.setMetadata(target.channelId, target.livestreamId, target.channelLogin)
        }
    }

    fun onRewardsToggle(enabled: Boolean) {
        val snapshot = synchronized(lock) { sessions.values.toList() }
        snapshot.forEach { it.onRewardsToggle(enabled) }
    }

    fun isActive(key: String): Boolean = synchronized(lock) { key in sessions }

    fun clear() {
        val snapshot = synchronized(lock) {
            pollingKey = null
            if (sessions.isEmpty()) return
            val values = sessions.values.toList()
            sessions.clear()
            values
        }
        snapshot.forEach { it.stopAndRelease() }
    }
}
