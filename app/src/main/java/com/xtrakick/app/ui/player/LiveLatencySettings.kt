package com.xtrakick.app.ui.player

import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit
import kotlin.math.roundToInt
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import com.xtrakick.app.BuildConfig
import com.xtrakick.app.util.AppConstants

data class LiveLatencyConfig(
    val minBufferMs: Int,
    val maxBufferMs: Int,
    val playbackBufferMs: Int,
    val rebufferMs: Int,
    val targetOffsetMs: Long,
    val minPlaybackSpeed: Float?,
    val maxPlaybackSpeed: Float?
)

private data class LiveLatencyDefaults(
    val minBufferMs: Int,
    val maxBufferMs: Int,
    val playbackBufferMs: Int,
    val rebufferMs: Int,
    val targetOffsetMs: Long,
    val minPlaybackSpeed: Float?,
    val maxPlaybackSpeed: Float?
)

object LiveLatencySettings {
    private const val TAG = "LiveLatencySettings"
    private const val MIGRATION_KEY = "player_latency_profile_migrated_v2"
    private const val LIVE_EDGE_SYNC_TOLERANCE_MS = 4_000L
    const val PROFILE_LOWEST = "lowest"
    const val PROFILE_BALANCED = "balanced"
    const val PROFILE_STABLE = "stable"
    const val DEFAULT_PROFILE = PROFILE_BALANCED

    const val MIN_SAFE_FORWARD_BUFFER_MS = 750L
    // Post-rebuffer cooldown before catch-up may engage: let the SDK refill first
    // instead of speeding straight into another stall.
    const val REBUFFER_GRACE_PERIOD_MS = 8_000L
    const val CATCHUP_DRIFT_THRESHOLD_MS = 500L
    const val CATCHUP_TARGET_MARGIN_MS = 150L
    // Catch-up ceilings:
    const val MAX_IVS_CATCHUP_SPEED_DEFAULT = 1.15f
    const val MAX_IVS_CATCHUP_SPEED_LOWEST_PROFILE = 1.25f

    private val rawLatencyKeys = listOf(
        AppConstants.PLAYER_BUFFER_MIN,
        AppConstants.PLAYER_BUFFER_MAX,
        AppConstants.PLAYER_BUFFER_PLAYBACK,
        AppConstants.PLAYER_BUFFER_REBUFFER,
        AppConstants.PLAYER_LIVE_TARGET_OFFSET,
        AppConstants.PLAYER_LIVE_MIN_SPEED,
        AppConstants.PLAYER_LIVE_MAX_SPEED
    )

    fun resolve(prefs: SharedPreferences): LiveLatencyConfig {
        migrateLegacyOverrides(prefs)
        val defaults = defaultsForProfile(prefs.getString(AppConstants.PLAYER_LATENCY_PROFILE, DEFAULT_PROFILE))

        val minBufferMs = readIntOverride(prefs, AppConstants.PLAYER_BUFFER_MIN, defaults.minBufferMs)
        val maxBufferMs = readIntOverride(prefs, AppConstants.PLAYER_BUFFER_MAX, defaults.maxBufferMs)
        val playbackBufferMs = readIntOverride(prefs, AppConstants.PLAYER_BUFFER_PLAYBACK, defaults.playbackBufferMs)
        val rebufferMs = readIntOverride(prefs, AppConstants.PLAYER_BUFFER_REBUFFER, defaults.rebufferMs)
        val targetOffsetMs = readLongOverride(prefs, AppConstants.PLAYER_LIVE_TARGET_OFFSET, defaults.targetOffsetMs)
        val minPlaybackSpeed = readFloatOverride(prefs, AppConstants.PLAYER_LIVE_MIN_SPEED, defaults.minPlaybackSpeed)
        val maxPlaybackSpeed = readFloatOverride(prefs, AppConstants.PLAYER_LIVE_MAX_SPEED, defaults.maxPlaybackSpeed)
        val normalizedSpeeds = normalizeSpeeds(minPlaybackSpeed, maxPlaybackSpeed)

        return LiveLatencyConfig(
            minBufferMs = minBufferMs,
            maxBufferMs = maxBufferMs,
            playbackBufferMs = playbackBufferMs,
            rebufferMs = rebufferMs,
            targetOffsetMs = targetOffsetMs.coerceIn(250L, MAX_BUFFER_MS.toLong()),
            minPlaybackSpeed = normalizedSpeeds.first,
            maxPlaybackSpeed = normalizedSpeeds.second
        ).withValidBuffers()
    }

