package com.chouaibe.callvault.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.chouaibe.callvault.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    private val checkInFlight = AtomicBoolean(false)

    companion object {
        /**
         * Origin-direct GitHub Contents API: bypasses raw.githubusercontent.com's 5-minute
         * Fastly CDN cache so newly pushed releases are detected immediately on app open.
         */
        const val GITHUB_API_VERSION_URL =
            "https://api.github.com/repos/chouaibe-k/CallVault/contents/version.json?ref=main"
        const val VERSION_JSON_URL =
            "https://raw.githubusercontent.com/chouaibe-k/CallVault/main/version.json"
        const val CK_PLAY_FALLBACK_URL =
            "https://chouaibe-k.github.io/ck-play/data/apps.json"

        internal fun selectNewestUpdate(candidates: List<AppUpdateInfo?>): AppUpdateInfo? =
            candidates.filterNotNull().maxByOrNull { it.versionCode }
    }

    /**
     * Checks all update mirrors concurrently with zero cooldown on every app open.
     * Picks the highest versionCode across origin-direct GitHub API, raw GitHub, and CK Play
     * so Fastly CDN caching never delays an update.
     */
    suspend fun checkForUpdate(
        silentIfUpToDate: Boolean = true,
        autoDownload: Boolean = true,
        forceCheck: Boolean = true
    ): File? = withContext(Dispatchers.IO) {
        if (_state.value is UpdateState.Downloading) return@withContext null
        if (!checkInFlight.compareAndSet(false, true)) return@withContext null

        try {
            _state.value = UpdateState.Checking

            val info = fetchLatestUpdateInfo()
            if (info == null) {
                if (!silentIfUpToDate) {
                    _state.value = UpdateState.Error("Could not reach update server. Check internet connection.")
                } else {
                    _state.value = UpdateState.Idle
                }
                return@withContext null
            }

            if (info.versionCode > BuildConfig.VERSION_CODE) {
                val cached = getCachedApk(info)
                if (cached != null && cached.exists() && cached.length() > 500_000L) {
                    _state.value = UpdateState.ReadyToInstall(info, cached)
                    if (autoDownload) {
                        withContext(Dispatchers.Main) { triggerApkInstaller(cached) }
                    }
                    return@withContext cached
                }
                if (autoDownload) {
                    return@withContext downloadAndInstall(info, launchImmediately = true)
                } else {
                    _state.value = UpdateState.Available(info)
                }
            } else {
                cleanupStaleCachedApks()
                _state.value = if (silentIfUpToDate) UpdateState.Idle else UpdateState.UpToDate
            }
            null
        } finally {
            checkInFlight.set(false)
        }
    }

    suspend fun downloadInBackgroundOnly(): Pair<AppUpdateInfo, File>? = withContext(Dispatchers.IO) {
        if (_state.value is UpdateState.Downloading) return@withContext null
        val info = fetchLatestUpdateInfo() ?: return@withContext null
        if (info.versionCode <= BuildConfig.VERSION_CODE) {
            cleanupStaleCachedApks()
            return@withContext null
        }
        val cached = getCachedApk(info)
        if (cached != null && cached.exists() && cached.length() > 500_000L) {
            return@withContext info to cached
        }
        val file = downloadAndInstall(info, launchImmediately = false) ?: return@withContext null
        info to file
    }

    suspend fun downloadAndInstall(
        info: AppUpdateInfo,
        launchImmediately: Boolean = true
    ): File? = withContext(Dispatchers.IO) {
        _state.value = UpdateState.Downloading(info, 0)
        runCatching {
            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            val apkFile = File(updatesDir, "CallVault-v${info.versionName}.apk")
            val tempFile = File(updatesDir, "CallVault-v${info.versionName}.apk.tmp")

            val downloadUrls = buildDownloadMirrors(info)
            var lastError: Throwable? = null
            var downloadedOk = false

            for (candidateUrl in downloadUrls) {
                val attempt = runCatching {
                    val sep = if (candidateUrl.contains("?")) "&" else "?"
                    val req = Request.Builder()
                        .url("$candidateUrl${sep}t=${System.currentTimeMillis()}")
                        .cacheControl(CacheControl.FORCE_NETWORK)
                        .header("Cache-Control", "no-cache")
                        .get()
                        .build()

                    client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) error("HTTP ${resp.code}")
                        val body = resp.body ?: error("Empty update response")
                        val totalBytes = body.contentLength()

                        body.byteStream().use { input ->
                            FileOutputStream(tempFile).use { output ->
                                val buffer = ByteArray(32 * 1024)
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
                                if (downloaded < 500_000L) {
                                    error("Downloaded APK too small ($downloaded bytes)")
                                }
                            }
                        }
                    }
                }
                if (attempt.isSuccess) {
                    downloadedOk = true
                    break
                } else {
                    lastError = attempt.exceptionOrNull()
                    tempFile.delete()
                }
            }

            if (!downloadedOk) {
                throw lastError ?: IllegalStateException("All update download mirrors failed")
            }

            if (apkFile.exists()) apkFile.delete()
            if (!tempFile.renameTo(apkFile)) {
                tempFile.copyTo(apkFile, overwrite = true)
                tempFile.delete()
            }

            _state.value = UpdateState.ReadyToInstall(info, apkFile)
            if (launchImmediately) {
                withContext(Dispatchers.Main) {
                    triggerApkInstaller(apkFile)
                }
            }
            apkFile
        }.onFailure { err ->
            _state.value = UpdateState.Error("Update download failed: ${err.message}")
        }.getOrNull()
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

    private fun buildDownloadMirrors(info: AppUpdateInfo): List<String> {
        val fileName = "CallVault-v${info.versionName}.apk"
        return listOf(
            info.apkUrl,
            "https://github.com/chouaibe-k/CallVault/raw/main/releases/$fileName",
            "https://chouaibe-k.github.io/ck-play/apks/$fileName"
        ).distinct()
    }

    private fun getCachedApk(info: AppUpdateInfo): File? {
        val f = File(File(context.cacheDir, "updates"), "CallVault-v${info.versionName}.apk")
        return if (f.exists()) f else null
    }

    private fun cleanupStaleCachedApks() {
        runCatching {
            val updatesDir = File(context.cacheDir, "updates")
            updatesDir.listFiles()?.forEach { file ->
                if (file.name.endsWith(".apk") || file.name.endsWith(".tmp")) {
                    file.delete()
                }
            }
        }
    }

    private suspend fun fetchLatestUpdateInfo(): AppUpdateInfo? = coroutineScope {
        val apiDeferred = async(Dispatchers.IO) { fetchFromGitHubApi() }
        val rawDeferred = async(Dispatchers.IO) { fetchFromVersionJson() }
        val ckPlayDeferred = async(Dispatchers.IO) { fetchFromCkPlayFallback() }
        selectNewestUpdate(awaitAll(apiDeferred, rawDeferred, ckPlayDeferred))
    }

    private fun fetchFromGitHubApi(): AppUpdateInfo? = runCatching {
        val req = Request.Builder()
            .url(GITHUB_API_VERSION_URL)
            .cacheControl(CacheControl.FORCE_NETWORK)
            .header("Accept", "application/vnd.github.raw+json")
            .header("User-Agent", "CallVault-Android/${BuildConfig.VERSION_NAME}")
            .header("Cache-Control", "no-cache")
            .header("Pragma", "no-cache")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@runCatching null
            parseVersionJson(resp.body?.string().orEmpty())
        }
    }.getOrNull()

    private fun fetchFromVersionJson(): AppUpdateInfo? = runCatching {
        val req = Request.Builder()
            .url("$VERSION_JSON_URL?t=${System.currentTimeMillis()}")
            .cacheControl(CacheControl.FORCE_NETWORK)
            .header("Cache-Control", "no-cache")
            .header("Pragma", "no-cache")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@runCatching null
            parseVersionJson(resp.body?.string().orEmpty())
        }
    }.getOrNull()

    private fun parseVersionJson(raw: String): AppUpdateInfo? {
        if (raw.isBlank()) return null
        val json = JSONObject(raw)
        return AppUpdateInfo(
            versionCode = json.getInt("versionCode"),
            versionName = json.getString("versionName"),
            apkUrl = json.getString("apkUrl"),
            releaseNotes = json.optString("releaseNotes", "Bug fixes and improvements.")
        )
    }

    private fun fetchFromCkPlayFallback(): AppUpdateInfo? = runCatching {
        val req = Request.Builder()
            .url("$CK_PLAY_FALLBACK_URL?t=${System.currentTimeMillis()}")
            .cacheControl(CacheControl.FORCE_NETWORK)
            .header("Cache-Control", "no-cache")
            .header("Pragma", "no-cache")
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
