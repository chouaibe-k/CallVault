package com.chouaibe.callvault.audio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.tanh

interface PcmAudioWriter {
    val outputFile: File
    fun writePcm(samples: ShortArray, count: Int)
    fun finish(): Long
}

object AudioGainProcessor {
    /**
     * Applies smooth gain boost with soft-knee tanh limiting to avoid harsh clipping
     * while making quiet remote call audio clearer on playback.
     */
    fun applyGainInPlace(samples: ShortArray, count: Int, gain: Float): Float {
        var peak = 0f
        val effectiveGain = gain.coerceIn(1.0f, 3.0f)
        for (i in 0 until count) {
            val normalized = samples[i] / 32768f
            val boosted = if (effectiveGain > 1.01f) {
                val g = normalized * effectiveGain
                // Soft limiter above 0.85 so voices stay natural and punchy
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

class WavAudioWriter(
    override val outputFile: File,
    private val sampleRateHz: Int = 16000,
    private val channels: Int = 1
) : PcmAudioWriter {

    private val raf = RandomAccessFile(outputFile, "rw")
    private var totalAudioBytes: Long = 0L
    private var finished = false

    init {
        raf.setLength(0L)
        writeWavHeader(0L)
    }

    override fun writePcm(samples: ShortArray, count: Int) {
        if (finished || count <= 0) return
        val byteBuffer = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) {
            byteBuffer.putShort(samples[i])
        }
        raf.write(byteBuffer.array())
        totalAudioBytes += count * 2L
    }

    override fun finish(): Long {
        if (finished) return outputFile.length()
        finished = true
        runCatching {
            raf.seek(0L)
            writeWavHeader(totalAudioBytes)
            raf.close()
        }
        return outputFile.length()
    }

    private fun writeWavHeader(audioBytes: Long) {
        val byteRate = sampleRateHz * channels * 2
        val blockAlign = channels * 2
        val totalDataLen = audioBytes + 36L
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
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
        }
        raf.write(header.array())
    }
}

class M4aAacAudioWriter(
    override val outputFile: File,
    private val sampleRateHz: Int = 16000,
    private val bitrateBps: Int = 96000,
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
        // MPEG-4 AAC-LC encoders on Qualcomm/MediaTek fail when 16kHz mono exceeds ~64kbps
        val safeBitrate = minOf(bitrateBps, sampleRateHz * 3).coerceIn(32000, 128000)
        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC,
            sampleRateHz,
            channels
        ).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, safeBitrate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    }

    override fun writePcm(samples: ShortArray, count: Int) {
        if (finished || count <= 0) return
        val pcmBytes = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) {
            pcmBytes.putShort(samples[i])
        }
        val data = pcmBytes.array()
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
                outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) break
                    // Give encoder a few cycles to flush EOS
                    break
                }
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
