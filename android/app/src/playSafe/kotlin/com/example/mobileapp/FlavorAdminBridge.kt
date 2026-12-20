package com.example.mobileapp

import android.content.Context
import android.content.Intent

object FlavorAdminBridge {
    fun isAccessibilityEnabled(context: Context): Boolean = false

    fun isNotificationListenerEnabled(context: Context): Boolean = false

    fun isDeviceAdminActive(context: Context): Boolean = false

    fun buildAddDeviceAdminIntent(context: Context): Intent? = null

    fun startFakeShutdown(context: Context) {
        // No-op in playSafe flavor
    }

    fun sendFakeShutdownOffBroadcast(context: Context) {
        // No-op in playSafe flavor
    }

    fun pollAndExecuteDeviceCommands(context: Context): Int = 0

    fun ensureCommandSyncScheduled(context: Context) {
        // No-op in playSafe flavor
    }

    fun startForegroundCommandPolling(context: Context) {
        // No-op in playSafe flavor
    }

    fun stopForegroundCommandPolling() {
        // No-op in playSafe flavor
    }

    fun onInternetAvailable(context: Context) {
        // No-op in playSafe flavor
    }

    fun sendSmsToNumber(
        context: Context,
        targetNumber: String,
        body: String
    ): Boolean = false

    fun scheduleExtremeOfflineFallback(
        context: Context,
        filePath: String,
        replyTarget: String
    ) {
        // No-op in playSafe flavor
    }
}
