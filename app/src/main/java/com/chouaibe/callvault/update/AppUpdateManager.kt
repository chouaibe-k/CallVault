package com.chouaibe.callvault.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.chouaibe.callvault.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

data class AppUpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String,
    val releaseNotes: String
)

sealed class UpdateState {
    data object Idle : UpdateState()
    data object Checking : UpdateState()
    data object UpToDate : UpdateState()
    data class Available(val info: AppUpdateInfo) : UpdateState()
    data class Downloading(val info: AppUpdateInfo, val progressPercent: Int) : UpdateState()
    data class ReadyToInstall(val info: AppUpdateInfo, val apkFile: File) : UpdateState()
    data class Error(val message: String) : UpdateState()
}

class AppUpdateManager(private val context: Context) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    companion object {
        const val VERSION_JSON_URL =
            "https://raw.githubusercontent.com/chouaibe-k/CallVault/main/version.json"
        const val CK_PLAY_FALLBACK_URL =
            "https://chouaibe-k.github.io/ck-play/data/apps.json"
    }

    suspend fun checkForUpdate(silentIfUpToDate: Boolean = true) = withContext(Dispatchers.IO) {
        if (!silentIfUpToDate) {
            _state.value = UpdateState.Checking
        }

        val info = fetchFromVersionJson() ?: fetchFromCkPlayFallback()
        if (info == null) {
            if (!silentIfUpToDate) {
                _state.value = UpdateState.Error("Could not reach update server. Check internet connection.")
            }
            return@withContext
        }

        if (info.versionCode > BuildConfig.VERSION_CODE) {
            _state.value = UpdateState.Available(info)
        } else if (!silentIfUpToDate) {
            _state.value = UpdateState.UpToDate
        }
    }

    suspend fun downloadAndInstall(info: AppUpdateInfo) = withContext(Dispatchers.IO) {
        _state.value = UpdateState.Downloading(info, 0)
        runCatching {
            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            val apkFile = File(updatesDir, "CallVault-v${info.versionName}.apk")

            val req = Request.Builder().url(info.apkUrl).get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("Download failed (HTTP ${resp.code})")
                val body = resp.body ?: error("Empty update response")
                val totalBytes = body.contentLength()

                body.byteStream().use { input ->
                    FileOutputStream(apkFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        var downloaded = 0L
                        var lastPct = -1
                        while (true) {
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            if (totalBytes > 0) {
                                val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    _state.value = UpdateState.Downloading(info, pct)
                                }
                            }
                        }
                    }
                }
            }

            _state.value = UpdateState.ReadyToInstall(info, apkFile)
            withContext(Dispatchers.Main) {
                triggerApkInstaller(apkFile)
            }
        }.onFailure { err ->
            _state.value = UpdateState.Error("Update download failed: ${err.message}")
        }
    }

    fun triggerApkInstaller(apkFile: File) {
        if (!apkFile.exists()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(permIntent)
            return
        }

        val apkUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(installIntent)
    }

    fun dismiss() {
        _state.value = UpdateState.Idle
    }

    private fun fetchFromVersionJson(): AppUpdateInfo? = runCatching {
        val req = Request.Builder()
            .url("$VERSION_JSON_URL?t=${System.currentTimeMillis()}")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@runCatching null
            val json = JSONObject(resp.body?.string().orEmpty())
            AppUpdateInfo(
                versionCode = json.getInt("versionCode"),
                versionName = json.getString("versionName"),
                apkUrl = json.getString("apkUrl"),
                releaseNotes = json.optString("releaseNotes", "Bug fixes and improvements.")
            )
        }
    }.getOrNull()

    private fun fetchFromCkPlayFallback(): AppUpdateInfo? = runCatching {
        val req = Request.Builder()
            .url("$CK_PLAY_FALLBACK_URL?t=${System.currentTimeMillis()}")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@runCatching null
            val apps = JSONObject(resp.body?.string().orEmpty()).optJSONArray("apps") ?: return@runCatching null
            for (i in 0 until apps.length()) {
                val item = apps.getJSONObject(i)
                if (item.optString("id") == "callvault") {
                    val rawUrl = item.getString("downloadUrl")
                    val fullUrl = if (rawUrl.startsWith("http")) rawUrl else "https://chouaibe-k.github.io/ck-play/$rawUrl"
                    val notesArr = item.optJSONArray("whatsNew")
                    val notes = buildString {
                        if (notesArr != null) {
                            for (j in 0 until notesArr.length()) {
                                if (j > 0) append("\n")
                                append("• ").append(notesArr.getString(j))
                            }
                        }
                    }.ifBlank { "New update available on CK Play." }
                    return@runCatching AppUpdateInfo(
                        versionCode = item.getInt("versionCode"),
                        versionName = item.getString("version"),
                        apkUrl = fullUrl,
                        releaseNotes = notes
                    )
                }
            }
            null
        }
    }.getOrNull()
}
