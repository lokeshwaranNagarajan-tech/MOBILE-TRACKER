package com.example.mobileapp

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.antitheft.tracker.BuildConfig
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ProtectionForegroundService : Service() {
    companion object {
        const val CHANNEL_ID = "antitheft_protection_channel"
        const val NOTIF_ID = 1001
        const val ACTION_TRIGGER_NOW = "com.antitheft.tracker.TRIGGER_NOW"
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val hasLoc = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !hasLoc) {
            stopSelf()
            return
        }
        try {
            startForeground(NOTIF_ID, buildNotification("Anti-Theft Active | Hybrid Tracking (Online + SMS)"))
        } catch (_: Exception) {
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!MainActivity.isHeartbeatEnabled(applicationContext)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_TRIGGER_NOW) {
            executeImmediateBeat("HEARTBEAT")
        }
        return START_NOT_STICKY
    }

    private fun executeImmediateBeat(tag: String) {
        val ctx = applicationContext
        LocationHelper.ioExecutor.execute {
            if (!MainActivity.isHeartbeatEnabled(ctx)) return@execute
            val snapshot = LocationHelper.captureSnapshot(ctx, allowBalancedRefresh = true)
            val deliveryStatus = LocationHelper.sendSmartBeat(ctx, tag, snapshot, "Immediate beat")

            val coords = if (snapshot.lat != null && snapshot.lon != null) {
                String.format(Locale.US, "%.5f,%.5f", snapshot.lat, snapshot.lon)
            } else {
                "NO_GPS"
            }

            val timeStamp = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
            val entry =
                "[$timeStamp] ${tag}_TICK [$coords | ${snapshot.carrierSummary} | ${snapshot.simNumbersSummary} | $deliveryStatus] (FG_NOW)"

            MainActivity.appendPersistedLog(ctx, entry)
            MainActivity.emitEvent(entry, "FG_NOW")
            if (BuildConfig.IS_FULL_ADMIN) {
                FlavorAdminBridge.pollAndExecuteDeviceCommands(ctx)
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Anti-Theft Protection",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(content: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Recovery Command Armed")
            .setContentText(content)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setOngoing(true)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        LocationHelper.cancelActiveLocationRequest()
        super.onDestroy()
    }
}