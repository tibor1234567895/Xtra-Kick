package com.xtrakick.app.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

import android.os.SystemClock
import com.xtrakick.app.db.SubVodUrlDao
import com.xtrakick.app.model.ui.SubVodUrl
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SubVodStore internal constructor(
    private val dao: SubVodUrlDao,
    private val nowWallMs: () -> Long,
    private val nowElapsedMs: () -> Long,
) {
    @Inject
    constructor(dao: SubVodUrlDao) : this(
        dao = dao,
        nowWallMs = System::currentTimeMillis,
        nowElapsedMs = SystemClock::elapsedRealtime,
    )

    data class NegativeEntry(
        val untilElapsedMs: Long,
        val retryable: Boolean,
    )

    private val lock = Any()
    private val dbMutex = Mutex()
    private val positiveLru = object : LinkedHashMap<String, SubVodUrl>(MAX_LRU_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SubVodUrl>?): Boolean =
            size > MAX_LRU_ENTRIES
    }
    private val negativeLru = object : LinkedHashMap<String, NegativeEntry>(MAX_LRU_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, NegativeEntry>?): Boolean =
            size > MAX_LRU_ENTRIES
    }
    private val expiredLru = object : LinkedHashMap<String, Boolean>(MAX_LRU_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean =
            size > MAX_LRU_ENTRIES
    }

    private fun normalize(videoId: String): String = videoId.trim().lowercase(Locale.ROOT)

    private fun isValid(entry: SubVodUrl): Boolean {
        val usableTtlMs = (entry.expiresInSec - TTL_SAFETY_BUFFER_SEC).coerceAtLeast(0L) * 1000L
        if (usableTtlMs <= 0L) return false
        val now = nowWallMs()
        val elapsed = now - entry.fetchedAtMs
        // Tolerate routine backward NTP clock steps without invalidating valid cached URLs.
        if (elapsed >= -NTP_SKEW_TOLERANCE_MS && elapsed < usableTtlMs) {
            return true
        }
        // On larger backward wall-clock jumps, fall back to server expiresAt check.
        if (elapsed < -NTP_SKEW_TOLERANCE_MS && entry.expiresAt > 0L) {
            return (now / 1000L) + TTL_SAFETY_BUFFER_SEC < entry.expiresAt
        }
        return false
    }

    private suspend inline fun <T> runDao(block: () -> T): T? {
        return try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    suspend fun getPositive(videoId: String): SubVodUrl? = dbMutex.withLock {
        val key = normalize(videoId)
        synchronized(lock) {
            val cached = positiveLru[key]
            if (cached != null) {
                if (isValid(cached)) return@withLock cached
                positiveLru.remove(key)
            }
        }
        val persisted = runDao { dao.get(key) } ?: return@withLock null
        if (!isValid(persisted)) {
            runDao { dao.deleteById(key) }
            return@withLock null
        }
        synchronized(lock) {
            positiveLru[key] = persisted
        }
        persisted
    }

    suspend fun putPositive(
        videoId: String,
        url: String,
        expiresAt: Long,
        expiresInSec: Long,
        source: String,
    ) = dbMutex.withLock {
        if (expiresInSec <= TTL_SAFETY_BUFFER_SEC) return@withLock
        val clampedExpiresInSec = expiresInSec.coerceAtMost(MAX_POSITIVE_TTL_SEC)
        val key = normalize(videoId)
        val fetchedAt = nowWallMs()
        val entry = SubVodUrl(
            videoId = key,
            url = url,
            expiresAt = expiresAt,
            expiresInSec = clampedExpiresInSec,
            fetchedAtMs = fetchedAt,
            localExpiresAtMs = fetchedAt + (clampedExpiresInSec * 1000L),
            source = source,
        )
        synchronized(lock) {
            positiveLru[key] = entry
            negativeLru.remove(key)
            expiredLru.remove(key)
        }
        runDao { dao.upsert(entry) }
    }

    fun getNegative(videoId: String): NegativeEntry? {
        val key = normalize(videoId)
        synchronized(lock) {
            val entry = negativeLru[key] ?: return null
            if (nowElapsedMs() < entry.untilElapsedMs) return entry
            negativeLru.remove(key)
            return null
        }
    }

    fun putNegative(videoId: String, ttlMs: Long, retryable: Boolean) {
        val key = normalize(videoId)
        val boundedTtl = ttlMs.coerceIn(1_000L, MAX_NEGATIVE_TTL_MS)
        synchronized(lock) {
            negativeLru[key] = NegativeEntry(
                untilElapsedMs = nowElapsedMs() + boundedTtl,
                retryable = retryable,
            )
        }
    }

    fun clearNegative(videoId: String) {
        val key = normalize(videoId)
        synchronized(lock) {
            negativeLru.remove(key)
        }
    }

    fun isExpired(videoId: String): Boolean {
        val key = normalize(videoId)
        synchronized(lock) {
            return expiredLru.containsKey(key)
        }
    }

    suspend fun markExpired(videoId: String) = dbMutex.withLock {
        val key = normalize(videoId)
        synchronized(lock) {
            expiredLru[key] = true
            positiveLru.remove(key)
            negativeLru.remove(key)
        }
        runDao { dao.deleteById(key) }
    }

    suspend fun invalidate(videoId: String) = dbMutex.withLock {
        val key = normalize(videoId)
        synchronized(lock) {
            positiveLru.remove(key)
            negativeLru.remove(key)
            expiredLru.remove(key)
        }
        runDao { dao.deleteById(key) }
    }

    suspend fun pruneExpired() = dbMutex.withLock {
        runDao { dao.deleteExpired(nowWallMs()) }
    }

    companion object {
        private const val MAX_LRU_ENTRIES = 200
        private const val TTL_SAFETY_BUFFER_SEC = 60L
        private const val MAX_POSITIVE_TTL_SEC = 31L * 86_400L
        private const val NTP_SKEW_TOLERANCE_MS = 60_000L
        internal const val MAX_NEGATIVE_TTL_MS = 60_000L
    }
}
