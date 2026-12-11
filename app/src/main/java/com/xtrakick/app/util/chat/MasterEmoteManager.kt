package com.xtrakick.app.util.chat

import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import java.util.LinkedHashMap

/**
 * Manages active [MasterAnimatedEmote] instances for chat rendering.
 *
 * Maintains a bounded LRU cache of running master decoders, deduplicating
 * animation decodes and frame timelines across all visible chat messages.
 */
internal object MasterEmoteManager {

    @Volatile
    var isSyncEnabled: Boolean = true

    private const val MAX_MASTERS = 100
    private const val IDLE_RETENTION_MS = 15_000L
    private val mainHandler = Handler(Looper.getMainLooper())
    private var idleTrimScheduled = false
    private val idleTrimRunnable = Runnable {
        synchronized(masters) { idleTrimScheduled = false }
        trimIdle()
    }

    private val masters = object : LinkedHashMap<ChatAdapterUtils.ChatImageKey, MasterAnimatedEmote>(MAX_MASTERS, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ChatAdapterUtils.ChatImageKey, MasterAnimatedEmote>?): Boolean {
            if (size > MAX_MASTERS) {
                eldest?.value?.release()
                return true
            }
            return false
        }
    }

    fun getMaster(key: ChatAdapterUtils.ChatImageKey): MasterAnimatedEmote? = synchronized(masters) {
        masters[key]
    }

    fun getOrCreateMaster(
        key: ChatAdapterUtils.ChatImageKey,
        rawDrawable: Drawable,
        targetHeight: Int,
        fps: Int,
    ): MasterAnimatedEmote = synchronized(masters) {
        scheduleIdleTrim()
        masters.getOrPut(key) {
            MasterAnimatedEmote(key, rawDrawable, targetHeight.coerceAtLeast(1), fps)
        }
    }

    fun reattachOrAdopt(master: MasterAnimatedEmote): MasterAnimatedEmote = synchronized(masters) {
        scheduleIdleTrim()
        masters.getOrPut(master.key) { master }
    }

    fun scheduleIdleTrim() = synchronized(masters) {
        if (!idleTrimScheduled) {
            idleTrimScheduled = true
            mainHandler.postDelayed(idleTrimRunnable, IDLE_RETENTION_MS)
        }
    }

    fun updateFps(fps: Int) = synchronized(masters) {
        masters.values.forEach { it.updateFrameRate(fps) }
    }

    fun trimIdle(): Int = synchronized(masters) {
        var evicted = 0
        val iterator = masters.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value.activeSubscriberCount == 0) {
                entry.value.release()
                iterator.remove()
                evicted++
            }
        }
        evicted
    }

    fun stopIdleNow() = synchronized(masters) {
        masters.values.forEach { it.stopIfIdleNow() }
    }

    fun clear() = synchronized(masters) {
        mainHandler.removeCallbacks(idleTrimRunnable)
        idleTrimScheduled = false
        masters.values.forEach { it.release() }
        masters.clear()
    }

    val activeMasterCount: Int
        get() = synchronized(masters) { masters.size }
}
