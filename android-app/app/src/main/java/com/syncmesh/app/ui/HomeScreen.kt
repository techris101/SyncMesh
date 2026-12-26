package com.syncmesh.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material.icons.rounded.SpeakerGroup
import androidx.compose.material.icons.rounded.SurroundSound
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.syncmesh.app.protocol.ChannelMode
import com.syncmesh.app.protocol.SyncMeshPresets
import com.syncmesh.app.service.SyncMeshState
import com.syncmesh.app.ui.theme.SyncMeshColors
import java.util.Locale
import kotlin.math.abs

@Composable
fun HomeScreen(
    state: SyncMeshState,
    onStartLead: () -> Unit,
    onStartFollow: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(SyncMeshColors.ObsidianBg)
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)
    ) {
        // Brand Header
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(54.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(
                            Brush.linearGradient(
                                listOf(
                                    SyncMeshColors.CyanContainer,
                                    SyncMeshColors.StudioSurfaceElevated
                                )
                            )
                        )
                        .border(
                            1.dp,
                            SyncMeshColors.CyanPrimary.copy(alpha = 0.55f),
                            RoundedCornerShape(16.dp)
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.GraphicEq,
                        contentDescription = "SyncMesh",
                        tint = SyncMeshColors.CyanPrimary,
                        modifier = Modifier.size(30.dp)
                    )
                }

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "SyncMesh",
                        style = MaterialTheme.typography.headlineLarge,
                        color = SyncMeshColors.TextPrimary
                    )
                    Text(
                        text = "48 kHz Multi-Speaker Spatial DSP",
                        style = MaterialTheme.typography.bodyMedium,
                        color = SyncMeshColors.TextSecondary
                    )
                }
            }

            // Local Network & Device Status Pill
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = SyncMeshColors.StudioSurface,
                border = BorderStroke(1.dp, SyncMeshColors.StudioBorder)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    val hasIp = hasValidLocalIp(state.localIp)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Wifi,
                            contentDescription = "Local Network",
                            tint = if (hasIp) {
                                SyncMeshColors.EmeraldSynced
                            } else {
                                SyncMeshColors.AmberSecondary
                            },
                            modifier = Modifier.size(18.dp)
                        )
                        Column {
                            Text(
                                text = state.deviceName.ifBlank { "Android Device" },
                                style = MaterialTheme.typography.titleSmall,
                                color = SyncMeshColors.TextPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "Local LAN / Hotspot IP",
                                style = MaterialTheme.typography.bodySmall,
                                color = SyncMeshColors.TextMuted
                            )
                        }
                    }

                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = SyncMeshColors.StudioCardInset,
                        border = BorderStroke(1.dp, SyncMeshColors.StudioBorderStrong)
                    ) {
                        Text(
                            text = if (hasIp) state.localIp else "No Wi-Fi",
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.sp,
                            color = if (hasIp) {
                                SyncMeshColors.CyanPrimary
                            } else {
                                SyncMeshColors.AmberSecondary
                            },
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                }
            }
        }

        Text(
            text = "SELECT NODE ROLE",
            style = MaterialTheme.typography.labelMedium,
            color = SyncMeshColors.TextMuted,
            modifier = Modifier.padding(top = 4.dp, start = 2.dp)
        )

        // LEAD Mode Card
        ModeSelectionCard(
            badge = "LEAD · MASTER CLOCK",
            title = "Stream & Control Deck",
            description = "Stream a local audio file, Android System Audio Capture, or test groove to this device and connected Bluetooth speakers with live spatial DSP.",
            tags = listOf("2.1 Woofer + Bar", "10-Band EQ", "Live Crossover"),
            ctaLabel = "Open Lead Control Deck",
            accentColor = SyncMeshColors.CyanPrimary,
            accentContainer = SyncMeshColors.CyanContainer,
            icon = Icons.Rounded.SpeakerGroup,
            onClick = onStartLead
        )

        // FOLLOW Mode Card
        ModeSelectionCard(
            badge = "FOLLOW · SYNCED SPEAKER",
            title = "Synced Speaker Node",
            description = "Auto-discover a Leader over Wi-Fi or mobile hotspot and output phase-locked, locally DSP-processed audio to this phone's Bluetooth speaker.",
            tags = listOf("Auto-Discover", "Sub-5ms Sync", "Remote DSP"),
            ctaLabel = "Start Listening as Follower",
            accentColor = SyncMeshColors.AmberSecondary,
            accentContainer = SyncMeshColors.AmberContainer,
            icon = Icons.Rounded.SurroundSound,
            onClick = onStartFollow
        )

        Spacer(modifier = Modifier.height(4.dp))

        // Protocol Footer Strip
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = SyncMeshColors.StudioCardInset,
            border = BorderStroke(1.dp, SyncMeshColors.StudioBorder)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Sensors,
                    contentDescription = null,
                    tint = SyncMeshColors.TextMuted,
                    modifier = Modifier.size(16.dp)
                )
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "SM01 · UDP 47470 Discovery · TCP 47471 Sync · UDP 47472 Audio",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.5.sp,
                        color = SyncMeshColors.TextMuted
                    )
                    if (state.statusMessage.isNotBlank()) {
                        Text(
                            text = state.statusMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = SyncMeshColors.TextSecondary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ModeSelectionCard(
    badge: String,
    title: String,
    description: String,
    tags: List<String>,
    ctaLabel: String,
    accentColor: Color,
    accentContainer: Color,
    icon: ImageVector,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(20.dp),
        color = SyncMeshColors.StudioSurface,
        border = BorderStroke(1.25.dp, accentColor.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        listOf(
                            accentColor.copy(alpha = 0.09f),
                            Color.Transparent
                        )
                    )
                )
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(52.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(accentContainer)
                        .border(1.dp, accentColor.copy(alpha = 0.5f), RoundedCornerShape(14.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = title,
                        tint = accentColor,
                        modifier = Modifier.size(28.dp)
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = badge,
                        style = MaterialTheme.typography.labelMedium,
                        color = accentColor
                    )
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleLarge,
                        color = SyncMeshColors.TextPrimary
                    )
                }
            }

            Text(
                text = description,
                style = MaterialTheme.typography.bodyMedium,
                color = SyncMeshColors.TextSecondary
            )

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                tags.forEach { tag ->
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = SyncMeshColors.StudioSurfaceElevated,
                        border = BorderStroke(1.dp, SyncMeshColors.StudioBorder)
                    ) {
                        Text(
                            text = tag,
                            style = MaterialTheme.typography.labelSmall,
                            color = SyncMeshColors.TextSecondary,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            StudioHairline()

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = ctaLabel,
                    style = MaterialTheme.typography.labelLarge,
                    color = accentColor
                )
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(accentColor.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "->",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp,
                        color = accentColor
                    )
                }
            }
        }
    }
}

