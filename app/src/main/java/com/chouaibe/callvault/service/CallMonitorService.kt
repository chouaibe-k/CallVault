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
import com.chouaibe.callvault.model.CallDirection
import com.chouaibe.callvault.model.CallSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Lightweight Foreground Standby Host delegating directly to CallRecorderCoordinator.
 * Works seamlessly alongside CallVaultAccessibilityService (24/7 host).
 */
class CallMonitorService : Service() {

    private val coordinator by lazy { (application as CallVaultApp).recorderCoordinator }
    private var foregroundStarted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START_MONITOR

        if (action == ACTION_STOP_MONITOR) {
            _isRunning.value = false
            coordinator.stopMonitoringIfNoHost()
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
            return START_NOT_STICKY
        }

        if (!hasMic(this)) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (!foregroundStarted) {
            val ok = runCatching {
                val notif = buildStandbyNotification()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                } else {
                    startForeground(NOTIFICATION_ID, notif)
                }
                true
            }.getOrDefault(false)
            if (!ok) {
                stopSelf()
                return START_NOT_STICKY
            }
            foregroundStarted = true
            _isRunning.value = true
        }

        val hostLabel = if (CallVaultAccessibilityService.isRunning.value) {
            "Accessibility 24/7 Host + Foreground"
        } else {
            "Foreground Monitor"
        }
        coordinator.ensureMonitoring(hostLabel)

        when (action) {
            ACTION_START_RECORDING -> {
                val source = CallSource.fromNameSafe(intent?.getStringExtra(EXTRA_SOURCE))
                val direction = CallDirection.fromNameSafe(intent?.getStringExtra(EXTRA_DIRECTION))
                val contact = intent?.getStringExtra(EXTRA_CONTACT_NAME).orEmpty().ifBlank { source.displayName }
                val number = intent?.getStringExtra(EXTRA_PHONE_NUMBER).orEmpty()
                coordinator.startRecording(source, direction, contact, number)
            }
            ACTION_STOP_RECORDING -> coordinator.stopRecording()
            ACTION_PAUSE_RESUME -> coordinator.togglePause()
            ACTION_SIMULATE_SPEAKER_TOGGLE -> coordinator.simulateSpeakerToggle()
        }

        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // User swiped CallVault closed from Recents — stop recording playback immediately
        // while keeping the 24/7 call monitor running in standby.
        runCatching { (application as CallVaultApp).playerController.stop() }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        _isRunning.value = false
        coordinator.stopMonitoringIfNoHost()
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val standby = NotificationChannel(
                CHANNEL_STANDBY,
                "CallVault Call Monitor",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Monitors Normal & WhatsApp/VoIP calls for automatic recording"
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
            (context.applicationContext as? CallVaultApp)?.recorderCoordinator
                ?.startRecording(source, direction, contactName, phoneNumber)
        }

        fun stopRecording(context: Context) {
            (context.applicationContext as? CallVaultApp)?.recorderCoordinator?.stopRecording()
        }

        fun togglePause(context: Context) {
            (context.applicationContext as? CallVaultApp)?.recorderCoordinator?.togglePause()
        }

        fun simulateSpeakerToggle(context: Context) {
            (context.applicationContext as? CallVaultApp)?.recorderCoordinator?.simulateSpeakerToggle()
        }
    }
}
