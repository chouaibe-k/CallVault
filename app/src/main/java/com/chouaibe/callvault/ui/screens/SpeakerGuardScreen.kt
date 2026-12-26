package com.chouaibe.callvault.ui.screens

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import androidx.core.content.ContextCompat
import com.chouaibe.callvault.model.AudioSourceOption
import com.chouaibe.callvault.ui.CallVaultViewModel
import com.chouaibe.callvault.ui.FormatUtils
import com.chouaibe.callvault.ui.theme.AmberWarning
import com.chouaibe.callvault.ui.theme.BorderSubtle
import com.chouaibe.callvault.ui.theme.CrimsonRecord
import com.chouaibe.callvault.ui.theme.EmeraldBright
import com.chouaibe.callvault.ui.theme.EmeraldContainer
import com.chouaibe.callvault.ui.theme.EmeraldPrimary
import com.chouaibe.callvault.ui.theme.ObsidianCard
import com.chouaibe.callvault.ui.theme.ObsidianElevated
import com.chouaibe.callvault.ui.theme.SkyCloud
import com.chouaibe.callvault.ui.theme.TextPrimary
import com.chouaibe.callvault.ui.theme.TextSecondary
import kotlin.math.roundToInt

@Composable
fun SpeakerGuardScreen(
    viewModel: CallVaultViewModel,
    onRequestPermissions: () -> Unit
) {
    val context = LocalContext.current
    val settings by viewModel.settings.collectAsState()
    val liveState by viewModel.liveState.collectAsState()
    val routeEvents by viewModel.routeEvents.collectAsState()
    val monitorActive by viewModel.monitorActive.collectAsState()
    val accessibilityActive by viewModel.accessibilityActive.collectAsState()
    val shizukuStatus by viewModel.shizukuStatus.collectAsState()
    val hostLabel by viewModel.engineHostLabel.collectAsState()

    val hasMic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    val hasPhone = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
    val hasCallLog = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED
    val hasContacts = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
    val hasNotif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    } else true
    val batteryUnrestricted = remember(context) {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Urgent 1-tap banner if Accessibility is OFF
        if (!accessibilityActive) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF2B1215)),
                    border = BorderStroke(1.dp, CrimsonRecord),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(14.dp)
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("CallVault Audio Helper is OFF", color = Color(0xFFFCA5A5), fontWeight = FontWeight.Bold, fontSize = 14.sp)
                            Text("Turn it ON for WhatsApp/VoIP audio & call detection.", color = TextSecondary, fontSize = 11.sp)
                        }
                        Spacer(Modifier.width(8.dp))
                        Button(
                            onClick = {
                                context.startActivity(
                                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = CrimsonRecord)
                        ) {
                            Text("Turn ON", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                        }
                    }
                }
            }
        }

        // Top Card #1: Shizuku HD Direct VOICE_CALL Engine (Studio 2-way Cellular + Zero Speaker Mute!)
        item {
            val isReady = shizukuStatus == com.chouaibe.callvault.shizuku.ShizukuStatus.READY
            val needsPerm = shizukuStatus == com.chouaibe.callvault.shizuku.ShizukuStatus.NEEDS_PERMISSION
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = if (isReady) Color(0xFF0A241E) else Color(0xFF132030)
                ),
                border = BorderStroke(1.dp, if (isReady) EmeraldPrimary else SkyCloud),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            if (isReady) Icons.Default.CheckCircle else Icons.Default.Shield,
                            contentDescription = null,
                            tint = if (isReady) EmeraldBright else SkyCloud,
                            modifier = Modifier.size(26.dp)
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "Shizuku HD Call Audio (VOICE_CALL)",
                                color = TextPrimary,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                when (shizukuStatus) {
                                    com.chouaibe.callvault.shizuku.ShizukuStatus.READY ->
                                        "Active ✓ — Studio 2-way cellular voice + zero Speaker ON/OFF mute"
                                    com.chouaibe.callvault.shizuku.ShizukuStatus.NEEDS_PERMISSION ->
                                        "Shizuku is running! Tap Authorize once for crystal-clear 2-way calls."
                                    com.chouaibe.callvault.shizuku.ShizukuStatus.NOT_RUNNING ->
                                        "Shizuku installed but stopped — open Shizuku & tap Start."
                                    com.chouaibe.callvault.shizuku.ShizukuStatus.NOT_INSTALLED ->
                                        "Install & start Shizuku for studio 2-way cellular recording (no root)."
                                },
                                color = if (isReady) EmeraldBright else SkyCloud,
                                fontSize = 11.sp
                            )
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        if (!isReady) {
                            Button(
                                onClick = {
                                    if (needsPerm) viewModel.requestShizukuPermission()
                                    else viewModel.openShizukuApp(context)
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (needsPerm) EmeraldPrimary else SkyCloud
                                ),
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(
                                    when (shizukuStatus) {
                                        com.chouaibe.callvault.shizuku.ShizukuStatus.NEEDS_PERMISSION -> "Authorize Shizuku (1 Tap)"
                                        com.chouaibe.callvault.shizuku.ShizukuStatus.NOT_RUNNING -> "Open Shizuku"
                                        else -> "Get Shizuku"
                                    },
                                    color = Color(0xFF021622),
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 12.sp
                                )
                            }
                        }
                        OutlinedButton(
                            onClick = {
                                viewModel.refreshShizukuStatus()
                                val summary = buildString {
                                    appendLine("CallVault Diagnostics (v${com.chouaibe.callvault.BuildConfig.VERSION_NAME})")
                                    appendLine("Host: $hostLabel | Accessibility: $accessibilityActive | Monitor: $monitorActive | Shizuku: ${shizukuStatus.name}")
                                    appendLine("Guard: enabled=${settings.safeSpeakerToggleGuard} pauseOnSpeaker=${settings.pauseOnCellularSpeaker} stopAfterSpkOff=${settings.stopAfterSpeakerOff} settle=${settings.speakerSettleDelayMs}ms src=${settings.cellularAudioSource.name}")
                                    appendLine("Perms: mic=$hasMic phone=$hasPhone callLog=$hasCallLog contacts=$hasContacts")
                                    routeEvents.take(20).forEach { ev ->
                                        appendLine("[${FormatUtils.formatTimeOnly(ev.timestampMillis)}] ${ev.routeName}: ${ev.actionTaken}")
                                    }
                                }
                                com.chouaibe.callvault.share.ShareHelper.copyToClipboard(
                                    context,
                                    "CallVault Diagnostics",
                                    summary,
                                    "Diagnostic log copied!"
                                )
                            },
                            border = BorderStroke(1.dp, SkyCloud),
                            modifier = if (isReady) Modifier.fillMaxWidth() else Modifier
                        ) {
                            Icon(Icons.Default.ContentCopy, contentDescription = null, tint = SkyCloud, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Copy Log", color = SkyCloud, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }

        // Fallback Engine Switcher Card (only used when Shizuku is not active)
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = ObsidianCard),
                border = BorderStroke(1.dp, BorderSubtle),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Shield, contentDescription = null, tint = EmeraldBright, modifier = Modifier.size(22.dp))
                        Spacer(Modifier.width(8.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Fallback Mic Engine (Non-Shizuku)", color = TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                            Text(
                                "Selected: ${settings.cellularAudioSource.displayName}",
                                color = EmeraldBright,
                                fontSize = 11.sp
                            )
                        }
                    }

                    Text(
                        "Used only if Shizuku is stopped. Android 10–16 only allows Voice Rec via Accessibility; Shizuku HD VOICE_CALL above works on all routes with zero speaker mute.",
                        color = TextSecondary,
                        fontSize = 11.sp,
                        lineHeight = 16.sp
                    )

                    val quickSources = listOf(
                        AudioSourceOption.UNPROCESSED to "Raw (Unprocessed)",
                        AudioSourceOption.CAMCORDER to "Top Mic",
                        AudioSourceOption.MIC to "Std Mic",
                        AudioSourceOption.VOICE_RECOGNITION to "Voice Rec"
                    )
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(quickSources) { (opt, shortLabel) ->
                            val selected = settings.cellularAudioSource == opt
                            FilterChip(
                                selected = selected,
                                onClick = { viewModel.setCellularAudioSource(opt) },
                                label = {
                                    Text(
                                        shortLabel,
                                        fontSize = 12.sp,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
                                    )
                                },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = EmeraldContainer,
                                    selectedLabelColor = EmeraldBright,
                                    containerColor = ObsidianCard,
                                    labelColor = TextSecondary
                                )
                            )
                        }
                    }
                }
            }
        }

        // Safe Speaker Toggle Controls
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = ObsidianCard),
                border = BorderStroke(1.dp, BorderSubtle),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.AutoMirrored.Filled.VolumeUp, contentDescription = null, tint = EmeraldBright, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Cellular Speakerphone Protection", color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Safe Speakerphone Toggle Guard", color = TextPrimary, fontSize = 14.sp)
                            Text("Momentarily release mic during Speaker ↔ Earpiece switches while recording full calls", color = TextSecondary, fontSize = 11.sp)
                        }
                        Switch(
                            checked = settings.safeSpeakerToggleGuard,
                            onCheckedChange = { viewModel.setSafeSpeakerGuard(it) },
                            colors = SwitchDefaults.colors(checkedThumbColor = Color(0xFF022C22), checkedTrackColor = EmeraldPrimary)
                        )
                    }

                    if (settings.safeSpeakerToggleGuard) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Release Mic After Speaker OFF (Fallback)", color = TextPrimary, fontSize = 14.sp)
                                Text(
                                    "If your carrier/ROM still mutes after resuming on Earpiece, enable this so CallVault saves everything recorded so far and leaves the earpiece completely untouched.",
                                    color = TextSecondary,
                                    fontSize = 11.sp
                                )
                            }
                            Switch(
                                checked = settings.stopAfterSpeakerOff,
                                onCheckedChange = { viewModel.setStopAfterSpeakerOff(it) },
                                colors = SwitchDefaults.colors(checkedThumbColor = Color(0xFF022C22), checkedTrackColor = EmeraldPrimary)
                            )
                        }

                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Pause Mic While on Speakerphone", color = TextPrimary, fontSize = 14.sp)
                                Text(
                                    "Keep OFF so loudspeaker calls are fully recorded.",
                                    color = TextSecondary,
                                    fontSize = 11.sp
                                )
                            }
                            Switch(
                                checked = settings.pauseOnCellularSpeaker,
                                onCheckedChange = { viewModel.setPauseOnCellularSpeaker(it) },
                                colors = SwitchDefaults.colors(checkedThumbColor = Color(0xFF022C22), checkedTrackColor = EmeraldPrimary)
                            )
                        }

                        Column {
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("HAL Route Settle Delay", color = TextPrimary, fontSize = 13.sp)
                                Text("${settings.speakerSettleDelayMs} ms", color = EmeraldBright, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                            }
                            Slider(
                                value = settings.speakerSettleDelayMs.toFloat().coerceIn(200f, 2000f),
                                onValueChange = { viewModel.setSpeakerSettleDelay((it / 50f).roundToInt() * 50) },
                                valueRange = 200f..2000f,
                                colors = SliderDefaults.colors(thumbColor = EmeraldBright, activeTrackColor = EmeraldPrimary)
                            )
                        }
                    }

                    AudioSourceSelector(
                        label = "WhatsApp & VoIP Calls Audio Source",
                        selected = settings.voipAudioSource,
                        onSelect = { viewModel.setVoipAudioSource(it) }
                    )

                    Button(
                        onClick = {
                            if (liveState.isRecording) viewModel.simulateSpeakerToggle()
                            else viewModel.startManualRecording("Speaker Guard Test")
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = EmeraldPrimary),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.Mic, contentDescription = null, tint = Color(0xFF022C22))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (liveState.isRecording) "Trigger Test Speakerphone Handoff"
                            else "Start Live Audio & Speaker Guard Test",
                            color = Color(0xFF022C22),
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }

        // Permissions & System Setup Checklist
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = ObsidianCard),
                border = BorderStroke(1.dp, BorderSubtle),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("System Setup Checklist", color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 15.sp)

                    SetupChecklistRow(
                        title = "Microphone, Phone, Call Log & Contacts",
                        subtitle = if (hasMic && hasPhone && hasCallLog && hasContacts && hasNotif) "All caller ID & recording permissions granted"
                        else "Required to show saved contact names / full phone numbers & record audio",
                        isReady = hasMic && hasPhone && hasCallLog && hasContacts && hasNotif,
                        actionLabel = "Grant",
                        onAction = onRequestPermissions
                    )

                    SetupChecklistRow(
                        title = "CallVault Audio Helper (Accessibility)",
                        subtitle = if (accessibilityActive) "Active — real call audio enabled & exact WhatsApp/VoIP caller names active"
                        else "Required for sound on Android 10–16! If grayed out as Restricted, tap Settings → App Info → ⋮ → Allow restricted settings first.",
                        isReady = accessibilityActive,
                        actionLabel = "Open",
                        onAction = {
                            context.startActivity(
                                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                    )

                    SetupChecklistRow(
                        title = "CallVault Standby Monitor",
                        subtitle = if (monitorActive) "Active — watching Normal & WhatsApp/VoIP calls"
                        else "Tap Start to activate automatic call detection",
                        isReady = monitorActive,
                        actionLabel = "Start",
                        onAction = {
                            if (!hasMic) onRequestPermissions()
                            else viewModel.startCallMonitor()
                        }
                    )

                    SetupChecklistRow(
                        title = "Unrestricted Battery & App Info",
                        subtitle = if (batteryUnrestricted) "Unrestricted — won't stop mid-call"
                        else "Set Battery to Unrestricted (and tap ⋮ → Allow restricted settings if needed)",
                        isReady = batteryUnrestricted,
                        actionLabel = "App Info",
                        onAction = {
                            runCatching {
                                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                    data = Uri.parse("package:${context.packageName}")
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                context.startActivity(intent)
                            }
                        }
                    )
                }
            }
        }

        // Live Audio Route Diagnostic Log
        item {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.GraphicEq, contentDescription = null, tint = SkyCloud, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text("Live Call & Audio Diagnostics", color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                    Text("Host: $hostLabel • Helper: ${if (accessibilityActive) "ON ✓" else "OFF"}", color = TextSecondary, fontSize = 11.sp)
                }
            }
        }

        if (routeEvents.isEmpty()) {
            item {
                Surface(
                    color = ObsidianCard,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, BorderSubtle),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        "No route transitions logged yet. When a call records or you toggle Loudspeaker ON/OFF, every protected HAL handoff appears here in real time.",
                        color = TextSecondary,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(14.dp)
                    )
                }
            }
        } else {
            items(routeEvents.take(15)) { ev ->
                Surface(
                    color = ObsidianCard,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(
                        1.dp,
                        if (ev.protectedCellularCall) EmeraldPrimary.copy(alpha = 0.4f) else BorderSubtle
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(10.dp)) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(ev.routeName, color = EmeraldBright, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                            Text(FormatUtils.formatTimeOnly(ev.timestampMillis), color = TextSecondary, fontSize = 11.sp)
                        }
                        Spacer(Modifier.height(2.dp))
                        Text(ev.actionTaken, color = TextPrimary, fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun SetupChecklistRow(
    title: String,
    subtitle: String,
    isReady: Boolean,
    actionLabel: String,
    onAction: () -> Unit
) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Icon(
            if (isReady) Icons.Default.CheckCircle else Icons.Default.ErrorOutline,
            contentDescription = null,
            tint = if (isReady) EmeraldPrimary else AmberWarning,
            modifier = Modifier.size(22.dp)
        )
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Text(subtitle, color = TextSecondary, fontSize = 11.sp)
        }
        if (!isReady) {
            Spacer(Modifier.width(8.dp))
            OutlinedButton(
                onClick = onAction,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                border = BorderStroke(1.dp, AmberWarning)
            ) {
                Text(actionLabel, color = AmberWarning, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun AudioSourceSelector(
    label: String,
    selected: AudioSourceOption,
    onSelect: (AudioSourceOption) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Column {
        Text(label, color = TextSecondary, fontSize = 12.sp)
        Spacer(Modifier.height(4.dp))
        OutlinedButton(
            onClick = { expanded = true },
            border = BorderStroke(1.dp, BorderSubtle),
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(selected.displayName, color = TextPrimary, fontWeight = FontWeight.Medium, fontSize = 13.sp)
                Text(selected.description, color = TextSecondary, fontSize = 11.sp)
            }
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            containerColor = ObsidianElevated
        ) {
            AudioSourceOption.entries.forEach { opt ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(opt.displayName, color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                            Text(opt.description, color = TextSecondary, fontSize = 11.sp)
                        }
                    },
                    onClick = {
                        expanded = false
                        onSelect(opt)
                    }
                )
            }
        }
    }
}
