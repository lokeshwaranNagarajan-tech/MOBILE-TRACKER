package com.example.mobileapp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SmsCommandReceiver : BroadcastReceiver() {
    companion object {
        private val mainHandler = Handler(Looper.getMainLooper())
        @Volatile
        private var lastHandledSignature = ""
        @Volatile
        private var lastHandledTimeMs = 0L
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return

        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        if (messages.isEmpty()) return

        val appContext = context.applicationContext
        val timeStamp = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())

        val sender = messages.firstOrNull()?.displayOriginatingAddress
            ?: messages.firstOrNull()?.originatingAddress
            ?: "UNKNOWN"
        val body = messages.joinToString(separator = " ") { it.messageBody.orEmpty() }
            .replace(Regex("\\s+"), " ")
            .trim()
            .uppercase(Locale.US)

        // Strict authorization check BEFORE logging or acting on any incoming SMS
        if (!LocationHelper.isCommandSender(appContext, sender)) return
        if (body.isEmpty()) return

        val signature = "$sender|$body"
        val now = System.currentTimeMillis()
        if (signature == lastHandledSignature && (now - lastHandledTimeMs) < 3000L) {
            return
        }
        lastHandledSignature = signature
        lastHandledTimeMs = now

        val replyTarget = LocationHelper.formatForSms(sender).ifBlank { "ALL_TRUSTED" }

        when {
            body.contains("FAKESHUTDOWN OFF") -> {
                val pendingResult = goAsync()
                LocationHelper.ioExecutor.execute {
                    try {
                        MainActivity.setFakeShutdownOverlayRunning(appContext, false)
                        MainActivity.setFakeShutdownUnlockRequired(appContext, true)
                        val stopIntent = Intent(FakeShutdownActivity.ACTION_FAKE_SHUTDOWN_OFF).apply {
                            setPackage(appContext.packageName)
                        }
                        appContext.sendBroadcast(stopIntent)
                        SentinelDeviceAdminReceiver.lockNowIfActive(appContext)

                        val sent = LocationHelper.sendSmsToNumber(
                            appContext,
                            replyTarget,
                            "[FAKE_SHUTDOWN_OFF] Fake power-off screen closed; device lock & credential gate active."
                        )
                        val dbStatus = LocationHelper.recordAndSyncEvent(
                            appContext,
                            "FAKE_SHUTDOWN_OFF",
                            "SMS command from $replyTarget"
                        )
                        val smsStatus = if (sent) "SMS_SENT" else "SMS_SKIPPED"
                        val entry =
                            "[$timeStamp] CMD_FAKE_SHUTDOWN_OFF [From:$replyTarget | $smsStatus | $dbStatus] (FAKE_OFF)"
                        MainActivity.appendPersistedLog(appContext, entry)
                        MainActivity.emitEvent(entry, "FAKE_OFF")
                    } finally {
                        pendingResult.finish()
                    }
                }
            }

            body.contains("FAKESHUTDOWN ON") -> {
                val pendingResult = goAsync()
                if (!MainActivity.isFakeShutdownActive(appContext)) {
                    LocationHelper.ioExecutor.execute {
                        try {
                            val sent = LocationHelper.sendSmsToNumber(
                                appContext,
                                replyTarget,
                                "[FAKESHUTDOWN_DISARMED] Fake Shutdown is INACTIVE on device. Turn ON in Features to arm."
                            )
                            val dbStatus = LocationHelper.recordAndSyncEvent(
                                appContext,
                                "FAKESHUTDOWN_IGNORED",
                                "SMS FAKESHUTDOWN ON ignored while feature disarmed ($replyTarget)"
                            )
                            val entry =
                                "[$timeStamp] CMD_FAKESHUTDOWN_ON_IGNORED [From:$replyTarget | DISARMED | SMS:${if (sent) "SENT" else "SKIP"} | $dbStatus] (FAKE_OFF)"
                            MainActivity.appendPersistedLog(appContext, entry)
                            MainActivity.emitEvent(entry, "FAKE_OFF")
                        } finally {
                            pendingResult.finish()
                        }
                    }
                    return
                }
                mainHandler.post {
                    try {
                        MainActivity.setFakeShutdownOverlayRunning(appContext, true)
                        MainActivity.setFakeShutdownUnlockRequired(appContext, true)
                        val launchIntent = Intent(appContext, FakeShutdownActivity::class.java).apply {
                            addFlags(
                                Intent.FLAG_ACTIVITY_NEW_TASK or
                                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                                    Intent.FLAG_ACTIVITY_CLEAR_TOP
                            )
                            putExtra(
                                FakeShutdownActivity.EXTRA_DURATION_MS,
                                FakeShutdownActivity.DEFAULT_DURATION_MS
                            )
                        }
                        appContext.startActivity(launchIntent)

                        LocationHelper.ioExecutor.execute {
                            try {
                                val sent = LocationHelper.sendSmsToNumber(
                                    appContext,
                                    replyTarget,
                                    "[FAKESHUTDOWN_ON] Fake power-off screen active for 5 minutes. Send FAKESHUTDOWN OFF to restore early."
                                )
                                val dbStatus = LocationHelper.recordAndSyncEvent(
                                    appContext,
                                    "FAKESHUTDOWN_ON",
                                    "SMS command from $replyTarget"
                                )
                                val smsStatus = if (sent) "SMS_SENT" else "SMS_SKIPPED"
                                val entry =
                                    "[$timeStamp] CMD_FAKESHUTDOWN_ON [From:$replyTarget | 5MIN | $smsStatus | $dbStatus] (FAKE_OFF)"
                                MainActivity.appendPersistedLog(appContext, entry)
                                MainActivity.emitEvent(entry, "FAKE_OFF")
                            } finally {
                                pendingResult.finish()
                            }
                        }
                    } catch (e: Exception) {
                        val entry =
                            "[$timeStamp] CMD_FAKESHUTDOWN_ON [LAUNCH_ERR_${e.javaClass.simpleName}] (FAKE_OFF)"
                        MainActivity.appendPersistedLog(appContext, entry)
                        MainActivity.emitEvent(entry, "FAKE_OFF")
                        pendingResult.finish()
                    }
                }
            }

            body.contains("STOP THE BEAT") || body.contains("STOP YOUR BEAT") -> {
                val pendingResult = goAsync()
                LocationHelper.ioExecutor.execute {
                    try {
                        MainActivity.setRemoteBeatTargetEnabled(appContext, false)
                        MainActivity.setHeartbeatEnabled(appContext, false)
                        MainActivity.cancelExact30sAlarm(appContext)
                        LocationHelper.cancelActiveLocationRequest()
                        appContext.stopService(
                            Intent(appContext, ProtectionForegroundService::class.java)
                        )

                        val sent = LocationHelper.sendSmsToNumber(
                            appContext,
                            replyTarget,
                            "[BEAT_STOPPED] Stopped beat alerts."
                        )
                        val dbStatus = LocationHelper.recordAndSyncEvent(
                            appContext,
                            "STOP_THE_BEAT",
                            "SMS command from $replyTarget"
                        )
                        val status = if (sent) "SMS_SENT" else "SMS_SKIPPED"
                        val entry =
                            "[$timeStamp] CMD_STOP_THE_BEAT [From:$replyTarget | $status | $dbStatus] (SMS_CMD)"
                        MainActivity.appendPersistedLog(appContext, entry)
                        MainActivity.emitEvent(entry, "SMS_CMD")
                    } finally {
                        pendingResult.finish()
                    }
                }
            }

            body.contains("SEND YOUR BEAT") || body.contains("SEND YOU BEAT") -> {
                val pendingResult = goAsync()
                LocationHelper.ioExecutor.execute {
                    try {
                        MainActivity.setRemoteBeatTargetEnabled(appContext, true)
                        MainActivity.setHeartbeatEnabled(appContext, true)
                        MainActivity.scheduleNextExact30sAlarm(appContext)

                        val snapshot = LocationHelper.captureSnapshot(appContext, allowBalancedRefresh = true)
                        val deliveryStatus = LocationHelper.sendSmartBeat(
                            appContext,
                            "HEARTBEAT",
                            snapshot,
                            "SMS command SEND YOUR BEAT from $replyTarget"
                        )
                        val latVal = snapshot.lat
                        val lonVal = snapshot.lon
                        val coords = if (latVal != null && lonVal != null) {
                            String.format(Locale.US, "%.5f,%.5f", latVal, lonVal)
                        } else {
                            "NO_GPS"
                        }
                        val carrier = snapshot.carrierSummary
                        val simNums = snapshot.simNumbersSummary
                        val entry =
                            "[$timeStamp] CMD_SEND_YOUR_BEAT [From:$replyTarget | $coords | $carrier | $simNums | $deliveryStatus] (SMS_CMD)"
                        MainActivity.appendPersistedLog(appContext, entry)
                        MainActivity.emitEvent(entry, "SMS_CMD")

                        try {
                            val serviceIntent =
                                Intent(appContext, ProtectionForegroundService::class.java)
                            ContextCompat.startForegroundService(appContext, serviceIntent)
                        } catch (_: Exception) {
                        }
                    } finally {
                        pendingResult.finish()
                    }
                }
            }

            body.contains("SEND THE PHOTOFRONT") || body.contains("SEND PHOTOFRONT") -> {
                try {
                    FrontPhotoForegroundService.trigger(appContext, replyTarget, "SMS_CMD")
                    val entry = "[$timeStamp] CMD_SEND_THE_PHOTOFRONT [From:$replyTarget | SERVICE_STARTED] (SMS_CMD)"
                    MainActivity.appendPersistedLog(appContext, entry)
                    MainActivity.emitEvent(entry, "SMS_CMD")
                } catch (e: Exception) {
                    val errEntry = "[$timeStamp] CMD_PHOTOFRONT_ERR [${e.javaClass.simpleName}] (SMS_CMD)"
                    MainActivity.appendPersistedLog(appContext, errEntry)
                    MainActivity.emitEvent(errEntry, "SMS_CMD")
                }
            }

            body.contains("SIM STATUS") || body.contains("SEND SIM") -> {
                val pendingResult = goAsync()
                LocationHelper.ioExecutor.execute {
                    try {
                        val snapshot = LocationHelper.captureSnapshot(appContext)
                        val detailedSim = LocationHelper.getDetailedSimSummary(appContext)
                        val simBody = LocationHelper.buildSimStatusSmsBody(appContext, "SIM_STATUS", snapshot)
                        val sent = LocationHelper.sendSmsToNumber(appContext, replyTarget, simBody)
                        val dbStatus = LocationHelper.recordAndSyncEvent(
                            appContext,
                            "SIM_STATUS",
                            "SMS command from $replyTarget | $detailedSim",
                            snapshot
                        )
                        val smsStatus = if (sent) "SMS_SENT" else "SMS_SKIPPED"
                        val entry =
                            "[$timeStamp] CMD_SIM_STATUS [From:$replyTarget | $detailedSim | $smsStatus | $dbStatus] (SMS_CMD)"
                        MainActivity.appendPersistedLog(appContext, entry)
                        MainActivity.emitEvent(entry, "SMS_CMD")
                    } finally {
                        pendingResult.finish()
                    }
                }
            }
        }
    }
}