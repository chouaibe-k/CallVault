package com.chouaibe.callvault.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper

/**
 * Passive Audio Route Observer ("Cube ACR Loudspeaker Mute-Fix Guard").
 *
 * CRITICAL DESIGN PRINCIPLE:
 * Never mutates AudioManager.mode or AudioManager.isSpeakerphoneOn during a call!
 * Only observes speakerphone / earpiece / Bluetooth route transitions and notifies
 * SafeAudioCaptureEngine so it can momentarily release AudioRecord during the
 * cellular telephony HAL switch, completely preventing bidirectional call mute.
 */
class AudioRouteGuard(
    private val context: Context,
    private val onRouteChanged: (routeLabel: String, isSpeakerOn: Boolean) -> Unit
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var registered = false
    private var lastRouteLabel: String = ""
    private var lastEventTimeMs: Long = 0L

    private var commDeviceListener: AudioManager.OnCommunicationDeviceChangedListener? = null

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            checkRouteChange()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            checkRouteChange()
        }
    }

    private val routeBroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            checkRouteChange()
        }
    }

    fun start() {
        if (registered) return
        registered = true
        lastRouteLabel = currentRouteLabel()

        audioManager.registerAudioDeviceCallback(deviceCallback, mainHandler)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val listener = AudioManager.OnCommunicationDeviceChangedListener { device ->
                val label = device?.let { describeDevice(it) } ?: currentRouteLabel()
                val speaker = device?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER || isSpeakerphoneActive()
                emitIfChanged(label, speaker)
            }
            commDeviceListener = listener
            runCatching {
                audioManager.addOnCommunicationDeviceChangedListener(context.mainExecutor, listener)
            }
        }

        val filter = IntentFilter().apply {
            addAction(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
            addAction(AudioManager.ACTION_HEADSET_PLUG)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                addAction(AudioManager.ACTION_SPEAKERPHONE_STATE_CHANGED)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(routeBroadcastReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            context.registerReceiver(routeBroadcastReceiver, filter)
        }
    }

    fun stop() {
        if (!registered) return
        registered = false
        runCatching { audioManager.unregisterAudioDeviceCallback(deviceCallback) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            commDeviceListener?.let {
                runCatching { audioManager.removeOnCommunicationDeviceChangedListener(it) }
            }
            commDeviceListener = null
        }
        runCatching { context.unregisterReceiver(routeBroadcastReceiver) }
    }

    fun currentRouteLabel(): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val comm = audioManager.communicationDevice
            if (comm != null) {
                return describeDevice(comm)
            }
        }
        @Suppress("DEPRECATION")
        return when {
            audioManager.isBluetoothScoOn -> "Bluetooth Headset"
            audioManager.isSpeakerphoneOn -> "Loudspeaker"
            audioManager.isWiredHeadsetOn -> "Wired Headset"
            else -> "Earpiece"
        }
    }

    fun isSpeakerphoneActive(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val comm = audioManager.communicationDevice
            if (comm != null) {
                return comm.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            }
        }
        @Suppress("DEPRECATION")
        return audioManager.isSpeakerphoneOn
    }

    private fun checkRouteChange() {
        val label = currentRouteLabel()
        emitIfChanged(label, isSpeakerphoneActive())
    }

    private fun emitIfChanged(label: String, isSpeaker: Boolean) {
        val now = System.currentTimeMillis()
        if (label != lastRouteLabel && (now - lastEventTimeMs) >= 120L) {
            lastRouteLabel = label
            lastEventTimeMs = now
            onRouteChanged(label, isSpeaker)
        }
    }

    private fun describeDevice(device: AudioDeviceInfo): String = when (device.type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Loudspeaker"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Earpiece"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER -> "Bluetooth (${device.productName})"
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_HEADSET -> "Wired Headset"
        else -> "Phone Audio"
    }
}
