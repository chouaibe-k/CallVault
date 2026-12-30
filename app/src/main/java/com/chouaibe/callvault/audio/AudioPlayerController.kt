package com.chouaibe.callvault.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.PlaybackParams
import com.chouaibe.callvault.model.CallRecording
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

data class PlaybackState(
    val activeRecordingId: String? = null,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playbackSpeed: Float = 1.0f,
    val useEarpiece: Boolean = false,
    val errorMessage: String? = null
)

class AudioPlayerController(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var mediaPlayer: MediaPlayer? = null
    private var loudnessEnhancer: android.media.audiofx.LoudnessEnhancer? = null
    private var progressJob: Job? = null

    private val _state = MutableStateFlow(PlaybackState())
    val state: StateFlow<PlaybackState> = _state.asStateFlow()

    @Volatile
    private var lastEarpieceActiveAtMillis: Long = 0L

    fun isEarpiecePlaybackOrCooldownActive(): Boolean {
        val st = _state.value
        if (st.isPlaying && st.useEarpiece) return true
        return (System.currentTimeMillis() - lastEarpieceActiveAtMillis) < 1_500L
    }

    fun togglePlay(recording: CallRecording) {
        val current = _state.value
        if (current.activeRecordingId == recording.id && mediaPlayer != null) {
            if (current.isPlaying) {
                pause()
            } else {
                resume()
            }
            return
        }
        startNew(recording, _state.value.useEarpiece)
    }

    private fun startNew(recording: CallRecording, earpiece: Boolean) {
        stopInternal()
        val file = File(recording.filePath)
        if (!file.exists()) {
            _state.update { it.copy(errorMessage = "Audio file not found on device") }
            return
        }

        val mp = MediaPlayer()
        runCatching {
            if (earpiece) lastEarpieceActiveAtMillis = System.currentTimeMillis()
            applyPlaybackAudioRoute(earpiece)
            val usage = if (earpiece) {
                AudioAttributes.USAGE_VOICE_COMMUNICATION
            } else {
                AudioAttributes.USAGE_MEDIA
            }
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(usage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            mp.setDataSource(file.absolutePath)
            mp.prepare()
            runCatching {
                val enhancer = android.media.audiofx.LoudnessEnhancer(mp.audioSessionId)
                enhancer.setTargetGain(700) // +7 dB crisp playback boost
                enhancer.enabled = true
                loudnessEnhancer = enhancer
            }
            val speed = _state.value.playbackSpeed
            if (speed != 1.0f) {
                runCatching { mp.playbackParams = PlaybackParams().setSpeed(speed) }
            }
            mp.setOnCompletionListener {
                clearPlaybackAudioRoute()
                _state.update { it.copy(isPlaying = false, positionMs = it.durationMs) }
                progressJob?.cancel()
            }
            mp.start()
            mediaPlayer = mp
            _state.value = PlaybackState(
                activeRecordingId = recording.id,
                isPlaying = true,
                positionMs = 0L,
                durationMs = mp.duration.toLong().coerceAtLeast(recording.durationMillis),
                playbackSpeed = speed,
                useEarpiece = earpiece
            )
            startProgressTicker()
        }.onFailure { err ->
            clearPlaybackAudioRoute()
            runCatching { mp.release() }
            _state.update { it.copy(errorMessage = "Playback error: ${err.message}") }
        }
    }

    private fun applyPlaybackAudioRoute(earpiece: Boolean) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager ?: return
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                if (earpiece) {
                    lastEarpieceActiveAtMillis = System.currentTimeMillis()
                    val earpieceDev = am.availableCommunicationDevices.firstOrNull {
                        it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                    }
                    if (earpieceDev != null) {
                        am.mode = android.media.AudioManager.MODE_IN_COMMUNICATION
                        am.setCommunicationDevice(earpieceDev)
                    }
                } else {
                    am.clearCommunicationDevice()
                    am.mode = android.media.AudioManager.MODE_NORMAL
                }
            } else {
                @Suppress("DEPRECATION")
                if (earpiece) {
                    lastEarpieceActiveAtMillis = System.currentTimeMillis()
                    am.mode = android.media.AudioManager.MODE_IN_COMMUNICATION
                    am.isSpeakerphoneOn = false
                } else {
                    am.isSpeakerphoneOn = true
                    am.mode = android.media.AudioManager.MODE_NORMAL
                }
            }
        }
    }

    private fun clearPlaybackAudioRoute() {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager ?: return
        if (_state.value.useEarpiece) {
            lastEarpieceActiveAtMillis = System.currentTimeMillis()
        }
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                am.clearCommunicationDevice()
            }
            if (am.mode == android.media.AudioManager.MODE_IN_COMMUNICATION) {
                am.mode = android.media.AudioManager.MODE_NORMAL
            }
        }
    }

    fun pause() {
        runCatching { mediaPlayer?.pause() }
        clearPlaybackAudioRoute()
        progressJob?.cancel()
        _state.update { it.copy(isPlaying = false) }
    }

    fun resume() {
        runCatching {
            applyPlaybackAudioRoute(_state.value.useEarpiece)
            mediaPlayer?.start()
            _state.update { it.copy(isPlaying = true) }
            startProgressTicker()
        }
    }

    fun seekTo(positionMs: Long) {
        val mp = mediaPlayer ?: return
        val clamped = positionMs.coerceIn(0L, mp.duration.toLong().coerceAtLeast(0L))
        runCatching {
            mp.seekTo(clamped.toInt())
            _state.update { it.copy(positionMs = clamped) }
        }
    }

    fun skipBy(deltaMs: Long) {
        seekTo(_state.value.positionMs + deltaMs)
    }

    fun cycleSpeed() {
        val speeds = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        val next = speeds[(speeds.indexOf(_state.value.playbackSpeed) + 1) % speeds.size]
        _state.update { it.copy(playbackSpeed = next) }
        val mp = mediaPlayer ?: return
        runCatching {
            val wasPlaying = mp.isPlaying
            mp.playbackParams = PlaybackParams().setSpeed(next)
            if (!wasPlaying) mp.pause()
        }
    }

    fun toggleEarpiece(recording: CallRecording?) {
        val nextEarpiece = !_state.value.useEarpiece
        _state.update { it.copy(useEarpiece = nextEarpiece) }
        if (recording != null && _state.value.activeRecordingId == recording.id) {
            val pos = _state.value.positionMs
            val playing = _state.value.isPlaying
            startNew(recording, nextEarpiece)
            seekTo(pos)
            if (!playing) pause()
        }
    }

    fun stop() {
        stopInternal()
        _state.value = PlaybackState(
            playbackSpeed = _state.value.playbackSpeed,
            useEarpiece = _state.value.useEarpiece
        )
    }

    private fun startProgressTicker() {
        progressJob?.cancel()
        progressJob = scope.launch {
            while (isActive) {
                val mp = mediaPlayer ?: break
                if (mp.isPlaying) {
                    _state.update {
                        it.copy(
                            positionMs = mp.currentPosition.toLong(),
                            durationMs = mp.duration.toLong().coerceAtLeast(it.durationMs)
                        )
                    }
                }
                delay(120L)
            }
        }
    }

    private fun stopInternal() {
        progressJob?.cancel()
        clearPlaybackAudioRoute()
        runCatching {
            loudnessEnhancer?.enabled = false
            loudnessEnhancer?.release()
        }
        loudnessEnhancer = null
        runCatching {
            mediaPlayer?.stop()
            mediaPlayer?.release()
        }
        mediaPlayer = null
    }
}
