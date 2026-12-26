package com.syncmesh.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.syncmesh.app.protocol.DiscoveredLeader
import com.syncmesh.app.protocol.DspConfig
import com.syncmesh.app.protocol.SyncMeshPresets
import com.syncmesh.app.service.SyncMeshState
import com.syncmesh.app.ui.theme.SyncMeshColors
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FollowScreen(
    state: SyncMeshState,
    manualIp: String,
    onManualIpChange: (String) -> Unit,
    onConnectLeader: (ip: String, tcpPort: Int) -> Unit,
    onDisconnect: () -> Unit,
    onBackStop: () -> Unit,
    modifier: Modifier = Modifier
) {
    val connectionColor = when {
        state.followConnected && state.clockSynced -> SyncMeshColors.EmeraldSynced
        state.followConnected -> SyncMeshColors.AmberSecondary
        else -> SyncMeshColors.TextSecondary
    }
    val connectionBg = when {
        state.followConnected && state.clockSynced -> SyncMeshColors.EmeraldContainer
        state.followConnected -> SyncMeshColors.AmberContainer
        else -> SyncMeshColors.StudioSurfaceElevated
    }
    val connectionText = when {
        state.followConnected && state.clockSynced -> "LOCKED"
        state.followConnected -> "SYNCING"
        else -> "SCANNING"
    }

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
                            contentDescription = "Disconnect and Go Back"
                        )
                    }
                },
                title = {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "Follow Speaker Node",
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
                                tint = if (hasIp) SyncMeshColors.AmberSecondary else SyncMeshColors.TextMuted,
                                modifier = Modifier.size(12.dp)
                            )
                            Text(
                                text = if (hasIp) state.localIp else "No Wi-Fi IP",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.5.sp,
                                color = SyncMeshColors.TextSecondary,
                                maxLines = 1
                            )
                        }
                    }
                },
                actions = {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = connectionBg,
                        border = BorderStroke(1.dp, connectionColor.copy(alpha = 0.6f)),
                        modifier = Modifier.padding(end = 12.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(connectionColor)
                            )
                            Text(
                                text = connectionText,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.sp,
                                color = connectionColor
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
            // 1. Discovered Leaders & Manual Connect Card
            item(key = "leader_discovery") {
                LeaderDiscoveryCard(
                    discoveredLeaders = state.discoveredLeaders,
                    followConnected = state.followConnected,
                    connectedLeaderIp = state.followLeaderIp,
                    manualIp = manualIp,
                    onManualIpChange = onManualIpChange,
                    onConnectLeader = onConnectLeader,
                    onDisconnect = onDisconnect
                )
            }

            // 2. Sync Telemetry Card
            item(key = "sync_telemetry") {
                SyncTelemetryCard(state = state)
            }

            // 3. Live Synced DSP Status Card
            item(key = "synced_dsp") {
                LiveSyncedDspCard(
                    dsp = state.followDsp,
                    delayMs = state.followDelayMs,
                    volume = state.followVolume
                )
            }

            if (state.statusMessage.isNotBlank()) {
                item(key = "follow_status") {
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
}

@Composable
private fun LeaderDiscoveryCard(
    discoveredLeaders: List<DiscoveredLeader>,
    followConnected: Boolean,
    connectedLeaderIp: String,
    manualIp: String,
    onManualIpChange: (String) -> Unit,
    onConnectLeader: (ip: String, tcpPort: Int) -> Unit,
    onDisconnect: () -> Unit
) {
    StudioCard {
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
                    imageVector = Icons.Rounded.Sensors,
                    contentDescription = null,
                    tint = SyncMeshColors.CyanPrimary,
                    modifier = Modifier.size(17.dp)
                )
                Text(
                    text = "DISCOVERED LEADERS · UDP 47470",
                    style = MaterialTheme.typography.labelMedium,
                    color = SyncMeshColors.TextMuted
                )
            }
            Text(
                text = "${discoveredLeaders.size} found",
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = if (discoveredLeaders.isNotEmpty()) {
                    SyncMeshColors.EmeraldSynced
                } else {
                    SyncMeshColors.TextMuted
                }
            )
        }

        if (discoveredLeaders.isEmpty()) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = SyncMeshColors.StudioCardInset,
                border = BorderStroke(1.dp, SyncMeshColors.StudioBorder)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = "Listening for SyncMesh Leaders on Wi-Fi / Hotspot...",
                        style = MaterialTheme.typography.titleSmall,
                        color = SyncMeshColors.TextPrimary
                    )
                    Text(
                        text = "Start LEAD mode on your phone or Windows PC on the same network, or enter its IP address below.",
                        style = MaterialTheme.typography.bodySmall,
                        color = SyncMeshColors.TextSecondary
                    )
                }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                discoveredLeaders.forEach { leader ->
                    val isCurrent = followConnected && connectedLeaderIp == leader.ip
                    Surface(
                        shape = RoundedCornerShape(13.dp),
                        color = SyncMeshColors.StudioCardInset,
                        border = BorderStroke(
                            1.dp,
                            if (isCurrent) {
                                SyncMeshColors.EmeraldSynced.copy(alpha = 0.7f)
                            } else {
                                SyncMeshColors.StudioBorder
                            }
                        )
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(
                                    text = leader.name.ifBlank { "SyncMesh Leader" },
                                    style = MaterialTheme.typography.titleSmall,
                                    color = SyncMeshColors.TextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "${leader.ip}:${leader.tcpPort} · UDP ${leader.udpPort}",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    color = SyncMeshColors.CyanPrimary
                                )
                            }

                            if (isCurrent) {
                                Surface(
                                    shape = RoundedCornerShape(9.dp),
                                    color = SyncMeshColors.EmeraldContainer
                                ) {
                                    Text(
                                        text = "Connected",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = SyncMeshColors.EmeraldSynced,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
                                    )
                                }
                            } else {
                                Button(
                                    onClick = { onConnectLeader(leader.ip, leader.tcpPort) },
                                    shape = RoundedCornerShape(10.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = SyncMeshColors.CyanPrimary,
                                        contentColor = SyncMeshColors.OnCyanPrimary
                                    ),
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                                ) {
                                    Text("Connect", fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                }
            }
        }

        StudioHairline()

        // Manual IP Fallback
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = "MANUAL LEADER IP",
                style = MaterialTheme.typography.labelMedium,
                color = SyncMeshColors.TextMuted
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = manualIp,
                    onValueChange = onManualIpChange,
                    singleLine = true,
                    placeholder = { Text("192.168.43.1") },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Done
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            if (manualIp.trim().isNotEmpty()) {
                                onConnectLeader(manualIp.trim(), 47471)
                            }
                        }
                    ),
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = { onConnectLeader(manualIp.trim(), 47471) },
                    enabled = manualIp.trim().isNotEmpty(),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = SyncMeshColors.AmberSecondary,
                        contentColor = SyncMeshColors.OnAmberSecondary
                    ),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp)
                ) {
                    Text("Connect", fontWeight = FontWeight.Bold)
                }
            }
        }

        if (followConnected) {
            OutlinedButton(
                onClick = onDisconnect,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, SyncMeshColors.RoseAlert.copy(alpha = 0.65f))
            ) {
                Icon(
                    imageVector = Icons.Rounded.LinkOff,
                    contentDescription = "Disconnect",
                    tint = SyncMeshColors.RoseAlert,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Disconnect from Leader",
                    color = SyncMeshColors.RoseAlert,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

@Composable
private fun SyncTelemetryCard(state: SyncMeshState) {
    val locked = state.followConnected && state.clockSynced
    StudioCard(
        borderColor = if (locked) {
            SyncMeshColors.EmeraldSynced.copy(alpha = 0.5f)
        } else {
            SyncMeshColors.StudioBorder
        }
    ) {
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
                    imageVector = if (locked) Icons.Rounded.CheckCircle else Icons.Rounded.GraphicEq,
                    contentDescription = null,
                    tint = if (locked) SyncMeshColors.EmeraldSynced else SyncMeshColors.AmberSecondary,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = "SYNC TELEMETRY",
                    style = MaterialTheme.typography.labelMedium,
                    color = SyncMeshColors.TextMuted
                )
            }
            Text(
                text = if (locked) "Clock Locked" else if (state.followConnected) "Locking Clock..." else "Idle",
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                fontSize = 11.sp,
                color = if (locked) SyncMeshColors.EmeraldSynced else SyncMeshColors.TextMuted
            )
        }

        // Connected Leader Banner
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = SyncMeshColors.StudioCardInset,
            border = BorderStroke(1.dp, SyncMeshColors.StudioBorder)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (state.followConnected) {
                            state.followLeaderName.ifBlank { "SyncMesh Leader" }
                        } else {
                            "Not Connected"
                        },
                        style = MaterialTheme.typography.titleSmall,
                        color = SyncMeshColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (state.followConnected && state.followLeaderIp.isNotBlank()) {
                            "Leader IP: ${state.followLeaderIp}"
                        } else {
                            "Select a discovered Leader or enter IP"
                        },
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = SyncMeshColors.TextSecondary
                    )
                }
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (state.isPlaying && state.followConnected) {
                        SyncMeshColors.EmeraldContainer
                    } else {
                        SyncMeshColors.StudioSurfaceElevated
                    }
                ) {
                    Text(
                        text = if (state.isPlaying && state.followConnected) "PLAYING" else "STANDBY",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 10.sp,
                        color = if (state.isPlaying && state.followConnected) {
                            SyncMeshColors.EmeraldSynced
                        } else {
                            SyncMeshColors.TextMuted
                        },
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }
        }

        // Row 1: Clock Offset, RTT, Sync Delay
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            TelemetryMetricTile(
                label = "CLOCK OFFSET",
                value = if (state.clockOffsetMs >= 0) "+${state.clockOffsetMs} ms" else "${state.clockOffsetMs} ms",
                valueColor = if (locked) SyncMeshColors.EmeraldSynced else SyncMeshColors.TextSecondary,
                modifier = Modifier.weight(1f)
            )
            TelemetryMetricTile(
                label = "RTT",
                value = String.format(Locale.US, "%.1f ms", state.rttMs),
                valueColor = if (state.rttMs > 30f) SyncMeshColors.AmberSecondary else SyncMeshColors.CyanPrimary,
                modifier = Modifier.weight(1f)
            )
            TelemetryMetricTile(
                label = "DELAY",
                value = formatDelayMs(state.followDelayMs),
                valueColor = SyncMeshColors.TextPrimary,
                modifier = Modifier.weight(1f)
            )
        }

        // Row 2: RX Packets, Dropped Late, Silence Fills
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            TelemetryMetricTile(
                label = "RX PACKETS",
                value = state.rxPackets.toString(),
                valueColor = SyncMeshColors.CyanPrimary,
                modifier = Modifier.weight(1f)
            )
            TelemetryMetricTile(
                label = "DROPPED LATE",
                value = state.droppedLate.toString(),
                valueColor = if (state.droppedLate > 0L) SyncMeshColors.RoseAlert else SyncMeshColors.TextSecondary,
                modifier = Modifier.weight(1f)
            )
            TelemetryMetricTile(
                label = "SILENCE FILLS",
                value = state.silenceFrames.toString(),
                valueColor = if (state.silenceFrames > 0L) SyncMeshColors.AmberSecondary else SyncMeshColors.TextSecondary,
                modifier = Modifier.weight(1f)
            )
        }

        // Live L/R Level Bars
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(
                text = "OUTPUT LEVEL (POST-DSP)",
                style = MaterialTheme.typography.labelSmall,
                color = SyncMeshColors.TextMuted
            )
            StereoVuMeter(rmsL = state.rmsL, rmsR = state.rmsR, compact = false)
        }
    }
}

