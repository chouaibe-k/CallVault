package com.chouaibe.callvault.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.ParcelFileDescriptor
import android.os.Process
import com.chouaibe.callvault.model.AudioFormatOption
import com.chouaibe.callvault.model.AudioSourceOption
import com.chouaibe.callvault.shizuku.IShizukuCallAudioService
import com.chouaibe.callvault.shizuku.ShizukuAudioManager
import com.chouaibe.callvault.shizuku.ShizukuStatus
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

data class CaptureResult(
    val outputFile: File,
    val formatUsed: AudioFormatOption,
    val durationMillis: Long,
    val fileSizeBytes: Long,
    val waveform: List<Float>,
    val speakerGuardHandoffs: Int,
    val audioSourceUsed: Int,
    val maxRawPeak: Float = 0f
)

/**
 * SafeAudioCaptureEngine — two-tier call audio capture engine:
 * Tier 1 (Normal Cellular Calls when Shizuku is running & authorized):
 *   Uses ShizukuCallAudioService (UID 2000 / com.android.shell with CAPTURE_AUDIO_OUTPUT)
 *   to open MediaRecorder.AudioSource.VOICE_CALL directly from the cellular modem's digital
 *   uplink + downlink mix. Gives studio-clear two-way voice (caller + callee equal volume,
 *   works on Earpiece, Speakerphone & Bluetooth) with ZERO Speaker ON -> OFF mute!
 * Tier 2 (WhatsApp/VoIP calls, or fallback when Shizuku is not active):
 *   Standard local AudioRecord with Safe Speaker Toggle Guard and Adaptive Callee Auto-Leveler.
 */
