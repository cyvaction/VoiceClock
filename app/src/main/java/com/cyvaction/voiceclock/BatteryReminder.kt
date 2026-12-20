package com.cyvaction.voiceclock

import android.content.Context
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
        if (BatterySnapshot.read(context).isEligible(threshold) == false) {
            recoveryPending.set(true) // Preserve a brief charge/recovery event even if checks coalesce.
            VoicePlayer.priority.cancelBattery()
        }
    }

    private suspend fun runBatteryCheck(applicationContext: Context, settings: AppSettings, source: String) {
        val snapshot = BatterySnapshot.read(applicationContext)
        val elapsed = SystemClock.elapsedRealtime()
        if (source != "after-announcement" && source != "settings-or-service-start" &&
            lastSnapshot == snapshot && lastRevision == settings.batteryRevision && elapsed - lastCheckElapsed < 5_000L
        ) return
        val changed = lastSnapshot?.powered != snapshot.powered || lastRevision != settings.batteryRevision
        lastSnapshot = snapshot
        lastRevision = settings.batteryRevision
        lastCheckElapsed = elapsed
        val checkedAt = Instant.now()
        val at = checkedAt.toEpochMilli()
        fun history(reason: String, time: Long = at) =
            settings.checkLog(time, checkSource(source), snapshot.description(), reason)

        val eligible = snapshot.isEligible(settings.threshold)
        if (eligible == null) {
            if (changed || at - settings.lastCheckedAtMillis >= 300_000L ||
                !settings.batteryCheckLog.substringBefore('\n').endsWith("读数无效")
            ) {
                SettingsStore.applyBatteryDecision(applicationContext, settings.batteryRevision,
                    settings.batteryRoundId, null, at, history("读数无效"))
            }
            return
        }
        if (Log.isLoggable(TAG, Log.DEBUG)) {
            Log.d(TAG, "check source=$source level=${snapshot.description()} count=${settings.spokenCount}")
        }
        val decision = ClockLogic.batteryDecision(
            now = checkedAt,
            eligible = eligible,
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
        val deferred = when {
            snapshot.powered -> "外部供电或已充满"
            !eligible -> "未低于阈值"
            decision.spokenCount >= settings.maxReminders -> "本轮已达上限"
            !decision.shouldPlay && decision.sleepWindowStartMillis != null -> "睡眠时段已提醒"
            !decision.shouldPlay -> "未到提醒间隔"
            !(ResidentService.isReady || MainActivity.isVisible) -> "前台服务未就绪"
            batteryMustYield(settings, at, VoicePlayer.priority.isAnnouncementPending()) -> "等待报时结束"
            else -> null
        }
        val save = changed || source == "non-wakeup" ||
            settings.shouldSaveCheck(decision, at, MainActivity.isVisible) ||
            (deferred != null && !settings.batteryCheckLog.substringBefore('\n').endsWith(" · $deferred"))
        if (save &&
            !SettingsStore.applyBatteryDecision(applicationContext, settings.batteryRevision, settings.batteryRoundId,
                decision, at, history(deferred ?: "准备提醒"))
        ) return
        if (deferred != null) return

        val roundId = settings.batteryRoundId + if (settings.batteryRoundActive != decision.active) 1 else 0
        val wakeLock = applicationContext.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VoiceClock:battery")
        wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS)
        var failure = "播放中断或条件已变化"
        val played = try {
            withTimeoutOrNull(15_000) {
                VoicePlayer.play(applicationContext, R.raw.battery_low, lowPriority = true, onFailure = { failure = it }) {
                    val latest = SettingsStore.get(applicationContext)
                    latest.batteryEnabled && latest.batteryRevision == settings.batteryRevision &&
                        latest.batteryRoundActive && latest.batteryRoundId == roundId && latest.spokenCount == decision.spokenCount &&
                        (ResidentService.isReady || MainActivity.isVisible) && !recoveryPending.get() &&
                        !batteryMustYield(latest, System.currentTimeMillis(), VoicePlayer.priority.isAnnouncementPending()) &&
                        BatterySnapshot.read(applicationContext).isEligible(latest.threshold) == true
                }
            }
        } finally {
            if (wakeLock.isHeld) wakeLock.release()
        }
        val finishedAt = System.currentTimeMillis()
        if (played == true && !recoveryPending.get() && BatterySnapshot.read(applicationContext).isEligible(settings.threshold) == true) {
            val committed = SettingsStore.commitBatterySuccess(
                applicationContext,
                settings.batteryRevision,
                decision.spokenCount,
                roundId,
                finishedAt,
                decision.sleepWindowStartMillis,
                history("已提醒 ${decision.spokenCount + 1}/${settings.maxReminders} 次", finishedAt),
            )
            Log.i(TAG, "played source=$source committed=$committed count=${decision.spokenCount + 1}")
        } else {
            if (played == null) failure = "播放超时"
            if (save || !settings.batteryCheckLog.substringBefore('\n').endsWith(" · $failure")) {
                SettingsStore.applyBatteryDecision(applicationContext, settings.batteryRevision, roundId,
                    null, finishedAt, history(failure, finishedAt))
            }
            Log.i(TAG, "not completed source=$source; count unchanged")
        }
    }

    private fun checkSource(source: String) = when (source) {
        "battery-event" -> "电池事件"
        "resident-timer" -> "常驻检查"
        "screen-on" -> "亮屏"
        "user-present" -> "解锁"
        "non-wakeup" -> "非唤醒复查"
        "worker" -> "周期任务"
        "after-announcement" -> "报时结束"
        "settings-or-service-start" -> "设置或服务启动"
        "activity-resumed" -> "打开应用"
        else -> source
    }
}

// Persist transitions immediately. Unchanged background checks only need a periodic timestamp.
internal fun AppSettings.shouldSaveCheck(decision: BatteryDecision, at: Long, visible: Boolean): Boolean =
    batteryRoundActive != decision.active || spokenCount != decision.spokenCount ||
        lastSpokenAtMillis != decision.lastSpokenAtMillis || lastCheckedAtMillis <= 0 || at < lastCheckedAtMillis ||
        at - lastCheckedAtMillis >= (if (visible) 60_000L else 5 * 60_000L)
