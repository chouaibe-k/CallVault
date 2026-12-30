package com.chouaibe.callvault.audio

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

data class WavTrimResult(
    val durationMillis: Long,
    val fileSizeBytes: Long,
    val waveform: List<Float>
)

/**
 * Lossless PCM WAV leading-silence/ringing trimmer.
 * Reads the RIFF/WAVE header, skips [trimMs] from the start of the PCM payload aligned to frame
 * boundaries, writes a fresh WAV header + remaining samples atomically, and recomputes the waveform.
 */
object WavTrimmer {

    private const val HEADER_BYTES = 44
    private const val MIN_REMAINING_MS = 1_200L

    fun trimLeadingMillis(wavFile: File, trimMs: Long): WavTrimResult? {
        if (!wavFile.exists() || trimMs < 1_000L) return null
        val totalBytes = wavFile.length()
        if (totalBytes <= HEADER_BYTES + 1024L) return null

        val header = ByteArray(HEADER_BYTES)
        FileInputStream(wavFile).use { fis ->
            if (fis.read(header) != HEADER_BYTES) return null
        }

        // Verify RIFF / WAVE / PCM (audioFormat == 1)
        if (header[0] != 'R'.code.toByte() || header[1] != 'I'.code.toByte() ||
            header[2] != 'F'.code.toByte() || header[3] != 'F'.code.toByte() ||
            header[8] != 'W'.code.toByte() || header[9] != 'A'.code.toByte() ||
            header[10] != 'V'.code.toByte() || header[11] != 'E'.code.toByte()
        ) {
            return null
        }

        val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val audioFormat = bb.getShort(20).toInt() and 0xFFFF
        val numChannels = bb.getShort(22).toInt() and 0xFFFF
        val sampleRate = bb.getInt(24)
        val bitsPerSample = bb.getShort(34).toInt() and 0xFFFF
        if (audioFormat != 1 || numChannels <= 0 || sampleRate <= 0 || bitsPerSample != 16) {
            return null
        }

        val bytesPerFrame = numChannels * (bitsPerSample / 8)
        val bytesPerSec = sampleRate.toLong() * bytesPerFrame.toLong()
        if (bytesPerSec <= 0L) return null

        val payloadBytes = (totalBytes - HEADER_BYTES).coerceAtLeast(0L)
        val totalDurationMs = (payloadBytes * 1000L) / bytesPerSec
        if (totalDurationMs <= MIN_REMAINING_MS) return null

        val safeTrimMs = trimMs.coerceAtMost(totalDurationMs - MIN_REMAINING_MS)
        if (safeTrimMs < 1_000L) return null

        val rawSkipBytes = (safeTrimMs * bytesPerSec) / 1000L
        val alignedSkipBytes = (rawSkipBytes / bytesPerFrame) * bytesPerFrame
        val newPayloadBytes = (payloadBytes - alignedSkipBytes).coerceAtLeast(0L)
        if (newPayloadBytes < bytesPerFrame * 100L) return null

        val tempFile = File(wavFile.parentFile, "${wavFile.name}.trim.tmp")
        val barCount = 48
        val bucketBytes = (newPayloadBytes / barCount).coerceAtLeast(bytesPerFrame.toLong())
        val bucketPeaks = FloatArray(barCount)

        return runCatching {
            FileInputStream(wavFile).use { input ->
                var toSkip = HEADER_BYTES.toLong() + alignedSkipBytes
                while (toSkip > 0L) {
                    val skipped = input.skip(toSkip)
                    if (skipped <= 0L) break
                    toSkip -= skipped
                }
                if (toSkip > 0L) {
                    tempFile.delete()
                    return null
                }

                FileOutputStream(tempFile).use { out ->
                    // Write updated 44-byte WAV header
                    val newHeader = header.copyOf()
                    val hb = ByteBuffer.wrap(newHeader).order(ByteOrder.LITTLE_ENDIAN)
                    hb.putInt(4, (36L + newPayloadBytes).toInt())
                    hb.putInt(40, newPayloadBytes.toInt())
                    out.write(newHeader)

                    val buf = ByteArray(32 * 1024)
                    var written = 0L
                    while (written < newPayloadBytes) {
                        val maxRead = minOf(buf.size.toLong(), newPayloadBytes - written).toInt()
                        val read = input.read(buf, 0, maxRead)
                        if (read <= 0) break
                        out.write(buf, 0, read)

                        // Compute lightweight peak amplitude per waveform bar
                        var offset = 0
                        while (offset + 1 < read) {
                            val lo = buf[offset].toInt() and 0xFF
                            val hi = buf[offset + 1].toInt()
                            val sample = (hi shl 8) or lo
                            val norm = (abs(sample) / 32768f).coerceIn(0f, 1f)
                            val bucket = (((written + offset) / bucketBytes).toInt()).coerceIn(0, barCount - 1)
                            if (norm > bucketPeaks[bucket]) bucketPeaks[bucket] = norm
                            offset += bytesPerFrame
                        }
                        written += read
                    }
                    out.flush()
                }
            }

            if (!tempFile.renameTo(wavFile)) {
                tempFile.copyTo(wavFile, overwrite = true)
                tempFile.delete()
            }

            val finalDurationMs = (newPayloadBytes * 1000L) / bytesPerSec
            val waveform = bucketPeaks.map { it.coerceIn(0.06f, 1f) }
            WavTrimResult(
                durationMillis = finalDurationMs,
                fileSizeBytes = wavFile.length(),
                waveform = waveform
            )
        }.onFailure {
            runCatching { tempFile.delete() }
        }.getOrNull()
    }
}
