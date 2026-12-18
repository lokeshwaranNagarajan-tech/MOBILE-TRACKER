package com.example.mobileapp

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent

class SentinelDeviceAdminReceiver : DeviceAdminReceiver() {
    companion object {
        fun componentName(context: Context): ComponentName {
            return ComponentName(
                context.applicationContext,
                SentinelDeviceAdminReceiver::class.java
            )
        }

        fun isActive(context: Context): Boolean {
            return try {
                val appCtx = context.applicationContext
                val dpm = appCtx.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
                    ?: return false
                dpm.isAdminActive(componentName(appCtx))
            } catch (_: Exception) {
                false
            }
        }

        fun lockNowIfActive(context: Context): Boolean {
            return try {
                val appCtx = context.applicationContext
                val dpm = appCtx.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
                    ?: return false
                if (dpm.isAdminActive(componentName(appCtx))) {
                    dpm.lockNow()
                    true
                } else {
                    false
                }
            } catch (_: SecurityException) {
                false
            } catch (_: Exception) {
                false
            }
        }
    }

    override fun onEnabled(context: Context, intent: Intent) {
        super.onEnabled(context, intent)
        val entry = "[${System.currentTimeMillis()}] Device Admin lock enabled"
        MainActivity.appendPersistedLog(context.applicationContext, entry)
        MainActivity.emitEvent(entry, "ADMIN")
    }

    override fun onDisabled(context: Context, intent: Intent) {
        super.onDisabled(context, intent)
        val entry = "[${System.currentTimeMillis()}] Device Admin lock disabled"
        MainActivity.appendPersistedLog(context.applicationContext, entry)
        MainActivity.emitEvent(entry, "ADMIN")
    }
}
