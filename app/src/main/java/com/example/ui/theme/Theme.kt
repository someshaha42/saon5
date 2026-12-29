package com.example.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.core.model.ThemeMode

val InterFont = FontFamily(Font(R.font.inter, FontWeight.Normal))
val BebasNeueFont = FontFamily(Font(R.font.bebas_neue, FontWeight.Normal))
val PermanentMarkerFont = FontFamily(Font(R.font.permanent_marker, FontWeight.Normal))
val JetBrainsMonoFont = FontFamily(Font(R.font.jetbrains_mono, FontWeight.Normal))

// ---------------------------------------------------------------------------------------------
// UNIFIED BRIGHT LIGHT & NEUTRAL CHARCOAL DARK DESIGN TOKENS
// Flat solid colors + soft translucency, zero harsh navy glare, zero nested borders/gradients.
// ---------------------------------------------------------------------------------------------

// Light palette tokens (bright clean daylight white)
val S5NavyBg = Color(0xFFF6F8FA)
val S5NavyBgMid = Color(0xFFF2F5F8)
val S5NavyDeep = Color(0xFFECEFF4)
val S5NavyBar = Color(0xFFFFFFFF)
val S5NavySurface = Color(0xFFFFFFFF)
val S5NavySurfaceTop = Color(0xFFFFFFFF)
val S5NavySurfaceBottom = Color(0xFFFFFFFF)
val S5NavyElevated = Color(0xFFEBEEF3)
val S5NavyRecessed = Color(0xFFE8ECF2)
val S5NavyPressed = Color(0xFFDCE2EC)
val S5NavyDivider = Color(0xFFE2E7EF)
val S5GlassBorder = Color(0xFFD5DCE6)
val S5GlassHighlight = Color(0x14181D27)
val S5GlassShadow = Color(0x140F172A)

val S5AccentBlue = Color(0xFF2563EB)
val S5AccentBlueBright = Color(0xFF2563EB)
val S5AccentBlueDeep = Color(0xFF1D4ED8)
val S5AccentBlueSurface = Color(0xFFE8F0FE)
val S5AccentBlueGlow = Color(0x222563EB)

val S5SuccessGreen = Color(0xFF16A34A)
val S5SuccessGreenSurface = Color(0xFFE6F6EC)
val S5DangerRed = Color(0xFFDC2626)
val S5DangerRedSurface = Color(0xFFFDEAEA)

val S5SoftWhite = Color(0xFF181D27)
val S5TextSecondary = Color(0xFF475569)
val S5TextMuted = Color(0xFF64748B)
val S5OnAccentBlue = Color(0xFFFFFFFF)
val S5OnLightControl = Color(0xFF181D27)

// Backward-compatible aliases
val S5DeepBlueBlack = S5NavyBg
val S5CanvasBackdrop = S5NavyDeep
val S5CharcoalBar = S5NavyBar
val S5RowSurface = S5NavyRecessed
val S5CardSurface = S5NavySurface
val S5CardElevated = S5NavyElevated
val S5CardPressed = S5NavyPressed
val S5Divider = S5NavyDivider
val S5BorderSubtle = S5GlassBorder

// Harmonized clip & semantic accents
val S5AudioClipBlue = Color(0xFF3B82F6)
val S5AudioWaveBlue = Color(0xFF1E40AF)
val S5TextClipViolet = Color(0xFF6366F1)
val S5EffectClipAmber = Color(0xFFD97706)
val S5SelectionWhite = Color(0xFF181D27)
val S5ScrimOverlay = Color(0x660F172A)
val S5KeyframeRed = Color(0xFFDC2626)

// Light Timeline defaults (dynamic runtime values live on S5Palette)
val S5TimelineBg = Color(0xFFF3F5F8)
val S5TimelineSlot = Color(0xFFE6EBF1)
val S5TimelineSlotBorder = Color(0x00000000)
val S5TimelineRulerText = Color(0xFF475569)
val S5TimelineRulerDot = Color(0xFF94A3B8)
val S5TimelineTimerCurrent = Color(0xFF181D27)
val S5TimelineTimerTotal = Color(0xFF64748B)
val S5TimelinePlayhead = Color(0xFF181D27)
val S5TimelineSelection = Color(0xFF2563EB)
val S5TimelineHandleNotch = Color(0xFFFFFFFF)
val S5TimelineReorderGold = Color(0xFFD97706)
val S5TimelineBadgeBg = Color(0xE0FFFFFF)
val S5TimelineClipBorder = Color(0x1F181D27)

