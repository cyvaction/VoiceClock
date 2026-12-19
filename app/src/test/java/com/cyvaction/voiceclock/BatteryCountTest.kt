package com.cyvaction.voiceclock

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import org.junit.Assert.*
import org.junit.Test

class BatteryCountTest {
    private fun round() = mutablePreferencesOf(
        booleanPreferencesKey("battery_enabled") to true,
        booleanPreferencesKey("battery_round_active") to true,
        longPreferencesKey("battery_revision") to 3L,
        longPreferencesKey("battery_round_id") to 8L,
        intPreferencesKey("spoken_count") to 1,
    )

    @Test fun successCommitsExactlyOnceAndUpdatesActualSuccessTime() {
        val values = round()
        assertTrue(SettingsStore.commitBatterySuccess(values, 3, 1, 8, 1000, 500))
        assertEquals(2, values[intPreferencesKey("spoken_count")])
        assertEquals(1000L, values[longPreferencesKey("last_spoken_at")])
        assertEquals(500L, values[longPreferencesKey("last_sleep_window_start")])
        assertFalse(SettingsStore.commitBatterySuccess(values, 3, 1, 8, 2000, 1500))
        assertEquals(1000L, values[longPreferencesKey("last_spoken_at")])
    }

    @Test fun completedOldAudioCannotCommitAfterRoundResetOrSettingsChange() {
        for ((revision, count, id) in listOf(Triple(2L, 1, 8L), Triple(3L, 0, 8L), Triple(3L, 1, 7L))) {
            val values = round()
            assertFalse(SettingsStore.commitBatterySuccess(values, revision, count, id, 1000, null))
            assertEquals(1, values[intPreferencesKey("spoken_count")])
            assertNull(values[longPreferencesKey("last_spoken_at")])
        }
    }

    @Test fun disabledOrRecoveredRoundCannotAcceptSuccess() {
        for (key in listOf("battery_enabled", "battery_round_active")) {
            val values = round()
            values[booleanPreferencesKey(key)] = false
            assertFalse(SettingsStore.commitBatterySuccess(values, 3, 1, 8, 1000, null))
            assertEquals(1, values[intPreferencesKey("spoken_count")])
        }
    }

    @Test fun unchangedChecksAreThrottledButRoundTransitionsPersistImmediately() {
        val saved = AppSettings(lastCheckedAtMillis = 100_000L)
        val idle = BatteryDecision(false, false, 0, 0, null)
        assertFalse(saved.shouldSaveCheck(idle, 160_000L, visible = false))
        assertTrue(saved.shouldSaveCheck(idle, 160_000L, visible = true))
        assertTrue(saved.shouldSaveCheck(idle, 400_000L, visible = false))
        assertTrue(saved.shouldSaveCheck(idle, 99_999L, visible = false))
        assertTrue(saved.shouldSaveCheck(idle.copy(active = true), 100_001L, visible = false))
        assertTrue(saved.copy(batteryRoundActive = true, spokenCount = 1)
            .shouldSaveCheck(idle, 100_001L, visible = false))
    }
}
