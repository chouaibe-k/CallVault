package com.chouaibe.callvault.service

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CallLog
import androidx.core.content.ContextCompat
import com.chouaibe.callvault.model.CallDirection
import com.chouaibe.callvault.model.CallSource

data class ResolvedCallerInfo(
    val displayName: String,
    val phoneNumber: String,
    val direction: CallDirection?,
    val voipSource: CallSource? = null
)

object CallLogLookup {

    /**
     * Queries the device Call Log for the most recent call matching [callStartedAtMillis]
     * so both incoming and outgoing calls show the saved contact name OR the full phone number.
     * Also detects Android Telecom SELF_MANAGED VoIP entries (e.g., WhatsApp) if logged.
     */
    fun resolveLatestCellularCall(
        context: Context,
        callStartedAtMillis: Long,
        fallbackNumber: String = ""
    ): ResolvedCallerInfo? {
        val hasCallLog = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CALL_LOG
        ) == PackageManager.PERMISSION_GRANTED

        if (hasCallLog) {
            val fromLog = runCatching {
                val projection = arrayOf(
                    CallLog.Calls.NUMBER,
                    CallLog.Calls.CACHED_NAME,
                    CallLog.Calls.TYPE,
                    CallLog.Calls.DATE,
                    CallLog.Calls.PHONE_ACCOUNT_COMPONENT_NAME
                )
                context.contentResolver.query(
                    CallLog.Calls.CONTENT_URI,
                    projection,
                    null,
                    null,
                    "${CallLog.Calls.DATE} DESC"
                )?.use { cursor ->
                    var checked = 0
                    while (cursor.moveToNext() && checked < 5) {
                        checked++
                        val number = cursor.getString(0)?.trim().orEmpty()
                        val cachedName = cursor.getString(1)?.trim().orEmpty()
                        val type = cursor.getInt(2)
                        val dateMs = cursor.getLong(3)
                        val accountComponent = runCatching { cursor.getString(4)?.trim().orEmpty() }.getOrDefault("")

                        // Match calls within 3 minutes of our recorded start time
                        if (kotlin.math.abs(dateMs - callStartedAtMillis) <= 180_000L &&
                            (number.isNotBlank() || cachedName.isNotBlank())
                        ) {
                            val contactName = cachedName.ifBlank {
                                if (number.isNotBlank()) ContactLookup.resolveName(context, number) else ""
                            }.ifBlank { number }
                            val dir = when (type) {
                                CallLog.Calls.INCOMING_TYPE,
                                CallLog.Calls.MISSED_TYPE,
                                CallLog.Calls.REJECTED_TYPE -> CallDirection.INCOMING
                                CallLog.Calls.OUTGOING_TYPE -> CallDirection.OUTGOING
                                else -> null
                            }
                            val voipPkg = accountComponent.substringBefore('/').trim()
                            val detectedVoip = if (voipPkg.isNotBlank()) CallSource.fromPackage(voipPkg) else null
                            return@use ResolvedCallerInfo(
                                displayName = contactName,
                                phoneNumber = number,
                                direction = dir,
                                voipSource = detectedVoip
                            )
                        }
                    }
                    null
                }
            }.getOrNull()

            if (fromLog != null) return fromLog
        }

        val cleanFallback = fallbackNumber.trim()
        if (cleanFallback.isNotBlank()) {
            val resolved = ContactLookup.resolveName(context, cleanFallback)
            return ResolvedCallerInfo(
                displayName = resolved.ifBlank { cleanFallback },
                phoneNumber = cleanFallback,
                direction = null
            )
        }
        return null
    }
}
