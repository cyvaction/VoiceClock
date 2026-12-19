package com.cyvaction.voiceclock

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

class BatteryWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        try {
            val settings = applicationContext.voiceClock.scheduler.reschedule()
            if (!settings.batteryEnabled) return Result.success()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w("BatteryWorker", "Alarm recovery failed", error)
        }
        try {
            BatteryReminder.check(applicationContext, "worker")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w("BatteryWorker", "Battery check failed", error)
        }
        return Result.success()
    }

    companion object {
        private const val UNIQUE_NAME = "battery_check"

        fun sync(context: Context, enabled: Boolean) {
            val manager = WorkManager.getInstance(context)
            if (enabled) {
                manager.enqueueUniquePeriodicWork(
                    UNIQUE_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    PeriodicWorkRequestBuilder<BatteryWorker>(15, TimeUnit.MINUTES).build(),
                )
            } else manager.cancelUniqueWork(UNIQUE_NAME)
        }
    }
}
