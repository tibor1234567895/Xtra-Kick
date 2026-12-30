package com.xtrakick.app.ui.player

import android.content.SharedPreferences
import com.xtrakick.app.util.AppConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveLatencySettingsTest {

    @Test
    fun applyPresetWritesConcreteBalancedValues() {
        val prefs = FakeSharedPreferences()

        LiveLatencySettings.applyPreset(prefs, LiveLatencySettings.PROFILE_BALANCED)

        assertEquals(LiveLatencySettings.PROFILE_BALANCED, prefs.getString(AppConstants.PLAYER_LATENCY_PROFILE, null))
        assertEquals("4000", prefs.getString(AppConstants.PLAYER_BUFFER_MIN, null))
        assertEquals("15000", prefs.getString(AppConstants.PLAYER_BUFFER_MAX, null))
        assertEquals("800", prefs.getString(AppConstants.PLAYER_BUFFER_PLAYBACK, null))
        assertEquals("1500", prefs.getString(AppConstants.PLAYER_BUFFER_REBUFFER, null))
        assertEquals("2200", prefs.getString(AppConstants.PLAYER_LIVE_TARGET_OFFSET, null))
        assertEquals("1.0", prefs.getString(AppConstants.PLAYER_LIVE_MIN_SPEED, null))
        assertEquals("1.15", prefs.getString(AppConstants.PLAYER_LIVE_MAX_SPEED, null))
    }

    @Test
    fun materializeProfileValuesOnlyFillsMissingKeys() {
        val prefs = FakeSharedPreferences(
            mutableMapOf(
                AppConstants.PLAYER_LATENCY_PROFILE to LiveLatencySettings.PROFILE_LOWEST,
                AppConstants.PLAYER_BUFFER_MIN to "7777",
                AppConstants.PLAYER_BUFFER_MAX to ""
            )
        )

        val changed = LiveLatencySettings.materializeProfileValues(prefs)

        assertTrue(changed)
        assertEquals("7777", prefs.getString(AppConstants.PLAYER_BUFFER_MIN, null))
        assertEquals("8000", prefs.getString(AppConstants.PLAYER_BUFFER_MAX, null))
        assertEquals("500", prefs.getString(AppConstants.PLAYER_BUFFER_PLAYBACK, null))
        assertEquals("1000", prefs.getString(AppConstants.PLAYER_BUFFER_REBUFFER, null))
        assertEquals("1750", prefs.getString(AppConstants.PLAYER_LIVE_TARGET_OFFSET, null))
        assertEquals("1.0", prefs.getString(AppConstants.PLAYER_LIVE_MIN_SPEED, null))
        assertEquals("1.2", prefs.getString(AppConstants.PLAYER_LIVE_MAX_SPEED, null))
    }

    @Test
    fun resolveNormalizesSpeedOverrides() {
        val prefs = FakeSharedPreferences(
            mutableMapOf(
                AppConstants.PLAYER_LATENCY_PROFILE to LiveLatencySettings.PROFILE_BALANCED,
                AppConstants.PLAYER_LIVE_MIN_SPEED to "1.3",
                AppConstants.PLAYER_LIVE_MAX_SPEED to "1.1"
            )
        )

        val config = LiveLatencySettings.resolve(prefs)

        assertEquals(1.1f, config.minPlaybackSpeed)
        assertEquals(1.3f, config.maxPlaybackSpeed)
    }

    @Test
    fun resolveSanitizesInvalidStoredSpeedsAndClampsBuffers() {
        val defaults = LiveLatencySettings.preset(LiveLatencySettings.PROFILE_BALANCED)
        val prefs = FakeSharedPreferences(
            mutableMapOf(
                AppConstants.PLAYER_LATENCY_PROFILE to LiveLatencySettings.PROFILE_BALANCED,
                AppConstants.PLAYER_LIVE_MIN_SPEED to "0",
                AppConstants.PLAYER_LIVE_MAX_SPEED to "NaN",
                AppConstants.PLAYER_BUFFER_MIN to "9999999",
                AppConstants.PLAYER_BUFFER_MAX to "9999999",
                AppConstants.PLAYER_LIVE_TARGET_OFFSET to "9999999"
            )
        )

        val config = LiveLatencySettings.resolve(prefs)

        assertEquals(defaults.minPlaybackSpeed, config.minPlaybackSpeed)
        assertEquals(defaults.maxPlaybackSpeed, config.maxPlaybackSpeed)
        assertEquals(600_000, config.minBufferMs)
        assertEquals(600_000, config.maxBufferMs)
        assertEquals(600_000L, config.targetOffsetMs)
    }

    @Test
    fun shouldForceLiveEdgeSyncOnlyWhenOffsetIsMateriallyHigh() {
        val config = LiveLatencySettings.preset(LiveLatencySettings.PROFILE_LOWEST)

        assertFalse(LiveLatencySettings.shouldForceLiveEdgeSync(config, null))
        assertFalse(LiveLatencySettings.shouldForceLiveEdgeSync(config, config.targetOffsetMs + 4_000L))
        assertTrue(LiveLatencySettings.shouldForceLiveEdgeSync(config, config.targetOffsetMs + 4_001L))
    }

    @Test
    fun stablePresetUsesConcretePlaybackSpeedBounds() {
        val config = LiveLatencySettings.preset(LiveLatencySettings.PROFILE_STABLE)

        assertEquals(1.0f, config.minPlaybackSpeed)
        assertEquals(1.08f, config.maxPlaybackSpeed)
    }

    @Test
    fun maxIvsCatchupSpeedCapsNonLowestProfiles() {
        assertEquals(
            1.15f,
            LiveLatencySettings.maxIvsCatchupSpeed(LiveLatencySettings.PROFILE_BALANCED, 1.25f),
            0.001f
        )
        assertEquals(
            1.15f,
            LiveLatencySettings.maxIvsCatchupSpeed(LiveLatencySettings.PROFILE_STABLE, null),
            0.001f
        )
        assertEquals(
            1.15f,
            LiveLatencySettings.maxIvsCatchupSpeed(null, 1.30f),
            0.001f
        )
        assertEquals(
            1.25f,
            LiveLatencySettings.maxIvsCatchupSpeed(LiveLatencySettings.PROFILE_LOWEST, 1.28f),
            0.001f
        )
    }

    @Test
    fun maxIvsCatchupSpeedIgnoresNaN() {
        assertEquals(
            1.15f,
            LiveLatencySettings.maxIvsCatchupSpeed(LiveLatencySettings.PROFILE_BALANCED, Float.NaN),
            0.001f
        )
    }

    @Test
    fun toLiveConfigurationWithCatchupEnabledSetsConfiguredSpeeds() {
        val config = LiveLatencySettings.preset(LiveLatencySettings.PROFILE_LOWEST)
        val liveConfig = LiveLatencySettings.toLiveConfiguration(config, catchupEnabled = true)

        assertEquals(1.00f, liveConfig.minPlaybackSpeed, 0.001f)
        assertEquals(1.20f, liveConfig.maxPlaybackSpeed, 0.001f)
        assertEquals(1750L, liveConfig.targetOffsetMs)
    }

    @Test
    fun toLiveConfigurationWithCatchupDisabledLocksPlaybackSpeedToOne() {
        val config = LiveLatencySettings.preset(LiveLatencySettings.PROFILE_LOWEST)
        val liveConfig = LiveLatencySettings.toLiveConfiguration(config, catchupEnabled = false)

        assertEquals(1.0f, liveConfig.minPlaybackSpeed, 0.001f)
        assertEquals(1.0f, liveConfig.maxPlaybackSpeed, 0.001f)
        assertEquals(1750L, liveConfig.targetOffsetMs)
    }

    @Test
    fun resolveAndToLoadControlClampInvalidBufferCombinations() {
        val prefs = FakeSharedPreferences(
            mutableMapOf(
                AppConstants.PLAYER_LATENCY_PROFILE to LiveLatencySettings.PROFILE_BALANCED,
                AppConstants.PLAYER_BUFFER_MIN to "500",
                AppConstants.PLAYER_BUFFER_MAX to "400",
                AppConstants.PLAYER_BUFFER_PLAYBACK to "2100",
                AppConstants.PLAYER_BUFFER_REBUFFER to "3000"
            )
        )
        val config = LiveLatencySettings.resolve(prefs)
        assertEquals(3000, config.minBufferMs)
        assertEquals(3000, config.maxBufferMs)
        LiveLatencySettings.toLoadControl(config)
        LiveLatencySettings.toLoadControl(
            LiveLatencyConfig(100, 50, 1500, 2500, 1000L, 1.0f, 1.1f)
        )
        assertFalse(LiveLatencySettings.isValidPreferenceValue(AppConstants.PLAYER_BUFFER_MIN, "-1"))
        assertFalse(LiveLatencySettings.isValidPreferenceValue(AppConstants.PLAYER_BUFFER_MIN, "600001"))
        assertFalse(LiveLatencySettings.isValidPreferenceValue(AppConstants.PLAYER_LIVE_MAX_SPEED, "0"))
    }
}

