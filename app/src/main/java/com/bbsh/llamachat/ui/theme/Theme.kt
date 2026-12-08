package com.bbsh.llamachat.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

// Keep in sync with @color/background (the window shown before Compose draws).
private val Background = Color(0xFF0D0E12)

private val Violet = Color(0xFF9D8CFF)

private val DarkColors = darkColorScheme(
    primary = Violet,
    onPrimary = Color(0xFF15102E),
    primaryContainer = Color(0xFF3A2F7A),
    onPrimaryContainer = Color(0xFFE6E0FF),
    secondary = Color(0xFF7FD8C9),
    onSecondary = Color(0xFF00201B),
    tertiary = Color(0xFFFFB86B),
    error = Color(0xFFFF7A85),
    onError = Color(0xFF2E0A0E),
    background = Background,
    onBackground = Color(0xFFE7E8EE),
    surface = Background,
    onSurface = Color(0xFFE7E8EE),
    onSurfaceVariant = Color(0xFF9A9CAB),
    surfaceContainerLowest = Color(0xFF09090C),
    surfaceContainerLow = Color(0xFF13141A),
    surfaceContainer = Color(0xFF181A21),
    surfaceContainerHigh = Color(0xFF1F2129),
    surfaceContainerHighest = Color(0xFF272A33),
    outline = Color(0xFF3A3D49),
    outlineVariant = Color(0xFF262833),
)

/** Accent gradient: user bubbles, send button, logo. Deep enough for white text. */
val AccentGradient = Brush.linearGradient(listOf(Color(0xFF6C5CE7), Color(0xFF4A56D6)))
val OnAccent = Color.White

/** Model status dot. */
object StatusColors {
    val Ready = Color(0xFF5BE49B)
    val Busy = Color(0xFFFFC857)
    val Idle = Color(0xFF5E6170)
}

private val AppTypography = Typography().run {
    copy(
        titleLarge = titleLarge.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp),
        titleMedium = titleMedium.copy(fontWeight = FontWeight.SemiBold),
        bodyLarge = bodyLarge.copy(fontSize = 15.sp, lineHeight = 22.sp),
        labelSmall = labelSmall.copy(letterSpacing = 0.2.sp),
    )
}

/** Numbers that tick while a reply is generated: monospace so they don't jitter. */
val StatTextStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp, fontWeight = FontWeight.Medium)

/** Always dark, whatever the system setting. */
@Composable
fun LlamaChatTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = DarkColors, typography = AppTypography, content = content)
}
