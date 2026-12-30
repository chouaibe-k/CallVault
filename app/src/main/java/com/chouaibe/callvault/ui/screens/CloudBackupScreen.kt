package com.chouaibe.callvault.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.chouaibe.callvault.cloud.GoogleDriveSyncManager
import com.chouaibe.callvault.model.DriveConnectionMode
import com.chouaibe.callvault.model.SyncStatus
import com.chouaibe.callvault.share.ShareHelper
import com.chouaibe.callvault.ui.CallVaultViewModel
import com.chouaibe.callvault.ui.FormatUtils
import com.chouaibe.callvault.ui.theme.AmberWarning
import com.chouaibe.callvault.ui.theme.BorderSubtle
import com.chouaibe.callvault.ui.theme.CrimsonRecord
import com.chouaibe.callvault.ui.theme.EmeraldBright
import com.chouaibe.callvault.ui.theme.EmeraldContainer
import com.chouaibe.callvault.ui.theme.EmeraldPrimary
import com.chouaibe.callvault.ui.theme.ObsidianCard
import com.chouaibe.callvault.ui.theme.SkyCloud
import com.chouaibe.callvault.ui.theme.TextPrimary
import com.chouaibe.callvault.ui.theme.TextSecondary

@Composable
fun CloudBackupScreen(viewModel: CallVaultViewModel) {
    val context = LocalContext.current
    val settings by viewModel.settings.collectAsState()
    val recordings by viewModel.recordings.collectAsState()
    val driveMessage by viewModel.driveStatusMessage.collectAsState()
    val testing by viewModel.driveTesting.collectAsState()
    val needsConsoleHelp by viewModel.needsConsoleRegistrationHelp.collectAsState()

    // 0 = Google Drive, 1 = Sync Folder (OneDrive/Dropbox/SD), 2 = WebDAV, 3 = Telegram Cloud
    var selectedProvider by remember(settings.driveMode) {
        mutableIntStateOf(
            when (settings.driveMode) {
                DriveConnectionMode.SYNC_FOLDER -> 1
                DriveConnectionMode.WEBDAV_CLOUD -> 2
                DriveConnectionMode.TELEGRAM_CLOUD -> 3
                else -> 0
            }
        )
    }

    var showGoogleAdvanced by remember { mutableStateOf(false) }
    var googleAltMethod by remember { mutableIntStateOf(0) } // 0 = Apps Script, 1 = Custom OAuth PKCE

    var folderInput by remember(settings.driveFolderName) { mutableStateOf(settings.driveFolderName) }
    var scriptUrlInput by remember(settings.driveScriptUrl) { mutableStateOf(settings.driveScriptUrl) }
    var oauthClientIdInput by remember(settings.driveOAuthClientId) { mutableStateOf(settings.driveOAuthClientId) }

    var webDavUrlInput by remember(settings.webDavUrl) { mutableStateOf(settings.webDavUrl) }
    var webDavUserInput by remember(settings.webDavUsername) { mutableStateOf(settings.webDavUsername) }
    var webDavPassInput by remember(settings.webDavPassword) { mutableStateOf(settings.webDavPassword) }

    var telegramTokenInput by remember(settings.telegramBotToken) { mutableStateOf(settings.telegramBotToken) }
    var telegramChatIdInput by remember(settings.telegramChatId) { mutableStateOf(settings.telegramChatId) }

    val consentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        viewModel.handleNativeGoogleConsentResult(context, result.data)
    }

    val folderPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            viewModel.connectSyncFolder(treeUri)
        }
    }

    val syncedCount = recordings.count { it.syncStatus == SyncStatus.SYNCED }
    val pendingCount = recordings.count { it.syncStatus != SyncStatus.SYNCED }
    val totalSyncedBytes = recordings.filter { it.syncStatus == SyncStatus.SYNCED }.sumOf { it.fileSizeBytes }

    val providerTabs = listOf(
        0 to "Google Drive",
        1 to "Sync Folder",
        2 to "WebDAV",
        3 to "Telegram"
    )

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Active Cloud Connection Summary Card
        item {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = if (settings.isDriveConnected) Color(0xFF0D262B) else ObsidianCard
                ),
                border = BorderStroke(
                    1.dp,
                    if (settings.isDriveConnected) SkyCloud.copy(alpha = 0.65f) else EmeraldPrimary.copy(alpha = 0.55f)
                ),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            if (settings.isDriveConnected) Icons.Default.CloudDone else Icons.Default.CloudUpload,
                            contentDescription = null,
                            tint = if (settings.isDriveConnected) SkyCloud else EmeraldBright,
                            modifier = Modifier.size(32.dp)
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                if (settings.isDriveConnected) {
                                    "${settings.driveMode.displayName} Connected"
                                } else {
                                    "Universal Cloud Backup"
                                },
                                color = TextPrimary,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                if (settings.isDriveConnected) {
                                    val target = settings.driveAccountEmail.ifBlank { settings.syncFolderLabel }
                                    if (settings.driveMode == DriveConnectionMode.SYNC_FOLDER || settings.driveMode == DriveConnectionMode.TELEGRAM_CLOUD) {
                                        target.ifBlank { settings.driveMode.displayName }
                                    } else {
                                        "$target • ${settings.driveFolderName}"
                                    }
                                } else {
                                    "Choose Google Drive, Sync Folder (OneDrive / Dropbox / SD), WebDAV, or Telegram."
                                },
                                color = TextSecondary,
                                fontSize = 12.sp
                            )
                        }
                    }

                    Spacer(Modifier.height(12.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        StatTile("Backed Up", "$syncedCount calls", EmeraldBright, Modifier.weight(1f))
                        StatTile("Pending", "$pendingCount calls", SkyCloud, Modifier.weight(1f))
                        StatTile("Cloud Size", FormatUtils.formatSize(totalSyncedBytes), TextPrimary, Modifier.weight(1f))
                    }

                    if (settings.isDriveConnected) {
                        val failedRecordings = recordings.filter { it.syncStatus == SyncStatus.FAILED }
                        val latestError = failedRecordings.firstOrNull { !it.lastSyncError.isNullOrBlank() }?.lastSyncError
                        if (failedRecordings.isNotEmpty() && !latestError.isNullOrBlank()) {
                            Spacer(Modifier.height(10.dp))
                            Surface(
                                color = Color(0xFF2B1215),
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, CrimsonRecord.copy(alpha = 0.5f)),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        "${failedRecordings.size} backup${if (failedRecordings.size == 1) "" else "s"} failed: $latestError",
                                        color = Color(0xFFFCA5A5),
                                        fontSize = 11.sp,
                                        lineHeight = 15.sp
                                    )
                                    if (settings.driveMode == DriveConnectionMode.GOOGLE_PLAY_SIGNIN) {
                                        OutlinedButton(
                                            onClick = {
                                                viewModel.beginNativeGoogleSignIn(context, folderInput) { pendingIntent ->
                                                    consentLauncher.launch(
                                                        IntentSenderRequest.Builder(pendingIntent.intentSender).build()
                                                    )
                                                }
                                            },
                                            enabled = !testing,
                                            border = BorderStroke(1.dp, SkyCloud),
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Text(
                                                if (testing) "Refreshing Google Sign-In…" else "Refresh Google Sign-In & Retry",
                                                color = SkyCloud,
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        Spacer(Modifier.height(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(
                                onClick = { viewModel.syncAllPendingToDrive() },
                                colors = ButtonDefaults.buttonColors(containerColor = SkyCloud),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.Sync, contentDescription = null, tint = Color(0xFF042230), modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Sync Pending ($pendingCount)", color = Color(0xFF042230), fontWeight = FontWeight.Bold)
                            }
                            OutlinedButton(
                                onClick = { viewModel.disconnectDrive() },
                                border = BorderStroke(1.dp, CrimsonRecord.copy(alpha = 0.6f))
                            ) {
                                Text("Disconnect", color = CrimsonRecord)
                            }
                        }
                    }
                }
            }
        }

        // Status Feedback Banner
        if (!driveMessage.isNullOrBlank()) {
            item {
                Surface(
                    color = if (needsConsoleHelp) Color(0xFF241B10) else EmeraldContainer,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(
                        1.dp,
                        if (needsConsoleHelp) AmberWarning.copy(alpha = 0.6f) else EmeraldPrimary.copy(alpha = 0.5f)
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(driveMessage.orEmpty(), color = TextPrimary, fontSize = 12.sp, modifier = Modifier.weight(1f))
                            TextButton(onClick = { viewModel.clearDriveMessage() }) {
                                Text("OK", color = EmeraldBright)
                            }
                        }
                        if (needsConsoleHelp) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = {
                                        ShareHelper.copyToClipboard(
                                            context,
                                            "CallVault SHA-1",
                                            GoogleDriveSyncManager.RELEASE_SHA1,
                                            "SHA-1 copied!"
                                        )
                                    },
                                    modifier = Modifier.weight(1f),
                                    border = BorderStroke(1.dp, AmberWarning)
                                ) {
                                    Icon(Icons.Default.ContentCopy, contentDescription = null, tint = AmberWarning, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Copy SHA-1", color = AmberWarning, fontSize = 12.sp)
                                }
                                OutlinedButton(
                                    onClick = {
                                        ShareHelper.openUrl(context, "https://console.cloud.google.com/auth/clients/create")
                                    },
                                    modifier = Modifier.weight(1f),
                                    border = BorderStroke(1.dp, SkyCloud)
                                ) {
                                    Icon(Icons.Default.OpenInBrowser, contentDescription = null, tint = SkyCloud, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Open Console", color = SkyCloud, fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }
            }
        }

        // Provider Selector & Setup Cards (hidden automatically once connected)
        if (!settings.isDriveConnected) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "Choose Backup Destination",
                    color = TextSecondary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(providerTabs.size) { idx ->
                        val (id, label) = providerTabs[idx]
                        val selected = selectedProvider == id
                        FilterChip(
                            selected = selected,
                            onClick = { selectedProvider = id },
                            label = {
                                Text(
                                    label,
                                    fontSize = 12.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                                )
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = EmeraldContainer,
                                selectedLabelColor = EmeraldBright,
                                containerColor = ObsidianCard,
                                labelColor = TextSecondary
                            ),
                            border = FilterChipDefaults.filterChipBorder(
                                enabled = true,
                                selected = selected,
                                borderColor = BorderSubtle,
                                selectedBorderColor = EmeraldPrimary
                            )
                        )
                    }
                }
            }
        }

        // Selected Provider Setup Card
        item {
            when (selectedProvider) {
                0 -> {
                    // Google Drive Setup
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = ObsidianCard),
                            border = BorderStroke(1.dp, BorderSubtle),
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("Google Drive (1-Tap Gmail Sign-In)", color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                                Text(
                                    "Sign in with your Gmail account to back up recordings automatically into your private Google Drive folder.",
                                    color = TextSecondary,
                                    fontSize = 12.sp
                                )
                                Button(
                                    onClick = {
                                        viewModel.beginNativeGoogleSignIn(context, folderInput) { pendingIntent ->
                                            consentLauncher.launch(
                                                IntentSenderRequest.Builder(pendingIntent.intentSender).build()
                                            )
                                        }
                                    },
                                    enabled = !testing,
                                    colors = ButtonDefaults.buttonColors(containerColor = Color.White),
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(46.dp)
                                ) {
                                    if (testing) {
                                        CircularProgressIndicator(
                                            color = Color(0xFF0F172A),
                                            modifier = Modifier.size(18.dp),
                                            strokeWidth = 2.dp
                                        )
                                        Spacer(Modifier.width(10.dp))
                                        Text("Connecting to Google…", color = Color(0xFF0F172A), fontWeight = FontWeight.Bold)
                                    } else {
                                        Icon(Icons.Default.AccountCircle, contentDescription = null, tint = Color(0xFF1A73E8))
                                        Spacer(Modifier.width(10.dp))
                                        Text("Sign in with Google", color = Color(0xFF0F172A), fontWeight = FontWeight.Bold, fontSize = 14.sp)
                                    }
                                }
                            }
                        }

                        // Collapsible Apps Script Bridge / Custom OAuth PKCE
                        Surface(
                            onClick = { showGoogleAdvanced = !showGoogleAdvanced },
                            color = ObsidianCard,
                            shape = RoundedCornerShape(14.dp),
                            border = BorderStroke(1.dp, BorderSubtle),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("Alternative Google Drive Setup", color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                    Text("Apps Script Bridge (no Cloud Console) or Custom OAuth Client ID", color = TextSecondary, fontSize = 11.sp)
                                }
                                Icon(
                                    if (showGoogleAdvanced) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                    contentDescription = null,
                                    tint = TextSecondary
                                )
                            }
                        }

                        AnimatedVisibility(visible = showGoogleAdvanced) {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    FilterChip(
                                        selected = googleAltMethod == 0,
                                        onClick = { googleAltMethod = 0 },
                                        label = { Text("Apps Script Bridge", fontSize = 12.sp) },
                                        colors = FilterChipDefaults.filterChipColors(
                                            selectedContainerColor = EmeraldContainer,
                                            selectedLabelColor = EmeraldBright
                                        )
                                    )
                                    FilterChip(
                                        selected = googleAltMethod == 1,
                                        onClick = { googleAltMethod = 1 },
                                        label = { Text("Custom OAuth PKCE", fontSize = 12.sp) },
                                        colors = FilterChipDefaults.filterChipColors(
                                            selectedContainerColor = EmeraldContainer,
                                            selectedLabelColor = EmeraldBright
                                        )
                                    )
                                }

                                if (googleAltMethod == 0) {
                                    Card(
                                        colors = CardDefaults.cardColors(containerColor = ObsidianCard),
                                        border = BorderStroke(1.dp, BorderSubtle),
                                        shape = RoundedCornerShape(16.dp),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                OutlinedButton(
                                                    onClick = {
                                                        val code = GoogleDriveSyncManager.generateAppsScriptTemplate(folderInput)
                                                        ShareHelper.copyToClipboard(context, "CallVault Drive Script", code, "Apps Script copied!")
                                                    },
                                                    modifier = Modifier.weight(1f),
                                                    border = BorderStroke(1.dp, EmeraldPrimary)
                                                ) {
                                                    Icon(Icons.Default.ContentCopy, contentDescription = null, tint = EmeraldBright, modifier = Modifier.size(15.dp))
                                                    Spacer(Modifier.width(6.dp))
                                                    Text("Copy Script", color = EmeraldBright, fontSize = 12.sp)
                                                }
                                                OutlinedButton(
                                                    onClick = { ShareHelper.openUrl(context, "https://script.google.com/home/start") },
                                                    modifier = Modifier.weight(1f),
                                                    border = BorderStroke(1.dp, SkyCloud)
                                                ) {
                                                    Icon(Icons.Default.OpenInBrowser, contentDescription = null, tint = SkyCloud, modifier = Modifier.size(15.dp))
                                                    Spacer(Modifier.width(6.dp))
                                                    Text("script.google.com", color = SkyCloud, fontSize = 12.sp)
                                                }
                                            }
                                            OutlinedTextField(
                                                value = scriptUrlInput,
                                                onValueChange = { scriptUrlInput = it },
                                                label = { Text("Apps Script Web App URL") },
                                                singleLine = true,
                                                modifier = Modifier.fillMaxWidth()
                                            )
                                            Button(
                                                onClick = { viewModel.testAndConnectAppsScript(scriptUrlInput, folderInput) },
                                                enabled = !testing && scriptUrlInput.isNotBlank(),
                                                colors = ButtonDefaults.buttonColors(containerColor = EmeraldPrimary),
                                                modifier = Modifier.fillMaxWidth()
                                            ) {
                                                Icon(Icons.Default.CloudUpload, contentDescription = null, tint = Color(0xFF022C22))
                                                Spacer(Modifier.width(8.dp))
                                                Text("Connect via Apps Script", color = Color(0xFF022C22), fontWeight = FontWeight.Bold)
                                            }
                                        }
                                    }
                                } else {
                                    Card(
                                        colors = CardDefaults.cardColors(containerColor = ObsidianCard),
                                        border = BorderStroke(1.dp, BorderSubtle),
                                        shape = RoundedCornerShape(16.dp),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                            OutlinedTextField(
                                                value = oauthClientIdInput,
                                                onValueChange = { oauthClientIdInput = it },
                                                label = { Text("Google Cloud OAuth Client ID") },
                                                singleLine = true,
                                                modifier = Modifier.fillMaxWidth()
                                            )
                                            Button(
                                                onClick = { viewModel.startOAuthSignIn(context, oauthClientIdInput, folderInput) },
                                                enabled = oauthClientIdInput.isNotBlank(),
                                                colors = ButtonDefaults.buttonColors(containerColor = SkyCloud),
                                                modifier = Modifier.fillMaxWidth()
                                            ) {
                                                Text("Sign in via Browser OAuth", color = Color(0xFF042230), fontWeight = FontWeight.Bold)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                1 -> {
                    // Universal Sync Folder (OneDrive / Dropbox / MEGA / FolderSync / Syncthing / SD Card)
                    Card(
                        colors = CardDefaults.cardColors(containerColor = ObsidianCard),
                        border = BorderStroke(1.dp, EmeraldPrimary.copy(alpha = 0.4f)),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.FolderOpen, contentDescription = null, tint = EmeraldBright, modifier = Modifier.size(24.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Universal Sync Folder (Any Cloud)", color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                            }
                            Text(
                                "Works with OneDrive, Dropbox, MEGA, Syncthing, FolderSync, or an SD Card — zero logins or API setup needed! Pick any folder once and CallVault will automatically mirror every finished call there.",
                                color = TextSecondary,
                                fontSize = 12.sp,
                                lineHeight = 17.sp
                            )
                            if (settings.syncFolderLabel.isNotBlank()) {
                                Surface(
                                    color = EmeraldContainer,
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        "Active Folder: ${settings.syncFolderLabel}",
                                        color = EmeraldBright,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.padding(10.dp)
                                    )
                                }
                            }
                            Button(
                                onClick = { folderPickerLauncher.launch(null) },
                                enabled = !testing,
                                colors = ButtonDefaults.buttonColors(containerColor = EmeraldPrimary),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(46.dp)
                            ) {
                                Icon(Icons.Default.FolderOpen, contentDescription = null, tint = Color(0xFF022C22))
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    if (settings.syncFolderLabel.isNotBlank()) "Change Sync Folder" else "Pick Sync Folder",
                                    color = Color(0xFF022C22),
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }

                2 -> {
                    // WebDAV Cloud (Nextcloud / pCloud / Koofr / Box / Yandex / Synology NAS)
                    Card(
                        colors = CardDefaults.cardColors(containerColor = ObsidianCard),
                        border = BorderStroke(1.dp, SkyCloud.copy(alpha = 0.4f)),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.Language, contentDescription = null, tint = SkyCloud, modifier = Modifier.size(24.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("WebDAV Cloud Backup", color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                            }
                            Text(
                                "Connect directly to Nextcloud, OwnCloud, pCloud, Koofr, Yandex Disk, Box, or your home Synology/QNAP NAS.",
                                color = TextSecondary,
                                fontSize = 12.sp,
                                lineHeight = 17.sp
                            )
                            OutlinedTextField(
                                value = webDavUrlInput,
                                onValueChange = { webDavUrlInput = it },
                                label = { Text("WebDAV Server URL") },
                                placeholder = { Text("https://webdav.pcloud.com or https://cloud.example.com/remote.php/dav/files/user", fontSize = 11.sp) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = webDavUserInput,
                                onValueChange = { webDavUserInput = it },
                                label = { Text("Username / Email") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = webDavPassInput,
                                onValueChange = { webDavPassInput = it },
                                label = { Text("Password / App Password") },
                                visualTransformation = PasswordVisualTransformation(),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Button(
                                onClick = {
                                    viewModel.testAndConnectWebDav(
                                        url = webDavUrlInput,
                                        username = webDavUserInput,
                                        password = webDavPassInput,
                                        folderName = folderInput
                                    )
                                },
                                enabled = !testing && webDavUrlInput.isNotBlank(),
                                colors = ButtonDefaults.buttonColors(containerColor = SkyCloud),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(46.dp)
                            ) {
                                if (testing) {
                                    CircularProgressIndicator(color = Color(0xFF042230), modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                                    Spacer(Modifier.width(8.dp))
                                    Text("Testing WebDAV…", color = Color(0xFF042230), fontWeight = FontWeight.Bold)
                                } else {
                                    Icon(Icons.Default.CloudUpload, contentDescription = null, tint = Color(0xFF042230))
                                    Spacer(Modifier.width(8.dp))
                                    Text("Test & Connect WebDAV", color = Color(0xFF042230), fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                }

                else -> {
                    // Telegram Private Cloud (Unlimited Free Storage)
                    Card(
                        colors = CardDefaults.cardColors(containerColor = ObsidianCard),
                        border = BorderStroke(1.dp, Color(0xFF229ED9).copy(alpha = 0.5f)),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.Send, contentDescription = null, tint = Color(0xFF229ED9), modifier = Modifier.size(22.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Telegram Private Cloud (Free Unlimited)", color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                            }
                            Text(
                                "1. Message @BotFather in Telegram → /newbot → copy the Bot Token.\n2. Open your new bot and send 'hi' (or add it to a private channel).\n3. Paste the token below and tap Auto-Detect Chat ID.",
                                color = TextSecondary,
                                fontSize = 12.sp,
                                lineHeight = 17.sp
                            )
                            OutlinedTextField(
                                value = telegramTokenInput,
                                onValueChange = { telegramTokenInput = it },
                                label = { Text("Telegram Bot Token") },
                                placeholder = { Text("123456789:AAH...", fontSize = 12.sp) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                OutlinedTextField(
                                    value = telegramChatIdInput,
                                    onValueChange = { telegramChatIdInput = it },
                                    label = { Text("Chat / Channel ID") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f)
                                )
                                OutlinedButton(
                                    onClick = {
                                        viewModel.detectTelegramChatId(telegramTokenInput) { detected ->
                                            telegramChatIdInput = detected
                                        }
                                    },
                                    enabled = !testing && telegramTokenInput.isNotBlank(),
                                    border = BorderStroke(1.dp, Color(0xFF229ED9))
                                ) {
                                    Text("Auto-Detect", color = Color(0xFF229ED9), fontSize = 12.sp)
                                }
                            }
                            Button(
                                onClick = { viewModel.testAndConnectTelegram(telegramTokenInput, telegramChatIdInput) },
                                enabled = !testing && telegramTokenInput.isNotBlank() && telegramChatIdInput.isNotBlank(),
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF229ED9)),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(46.dp)
                            ) {
                                if (testing) {
                                    CircularProgressIndicator(color = Color.White, modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                                    Spacer(Modifier.width(8.dp))
                                    Text("Connecting Telegram…", color = Color.White, fontWeight = FontWeight.Bold)
                                } else {
                                    Icon(Icons.Default.Send, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text("Connect Telegram Cloud", color = Color.White, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                }
            }
        }
        }

        // Shared Backup Rules Card
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = ObsidianCard),
                border = BorderStroke(1.dp, BorderSubtle),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Backup Rules", color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)

                    if (selectedProvider == 0 || selectedProvider == 2) {
                        OutlinedTextField(
                            value = folderInput,
                            onValueChange = {
                                folderInput = it
                                viewModel.setDriveFolderName(it)
                            },
                            label = { Text("Remote Cloud Folder Name") },
                            leadingIcon = { Icon(Icons.Default.Folder, contentDescription = null, tint = SkyCloud) },
                            singleLine = true,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = SkyCloud,
                                unfocusedBorderColor = BorderSubtle,
                                focusedTextColor = TextPrimary,
                                unfocusedTextColor = TextPrimary
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Auto-Backup After Every Call", color = TextPrimary, fontSize = 14.sp)
                            Text("Upload or mirror finished calls automatically in background", color = TextSecondary, fontSize = 11.sp)
                        }
                        Switch(
                            checked = settings.driveAutoSync,
                            onCheckedChange = { viewModel.setDriveAutoSync(it) },
                            colors = SwitchDefaults.colors(checkedThumbColor = Color(0xFF022C22), checkedTrackColor = EmeraldPrimary)
                        )
                    }

                    if (settings.driveMode != DriveConnectionMode.SYNC_FOLDER) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Upload on Wi-Fi Only", color = TextPrimary, fontSize = 14.sp)
                                Text("Pause mobile data uploads until Wi-Fi is connected", color = TextSecondary, fontSize = 11.sp)
                            }
                            Switch(
                                checked = settings.driveWifiOnly,
                                onCheckedChange = { viewModel.setDriveWifiOnly(it) },
                                colors = SwitchDefaults.colors(checkedThumbColor = Color(0xFF022C22), checkedTrackColor = EmeraldPrimary)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatTile(label: String, value: String, color: Color, modifier: Modifier = Modifier) {
    Surface(
        color = Color(0xFF0C151A),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, BorderSubtle),
        modifier = modifier
    ) {
        Column(modifier = Modifier.padding(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(value, color = color, fontWeight = FontWeight.Bold, fontSize = 14.sp)
            Text(label, color = TextSecondary, fontSize = 10.sp)
        }
    }
}
