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
import android.os.Build
import android.os.IBinder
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class CallRecordingService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var captureEngine: SafeAudioCaptureEngine? = null
    private var routeGuard: AudioRouteGuard? = null
    private var timerJob: Job? = null

    private var activeRecordingId: String = ""
    private var activeContactName: String = "Unknown"
    private var activePhoneNumber: String = ""
    private var activeSource: CallSource = CallSource.MANUAL
    private var activeDirection: CallDirection = CallDirection.MANUAL
    private var startedAtMillis: Long = 0L
    private var isPaused: Boolean = false

    private val repository by lazy { (application as CallVaultApp).repository }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val source = CallSource.fromNameSafe(intent.getStringExtra(EXTRA_SOURCE))
                val direction = CallDirection.fromNameSafe(intent.getStringExtra(EXTRA_DIRECTION))
                val contactName = intent.getStringExtra(EXTRA_CONTACT_NAME).orEmpty()
                    .ifBlank { source.displayName }
                val phoneNumber = intent.getStringExtra(EXTRA_PHONE_NUMBER).orEmpty()
                startRecordingSession(source, direction, contactName, phoneNumber)
            }
            ACTION_PAUSE_RESUME -> togglePause()
            ACTION_SIMULATE_SPEAKER_TOGGLE -> {
                // Allows verifying the Safe Speakerphone Handoff during manual audio test
                captureEngine?.triggerSafeRouteHandoff("Loudspeaker ↔ Earpiece (Test)")
            }
            ACTION_STOP -> stopRecordingSession()
        }
        return START_NOT_STICKY
    }

    private fun startRecordingSession(
        source: CallSource,
        direction: CallDirection,
        contactName: String,
        phoneNumber: String
    ) {
        if (captureEngine != null) {
            // Already recording — ignore duplicate start
            return
        }

        val hasMic = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            repository.addRouteEvent(
                RouteDiagnosticEvent(
                    routeName = "Microphone",
                    actionTaken = "Skipped recording — RECORD_AUDIO permission not granted"
                )
            )
            stopSelf()
            return
        }

        val settings = repository.settings.value
        activeRecordingId = UUID.randomUUID().toString()
        activeSource = source
        activeDirection = direction
        activeContactName = contactName
        activePhoneNumber = phoneNumber
        startedAtMillis = System.currentTimeMillis()
        isPaused = false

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

        val notification = buildNotification(
            title = "Recording ${source.displayName}",
            text = "$contactName • Safe Speaker Guard ${if (protectSpeakerToggle) "ON" else "OFF"}"
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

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
                            "HAL settled (${settings.speakerSettleDelayMs}ms) — seamlessly resumed into same file"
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
        guard.start()
        routeGuard = guard

        val initialRoute = guard.currentRouteLabel()
        repository.addRouteEvent(
            RouteDiagnosticEvent(
                routeName = initialRoute,
                actionTaken = "Started ${source.displayName} capture (${chosenAudioSource.displayName})",
                protectedCellularCall = protectSpeakerToggle
            )
        )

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

    private fun togglePause() {
        val engine = captureEngine ?: return
        isPaused = !isPaused
        engine.setPaused(isPaused)
        repository.updateLiveState { it.copy(isPaused = isPaused) }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(
            NOTIFICATION_ID,
            buildNotification(
                title = if (isPaused) "Recording Paused" else "Recording ${activeSource.displayName}",
                text = activeContactName
            )
        )
    }

    private fun stopRecordingSession() {
        timerJob?.cancel()
        timerJob = null
        routeGuard?.stop()
        routeGuard = null

        val engine = captureEngine
        captureEngine = null
        val result = engine?.stop()

        repository.updateLiveState { LiveRecordingState(isRecording = false) }

        if (result != null && result.outputFile.exists() && result.fileSizeBytes > 100L) {
            val settings = repository.settings.value
            val initialSync = if (settings.isDriveConnected && settings.driveAutoSync) {
                SyncStatus.QUEUED
            } else {
                SyncStatus.LOCAL_ONLY
            }

            val recording = CallRecording(
                id = activeRecordingId,
                contactName = activeContactName,
                phoneNumber = activePhoneNumber,
                source = activeSource,
                direction = activeDirection,
                filePath = result.outputFile.absolutePath,
                fileName = result.outputFile.name,
                format = result.formatUsed,
                startedAtMillis = startedAtMillis,
                durationMillis = result.durationMillis,
                fileSizeBytes = result.fileSizeBytes,
                waveform = result.waveform,
                syncStatus = initialSync,
                speakerGuardHandoffs = result.speakerGuardHandoffs
            )
            repository.addRecording(recording)
            repository.runAutoCleanupIfNeeded()

            if (initialSync == SyncStatus.QUEUED) {
                DriveUploadWorker.enqueueSingle(this, recording.id, settings.driveWifiOnly)
            }
        }

        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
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

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Call Recording Engine",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Active call recording & Safe Speaker Toggle Guard"
                setShowBadge(false)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(title: String, text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val pauseIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, CallRecordingService::class.java).setAction(ACTION_PAUSE_RESUME),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, CallRecordingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_callvault)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, if (isPaused) "Resume" else "Pause", pauseIntent)
            .addAction(0, "Stop & Save", stopIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    override fun onDestroy() {
        if (captureEngine != null) {
            stopRecordingSession()
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "callvault_recording_channel"
        const val NOTIFICATION_ID = 4201
        const val ACTION_START = "com.chouaibe.callvault.action.START"
        const val ACTION_STOP = "com.chouaibe.callvault.action.STOP"
        const val ACTION_PAUSE_RESUME = "com.chouaibe.callvault.action.PAUSE_RESUME"
        const val ACTION_SIMULATE_SPEAKER_TOGGLE = "com.chouaibe.callvault.action.SIM_SPEAKER"

        const val EXTRA_SOURCE = "extra_source"
        const val EXTRA_DIRECTION = "extra_direction"
        const val EXTRA_CONTACT_NAME = "extra_contact_name"
        const val EXTRA_PHONE_NUMBER = "extra_phone_number"

        fun start(
            context: Context,
            source: CallSource,
            direction: CallDirection,
            contactName: String,
            phoneNumber: String = ""
        ) {
            val hasMic = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasMic) return
            val intent = Intent(context, CallRecordingService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_SOURCE, source.name)
                putExtra(EXTRA_DIRECTION, direction.name)
                putExtra(EXTRA_CONTACT_NAME, contactName)
                putExtra(EXTRA_PHONE_NUMBER, phoneNumber)
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }

        fun stop(context: Context) {
            val intent = Intent(context, CallRecordingService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }

        fun togglePause(context: Context) {
            val intent = Intent(context, CallRecordingService::class.java).apply {
                action = ACTION_PAUSE_RESUME
            }
            runCatching { context.startService(intent) }
        }

        fun simulateSpeakerToggle(context: Context) {
            val intent = Intent(context, CallRecordingService::class.java).apply {
                action = ACTION_SIMULATE_SPEAKER_TOGGLE
            }
            runCatching { context.startService(intent) }
        }

        private fun sanitizeFileName(raw: String): String =
            raw.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                .replace(Regex("_+"), "_")
                .trim('_')
                .take(40)
                .ifBlank { "Call" }
    }
}
