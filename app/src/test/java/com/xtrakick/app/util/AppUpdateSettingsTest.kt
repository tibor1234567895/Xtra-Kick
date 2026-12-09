package com.xtrakick.app.util

import android.app.Application
import android.view.ContextThemeWrapper
import androidx.preference.ListPreference
import androidx.preference.PreferenceManager
import com.xtrakick.app.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class AppUpdateSettingsTest {
    private val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.BaseDarkTheme)

    @Before
    @After
    fun clearPreferences() {
        context.prefs().edit().clear().commit()
    }

    @Test
    fun openingUpdateSettingsPersistsEveryStartupDefault() {
        val manager = PreferenceManager(context)
        val screen = manager.inflateFromResource(context, R.xml.update_preferences, null)
        assertEquals("0", screen.findPreference<ListPreference>(AppConstants.UPDATE_CHECK_FREQUENCY)?.value)
        assertEquals("0", context.prefs().getString(AppConstants.UPDATE_CHECK_FREQUENCY, null))
    }

    @Test
    fun openingUpdateSettingsPreservesAnExplicitFrequency() {
        context.prefs().edit().putString(AppConstants.UPDATE_CHECK_FREQUENCY, "7").commit()
        val manager = PreferenceManager(context)
        val screen = manager.inflateFromResource(context, R.xml.update_preferences, null)
        assertEquals("7", screen.findPreference<ListPreference>(AppConstants.UPDATE_CHECK_FREQUENCY)?.value)
    }

    @Test
    fun migrateUpdateCheckFrequencyMigratesLegacyDefaultsOnceAndPreservesCustomChoices() {
        assertEquals("0", migrateUpdateCheckFrequencyIfNeeded(context.prefs()))
        assertTrue(context.prefs().getBoolean(AppConstants.UPDATE_CHECK_FREQUENCY_MIGRATED, false))
        assertEquals("0", context.prefs().getString(AppConstants.UPDATE_CHECK_FREQUENCY, null))

        for (legacy in listOf("1", "7")) {
            context.prefs().edit().clear().putString(AppConstants.UPDATE_CHECK_FREQUENCY, legacy).commit()
            assertEquals("0", migrateUpdateCheckFrequencyIfNeeded(context.prefs()))
            assertTrue(context.prefs().getBoolean(AppConstants.UPDATE_CHECK_FREQUENCY_MIGRATED, false))
            assertEquals("0", context.prefs().getString(AppConstants.UPDATE_CHECK_FREQUENCY, null))
        }

        for (preserved in listOf("0", "30")) {
            context.prefs().edit().clear().putString(AppConstants.UPDATE_CHECK_FREQUENCY, preserved).commit()
            assertEquals(preserved, migrateUpdateCheckFrequencyIfNeeded(context.prefs()))
            assertTrue(context.prefs().getBoolean(AppConstants.UPDATE_CHECK_FREQUENCY_MIGRATED, false))
            assertEquals(preserved, context.prefs().getString(AppConstants.UPDATE_CHECK_FREQUENCY, null))
        }

        context.prefs().edit()
            .putBoolean(AppConstants.UPDATE_CHECK_FREQUENCY_MIGRATED, true)
            .putString(AppConstants.UPDATE_CHECK_FREQUENCY, "7")
            .commit()
        assertEquals("7", migrateUpdateCheckFrequencyIfNeeded(context.prefs()))
        assertEquals("7", context.prefs().getString(AppConstants.UPDATE_CHECK_FREQUENCY, null))

        for (invalid in listOf("", "abc")) {
            context.prefs().edit().clear().putString(AppConstants.UPDATE_CHECK_FREQUENCY, invalid).commit()
            assertEquals("0", migrateUpdateCheckFrequencyIfNeeded(context.prefs()))
            assertEquals("0", context.prefs().getString(AppConstants.UPDATE_CHECK_FREQUENCY, null))

            context.prefs().edit()
                .putBoolean(AppConstants.UPDATE_CHECK_FREQUENCY_MIGRATED, true)
                .putString(AppConstants.UPDATE_CHECK_FREQUENCY, invalid)
                .commit()
            assertEquals("0", migrateUpdateCheckFrequencyIfNeeded(context.prefs()))
            assertEquals("0", context.prefs().getString(AppConstants.UPDATE_CHECK_FREQUENCY, null))
        }
    }

    @Test
    fun updateSettingsInflationAfterMigrationMatchesLegacyAndExplicitChoices() {
        val manager = PreferenceManager(context)

        // Legacy unmigrated "7" migrates to "0" before inflating settings UI.
        context.prefs().edit().putString(AppConstants.UPDATE_CHECK_FREQUENCY, "7").commit()
        migrateUpdateCheckFrequencyIfNeeded(context.prefs())
        val migratedScreen = manager.inflateFromResource(context, R.xml.update_preferences, null)
        assertEquals("0", migratedScreen.findPreference<ListPreference>(AppConstants.UPDATE_CHECK_FREQUENCY)?.value)

        // Post-migration explicit "7" (and backup/restore round-trip preserving migrated flag) stays "7".
        context.prefs().edit()
            .putBoolean(AppConstants.UPDATE_CHECK_FREQUENCY_MIGRATED, true)
            .putString(AppConstants.UPDATE_CHECK_FREQUENCY, "7")
            .commit()
        val snapshot = context.prefs().all.toMap()
        context.prefs().edit().clear().commit()
        context.prefs().edit().apply {
            for ((k, v) in snapshot) {
                when (v) {
                    is Boolean -> putBoolean(k, v)
                    is String -> putString(k, v)
                }
            }
        }.commit()
        migrateUpdateCheckFrequencyIfNeeded(context.prefs())
        val restoredScreen = manager.inflateFromResource(context, R.xml.update_preferences, null)
        assertEquals("7", restoredScreen.findPreference<ListPreference>(AppConstants.UPDATE_CHECK_FREQUENCY)?.value)
    }
}
