package com.chouaibe.callvault.cloud

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import androidx.browser.customtabs.CustomTabsIntent
import com.chouaibe.callvault.data.RecordingRepository
import com.chouaibe.callvault.model.AppSettings
import com.chouaibe.callvault.model.CallRecording
import com.chouaibe.callvault.model.DriveConnectionMode
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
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
    }

    // -------------------------------------------------------------------------
    // Method 1 (Primary): Native 1-Tap Google Account Sign-In (Play Services)
    // Uses AuthorizationClient — zero Client ID or script pasting in-app!
    // -------------------------------------------------------------------------

    private fun buildNativeAuthRequest(): AuthorizationRequest =
        AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope(DRIVE_FILE_SCOPE)))
            .build()

    suspend fun requestNativeGoogleDriveAuth(activityContext: Context): NativeGoogleAuthOutcome =
        withContext(Dispatchers.IO) {
            try {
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
                driveTokenExpiryMillis = System.currentTimeMillis() + 50 * 60_000L,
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

    private suspend fun getFreshNativeAccessToken(settings: AppSettings): String {
        val now = System.currentTimeMillis()
        if (settings.driveAccessToken.isNotBlank() && settings.driveTokenExpiryMillis > now) {
            return settings.driveAccessToken
        }
        val authResult = Identity.getAuthorizationClient(context)
            .authorize(buildNativeAuthRequest())
            .await()
        if (authResult.hasResolution() || authResult.accessToken.isNullOrBlank()) {
            error("Google Drive permission expired — open Cloud tab and tap Sign in with Google")
        }
        val freshToken = authResult.accessToken!!
        repository.updateSettings {
            it.copy(
                driveAccessToken = freshToken,
                driveTokenExpiryMillis = System.currentTimeMillis() + 50 * 60_000L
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
            if (!resp.isSuccessful) error("Could not create Drive folder '$name' (${resp.code})")
            return JSONObject(resp.body?.string().orEmpty()).getString("id")
        }
    }

    private fun uploadWithBearerToken(
        recording: CallRecording,
        settings: AppSettings,
        accessToken: String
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
            if (!resp.isSuccessful) {
                error("Google Drive API HTTP ${resp.code}: $body")
            }
            val json = JSONObject(body)
            val id = json.getString("id")
            val link = json.optString("webViewLink", "https://drive.google.com/file/d/$id/view")
            return DriveUploadResult(fileId = id, webViewLink = link)
        }
    }

    // -------------------------------------------------------------------------
    // Unified Upload Dispatcher
    // -------------------------------------------------------------------------

    suspend fun uploadRecording(recording: CallRecording): DriveUploadResult = withContext(Dispatchers.IO) {
        val settings = repository.settings.value
        when (settings.driveMode) {
            DriveConnectionMode.GOOGLE_PLAY_SIGNIN -> {
                val token = getFreshNativeAccessToken(settings)
                uploadWithBearerToken(recording, settings, token)
            }
            DriveConnectionMode.APPS_SCRIPT_BRIDGE -> uploadViaAppsScript(recording, settings)
            DriveConnectionMode.GOOGLE_OAUTH_PKCE -> {
                val token = getValidOAuthAccessToken(settings)
                uploadWithBearerToken(recording, settings, token)
            }
            DriveConnectionMode.NONE -> error("Google Drive is not connected")
        }
    }

    fun disconnect() {
        repository.updateSettings {
            it.copy(
                driveMode = DriveConnectionMode.NONE,
                driveAccountEmail = "",
                driveAccessToken = "",
                driveRefreshToken = "",
                driveTokenExpiryMillis = 0L,
                driveFolderId = ""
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