// Dark Mode pure black + dark grey preset (AMOLED black workspace + layered dark grey surfaces)
private val S5DarkBg = Color(0xFF000000)
private val S5DarkBgDeep = Color(0xFF000000)
private val S5DarkBar = Color(0xFF000000)
private val S5DarkSurface = Color(0xFF141416)
private val S5DarkElevated = Color(0xFF232327)
private val S5DarkRecessed = Color(0xFF1A1A1D)
private val S5DarkPressed = Color(0xFF2E2E33)
private val S5DarkDivider = Color(0xFF1C1C1F)
private val S5DarkBorder = Color(0xFF2A2A2F)
private val S5DarkTextPrimary = Color(0xFFFFFFFF)
private val S5DarkTextSecondary = Color(0xFFA1A1AA)
private val S5DarkTextMuted = Color(0xFF71717A)
private val S5DarkAccent = Color(0xFF3B82F6)
private val S5DarkAccentDeep = Color(0xFF2563EB)
private val S5DarkAccentSurface = Color(0x2E3B82F6)
private val S5DarkSuccessSurface = Color(0xFF12281C)
private val S5DarkDangerSurface = Color(0xFF2E1416)

// Semantic compatibility aliases
val S5Red = S5AccentBlue
val S5RedBright = S5AccentBlueBright
val S5RedDeep = S5AccentBlueDeep
val S5Green = S5SuccessGreen
val S5Teal = S5AccentBlue
val S5Purple = S5TextClipViolet
val S5TextYellowTop = S5TextClipViolet
val S5TextYellowMid = S5TextClipViolet
val S5TextYellowBottom = S5TextClipViolet
val S5AudioGreenTop = S5AudioClipBlue
val S5AudioGreenMid = S5AudioClipBlue
val S5AudioGreenBottom = S5AudioClipBlue
val S5AudioWaveGreen = S5AudioWaveBlue
val S5SelectionYellow = S5AccentBlue

data class S5Palette(
    val isDark: Boolean,
    val bgTop: Color,
    val bgBottom: Color,
    val barSurface: Color,
    val rowSurface: Color,
    val cardSurface: Color,
    val cardElevated: Color,
    val cardPressed: Color,
    val cardRecessed: Color,
    val divider: Color,
    val borderSubtle: Color,
    val glassHighlight: Color,
    val canvasBackdrop: Color,
    val canvasCheckerDark: Color,
    val canvasCheckerLight: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val onPrimaryAction: Color,
    val accentBlue: Color,
    val accentBlueBright: Color,
    val accentBlueDeep: Color,
    val accentBlueSurface: Color,
    val accentBlueGlow: Color,
    val successGreen: Color,
    val successGreenSurface: Color,
    val dangerRed: Color,
    val dangerRedSurface: Color,
    val clipBlockTop: Color,
    val clipBlockBottom: Color,
    val audioClip: Color,
    val audioWave: Color,
    val textClip: Color,
    val effectAccent: Color,
    val selectionBorder: Color,
    val playhead: Color,
    val scrim: Color,
    val toolbarSurface: Color,
    val timelineBg: Color,
    val timelineSlot: Color,
    val timelineRulerText: Color,
    val timelineRulerDot: Color,
    val timelineTimerCurrent: Color,
    val timelineTimerTotal: Color,
    val timelinePlayhead: Color,
    val timelineSelection: Color,
    val timelineHandleNotch: Color,
    val timelineReorderGold: Color,
    val timelineBadgeBg: Color,
    val timelineClipBorder: Color,
    val redPrimary: Color = accentBlue,
    val redHighlight: Color = accentBlueBright,
    val redShadow: Color = accentBlueDeep,
    val greenAccent: Color = successGreen
) {
    /** Flat solid workspace background (zero gradients). */
    val backgroundBrush: Brush
        get() = Brush.verticalGradient(colors = listOf(bgTop, bgTop))

    /** Flat solid surface fill. */
    val cardGlassBrush: Brush
        get() = Brush.verticalGradient(colors = listOf(cardSurface, cardSurface))

    /** Flat soft neutral recessed fill. */
    val recessedBrush: Brush
        get() = Brush.verticalGradient(colors = listOf(cardRecessed, cardRecessed))

    /** Clean flat solid accent fill. */
    val accentBrush: Brush
        get() = Brush.verticalGradient(colors = listOf(accentBlue, accentBlue))

    /** Transparent stroke so UI stays open and box-free. */
    val glassBorderBrush: Brush
        get() = Brush.verticalGradient(
            colors = listOf(Color.Transparent, Color.Transparent)
        )

    /** Subtle flat active border stroke. */
    val activeBorderBrush: Brush
        get() = Brush.verticalGradient(
            colors = listOf(accentBlue.copy(alpha = 0.72f), accentBlue.copy(alpha = 0.72f))
        )

    val redGlossyBrush: Brush
        get() = accentBrush

    val clipBlockBrush: Brush
        get() = cardGlassBrush
}

