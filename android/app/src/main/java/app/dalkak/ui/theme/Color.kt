package app.dalkak.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/** Material 3 `ColorScheme`에 자리가 없는 토큰. docs/DESIGN.md 3절. */
data class DalkakExtraColors(
    val roleWhen: Color,
    val roleIf: Color,
    val roleDo: Color,
    val success: Color,
    val warning: Color,
)

val LightExtraColors = DalkakExtraColors(
    roleWhen = Color(0xFFE8590C),
    roleIf = Color(0xFF7048E8),
    roleDo = Color(0xFF0C8599),
    success = Color(0xFF2F9E44),
    warning = Color(0xFFF08C00),
)

val DarkExtraColors = DalkakExtraColors(
    roleWhen = Color(0xFFFFA066),
    roleIf = Color(0xFFB197FC),
    roleDo = Color(0xFF66D9E8),
    success = Color(0xFF69DB7C),
    warning = Color(0xFFFFD43B),
)

val LocalDalkakColors = staticCompositionLocalOf { LightExtraColors }

// 대응: surface=surface/background, surfaceContainer*=surfaceContainer, text=onSurface,
// sub=onSurfaceVariant, outlineStrong=outline(3:1 경계), outline=outlineVariant(장식 구분선).
// onPrimary와 다크 onPrimaryContainer는 DESIGN.md 표에 없어 목업 값을 쓴다.
val LightScheme: ColorScheme = lightColorScheme(
    primary = Color(0xFF3D5AFE),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE3E8FF),
    onPrimaryContainer = Color(0xFF1B1C22),
    secondary = Color(0xFF3D5AFE),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE3E8FF),
    onSecondaryContainer = Color(0xFF1B1C22),
    background = Color(0xFFFAFAFC),
    onBackground = Color(0xFF1B1C22),
    surface = Color(0xFFFAFAFC),
    onSurface = Color(0xFF1B1C22),
    onSurfaceVariant = Color(0xFF5A5D69),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFFFFFF),
    surfaceContainer = Color(0xFFFFFFFF),
    surfaceContainerHigh = Color(0xFFFFFFFF),
    surfaceContainerHighest = Color(0xFFFFFFFF),
    outline = Color(0xFF8B8E9E),
    outlineVariant = Color(0xFFE2E3EA),
    error = Color(0xFFE03131),
    onError = Color(0xFFFAFAFC),
)

val DarkScheme: ColorScheme = darkColorScheme(
    primary = Color(0xFFB4C0FF),
    onPrimary = Color(0xFF0F1A5C),
    primaryContainer = Color(0xFF2A3170),
    onPrimaryContainer = Color(0xFFE6E7EE),
    secondary = Color(0xFFB4C0FF),
    onSecondary = Color(0xFF0F1A5C),
    secondaryContainer = Color(0xFF2A3170),
    onSecondaryContainer = Color(0xFFE6E7EE),
    background = Color(0xFF121318),
    onBackground = Color(0xFFE6E7EE),
    surface = Color(0xFF121318),
    onSurface = Color(0xFFE6E7EE),
    onSurfaceVariant = Color(0xFFA3A6B3),
    surfaceContainerLowest = Color(0xFF1C1D24),
    surfaceContainerLow = Color(0xFF1C1D24),
    surfaceContainer = Color(0xFF1C1D24),
    surfaceContainerHigh = Color(0xFF1C1D24),
    surfaceContainerHighest = Color(0xFF1C1D24),
    outline = Color(0xFF7B7E8E),
    outlineVariant = Color(0xFF33353F),
    error = Color(0xFFFF8787),
    onError = Color(0xFF121318),
)
