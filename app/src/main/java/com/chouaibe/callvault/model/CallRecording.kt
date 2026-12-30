package com.chouaibe.callvault.model

import android.media.MediaRecorder
import org.json.JSONArray
import org.json.JSONObject

enum class CallSource(
    val displayName: String,
    val packageNames: List<String>,
    val accentHex: Long,
    val isVoip: Boolean
) {
    CELLULAR("Normal Call", listOf("com.android.dialer", "com.google.android.dialer", "com.samsung.android.dialer"), 0xFF10B981, false),
    WHATSAPP("WhatsApp Call", listOf("com.whatsapp"), 0xFF25D366, true),
    WHATSAPP_BUSINESS("WhatsApp Business", listOf("com.whatsapp.w4b"), 0xFF00A884, true),
    TELEGRAM("Telegram Call", listOf("org.telegram.messenger", "org.telegram.messenger.web", "org.thunderdog.challegram"), 0xFF229ED9, true),
    SIGNAL("Signal Call", listOf("org.thoughtcrime.securesms"), 0xFF3A76F0, true),
    MESSENGER("Messenger Call", listOf("com.facebook.orca", "com.facebook.mlite"), 0xFF0084FF, true),
    VIBER("Viber Call", listOf("com.viber.voip"), 0xFF7360F2, true),
    TEAMS("Teams Call", listOf("com.microsoft.teams"), 0xFF6264A7, true),
    ZOOM("Zoom Call", listOf("us.zoom.videomeetings"), 0xFF2D8CFF, true),
    MEET("Google Meet", listOf("com.google.android.apps.tachyon", "com.google.android.apps.meetings"), 0xFF00AC47, true),
    DISCORD("Discord Call", listOf("com.discord"), 0xFF5865F2, true),
    LINE("LINE Call", listOf("jp.naver.line.android"), 0xFF06C755, true),
    OTHER_VOIP(
        "Other VoIP Call",
        listOf(
            "com.instagram.android",
            "com.imo.android.imoim",
            "im.thebot.messenger",
            "com.skype.raider",
            "com.Slack",
            "com.tencent.mm"
        ),
        0xFF38BDF8,
        true
    ),
    MANUAL("Manual Recording", emptyList(), 0xFFF59E0B, false);

    companion object {
        fun fromPackage(pkg: String): CallSource? =
            entries.firstOrNull { it.isVoip && pkg in it.packageNames }

        fun fromNameSafe(name: String?): CallSource =
            entries.firstOrNull { it.name == name } ?: CELLULAR
    }
}

enum class CallDirection(val label: String) {
    INCOMING("Incoming"),
    OUTGOING("Outgoing"),
    MANUAL("Manual");

    companion object {
        fun fromNameSafe(name: String?): CallDirection =
            entries.firstOrNull { it.name == name } ?: INCOMING
    }
}

enum class SyncStatus(val label: String) {
    LOCAL_ONLY("Local Only"),
    QUEUED("Queued"),
    UPLOADING("Uploading…"),
    SYNCED("Backed Up"),
    FAILED("Sync Failed");

    companion object {
        fun fromNameSafe(name: String?): SyncStatus =
            entries.firstOrNull { it.name == name } ?: LOCAL_ONLY
    }
}

enum class AudioFormatOption(
    val displayName: String,
    val extension: String,
    val mimeType: String,
    val description: String
) {
    M4A_AAC("M4A (AAC)", "m4a", "audio/mp4", "Compact & universal — ideal for WhatsApp sharing & Google Drive"),
    WAV_PCM("WAV (PCM)", "wav", "audio/wav", "Lossless uncompressed studio clarity (larger files)");

    companion object {
        fun fromNameSafe(name: String?): AudioFormatOption =
            entries.firstOrNull { it.name == name } ?: WAV_PCM
    }
}

