package com.chouaibe.callvault.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.TelephonyManager
import com.chouaibe.callvault.CallVaultApp
import com.chouaibe.callvault.model.CallDirection
import com.chouaibe.callvault.model.CallSource

/**
 * Forwards cellular PHONE_STATE events to the active CallMonitorService.
 * If Android's battery manager stopped CallMonitorService earlier, attempts a safe
 * guarded start on OFFHOOK so incoming/outgoing cellular calls are still captured.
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

        if (CallMonitorService.notifyCellularState(state, number)) {
            return
        }

        // Service was killed by OS — safely attempt fallback start/stop on call transitions
        when (state) {
            TelephonyManager.EXTRA_STATE_RINGING -> {
                lastFallbackNumber = number
                lastFallbackDir = CallDirection.INCOMING
            }
            TelephonyManager.EXTRA_STATE_OFFHOOK -> {
                val effectiveNum = number.ifBlank { lastFallbackNumber }
                val contact = ContactLookup.resolveName(context, effectiveNum)
                CallMonitorService.startRecording(
                    context = context,
                    source = CallSource.CELLULAR,
                    direction = lastFallbackDir ?: CallDirection.OUTGOING,
                    contactName = contact,
                    phoneNumber = effectiveNum
                )
            }
            TelephonyManager.EXTRA_STATE_IDLE -> {
                CallMonitorService.stopRecording(context)
                lastFallbackNumber = ""
                lastFallbackDir = null
            }
        }
    }

    companion object {
        @Volatile
        private var lastFallbackNumber: String = ""
        @Volatile
        private var lastFallbackDir: CallDirection? = null
    }
}
