package com.syncmesh.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Laptop
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.SpeakerGroup
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.syncmesh.app.protocol.CalibrationResult
import com.syncmesh.app.protocol.ChannelMode
import com.syncmesh.app.protocol.CustomPreset
import com.syncmesh.app.protocol.DspConfig
import com.syncmesh.app.protocol.LeadSourceType
import com.syncmesh.app.protocol.NodeCalibrationAlert
import com.syncmesh.app.protocol.NodeUiState
import com.syncmesh.app.protocol.SyncMeshPresets
import com.syncmesh.app.protocol.VolumeHealth
import com.syncmesh.app.service.SyncMeshState
import com.syncmesh.app.ui.theme.SyncMeshColors
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LeadScreen(
    state: SyncMeshState,
    selectedNodeId: String?,
    bannerMessage: String?,
    onDismissBanner: () -> Unit,
    onSelectNode: (String) -> Unit,
    onBackStop: () -> Unit,
    onPickLocalFile: () -> Unit,
    onRequestSystemAudio: () -> Unit,
    onDisableSystemAudio: () -> Unit,
    onSelectTestTone: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onApplyPreset: (presetId: String, swap21: Boolean?, wooferLpHz: Float?) -> Unit,
    onSaveCustomPreset: (String) -> Unit,
    onDeleteCustomPreset: (String) -> Unit,
    onUpdateNodeDsp: (String, DspConfig) -> Unit,
    onUpdateNodeDelay: (String, Int) -> Unit,
    onUpdateNodeVolume: (String, Float) -> Unit,
    onSetMasterVolume: (Float) -> Unit = {},
    onSetMasterTone: (bassDb: Float, trebleDb: Float) -> Unit = { _, _ -> },
    onRequestRoomCalibration: () -> Unit = {},
    onCancelRoomCalibration: () -> Unit = {},
    onClearCalibrationAlert: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    var showSavePresetDialog by remember { mutableStateOf(false) }
    var newPresetName by remember { mutableStateOf("") }

    val activeNode = state.nodes.firstOrNull { it.id == selectedNodeId }
        ?: state.nodes.firstOrNull { it.isLeader }
        ?: state.nodes.firstOrNull()

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = SyncMeshColors.ObsidianBg,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = SyncMeshColors.StudioSurface,
                    titleContentColor = SyncMeshColors.TextPrimary,
                    navigationIconContentColor = SyncMeshColors.TextPrimary
                ),
                navigationIcon = {
                    IconButton(onClick = onBackStop) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Stop Lead and Go Back"
                        )
                    }
                },
                title = {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "Lead Deck",
                            style = MaterialTheme.typography.titleMedium,
                            color = SyncMeshColors.TextPrimary,
                            maxLines = 1
                        )
                        val hasIp = hasValidLocalIp(state.localIp)
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Wifi,
                                contentDescription = null,
                                tint = if (hasIp) SyncMeshColors.CyanPrimary else SyncMeshColors.AmberSecondary,
                                modifier = Modifier.size(12.dp)
                            )
                            Text(
                                text = if (hasIp) state.localIp else "No Wi-Fi IP",
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 11.5.sp,
                                color = if (hasIp) SyncMeshColors.CyanPrimary else SyncMeshColors.AmberSecondary,
                                maxLines = 1
                            )
                        }
                    }
                },
                actions = {
                    val speakerCount = state.nodes.size
                    val multiSpeaker = speakerCount > 1
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = if (multiSpeaker) {
                            SyncMeshColors.EmeraldContainer
                        } else {
                            SyncMeshColors.CyanContainer
                        },
                        border = BorderStroke(
                            1.dp,
                            if (multiSpeaker) {
                                SyncMeshColors.EmeraldSynced.copy(alpha = 0.6f)
                            } else {
                                SyncMeshColors.CyanPrimary.copy(alpha = 0.55f)
                            }
                        ),
                        modifier = Modifier.padding(end = 12.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (multiSpeaker) {
                                            SyncMeshColors.EmeraldSynced
                                        } else {
                                            SyncMeshColors.CyanPrimary
                                        }
                                    )
                            )
                            Text(
                                text = "$speakerCount ${if (speakerCount == 1) "SPK" else "SPKS"}",
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.sp,
                                color = if (multiSpeaker) {
                                    SyncMeshColors.OnEmeraldContainer
                                } else {
                                    SyncMeshColors.OnCyanContainer
                                }
                            )
                        }
                    }
                }
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .navigationBarsPadding(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (!bannerMessage.isNullOrBlank()) {
                item(key = "banner") {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = SyncMeshColors.AmberContainer,
                        border = BorderStroke(1.dp, SyncMeshColors.AmberSecondary.copy(alpha = 0.55f))
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = bannerMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = SyncMeshColors.OnAmberContainer,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(
                                onClick = onDismissBanner,
                                modifier = Modifier.size(28.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "Dismiss",
                                    tint = SyncMeshColors.OnAmberContainer,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }
            }

            // 1. Audio Source & Transport Card
            item(key = "source_transport") {
                SourceTransportCard(
                    state = state,
                    onPickLocalFile = onPickLocalFile,
                    onRequestSystemAudio = onRequestSystemAudio,
                    onDisableSystemAudio = onDisableSystemAudio,
                    onSelectTestTone = onSelectTestTone,
                    onTogglePlayPause = onTogglePlayPause
                )
            }

            // 2. Master Unified System Control (Volume + Bass/Treble Tone Tilt)
            item(key = "master_control") {
                MasterSystemControlCard(
                    masterVolume = state.masterVolume,
                    masterBassDb = state.masterBassDb,
                    masterTrebleDb = state.masterTrebleDb,
                    isSystemAudioMode = state.leadSourceType == LeadSourceType.SYSTEM_AUDIO,
                    speakerCount = state.nodes.size,
                    onSetMasterVolume = onSetMasterVolume,
                    onSetMasterTone = onSetMasterTone
                )
            }

            // 3. One-Tap Auto-Calibrate Room (Phone Mic Acoustic Engine)
            item(key = "auto_calibrate") {
                AutoCalibrateRoomCard(
                    calibrating = state.calibrating,
                    progress = state.calibrationProgress,
                    stepLabel = state.calibrationStepLabel,
                    result = state.calibrationResult,
                    onStartCalibration = onRequestRoomCalibration,
                    onCancelCalibration = onCancelRoomCalibration,
                    onClearAlert = onClearCalibrationAlert
                )
            }

            // 4. One-Tap Room Presets Card
            item(key = "presets") {
                RoomPresetsCard(
                    activePresetId = state.activePresetId,
                    swap21Roles = state.swap21Roles,
                    wooferLpHz = state.wooferLpHz,
                    customPresets = state.customPresets,
                    onApplyPreset = onApplyPreset,
                    onOpenSaveDialog = {
                        newPresetName = ""
                        showSavePresetDialog = true
                    },
                    onDeleteCustomPreset = onDeleteCustomPreset
                )
            }

            // 3. Speaker Control Deck Card
            item(key = "speaker_deck") {
                SpeakerDeckCard(
                    nodes = state.nodes,
                    selectedNodeId = activeNode?.id,
                    onSelectNode = onSelectNode
                )
            }

            // 4. Live DSP Inspector for Selected Speaker
            if (activeNode != null) {
                item(key = "dsp_inspector") {
                    LiveDspInspectorCard(
                        node = activeNode,
                        onUpdateDsp = { dsp -> onUpdateNodeDsp(activeNode.id, dsp) },
                        onUpdateDelay = { delay -> onUpdateNodeDelay(activeNode.id, delay) },
                        onUpdateVolume = { vol -> onUpdateNodeVolume(activeNode.id, vol) }
                    )
                }
            }

            if (state.statusMessage.isNotBlank()) {
                item(key = "status_footer") {
                    Text(
                        text = state.statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = SyncMeshColors.TextMuted,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                    )
                }
            }
        }
    }

    if (showSavePresetDialog) {
        AlertDialog(
            onDismissRequest = { showSavePresetDialog = false },
            containerColor = SyncMeshColors.StudioSurface,
            titleContentColor = SyncMeshColors.TextPrimary,
            textContentColor = SyncMeshColors.TextSecondary,
            title = {
                Text(
                    text = "Save Custom Room Preset",
                    style = MaterialTheme.typography.titleLarge
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Saves the current Leader & Follower DSP curves so you can recall them with one tap.",
                        style = MaterialTheme.typography.bodySmall,
                        color = SyncMeshColors.TextSecondary
                    )
                    OutlinedTextField(
                        value = newPresetName,
                        onValueChange = { if (it.length <= 28) newPresetName = it },
                        singleLine = true,
                        label = { Text("Preset Name") },
                        placeholder = { Text("e.g. Late Night Bass") },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val trimmed = newPresetName.trim()
                        if (trimmed.isNotEmpty()) {
                            onSaveCustomPreset(trimmed)
                            showSavePresetDialog = false
                        }
                    },
                    enabled = newPresetName.trim().isNotEmpty(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = SyncMeshColors.CyanPrimary,
                        contentColor = SyncMeshColors.OnCyanPrimary
                    )
                ) {
                    Text("Save")
                }
            },
            dismissButton = {
                TextButton(onClick = { showSavePresetDialog = false }) {
                    Text("Cancel", color = SyncMeshColors.TextSecondary)
                }
            }
        )
    }
}

