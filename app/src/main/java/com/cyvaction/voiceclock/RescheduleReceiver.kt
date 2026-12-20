package com.cyvaction.voiceclock

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class RescheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in ACTIONS) return
        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                if (intent.action == BATTERY_RECHECK) {
                    BatteryReminder.check(context.applicationContext, "non-wakeup")
                } else {
                    context.voiceClock.syncBackground(allowServiceStart = intent.action in BOOT_ACTIONS)
                }
            } catch (error: Exception) {
                Log.w("RescheduleReceiver", "Recovery failed for ${intent.action}", error)
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val BATTERY_RECHECK = "com.cyvaction.voiceclock.BATTERY_RECHECK"

        fun syncBatteryRecheck(context: Context, enabled: Boolean) {
            val manager = context.getSystemService(AlarmManager::class.java)
            val intent = Intent(context, RescheduleReceiver::class.java).setAction(BATTERY_RECHECK)
            try {
                val flags = PendingIntent.FLAG_IMMUTABLE or (if (enabled) 0 else PendingIntent.FLAG_NO_CREATE)
                val operation = PendingIntent.getBroadcast(context, 0, intent, flags) ?: return
                if (enabled) {
                    // Deliver opportunistically when awake. Never consume an idle wakeup for battery checks.
                    val interval = AlarmManager.INTERVAL_FIFTEEN_MINUTES
                    manager.setInexactRepeating(AlarmManager.ELAPSED_REALTIME,
                        SystemClock.elapsedRealtime() + interval, interval, operation)
                } else {
                    manager.cancel(operation)
                }
            } catch (error: RuntimeException) {
                Log.w("RescheduleReceiver", "Unable to update battery recheck", error)
            }
        }

        const val OEM_QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON"
        const val HUAWEI_QUICKBOOT_POWERON = "com.huawei.intent.action.QUICKBOOT_POWERON"
        const val OPPO_QUICKBOOT_POWERON = "com.android.server.action.QUICKBOOT_POWERON"

        private val ACTIONS = setOf(
            BATTERY_RECHECK,
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED",
            OEM_QUICKBOOT_POWERON,
            HUAWEI_QUICKBOOT_POWERON,
            OPPO_QUICKBOOT_POWERON,
        )

        private val BOOT_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            OEM_QUICKBOOT_POWERON,
            HUAWEI_QUICKBOOT_POWERON,
            OPPO_QUICKBOOT_POWERON,
        )
    }
}