// =========================================================================
// Shared Pro-Audio UI Primitives & Formatters (package-internal)
// =========================================================================

@Composable
internal fun StudioHairline(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(SyncMeshColors.StudioBorder)
    )
}

internal fun hasValidLocalIp(ip: String): Boolean =
    ip.isNotBlank() && ip != "0.0.0.0"

internal fun channelModeLabel(mode: ChannelMode): String = when (mode) {
    ChannelMode.STEREO -> "Stereo"
    ChannelMode.LEFT_ONLY -> "Left"
    ChannelMode.RIGHT_ONLY -> "Right"
    ChannelMode.MONO_SUM -> "Mono"
    ChannelMode.WIDE_360 -> "360° Wide"
}

internal fun channelModeShortLabel(mode: ChannelMode): String = when (mode) {
    ChannelMode.STEREO -> "STEREO"
    ChannelMode.LEFT_ONLY -> "LEFT"
    ChannelMode.RIGHT_ONLY -> "RIGHT"
    ChannelMode.MONO_SUM -> "MONO"
    ChannelMode.WIDE_360 -> "360°"
}

internal fun formatBandHz(hz: Int): String = when {
    hz >= 1000 -> "${hz / 1000}k"
    else -> "$hz"
}

internal fun formatDelayMs(delayMs: Int): String = when {
    delayMs > 0 -> "+$delayMs ms"
    else -> "$delayMs ms"
}

internal fun formatSignedDb(db: Float): String {
    val clean = if (abs(db) < 0.05f) 0f else db
    return if (clean > 0f) {
        String.format(Locale.US, "+%.1f dB", clean)
    } else {
        String.format(Locale.US, "%.1f dB", clean)
    }
}

@Composable
internal fun StereoVuMeter(
    rmsL: Float,
    rmsR: Float,
    modifier: Modifier = Modifier,
    compact: Boolean = false
) {
    val levelL = (rmsL * 1.6f).coerceIn(0f, 1f)
    val levelR = (rmsR * 1.6f).coerceIn(0f, 1f)
    val barHeight = if (compact) 5.dp else 7.dp
    val spacing = if (compact) 3.dp else 5.dp

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(spacing)
    ) {
        VuChannelRow(label = "L", level = levelL, barHeight = barHeight)
        VuChannelRow(label = "R", level = levelR, barHeight = barHeight)
    }
}