private class FakeSharedPreferences(
    private val values: MutableMap<String, Any?> = mutableMapOf()
) : SharedPreferences {

    override fun getAll(): MutableMap<String, *> = values.toMutableMap()

    override fun getString(key: String?, defValue: String?): String? {
        return (values[key] as? String) ?: defValue
    }

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? {
        return ((values[key] as? Set<String>)?.toMutableSet()) ?: defValues
    }

    override fun getInt(key: String?, defValue: Int): Int {
        return values[key] as? Int ?: defValue
    }

    override fun getLong(key: String?, defValue: Long): Long {
        return values[key] as? Long ?: defValue
    }

    override fun getFloat(key: String?, defValue: Float): Float {
        return values[key] as? Float ?: defValue
    }

    override fun getBoolean(key: String?, defValue: Boolean): Boolean {
        return values[key] as? Boolean ?: defValue
    }

    override fun contains(key: String?): Boolean = values.containsKey(key)

    override fun edit(): SharedPreferences.Editor = Editor(values)

    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

    private class Editor(
        private val values: MutableMap<String, Any?>
    ) : SharedPreferences.Editor {
        private val updates = mutableMapOf<String, Any?>()
        private val removals = mutableSetOf<String>()
        private var clearAll = false

        override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
            updates[key.orEmpty()] = value
        }

        override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
            updates[key.orEmpty()] = values?.toSet()
        }

        override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
            updates[key.orEmpty()] = value
        }

        override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
            updates[key.orEmpty()] = value
        }

        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
            updates[key.orEmpty()] = value
        }

        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
            updates[key.orEmpty()] = value
        }

        override fun remove(key: String?): SharedPreferences.Editor = apply {
            removals += key.orEmpty()
        }

        override fun clear(): SharedPreferences.Editor = apply {
            clearAll = true
        }

        override fun commit(): Boolean {
            if (clearAll) {
                values.clear()
            }
            removals.forEach(values::remove)
            updates.forEach { (key, value) -> values[key] = value }
            return true
        }

        override fun apply() {
            commit()
        }
    }
}
