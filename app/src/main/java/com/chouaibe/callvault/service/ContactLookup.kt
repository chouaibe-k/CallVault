package com.chouaibe.callvault.service

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import androidx.core.content.ContextCompat

object ContactLookup {
    fun resolveName(context: Context, phoneNumber: String?): String {
        val raw = phoneNumber?.trim().orEmpty()
        if (raw.isBlank()) return "Phone Call"
        val hasPerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm) return raw

        return runCatching {
            val uri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(raw)
            )
            context.contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0)?.takeIf { it.isNotBlank() } ?: raw
                } else {
                    raw
                }
            } ?: raw
        }.getOrDefault(raw)
    }

    fun resolvePhoneNumberByName(context: Context, displayName: String?): String {
        val raw = displayName?.trim().orEmpty()
        if (raw.length < 2) return ""
        val hasPerm = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm) return ""

        return runCatching {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.NUMBER,
                    ContactsContract.CommonDataKinds.Phone.NORMALIZED_NUMBER
                ),
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} = ? COLLATE NOCASE",
                arrayOf(raw),
                "${ContactsContract.CommonDataKinds.Phone.IS_SUPER_PRIMARY} DESC, ${ContactsContract.CommonDataKinds.Phone.IS_PRIMARY} DESC"
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val normalized = cursor.getString(1)?.trim().orEmpty()
                    val display = cursor.getString(0)?.trim().orEmpty()
                    normalized.ifBlank { display }
                } else {
                    ""
                }
            } ?: ""
        }.getOrDefault("")
    }
}
