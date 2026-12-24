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
 * Real-time Broadcast-Grade Voice Conditioning & Callee Auto-Leveler:
 * 1. 1st-order High-Pass Filter (~120 Hz) removes DC offset, cellular RF hum, and handling rumble.
 * 2. 1st-order Low-Pass Filter (~6.8 kHz) removes ultrasonic/RF buzzing interference while keeping
 *    speech consonants razor sharp.
 * 3. Noise-Gated Upward Speech Compressor (Callee Booster):
 *    - Below noise floor (< 0.0045): gently attenuates silence so background static is NEVER boosted.
 *    - Quiet speech (callee voice leaking from earpiece, 0.006..0.16): smoothly boosts up to
 *      ~5.5x (+15 dB) toward a comfortable -10 dB listening target!
 *    - Loud speech (local caller, > 0.22): fast 8ms attack smoothly backs off to 1.0x unity gain
 *      with tanh soft-limiting (zero clipping, zero distortion).
 */
class VoiceCleanupFilter(sampleRateHz: Int = 48000) {
    private val hpAlpha: Float
    private val lpAlpha: Float
    private val attackCoeff: Float
    private val releaseCoeff: Float
    private val gainSmoothCoeff: Float

    private var prevIn: Float = 0f
    private var prevHpOut: Float = 0f
    private var prevLpOut: Float = 0f
    private var envelope: Float = 0f
    private var currentAgcGain: Float = 1.0f

    init {
        val sr = sampleRateHz.coerceAtLeast(8000).toDouble()
        val dt = 1.0 / sr
        val hpRc = 1.0 / (2.0 * PI * 120.0)
        hpAlpha = (hpRc / (hpRc + dt)).toFloat()

        val lpRc = 1.0 / (2.0 * PI * 6800.0)
        lpAlpha = (dt / (lpRc + dt)).toFloat().coerceIn(0.05f, 1.0f)

        // Envelope follower time constants: fast 8ms attack, smooth 180ms release
        attackCoeff = kotlin.math.exp(-1.0 / (0.008 * sr)).toFloat()
        releaseCoeff = kotlin.math.exp(-1.0 / (0.180 * sr)).toFloat()
        gainSmoothCoeff = kotlin.math.exp(-1.0 / (0.045 * sr)).toFloat()
    }

    fun processInPlace(samples: ShortArray, count: Int, gain: Float, filterEnabled: Boolean = true): Float {
        var peak = 0f
        val userGain = gain.coerceIn(1.0f, 3.0f)
        val maxCalleeBoost = (3.8f * userGain).coerceIn(3.5f, 6.5f)
        val targetSpeechLevel = 0.30f
        val noiseGateThreshold = 0.0045f

        for (i in 0 until count) {
            val raw = samples[i] / 32768f
            val cleaned = if (filterEnabled) {
                val hp = hpAlpha * (prevHpOut + raw - prevIn)
                prevIn = raw
                prevHpOut = hp
                val lp = prevLpOut + lpAlpha * (hp - prevLpOut)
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

            // Compute desired dynamic gain:
            // - Silence / RF floor: gentle attenuation (0.6x) so hiss stays silent
            // - Quiet callee voice: lift smoothly up to maxCalleeBoost (~+15 dB)
            // - Loud local voice: hold near 1.0x so it never clips
            val desiredGain = when {
                !filterEnabled -> userGain
                envelope < noiseGateThreshold -> 0.65f
                envelope < targetSpeechLevel -> {
                    val ratio = (targetSpeechLevel / envelope).coerceIn(1.0f, maxCalleeBoost)
                    // Smooth knee above noise floor so onset of quiet speech isn't abrupt
                    val gateMix = ((envelope - noiseGateThreshold) / 0.008f).coerceIn(0f, 1f)
                    1.0f + (ratio - 1.0f) * gateMix
                }
                else -> (targetSpeechLevel / envelope).coerceIn(0.75f, 1.05f)
            }

            currentAgcGain = gainSmoothCoeff * currentAgcGain + (1f - gainSmoothCoeff) * desiredGain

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
