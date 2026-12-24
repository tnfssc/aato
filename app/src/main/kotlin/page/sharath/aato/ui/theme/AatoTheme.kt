package page.sharath.aato.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.capsule.ContinuousCapsule
import com.kyant.capsule.ContinuousRoundedRectangle

const val TABULAR_NUMS = "tnum"

/**
 * Eight calibrated Bone accent presets driving primary interactive surfaces, active controls,
 * and text selection handles while keeping the Obsidian / Alabaster surface ladder monochrome.
 */
enum class AatoAccent(
    val id: String,
    val label: String,
    val darkPrimary: Color,
    val darkOnPrimary: Color,
    val lightPrimary: Color,
    val lightOnPrimary: Color,
) {
    GLASS(
        id = "glass",
        label = "Glass",
        darkPrimary = Color(0xFFF4F4F7),
        darkOnPrimary = Color(0xFF0D0D11),
        lightPrimary = Color(0xFF151519),
        lightOnPrimary = Color(0xFFF5F5F8),
    ),
    GRAPHITE(
        id = "graphite",
        label = "Graphite",
        darkPrimary = Color(0xFFA1A1AA),
        darkOnPrimary = Color(0xFF0D0D11),
        lightPrimary = Color(0xFF52525B),
        lightOnPrimary = Color(0xFFFFFFFF),
    ),
    OCEAN(
        id = "ocean",
        label = "Ocean",
        darkPrimary = Color(0xFF38BDF8),
        darkOnPrimary = Color(0xFF082032),
        lightPrimary = Color(0xFF0284C7),
        lightOnPrimary = Color(0xFFFFFFFF),
    ),
    EMERALD(
        id = "emerald",
        label = "Emerald",
        darkPrimary = Color(0xFF34D399),
        darkOnPrimary = Color(0xFF062419),
        lightPrimary = Color(0xFF059669),
        lightOnPrimary = Color(0xFFFFFFFF),
    ),
    VIOLET(
        id = "violet",
        label = "Violet",
        darkPrimary = Color(0xFFA78BFA),
        darkOnPrimary = Color(0xFF1A0D33),
        lightPrimary = Color(0xFF7C3AED),
        lightOnPrimary = Color(0xFFFFFFFF),
    ),
    ROSE(
        id = "rose",
        label = "Rose",
        darkPrimary = Color(0xFFFB7185),
        darkOnPrimary = Color(0xFF2B0812),
        lightPrimary = Color(0xFFE11D48),
        lightOnPrimary = Color(0xFFFFFFFF),
    ),
    AMBER(
        id = "amber",
        label = "Amber",
        darkPrimary = Color(0xFFFBBF24),
        darkOnPrimary = Color(0xFF241705),
        lightPrimary = Color(0xFFD97706),
        lightOnPrimary = Color(0xFFFFFFFF),
    ),
    VERMILION(
        id = "vermilion",
        label = "Vermilion",
        darkPrimary = Color(0xFFFB923C),
        darkOnPrimary = Color(0xFF261105),
        lightPrimary = Color(0xFFEA580C),
        lightOnPrimary = Color(0xFFFFFFFF),
    );

    companion object {
        fun fromId(id: String?): AatoAccent =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: GLASS
    }
}

@Immutable
data class AatoPalette(
    val isDark: Boolean,
    val accentPreset: AatoAccent,
    val canvas: Color,
    val sheet: Color,
    val surface: Color,
    val surfaceRaised: Color,
    val pillGlass: Color,
    val codeSurface: Color,
    val ink: Color,
    val subInk: Color,
    val muted: Color,
    val primary: Color,
    val onPrimary: Color,
    val accent: Color,
    val accentTint: Color,
    val sheetRim: Color,
    val surfaceBorder: Color,
    val dockRim: Color,
    val hairline: Color,
    val handle: Color,
    val pressHighlight: Color,
    val scrim: Color,
    val emerald: Color,
    val emeraldTint: Color,
    val emeraldStroke: Color,
    val amber: Color,
    val amberTint: Color,
    val amberStroke: Color,
    val danger: Color,
    val dangerTint: Color,
    val dangerStroke: Color,
    val blue: Color,
)

