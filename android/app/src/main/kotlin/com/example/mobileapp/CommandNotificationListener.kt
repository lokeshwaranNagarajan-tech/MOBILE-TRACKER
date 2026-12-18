package com.example.mobileapp

import android.app.Notification
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class CommandNotificationListener : NotificationListenerService() {
    companion object {
        private val MESSAGING_PACKAGES = setOf(
            "com.google.android.apps.messaging", // Google Messages (RCS + SMS)
            "com.samsung.android.messaging"     // Samsung Messages (RCS + SMS)
        )
        private val mainHandler = Handler(Looper.getMainLooper())
        @Volatile
        private var lastHandledSignature = ""
        @Volatile
        private var lastHandledTimeMs = 0L
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName ?: return
        if (!MESSAGING_PACKAGES.contains(pkg)) return

        val extras = sbn.notification?.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
        val text = (bigText ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()).orEmpty()
            .replace(Regex("\\s+"), " ")
            .trim()
            .uppercase(Locale.US)

        if (text.isEmpty()) return

        // Avoid duplicate trigger if both SMS_RECEIVED and Notification fire together
        val signature = "$title|$text"
        val now = System.currentTimeMillis()
        if (signature == lastHandledSignature && (now - lastHandledTimeMs) < 4000L) {
            return
        }

        val appContext = applicationContext
        val timeStamp = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())

        // Strict authorization check BEFORE logging or acting on any notification
        val isAuthorized = LocationHelper.isCommandSender(appContext, title)
        if (!isAuthorized) return

        lastHandledSignature = signature
        lastHandledTimeMs = now

        val replyTarget = LocationHelper.formatForSms(title).ifBlank { "ALL_TRUSTED" }

        when {
            text.contains("FAKESHUTDOWN OFF") -> {
                MainActivity.setFakeShutdownOverlayRunning(appContext, false)
                MainActivity.setFakeShutdownUnlockRequired(appContext, true)
                val stopIntent = Intent(FakeShutdownActivity.ACTION_FAKE_SHUTDOWN_OFF).apply {
                    setPackage(appContext.packageName)
                }
                appContext.sendBroadcast(stopIntent)
                SentinelDeviceAdminReceiver.lockNowIfActive(appContext)

                LocationHelper.ioExecutor.execute {
                    val sent = LocationHelper.sendSmsToNumber(
                        appContext,
                        replyTarget,
                        "[FAKE_SHUTDOWN_OFF] Fake power-off screen closed; device lock & credential gate active."
                    )
                    val dbStatus = LocationHelper.recordAndSyncEvent(
                        appContext,
                        "FAKE_SHUTDOWN_OFF",
                        "RCS command from $replyTarget"
                    )
                    val entry = "[$timeStamp] RCS_CMD_FAKE_SHUTDOWN_OFF [From:$replyTarget | ${if (sent) "SMS_SENT" else "SMS_SKIPPED"} | $dbStatus] (FAKE_OFF)"
                    MainActivity.appendPersistedLog(appContext, entry)
                    MainActivity.emitEvent(entry, "FAKE_OFF")
                }
            }

            text.contains("FAKESHUTDOWN ON") -> {
                if (!MainActivity.isFakeShutdownActive(appContext)) {
                    LocationHelper.ioExecutor.execute {
                        val sent = LocationHelper.sendSmsToNumber(
                            appContext,
                            replyTarget,
                            "[FAKESHUTDOWN_DISARMED] Fake Shutdown is INACTIVE on device. Turn ON in Features to arm."
                        )
                        val dbStatus = LocationHelper.recordAndSyncEvent(
                            appContext,
                            "FAKESHUTDOWN_IGNORED",
                            "RCS FAKESHUTDOWN ON ignored while feature disarmed ($replyTarget)"
                        )
                        val entry =
                            "[$timeStamp] RCS_CMD_FAKESHUTDOWN_ON_IGNORED [From:$replyTarget | DISARMED | SMS:${if (sent) "SENT" else "SKIP"} | $dbStatus] (FAKE_OFF)"
                        MainActivity.appendPersistedLog(appContext, entry)
                        MainActivity.emitEvent(entry, "FAKE_OFF")
                    }
                    return
                }
                MainActivity.setFakeShutdownOverlayRunning(appContext, true)
                MainActivity.setFakeShutdownUnlockRequired(appContext, true)
                mainHandler.post {
                    try {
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
                            val sent = LocationHelper.sendSmsToNumber(
                                appContext,
                                replyTarget,
                                "[FAKESHUTDOWN_ON] Fake power-off screen active for 5 minutes."
                            )
                            val dbStatus = LocationHelper.recordAndSyncEvent(
                                appContext,
                                "FAKESHUTDOWN_ON",
                                "RCS command from $replyTarget"
                            )
                            val entry = "[$timeStamp] RCS_CMD_FAKESHUTDOWN_ON [From:$replyTarget | ${if (sent) "SMS_SENT" else "SMS_SKIPPED"} | $dbStatus] (FAKE_OFF)"
                            MainActivity.appendPersistedLog(appContext, entry)
                            MainActivity.emitEvent(entry, "FAKE_OFF")
                        }
                    } catch (e: Exception) {
                        val entry = "[$timeStamp] RCS_CMD_FAKESHUTDOWN_ON [ERR_${e.javaClass.simpleName}] (FAKE_OFF)"
                        MainActivity.appendPersistedLog(appContext, entry)
                        MainActivity.emitEvent(entry, "FAKE_OFF")
                    }
                }
            }

            text.contains("STOP THE BEAT") || text.contains("STOP YOUR BEAT") -> {
                LocationHelper.ioExecutor.execute {
                    MainActivity.setRemoteBeatTargetEnabled(appContext, false)
                    MainActivity.setHeartbeatEnabled(appContext, false)
                    MainActivity.cancelExact30sAlarm(appContext)
                    LocationHelper.cancelActiveLocationRequest()
                    appContext.stopService(Intent(appContext, ProtectionForegroundService::class.java))
                    val sent = LocationHelper.sendSmsToNumber(
                        appContext,
                        replyTarget,
                        "[BEAT_STOPPED] Stopped beat alerts."
                    )
                    val dbStatus = LocationHelper.recordAndSyncEvent(
                        appContext,
                        "STOP_THE_BEAT",
                        "RCS command from $replyTarget"
                    )
                    val entry = "[$timeStamp] RCS_CMD_STOP_BEAT [From:$replyTarget | ${if (sent) "SMS_SENT" else "SMS_SKIPPED"} | $dbStatus] (SMS_CMD)"
                    MainActivity.appendPersistedLog(appContext, entry)
                    MainActivity.emitEvent(entry, "SMS_CMD")
                }
            }

            text.contains("SEND YOUR BEAT") || text.contains("SEND YOU BEAT") -> {
                LocationHelper.ioExecutor.execute {
                    MainActivity.setRemoteBeatTargetEnabled(appContext, true)
                    MainActivity.setHeartbeatEnabled(appContext, true)
                    MainActivity.scheduleNextExact30sAlarm(appContext)
                    val snapshot = LocationHelper.captureSnapshot(appContext, allowBalancedRefresh = true)
                    val deliveryStatus = LocationHelper.sendSmartBeat(
                        appContext,
                        "HEARTBEAT",
                        snapshot,
                        "RCS command SEND YOUR BEAT from $replyTarget"
                    )
                    val entry = "[$timeStamp] RCS_CMD_SEND_BEAT [From:$replyTarget | $deliveryStatus] (SMS_CMD)"
                    MainActivity.appendPersistedLog(appContext, entry)
                    MainActivity.emitEvent(entry, "SMS_CMD")

                    try {
                        val serviceIntent = Intent(appContext, ProtectionForegroundService::class.java)
                        ContextCompat.startForegroundService(appContext, serviceIntent)
                    } catch (_: Exception) {
                    }
                }
            }

            text.contains("SEND THE PHOTOFRONT") || text.contains("SEND PHOTOFRONT") -> {
                try {
                    FrontPhotoForegroundService.trigger(appContext, replyTarget, "RCS_CMD")
                    val entry = "[$timeStamp] RCS_CMD_SEND_THE_PHOTOFRONT [From:$replyTarget | SERVICE_STARTED] (RCS_CMD)"
                    MainActivity.appendPersistedLog(appContext, entry)
                    MainActivity.emitEvent(entry, "RCS_CMD")
                } catch (e: Exception) {
                    val errEntry = "[$timeStamp] RCS_CMD_PHOTOFRONT_ERR [${e.javaClass.simpleName}] (RCS_CMD)"
                    MainActivity.appendPersistedLog(appContext, errEntry)
                    MainActivity.emitEvent(errEntry, "RCS_CMD")
                }
            }

            text.contains("SIM STATUS") || text.contains("SEND SIM") -> {
                LocationHelper.ioExecutor.execute {
                    val snapshot = LocationHelper.captureSnapshot(appContext)
                    val detailedSim = LocationHelper.getDetailedSimSummary(appContext)
                    val simBody = LocationHelper.buildSimStatusSmsBody(appContext, "SIM_STATUS", snapshot)
                    val sent = LocationHelper.sendSmsToNumber(appContext, replyTarget, simBody)
                    val dbStatus = LocationHelper.recordAndSyncEvent(
                        appContext,
                        "SIM_STATUS",
                        "RCS command from $replyTarget | $detailedSim",
                        snapshot
                    )
                    val entry =
                        "[$timeStamp] RCS_CMD_SIM_STATUS [From:$replyTarget | $detailedSim | ${if (sent) "SMS_SENT" else "SMS_SKIPPED"} | $dbStatus] (RCS_CMD)"
                    MainActivity.appendPersistedLog(appContext, entry)
                    MainActivity.emitEvent(entry, "RCS_CMD")
                }
            }
        }
    }
}