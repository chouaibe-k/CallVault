package com.chouaibe.callvault.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.TelephonyManager
import com.chouaibe.callvault.CallVaultApp

/**
 * Safely forwards cellular PHONE_STATE events to the already-running CallMonitorService
 * without ever launching a new foreground microphone service from the background
 * (which causes ForegroundServiceStartNotAllowedException on Android 14–16).
 */
class CallStateReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val app = context.applicationContext as? CallVaultApp ?: return
        val settings = app.repository.settings.value

        if (action == Intent.ACTION_BOOT_COMPLETED) {
            // Note: Android 14+ restricts starting microphone FGS from BOOT_COMPLETED;
            // safely no-op if OS blocks it without crashing.
            if (settings.autoRecordEnabled) {
                runCatching { CallMonitorService.start(context) }
            }
            return
        }

        if (action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        @Suppress("DEPRECATION")
        val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER).orEmpty()

        // Forward straight into the active in-memory CallMonitorService (zero FGS crash risk)
        CallMonitorService.notifyCellularState(state, number)
    }
}
