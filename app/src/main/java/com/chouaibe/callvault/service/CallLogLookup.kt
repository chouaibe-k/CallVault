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
    val voipSource: CallSource? = null,
    val durationSeconds: Long = -1L,
    val callLogType: Int = -1
)

object CallLogLookup {

    /**
     * Queries the device Call Log for the most recent call matching [callStartedAtMillis]
     * so both incoming and outgoing calls show the saved contact name OR the full phone number,
     * plus exact answered [ResolvedCallerInfo.durationSeconds] (0 = unanswered/missed/rejected).
     * Also detects Android Telecom SELF_MANAGED VoIP entries (e.g., WhatsApp) if logged.
     */
    fun resolveLatestCellularCall(
        context: Context,
        callStartedAtMillis: Long,
        fallbackNumber: String = "",
        expectedVoipSource: CallSource? = null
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
                    CallLog.Calls.PHONE_ACCOUNT_COMPONENT_NAME,
                    CallLog.Calls.DURATION
                )
                context.contentResolver.query(
                    CallLog.Calls.CONTENT_URI,
                    projection,
                    null,
                    null,
                    "${CallLog.Calls.DATE} DESC"
                )?.use { cursor ->
                    var checked = 0
                    while (cursor.moveToNext() && checked < 6) {
                        checked++
                        val number = cursor.getString(0)?.trim().orEmpty()
                        val cachedName = cursor.getString(1)?.trim().orEmpty()
                        val type = cursor.getInt(2)
                        val dateMs = cursor.getLong(3)
                        val accountComponent = runCatching { cursor.getString(4)?.trim().orEmpty() }.getOrDefault("")
                        val durationSec = runCatching { cursor.getLong(5) }.getOrDefault(-1L)

                        val voipPkg = accountComponent.substringBefore('/').trim()
                        val detectedVoip = if (voipPkg.isNotBlank()) CallSource.fromPackage(voipPkg) else null

                        if (expectedVoipSource != null && detectedVoip != expectedVoipSource) {
                            continue
                        }

                        // Match calls within 3 minutes of our recorded start time
                        if (kotlin.math.abs(dateMs - callStartedAtMillis) <= 180_000L &&
                            (number.isNotBlank() || cachedName.isNotBlank() || expectedVoipSource != null)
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
                            return@use ResolvedCallerInfo(
                                displayName = contactName,
                                phoneNumber = number,
                                direction = dir,
                                voipSource = detectedVoip,
                                durationSeconds = durationSec,
                                callLogType = type
                            )
                        }
                    }
                    null
                }
            }.getOrNull()

            if (fromLog != null) return fromLog
        }

        if (expectedVoipSource != null) return null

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
