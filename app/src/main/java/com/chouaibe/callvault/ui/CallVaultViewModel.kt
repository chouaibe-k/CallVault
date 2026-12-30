package com.chouaibe.callvault.ui

import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.chouaibe.callvault.CallVaultApp
import com.chouaibe.callvault.audio.PlaybackState
import com.chouaibe.callvault.cloud.DriveTestResult
import com.chouaibe.callvault.cloud.DriveUploadWorker
import com.chouaibe.callvault.cloud.NativeGoogleAuthOutcome
import com.chouaibe.callvault.model.AppSettings
import com.chouaibe.callvault.model.AudioFormatOption
import com.chouaibe.callvault.model.AudioSourceOption
import com.chouaibe.callvault.model.CallDirection
import com.chouaibe.callvault.model.CallRecording
import com.chouaibe.callvault.model.CallSource
import com.chouaibe.callvault.model.LiveRecordingState
import com.chouaibe.callvault.model.RouteDiagnosticEvent
import com.chouaibe.callvault.model.SyncStatus
import com.chouaibe.callvault.service.CallMonitorService
import com.chouaibe.callvault.service.CallRecordingService
import com.chouaibe.callvault.service.CallVaultAccessibilityService
import com.chouaibe.callvault.update.AppUpdateInfo
import com.chouaibe.callvault.update.UpdateState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

enum class RecordingFilter(val label: String) {
    ALL("All"),
    PHONE("Normal"),
    WHATSAPP("WhatsApp"),
    VOIP("Other VoIP"),
    STARRED("Starred"),
    CLOUD("Backed Up")
}

class CallVaultViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as CallVaultApp
    private val repo = app.repository
    val driveManager = app.driveSyncManager
    val player = app.playerController
    private val updateManager = app.updateManager

    val recordings: StateFlow<List<CallRecording>> = repo.recordings
    val settings: StateFlow<AppSettings> = repo.settings
    val liveState: StateFlow<LiveRecordingState> = repo.liveState
    val routeEvents: StateFlow<List<RouteDiagnosticEvent>> = repo.routeEvents
    val playbackState: StateFlow<PlaybackState> = player.state
    val monitorActive: StateFlow<Boolean> = app.recorderCoordinator.isMonitoring
    val engineHostLabel: StateFlow<String> = app.recorderCoordinator.hostLabel
    val accessibilityActive: StateFlow<Boolean> = CallVaultAccessibilityService.isRunning
    val updateState: StateFlow<UpdateState> = updateManager.state

    fun startCallMonitor() {
        CallMonitorService.start(app)
        app.recorderCoordinator.ensureMonitoring(
            if (CallVaultAccessibilityService.isRunning.value) "Accessibility 24/7 Host" else "Foreground Monitor"
        )
    }
    fun stopCallMonitor() = CallMonitorService.stop(app)

    fun checkForUpdates(silentIfUpToDate: Boolean = true) {
        viewModelScope.launch {
            updateManager.checkForUpdate(
                silentIfUpToDate = silentIfUpToDate,
                autoDownload = true,
                forceCheck = true
            )
        }
    }

    fun downloadAndInstallUpdate(info: AppUpdateInfo) {
        viewModelScope.launch { updateManager.downloadAndInstall(info) }
    }

    fun launchDownloadedInstaller(apkFile: File) {
        updateManager.triggerApkInstaller(apkFile)
    }

    fun dismissUpdateDialog() {
        updateManager.dismiss()
    }

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _activeFilter = MutableStateFlow(RecordingFilter.ALL)
    val activeFilter: StateFlow<RecordingFilter> = _activeFilter.asStateFlow()

    private val _selectedIds = MutableStateFlow<Set<String>>(emptySet())
    val selectedIds: StateFlow<Set<String>> = _selectedIds.asStateFlow()

    private val _driveStatusMessage = MutableStateFlow<String?>(null)
    val driveStatusMessage: StateFlow<String?> = _driveStatusMessage.asStateFlow()

    private val _driveTesting = MutableStateFlow(false)
    val driveTesting: StateFlow<Boolean> = _driveTesting.asStateFlow()

    private val _needsConsoleRegistrationHelp = MutableStateFlow(false)
    val needsConsoleRegistrationHelp: StateFlow<Boolean> = _needsConsoleRegistrationHelp.asStateFlow()

    fun beginNativeGoogleSignIn(
        activityContext: Context,
        folderName: String,
        onNeedsConsent: (PendingIntent) -> Unit
    ) {
        viewModelScope.launch {
            _driveTesting.value = true
            _driveStatusMessage.value = null
            _needsConsoleRegistrationHelp.value = false
            repo.updateSettings {
                it.copy(driveFolderName = folderName.trim().ifBlank { "CallVault Recordings" })
            }
            when (val outcome = driveManager.requestNativeGoogleDriveAuth(activityContext)) {
                is NativeGoogleAuthOutcome.Authorized -> {
                    _driveStatusMessage.value = outcome.result.message
                    _driveTesting.value = false
                    if (recordings.value.any { it.syncStatus == SyncStatus.FAILED }) {
                        syncAllPendingToDrive()
                    }
                }
                is NativeGoogleAuthOutcome.NeedsConsent -> {
                    onNeedsConsent(outcome.pendingIntent)
                }
                is NativeGoogleAuthOutcome.Failed -> {
                    _driveStatusMessage.value = outcome.message
                    _needsConsoleRegistrationHelp.value = outcome.needsConsoleRegistration
                    _driveTesting.value = false
                }
            }
        }
    }

    fun handleNativeGoogleConsentResult(activityContext: Context, data: Intent?) {
        viewModelScope.launch {
            _driveTesting.value = true
            val res = driveManager.handleNativeGoogleConsentResult(activityContext, data)
            val isUnreg = res.message.contains("UNREGISTERED_ON_API_CONSOLE", ignoreCase = true) ||
                res.message.contains("status=8", ignoreCase = true) ||
                res.message.contains("8: [8]", ignoreCase = true)
            _driveStatusMessage.value = if (isUnreg) {
                "One-time Google Cloud step needed: add com.chouaibe.callvault + SHA-1 in Google Cloud Console (tap buttons below). Meanwhile, tap any call's upload icon to save straight into your Google Drive app!"
            } else {
                res.message
            }
            _needsConsoleRegistrationHelp.value = isUnreg
            _driveTesting.value = false
            if (res.ok && recordings.value.any { it.syncStatus == SyncStatus.FAILED }) {
                syncAllPendingToDrive()
            }
        }
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun setFilter(filter: RecordingFilter) {
        _activeFilter.value = filter
    }

    fun toggleSelection(id: String) {
        val current = _selectedIds.value
        _selectedIds.value = if (id in current) current - id else current + id
    }

    fun clearSelection() {
        _selectedIds.value = emptySet()
    }

    fun startManualRecording(label: String = "Voice / Test Call") {
        CallMonitorService.startRecording(
            context = app,
            source = CallSource.MANUAL,
            direction = CallDirection.MANUAL,
            contactName = label
        )
    }

    fun stopActiveRecording() {
        CallMonitorService.stopRecording(app)
    }

    fun togglePauseActiveRecording() {
        CallMonitorService.togglePause(app)
    }

    fun simulateSpeakerToggle() {
        CallMonitorService.simulateSpeakerToggle(app)
    }

    fun stopPlayback() {
        player.stop()
    }

    private var normalizationRunning = false

    fun normalizeExistingFileNamesInBackground() {
        if (normalizationRunning) return
        val needsWork = recordings.value.any { rec ->
            rec.fileName != rec.buildCanonicalFileName() ||
                (rec.phoneNumber.isBlank() && rec.contactName.isNotBlank())
        } || driveManager.hasPendingCloudRenames()
        if (!needsWork) return
        normalizationRunning = true
        viewModelScope.launch {
            try {
                driveManager.normalizeAndRenameExistingRecordings()
            } finally {
                normalizationRunning = false
            }
        }
    }

    fun toggleStar(id: String) = repo.toggleStar(id)

    fun renameRecording(id: String, name: String, notes: String) {
        repo.renameAndNote(id, name, notes)
        viewModelScope.launch {
            val updated = repo.getRecordingById(id) ?: return@launch
            if (!updated.driveFileId.isNullOrBlank()) {
                driveManager.renameCloudRecordingIfSupported(updated)
            }
        }
    }

    fun deleteRecording(id: String) {
        if (playbackState.value.activeRecordingId == id) {
            player.stop()
        }
        repo.deleteRecordings(setOf(id))
    }

    fun deleteSelected() {
        val ids = _selectedIds.value
        if (playbackState.value.activeRecordingId in ids) {
            player.stop()
        }
        repo.deleteRecordings(ids)
        clearSelection()
    }

    fun uploadSingleToDrive(id: String) {
        if (!settings.value.isDriveConnected) {
            _driveStatusMessage.value = "Connect a Cloud Backup provider in the Cloud tab first."
            return
        }
        repo.markSyncStatus(id, SyncStatus.QUEUED, error = null)
        DriveUploadWorker.enqueueSingle(app, id, settings.value.driveWifiOnly)
    }

    fun uploadSelectedToDrive() {
        if (!settings.value.isDriveConnected) {
            _driveStatusMessage.value = "Connect a Cloud Backup provider in the Cloud tab first."
            return
        }
        _selectedIds.value.forEach { id ->
            repo.markSyncStatus(id, SyncStatus.QUEUED, error = null)
            DriveUploadWorker.enqueueSingle(app, id, settings.value.driveWifiOnly)
        }
        clearSelection()
    }

    fun syncAllPendingToDrive() {
        if (!settings.value.isDriveConnected) {
            _driveStatusMessage.value = "Connect a Cloud Backup provider first."
            return
        }
        recordings.value
            .filter { it.syncStatus != SyncStatus.SYNCED }
            .forEach { repo.markSyncStatus(it.id, SyncStatus.QUEUED, error = null) }
        DriveUploadWorker.enqueueSyncAll(app, settings.value.driveWifiOnly)
        _driveStatusMessage.value = "Syncing pending recordings to ${settings.value.driveMode.displayName}…"
    }

    fun testAndConnectAppsScript(url: String, folderName: String) {
        viewModelScope.launch {
            _driveTesting.value = true
            _driveStatusMessage.value = null
            _needsConsoleRegistrationHelp.value = false
            repo.updateSettings { it.copy(driveFolderName = folderName.trim().ifBlank { "Antigravity/CallVault" }) }
            val result: DriveTestResult = driveManager.testAppsScriptBridge(url)
            _driveStatusMessage.value = result.message
            _driveTesting.value = false
        }
    }

    fun connectSyncFolder(treeUri: Uri) {
        viewModelScope.launch {
            _driveTesting.value = true
            _driveStatusMessage.value = null
            _needsConsoleRegistrationHelp.value = false
            val res = driveManager.connectSyncFolder(treeUri)
            _driveStatusMessage.value = res.message
            _driveTesting.value = false
        }
    }

    fun testAndConnectWebDav(url: String, username: String, password: String, folderName: String) {
        viewModelScope.launch {
            _driveTesting.value = true
            _driveStatusMessage.value = null
            _needsConsoleRegistrationHelp.value = false
            val res = driveManager.testWebDavConnection(url, username, password, folderName)
            _driveStatusMessage.value = res.message
            _driveTesting.value = false
        }
    }

    fun detectTelegramChatId(botToken: String, onDetected: (String) -> Unit) {
        viewModelScope.launch {
            _driveTesting.value = true
            _driveStatusMessage.value = null
            _needsConsoleRegistrationHelp.value = false
            val res = driveManager.detectTelegramChatId(botToken)
            res.onSuccess { (chatId, title) ->
                onDetected(chatId)
                _driveStatusMessage.value = "Detected Chat ID $chatId ($title) — now tap Connect Telegram Cloud!"
            }.onFailure { err ->
                _driveStatusMessage.value = err.message ?: "Could not detect Telegram Chat ID"
            }
            _driveTesting.value = false
        }
    }

    fun testAndConnectTelegram(botToken: String, chatId: String) {
        viewModelScope.launch {
            _driveTesting.value = true
            _driveStatusMessage.value = null
            _needsConsoleRegistrationHelp.value = false
            val res = driveManager.testTelegramConnection(botToken, chatId)
            _driveStatusMessage.value = res.message
            _driveTesting.value = false
        }
    }

    fun startOAuthSignIn(activityContext: Context, clientId: String, folderName: String) {
        repo.updateSettings {
            it.copy(
                driveOAuthClientId = clientId.trim(),
                driveFolderName = folderName.trim().ifBlank { "Antigravity/CallVault" }
            )
        }
        runCatching {
            driveManager.launchOAuthSignIn(activityContext, clientId)
        }.onFailure { err ->
            _driveStatusMessage.value = err.message ?: "Could not launch Google Sign-In"
        }
    }

    fun handleOAuthRedirect(uri: Uri) {
        viewModelScope.launch {
            _driveTesting.value = true
            val res = driveManager.handleOAuthCallback(uri)
            _driveStatusMessage.value = res.message
            _driveTesting.value = false
        }
    }

    fun disconnectDrive() {
        driveManager.disconnect()
        _needsConsoleRegistrationHelp.value = false
        _driveStatusMessage.value = "Disconnected from Cloud Backup."
    }

    fun clearDriveMessage() {
        _driveStatusMessage.value = null
    }

    // Settings updates
    fun setAutoRecord(enabled: Boolean) = repo.updateSettings { it.copy(autoRecordEnabled = enabled) }
    fun setOnlySaveAnsweredCalls(enabled: Boolean) = repo.updateSettings { it.copy(onlySaveAnsweredCalls = enabled) }
    fun setSafeSpeakerGuard(enabled: Boolean) = repo.updateSettings { it.copy(safeSpeakerToggleGuard = enabled) }
    fun setPauseOnCellularSpeaker(enabled: Boolean) = repo.updateSettings { it.copy(pauseOnCellularSpeaker = enabled) }
    fun setStopAfterSpeakerOff(enabled: Boolean) = repo.updateSettings { it.copy(stopAfterSpeakerOff = enabled) }
    fun setSpeakerSettleDelay(ms: Int) = repo.updateSettings { it.copy(speakerSettleDelayMs = ms) }
    fun setCellularAudioSource(src: AudioSourceOption) = repo.updateSettings { it.copy(cellularAudioSource = src) }
    fun setVoipAudioSource(src: AudioSourceOption) = repo.updateSettings { it.copy(voipAudioSource = src) }
    fun setAudioFormat(fmt: AudioFormatOption) = repo.updateSettings { it.copy(audioFormat = fmt) }
    fun setSampleRate(hz: Int) = repo.updateSettings { it.copy(sampleRateHz = hz) }
    fun setGainBoost(gain: Float) = repo.updateSettings { it.copy(gainBoost = gain) }
    fun setDriveAutoSync(enabled: Boolean) = repo.updateSettings { it.copy(driveAutoSync = enabled) }
    fun setDriveWifiOnly(enabled: Boolean) = repo.updateSettings { it.copy(driveWifiOnly = enabled) }
    fun setDriveFolderName(folder: String) = repo.updateSettings { it.copy(driveFolderName = folder) }
    fun setAutoDeleteDays(days: Int) = repo.updateSettings { it.copy(autoDeleteDays = days) }

    fun toggleCallSource(source: CallSource) {
        repo.updateSettings { current ->
            val updated = if (source in current.enabledSources) {
                current.enabledSources - source
            } else {
                current.enabledSources + source
            }
            current.copy(enabledSources = updated)
        }
    }
}
