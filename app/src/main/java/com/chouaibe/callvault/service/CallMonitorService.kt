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
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.chouaibe.callvault.CallVaultApp
import com.chouaibe.callvault.MainActivity
import com.chouaibe.callvault.R
import com.chouaibe.callvault.model.CallDirection
import com.chouaibe.callvault.model.CallSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * CallMonitorService
 *
 * Play-Protect-safe, Accessibility-free passive monitor that automatically detects:
 * - WhatsApp, Telegram, Signal, Messenger, Viber, Teams, Zoom, Google Meet & Discord
 *   VoIP calls via Android's AudioManager.OnModeChangedListener (API 31+) and passive
 *   MODE_IN_COMMUNICATION observation (API 26–30).
 *
 * NEVER calls AudioManager.setMode() or setSpeakerphoneOn() — strictly read-only.
 */
class CallMonitorService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var audioManager: AudioManager? = null
    private var modeChangedListener: AudioManager.OnModeChangedListener? = null

    private var voipRecordingActive = false
    private var idleConfirmCount = 0

    private val passivePollRunnable = object : Runnable {
        override fun run() {
            evaluateAudioMode()
            handler.postDelayed(this, 1200L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopMonitor()
            return START_NOT_STICKY
        }

        val hasMic = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            stopSelf()
            return START_NOT_STICKY
        }

        val notif = buildStandbyNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }

        _isRunning.value = true
        registerPassiveModeObserver()
        return START_STICKY
    }

    private fun registerPassiveModeObserver() {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && modeChangedListener == null) {
            val listener = AudioManager.OnModeChangedListener { mode ->
                handler.post { handleMode(mode) }
            }
            modeChangedListener = listener
            runCatching { am.addOnModeChangedListener(mainExecutor, listener) }
        }
        handler.removeCallbacks(passivePollRunnable)
        handler.post(passivePollRunnable)
    }

    private fun evaluateAudioMode() {
        val am = audioManager ?: return
        handleMode(am.mode)
    }

    private fun handleMode(mode: Int) {
        val app = application as? CallVaultApp ?: return
        val settings = app.repository.settings.value
        val anyVoipEnabled = settings.enabledSources.any { it.isVoip }

        if (mode == AudioManager.MODE_IN_COMMUNICATION) {
            idleConfirmCount = 0
            if (!voipRecordingActive && settings.autoRecordEnabled && anyVoipEnabled) {
                if (!app.repository.liveState.value.isRecording) {
                    voipRecordingActive = true
                    CallRecordingService.start(
                        context = this,
                        source = CallSource.WHATSAPP,
                        direction = CallDirection.INCOMING,
                        contactName = "WhatsApp / VoIP Call"
                    )
                }
            }
        } else if (voipRecordingActive) {
            idleConfirmCount++
            if (idleConfirmCount >= 2) {
                voipRecordingActive = false
                idleConfirmCount = 0
                CallRecordingService.stop(this)
            }
        }
    }

    private fun stopMonitor() {
        handler.removeCallbacks(passivePollRunnable)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            modeChangedListener?.let { listener ->
                runCatching { audioManager?.removeOnModeChangedListener(listener) }
            }
            modeChangedListener = null
        }
        _isRunning.value = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacks(passivePollRunnable)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            modeChangedListener?.let { listener ->
                runCatching { audioManager?.removeOnModeChangedListener(listener) }
            }
            modeChangedListener = null
        }
        _isRunning.value = false
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "CallVault Standby Monitor",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "Passively detects WhatsApp, VoIP & cellular calls for automatic recording"
                setShowBadge(false)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildStandbyNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_callvault)
            .setContentTitle("CallVault Ready")
            .setContentText("Monitoring Cellular & WhatsApp/VoIP calls • Safe Speaker Guard ON")
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setContentIntent(openIntent)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "callvault_monitor_channel"
        const val NOTIFICATION_ID = 4202
        const val ACTION_START = "com.chouaibe.callvault.monitor.START"
        const val ACTION_STOP = "com.chouaibe.callvault.monitor.STOP"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        fun start(context: Context) {
            val hasMic = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasMic) return
            val intent = Intent(context, CallMonitorService::class.java).setAction(ACTION_START)
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }

        fun stop(context: Context) {
            val intent = Intent(context, CallMonitorService::class.java).setAction(ACTION_STOP)
            runCatching { context.startService(intent) }
        }
    }
}