fun buildAatoPalette(dark: Boolean, accent: AatoAccent = AatoAccent.GLASS): AatoPalette {
    val primary = if (dark) accent.darkPrimary else accent.lightPrimary
    val onPrimary = if (dark) accent.darkOnPrimary else accent.lightOnPrimary
    val accentTint = primary.copy(alpha = if (dark) 0.16f else 0.12f)
    return if (dark) {
        AatoPalette(
            isDark = true,
            accentPreset = accent,
            canvas = Color(0xFF0D0D11),
            sheet = Color(0xFF15151A),
            surface = Color(0xFF1E1E26),
            surfaceRaised = Color(0xFF252530),
            pillGlass = Color(0xF018181E),
            codeSurface = Color(0xFF0A0A0E),
            ink = Color(0xFFF4F4F7),
            subInk = Color(0xFF9898A6),
            muted = Color(0xFF646474),
            primary = primary,
            onPrimary = onPrimary,
            accent = primary,
            accentTint = accentTint,
            sheetRim = Color(0x20FFFFFF),
            surfaceBorder = Color(0x1AFFFFFF),
            dockRim = Color(0x1FFFFFFF),
            hairline = Color(0x14FFFFFF),
            handle = Color(0x3AFFFFFF),
            pressHighlight = Color(0x14FFFFFF),
            scrim = Color(0x7A000000),
            emerald = Color(0xFF34D399),
            emeraldTint = Color(0x2222C55E),
            emeraldStroke = Color(0x5522C55E),
            amber = Color(0xFFFBBF24),
            amberTint = Color(0x24FBBF24),
            amberStroke = Color(0x52FBBF24),
            danger = Color(0xFFF87171),
            dangerTint = Color(0x24F87171),
            dangerStroke = Color(0x52F87171),
            blue = Color(0xFF60A5FA),
        )
    } else {
        AatoPalette(
            isDark = false,
            accentPreset = accent,
            canvas = Color(0xFFF2F2F6),
            sheet = Color(0xFFF5F5F8),
            surface = Color(0xFFFFFFFF),
            surfaceRaised = Color(0xFFEBEBF0),
            pillGlass = Color(0xF4F6F6FA),
            codeSurface = Color(0xFFF4F4F8),
            ink = Color(0xFF151519),
            subInk = Color(0xFF6B6B76),
            muted = Color(0xFF8E8E9A),
            primary = primary,
            onPrimary = onPrimary,
            accent = primary,
            accentTint = accentTint,
            sheetRim = Color(0x1A000000),
            surfaceBorder = Color(0x14000000),
            dockRim = Color(0x18000000),
            hairline = Color(0x12000000),
            handle = Color(0x28000000),
            pressHighlight = Color(0x0D000000),
            scrim = Color(0x52000000),
            emerald = Color(0xFF15803D),
            emeraldTint = Color(0x1816A34A),
            emeraldStroke = Color(0x4416A34A),
            amber = Color(0xFFB45309),
            amberTint = Color(0x1AD97706),
            amberStroke = Color(0x44D97706),
            danger = Color(0xFFDC2626),
            dangerTint = Color(0x1ADC2626),
            dangerStroke = Color(0x44DC2626),
            blue = Color(0xFF2563EB),
        )
    }
}

val DarkGlassPalette: AatoPalette = buildAatoPalette(dark = true, accent = AatoAccent.GLASS)
val LightGlassPalette: AatoPalette = buildAatoPalette(dark = false, accent = AatoAccent.GLASS)

val LocalAatoColors = staticCompositionLocalOf { DarkGlassPalette }

/**
 * Reactive calibrated Obsidian / Alabaster color tokens.
 * Backed by Compose snapshot state so every caller automatically recomposes live when
 * theme mode (Dark / Light / System) or Accent preset changes, while remaining 100% compatible
 * with both composable and non-composable read sites.
 */
object AatoColors {
    internal var currentPalette: AatoPalette by mutableStateOf(DarkGlassPalette)

    val IsDark: Boolean get() = currentPalette.isDark
    val AccentPreset: AatoAccent get() = currentPalette.accentPreset

    val Canvas: Color get() = currentPalette.canvas
    val Sheet: Color get() = currentPalette.sheet
    val Surface: Color get() = currentPalette.surface
    val SurfaceRaised: Color get() = currentPalette.surfaceRaised
    val PillGlass: Color get() = currentPalette.pillGlass
    val CodeSurface: Color get() = currentPalette.codeSurface

    val Ink: Color get() = currentPalette.ink
    val SubInk: Color get() = currentPalette.subInk
    val Muted: Color get() = currentPalette.muted

    val Primary: Color get() = currentPalette.primary
    val OnPrimary: Color get() = currentPalette.onPrimary
    val Accent: Color get() = currentPalette.accent
    val AccentTint: Color get() = currentPalette.accentTint

    val SheetRim: Color get() = currentPalette.sheetRim
    val SurfaceBorder: Color get() = currentPalette.surfaceBorder
    val DockRim: Color get() = currentPalette.dockRim
    val Hairline: Color get() = currentPalette.hairline
    val Handle: Color get() = currentPalette.handle
    val PressHighlight: Color get() = currentPalette.pressHighlight
    val Scrim: Color get() = currentPalette.scrim

    val Emerald: Color get() = currentPalette.emerald
    val EmeraldTint: Color get() = currentPalette.emeraldTint
    val EmeraldStroke: Color get() = currentPalette.emeraldStroke
    val Amber: Color get() = currentPalette.amber
    val AmberTint: Color get() = currentPalette.amberTint
    val AmberStroke: Color get() = currentPalette.amberStroke
    val Danger: Color get() = currentPalette.danger
    val DangerTint: Color get() = currentPalette.dangerTint
    val DangerStroke: Color get() = currentPalette.dangerStroke
    val Blue: Color get() = currentPalette.blue
}

