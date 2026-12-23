package com.chouaibe.callvault.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.TelephonyManager
import com.chouaibe.callvault.CallVaultApp
import com.chouaibe.callvault.model.CallSource

/**
 * Forwards cellular PHONE_STATE events directly into CallRecorderCoordinator
 * (which is already alive 24/7 inside CallVaultAccessibilityService or CallMonitorService).
 */
class CallStateReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val app = context.applicationContext as? CallVaultApp ?: return
        val settings = app.repository.settings.value

        if (action == Intent.ACTION_BOOT_COMPLETED) {
            if (settings.autoRecordEnabled) {
                runCatching { CallMonitorService.start(context) }
            }
            return
        }

        if (action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        if (!settings.autoRecordEnabled || CallSource.CELLULAR !in settings.enabledSources) return

        val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        @Suppress("DEPRECATION")
        val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER).orEmpty()

        // Ensure coordinator is attached (safe even from BroadcastReceiver!)
        if (!app.recorderCoordinator.isMonitoring.value) {
            app.recorderCoordinator.ensureMonitoring("PhoneState Receiver")
        }
        app.recorderCoordinator.onCellularStateFromReceiver(state, number)
    }
}
