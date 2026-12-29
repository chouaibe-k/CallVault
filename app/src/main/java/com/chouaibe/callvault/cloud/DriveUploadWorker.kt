package com.chouaibe.callvault.cloud

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.chouaibe.callvault.CallVaultApp
import com.chouaibe.callvault.model.SyncStatus
import java.util.concurrent.TimeUnit

class DriveUploadWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as CallVaultApp
        val repo = app.repository
        val syncManager = app.driveSyncManager

        if (!repo.settings.value.isDriveConnected) {
            return Result.success()
        }

        val targetId = inputData.getString(KEY_RECORDING_ID)
        val targets = if (!targetId.isNullOrBlank()) {
            listOfNotNull(repo.getRecordingById(targetId))
        } else {
            repo.recordings.value.filter {
                it.syncStatus == SyncStatus.LOCAL_ONLY ||
                    it.syncStatus == SyncStatus.QUEUED ||
                    it.syncStatus == SyncStatus.FAILED
            }
        }

        var hadFailure = false
        for (rec in targets) {
            repo.markSyncStatus(rec.id, SyncStatus.UPLOADING, error = null)
            val outcome = runCatching { syncManager.uploadRecording(rec) }
            outcome.onSuccess { res ->
                repo.markSyncStatus(
                    id = rec.id,
                    status = SyncStatus.SYNCED,
                    driveFileId = res.fileId,
                    driveWebUrl = res.webViewLink.takeIf { it.startsWith("http://") || it.startsWith("https://") },
                    error = null
                )
            }.onFailure { err ->
                hadFailure = true
                repo.markSyncStatus(
                    id = rec.id,
                    status = SyncStatus.FAILED,
                    error = err.message ?: "Upload failed"
                )
            }
        }

        return if (hadFailure && runAttemptCount < 3) Result.retry() else Result.success()
    }

    companion object {
        const val KEY_RECORDING_ID = "recording_id"

        private fun buildConstraints(context: Context, wifiOnly: Boolean): Constraints {
            val mode = (context.applicationContext as? CallVaultApp)
                ?.repository?.settings?.value?.driveMode
            val netType = when {
                mode == com.chouaibe.callvault.model.DriveConnectionMode.SYNC_FOLDER -> NetworkType.NOT_REQUIRED
                wifiOnly -> NetworkType.UNMETERED
                else -> NetworkType.CONNECTED
            }
            return Constraints.Builder()
                .setRequiredNetworkType(netType)
                .build()
        }

        fun enqueueSingle(context: Context, recordingId: String, wifiOnly: Boolean) {
            val constraints = buildConstraints(context, wifiOnly)
            val req = OneTimeWorkRequestBuilder<DriveUploadWorker>()
                .setConstraints(constraints)
                .setInputData(Data.Builder().putString(KEY_RECORDING_ID, recordingId).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "drive_upload_$recordingId",
                ExistingWorkPolicy.REPLACE,
                req
            )
        }

        fun enqueueSyncAll(context: Context, wifiOnly: Boolean) {
            val constraints = buildConstraints(context, wifiOnly)
            val req = OneTimeWorkRequestBuilder<DriveUploadWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "drive_upload_all",
                ExistingWorkPolicy.REPLACE,
                req
            )
        }
    }
}
