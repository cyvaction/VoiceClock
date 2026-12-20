package com.cyvaction.voiceclock

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import java.time.Instant
import java.time.format.DateTimeFormatter

internal data class BatterySnapshot(
    val level: Int,
    val scale: Int,
    val plugged: Int,
    val status: Int,
    val capacity: Int,
    val propertyStatus: Int,
) {
    private val broadcastValid get() = scale > 0 && level in 0..scale
    private val directValid get() = capacity in 0..100
    val powered get() = plugged > 0 || status.isCharging() || propertyStatus.isCharging()

    // A missing reading must not create a reminder or erase an existing round.
    fun isEligible(threshold: Int): Boolean? = when {
        powered -> false
        plugged != 0 || (!status.isDischarging() && !propertyStatus.isDischarging()) -> null
        directValid -> ClockLogic.isBelowThreshold(capacity, 100, threshold)
        broadcastValid -> ClockLogic.isBelowThreshold(level, scale, threshold)
        else -> null
    }

    fun description(): String {
        val broadcast = if (broadcastValid) level.toLong() * 100 / scale else null
        return when {
            !directValid -> broadcast?.let { "广播 $it%" } ?: "电量未知"
            broadcast == null -> "系统 $capacity%"
            broadcast != capacity.toLong() -> "系统 $capacity% / 广播 $broadcast%"
            else -> "$capacity%"
        }
    }

    private fun Int.isCharging() = this == BatteryManager.BATTERY_STATUS_CHARGING ||
        this == BatteryManager.BATTERY_STATUS_FULL

    private fun Int.isDischarging() = this == BatteryManager.BATTERY_STATUS_DISCHARGING ||
        this == BatteryManager.BATTERY_STATUS_NOT_CHARGING

    companion object {
        fun read(context: Context): BatterySnapshot {
            val battery = context.getSystemService(BatteryManager::class.java)
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            fun property(id: Int) = try {
                battery.getIntProperty(id)
            } catch (_: RuntimeException) {
                Int.MIN_VALUE
            }
            return BatterySnapshot(
                intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1,
                intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1,
                intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1) ?: -1,
                intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1,
                property(BatteryManager.BATTERY_PROPERTY_CAPACITY),
                property(BatteryManager.BATTERY_PROPERTY_STATUS),
            )
        }
    }
}

private val checkTime = DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ClockLogic.beijingZone)

internal fun AppSettings.checkLog(at: Long, source: String, reading: String, result: String): String {
    val current = "${checkTime.format(Instant.ofEpochMilli(at))} · $source · $reading / 阈值 $threshold% · $result"
    val records = batteryCheckLog.lines().filter { it.isNotEmpty() }.toMutableList()
    val gapMinutes = (at - lastCheckedAtMillis) / 60_000L
    if (lastCheckedAtMillis > 0 && gapMinutes >= 15) {
        records.add(0, "两次检查记录间隔 $gapMinutes 分钟")
    } else if (records.firstOrNull()?.endsWith(" · $result") == true) {
        records.removeAt(0)
    }
    records.add(0, current)
    return records.take(12).joinToString("\n")
}
