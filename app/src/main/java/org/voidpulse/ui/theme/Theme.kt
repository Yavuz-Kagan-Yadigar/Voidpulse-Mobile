package org.voidpulse.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.Dp
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * VoidPulse palette, ported from `constants.py:104-130`.
 *
 * The dark scheme is deliberately pure black rather than a dark grey -- the
 * desktop build targets OLED panels, where black pixels are off. That carries
 * over to phones unchanged and is the one place we do *not* want Material's
 * elevated-surface tinting.
 */
@Immutable
data class VoidPalette(
    val bg: Color,
    val bg2: Color,
    val bg3: Color,
    val bg4: Color,
    val border: Color,
    val border2: Color,
    val fg: Color,
    val fg2: Color,
    val sel: Color,
    val accent: Color,
    val accentHover: Color,
)

/**
 * Public because the home-screen widget paints itself outside composition
 * ([org.voidpulse.widget.VoidPulseWidget]) and must not carry a second copy of
 * these colours -- a widget that drifts from the app's palette is exactly the
 * failure mode this file exists to prevent.
 */
val DarkPalette = VoidPalette(
    bg = Color(0xFF000000),
    bg2 = Color(0xFF080808),
    bg3 = Color(0xFF141414),
    bg4 = Color(0xFF1E1E1E),
    border = Color(0xFF222222),
    border2 = Color(0xFF333333),
    fg = Color(0xFFF0F0F0),
    fg2 = Color(0xFF909090),
    sel = Color(0xFF181818),
    accent = Color(0xFFE03030),
    accentHover = Color(0xFFFF4444),
)

val LightPalette = VoidPalette(
    bg = Color(0xFFF4F4F4),
    bg2 = Color(0xFFE8E8E8),
    bg3 = Color(0xFFDCDCDC),
    bg4 = Color(0xFFD0D0D0),
    border = Color(0xFFC0C0C0),
    border2 = Color(0xFFAAAAAA),
    fg = Color(0xFF111111),
    fg2 = Color(0xFF555555),
    sel = Color(0xFFE0E0E0),
    accent = Color(0xFFE03030),
    accentHover = Color(0xFFFF4444),
)

val LocalVoidPalette = staticCompositionLocalOf { DarkPalette }

/** Convenience accessor: `VoidTheme.palette.accent`. */
object VoidTheme {
    val palette: VoidPalette
        @Composable get() = LocalVoidPalette.current
}

/**
 * Global corner radius, mirroring `RAD_PCT` and `_r()` in constants.py.
 *
 * One slider drives every rounded element in the app. Each element declares
 * the radius it would have at 100% -- almost always half its own height, which
 * is what turns a card into a pill and a cover into a circle -- and this scales
 * it. Nothing hardcodes a shape; the covers in the gallery are round only
 * because the slider is up.
 */
object VoidRadius {
    /** 0 is square, 100 a pill or circle. */
    val percent = MutableStateFlow(60)

    /** Scale [fullPx], the radius this element would have at 100%. */
    fun scale(fullPx: Float, pct: Int): Float = fullPx * pct / 100f
}

/** Corner radius for an element whose full-radius is [fullDp]. */
/** A brighter variant for hover/pressed states, as `_shade()` does. */
private fun lighten(c: Color): Color = Color(
    red = (c.red + 0.12f).coerceAtMost(1f),
    green = (c.green + 0.12f).coerceAtMost(1f),
    blue = (c.blue + 0.12f).coerceAtMost(1f),
    alpha = c.alpha,
)

/**
 * The corner-radius percentage, provided once by the theme.
 *
 * Deliberately a CompositionLocal rather than a `collectAsState` inside
 * [rememberRadius]: every shaped element called that, so a list row set up two
 * or three flow collectors of its own, and a fling that composes forty rows
 * paid for a hundred-odd collector coroutines. Composition time went from
 * 35 ms a frame to single digits when this moved up here.
 */
val LocalVoidRadiusPercent = staticCompositionLocalOf { 60 }

@Composable
fun rememberRadius(fullDp: Dp): Dp {
    val pct = LocalVoidRadiusPercent.current
    return remember(fullDp, pct) { (fullDp.value * pct / 100f).dp }
}

