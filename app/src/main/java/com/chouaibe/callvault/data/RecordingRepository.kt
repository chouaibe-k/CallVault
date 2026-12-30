package com.chouaibe.callvault.data

import android.content.Context
import android.content.SharedPreferences
import com.chouaibe.callvault.model.AppSettings
import com.chouaibe.callvault.model.AudioFormatOption
import com.chouaibe.callvault.model.AudioSourceOption
import com.chouaibe.callvault.model.CallRecording
import com.chouaibe.callvault.model.CallSource
import com.chouaibe.callvault.model.DriveConnectionMode
import com.chouaibe.callvault.model.LiveRecordingState
import com.chouaibe.callvault.model.RouteDiagnosticEvent
import com.chouaibe.callvault.model.SyncStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import java.io.File

class RecordingRepository(context: Context) {

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences("callvault_prefs", Context.MODE_PRIVATE)
    private val indexFile = File(appContext.filesDir, "recordings_index.json")
    val recordingsDir: File = File(appContext.filesDir, "recordings").apply { mkdirs() }

    private val lock = Any()

    private val _recordings = MutableStateFlow<List<CallRecording>>(emptyList())
    val recordings: StateFlow<List<CallRecording>> = _recordings.asStateFlow()

    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _liveState = MutableStateFlow(LiveRecordingState())
    val liveState: StateFlow<LiveRecordingState> = _liveState.asStateFlow()

    private val _routeEvents = MutableStateFlow<List<RouteDiagnosticEvent>>(emptyList())
    val routeEvents: StateFlow<List<RouteDiagnosticEvent>> = _routeEvents.asStateFlow()

    init {
        _recordings.value = loadRecordingsFromDisk()
    }

    fun updateLiveState(transform: (LiveRecordingState) -> LiveRecordingState) {
        _liveState.update(transform)
    }

    fun addRouteEvent(event: RouteDiagnosticEvent) {
        _routeEvents.update { current -> (listOf(event) + current).take(40) }
    }

    fun addRecording(recording: CallRecording) {
        synchronized(lock) {
            val updated = (listOf(recording) + _recordings.value)
                .sortedByDescending { it.startedAtMillis }
            _recordings.value = updated
            saveRecordingsToDisk(updated)
        }
    }

    fun updateRecording(id: String, transform: (CallRecording) -> CallRecording) {
        synchronized(lock) {
            val updated = _recordings.value.map { if (it.id == id) transform(it) else it }
            _recordings.value = updated
            saveRecordingsToDisk(updated)
        }
    }

    fun getRecordingById(id: String): CallRecording? =
        _recordings.value.firstOrNull { it.id == id }

    fun deleteRecordings(ids: Set<String>) {
        synchronized(lock) {
            val toDelete = _recordings.value.filter { it.id in ids }
            toDelete.forEach { rec ->
                runCatching { File(rec.filePath).delete() }
            }
            val remaining = _recordings.value.filterNot { it.id in ids }
            _recordings.value = remaining
            saveRecordingsToDisk(remaining)
        }
    }

    fun toggleStar(id: String) {
        updateRecording(id) { it.copy(starred = !it.starred) }
    }

    fun renameAndNote(id: String, newContactName: String, newNotes: String) {
        updateRecording(id) {
            it.copy(
                contactName = newContactName.trim().ifBlank { it.contactName },
                notes = newNotes.trim()
            )
        }
        syncLocalFileName(id)
    }

    /**
     * Renames the local audio file on disk to match the recording's canonical date-first filename
     * (YYYY-MM-DD_HH-mm-ss - Name - PhoneNumber (CallType).ext) and persists the updated metadata.
     */
    fun syncLocalFileName(id: String): CallRecording? {
        synchronized(lock) {
            val rec = _recordings.value.firstOrNull { it.id == id } ?: return null
            val desiredName = rec.buildCanonicalFileName()
            val currentFile = File(rec.filePath)
            if (!currentFile.exists()) return rec
            if (currentFile.name == desiredName && rec.fileName == desiredName) return rec

            val parentDir = currentFile.parentFile ?: recordingsDir
            val ext = rec.format.extension.ifBlank { "wav" }
            val stem = desiredName.removeSuffix(".$ext")
            var targetFile = File(parentDir, desiredName)
            var counter = 2
            while (targetFile.exists() && targetFile.absolutePath != currentFile.absolutePath) {
                targetFile = File(parentDir, "$stem ($counter).$ext")
                counter++
            }

            val finalFile = if (targetFile.absolutePath == currentFile.absolutePath) {
                currentFile
            } else if (currentFile.renameTo(targetFile)) {
                targetFile
            } else {
                currentFile
            }

            val updatedRec = rec.copy(
                filePath = finalFile.absolutePath,
                fileName = finalFile.name
            )
            val updatedList = _recordings.value.map { if (it.id == id) updatedRec else it }
            _recordings.value = updatedList
            saveRecordingsToDisk(updatedList)
            return updatedRec
        }
    }

