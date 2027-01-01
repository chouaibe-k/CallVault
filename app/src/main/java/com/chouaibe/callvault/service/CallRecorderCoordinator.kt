package com.chouaibe.callvault.service

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.chouaibe.callvault.CallVaultApp
import com.chouaibe.callvault.MainActivity
import com.chouaibe.callvault.R
import com.chouaibe.callvault.audio.AudioRouteGuard
import com.chouaibe.callvault.audio.SafeAudioCaptureEngine
import com.chouaibe.callvault.cloud.DriveUploadWorker
import com.chouaibe.callvault.model.CallDirection
import com.chouaibe.callvault.model.CallRecording
import com.chouaibe.callvault.model.CallSource
import com.chouaibe.callvault.model.LiveRecordingState
import com.chouaibe.callvault.model.RouteDiagnosticEvent
import com.chouaibe.callvault.model.SyncStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * CallRecorderCoordinator — shared 24/7 singleton hosted directly inside
 * CallVaultAccessibilityService (immune to Motorola battery kills & Android 14–16
 * background FGS restrictions!) with CallMonitorService as standby fallback.
 */
class CallRecorderCoordinator(private val app: CallVaultApp) {

    private val context: Context = app.applicationContext
    private val repository get() = app.repository
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val audioManager by lazy { context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }
    private val telephonyManager by lazy { context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager }

    private var wakeLock: PowerManager.WakeLock? = null
    private var modeChangedListener: AudioManager.OnModeChangedListener? = null
    private var audioRecordingCallback: AudioManager.AudioRecordingCallback? = null
    private var audioPlaybackCallback: AudioManager.AudioPlaybackCallback? = null
    private var telephonyCallback: Any? = null
    @Suppress("DEPRECATION")
    private var legacyPhoneListener: PhoneStateListener? = null

    private var captureEngine: SafeAudioCaptureEngine? = null
    private var routeGuard: AudioRouteGuard? = null
    private var timerJob: Job? = null
    private var voipNameScanJob: Job? = null

    private var activeRecordingId: String = ""
    private var activeContactName: String = ""
    private var activePhoneNumber: String = ""
    private var activeSource: CallSource = CallSource.MANUAL
    private var activeDirection: CallDirection = CallDirection.MANUAL
    private var activeVoipNameConfirmed: Boolean = false
    private var startedAtMillis: Long = 0L
    private var activeCallSawRingingUi: Boolean = false
    private var activeCallAnsweredAtMillis: Long = 0L
    private var isPaused: Boolean = false
    private var silenceWarningLogged: Boolean = false

    private var cellularCallActive = false
    private var lastCellularDirection: CallDirection? = null
    private var lastCellularNumber: String = ""
    private var lastCellularEndedAtMillis: Long = 0L
    private var voipCallActive = false
    private var lastVoipRecordingId: String = ""
    private var lastVoipEndedAtMillis: Long = 0L
    private var idleModeConfirmTicks = 0
    private var staleCommModeTicks = 0
    private var monitoringStarted = false

    private val _isMonitoring = MutableStateFlow(false)
    val isMonitoring: StateFlow<Boolean> = _isMonitoring.asStateFlow()

    private val _hostLabel = MutableStateFlow("Not Started")
    val hostLabel: StateFlow<String> = _hostLabel.asStateFlow()

    private val passivePollRunnable = object : Runnable {
        override fun run() {
            runCatching { pollCallAndAudioState() }
            handler.postDelayed(this, 1000L)
        }
    }

    fun ensureMonitoring(host: String) {
        handler.post {
            _hostLabel.value = host
            if (!monitoringStarted) {
                monitoringStarted = true
                _isMonitoring.value = true
                createNotificationChannel()
                registerAudioModeObserver()
                registerTelephonyObserver()
                handler.removeCallbacks(passivePollRunnable)
                handler.post(passivePollRunnable)
                repository.addRouteEvent(
                    RouteDiagnosticEvent(
                        routeName = "Engine Active",
                        actionTaken = "24/7 call monitor running via $host",
                        protectedCellularCall = true
                    )
                )
            } else {
                // Re-register observers in case permissions were just granted
                registerAudioModeObserver()
                registerTelephonyObserver()
            }
        }
    }

    fun stopMonitoringIfNoHost() {
        handler.post {
            if (CallVaultAccessibilityService.isRunning.value || CallMonitorService.isRunning.value) {
                _hostLabel.value = if (CallVaultAccessibilityService.isRunning.value) {
                    "Accessibility 24/7 Host"
                } else {
                    "Foreground Monitor"
                }
                return@post
            }
            stopRecording()
            teardownObservers()
            monitoringStarted = false
            _isMonitoring.value = false
            _hostLabel.value = "Stopped"
        }
    }