/** Shape for an element whose full-radius is [fullDp]. */
@Composable
fun rememberShape(fullDp: Dp): RoundedCornerShape {
    val radius = rememberRadius(fullDp)
    return remember(radius) { RoundedCornerShape(radius) }
}

@Composable
private fun voidShapes(pct: Int) = Shapes(
    extraSmall = RoundedCornerShape((8 * pct / 100f).dp),
    small = RoundedCornerShape((12 * pct / 100f).dp),
    medium = RoundedCornerShape((18 * pct / 100f).dp),
    large = RoundedCornerShape((26 * pct / 100f).dp),
    extraLarge = RoundedCornerShape((36 * pct / 100f).dp),
)

@Composable
fun VoidPulseTheme(
    content: @Composable () -> Unit,
) {
    // Theme mode and accent are settings, not call-site parameters: the
    // desktop drives both from the settings popup and repaints live, and a
    // colour picker that only takes effect on restart is not a colour picker.
    val mode by org.voidpulse.ui.UiSettings.themeMode.collectAsState()
    val accentArgb by org.voidpulse.ui.UiSettings.accentArgb.collectAsState()
    val darkTheme = when (mode) {
        org.voidpulse.ui.UiSettings.ThemeMode.DARK -> true
        org.voidpulse.ui.UiSettings.ThemeMode.LIGHT -> false
        org.voidpulse.ui.UiSettings.ThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    // In system mode the accent follows the system's own colours -- which on
    // Android means the wallpaper, and which is what [SystemAccent] reads.
    // Material You's `dynamic*ColorScheme` is only the fallback: it goes
    // through `system_accent1_*`, and on every ROM that does not wire those to
    // the wallpaper (One UI unless the colour palette is switched on, among
    // others) they hold the AOSP defaults -- which is why this mode used to
    // come out the same blue-purple on every device instead of following
    // anything at all. In the explicit dark/light modes the user's own accent
    // stands, as before.
    val context = androidx.compose.ui.platform.LocalContext.current
    val isSystemMode = mode == org.voidpulse.ui.UiSettings.ThemeMode.SYSTEM
    val wallpaperAccent = if (isSystemMode) rememberSystemAccent(darkTheme) else null
    // The SDK check is written inline rather than hoisted into a flag so the
    // API-level analysis can follow it.
    val dynamicScheme =
        if (!isSystemMode || wallpaperAccent != null) null
        else if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        } else null
    val accent = wallpaperAccent ?: dynamicScheme?.primary ?: Color(accentArgb)
    val base = if (darkTheme) DarkPalette else LightPalette
    val palette = base.copy(accent = accent, accentHover = lighten(accent))

    val colorScheme = if (darkTheme) {
        darkColorScheme(
            primary = palette.accent,
            onPrimary = Color.White,
            secondary = palette.accent,
            background = palette.bg,
            onBackground = palette.fg,
            surface = palette.bg,
            onSurface = palette.fg,
            surfaceVariant = palette.bg3,
            onSurfaceVariant = palette.fg2,
            surfaceContainer = palette.bg2,
            surfaceContainerHigh = palette.bg3,
            surfaceContainerHighest = palette.bg4,
            outline = palette.border2,
            outlineVariant = palette.border,
        )
    } else {
        lightColorScheme(
            primary = palette.accent,
            onPrimary = Color.White,
            secondary = palette.accent,
            background = palette.bg,
            onBackground = palette.fg,
            surface = palette.bg,
            onSurface = palette.fg,
            surfaceVariant = palette.bg3,
            onSurfaceVariant = palette.fg2,
            surfaceContainer = palette.bg2,
            surfaceContainerHigh = palette.bg3,
            surfaceContainerHighest = palette.bg4,
            outline = palette.border2,
            outlineVariant = palette.border,
        )
    }

    val radPct by VoidRadius.percent.collectAsState()

    CompositionLocalProvider(
        LocalVoidPalette provides palette,
        LocalVoidRadiusPercent provides radPct,
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            shapes = voidShapes(radPct),
            typography = Typography(),
            content = content,
        )
    }
}
