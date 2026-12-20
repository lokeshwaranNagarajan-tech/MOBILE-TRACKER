package com.example.mobileapp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class BootAndPowerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val appContext = context.applicationContext
        val timeStamp = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())

        when (action) {
            Intent.ACTION_SHUTDOWN,
            "android.intent.action.QUICKBOOT_POWEROFF" -> {
                val pendingResult = goAsync()
                LocationHelper.ioExecutor.execute {
                    try {
                        // Fast capture & dispatch before system completes power-off
                        val snapshot = LocationHelper.captureSnapshot(appContext)
                        val body =
                            "[POWER_OFF_SMS:$action] ${snapshot.carrierSummary} | ${snapshot.simNumbersSummary} | ${LocationHelper.formatLocationLink(snapshot)}"
                        val sentCount = LocationHelper.sendSmsToAllAlertNumbers(appContext, body)
                        val dbStatus = LocationHelper.recordAndSyncEventFast(
                            context = appContext,
                            eventType = "POWER_OFF_SMS",
                            reason = "Pre-shutdown broadcast: $action",
                            snapshot = snapshot,
                            timeoutMs = 2500
                        )
                        val status = if (sentCount > 0) "SMS_SENT($sentCount)" else "SMS_SKIPPED"
                        val entry =
                            "[$timeStamp] POWER_OFF_SMS [${LocationHelper.formatLocationLink(snapshot)} | $status | $dbStatus] (PWR_RX)"
                        MainActivity.appendPersistedLog(appContext, entry)
                        MainActivity.emitEvent(entry, "PWR_RX")
                    } catch (e: Exception) {
                        val errEntry = "[$timeStamp] POWER_OFF_SMS_ERR [${e.javaClass.simpleName}] (PWR_RX)"
                        MainActivity.appendPersistedLog(appContext, errEntry)
                        MainActivity.emitEvent(errEntry, "PWR_RX")
                    } finally {
                        pendingResult.finish()
                    }
                }
            }

            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON" -> {
                // Keep 30s heartbeat OFF on boot until authorized SEND YOUR BEAT SMS is received
                MainActivity.setHeartbeatEnabled(appContext, false)
                MainActivity.setRemoteBeatTargetEnabled(appContext, false)
                MainActivity.cancelExact30sAlarm(appContext)
                DeviceCommandWorker.ensureScheduled(appContext)

                // Restore FakeShutdown screen ONLY if blackout overlay was active before reboot
                if (MainActivity.isFakeShutdownOverlayRunning(appContext)) {
                    try {
                        FakeShutdownActivity.start(
                            appContext,
                            FakeShutdownActivity.DEFAULT_DURATION_MS
                        )
                    } catch (_: Exception) {
                    }
                }

                val pendingResult = goAsync()
                LocationHelper.ioExecutor.execute {
                    try {
                        val snapshot = LocationHelper.captureSnapshot(appContext)
                        val (sentCount, dbStatus) = LocationHelper.dispatchSimStatusAlert(
                            context = appContext,
                            eventType = "POWER_ON_SMS",
                            reasonPrefix = "Post-boot broadcast: $action",
                            snapshot = snapshot
                        )
                        val flushed = LocationHelper.flushPendingDatabaseEvents(appContext)
                        val status = if (sentCount > 0) "SMS_SENT($sentCount)" else "SMS_QUEUED_OR_SKIPPED"
                        val entry =
                            "[$timeStamp] POWER_ON_SMS [${LocationHelper.formatLocationLink(snapshot)} | ${LocationHelper.getDetailedSimSummary(appContext)} | $status | $dbStatus | Flushed:$flushed] (BOOT_RX)"
                        MainActivity.appendPersistedLog(appContext, entry)
                        MainActivity.emitEvent(entry, "BOOT_RX")
                    } catch (e: Exception) {
                        val errEntry = "[$timeStamp] POWER_ON_SMS_ERR [${e.javaClass.simpleName}] (BOOT_RX)"
                        MainActivity.appendPersistedLog(appContext, errEntry)
                        MainActivity.emitEvent(errEntry, "BOOT_RX")
                    } finally {
                        pendingResult.finish()
                    }
                }
            }
        }
    }
}
