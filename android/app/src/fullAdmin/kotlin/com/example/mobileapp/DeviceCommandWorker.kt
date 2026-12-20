package com.example.mobileapp

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.antitheft.tracker.BuildConfig
import java.util.concurrent.TimeUnit

class DeviceCommandWorker(
    appContext: Context,
    params: WorkerParameters
) : Worker(appContext, params) {

    override fun doWork(): Result {
        if (!BuildConfig.IS_FULL_ADMIN) return Result.success()
        val ctx = applicationContext
        if (!LocationHelper.hasInternetCapability(ctx)) {
            Log.w(LOG_TAG, "CMD_WORKER_RETRY [reason=NO_INTERNET]")
            return Result.retry()
        }
        Log.i(LOG_TAG, "CMD_WORKER_RUN")
        val count = DeviceCommandPoller.pollAndExecutePendingCommands(ctx)
        Log.i(LOG_TAG, "CMD_WORKER_DONE [executed=$count]")
        return Result.success()
    }

    companion object {
        private const val LOG_TAG = "SENTINEL_CMD"
        private const val PERIODIC_WORK_NAME = "recovery_sentinel_device_commands_poll"

        fun ensureScheduled(context: Context) {
            if (!BuildConfig.IS_FULL_ADMIN) return
            try {
                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
                val req = PeriodicWorkRequestBuilder<DeviceCommandWorker>(15L, TimeUnit.MINUTES)
                    .setConstraints(constraints)
                    .setBackoffCriteria(
                        BackoffPolicy.EXPONENTIAL,
                        30L,
                        TimeUnit.SECONDS
                    )
                    .build()
                WorkManager.getInstance(context.applicationContext)
                    .enqueueUniquePeriodicWork(
                        PERIODIC_WORK_NAME,
                        ExistingPeriodicWorkPolicy.KEEP,
                        req
                    )
            } catch (_: Exception) {
            }
        }
    }
}
