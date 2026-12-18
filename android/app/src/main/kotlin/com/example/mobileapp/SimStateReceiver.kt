package com.example.mobileapp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SimStateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != "android.intent.action.SIM_STATE_CHANGED" &&
            action != "android.telephony.action.SIM_CARD_STATE_CHANGED" &&
            action != "android.telephony.action.SIM_APPLICATION_STATE_CHANGED"
        ) {
            return
        }

        val appContext = context.applicationContext
        val simStateExtra = intent.getStringExtra("ss") ?: "STATE_CHANGED"
        val prefs = MainActivity.resolvePrefs(appContext)
        val lastState = prefs.getString("last_sim_signature", "") ?: ""

        val pendingResult = goAsync()
        LocationHelper.ioExecutor.execute {
            try {
                val snapshot = LocationHelper.captureSnapshot(appContext)
                val detailedSim = LocationHelper.getDetailedSimSummary(appContext)
                val signature =
                    "$simStateExtra|${snapshot.activeSimCount}|$detailedSim"

                if (signature == lastState) {
                    return@execute
                }
                if (!LocationHelper.shouldSendAutoSimAlert(appContext, signature)) {
                    prefs.edit().putString("last_sim_signature", signature).apply()
                    return@execute
                }
                prefs.edit().putString("last_sim_signature", signature).apply()

                val (sentCount, dbStatus) = LocationHelper.dispatchSimStatusAlert(
                    context = appContext,
                    eventType = "SIM_CHANGE",
                    reasonPrefix = "SIM state: $simStateExtra | ActiveSIMs:${snapshot.activeSimCount}",
                    snapshot = snapshot
                )

                val timeStamp = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
                val status = if (sentCount > 0) "SMS_SENT($sentCount)" else "SMS_QUEUED_OR_SKIPPED"
                val entry =
                    "[$timeStamp] SIM_CHANGE [$simStateExtra | $detailedSim | $status | $dbStatus] (SIM_RX)"
                MainActivity.appendPersistedLog(appContext, entry)
                MainActivity.emitEvent(entry, "SIM_RX")
            } finally {
                pendingResult.finish()
            }
        }
    }
}
