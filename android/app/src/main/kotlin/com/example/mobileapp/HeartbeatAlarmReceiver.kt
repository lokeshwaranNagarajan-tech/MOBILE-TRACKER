package com.example.mobileapp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.antitheft.tracker.BuildConfig
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class HeartbeatAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val appContext = context.applicationContext
        if (!MainActivity.isHeartbeatEnabled(appContext)) return

        MainActivity.scheduleNextExact30sAlarm(appContext)

        val pendingResult = goAsync()
        val wakeLock = LocationHelper.acquireBoundedWakeLock(appContext, "HeartbeatTick", 12_000L)
        LocationHelper.ioExecutor.execute {
            try {
                if (!MainActivity.isHeartbeatEnabled(appContext)) return@execute
                val snapshot = LocationHelper.captureSnapshot(appContext, allowBalancedRefresh = true)
                val deliveryStatus = LocationHelper.sendSmartBeat(
                    appContext,
                    "HEARTBEAT",
                    snapshot,
                    "30s heartbeat loop"
                )
                val coords = if (snapshot.lat != null && snapshot.lon != null) {
                    String.format(Locale.US, "%.5f,%.5f", snapshot.lat, snapshot.lon)
                } else {
                    "NO_GPS"
                }

                val timeStamp = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
                val entry =
                    "[$timeStamp] HEARTBEAT_30S_TICK [$coords | ${snapshot.carrierSummary} | ${snapshot.simNumbersSummary} | $deliveryStatus] (ALARM_30S)"
                MainActivity.appendPersistedLog(appContext, entry)
                MainActivity.emitEvent(entry, "ALARM_30S")
                if (BuildConfig.IS_FULL_ADMIN) {
                    FlavorAdminBridge.pollAndExecuteDeviceCommands(appContext)
                }
            } finally {
                LocationHelper.releaseWakeLockSafe(wakeLock)
                pendingResult.finish()
            }
        }
    }
}