val AatoTypography = Typography(
    displaySmall = TextStyle(
        fontSize = 28.sp,
        lineHeight = 34.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.6).sp,
    ),
    headlineSmall = TextStyle(
        fontSize = 22.sp,
        lineHeight = 28.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.45).sp,
    ),
    titleLarge = TextStyle(
        fontSize = 19.sp,
        lineHeight = 25.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.35).sp,
    ),
    titleMedium = TextStyle(
        fontSize = 16.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.2).sp,
    ),
    bodyLarge = TextStyle(
        fontSize = 16.sp,
        lineHeight = 25.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = (-0.1).sp,
    ),
    bodyMedium = TextStyle(
        fontSize = 14.5.sp,
        lineHeight = 21.sp,
        fontWeight = FontWeight.Normal,
    ),
    bodySmall = TextStyle(
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.Normal,
    ),
    labelLarge = TextStyle(
        fontSize = 14.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = (-0.1).sp,
    ),
    labelMedium = TextStyle(
        fontSize = 12.5.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.1.sp,
    ),
    labelSmall = TextStyle(
        fontSize = 11.sp,
        lineHeight = 14.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.8.sp,
    ),
)

/**
 * Signature G2 continuous squircle shapes powered by Capsule.
 * Smooth curvature transitions replace sharp CSS-like RoundedCornerShape geometry everywhere.
 */
object AatoShapes {
    val ExtraSmall = ContinuousRoundedRectangle(10.dp)
    val Small = ContinuousRoundedRectangle(14.dp)
    val Medium = ContinuousRoundedRectangle(18.dp)
    val Large = ContinuousRoundedRectangle(24.dp)
    val ExtraLarge = ContinuousRoundedRectangle(30.dp)
    val Pill = ContinuousCapsule
    val BottomSheet = ContinuousRoundedRectangle(topStart = 30.dp, topEnd = 30.dp)
    val LeftDrawer = ContinuousRoundedRectangle(topEnd = 28.dp, bottomEnd = 28.dp)
    val RightDrawer = ContinuousRoundedRectangle(topStart = 28.dp, bottomStart = 28.dp)
}

val AatoMaterialShapes = Shapes(
    extraSmall = AatoShapes.ExtraSmall,
    small = AatoShapes.Small,
    medium = AatoShapes.Medium,
    large = AatoShapes.Large,
    extraLarge = AatoShapes.ExtraLarge,
)

@Composable
fun AatoTheme(
    themeMode: String = "dark",
    accentPreset: String = "glass",
    content: @Composable () -> Unit,
) {
    val systemDark = isSystemInDarkTheme()
    val isDark = when (themeMode.lowercase()) {
        "light" -> false
        "system" -> systemDark
        else -> true
    }
    val accent = remember(accentPreset) { AatoAccent.fromId(accentPreset) }
    val palette = remember(isDark, accent) { buildAatoPalette(dark = isDark, accent = accent) }

    if (AatoColors.currentPalette != palette) {
        AatoColors.currentPalette = palette
    }

    val colorScheme = remember(palette) {
        if (palette.isDark) {
            darkColorScheme(
                background = palette.canvas,
                surface = palette.sheet,
                surfaceVariant = palette.surface,
                primary = palette.primary,
                onPrimary = palette.onPrimary,
                secondary = palette.emerald,
                onSecondary = Color(0xFF062419),
                error = palette.danger,
                onError = Color(0xFF2B0808),
                onBackground = palette.ink,
                onSurface = palette.ink,
                onSurfaceVariant = palette.subInk,
                outline = palette.surfaceBorder,
                outlineVariant = palette.hairline,
            )
        } else {
            lightColorScheme(
                background = palette.canvas,
                surface = palette.sheet,
                surfaceVariant = palette.surface,
                primary = palette.primary,
                onPrimary = palette.onPrimary,
                secondary = palette.emerald,
                onSecondary = Color.White,
                error = palette.danger,
                onError = Color.White,
                onBackground = palette.ink,
                onSurface = palette.ink,
                onSurfaceVariant = palette.subInk,
                outline = palette.surfaceBorder,
                outlineVariant = palette.hairline,
            )
        }
    }

    val selectionHandle = if (accent == AatoAccent.GLASS) palette.emerald else palette.accent
    val selectionColors = remember(palette, selectionHandle) {
        TextSelectionColors(
            handleColor = selectionHandle,
            backgroundColor = selectionHandle.copy(alpha = if (palette.isDark) 0.28f else 0.20f),
        )
    }

    CompositionLocalProvider(
        LocalAatoColors provides palette,
        LocalTextSelectionColors provides selectionColors,
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            shapes = AatoMaterialShapes,
            typography = AatoTypography,
            content = content,
        )
    }
}
