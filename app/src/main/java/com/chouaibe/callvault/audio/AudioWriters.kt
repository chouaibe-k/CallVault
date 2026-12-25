package com.chouaibe.callvault.audio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.tanh

interface PcmAudioWriter {
    val outputFile: File
    fun writePcm(samples: ShortArray, count: Int)
    fun finish(): Long
}

/**
 * Real-time Broadcast-Grade Voice Conditioning & Adaptive Callee Auto-Leveler:
 * Engineered specifically for UNPROCESSED raw mic audio (which bypasses Qualcomm DSP preamp gain
 * so Speaker ON -> OFF never mutes, while callee earpiece leakage sits around -50 to -60 dBFS):
 * 1. Cascaded 2nd-order High-Pass Filter (~200 Hz) strips DC offset, RF hum, and handling rumble.
 * 2. 1st-order Low-Pass Filter (~4.8 kHz) keeps telephone speech crisp while removing high hiss.
 * 3. Adaptive Noise-Floor Tracker automatically learns the true silence floor (0.00008..0.003)
 *    instead of hard-gating quiet callee speech out!
 * 4. Asymmetric Upward Speech Compressor:
 *    - Quiet callee speech above noise floor: smoothly lifts up to ~20x–28x (+26 to +29 dB) in 35 ms.
 *    - Loud local caller voice: fast 8 ms ducking down to ~1.0x with tanh soft-limiting (zero pop/clip).
 *    - Pure silence / background floor: holds at 0.7x so static hiss is never boosted.
 */
class VoiceCleanupFilter(sampleRateHz: Int = 48000) {
    private val hpAlpha: Float
    private val lpAlpha: Float
    private val attackCoeff: Float
    private val releaseCoeff: Float
    private val gainAttackCoeff: Float
    private val gainReleaseCoeff: Float
    private val noiseDownCoeff: Float
    private val noiseUpCoeff: Float

    private var prevIn1: Float = 0f
    private var prevHp1: Float = 0f
    private var prevIn2: Float = 0f
    private var prevHp2: Float = 0f
    private var prevLpOut: Float = 0f

    private var envelope: Float = 0f
    private var noiseFloor: Float = 0.00025f
    private var currentAgcGain: Float = 1.0f

    init {
        val sr = sampleRateHz.coerceAtLeast(8000).toDouble()
        val dt = 1.0 / sr
        val hpRc = 1.0 / (2.0 * PI * 200.0)
        hpAlpha = (hpRc / (hpRc + dt)).toFloat()

        val lpRc = 1.0 / (2.0 * PI * 4800.0)
        lpAlpha = (dt / (lpRc + dt)).toFloat().coerceIn(0.05f, 1.0f)

        // Speech envelope follower: fast 6ms attack, smooth 150ms release
        attackCoeff = kotlin.math.exp(-1.0 / (0.006 * sr)).toFloat()
        releaseCoeff = kotlin.math.exp(-1.0 / (0.150 * sr)).toFloat()

        // Asymmetric AGC gain smoothing: 8ms fast ducking for loud local voice, 35ms lift for callee
        gainAttackCoeff = kotlin.math.exp(-1.0 / (0.008 * sr)).toFloat()
        gainReleaseCoeff = kotlin.math.exp(-1.0 / (0.035 * sr)).toFloat()

        // Adaptive noise floor: drops quickly to quiet periods (120ms), rises very slowly (4s)
        noiseDownCoeff = kotlin.math.exp(-1.0 / (0.120 * sr)).toFloat()
        noiseUpCoeff = kotlin.math.exp(-1.0 / (4.000 * sr)).toFloat()
    }

