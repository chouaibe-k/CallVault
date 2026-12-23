package com.chouaibe.callvault.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val ObsidianBg = Color(0xFF090F12)
val ObsidianSurface = Color(0xFF10191E)
val ObsidianCard = Color(0xFF152229)
val ObsidianElevated = Color(0xFF1C2D36)
val EmeraldPrimary = Color(0xFF10B981)
val EmeraldBright = Color(0xFF34D399)
val EmeraldContainer = Color(0xFF0B3B2E)
val TealSecondary = Color(0xFF2DD4BF)
val AmberWarning = Color(0xFFF59E0B)
val CrimsonRecord = Color(0xFFEF4444)
val SkyCloud = Color(0xFF38BDF8)
val TextPrimary = Color(0xFFF1F5F9)
val TextSecondary = Color(0xFF94A3B8)
val BorderSubtle = Color(0xFF223540)

private val CallVaultDarkScheme = darkColorScheme(
    primary = EmeraldPrimary,
    onPrimary = Color(0xFF022C22),
    primaryContainer = EmeraldContainer,
    onPrimaryContainer = EmeraldBright,
    secondary = TealSecondary,
    onSecondary = Color(0xFF042F2E),
    tertiary = SkyCloud,
    background = ObsidianBg,
    onBackground = TextPrimary,
    surface = ObsidianSurface,
    onSurface = TextPrimary,
    surfaceVariant = ObsidianCard,
    onSurfaceVariant = TextSecondary,
    outline = BorderSubtle,
    error = CrimsonRecord,
    onError = Color.White
)

@Composable
fun CallVaultTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = CallVaultDarkScheme,
        content = content
    )
}