    /** Validates a raw preference edit string (blank resets to the active profile default). */
    fun isValidPreferenceValue(key: String, rawValue: String?): Boolean {
        val trimmed = rawValue?.trim().orEmpty()
        if (trimmed.isEmpty()) return true
        return when (key) {
            AppConstants.PLAYER_BUFFER_MIN,
            AppConstants.PLAYER_BUFFER_MAX,
            AppConstants.PLAYER_BUFFER_PLAYBACK,
            AppConstants.PLAYER_BUFFER_REBUFFER -> trimmed.toIntOrNull()?.let { it in 0..MAX_BUFFER_MS } == true
            AppConstants.PLAYER_LIVE_TARGET_OFFSET -> trimmed.toLongOrNull()?.let { it in 0L..MAX_BUFFER_MS.toLong() } == true
            AppConstants.PLAYER_LIVE_MIN_SPEED,
            AppConstants.PLAYER_LIVE_MAX_SPEED -> trimmed.toFloatOrNull()?.let { it.isFinite() && it in MIN_PLAYBACK_SPEED..MAX_PLAYBACK_SPEED } == true
            else -> true
        }
    }

    private const val MAX_BUFFER_MS = 600_000
    private const val MIN_PLAYBACK_SPEED = 0.25f
    private const val MAX_PLAYBACK_SPEED = 4.0f

    /** Enforces Media3 DefaultLoadControl's buffer ordering invariants in one place. */
    private fun LiveLatencyConfig.withValidBuffers(): LiveLatencyConfig {
        val safePlayback = playbackBufferMs.coerceIn(0, MAX_BUFFER_MS)
        val safeRebuffer = rebufferMs.coerceIn(0, MAX_BUFFER_MS)
        val safeMin = minBufferMs.coerceIn(maxOf(safePlayback, safeRebuffer), MAX_BUFFER_MS)
        val safeMax = maxBufferMs.coerceIn(safeMin, MAX_BUFFER_MS)
        return copy(
            minBufferMs = safeMin,
            maxBufferMs = safeMax,
            playbackBufferMs = safePlayback,
            rebufferMs = safeRebuffer
        )
    }

    fun preset(profile: String?): LiveLatencyConfig {
        val defaults = defaultsForProfile(profile)
        return LiveLatencyConfig(
            minBufferMs = defaults.minBufferMs,
            maxBufferMs = defaults.maxBufferMs,
            playbackBufferMs = defaults.playbackBufferMs,
            rebufferMs = defaults.rebufferMs,
            targetOffsetMs = defaults.targetOffsetMs,
            minPlaybackSpeed = defaults.minPlaybackSpeed,
            maxPlaybackSpeed = defaults.maxPlaybackSpeed
        )
    }

    fun applyPreset(prefs: SharedPreferences, profile: String) {
        val config = preset(profile)
        prefs.edit {
            putString(AppConstants.PLAYER_LATENCY_PROFILE, profile)
            putString(AppConstants.PLAYER_BUFFER_MIN, config.minBufferMs.toString())
            putString(AppConstants.PLAYER_BUFFER_MAX, config.maxBufferMs.toString())
            putString(AppConstants.PLAYER_BUFFER_PLAYBACK, config.playbackBufferMs.toString())
            putString(AppConstants.PLAYER_BUFFER_REBUFFER, config.rebufferMs.toString())
            putString(AppConstants.PLAYER_LIVE_TARGET_OFFSET, config.targetOffsetMs.toString())
            putString(AppConstants.PLAYER_LIVE_MIN_SPEED, config.minPlaybackSpeed?.toString().orEmpty())
            putString(AppConstants.PLAYER_LIVE_MAX_SPEED, config.maxPlaybackSpeed?.toString().orEmpty())
        }
    }

