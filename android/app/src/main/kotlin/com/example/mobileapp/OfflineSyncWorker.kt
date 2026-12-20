package com.example.mobileapp

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.antitheft.tracker.BuildConfig
import java.util.concurrent.TimeUnit

class OfflineSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : Worker(appContext, params) {

    override fun doWork(): Result {
        val ctx = applicationContext
        if (!LocationHelper.hasPendingSync(ctx)) {
            return Result.success()
        }
        if (!LocationHelper.hasInternetCapability(ctx)) {
            Log.w(LOG_TAG, "OFFLINE_SYNC_RETRY [reason=NO_INTERNET]")
            return Result.retry()
        }
        Log.i(LOG_TAG, "OFFLINE_SYNC_START")
        val flushed = LocationHelper.flushPendingDatabaseEvents(ctx, forceImmediate = true)
        Log.i(LOG_TAG, "OFFLINE_SYNC_DONE [flushed=$flushed | stillPending=${LocationHelper.hasPendingSync(ctx)}]")
        if (BuildConfig.IS_FULL_ADMIN) {
            FlavorAdminBridge.pollAndExecuteDeviceCommands(ctx)
        }
        return if (LocationHelper.hasPendingSync(ctx)) {
            Result.retry()
        } else {
            Result.success()
        }
    }

    companion object {
        private const val LOG_TAG = "SENTINEL_CMD"
        private const val UNIQUE_WORK_NAME = "recovery_sentinel_offline_sync"

        fun enqueue(context: Context) {
            try {
                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
                val request = OneTimeWorkRequestBuilder<OfflineSyncWorker>()
                    .setConstraints(constraints)
                    .setBackoffCriteria(
                        BackoffPolicy.EXPONENTIAL,
                        30L,
                        TimeUnit.SECONDS
                    )
                    .build()
                WorkManager.getInstance(context.applicationContext)
                    .enqueueUniqueWork(
                        UNIQUE_WORK_NAME,
                        ExistingWorkPolicy.KEEP,
                        request
                    )
            } catch (_: Exception) {
            }
        }
    }
}