enum class AudioSourceOption(
    val displayName: String,
    val androidSource: Int,
    val description: String
) {
    UNPROCESSED(
        "Unprocessed Raw Audio (Recommended)",
        MediaRecorder.AudioSource.UNPROCESSED,
        "Zero Qualcomm voice DSP — prevents cellular speakerphone OFF mute bug"
    ),
    CAMCORDER(
        "Top Mic (Camcorder)",
        MediaRecorder.AudioSource.CAMCORDER,
        "Uses secondary top mic — completely avoids handset voice-call mic conflict"
    ),
    MIC(
        "Standard Microphone",
        MediaRecorder.AudioSource.MIC,
        "Clean fallback when Unprocessed/Camcorder is unavailable on OEM ROMs"
    ),
    VOICE_RECOGNITION(
        "Voice Recognition",
        MediaRecorder.AudioSource.VOICE_RECOGNITION,
        "Legacy Android 10–14 source (may mute earpiece after speaker OFF on Motorola)"
    ),
    VOICE_COMMUNICATION(
        "Voice Communication",
        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
        "Best for some VoIP apps; avoid on cellular if speaker toggle mutes audio"
    ),
    VOICE_CALL(
        "System Voice Call (OEM / Root)",
        MediaRecorder.AudioSource.VOICE_CALL,
        "Direct uplink+downlink tap on supported or rooted devices"
    );

    companion object {
        fun fromNameSafe(name: String?): AudioSourceOption =
            entries.firstOrNull { it.name == name } ?: VOICE_RECOGNITION
    }
}

enum class DriveConnectionMode(val displayName: String) {
    NONE("Not Connected"),
    GOOGLE_PLAY_SIGNIN("Google Drive"),
    APPS_SCRIPT_BRIDGE("Google Drive Bridge"),
    GOOGLE_OAUTH_PKCE("Google Drive OAuth"),
    SYNC_FOLDER("Sync Folder (Any Cloud)"),
    WEBDAV_CLOUD("WebDAV Cloud"),
    TELEGRAM_CLOUD("Telegram Cloud");

    companion object {
        fun fromNameSafe(name: String?): DriveConnectionMode =
            entries.firstOrNull { it.name == name } ?: NONE
    }
}