    fun materializeProfileValues(prefs: SharedPreferences): Boolean {
        val missingKeys = rawLatencyKeys.filter { prefs.getString(it, null).isNullOrBlank() }
        if (missingKeys.isEmpty()) {
            return false
        }
        val profile = prefs.getString(AppConstants.PLAYER_LATENCY_PROFILE, DEFAULT_PROFILE) ?: DEFAULT_PROFILE
        val config = preset(profile)
        debugLog(prefs, "Materializing latency profile '$profile' into raw settings for keys=${missingKeys.joinToString()}")
        prefs.edit {
            putString(AppConstants.PLAYER_LATENCY_PROFILE, profile)
            if (AppConstants.PLAYER_BUFFER_MIN in missingKeys) putString(AppConstants.PLAYER_BUFFER_MIN, config.minBufferMs.toString())
            if (AppConstants.PLAYER_BUFFER_MAX in missingKeys) putString(AppConstants.PLAYER_BUFFER_MAX, config.maxBufferMs.toString())
            if (AppConstants.PLAYER_BUFFER_PLAYBACK in missingKeys) putString(AppConstants.PLAYER_BUFFER_PLAYBACK, config.playbackBufferMs.toString())
            if (AppConstants.PLAYER_BUFFER_REBUFFER in missingKeys) putString(AppConstants.PLAYER_BUFFER_REBUFFER, config.rebufferMs.toString())
            if (AppConstants.PLAYER_LIVE_TARGET_OFFSET in missingKeys) putString(AppConstants.PLAYER_LIVE_TARGET_OFFSET, config.targetOffsetMs.toString())
            if (AppConstants.PLAYER_LIVE_MIN_SPEED in missingKeys) putString(AppConstants.PLAYER_LIVE_MIN_SPEED, config.minPlaybackSpeed?.toString().orEmpty())
            if (AppConstants.PLAYER_LIVE_MAX_SPEED in missingKeys) putString(AppConstants.PLAYER_LIVE_MAX_SPEED, config.maxPlaybackSpeed?.toString().orEmpty())
        }
        return true
    }

    @UnstableApi
    fun toLoadControl(config: LiveLatencyConfig): DefaultLoadControl {
        val safe = config.withValidBuffers()
        return DefaultLoadControl.Builder().apply {
            setBufferDurationsMs(
                safe.minBufferMs,
                safe.maxBufferMs,
                safe.playbackBufferMs,
                safe.rebufferMs
            )
        }.build()
    }

    fun toLiveConfiguration(config: LiveLatencyConfig, catchupEnabled: Boolean = true): MediaItem.LiveConfiguration {
        return MediaItem.LiveConfiguration.Builder().apply {
            if (catchupEnabled) {
                config.minPlaybackSpeed?.let { setMinPlaybackSpeed(it) }
                config.maxPlaybackSpeed?.let { setMaxPlaybackSpeed(it) }
            } else {
                setMinPlaybackSpeed(1.0f)
                setMaxPlaybackSpeed(1.0f)
            }
            setTargetOffsetMs(config.targetOffsetMs)
        }.build()
    }

    fun shouldForceLiveEdgeSync(config: LiveLatencyConfig, liveOffsetMs: Long?): Boolean {
        return liveOffsetMs != null && liveOffsetMs > config.targetOffsetMs + LIVE_EDGE_SYNC_TOLERANCE_MS
    }

