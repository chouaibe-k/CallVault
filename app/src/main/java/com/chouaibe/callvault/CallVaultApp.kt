package com.chouaibe.callvault

import android.app.Application
import com.chouaibe.callvault.audio.AudioPlayerController
import com.chouaibe.callvault.cloud.GoogleDriveSyncManager
import com.chouaibe.callvault.data.RecordingRepository
import com.chouaibe.callvault.service.CallRecorderCoordinator
import com.chouaibe.callvault.shizuku.ShizukuAudioManager
import com.chouaibe.callvault.update.AppUpdateManager

class CallVaultApp : Application() {

    lateinit var repository: RecordingRepository
        private set

    lateinit var driveSyncManager: GoogleDriveSyncManager
        private set

    lateinit var playerController: AudioPlayerController
        private set

    lateinit var updateManager: AppUpdateManager
        private set

    lateinit var shizukuAudioManager: ShizukuAudioManager
        private set

    lateinit var recorderCoordinator: CallRecorderCoordinator
        private set

    override fun onCreate() {
        super.onCreate()
        repository = RecordingRepository(this)
        driveSyncManager = GoogleDriveSyncManager(this, repository)
        playerController = AudioPlayerController(this)
        updateManager = AppUpdateManager(this)
        shizukuAudioManager = ShizukuAudioManager(this)
        recorderCoordinator = CallRecorderCoordinator(this)
    }
}
