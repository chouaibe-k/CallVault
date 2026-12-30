package com.chouaibe.callvault.cloud

import android.accounts.Account
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Base64
import androidx.browser.customtabs.CustomTabsIntent
import com.chouaibe.callvault.data.RecordingRepository
import com.chouaibe.callvault.model.AppSettings
import com.chouaibe.callvault.model.CallRecording
import com.chouaibe.callvault.model.DriveConnectionMode
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

data class DriveUploadResult(
    val fileId: String,
    val webViewLink: String
)

data class DriveTestResult(
    val ok: Boolean,
    val accountEmail: String = "",
    val folderPath: String = "",
    val message: String = ""
)

sealed class NativeGoogleAuthOutcome {
    data class Authorized(val result: DriveTestResult) : NativeGoogleAuthOutcome()
    data class NeedsConsent(val pendingIntent: PendingIntent) : NativeGoogleAuthOutcome()
    data class Failed(val message: String, val needsConsoleRegistration: Boolean = false) : NativeGoogleAuthOutcome()
}

class GoogleDriveSyncManager(
    private val context: Context,
    private val repository: RecordingRepository
) {
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val prefs = context.getSharedPreferences("callvault_oauth", Context.MODE_PRIVATE)

    companion object {
        const val OAUTH_REDIRECT_URI = "com.chouaibe.callvault:/oauth2redirect"
        const val DRIVE_FILE_SCOPE = "https://www.googleapis.com/auth/drive.file"
        const val OAUTH_SCOPE = "$DRIVE_FILE_SCOPE email"
        const val RELEASE_SHA1 = "FA:79:60:D5:D8:94:72:E7:4F:29:6E:4F:4B:D0:70:9F:A3:8D:5D:EE"

        fun generateAppsScriptTemplate(folderPath: String = "Antigravity/CallVault"): String {
            val safePath = folderPath.replace("\"", "").trim().ifBlank { "Antigravity/CallVault" }
            return """
// CallVault -> Google Drive Personal Bridge
// Paste into https://script.google.com -> Deploy -> New deployment -> Web app
// Execute as: Me | Who has access: Anyone -> Copy the Web App URL into CallVault!

var TARGET_PATH = "$safePath";

function getOrCreateFolderPath_(pathStr) {
  var parts = pathStr.split("/").filter(function(p) { return p.trim().length > 0; });
  var current = DriveApp.getRootFolder();
  for (var i = 0; i < parts.length; i++) {
    var name = parts[i].trim();
    var iter = current.getFoldersByName(name);
    current = iter.hasNext() ? iter.next() : current.createFolder(name);
  }
  return current;
}

function doGet() {
  var folder = getOrCreateFolderPath_(TARGET_PATH);
  var email = "";
  try { email = Session.getActiveUser().getEmail(); } catch (e) {}
  return ContentService.createTextOutput(JSON.stringify({
    ok: true,
    service: "CallVault Drive Bridge",
    email: email || "Connected Google Drive",
    folderPath: TARGET_PATH,
    folderId: folder.getId()
  })).setMimeType(ContentService.MimeType.JSON);
}

function doPost(e) {
  try {
    var payload = JSON.parse(e.postData.contents);
    var folderPath = payload.folderPath || TARGET_PATH;
    var folder = getOrCreateFolderPath_(folderPath);
    var bytes = Utilities.base64Decode(payload.base64Data);
    var blob = Utilities.newBlob(bytes, payload.mimeType || "audio/mp4", payload.fileName);
    var file = folder.createFile(blob);
    if (payload.description) {
      file.setDescription(payload.description);
    }
    return ContentService.createTextOutput(JSON.stringify({
      ok: true,
      fileId: file.getId(),
      webViewLink: file.getUrl()
    })).setMimeType(ContentService.MimeType.JSON);
  } catch (err) {
    return ContentService.createTextOutput(JSON.stringify({
      ok: false,
      error: String(err)
    })).setMimeType(ContentService.MimeType.JSON);
  }
}
            """.trimIndent()
        }

        internal fun buildWebDavTargetUrl(baseUrl: String, folderName: String, fileName: String? = null): String {
            val cleanBase = baseUrl.trim().trimEnd('/')
            val segments = folderName.split("/")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map { encodePathSegment(it) }
            val folderPart = if (segments.isEmpty()) "" else "/" + segments.joinToString("/")
            val filePart = if (fileName.isNullOrBlank()) "" else "/" + encodePathSegment(fileName.trim())
            return "$cleanBase$folderPart$filePart"
        }

        internal fun encodePathSegment(segment: String): String =
            URLEncoder.encode(segment, "UTF-8").replace("+", "%20")

        internal fun formatSyncFolderDisplayName(rawTreeDocId: String): String {
            val cleaned = rawTreeDocId.trim()
            if (cleaned.isBlank()) return "Selected Sync Folder"
            val afterColon = cleaned.substringAfter(':', cleaned).trim('/')
            return when {
                afterColon.isBlank() && cleaned.startsWith("primary", ignoreCase = true) -> "Phone Storage (Root)"
                afterColon.isBlank() -> cleaned
                else -> afterColon
            }
        }

        internal fun parseTelegramChatFromUpdatesJson(rawJson: String): Pair<String, String>? {
            val json = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
            if (!json.optBoolean("ok", false)) return null
            val updates = json.optJSONArray("result") ?: return null
            for (i in updates.length() - 1 downTo 0) {
                val item = updates.optJSONObject(i) ?: continue
                val msg = item.optJSONObject("message")
                    ?: item.optJSONObject("channel_post")
                    ?: item.optJSONObject("edited_message")
                    ?: item.optJSONObject("my_chat_member")
                    ?: continue
                val chat = msg.optJSONObject("chat") ?: continue
                val id = chat.optLong("id", 0L)
                if (id == 0L) continue
                val title = chat.optString("title").ifBlank {
                    listOf(chat.optString("first_name"), chat.optString("last_name"))
                        .filter { it.isNotBlank() }
                        .joinToString(" ")
                        .ifBlank { chat.optString("username").ifBlank { "Telegram Chat" } }
                }
                return id.toString() to title
            }
            return null
        }
        internal fun isValidGoogleAccountEmail(email: String): Boolean {
            val e = email.trim()
            return e.contains("@") && e.substringAfter("@").contains(".") && !e.contains(" ")
        }

        internal fun shouldRetryDriveAuth(httpCode: Int): Boolean = httpCode == 401
    }

    private class DriveAuthExpiredException(message: String) : Exception(message)

    // -------------------------------------------------------------------------
    // Method 1 (Primary): Native 1-Tap Google Account Sign-In (Play Services)
    // Uses AuthorizationClient — zero Client ID or script pasting in-app!
    // -------------------------------------------------------------------------

    private fun buildNativeAuthRequest(accountEmail: String? = null): AuthorizationRequest {
        val builder = AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope(DRIVE_FILE_SCOPE)))
        val cleanEmail = accountEmail?.trim().orEmpty()
        if (isValidGoogleAccountEmail(cleanEmail)) {
            builder.setAccount(Account(cleanEmail, "com.google"))
        }
        return builder.build()
    }

    private fun evictCachedGmsToken(token: String) {
        if (token.isBlank()) return
        runCatching { GoogleAuthUtil.clearToken(context, token) }
    }

    suspend fun requestNativeGoogleDriveAuth(activityContext: Context): NativeGoogleAuthOutcome =
        withContext(Dispatchers.IO) {
            try {
                val existingToken = repository.settings.value.driveAccessToken
                if (existingToken.isNotBlank()) {
                    evictCachedGmsToken(existingToken)
                }
                val authResult = Identity.getAuthorizationClient(activityContext)
                    .authorize(buildNativeAuthRequest())
                    .await()

                val pending = authResult.pendingIntent
                if (authResult.hasResolution() && pending != null) {
                    return@withContext NativeGoogleAuthOutcome.NeedsConsent(pending)
                }

                val token = authResult.accessToken
                if (token.isNullOrBlank()) {
                    return@withContext NativeGoogleAuthOutcome.Failed("Google did not return an access token. Please try again.")
                }

                val finalized = finalizeNativeSignIn(token)
                NativeGoogleAuthOutcome.Authorized(finalized)
            } catch (e: ApiException) {
                val rawMsg = e.message.orEmpty()
                val isUnregistered = e.statusCode == 8 || e.statusCode == 10 || e.statusCode == 16 ||
                    e.statusCode == 28444 || rawMsg.contains("UNREGISTERED_ON_API_CONSOLE", ignoreCase = true)
                val msg = if (isUnregistered) {
                    "One-time Google Cloud step needed: add package com.chouaibe.callvault + SHA-1 ($RELEASE_SHA1) under Android OAuth Client in Google Cloud Console. Or tap any call's cloud icon to send directly via your Google Drive app!"
                } else {
                    "Google Sign-In error (code ${e.statusCode}): ${e.localizedMessage ?: "Please try again"}"
                }
                NativeGoogleAuthOutcome.Failed(msg, needsConsoleRegistration = isUnregistered)
            } catch (e: Exception) {
                val rawMsg = e.message.orEmpty()
                val isUnregistered = rawMsg.contains("UNREGISTERED_ON_API_CONSOLE", ignoreCase = true)
                NativeGoogleAuthOutcome.Failed(
                    if (isUnregistered) {
                        "One-time Google Cloud step needed: register com.chouaibe.callvault + SHA-1 ($RELEASE_SHA1) in Google Cloud Console."
                    } else {
                        "Google Sign-In failed: $rawMsg"
                    },
                    needsConsoleRegistration = isUnregistered
                )
            }
        }

    suspend fun handleNativeGoogleConsentResult(activityContext: Context, data: Intent?): DriveTestResult =
        withContext(Dispatchers.IO) {
            if (data == null) {
                return@withContext DriveTestResult(ok = false, message = "Google Sign-In was cancelled.")
            }
            runCatching {
                val authResult = Identity.getAuthorizationClient(activityContext)
                    .getAuthorizationResultFromIntent(data)
                val token = authResult.accessToken
                if (token.isNullOrBlank()) {
                    DriveTestResult(ok = false, message = "Could not obtain Google Drive permission.")
                } else {
                    finalizeNativeSignIn(token)
                }
            }.getOrElse { err ->
                DriveTestResult(ok = false, message = "Sign-in failed: ${err.message}")
            }
        }

    private fun finalizeNativeSignIn(accessToken: String): DriveTestResult {
        val email = fetchDriveUserEmail(accessToken)
        val folderPath = repository.settings.value.driveFolderName.ifBlank { "CallVault Recordings" }
        val folderId = ensureDriveFolderPath(accessToken, folderPath)
        repository.updateSettings {
            it.copy(
                driveMode = DriveConnectionMode.GOOGLE_PLAY_SIGNIN,
                driveAccountEmail = email,
                driveAccessToken = accessToken,
                driveTokenExpiryMillis = System.currentTimeMillis() + 45 * 60_000L,
                driveFolderName = folderPath,
                driveFolderId = folderId
            )
        }
        return DriveTestResult(
            ok = true,
            accountEmail = email,
            folderPath = folderPath,
            message = "Connected to Google Drive as $email"
        )
    }

    private suspend fun getFreshNativeAccessToken(
        settings: AppSettings,
        forceRefresh: Boolean = false
    ): String {
        val now = System.currentTimeMillis()
        val staleToken = settings.driveAccessToken
        if (!forceRefresh && staleToken.isNotBlank() && settings.driveTokenExpiryMillis > now) {
            return staleToken
        }

        if (forceRefresh && staleToken.isNotBlank()) {
            evictCachedGmsToken(staleToken)
            repository.updateSettings { it.copy(driveAccessToken = "", driveTokenExpiryMillis = 0L) }
        }

        val boundEmail = settings.driveAccountEmail.takeIf { isValidGoogleAccountEmail(it) }
        var authResult = Identity.getAuthorizationClient(context)
            .authorize(buildNativeAuthRequest(boundEmail))
            .await()

        // If bound account failed silently with resolution, try unbound once as fallback
        if ((authResult.hasResolution() || authResult.accessToken.isNullOrBlank()) && boundEmail != null) {
            authResult = Identity.getAuthorizationClient(context)
                .authorize(buildNativeAuthRequest(null))
                .await()
        }

        // If GMS still handed back the exact same expired token, evict and re-mint once
        if (forceRefresh && !authResult.hasResolution() &&
            !authResult.accessToken.isNullOrBlank() &&
            authResult.accessToken == staleToken
        ) {
            evictCachedGmsToken(staleToken)
            authResult = Identity.getAuthorizationClient(context)
                .authorize(buildNativeAuthRequest(boundEmail))
                .await()
        }

        if (authResult.hasResolution() || authResult.accessToken.isNullOrBlank()) {
            error("Google Drive session expired — open Cloud tab and tap Refresh Google Sign-In")
        }
        val freshToken = authResult.accessToken!!
        repository.updateSettings {
            it.copy(
                driveAccessToken = freshToken,
                driveTokenExpiryMillis = System.currentTimeMillis() + 45 * 60_000L
            )
        }
        return freshToken
    }

    // -------------------------------------------------------------------------
    // Method 2: Instant Google Drive Bridge (Personal Google Apps Script)
    // -------------------------------------------------------------------------

    suspend fun testAppsScriptBridge(scriptUrl: String): DriveTestResult = withContext(Dispatchers.IO) {
        val cleanUrl = scriptUrl.trim()
        if (!cleanUrl.startsWith("https://script.google.com/")) {
            return@withContext DriveTestResult(
                ok = false,
                message = "URL should start with https://script.google.com/macros/s/..."
            )
        }
        runCatching {
            val req = Request.Builder().url(cleanUrl).get().build()
            httpClient.newCall(req).execute().use { resp ->
                val bodyStr = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext DriveTestResult(
                        ok = false,
                        message = "HTTP ${resp.code}: Ensure deployment access is set to 'Anyone'."
                    )
                }
                val json = JSONObject(bodyStr)
                if (json.optBoolean("ok", false)) {
                    val email = json.optString("email", "Connected Google Drive")
                    val folder = json.optString("folderPath", repository.settings.value.driveFolderName)
                    val folderId = json.optString("folderId", "")
                    repository.updateSettings {
                        it.copy(
                            driveMode = DriveConnectionMode.APPS_SCRIPT_BRIDGE,
                            driveScriptUrl = cleanUrl,
                            driveAccountEmail = email,
                            driveFolderName = folder,
                            driveFolderId = folderId
                        )
                    }
                    DriveTestResult(
                        ok = true,
                        accountEmail = email,
                        folderPath = folder,
                        message = "Connected to Google Drive ($folder)"
                    )
                } else {
                    DriveTestResult(ok = false, message = json.optString("error", "Unexpected response"))
                }
            }
        }.getOrElse { err ->
            DriveTestResult(ok = false, message = "Connection failed: ${err.message}")
        }
    }

    private fun uploadViaAppsScript(recording: CallRecording, settings: AppSettings): DriveUploadResult {
        val file = File(recording.filePath)
        if (!file.exists()) error("Local audio file not found")
        val bytes = file.readBytes()
        val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)

        val payload = JSONObject().apply {
            put("fileName", recording.fileName)
            put("mimeType", recording.format.mimeType)
            put("folderPath", settings.driveFolderName.ifBlank { "Antigravity/CallVault" })
            put("description", buildDescription(recording))
            put("base64Data", base64)
        }

        val req = Request.Builder()
            .url(settings.driveScriptUrl.trim())
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("Drive Bridge HTTP ${resp.code}")
            }
            val json = JSONObject(bodyStr)
            if (!json.optBoolean("ok", false)) {
                error(json.optString("error", "Drive Bridge upload rejected"))
            }
            return DriveUploadResult(
                fileId = json.getString("fileId"),
                webViewLink = json.optString("webViewLink", "https://drive.google.com/file/d/${json.getString("fileId")}/view")
            )
        }
    }

    // -------------------------------------------------------------------------
    // Method 3: Direct Google Drive OAuth 2.0 PKCE + REST API v3
    // -------------------------------------------------------------------------

    fun launchOAuthSignIn(activityContext: Context, clientId: String) {
        val cleanClientId = clientId.trim()
        require(cleanClientId.isNotBlank()) { "Please enter your Google OAuth Client ID first." }

        val verifier = generateCodeVerifier()
        val challenge = generateCodeChallenge(verifier)
        prefs.edit()
            .putString("pkce_verifier", verifier)
            .putString("pending_client_id", cleanClientId)
            .apply()

        val authUri = Uri.parse("https://accounts.google.com/o/oauth2/v2/auth").buildUpon()
            .appendQueryParameter("client_id", cleanClientId)
            .appendQueryParameter("redirect_uri", OAUTH_REDIRECT_URI)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("scope", OAUTH_SCOPE)
            .appendQueryParameter("access_type", "offline")
            .appendQueryParameter("prompt", "consent")
            .appendQueryParameter("code_challenge", challenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .build()

        val customTabs = CustomTabsIntent.Builder().build()
        customTabs.launchUrl(activityContext, authUri)
    }

    suspend fun handleOAuthCallback(callbackUri: Uri): DriveTestResult = withContext(Dispatchers.IO) {
        val errorParam = callbackUri.getQueryParameter("error")
        if (!errorParam.isNullOrBlank()) {
            return@withContext DriveTestResult(ok = false, message = "Google Sign-In cancelled: $errorParam")
        }
        val code = callbackUri.getQueryParameter("code")
            ?: return@withContext DriveTestResult(ok = false, message = "Missing authorization code")

        val verifier = prefs.getString("pkce_verifier", "") ?: ""
        val clientId = prefs.getString("pending_client_id", repository.settings.value.driveOAuthClientId) ?: ""
        if (verifier.isBlank() || clientId.isBlank()) {
            return@withContext DriveTestResult(ok = false, message = "OAuth session expired — please try again")
        }

        runCatching {
            val form = FormBody.Builder()
                .add("client_id", clientId)
                .add("code", code)
                .add("code_verifier", verifier)
                .add("grant_type", "authorization_code")
                .add("redirect_uri", OAUTH_REDIRECT_URI)
                .build()
            val req = Request.Builder()
                .url("https://oauth2.googleapis.com/token")
                .post(form)
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext DriveTestResult(ok = false, message = "Token exchange failed (${resp.code}): $body")
                }
                val json = JSONObject(body)
                val accessToken = json.getString("access_token")
                val refreshToken = json.optString("refresh_token", repository.settings.value.driveRefreshToken)
                val expiresIn = json.optLong("expires_in", 3500L)
                val expiryMs = System.currentTimeMillis() + (expiresIn - 60L) * 1000L

                val email = fetchDriveUserEmail(accessToken)
                val folderPath = repository.settings.value.driveFolderName.ifBlank { "CallVault Recordings" }
                val folderId = ensureDriveFolderPath(accessToken, folderPath)

                repository.updateSettings {
                    it.copy(
                        driveMode = DriveConnectionMode.GOOGLE_OAUTH_PKCE,
                        driveOAuthClientId = clientId,
                        driveAccessToken = accessToken,
                        driveRefreshToken = refreshToken,
                        driveTokenExpiryMillis = expiryMs,
                        driveAccountEmail = email,
                        driveFolderId = folderId
                    )
                }
                DriveTestResult(
                    ok = true,
                    accountEmail = email,
                    folderPath = folderPath,
                    message = "Connected to Google Drive as $email"
                )
            }
        }.getOrElse { err ->
            DriveTestResult(ok = false, message = "OAuth error: ${err.message}")
        }
    }

    private fun getValidOAuthAccessToken(settings: AppSettings): String {
        val now = System.currentTimeMillis()
        if (settings.driveAccessToken.isNotBlank() && settings.driveTokenExpiryMillis > now) {
            return settings.driveAccessToken
        }
        if (settings.driveRefreshToken.isBlank() || settings.driveOAuthClientId.isBlank()) {
            error("Google Drive session expired — please reconnect")
        }
        val form = FormBody.Builder()
            .add("client_id", settings.driveOAuthClientId)
            .add("refresh_token", settings.driveRefreshToken)
            .add("grant_type", "refresh_token")
            .build()
        val req = Request.Builder()
            .url("https://oauth2.googleapis.com/token")
            .post(form)
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("Token refresh failed (${resp.code})")
            val json = JSONObject(body)
            val newAccess = json.getString("access_token")
            val expiresIn = json.optLong("expires_in", 3500L)
            val expiryMs = System.currentTimeMillis() + (expiresIn - 60L) * 1000L
            repository.updateSettings {
                it.copy(driveAccessToken = newAccess, driveTokenExpiryMillis = expiryMs)
            }
            return newAccess
        }
    }

    private fun fetchDriveUserEmail(accessToken: String): String {
        val req = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/about?fields=user(emailAddress,displayName)")
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()
        return runCatching {
            httpClient.newCall(req).execute().use { resp ->
                val json = JSONObject(resp.body?.string().orEmpty())
                val user = json.optJSONObject("user")
                user?.optString("emailAddress")?.takeIf { it.isNotBlank() } ?: "Google Drive Account"
            }
        }.getOrDefault("Google Drive Account")
    }

    private fun ensureDriveFolderPath(accessToken: String, folderPath: String): String {
        val segments = folderPath.split("/").map { it.trim() }.filter { it.isNotEmpty() }
        var parentId = "root"
        for (segment in segments) {
            parentId = findOrCreateDriveFolder(accessToken, segment, parentId)
        }
        return parentId
    }

    private fun findOrCreateDriveFolder(accessToken: String, name: String, parentId: String): String {
        val escapedName = name.replace("'", "\\'")
        val q = "mimeType='application/vnd.google-apps.folder' and name='$escapedName' and '$parentId' in parents and trashed=false"
        val queryUrl = Uri.parse("https://www.googleapis.com/drive/v3/files").buildUpon()
            .appendQueryParameter("q", q)
            .appendQueryParameter("fields", "files(id,name)")
            .build()
            .toString()

        val searchReq = Request.Builder()
            .url(queryUrl)
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()
        httpClient.newCall(searchReq).execute().use { resp ->
            if (shouldRetryDriveAuth(resp.code)) {
                throw DriveAuthExpiredException("Google Drive token expired (HTTP ${resp.code})")
            }
            if (resp.isSuccessful) {
                val files = JSONObject(resp.body?.string().orEmpty()).optJSONArray("files")
                if (files != null && files.length() > 0) {
                    return files.getJSONObject(0).getString("id")
                }
            }
        }

        val meta = JSONObject().apply {
            put("name", name)
            put("mimeType", "application/vnd.google-apps.folder")
            put("parents", JSONArray().put(parentId))
        }
        val createReq = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files?fields=id")
            .header("Authorization", "Bearer $accessToken")
            .post(meta.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        httpClient.newCall(createReq).execute().use { resp ->
            if (shouldRetryDriveAuth(resp.code)) {
                throw DriveAuthExpiredException("Google Drive token expired (HTTP ${resp.code})")
            }
            if (!resp.isSuccessful) error("Could not create Drive folder '$name' (${resp.code})")
            return JSONObject(resp.body?.string().orEmpty()).getString("id")
        }
    }

    private fun uploadWithBearerToken(
        recording: CallRecording,
        settings: AppSettings,
        accessToken: String,
        allowFolderRetry: Boolean = true
    ): DriveUploadResult {
        val file = File(recording.filePath)
        if (!file.exists()) error("Local audio file not found")
        val folderId = settings.driveFolderId.ifBlank {
            val resolved = ensureDriveFolderPath(
                accessToken,
                settings.driveFolderName.ifBlank { "CallVault Recordings" }
            )
            repository.updateSettings { it.copy(driveFolderId = resolved) }
            resolved
        }

        val metadataJson = JSONObject().apply {
            put("name", recording.fileName)
            put("parents", JSONArray().put(folderId))
            put("description", buildDescription(recording))
        }

        val multipartBody = MultipartBody.Builder()
            .setType("multipart/related".toMediaType())
            .addPart(
                metadataJson.toString().toRequestBody("application/json; charset=UTF-8".toMediaType())
            )
            .addPart(
                file.asRequestBody(recording.format.mimeType.toMediaType())
            )
            .build()

        val req = Request.Builder()
            .url("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id,webViewLink")
            .header("Authorization", "Bearer $accessToken")
            .post(multipartBody)
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (shouldRetryDriveAuth(resp.code)) {
                throw DriveAuthExpiredException("Google Drive API HTTP 401")
            }
            if (resp.code == 404 && allowFolderRetry && settings.driveFolderId.isNotBlank()) {
                repository.updateSettings { it.copy(driveFolderId = "") }
                val freshSettings = repository.settings.value
                return uploadWithBearerToken(recording, freshSettings, accessToken, allowFolderRetry = false)
            }
            if (!resp.isSuccessful) {
                error("Google Drive API HTTP ${resp.code}: ${body.take(180)}")
            }
            val json = JSONObject(body)
            val id = json.getString("id")
            val link = json.optString("webViewLink", "https://drive.google.com/file/d/$id/view")
            return DriveUploadResult(fileId = id, webViewLink = link)
        }
    }

    // -------------------------------------------------------------------------
    // Method 4: Universal Sync Folder (Android SAF — OneDrive / Dropbox / MEGA / SD)
    // -------------------------------------------------------------------------

    suspend fun connectSyncFolder(treeUri: Uri): DriveTestResult = withContext(Dispatchers.IO) {
        runCatching {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            runCatching { context.contentResolver.takePersistableUriPermission(treeUri, flags) }

            val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val label = formatSyncFolderDisplayName(treeDocId)

            repository.updateSettings {
                it.copy(
                    driveMode = DriveConnectionMode.SYNC_FOLDER,
                    syncFolderUri = treeUri.toString(),
                    syncFolderLabel = label,
                    driveAccountEmail = label
                )
            }
            DriveTestResult(
                ok = true,
                accountEmail = label,
                folderPath = label,
                message = "Connected Sync Folder: $label — every finished call will auto-copy here."
            )
        }.getOrElse { err ->
            DriveTestResult(ok = false, message = "Could not access selected folder: ${err.message}")
        }
    }

    private fun uploadToSyncFolder(recording: CallRecording, settings: AppSettings): DriveUploadResult {
        val file = File(recording.filePath)
        if (!file.exists()) error("Local audio file not found")
        val uriStr = settings.syncFolderUri.trim()
        if (uriStr.isBlank()) error("Sync Folder is not configured")

        val treeUri = Uri.parse(uriStr)
        val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)

        val createdUri = DocumentsContract.createDocument(
            context.contentResolver,
            parentDocUri,
            recording.format.mimeType,
            recording.fileName
        ) ?: error("Could not create file in Sync Folder — re-select the folder in Cloud tab")

        context.contentResolver.openOutputStream(createdUri, "w")?.use { out ->
            file.inputStream().use { input ->
                input.copyTo(out, bufferSize = 64 * 1024)
            }
            out.flush()
        } ?: error("Could not open Sync Folder file for writing")

        return DriveUploadResult(
            fileId = createdUri.toString(),
            webViewLink = ""
        )
    }

    // -------------------------------------------------------------------------
    // Method 5: WebDAV Cloud (Nextcloud / pCloud / Koofr / Box / Yandex / Synology NAS)
    // -------------------------------------------------------------------------

    suspend fun testWebDavConnection(
        serverUrl: String,
        username: String,
        password: String,
        folderName: String
    ): DriveTestResult = withContext(Dispatchers.IO) {
        val cleanUrl = serverUrl.trim().trimEnd('/')
        if (!cleanUrl.startsWith("https://") && !cleanUrl.startsWith("http://")) {
            return@withContext DriveTestResult(
                ok = false,
                message = "WebDAV URL must start with https:// or http://"
            )
        }
        val cleanUser = username.trim()
        val cleanFolder = folderName.trim()
        val authHeader = if (cleanUser.isNotBlank() || password.isNotBlank()) {
            Credentials.basic(cleanUser, password)
        } else {
            null
        }

        runCatching {
            // Verify server reachability & credentials via OPTIONS (fallback PROPFIND)
            val optionsReq = Request.Builder()
                .url(cleanUrl)
                .apply { if (authHeader != null) header("Authorization", authHeader) }
                .method("OPTIONS", null)
                .build()
            val okAuth = httpClient.newCall(optionsReq).execute().use { resp ->
                when (resp.code) {
                    in 200..299, 207 -> true
                    401, 403 -> error("Authentication failed (HTTP ${resp.code}) — check username / app password")
                    else -> {
                        val propReq = Request.Builder()
                            .url(cleanUrl)
                            .apply { if (authHeader != null) header("Authorization", authHeader) }
                            .header("Depth", "0")
                            .method("PROPFIND", "".toRequestBody("application/xml".toMediaType()))
                            .build()
                        httpClient.newCall(propReq).execute().use { pResp ->
                            if (pResp.code in 200..299 || pResp.code == 207) true
                            else error("WebDAV server returned HTTP ${pResp.code}")
                        }
                    }
                }
            }
            if (!okAuth) error("WebDAV connection failed")

            if (cleanFolder.isNotBlank()) {
                ensureWebDavFolders(cleanUrl, cleanFolder, authHeader)
            }

            val hostLabel = runCatching { Uri.parse(cleanUrl).host.orEmpty() }.getOrDefault(cleanUrl)
            val displayAccount = if (cleanUser.isNotBlank()) "$cleanUser @ $hostLabel" else hostLabel

            repository.updateSettings {
                it.copy(
                    driveMode = DriveConnectionMode.WEBDAV_CLOUD,
                    webDavUrl = cleanUrl,
                    webDavUsername = cleanUser,
                    webDavPassword = password,
                    driveFolderName = cleanFolder.ifBlank { it.driveFolderName },
                    driveAccountEmail = displayAccount
                )
            }
            DriveTestResult(
                ok = true,
                accountEmail = displayAccount,
                folderPath = cleanFolder,
                message = "Connected to WebDAV Cloud ($displayAccount)"
            )
        }.getOrElse { err ->
            DriveTestResult(ok = false, message = "WebDAV error: ${err.message}")
        }
    }

    private fun ensureWebDavFolders(baseUrl: String, folderPath: String, authHeader: String?) {
        val segments = folderPath.split("/").map { it.trim() }.filter { it.isNotEmpty() }
        var running = baseUrl.trimEnd('/')
        for (seg in segments) {
            running = "$running/${encodePathSegment(seg)}"
            val mkcol = Request.Builder()
                .url(running)
                .apply { if (authHeader != null) header("Authorization", authHeader) }
                .method("MKCOL", ByteArray(0).toRequestBody(null))
                .build()
            runCatching { httpClient.newCall(mkcol).execute().close() }
        }
    }

    private fun uploadViaWebDav(recording: CallRecording, settings: AppSettings): DriveUploadResult {
        val file = File(recording.filePath)
        if (!file.exists()) error("Local audio file not found")
        val baseUrl = settings.webDavUrl.trim().trimEnd('/')
        if (baseUrl.isBlank()) error("WebDAV URL not configured")

        val authHeader = if (settings.webDavUsername.isNotBlank() || settings.webDavPassword.isNotBlank()) {
            Credentials.basic(settings.webDavUsername, settings.webDavPassword)
        } else {
            null
        }
        val folder = settings.driveFolderName.trim()
        if (folder.isNotBlank()) {
            ensureWebDavFolders(baseUrl, folder, authHeader)
        }

        val targetUrl = buildWebDavTargetUrl(baseUrl, folder, recording.fileName)
        val req = Request.Builder()
            .url(targetUrl)
            .apply { if (authHeader != null) header("Authorization", authHeader) }
            .put(file.asRequestBody(recording.format.mimeType.toMediaType()))
            .build()

        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful && resp.code != 201 && resp.code != 204) {
                error("WebDAV upload HTTP ${resp.code}")
            }
        }
        return DriveUploadResult(
            fileId = targetUrl,
            webViewLink = targetUrl
        )
    }

    // -------------------------------------------------------------------------
    // Method 6: Telegram Private Cloud (Unlimited Free Backup via Personal Bot)
    // -------------------------------------------------------------------------

    suspend fun detectTelegramChatId(botToken: String): Result<Pair<String, String>> = withContext(Dispatchers.IO) {
        val cleanToken = botToken.trim()
        if (cleanToken.isBlank() || !cleanToken.contains(':')) {
            return@withContext Result.failure(IllegalArgumentException("Paste your Telegram Bot Token from @BotFather first."))
        }
        runCatching {
            val req = Request.Builder()
                .url("https://api.telegram.org/bot$cleanToken/getUpdates?limit=20")
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("Telegram API HTTP ${resp.code} — verify your Bot Token")
                parseTelegramChatFromUpdatesJson(body)
                    ?: error("No messages found yet — open your bot in Telegram, send 'hi' (or post in your private channel), then tap Auto-Detect again.")
            }
        }
    }

    suspend fun testTelegramConnection(botToken: String, chatId: String): DriveTestResult = withContext(Dispatchers.IO) {
        val cleanToken = botToken.trim()
        val cleanChatId = chatId.trim()
        if (cleanToken.isBlank() || !cleanToken.contains(':')) {
            return@withContext DriveTestResult(ok = false, message = "Enter a valid Bot Token from @BotFather.")
        }
        if (cleanChatId.isBlank()) {
            return@withContext DriveTestResult(ok = false, message = "Enter your Chat ID or tap Auto-Detect Chat ID.")
        }

        runCatching {
            val meReq = Request.Builder()
                .url("https://api.telegram.org/bot$cleanToken/getMe")
                .get()
                .build()
            val botUsername = httpClient.newCall(meReq).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                val json = JSONObject(body)
                if (!resp.isSuccessful || !json.optBoolean("ok", false)) {
                    error("Invalid Bot Token: ${json.optString("description", "HTTP ${resp.code}")}")
                }
                json.getJSONObject("result").optString("username", "CallVaultBot")
            }

            val chatReq = Request.Builder()
                .url("https://api.telegram.org/bot$cleanToken/getChat?chat_id=${URLEncoder.encode(cleanChatId, "UTF-8")}")
                .get()
                .build()
            val chatName = httpClient.newCall(chatReq).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                val json = JSONObject(body)
                if (!resp.isSuccessful || !json.optBoolean("ok", false)) {
                    error("Cannot reach Chat ID ($cleanChatId): ${json.optString("description", "Send a message to your bot first")}")
                }
                val r = json.getJSONObject("result")
                r.optString("title").ifBlank {
                    listOf(r.optString("first_name"), r.optString("last_name"))
                        .filter { it.isNotBlank() }
                        .joinToString(" ")
                        .ifBlank { cleanChatId }
                }
            }

            val label = "@$botUsername → $chatName"
            repository.updateSettings {
                it.copy(
                    driveMode = DriveConnectionMode.TELEGRAM_CLOUD,
                    telegramBotToken = cleanToken,
                    telegramChatId = cleanChatId,
                    driveAccountEmail = label
                )
            }
            DriveTestResult(
                ok = true,
                accountEmail = label,
                folderPath = chatName,
                message = "Connected Telegram Cloud ($label)"
            )
        }.getOrElse { err ->
            DriveTestResult(ok = false, message = "Telegram error: ${err.message}")
        }
    }

    private fun uploadViaTelegram(recording: CallRecording, settings: AppSettings): DriveUploadResult {
        val file = File(recording.filePath)
        if (!file.exists()) error("Local audio file not found")
        val token = settings.telegramBotToken.trim()
        val chatId = settings.telegramChatId.trim()
        if (token.isBlank() || chatId.isBlank()) error("Telegram Cloud is not configured")

        // Telegram Bot API limit is 50 MB per uploaded file
        if (file.length() > 49L * 1024L * 1024L) {
            error("File exceeds Telegram's 50 MB bot limit — switch Audio Format to M4A (AAC) in Settings or use Sync Folder / Google Drive for very long calls")
        }

        val durationSec = (recording.durationMillis / 1000L).coerceAtLeast(1L)
        val caption = buildDescription(recording).take(1000)

        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("chat_id", chatId)
            .addFormDataPart("title", "${recording.contactName} (${recording.source.displayName})")
            .addFormDataPart("performer", "CallVault")
            .addFormDataPart("duration", durationSec.toString())
            .addFormDataPart("caption", caption)
            .addFormDataPart(
                "audio",
                recording.fileName,
                file.asRequestBody(recording.format.mimeType.toMediaType())
            )
            .build()

        val req = Request.Builder()
            .url("https://api.telegram.org/bot$token/sendAudio")
            .post(multipart)
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            val json = runCatching { JSONObject(body) }.getOrNull()
            if (!resp.isSuccessful || json?.optBoolean("ok", false) != true) {
                error("Telegram upload failed: ${json?.optString("description") ?: "HTTP ${resp.code}"}")
            }
            val msgId = json.optJSONObject("result")?.optLong("message_id", 0L) ?: 0L
            return DriveUploadResult(
                fileId = "tg:$chatId:$msgId",
                webViewLink = ""
            )
        }
    }

    // -------------------------------------------------------------------------
    // Unified Upload Dispatcher
    // -------------------------------------------------------------------------

    suspend fun uploadRecording(recording: CallRecording): DriveUploadResult = withContext(Dispatchers.IO) {
        val normalized = repository.syncLocalFileName(recording.id) ?: recording
        val canonicalName = normalized.buildCanonicalFileName()
        val ready = if (normalized.fileName == canonicalName) normalized else normalized.copy(fileName = canonicalName)
        val settings = repository.settings.value
        val result = when (settings.driveMode) {
            DriveConnectionMode.GOOGLE_PLAY_SIGNIN -> {
                val token = getFreshNativeAccessToken(settings, forceRefresh = false)
                try {
                    uploadWithBearerToken(ready, settings, token)
                } catch (_: DriveAuthExpiredException) {
                    val freshToken = getFreshNativeAccessToken(repository.settings.value, forceRefresh = true)
                    uploadWithBearerToken(ready, repository.settings.value, freshToken)
                }
            }
            DriveConnectionMode.APPS_SCRIPT_BRIDGE -> uploadViaAppsScript(ready, settings)
            DriveConnectionMode.GOOGLE_OAUTH_PKCE -> {
                val token = getValidOAuthAccessToken(settings)
                try {
                    uploadWithBearerToken(ready, settings, token)
                } catch (_: DriveAuthExpiredException) {
                    repository.updateSettings { it.copy(driveAccessToken = "", driveTokenExpiryMillis = 0L) }
                    val freshToken = getValidOAuthAccessToken(repository.settings.value)
                    uploadWithBearerToken(ready, repository.settings.value, freshToken)
                }
            }
            DriveConnectionMode.SYNC_FOLDER -> uploadToSyncFolder(ready, settings)
            DriveConnectionMode.WEBDAV_CLOUD -> uploadViaWebDav(ready, settings)
            DriveConnectionMode.TELEGRAM_CLOUD -> uploadViaTelegram(ready, settings)
            DriveConnectionMode.NONE -> error("Cloud Backup is not connected")
        }
        if (result.fileId.isNotBlank() &&
            (settings.driveMode == DriveConnectionMode.GOOGLE_PLAY_SIGNIN || settings.driveMode == DriveConnectionMode.GOOGLE_OAUTH_PKCE)
        ) {
            prefs.edit().putString("drive_name_${result.fileId}", ready.fileName).apply()
        }
        result
    }

    fun hasPendingCloudRenames(): Boolean {
        val settings = repository.settings.value
        val supportsDrivePatch = settings.driveMode == DriveConnectionMode.GOOGLE_PLAY_SIGNIN ||
            settings.driveMode == DriveConnectionMode.GOOGLE_OAUTH_PKCE
        if (!supportsDrivePatch || !settings.isDriveConnected) return false
        return repository.recordings.value.any { rec ->
            val fileId = rec.driveFileId
            !fileId.isNullOrBlank() && prefs.getString("drive_name_$fileId", null) != rec.buildCanonicalFileName()
        }
    }

    /**
     * One-time / idempotent pass that enriches missing phone numbers from Contacts, renames local
     * recordings on disk to date-first canonical filenames, and PATCHes already-uploaded Google Drive
     * file names in place (no re-uploading of audio bytes).
     */
    suspend fun normalizeAndRenameExistingRecordings(): Pair<Int, Int> = withContext(Dispatchers.IO) {
        var localRenamed = 0
        var driveRenamed = 0
        val snapshot = repository.recordings.value

        // Step 1: Enrich missing phone numbers from Contacts & rename local files on disk
        for (rec in snapshot) {
            var current = rec
            if (current.phoneNumber.isBlank() && current.contactName.isNotBlank()) {
                val matched = com.chouaibe.callvault.service.ContactLookup.resolvePhoneNumberByName(
                    context,
                    current.contactName
                )
                if (matched.isNotBlank()) {
                    repository.updateRecording(current.id) { it.copy(phoneNumber = matched) }
                    current = repository.getRecordingById(current.id) ?: current
                }
            }
            val desired = current.buildCanonicalFileName()
            if (current.fileName != desired) {
                val synced = repository.syncLocalFileName(current.id)
                if (synced != null && synced.fileName != current.fileName) {
                    localRenamed++
                }
            }
        }

        // Step 2: Patch already-uploaded Google Drive filenames in place (metadata only!)
        val settings = repository.settings.value
        val supportsDrivePatch = settings.driveMode == DriveConnectionMode.GOOGLE_PLAY_SIGNIN ||
            settings.driveMode == DriveConnectionMode.GOOGLE_OAUTH_PKCE
        if (supportsDrivePatch && settings.isDriveConnected) {
            val token = runCatching {
                when (settings.driveMode) {
                    DriveConnectionMode.GOOGLE_PLAY_SIGNIN -> getFreshNativeAccessToken(settings)
                    DriveConnectionMode.GOOGLE_OAUTH_PKCE -> getValidOAuthAccessToken(settings)
                    else -> ""
                }
            }.getOrDefault("")

            if (token.isNotBlank()) {
                val updatedList = repository.recordings.value
                for (rec in updatedList) {
                    val fileId = rec.driveFileId ?: continue
                    val desired = rec.buildCanonicalFileName()
                    if (prefs.getString("drive_name_$fileId", null) == desired) continue
                    val ok = patchDriveFileName(fileId, desired, token)
                    if (ok) {
                        prefs.edit().putString("drive_name_$fileId", desired).apply()
                        driveRenamed++
                    }
                }
            }
        }
        localRenamed to driveRenamed
    }

    suspend fun renameCloudRecordingIfSupported(recording: CallRecording): Boolean = withContext(Dispatchers.IO) {
        val fileId = recording.driveFileId ?: return@withContext false
        val settings = repository.settings.value
        val token = runCatching {
            when (settings.driveMode) {
                DriveConnectionMode.GOOGLE_PLAY_SIGNIN -> getFreshNativeAccessToken(settings)
                DriveConnectionMode.GOOGLE_OAUTH_PKCE -> getValidOAuthAccessToken(settings)
                else -> ""
            }
        }.getOrDefault("")
        if (token.isBlank()) return@withContext false
        val desired = recording.buildCanonicalFileName()
        val ok = patchDriveFileName(fileId, desired, token)
        if (ok) {
            prefs.edit().putString("drive_name_$fileId", desired).apply()
        }
        ok
    }

    private fun patchDriveFileName(fileId: String, newName: String, accessToken: String): Boolean {
        val payload = JSONObject().apply { put("name", newName) }
        val req = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files/${URLEncoder.encode(fileId, "UTF-8")}")
            .header("Authorization", "Bearer $accessToken")
            .patch(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        return runCatching {
            httpClient.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    fun disconnect() {
        repository.updateSettings {
            it.copy(
                driveMode = DriveConnectionMode.NONE,
                driveAccountEmail = "",
                driveAccessToken = "",
                driveRefreshToken = "",
                driveTokenExpiryMillis = 0L,
                driveFolderId = "",
                syncFolderUri = "",
                syncFolderLabel = ""
            )
        }
    }

    private fun buildDescription(recording: CallRecording): String = buildString {
        append("Recorded by CallVault | ")
        append("Source: ${recording.source.displayName} | ")
        append("Direction: ${recording.direction.label} | ")
        append("Contact: ${recording.contactName}")
        if (recording.phoneNumber.isNotBlank()) append(" (${recording.phoneNumber})")
        if (recording.notes.isNotBlank()) append(" | Notes: ${recording.notes}")
    }

    private fun generateCodeVerifier(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun generateCodeChallenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        return Base64.encodeToString(digest, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }
}
