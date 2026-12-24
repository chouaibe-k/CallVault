package com.chouaibe.callvault.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import com.chouaibe.callvault.model.AudioFormatOption
import com.chouaibe.callvault.model.AudioSourceOption
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

data class CaptureResult(
    val outputFile: File,
    val formatUsed: AudioFormatOption,
    val durationMillis: Long,
    val fileSizeBytes: Long,
    val waveform: List<Float>,
    val speakerGuardHandoffs: Int,
    val audioSourceUsed: Int
)

/**
 * SafeAudioCaptureEngine — engineered specifically to:
 * 1. Prevent the cellular loudspeaker ON -> OFF bidirectional mute bug (Safe Speaker Toggle Guard).
 * 2. Survive Android 14–16 OEM audio HAL transitions & ERROR_DEAD_OBJECT without crashing.
 * 3. Automatically probe alternate AudioSources if the first source returns pure digital silence
 *    (0x0000) during a live call on OEM ROMs like Motorola/Samsung/Xiaomi.
 */
class SafeAudioCaptureEngine(
    private val outputDir: File,
    private val baseFileName: String,
    private val preferredFormat: AudioFormatOption,
    private val preferredSource: AudioSourceOption,
    private val isCellularCall: Boolean = false,
    private val sampleRateHz: Int = 48000,
    private val aacBitrateBps: Int = 64000,
    private val gainBoost: Float = 1.1f,
    private val safeRouteHandoffEnabled: Boolean = true,
    private val routeSettleDelayMs: Int = 900,
    private val onAmplitude: (Float) -> Unit = {},
    private val onDiagnostic: (String) -> Unit = {},
    private val onRouteHandoffState: (inProgress: Boolean, routeDesc: String, handoffCount: Int) -> Unit = { _, _, _ -> }
) {
    private val running = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)
    private val routeResetRequested = AtomicBoolean(false)
    private val pendingRouteDesc = AtomicReference("")
    private val handoffCounter = AtomicInteger(0)
    private val lastHandoffTriggerMs = java.util.concurrent.atomic.AtomicLong(0L)

    @Volatile
    private var liveAudioRecordRef: AudioRecord? = null

    private var workerThread: Thread? = null
    private var startTimeMs: Long = 0L
    private var actualFormatUsed: AudioFormatOption = preferredFormat
    private var activeSourceId: Int = preferredSource.androidSource
    private var finalResult: CaptureResult? = null

    private val rawPeaks = mutableListOf<Float>()

    // CRITICAL: Never auto-probe VOICE_COMMUNICATION on Normal Cellular Calls,
    // because VOICE_COMMUNICATION engages a competing VoIP DSP session on Qualcomm PAL
    // that deadlocks the earpiece when Speakerphone is switched OFF!
    private val sourcePriorityList: List<Int> = if (isCellularCall) {
        linkedSetOf(
            preferredSource.androidSource,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.UNPROCESSED
        ).toList()
    } else {
        linkedSetOf(
            preferredSource.androidSource,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.UNPROCESSED
        ).toList()
    }

    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return false
        startTimeMs = System.currentTimeMillis()
        rawPeaks.clear()
        handoffCounter.set(0)

        val (writer, usedFormat) = createWriter()
        actualFormatUsed = usedFormat

        workerThread = thread(start = true, name = "CallVault-AudioCapture") {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            runCaptureLoop(writer)
        }
        return true
    }

    fun setPaused(pause: Boolean) {
        paused.set(pause)
    }

    /**
     * Immediately interrupts & stops AudioRecord in <1ms so the Qualcomm PAL cellular
     * voice HAL has completely unobstructed control while switching Speaker <-> Earpiece.
     */
    fun triggerSafeRouteHandoff(routeLabel: String) {
        if (!running.get() || !safeRouteHandoffEnabled) return
        val now = System.currentTimeMillis()
        // Deduplicate back-to-back pre-click + route-changed events within 650ms
        val prev = lastHandoffTriggerMs.get()
        if ((now - prev) < 650L && routeResetRequested.get()) return
        lastHandoffTriggerMs.set(now)

        pendingRouteDesc.set(routeLabel)
        routeResetRequested.set(true)
        // Synchronously unblock rec.read() and release hardware mic capture path immediately!
        runCatching {
            liveAudioRecordRef?.let { rec ->
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    rec.stop()
                }
            }
        }
    }

    fun stop(): CaptureResult? {
        running.set(false)
        runCatching { liveAudioRecordRef?.stop() }
        runCatching { workerThread?.join(3000L) }
        workerThread = null
        return finalResult
    }

    private fun createWriter(): Pair<PcmAudioWriter, AudioFormatOption> {
        outputDir.mkdirs()
        if (preferredFormat == AudioFormatOption.M4A_AAC) {
            val m4aFile = File(outputDir, "$baseFileName.m4a")
            val m4aWriter = runCatching {
                M4aAacAudioWriter(m4aFile, sampleRateHz, aacBitrateBps)
            }.getOrNull()
            if (m4aWriter != null) {
                return m4aWriter to AudioFormatOption.M4A_AAC
            }
            m4aFile.delete()
        }
        val wavFile = File(outputDir, "$baseFileName.wav")
        return WavAudioWriter(wavFile, sampleRateHz) to AudioFormatOption.WAV_PCM
    }

    @SuppressLint("MissingPermission")
    private fun openAudioRecord(minBufBytes: Int, startIndex: Int = 0): Pair<AudioRecord, Int>? {
        // Generous ~500ms hardware ring buffer prevents frame-drop crackling & interference
        val bufferSize = maxOf(minBufBytes * 4, sampleRateHz)
        for (idx in startIndex until sourcePriorityList.size) {
            val src = sourcePriorityList[idx]
            val candidate = runCatching {
                val rec = AudioRecord(
                    src,
                    sampleRateHz,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize
                )
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    rec.startRecording()
                    if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        rec to idx
                    } else {
                        rec.release()
                        null
                    }
                } else {
                    rec.release()
                    null
                }
            }.getOrNull()
            if (candidate != null) return candidate
        }
        return null
    }

    private fun runCaptureLoop(writer: PcmAudioWriter) {
        val minBuf = runCatching {
            AudioRecord.getMinBufferSize(
                sampleRateHz,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
        }.getOrDefault(8192).coerceAtLeast(4096)

        val chunkShorts = (sampleRateHz / 25).coerceAtLeast(1024) // ~40ms chunks
        val pcmBuffer = ShortArray(chunkShorts)
        val silenceBuffer = ShortArray(chunkShorts)
        val voiceFilter = VoiceCleanupFilter(sampleRateHz)

        var currentSourceIdx = 0
        var opened = openAudioRecord(minBuf, currentSourceIdx)
        var audioRecord: AudioRecord? = opened?.first
        liveAudioRecordRef = audioRecord
        if (opened != null) {
            currentSourceIdx = opened.second
            activeSourceId = sourcePriorityList[currentSourceIdx]
            onDiagnostic("AudioRecord started (source=${sourceLabel(activeSourceId)}, ${sampleRateHz}Hz, ${actualFormatUsed.extension.uppercase()})")
        } else {
            onDiagnostic("Waiting for microphone access — retrying automatically…")
        }

        var lastWaveSampleMs = System.currentTimeMillis()
        var currentWindowPeak = 0f
        var consecutiveErrors = 0
        var consecutiveZeroChunks = 0
        var hasEverCapturedRealAudio = false

        try {
            while (running.get()) {
                // Handle Safe Speakerphone Route Handoff
                if (routeResetRequested.compareAndSet(true, false)) {
                    val routeName = pendingRouteDesc.get()
                    val count = handoffCounter.incrementAndGet()
                    onRouteHandoffState(true, routeName, count)

                    releaseAudioRecord(audioRecord)
                    audioRecord = null
                    liveAudioRecordRef = null

                    val settleSteps = (routeSettleDelayMs / 40).coerceAtLeast(8)
                    for (step in 0 until settleSteps) {
                        if (!running.get()) break
                        runCatching { writer.writePcm(silenceBuffer, silenceBuffer.size) }
                        onAmplitude(0.02f)
                        Thread.sleep(40L)
                    }

                    if (running.get()) {
                        opened = openAudioRecord(minBuf, currentSourceIdx) ?: openAudioRecord(minBuf, 0)
                        audioRecord = opened?.first
                        liveAudioRecordRef = audioRecord
                        if (opened != null) {
                            currentSourceIdx = opened.second
                            activeSourceId = sourcePriorityList[currentSourceIdx]
                        }
                    }
                    onRouteHandoffState(false, routeName, count)
                    consecutiveErrors = 0
                    consecutiveZeroChunks = 0
                    continue
                }

                if (paused.get()) {
                    onAmplitude(0f)
                    Thread.sleep(50L)
                    continue
                }

                val rec = audioRecord
                if (rec == null) {
                    runCatching { writer.writePcm(silenceBuffer, silenceBuffer.size) }
                    Thread.sleep(200L)
                    opened = openAudioRecord(minBuf, currentSourceIdx) ?: openAudioRecord(minBuf, 0)
                    audioRecord = opened?.first
                    liveAudioRecordRef = audioRecord
                    if (opened != null) {
                        currentSourceIdx = opened.second
                        activeSourceId = sourcePriorityList[currentSourceIdx]
                    }
                    continue
                }

                val readCount = runCatching { rec.read(pcmBuffer, 0, pcmBuffer.size) }.getOrDefault(-1)
                if (routeResetRequested.get()) {
                    // Interrupted synchronously by Dialer speaker toggle — jump straight to release!
                    continue
                }
                if (readCount > 0) {
                    consecutiveErrors = 0
                    val peak = voiceFilter.processInPlace(pcmBuffer, readCount, gainBoost, filterEnabled = true)
                    runCatching { writer.writePcm(pcmBuffer, readCount) }
                    onAmplitude(peak)
                    if (peak > currentWindowPeak) currentWindowPeak = peak

                    if (peak > 0.001f) {
                        hasEverCapturedRealAudio = true
                        consecutiveZeroChunks = 0
                    } else if (!hasEverCapturedRealAudio) {
                        consecutiveZeroChunks++
                        if (consecutiveZeroChunks >= 55 && currentSourceIdx + 1 < sourcePriorityList.size) {
                            val nextIdx = currentSourceIdx + 1
                            onDiagnostic("Source ${sourceLabel(activeSourceId)} silenced by OS — auto-switching to ${sourceLabel(sourcePriorityList[nextIdx])}")
                            releaseAudioRecord(audioRecord)
                            audioRecord = null
                            liveAudioRecordRef = null
                            consecutiveZeroChunks = 0
                            opened = openAudioRecord(minBuf, nextIdx)
                            if (opened != null) {
                                audioRecord = opened.first
                                liveAudioRecordRef = audioRecord
                                currentSourceIdx = opened.second
                                activeSourceId = sourcePriorityList[currentSourceIdx]
                                onDiagnostic("Switched active source to ${sourceLabel(activeSourceId)}")
                            } else {
                                opened = openAudioRecord(minBuf, 0)
                                audioRecord = opened?.first
                                liveAudioRecordRef = audioRecord
                            }
                        }
                    }

                    val now = System.currentTimeMillis()
                    if (now - lastWaveSampleMs >= 160L) {
                        rawPeaks.add(currentWindowPeak.coerceIn(0.06f, 1.0f))
                        currentWindowPeak = 0f
                        lastWaveSampleMs = now
                    }
                } else {
                    consecutiveErrors++
                    if (readCount < 0 || consecutiveErrors >= 20) {
                        onDiagnostic("Audio stream interrupted (code=$readCount) — re-attaching cleanly")
                        releaseAudioRecord(audioRecord)
                        audioRecord = null
                        liveAudioRecordRef = null
                        consecutiveErrors = 0
                        Thread.sleep(180L)
                    } else {
                        Thread.sleep(20L)
                    }
                }
            }
        } catch (t: Throwable) {
            onDiagnostic("Capture loop recovered from error: ${t.message}")
        } finally {
            releaseAudioRecord(audioRecord)
            liveAudioRecordRef = null
            val sizeBytes = runCatching { writer.finish() }.getOrDefault(writer.outputFile.length())
            val durationMs = (System.currentTimeMillis() - startTimeMs).coerceAtLeast(500L)
            finalResult = CaptureResult(
                outputFile = writer.outputFile,
                formatUsed = actualFormatUsed,
                durationMillis = durationMs,
                fileSizeBytes = sizeBytes,
                waveform = downsampleWaveform(rawPeaks, targetBars = 48),
                speakerGuardHandoffs = handoffCounter.get(),
                audioSourceUsed = activeSourceId
            )
            onAmplitude(0f)
        }
    }

    private fun releaseAudioRecord(rec: AudioRecord?) {
        if (rec == null) return
        runCatching {
            if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                rec.stop()
            }
        }
        runCatching { rec.release() }
    }

    private fun sourceLabel(src: Int): String = when (src) {
        MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION"
        MediaRecorder.AudioSource.MIC -> "MIC"
        MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "VOICE_COMMUNICATION"
        MediaRecorder.AudioSource.UNPROCESSED -> "UNPROCESSED"
        MediaRecorder.AudioSource.VOICE_CALL -> "VOICE_CALL"
        else -> "SRC_$src"
    }

    companion object {
        fun downsampleWaveform(peaks: List<Float>, targetBars: Int = 48): List<Float> {
            if (peaks.isEmpty()) {
                return List(targetBars) { idx ->
                    val phase = (idx % 8) / 8f
                    (0.14f + 0.18f * phase).coerceIn(0.08f, 0.9f)
                }
            }
            if (peaks.size <= targetBars) {
                return peaks + List(targetBars - peaks.size) { 0.08f }
            }
            val bucketSize = peaks.size.toFloat() / targetBars
            return List(targetBars) { i ->
                val start = (i * bucketSize).toInt().coerceIn(0, peaks.lastIndex)
                val end = (((i + 1) * bucketSize).toInt()).coerceIn(start + 1, peaks.size)
                var maxVal = 0.08f
                for (j in start until end) {
                    if (peaks[j] > maxVal) maxVal = peaks[j]
                }
                maxVal.coerceIn(0.08f, 1.0f)
            }
        }
    }
}
