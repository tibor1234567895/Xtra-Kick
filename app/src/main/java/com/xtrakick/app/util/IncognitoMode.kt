package com.xtrakick.app.util

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.edit
import com.xtrakick.app.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

object IncognitoMode {
    const val KEY = "incognito_until"
    private const val BOOT = "incognito_boot"
    private const val WALL_END = "incognito_wall_end"
    const val MANUAL = Long.MAX_VALUE
    private val deadline = MutableStateFlow(0L)
    val until = deadline.asStateFlow()
    private val timerLock = Any()
    private var timer: Job? = null

    fun storage(context: Context) = context.getSharedPreferences("incognito", Context.MODE_PRIVATE)

    fun active(end: Long, now: Long = SystemClock.elapsedRealtime()) = end > now

    fun isActive(context: Context, now: Long = SystemClock.elapsedRealtime()): Boolean =
        active(storage(context).getLong(KEY, 0L), now)

    fun trackingEnabled(enabled: Boolean, end: Long, now: Long = SystemClock.elapsedRealtime()) =
        enabled && !active(end, now)

    fun restore(context: Context) {
        val prefs = storage(context)
        val saved = prefs.getLong(KEY, 0L)
        if (saved == 0L && deadline.value == 0L) return
        val currentBoot = bootCount(context)
        val savedBoot = prefs.getInt(BOOT, -1)
        val wallDerivedEnd = SystemClock.elapsedRealtime() + (prefs.getLong(WALL_END, 0L) - System.currentTimeMillis())
        val end = when {
            saved == 0L || saved == MANUAL -> saved
            currentBoot >= 0 && savedBoot == currentBoot -> saved
            currentBoot < 0 && savedBoot < 0 -> minOf(saved, wallDerivedEnd)
            else -> wallDerivedEnd
        }
        val restored = if (active(end)) end else 0L
        if (restored == saved) schedule(context.applicationContext, restored) else setUntil(context, restored)
    }

    private fun bootCount(context: Context) =
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)

    fun pauseFor(context: Context, minutes: Int) {
        val end = if (minutes > 0) SystemClock.elapsedRealtime() + minutes * 60_000L else 0L
        setUntil(context, end)
    }

    fun setUntil(context: Context, end: Long) {
        val app = context.applicationContext
        val effectiveEnd = if (end == 0L || end == MANUAL || active(end)) end else 0L
        synchronized(timerLock) {
            persistUntil(app, effectiveEnd)
            scheduleLocked(app, effectiveEnd)
        }
    }

    private fun persistUntil(app: Context, end: Long) {
        storage(app).edit {
            putLong(KEY, end)
            if (end != 0L && end != MANUAL) {
                putInt(BOOT, bootCount(app))
                putLong(WALL_END, System.currentTimeMillis() + (end - SystemClock.elapsedRealtime()))
            } else {
                remove(BOOT)
                remove(WALL_END)
            }
        }
    }

    private fun schedule(app: Context, end: Long) {
        synchronized(timerLock) {
            scheduleLocked(app, end)
        }
    }

    private fun scheduleLocked(app: Context, end: Long) {
        timer?.cancel()
        timer = null
        deadline.value = end
        if (end == 0L || end == MANUAL || !active(end)) return
        var selfJob: Job? = null
        val launched = CoroutineScope(Dispatchers.Main.immediate).launch(start = CoroutineStart.LAZY) {
            while (active(end)) {
                delay((end - SystemClock.elapsedRealtime()).coerceIn(1L, 60_000L))
            }
            val expiredCurrent = synchronized(timerLock) {
                if (timer !== selfJob) return@synchronized false
                timer = null
                deadline.value = 0L
                persistUntil(app, 0L)
                true
            }
            if (expiredCurrent &&
                WebSocketRuntime.isAppInForeground &&
                app.prefs().getBoolean(AppConstants.KICK_DAILY_REWARDS_ENABLED, true)
            ) {
                Toast.makeText(app, R.string.incognito_ended, Toast.LENGTH_SHORT).show()
            }
        }
        selfJob = launched
        timer = launched
        launched.start()
    }
}