    fun sameLoadControlConfig(first: LiveLatencyConfig, second: LiveLatencyConfig): Boolean {
        return first.minBufferMs == second.minBufferMs &&
            first.maxBufferMs == second.maxBufferMs &&
            first.playbackBufferMs == second.playbackBufferMs &&
            first.rebufferMs == second.rebufferMs
    }

    fun describe(config: LiveLatencyConfig): String {
        return "min=${config.minBufferMs} max=${config.maxBufferMs} playback=${config.playbackBufferMs} " +
            "rebuffer=${config.rebufferMs} target=${config.targetOffsetMs} " +
            "minSpeed=${config.minPlaybackSpeed ?: "off"} maxSpeed=${config.maxPlaybackSpeed ?: "off"}"
    }

    /**
     * Calculates the proportional playback speed for IVS live latency catch-up.
     * Returns null if catch-up should NOT engage (forward buffer too small,
     * in cooldown grace period, or within target margin).
     */
    fun calculateIvsCatchupSpeed(
        latencyMs: Long,
        targetOffsetMs: Long,
        forwardBufferMs: Long,
        isInGracePeriod: Boolean,
        maxSpeedLimit: Float = 1.08f,
        isCurrentlyCatchingUp: Boolean = false,
        minSpeedLimit: Float? = null
    ): Float? {
        if (isInGracePeriod) {
            return null
        }
        // Ahead of the edge: ease off to the configured floor so the live edge
        // rebuilds. Defaults resolve to 1.00 (off) unless the user sets < 1.0.
        minSpeedLimit?.takeIf { it < 1.0f }?.let { floor ->
            if (latencyMs <= targetOffsetMs - CATCHUP_DRIFT_THRESHOLD_MS) {
                return (floor.coerceIn(0.5f, 1.0f) * 100f).roundToInt() / 100f
            }
        }
        if (forwardBufferMs < MIN_SAFE_FORWARD_BUFFER_MS) {
            return null
        }
        val targetMargin = targetOffsetMs + CATCHUP_TARGET_MARGIN_MS
        val driftThreshold = targetOffsetMs + CATCHUP_DRIFT_THRESHOLD_MS

        if (isCurrentlyCatchingUp && latencyMs <= targetMargin) {
            return null
        }
        if (!isCurrentlyCatchingUp && latencyMs <= driftThreshold) {
            return null
        }

        val drift = (latencyMs - targetOffsetMs).coerceAtLeast(0L)
        // Dynamic scaling: ramps from 1.02x up to configured ceiling based on drift.
        val speedBump = (drift.toFloat() / 1500f * 0.06f)
        val calculated = (1.02f + speedBump).coerceIn(1.02f, maxSpeedLimit.coerceIn(1.02f, 1.30f))
        return (calculated * 100f).roundToInt() / 100f
    }

    /** Profile-aware ceiling: stale prefs overrides can't push catch-up past it. */
    fun maxIvsCatchupSpeed(profile: String?, configuredMax: Float?): Float {
        val ceiling = if (profile == PROFILE_LOWEST) {
            MAX_IVS_CATCHUP_SPEED_LOWEST_PROFILE
        } else {
            MAX_IVS_CATCHUP_SPEED_DEFAULT
        }
        val saneMax = configuredMax?.takeIf { !it.isNaN() }
        return (saneMax ?: MAX_IVS_CATCHUP_SPEED_DEFAULT).coerceIn(1.02f, ceiling)
    }