    fun markSyncStatus(
        id: String,
        status: SyncStatus,
        driveFileId: String? = null,
        driveWebUrl: String? = null,
        error: String? = null
    ) {
        updateRecording(id) { rec ->
            rec.copy(
                syncStatus = status,
                driveFileId = driveFileId ?: rec.driveFileId,
                driveWebUrl = driveWebUrl ?: rec.driveWebUrl,
                lastSyncError = error
            )
        }
    }

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        synchronized(lock) {
            val next = transform(_settings.value)
            _settings.value = next
            saveSettings(next)
        }
    }

    fun runAutoCleanupIfNeeded() {
        val days = _settings.value.autoDeleteDays
        if (days <= 0) return
        val cutoff = System.currentTimeMillis() - days * 86_400_000L
        val expiredIds = _recordings.value
            .filter { !it.starred && it.startedAtMillis < cutoff }
            .map { it.id }
            .toSet()
        if (expiredIds.isNotEmpty()) {
            deleteRecordings(expiredIds)
        }
    }

    private fun loadRecordingsFromDisk(): List<CallRecording> {
        if (!indexFile.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(indexFile.readText())
            buildList {
                for (i in 0 until arr.length()) {
                    val rec = CallRecording.fromJson(arr.getJSONObject(i))
                    if (File(rec.filePath).exists()) {
                        add(rec)
                    }
                }
            }.sortedByDescending { it.startedAtMillis }
        }.getOrElse { emptyList() }
    }

    private fun saveRecordingsToDisk(list: List<CallRecording>) {
        runCatching {
            val arr = JSONArray()
            list.forEach { arr.put(it.toJson()) }
            val temp = File(appContext.filesDir, "recordings_index.json.tmp")
            temp.writeText(arr.toString(2))
            if (!temp.renameTo(indexFile)) {
                indexFile.writeText(arr.toString(2))
                temp.delete()
            }
        }
    }

    private fun loadSettings(): AppSettings {
        val schemaVer = prefs.getInt("settings_schema_version", 1)
        if (schemaVer < 2) {
            prefs.edit()
                .putString("audio_format", AudioFormatOption.WAV_PCM.name)
                .putInt("settings_schema_version", 2)
                .apply()
        }
        if (schemaVer < 3) {
            // Native 48 kHz matches Qualcomm VoLTE/Opus DSP directly (zero resampling buzz)
            // and 1.1x gain avoids amplifying background RF interference.
            prefs.edit()
                .putInt("sample_rate", 48000)
                .putFloat("gain_boost", 1.1f)
                .putInt("settings_schema_version", 3)
                .apply()
        }

        if (schemaVer < 4) {
            prefs.edit()
                .putInt("speaker_settle_ms", 900)
                .putInt("settings_schema_version", 4)
                .apply()
        }

        if (schemaVer < 5) {
            prefs.edit()
                .putBoolean("pause_on_cellular_speaker", true)
                .putInt("speaker_settle_ms", 1200)
                .putInt("settings_schema_version", 5)
                .apply()
        }

        if (schemaVer < 6) {
            prefs.edit()
                .putString("cellular_source", AudioSourceOption.UNPROCESSED.name)
                .putBoolean("pause_on_cellular_speaker", false)
                .putBoolean("stop_after_speaker_off", false)
                .putInt("speaker_settle_ms", 900)
                .putInt("settings_schema_version", 6)
                .apply()
        }

        if (schemaVer < 7) {
            // Android 10-16 AOSP AudioPolicyService ONLY un-silences VOICE_RECOGNITION for
            // AccessibilityService (without root/Shizuku). Pair VOICE_RECOGNITION with
            // pauseOnCellularSpeaker + stopAfterSpeakerOff so calls record loud & clear with
            // +28 dB Callee Auto-Leveler while never re-opening VOICE_RECOGNITION after Speaker OFF!
            prefs.edit()
                .putString("cellular_source", AudioSourceOption.VOICE_RECOGNITION.name)
                .putBoolean("pause_on_cellular_speaker", true)
                .putBoolean("stop_after_speaker_off", true)
                .putInt("speaker_settle_ms", 900)
                .putInt("settings_schema_version", 7)
                .apply()
        }

        val defaultSources = AppSettings().enabledSources.map { it.name }.toSet()
        val storedSources = prefs.getStringSet("enabled_sources", defaultSources) ?: defaultSources
        val parsedSources = storedSources.mapNotNull { name ->
            CallSource.entries.firstOrNull { it.name == name }
        }.toSet()

        return AppSettings(
            autoRecordEnabled = prefs.getBoolean("auto_record", true),
            onlySaveAnsweredCalls = prefs.getBoolean("only_save_answered_calls", true),
            safeSpeakerToggleGuard = prefs.getBoolean("safe_speaker_guard", true),
            pauseOnCellularSpeaker = prefs.getBoolean("pause_on_cellular_speaker", true),
            stopAfterSpeakerOff = prefs.getBoolean("stop_after_speaker_off", true),
            speakerSettleDelayMs = prefs.getInt("speaker_settle_ms", 900).coerceIn(200, 2000),
            cellularAudioSource = AudioSourceOption.fromNameSafe(prefs.getString("cellular_source", AudioSourceOption.VOICE_RECOGNITION.name)),
            voipAudioSource = AudioSourceOption.fromNameSafe(prefs.getString("voip_source", AudioSourceOption.VOICE_RECOGNITION.name)),
            audioFormat = AudioFormatOption.fromNameSafe(prefs.getString("audio_format", null)),
            sampleRateHz = prefs.getInt("sample_rate", 48000),
            aacBitrateBps = prefs.getInt("aac_bitrate", 64000),
            gainBoost = prefs.getFloat("gain_boost", 1.1f).coerceIn(1.0f, 3.0f),
            enabledSources = parsedSources,
            driveMode = DriveConnectionMode.fromNameSafe(prefs.getString("drive_mode", null)),
            driveAutoSync = prefs.getBoolean("drive_auto_sync", true),
            driveWifiOnly = prefs.getBoolean("drive_wifi_only", false),
            driveFolderName = prefs.getString("drive_folder_name", "CallVault Recordings") ?: "CallVault Recordings",
            driveScriptUrl = prefs.getString("drive_script_url", "") ?: "",
            driveOAuthClientId = prefs.getString("drive_oauth_client_id", "") ?: "",
            driveAccountEmail = prefs.getString("drive_account_email", "") ?: "",
            driveAccessToken = prefs.getString("drive_access_token", "") ?: "",
            driveRefreshToken = prefs.getString("drive_refresh_token", "") ?: "",
            driveTokenExpiryMillis = prefs.getLong("drive_token_expiry", 0L),
            driveFolderId = prefs.getString("drive_folder_id", "") ?: "",
            syncFolderUri = prefs.getString("sync_folder_uri", "") ?: "",
            syncFolderLabel = prefs.getString("sync_folder_label", "") ?: "",
            webDavUrl = prefs.getString("webdav_url", "") ?: "",
            webDavUsername = prefs.getString("webdav_username", "") ?: "",
            webDavPassword = prefs.getString("webdav_password", "") ?: "",
            telegramBotToken = prefs.getString("telegram_bot_token", "") ?: "",
            telegramChatId = prefs.getString("telegram_chat_id", "") ?: "",
            autoDeleteDays = prefs.getInt("auto_delete_days", 0)
        )
    }

    private fun saveSettings(s: AppSettings) {
        prefs.edit()
            .putBoolean("auto_record", s.autoRecordEnabled)
            .putBoolean("only_save_answered_calls", s.onlySaveAnsweredCalls)
            .putBoolean("safe_speaker_guard", s.safeSpeakerToggleGuard)
            .putBoolean("pause_on_cellular_speaker", s.pauseOnCellularSpeaker)
            .putBoolean("stop_after_speaker_off", s.stopAfterSpeakerOff)
            .putInt("speaker_settle_ms", s.speakerSettleDelayMs)
            .putString("cellular_source", s.cellularAudioSource.name)
            .putString("voip_source", s.voipAudioSource.name)
            .putString("audio_format", s.audioFormat.name)
            .putInt("sample_rate", s.sampleRateHz)
            .putInt("aac_bitrate", s.aacBitrateBps)
            .putFloat("gain_boost", s.gainBoost)
            .putStringSet("enabled_sources", s.enabledSources.map { it.name }.toSet())
            .putString("drive_mode", s.driveMode.name)
            .putBoolean("drive_auto_sync", s.driveAutoSync)
            .putBoolean("drive_wifi_only", s.driveWifiOnly)
            .putString("drive_folder_name", s.driveFolderName)
            .putString("drive_script_url", s.driveScriptUrl)
            .putString("drive_oauth_client_id", s.driveOAuthClientId)
            .putString("drive_account_email", s.driveAccountEmail)
            .putString("drive_access_token", s.driveAccessToken)
            .putString("drive_refresh_token", s.driveRefreshToken)
            .putLong("drive_token_expiry", s.driveTokenExpiryMillis)
            .putString("drive_folder_id", s.driveFolderId)
            .putString("sync_folder_uri", s.syncFolderUri)
            .putString("sync_folder_label", s.syncFolderLabel)
            .putString("webdav_url", s.webDavUrl)
            .putString("webdav_username", s.webDavUsername)
            .putString("webdav_password", s.webDavPassword)
            .putString("telegram_bot_token", s.telegramBotToken)
            .putString("telegram_chat_id", s.telegramChatId)
            .putInt("auto_delete_days", s.autoDeleteDays)
            .apply()
    }
}
