package com.chouaibe.callvault.share

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.core.content.FileProvider
import com.chouaibe.callvault.model.CallRecording
import java.io.File

object ShareHelper {

    fun shareRecordingFile(context: Context, recording: CallRecording) {
        val file = File(recording.filePath)
        if (!file.exists()) {
            Toast.makeText(context, "Recording file not found", Toast.LENGTH_SHORT).show()
            return
        }
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = recording.format.mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(
                Intent.EXTRA_SUBJECT,
                "${recording.source.displayName} — ${recording.contactName}"
            )
            putExtra(
                Intent.EXTRA_TEXT,
                "Call recording: ${recording.contactName} (${recording.source.displayName})"
            )
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(intent, "Share Call Recording")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(chooser)
    }

    fun saveDirectlyToGoogleDriveApp(context: Context, recording: CallRecording) {
        val file = File(recording.filePath)
        if (!file.exists()) {
            Toast.makeText(context, "Recording file not found", Toast.LENGTH_SHORT).show()
            return
        }
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        val driveIntent = Intent(Intent.ACTION_SEND).apply {
            setPackage("com.google.android.apps.docs")
            type = recording.format.mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, recording.fileName)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching {
            context.startActivity(driveIntent)
        }.onFailure {
            // Fallback to system Share Sheet if Google Drive app package differs
            shareRecordingFile(context, recording)
        }
    }

    fun shareMultipleRecordings(context: Context, recordings: List<CallRecording>) {
        val uris = ArrayList<Uri>()
        recordings.forEach { rec ->
            val f = File(rec.filePath)
            if (f.exists()) {
                uris.add(FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f))
            }
        }
        if (uris.isEmpty()) {
            Toast.makeText(context, "No recording files available to share", Toast.LENGTH_SHORT).show()
            return
        }
        if (uris.size == 1) {
            shareRecordingFile(context, recordings.first())
            return
        }
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "audio/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            putExtra(Intent.EXTRA_SUBJECT, "${uris.size} CallVault Recordings")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(intent, "Share ${uris.size} Recordings")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(chooser)
    }

    fun shareDriveLink(context: Context, recording: CallRecording) {
        val url = recording.driveWebUrl
        if (url.isNullOrBlank()) {
            Toast.makeText(context, "Upload to Google Drive first to share a cloud link", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Call Recording: ${recording.contactName}")
            putExtra(
                Intent.EXTRA_TEXT,
                "${recording.contactName} (${recording.source.displayName}) — Google Drive recording:\n$url"
            )
        }
        context.startActivity(
            Intent.createChooser(intent, "Share Google Drive Link")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    fun openUrl(context: Context, url: String) {
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }.onFailure {
            Toast.makeText(context, "Could not open link", Toast.LENGTH_SHORT).show()
        }
    }

    fun copyToClipboard(context: Context, label: String, text: String, toastMsg: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(context, toastMsg, Toast.LENGTH_SHORT).show()
    }
}
