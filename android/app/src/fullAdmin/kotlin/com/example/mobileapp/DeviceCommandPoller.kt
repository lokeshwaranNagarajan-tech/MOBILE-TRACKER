package com.example.mobileapp

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.antitheft.tracker.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object DeviceCommandPoller {
    private const val LOG_TAG = "SENTINEL_CMD"
    private const val SUPABASE_COMMANDS_TABLE = "device_commands"
    private const val FOREGROUND_POLL_INTERVAL_MS = 8_000L
    private const val CONNECTIVITY_POLL_COOLDOWN_MS = 10_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val commandPollLock = Any()
    private val inFlightIds = mutableSetOf<String>()
    private val foregroundPollingActive = AtomicBoolean(false)
    @Volatile
    private var lastPollErrorCode = 0
    @Volatile
    private var lastSkipReason = ""
    @Volatile
    private var lastLoggedHttpSummary = ""
    @Volatile
    private var loggedAnonHint = false
    @Volatile
    private var lastConnectivityPollElapsedMs = 0L
    @Volatile
    private var foregroundContext: Context? = null

    private fun logDiagnostic(
        context: Context,
        levelWarn: Boolean,
        msg: String,
        persistToAppLogs: Boolean = false
    ) {
        if (levelWarn) {
            Log.w(LOG_TAG, msg)
        } else {
            Log.i(LOG_TAG, msg)
        }
        if (persistToAppLogs) {
            val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
            val entry = "[$ts] $msg ($LOG_TAG)"
            MainActivity.appendPersistedLog(context, entry)
            MainActivity.emitEvent(entry, LOG_TAG)
        }
    }

    private val foregroundPollRunnable = object : Runnable {
        override fun run() {
            val ctx = foregroundContext
            if (!foregroundPollingActive.get() || ctx == null || !BuildConfig.IS_FULL_ADMIN) {
                return
            }
            LocationHelper.ioExecutor.execute {
                pollAndExecutePendingCommands(ctx)
            }
            mainHandler.postDelayed(this, FOREGROUND_POLL_INTERVAL_MS)
        }
    }

    fun startForegroundPolling(context: Context) {
        if (!BuildConfig.IS_FULL_ADMIN) return
        val appCtx = context.applicationContext
        foregroundContext = appCtx
        if (foregroundPollingActive.compareAndSet(false, true)) {
            Log.i(LOG_TAG, "CMD_POLLER_FOREGROUND_START [intervalMs=$FOREGROUND_POLL_INTERVAL_MS]")
            mainHandler.removeCallbacks(foregroundPollRunnable)
            mainHandler.post(foregroundPollRunnable)
        }
    }

    fun stopForegroundPolling() {
        if (foregroundPollingActive.compareAndSet(true, false)) {
            Log.i(LOG_TAG, "CMD_POLLER_FOREGROUND_STOP")
        }
        mainHandler.removeCallbacks(foregroundPollRunnable)
    }

    fun triggerDebouncedConnectivityPoll(context: Context) {
        if (!BuildConfig.IS_FULL_ADMIN) return
        val now = SystemClock.elapsedRealtime()
        if ((now - lastConnectivityPollElapsedMs) < CONNECTIVITY_POLL_COOLDOWN_MS) {
            return
        }
        lastConnectivityPollElapsedMs = now
        val appCtx = context.applicationContext
        LocationHelper.ioExecutor.execute {
            pollAndExecutePendingCommands(appCtx)
        }
    }

    fun pollAndExecutePendingCommands(context: Context): Int {
        if (!BuildConfig.IS_FULL_ADMIN) return 0
        val appCtx = context.applicationContext
        if (!LocationHelper.hasInternetCapability(appCtx)) {
            val persist = lastSkipReason != "NO_INTERNET"
            lastSkipReason = "NO_INTERNET"
            logDiagnostic(appCtx, true, "CMD_POLL_SKIP [reason=NO_INTERNET]", persistToAppLogs = persist)
            return 0
        }

        val ownerEmail = LocationHelper.getBoundEmail(appCtx)
            .ifBlank { MainActivity.resolvePrefs(appCtx).getString("bound_email", "") ?: "" }
            .ifBlank { LocationHelper.getLockedOwnerEmail(appCtx) }
            .trim()
            .lowercase(Locale.US)
        if (ownerEmail.isBlank()) {
            val persist = lastSkipReason != "UNBOUND_NO_EMAIL"
            lastSkipReason = "UNBOUND_NO_EMAIL"
            logDiagnostic(appCtx, true, "CMD_POLL_SKIP [reason=UNBOUND_NO_EMAIL]", persistToAppLogs = persist)
            return 0
        }

        val deviceId = LocationHelper.getOrCreateImmutableDeviceId(appCtx)
        if (deviceId.isBlank()) {
            val persist = lastSkipReason != "EMPTY_DEVICE_ID"
            lastSkipReason = "EMPTY_DEVICE_ID"
            logDiagnostic(appCtx, true, "CMD_POLL_SKIP [reason=EMPTY_DEVICE_ID]", persistToAppLogs = persist)
            return 0
        }
        lastSkipReason = ""

        val pendingRows: JSONArray = synchronized(commandPollLock) {
            val bearer = LocationHelper.getValidAuthAccessToken(appCtx)
            val hasJwt = bearer.split('.').size == 3
            val authState = if (hasJwt) "JWT_AUTHENTICATED" else "ANON_KEY_ONLY"
            logDiagnostic(
                appCtx,
                false,
                "CMD_POLL_START [device_id=$deviceId | bound_email=$ownerEmail | auth=$authState]",
                persistToAppLogs = false
            )
            val encodedDev = URLEncoder.encode(deviceId, "UTF-8")
            val encodedEmail = URLEncoder.encode(ownerEmail, "UTF-8")
            val query =
                "device_id=eq.$encodedDev&bound_email=eq.$encodedEmail&status=eq.PENDING&order=created_at.asc&limit=5"
            val (code, rows) = LocationHelper.querySupabaseRows(
                table = SUPABASE_COMMANDS_TABLE,
                queryParams = query,
                timeoutMs = 5500,
                bearerToken = bearer
            )
            if (code !in 200..299) {
                val persistErr = code != lastPollErrorCode
                logDiagnostic(
                    appCtx,
                    true,
                    "CMD_POLL_HTTP [status=$code | pending=0 | device_id=$deviceId | bound_email=$ownerEmail | auth=$authState]",
                    persistToAppLogs = persistErr
                )
                if (code != lastPollErrorCode) {
                    lastPollErrorCode = code
                    LocationHelper.logSupabaseFailure(
                        appCtx,
                        "device_commands_poll",
                        code,
                        if (code == 401 || code == 403) {
                            "Unauthorized/RLS blocked ($authState); verify OTP session or device_commands policy"
                        } else {
                            "Query failed"
                        }
                    )
                }
                return 0
            }
            lastPollErrorCode = 0
            val arr = rows ?: JSONArray()
            val pendingCount = arr.length()
            val summaryKey = "$code:$pendingCount:$authState:$ownerEmail"
            val persistHttp = (summaryKey != lastLoggedHttpSummary) || (pendingCount > 0)
            lastLoggedHttpSummary = summaryKey
            logDiagnostic(
                appCtx,
                false,
                "CMD_POLL_HTTP [status=$code | pending=$pendingCount | device_id=$deviceId | bound_email=$ownerEmail | auth=$authState]",
                persistToAppLogs = persistHttp
            )
            if (!hasJwt && !loggedAnonHint) {
                loggedAnonHint = true
                logDiagnostic(
                    appCtx,
                    true,
                    "CMD_AUTH_HINT [auth=ANON_KEY_ONLY | If RLS requires authenticated JWT, re-login via Email OTP]",
                    persistToAppLogs = true
                )
            } else if (hasJwt) {
                loggedAnonHint = false
            }
            arr
        }

        var executedCount = 0
        for (i in 0 until pendingRows.length()) {
            val row = pendingRows.optJSONObject(i) ?: continue
            val cmdId = extractRowId(row)
            val cmdName = row.optString("command", "").trim().uppercase(Locale.US)
            val payload = row.optJSONObject("payload")
            if (cmdId.isBlank() || cmdName.isBlank()) continue

            val claimedLocally = synchronized(commandPollLock) {
                if (inFlightIds.contains(cmdId)) {
                    false
                } else {
                    inFlightIds.add(cmdId)
                    true
                }
            }
            if (!claimedLocally) continue

            try {
                if (!claimCommandAsSent(appCtx, cmdId)) {
                    logDiagnostic(
                        appCtx,
                        true,
                        "CMD_CLAIM_SKIP [id=$cmdId | command=$cmdName]",
                        persistToAppLogs = false
                    )
                    continue
                }
                logDiagnostic(
                    appCtx,
                    false,
                    "CMD_CLAIM_SENT [id=$cmdId | command=$cmdName]",
                    persistToAppLogs = true
                )
                val (finalStatus, resultJson) = executeCommand(appCtx, cmdId, cmdName, payload)
                val patchCode = updateCommandFinalStatus(appCtx, cmdId, finalStatus, resultJson)
                val execEvent = if (finalStatus == "DONE") "CMD_EXEC_DONE" else "CMD_EXEC_FAILED"
                logDiagnostic(
                    appCtx,
                    finalStatus != "DONE",
                    "$execEvent [id=$cmdId | command=$cmdName | patch_http=$patchCode | result=${resultJson.toString().take(160)}]",
                    persistToAppLogs = true
                )
                executedCount++
            } finally {
                synchronized(commandPollLock) {
                    inFlightIds.remove(cmdId)
                }
            }
        }
        return executedCount
    }

    private fun extractRowId(row: JSONObject): String {
        val raw = row.opt("id") ?: return ""
        return raw.toString().trim().takeIf { it != "null" }.orEmpty()
    }

    private fun claimCommandAsSent(context: Context, cmdId: String): Boolean {
        val encodedId = URLEncoder.encode(cmdId, "UTF-8")
        val endpoint =
            "${LocationHelper.SUPABASE_URL.trimEnd('/')}/rest/v1/$SUPABASE_COMMANDS_TABLE?id=eq.$encodedId&status=eq.PENDING"
        val bearer = LocationHelper.getValidAuthAccessToken(context)
        val body = JSONObject().apply {
            put("status", "SENT")
        }
        val (code, respBody) = LocationHelper.executeSupabaseHttp(
            method = "PATCH",
            endpoint = endpoint,
            payload = body,
            bearerToken = bearer,
            preferHeader = "return=representation",
            timeoutMs = 5500
        )
        if (code !in 200..299 || respBody.isBlank()) {
            if (code !in 200..299) {
                LocationHelper.logSupabaseFailure(context, "device_commands_claim[$cmdId]", code, respBody)
            }
            return false
        }
        return try {
            val arr = JSONArray(respBody)
            arr.length() > 0
        } catch (_: Exception) {
            false
        }
    }

    private fun updateCommandFinalStatus(
        context: Context,
        cmdId: String,
        status: String,
        resultJson: JSONObject
    ): Int {
        val encodedId = URLEncoder.encode(cmdId, "UTF-8")
        val endpoint =
            "${LocationHelper.SUPABASE_URL.trimEnd('/')}/rest/v1/$SUPABASE_COMMANDS_TABLE?id=eq.$encodedId"
        val bearer = LocationHelper.getValidAuthAccessToken(context)
        val body = JSONObject().apply {
            put("status", status)
            put("executed_at", LocationHelper.currentIsoTimestamp())
            put("result", resultJson)
        }
        val (code, respBody) = LocationHelper.executeSupabaseHttp(
            method = "PATCH",
            endpoint = endpoint,
            payload = body,
            bearerToken = bearer,
            preferHeader = "return=minimal",
            timeoutMs = 5500
        )
        if (code !in 200..299) {
            LocationHelper.logSupabaseFailure(context, "device_commands_finish[$cmdId]", code, respBody)
        }
        return code
    }

    private fun executeCommand(
        context: Context,
        cmdId: String,
        command: String,
        payload: JSONObject?
    ): Pair<String, JSONObject> {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        return try {
            when (command) {
                "GET_BEAT" -> {
                    val snap = LocationHelper.captureSnapshot(context, allowBalancedRefresh = true)
                    val dbStatus = LocationHelper.recordAndSyncEvent(
                        context = context,
                        eventType = "REMOTE_BEAT",
                        reason = "Remote web command GET_BEAT [$cmdId]",
                        snapshot = snap
                    )
                    val mapsUrl = LocationHelper.formatLocationLink(snap)
                    val entry = "[$ts] WEB_CMD_GET_BEAT [$mapsUrl | ${snap.carrierSummary} | $dbStatus] (WEB_CMD)"
                    MainActivity.appendPersistedLog(context, entry)
                    MainActivity.emitEvent(entry, "WEB_CMD")

                    val res = JSONObject().apply {
                        put("ok", true)
                        put("command", command)
                        put("event_type", "REMOTE_BEAT")
                        if (snap.lat != null) put("lat", snap.lat) else put("lat", JSONObject.NULL)
                        if (snap.lon != null) put("lon", snap.lon) else put("lon", JSONObject.NULL)
                        put("maps_url", mapsUrl)
                        put("carrier", snap.carrierSummary)
                        put("db_status", dbStatus)
                    }
                    Pair("DONE", res)
                }

                "CAPTURE_PHOTO" -> {
                    val camGranted = ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.CAMERA
                    ) == PackageManager.PERMISSION_GRANTED
                    if (!camGranted) {
                        val entry = "[$ts] WEB_CMD_CAPTURE_PHOTO [NO_CAMERA_PERMISSION] (WEB_CMD)"
                        MainActivity.appendPersistedLog(context, entry)
                        MainActivity.emitEvent(entry, "WEB_CMD")
                        Pair(
                            "FAILED",
                            JSONObject().apply {
                                put("ok", false)
                                put("command", command)
                                put("error", "CAMERA_PERMISSION_DENIED")
                            }
                        )
                    } else {
                        try {
                            FrontPhotoForegroundService.trigger(context, "ALL_TRUSTED", "WEB_CMD")
                            val entry = "[$ts] WEB_CMD_CAPTURE_PHOTO [SERVICE_STARTED | Id:$cmdId] (WEB_CMD)"
                            MainActivity.appendPersistedLog(context, entry)
                            MainActivity.emitEvent(entry, "WEB_CMD")
                            Pair(
                                "DONE",
                                JSONObject().apply {
                                    put("ok", true)
                                    put("command", command)
                                    put("service", "FrontPhotoForegroundService")
                                    put("bucket", LocationHelper.SUPABASE_CAPTURE_BUCKET)
                                }
                            )
                        } catch (e: Exception) {
                            val errMsg = e.message ?: e.javaClass.simpleName
                            val entry = "[$ts] WEB_CMD_CAPTURE_PHOTO [ERR:$errMsg] (WEB_CMD)"
                            MainActivity.appendPersistedLog(context, entry)
                            MainActivity.emitEvent(entry, "WEB_CMD")
                            Pair(
                                "FAILED",
                                JSONObject().apply {
                                    put("ok", false)
                                    put("command", command)
                                    put("error", errMsg)
                                }
                            )
                        }
                    }
                }

                "LOCK_DEVICE" -> {
                    val locked = SentinelDeviceAdminReceiver.lockNowIfActive(context)
                    val dbStatus = LocationHelper.recordAndSyncEvent(
                        context = context,
                        eventType = "LOCK_DEVICE",
                        reason = if (locked) "Remote web command LOCK_DEVICE [$cmdId]" else "LOCK_DEVICE failed: Device Admin inactive"
                    )
                    val entry = "[$ts] WEB_CMD_LOCK_DEVICE [Locked:$locked | $dbStatus] (WEB_CMD)"
                    MainActivity.appendPersistedLog(context, entry)
                    MainActivity.emitEvent(entry, "WEB_CMD")
                    if (locked) {
                        Pair(
                            "DONE",
                            JSONObject().apply {
                                put("ok", true)
                                put("command", command)
                                put("locked", true)
                                put("db_status", dbStatus)
                            }
                        )
                    } else {
                        Pair(
                            "FAILED",
                            JSONObject().apply {
                                put("ok", false)
                                put("command", command)
                                put("locked", false)
                                put("error", "Device Admin is not active")
                            }
                        )
                    }
                }

                "FAKE_SHUTDOWN_ON" -> {
                    val latch = CountDownLatch(1)
                    var launchErr: String? = null
                    mainHandler.post {
                        try {
                            MainActivity.setFakeShutdownActive(context, true)
                            MainActivity.setFakeShutdownOverlayRunning(context, true)
                            MainActivity.setFakeShutdownUnlockRequired(context, true)
                            FlavorAdminBridge.startFakeShutdown(context)
                        } catch (e: Exception) {
                            launchErr = e.message ?: e.javaClass.simpleName
                        } finally {
                            latch.countDown()
                        }
                    }
                    latch.await(3, TimeUnit.SECONDS)

                    if (launchErr != null) {
                        val entry = "[$ts] WEB_CMD_FAKE_SHUTDOWN_ON [ERR:$launchErr] (WEB_CMD)"
                        MainActivity.appendPersistedLog(context, entry)
                        MainActivity.emitEvent(entry, "WEB_CMD")
                        Pair(
                            "FAILED",
                            JSONObject().apply {
                                put("ok", false)
                                put("command", command)
                                put("error", launchErr)
                            }
                        )
                    } else {
                        val dbStatus = LocationHelper.recordAndSyncEvent(
                            context = context,
                            eventType = "FAKESHUTDOWN_ON",
                            reason = "Remote web command FAKE_SHUTDOWN_ON [$cmdId]"
                        )
                        val entry = "[$ts] WEB_CMD_FAKE_SHUTDOWN_ON [5MIN | $dbStatus] (WEB_CMD)"
                        MainActivity.appendPersistedLog(context, entry)
                        MainActivity.emitEvent(entry, "WEB_CMD")
                        Pair(
                            "DONE",
                            JSONObject().apply {
                                put("ok", true)
                                put("command", command)
                                put("duration_ms", FakeShutdownActivity.DEFAULT_DURATION_MS)
                                put("db_status", dbStatus)
                            }
                        )
                    }
                }

                "FAKE_SHUTDOWN_OFF" -> {
                    MainActivity.setFakeShutdownOverlayRunning(context, false)
                    MainActivity.setFakeShutdownUnlockRequired(context, true)
                    FlavorAdminBridge.sendFakeShutdownOffBroadcast(context)
                    val locked = SentinelDeviceAdminReceiver.lockNowIfActive(context)
                    val dbStatus = LocationHelper.recordAndSyncEvent(
                        context = context,
                        eventType = "FAKE_SHUTDOWN_OFF",
                        reason = "Remote web command FAKE_SHUTDOWN_OFF [$cmdId]"
                    )
                    val entry = "[$ts] WEB_CMD_FAKE_SHUTDOWN_OFF [Locked:$locked | $dbStatus] (WEB_CMD)"
                    MainActivity.appendPersistedLog(context, entry)
                    MainActivity.emitEvent(entry, "WEB_CMD")
                    Pair(
                        "DONE",
                        JSONObject().apply {
                            put("ok", true)
                            put("command", command)
                            put("dismissed", true)
                            put("locked", locked)
                            put("db_status", dbStatus)
                        }
                    )
                }

                "START_LIVE_TRACK" -> {
                    val res = FlavorAdminBridge.startLiveTracking(context, cmdId)
                    val ok = res.optBoolean("ok", false)
                    logDiagnostic(
                        context,
                        !ok,
                        "LIVE_TRACK_START [id=$cmdId | ok=$ok | interval=30s | fgs=${res.optString("foreground_service")} | db=${res.optString("db_status")}]",
                        persistToAppLogs = true
                    )
                    Pair(if (ok) "DONE" else "FAILED", res)
                }

                "STOP_LIVE_TRACK" -> {
                    val res = FlavorAdminBridge.stopLiveTracking(context, cmdId)
                    val ok = res.optBoolean("ok", false)
                    logDiagnostic(
                        context,
                        !ok,
                        "LIVE_TRACK_STOP [id=$cmdId | ok=$ok | live_tracking=false | db=${res.optString("db_status")}]",
                        persistToAppLogs = true
                    )
                    Pair(if (ok) "DONE" else "FAILED", res)
                }

                else -> {
                    val entry = "[$ts] WEB_CMD_UNKNOWN [$command | Id:$cmdId] (WEB_CMD)"
                    MainActivity.appendPersistedLog(context, entry)
                    MainActivity.emitEvent(entry, "WEB_CMD")
                    Pair(
                        "FAILED",
                        JSONObject().apply {
                            put("ok", false)
                            put("command", command)
                            put("error", "Unsupported command: $command")
                            if (payload != null) put("payload_keys", payload.length())
                        }
                    )
                }
            }
        } catch (e: Exception) {
            val errMsg = e.message ?: e.javaClass.simpleName
            val entry = "[$ts] WEB_CMD_ERR [$command | $errMsg] (WEB_CMD)"
            MainActivity.appendPersistedLog(context, entry)
            MainActivity.emitEvent(entry, "WEB_CMD")
            Pair(
                "FAILED",
                JSONObject().apply {
                    put("ok", false)
                    put("command", command)
                    put("error", errMsg)
                }
            )
        }
    }
}