@Composable
private fun SourceTransportCard(
    state: SyncMeshState,
    onPickLocalFile: () -> Unit,
    onRequestSystemAudio: () -> Unit,
    onDisableSystemAudio: () -> Unit,
    onSelectTestTone: () -> Unit,
    onTogglePlayPause: () -> Unit
) {
    StudioCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "AUDIO SOURCE & TRANSPORT",
                style = MaterialTheme.typography.labelMedium,
                color = SyncMeshColors.TextMuted
            )
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = if (state.isPlaying) {
                    SyncMeshColors.EmeraldContainer
                } else {
                    SyncMeshColors.StudioSurfaceElevated
                }
            ) {
                Text(
                    text = if (state.isPlaying) "STREAMING" else "PAUSED",
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 10.sp,
                    color = if (state.isPlaying) {
                        SyncMeshColors.EmeraldSynced
                    } else {
                        SyncMeshColors.TextSecondary
                    },
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                )
            }
        }

        // 3 Source Selector Buttons
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            SourceOptionChip(
                label = "Local File",
                icon = Icons.Rounded.FolderOpen,
                selected = state.leadSourceType == LeadSourceType.FILE,
                onClick = onPickLocalFile,
                modifier = Modifier.weight(1f)
            )
            SourceOptionChip(
                label = "Sys Audio",
                icon = Icons.Rounded.Cast,
                selected = state.leadSourceType == LeadSourceType.SYSTEM_AUDIO,
                onClick = {
                    if (state.leadSourceType != LeadSourceType.SYSTEM_AUDIO || !state.hasSystemAudioPermission) {
                        onRequestSystemAudio()
                    }
                },
                modifier = Modifier.weight(1f)
            )
            SourceOptionChip(
                label = "Test Groove",
                icon = Icons.Rounded.MusicNote,
                selected = state.leadSourceType == LeadSourceType.TEST_TONE,
                onClick = onSelectTestTone,
                modifier = Modifier.weight(1f)
            )
        }

        // Current Source Readout + Play/Pause Transport
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = SyncMeshColors.StudioCardInset,
            border = BorderStroke(1.dp, SyncMeshColors.StudioBorder)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = when (state.leadSourceType) {
                            LeadSourceType.FILE -> "LOCAL AUDIO FILE"
                            LeadSourceType.SYSTEM_AUDIO -> {
                                if (state.hasSystemAudioPermission) {
                                    "SYSTEM AUDIO CAPTURE ACTIVE"
                                } else {
                                    "SYSTEM AUDIO CAPTURE"
                                }
                            }
                            LeadSourceType.TEST_TONE -> "2.1 CALIBRATION GROOVE"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = SyncMeshColors.CyanPrimary
                    )
                    Text(
                        text = state.leadSourceLabel.ifBlank { "Tap a source above to load audio" },
                        style = MaterialTheme.typography.titleSmall,
                        color = SyncMeshColors.TextPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Button(
                    onClick = onTogglePlayPause,
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (state.isPlaying) {
                            SyncMeshColors.AmberSecondary
                        } else {
                            SyncMeshColors.CyanPrimary
                        },
                        contentColor = if (state.isPlaying) {
                            SyncMeshColors.OnAmberSecondary
                        } else {
                            SyncMeshColors.OnCyanPrimary
                        }
                    ),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    Icon(
                        imageVector = if (state.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = if (state.isPlaying) "Pause" else "Play",
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (state.isPlaying) "Pause" else "Play",
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }

        if (state.leadSourceType == LeadSourceType.SYSTEM_AUDIO && state.hasSystemAudioPermission) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Capturing Android playback audio (MediaProjection)",
                    style = MaterialTheme.typography.bodySmall,
                    color = SyncMeshColors.EmeraldSynced,
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    onClick = onDisableSystemAudio,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = "Stop Capture",
                        color = SyncMeshColors.RoseAlert,
                        style = MaterialTheme.typography.labelMedium
                    )
                }
            }
        }
    }
}