    private fun registerAudioModeObserver() {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && modeChangedListener == null) {
            val listener = AudioManager.OnModeChangedListener { mode ->
                handler.post {
                    runCatching {
                        handleAudioMode(mode, hasExternalVoipPlayback(), hasExternalVoipRecording())
                    }
                }
            }
            modeChangedListener = listener
            runCatching { am.addOnModeChangedListener(context.mainExecutor, listener) }
        }
        if (audioRecordingCallback == null) {
            val recCb = object : AudioManager.AudioRecordingCallback() {
                override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
                    handler.post {
                        runCatching {
                            val mode = audioManager?.mode ?: AudioManager.MODE_NORMAL
                            val hasVoipRec = hasExternalVoipRecording(configs)
                            handleAudioMode(mode, hasExternalVoipPlayback(), hasVoipRec)
                        }
                    }
                }
            }
            audioRecordingCallback = recCb
            runCatching { am.registerAudioRecordingCallback(recCb, handler) }
        }
        if (audioPlaybackCallback == null) {
            val playCb = object : AudioManager.AudioPlaybackCallback() {
                override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
                    handler.post {
                        runCatching {
                            val mode = audioManager?.mode ?: AudioManager.MODE_NORMAL
                            val hasVoipPlay = hasExternalVoipPlayback(configs)
                            handleAudioMode(mode, hasVoipPlay, hasExternalVoipRecording())
                        }
                    }
                }
            }
            audioPlaybackCallback = playCb
            runCatching { am.registerAudioPlaybackCallback(playCb, handler) }
        }
    }

    private fun registerTelephonyObserver() {
        val tm = telephonyManager ?: return
        val hasPhoneState = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPhoneState) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (telephonyCallback == null) {
                val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) {
                        handler.post { onCellularCallStateChanged(state, "") }
                    }
                }
                telephonyCallback = cb
                runCatching { tm.registerTelephonyCallback(context.mainExecutor, cb) }
            }
        } else {
            @Suppress("DEPRECATION")
            if (legacyPhoneListener == null) {
                val listener = object : PhoneStateListener() {
                    @Deprecated("Deprecated in Java")
                    override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                        handler.post { onCellularCallStateChanged(state, phoneNumber.orEmpty()) }
                    }
                }
                legacyPhoneListener = listener
                runCatching { tm.listen(listener, PhoneStateListener.LISTEN_CALL_STATE) }
            }
        }
    }

    private fun teardownObservers() {
        handler.removeCallbacks(passivePollRunnable)
        audioRecordingCallback?.let { cb ->
            runCatching { audioManager?.unregisterAudioRecordingCallback(cb) }
        }
        audioRecordingCallback = null
        audioPlaybackCallback?.let { cb ->
            runCatching { audioManager?.unregisterAudioPlaybackCallback(cb) }
        }
        audioPlaybackCallback = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            modeChangedListener?.let { l ->
                runCatching { audioManager?.removeOnModeChangedListener(l) }
            }
            modeChangedListener = null
            (telephonyCallback as? TelephonyCallback)?.let { cb ->
                runCatching { telephonyManager?.unregisterTelephonyCallback(cb) }
            }
            telephonyCallback = null
        } else {
            @Suppress("DEPRECATION")
            legacyPhoneListener?.let { l ->
                runCatching { telephonyManager?.listen(l, PhoneStateListener.LISTEN_NONE) }
            }
            legacyPhoneListener = null
        }
    }

    fun onCellularStateFromReceiver(stateExtra: String, number: String) {
        handler.post {
            val mapped = when (stateExtra) {
                TelephonyManager.EXTRA_STATE_RINGING -> TelephonyManager.CALL_STATE_RINGING
                TelephonyManager.EXTRA_STATE_OFFHOOK -> TelephonyManager.CALL_STATE_OFFHOOK
                TelephonyManager.EXTRA_STATE_IDLE -> TelephonyManager.CALL_STATE_IDLE
                else -> return@post
            }
            onCellularCallStateChanged(mapped, number)
        }
    }

    fun onCallScreenPhaseUpdate(
        source: CallSource,
        isRingingOrDialing: Boolean,
        isConnectedWithTimer: Boolean
    ) {
        handler.post {
            if (captureEngine == null) return@post
            val sourceMatches = (source == CallSource.CELLULAR && activeSource == CallSource.CELLULAR) ||
                (source.isVoip && activeSource.isVoip)
            if (!sourceMatches) return@post
            if (isRingingOrDialing && activeCallAnsweredAtMillis == 0L) {
                activeCallSawRingingUi = true
            }
            if (isConnectedWithTimer && activeCallAnsweredAtMillis == 0L) {
                activeCallAnsweredAtMillis = System.currentTimeMillis()
            }
        }
    }

    fun onVoipHintFromAccessibility(
        source: CallSource,
        callerName: String,
        isConfirmedCall: Boolean = false,
        isActiveConnectedCall: Boolean = false,
        isRingingOrDialing: Boolean = false
    ) {
        handler.post {
            if (captureEngine != null && activeSource.isVoip) {
                if (isRingingOrDialing && activeCallAnsweredAtMillis == 0L) {
                    activeCallSawRingingUi = true
                }
                if (isActiveConnectedCall && activeCallAnsweredAtMillis == 0L) {
                    activeCallAnsweredAtMillis = System.currentTimeMillis()
                }
            }
            val cleanedName = callerName.trim()
            if (voipCallActive && captureEngine != null && activeSource.isVoip) {
                applyVoipCallerUpdate(source, cleanedName, isConfirmedCall)
            } else if (
                captureEngine != null &&
                activeSource == CallSource.CELLULAR &&
                activePhoneNumber.isBlank() &&
                isGenericContactName(activeContactName, CallSource.CELLULAR) &&
                isConfirmedCall &&
                audioManager?.mode != AudioManager.MODE_IN_CALL
            ) {
                // Android 14-16 Telecom SELF_MANAGED VoIP (e.g. WhatsApp) fired CALL_STATE_OFFHOOK
                // a split-second before VoIP audio mode settled — seamlessly reclassify metadata!
                reclassifyActiveCellularAsVoip(source, cleanedName, isConfirmedCall = true)
            } else if (
                captureEngine == null &&
                isActiveConnectedCall &&
                audioManager?.mode != AudioManager.MODE_IN_CALL
            ) {
                // Confirmed active VoIP call (e.g. WhatsApp CallStyle ongoing call / live call timer):
                // require at least ONE real audio or telecom signal so normal chat screens (like Viber chats)
                // can NEVER trigger a phantom recording when no call is active!
                val amMode = audioManager?.mode ?: AudioManager.MODE_NORMAL
                val isCommMode = amMode == AudioManager.MODE_IN_COMMUNICATION ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && amMode == AudioManager.MODE_COMMUNICATION_REDIRECT)
                val hasMic = hasExternalVoipRecording()
                val hasPb = hasExternalVoipPlayback()
                val tmOffhook = runCatching {
                    val hasPhone = ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.READ_PHONE_STATE
                    ) == PackageManager.PERMISSION_GRANTED
                    @Suppress("DEPRECATION")
                    hasPhone && telephonyManager?.callState == TelephonyManager.CALL_STATE_OFFHOOK
                }.getOrDefault(false)

                val hasRealAudioOrTelecom = isCommMode || hasMic || hasPb || tmOffhook
                val settings = repository.settings.value
                val withinCooldown = (System.currentTimeMillis() - lastCellularEndedAtMillis) < 3_000L
                val sourceAllowed = source in settings.enabledSources ||
                    (source == CallSource.OTHER_VOIP && settings.enabledSources.any { it.isVoip })
                if (hasRealAudioOrTelecom && settings.autoRecordEnabled && sourceAllowed && !withinCooldown) {
                    if (app.playerController.state.value.isPlaying) {
                        app.playerController.pause()
                    }
                    cellularCallActive = false
                    voipCallActive = true
                    idleModeConfirmTicks = 0
                    staleCommModeTicks = 0
                    val contact = cleanedName.ifBlank { source.displayName }
                    repository.addRouteEvent(
                        RouteDiagnosticEvent(
                            routeName = source.displayName,
                            actionTaken = "VoIP trigger (UI): src=${source.name} mic=$hasMic pb=$hasPb tmOffhook=$tmOffhook mode=$amMode",
                            protectedCellularCall = true
                        )
                    )
                    startRecording(
                        source = source,
                        direction = lastCellularDirection ?: CallDirection.INCOMING,
                        contactName = contact,
                        phoneNumber = if (looksLikePhoneNumber(contact)) contact else ""
                    )
                }
            } else if (
                lastVoipRecordingId.isNotBlank() &&
                (System.currentTimeMillis() - lastVoipEndedAtMillis) < 8_000L &&
                cleanedName.isNotBlank()
            ) {
                val targetId = lastVoipRecordingId
                repository.updateRecording(targetId) { rec ->
                    val newSource = if (rec.source == CallSource.OTHER_VOIP && source != CallSource.OTHER_VOIP) {
                        source
                    } else {
                        rec.source
                    }
                    val newName = if (isGenericContactName(rec.contactName, rec.source)) {
                        cleanedName
                    } else {
                        rec.contactName
                    }
                    rec.copy(source = newSource, contactName = newName)
                }
                if (looksLikePhoneNumber(cleanedName)) {
                    resolveVoipPhoneNumberAsync(targetId, cleanedName)
                }
            }
        }
    }

    private fun pickBestVoipContext(
        liveScan: DetectedVoipContext?,
        recentVoip: DetectedVoipContext?
    ): DetectedVoipContext? = when {
        liveScan != null && liveScan.isConfirmedCall && liveScan.callerName.isNotBlank() -> liveScan
        recentVoip != null && recentVoip.isConfirmedCall && recentVoip.callerName.isNotBlank() -> recentVoip
        liveScan != null && liveScan.callerName.isNotBlank() -> liveScan
        recentVoip != null && recentVoip.callerName.isNotBlank() -> recentVoip
        liveScan != null -> liveScan
        else -> recentVoip
    }

    private fun reclassifyActiveCellularAsVoip(
        voipSource: CallSource,
        callerName: String,
        isConfirmedCall: Boolean
    ) {
        if (captureEngine == null || activeSource != CallSource.CELLULAR || !voipSource.isVoip) return
        cellularCallActive = false
        voipCallActive = true
        activeSource = voipSource
        val resolvedName = callerName.trim().ifBlank { voipSource.displayName }
        activeContactName = resolvedName
        activeVoipNameConfirmed = isConfirmedCall && !isGenericContactName(resolvedName, voipSource)
        if (looksLikePhoneNumber(resolvedName)) {
            activePhoneNumber = resolvedName
            resolveVoipPhoneNumberAsync(activeRecordingId, resolvedName)
        }
        repository.updateLiveState {
            it.copy(
                source = activeSource,
                contactName = activeContactName,
                phoneNumber = activePhoneNumber
            )
        }
        val chosenAudioSource = repository.settings.value.voipAudioSource
        showActiveRecordingNotification(
            title = if (isPaused) "Recording Paused" else "Recording ${activeSource.displayName}",
            text = "$activeContactName • ${chosenAudioSource.displayName}"
        )
        repository.addRouteEvent(
            RouteDiagnosticEvent(
                routeName = activeSource.displayName,
                actionTaken = "Identified Telecom VoIP call as ${activeSource.displayName} ($activeContactName)",
                protectedCellularCall = true
            )
        )
        startVoipCallerRescan(activeRecordingId)
    }

    private fun applyVoipCallerUpdate(
        source: CallSource,
        callerName: String,
        isConfirmedCall: Boolean
    ) {
        var changed = false
        if (source.isVoip && source != CallSource.OTHER_VOIP &&
            (activeSource == CallSource.OTHER_VOIP || isConfirmedCall)
        ) {
            if (activeSource != source) {
                activeSource = source
                changed = true
            }
        }
        val canReplaceName = callerName.isNotBlank() && (
            isGenericContactName(activeContactName, activeSource) ||
                (isConfirmedCall && !activeVoipNameConfirmed)
            )
        if (canReplaceName && activeContactName != callerName) {
            activeContactName = callerName
            if (isConfirmedCall) activeVoipNameConfirmed = true
            if (looksLikePhoneNumber(callerName)) {
                activePhoneNumber = callerName
                resolveVoipPhoneNumberAsync(activeRecordingId, callerName)
            }
            changed = true
            repository.addRouteEvent(
                RouteDiagnosticEvent(
                    routeName = activeSource.displayName,
                    actionTaken = "Detected VoIP callee: $activeContactName",
                    protectedCellularCall = true
                )
            )
        }
        if (changed) {
            repository.updateLiveState {
                it.copy(
                    source = activeSource,
                    contactName = activeContactName,
                    phoneNumber = activePhoneNumber
                )
            }
            val chosenAudioSource = repository.settings.value.voipAudioSource
            showActiveRecordingNotification(
                title = if (isPaused) "Recording Paused" else "Recording ${activeSource.displayName}",
                text = "$activeContactName • ${chosenAudioSource.displayName}"
            )
        }
    }

    private fun isGenericContactName(name: String, source: CallSource): Boolean {
        val t = name.trim()
        if (t.isBlank()) return true
        return t.equals(source.displayName, ignoreCase = true) ||
            t.endsWith("Call", ignoreCase = true) ||
            t.equals("Google Meet", ignoreCase = true) ||
            t.equals("WhatsApp Business", ignoreCase = true) ||
            t.equals("Unknown", ignoreCase = true) ||
            t.equals("Unknown Caller", ignoreCase = true)
    }

    private fun looksLikePhoneNumber(value: String): Boolean {
        val t = value.trim()
        if (t.length < 6) return false
        val digits = t.count { it.isDigit() }
        if (digits < 6) return false
        return t.all { it.isDigit() || it == '+' || it == '-' || it == ' ' || it == '(' || it == ')' || it == '.' }
    }

    private fun resolveVoipPhoneNumberAsync(recordingId: String, rawNumber: String) {
        scope.launch(Dispatchers.IO) {
            val resolved = ContactLookup.resolveName(context, rawNumber)
            if (resolved.isBlank() || resolved == rawNumber) return@launch
            handler.post {
                if (activeRecordingId == recordingId && captureEngine != null) {
                    activeContactName = resolved
                    activePhoneNumber = rawNumber
                    repository.updateLiveState {
                        it.copy(contactName = resolved, phoneNumber = rawNumber)
                    }
                    val chosenAudioSource = repository.settings.value.voipAudioSource
                    showActiveRecordingNotification(
                        title = if (isPaused) "Recording Paused" else "Recording ${activeSource.displayName}",
                        text = "$resolved • ${chosenAudioSource.displayName}"
                    )
                } else {
                    repository.updateRecording(recordingId) { rec ->
                        rec.copy(contactName = resolved, phoneNumber = rawNumber)
                    }
                }
            }
        }
    }

    private fun startVoipCallerRescan(recordingId: String) {
        voipNameScanJob?.cancel()
        voipNameScanJob = scope.launch {
            val probeDelaysMs = longArrayOf(600L, 1400L, 2500L, 4000L, 7000L)
            for (waitMs in probeDelaysMs) {
                delay(waitMs)
                if (!isActive || captureEngine == null || activeRecordingId != recordingId || !activeSource.isVoip) {
                    break
                }
                val stillNeedsInfo = activeSource == CallSource.OTHER_VOIP ||
                    isGenericContactName(activeContactName, activeSource) ||
                    !activeVoipNameConfirmed
                if (!stillNeedsInfo) break

                val preferred = if (activeSource == CallSource.OTHER_VOIP) null else activeSource
                val scanned = CallVaultAccessibilityService.scanActiveVoipCallerNow(preferred)
                if (scanned != null) {
                    applyVoipCallerUpdate(
                        source = scanned.source,
                        callerName = scanned.callerName,
                        isConfirmedCall = scanned.isConfirmedCall
                    )
                }
            }
        }
    }

    private fun onCellularCallStateChanged(state: Int, phoneNumber: String) {
        val settings = repository.settings.value
        if (!settings.autoRecordEnabled) return

        when (state) {
            TelephonyManager.CALL_STATE_RINGING -> {
                lastCellularDirection = CallDirection.INCOMING
                if (phoneNumber.isNotBlank()) lastCellularNumber = phoneNumber
            }
            TelephonyManager.CALL_STATE_OFFHOOK -> {
                if (app.playerController.state.value.isPlaying) {
                    app.playerController.pause()
                }
                val number = phoneNumber.ifBlank { lastCellularNumber }
                val amMode = audioManager?.mode ?: AudioManager.MODE_NORMAL
                val hasVoipPlayback = hasExternalVoipPlayback()
                val hasVoipRecording = hasExternalVoipRecording()
                val isVoipMode = amMode == AudioManager.MODE_IN_COMMUNICATION ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && amMode == AudioManager.MODE_COMMUNICATION_REDIRECT)
                val liveVoip = if (number.isBlank() && amMode != AudioManager.MODE_IN_CALL) {
                    CallVaultAccessibilityService.scanActiveVoipCallerNow()
                } else null
                val recentVoip = if (number.isBlank() && amMode != AudioManager.MODE_IN_CALL) {
                    CallVaultAccessibilityService.recentVoipContext(maxAgeMs = 25_000L)
                } else null
                val voipCtx = pickBestVoipContext(liveVoip, recentVoip)

                val isVoipDisguisedAsOffhook = isVoipDisguisedAsCellularOffhook(
                    phoneNumber = number,
                    audioMode = amMode,
                    isVoipAudioMode = isVoipMode,
                    hasVoipPlayback = hasVoipPlayback || hasVoipRecording,
                    hasLiveVoipWindow = liveVoip != null,
                    hasConfirmedRecentVoip = recentVoip?.isConfirmedCall == true
                )

                if (isVoipDisguisedAsOffhook) {
                    if (captureEngine == null) {
                        val detectedSource = voipCtx?.source ?: CallSource.OTHER_VOIP
                        val sourceAllowed = detectedSource in settings.enabledSources ||
                            (detectedSource == CallSource.OTHER_VOIP && settings.enabledSources.any { it.isVoip })
                        if (sourceAllowed) {
                            cellularCallActive = false
                            voipCallActive = true
                            idleModeConfirmTicks = 0
                            val detectedCaller = voipCtx?.callerName?.takeIf { it.isNotBlank() }
                                ?: detectedSource.displayName
                            startRecording(
                                source = detectedSource,
                                direction = lastCellularDirection ?: CallDirection.OUTGOING,
                                contactName = detectedCaller,
                                phoneNumber = if (looksLikePhoneNumber(detectedCaller)) detectedCaller else ""
                            )
                        }
                    }
                    return
                }

                if (CallSource.CELLULAR !in settings.enabledSources) return

                if (captureEngine == null) {
                    voipCallActive = false
                    cellularCallActive = true
                    idleModeConfirmTicks = 0
                    val direction = lastCellularDirection ?: CallDirection.OUTGOING
                    val resolvedName = if (number.isNotBlank()) {
                        ContactLookup.resolveName(context, number)
                    } else {
                        "Normal Call"
                    }
                    startRecording(
                        source = CallSource.CELLULAR,
                        direction = direction,
                        contactName = resolvedName,
                        phoneNumber = number
                    )
                } else if (
                    shouldApplyCellularNumberToActiveRecording(
                        activeSource = activeSource,
                        incomingNumber = phoneNumber,
                        activePhoneNumber = activePhoneNumber,
                        activeContactName = activeContactName,
                        callElapsedMs = (System.currentTimeMillis() - startedAtMillis).coerceAtLeast(0L)
                    )
                ) {
                    activePhoneNumber = phoneNumber
                    activeContactName = ContactLookup.resolveName(context, phoneNumber)
                    repository.updateLiveState {
                        it.copy(contactName = activeContactName, phoneNumber = activePhoneNumber)
                    }
                }
            }
            TelephonyManager.CALL_STATE_IDLE -> {
                if (cellularCallActive) {
                    cellularCallActive = false
                    lastCellularEndedAtMillis = System.currentTimeMillis()
                    if (activeSource == CallSource.CELLULAR) {
                        stopRecording()
                    }
                } else if (
                    voipCallActive &&
                    !hasExternalVoipPlayback() &&
                    !hasExternalVoipRecording() &&
                    audioManager?.mode == AudioManager.MODE_NORMAL
                ) {
                    voipCallActive = false
                    stopRecording()
                }
                lastCellularDirection = null
                lastCellularNumber = ""
            }
        }
    }

    private fun pollCallAndAudioState() {
        val settings = repository.settings.value
        if (!settings.autoRecordEnabled) return

        // Self-heal stale flags if captureEngine already stopped without clearing state
        if (captureEngine == null && (cellularCallActive || voipCallActive) &&
            (System.currentTimeMillis() - startedAtMillis) > 2_500L
        ) {
            cellularCallActive = false
            voipCallActive = false
            idleModeConfirmTicks = 0
        }

        if (captureEngine != null && !silenceWarningLogged && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val silenced = runCatching {
                audioManager?.activeRecordingConfigurations?.any { it.isClientSilenced } == true
            }.getOrDefault(false)
            if (silenced) {
                silenceWarningLogged = true
                repository.addRouteEvent(
                    RouteDiagnosticEvent(
                        routeName = "Android Audio Lock",
                        actionTaken = "OS flagged clientSilenced=true; auto-probing alternate audio source…",
                        protectedCellularCall = false
                    )
                )
            }
        }

        // Signal 1: Safe TelephonyManager.callState polling (Dual-SIM & VoLTE/5G)
        val hasPhoneState = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
        if (hasPhoneState) {
            @Suppress("DEPRECATION")
            val tmState = runCatching { telephonyManager?.callState }.getOrNull()
            if (tmState == TelephonyManager.CALL_STATE_OFFHOOK && captureEngine == null) {
                onCellularCallStateChanged(TelephonyManager.CALL_STATE_OFFHOOK, lastCellularNumber)
                return
            } else if (tmState == TelephonyManager.CALL_STATE_RINGING && lastCellularDirection == null) {
                lastCellularDirection = CallDirection.INCOMING
            }
        }

        // Signals 2, 3, 4: AudioManager mode + VoIP playback + VoIP mic recording + Accessibility
        val am = audioManager ?: return
        handleAudioMode(am.mode, hasExternalVoipPlayback(), hasExternalVoipRecording())
    }

    private fun isOwnEarpiecePlaybackActive(): Boolean =
        app.playerController.isEarpiecePlaybackOrCooldownActive()

    private fun hasExternalVoipPlayback(
        configs: List<AudioPlaybackConfiguration>? = null
    ): Boolean {
        if (isOwnEarpiecePlaybackActive()) return false

        val list = configs ?: runCatching { audioManager?.activePlaybackConfigurations }.getOrNull() ?: return false
        return list.any { cfg ->
            // Only real VOICE_COMMUNICATION streams — NEVER USAGE_VOICE_COMMUNICATION_SIGNALLING
            // (DTMF keypad / disconnect / carrier tones from Dialer or Phone Link/Smart Connect).
            cfg.audioAttributes.usage == AudioAttributes.USAGE_VOICE_COMMUNICATION
        }
    }

    private fun hasExternalVoipRecording(
        configs: List<AudioRecordingConfiguration>? = null
    ): Boolean {
        val list = configs ?: runCatching { audioManager?.activeRecordingConfigurations }.getOrNull() ?: return false
        return list.any { cfg ->
            // CallVault records using VOICE_RECOGNITION (6), never VOICE_COMMUNICATION (7),
            // so seeing an un-silenced VOICE_COMMUNICATION (7) means an external VoIP app
            // actively has the call microphone open!
            val notSilenced = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) !cfg.isClientSilenced else true
            cfg.clientAudioSource == MediaRecorder.AudioSource.VOICE_COMMUNICATION && notSilenced
        }
    }

    private fun handleAudioMode(
        mode: Int,
        voipPlaybackActive: Boolean,
        voipRecordingActive: Boolean = false
    ) {
        val settings = repository.settings.value
        if (!settings.autoRecordEnabled) return

        val ownEarpiecePlaying = isOwnEarpiecePlaybackActive()

        val isCellularAudioMode = mode == AudioManager.MODE_IN_CALL ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && mode == AudioManager.MODE_CALL_REDIRECT)

        val isCommMode = mode == AudioManager.MODE_IN_COMMUNICATION ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && mode == AudioManager.MODE_COMMUNICATION_REDIRECT)

        val withinCellularCooldown = (System.currentTimeMillis() - lastCellularEndedAtMillis) < 3_000L

        val tmIdle = runCatching {
            val hasPhone = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_PHONE_STATE
            ) == PackageManager.PERMISSION_GRANTED
            @Suppress("DEPRECATION")
            !hasPhone || telephonyManager?.callState == TelephonyManager.CALL_STATE_IDLE
        }.getOrDefault(true)

        val liveScan = if (!isCellularAudioMode) {
            CallVaultAccessibilityService.scanActiveVoipCallerNow()
        } else null
        val accessibilityLiveCall = liveScan?.isActiveConnectedCall == true

        val isVoipAudioMode = shouldDetectVoipCall(
            audioMode = mode,
            isCellularAudioMode = isCellularAudioMode,
            withinCellularCooldown = withinCellularCooldown,
            isOwnEarpiecePlaying = ownEarpiecePlaying,
            hasVoipPlayback = voipPlaybackActive,
            hasVoipRecording = voipRecordingActive,
            hasAccessibilityConnectedCall = accessibilityLiveCall
        )

        val hasRealVoipSignal = shouldStartNewVoipRecording(
            hasVoipRecording = voipRecordingActive,
            hasVoipPlayback = voipPlaybackActive,
            hasAccessibilityConnectedCall = accessibilityLiveCall,
            isTelecomIdle = tmIdle
        )

        when {
            isCellularAudioMode && !withinCellularCooldown -> {
                idleModeConfirmTicks = 0
                staleCommModeTicks = 0
                if (captureEngine == null && CallSource.CELLULAR in settings.enabledSources) {
                    if (app.playerController.state.value.isPlaying) {
                        app.playerController.pause()
                    }
                    voipCallActive = false
                    cellularCallActive = true
                    val contact = if (lastCellularNumber.isNotBlank()) {
                        ContactLookup.resolveName(context, lastCellularNumber)
                    } else {
                        "Normal Call"
                    }
                    startRecording(
                        source = CallSource.CELLULAR,
                        direction = lastCellularDirection ?: CallDirection.OUTGOING,
                        contactName = contact,
                        phoneNumber = lastCellularNumber
                    )
                }
            }
            isVoipAudioMode -> {
                idleModeConfirmTicks = 0

                val recentVoip = CallVaultAccessibilityService.recentVoipContext(maxAgeMs = 90_000L)
                    ?.takeIf { it.timestampMillis > lastVoipEndedAtMillis }
                val bestVoip = pickBestVoipContext(liveScan, recentVoip)
                val detectedSource = bestVoip?.source ?: CallSource.OTHER_VOIP
                val detectedCaller = bestVoip?.callerName?.takeIf { it.isNotBlank() }
                    ?: detectedSource.displayName

                // If an active VoIP recording has NO external VoIP mic, NO live call UI, and Telecom IDLE
                // (only stuck MODE_IN_COMMUNICATION or a ghost AudioPlaybackConfiguration handle from
                // Phone Link / Huawei Audio / WhatsApp post-hangup), auto-stop cleanly after 5s!
                if (captureEngine != null && activeSource.isVoip) {
                    val holdActive = shouldKeepActiveVoipRecording(
                        activeSource = activeSource,
                        hasVoipRecording = voipRecordingActive,
                        hasAccessibilityConnectedCall = accessibilityLiveCall,
                        isTelecomIdle = tmIdle,
                        isCommMode = isCommMode
                    )
                    if (!holdActive) {
                        staleCommModeTicks++
                        if (staleCommModeTicks >= 5) {
                            repository.addRouteEvent(
                                RouteDiagnosticEvent(
                                    routeName = activeSource.displayName,
                                    actionTaken = "Auto-stopped stale VoIP recording (mic=false, ui=false, tmIdle=true, mode=$mode, pb=$voipPlaybackActive)",
                                    protectedCellularCall = false
                                )
                            )
                            voipCallActive = false
                            staleCommModeTicks = 0
                            stopRecording()
                        }
                        return
                    }
                    staleCommModeTicks = 0
                }

                if (!hasRealVoipSignal) return

                // If Telecom CALL_STATE_OFFHOOK started this VoIP call as CELLULAR ("Normal Call")
                // a moment before AudioMode shifted to MODE_IN_COMMUNICATION, reclassify it now!
                if (captureEngine != null &&
                    activeSource == CallSource.CELLULAR &&
                    activePhoneNumber.isBlank() &&
                    isGenericContactName(activeContactName, CallSource.CELLULAR)
                ) {
                    reclassifyActiveCellularAsVoip(
                        voipSource = detectedSource,
                        callerName = bestVoip?.callerName.orEmpty(),
                        isConfirmedCall = bestVoip?.isConfirmedCall == true
                    )
                    return
                }

                val allowedToStart = shouldAllowVoipStart(
                    detectedSource = detectedSource,
                    enabledSources = settings.enabledSources,
                    hasVoipRecording = voipRecordingActive,
                    isCommMode = isCommMode,
                    hasKnownVoipContext = bestVoip != null
                )

                if (captureEngine == null && allowedToStart) {
                    if (app.playerController.state.value.isPlaying) {
                        app.playerController.pause()
                    }
                    cellularCallActive = false
                    voipCallActive = true
                    staleCommModeTicks = 0
                    repository.addRouteEvent(
                        RouteDiagnosticEvent(
                            routeName = detectedSource.displayName,
                            actionTaken = "VoIP trigger: src=${detectedSource.name} mic=$voipRecordingActive pb=$voipPlaybackActive ui=$accessibilityLiveCall tmIdle=$tmIdle mode=$mode",
                            protectedCellularCall = true
                        )
                    )
                    startRecording(
                        source = detectedSource,
                        direction = lastCellularDirection ?: CallDirection.INCOMING,
                        contactName = detectedCaller,
                        phoneNumber = if (looksLikePhoneNumber(detectedCaller)) detectedCaller else ""
                    )
                }
            }
            else -> {
                staleCommModeTicks = 0
                val shouldStop = shouldAutoStopOnIdle(
                    hasActiveEngine = captureEngine != null,
                    activeSource = activeSource,
                    voipCallActive = voipCallActive,
                    cellularCallActive = cellularCallActive,
                    isTelecomIdle = tmIdle
                )
                if (shouldStop) {
                    idleModeConfirmTicks++
                    if (idleModeConfirmTicks >= 2) {
                        if (cellularCallActive || activeSource == CallSource.CELLULAR) {
                            lastCellularEndedAtMillis = System.currentTimeMillis()
                        }
                        voipCallActive = false
                        cellularCallActive = false
                        idleModeConfirmTicks = 0
                        if (activeSource != CallSource.MANUAL) {
                            stopRecording()
                        }
                    }
                }
            }
        }
    }

    fun startRecording(
        source: CallSource,
        direction: CallDirection,
        contactName: String,
        phoneNumber: String = ""
    ) {
        handler.post {
            if (captureEngine != null) return@post

            val hasMic = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasMic) {
                repository.addRouteEvent(
                    RouteDiagnosticEvent(
                        routeName = "Permissions",
                        actionTaken = "Skipped ${source.displayName} — RECORD_AUDIO not granted"
                    )
                )
                return@post
            }

            acquireRecordingWakeLock()

            val settings = repository.settings.value
            activeRecordingId = UUID.randomUUID().toString()
            activeSource = source
            activeDirection = direction
            activeContactName = contactName
            activePhoneNumber = phoneNumber
            voipCallActive = source.isVoip
            cellularCallActive = (source == CallSource.CELLULAR)
            idleModeConfirmTicks = 0
            staleCommModeTicks = 0
            activeVoipNameConfirmed = source.isVoip && !isGenericContactName(contactName, source)
            startedAtMillis = System.currentTimeMillis()
            activeCallSawRingingUi = false
            activeCallAnsweredAtMillis = if (direction == CallDirection.INCOMING || source == CallSource.MANUAL) {
                startedAtMillis
            } else {
                0L
            }
            isPaused = false
            silenceWarningLogged = false

            val baseFileName = CallRecording.buildCanonicalBaseName(
                startedAtMillis = startedAtMillis,
                contactName = contactName,
                phoneNumber = phoneNumber,
                source = source
            )

            val chosenAudioSource = if (source == CallSource.CELLULAR) {
                settings.cellularAudioSource
            } else {
                settings.voipAudioSource
            }

            val protectSpeakerToggle = settings.safeSpeakerToggleGuard &&
                (source == CallSource.CELLULAR || source == CallSource.MANUAL)
            val pauseOnSpeaker = protectSpeakerToggle &&
                settings.pauseOnCellularSpeaker &&
                source == CallSource.CELLULAR
            val stopAfterSpeakerOff = protectSpeakerToggle &&
                settings.stopAfterSpeakerOff &&
                source == CallSource.CELLULAR

            if (!CallVaultAccessibilityService.isRunning.value && source != CallSource.MANUAL) {
                showAccessibilityOffAlertNotification()
            }

            showActiveRecordingNotification(
                title = "Recording ${source.displayName}",
                text = "$contactName • ${chosenAudioSource.displayName}"
            )

            // Create AudioRouteGuard first so we can check initialSpeakerOn before opening AudioRecord
            var engineRef: SafeAudioCaptureEngine? = null
            val guard = AudioRouteGuard(context) { routeLabel, isSpeakerOn ->
                repository.updateLiveState { it.copy(currentAudioRoute = routeLabel) }
                val activeEngine = engineRef
                if (protectSpeakerToggle && activeEngine != null) {
                    activeEngine.setSpeakerHoldOff(isSpeakerOn, routeLabel)
                } else {
                    repository.addRouteEvent(
                        RouteDiagnosticEvent(
                            routeName = routeLabel,
                            actionTaken = "Audio route changed (passive observation)",
                            protectedCellularCall = false
                        )
                    )
                }
            }
            val initialSpeakerOn = runCatching { guard.isSpeakerphoneActive() }.getOrDefault(false)
            val initialRoute = runCatching { guard.currentRouteLabel() }.getOrDefault("Earpiece")

            val engine = SafeAudioCaptureEngine(
                outputDir = repository.recordingsDir,
                baseFileName = baseFileName,
                preferredFormat = settings.audioFormat,
                preferredSource = chosenAudioSource,
                isCellularCall = (source == CallSource.CELLULAR),
                sampleRateHz = settings.sampleRateHz,
                aacBitrateBps = settings.aacBitrateBps,
                gainBoost = settings.gainBoost,
                safeRouteHandoffEnabled = protectSpeakerToggle,
                pauseWhileOnSpeaker = pauseOnSpeaker,
                stopCaptureAfterSpeakerOff = stopAfterSpeakerOff,
                initialSpeakerOn = initialSpeakerOn,
                routeSettleDelayMs = settings.speakerSettleDelayMs,
                isOsSilenced = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        runCatching {
                            audioManager?.activeRecordingConfigurations?.any { it.isClientSilenced } == true
                        }.getOrDefault(false)
                    } else {
                        false
                    }
                },
                onAmplitude = { amp ->
                    repository.updateLiveState { it.copy(amplitudeLevel = amp) }
                },
                onDiagnostic = { msg ->
                    repository.addRouteEvent(
                        RouteDiagnosticEvent(
                            routeName = source.displayName,
                            actionTaken = msg,
                            protectedCellularCall = protectSpeakerToggle
                        )
                    )
                },
                onRouteHandoffState = { inProgress, routeDesc, count ->
                    repository.updateLiveState {
                        it.copy(
                            isRouteHandoffActive = inProgress,
                            currentAudioRoute = routeDesc,
                            speakerGuardHandoffs = count
                        )
                    }
                    repository.addRouteEvent(
                        RouteDiagnosticEvent(
                            routeName = routeDesc,
                            actionTaken = if (inProgress) {
                                if (pauseOnSpeaker) {
                                    "AudioRecord released & paused while on Speaker so Speaker OFF never mutes"
                                } else {
                                    "Pre-released AudioRecord cleanly so cellular audio HAL switches without mute"
                                }
                            } else {
                                "HAL settled (${settings.speakerSettleDelayMs}ms) — resumed seamlessly into same file"
                            },
                            protectedCellularCall = protectSpeakerToggle
                        )
                    )
                }
            )
            engineRef = engine

            runCatching { guard.start() }
            routeGuard = guard

            repository.updateLiveState {
                LiveRecordingState(
                    isRecording = true,
                    isPaused = false,
                    isRouteHandoffActive = pauseOnSpeaker && initialSpeakerOn,
                    contactName = contactName,
                    phoneNumber = phoneNumber,
                    source = source,
                    direction = direction,
                    elapsedMillis = 0L,
                    amplitudeLevel = 0f,
                    currentAudioRoute = initialRoute,
                    speakerGuardHandoffs = 0
                )
            }

            captureEngine = engine
            engine.start()
            startElapsedTicker()

            if (source.isVoip) {
                if (looksLikePhoneNumber(activeContactName)) {
                    resolveVoipPhoneNumberAsync(activeRecordingId, activeContactName)
                }
                startVoipCallerRescan(activeRecordingId)
            }
        }
    }

    fun togglePause() {
        handler.post {
            val engine = captureEngine ?: return@post
            isPaused = !isPaused
            engine.setPaused(isPaused)
            repository.updateLiveState { it.copy(isPaused = isPaused) }
            showActiveRecordingNotification(
                title = if (isPaused) "Recording Paused" else "Recording ${activeSource.displayName}",
                text = activeContactName
            )
        }
    }

    fun preReleaseForSpeakerToggle(reason: String) {
        // AudioRouteGuard is authoritative for Speaker ON/OFF; poke an immediate poll
        // instead of double-firing a redundant second handoff after Earpiece already settled.
        if (captureEngine == null) return
        if (activeSource == CallSource.CELLULAR || activeSource == CallSource.MANUAL) {
            routeGuard?.checkNow()
        }
    }

    fun simulateSpeakerToggle() {
        handler.post {
            captureEngine?.triggerSafeRouteHandoff("Loudspeaker ↔ Earpiece (Test)")
        }
    }

    fun stopRecording() {
        handler.post {
            timerJob?.cancel()
            timerJob = null
            voipNameScanJob?.cancel()
            voipNameScanJob = null
            runCatching { routeGuard?.stop() }
            routeGuard = null
            releaseRecordingWakeLock()
            cellularCallActive = false
            voipCallActive = false
            idleModeConfirmTicks = 0

            val engine = captureEngine ?: return@post
            captureEngine = null
            val result = runCatching { engine.stop() }.getOrNull()

            repository.updateLiveState { LiveRecordingState(isRecording = false) }
            clearActiveRecordingNotification()

            val finishedId = activeRecordingId
            var finishedSource = activeSource
            val finishedStartedAt = startedAtMillis
            var finishedNumber = activePhoneNumber
            val finishedDirection = activeDirection
            var finishedContact = activeContactName
            val finishedSawRingingUi = activeCallSawRingingUi
            val finishedAnsweredAtMillis = activeCallAnsweredAtMillis
            val screenInteractiveAtEnd = runCatching {
                (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: true
            }.getOrDefault(true)

            // Final VoIP callee rescue check before saving
            if (finishedSource.isVoip &&
                (finishedSource == CallSource.OTHER_VOIP || isGenericContactName(finishedContact, finishedSource))
            ) {
                val preferred = if (finishedSource == CallSource.OTHER_VOIP) null else finishedSource
                val rescued = CallVaultAccessibilityService.scanActiveVoipCallerNow(preferred)
                    ?: CallVaultAccessibilityService.recentVoipContext(maxAgeMs = 30_000L)
                if (rescued != null) {
                    if (finishedSource == CallSource.OTHER_VOIP && rescued.source != CallSource.OTHER_VOIP) {
                        finishedSource = rescued.source
                    }
                    if (rescued.callerName.isNotBlank() && isGenericContactName(finishedContact, finishedSource)) {
                        finishedContact = rescued.callerName
                        if (looksLikePhoneNumber(finishedContact)) {
                            finishedNumber = finishedContact
                        }
                    }
                }
            }

            val wallElapsedMs = (System.currentTimeMillis() - finishedStartedAt).coerceAtLeast(0L)
            if (result == null || !result.outputFile.exists() || result.fileSizeBytes <= 500L ||
                (finishedSource != CallSource.MANUAL && wallElapsedMs < 1500L)
            ) {
                repository.addRouteEvent(
                    RouteDiagnosticEvent(
                        routeName = finishedSource.displayName,
                        actionTaken = "Skipped saving short/empty recording (wall=${wallElapsedMs}ms, size=${result?.fileSizeBytes ?: 0}B)",
                        protectedCellularCall = false
                    )
                )
                runCatching { result?.outputFile?.delete() }
                return@post
            }

            val settings = repository.settings.value
            val initialSync = if (settings.isDriveConnected && settings.driveAutoSync) {
                SyncStatus.QUEUED
            } else {
                SyncStatus.LOCAL_ONLY
            }

            val recording = CallRecording(
                id = finishedId,
                contactName = finishedContact,
                phoneNumber = finishedNumber,
                source = finishedSource,
                direction = finishedDirection,
                filePath = result.outputFile.absolutePath,
                fileName = result.outputFile.name,
                format = result.formatUsed,
                startedAtMillis = finishedStartedAt,
                durationMillis = result.durationMillis,
                fileSizeBytes = result.fileSizeBytes,
                waveform = result.waveform,
                syncStatus = initialSync,
                speakerGuardHandoffs = result.speakerGuardHandoffs
            )
            repository.addRecording(recording)
            repository.runAutoCleanupIfNeeded()

            staleCommModeTicks = 0
            if (finishedSource.isVoip) {
                lastVoipRecordingId = finishedId
                lastVoipEndedAtMillis = System.currentTimeMillis()
                CallVaultAccessibilityService.clearLastVoipContext()
            }

            val rawPeak = result.maxRawPeak
            repository.addRouteEvent(
                RouteDiagnosticEvent(
                    routeName = finishedSource.displayName,
                    actionTaken = "Saved ${recording.fileName} (${recording.durationMillis / 1000}s, ${recording.fileSizeBytes / 1024} KB, src=${result.audioSourceUsed}, rawPeak=${String.format(Locale.US, "%.3f", rawPeak)})",
                    protectedCellularCall = rawPeak > 0.01f
                )
            )

            // Resolve exact Contact Name + Full Phone Number, apply Only-Save-Answered filter +
            // leading ring trim, sync canonical date-first filename, and THEN enqueue cloud upload!
            scope.launch(Dispatchers.IO) {
                var discardedAsUnanswered = false
                try {
                    var callLogDurationSec = -1L
                    var resolvedDirection = finishedDirection
                    var resolvedSource = finishedSource

                    if (finishedSource == CallSource.CELLULAR) {
                        delay(1100L)
                        val resolved = CallLogLookup.resolveLatestCellularCall(
                            context = context,
                            callStartedAtMillis = finishedStartedAt,
                            fallbackNumber = finishedNumber
                        )
                        if (resolved != null) {
                            callLogDurationSec = resolved.durationSeconds
                            resolvedDirection = resolved.direction ?: resolvedDirection
                            resolvedSource = resolved.voipSource ?: resolvedSource
                            repository.updateRecording(finishedId) { rec ->
                                rec.copy(
                                    source = resolved.voipSource ?: rec.source,
                                    contactName = resolved.displayName.ifBlank { rec.contactName },
                                    phoneNumber = resolved.phoneNumber.ifBlank { rec.phoneNumber },
                                    direction = resolved.direction ?: rec.direction
                                )
                            }
                        } else if (isGenericContactName(finishedContact, CallSource.CELLULAR)) {
                            val voipFallback = CallVaultAccessibilityService.recentVoipContext(
                                maxAgeMs = (wallElapsedMs + 45_000L).coerceAtLeast(90_000L)
                            )
                            if (voipFallback != null && voipFallback.isConfirmedCall) {
                                resolvedSource = voipFallback.source
                                val rawCaller = voipFallback.callerName.trim()
                                val displayName = when {
                                    rawCaller.isBlank() -> voipFallback.source.displayName
                                    looksLikePhoneNumber(rawCaller) -> ContactLookup.resolveName(context, rawCaller)
                                    else -> rawCaller
                                }
                                val phoneFromContact = if (looksLikePhoneNumber(rawCaller)) {
                                    rawCaller
                                } else {
                                    ContactLookup.resolvePhoneNumberByName(context, displayName)
                                }
                                repository.updateRecording(finishedId) { rec ->
                                    rec.copy(
                                        source = voipFallback.source,
                                        contactName = displayName,
                                        phoneNumber = phoneFromContact.ifBlank { rec.phoneNumber }
                                    )
                                }
                            }
                        }
                    } else if (finishedSource.isVoip) {
                        delay(1100L)
                        val voipLog = CallLogLookup.resolveLatestCellularCall(
                            context = context,
                            callStartedAtMillis = finishedStartedAt,
                            fallbackNumber = finishedNumber,
                            expectedVoipSource = finishedSource
                        )
                        if (voipLog != null) {
                            callLogDurationSec = voipLog.durationSeconds
                            resolvedDirection = voipLog.direction ?: resolvedDirection
                            repository.updateRecording(finishedId) { rec ->
                                rec.copy(
                                    direction = voipLog.direction ?: rec.direction,
                                    phoneNumber = rec.phoneNumber.ifBlank { voipLog.phoneNumber }
                                )
                            }
                        }
                        if (looksLikePhoneNumber(finishedContact)) {
                            val resolvedName = ContactLookup.resolveName(context, finishedContact)
                            repository.updateRecording(finishedId) { rec ->
                                rec.copy(
                                    contactName = resolvedName.ifBlank { rec.contactName },
                                    phoneNumber = rec.phoneNumber.ifBlank { finishedContact }
                                )
                            }
                        } else if (finishedNumber.isBlank() && !isGenericContactName(finishedContact, finishedSource)) {
                            val matchedPhone = ContactLookup.resolvePhoneNumberByName(context, finishedContact)
                            if (matchedPhone.isNotBlank()) {
                                repository.updateRecording(finishedId) { rec ->
                                    rec.copy(phoneNumber = matchedPhone)
                                }
                            }
                        }
                    }

                    // Evaluate "Only Save Answered Calls" (discard unanswered + trim leading ringing)
                    val decision = evaluatePostCallAnsweredFilter(
                        onlySaveAnsweredCalls = settings.onlySaveAnsweredCalls,
                        source = resolvedSource,
                        direction = resolvedDirection,
                        recordedDurationMs = result.durationMillis,
                        startedAtMillis = finishedStartedAt,
                        answeredAtMillis = finishedAnsweredAtMillis,
                        sawRingingUi = finishedSawRingingUi,
                        screenWasInteractiveAtEnd = screenInteractiveAtEnd,
                        callLogDurationSec = callLogDurationSec
                    )
                    if (decision.shouldDiscard) {
                        discardedAsUnanswered = true
                        repository.deleteRecordings(setOf(finishedId))
                        repository.addRouteEvent(
                            RouteDiagnosticEvent(
                                routeName = resolvedSource.displayName,
                                actionTaken = "Skipped unanswered call (${decision.reason})",
                                protectedCellularCall = false
                            )
                        )
                        return@launch
                    }

                    if (decision.trimLeadMillis >= 1_500L && result.formatUsed == com.chouaibe.callvault.model.AudioFormatOption.WAV_PCM) {
                        val currentRec = repository.getRecordingById(finishedId)
                        if (currentRec != null) {
                            val trimmed = com.chouaibe.callvault.audio.WavTrimmer.trimLeadingMillis(
                                wavFile = java.io.File(currentRec.filePath),
                                trimMs = decision.trimLeadMillis
                            )
                            if (trimmed != null) {
                                repository.updateRecording(finishedId) { rec ->
                                    rec.copy(
                                        durationMillis = trimmed.durationMillis,
                                        fileSizeBytes = trimmed.fileSizeBytes,
                                        waveform = trimmed.waveform
                                    )
                                }
                                repository.addRouteEvent(
                                    RouteDiagnosticEvent(
                                        routeName = resolvedSource.displayName,
                                        actionTaken = "Trimmed ${decision.trimLeadMillis / 1000}s of ringing before pickup",
                                        protectedCellularCall = true
                                    )
                                )
                            }
                        }
                    }

                    repository.syncLocalFileName(finishedId)
                } finally {
                    if (!discardedAsUnanswered && initialSync == SyncStatus.QUEUED) {
                        DriveUploadWorker.enqueueSingle(context, finishedId, settings.driveWifiOnly)
                    }
                }
            }
        }
    }

    private fun startElapsedTicker() {
        timerJob?.cancel()
        timerJob = scope.launch {
            while (isActive) {
                val elapsed = System.currentTimeMillis() - startedAtMillis
                repository.updateLiveState { it.copy(elapsedMillis = elapsed) }
                delay(250L)
            }
        }
    }

    private fun acquireRecordingWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) return
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CallVault::ActiveCallRecording")
                .apply {
                    setReferenceCounted(false)
                    acquire(2 * 60 * 60 * 1000L)
                }
        }
    }

    private fun releaseRecordingWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
            wakeLock = null
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ACTIVE_REC,
                "Active Call Recording",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shown while CallVault is actively recording a call"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun showActiveRecordingNotification(title: String, text: String) {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val openIntent = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val notif = NotificationCompat.Builder(context, CHANNEL_ACTIVE_REC)
                .setSmallIcon(R.drawable.ic_stat_callvault)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setSilent(true)
                .setContentIntent(openIntent)
                .build()
            nm.notify(ACTIVE_REC_NOTIFICATION_ID, notif)
        }
    }

    private fun clearActiveRecordingNotification() {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(ACTIVE_REC_NOTIFICATION_ID)
        }
    }

    private fun showAccessibilityOffAlertNotification() {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    CHANNEL_ALERTS,
                    "CallVault Setup Alerts",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Alerts if Android disables CallVault Audio Helper"
                }
                nm.createNotificationChannel(ch)
            }
            val intent = Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val pi = PendingIntent.getActivity(
                context,
                4210,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val notif = NotificationCompat.Builder(context, CHANNEL_ALERTS)
                .setSmallIcon(R.drawable.ic_stat_callvault)
                .setContentTitle("CallVault Audio Helper is OFF")
                .setContentText("Tap to turn CallVault Audio Helper ON so calls record sound.")
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            nm.notify(ACCESSIBILITY_ALERT_NOTIFICATION_ID, notif)
        }
    }

    companion object {
        private const val CHANNEL_ACTIVE_REC = "callvault_active_rec"
        private const val CHANNEL_ALERTS = "callvault_setup_alerts"
        private const val ACTIVE_REC_NOTIFICATION_ID = 4209
        private const val ACCESSIBILITY_ALERT_NOTIFICATION_ID = 4210

        internal fun isVoipDisguisedAsCellularOffhook(
            phoneNumber: String,
            audioMode: Int,
            isVoipAudioMode: Boolean,
            hasVoipPlayback: Boolean,
            hasLiveVoipWindow: Boolean,
            hasConfirmedRecentVoip: Boolean
        ): Boolean {
            if (phoneNumber.isNotBlank()) return false
            if (audioMode == AudioManager.MODE_IN_CALL) return false
            return isVoipAudioMode || hasVoipPlayback || hasLiveVoipWindow || hasConfirmedRecentVoip
        }

        internal fun shouldDetectVoipCall(
            audioMode: Int,
            isCellularAudioMode: Boolean,
            withinCellularCooldown: Boolean,
            isOwnEarpiecePlaying: Boolean,
            hasVoipPlayback: Boolean,
            hasVoipRecording: Boolean,
            hasAccessibilityConnectedCall: Boolean
        ): Boolean {
            if (isCellularAudioMode || withinCellularCooldown) return false
            if (hasVoipRecording || hasAccessibilityConnectedCall) return true
            if (isOwnEarpiecePlaying) return false
            val isCommMode = audioMode == AudioManager.MODE_IN_COMMUNICATION ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && audioMode == AudioManager.MODE_COMMUNICATION_REDIRECT)
            return isCommMode || hasVoipPlayback
        }

        internal fun shouldStartNewVoipRecording(
            hasVoipRecording: Boolean,
            hasVoipPlayback: Boolean,
            hasAccessibilityConnectedCall: Boolean,
            isTelecomIdle: Boolean
        ): Boolean =
            hasVoipRecording || hasVoipPlayback || hasAccessibilityConnectedCall || !isTelecomIdle

        internal fun shouldAllowVoipStart(
            detectedSource: CallSource,
            enabledSources: Set<CallSource>,
            hasVoipRecording: Boolean,
            isCommMode: Boolean,
            hasKnownVoipContext: Boolean
        ): Boolean {
            if (detectedSource == CallSource.OTHER_VOIP && !hasKnownVoipContext) {
                // Unlisted / unknown VoIP source (no WhatsApp/Telegram/etc. app window or notification):
                // require BOTH an active un-silenced VoIP microphone AND MODE_IN_COMMUNICATION so
                // Phone Link / Smart Connect / Huawei Audio / Dialer tones NEVER trigger a phantom recording!
                return CallSource.OTHER_VOIP in enabledSources && hasVoipRecording && isCommMode
            }
            return detectedSource in enabledSources ||
                (detectedSource == CallSource.OTHER_VOIP && enabledSources.any { it.isVoip })
        }

        internal fun shouldKeepActiveVoipRecording(
            activeSource: CallSource,
            hasVoipRecording: Boolean,
            hasAccessibilityConnectedCall: Boolean,
            isTelecomIdle: Boolean,
            isCommMode: Boolean
        ): Boolean {
            if (activeSource == CallSource.OTHER_VOIP) {
                return hasVoipRecording && isCommMode
            }
            return hasVoipRecording || hasAccessibilityConnectedCall || !isTelecomIdle
        }

        internal fun shouldAutoStopOnIdle(
            hasActiveEngine: Boolean,
            activeSource: CallSource,
            voipCallActive: Boolean,
            cellularCallActive: Boolean,
            isTelecomIdle: Boolean
        ): Boolean {
            if (!hasActiveEngine) return voipCallActive || (cellularCallActive && isTelecomIdle)
            if (activeSource == CallSource.MANUAL) return false
            if (activeSource.isVoip) return true
            return isTelecomIdle
        }

        internal fun shouldApplyCellularNumberToActiveRecording(
            activeSource: CallSource,
            incomingNumber: String,
            activePhoneNumber: String,
            activeContactName: String,
            callElapsedMs: Long
        ): Boolean {
            if (activeSource != CallSource.CELLULAR) return false
            if (incomingNumber.isBlank() || activePhoneNumber.isNotBlank()) return false
            if (callElapsedMs > 15_000L) return false
            val t = activeContactName.trim()
            if (t.isBlank()) return true
            return t.equals(activeSource.displayName, ignoreCase = true) ||
                t.endsWith("Call", ignoreCase = true) ||
                t.equals("Unknown", ignoreCase = true) ||
                t.equals("Unknown Caller", ignoreCase = true)
        }

        internal data class PostCallAnswerDecision(
            val shouldDiscard: Boolean,
            val trimLeadMillis: Long = 0L,
            val reason: String = ""
        )

        internal fun evaluatePostCallAnsweredFilter(
            onlySaveAnsweredCalls: Boolean,
            source: CallSource,
            direction: CallDirection,
            recordedDurationMs: Long,
            startedAtMillis: Long,
            answeredAtMillis: Long,
            sawRingingUi: Boolean,
            screenWasInteractiveAtEnd: Boolean,
            callLogDurationSec: Long
        ): PostCallAnswerDecision {
            if (!onlySaveAnsweredCalls || source == CallSource.MANUAL) {
                return PostCallAnswerDecision(shouldDiscard = false)
            }

            // 1. Authoritative system CallLog check (0s = callee never picked up / missed / rejected)
            if (callLogDurationSec == 0L) {
                return PostCallAnswerDecision(
                    shouldDiscard = true,
                    reason = "CallLog duration=0s"
                )
            }

            // Incoming calls only start recording once answered — never trim or drop on UI heuristics
            if (direction == CallDirection.INCOMING) {
                return PostCallAnswerDecision(shouldDiscard = false)
            }

            // 2. Outgoing VoIP without CallLog confirmation: if screen stayed ON and showed Ringing/Calling
            //    with NO live timer ever appearing before hangup (and <= 45s ring window), discard safely.
            if (source.isVoip &&
                callLogDurationSec < 0L &&
                sawRingingUi &&
                answeredAtMillis == 0L &&
                screenWasInteractiveAtEnd &&
                recordedDurationMs <= 45_000L
            ) {
                return PostCallAnswerDecision(
                    shouldDiscard = true,
                    reason = "VoIP never connected (ringing only)"
                )
            }

            // 3. Answered outgoing call -> compute lossless leading ring trim with safety cushion
            var rawTrimMs = 0L
            if (answeredAtMillis > startedAtMillis) {
                // Exact live-timer transition observed: keep 500ms cushion before pickup
                rawTrimMs = (answeredAtMillis - startedAtMillis - 500L).coerceAtLeast(0L)
            } else if (callLogDurationSec > 0L) {
                // Whole-second CallLog answered duration: keep 1000ms cushion
                val answeredMs = callLogDurationSec * 1000L
                if (recordedDurationMs > answeredMs + 2_000L) {
                    rawTrimMs = (recordedDurationMs - answeredMs - 1_000L).coerceAtLeast(0L)
                }
            }

            val maxSafeTrim = (recordedDurationMs - 1_500L).coerceAtLeast(0L)
            val finalTrim = rawTrimMs.coerceAtMost(maxSafeTrim)
            return PostCallAnswerDecision(
                shouldDiscard = false,
                trimLeadMillis = if (finalTrim >= 1_500L) finalTrim else 0L
            )
        }

        private fun sanitizeFileName(raw: String): String =
            raw.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                .replace(Regex("_+"), "_")
                .trim('_')
                .take(40)
                .ifBlank { "Call" }
    }
}
