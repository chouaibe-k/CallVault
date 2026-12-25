package com.chouaibe.callvault

import com.chouaibe.callvault.audio.AudioGainProcessor
import com.chouaibe.callvault.audio.SafeAudioCaptureEngine
import com.chouaibe.callvault.audio.WavAudioWriter
import com.chouaibe.callvault.cloud.GoogleDriveSyncManager
import com.chouaibe.callvault.model.AudioFormatOption
import com.chouaibe.callvault.model.CallDirection
import com.chouaibe.callvault.model.CallRecording
import com.chouaibe.callvault.model.CallSource
import com.chouaibe.callvault.model.SyncStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class CallVaultUnitTest {

    @Test
    fun wavWriterWritesValidRiffHeaderAndPayload() {
        val tempFile = File.createTempFile("callvault_test_", ".wav")
        try {
            val writer = WavAudioWriter(tempFile, sampleRateHz = 16000, channels = 1)
            val pcm = ShortArray(1600) { idx -> ((idx % 100) * 100).toShort() }
            writer.writePcm(pcm, pcm.size)
            val finalSize = writer.finish()

            // 44 byte header + 1600 shorts * 2 bytes = 3244 bytes
            assertEquals(3244L, finalSize)
            val bytes = tempFile.readBytes()
            assertEquals("RIFF", String(bytes, 0, 4, Charsets.US_ASCII))
            assertEquals("WAVE", String(bytes, 8, 4, Charsets.US_ASCII))
            val dataSize = ByteBuffer.wrap(bytes, 40, 4).order(ByteOrder.LITTLE_ENDIAN).int
            assertEquals(3200, dataSize)
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun gainProcessorBoostsQuietAudioWithoutOverflow() {
        val samples = shortArrayOf(1000, -1000, 30000, -30000)
        val peak = AudioGainProcessor.applyGainInPlace(samples, samples.size, gain = 2.5f)
        assertTrue("Quiet sample should be boosted", samples[0] > 2000)
        assertTrue("Peak stays bounded within 1.0", peak <= 1.0f)
        assertTrue("Loud sample stays positive and soft-limited", samples[2] > 25000)
        assertTrue("Negative loud sample stays negative", samples[3] < -25000)
    }

    @Test
    fun waveformDownsampleProducesExactBarCount() {
        val peaks = List(300) { idx -> (idx % 10) / 10f }
        val bars = SafeAudioCaptureEngine.downsampleWaveform(peaks, targetBars = 48)
        assertEquals(48, bars.size)
        assertTrue(bars.all { it in 0.08f..1.0f })
    }

    @Test
    fun callRecordingJsonRoundTripPreservesCloudAndSpeakerGuardFields() {
        val rec = CallRecording(
            id = "rec-123",
            contactName = "Dr. Ahmed",
            phoneNumber = "+23057001234",
            source = CallSource.CELLULAR,
            direction = CallDirection.INCOMING,
            filePath = "/data/user/0/com.chouaibe.callvault/files/recordings/test.m4a",
            fileName = "Phone_Call_Dr_Ahmed.m4a",
            format = AudioFormatOption.M4A_AAC,
            startedAtMillis = 1765350000000L,
            durationMillis = 185000L,
            fileSizeBytes = 2210000L,
            starred = true,
            notes = "Follow-up Monday",
            waveform = listOf(0.2f, 0.8f, 0.5f),
            syncStatus = SyncStatus.SYNCED,
            driveFileId = "1abcDEF",
            driveWebUrl = "https://drive.google.com/file/d/1abcDEF/view",
            speakerGuardHandoffs = 3
        )
        val restored = CallRecording.fromJson(rec.toJson())
        assertEquals(rec.id, restored.id)
        assertEquals(rec.contactName, restored.contactName)
        assertEquals(rec.source, restored.source)
        assertEquals(rec.syncStatus, restored.syncStatus)
        assertEquals(rec.driveFileId, restored.driveFileId)
        assertEquals(rec.driveWebUrl, restored.driveWebUrl)
        assertEquals(3, restored.speakerGuardHandoffs)
        assertEquals(3, restored.waveform.size)
    }

    @Test
    fun voipPackageDetectionMatchesWhatsAppAndOtherApps() {
        assertEquals(CallSource.WHATSAPP, CallSource.fromPackage("com.whatsapp"))
        assertEquals(CallSource.WHATSAPP_BUSINESS, CallSource.fromPackage("com.whatsapp.w4b"))
        assertEquals(CallSource.TELEGRAM, CallSource.fromPackage("org.telegram.messenger"))
        assertEquals(CallSource.SIGNAL, CallSource.fromPackage("org.thoughtcrime.securesms"))
        assertEquals(CallSource.MESSENGER, CallSource.fromPackage("com.facebook.orca"))
        assertEquals(CallSource.ZOOM, CallSource.fromPackage("us.zoom.videomeetings"))
    }

    @Test
    fun appsScriptTemplateIncludesCustomFolderPath() {
        val script = GoogleDriveSyncManager.generateAppsScriptTemplate("Antigravity/CallVault")
        assertTrue(script.contains("Antigravity/CallVault"))
        assertTrue(script.contains("function doPost(e)"))
        assertTrue(script.contains("function doGet()"))
    }

    @Test
    fun voiceCleanupFilterStripsDcHumAndPreservesSpeech() {
        val filter = com.chouaibe.callvault.audio.VoiceCleanupFilter(sampleRateHz = 48000)
        // Pure DC offset (+8000) should decay rapidly toward 0
        val dc = ShortArray(4800) { 8000 }
        filter.processInPlace(dc, dc.size, gain = 1.0f, filterEnabled = true)
        assertTrue("DC hum should be stripped near zero", kotlin.math.abs(dc.last().toInt()) < 300)

        // 1 kHz voice tone should pass through cleanly
        val filter2 = com.chouaibe.callvault.audio.VoiceCleanupFilter(sampleRateHz = 48000)
        val speech = ShortArray(4800) { i ->
            (kotlin.math.sin(2.0 * Math.PI * 1000.0 * i / 48000.0) * 10000.0).toInt().toShort()
        }
        val peak = filter2.processInPlace(speech, speech.size, gain = 1.1f, filterEnabled = true)
        assertTrue("1 kHz speech tone should remain crisp", peak > 0.25f)
    }

    @Test
    fun calleeVoiceAutoLevelerBoostsQuietSpeechWithoutBoostingNoise() {
        val filter = com.chouaibe.callvault.audio.VoiceCleanupFilter(sampleRateHz = 48000)
        // Whisper-quiet UNPROCESSED callee voice (~0.002 amplitude = ~65 raw, -54 dBFS)
        // should be boosted >10x so the other party is clearly audible!
        val whisperCallee = ShortArray(24000) { i ->
            (kotlin.math.sin(2.0 * Math.PI * 900.0 * i / 48000.0) * 65.0).toInt().toShort()
        }
        val whisperPeak = filter.processInPlace(whisperCallee, whisperCallee.size, gain = 1.1f, filterEnabled = true)
        assertTrue("Whisper-quiet UNPROCESSED callee should be boosted > 10x (got $whisperPeak)", whisperPeak > 0.025f)

        // Moderate callee voice (~0.03 amplitude = ~980 raw) should be boosted strongly toward target
        val filter2 = com.chouaibe.callvault.audio.VoiceCleanupFilter(sampleRateHz = 48000)
        val quietCallee = ShortArray(24000) { i ->
            (kotlin.math.sin(2.0 * Math.PI * 900.0 * i / 48000.0) * 980.0).toInt().toShort()
        }
        val boostedPeak = filter2.processInPlace(quietCallee, quietCallee.size, gain = 1.1f, filterEnabled = true)
        assertTrue("Quiet callee speech should be boosted > 5x (got $boostedPeak)", boostedPeak > 0.25f)

        // Pure low-level line noise (~0.0002 = 6 raw) should NOT be amplified
        val filterNoise = com.chouaibe.callvault.audio.VoiceCleanupFilter(sampleRateHz = 48000)
        val noise = ShortArray(9600) { i -> if (i % 2 == 0) 32 else -32 }
        val noisePeak = filterNoise.processInPlace(noise, noise.size, gain = 1.1f, filterEnabled = true)
        assertTrue("Background noise below adaptive floor should stay quiet (got $noisePeak)", noisePeak < 0.002f)
    }

    @Test
    fun updaterSelectsHighestVersionAcrossMirrorsIgnoringStaleCdn() {
        val staleRaw = com.chouaibe.callvault.update.AppUpdateInfo(
            versionCode = 12,
            versionName = "2.3.0",
            apkUrl = "https://raw.githubusercontent.com/chouaibe-k/CallVault/main/releases/CallVault-v2.3.0.apk",
            releaseNotes = "old"
        )
        val freshApi = com.chouaibe.callvault.update.AppUpdateInfo(
            versionCode = 13,
            versionName = "2.3.1",
            apkUrl = "https://raw.githubusercontent.com/chouaibe-k/CallVault/main/releases/CallVault-v2.3.1.apk",
            releaseNotes = "instant check"
        )
        val picked = com.chouaibe.callvault.update.AppUpdateManager.selectNewestUpdate(
            listOf(staleRaw, null, freshApi)
        )
        assertEquals(13, picked?.versionCode)
        assertEquals("2.3.1", picked?.versionName)
    }
}