@Composable
private fun SourceOptionChip(
    label: String,
    icon: ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = if (selected) SyncMeshColors.CyanContainer else SyncMeshColors.StudioSurfaceElevated,
        border = BorderStroke(
            width = if (selected) 1.3.dp else 1.dp,
            color = if (selected) SyncMeshColors.CyanPrimary else SyncMeshColors.StudioBorder
        )
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (selected) SyncMeshColors.CyanPrimary else SyncMeshColors.TextSecondary,
                modifier = Modifier.size(18.dp)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = if (selected) SyncMeshColors.OnCyanContainer else SyncMeshColors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun MasterSystemControlCard(
    masterVolume: Float,
    masterBassDb: Float,
    masterTrebleDb: Float,
    isSystemAudioMode: Boolean,
    speakerCount: Int,
    onSetMasterVolume: (Float) -> Unit,
    onSetMasterTone: (bassDb: Float, trebleDb: Float) -> Unit
) {
    val hasToneTilt = abs(masterBassDb) >= 0.25f || abs(masterTrebleDb) >= 0.25f
    StudioCard(borderColor = SyncMeshColors.CyanPrimary.copy(alpha = 0.35f)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.GraphicEq,
                    contentDescription = null,
                    tint = SyncMeshColors.CyanPrimary,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = "MASTER SYSTEM CONTROL",
                    style = MaterialTheme.typography.labelMedium,
                    color = SyncMeshColors.TextMuted
                )
            }
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = SyncMeshColors.CyanContainer
            ) {
                Text(
                    text = if (speakerCount > 1) "ALL $speakerCount SPKS" else "UNIFIED",
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 10.sp,
                    color = SyncMeshColors.CyanPrimary,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                )
            }
        }

        // Master System Volume Slider
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.VolumeUp,
                        contentDescription = "Master Volume",
                        tint = SyncMeshColors.EmeraldSynced,
                        modifier = Modifier.size(17.dp)
                    )
                    Text(
                        text = "Master System Volume",
                        style = MaterialTheme.typography.titleSmall,
                        color = SyncMeshColors.TextPrimary
                    )
                }
                Text(
                    text = "${(masterVolume * 100f).roundToInt()}%",
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                    color = SyncMeshColors.EmeraldSynced
                )
            }
            Slider(
                value = masterVolume.coerceIn(0f, 1f),
                onValueChange = { v -> onSetMasterVolume((v * 100f).roundToInt() / 100f) },
                valueRange = 0f..1f,
                colors = studioSliderColors(SyncMeshColors.EmeraldSynced)
            )
            Text(
                text = if (isSystemAudioMode) {
                    "Scales all calibrated speakers proportionally"
                } else {
                    "Hardware Vol ± buttons control all speakers"
                },
                style = MaterialTheme.typography.bodySmall,
                color = SyncMeshColors.TextMuted
            )
        }

        StudioHairline()

        // Unified Master Bass & Treble Tone Tilt
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "MASTER TONE TILT",
                    style = MaterialTheme.typography.labelSmall,
                    color = SyncMeshColors.TextMuted
                )
                if (hasToneTilt) {
                    TextButton(
                        onClick = { onSetMasterTone(0f, 0f) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = "Flat",
                            style = MaterialTheme.typography.labelMedium,
                            color = SyncMeshColors.CyanPrimary
                        )
                    }
                }
            }

            // Master Bass (-6..+6 dB)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "Bass",
                    style = MaterialTheme.typography.labelMedium,
                    color = SyncMeshColors.TextSecondary,
                    modifier = Modifier.width(46.dp)
                )
                Slider(
                    value = masterBassDb.coerceIn(-6f, 6f),
                    onValueChange = { v ->
                        val snapped = (v * 2f).roundToInt() / 2f
                        onSetMasterTone(snapped, masterTrebleDb)
                    },
                    valueRange = -6f..6f,
                    colors = studioSliderColors(
                        if (abs(masterBassDb) >= 0.25f) SyncMeshColors.CyanPrimary else SyncMeshColors.TextSecondary
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .height(34.dp)
                )
                Text(
                    text = formatSignedDb(masterBassDb),
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 11.sp,
                    color = if (abs(masterBassDb) >= 0.25f) SyncMeshColors.CyanPrimary else SyncMeshColors.TextSecondary,
                    modifier = Modifier.width(56.dp)
                )
            }

            // Master Treble (-6..+6 dB)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "Treble",
                    style = MaterialTheme.typography.labelMedium,
                    color = SyncMeshColors.TextSecondary,
                    modifier = Modifier.width(46.dp)
                )
                Slider(
                    value = masterTrebleDb.coerceIn(-6f, 6f),
                    onValueChange = { v ->
                        val snapped = (v * 2f).roundToInt() / 2f
                        onSetMasterTone(masterBassDb, snapped)
                    },
                    valueRange = -6f..6f,
                    colors = studioSliderColors(
                        if (abs(masterTrebleDb) >= 0.25f) SyncMeshColors.AmberSecondary else SyncMeshColors.TextSecondary
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .height(34.dp)
                )
                Text(
                    text = formatSignedDb(masterTrebleDb),
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 11.sp,
                    color = if (abs(masterTrebleDb) >= 0.25f) SyncMeshColors.AmberSecondary else SyncMeshColors.TextSecondary,
                    modifier = Modifier.width(56.dp)
                )
            }
        }
    }
}

