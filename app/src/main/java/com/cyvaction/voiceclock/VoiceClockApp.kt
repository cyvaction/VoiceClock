package com.cyvaction.voiceclock

import android.app.Application
import android.content.Context
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class VoiceClockApp : Application() {
    internal val scheduler by lazy { AnnouncementScheduler.create(this) }
    private val syncMutex = Mutex()

    internal suspend fun syncBackground(allowServiceStart: Boolean): AppSettings = syncMutex.withLock {
        val settings = scheduler.reschedule()
        RescheduleReceiver.syncBatteryRecheck(this, settings.batteryEnabled)
        BatteryWorker.sync(this, settings.needsBackground)
        if (!settings.needsBackground) ResidentService.stop(this)
        else if (allowServiceStart) ResidentService.start(this)
        settings
    }
}

internal val Context.voiceClock: VoiceClockApp get() = applicationContext as VoiceClockApp
internal val AppSettings.needsBackground: Boolean get() = announcementsEnabled || batteryEnabled