class SafeAudioCaptureEngine(
    private val outputDir: File,
    private val baseFileName: String,
    private val preferredFormat: AudioFormatOption,
    private val preferredSource: AudioSourceOption,
    private val isCellularCall: Boolean = false,
    private val shizukuAudioManager: ShizukuAudioManager? = null,
    private val sampleRateHz: Int = 48000,
    private val aacBitrateBps: Int = 64000,
    private val gainBoost: Float = 1.1f,
    private val safeRouteHandoffEnabled: Boolean = true,
    private val pauseWhileOnSpeaker: Boolean = false,
    private val stopCaptureAfterSpeakerOff: Boolean = false,
    private val initialSpeakerOn: Boolean = false,
    private val routeSettleDelayMs: Int = 900,
    private val onAmplitude: (Float) -> Unit = {},
    private val onDiagnostic: (String) -> Unit = {},
    private val onRouteHandoffState: (inProgress: Boolean, routeDesc: String, handoffCount: Int) -> Unit = { _, _, _ -> }
) {
    private val running = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)
    private val usingShizukuDirect = AtomicBoolean(false)
    private val speakerHoldOffActive = AtomicBoolean(false)
    private val permanentlyPausedAfterSpeakerOff = AtomicBoolean(false)
    private val sawSpeakerDuringCall = AtomicBoolean(false)
    private val routeResetRequested = AtomicBoolean(false)
    private val handoffInProgress = AtomicBoolean(false)
    private val pendingRouteDesc = AtomicReference("")
    private val handoffCounter = AtomicInteger(0)
    private val lastHandoffTriggerMs = AtomicLong(0L)

    @Volatile
    private var liveAudioRecordRef: AudioRecord? = null

    @Volatile
    private var activeShizukuService: IShizukuCallAudioService? = null

    @Volatile
    private var activeShizukuReadPipe: ParcelFileDescriptor? = null

    private var workerThread: Thread? = null
    private var startTimeMs: Long = 0L
    private var actualFormatUsed: AudioFormatOption = preferredFormat
    private var activeSourceId: Int = preferredSource.androidSource
    private var finalResult: CaptureResult? = null

    private val rawPeaks = mutableListOf<Float>()

    private val sourcePriorityList: List<Int> = if (isCellularCall) {
        linkedSetOf(
            preferredSource.androidSource,
            MediaRecorder.AudioSource.UNPROCESSED,
            MediaRecorder.AudioSource.CAMCORDER,
            MediaRecorder.AudioSource.MIC
        ).toList()
    } else {
        linkedSetOf(
            preferredSource.androidSource,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.UNPROCESSED,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        ).toList()
    }

    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return false
        startTimeMs = System.currentTimeMillis()
        rawPeaks.clear()
        handoffCounter.set(0)
        usingShizukuDirect.set(false)
        permanentlyPausedAfterSpeakerOff.set(false)
        sawSpeakerDuringCall.set(initialSpeakerOn)
        speakerHoldOffActive.set(pauseWhileOnSpeaker && initialSpeakerOn)

        workerThread = thread(start = true, name = "CallVault-AudioCapture") {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }

            // Tier 1: Try Shizuku Direct VOICE_CALL for Normal Cellular Calls!
            if (isCellularCall && shizukuAudioManager != null &&
                shizukuAudioManager.refreshStatus() == ShizukuStatus.READY
            ) {
                val handledByShizuku = runShizukuDirectCaptureLoop(shizukuAudioManager)
                if (handledByShizuku || !running.get()) {
                    return@thread
                }
            }

            // Tier 2: Standard local AudioRecord capture (WhatsApp/VoIP or non-Shizuku fallback)
            val (writer, usedFormat) = createWriter(sampleRateHz)
            actualFormatUsed = usedFormat
            runCaptureLoop(writer)
        }
        return true
    }

    fun setPaused(pause: Boolean) {
        paused.set(pause)
    }

    fun setSpeakerHoldOff(isSpeakerOn: Boolean, routeLabel: String) {
        // Shizuku VOICE_CALL taps the internal modem voice mix directly (zero mic contention),
        // so Speaker ON <-> OFF never needs to interrupt recording!
        if (usingShizukuDirect.get()) return
        if (!running.get() || !safeRouteHandoffEnabled || permanentlyPausedAfterSpeakerOff.get()) return
        if (isSpeakerOn) {
            sawSpeakerDuringCall.set(true)
        }

        if (!isSpeakerOn && sawSpeakerDuringCall.get() && stopCaptureAfterSpeakerOff) {
            permanentlyPausedAfterSpeakerOff.set(true)
            speakerHoldOffActive.set(true)
            stopLiveRecordNow()
            onDiagnostic("Speaker OFF ($routeLabel) — released mic for remainder of call (Zero-Mute Fallback)")
            return
        }

        if (!pauseWhileOnSpeaker) {
            triggerSafeRouteHandoff(routeLabel)
            return
        }

        val wasHolding = speakerHoldOffActive.getAndSet(isSpeakerOn)
        pendingRouteDesc.set(routeLabel)

        if (isSpeakerOn) {
            stopLiveRecordNow()
            if (!wasHolding) {
                val count = handoffCounter.incrementAndGet()
                onRouteHandoffState(true, "Loudspeaker (Mic Paused — Anti-Mute)", count)
            }
        } else if (wasHolding) {
            onDiagnostic("Speaker OFF ($routeLabel) — AudioRecord was already closed; settling ${routeSettleDelayMs}ms before resuming")
        }
    }

    fun triggerSafeRouteHandoff(routeLabel: String) {
        if (usingShizukuDirect.get()) return
        if (!running.get() || !safeRouteHandoffEnabled) return
        if (speakerHoldOffActive.get()) return
        val now = System.currentTimeMillis()
        val prev = lastHandoffTriggerMs.get()
        if ((now - prev) < 1500L && (routeResetRequested.get() || handoffInProgress.get())) return
        lastHandoffTriggerMs.set(now)

        pendingRouteDesc.set(routeLabel)
        routeResetRequested.set(true)
        stopLiveRecordNow()
    }

    private fun stopLiveRecordNow() {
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
        stopLiveRecordNow()
        runCatching { activeShizukuService?.stopCapture() }
        runCatching { activeShizukuReadPipe?.close() }
        runCatching { workerThread?.join(3500L) }
        workerThread = null
        return finalResult
    }

    /**
     * Runs privileged Shizuku UID 2000 direct VOICE_CALL modem recording.
     * Returns true if Shizuku successfully captured the call, or false to fall back cleanly.
     */
    private fun runShizukuDirectCaptureLoop(shizuku: ShizukuAudioManager): Boolean {
        val svc = shizuku.bindServiceBlocking(timeoutMs = 3000L)
        if (svc == null) {
            onDiagnostic("Shizuku UserService bind timed out — falling back to standard engine")
            return false
        }

        val pipe = runCatching { ParcelFileDescriptor.createPipe() }.getOrNull()
        if (pipe == null) {
            onDiagnostic("Shizuku pipe creation failed — falling back to standard engine")
            return false
        }
        val readPipe = pipe[0]
        val writePipe = pipe[1]

        val startReply = runCatching {
            svc.startVoiceCallCapture(writePipe, sampleRateHz)
        }.getOrElse { "ERR:${it.javaClass.simpleName}:${it.message}" }

        // Close our local handle to writePipe immediately (Shizuku process now owns its dup)
        runCatching { writePipe.close() }

        if (!startReply.startsWith("OK:")) {
            runCatching { readPipe.close() }
            onDiagnostic("Shizuku VOICE_CALL unavailable ($startReply) — falling back to standard engine")
            return false
        }

        // Format: "OK:VOICE_CALL:16000"
        val parts = startReply.split(":")
        val srcName = parts.getOrNull(1) ?: "VOICE_CALL"
        val actualSr = parts.getOrNull(2)?.toIntOrNull()?.coerceIn(8000, 48000) ?: sampleRateHz
        activeSourceId = when (srcName) {
            "VOICE_DOWNLINK" -> MediaRecorder.AudioSource.VOICE_DOWNLINK
            "VOICE_UPLINK" -> MediaRecorder.AudioSource.VOICE_UPLINK
            else -> MediaRecorder.AudioSource.VOICE_CALL
        }

        usingShizukuDirect.set(true)
        activeShizukuService = svc
        activeShizukuReadPipe = readPipe

        val (writer, usedFormat) = createWriter(actualSr)
        actualFormatUsed = usedFormat
        onDiagnostic("Shizuku HD Direct started (source=$srcName, ${actualSr}Hz, ${usedFormat.extension.uppercase()}, uid=${runCatching { svc.uid }.getOrDefault(2000)})")

        val chunkShorts = (actualSr / 25).coerceAtLeast(640) // ~40ms
        val byteBuf = ByteArray(chunkShorts * 2)
        val pcmBuf = ShortArray(chunkShorts)
        var totalSamplesWritten = 0L
        var maxRawPeakSeen = 0f
        var lastWaveSampleMs = System.currentTimeMillis()
        var currentWindowPeak = 0f

        try {
            ParcelFileDescriptor.AutoCloseInputStream(readPipe).use { input ->
                var leftoverByte: Int = -1
                while (running.get()) {
                    val readBytes = input.read(byteBuf, 0, byteBuf.size)
                    if (readBytes <= 0) break
                    if (paused.get()) {
                        onAmplitude(0f)
                        continue
                    }

                    // Convert little-endian 16-bit PCM bytes to ShortArray (handling odd byte splits)
                    var outIdx = 0
                    var pos = 0
                    if (leftoverByte != -1 && readBytes > 0) {
                        val lo = leftoverByte and 0xFF
                        val hi = byteBuf[0].toInt() and 0xFF
                        pcmBuf[outIdx++] = ((hi shl 8) or lo).toShort()
                        leftoverByte = -1
                        pos = 1
                    }
                    while (pos + 1 < readBytes && outIdx < pcmBuf.size) {
                        val lo = byteBuf[pos].toInt() and 0xFF
                        val hi = byteBuf[pos + 1].toInt() and 0xFF
                        pcmBuf[outIdx++] = ((hi shl 8) or lo).toShort()
                        pos += 2
                    }
                    if (pos < readBytes) {
                        leftoverByte = byteBuf[pos].toInt() and 0xFF
                    }

                    if (outIdx > 0) {
                        val peak = AudioGainProcessor.applyGainInPlace(pcmBuf, outIdx, gainBoost.coerceIn(1.0f, 2.0f))
                        if (peak > maxRawPeakSeen) maxRawPeakSeen = peak
                        runCatching {
                            writer.writePcm(pcmBuf, outIdx)
                            totalSamplesWritten += outIdx
                        }
                        onAmplitude(peak)
                        if (peak > currentWindowPeak) currentWindowPeak = peak

                        val now = System.currentTimeMillis()
                        if (now - lastWaveSampleMs >= 160L) {
                            rawPeaks.add(currentWindowPeak.coerceIn(0.06f, 1.0f))
                            currentWindowPeak = 0f
                            lastWaveSampleMs = now
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            if (running.get()) {
                onDiagnostic("Shizuku PCM stream ended: ${t.message}")
            }
        } finally {
            usingShizukuDirect.set(false)
            runCatching { svc.stopCapture() }
            runCatching { readPipe.close() }
            activeShizukuService = null
            activeShizukuReadPipe = null

            val sizeBytes = runCatching { writer.finish() }.getOrDefault(writer.outputFile.length())
            val audioDurationMs = if (totalSamplesWritten > 0L) {
                (totalSamplesWritten * 1000L) / actualSr
            } else {
                (System.currentTimeMillis() - startTimeMs)
            }.coerceAtLeast(500L)
            finalResult = CaptureResult(
                outputFile = writer.outputFile,
                formatUsed = actualFormatUsed,
                durationMillis = audioDurationMs,
                fileSizeBytes = sizeBytes,
                waveform = downsampleWaveform(rawPeaks, targetBars = 48),
                speakerGuardHandoffs = 0,
                audioSourceUsed = activeSourceId,
                maxRawPeak = maxRawPeakSeen
            )
            onAmplitude(0f)
        }
        return true
    }

    private fun createWriter(srHz: Int): Pair<PcmAudioWriter, AudioFormatOption> {
        outputDir.mkdirs()
        if (preferredFormat == AudioFormatOption.M4A_AAC) {
            val m4aFile = File(outputDir, "$baseFileName.m4a")
            val m4aWriter = runCatching {
                M4aAacAudioWriter(m4aFile, srHz, aacBitrateBps)
            }.getOrNull()
            if (m4aWriter != null) {
                return m4aWriter to AudioFormatOption.M4A_AAC
            }
            m4aFile.delete()
        }
        val wavFile = File(outputDir, "$baseFileName.wav")
        return WavAudioWriter(wavFile, srHz) to AudioFormatOption.WAV_PCM
    }

    @SuppressLint("MissingPermission")
    private fun openAudioRecord(minBufBytes: Int, startIndex: Int = 0): Pair<AudioRecord, Int>? {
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
        var audioRecord: AudioRecord? = null
        var totalSamplesWritten = 0L
        var maxRawPeakSeen = 0f

        if (speakerHoldOffActive.get()) {
            onDiagnostic("Call started on Loudspeaker — holding mic paused (anti-mute) until Earpiece active")
        } else {
            val opened = openAudioRecord(minBuf, currentSourceIdx)
            audioRecord = opened?.first
            liveAudioRecordRef = audioRecord
            if (opened != null) {
                currentSourceIdx = opened.second
                activeSourceId = sourcePriorityList[currentSourceIdx]
                onDiagnostic("AudioRecord started (source=${sourceLabel(activeSourceId)}, ${sampleRateHz}Hz, ${actualFormatUsed.extension.uppercase()}, pauseOnSpeaker=$pauseWhileOnSpeaker)")
            } else {
                onDiagnostic("Waiting for microphone access — retrying automatically…")
            }
        }

        var lastWaveSampleMs = System.currentTimeMillis()
        var currentWindowPeak = 0f
        var consecutiveErrors = 0
        var consecutiveZeroChunks = 0
        var hasEverCapturedRealAudio = false

        try {
            while (running.get()) {
                if (speakerHoldOffActive.get()) {
                    if (audioRecord != null) {
                        releaseAudioRecord(audioRecord)
                        audioRecord = null
                        liveAudioRecordRef = null
                    }
                    onAmplitude(0f)
                    while (running.get() && speakerHoldOffActive.get()) {
                        Thread.sleep(40L)
                    }
                    if (!running.get()) break

                    val settleSteps = (routeSettleDelayMs / 40).coerceAtLeast(10)
                    var reEnteredSpeaker = false
                    for (step in 0 until settleSteps) {
                        if (!running.get()) break
                        if (speakerHoldOffActive.get()) {
                            reEnteredSpeaker = true
                            break
                        }
                        onAmplitude(0.01f)
                        Thread.sleep(40L)
                    }
                    if (!running.get() || reEnteredSpeaker) continue

                    val resumedRoute = pendingRouteDesc.get().ifBlank { "Earpiece" }
                    val opened = openAudioRecord(minBuf, currentSourceIdx) ?: openAudioRecord(minBuf, 0)
                    audioRecord = opened?.first
                    liveAudioRecordRef = audioRecord
                    if (opened != null) {
                        currentSourceIdx = opened.second
                        activeSourceId = sourcePriorityList[currentSourceIdx]
                    }
                    onRouteHandoffState(false, resumedRoute, handoffCounter.get())
                    consecutiveErrors = 0
                    consecutiveZeroChunks = 0
                    continue
                }

                if (routeResetRequested.compareAndSet(true, false)) {
                    handoffInProgress.set(true)
                    try {
                        val routeName = pendingRouteDesc.get()
                        val count = handoffCounter.incrementAndGet()
                        onRouteHandoffState(true, routeName, count)

                        releaseAudioRecord(audioRecord)
                        audioRecord = null
                        liveAudioRecordRef = null

                        val settleSteps = (routeSettleDelayMs / 40).coerceAtLeast(8)
                        for (step in 0 until settleSteps) {
                            if (!running.get() || speakerHoldOffActive.get()) break
                            runCatching {
                                writer.writePcm(silenceBuffer, silenceBuffer.size)
                                totalSamplesWritten += silenceBuffer.size
                            }
                            onAmplitude(0.02f)
                            Thread.sleep(40L)
                        }

                        if (running.get() && !speakerHoldOffActive.get()) {
                            val opened = openAudioRecord(minBuf, currentSourceIdx) ?: openAudioRecord(minBuf, 0)
                            audioRecord = opened?.first
                            liveAudioRecordRef = audioRecord
                            if (opened != null) {
                                currentSourceIdx = opened.second
                                activeSourceId = sourcePriorityList[currentSourceIdx]
                            }
                            onRouteHandoffState(false, routeName, count)
                        }
                        consecutiveErrors = 0
                        consecutiveZeroChunks = 0
                    } finally {
                        handoffInProgress.set(false)
                    }
                    continue
                }

                if (paused.get()) {
                    onAmplitude(0f)
                    Thread.sleep(50L)
                    continue
                }

                val rec = audioRecord
                if (rec == null) {
                    Thread.sleep(200L)
                    if (!running.get() || speakerHoldOffActive.get()) continue
                    val opened = openAudioRecord(minBuf, currentSourceIdx) ?: openAudioRecord(minBuf, 0)
                    audioRecord = opened?.first
                    liveAudioRecordRef = audioRecord
                    if (opened != null) {
                        currentSourceIdx = opened.second
                        activeSourceId = sourcePriorityList[currentSourceIdx]
                    }
                    continue
                }

                val readCount = runCatching { rec.read(pcmBuffer, 0, pcmBuffer.size) }.getOrDefault(-1)
                if (speakerHoldOffActive.get() || routeResetRequested.get()) {
                    continue
                }
                if (readCount > 0) {
                    consecutiveErrors = 0
                    val peak = voiceFilter.processInPlace(pcmBuffer, readCount, gainBoost, filterEnabled = true)
                    if (peak > maxRawPeakSeen) maxRawPeakSeen = peak
                    runCatching {
                        writer.writePcm(pcmBuffer, readCount)
                        totalSamplesWritten += readCount
                    }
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
                            val opened = openAudioRecord(minBuf, nextIdx)
                            if (opened != null) {
                                audioRecord = opened.first
                                liveAudioRecordRef = audioRecord
                                currentSourceIdx = opened.second
                                activeSourceId = sourcePriorityList[currentSourceIdx]
                                onDiagnostic("Switched active source to ${sourceLabel(activeSourceId)}")
                            } else {
                                val fallback = openAudioRecord(minBuf, 0)
                                audioRecord = fallback?.first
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
            val audioDurationMs = if (totalSamplesWritten > 0L) {
                (totalSamplesWritten * 1000L) / sampleRateHz
            } else {
                (System.currentTimeMillis() - startTimeMs)
            }.coerceAtLeast(500L)
            finalResult = CaptureResult(
                outputFile = writer.outputFile,
                formatUsed = actualFormatUsed,
                durationMillis = audioDurationMs,
                fileSizeBytes = sizeBytes,
                waveform = downsampleWaveform(rawPeaks, targetBars = 48),
                speakerGuardHandoffs = handoffCounter.get(),
                audioSourceUsed = activeSourceId,
                maxRawPeak = maxRawPeakSeen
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
        MediaRecorder.AudioSource.UNPROCESSED -> "UNPROCESSED"
        MediaRecorder.AudioSource.CAMCORDER -> "CAMCORDER"
        MediaRecorder.AudioSource.MIC -> "MIC"
        MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION"
        MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "VOICE_COMMUNICATION"
        MediaRecorder.AudioSource.VOICE_CALL -> "VOICE_CALL"
        MediaRecorder.AudioSource.VOICE_DOWNLINK -> "VOICE_DOWNLINK"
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
