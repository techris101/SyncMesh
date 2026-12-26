package com.syncmesh.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object SyncMeshColors {
    val ObsidianBg = Color(0xFF0B0F17)
    val StudioSurface = Color(0xFF141C2B)
    val StudioSurfaceElevated = Color(0xFF1E293B)
    val StudioCardInset = Color(0xFF0F1623)
    val StudioBorder = Color(0xFF283548)
    val StudioBorderStrong = Color(0xFF384B66)

    val CyanPrimary = Color(0xFF22D3EE)
    val OnCyanPrimary = Color(0xFF041F26)
    val CyanContainer = Color(0xFF103846)
    val OnCyanContainer = Color(0xFFA5F3FC)

    val AmberSecondary = Color(0xFFF59E0B)
    val OnAmberSecondary = Color(0xFF261700)
    val AmberContainer = Color(0xFF3D2A09)
    val OnAmberContainer = Color(0xFFFDE68A)

    val EmeraldSynced = Color(0xFF10B981)
    val OnEmeraldSynced = Color(0xFF032318)
    val EmeraldContainer = Color(0xFF0B3527)
    val OnEmeraldContainer = Color(0xFFA7F3D0)

    val RoseAlert = Color(0xFFF43F5E)
    val OnRoseAlert = Color(0xFF2B060D)
    val RoseContainer = Color(0xFF42101B)
    val OnRoseContainer = Color(0xFFFECDD3)

    val TextPrimary = Color(0xFFF1F5F9)
    val TextSecondary = Color(0xFF94A3B8)
    val TextMuted = Color(0xFF64748B)
}

private val SyncMeshDarkColorScheme = darkColorScheme(
    primary = SyncMeshColors.CyanPrimary,
    onPrimary = SyncMeshColors.OnCyanPrimary,
    primaryContainer = SyncMeshColors.CyanContainer,
    onPrimaryContainer = SyncMeshColors.OnCyanContainer,
    secondary = SyncMeshColors.AmberSecondary,
    onSecondary = SyncMeshColors.OnAmberSecondary,
    secondaryContainer = SyncMeshColors.AmberContainer,
    onSecondaryContainer = SyncMeshColors.OnAmberContainer,
    tertiary = SyncMeshColors.EmeraldSynced,
    onTertiary = SyncMeshColors.OnEmeraldSynced,
    tertiaryContainer = SyncMeshColors.EmeraldContainer,
    onTertiaryContainer = SyncMeshColors.OnEmeraldContainer,
    error = SyncMeshColors.RoseAlert,
    onError = SyncMeshColors.OnRoseAlert,
    errorContainer = SyncMeshColors.RoseContainer,
    onErrorContainer = SyncMeshColors.OnRoseContainer,
    background = SyncMeshColors.ObsidianBg,
    onBackground = SyncMeshColors.TextPrimary,
    surface = SyncMeshColors.StudioSurface,
    onSurface = SyncMeshColors.TextPrimary,
    surfaceVariant = SyncMeshColors.StudioSurfaceElevated,
    onSurfaceVariant = SyncMeshColors.TextSecondary,
    outline = SyncMeshColors.StudioBorderStrong,
    outlineVariant = SyncMeshColors.StudioBorder
)

val SyncMeshTypography = Typography(
    headlineLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 28.sp,
        lineHeight = 34.sp,
        letterSpacing = (-0.4).sp
    ),
    headlineMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 22.sp,
        lineHeight = 28.sp,
        letterSpacing = (-0.2).sp
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 18.sp,
        lineHeight = 24.sp
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp,
        lineHeight = 21.sp,
        letterSpacing = 0.1.sp
    ),
    titleSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        letterSpacing = 0.3.sp
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 21.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 19.sp
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        letterSpacing = 0.2.sp
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 11.sp,
        lineHeight = 15.sp,
        letterSpacing = 0.5.sp
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.2.sp
    )
)

@Composable
fun SyncMeshTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = SyncMeshDarkColorScheme,
        typography = SyncMeshTypography,
        content = content
    )
}
