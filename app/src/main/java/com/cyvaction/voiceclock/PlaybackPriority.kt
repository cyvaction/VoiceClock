package com.cyvaction.voiceclock

import kotlinx.coroutines.Job

/** One process-wide arbitration point; this does not represent an Android wakeup quota. */
internal class PlaybackPriority(private val elapsedMillis: () -> Long) {
    private class Pending(val expiresAt: Long, var release: (() -> Unit)?)
    private val announcements = mutableMapOf<Long, Pending>()
    private var battery: Job? = null

    @Synchronized fun beginAnnouncement(id: Long, releaseHandoff: () -> Unit = {}) {
        isAnnouncementPending()
        announcements.put(id, Pending(elapsedMillis() + 30_000L, releaseHandoff))?.release?.invoke()
        battery?.cancel()
    }

    @Synchronized fun takeOver(id: Long) {
        val pending = announcements[id] ?: return
        pending.release?.invoke()
        pending.release = null
    }

    @Synchronized fun endAnnouncement(id: Long) {
        announcements.remove(id)?.release?.invoke()
    }

    @Synchronized fun isAnnouncementPending(): Boolean {
        val now = elapsedMillis()
        announcements.values.removeAll {
            if (it.expiresAt > now) false else {
                it.release?.invoke()
                true
            }
        }
        return announcements.isNotEmpty()
    }

    @Synchronized fun registerBattery(job: Job): Boolean {
        if (isAnnouncementPending() || battery != null) return false
        battery = job
        return true
    }

    @Synchronized fun unregisterBattery(job: Job) {
        if (battery === job) battery = null
    }

    @Synchronized fun cancelBattery() {
        battery?.cancel()
    }
}

internal fun batteryMustYield(settings: AppSettings, nowMillis: Long, announcementPending: Boolean): Boolean =
    announcementPending || (settings.announcementsEnabled && settings.plannedAtMillis > 0 &&
        nowMillis >= settings.plannedAtMillis - 30_000L &&
        nowMillis <= settings.plannedAtMillis + 5 * 60_000L)

internal fun batteryStatusText(settings: AppSettings): String {
    if (!settings.batteryEnabled) return "低电量提醒已关闭"
    val count = settings.spokenCount
    val limit = settings.maxReminders
    val text = if (count > limit) "本轮低电量已提醒 $count 次 / 上限 $limit 次"
        else "本轮低电量已提醒 $count/$limit 次"
    return text + when {
        !settings.batteryRoundActive -> "；等待低电量"
        count >= limit -> "；已达本轮上限"
        else -> ""
    }
}
