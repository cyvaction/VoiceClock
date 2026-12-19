package com.cyvaction.voiceclock

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

object BatteryReminder {
    private const val TAG = "BatteryReminder"
    private val mutex = Mutex()
    private val recoveryPending = AtomicBoolean(false)
    private var lastSnapshot: BatterySnapshot? = null
    private var lastRevision = -1L
    private var lastCheckElapsed = 0L
    private const val WAKE_LOCK_TIMEOUT_MS = 17_000L
    private val VALID_STATUSES = setOf(
        BatteryManager.BATTERY_STATUS_CHARGING, BatteryManager.BATTERY_STATUS_DISCHARGING,
        BatteryManager.BATTERY_STATUS_NOT_CHARGING, BatteryManager.BATTERY_STATUS_FULL,
    )

    suspend fun check(context: Context, source: String) = mutex.withLock {
        var settings = SettingsStore.get(context)
        if (recoveryPending.getAndSet(false) && settings.batteryEnabled && settings.batteryRoundActive) {
            SettingsStore.applyBatteryDecision(context, settings.batteryRevision, settings.batteryRoundId,
                BatteryDecision(false, false, 0, 0, null))
            lastSnapshot = null
            settings = SettingsStore.get(context)
        }
        if (settings.batteryEnabled) runBatteryCheck(context.applicationContext, settings, source)
    }

    fun cancelIfRecovered(context: Context, threshold: Int) {
        if (readSnapshot(context)?.isEligible(threshold) == false) {
            recoveryPending.set(true) // Preserve a brief charge/recovery event even if checks coalesce.
            VoicePlayer.priority.cancelBattery()
        }
    }

    private suspend fun runBatteryCheck(applicationContext: Context, settings: AppSettings, source: String) {
        val snapshot = readSnapshot(applicationContext) ?: return
        val elapsed = SystemClock.elapsedRealtime()
        if ((source == "battery-event" || source == "resident-timer" || source == "worker") &&
            lastSnapshot == snapshot && lastRevision == settings.batteryRevision && elapsed - lastCheckElapsed < 5_000L
        ) return
        lastSnapshot = snapshot
        lastRevision = settings.batteryRevision
        lastCheckElapsed = elapsed
        val checkedAt = Instant.now()
        if (Log.isLoggable(TAG, Log.DEBUG)) {
            Log.d(TAG, "check source=$source level=${snapshot.level}/${snapshot.scale} count=${settings.spokenCount}")
        }
        val decision = ClockLogic.batteryDecision(
            now = checkedAt,
            eligible = snapshot.isEligible(settings.threshold),
            maxReminders = settings.maxReminders,
            intervalMinutes = settings.intervalMinutes,
            sleepEnabled = settings.sleepEnabled,
            sleepStartMinutes = settings.sleepStartMinutes,
            sleepEndMinutes = settings.sleepEndMinutes,
            active = settings.batteryRoundActive,
            spokenCount = settings.spokenCount,
            lastSpokenAtMillis = settings.lastSpokenAtMillis,
            lastSleepWindowStartMillis = settings.lastSleepWindowStartMillis,
        )
        if (settings.shouldSaveCheck(decision, checkedAt.toEpochMilli(), MainActivity.isVisible) &&
            !SettingsStore.applyBatteryDecision(applicationContext, settings.batteryRevision, settings.batteryRoundId,
                decision, checkedAt.toEpochMilli())
        ) return
        if (!decision.shouldPlay) return

        val roundId = settings.batteryRoundId + if (settings.batteryRoundActive != decision.active) 1 else 0
        if (!(ResidentService.isReady || MainActivity.isVisible) || batteryMustYield(settings, checkedAt.toEpochMilli(), VoicePlayer.priority.isAnnouncementPending())) {
            if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, "deferred source=$source")
            return
        }
        val wakeLock = applicationContext.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VoiceClock:battery")
        wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS)
        val played = try {
            withTimeoutOrNull(15_000) {
                VoicePlayer.play(applicationContext, R.raw.battery_low, lowPriority = true) {
                    val latest = SettingsStore.get(applicationContext)
                    latest.batteryEnabled && latest.batteryRevision == settings.batteryRevision &&
                        latest.batteryRoundActive && latest.batteryRoundId == roundId && latest.spokenCount == decision.spokenCount &&
                        (ResidentService.isReady || MainActivity.isVisible) && !recoveryPending.get() &&
                        !batteryMustYield(latest, System.currentTimeMillis(), VoicePlayer.priority.isAnnouncementPending()) &&
                        readSnapshot(applicationContext)?.isEligible(latest.threshold) == true
                }
            } == true
        } finally {
            if (wakeLock.isHeld) wakeLock.release()
        }
        if (played && !recoveryPending.get() && readSnapshot(applicationContext)?.isEligible(settings.threshold) == true) {
            val committed = SettingsStore.commitBatterySuccess(
                applicationContext,
                settings.batteryRevision,
                decision.spokenCount,
                roundId,
                System.currentTimeMillis(),
                decision.sleepWindowStartMillis,
            )
            Log.i(TAG, "played source=$source committed=$committed count=${decision.spokenCount + 1}")
        } else {
            Log.i(TAG, "not completed source=$source; count unchanged")
        }
    }

    private fun readSnapshot(applicationContext: Context): BatterySnapshot? {
        val intent = applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return null
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        if (level < 0 || scale <= 0 || plugged < 0 || status !in VALID_STATUSES) return null
        return BatterySnapshot(level, scale, plugged, status)
    }

    private data class BatterySnapshot(val level: Int, val scale: Int, val plugged: Int, val status: Int) {
        fun isEligible(threshold: Int): Boolean =
            plugged == 0 && status != BatteryManager.BATTERY_STATUS_CHARGING &&
                status != BatteryManager.BATTERY_STATUS_FULL &&
                ClockLogic.isBelowThreshold(level, scale, threshold)
    }

}

// Persist transitions immediately. Unchanged background checks only need a periodic timestamp.
internal fun AppSettings.shouldSaveCheck(decision: BatteryDecision, at: Long, visible: Boolean): Boolean =
    batteryRoundActive != decision.active || spokenCount != decision.spokenCount ||
        lastSpokenAtMillis != decision.lastSpokenAtMillis || lastCheckedAtMillis <= 0 || at < lastCheckedAtMillis ||
        at - lastCheckedAtMillis >= (if (visible) 60_000L else 5 * 60_000L)
