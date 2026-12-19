package com.cyvaction.voiceclock

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant

/** One instance per application. Reconciliation and delivery advance the same persistent plan. */
internal class AnnouncementScheduler(
    private val read: suspend () -> AppSettings,
    private val save: suspend (Long) -> Unit,
    private val register: (Long) -> Boolean,
    private val priority: PlaybackPriority,
    private val now: () -> Instant = Instant::now,
) {
    private val mutex = Mutex()

    suspend fun reschedule(): AppSettings = mutex.withLock {
        val settings = read()
        val time = now()
        val due = settings.plannedAtMillis.takeIf { it > 0 && settings.isDue(Instant.ofEpochMilli(it), time) }
        replace(settings, time, due)
    }

    suspend fun claim(plannedAt: Long, releaseHandoff: () -> Unit = {}): Boolean = mutex.withLock {
        val settings = read()
        if (plannedAt <= 0L || settings.plannedAtMillis != plannedAt) return false
        val time = now()
        val valid = settings.isDue(Instant.ofEpochMilli(plannedAt), time)
        if (valid) priority.beginAnnouncement(plannedAt, releaseHandoff)
        try {
            replace(settings, time, null)
            valid
        } catch (error: Exception) {
            if (valid) priority.endAnnouncement(plannedAt)
            throw error
        }
    }

    private suspend fun replace(settings: AppSettings, time: Instant, due: Long?): AppSettings {
        val summer = ClockLogic.parseStart(settings.summerStart)
        val winter = ClockLogic.parseStart(settings.winterStart)
        val next = due ?: if (settings.announcementsEnabled && summer != null && winter != null) {
            ClockLogic.nextAnnouncement(time, summer, winter, settings.summerMask, settings.winterMask)?.toEpochMilli()
        } else null

        // A PendingIntent token alone does not prove that AlarmManager still has its alarm.
        return withContext(NonCancellable) {
            val scheduled = register(next ?: 0L)
            val plan = if (scheduled) next ?: 0L else due ?: 0L
            if (plan != settings.plannedAtMillis) save(plan)
            settings.copy(plannedAtMillis = plan)
        }
    }

    companion object {
        const val EXTRA_PLANNED_AT = "planned_at"

        fun canSchedule(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

        fun create(context: Context) = AnnouncementScheduler(
            read = { SettingsStore.get(context) },
            save = { SettingsStore.setPlannedAt(context, it) },
            register = { registerAlarm(context, it) },
            priority = VoicePlayer.priority,
        )

        private fun registerAlarm(context: Context, at: Long): Boolean = try {
            val manager = context.getSystemService(AlarmManager::class.java)
            val intent = Intent(context, AnnouncementReceiver::class.java)
            if (at == 0L) {
                PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
                    ?.let { manager.cancel(it) }
            } else {
                val operation = PendingIntent.getBroadcast(
                    context, 0, intent.putExtra(EXTRA_PLANNED_AT, at),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                if (canSchedule(context)) {
                    manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, operation)
                } else {
                    manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, operation)
                }
            }
            true
        } catch (error: RuntimeException) {
            Log.w("AnnouncementScheduler", "Unable to update alarm at $at", error)
            false
        }
    }
}

internal fun AppSettings.isDue(planned: Instant, time: Instant): Boolean {
    if (!announcementsEnabled || !ClockLogic.shouldPlay(planned, time)) return false
    val summer = ClockLogic.parseStart(summerStart) ?: return false
    val winter = ClockLogic.parseStart(winterStart) ?: return false
    return ClockLogic.isAnnouncementEnabled(planned, summer, winter, summerMask, winterMask)
}