@Composable
private fun AutoCalibrateRoomCard(
    calibrating: Boolean,
    progress: Float,
    stepLabel: String,
    result: CalibrationResult?,
    onStartCalibration: () -> Unit,
    onCancelCalibration: () -> Unit,
    onClearAlert: (String) -> Unit
) {
    val hasAlerts = !result?.alerts.isNullOrEmpty()
    val cardBorder = when {
        hasAlerts -> SyncMeshColors.RoseAlert.copy(alpha = 0.75f)
        calibrating -> SyncMeshColors.CyanPrimary.copy(alpha = 0.7f)
        result?.success == true -> SyncMeshColors.EmeraldSynced.copy(alpha = 0.45f)
        else -> SyncMeshColors.StudioBorder
    }

    StudioCard(borderColor = cardBorder) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = Icons.Rounded.AutoAwesome,
                    contentDescription = null,
                    tint = if (hasAlerts) SyncMeshColors.RoseAlert else SyncMeshColors.CyanPrimary,
                    modifier = Modifier.size(18.dp)
                )
                Column {
                    Text(
                        text = "AUTO-CALIBRATE ROOM",
                        style = MaterialTheme.typography.labelMedium,
                        color = SyncMeshColors.TextMuted
                    )
                    Text(
                        text = "Phone mic syncs Bluetooth delay, volume & room EQ",
                        style = MaterialTheme.typography.bodySmall,
                        color = SyncMeshColors.TextSecondary
                    )
                }
            }
        }

        if (calibrating) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                LinearProgressIndicator(
                    progress = { progress.coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(999.dp)),
                    color = SyncMeshColors.CyanPrimary,
                    trackColor = SyncMeshColors.StudioSurfaceElevated
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stepLabel.ifBlank { "Measuring room acoustics..." },
                        style = MaterialTheme.typography.bodySmall,
                        color = SyncMeshColors.CyanPrimary,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(
                        onClick = onCancelCalibration,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, SyncMeshColors.RoseAlert.copy(alpha = 0.7f)),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 5.dp)
                    ) {
                        Text(
                            text = "Cancel",
                            style = MaterialTheme.typography.labelMedium,
                            color = SyncMeshColors.RoseAlert
                        )
                    }
                }
            }
        } else {
            Button(
                onClick = onStartCalibration,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(13.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = SyncMeshColors.CyanPrimary,
                    contentColor = SyncMeshColors.OnCyanPrimary
                ),
                contentPadding = PaddingValues(vertical = 12.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.AutoAwesome,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (result != null) "Re-Calibrate Room" else "Auto-Calibrate Room",
                    fontWeight = FontWeight.Bold
                )
            }
        }

        if (result != null && !calibrating) {
            val ok = result.success && result.alerts.isEmpty()
            val chipBg = when {
                !result.success -> SyncMeshColors.RoseContainer
                ok -> SyncMeshColors.EmeraldContainer
                else -> SyncMeshColors.AmberContainer
            }
            val chipFg = when {
                !result.success -> SyncMeshColors.OnRoseContainer
                ok -> SyncMeshColors.OnEmeraldContainer
                else -> SyncMeshColors.OnAmberContainer
            }
            val chipIconColor = when {
                !result.success -> SyncMeshColors.RoseAlert
                ok -> SyncMeshColors.EmeraldSynced
                else -> SyncMeshColors.AmberSecondary
            }

            Surface(
                shape = RoundedCornerShape(11.dp),
                color = chipBg,
                border = BorderStroke(1.dp, chipIconColor.copy(alpha = 0.5f))
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 11.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = if (ok) Icons.Rounded.CheckCircle else Icons.Rounded.Warning,
                        contentDescription = null,
                        tint = chipIconColor,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = result.summary,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                        color = chipFg,
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            // Actionable RED Hardware Knob Alert Cards
            result.alerts.forEach { alert ->
                CalibrationRedAlertCard(
                    alert = alert,
                    onReCheck = onStartCalibration,
                    onDismiss = { onClearAlert(alert.nodeId) }
                )
            }
        }
    }
}

