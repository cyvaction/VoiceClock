package com.cyvaction.voiceclock

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RawRes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean

object VoicePlayer {
    private val mutex = Mutex()
    internal val priority = PlaybackPriority { SystemClock.elapsedRealtime() }
    private const val SPEECH_SPEED = 0.82f

    suspend fun play(
        context: Context,
        @RawRes rawId: Int,
        lowPriority: Boolean = false,
        onFailure: (String) -> Unit = {},
        canStart: suspend () -> Boolean = { true },
    ): Boolean = coroutineScope {
        val playback = async(start = CoroutineStart.LAZY) { playLocked(context, rawId, onFailure, canStart) }
        if (lowPriority && !priority.registerBattery(playback)) {
            playback.cancel()
            onFailure("已有播放任务")
            return@coroutineScope false
        }
        try {
            playback.await()
        } catch (error: CancellationException) {
            ensureActive()
            false // An announcement or battery/settings event cancelled only this child playback.
        } finally {
            if (lowPriority) priority.unregisterBattery(playback)
        }
    }

    private suspend fun playLocked(
        context: Context,
        @RawRes rawId: Int,
        onFailure: (String) -> Unit,
        canStart: suspend () -> Boolean,
    ): Boolean = mutex.withLock {
        if (!canStart()) return false
        val audio = context.getSystemService(AudioManager::class.java)
        if (audio.ringerMode == AudioManager.RINGER_MODE_SILENT) {
            onFailure("系统静音")
            return false
        }
        if (audio.getStreamVolume(AudioManager.STREAM_ALARM) == 0) {
            onFailure("闹钟音量为零")
            return false
        }

        var player: MediaPlayer? = null
        var completed: CompletableDeferred<Boolean>? = null
        val focusLost = AtomicBoolean(false)
        val listener = AudioManager.OnAudioFocusChangeListener { change ->
            if (change < 0) {
                focusLost.set(true)
                completed?.complete(false)
                runCatching { player?.stop() }
            }
        }
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener(listener)
            .build()
        val focus = audio.requestAudioFocus(focusRequest)
        Log.i("VoicePlayer", "focus=$focus raw=$rawId")
        if (focus != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            onFailure("未取得音频焦点")
            return false
        }

        try {
            suspend fun playResource(@RawRes id: Int, speed: Float): Boolean {
                if (focusLost.get()) return false
                completed = CompletableDeferred()
                try {
                    player = MediaPlayer.create(context, id, attributes, 0) ?: return false
                    player!!.playbackParams = player!!.playbackParams.setSpeed(speed)
                    player!!.setOnCompletionListener { completed?.complete(true) }
                    player!!.setOnErrorListener { _, _, _ -> completed?.complete(false); true }
                    player!!.start()
                } catch (_: RuntimeException) {
                    return false
                }
                return try {
                    completed!!.await()
                } finally {
                    runCatching { player?.stop() }
                    player?.release()
                    player = null
                    completed = null
                }
            }

            val success = playResource(R.raw.chime, 1f) && playResource(rawId, SPEECH_SPEED)
            if (!success) onFailure(if (focusLost.get()) "音频焦点被抢占" else "音频播放失败")
            success
        } finally {
            runCatching { player?.stop() }
            player?.release()
            audio.abandonAudioFocusRequest(focusRequest)
        }
    }
}
