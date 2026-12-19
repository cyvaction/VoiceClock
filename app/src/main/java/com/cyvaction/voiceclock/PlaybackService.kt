package com.cyvaction.voiceclock

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant

class PlaybackService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private fun promote() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "语音报时", NotificationManager.IMPORTANCE_LOW),
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("语音时钟")
            .setContentText("正在报时")
            .setOngoing(true)
            .build()
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification,
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0,
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val rawId = intent?.getIntExtra(EXTRA_RAW_ID, 0) ?: 0
        val plannedAt = intent?.getLongExtra(EXTRA_PLANNED_AT, 0) ?: 0
        try {
            promote()
        } catch (error: RuntimeException) {
            Log.w("PlaybackService", "Foreground promotion rejected at $plannedAt", error)
            finishAnnouncement(plannedAt, startId)
            return START_NOT_STICKY
        }
        if (rawId == 0 || plannedAt == 0L) {
            finishAnnouncement(plannedAt, startId)
            return START_NOT_STICKY
        }
        scope.launch {
            val wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
            try {
                wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS)
                VoicePlayer.priority.takeOver(plannedAt)
                val result = withTimeoutOrNull(15_000) {
                    VoicePlayer.play(this@PlaybackService, rawId) {
                        val settings = SettingsStore.get(this@PlaybackService)
                        settings.isDue(Instant.ofEpochMilli(plannedAt), Instant.now())
                    }
                }
                if (result != true) Log.w("PlaybackService", "Announcement at $plannedAt did not complete, timeout=${result == null}")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w("PlaybackService", "Playback failed at $plannedAt", error)
            } finally {
                if (wakeLock.isHeld) wakeLock.release()
                finishAnnouncement(plannedAt, startId)
            }
        }
        return START_NOT_STICKY
    }

    private fun finishAnnouncement(plannedAt: Long, startId: Int) {
        VoicePlayer.priority.endAnnouncement(plannedAt)
        ResidentService.requestBatteryCheck("after-announcement")
        stopSelf(startId)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val EXTRA_RAW_ID = "raw_id"
        const val EXTRA_PLANNED_AT = "planned_at"
        private const val CHANNEL_ID = "announcement_playback"
        private const val NOTIFICATION_ID = 1001
        private const val WAKE_LOCK_TAG = "VoiceClock:playback"
        private const val WAKE_LOCK_TIMEOUT_MS = 17_000L
    }
}