@Composable
private fun CalibrationRedAlertCard(
    alert: NodeCalibrationAlert,
    onReCheck: () -> Unit,
    onDismiss: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = SyncMeshColors.RoseContainer,
        border = BorderStroke(1.3.dp, SyncMeshColors.RoseAlert)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(11.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Warning,
                    contentDescription = "Speaker Volume Alert",
                    tint = SyncMeshColors.RoseAlert,
                    modifier = Modifier
                        .padding(top = 1.dp)
                        .size(18.dp)
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = if (alert.health == VolumeHealth.TOO_QUIET) {
                            "SPEAKER KNOB TOO LOW"
                        } else {
                            "SPEAKER KNOB TOO HIGH"
                        },
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 10.5.sp,
                        color = SyncMeshColors.RoseAlert
                    )
                    Text(
                        text = alert.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = SyncMeshColors.OnRoseContainer
                    )
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(24.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Dismiss Alert",
                        tint = SyncMeshColors.OnRoseContainer,
                        modifier = Modifier.size(15.dp)
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                Button(
                    onClick = onReCheck,
                    shape = RoundedCornerShape(9.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = SyncMeshColors.RoseAlert,
                        contentColor = SyncMeshColors.TextPrimary
                    ),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = "Re-Check",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

@Composable
private fun RoomPresetsCard(
    activePresetId: String,
    swap21Roles: Boolean,
    wooferLpHz: Float,
    customPresets: List<CustomPreset>,
    onApplyPreset: (presetId: String, swap21: Boolean?, wooferLpHz: Float?) -> Unit,
    onOpenSaveDialog: () -> Unit,
    onDeleteCustomPreset: (String) -> Unit
) {
    StudioCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "ONE-TAP ROOM PRESETS",
                style = MaterialTheme.typography.labelMedium,
                color = SyncMeshColors.TextMuted
            )
            Text(
                text = "Click-free crossfade",
                style = MaterialTheme.typography.bodySmall,
                color = SyncMeshColors.TextMuted
            )
        }

        val activeKey = activePresetId.trim().lowercase()
        val is21Active = activeKey in setOf("2.1", "2_1", "system_2_1", "boombest_nr4017", "2_1_woofer_bar")
        val isStereoActive = activeKey in setOf("stereo_split", "stereo_pair", "lr_split", "true_stereo")
        val isParty360Active = activeKey in setOf("party360", "party_360", "360")
        val isFlatActive = activeKey == "flat"

        // 2x2 Built-in Presets Grid
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                PresetTile(
                    title = "2.1 Woofer + Bar",
                    subtitle = "BoomBest + NR-4017",
                    selected = is21Active,
                    accentColor = SyncMeshColors.CyanPrimary,
                    onClick = { onApplyPreset("2_1", swap21Roles, wooferLpHz) },
                    modifier = Modifier.weight(1f)
                )
                PresetTile(
                    title = "True Stereo Pair",
                    subtitle = "Leader L · Follower R",
                    selected = isStereoActive,
                    accentColor = SyncMeshColors.CyanPrimary,
                    onClick = { onApplyPreset("stereo_pair", null, null) },
                    modifier = Modifier.weight(1f)
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                PresetTile(
                    title = "360° Party Mode",
                    subtitle = "Wide 1.5x + Bass/Air",
                    selected = isParty360Active,
                    accentColor = SyncMeshColors.AmberSecondary,
                    onClick = { onApplyPreset("party_360", null, null) },
                    modifier = Modifier.weight(1f)
                )
                PresetTile(
                    title = "Flat Reference",
                    subtitle = "Neutral Bypass",
                    selected = isFlatActive,
                    accentColor = SyncMeshColors.EmeraldSynced,
                    onClick = { onApplyPreset("flat", null, null) },
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // 2.1 Woofer + Bar Quick Tuning Bar
        if (is21Active) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = SyncMeshColors.StudioCardInset,
                border = BorderStroke(1.dp, SyncMeshColors.CyanPrimary.copy(alpha = 0.4f))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "2.1 SPEAKER ROLE SPLIT",
                                style = MaterialTheme.typography.labelSmall,
                                color = SyncMeshColors.CyanPrimary
                            )
                            Text(
                                text = if (!swap21Roles) {
                                    "Leader = Woofer · Follower = Soundbar"
                                } else {
                                    "Leader = Soundbar · Follower = Woofer"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = SyncMeshColors.TextPrimary
                            )
                        }
                        OutlinedButton(
                            onClick = { onApplyPreset("2_1", !swap21Roles, wooferLpHz) },
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, SyncMeshColors.CyanPrimary.copy(alpha = 0.7f)),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.SwapHoriz,
                                contentDescription = "Swap Bar and Woofer",
                                tint = SyncMeshColors.CyanPrimary,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(5.dp))
                            Text(
                                text = "Swap",
                                style = MaterialTheme.typography.labelMedium,
                                color = SyncMeshColors.CyanPrimary
                            )
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Woofer Low-Pass Cutoff",
                                style = MaterialTheme.typography.bodySmall,
                                color = SyncMeshColors.TextSecondary
                            )
                            Text(
                                text = "${wooferLpHz.roundToInt()} Hz",
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp,
                                color = SyncMeshColors.CyanPrimary
                            )
                        }
                        Slider(
                            value = wooferLpHz.coerceIn(80f, 400f),
                            onValueChange = { newHz ->
                                onApplyPreset("2_1", swap21Roles, newHz.roundToInt().toFloat())
                            },
                            valueRange = 80f..400f,
                            colors = studioSliderColors(SyncMeshColors.CyanPrimary)
                        )
                    }
                }
            }
        }

        StudioHairline()

        // Custom Presets Row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                onClick = onOpenSaveDialog,
                shape = RoundedCornerShape(10.dp),
                color = SyncMeshColors.StudioSurfaceElevated,
                border = BorderStroke(1.dp, SyncMeshColors.CyanPrimary.copy(alpha = 0.5f))
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = "Save Preset",
                        tint = SyncMeshColors.CyanPrimary,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = "Save Preset",
                        style = MaterialTheme.typography.labelMedium,
                        color = SyncMeshColors.CyanPrimary
                    )
                }
            }

            customPresets.forEach { preset ->
                val isSelected = activePresetId.equals(preset.name, ignoreCase = true) ||
                    activePresetId.equals("custom:${preset.name}", ignoreCase = true)
                Surface(
                    onClick = { onApplyPreset(preset.name, null, null) },
                    shape = RoundedCornerShape(10.dp),
                    color = if (isSelected) {
                        SyncMeshColors.AmberContainer
                    } else {
                        SyncMeshColors.StudioCardInset
                    },
                    border = BorderStroke(
                        1.dp,
                        if (isSelected) SyncMeshColors.AmberSecondary else SyncMeshColors.StudioBorder
                    )
                ) {
                    Row(
                        modifier = Modifier.padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = preset.name,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (isSelected) {
                                SyncMeshColors.OnAmberContainer
                            } else {
                                SyncMeshColors.TextPrimary
                            },
                            maxLines = 1
                        )
                        IconButton(
                            onClick = { onDeleteCustomPreset(preset.name) },
                            modifier = Modifier.size(22.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Delete ${preset.name}",
                                tint = SyncMeshColors.TextMuted,
                                modifier = Modifier.size(13.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PresetTile(
    title: String,
    subtitle: String,
    selected: Boolean,
    accentColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(13.dp),
        color = if (selected) accentColor.copy(alpha = 0.16f) else SyncMeshColors.StudioSurfaceElevated,
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) accentColor else SyncMeshColors.StudioBorder
        )
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = if (selected) accentColor else SyncMeshColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = SyncMeshColors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun SpeakerDeckCard(
    nodes: List<NodeUiState>,
    selectedNodeId: String?,
    onSelectNode: (String) -> Unit
) {
    StudioCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.SpeakerGroup,
                    contentDescription = null,
                    tint = SyncMeshColors.CyanPrimary,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = "SPEAKER CONTROL DECK",
                    style = MaterialTheme.typography.labelMedium,
                    color = SyncMeshColors.TextMuted
                )
            }
            Text(
                text = "Tap node to tune DSP",
                style = MaterialTheme.typography.bodySmall,
                color = SyncMeshColors.TextMuted
            )
        }

        if (nodes.isEmpty()) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = SyncMeshColors.StudioCardInset,
                border = BorderStroke(1.dp, SyncMeshColors.StudioBorder)
            ) {
                Text(
                    text = "Initializing audio engine nodes...",
                    style = MaterialTheme.typography.bodySmall,
                    color = SyncMeshColors.TextSecondary,
                    modifier = Modifier.padding(14.dp)
                )
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                nodes.forEach { node ->
                    val isSelected = node.id == selectedNodeId
                    SpeakerNodeRowCard(
                        node = node,
                        selected = isSelected,
                        onClick = { onSelectNode(node.id) }
                    )
                }
            }
        }
    }
}

