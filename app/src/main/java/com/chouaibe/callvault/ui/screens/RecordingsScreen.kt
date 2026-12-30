package com.chouaibe.callvault.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CallMade
import androidx.compose.material.icons.filled.CallReceived
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.CloudQueue
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Hearing
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.chouaibe.callvault.audio.PlaybackState
import com.chouaibe.callvault.model.CallDirection
import com.chouaibe.callvault.model.CallRecording
import com.chouaibe.callvault.model.CallSource
import com.chouaibe.callvault.model.LiveRecordingState
import com.chouaibe.callvault.model.SyncStatus
import com.chouaibe.callvault.share.ShareHelper
import com.chouaibe.callvault.ui.CallVaultViewModel
import com.chouaibe.callvault.ui.FormatUtils
import com.chouaibe.callvault.ui.RecordingFilter
import com.chouaibe.callvault.ui.theme.AmberWarning
import com.chouaibe.callvault.ui.theme.BorderSubtle
import com.chouaibe.callvault.ui.theme.CrimsonRecord
import com.chouaibe.callvault.ui.theme.EmeraldBright
import com.chouaibe.callvault.ui.theme.EmeraldContainer
import com.chouaibe.callvault.ui.theme.EmeraldPrimary
import com.chouaibe.callvault.ui.theme.ObsidianCard
import com.chouaibe.callvault.ui.theme.ObsidianElevated
import com.chouaibe.callvault.ui.theme.ObsidianSurface
import com.chouaibe.callvault.ui.theme.SkyCloud
import com.chouaibe.callvault.ui.theme.TextPrimary
import com.chouaibe.callvault.ui.theme.TextSecondary

internal fun matchesRecordingSearch(rec: CallRecording, rawQuery: String): Boolean {
    val trimmed = rawQuery.trim().lowercase()
    if (trimmed.isBlank()) return true

    val tokens = trimmed.split(Regex("\\s+")).filter { it.isNotBlank() }
    val dateLabel = FormatUtils.formatDateCategory(rec.startedAtMillis).lowercase()
    val dateKey = FormatUtils.dateGroupKey(rec.startedAtMillis)
    val haystack = buildString {
        append(rec.contactName.lowercase()).append(' ')
        append(rec.phoneNumber.lowercase()).append(' ')
        append(rec.source.displayName.lowercase()).append(' ')
        append(rec.notes.lowercase()).append(' ')
        append(dateLabel).append(' ')
        append(dateKey)
    }
    val normalizedNumber = rec.phoneNumber.filter { it.isDigit() }
    val normalizedContactDigits = rec.contactName.filter { it.isDigit() }

    return tokens.all { token ->
        if (haystack.contains(token)) return@all true
        val tokenDigits = token.filter { it.isDigit() }
        tokenDigits.length >= 2 && (
            normalizedNumber.contains(tokenDigits) ||
                normalizedContactDigits.contains(tokenDigits)
            )
    }
}