    fun processInPlace(samples: ShortArray, count: Int, gain: Float, filterEnabled: Boolean = true): Float {
        var peak = 0f
        val userGain = gain.coerceIn(1.0f, 3.0f)
        val maxCalleeBoost = (18.0f * userGain).coerceIn(18.0f, 28.0f)
        val targetSpeechLevel = 0.38f

        for (i in 0 until count) {
            val raw = samples[i] / 32768f
            val cleaned = if (filterEnabled) {
                val hp1 = hpAlpha * (prevHp1 + raw - prevIn1)
                prevIn1 = raw
                prevHp1 = hp1
                val hp2 = hpAlpha * (prevHp2 + hp1 - prevIn2)
                prevIn2 = hp1
                prevHp2 = hp2
                val lp = prevLpOut + lpAlpha * (hp2 - prevLpOut)
                prevLpOut = lp
                lp
            } else {
                raw
            }

            // Track instantaneous speech envelope
            val absSig = abs(cleaned)
            envelope = if (absSig > envelope) {
                attackCoeff * envelope + (1f - attackCoeff) * absSig
            } else {
                releaseCoeff * envelope + (1f - releaseCoeff) * absSig
            }

            // Adaptive noise-floor tracker (tracks true silence floor on UNPROCESSED raw mic)
            noiseFloor = if (envelope < noiseFloor) {
                noiseDownCoeff * noiseFloor + (1f - noiseDownCoeff) * envelope
            } else {
                noiseUpCoeff * noiseFloor + (1f - noiseUpCoeff) * envelope
            }.coerceIn(0.00008f, 0.0030f)

            val snr = envelope / (noiseFloor + 0.00005f)

            // Dynamic gain:
            // - True silence / line floor (snr <= 1.4): gentle 0.7x so hiss is never amplified
            // - Quiet callee voice leaking from earpiece: smoothly boost up to +26..+29 dB
            // - Loud local voice: duck smoothly down toward targetSpeechLevel (zero clipping)
            val desiredGain = when {
                !filterEnabled -> userGain
                snr <= 1.4f -> 0.70f
                envelope < targetSpeechLevel -> {
                    val ratio = (targetSpeechLevel / envelope).coerceIn(1.0f, maxCalleeBoost)
                    val gateMix = ((snr - 1.4f) / 1.8f).coerceIn(0f, 1f)
                    1.0f + (ratio - 1.0f) * gateMix
                }
                else -> (targetSpeechLevel / envelope).coerceIn(0.65f, 1.05f)
            }

            val gCoeff = if (desiredGain < currentAgcGain) gainAttackCoeff else gainReleaseCoeff
            currentAgcGain = gCoeff * currentAgcGain + (1f - gCoeff) * desiredGain

            val leveled = cleaned * currentAgcGain
            val limited = if (abs(leveled) > 0.85f) tanh(leveled.toDouble()).toFloat() else leveled
            val clamped = limited.coerceIn(-1f, 1f)
            val absOut = abs(clamped)
            if (absOut > peak) peak = absOut
            samples[i] = (clamped * 32767f).toInt().toShort()
        }
        return peak
    }
}

object AudioGainProcessor {
    /**
     * Stateless helper retained for unit tests & simple gain processing.
     */
    fun applyGainInPlace(samples: ShortArray, count: Int, gain: Float): Float {
        var peak = 0f
        val effectiveGain = gain.coerceIn(1.0f, 3.0f)
        for (i in 0 until count) {
            val normalized = samples[i] / 32768f
            val boosted = if (effectiveGain > 1.01f) {
                val g = normalized * effectiveGain
                if (abs(g) > 0.85f) tanh(g.toDouble()).toFloat() else g
            } else {
                normalized
            }
            val clamped = boosted.coerceIn(-1f, 1f)
            val absVal = abs(clamped)
            if (absVal > peak) peak = absVal
            samples[i] = (clamped * 32767f).toInt().toShort()
        }
        return peak
    }
}

/**
 * Zero-allocation, 64 KB buffered WAV PCM writer.
 * Eliminates flash-storage I/O stalls on the real-time AudioRecord thread so zero frames
 * are dropped (preventing crackling & interference noise).
 */
class WavAudioWriter(
    override val outputFile: File,
    private val sampleRateHz: Int = 48000,
    private val channels: Int = 1
) : PcmAudioWriter {

    private val outStream = BufferedOutputStream(FileOutputStream(outputFile, false), 64 * 1024)
    private var reusableBytes = ByteArray(16384)
    private var totalAudioBytes: Long = 0L
    private var finished = false

    init {
        outStream.write(buildWavHeader(0L))
    }

    override fun writePcm(samples: ShortArray, count: Int) {
        if (finished || count <= 0) return
        val needed = count * 2
        if (reusableBytes.size < needed) {
            reusableBytes = ByteArray(needed)
        }
        var bIdx = 0
        for (i in 0 until count) {
            val v = samples[i].toInt()
            reusableBytes[bIdx++] = (v and 0xFF).toByte()
            reusableBytes[bIdx++] = ((v ushr 8) and 0xFF).toByte()
        }
        outStream.write(reusableBytes, 0, needed)
        totalAudioBytes += needed.toLong()
    }

    override fun finish(): Long {
        if (finished) return outputFile.length()
        finished = true
        runCatching {
            outStream.flush()
            outStream.close()
        }
        // Patch final RIFF & data chunk sizes cleanly in header
        runCatching {
            RandomAccessFile(outputFile, "rw").use { raf ->
                raf.seek(0L)
                raf.write(buildWavHeader(totalAudioBytes))
            }
        }
        return outputFile.length()
    }

    private fun buildWavHeader(audioBytes: Long): ByteArray {
        val byteRate = sampleRateHz * channels * 2
        val blockAlign = channels * 2
        val totalDataLen = audioBytes + 36L
        return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(totalDataLen.toInt())
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM subchunk size
            putShort(1) // PCM audio format
            putShort(channels.toShort())
            putInt(sampleRateHz)
            putInt(byteRate)
            putShort(blockAlign.toShort())
            putShort(16) // Bits per sample
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(audioBytes.toInt())
        }.array()
    }
}

