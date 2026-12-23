package com.chouaibe.callvault.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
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
import kotlinx.coroutines.cancel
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
 * Unified Android 14–16 Safe Foreground Monitor & Recording Service.
 *
 * - Detects Normal Cellular Calls (Dual-SIM, VoLTE, 5G) + WhatsApp/Telegram/Messenger/etc. VoIP calls.
 * - Ignores CallVault's own AudioPlayer playback (so toggling Loudspeaker/Earpiece during playback
 *   never starts a false recording!).
 * - Resolves exact Saved Contact Name OR Full Phone Number via CallLogLookup + ContactsContract.
 * - Uses CallVaultAccessibilityService hints to label exact VoIP app type & caller name.
 * - Checks AudioRecordingConfiguration.isClientSilenced (API 29+) to surface clear guidance if
 *   Android silences mic audio when CallVault Audio Helper is off.
 */
class CallMonitorService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val appInstance by lazy { application as CallVaultApp }
    private val repository by lazy { appInstance.repository }
    private var audioManager: AudioManager? = null
    private var telephonyManager: TelephonyManager? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var modeChangedListener: AudioManager.OnModeChangedListener? = null
    private var telephonyCallback: Any? = null
    @Suppress("DEPRECATION")
    private var legacyPhoneListener: PhoneStateListener? = null

    // Active recording state
    private var captureEngine: SafeAudioCaptureEngine? = null
    private var routeGuard: AudioRouteGuard? = null
    private var timerJob: Job? = null

    private var activeRecordingId: String = ""
    private var activeContactName: String = ""
    private var activePhoneNumber: String = ""
    private var activeSource: CallSource = CallSource.MANUAL
    private var activeDirection: CallDirection = CallDirection.MANUAL
    private var startedAtMillis: Long = 0L
    private var isPaused: Boolean = false
    private var silenceWarningLogged: Boolean = false

    // Call tracking
    private var cellularCallActive = false
    private var lastCellularDirection: CallDirection? = null
    private var lastCellularNumber: String = ""
    private var lastCellularEndedAtMillis: Long = 0L
    private var voipCallActive = false
    private var idleModeConfirmTicks = 0
    private var foregroundStarted = false

    private val passivePollRunnable = object : Runnable {
        override fun run() {
            runCatching { pollCallAndAudioState() }
            handler.postDelayed(this, 1000L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        createChannels()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        telephonyManager = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START_MONITOR

        if (action == ACTION_STOP_MONITOR) {
            stopActiveRecording()
            teardownObservers()
            _isRunning.value = false
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
            return START_NOT_STICKY
        }

        val hasMic = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            repository.addRouteEvent(
                RouteDiagnosticEvent(
                    routeName = "Permissions",
                    actionTaken = "Microphone permission required before starting CallVault monitor"
                )
            )
            stopSelf()
            return START_NOT_STICKY
        }

        if (!foregroundStarted) {
            val startedOk = promoteToForeground(buildStandbyNotification())
            if (!startedOk) {
                stopSelf()
                return START_NOT_STICKY
            }
            foregroundStarted = true
            _isRunning.value = true
            registerObservers()
        } else {
            registerTelephonyObserver()
        }

        when (action) {
            ACTION_START_RECORDING -> {
                val source = CallSource.fromNameSafe(intent?.getStringExtra(EXTRA_SOURCE))
                val direction = CallDirection.fromNameSafe(intent?.getStringExtra(EXTRA_DIRECTION))
                val contact = intent?.getStringExtra(EXTRA_CONTACT_NAME).orEmpty().ifBlank { source.displayName }
                val number = intent?.getStringExtra(EXTRA_PHONE_NUMBER).orEmpty()
                startRecordingInternal(source, direction, contact, number)
            }
            ACTION_STOP_RECORDING -> stopActiveRecording()
            ACTION_PAUSE_RESUME -> togglePauseInternal()
            ACTION_SIMULATE_SPEAKER_TOGGLE -> {
                captureEngine?.triggerSafeRouteHandoff("Loudspeaker ↔ Earpiece (Test)")
            }
        }

        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (repository.settings.value.autoRecordEnabled && hasMic(this)) {
            runCatching { start(applicationContext) }
        }
    }

    private fun promoteToForeground(notification: Notification): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        true
    }.onFailure { err ->
        repository.addRouteEvent(
            RouteDiagnosticEvent(
                routeName = "Service",
                actionTaken = "Foreground service start blocked by OS: ${err.message}"
            )
        )
    }.getOrDefault(false)

    private fun registerObservers() {
        val am = audioManager
        if (am != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && modeChangedListener == null) {
            val listener = AudioManager.OnModeChangedListener { mode ->
                handler.post { runCatching { handleAudioMode(mode, hasExternalVoipPlayback()) } }
            }
            modeChangedListener = listener
            runCatching { am.addOnModeChangedListener(mainExecutor, listener) }
        }

        registerTelephonyObserver()

        handler.removeCallbacks(passivePollRunnable)
        handler.post(passivePollRunnable)

        repository.addRouteEvent(
            RouteDiagnosticEvent(
                routeName = "Standby",
                actionTaken = "CallVault monitor active (Normal + WhatsApp/VoIP calls)",
                protectedCellularCall = true
            )
        )
    }

    private fun registerTelephonyObserver() {
        val tm = telephonyManager ?: return
        val hasPhoneState = ContextCompat.checkSelfPermission(
            this,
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
                runCatching { tm.registerTelephonyCallback(mainExecutor, cb) }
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

    fun onVoipHintFromAccessibility(source: CallSource, callerName: String) {
        handler.post {
            // If we are currently recording a VoIP call, enrich its exact app type & caller name live!
            if (voipCallActive && captureEngine != null && activeSource.isVoip) {
                if (activeSource == CallSource.OTHER_VOIP || activeSource == CallSource.WHATSAPP) {
                    activeSource = source
                }
                if (callerName.isNotBlank() && (activeContactName.isBlank() || activeContactName.endsWith("Call"))) {
                    activeContactName = callerName
                }
                repository.updateLiveState {
                    it.copy(source = activeSource, contactName = activeContactName)
                }
            }
        }
    }

    private fun onCellularCallStateChanged(state: Int, phoneNumber: String) {
        val settings = repository.settings.value
        if (!settings.autoRecordEnabled || CallSource.CELLULAR !in settings.enabledSources) return

        when (state) {
            TelephonyManager.CALL_STATE_RINGING -> {
                lastCellularDirection = CallDirection.INCOMING
                if (phoneNumber.isNotBlank()) lastCellularNumber = phoneNumber
            }
            TelephonyManager.CALL_STATE_OFFHOOK -> {
                if (!cellularCallActive) {
                    cellularCallActive = true
                    val number = phoneNumber.ifBlank { lastCellularNumber }
                    val direction = lastCellularDirection ?: CallDirection.OUTGOING
                    val resolvedName = if (number.isNotBlank()) {
                        ContactLookup.resolveName(this, number)
                    } else {
                        "Normal Call"
                    }
                    startRecordingInternal(
                        source = CallSource.CELLULAR,
                        direction = direction,
                        contactName = resolvedName,
                        phoneNumber = number
                    )
                } else if (phoneNumber.isNotBlank() && activePhoneNumber.isBlank()) {
                    activePhoneNumber = phoneNumber
                    activeContactName = ContactLookup.resolveName(this, phoneNumber)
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
                        stopActiveRecording()
                    }
                }
                lastCellularDirection = null
                lastCellularNumber = ""
            }
        }
    }

    private fun pollCallAndAudioState() {
        val settings = repository.settings.value
        if (!settings.autoRecordEnabled) return

        // While actively recording, check if Android AudioFlinger silenced our mic
        if (captureEngine != null && !silenceWarningLogged && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val silenced = runCatching {
                audioManager?.activeRecordingConfigurations?.any { it.isClientSilenced } == true
            }.getOrDefault(false)
            if (silenced) {
                silenceWarningLogged = true
                repository.addRouteEvent(
                    RouteDiagnosticEvent(
                        routeName = "Android Audio Lock",
                        actionTaken = "Android silenced call mic! Enable 'CallVault Audio Helper' in Guard → Accessibility Settings.",
                        protectedCellularCall = false
                    )
                )
            }
        }

        // Signal 1: Safe TelephonyManager.callState polling (Dual-SIM & VoLTE backup)
        val hasPhoneState = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
        if (hasPhoneState) {
            @Suppress("DEPRECATION")
            val tmState = runCatching { telephonyManager?.callState }.getOrNull()
            if (tmState == TelephonyManager.CALL_STATE_OFFHOOK && !cellularCallActive) {
                onCellularCallStateChanged(TelephonyManager.CALL_STATE_OFFHOOK, lastCellularNumber)
                return
            } else if (tmState == TelephonyManager.CALL_STATE_RINGING && lastCellularDirection == null) {
                lastCellularDirection = CallDirection.INCOMING
            }
        }

        // Signal 2 & 3: AudioManager mode + external VoIP playback streams
        val am = audioManager ?: return
        handleAudioMode(am.mode, hasExternalVoipPlayback())
    }

    private fun hasExternalVoipPlayback(): Boolean {
        // CRITICAL FIX: Never treat CallVault's own earpiece AudioPlayer playback as a VoIP call!
        if (appInstance.playerController.state.value.isPlaying) return false
        if (appInstance.playerController.state.value.activeRecordingId != null) return false

        val am = audioManager ?: return false
        return runCatching {
            am.activePlaybackConfigurations.any { cfg ->
                cfg.audioAttributes.usage == AudioAttributes.USAGE_VOICE_COMMUNICATION
            }
        }.getOrDefault(false)
    }

    private fun handleAudioMode(mode: Int, voipPlaybackActive: Boolean) {
        val settings = repository.settings.value
        if (!settings.autoRecordEnabled) return

        // Never trigger false VoIP recording while CallVault's own player is open/playing
        val isOwnPlayerActive = appInstance.playerController.state.value.isPlaying ||
            appInstance.playerController.state.value.activeRecordingId != null

        val isCellularAudioMode = mode == AudioManager.MODE_IN_CALL ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && mode == AudioManager.MODE_CALL_REDIRECT)

        val withinCellularCooldown = (System.currentTimeMillis() - lastCellularEndedAtMillis) < 5_000L
        val isVoipAudioMode = !isOwnPlayerActive && !withinCellularCooldown && (
            mode == AudioManager.MODE_IN_COMMUNICATION ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && mode == AudioManager.MODE_COMMUNICATION_REDIRECT) ||
                voipPlaybackActive
            )

        when {
            isCellularAudioMode -> {
                idleModeConfirmTicks = 0
                if (!cellularCallActive && captureEngine == null && CallSource.CELLULAR in settings.enabledSources) {
                    cellularCallActive = true
                    val contact = if (lastCellularNumber.isNotBlank()) {
                        ContactLookup.resolveName(this, lastCellularNumber)
                    } else {
                        "Normal Call"
                    }
                    startRecordingInternal(
                        source = CallSource.CELLULAR,
                        direction = lastCellularDirection ?: CallDirection.OUTGOING,
                        contactName = contact,
                        phoneNumber = lastCellularNumber
                    )
                }
            }
            isVoipAudioMode -> {
                idleModeConfirmTicks = 0
                val recentVoip = CallVaultAccessibilityService.recentVoipContext()
                val detectedSource = recentVoip?.source ?: CallSource.OTHER_VOIP
                val detectedCaller = recentVoip?.callerName?.takeIf { it.isNotBlank() }
                    ?: detectedSource.displayName

                val sourceAllowed = detectedSource in settings.enabledSources ||
                    (detectedSource == CallSource.OTHER_VOIP && settings.enabledSources.any { it.isVoip })

                if (!voipCallActive && !cellularCallActive && captureEngine == null && sourceAllowed) {
                    voipCallActive = true
                    startRecordingInternal(
                        source = detectedSource,
                        direction = CallDirection.INCOMING,
                        contactName = detectedCaller,
                        phoneNumber = ""
                    )
                }
            }
            else -> {
                val tmIdle = runCatching {
                    val hasPhone = ContextCompat.checkSelfPermission(
                        this,
                        Manifest.permission.READ_PHONE_STATE
                    ) == PackageManager.PERMISSION_GRANTED
                    @Suppress("DEPRECATION")
                    !hasPhone || telephonyManager?.callState == TelephonyManager.CALL_STATE_IDLE
                }.getOrDefault(true)

                if (voipCallActive || (cellularCallActive && tmIdle)) {
                    idleModeConfirmTicks++
                    if (idleModeConfirmTicks >= 2) {
                        if (cellularCallActive) lastCellularEndedAtMillis = System.currentTimeMillis()
                        voipCallActive = false
                        cellularCallActive = false
                        idleModeConfirmTicks = 0
                        if (activeSource != CallSource.MANUAL) {
                            stopActiveRecording()
                        }
                    }
                }
            }
        }
    }

    private fun acquireRecordingWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) return
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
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

    private fun startRecordingInternal(
        source: CallSource,
        direction: CallDirection,
        contactName: String,
        phoneNumber: String
    ) {
        if (captureEngine != null) return

        acquireRecordingWakeLock()

        val settings = repository.settings.value
        activeRecordingId = UUID.randomUUID().toString()
        activeSource = source
        activeDirection = direction
        activeContactName = contactName
        activePhoneNumber = phoneNumber
        startedAtMillis = System.currentTimeMillis()
        isPaused = false
        silenceWarningLogged = false

        val safeTag = sanitizeFileName("${source.displayName}_${contactName}")
        val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date(startedAtMillis))
        val baseFileName = "${safeTag}_$stamp"

        val chosenAudioSource = if (source == CallSource.CELLULAR) {
            settings.cellularAudioSource
        } else {
            settings.voipAudioSource
        }

        val protectSpeakerToggle = settings.safeSpeakerToggleGuard &&
            (source == CallSource.CELLULAR || source == CallSource.MANUAL)

        updateNotification(
            buildRecordingNotification(
                title = "Recording ${source.displayName}",
                text = "$contactName • Safe Speaker Guard ${if (protectSpeakerToggle) "ON" else "OFF"}"
            )
        )

        val engine = SafeAudioCaptureEngine(
            outputDir = repository.recordingsDir,
            baseFileName = baseFileName,
            preferredFormat = settings.audioFormat,
            preferredSource = chosenAudioSource,
            sampleRateHz = settings.sampleRateHz,
            aacBitrateBps = settings.aacBitrateBps,
            gainBoost = settings.gainBoost,
            safeRouteHandoffEnabled = protectSpeakerToggle,
            routeSettleDelayMs = settings.speakerSettleDelayMs,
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
                            "Released AudioRecord cleanly so cellular audio HAL switches without mute"
                        } else {
                            "HAL settled (${settings.speakerSettleDelayMs}ms) — resumed seamlessly into same file"
                        },
                        protectedCellularCall = protectSpeakerToggle
                    )
                )
            }
        )

        val guard = AudioRouteGuard(this) { routeLabel, _ ->
            repository.updateLiveState { it.copy(currentAudioRoute = routeLabel) }
            if (protectSpeakerToggle) {
                engine.triggerSafeRouteHandoff(routeLabel)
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
        runCatching { guard.start() }
        routeGuard = guard

        val initialRoute = runCatching { guard.currentRouteLabel() }.getOrDefault("Earpiece")
        repository.updateLiveState {
            LiveRecordingState(
                isRecording = true,
                isPaused = false,
                isRouteHandoffActive = false,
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
    }

    private fun togglePauseInternal() {
        val engine = captureEngine ?: return
        isPaused = !isPaused
        engine.setPaused(isPaused)
        repository.updateLiveState { it.copy(isPaused = isPaused) }
        updateNotification(
            buildRecordingNotification(
                title = if (isPaused) "Recording Paused" else "Recording ${activeSource.displayName}",
                text = activeContactName
            )
        )
    }

    private fun stopActiveRecording() {
        timerJob?.cancel()
        timerJob = null
        runCatching { routeGuard?.stop() }
        routeGuard = null
        releaseRecordingWakeLock()

        val engine = captureEngine ?: return
        captureEngine = null
        val result = runCatching { engine.stop() }.getOrNull()

        repository.updateLiveState { LiveRecordingState(isRecording = false) }
        updateNotification(buildStandbyNotification())

        val finishedId = activeRecordingId
        val finishedSource = activeSource
        val finishedStartedAt = startedAtMillis
        val finishedNumber = activePhoneNumber
        val finishedDirection = activeDirection
        val finishedContact = activeContactName

        // Discard accidental sub-2.5-second non-manual blips (e.g., lingering VoIP tones)
        if (result == null || !result.outputFile.exists() || result.fileSizeBytes <= 100L ||
            (finishedSource != CallSource.MANUAL && result.durationMillis < 2500L)
        ) {
            runCatching { result?.outputFile?.delete() }
            return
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

        val maxPeak = result.waveform.maxOrNull() ?: 0f
        repository.addRouteEvent(
            RouteDiagnosticEvent(
                routeName = finishedSource.displayName,
                actionTaken = "Saved ${recording.fileName} (${recording.durationMillis / 1000}s, ${recording.fileSizeBytes / 1024} KB, peak=${String.format(Locale.US, "%.2f", maxPeak)})",
                protectedCellularCall = maxPeak > 0.08f
            )
        )

        // Resolve exact Contact Name (if saved) OR Full Phone Number from Call Log once dialer commits
        if (finishedSource == CallSource.CELLULAR) {
            serviceScope.launch(Dispatchers.IO) {
                delay(900L)
                val resolved = CallLogLookup.resolveLatestCellularCall(
                    context = this@CallMonitorService,
                    callStartedAtMillis = finishedStartedAt,
                    fallbackNumber = finishedNumber
                )
                if (resolved != null) {
                    repository.updateRecording(finishedId) { rec ->
                        rec.copy(
                            contactName = resolved.displayName,
                            phoneNumber = resolved.phoneNumber,
                            direction = resolved.direction ?: rec.direction
                        )
                    }
                }
            }
        }

        if (initialSync == SyncStatus.QUEUED) {
            DriveUploadWorker.enqueueSingle(this, recording.id, settings.driveWifiOnly)
        }
    }

    private fun startElapsedTicker() {
        timerJob?.cancel()
        timerJob = serviceScope.launch {
            while (isActive) {
                val elapsed = System.currentTimeMillis() - startedAtMillis
                repository.updateLiveState { it.copy(elapsedMillis = elapsed) }
                delay(250L)
            }
        }
    }

    private fun updateNotification(notification: Notification) {
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, notification)
        }
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val standby = NotificationChannel(
                CHANNEL_STANDBY,
                "CallVault Call Monitor",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Monitors Cellular & WhatsApp/VoIP calls for automatic recording"
                setShowBadge(false)
            }
            nm.createNotificationChannel(standby)
        }
    }

    private fun buildStandbyNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_STANDBY)
            .setSmallIcon(R.drawable.ic_stat_callvault)
            .setContentTitle("CallVault Ready")
            .setContentText("Monitoring Normal & WhatsApp/VoIP calls • Safe Speaker Guard ON")
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openIntent)
            .build()
    }

    private fun buildRecordingNotification(title: String, text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val pauseIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, CallMonitorService::class.java).setAction(ACTION_PAUSE_RESUME),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, CallMonitorService::class.java).setAction(ACTION_STOP_RECORDING),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_STANDBY)
            .setSmallIcon(R.drawable.ic_stat_callvault)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openIntent)
            .addAction(0, if (isPaused) "Resume" else "Pause", pauseIntent)
            .addAction(0, "Stop & Save", stopIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    override fun onDestroy() {
        stopActiveRecording()
        teardownObservers()
        releaseRecordingWakeLock()
        serviceScope.cancel()
        _isRunning.value = false
        if (activeInstance === this) activeInstance = null
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_STANDBY = "callvault_monitor_channel"
        const val NOTIFICATION_ID = 4202
        const val ACTION_START_MONITOR = "com.chouaibe.callvault.monitor.START"
        const val ACTION_STOP_MONITOR = "com.chouaibe.callvault.monitor.STOP"
        const val ACTION_START_RECORDING = "com.chouaibe.callvault.monitor.REC_START"
        const val ACTION_STOP_RECORDING = "com.chouaibe.callvault.monitor.REC_STOP"
        const val ACTION_PAUSE_RESUME = "com.chouaibe.callvault.monitor.REC_PAUSE"
        const val ACTION_SIMULATE_SPEAKER_TOGGLE = "com.chouaibe.callvault.monitor.SIM_SPEAKER"

        const val EXTRA_SOURCE = "extra_source"
        const val EXTRA_DIRECTION = "extra_direction"
        const val EXTRA_CONTACT_NAME = "extra_contact_name"
        const val EXTRA_PHONE_NUMBER = "extra_phone_number"

        @Volatile
        private var activeInstance: CallMonitorService? = null

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private fun hasMic(context: Context): Boolean =
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED

        fun start(context: Context) {
            if (!hasMic(context)) return
            val intent = Intent(context, CallMonitorService::class.java).setAction(ACTION_START_MONITOR)
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }

        fun stop(context: Context) {
            val intent = Intent(context, CallMonitorService::class.java).setAction(ACTION_STOP_MONITOR)
            runCatching { context.startService(intent) }
        }

        fun startRecording(
            context: Context,
            source: CallSource,
            direction: CallDirection,
            contactName: String,
            phoneNumber: String = ""
        ) {
            if (!hasMic(context)) return
            val intent = Intent(context, CallMonitorService::class.java).apply {
                action = ACTION_START_RECORDING
                putExtra(EXTRA_SOURCE, source.name)
                putExtra(EXTRA_DIRECTION, direction.name)
                putExtra(EXTRA_CONTACT_NAME, contactName)
                putExtra(EXTRA_PHONE_NUMBER, phoneNumber)
            }
            if (_isRunning.value) {
                runCatching { context.startService(intent) }
            } else {
                runCatching { ContextCompat.startForegroundService(context, intent) }
            }
        }

        fun stopRecording(context: Context) {
            val intent = Intent(context, CallMonitorService::class.java).setAction(ACTION_STOP_RECORDING)
            runCatching { context.startService(intent) }
        }

        fun togglePause(context: Context) {
            val intent = Intent(context, CallMonitorService::class.java).setAction(ACTION_PAUSE_RESUME)
            runCatching { context.startService(intent) }
        }

        fun simulateSpeakerToggle(context: Context) {
            val intent = Intent(context, CallMonitorService::class.java).setAction(ACTION_SIMULATE_SPEAKER_TOGGLE)
            runCatching { context.startService(intent) }
        }

        fun notifyCellularState(stateExtra: String, phoneNumber: String): Boolean {
            val inst = activeInstance ?: return false
            inst.onCellularStateFromReceiver(stateExtra, phoneNumber)
            return true
        }

        fun notifyVoipHint(source: CallSource, callerName: String) {
            activeInstance?.onVoipHintFromAccessibility(source, callerName)
        }

        private fun sanitizeFileName(raw: String): String =
            raw.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                .replace(Regex("_+"), "_")
                .trim('_')
                .take(40)
                .ifBlank { "Call" }
    }
}
