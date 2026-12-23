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
    val speakerGuardHandoffs: Int
)

/**
 * SafeAudioCaptureEngine — engineered specifically to prevent the cellular
 * loudspeaker ON -> OFF bidirectional mute bug seen in Cube ACR and to survive
 * Android 14–16 OEM audio HAL transitions without crashing.
 */
class SafeAudioCaptureEngine(
    private val outputDir: File,
    private val baseFileName: String,
    private val preferredFormat: AudioFormatOption,
    private val preferredSource: AudioSourceOption,
    private val sampleRateHz: Int = 16000,
    private val aacBitrateBps: Int = 96000,
    private val gainBoost: Float = 1.6f,
    private val safeRouteHandoffEnabled: Boolean = true,
    private val routeSettleDelayMs: Int = 400,
    private val onAmplitude: (Float) -> Unit = {},
    private val onDiagnostic: (String) -> Unit = {},
    private val onRouteHandoffState: (inProgress: Boolean, routeDesc: String, handoffCount: Int) -> Unit = { _, _, _ -> }
) {
    private val running = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)
    private val routeResetRequested = AtomicBoolean(false)
    private val pendingRouteDesc = AtomicReference("")
    private val handoffCounter = AtomicInteger(0)

    private var workerThread: Thread? = null
    private var startTimeMs: Long = 0L
    private var actualFormatUsed: AudioFormatOption = preferredFormat
    private var activeOutputFile: File? = null
    private var finalResult: CaptureResult? = null

    private val rawPeaks = mutableListOf<Float>()

    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return false
        startTimeMs = System.currentTimeMillis()
        rawPeaks.clear()
        handoffCounter.set(0)

        val (writer, usedFormat) = createWriter()
        actualFormatUsed = usedFormat
        activeOutputFile = writer.outputFile

        workerThread = thread(start = true, name = "CallVault-AudioCapture") {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            runCaptureLoop(writer)
        }
        return true
    }

    fun setPaused(pause: Boolean) {
        paused.set(pause)
    }

    fun triggerSafeRouteHandoff(routeLabel: String) {
        if (!running.get() || !safeRouteHandoffEnabled) return
        pendingRouteDesc.set(routeLabel)
        routeResetRequested.set(true)
    }

    fun stop(): CaptureResult? {
        running.set(false)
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
    private fun openAudioRecord(minBufBytes: Int): Pair<AudioRecord, Int>? {
        val candidates = linkedSetOf(
            preferredSource.androidSource,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.UNPROCESSED
        )
        val bufferSize = maxOf(minBufBytes * 2, sampleRateHz / 2)
        for (src in candidates) {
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
                        rec to src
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
        }.getOrDefault(4096).coerceAtLeast(2048)

        val chunkShorts = (sampleRateHz / 25).coerceAtLeast(640) // ~40ms chunks
        val pcmBuffer = ShortArray(chunkShorts)
        val silenceBuffer = ShortArray(chunkShorts)

        var opened = openAudioRecord(minBuf)
        var audioRecord: AudioRecord? = opened?.first
        if (opened != null) {
            onDiagnostic("AudioRecord active (source=${opened.second}, ${sampleRateHz}Hz, ${actualFormatUsed.extension.uppercase()})")
        } else {
            onDiagnostic("Waiting for microphone access — retrying automatically…")
        }

        var lastWaveSampleMs = System.currentTimeMillis()
        var currentWindowPeak = 0f
        var consecutiveErrors = 0

        try {
            while (running.get()) {
                // Handle Safe Speakerphone Route Handoff
                if (routeResetRequested.compareAndSet(true, false)) {
                    val routeName = pendingRouteDesc.get()
                    val count = handoffCounter.incrementAndGet()
                    onRouteHandoffState(true, routeName, count)

                    releaseAudioRecord(audioRecord)
                    audioRecord = null

                    val settleSteps = (routeSettleDelayMs / 40).coerceAtLeast(3)
                    for (step in 0 until settleSteps) {
                        if (!running.get()) break
                        runCatching { writer.writePcm(silenceBuffer, silenceBuffer.size) }
                        onAmplitude(0.02f)
                        Thread.sleep(40L)
                    }

                    if (running.get()) {
                        opened = openAudioRecord(minBuf)
                        audioRecord = opened?.first
                    }
                    onRouteHandoffState(false, routeName, count)
                    consecutiveErrors = 0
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
                    opened = openAudioRecord(minBuf)
                    audioRecord = opened?.first
                    continue
                }

                val readCount = runCatching { rec.read(pcmBuffer, 0, pcmBuffer.size) }.getOrDefault(-1)
                if (readCount > 0) {
                    consecutiveErrors = 0
                    val peak = AudioGainProcessor.applyGainInPlace(pcmBuffer, readCount, gainBoost)
                    runCatching { writer.writePcm(pcmBuffer, readCount) }
                    onAmplitude(peak)
                    if (peak > currentWindowPeak) currentWindowPeak = peak

                    val now = System.currentTimeMillis()
                    if (now - lastWaveSampleMs >= 160L) {
                        rawPeaks.add(currentWindowPeak.coerceIn(0.06f, 1.0f))
                        currentWindowPeak = 0f
                        lastWaveSampleMs = now
                    }
                } else {
                    consecutiveErrors++
                    // Auto-recover from ERROR_DEAD_OBJECT or stalled audio stream on Android 14-16
                    if (readCount < 0 || consecutiveErrors >= 20) {
                        onDiagnostic("Audio stream interrupted (code=$readCount) — re-attaching cleanly")
                        releaseAudioRecord(audioRecord)
                        audioRecord = null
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
            val sizeBytes = runCatching { writer.finish() }.getOrDefault(writer.outputFile.length())
            val durationMs = (System.currentTimeMillis() - startTimeMs).coerceAtLeast(500L)
            finalResult = CaptureResult(
                outputFile = writer.outputFile,
                formatUsed = actualFormatUsed,
                durationMillis = durationMs,
                fileSizeBytes = sizeBytes,
                waveform = downsampleWaveform(rawPeaks, targetBars = 48),
                speakerGuardHandoffs = handoffCounter.get()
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
