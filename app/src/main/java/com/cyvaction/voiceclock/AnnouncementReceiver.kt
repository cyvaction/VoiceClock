package com.cyvaction.voiceclock

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.time.Instant

class AnnouncementReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val plannedAt = intent.getLongExtra(AnnouncementScheduler.EXTRA_PLANNED_AT, 0)
        if (plannedAt <= 0) return
        val app = context.voiceClock
        val lock = app.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VoiceClock:handoff")
        lock.setReferenceCounted(false)
        lock.acquire(10_000L)
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            var claimed = false
            var handedOff = false
            try {
                claimed = app.scheduler.claim(plannedAt) { if (lock.isHeld) lock.release() }
                if (!claimed) return@launch
                val slot = ClockLogic.announcementSlot(Instant.ofEpochMilli(plannedAt))
                val service = Intent(app, PlaybackService::class.java)
                    .putExtra(PlaybackService.EXTRA_PLANNED_AT, plannedAt)
                    .putExtra(PlaybackService.EXTRA_RAW_ID, VoiceAssets.announcements[slot])
                ContextCompat.startForegroundService(app, service)
                handedOff = true
            } catch (error: Exception) {
                Log.w("AnnouncementReceiver", "Unable to hand off announcement at $plannedAt", error)
            } finally {
                if (!handedOff) {
                    if (claimed) VoicePlayer.priority.endAnnouncement(plannedAt)
                    if (lock.isHeld) lock.release()
                }
                pendingResult.finish()
            }
        }
    }
}