@Composable
private fun SpeakerNodeRowCard(
    node: NodeUiState,
    selected: Boolean,
    onClick: () -> Unit
) {
    val hasVolumeAlert = node.volumeHealth != VolumeHealth.OK
    val accent = when {
        hasVolumeAlert -> SyncMeshColors.RoseAlert
        node.isLeader -> SyncMeshColors.CyanPrimary
        else -> SyncMeshColors.AmberSecondary
    }
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = when {
            hasVolumeAlert -> SyncMeshColors.RoseContainer.copy(alpha = 0.45f)
            selected -> SyncMeshColors.StudioSurfaceElevated
            else -> SyncMeshColors.StudioCardInset
        },
        border = BorderStroke(
            width = if (hasVolumeAlert || selected) 1.5.dp else 1.dp,
            color = when {
                hasVolumeAlert -> SyncMeshColors.RoseAlert
                selected -> accent
                else -> SyncMeshColors.StudioBorder
            }
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(9.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    val isWindows = node.platform.equals("windows", ignoreCase = true)
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(RoundedCornerShape(9.dp))
                            .background(accent.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = if (isWindows) Icons.Rounded.Laptop else Icons.Rounded.Smartphone,
                            contentDescription = node.platform,
                            tint = accent,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = node.name,
                                style = MaterialTheme.typography.titleSmall,
                                color = SyncMeshColors.TextPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (node.isLeader) {
                                Surface(
                                    shape = RoundedCornerShape(5.dp),
                                    color = SyncMeshColors.CyanContainer
                                ) {
                                    Text(
                                        text = "THIS DEVICE",
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 9.sp,
                                        color = SyncMeshColors.CyanPrimary,
                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                                    )
                                }
                            }
                        }
                        Text(
                            text = if (node.isLeader) {
                                "${node.platform.replaceFirstChar { it.uppercase() }} · Local Output"
                            } else {
                                "${node.platform.replaceFirstChar { it.uppercase() }} · ${node.ip} · ${
                                    String.format(Locale.US, "%.1f ms", node.rttMs)
                                }"
                            },
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.5.sp,
                            color = SyncMeshColors.TextMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                // Channel Mode Badge
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = accent.copy(alpha = 0.16f),
                    border = BorderStroke(1.dp, accent.copy(alpha = 0.45f))
                ) {
                    Text(
                        text = channelModeShortLabel(node.dsp.channelMode),
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 10.5.sp,
                        color = accent,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            // Delay, Volume, Crossover mini stats
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                MiniStatPill(label = "DLY", value = formatDelayMs(node.delayMs))
                MiniStatPill(
                    label = "VOL",
                    value = "${(node.volume * 100f).roundToInt()}%",
                    highlight = if (hasVolumeAlert) SyncMeshColors.RoseAlert else SyncMeshColors.TextPrimary
                )
                if (node.dsp.hpHz > 0f) {
                    MiniStatPill(label = "HP", value = "${node.dsp.hpHz.roundToInt()}Hz")
                }
                if (node.dsp.lpHz > 0f) {
                    MiniStatPill(label = "LP", value = "${node.dsp.lpHz.roundToInt()}Hz")
                }
                if (node.dsp.invertPhase) {
                    MiniStatPill(label = "Ø", value = "180°", highlight = SyncMeshColors.AmberSecondary)
                }
            }

            if (hasVolumeAlert && node.calibrationNote.isNotBlank()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(SyncMeshColors.RoseContainer)
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Warning,
                        contentDescription = null,
                        tint = SyncMeshColors.RoseAlert,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = node.calibrationNote,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 10.5.sp,
                        color = SyncMeshColors.OnRoseContainer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            StereoVuMeter(rmsL = node.rmsL, rmsR = node.rmsR, compact = true)
        }
    }
}

@Composable
private fun MiniStatPill(
    label: String,
    value: String,
    highlight: Color = SyncMeshColors.TextPrimary
) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = SyncMeshColors.StudioSurface,
        border = BorderStroke(1.dp, SyncMeshColors.StudioBorder)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                fontFamily = FontFamily.Monospace,
                fontSize = 9.5.sp,
                color = SyncMeshColors.TextMuted
            )
            Text(
                text = value,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                fontSize = 10.sp,
                color = highlight
            )
        }
    }
}