@Composable
fun RecordingsScreen(
    viewModel: CallVaultViewModel,
    searchFocusTrigger: Int = 0,
    onNavigateToCloud: () -> Unit,
    onNavigateToGuard: () -> Unit
) {
    val context = LocalContext.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val searchFocusRequester = remember { FocusRequester() }
    var isSearchFocused by remember { mutableStateOf(false) }

    val recordings by viewModel.recordings.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val liveState by viewModel.liveState.collectAsState()
    val playbackState by viewModel.playbackState.collectAsState()
    val searchQuery by viewModel.searchQuery.collectAsState()
    val activeFilter by viewModel.activeFilter.collectAsState()
    val selectedIds by viewModel.selectedIds.collectAsState()
    val monitorActive by viewModel.monitorActive.collectAsState()
    val accessibilityActive by viewModel.accessibilityActive.collectAsState()

    var editingRecording by remember { mutableStateOf<CallRecording?>(null) }
    var shareOptionsRecording by remember { mutableStateOf<CallRecording?>(null) }

    LaunchedEffect(searchFocusTrigger) {
        if (searchFocusTrigger > 0) {
            runCatching { searchFocusRequester.requestFocus() }
            keyboardController?.show()
        }
    }

    val filtered = remember(recordings, searchQuery, activeFilter) {
        recordings.filter { rec ->
            val matchesFilter = when (activeFilter) {
                RecordingFilter.ALL -> true
                RecordingFilter.PHONE -> rec.source == CallSource.CELLULAR
                RecordingFilter.WHATSAPP -> rec.source == CallSource.WHATSAPP || rec.source == CallSource.WHATSAPP_BUSINESS
                RecordingFilter.VOIP -> rec.source.isVoip && rec.source != CallSource.WHATSAPP && rec.source != CallSource.WHATSAPP_BUSINESS
                RecordingFilter.STARRED -> rec.starred
                RecordingFilter.CLOUD -> rec.syncStatus == SyncStatus.SYNCED
            }
            matchesFilter && matchesRecordingSearch(rec, searchQuery)
        }
    }

    // Distinct saved caller names (most recent first) for 1-tap quick name filtering
    val quickCallerNames = remember(recordings, searchQuery) {
        val q = searchQuery.trim().lowercase()
        val seen = LinkedHashSet<String>()
        recordings.forEach { rec ->
            val candidate = rec.contactName.trim()
            val isGeneric = candidate.isBlank() ||
                candidate.equals("Normal Call", ignoreCase = true) ||
                candidate.equals("Phone Call", ignoreCase = true) ||
                candidate.equals(rec.source.displayName, ignoreCase = true) ||
                candidate.endsWith("Call", ignoreCase = true)
            if (!isGeneric) {
                if (q.isBlank() || candidate.lowercase().contains(q)) {
                    seen.add(candidate)
                }
            }
        }
        seen.take(16)
    }

    val groupedByDate = remember(filtered) {
        filtered
            .groupBy { FormatUtils.dateGroupKey(it.startedAtMillis) }
            .entries
            .map { (dateKey, dayItems) ->
                val headerLabel = FormatUtils.formatDateCategory(dayItems.first().startedAtMillis)
                Triple(dateKey, headerLabel, dayItems)
            }
    }

    var collapsedDateKeys by remember { mutableStateOf<Set<String>>(emptySet()) }

    val activePlaybackRec = remember(recordings, playbackState.activeRecordingId) {
        recordings.firstOrNull { it.id == playbackState.activeRecordingId }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Multi-select toolbar OR status pills
        if (selectedIds.isNotEmpty()) {
            Surface(color = EmeraldContainer, modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = { viewModel.clearSelection() }) {
                        Icon(Icons.Default.Close, contentDescription = "Clear", tint = TextPrimary)
                    }
                    Text(
                        "${selectedIds.size} selected",
                        color = TextPrimary,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = {
                        val chosen = recordings.filter { it.id in selectedIds }
                        ShareHelper.shareMultipleRecordings(context, chosen)
                        viewModel.clearSelection()
                    }) {
                        Icon(Icons.Default.Share, contentDescription = "Share Selected", tint = EmeraldBright)
                    }
                    IconButton(onClick = { viewModel.uploadSelectedToDrive() }) {
                        Icon(Icons.Default.CloudUpload, contentDescription = "Upload Selected", tint = SkyCloud)
                    }
                    IconButton(onClick = { viewModel.deleteSelected() }) {
                        Icon(Icons.Default.Delete, contentDescription = "Delete Selected", tint = CrimsonRecord)
                    }
                }
            }
        } else {
            // Compact status strip
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                StatusPill(
                    icon = Icons.Default.Shield,
                    text = if (settings.safeSpeakerToggleGuard) "Speaker Guard ON" else "Speaker Guard OFF",
                    tint = if (settings.safeSpeakerToggleGuard) EmeraldPrimary else AmberWarning,
                    onClick = onNavigateToGuard,
                    modifier = Modifier.weight(1f)
                )
                StatusPill(
                    icon = if (settings.isDriveConnected) Icons.Default.CloudDone else Icons.Default.CloudOff,
                    text = if (settings.isDriveConnected) settings.driveMode.displayName else "Connect Cloud",
                    tint = if (settings.isDriveConnected) SkyCloud else TextSecondary,
                    onClick = onNavigateToCloud,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // Prominent 1-tap warning whenever Android turned off CallVault Audio Helper (Accessibility)
        AnimatedVisibility(visible = !accessibilityActive && settings.autoRecordEnabled) {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF2B1215)),
                border = BorderStroke(1.dp, CrimsonRecord),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp)
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "CallVault Audio Helper is OFF",
                            color = Color(0xFFFCA5A5),
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp
                        )
                        Text(
                            "Android silences call sound when this is off. Tap Enable → CallVault Audio Helper → ON.",
                            color = TextSecondary,
                            fontSize = 11.sp
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = {
                            context.startActivity(
                                android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = CrimsonRecord),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text("Enable", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                }
            }
        }

        // Live active recording panel
        AnimatedVisibility(visible = liveState.isRecording) {
            LiveRecordingBanner(
                state = liveState,
                onPauseResume = { viewModel.togglePauseActiveRecording() },
                onStop = { viewModel.stopActiveRecording() },
                onTestSpeakerToggle = { viewModel.simulateSpeakerToggle() }
            )
        }

        // Setup banner when Audio Helper (Accessibility) or Call Monitor is not yet active
        if ((!accessibilityActive || !monitorActive) && !liveState.isRecording) {
            Surface(
                color = Color(0xFF1F1B12),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, AmberWarning.copy(alpha = 0.5f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                onClick = onNavigateToGuard
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.Shield, contentDescription = null, tint = AmberWarning, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (!accessibilityActive) "Enable CallVault Audio Helper (Required for Sound)"
                            else "Activate Call Monitor",
                            color = TextPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            if (!accessibilityActive) "Tap to turn ON in Accessibility so Android records real voice audio & identifies WhatsApp/VoIP callers."
                            else "Tap to grant Phone, Call Log & Contacts permissions.",
                            color = TextSecondary,
                            fontSize = 11.sp
                        )
                    }
                }
            }
        }

        // Search bar (also focused instantly by the top-bar 🔍 Search button)
        OutlinedTextField(
            value = searchQuery,
            onValueChange = { viewModel.setSearchQuery(it) },
            placeholder = {
                Text(
                    "Search by name, number, app, or date…",
                    color = TextSecondary,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            leadingIcon = {
                Icon(
                    Icons.Default.Search,
                    contentDescription = "Search",
                    tint = EmeraldBright,
                    modifier = Modifier.size(20.dp)
                )
            },
            trailingIcon = {
                if (searchQuery.isNotEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Surface(
                            color = EmeraldContainer,
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(
                                text = "${filtered.size}",
                                color = EmeraldBright,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                        IconButton(onClick = { viewModel.setSearchQuery("") }) {
                            Icon(Icons.Default.Close, contentDescription = "Clear search", tint = TextSecondary, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { keyboardController?.hide() }),
            shape = RoundedCornerShape(14.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = ObsidianCard,
                unfocusedContainerColor = ObsidianCard,
                focusedBorderColor = EmeraldPrimary,
                unfocusedBorderColor = EmeraldPrimary.copy(alpha = 0.4f),
                focusedTextColor = TextPrimary,
                unfocusedTextColor = TextPrimary
            ),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 4.dp)
                .focusRequester(searchFocusRequester)
                .onFocusChanged { isSearchFocused = it.isFocused }
        )

        // 1-tap Quick Caller Name chips for effortless lookup by name
        AnimatedVisibility(visible = quickCallerNames.isNotEmpty() && (isSearchFocused || searchQuery.isNotBlank())) {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(top = 2.dp, bottom = 2.dp)
            ) {
                items(quickCallerNames, key = { "name_$it" }) { callerName ->
                    val isPicked = searchQuery.trim().equals(callerName, ignoreCase = true)
                    Surface(
                        onClick = {
                            if (isPicked) {
                                viewModel.setSearchQuery("")
                            } else {
                                viewModel.setSearchQuery(callerName)
                                keyboardController?.hide()
                            }
                        },
                        color = if (isPicked) EmeraldContainer else ObsidianCard,
                        shape = RoundedCornerShape(999.dp),
                        border = BorderStroke(
                            1.dp,
                            if (isPicked) EmeraldPrimary else BorderSubtle
                        )
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp)
                        ) {
                            Icon(
                                Icons.Default.Person,
                                contentDescription = null,
                                tint = if (isPicked) EmeraldBright else TextSecondary,
                                modifier = Modifier.size(13.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                text = callerName,
                                color = if (isPicked) EmeraldBright else TextPrimary,
                                fontSize = 11.sp,
                                fontWeight = if (isPicked) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }

        // Filter chips
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(vertical = 4.dp)
        ) {
            items(RecordingFilter.entries) { filter ->
                val selected = filter == activeFilter
                FilterChip(
                    selected = selected,
                    onClick = { viewModel.setFilter(filter) },
                    label = { Text(filter.label, fontSize = 12.sp) },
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

        // Recordings List
        if (filtered.isEmpty()) {
            EmptyRecordingsState(
                hasAnyRecordings = recordings.isNotEmpty(),
                onStartManualTest = { viewModel.startManualRecording("Quick Audio Test") },
                modifier = Modifier.weight(1f)
            )
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 92.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                groupedByDate.forEachIndexed { groupIdx, (dateKey, dateLabel, dayRecordings) ->
                    val isCollapsed = dateKey in collapsedDateKeys
                    item(key = "date_header_$dateKey") {
                        DateCategoryHeader(
                            label = dateLabel,
                            count = dayRecordings.size,
                            isFirst = groupIdx == 0,
                            isCollapsed = isCollapsed,
                            onToggleCollapse = {
                                collapsedDateKeys = if (isCollapsed) {
                                    collapsedDateKeys - dateKey
                                } else {
                                    collapsedDateKeys + dateKey
                                }
                            }
                        )
                    }
                    if (!isCollapsed) {
                    items(dayRecordings, key = { it.id }) { rec ->
                        val isSelected = rec.id in selectedIds
                        val isPlayingThis = playbackState.activeRecordingId == rec.id && playbackState.isPlaying
                        RecordingCard(
                            recording = rec,
                            isSelected = isSelected,
                            isPlaying = isPlayingThis,
                            isActiveInPlayer = playbackState.activeRecordingId == rec.id,
                            onPlayToggle = {
                                if (selectedIds.isNotEmpty()) viewModel.toggleSelection(rec.id)
                                else viewModel.player.togglePlay(rec)
                            },
                            onLongPress = { viewModel.toggleSelection(rec.id) },
                            onShareClick = {
                                if (rec.driveWebUrl != null) {
                                    shareOptionsRecording = rec
                                } else {
                                    ShareHelper.shareRecordingFile(context, rec)
                                }
                            },
                            onCloudClick = {
                                if (rec.syncStatus == SyncStatus.SYNCED && rec.driveWebUrl != null) {
                                    ShareHelper.openUrl(context, rec.driveWebUrl)
                                } else if (settings.isDriveConnected) {
                                    if (rec.syncStatus == SyncStatus.FAILED && !rec.lastSyncError.isNullOrBlank()) {
                                        android.widget.Toast.makeText(
                                            context,
                                            "Retrying upload… (${rec.lastSyncError.take(90)})",
                                            android.widget.Toast.LENGTH_LONG
                                        ).show()
                                    }
                                    viewModel.uploadSingleToDrive(rec.id)
                                } else {
                                    ShareHelper.saveDirectlyToGoogleDriveApp(context, rec)
                                }
                            },
                            onStarToggle = { viewModel.toggleStar(rec.id) },
                            onEdit = { editingRecording = rec },
                            onDelete = { viewModel.deleteRecording(rec.id) }
                        )
                    }
                    }
                }
            }
        }

        // Docked interactive waveform player
        if (activePlaybackRec != null) {
            MiniWaveformPlayer(
                recording = activePlaybackRec,
                playback = playbackState,
                onTogglePlay = { viewModel.player.togglePlay(activePlaybackRec) },
                onSeek = { viewModel.player.seekTo(it) },
                onSkipBack = { viewModel.player.skipBy(-10_000L) },
                onSkipForward = { viewModel.player.skipBy(10_000L) },
                onCycleSpeed = { viewModel.player.cycleSpeed() },
                onToggleEarpiece = { viewModel.player.toggleEarpiece(activePlaybackRec) },
                onShare = { ShareHelper.shareRecordingFile(context, activePlaybackRec) },
                onClose = { viewModel.player.stop() }
            )
        }
    }

    // Rename & Notes Dialog
    editingRecording?.let { rec ->
        var nameInput by remember(rec.id) { mutableStateOf(rec.contactName) }
        var notesInput by remember(rec.id) { mutableStateOf(rec.notes) }
        AlertDialog(
            onDismissRequest = { editingRecording = null },
            containerColor = ObsidianCard,
            title = { Text("Edit Recording Details", color = TextPrimary) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = nameInput,
                        onValueChange = { nameInput = it },
                        label = { Text("Caller / Title") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = notesInput,
                        onValueChange = { notesInput = it },
                        label = { Text("Call Notes") },
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.renameRecording(rec.id, nameInput, notesInput)
                        editingRecording = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = EmeraldPrimary)
                ) {
                    Text("Save", color = Color(0xFF022C22), fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { editingRecording = null }) {
                    Text("Cancel", color = TextSecondary)
                }
            }
        )
    }

    // Share Audio File vs Google Drive Link Dialog
    shareOptionsRecording?.let { rec ->
        AlertDialog(
            onDismissRequest = { shareOptionsRecording = null },
            containerColor = ObsidianCard,
            title = { Text("Share Call Recording", color = TextPrimary) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "${rec.contactName} (${rec.source.displayName})",
                        color = TextSecondary,
                        fontSize = 13.sp
                    )
                    Button(
                        onClick = {
                            shareOptionsRecording = null
                            ShareHelper.shareRecordingFile(context, rec)
                        },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = EmeraldPrimary)
                    ) {
                        Icon(Icons.Default.Share, contentDescription = null, tint = Color(0xFF022C22))
                        Spacer(Modifier.width(8.dp))
                        Text("Share Audio File (${rec.format.extension.uppercase()})", color = Color(0xFF022C22), fontWeight = FontWeight.SemiBold)
                    }
                    OutlinedButton(
                        onClick = {
                            shareOptionsRecording = null
                            ShareHelper.shareDriveLink(context, rec)
                        },
                        modifier = Modifier.fillMaxWidth(),
                        border = BorderStroke(1.dp, SkyCloud)
                    ) {
                        Icon(Icons.Default.Link, contentDescription = null, tint = SkyCloud)
                        Spacer(Modifier.width(8.dp))
                        Text("Share Google Drive Link", color = SkyCloud)
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { shareOptionsRecording = null }) {
                    Text("Close", color = TextSecondary)
                }
            }
        )
    }
}

@Composable
private fun StatusPill(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    text: String,
    tint: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        color = ObsidianCard,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, tint.copy(alpha = 0.35f)),
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(text, color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun LiveRecordingBanner(
    state: LiveRecordingState,
    onPauseResume: () -> Unit,
    onStop: () -> Unit,
    onTestSpeakerToggle: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = Color(0xFF261216)),
        border = BorderStroke(1.dp, CrimsonRecord.copy(alpha = 0.6f)),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(if (state.isPaused) AmberWarning else CrimsonRecord)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = if (state.isRouteHandoffActive) "SPEAKER HANDOFF PROTECTED…"
                    else if (state.isPaused) "PAUSED • ${state.source.displayName}"
                    else "REC • ${state.source.displayName}",
                    color = if (state.isRouteHandoffActive) EmeraldBright else CrimsonRecord,
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.sp,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    FormatUtils.formatDuration(state.elapsedMillis),
                    color = TextPrimary,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "${state.contactName} • Route: ${state.currentAudioRoute}",
                color = TextSecondary,
                fontSize = 12.sp
            )
            // Live Mic Level Bar
            Spacer(Modifier.height(8.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(ObsidianBgDark)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(fraction = state.amplitudeLevel.coerceIn(0.04f, 1f))
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(EmeraldBright)
                )
            }
            Spacer(Modifier.height(10.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = onPauseResume,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    modifier = Modifier.height(34.dp)
                ) {
                    Icon(
                        if (state.isPaused) Icons.Default.PlayArrow else Icons.Default.Pause,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(if (state.isPaused) "Resume" else "Pause", fontSize = 12.sp)
                }
                if (state.source == CallSource.MANUAL) {
                    OutlinedButton(
                        onClick = onTestSpeakerToggle,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        border = BorderStroke(1.dp, EmeraldPrimary.copy(alpha = 0.6f)),
                        modifier = Modifier.height(34.dp)
                    ) {
                        Text("Test Speaker Guard", fontSize = 11.sp, color = EmeraldBright)
                    }
                }
                Spacer(Modifier.weight(1f))
                Button(
                    onClick = onStop,
                    colors = ButtonDefaults.buttonColors(containerColor = CrimsonRecord),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                    modifier = Modifier.height(34.dp)
                ) {
                    Icon(Icons.Default.Stop, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Stop", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

private val ObsidianBgDark = Color(0xFF090F12)

@Composable
private fun DateCategoryHeader(
    label: String,
    count: Int,
    isFirst: Boolean,
    isCollapsed: Boolean,
    onToggleCollapse: () -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = if (isFirst) 2.dp else 8.dp, bottom = 2.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onToggleCollapse)
            .padding(horizontal = 4.dp, vertical = 5.dp)
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(EmeraldPrimary)
        )
        Spacer(Modifier.width(7.dp))
        Text(
            text = label,
            color = EmeraldBright,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.2.sp
        )
        Spacer(Modifier.width(8.dp))
        Box(
            modifier = Modifier
                .weight(1f)
                .height(1.dp)
                .background(BorderSubtle.copy(alpha = 0.6f))
        )
        Spacer(Modifier.width(8.dp))
        Surface(
            color = if (isCollapsed) EmeraldContainer else ObsidianCard,
            shape = RoundedCornerShape(8.dp),
            border = BorderStroke(
                1.dp,
                if (isCollapsed) EmeraldPrimary.copy(alpha = 0.7f) else BorderSubtle.copy(alpha = 0.7f)
            )
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(start = 7.dp, end = 4.dp, top = 2.dp, bottom = 2.dp)
            ) {
                Text(
                    text = if (count == 1) "1 call" else "$count calls",
                    color = if (isCollapsed) EmeraldBright else TextSecondary,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium
                )
                Spacer(Modifier.width(2.dp))
                Icon(
                    imageVector = if (isCollapsed) Icons.Default.ExpandMore else Icons.Default.ExpandLess,
                    contentDescription = if (isCollapsed) "Expand day" else "Collapse day",
                    tint = if (isCollapsed) EmeraldBright else TextSecondary,
                    modifier = Modifier.size(14.dp)
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RecordingCard(
    recording: CallRecording,
    isSelected: Boolean,
    isPlaying: Boolean,
    isActiveInPlayer: Boolean,
    onPlayToggle: () -> Unit,
    onLongPress: () -> Unit,
    onShareClick: () -> Unit,
    onCloudClick: () -> Unit,
    onStarToggle: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val accent = Color(recording.source.accentHex)

    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (isSelected) EmeraldContainer else ObsidianCard
        ),
        border = BorderStroke(
            width = if (isActiveInPlayer || isSelected) 1.5.dp else 1.dp,
            color = when {
                isSelected -> EmeraldBright
                isActiveInPlayer -> EmeraldPrimary
                else -> BorderSubtle
            }
        ),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = onPlayToggle,
                onLongClick = onLongPress
            )
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
        ) {
            // Compact Play / Selected Avatar
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(if (isPlaying) EmeraldPrimary else accent.copy(alpha = 0.16f))
            ) {
                Icon(
                    imageVector = when {
                        isSelected -> Icons.Default.CheckCircle
                        isPlaying -> Icons.Default.Pause
                        else -> Icons.Default.PlayArrow
                    },
                    contentDescription = "Play",
                    tint = if (isPlaying) Color(0xFF022C22) else accent,
                    modifier = Modifier.size(18.dp)
                )
            }

            Spacer(Modifier.width(10.dp))

            Column(modifier = Modifier.weight(1f)) {
                val primaryTitle = when {
                    recording.contactName.isNotBlank() &&
                        recording.contactName != "Phone Call" &&
                        recording.contactName != "Normal Call" -> recording.contactName
                    recording.phoneNumber.isNotBlank() -> recording.phoneNumber
                    else -> recording.source.displayName
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = primaryTitle,
                        color = TextPrimary,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                        lineHeight = 16.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (recording.starred) {
                        Spacer(Modifier.width(4.dp))
                        Icon(Icons.Default.Star, contentDescription = null, tint = AmberWarning, modifier = Modifier.size(12.dp))
                    }
                }

                if (recording.phoneNumber.isNotBlank() && recording.phoneNumber != primaryTitle) {
                    Text(
                        text = recording.phoneNumber,
                        color = TextSecondary,
                        fontSize = 10.sp,
                        lineHeight = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Spacer(Modifier.height(2.dp))

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    // Explicit Call Type tag (Normal Call / WhatsApp Call / Telegram Call / etc.)
                    Surface(
                        color = accent.copy(alpha = 0.18f),
                        shape = RoundedCornerShape(5.dp)
                    ) {
                        Text(
                            text = recording.source.displayName,
                            color = accent,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                        )
                    }
                    Icon(
                        imageVector = when (recording.direction) {
                            CallDirection.INCOMING -> Icons.Default.CallReceived
                            CallDirection.OUTGOING -> Icons.Default.CallMade
                            CallDirection.MANUAL -> Icons.Default.Mic
                        },
                        contentDescription = null,
                        tint = TextSecondary,
                        modifier = Modifier.size(11.dp)
                    )
                    Text(
                        text = "${FormatUtils.formatShortTime(recording.startedAtMillis)} • ${FormatUtils.formatDuration(recording.durationMillis)} • ${FormatUtils.formatSize(recording.fileSizeBytes)}",
                        color = TextSecondary.copy(alpha = 0.9f),
                        fontSize = 10.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                if (recording.notes.isNotBlank()) {
                    Text(
                        text = recording.notes,
                        color = TextSecondary.copy(alpha = 0.8f),
                        fontSize = 10.sp,
                        lineHeight = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 1.dp)
                    )
                }
            }

            // Compact Cloud status button
            IconButton(onClick = onCloudClick, modifier = Modifier.size(30.dp)) {
                val (cloudIcon, cloudTint) = when (recording.syncStatus) {
                    SyncStatus.SYNCED -> Icons.Default.CloudDone to EmeraldPrimary
                    SyncStatus.UPLOADING, SyncStatus.QUEUED -> Icons.Default.CloudQueue to SkyCloud
                    SyncStatus.FAILED -> Icons.Default.CloudOff to CrimsonRecord
                    SyncStatus.LOCAL_ONLY -> Icons.Default.CloudUpload to TextSecondary
                }
                Icon(cloudIcon, contentDescription = "Cloud Sync", tint = cloudTint, modifier = Modifier.size(17.dp))
            }

            // Compact 1-tap Share button
            IconButton(onClick = onShareClick, modifier = Modifier.size(30.dp)) {
                Icon(Icons.Default.Share, contentDescription = "Share Call", tint = TextPrimary, modifier = Modifier.size(17.dp))
            }

            // Compact Overflow menu
            Box {
                IconButton(onClick = { menuExpanded = true }, modifier = Modifier.size(26.dp)) {
                    Icon(Icons.Default.MoreVert, contentDescription = "More", tint = TextSecondary, modifier = Modifier.size(16.dp))
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                    containerColor = ObsidianElevated
                ) {
                    DropdownMenuItem(
                        text = { Text(if (recording.starred) "Remove Star" else "Star Recording", color = TextPrimary) },
                        leadingIcon = {
                            Icon(
                                if (recording.starred) Icons.Default.Star else Icons.Default.StarBorder,
                                contentDescription = null,
                                tint = AmberWarning
                            )
                        },
                        onClick = { menuExpanded = false; onStarToggle() }
                    )
                    DropdownMenuItem(
                        text = { Text("Rename / Add Note", color = TextPrimary) },
                        leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null, tint = EmeraldBright) },
                        onClick = { menuExpanded = false; onEdit() }
                    )
                    DropdownMenuItem(
                        text = { Text("Upload to Google Drive", color = TextPrimary) },
                        leadingIcon = { Icon(Icons.Default.CloudUpload, contentDescription = null, tint = SkyCloud) },
                        onClick = { menuExpanded = false; onCloudClick() }
                    )
                    DropdownMenuItem(
                        text = { Text("Delete Recording", color = CrimsonRecord) },
                        leadingIcon = { Icon(Icons.Default.Delete, contentDescription = null, tint = CrimsonRecord) },
                        onClick = { menuExpanded = false; onDelete() }
                    )
                }
            }
        }
    }
}

@Composable
private fun MiniWaveformPlayer(
    recording: CallRecording,
    playback: PlaybackState,
    onTogglePlay: () -> Unit,
    onSeek: (Long) -> Unit,
    onSkipBack: () -> Unit,
    onSkipForward: () -> Unit,
    onCycleSpeed: () -> Unit,
    onToggleEarpiece: () -> Unit,
    onShare: () -> Unit,
    onClose: () -> Unit
) {
    val progress = if (playback.durationMs > 0L) {
        (playback.positionMs.toFloat() / playback.durationMs.toFloat()).coerceIn(0f, 1f)
    } else 0f

    Surface(
        color = ObsidianSurface,
        border = BorderStroke(1.dp, EmeraldPrimary.copy(alpha = 0.45f)),
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
        shadowElevation = 12.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    val playerTitle = when {
                        recording.contactName.isNotBlank() &&
                            recording.contactName != "Phone Call" &&
                            recording.contactName != "Normal Call" -> recording.contactName
                        recording.phoneNumber.isNotBlank() -> recording.phoneNumber
                        else -> recording.source.displayName
                    }
                    Text(
                        playerTitle,
                        color = TextPrimary,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        "${FormatUtils.formatDuration(playback.positionMs)} / ${FormatUtils.formatDuration(playback.durationMs)} • ${recording.source.displayName} • ${if (playback.useEarpiece) "Earpiece" else "Speaker"}",
                        color = TextSecondary,
                        fontSize = 11.sp
                    )
                }
                TextButton(onClick = onCycleSpeed, contentPadding = PaddingValues(horizontal = 6.dp)) {
                    Text("${playback.playbackSpeed}x", color = EmeraldBright, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
                IconButton(onClick = onToggleEarpiece, modifier = Modifier.size(34.dp)) {
                    Icon(
                        if (playback.useEarpiece) Icons.Default.Hearing else Icons.Default.VolumeUp,
                        contentDescription = if (playback.useEarpiece) "Playing on Earpiece" else "Playing on Loudspeaker",
                        tint = if (playback.useEarpiece) EmeraldBright else TextPrimary,
                        modifier = Modifier.size(20.dp)
                    )
                }
                IconButton(onClick = onShare, modifier = Modifier.size(34.dp)) {
                    Icon(Icons.Default.Share, contentDescription = "Share", tint = TextPrimary, modifier = Modifier.size(18.dp))
                }
                IconButton(onClick = onClose, modifier = Modifier.size(34.dp)) {
                    Icon(Icons.Default.Close, contentDescription = "Close", tint = TextSecondary, modifier = Modifier.size(18.dp))
                }
            }

            Spacer(Modifier.height(6.dp))

            // Interactive scrubbable waveform
            val bars = remember(recording.id, recording.waveform) {
                if (recording.waveform.isNotEmpty()) recording.waveform
                else List(48) { idx -> 0.2f + ((idx * 17) % 10) / 15f }
            }
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(34.dp)
                    .pointerInput(playback.durationMs) {
                        detectTapGestures { offset ->
                            val ratio = (offset.x / size.width).coerceIn(0f, 1f)
                            onSeek((ratio * playback.durationMs).toLong())
                        }
                    }
            ) {
                val barCount = bars.size
                val gap = 3.dp.toPx()
                val barWidth = ((size.width - gap * (barCount - 1)) / barCount).coerceAtLeast(2f)
                val midY = size.height / 2f
                bars.forEachIndexed { idx, amp ->
                    val frac = idx.toFloat() / barCount.toFloat()
                    val color = if (frac <= progress) EmeraldBright else BorderSubtle
                    val barH = (size.height * amp.coerceIn(0.12f, 1f)).coerceAtLeast(4f)
                    val x = idx * (barWidth + gap)
                    drawRoundRect(
                        color = color,
                        topLeft = Offset(x, midY - barH / 2f),
                        size = Size(barWidth, barH),
                        cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f)
                    )
                }
            }

            Spacer(Modifier.height(6.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onSkipBack) {
                    Icon(Icons.Default.Replay10, contentDescription = "-10s", tint = TextPrimary)
                }
                Spacer(Modifier.width(12.dp))
                Surface(
                    onClick = onTogglePlay,
                    shape = CircleShape,
                    color = EmeraldPrimary,
                    modifier = Modifier.size(44.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            if (playback.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = "Play/Pause",
                            tint = Color(0xFF022C22),
                            modifier = Modifier.size(26.dp)
                        )
                    }
                }
                Spacer(Modifier.width(12.dp))
                IconButton(onClick = onSkipForward) {
                    Icon(Icons.Default.Forward10, contentDescription = "+10s", tint = TextPrimary)
                }
            }
        }
    }
}

@Composable
private fun EmptyRecordingsState(
    hasAnyRecordings: Boolean,
    onStartManualTest: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(72.dp)
                .clip(CircleShape)
                .background(EmeraldContainer)
        ) {
            Icon(Icons.Default.Phone, contentDescription = null, tint = EmeraldBright, modifier = Modifier.size(34.dp))
        }
        Spacer(Modifier.height(16.dp))
        Text(
            if (hasAnyRecordings) "No matching calls found" else "Ready to Record Calls",
            color = TextPrimary,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(8.dp))
        Text(
            if (hasAnyRecordings) {
                "Try clearing your search or switching the filter chip above."
            } else {
                "Cellular, WhatsApp, and VoIP calls will appear here automatically with Safe Speaker Toggle Guard protecting your audio."
            },
            color = TextSecondary,
            fontSize = 13.sp,
            lineHeight = 19.sp
        )
        if (!hasAnyRecordings) {
            Spacer(Modifier.height(18.dp))
            Button(
                onClick = onStartManualTest,
                colors = ButtonDefaults.buttonColors(containerColor = EmeraldPrimary)
            ) {
                Icon(Icons.Default.Mic, contentDescription = null, tint = Color(0xFF022C22))
                Spacer(Modifier.width(8.dp))
                Text("Run Quick Audio Test", color = Color(0xFF022C22), fontWeight = FontWeight.Bold)
            }
        }
    }
}