@Composable
private fun TelemetryMetricTile(
    label: String,
    value: String,
    valueColor: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(11.dp),
        color = SyncMeshColors.StudioCardInset,
        border = BorderStroke(1.dp, SyncMeshColors.StudioBorder)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Text(
                text = label,
                fontFamily = FontFamily.Monospace,
                fontSize = 9.sp,
                color = SyncMeshColors.TextMuted,
                maxLines = 1
            )
            Text(
                text = value,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp,
                color = valueColor,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun LiveSyncedDspCard(
    dsp: DspConfig,
    delayMs: Int,
    volume: Float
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
                    imageVector = Icons.Rounded.Tune,
                    contentDescription = null,
                    tint = SyncMeshColors.AmberSecondary,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = "LIVE SYNCED DSP (FROM LEADER)",
                    style = MaterialTheme.typography.labelMedium,
                    color = SyncMeshColors.TextMuted
                )
            }
            Surface(
                shape = RoundedCornerShape(7.dp),
                color = SyncMeshColors.CyanContainer
            ) {
                Text(
                    text = channelModeShortLabel(dsp.channelMode),
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 10.5.sp,
                    color = SyncMeshColors.CyanPrimary,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                )
            }
        }

        // 2x4 Readout Grid for All Synced DSP Parameters
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TelemetryMetricTile(
                    label = "CHANNEL ROLE",
                    value = channelModeLabel(dsp.channelMode),
                    valueColor = SyncMeshColors.CyanPrimary,
                    modifier = Modifier.weight(1f)
                )
                TelemetryMetricTile(
                    label = "STEREO WIDTH",
                    value = String.format(Locale.US, "%.2fx", dsp.stereoWidth),
                    valueColor = SyncMeshColors.TextPrimary,
                    modifier = Modifier.weight(1f)
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TelemetryMetricTile(
                    label = "HIGH-PASS",
                    value = if (dsp.hpHz <= 0f) "Off" else "${dsp.hpHz.roundToInt()} Hz",
                    valueColor = if (dsp.hpHz > 0f) SyncMeshColors.CyanPrimary else SyncMeshColors.TextMuted,
                    modifier = Modifier.weight(1f)
                )
                TelemetryMetricTile(
                    label = "LOW-PASS",
                    value = if (dsp.lpHz <= 0f) "Off" else "${dsp.lpHz.roundToInt()} Hz",
                    valueColor = if (dsp.lpHz > 0f) SyncMeshColors.AmberSecondary else SyncMeshColors.TextMuted,
                    modifier = Modifier.weight(1f)
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TelemetryMetricTile(
                    label = "PHASE INVERT",
                    value = if (dsp.invertPhase) "180° Flipped" else "Normal (0°)",
                    valueColor = if (dsp.invertPhase) SyncMeshColors.AmberSecondary else SyncMeshColors.TextSecondary,
                    modifier = Modifier.weight(1f)
                )
                TelemetryMetricTile(
                    label = "SOFT LIMITER",
                    value = if (dsp.limiter) "Active" else "Bypassed",
                    valueColor = if (dsp.limiter) SyncMeshColors.EmeraldSynced else SyncMeshColors.TextMuted,
                    modifier = Modifier.weight(1f)
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TelemetryMetricTile(
                    label = "SYNC DELAY",
                    value = formatDelayMs(delayMs),
                    valueColor = SyncMeshColors.TextPrimary,
                    modifier = Modifier.weight(1f)
                )
                TelemetryMetricTile(
                    label = "OUTPUT VOLUME",
                    value = "${(volume * 100f).roundToInt()}%",
                    valueColor = SyncMeshColors.EmeraldSynced,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // Visual 10-Band EQ Curve
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "10-BAND EQ CURVE",
                    style = MaterialTheme.typography.labelSmall,
                    color = SyncMeshColors.TextMuted
                )
                val maxBoost = dsp.eqGainsDb.maxOfOrNull { abs(it) } ?: 0f
                Text(
                    text = if (maxBoost < 0.05f) "Flat (0.0 dB)" else "Active EQ",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.5.sp,
                    color = if (maxBoost < 0.05f) SyncMeshColors.TextMuted else SyncMeshColors.CyanPrimary
                )
            }

            EqCurveCanvas(eqGainsDb = dsp.eqGainsDb, showLabels = true)

            // Per-band compact dB values row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                SyncMeshPresets.EQ_BANDS_HZ.indices.forEach { idx ->
                    val db = dsp.eqGainsDb.getOrElse(idx) { 0f }
                    val label = if (abs(db) < 0.05f) {
                        "0"
                    } else if (db > 0f) {
                        String.format(Locale.US, "+%.0f", db)
                    } else {
                        String.format(Locale.US, "%.0f", db)
                    }
                    Text(
                        text = label,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.5.sp,
                        fontWeight = if (abs(db) >= 0.5f) FontWeight.Bold else FontWeight.Normal,
                        color = when {
                            db > 0.25f -> SyncMeshColors.CyanPrimary
                            db < -0.25f -> SyncMeshColors.AmberSecondary
                            else -> SyncMeshColors.TextMuted
                        }
                    )
                }
            }
        }
    }
}
