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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.OpenInBrowser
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.chouaibe.callvault.cloud.GoogleDriveSyncManager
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

    var showAlternativeOptions by remember { mutableStateOf(false) }
    var altMethod by remember { mutableIntStateOf(0) } // 0 = Apps Script, 1 = Custom OAuth PKCE
    var folderInput by remember(settings.driveFolderName) { mutableStateOf(settings.driveFolderName) }
    var scriptUrlInput by remember(settings.driveScriptUrl) { mutableStateOf(settings.driveScriptUrl) }
    var oauthClientIdInput by remember(settings.driveOAuthClientId) { mutableStateOf(settings.driveOAuthClientId) }

    val consentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        viewModel.handleNativeGoogleConsentResult(context, result.data)
    }

    val syncedCount = recordings.count { it.syncStatus == SyncStatus.SYNCED }
    val pendingCount = recordings.count { it.syncStatus != SyncStatus.SYNCED }
    val totalSyncedBytes = recordings.filter { it.syncStatus == SyncStatus.SYNCED }.sumOf { it.fileSizeBytes }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Primary Google Sign-In / Connection Card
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
                            if (settings.isDriveConnected) Icons.Default.CloudDone else Icons.Default.AccountCircle,
                            contentDescription = null,
                            tint = if (settings.isDriveConnected) SkyCloud else EmeraldBright,
                            modifier = Modifier.size(34.dp)
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                if (settings.isDriveConnected) "Google Drive Connected" else "Connect Your Google Drive",
                                color = TextPrimary,
                                fontSize = 17.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                if (settings.isDriveConnected) {
                                    "${settings.driveAccountEmail.ifBlank { settings.driveMode.displayName }} • ${settings.driveFolderName}"
                                } else {
                                    "Sign in with your Gmail account to back up call recordings automatically to Google Drive."
                                },
                                color = TextSecondary,
                                fontSize = 12.sp
                            )
                        }
                    }

                    Spacer(Modifier.height(14.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        StatTile("Backed Up", "$syncedCount calls", EmeraldBright, Modifier.weight(1f))
                        StatTile("Pending", "$pendingCount calls", SkyCloud, Modifier.weight(1f))
                        StatTile("Cloud Size", FormatUtils.formatSize(totalSyncedBytes), TextPrimary, Modifier.weight(1f))
                    }

                    Spacer(Modifier.height(14.dp))

                    if (settings.isDriveConnected) {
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
                                Text("Sign Out", color = CrimsonRecord)
                            }
                        }
                    } else {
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
                                .height(48.dp)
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
                                Text("Sign in with Google", color = Color(0xFF0F172A), fontWeight = FontWeight.Bold, fontSize = 15.sp)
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

        // Sync Preferences Card
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = ObsidianCard),
                border = BorderStroke(1.dp, BorderSubtle),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Backup Rules", color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)

                    OutlinedTextField(
                        value = folderInput,
                        onValueChange = {
                            folderInput = it
                            viewModel.setDriveFolderName(it)
                        },
                        label = { Text("Google Drive Folder Name") },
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

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Auto-Backup After Every Call", color = TextPrimary, fontSize = 14.sp)
                            Text("Upload finished recordings automatically in background", color = TextSecondary, fontSize = 11.sp)
                        }
                        Switch(
                            checked = settings.driveAutoSync,
                            onCheckedChange = { viewModel.setDriveAutoSync(it) },
                            colors = SwitchDefaults.colors(checkedThumbColor = Color(0xFF022C22), checkedTrackColor = EmeraldPrimary)
                        )
                    }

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

        // Collapsible Advanced / Alternative Connection Methods
        item {
            Surface(
                onClick = { showAlternativeOptions = !showAlternativeOptions },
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
                        Text("Advanced / Alternative Drive Setup", color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        Text("Apps Script Bridge or custom OAuth Client ID", color = TextSecondary, fontSize = 11.sp)
                    }
                    Icon(
                        if (showAlternativeOptions) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = null,
                        tint = TextSecondary
                    )
                }
            }
        }

        item {
            AnimatedVisibility(visible = showAlternativeOptions) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = altMethod == 0,
                            onClick = { altMethod = 0 },
                            label = { Text("Apps Script Bridge", fontSize = 12.sp) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = EmeraldContainer,
                                selectedLabelColor = EmeraldBright
                            )
                        )
                        FilterChip(
                            selected = altMethod == 1,
                            onClick = { altMethod = 1 },
                            label = { Text("Custom OAuth PKCE", fontSize = 12.sp) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = EmeraldContainer,
                                selectedLabelColor = EmeraldBright
                            )
                        )
                    }

                    if (altMethod == 0) {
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
