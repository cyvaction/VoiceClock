package com.cyvaction.voiceclock

import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class AnnouncementSchedulerTest {
    private val ten = Instant.parse("2026-12-19T02:00:00Z")
    private val later = ten.plusSeconds(1800)
    private val mask = (1L shl 20) or (1L shl 21)
    private var now = ten.plusSeconds(8)
    private var settings = AppSettings(announcementsEnabled = true, winterMask = mask, plannedAtMillis = ten.toEpochMilli())
    private val alarms = mutableListOf<Long>()
    private var registered = true
    private val priority = PlaybackPriority { 0L }
    private val scheduler = AnnouncementScheduler(
        read = { settings.also { yield() } },
        save = { settings = settings.copy(plannedAtMillis = it) },
        register = { alarms.add(it); registered },
        priority = priority,
        now = { now },
    )

    @Test fun resumeDoesNotSkipAnUnclaimedDueAlarm() = runBlocking {
        scheduler.reschedule()
        assertEquals(ten.toEpochMilli(), settings.plannedAtMillis)
        assertTrue(scheduler.claim(ten.toEpochMilli()))
        assertEquals(later.toEpochMilli(), settings.plannedAtMillis)
        assertFalse(scheduler.claim(ten.toEpochMilli()))
        assertTrue(priority.isAnnouncementPending())
    }

    @Test fun concurrentReceiversAndReschedulesConsumeOnce() = runBlocking {
        val results = List(50) { i ->
            async {
                if (i % 2 == 0) scheduler.claim(ten.toEpochMilli())
                else { scheduler.reschedule(); false }
            }
        }.awaitAll()
        assertEquals(1, results.count { it })
        assertEquals(later.toEpochMilli(), settings.plannedAtMillis)
        assertEquals(later.toEpochMilli(), alarms.last())
        assertFalse(alarms.contains(0L))
    }

    @Test fun expiredAlarmAdvancesWithoutInterruptingBattery() = runBlocking {
        now = ten.plusSeconds(301)
        val battery = Job()
        assertTrue(priority.registerBattery(battery))
        assertFalse(scheduler.claim(ten.toEpochMilli()))
        assertFalse(battery.isCancelled)
        assertFalse(priority.isAnnouncementPending())
        assertEquals(later.toEpochMilli(), alarms.single())
        battery.cancel()
    }

    @Test fun validAlarmPreemptsAndKeepsHandoffUntilPlaybackTakesOver() = runBlocking {
        val battery = Job()
        assertTrue(priority.registerBattery(battery))
        var releases = 0
        now = ten.plusSeconds(300)
        assertTrue(scheduler.claim(ten.toEpochMilli()) { releases++ })
        assertTrue(battery.isCancelled)
        assertEquals(0, releases)
        assertFalse(scheduler.claim(ten.toEpochMilli()))
        priority.takeOver(ten.toEpochMilli())
        assertTrue(priority.isAnnouncementPending())
        assertEquals(1, releases)
        priority.endAnnouncement(ten.toEpochMilli())
        assertEquals(1, releases)
        assertFalse(priority.isAnnouncementPending())
    }

    @Test fun failedServicePromotionReleasesHandoffAndUnblocksBattery() = runBlocking {
        var releases = 0
        assertTrue(scheduler.claim(ten.toEpochMilli()) { releases++ })
        priority.endAnnouncement(ten.toEpochMilli())
        priority.endAnnouncement(ten.toEpochMilli())
        assertEquals(1, releases)
        val battery = Job()
        assertTrue(priority.registerBattery(battery))
        battery.cancel()
    }

    @Test fun abandonedHandoffExpiresEvenIfServiceNeverStarts() {
        var elapsed = 10L
        var releases = 0
        val guard = PlaybackPriority { elapsed }
        guard.beginAnnouncement(1L) { releases++ }
        elapsed += 30_000L
        assertFalse(guard.isAnnouncementPending())
        assertEquals(1, releases)
    }

    @Test fun restartAfterClaimRejectsOldBroadcastAndRestoresNextAlarm() = runBlocking {
        assertTrue(scheduler.claim(ten.toEpochMilli()))
        alarms.clear()
        val restarted = AnnouncementScheduler(
            read = { settings }, save = { fail("The saved next plan is still correct") },
            register = { alarms.add(it) }, priority = PlaybackPriority { 0L }, now = { now },
        )
        assertFalse(restarted.claim(ten.toEpochMilli()))
        restarted.reschedule()
        assertEquals(listOf(later.toEpochMilli()), alarms)
    }

    @Test fun removedSlotAndEarlyDeliveryCannotPreempt() = runBlocking {
        now = ten.minusSeconds(1)
        assertFalse(scheduler.claim(ten.toEpochMilli()))
        assertEquals(ten.toEpochMilli(), alarms.last())
        now = ten.plusSeconds(8)
        settings = settings.copy(winterMask = 1L shl 21)
        assertFalse(scheduler.claim(ten.toEpochMilli()))
        assertFalse(priority.isAnnouncementPending())
        assertEquals(later.toEpochMilli(), alarms.last())
    }

    @Test fun clockOnlyRecoveryRegistersEvenWhenStoredPlanLooksHealthy() = runBlocking {
        now = ten.minusSeconds(90)
        scheduler.reschedule()
        alarms.clear() // AlarmManager lost its alarm, but the saved plan is still in the future.
        scheduler.reschedule()
        assertEquals(ten.toEpochMilli(), alarms.single())
        assertTrue(settings.needsBackground)
        assertFalse(settings.batteryEnabled)
    }

    @Test fun failureToScheduleNextDoesNotDropCurrentPlayback() = runBlocking {
        registered = false
        assertTrue(scheduler.claim(ten.toEpochMilli()))
        assertEquals(0L, settings.plannedAtMillis)
        assertFalse(scheduler.claim(ten.toEpochMilli()))
        registered = true
        scheduler.reschedule()
        assertEquals(later.toEpochMilli(), settings.plannedAtMillis)
    }

    @Test fun disablingOrClearingSchedulesCancelsOnlyTheAlarm() = runBlocking {
        settings = settings.copy(announcementsEnabled = false, batteryEnabled = true)
        scheduler.reschedule()
        assertEquals(0L, settings.plannedAtMillis)
        assertEquals(0L, alarms.single())
        assertTrue(settings.needsBackground)
        assertFalse(settings.copy(batteryEnabled = false).needsBackground)
        assertTrue(settings.copy(announcementsEnabled = true).needsBackground)
        settings = settings.copy(announcementsEnabled = true, winterMask = 0L, summerMask = 0L)
        scheduler.reschedule()
        assertEquals(0L, alarms.last())
    }
}