data class CallRecording(
    val id: String,
    val contactName: String,
    val phoneNumber: String = "",
    val source: CallSource,
    val direction: CallDirection,
    val filePath: String,
    val fileName: String,
    val format: AudioFormatOption,
    val startedAtMillis: Long,
    val durationMillis: Long,
    val fileSizeBytes: Long,
    val starred: Boolean = false,
    val notes: String = "",
    val waveform: List<Float> = emptyList(),
    val syncStatus: SyncStatus = SyncStatus.LOCAL_ONLY,
    val driveFileId: String? = null,
    val driveWebUrl: String? = null,
    val lastSyncError: String? = null,
    val speakerGuardHandoffs: Int = 0
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("contactName", contactName)
        put("phoneNumber", phoneNumber)
        put("source", source.name)
        put("direction", direction.name)
        put("filePath", filePath)
        put("fileName", fileName)
        put("format", format.name)
        put("startedAtMillis", startedAtMillis)
        put("durationMillis", durationMillis)
        put("fileSizeBytes", fileSizeBytes)
        put("starred", starred)
        put("notes", notes)
        put("waveform", JSONArray(waveform.map { it.toDouble() }))
        put("syncStatus", syncStatus.name)
        put("driveFileId", driveFileId ?: JSONObject.NULL)
        put("driveWebUrl", driveWebUrl ?: JSONObject.NULL)
        put("lastSyncError", lastSyncError ?: JSONObject.NULL)
        put("speakerGuardHandoffs", speakerGuardHandoffs)
    }

    fun buildCanonicalFileName(
        timeZone: java.util.TimeZone = java.util.TimeZone.getDefault()
    ): String {
        val ext = format.extension.ifBlank { "wav" }
        val base = buildCanonicalBaseName(
            startedAtMillis = startedAtMillis,
            contactName = contactName,
            phoneNumber = phoneNumber,
            source = source,
            timeZone = timeZone
        )
        return "$base.$ext"
    }

    companion object {
        private val GENERIC_CALLER_NAMES = setOf(
            "normal call",
            "phone call",
            "unknown",
            "unknown caller",
            "private number",
            "private",
            "withheld",
            "voip call",
            "whatsapp",
            "whatsapp call",
            "whatsapp business",
            "telegram",
            "telegram call",
            "signal",
            "messenger",
            "viber",
            "teams",
            "zoom",
            "google meet",
            "discord",
            "line",
            "instagram",
            "imo",
            "botim",
            "skype",
            "slack",
            "wechat"
        )

        fun buildCanonicalBaseName(
            startedAtMillis: Long,
            contactName: String,
            phoneNumber: String,
            source: CallSource,
            timeZone: java.util.TimeZone = java.util.TimeZone.getDefault()
        ): String {
            val sdf = java.text.SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", java.util.Locale.US).apply {
                this.timeZone = timeZone
            }
            val dateStamp = sdf.format(java.util.Date(startedAtMillis))

            val cleanName = sanitizeFileSegment(contactName, maxLen = 44)
            val cleanNumber = sanitizePhoneForFileName(phoneNumber)

            val nameIsGeneric = cleanName.isBlank() ||
                cleanName.lowercase(java.util.Locale.US) in GENERIC_CALLER_NAMES ||
                cleanName.equals(source.displayName, ignoreCase = true)

            val nameDigits = digitsOnly(cleanName)
            val numberDigits = digitsOnly(cleanNumber)
            val nameMatchesNumber = nameDigits.length >= 6 && numberDigits.length >= 6 && (
                nameDigits == numberDigits ||
                    nameDigits.endsWith(numberDigits) ||
                    numberDigits.endsWith(nameDigits)
                )

            val parts = mutableListOf(dateStamp)
            if (!nameIsGeneric && !nameMatchesNumber) {
                parts.add(cleanName)
            }
            if (cleanNumber.isNotBlank()) {
                parts.add(cleanNumber)
            } else if (nameIsGeneric) {
                parts.add(if (source == CallSource.MANUAL) "Voice Note" else "Private Number")
            }

            val typeLabel = sanitizeFileSegment(source.displayName, maxLen = 24)
            return "${parts.joinToString(" - ")} ($typeLabel)"
        }

        private fun sanitizeFileSegment(raw: String, maxLen: Int): String =
            raw.replace(Regex("[/\\\\:*?\"<>|\\p{Cntrl}]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
                .trim('.', ' ', '-')
                .take(maxLen)
                .trim()

        private fun sanitizePhoneForFileName(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isBlank()) return ""
            val hasPlus = trimmed.startsWith("+")
            val digits = digitsOnly(trimmed)
            if (digits.length < 3) return ""
            return if (hasPlus) "+$digits" else digits
        }

        private fun digitsOnly(raw: String): String =
            raw.filter { it.isDigit() }

        fun fromJson(obj: JSONObject): CallRecording {
            val wfArray = obj.optJSONArray("waveform")
            val wf = mutableListOf<Float>()
            if (wfArray != null) {
                for (i in 0 until wfArray.length()) {
                    wf.add(wfArray.optDouble(i, 0.15).toFloat().coerceIn(0.05f, 1f))
                }
            }
            return CallRecording(
                id = obj.getString("id"),
                contactName = obj.optString("contactName", "Unknown Caller"),
                phoneNumber = obj.optString("phoneNumber", ""),
                source = CallSource.fromNameSafe(obj.optString("source")),
                direction = CallDirection.fromNameSafe(obj.optString("direction")),
                filePath = obj.getString("filePath"),
                fileName = obj.optString("fileName", "recording.m4a"),
                format = AudioFormatOption.fromNameSafe(obj.optString("format")),
                startedAtMillis = obj.optLong("startedAtMillis", System.currentTimeMillis()),
                durationMillis = obj.optLong("durationMillis", 0L),
                fileSizeBytes = obj.optLong("fileSizeBytes", 0L),
                starred = obj.optBoolean("starred", false),
                notes = obj.optString("notes", ""),
                waveform = wf,
                syncStatus = SyncStatus.fromNameSafe(obj.optString("syncStatus")),
                driveFileId = obj.optString("driveFileId").takeIf { it.isNotBlank() && it != "null" },
                driveWebUrl = obj.optString("driveWebUrl").takeIf { it.isNotBlank() && it != "null" },
                lastSyncError = obj.optString("lastSyncError").takeIf { it.isNotBlank() && it != "null" },
                speakerGuardHandoffs = obj.optInt("speakerGuardHandoffs", 0)
            )
        }
    }
}