@Composable
private fun VuChannelRow(
    label: String,
    level: Float,
    barHeight: Dp
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            text = label,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            color = SyncMeshColors.TextMuted,
            modifier = Modifier.width(10.dp)
        )
        Canvas(
            modifier = Modifier
                .weight(1f)
                .height(barHeight)
        ) {
            val radius = CornerRadius(size.height / 2f, size.height / 2f)
            drawRoundRect(
                color = SyncMeshColors.StudioCardInset,
                size = size,
                cornerRadius = radius
            )
            if (level > 0.005f) {
                val fillW = (size.width * level).coerceIn(size.height, size.width)
                drawRoundRect(
                    brush = Brush.horizontalGradient(
                        0.0f to SyncMeshColors.EmeraldSynced,
                        0.68f to SyncMeshColors.CyanPrimary,
                        0.85f to SyncMeshColors.AmberSecondary,
                        1.0f to SyncMeshColors.RoseAlert
                    ),
                    size = Size(fillW, size.height),
                    cornerRadius = radius
                )
            }
        }
    }
}

@Composable
internal fun EqCurveCanvas(
    eqGainsDb: List<Float>,
    modifier: Modifier = Modifier,
    showLabels: Boolean = true
) {
    val bands = SyncMeshPresets.EQ_BANDS_HZ
    val count = bands.size
    val gains = List(count) { idx -> eqGainsDb.getOrElse(idx) { 0f }.coerceIn(-12f, 12f) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(SyncMeshColors.StudioCardInset)
            .border(1.dp, SyncMeshColors.StudioBorder, RoundedCornerShape(12.dp))
            .padding(horizontal = 10.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(84.dp)
        ) {
            val w = size.width
            val h = size.height
            val padX = 8.dp.toPx()
            val padY = 8.dp.toPx()
            val usableW = (w - padX * 2f).coerceAtLeast(1f)
            val usableH = (h - padY * 2f).coerceAtLeast(1f)
            val midY = padY + usableH / 2f

            // Horizontal dB reference lines (+12, +6, 0, -6, -12)
            val gridColor = SyncMeshColors.StudioBorder
            listOf(0f, 0.25f, 0.75f, 1f).forEach { frac ->
                val y = padY + usableH * frac
                drawLine(
                    color = gridColor.copy(alpha = 0.65f),
                    start = Offset(padX, y),
                    end = Offset(w - padX, y),
                    strokeWidth = 1f
                )
            }
            // Center 0 dB axis
            drawLine(
                color = SyncMeshColors.StudioBorderStrong,
                start = Offset(padX, midY),
                end = Offset(w - padX, midY),
                strokeWidth = 1.5f
            )

            if (count >= 2) {
                val points = gains.mapIndexed { idx, db ->
                    val x = padX + usableW * (idx.toFloat() / (count - 1).toFloat())
                    val y = midY - (db / 12f) * (usableH / 2f)
                    Offset(x, y)
                }

                // Vertical ticks per band
                points.forEach { pt ->
                    drawLine(
                        color = gridColor.copy(alpha = 0.4f),
                        start = Offset(pt.x, padY),
                        end = Offset(pt.x, h - padY),
                        strokeWidth = 1f
                    )
                }

                val linePath = Path().apply {
                    moveTo(points.first().x, points.first().y)
                    for (i in 1 until points.size) {
                        val prev = points[i - 1]
                        val curr = points[i]
                        val ctrlX = (prev.x + curr.x) / 2f
                        cubicTo(ctrlX, prev.y, ctrlX, curr.y, curr.x, curr.y)
                    }
                }

                val fillPath = Path().apply {
                    addPath(linePath)
                    lineTo(points.last().x, midY)
                    lineTo(points.first().x, midY)
                    close()
                }

                drawPath(
                    path = fillPath,
                    brush = Brush.verticalGradient(
                        listOf(
                            SyncMeshColors.CyanPrimary.copy(alpha = 0.28f),
                            SyncMeshColors.CyanPrimary.copy(alpha = 0.04f),
                            SyncMeshColors.AmberSecondary.copy(alpha = 0.20f)
                        )
                    )
                )

                drawPath(
                    path = linePath,
                    color = SyncMeshColors.CyanPrimary,
                    style = Stroke(
                        width = 2.2.dp.toPx(),
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round
                    )
                )

                points.forEachIndexed { idx, pt ->
                    val db = gains[idx]
                    val dotColor = when {
                        db > 0.25f -> SyncMeshColors.CyanPrimary
                        db < -0.25f -> SyncMeshColors.AmberSecondary
                        else -> SyncMeshColors.TextSecondary
                    }
                    drawCircle(
                        color = SyncMeshColors.StudioCardInset,
                        radius = 4.2.dp.toPx(),
                        center = pt
                    )
                    drawCircle(
                        color = dotColor,
                        radius = 2.8.dp.toPx(),
                        center = pt
                    )
                }
            }
        }

        if (showLabels) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                bands.forEach { hz ->
                    Text(
                        text = formatBandHz(hz),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.5.sp,
                        color = SyncMeshColors.TextMuted
                    )
                }
            }
        }
    }
}
