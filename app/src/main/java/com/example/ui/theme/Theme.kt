package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val MeshDarkColorScheme = darkColorScheme(
    primary = SignalCyan,
    onPrimary = SignalCyanOn,
    primaryContainer = SignalCyanContainer,
    onPrimaryContainer = TextPrimary,
    secondary = MeshEmerald,
    onSecondary = SignalCyanOn,
    secondaryContainer = MeshEmeraldContainer,
    onSecondaryContainer = TextPrimary,
    tertiary = MeshAmber,
    onTertiary = SignalCyanOn,
    tertiaryContainer = MeshAmberContainer,
    onTertiaryContainer = TextPrimary,
    background = ObsidianBackground,
    onBackground = TextPrimary,
    surface = ObsidianSurface,
    onSurface = TextPrimary,
    surfaceVariant = ObsidianSurfaceHigh,
    onSurfaceVariant = TextSecondary,
    surfaceContainerLowest = ObsidianBackground,
    surfaceContainerLow = ObsidianSurface,
    surfaceContainer = ObsidianSurfaceHigh,
    surfaceContainerHigh = ObsidianSurfaceHighest,
    outline = ObsidianBorder,
    outlineVariant = ObsidianBorder,
    error = MeshDanger,
    onError = TextPrimary,
    errorContainer = MeshDangerContainer,
    onErrorContainer = TextPrimary,
)

private val MeshShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(18.dp),
    extraLarge = RoundedCornerShape(24.dp),
)

@Composable
fun MeshChatTheme(
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = MeshDarkColorScheme,
        typography = Typography,
        shapes = MeshShapes,
        content = content,
    )
}