class M4aAacAudioWriter(
    override val outputFile: File,
    private val sampleRateHz: Int = 48000,
    private val bitrateBps: Int = 64000,
    private val channels: Int = 1
) : PcmAudioWriter {

    private val codec: MediaCodec
    private val muxer: MediaMuxer
    private var trackIndex: Int = -1
    private var muxerStarted: Boolean = false
    private var totalSamplesWritten: Long = 0L
    private var finished: Boolean = false
    private val bufferInfo = MediaCodec.BufferInfo()

    init {
        val safeBitrate = minOf(bitrateBps, sampleRateHz * 3).coerceIn(32000, 128000)
        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            sampleRateHz,
            channels
        ).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, safeBitrate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 32768)
        }
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    }

    override fun writePcm(samples: ShortArray, count: Int) {
        if (finished || count <= 0) return
        val data = ByteArray(count * 2)
        var bIdx = 0
        for (i in 0 until count) {
            val v = samples[i].toInt()
            data[bIdx++] = (v and 0xFF).toByte()
            data[bIdx++] = ((v ushr 8) and 0xFF).toByte()
        }
        var offset = 0
        while (offset < data.size) {
            val inputIndex = codec.dequeueInputBuffer(10_000L)
            if (inputIndex >= 0) {
                val inputBuffer = codec.getInputBuffer(inputIndex) ?: continue
                inputBuffer.clear()
                val chunkLen = minOf(inputBuffer.remaining(), data.size - offset)
                inputBuffer.put(data, offset, chunkLen)
                val ptsUs = (totalSamplesWritten * 1_000_000L) / sampleRateHz
                codec.queueInputBuffer(inputIndex, 0, chunkLen, ptsUs, 0)
                totalSamplesWritten += (chunkLen / 2)
                offset += chunkLen
            }
            drainEncoder(endOfStream = false)
        }
    }

    override fun finish(): Long {
        if (finished) return outputFile.length()
        finished = true
        runCatching {
            val inputIndex = codec.dequeueInputBuffer(50_000L)
            if (inputIndex >= 0) {
                val ptsUs = (totalSamplesWritten * 1_000_000L) / sampleRateHz
                codec.queueInputBuffer(
                    inputIndex,
                    0,
                    0,
                    ptsUs,
                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                )
            }
            drainEncoder(endOfStream = true)
        }
        runCatching {
            codec.stop()
            codec.release()
        }
        runCatching {
            if (muxerStarted) {
                muxer.stop()
            }
            muxer.release()
        }
        return outputFile.length()
    }

    private fun drainEncoder(endOfStream: Boolean) {
        val timeoutUs = if (endOfStream) 10_000L else 0L
        while (true) {
            val outputIndex = codec.dequeueOutputBuffer(bufferInfo, timeoutUs)
            when {
                outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!muxerStarted) {
                        trackIndex = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                }
                outputIndex >= 0 -> {
                    val encodedData = codec.getOutputBuffer(outputIndex)
                    if (encodedData != null && bufferInfo.size > 0 &&
                        (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 &&
                        muxerStarted
                    ) {
                        encodedData.position(bufferInfo.offset)
                        encodedData.limit(bufferInfo.offset + bufferInfo.size)
                        muxer.writeSampleData(trackIndex, encodedData, bufferInfo)
                    }
                    codec.releaseOutputBuffer(outputIndex, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break
                    }
                }
            }
        }
    }
}
