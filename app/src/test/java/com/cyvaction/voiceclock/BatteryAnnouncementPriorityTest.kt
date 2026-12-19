package com.cyvaction.voiceclock

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class BatteryAnnouncementPriorityTest {
    @Test fun protectionIncludesTheBoundaryAndOverdueValidAnnouncement() {
        val settings = AppSettings(announcementsEnabled = true, plannedAtMillis = 1_000_000L)
        assertFalse(batteryMustYield(settings, 969_999, false))
        assertTrue(batteryMustYield(settings, 970_000, false))
        assertTrue(batteryMustYield(settings, 1_300_000, false))
        assertFalse(batteryMustYield(settings, 1_300_001, false))
        assertFalse(batteryMustYield(settings.copy(announcementsEnabled = false), 1_000_000, false))
        assertFalse(batteryMustYield(settings.copy(plannedAtMillis = 0), 1_000_000, false))
    }

    @Test fun pendingAnnouncementProtectsPlaybackAfterNextPlanWasAlreadyWritten() {
        val settings = AppSettings(announcementsEnabled = true, plannedAtMillis = 3_000_000L)
        assertTrue(batteryMustYield(settings, 1_000_000, true))
    }

    @Test fun arrivingAnnouncementCancelsBatteryAndReleasesSharedAudioLockWithoutCounting() = runBlocking {
        val priority = PlaybackPriority { 0L }
        val audioLock = Mutex()
        val started = CompletableDeferred<Unit>()
        var count = 0
        var released = false
        val battery = launch(start = CoroutineStart.LAZY) {
            try {
                audioLock.withLock {
                    started.complete(Unit)
                    awaitCancellation() // Represents audio that has not completed.
                }
                count++
            } finally { released = true }
        }
        assertTrue(priority.registerBattery(battery))
        battery.start()
        started.await()
        priority.beginAnnouncement(123)
        withTimeout(1_000) {
            audioLock.withLock { assertTrue(released) }
            battery.join()
        }
        priority.unregisterBattery(battery)
        assertTrue(battery.isCancelled)
        assertEquals(0, count)
        val next = Job()
        assertFalse(priority.registerBattery(next))
        priority.endAnnouncement(123)
        assertTrue(priority.registerBattery(next))
        priority.unregisterBattery(next)
        next.cancel()
    }

    @Test fun cancellationOnlyTargetsBatteryAndFailedHandoffExpires() {
        var elapsed = 0L
        val priority = PlaybackPriority { elapsed }
        val battery = Job()
        val unrelatedPlayback = Job()
        assertTrue(priority.registerBattery(battery))
        priority.beginAnnouncement(1)
        assertTrue(battery.isCancelled)
        assertTrue(unrelatedPlayback.isActive)
        priority.unregisterBattery(battery)
        elapsed = 30_000
        assertFalse(priority.isAnnouncementPending())
        unrelatedPlayback.cancel()
    }

    @Test fun onlyOneBatteryPlaybackCanBeRegisteredAndOldCleanupCannotClearNewOne() {
        val priority = PlaybackPriority { 0L }
        val first = Job()
        val second = Job()
        assertTrue(priority.registerBattery(first))
        assertFalse(priority.registerBattery(second))
        priority.cancelBattery()
        assertTrue(first.isCancelled)
        priority.unregisterBattery(first)
        assertTrue(priority.registerBattery(second))
        priority.unregisterBattery(first)
        priority.cancelBattery()
        assertTrue(second.isCancelled)
        priority.unregisterBattery(second)
    }

    @Test fun completingOneAnnouncementDoesNotReleaseAnother() {
        val priority = PlaybackPriority { 0L }
        priority.beginAnnouncement(1)
        priority.beginAnnouncement(2)
        priority.endAnnouncement(1)
        assertTrue(priority.isAnnouncementPending())
        priority.endAnnouncement(2)
        assertFalse(priority.isAnnouncementPending())
    }

    @Test fun statusShowsActualCountEvenIfLimitIsReduced() {
        val settings = AppSettings(batteryEnabled = true, batteryRoundActive = true, spokenCount = 2)
        assertEquals("本轮低电量已提醒 2/3 次", batteryStatusText(settings))
        assertEquals("本轮低电量已提醒 2 次 / 上限 1 次；已达本轮上限",
            batteryStatusText(settings.copy(maxReminders = 1)))
        assertEquals("低电量提醒已关闭", batteryStatusText(settings.copy(batteryEnabled = false)))
        assertEquals("本轮低电量已提醒 0/3 次；等待低电量",
            batteryStatusText(settings.copy(batteryRoundActive = false, spokenCount = 0)))
    }
}