val LightS5Palette = S5Palette(
    isDark = false,
    bgTop = S5NavyBg,
    bgBottom = S5NavyBg,
    barSurface = S5NavyBar,
    rowSurface = S5NavyRecessed,
    cardSurface = S5NavySurface,
    cardElevated = S5NavyElevated,
    cardPressed = S5NavyPressed,
    cardRecessed = S5NavyRecessed,
    divider = S5NavyDivider,
    borderSubtle = S5GlassBorder,
    glassHighlight = S5GlassHighlight,
    canvasBackdrop = S5NavyDeep,
    canvasCheckerDark = Color(0xFFE2E7EE),
    canvasCheckerLight = Color(0xFFF8FAFC),
    textPrimary = S5SoftWhite,
    textSecondary = S5TextSecondary,
    textMuted = S5TextMuted,
    onPrimaryAction = S5OnAccentBlue,
    accentBlue = S5AccentBlue,
    accentBlueBright = S5AccentBlueBright,
    accentBlueDeep = S5AccentBlueDeep,
    accentBlueSurface = S5AccentBlueSurface,
    accentBlueGlow = S5AccentBlueGlow,
    successGreen = S5SuccessGreen,
    successGreenSurface = S5SuccessGreenSurface,
    dangerRed = S5DangerRed,
    dangerRedSurface = S5DangerRedSurface,
    clipBlockTop = S5NavyElevated,
    clipBlockBottom = S5NavyElevated,
    audioClip = S5AudioClipBlue,
    audioWave = S5AudioWaveBlue,
    textClip = S5TextClipViolet,
    effectAccent = S5AccentBlue,
    selectionBorder = S5AccentBlue,
    playhead = S5SoftWhite,
    scrim = S5ScrimOverlay,
    toolbarSurface = Color(0xF5FFFFFF),
    timelineBg = S5TimelineBg,
    timelineSlot = S5TimelineSlot,
    timelineRulerText = S5TimelineRulerText,
    timelineRulerDot = S5TimelineRulerDot,
    timelineTimerCurrent = S5TimelineTimerCurrent,
    timelineTimerTotal = S5TimelineTimerTotal,
    timelinePlayhead = S5TimelinePlayhead,
    timelineSelection = S5TimelineSelection,
    timelineHandleNotch = S5TimelineHandleNotch,
    timelineReorderGold = S5TimelineReorderGold,
    timelineBadgeBg = S5TimelineBadgeBg,
    timelineClipBorder = S5TimelineClipBorder
)

val DarkS5Palette = S5Palette(
    isDark = true,
    bgTop = S5DarkBg,
    bgBottom = S5DarkBg,
    barSurface = S5DarkBar,
    rowSurface = S5DarkRecessed,
    cardSurface = S5DarkSurface,
    cardElevated = S5DarkElevated,
    cardPressed = S5DarkPressed,
    cardRecessed = S5DarkRecessed,
    divider = S5DarkDivider,
    borderSubtle = S5DarkBorder,
    glassHighlight = Color(0x1FFFFFFF),
    canvasBackdrop = S5DarkBgDeep,
    canvasCheckerDark = Color(0xFF0E0E10),
    canvasCheckerLight = Color(0xFF18181B),
    textPrimary = S5DarkTextPrimary,
    textSecondary = S5DarkTextSecondary,
    textMuted = S5DarkTextMuted,
    onPrimaryAction = Color(0xFFFFFFFF),
    accentBlue = S5DarkAccent,
    accentBlueBright = S5DarkAccent,
    accentBlueDeep = S5DarkAccentDeep,
    accentBlueSurface = S5DarkAccentSurface,
    accentBlueGlow = Color(0x333B82F6),
    successGreen = Color(0xFF4ADE80),
    successGreenSurface = S5DarkSuccessSurface,
    dangerRed = Color(0xFFF87171),
    dangerRedSurface = S5DarkDangerSurface,
    clipBlockTop = S5DarkElevated,
    clipBlockBottom = S5DarkElevated,
    audioClip = Color(0xFF132D46),
    audioWave = Color(0xFF3898FF),
    textClip = Color(0xFF3B3568),
    effectAccent = S5DarkAccent,
    selectionBorder = Color(0xFFFFFFFF),
    playhead = Color(0xFFFFFFFF),
    scrim = Color(0xB8000000),
    toolbarSurface = Color(0xFF000000),
    timelineBg = Color(0xFF000000),
    timelineSlot = Color(0xFF141416),
    timelineRulerText = Color(0xFF8E8E93),
    timelineRulerDot = Color(0xFF48484A),
    timelineTimerCurrent = Color(0xFFFFFFFF),
    timelineTimerTotal = Color(0xFF8E8E93),
    timelinePlayhead = Color(0xFFFFFFFF),
    timelineSelection = Color(0xFFFFFFFF),
    timelineHandleNotch = Color(0xFF000000),
    timelineReorderGold = Color(0xFFF59E0B),
    timelineBadgeBg = Color(0xCC000000),
    timelineClipBorder = Color(0x24FFFFFF)
)

