package com.cyvaction.voiceclock

import android.os.BatteryManager
import org.junit.Assert.*
import org.junit.Test

class BatteryRecheckTest {
    private val discharging = BatteryManager.BATTERY_STATUS_DISCHARGING
    private val charging = BatteryManager.BATTERY_STATUS_CHARGING
    private val settings = AppSettings(batteryEnabled = true, threshold = 51)

    @Test fun freshCapacityCorrectsStaleBroadcastInBothDirections() {
        val low = BatterySnapshot(72, 100, 0, discharging, 50, discharging)
        assertEquals(true, low.isEligible(51))
        assertEquals(false, low.copy(level = 42, capacity = 51).isEligible(51))
        assertTrue(low.description().contains("72%"))
        assertTrue(low.description().contains("50%"))
    }

    @Test fun invalidPropertyFallsBackToScaledBroadcastAndInvalidReadDoesNotResetRound() {
        val fallback = BatterySnapshot(99, 200, 0, discharging, Int.MIN_VALUE, Int.MIN_VALUE)
        assertEquals(true, fallback.isEligible(50))
        assertEquals(false, fallback.copy(level = 100).isEligible(50))
        assertNull(fallback.copy(scale = 0).isEligible(50))
        assertNull(fallback.copy(level = -1, capacity = 102).isEligible(50))
        assertNull(fallback.copy(plugged = -1).isEligible(50))
        assertEquals(true, fallback.copy(level = -1, capacity = 42).isEligible(50))
    }

    @Test fun chargingOrFullOnEitherSourcePreventsPlayback() {
        val low = BatterySnapshot(42, 100, 0, discharging, 42, discharging)
        assertEquals(false, low.copy(plugged = 2).isEligible(51))
        assertEquals(false, low.copy(status = charging).isEligible(51))
        assertEquals(false, low.copy(propertyStatus = charging).isEligible(51))
        assertEquals(false, low.copy(propertyStatus = BatteryManager.BATTERY_STATUS_FULL).isEligible(51))
        assertNull(low.copy(status = -1, propertyStatus = Int.MIN_VALUE).isEligible(51))
    }

    @Test fun missedCheckAndLastUnpluggedObservationSurviveRepeatedChargingChecks() {
        val at = 1_790_000_000_000L
        val before = settings.checkLog(at, "亮屏", "50%", "等待报时结束")
        val later = at + 2 * 60 * 60 * 1000L
        val plugged = settings.copy(lastCheckedAtMillis = at, batteryCheckLog = before)
            .checkLog(later, "电池事件", "42%", "外部供电")
        val again = settings.copy(lastCheckedAtMillis = later, batteryCheckLog = plugged)
            .checkLog(later + 300_000, "定时", "45%", "外部供电")
        assertTrue(again.contains("120 分钟"))
        assertTrue(again.contains("等待报时结束"))
        assertTrue(again.contains("45%"))
        assertEquals(1, again.lines().count { it.contains("外部供电") })
    }

    @Test fun historyIsBoundedAndClockRollbackDoesNotInventMissedTime() {
        var state = settings
        repeat(40) { n ->
            val at = 1_790_000_000_000L - n * 60_000L
            state = state.copy(lastCheckedAtMillis = at,
                batteryCheckLog = state.checkLog(at, "复查", "48%", "状态 $n"))
        }
        assertEquals(12, state.batteryCheckLog.lines().size)
        assertTrue(state.batteryCheckLog.lines().first().endsWith("状态 39"))
        assertFalse(state.batteryCheckLog.contains("分钟"))
    }
}