data class AppSettings(
    val autoRecordEnabled: Boolean = true,
    val onlySaveAnsweredCalls: Boolean = true,
    val safeSpeakerToggleGuard: Boolean = true,
    val pauseOnCellularSpeaker: Boolean = true,
    val stopAfterSpeakerOff: Boolean = true,
    val speakerSettleDelayMs: Int = 900,
    val cellularAudioSource: AudioSourceOption = AudioSourceOption.VOICE_RECOGNITION,
    val voipAudioSource: AudioSourceOption = AudioSourceOption.VOICE_RECOGNITION,
    val audioFormat: AudioFormatOption = AudioFormatOption.WAV_PCM,
    val sampleRateHz: Int = 48000,
    val aacBitrateBps: Int = 64000,
    val gainBoost: Float = 1.1f,
    val enabledSources: Set<CallSource> = setOf(
        CallSource.CELLULAR,
        CallSource.WHATSAPP,
        CallSource.WHATSAPP_BUSINESS,
        CallSource.TELEGRAM,
        CallSource.SIGNAL,
        CallSource.MESSENGER,
        CallSource.VIBER,
        CallSource.TEAMS,
        CallSource.ZOOM,
        CallSource.MEET,
        CallSource.DISCORD,
        CallSource.LINE,
        CallSource.OTHER_VOIP
    ),
    val driveMode: DriveConnectionMode = DriveConnectionMode.NONE,
    val driveAutoSync: Boolean = true,
    val driveWifiOnly: Boolean = false,
    val driveFolderName: String = "CallVault Recordings",
    val driveScriptUrl: String = "",
    val driveOAuthClientId: String = "",
    val driveAccountEmail: String = "",
    val driveAccessToken: String = "",
    val driveRefreshToken: String = "",
    val driveTokenExpiryMillis: Long = 0L,
    val driveFolderId: String = "",
    val syncFolderUri: String = "",
    val syncFolderLabel: String = "",
    val webDavUrl: String = "",
    val webDavUsername: String = "",
    val webDavPassword: String = "",
    val telegramBotToken: String = "",
    val telegramChatId: String = "",
    val autoDeleteDays: Int = 0
) {
    val isDriveConnected: Boolean
        get() = when (driveMode) {
            DriveConnectionMode.GOOGLE_PLAY_SIGNIN -> driveAccountEmail.isNotBlank() || driveAccessToken.isNotBlank()
            DriveConnectionMode.APPS_SCRIPT_BRIDGE -> driveScriptUrl.startsWith("https://")
            DriveConnectionMode.GOOGLE_OAUTH_PKCE -> driveRefreshToken.isNotBlank() || driveAccessToken.isNotBlank()
            DriveConnectionMode.SYNC_FOLDER -> syncFolderUri.isNotBlank()
            DriveConnectionMode.WEBDAV_CLOUD -> webDavUrl.startsWith("http://") || webDavUrl.startsWith("https://")
            DriveConnectionMode.TELEGRAM_CLOUD -> telegramBotToken.isNotBlank() && telegramChatId.isNotBlank()
            DriveConnectionMode.NONE -> false
        }
}

data class RouteDiagnosticEvent(
    val timestampMillis: Long = System.currentTimeMillis(),
    val routeName: String,
    val actionTaken: String,
    val protectedCellularCall: Boolean = false
)

data class LiveRecordingState(
    val isRecording: Boolean = false,
    val isPaused: Boolean = false,
    val isRouteHandoffActive: Boolean = false,
    val contactName: String = "",
    val phoneNumber: String = "",
    val source: CallSource = CallSource.MANUAL,
    val direction: CallDirection = CallDirection.MANUAL,
    val elapsedMillis: Long = 0L,
    val amplitudeLevel: Float = 0f,
    val currentAudioRoute: String = "Earpiece / Mic",
    val speakerGuardHandoffs: Int = 0
)