@Composable
private fun LiveDspInspectorCard(
    node: NodeUiState,
    onUpdateDsp: (DspConfig) -> Unit,
    onUpdateDelay: (Int) -> Unit,
    onUpdateVolume: (Float) -> Unit
) {
    val dsp = node.dsp
    val accent = if (node.isLeader) SyncMeshColors.CyanPrimary else SyncMeshColors.AmberSecondary

    StudioCard(borderColor = accent.copy(alpha = 0.5f)) {
        // Inspector Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Tune,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(18.dp)
                )
                Column {
                    Text(
                        text = "LIVE DSP INSPECTOR",
                        style = MaterialTheme.typography.labelSmall,
                        color = accent
                    )
                    Text(
                        text = node.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = SyncMeshColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Text(
                text = channelModeLabel(dsp.channelMode),
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 11.5.sp,
                color = accent
            )
        }

        StereoVuMeter(rmsL = node.rmsL, rmsR = node.rmsR, compact = false)

        StudioHairline()

        // 1. Channel Role Chips
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = "CHANNEL ROLE",
                style = MaterialTheme.typography.labelMedium,
                color = SyncMeshColors.TextMuted
            )
            val allModes = ChannelMode.entries
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                allModes.forEach { mode ->
                    val selected = dsp.channelMode == mode
                    Surface(
                        onClick = { onUpdateDsp(dsp.copy(channelMode = mode)) },
                        shape = RoundedCornerShape(10.dp),
                        color = if (selected) accent.copy(alpha = 0.2f) else SyncMeshColors.StudioSurfaceElevated,
                        border = BorderStroke(
                            1.dp,
                            if (selected) accent else SyncMeshColors.StudioBorder
                        )
                    ) {
                        Text(
                            text = channelModeLabel(mode),
                            style = MaterialTheme.typography.labelMedium,
                            color = if (selected) accent else SyncMeshColors.TextSecondary,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                        )
                    }
                }
            }
        }

        // 2. Stereo Width Slider
        val isWideActive = dsp.channelMode == ChannelMode.WIDE_360
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Stereo Width",
                        style = MaterialTheme.typography.titleSmall,
                        color = if (isWideActive) SyncMeshColors.TextPrimary else SyncMeshColors.TextSecondary
                    )
                    if (isWideActive) {
                        Surface(
                            shape = RoundedCornerShape(5.dp),
                            color = SyncMeshColors.CyanContainer
                        ) {
                            Text(
                                text = "360° ACTIVE",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold,
                                color = SyncMeshColors.CyanPrimary,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
                Text(
                    text = String.format(Locale.US, "%.2fx", dsp.stereoWidth),
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.sp,
                    color = if (isWideActive) SyncMeshColors.CyanPrimary else SyncMeshColors.TextSecondary
                )
            }
            Slider(
                value = dsp.stereoWidth.coerceIn(0f, 2f),
                onValueChange = { w ->
                    val snapped = (w * 20f).roundToInt() / 20f
                    onUpdateDsp(dsp.copy(stereoWidth = snapped))
                },
                valueRange = 0f..2f,
                colors = studioSliderColors(if (isWideActive) SyncMeshColors.CyanPrimary else SyncMeshColors.TextMuted)
            )
        }

        // 3. Phase Invert (180°) + Soft-Clip Limiter Toggles
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            StudioToggleTile(
                title = "Phase Invert",
                subtitle = if (dsp.invertPhase) "180° Flipped" else "0° Normal",
                checked = dsp.invertPhase,
                accentColor = SyncMeshColors.AmberSecondary,
                onCheckedChange = { checked -> onUpdateDsp(dsp.copy(invertPhase = checked)) },
                modifier = Modifier.weight(1f)
            )
            StudioToggleTile(
                title = "Limiter",
                subtitle = if (dsp.limiter) "tanh Active" else "Bypassed",
                checked = dsp.limiter,
                accentColor = SyncMeshColors.EmeraldSynced,
                onCheckedChange = { checked -> onUpdateDsp(dsp.copy(limiter = checked)) },
                modifier = Modifier.weight(1f)
            )
        }

        StudioHairline()

        // 4. Sync Delay Alignment (-300..+300 ms) + Nudge Buttons
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Bluetooth Sync Delay",
                    style = MaterialTheme.typography.titleSmall,
                    color = SyncMeshColors.TextPrimary
                )
                Text(
                    text = formatDelayMs(node.delayMs),
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp,
                    color = if (node.delayMs == 0) SyncMeshColors.TextSecondary else SyncMeshColors.CyanPrimary
                )
            }
            Slider(
                value = node.delayMs.toFloat().coerceIn(-300f, 300f),
                onValueChange = { onUpdateDelay(it.roundToInt()) },
                valueRange = -300f..300f,
                colors = studioSliderColors(SyncMeshColors.CyanPrimary)
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                DelayNudgeButton("-10", Modifier.weight(1f)) {
                    onUpdateDelay((node.delayMs - 10).coerceIn(-300, 300))
                }
                DelayNudgeButton("-5", Modifier.weight(1f)) {
                    onUpdateDelay((node.delayMs - 5).coerceIn(-300, 300))
                }
                DelayNudgeButton("0 ms", Modifier.weight(1f), highlighted = node.delayMs == 0) {
                    onUpdateDelay(0)
                }
                DelayNudgeButton("+5", Modifier.weight(1f)) {
                    onUpdateDelay((node.delayMs + 5).coerceIn(-300, 300))
                }
                DelayNudgeButton("+10", Modifier.weight(1f)) {
                    onUpdateDelay((node.delayMs + 10).coerceIn(-300, 300))
                }
            }
        }

        // 5. Volume Slider (0%..100%) with RED target marker & hardware knob alert when unbalanced
        val hasVolumeAlert = node.volumeHealth != VolumeHealth.OK
        val volColor = if (hasVolumeAlert) SyncMeshColors.RoseAlert else SyncMeshColors.EmeraldSynced
        val targetMarkerFrac = when (node.volumeHealth) {
            VolumeHealth.TOO_QUIET -> 0.85f
            VolumeHealth.TOO_LOUD -> 0.45f
            VolumeHealth.OK -> null
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = if (hasVolumeAlert) Icons.Rounded.Warning else Icons.AutoMirrored.Rounded.VolumeUp,
                        contentDescription = "Volume",
                        tint = if (hasVolumeAlert) SyncMeshColors.RoseAlert else SyncMeshColors.TextSecondary,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = "Speaker Volume",
                        style = MaterialTheme.typography.titleSmall,
                        color = if (hasVolumeAlert) SyncMeshColors.RoseAlert else SyncMeshColors.TextPrimary
                    )
                }
                Text(
                    text = "${(node.volume * 100f).roundToInt()}%",
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp,
                    color = volColor
                )
            }
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.CenterStart
            ) {
                Slider(
                    value = node.volume.coerceIn(0f, 1f),
                    onValueChange = { onUpdateVolume(it) },
                    valueRange = 0f..1f,
                    colors = studioSliderColors(volColor)
                )
                if (targetMarkerFrac != null) {
                    Canvas(
                        modifier = Modifier
                            .matchParentSize()
                            .padding(horizontal = 10.dp)
                    ) {
                        val markerX = size.width * targetMarkerFrac
                        val lineTop = size.height * 0.16f
                        val lineBottom = size.height * 0.84f
                        drawLine(
                            color = SyncMeshColors.RoseAlert,
                            start = Offset(markerX, lineTop),
                            end = Offset(markerX, lineBottom),
                            strokeWidth = 3.dp.toPx(),
                            cap = StrokeCap.Round
                        )
                    }
                }
            }
            if (hasVolumeAlert) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = SyncMeshColors.RoseContainer,
                    border = BorderStroke(1.dp, SyncMeshColors.RoseAlert.copy(alpha = 0.7f))
                ) {
                    Text(
                        text = node.calibrationNote.ifBlank {
                            if (node.volumeHealth == VolumeHealth.TOO_QUIET) {
                                "▲ Raise physical speaker knob / PC volume"
                            } else {
                                "▼ Lower physical speaker knob / PC volume"
                            }
                        },
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 10.5.sp,
                        color = SyncMeshColors.OnRoseContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 9.dp, vertical = 5.dp)
                    )
                }
            }
        }

        StudioHairline()

        // 6. Crossover Controls (HP & LP)
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                text = "BUTTERWORTH CROSSOVER",
                style = MaterialTheme.typography.labelMedium,
                color = SyncMeshColors.TextMuted
            )

            // High-Pass
            CrossoverControlBlock(
                label = "High-Pass (HP)",
                currentHz = dsp.hpHz,
                minHz = 20f,
                maxHz = 1000f,
                presets = listOf(0f to "Off", 40f to "40 Hz", 130f to "130 Hz"),
                accentColor = SyncMeshColors.CyanPrimary,
                onChangeHz = { hz -> onUpdateDsp(dsp.copy(hpHz = hz)) }
            )

            // Low-Pass
            CrossoverControlBlock(
                label = "Low-Pass (LP)",
                currentHz = dsp.lpHz,
                minHz = 60f,
                maxHz = 8000f,
                presets = listOf(0f to "Off", 180f to "180 Hz", 250f to "250 Hz"),
                accentColor = SyncMeshColors.AmberSecondary,
                onChangeHz = { hz -> onUpdateDsp(dsp.copy(lpHz = hz)) }
            )
        }

        StudioHairline()

        // 7. 10-Band Graphic / Parametric EQ
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = "10-BAND PARAMETRIC EQ",
                        style = MaterialTheme.typography.labelMedium,
                        color = SyncMeshColors.TextMuted
                    )
                    Text(
                        text = "-12 dB to +12 dB · Q = 1.41",
                        style = MaterialTheme.typography.bodySmall,
                        color = SyncMeshColors.TextMuted
                    )
                }
                OutlinedButton(
                    onClick = {
                        val flatGains = List(SyncMeshPresets.EQ_BANDS_HZ.size) { 0f }
                        onUpdateDsp(dsp.copy(eqGainsDb = flatGains))
                    },
                    shape = RoundedCornerShape(9.dp),
                    border = BorderStroke(1.dp, SyncMeshColors.StudioBorderStrong),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = "Flat EQ",
                        tint = SyncMeshColors.TextSecondary,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = "Flat EQ",
                        style = MaterialTheme.typography.labelMedium,
                        color = SyncMeshColors.TextPrimary
                    )
                }
            }

            EqCurveCanvas(eqGainsDb = dsp.eqGainsDb, showLabels = true)

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                val bands = SyncMeshPresets.EQ_BANDS_HZ
                bands.forEachIndexed { index, freqHz ->
                    val gainDb = dsp.eqGainsDb.getOrElse(index) { 0f }.coerceIn(-12f, 12f)
                    EqBandSliderRow(
                        freqLabel = "${formatBandHz(freqHz)} Hz",
                        gainDb = gainDb,
                        onGainChange = { newGain ->
                            val snapped = (newGain * 2f).roundToInt() / 2f
                            val updated = List(bands.size) { i ->
                                if (i == index) snapped else dsp.eqGainsDb.getOrElse(i) { 0f }
                            }
                            onUpdateDsp(dsp.copy(eqGainsDb = updated))
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun StudioToggleTile(
    title: String,
    subtitle: String,
    checked: Boolean,
    accentColor: Color,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = SyncMeshColors.StudioCardInset,
        border = BorderStroke(
            1.dp,
            if (checked) accentColor.copy(alpha = 0.55f) else SyncMeshColors.StudioBorder
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge,
                    color = SyncMeshColors.TextPrimary,
                    maxLines = 1
                )
                Text(
                    text = subtitle,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    color = if (checked) accentColor else SyncMeshColors.TextMuted,
                    maxLines = 1
                )
            }
            Switch(
                checked = checked,
                onCheckedChange = onCheckedChange,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = SyncMeshColors.ObsidianBg,
                    checkedTrackColor = accentColor,
                    uncheckedThumbColor = SyncMeshColors.TextSecondary,
                    uncheckedTrackColor = SyncMeshColors.StudioSurfaceElevated,
                    uncheckedBorderColor = SyncMeshColors.StudioBorderStrong
                )
            )
        }
    }
}

