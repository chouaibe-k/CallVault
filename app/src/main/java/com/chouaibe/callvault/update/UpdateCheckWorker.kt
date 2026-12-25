package com.chouaibe.callvault.update

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.chouaibe.callvault.CallVaultApp
import com.chouaibe.callvault.R
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Periodic background updater: checks every 6 hours, silently pre-downloads any new
 * CallVault APK in the background, and posts a 1-tap notification to install it.
 */
class UpdateCheckWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? CallVaultApp ?: return Result.success()
        val downloaded = app.updateManager.downloadInBackgroundOnly() ?: return Result.success()
        val (info, apkFile) = downloaded
        showUpdateReadyNotification(info, apkFile)
        return Result.success()
    }

    private fun showUpdateReadyNotification(info: AppUpdateInfo, apkFile: File) {
        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "CallVault Updates",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Notifies when a downloaded CallVault update is ready for 1-tap install"
            }
            nm.createNotificationChannel(ch)
        }

        val apkUri = FileProvider.getUriForFile(
            applicationContext,
            "${applicationContext.packageName}.fileprovider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val pi = PendingIntent.getActivity(
            applicationContext,
            4299,
            installIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notif = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_callvault)
            .setContentTitle("CallVault v${info.versionName} Ready to Install")
            .setContentText("Already downloaded automatically — tap once to update.")
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        runCatching { nm.notify(4299, notif) }
    }

    companion object {
        const val CHANNEL_ID = "callvault_updates_channel"

        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val req = PeriodicWorkRequestBuilder<UpdateCheckWorker>(1, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                "callvault_auto_update_check",
                ExistingPeriodicWorkPolicy.UPDATE,
                req
            )
        }
    }
}