    private fun migrateLegacyOverrides(prefs: SharedPreferences) {
        if (prefs.getBoolean(MIGRATION_KEY, false)) {
            return
        }
        val edit = prefs.edit()
        removeIfLegacyDefault(prefs, edit, AppConstants.PLAYER_BUFFER_MIN, "15000")
        removeIfLegacyDefault(prefs, edit, AppConstants.PLAYER_BUFFER_MAX, "50000")
        removeIfLegacyDefault(prefs, edit, AppConstants.PLAYER_BUFFER_PLAYBACK, "2000")
        removeIfLegacyDefault(prefs, edit, AppConstants.PLAYER_BUFFER_REBUFFER, "2000")
        removeIfLegacyDefault(prefs, edit, AppConstants.PLAYER_LIVE_TARGET_OFFSET, "2000")
        removeIfLegacyDefault(prefs, edit, AppConstants.PLAYER_LIVE_TARGET_OFFSET, "1600")
        removeIfLegacyDefault(prefs, edit, AppConstants.PLAYER_LIVE_TARGET_OFFSET, "1000")
        removeIfLegacyDefault(prefs, edit, AppConstants.PLAYER_LIVE_MAX_SPEED, "1.08")
        removeIfLegacyDefault(prefs, edit, AppConstants.PLAYER_LIVE_MAX_SPEED, "1.12")
        edit.putBoolean(MIGRATION_KEY, true)
        edit.apply()
    }

    private fun defaultsForProfile(profile: String?): LiveLatencyDefaults {
        return when (profile) {
            PROFILE_LOWEST -> LiveLatencyDefaults(
                minBufferMs = 2_500,
                maxBufferMs = 8_000,
                playbackBufferMs = 500,
                rebufferMs = 1_000,
                targetOffsetMs = 1_750,
                minPlaybackSpeed = 1.00f,
                maxPlaybackSpeed = 1.20f
            )
            PROFILE_STABLE -> LiveLatencyDefaults(
                minBufferMs = 15_000,
                maxBufferMs = 50_000,
                playbackBufferMs = 2_000,
                rebufferMs = 2_000,
                targetOffsetMs = 3_500,
                minPlaybackSpeed = 1.00f,
                maxPlaybackSpeed = 1.08f
            )
            else -> LiveLatencyDefaults(
                minBufferMs = 4_000,
                maxBufferMs = 15_000,
                playbackBufferMs = 800,
                rebufferMs = 1_500,
                targetOffsetMs = 2_200,
                minPlaybackSpeed = 1.00f,
                maxPlaybackSpeed = 1.15f
            )
        }
    }

    private fun removeIfLegacyDefault(
        prefs: SharedPreferences,
        edit: SharedPreferences.Editor,
        key: String,
        legacyValue: String
    ) {
        if (prefs.getString(key, null)?.trim() == legacyValue) {
            edit.remove(key)
        }
    }

    private fun readIntOverride(prefs: SharedPreferences, key: String, default: Int): Int {
        val value = prefs.getString(key, null)?.trim()
        return if (value.isNullOrEmpty()) default else value.toIntOrNull() ?: default
    }

    private fun readLongOverride(prefs: SharedPreferences, key: String, default: Long): Long {
        val value = prefs.getString(key, null)?.trim()
        return if (value.isNullOrEmpty()) default else value.toLongOrNull() ?: default
    }

    private fun readFloatOverride(prefs: SharedPreferences, key: String, default: Float?): Float? {
        if (!prefs.contains(key)) {
            return default
        }
        val value = prefs.getString(key, null)?.trim()
        if (value.isNullOrEmpty()) {
            return null
        }
        return value.toFloatOrNull()
            ?.takeIf { it.isFinite() && it in MIN_PLAYBACK_SPEED..MAX_PLAYBACK_SPEED }
            ?: default
    }

    private fun normalizeSpeeds(minSpeed: Float?, maxSpeed: Float?): Pair<Float?, Float?> {
        return when {
            minSpeed != null && maxSpeed != null && minSpeed > maxSpeed -> maxSpeed to minSpeed
            else -> minSpeed to maxSpeed
        }
    }

    private fun debugLog(prefs: SharedPreferences, message: String) {
        if (!BuildConfig.DEBUG || !prefs.getBoolean(AppConstants.DEBUG_PLAYER_BUFFER_LOGS, false)) {
            return
        }
        try {
            Log.d(TAG, message)
        } catch (_: RuntimeException) {
            // Android Log is not mocked in plain JVM unit tests.
        }
    }
}
