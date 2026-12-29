package com.chouaibe.callvault

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.chouaibe.callvault.ui.CallVaultViewModel
import com.chouaibe.callvault.ui.screens.CloudBackupScreen
import com.chouaibe.callvault.ui.screens.RecordingsScreen
import com.chouaibe.callvault.ui.screens.SettingsScreen
import com.chouaibe.callvault.ui.screens.SpeakerGuardScreen
import com.chouaibe.callvault.ui.theme.CallVaultTheme
import com.chouaibe.callvault.ui.theme.CrimsonRecord
import com.chouaibe.callvault.ui.theme.EmeraldBright
import com.chouaibe.callvault.ui.theme.EmeraldContainer
import com.chouaibe.callvault.ui.theme.EmeraldPrimary
import com.chouaibe.callvault.ui.theme.ObsidianBg
import com.chouaibe.callvault.ui.theme.ObsidianCard
import com.chouaibe.callvault.ui.theme.ObsidianSurface
import com.chouaibe.callvault.ui.theme.TextPrimary
import com.chouaibe.callvault.ui.theme.TextSecondary
import com.chouaibe.callvault.update.UpdateState

class MainActivity : ComponentActivity() {

    private val viewModel: CallVaultViewModel by viewModels()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results[Manifest.permission.RECORD_AUDIO] == true && viewModel.settings.value.autoRecordEnabled) {
            viewModel.startCallMonitor()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIncomingOAuthIntent(intent)
        if (hasMicPermission() && viewModel.settings.value.autoRecordEnabled) {
            viewModel.startCallMonitor()
        }
        // Schedule hourly silent background update pre-downloads
        com.chouaibe.callvault.update.UpdateCheckWorker.schedule(this)

        setContent {
            CallVaultTheme {
                CallVaultMainShell(
                    viewModel = viewModel,
                    hasMicPermission = { hasMicPermission() },
                    onRequestPermissions = { requestCorePermissions() }
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // Immediately check GitHub API, raw GitHub, and CK Play on EVERY app open (zero cooldown)
        viewModel.checkForUpdates(silentIfUpToDate = true)
        viewModel.normalizeExistingFileNamesInBackground()
    }

    override fun onResume() {
        super.onResume()
        if (hasMicPermission() && viewModel.settings.value.autoRecordEnabled) {
            viewModel.startCallMonitor()
        }
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) {
            viewModel.stopPlayback()
        }
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) {
            viewModel.stopPlayback()
        }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingOAuthIntent(intent)
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

    private fun handleIncomingOAuthIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme == "com.chouaibe.callvault" && data.host == "oauth2redirect") {
            viewModel.handleOAuthRedirect(data)
        }
    }

    private fun requestCorePermissions() {
        val perms = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            add(Manifest.permission.READ_PHONE_STATE)
            add(Manifest.permission.READ_CALL_LOG)
            add(Manifest.permission.READ_CONTACTS)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        permissionLauncher.launch(perms.toTypedArray())
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CallVaultMainShell(
    viewModel: CallVaultViewModel,
    hasMicPermission: () -> Boolean,
    onRequestPermissions: () -> Unit
) {
    var selectedTab by remember { mutableIntStateOf(0) }
    var searchFocusTrigger by remember { mutableIntStateOf(0) }
    val liveState by viewModel.liveState.collectAsState()
    val updateState by viewModel.updateState.collectAsState()
    val searchQuery by viewModel.searchQuery.collectAsState()

    val tabTitles = listOf("CallVault", "Cloud Backup", "Speaker Guard & Setup", "Settings")

    Scaffold(
        containerColor = ObsidianBg,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = tabTitles[selectedTab],
                        color = TextPrimary,
                        fontWeight = FontWeight.Bold,
                        fontSize = 20.sp
                    )
                },
                actions = {
                    if (selectedTab == 0) {
                        IconButton(
                            onClick = { searchFocusTrigger++ }
                        ) {
                            Icon(
                                imageVector = Icons.Default.Search,
                                contentDescription = "Search calls by name",
                                tint = if (searchQuery.isNotBlank()) EmeraldBright else TextPrimary
                            )
                        }
                    }
                    when (val st = updateState) {
                        is UpdateState.Checking -> {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = ObsidianCard,
                                modifier = Modifier.padding(end = 12.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(12.dp),
                                        strokeWidth = 1.8.dp,
                                        color = EmeraldBright
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text("Checking…", color = TextSecondary, fontSize = 11.sp)
                                }
                            }
                        }
                        is UpdateState.Downloading -> {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = EmeraldContainer,
                                modifier = Modifier.padding(end = 12.dp)
                            ) {
                                Text(
                                    "Updating ${st.progressPercent}%",
                                    color = EmeraldBright,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                )
                            }
                        }
                        is UpdateState.ReadyToInstall -> {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = EmeraldPrimary,
                                modifier = Modifier
                                    .padding(end = 12.dp)
                                    .clickable { viewModel.launchDownloadedInstaller(st.apkFile) }
                            ) {
                                Text(
                                    "Install v${st.info.versionName}",
                                    color = Color(0xFF022C22),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                )
                            }
                        }
                        else -> {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = ObsidianCard,
                                modifier = Modifier
                                    .padding(end = 12.dp)
                                    .clickable { viewModel.checkForUpdates(silentIfUpToDate = false) }
                            ) {
                                Text(
                                    "v${BuildConfig.VERSION_NAME}",
                                    color = TextSecondary,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                )
                            }
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = ObsidianSurface
                )
            )
        },
        bottomBar = {
            NavigationBar(containerColor = ObsidianSurface) {
                val navItems = listOf(
                    Triple("Calls", Icons.Default.Phone, 0),
                    Triple("Cloud", Icons.Default.Cloud, 1),
                    Triple("Guard", Icons.Default.Shield, 2),
                    Triple("Settings", Icons.Default.Settings, 3)
                )
                navItems.forEach { (label, icon, index) ->
                    NavigationBarItem(
                        selected = selectedTab == index,
                        onClick = { selectedTab = index },
                        icon = { Icon(icon, contentDescription = label) },
                        label = { Text(label, fontSize = 11.sp) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = EmeraldBright,
                            selectedTextColor = EmeraldBright,
                            indicatorColor = EmeraldContainer,
                            unselectedIconColor = TextSecondary,
                            unselectedTextColor = TextSecondary
                        )
                    )
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when (selectedTab) {
                0 -> RecordingsScreen(
                    viewModel = viewModel,
                    searchFocusTrigger = searchFocusTrigger,
                    onNavigateToCloud = { selectedTab = 1 },
                    onNavigateToGuard = { selectedTab = 2 }
                )
                1 -> CloudBackupScreen(viewModel = viewModel)
                2 -> SpeakerGuardScreen(
                    viewModel = viewModel,
                    onRequestPermissions = onRequestPermissions
                )
                3 -> SettingsScreen(viewModel = viewModel)
            }
        }
    }

    // In-App Auto-Update Dialog
    when (val st = updateState) {
        is UpdateState.Available -> {
            AlertDialog(
                onDismissRequest = { viewModel.dismissUpdateDialog() },
                containerColor = ObsidianCard,
                title = {
                    Text(
                        "Update Available — v${st.info.versionName}",
                        color = TextPrimary,
                        fontWeight = FontWeight.Bold
                    )
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "A newer version of CallVault is ready to install automatically.",
                            color = EmeraldBright,
                            fontSize = 13.sp
                        )
                        Text(st.info.releaseNotes, color = TextSecondary, fontSize = 12.sp, lineHeight = 18.sp)
                    }
                },
                confirmButton = {
                    Button(
                        onClick = { viewModel.downloadAndInstallUpdate(st.info) },
                        colors = ButtonDefaults.buttonColors(containerColor = EmeraldPrimary)
                    ) {
                        Text("Download & Install", color = Color(0xFF022C22), fontWeight = FontWeight.Bold)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { viewModel.dismissUpdateDialog() }) {
                        Text("Later", color = TextSecondary)
                    }
                }
            )
        }
        is UpdateState.Downloading -> {
            AlertDialog(
                onDismissRequest = {},
                containerColor = ObsidianCard,
                title = { Text("Downloading v${st.info.versionName}…", color = TextPrimary) },
                text = {
                    Column {
                        Text("${st.progressPercent}% complete", color = EmeraldBright, fontSize = 13.sp)
                        Spacer(Modifier.height(10.dp))
                        LinearProgressIndicator(
                            progress = { st.progressPercent / 100f },
                            color = EmeraldPrimary,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                },
                confirmButton = {}
            )
        }
        is UpdateState.ReadyToInstall -> {
            AlertDialog(
                onDismissRequest = { viewModel.dismissUpdateDialog() },
                containerColor = ObsidianCard,
                title = { Text("Ready to Install v${st.info.versionName}", color = TextPrimary) },
                text = {
                    Text(
                        "Download complete. If prompted for 'Install unknown apps', allow CallVault once and tap Install.",
                        color = TextSecondary,
                        fontSize = 12.sp
                    )
                },
                confirmButton = {
                    Button(
                        onClick = { viewModel.launchDownloadedInstaller(st.apkFile) },
                        colors = ButtonDefaults.buttonColors(containerColor = EmeraldPrimary)
                    ) {
                        Text("Install Now", color = Color(0xFF022C22), fontWeight = FontWeight.Bold)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { viewModel.dismissUpdateDialog() }) {
                        Text("Close", color = TextSecondary)
                    }
                }
            )
        }
        else -> Unit
    }
}