val LocalS5Palette = staticCompositionLocalOf { DarkS5Palette }

private val LightColorScheme = lightColorScheme(
    primary = S5AccentBlue,
    onPrimary = S5OnAccentBlue,
    primaryContainer = S5AccentBlueSurface,
    onPrimaryContainer = S5SoftWhite,
    secondary = S5AccentBlue,
    onSecondary = S5OnAccentBlue,
    secondaryContainer = S5NavyElevated,
    onSecondaryContainer = S5SoftWhite,
    tertiary = S5SuccessGreen,
    onTertiary = S5OnAccentBlue,
    error = S5DangerRed,
    onError = S5OnAccentBlue,
    errorContainer = S5DangerRedSurface,
    onErrorContainer = S5SoftWhite,
    background = S5NavyBg,
    onBackground = S5SoftWhite,
    surface = S5NavyBar,
    onSurface = S5SoftWhite,
    surfaceVariant = S5NavyElevated,
    onSurfaceVariant = S5TextSecondary,
    surfaceContainerLowest = S5NavyBar,
    surfaceContainerLow = S5NavyBg,
    surfaceContainer = S5NavyBgMid,
    surfaceContainerHigh = S5NavyElevated,
    surfaceContainerHighest = S5NavyPressed,
    outline = S5GlassBorder,
    outlineVariant = S5NavyDivider
)

private val DarkColorScheme = darkColorScheme(
    primary = S5DarkAccent,
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFF1B2B46),
    onPrimaryContainer = S5DarkTextPrimary,
    secondary = S5DarkAccent,
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = S5DarkElevated,
    onSecondaryContainer = S5DarkTextPrimary,
    tertiary = Color(0xFF4ADE80),
    onTertiary = Color(0xFF0A1F13),
    error = Color(0xFFF87171),
    onError = Color(0xFF2B0F10),
    errorContainer = S5DarkDangerSurface,
    onErrorContainer = S5DarkTextPrimary,
    background = S5DarkBg,
    onBackground = S5DarkTextPrimary,
    surface = S5DarkSurface,
    onSurface = S5DarkTextPrimary,
    surfaceVariant = S5DarkElevated,
    onSurfaceVariant = S5DarkTextSecondary,
    surfaceContainerLowest = S5DarkBgDeep,
    surfaceContainerLow = Color(0xFF0B0B0D),
    surfaceContainer = S5DarkSurface,
    surfaceContainerHigh = S5DarkRecessed,
    surfaceContainerHighest = S5DarkElevated,
    outline = S5DarkBorder,
    outlineVariant = S5DarkDivider
)

val S5Shapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(18.dp),
    extraLarge = RoundedCornerShape(24.dp)
)

val S5Typography = Typography(
    headlineMedium = TextStyle(
        fontFamily = InterFont,
        fontWeight = FontWeight.Bold,
        fontSize = 24.sp,
        lineHeight = 30.sp,
        letterSpacing = (-0.3).sp
    ),
    titleLarge = TextStyle(
        fontFamily = InterFont,
        fontWeight = FontWeight.Bold,
        fontSize = 19.sp,
        lineHeight = 25.sp,
        letterSpacing = (-0.2).sp
    ),
    titleMedium = TextStyle(
        fontFamily = InterFont,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = InterFont,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    labelMedium = TextStyle(
        fontFamily = InterFont,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp
    ),
    labelSmall = TextStyle(
        fontFamily = JetBrainsMonoFont,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp
    )
)

@Composable
fun S5EditorTheme(
    themeMode: ThemeMode = ThemeMode.DARK,
    content: @Composable () -> Unit
) {
    val systemDark = isSystemInDarkTheme()
    val useDark = when (themeMode) {
        ThemeMode.DARK -> true
        ThemeMode.LIGHT -> false
        ThemeMode.SYSTEM -> systemDark
    }
    val palette = if (useDark) DarkS5Palette else LightS5Palette
    val colorScheme = if (useDark) DarkColorScheme else LightColorScheme

    CompositionLocalProvider(LocalS5Palette provides palette) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = S5Typography,
            shapes = S5Shapes,
            content = content
        )
    }
}
