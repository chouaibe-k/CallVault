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
 * Passive Audio Route Observer ("Qualcomm PAL / Cube ACR Loudspeaker Mute-Fix Guard").
 *
 * CRITICAL DESIGN PRINCIPLE:
 * Never mutates AudioManager.mode or AudioManager.isSpeakerphoneOn during a call!
 * Combines 4 passive observers (OnCommunicationDeviceChangedListener, AudioDeviceCallback,
 * system broadcasts with RECEIVER_EXPORTED, and a 150 ms passive route poll) so speakerphone
 * transitions are ALWAYS caught immediately on Motorola/Qualcomm Android 14–16.
 */
class AudioRouteGuard(
    private val context: Context,
    private val onRouteChanged: (routeLabel: String, isSpeakerOn: Boolean) -> Unit
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var registered = false
    private var lastRouteLabel: String = ""
    private var lastSpeakerState: Boolean = false
    private var lastEventTimeMs: Long = 0L

    private var commDeviceListener: AudioManager.OnCommunicationDeviceChangedListener? = null

    private val fastPollRunnable = object : Runnable {
        override fun run() {
            if (!registered) return
            checkRouteChange()
            mainHandler.postDelayed(this, 100L)
        }
    }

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
        lastSpeakerState = isSpeakerphoneActive()

        audioManager.registerAudioDeviceCallback(deviceCallback, mainHandler)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val listener = AudioManager.OnCommunicationDeviceChangedListener { device ->
                val speaker = device?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER || isSpeakerphoneActive()
                val label = if (speaker) "Loudspeaker" else (device?.let { describeDevice(it) } ?: currentRouteLabel())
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
            // System broadcasts require RECEIVER_EXPORTED on Android 13-16
            context.registerReceiver(routeBroadcastReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            context.registerReceiver(routeBroadcastReceiver, filter)
        }

        mainHandler.postDelayed(fastPollRunnable, 100L)
    }

    fun stop() {
        if (!registered) return
        registered = false
        mainHandler.removeCallbacks(fastPollRunnable)
        runCatching { audioManager.unregisterAudioDeviceCallback(deviceCallback) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            commDeviceListener?.let {
                runCatching { audioManager.removeOnCommunicationDeviceChangedListener(it) }
            }
            commDeviceListener = null
        }
        runCatching { context.unregisterReceiver(routeBroadcastReceiver) }
    }

    fun checkNow() {
        if (!registered) return
        mainHandler.post { if (registered) checkRouteChange() }
    }

    fun currentRouteLabel(): String {
        if (isSpeakerphoneActive()) return "Loudspeaker"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val comm = audioManager.communicationDevice
            if (comm != null) {
                return describeDevice(comm)
            }
        }
        @Suppress("DEPRECATION")
        return when {
            audioManager.isBluetoothScoOn -> "Bluetooth Headset"
            audioManager.isWiredHeadsetOn -> "Wired Headset"
            else -> "Earpiece"
        }
    }

    @Suppress("DEPRECATION")
    fun isSpeakerphoneActive(): Boolean {
        val commIsSpeaker = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        } else {
            false
        }
        val legacyIsSpeaker = runCatching { audioManager.isSpeakerphoneOn }.getOrDefault(false)
        return commIsSpeaker || legacyIsSpeaker
    }

    private fun checkRouteChange() {
        val label = currentRouteLabel()
        val speaker = isSpeakerphoneActive()
        emitIfChanged(label, speaker)
    }

    private fun emitIfChanged(label: String, isSpeaker: Boolean) {
        val now = System.currentTimeMillis()
        if ((label != lastRouteLabel || isSpeaker != lastSpeakerState) && (now - lastEventTimeMs) >= 80L) {
            lastRouteLabel = label
            lastSpeakerState = isSpeaker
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
