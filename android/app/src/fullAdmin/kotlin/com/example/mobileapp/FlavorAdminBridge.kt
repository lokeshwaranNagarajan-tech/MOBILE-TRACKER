package com.example.mobileapp

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.telephony.SmsManager
import android.util.Base64
import androidx.core.content.ContextCompat
import com.antitheft.tracker.BuildConfig
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object FlavorAdminBridge {
    private const val EXTREME_OFFLINE_DELAY_MS = 20_000L
    private const val MAX_EXTREME_CHUNKS = 10
    private const val EXTREME_CHUNK_LEN = 125

    fun isAccessibilityEnabled(context: Context): Boolean {
        val expectedComponent = ComponentName(context, StatusBarBlockAccessibilityService::class.java)
        val enabledServices = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false

        return enabledServices.split(':').any { entry ->
            val parsed = ComponentName.unflattenFromString(entry)
            parsed != null && parsed == expectedComponent
        }
    }

    fun isNotificationListenerEnabled(context: Context): Boolean {
        val expectedComponent = ComponentName(context, CommandNotificationListener::class.java)
        val enabledListeners = Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners"
        ) ?: return false

        return enabledListeners.split(':').any { entry ->
            val parsed = ComponentName.unflattenFromString(entry)
            parsed != null && parsed == expectedComponent
        }
    }

    fun isDeviceAdminActive(context: Context): Boolean {
        return SentinelDeviceAdminReceiver.isActive(context)
    }

    fun buildAddDeviceAdminIntent(context: Context): Intent? {
        return Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
            putExtra(
                DevicePolicyManager.EXTRA_DEVICE_ADMIN,
                SentinelDeviceAdminReceiver.componentName(context)
            )
            putExtra(
                DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                "Allows Recovery Sentinel to lock the device immediately when Fake Shutdown is triggered."
            )
        }
    }

    fun startFakeShutdown(context: Context) {
        FakeShutdownActivity.start(context, FakeShutdownActivity.DEFAULT_DURATION_MS)
    }

    fun sendFakeShutdownOffBroadcast(context: Context) {
        val stopIntent = Intent(FakeShutdownActivity.ACTION_FAKE_SHUTDOWN_OFF).apply {
            setPackage(context.packageName)
        }
        context.sendBroadcast(stopIntent)
    }

    fun pollAndExecuteDeviceCommands(context: Context): Int {
        return DeviceCommandPoller.pollAndExecutePendingCommands(context)
    }

    fun ensureCommandSyncScheduled(context: Context) {
        DeviceCommandWorker.ensureScheduled(context)
    }

    fun startForegroundCommandPolling(context: Context) {
        DeviceCommandPoller.startForegroundPolling(context)
    }

    fun stopForegroundCommandPolling() {
        DeviceCommandPoller.stopForegroundPolling()
    }

    fun onInternetAvailable(context: Context) {
        DeviceCommandPoller.triggerDebouncedConnectivityPoll(context)
    }

    fun startLiveTracking(context: Context, cmdId: String = "REMOTE"): JSONObject {
        if (!BuildConfig.IS_FULL_ADMIN) {
            return JSONObject().apply {
                put("ok", false)
                put("command", "START_LIVE_TRACK")
                put("error", "FULL_ADMIN_ONLY")
            }
        }
        val appCtx = context.applicationContext
        MainActivity.setRemoteBeatTargetEnabled(appCtx, true)
        MainActivity.setHeartbeatEnabled(appCtx, true)
        MainActivity.scheduleNextExact30sAlarm(appCtx)

        var fgsStatus = "started"
        try {
            val serviceIntent = Intent(appCtx, ProtectionForegroundService::class.java)
            ContextCompat.startForegroundService(appCtx, serviceIntent)
        } catch (e: Exception) {
            fgsStatus = "alarm_30s_only_${e.javaClass.simpleName}"
        }

        val snap = LocationHelper.captureSnapshot(appCtx, allowBalancedRefresh = true)
        val dbStatus = LocationHelper.recordAndSyncEvent(
            context = appCtx,
            eventType = "HEARTBEAT",
            reason = "Remote web command START_LIVE_TRACK [$cmdId]",
            snapshot = snap
        )
        val mapsUrl = LocationHelper.formatLocationLink(snap)
        return JSONObject().apply {
            put("ok", true)
            put("command", "START_LIVE_TRACK")
            put("live_tracking", true)
            put("interval_seconds", 30)
            put("foreground_service", fgsStatus)
            if (snap.lat != null) put("lat", snap.lat) else put("lat", JSONObject.NULL)
            if (snap.lon != null) put("lon", snap.lon) else put("lon", JSONObject.NULL)
            put("maps_url", mapsUrl)
            put("db_status", dbStatus)
        }
    }

    fun stopLiveTracking(context: Context, cmdId: String = "REMOTE"): JSONObject {
        if (!BuildConfig.IS_FULL_ADMIN) {
            return JSONObject().apply {
                put("ok", false)
                put("command", "STOP_LIVE_TRACK")
                put("error", "FULL_ADMIN_ONLY")
            }
        }
        val appCtx = context.applicationContext
        MainActivity.setRemoteBeatTargetEnabled(appCtx, false)
        MainActivity.setHeartbeatEnabled(appCtx, false)
        MainActivity.cancelExact30sAlarm(appCtx)
        LocationHelper.cancelActiveLocationRequest()
        try {
            appCtx.stopService(Intent(appCtx, ProtectionForegroundService::class.java))
        } catch (_: Exception) {
        }
        val dbStatus = LocationHelper.recordAndSyncEvent(
            context = appCtx,
            eventType = "STOP_THE_BEAT",
            reason = "Remote web command STOP_LIVE_TRACK [$cmdId]"
        )
        return JSONObject().apply {
            put("ok", true)
            put("command", "STOP_LIVE_TRACK")
            put("live_tracking", false)
            put("db_status", dbStatus)
        }
    }

    fun sendSmsToNumber(
        context: Context,
        targetNumber: String,
        body: String
    ): Boolean {
        val smsGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.SEND_SMS
        ) == PackageManager.PERMISSION_GRANTED
        val formattedTarget = LocationHelper.formatForSms(targetNumber)
        if (!smsGranted || formattedTarget.isBlank()) {
            return false
        }

        val deviceId = LocationHelper.getOrCreateImmutableDeviceId(context)
        val boundEmail = LocationHelper.getLockedOwnerEmail(context)
        val idPrefix = "[ID:$deviceId] "
        val mailPrefix = if (boundEmail.isNotBlank() && !body.contains(boundEmail, ignoreCase = true)) {
            "[Mail:$boundEmail] "
        } else {
            ""
        }
        val taggedBody = if (body.contains(deviceId, ignoreCase = true)) {
            "$mailPrefix$body"
        } else {
            "$idPrefix$mailPrefix$body"
        }

        return try {
            val smsManager: SmsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            }
            val parts = smsManager.divideMessage(taggedBody)
            if (parts.size > 1) {
                smsManager.sendMultipartTextMessage(formattedTarget, null, parts, null, null)
            } else {
                smsManager.sendTextMessage(formattedTarget, null, taggedBody, null, null)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun buildTinyGrayscaleThumbnailBase64(photoFile: File): String? {
        if (!photoFile.exists()) return null
        var sampled: Bitmap? = null
        var scaled: Bitmap? = null
        var gray: Bitmap? = null
        return try {
            val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
            sampled = BitmapFactory.decodeFile(photoFile.absolutePath, opts) ?: return null
            scaled = Bitmap.createScaledBitmap(sampled, 64, 64, true)
            gray = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(gray)
            val paint = Paint().apply {
                colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
            }
            canvas.drawBitmap(scaled, 0f, 0f, paint)

            val maxB64Chars = MAX_EXTREME_CHUNKS * EXTREME_CHUNK_LEN
            val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                @Suppress("DEPRECATION")
                Bitmap.CompressFormat.WEBP
            }
            for (q in intArrayOf(35, 25, 16, 10)) {
                val baos = ByteArrayOutputStream()
                gray.compress(format, q, baos)
                val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                if (b64.length <= maxB64Chars) {
                    return b64
                }
            }
            null
        } catch (_: Exception) {
            null
        } finally {
            gray?.recycle()
            if (scaled != null && scaled !== sampled) scaled.recycle()
            sampled?.recycle()
        }
    }

    private fun sendExtremeOfflineChunks(
        context: Context,
        photoFile: File,
        targetNumber: String
    ): Int {
        val smsGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.SEND_SMS
        ) == PackageManager.PERMISSION_GRANTED
        if (!smsGranted) return 0

        val targets = if (targetNumber == "ALL_TRUSTED") {
            LocationHelper.getAllAlertNumbers(context)
        } else {
            val formatted = LocationHelper.formatForSms(targetNumber)
            if (formatted.isBlank()) emptyList() else listOf(formatted)
        }
        if (targets.isEmpty()) return 0

        val b64 = buildTinyGrayscaleThumbnailBase64(photoFile) ?: return 0
        val chunks = b64.chunked(EXTREME_CHUNK_LEN)
        if (chunks.isEmpty() || chunks.size > MAX_EXTREME_CHUNKS) return 0

        return try {
            val smsManager: SmsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                context.getSystemService(SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            }
            val total = chunks.size
            var sentTotal = 0
            for (target in targets) {
                chunks.forEachIndexed { idx, chunk ->
                    val msg = "PF:${idx + 1}/$total:$chunk"
                    smsManager.sendTextMessage(target, null, msg, null, null)
                }
                sentTotal += chunks.size
            }
            sentTotal
        } catch (_: Exception) {
            0
        }
    }

    fun scheduleExtremeOfflineFallback(
        context: Context,
        filePath: String,
        replyTarget: String
    ) {
        val appCtx = context.applicationContext
        Handler(Looper.getMainLooper()).postDelayed({
            LocationHelper.ioExecutor.execute {
                val shouldSend = LocationHelper.markPendingPhotoExtremeSentIfOffline(appCtx, filePath)
                if (shouldSend && MainActivity.isExtremeOfflinePhotoSmsEnabled(appCtx)) {
                    val sentChunks = sendExtremeOfflineChunks(appCtx, File(filePath), replyTarget)
                    val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
                    val entry =
                        "[$ts] PHOTO_FRONT_EXTREME_SMS [Chunks:$sentChunks | To:$replyTarget] (EXTREME_SMS)"
                    MainActivity.appendPersistedLog(appCtx, entry)
                    MainActivity.emitEvent(entry, "EXTREME_SMS")
                }
            }
        }, EXTREME_OFFLINE_DELAY_MS)
    }
}
