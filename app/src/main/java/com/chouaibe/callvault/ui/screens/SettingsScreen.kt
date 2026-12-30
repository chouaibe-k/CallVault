package com.chouaibe.callvault.ui.screens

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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.chouaibe.callvault.model.AudioFormatOption
import com.chouaibe.callvault.model.CallSource
import com.chouaibe.callvault.ui.CallVaultViewModel
import com.chouaibe.callvault.ui.theme.BorderSubtle
import com.chouaibe.callvault.ui.theme.EmeraldBright
import com.chouaibe.callvault.ui.theme.EmeraldContainer
import com.chouaibe.callvault.ui.theme.EmeraldPrimary
import com.chouaibe.callvault.ui.theme.ObsidianCard
import com.chouaibe.callvault.ui.theme.TextPrimary
import com.chouaibe.callvault.ui.theme.TextSecondary
import java.util.Locale

@Composable
fun SettingsScreen(viewModel: CallVaultViewModel) {
    val settings by viewModel.settings.collectAsState()

    val selectableSources = listOf(
        CallSource.CELLULAR,
        CallSource.WHATSAPP,
        CallSource.WHATSAPP_BUSINESS,
        CallSource.TELEGRAM,
        CallSource.SIGNAL,
        CallSource.MESSENGER,
        CallSource.VIBER,
        CallSource.TEAMS,
        CallSource.ZOOM,
        CallSource.MEET,
        CallSource.DISCORD,
        CallSource.LINE
    )

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Master Recording Switch & Audio Format
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = ObsidianCard),
                border = BorderStroke(1.dp, BorderSubtle),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Recording Engine", color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 15.sp)

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Auto-Record Calls", color = TextPrimary, fontSize = 14.sp)
                            Text("Automatically record enabled Phone & VoIP calls", color = TextSecondary, fontSize = 11.sp)
                        }
                        Switch(
                            checked = settings.autoRecordEnabled,
                            onCheckedChange = { viewModel.setAutoRecord(it) },
                            colors = SwitchDefaults.colors(checkedThumbColor = Color(0xFF022C22), checkedTrackColor = EmeraldPrimary)
                        )
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Only Save Answered Calls", color = TextPrimary, fontSize = 14.sp)
                            Text("Auto-skip unanswered calls and trim dialing/ringing before pickup", color = TextSecondary, fontSize = 11.sp)
                        }
                        Switch(
                            checked = settings.onlySaveAnsweredCalls,
                            onCheckedChange = { viewModel.setOnlySaveAnsweredCalls(it) },
                            colors = SwitchDefaults.colors(checkedThumbColor = Color(0xFF022C22), checkedTrackColor = EmeraldPrimary)
                        )
                    }

                    Text("Audio Format", color = TextSecondary, fontSize = 12.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AudioFormatOption.entries.forEach { fmt ->
                            FilterChip(
                                selected = settings.audioFormat == fmt,
                                onClick = { viewModel.setAudioFormat(fmt) },
                                label = { Text(fmt.displayName, fontSize = 12.sp) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = EmeraldContainer,
                                    selectedLabelColor = EmeraldBright
                                )
                            )
                        }
                    }
                    Text(settings.audioFormat.description, color = TextSecondary, fontSize = 11.sp)

                    Text("Sample Rate", color = TextSecondary, fontSize = 12.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(48000 to "48 kHz (HD Native)", 44100 to "44.1 kHz", 16000 to "16 kHz").forEach { (hz, label) ->
                            FilterChip(
                                selected = settings.sampleRateHz == hz,
                                onClick = { viewModel.setSampleRate(hz) },
                                label = { Text(label, fontSize = 12.sp) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = EmeraldContainer,
                                    selectedLabelColor = EmeraldBright
                                )
                            )
                        }
                    }

                    Column {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Voice Clarity Gain Boost", color = TextPrimary, fontSize = 13.sp)
                            Text(
                                String.format(Locale.US, "%.1fx", settings.gainBoost),
                                color = EmeraldBright,
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp
                            )
                        }
                        Slider(
                            value = settings.gainBoost,
                            onValueChange = { viewModel.setGainBoost(it) },
                            valueRange = 1.0f..3.0f,
                            colors = SliderDefaults.colors(thumbColor = EmeraldBright, activeTrackColor = EmeraldPrimary)
                        )
                        Text(
                            "Soft-limited boost amplifies quiet remote voices without clipping.",
                            color = TextSecondary,
                            fontSize = 11.sp
                        )
                    }
                }
            }
        }

        // Per-App Recording Toggles
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = ObsidianCard),
                border = BorderStroke(1.dp, BorderSubtle),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Apps to Auto-Record", color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    Text(
                        "Choose which cellular & VoIP apps CallVault records automatically.",
                        color = TextSecondary,
                        fontSize = 12.sp
                    )
                    Spacer(Modifier.height(4.dp))
                    selectableSources.forEach { src ->
                        val enabled = src in settings.enabledSources
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(src.displayName, color = TextPrimary, fontSize = 14.sp)
                                Text(
                                    if (src.isVoip) "VoIP Call" else "Normal Cellular Call (Speaker Guard Protected)",
                                    color = if (src == CallSource.CELLULAR) EmeraldBright else TextSecondary,
                                    fontSize = 11.sp
                                )
                            }
                            Switch(
                                checked = enabled,
                                onCheckedChange = { viewModel.toggleCallSource(src) },
                                colors = SwitchDefaults.colors(checkedThumbColor = Color(0xFF022C22), checkedTrackColor = EmeraldPrimary)
                            )
                        }
                    }
                }
            }
        }

        // Storage Retention
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = ObsidianCard),
                border = BorderStroke(1.dp, BorderSubtle),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Local Storage Auto-Cleanup", color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    Text(
                        "Starred recordings are always protected from auto-cleanup.",
                        color = TextSecondary,
                        fontSize = 12.sp
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(0 to "Never", 30 to "30 Days", 90 to "90 Days").forEach { (days, label) ->
                            FilterChip(
                                selected = settings.autoDeleteDays == days,
                                onClick = { viewModel.setAutoDeleteDays(days) },
                                label = { Text(label, fontSize = 12.sp) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = EmeraldContainer,
                                    selectedLabelColor = EmeraldBright
                                )
                            )
                        }
                    }
                }
            }
        }

        // Built-in In-App Auto-Updater
        item {
            val updateState by viewModel.updateState.collectAsState()
            Card(
                colors = CardDefaults.cardColors(containerColor = ObsidianCard),
                border = BorderStroke(1.dp, BorderSubtle),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Automatic App Updates", color = TextPrimary, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    val statusLine = when (val st = updateState) {
                        is com.chouaibe.callvault.update.UpdateState.Checking -> "Checking GitHub & CK Play for updates…"
                        is com.chouaibe.callvault.update.UpdateState.UpToDate -> "You are on the latest version (v${com.chouaibe.callvault.BuildConfig.VERSION_NAME})."
                        is com.chouaibe.callvault.update.UpdateState.Error -> st.message
                        else -> "Current version: v${com.chouaibe.callvault.BuildConfig.VERSION_NAME} • Auto-checks on every launch."
                    }
                    Text(statusLine, color = TextSecondary, fontSize = 12.sp)
                    androidx.compose.material3.OutlinedButton(
                        onClick = { viewModel.checkForUpdates(silentIfUpToDate = false) },
                        border = BorderStroke(1.dp, EmeraldPrimary),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Check for Updates Now", color = EmeraldBright, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }

        // App Footer
        item {
            Text(
                "CallVault v${com.chouaibe.callvault.BuildConfig.VERSION_NAME} • Built for Chouaibe • Zero Ads, Zero Trackers",
                color = TextSecondary,
                fontSize = 11.sp,
                modifier = Modifier.padding(vertical = 8.dp)
            )
        }
    }
}
