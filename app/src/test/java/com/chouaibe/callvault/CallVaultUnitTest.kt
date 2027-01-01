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

    @Test
    fun dualSideLevelerPreservesCalleeBoostAfterLoudLocalSpeech() {
        val filter = com.chouaibe.callvault.audio.VoiceCleanupFilter(sampleRateHz = 48000)

        // 1. 0.5s of LOUD local caller speech (0.50 amplitude = 16384 raw)
        val loudLocal = ShortArray(24000) { i ->
            (kotlin.math.sin(2.0 * Math.PI * 1000.0 * i / 48000.0) * 16384.0).toInt().toShort()
        }
        filter.processInPlace(loudLocal, loudLocal.size, gain = 1.1f, filterEnabled = true)
        // Steady-state tail of loud local speech should be leveled down toward ~0.48
        val localTailPeak = loudLocal.takeLast(4800).maxOf { kotlin.math.abs(it.toInt()) } / 32768f
        assertTrue("Loud local speech should be compressed near ~0.48 (got $localTailPeak)", localTailPeak < 0.75f)

        // 2. 0.25s silence gap between speakers
        val gap = ShortArray(12000)
        filter.processInPlace(gap, gap.size, gain = 1.1f, filterEnabled = true)

        // 3. 0.5s of VERY QUIET remote callee speech (0.003 amplitude = 98 raw, -50 dBFS)
        // Previously, loud local speech poisoned noiseFloor and gated this DOWN to 0.65x!
        val quietCallee = ShortArray(24000) { i ->
            (kotlin.math.sin(2.0 * Math.PI * 1000.0 * i / 48000.0) * 98.0).toInt().toShort()
        }
        filter.processInPlace(quietCallee, quietCallee.size, gain = 1.1f, filterEnabled = true)
        val calleeTailPeak = quietCallee.takeLast(4800).maxOf { kotlin.math.abs(it.toInt()) } / 32768f
        assertTrue(
            "Quiet callee after loud local speech must still be boosted >15x (got $calleeTailPeak)",
            calleeTailPeak > 0.055f
        )
    }

    @Test
    fun voipCallerNameCleanerAndFilterWorkAcrossApps() {
        assertEquals(
            "Dr. Ahmed",
            com.chouaibe.callvault.service.CallVaultAccessibilityService.cleanCallerName("WhatsApp voice call with Dr. Ahmed")
        )
        assertEquals(
            "Sarah",
            com.chouaibe.callvault.service.CallVaultAccessibilityService.cleanCallerName("Incoming call from Sarah • Ringing")
        )
        assertEquals(
            "Imtehaz Badurally - Bar",
            com.chouaibe.callvault.service.CallVaultAccessibilityService.cleanCallerName("Return to call with Imtehaz Badurally - Bar")
        )

        val validNames = listOf("Imtehaz Badurally - Bar", "Adil - Tipa", "Zayaan", "+230 5700 1234", "Mom")
        for (name in validNames) {
            assertTrue(
                "Expected valid VoIP caller name: $name",
                com.chouaibe.callvault.service.CallVaultAccessibilityService.isLikelyCallerName(name)
            )
        }

        val uiChrome = listOf(
            "WhatsApp", "Ask Meta AI or Search", "End-to-end encrypted",
            "Tap to return to call", "Chats", "00:42", "12:30 PM",
            "Calling…", "Ongoing voice call", "Speakerphone", "Communities", "Last seen today"
        )
        for (label in uiChrome) {
            assertTrue(
                "Expected UI chrome label to be rejected: $label",
                !com.chouaibe.callvault.service.CallVaultAccessibilityService.isLikelyCallerName(label)
            )
        }
    }

    @Test
    fun dateCategoryFormatsTodayYesterdayAndOlderDates() {
        val now = java.util.Calendar.getInstance().apply {
            set(2026, java.util.Calendar.DECEMBER, 26, 14, 30, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis
        val todayMorning = java.util.Calendar.getInstance().apply {
            set(2026, java.util.Calendar.DECEMBER, 26, 9, 15, 0)
        }.timeInMillis
        val yesterday = java.util.Calendar.getInstance().apply {
            set(2026, java.util.Calendar.DECEMBER, 25, 18, 0, 0)
        }.timeInMillis
        val olderSameYear = java.util.Calendar.getInstance().apply {
            set(2026, java.util.Calendar.DECEMBER, 20, 10, 0, 0)
        }.timeInMillis
        val previousYear = java.util.Calendar.getInstance().apply {
            set(2025, java.util.Calendar.NOVEMBER, 5, 10, 0, 0)
        }.timeInMillis

        assertEquals("2026-12-26", com.chouaibe.callvault.ui.FormatUtils.dateGroupKey(todayMorning))
        assertTrue(com.chouaibe.callvault.ui.FormatUtils.formatDateCategory(todayMorning, now).startsWith("Today"))
        assertTrue(com.chouaibe.callvault.ui.FormatUtils.formatDateCategory(yesterday, now).startsWith("Yesterday"))
        val olderLabel = com.chouaibe.callvault.ui.FormatUtils.formatDateCategory(olderSameYear, now)
        assertTrue(!olderLabel.startsWith("Today") && !olderLabel.startsWith("Yesterday"))
        assertTrue(com.chouaibe.callvault.ui.FormatUtils.formatDateCategory(previousYear, now).contains("2025"))
    }

    @Test
    fun recordingSearchMatchesMultiWordNamesNumbersAppsAndDates() {
        val sample = CallRecording(
            id = "s-1",
            contactName = "Imtehaz Badurally - Bar",
            phoneNumber = "+230 5700 1234",
            source = CallSource.WHATSAPP,
            direction = CallDirection.INCOMING,
            filePath = "/tmp/a.wav",
            fileName = "a.wav",
            format = AudioFormatOption.WAV_PCM,
            startedAtMillis = java.util.Calendar.getInstance().apply {
                set(2026, java.util.Calendar.DECEMBER, 26, 12, 45, 0)
            }.timeInMillis,
            durationMillis = 34000L,
            fileSizeBytes = 3195000L,
            notes = "Contract discussion"
        )

        assertTrue(com.chouaibe.callvault.ui.screens.matchesRecordingSearch(sample, "imtehaz"))
        assertTrue(com.chouaibe.callvault.ui.screens.matchesRecordingSearch(sample, "imtehaz bar"))
        assertTrue(com.chouaibe.callvault.ui.screens.matchesRecordingSearch(sample, "57001234"))
        assertTrue(com.chouaibe.callvault.ui.screens.matchesRecordingSearch(sample, "whatsapp"))
        assertTrue(com.chouaibe.callvault.ui.screens.matchesRecordingSearch(sample, "26 dec"))
        assertTrue(com.chouaibe.callvault.ui.screens.matchesRecordingSearch(sample, "contract"))
        assertTrue(!com.chouaibe.callvault.ui.screens.matchesRecordingSearch(sample, "zayaan"))
    }

    @Test
    fun telecomVoipOffhookClassifierSeparatesWhatsAppFromCellular() {
        // WhatsApp Telecom SELF_MANAGED call: blank number + MODE_IN_COMMUNICATION -> VoIP!
        assertTrue(
            com.chouaibe.callvault.service.CallRecorderCoordinator.isVoipDisguisedAsCellularOffhook(
                phoneNumber = "",
                audioMode = android.media.AudioManager.MODE_IN_COMMUNICATION,
                isVoipAudioMode = true,
                hasVoipPlayback = false,
                hasLiveVoipWindow = true,
                hasConfirmedRecentVoip = true
            )
        )
        // WhatsApp outgoing call where OFFHOOK fires before audio mode switches, but WhatsApp is on screen -> VoIP!
        assertTrue(
            com.chouaibe.callvault.service.CallRecorderCoordinator.isVoipDisguisedAsCellularOffhook(
                phoneNumber = "",
                audioMode = android.media.AudioManager.MODE_NORMAL,
                isVoipAudioMode = false,
                hasVoipPlayback = false,
                hasLiveVoipWindow = true,
                hasConfirmedRecentVoip = false
            )
        )
        // Real cellular call with MODE_IN_CALL -> stays Cellular even if WhatsApp was open!
        assertTrue(
            !com.chouaibe.callvault.service.CallRecorderCoordinator.isVoipDisguisedAsCellularOffhook(
                phoneNumber = "",
                audioMode = android.media.AudioManager.MODE_IN_CALL,
                isVoipAudioMode = false,
                hasVoipPlayback = false,
                hasLiveVoipWindow = true,
                hasConfirmedRecentVoip = true
            )
        )
        // Real cellular call with phone number -> always Cellular!
        assertTrue(
            !com.chouaibe.callvault.service.CallRecorderCoordinator.isVoipDisguisedAsCellularOffhook(
                phoneNumber = "+23057521321",
                audioMode = android.media.AudioManager.MODE_NORMAL,
                isVoipAudioMode = false,
                hasVoipPlayback = false,
                hasLiveVoipWindow = true,
                hasConfirmedRecentVoip = true
            )
        )
    }

    @Test
    fun cellularVoiceRecognitionLocksSourceWithoutSwitchingToSilencedSources() {
        val cellularList = SafeAudioCaptureEngine.buildSourcePriorityList(
            isCellularCall = true,
            preferredSource = com.chouaibe.callvault.model.AudioSourceOption.VOICE_RECOGNITION
        )
        assertEquals(listOf(android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION), cellularList)
    }

    @Test
    fun fourSignalVoipDetectorCatchesWhatsAppWithoutBreakingCellularOrPlayer() {
        // 1. WhatsApp opening VOICE_COMMUNICATION mic triggers even if AudioMode is MODE_NORMAL
        assertTrue(
            com.chouaibe.callvault.service.CallRecorderCoordinator.shouldDetectVoipCall(
                audioMode = android.media.AudioManager.MODE_NORMAL,
                isCellularAudioMode = false,
                withinCellularCooldown = false,
                isOwnEarpiecePlaying = false,
                hasVoipPlayback = false,
                hasVoipRecording = true,
                hasAccessibilityConnectedCall = false
            )
        )
        // 2. Live connected WhatsApp call screen with timer triggers even if OS hides audio mode/streams
        assertTrue(
            com.chouaibe.callvault.service.CallRecorderCoordinator.shouldDetectVoipCall(
                audioMode = android.media.AudioManager.MODE_NORMAL,
                isCellularAudioMode = false,
                withinCellularCooldown = false,
                isOwnEarpiecePlaying = false,
                hasVoipPlayback = false,
                hasVoipRecording = false,
                hasAccessibilityConnectedCall = true
            )
        )
        // 3. CallVault's own earpiece playback does NOT false-trigger VoIP recording
        assertTrue(
            !com.chouaibe.callvault.service.CallRecorderCoordinator.shouldDetectVoipCall(
                audioMode = android.media.AudioManager.MODE_IN_COMMUNICATION,
                isCellularAudioMode = false,
                withinCellularCooldown = false,
                isOwnEarpiecePlaying = true,
                hasVoipPlayback = true,
                hasVoipRecording = false,
                hasAccessibilityConnectedCall = false
            )
        )
        // 4. Active cellular MODE_IN_CALL always stays cellular, never hijacked as VoIP
        assertTrue(
            !com.chouaibe.callvault.service.CallRecorderCoordinator.shouldDetectVoipCall(
                audioMode = android.media.AudioManager.MODE_IN_CALL,
                isCellularAudioMode = true,
                withinCellularCooldown = false,
                isOwnEarpiecePlaying = false,
                hasVoipPlayback = false,
                hasVoipRecording = false,
                hasAccessibilityConnectedCall = true
            )
        )
    }

    @Test
    fun universalCloudBackupHelpersWorkAcrossSyncFolderWebDavAndTelegram() {
        // 1. WebDAV target URL encoding with subfolders and spaces
        assertEquals(
            "https://webdav.pcloud.com/CallVault%20Recordings/Normal_Call_Mum.wav",
            GoogleDriveSyncManager.buildWebDavTargetUrl(
                baseUrl = "https://webdav.pcloud.com/",
                folderName = "CallVault Recordings",
                fileName = "Normal_Call_Mum.wav"
            )
        )

        // 2. SAF Sync Folder readable display name
        assertEquals(
            "Documents/OneDrive/CallVault",
            GoogleDriveSyncManager.formatSyncFolderDisplayName("primary:Documents/OneDrive/CallVault")
        )
        assertEquals(
            "Phone Storage (Root)",
            GoogleDriveSyncManager.formatSyncFolderDisplayName("primary:")
        )

        // 3. Telegram getUpdates chat ID auto-detection
        val updatesJson = """
            {
              "ok": true,
              "result": [
                {
                  "update_id": 1001,
                  "message": {
                    "message_id": 5,
                    "chat": { "id": 987654321, "first_name": "Chouaibe", "last_name": "Kaudeer" },
                    "text": "hi"
                  }
                }
              ]
            }
        """.trimIndent()
        val parsed = GoogleDriveSyncManager.parseTelegramChatFromUpdatesJson(updatesJson)
        assertEquals("987654321" to "Chouaibe Kaudeer", parsed)

        // 4. AppSettings.isDriveConnected works across all 3 new universal cloud modes
        assertTrue(
            com.chouaibe.callvault.model.AppSettings(
                driveMode = com.chouaibe.callvault.model.DriveConnectionMode.SYNC_FOLDER,
                syncFolderUri = "content://com.android.externalstorage.documents/tree/primary%3ACallVault"
            ).isDriveConnected
        )
        assertTrue(
            com.chouaibe.callvault.model.AppSettings(
                driveMode = com.chouaibe.callvault.model.DriveConnectionMode.WEBDAV_CLOUD,
                webDavUrl = "https://webdav.pcloud.com"
            ).isDriveConnected
        )
        assertTrue(
            com.chouaibe.callvault.model.AppSettings(
                driveMode = com.chouaibe.callvault.model.DriveConnectionMode.TELEGRAM_CLOUD,
                telegramBotToken = "123:ABC",
                telegramChatId = "987654321"
            ).isDriveConnected
        )
    }

    @Test
    fun canonicalRecordingFileNameIsDateSortedAndIncludesNameAndNumber() {
        val tz = java.util.TimeZone.getTimeZone("UTC")
        val cal1 = java.util.Calendar.getInstance(tz).apply {
            set(2026, java.util.Calendar.DECEMBER, 28, 13, 22, 35)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        val cal2 = java.util.Calendar.getInstance(tz).apply {
            set(2026, java.util.Calendar.DECEMBER, 29, 9, 54, 28)
            set(java.util.Calendar.MILLISECOND, 0)
        }

        // 1. Saved contact + phone number
        val savedRec = CallRecording(
            id = "1",
            contactName = "Mum",
            phoneNumber = "+230 5123 4567",
            source = CallSource.CELLULAR,
            direction = CallDirection.INCOMING,
            filePath = "/tmp/old.wav",
            fileName = "Normal_Call_Mum_2026-12-28_13-22-35.wav",
            format = AudioFormatOption.WAV_PCM,
            startedAtMillis = cal1.timeInMillis,
            durationMillis = 15_000L,
            fileSizeBytes = 1024L
        )
        assertEquals(
            "2026-12-28_13-22-35 - Mum - +23051234567 (Normal Call).wav",
            savedRec.buildCanonicalFileName(tz)
        )

        // 2. Unsaved phone number (contactName equals phoneNumber -> no duplicate number!)
        val unsavedRec = savedRec.copy(
            contactName = "+23054743125",
            phoneNumber = "+23054743125",
            startedAtMillis = cal2.timeInMillis
        )
        assertEquals(
            "2026-12-29_09-54-28 - +23054743125 (Normal Call).wav",
            unsavedRec.buildCanonicalFileName(tz)
        )

        // 3. WhatsApp call with contact name + phone number & illegal chars sanitized
        val waRec = savedRec.copy(
            contactName = "Noor/Aldin: Aircon?",
            phoneNumber = "+23059998888",
            source = CallSource.WHATSAPP
        )
        assertEquals(
            "2026-12-28_13-22-35 - Noor Aldin Aircon - +23059998888 (WhatsApp Call).wav",
            waRec.buildCanonicalFileName(tz)
        )

        // 4. Generic placeholder with no number -> clean Private Number, never Normal_Call_Normal_Call
        val privateRec = savedRec.copy(
            contactName = "Normal Call",
            phoneNumber = ""
        )
        assertEquals(
            "2026-12-28_13-22-35 - Private Number (Normal Call).wav",
            privateRec.buildCanonicalFileName(tz)
        )

        // 5. Chronological lexicographical sorting works across different callers
        assertTrue(savedRec.buildCanonicalFileName(tz) < unsavedRec.buildCanonicalFileName(tz))
    }

    @Test
    fun incomingCellularCallNeverOverwritesActiveWhatsAppCallerName() {
        // Active WhatsApp call (even with blank phoneNumber) must NEVER be overwritten by an incoming normal call!
        assertTrue(
            !com.chouaibe.callvault.service.CallRecorderCoordinator.shouldApplyCellularNumberToActiveRecording(
                activeSource = CallSource.WHATSAPP,
                incomingNumber = "+23059991111",
                activePhoneNumber = "",
                activeContactName = "Naheed",
                callElapsedMs = 3_000L
            )
        )
        // Active Telegram / other VoIP call must also be protected
        assertTrue(
            !com.chouaibe.callvault.service.CallRecorderCoordinator.shouldApplyCellularNumberToActiveRecording(
                activeSource = CallSource.TELEGRAM,
                incomingNumber = "+23059991111",
                activePhoneNumber = "",
                activeContactName = "Telegram Call",
                callElapsedMs = 2_000L
            )
        )
        // Active normal cellular call whose caller was NOT yet resolved (< 15s) SHOULD accept its number
        assertTrue(
            com.chouaibe.callvault.service.CallRecorderCoordinator.shouldApplyCellularNumberToActiveRecording(
                activeSource = CallSource.CELLULAR,
                incomingNumber = "+23051234567",
                activePhoneNumber = "",
                activeContactName = "Normal Call",
                callElapsedMs = 2_000L
            )
        )
        // Call-waiting incoming cellular call arriving mid-call (> 15s) must NOT overwrite the initial call
        assertTrue(
            !com.chouaibe.callvault.service.CallRecorderCoordinator.shouldApplyCellularNumberToActiveRecording(
                activeSource = CallSource.CELLULAR,
                incomingNumber = "+23059991111",
                activePhoneNumber = "",
                activeContactName = "Normal Call",
                callElapsedMs = 45_000L
            )
        )
        // Active cellular call that already has a resolved caller name must NOT be overwritten
        assertTrue(
            !com.chouaibe.callvault.service.CallRecorderCoordinator.shouldApplyCellularNumberToActiveRecording(
                activeSource = CallSource.CELLULAR,
                incomingNumber = "+23059991111",
                activePhoneNumber = "",
                activeContactName = "Mum",
                callElapsedMs = 3_000L
            )
        )
    }

    @Test
    fun googleDriveTokenRefreshHelpersValidateAccountAndRetry401() {
        assertTrue(GoogleDriveSyncManager.isValidGoogleAccountEmail("ckaudeer@gmail.com"))
        assertTrue(!GoogleDriveSyncManager.isValidGoogleAccountEmail("Google Drive Account"))
        assertTrue(!GoogleDriveSyncManager.isValidGoogleAccountEmail(""))
        assertTrue(GoogleDriveSyncManager.shouldRetryDriveAuth(401))
        assertTrue(!GoogleDriveSyncManager.shouldRetryDriveAuth(200))
        assertTrue(!GoogleDriveSyncManager.shouldRetryDriveAuth(404))
    }

    @Test
    fun staleVoipSignalsDoNotRestartOrKeepRecordingStuck() {
        // 1. Bare stuck MODE_IN_COMMUNICATION with NO active VoIP mic/playback/UI and Telecom IDLE
        //    must NOT start a brand-new phantom recording!
        assertTrue(
            !com.chouaibe.callvault.service.CallRecorderCoordinator.shouldStartNewVoipRecording(
                hasVoipRecording = false,
                hasVoipPlayback = false,
                hasAccessibilityConnectedCall = false,
                isTelecomIdle = true
            )
        )
        // 2. Real WhatsApp call with any active signal (mic, playback, live UI, or Telecom OFFHOOK) DOES start!
        assertTrue(
            com.chouaibe.callvault.service.CallRecorderCoordinator.shouldStartNewVoipRecording(
                hasVoipRecording = true,
                hasVoipPlayback = false,
                hasAccessibilityConnectedCall = false,
                isTelecomIdle = true
            )
        )
        assertTrue(
            com.chouaibe.callvault.service.CallRecorderCoordinator.shouldStartNewVoipRecording(
                hasVoipRecording = false,
                hasVoipPlayback = true,
                hasAccessibilityConnectedCall = false,
                isTelecomIdle = true
            )
        )
        assertTrue(
            com.chouaibe.callvault.service.CallRecorderCoordinator.shouldStartNewVoipRecording(
                hasVoipRecording = false,
                hasVoipPlayback = false,
                hasAccessibilityConnectedCall = true,
                isTelecomIdle = true
            )
        )
        assertTrue(
            com.chouaibe.callvault.service.CallRecorderCoordinator.shouldStartNewVoipRecording(
                hasVoipRecording = false,
                hasVoipPlayback = false,
                hasAccessibilityConnectedCall = false,
                isTelecomIdle = false
            )
        )
    }

    @Test
    fun wavTrimmerStripsLeadingRingingAccurately() {
        val tmp = File.createTempFile("callvault_trim_test", ".wav")
        try {
            val sampleRate = 16000
            val writer = com.chouaibe.callvault.audio.WavAudioWriter(tmp, sampleRate)
            // Write 5 seconds total (5 * 16000 = 80000 samples): first 2s quiet, last 3s speech
            val quietChunk = ShortArray(16000) { 100 }
            val speechChunk = ShortArray(16000) { 12000 }
            writer.writePcm(quietChunk, quietChunk.size)
            writer.writePcm(quietChunk, quietChunk.size)
            writer.writePcm(speechChunk, speechChunk.size)
            writer.writePcm(speechChunk, speechChunk.size)
            writer.writePcm(speechChunk, speechChunk.size)
            writer.finish()

            assertEquals(44L + 80000L * 2L, tmp.length())

            val trimmed = com.chouaibe.callvault.audio.WavTrimmer.trimLeadingMillis(tmp, 2_000L)
            assertTrue(trimmed != null)
            assertEquals(3_000L, trimmed!!.durationMillis)
            assertEquals(44L + 48000L * 2L, trimmed.fileSizeBytes)
            assertEquals(48, trimmed.waveform.size)
            // First remaining waveform bar should now reflect the speech amplitude, not quiet ringing
            assertTrue(trimmed.waveform.first() > 0.30f)
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun answeredOnlyFilterDiscardsUnansweredAndTrimsRinging() {
        // 1. Unanswered outgoing normal call (CallLog duration = 0s) -> DISCARD
        val d1 = com.chouaibe.callvault.service.CallRecorderCoordinator.evaluatePostCallAnsweredFilter(
            onlySaveAnsweredCalls = true,
            source = CallSource.CELLULAR,
            direction = CallDirection.OUTGOING,
            recordedDurationMs = 14_000L,
            startedAtMillis = 100_000L,
            answeredAtMillis = 0L,
            sawRingingUi = true,
            screenWasInteractiveAtEnd = true,
            callLogDurationSec = 0L
        )
        assertTrue(d1.shouldDiscard)

        // 2. Answered outgoing normal call (recorded 22s, CallLog answered = 12s) -> KEEP & trim ~9s (with 1s cushion)
        val d2 = com.chouaibe.callvault.service.CallRecorderCoordinator.evaluatePostCallAnsweredFilter(
            onlySaveAnsweredCalls = true,
            source = CallSource.CELLULAR,
            direction = CallDirection.OUTGOING,
            recordedDurationMs = 22_000L,
            startedAtMillis = 100_000L,
            answeredAtMillis = 0L,
            sawRingingUi = true,
            screenWasInteractiveAtEnd = true,
            callLogDurationSec = 12L
        )
        assertTrue(!d2.shouldDiscard)
        assertEquals(9_000L, d2.trimLeadMillis)

        // 3. Answered outgoing WhatsApp call where live timer appeared 7.5s after dial -> KEEP & trim 7.0s (500ms cushion)
        val d3 = com.chouaibe.callvault.service.CallRecorderCoordinator.evaluatePostCallAnsweredFilter(
            onlySaveAnsweredCalls = true,
            source = CallSource.WHATSAPP,
            direction = CallDirection.OUTGOING,
            recordedDurationMs = 30_000L,
            startedAtMillis = 100_000L,
            answeredAtMillis = 107_500L,
            sawRingingUi = true,
            screenWasInteractiveAtEnd = true,
            callLogDurationSec = -1L
        )
        assertTrue(!d3.shouldDiscard)
        assertEquals(7_000L, d3.trimLeadMillis)

        // 4. Unanswered outgoing WhatsApp call (saw Ringing UI, NO timer, screen ON, no CallLog) -> DISCARD
        val d4 = com.chouaibe.callvault.service.CallRecorderCoordinator.evaluatePostCallAnsweredFilter(
            onlySaveAnsweredCalls = true,
            source = CallSource.WHATSAPP,
            direction = CallDirection.OUTGOING,
            recordedDurationMs = 15_000L,
            startedAtMillis = 100_000L,
            answeredAtMillis = 0L,
            sawRingingUi = true,
            screenWasInteractiveAtEnd = true,
            callLogDurationSec = -1L
        )
        assertTrue(d4.shouldDiscard)

        // 5. Outgoing WhatsApp call where screen was OFF at ear & no CallLog -> KEEP safely (zero false drops!)
        val d5 = com.chouaibe.callvault.service.CallRecorderCoordinator.evaluatePostCallAnsweredFilter(
            onlySaveAnsweredCalls = true,
            source = CallSource.WHATSAPP,
            direction = CallDirection.OUTGOING,
            recordedDurationMs = 20_000L,
            startedAtMillis = 100_000L,
            answeredAtMillis = 0L,
            sawRingingUi = true,
            screenWasInteractiveAtEnd = false,
            callLogDurationSec = -1L
        )
        assertTrue(!d5.shouldDiscard)
        assertEquals(0L, d5.trimLeadMillis)

        // 6. Incoming call (already only starts after answer) -> KEEP with 0 trim
        val d6 = com.chouaibe.callvault.service.CallRecorderCoordinator.evaluatePostCallAnsweredFilter(
            onlySaveAnsweredCalls = true,
            source = CallSource.CELLULAR,
            direction = CallDirection.INCOMING,
            recordedDurationMs = 18_000L,
            startedAtMillis = 100_000L,
            answeredAtMillis = 100_000L,
            sawRingingUi = false,
            screenWasInteractiveAtEnd = true,
            callLogDurationSec = 17L
        )
        assertTrue(!d6.shouldDiscard)
        assertEquals(0L, d6.trimLeadMillis)
    }

    @Test
    fun ghostVoipPlaybackCannotStartOtherVoipOrKeepCallStuck() {
        val enabled = setOf(CallSource.CELLULAR, CallSource.WHATSAPP, CallSource.OTHER_VOIP)

        // 1. Ghost playback from Phone Link / Huawei Audio / Dialer with NO VoIP app and NO VoIP mic -> BLOCKED!
        assertTrue(
            !com.chouaibe.callvault.service.CallRecorderCoordinator.shouldAllowVoipStart(
                detectedSource = CallSource.OTHER_VOIP,
                enabledSources = enabled,
                hasVoipRecording = false,
                isCommMode = true,
                hasKnownVoipContext = false
            )
        )

        // 2. Real unlisted VoIP app with active un-silenced VoIP mic + MODE_IN_COMMUNICATION -> ALLOWED
        assertTrue(
            com.chouaibe.callvault.service.CallRecorderCoordinator.shouldAllowVoipStart(
                detectedSource = CallSource.OTHER_VOIP,
                enabledSources = enabled,
                hasVoipRecording = true,
                isCommMode = true,
                hasKnownVoipContext = false
            )
        )

        // 3. Real WhatsApp call (known VoIP context) -> ALLOWED even before mic callback arrives
        assertTrue(
            com.chouaibe.callvault.service.CallRecorderCoordinator.shouldAllowVoipStart(
                detectedSource = CallSource.WHATSAPP,
                enabledSources = enabled,
                hasVoipRecording = false,
                isCommMode = true,
                hasKnownVoipContext = true
            )
        )

        // 4. Active WhatsApp call where mic closed, UI closed, and Telecom is IDLE -> STOP (even if ghost playback lingers!)
        assertTrue(
            !com.chouaibe.callvault.service.CallRecorderCoordinator.shouldKeepActiveVoipRecording(
                activeSource = CallSource.WHATSAPP,
                hasVoipRecording = false,
                hasAccessibilityConnectedCall = false,
                isTelecomIdle = true,
                isCommMode = true
            )
        )

        // 5. Active WhatsApp call with live mic OR live UI OR Telecom OFFHOOK -> KEEP RECORDING!
        assertTrue(
            com.chouaibe.callvault.service.CallRecorderCoordinator.shouldKeepActiveVoipRecording(
                activeSource = CallSource.WHATSAPP,
                hasVoipRecording = true,
                hasAccessibilityConnectedCall = false,
                isTelecomIdle = true,
                isCommMode = true
            )
        )
        assertTrue(
            com.chouaibe.callvault.service.CallRecorderCoordinator.shouldKeepActiveVoipRecording(
                activeSource = CallSource.WHATSAPP,
                hasVoipRecording = false,
                hasAccessibilityConnectedCall = false,
                isTelecomIdle = false,
                isCommMode = true
            )
        )
    }

    @Test
    fun viberChatScreenIsNotDetectedAsCallAndZombieVoipAlwaysStops() {
        // 1. Viber package name is com.viber.voip — normal chat classes & view IDs must NOT match as calls!
        assertTrue(
            !com.chouaibe.callvault.service.CallVaultAccessibilityService.isCallActivityClassName(
                "com.viber.voip.messages.ui.ConversationActivity"
            )
        )
        assertTrue(
            !com.chouaibe.callvault.service.CallVaultAccessibilityService.isCallControlViewId(
                "com.viber.voip:id/chat_message_text"
            )
        )

        // 2. Real WhatsApp/Viber call activity classes & End Call view IDs DO match!
        assertTrue(
            com.chouaibe.callvault.service.CallVaultAccessibilityService.isCallActivityClassName(
                "com.whatsapp.voipcalling.VoipActivityV2"
            )
        )
        assertTrue(
            com.chouaibe.callvault.service.CallVaultAccessibilityService.isCallControlViewId(
                "com.whatsapp:id/end_call_btn"
            )
        )

        // 3. Even if voipCallActive flag were somehow false, an active non-manual VoIP engine in idle state MUST stop!
        assertTrue(
            com.chouaibe.callvault.service.CallRecorderCoordinator.shouldAutoStopOnIdle(
                hasActiveEngine = true,
                activeSource = CallSource.VIBER,
                voipCallActive = false,
                cellularCallActive = false,
                isTelecomIdle = true
            )
        )
        // Manual recording must NEVER auto-stop on idle
        assertTrue(
            !com.chouaibe.callvault.service.CallRecorderCoordinator.shouldAutoStopOnIdle(
                hasActiveEngine = true,
                activeSource = CallSource.MANUAL,
                voipCallActive = false,
                cellularCallActive = false,
                isTelecomIdle = true
            )
        )
    }
}
