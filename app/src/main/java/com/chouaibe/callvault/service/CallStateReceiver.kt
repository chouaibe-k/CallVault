package com.chouaibe.callvault.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.TelephonyManager
import com.chouaibe.callvault.CallVaultApp
import com.chouaibe.callvault.model.CallDirection
import com.chouaibe.callvault.model.CallSource

class CallStateReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val app = context.applicationContext as? CallVaultApp ?: return
        val settings = app.repository.settings.value

        if (action == Intent.ACTION_BOOT_COMPLETED) {
            if (settings.autoRecordEnabled) {
                CallMonitorService.start(context)
            }
            return
        }

        if (action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        if (!settings.autoRecordEnabled || CallSource.CELLULAR !in settings.enabledSources) {
            return
        }

        val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        @Suppress("DEPRECATION")
        val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER).orEmpty()

        when (state) {
            TelephonyManager.EXTRA_STATE_RINGING -> {
                lastDirection = CallDirection.INCOMING
                if (number.isNotBlank()) {
                    lastNumber = number
                }
            }
            TelephonyManager.EXTRA_STATE_OFFHOOK -> {
                if (!isCellularCallActive) {
                    isCellularCallActive = true
                    val effectiveNumber = number.ifBlank { lastNumber }
                    val direction = lastDirection ?: CallDirection.OUTGOING
                    val contactName = ContactLookup.resolveName(context, effectiveNumber)
                    CallRecordingService.start(
                        context = context,
                        source = CallSource.CELLULAR,
                        direction = direction,
                        contactName = contactName,
                        phoneNumber = effectiveNumber
                    )
                }
            }
            TelephonyManager.EXTRA_STATE_IDLE -> {
                if (isCellularCallActive) {
                    isCellularCallActive = false
                    CallRecordingService.stop(context)
                }
                lastDirection = null
                lastNumber = ""
            }
        }
    }

    companion object {
        @Volatile
        private var isCellularCallActive = false
        @Volatile
        private var lastDirection: CallDirection? = null
        @Volatile
        private var lastNumber: String = ""
    }
}