@Composable
private fun DelayNudgeButton(
    label: String,
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(9.dp),
        color = if (highlighted) {
            SyncMeshColors.CyanContainer
        } else {
            SyncMeshColors.StudioSurfaceElevated
        },
        border = BorderStroke(
            1.dp,
            if (highlighted) SyncMeshColors.CyanPrimary.copy(alpha = 0.6f) else SyncMeshColors.StudioBorder
        )
    ) {
        Box(
            modifier = Modifier.padding(vertical = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = label,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                fontSize = 11.sp,
                color = if (highlighted) SyncMeshColors.CyanPrimary else SyncMeshColors.TextPrimary
            )
        }
    }
}

@Composable
private fun CrossoverControlBlock(
    label: String,
    currentHz: Float,
    minHz: Float,
    maxHz: Float,
    presets: List<Pair<Float, String>>,
    accentColor: Color,
    onChangeHz: (Float) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.titleSmall,
                color = SyncMeshColors.TextPrimary
            )
            Text(
                text = if (currentHz <= 0f) "Off" else "${currentHz.roundToInt()} Hz",
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp,
                color = if (currentHz <= 0f) SyncMeshColors.TextMuted else accentColor
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            presets.forEach { (presetHz, presetLabel) ->
                val isSelected = if (presetHz == 0f) {
                    currentHz <= 0f
                } else {
                    abs(currentHz - presetHz) < 2f
                }
                Surface(
                    onClick = { onChangeHz(presetHz) },
                    shape = RoundedCornerShape(8.dp),
                    color = if (isSelected) accentColor.copy(alpha = 0.18f) else SyncMeshColors.StudioCardInset,
                    border = BorderStroke(
                        1.dp,
                        if (isSelected) accentColor else SyncMeshColors.StudioBorder
                    )
                ) {
                    Text(
                        text = presetLabel,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 11.sp,
                        color = if (isSelected) accentColor else SyncMeshColors.TextSecondary,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                    )
                }
            }
        }

        val sliderPos = hzToLogSlider(currentHz, minHz, maxHz)
        Slider(
            value = sliderPos,
            onValueChange = { pos ->
                onChangeHz(logSliderToHz(pos, minHz, maxHz))
            },
            valueRange = 0f..1f,
            colors = studioSliderColors(accentColor)
        )
    }
}

private fun hzToLogSlider(hz: Float, minHz: Float, maxHz: Float): Float {
    if (hz < minHz) return 0f
    val clamped = hz.coerceIn(minHz, maxHz)
    val frac = (ln(clamped / minHz) / ln(maxHz / minHz)).coerceIn(0f, 1f)
    return 0.05f + 0.95f * frac
}

private fun logSliderToHz(pos: Float, minHz: Float, maxHz: Float): Float {
    if (pos < 0.04f) return 0f
    val frac = ((pos - 0.05f) / 0.95f).coerceIn(0f, 1f)
    val hz = minHz.toDouble() * (maxHz.toDouble() / minHz.toDouble()).pow(frac.toDouble())
    return hz.roundToInt().toFloat()
}

@Composable
private fun EqBandSliderRow(
    freqLabel: String,
    gainDb: Float,
    onGainChange: (Float) -> Unit
) {
    val activeColor = when {
        gainDb > 0.25f -> SyncMeshColors.CyanPrimary
        gainDb < -0.25f -> SyncMeshColors.AmberSecondary
        else -> SyncMeshColors.TextSecondary
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = freqLabel,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            color = SyncMeshColors.TextSecondary,
            modifier = Modifier.width(50.dp)
        )
        Slider(
            value = gainDb,
            onValueChange = onGainChange,
            valueRange = -12f..12f,
            colors = studioSliderColors(activeColor),
            modifier = Modifier
                .weight(1f)
                .height(34.dp)
        )
        Text(
            text = formatSignedDb(gainDb),
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.SemiBold,
            fontSize = 11.sp,
            color = activeColor,
            modifier = Modifier.width(58.dp)
        )
    }
}

@Composable
internal fun StudioCard(
    modifier: Modifier = Modifier,
    borderColor: Color = SyncMeshColors.StudioBorder,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = SyncMeshColors.StudioSurface,
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(15.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            content()
        }
    }
}

@Composable
private fun studioSliderColors(accentColor: Color) = SliderDefaults.colors(
    thumbColor = accentColor,
    activeTrackColor = accentColor,
    inactiveTrackColor = SyncMeshColors.StudioBorderStrong
)
