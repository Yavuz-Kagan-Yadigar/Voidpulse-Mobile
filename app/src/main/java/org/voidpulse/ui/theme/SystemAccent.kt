package org.voidpulse.ui.theme

import android.app.WallpaperManager
import android.content.Context
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

/**
 * The accent colour the *system* is wearing, for the SYSTEM theme mode.
 *
 * The obvious source is `dynamicDarkColorScheme`, and that is what this used.
 * It reads the platform's `system_accent1_*` resources -- which only carry
 * Material You where the OEM actually wires them to the wallpaper. Samsung's
 * One UI does not unless the user turns on the colour palette in Wallpaper and
 * style, and several other ROMs never do; on all of them those resources hold
 * the AOSP defaults, which is why "Sistem" came out the same blue-purple on
 * every device rather than following anything.
 *
 * [WallpaperManager.getWallpaperColors] is the source Material You itself
 * derives from, it has been there since API 27, it needs no permission, and no
 * OEM can leave it unimplemented -- the launcher uses it to decide whether its
 * own icons go light or dark. So the accent comes from there, toned to a value
 * and saturation that reads against the theme's background, and the dynamic
 * scheme is only the fallback for the rare wallpaper that has no colour in it
 * at all.
 */
object SystemAccent {

    /**
     * The wallpaper's accent for a [dark] background, or null when there is
     * nothing colourful enough to take one from.
     */
    fun of(context: Context, dark: Boolean): Color? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) return null
        val colors = runCatching {
            WallpaperManager.getInstance(context)
                .getWallpaperColors(WallpaperManager.FLAG_SYSTEM)
        }.getOrNull() ?: return null

        // The most colourful of the three the platform reports, not simply the
        // most common one: a photograph's dominant colour is very often a
        // near-grey sky or wall, and a grey accent is not an accent.
        val candidates = listOfNotNull(
            colors.primaryColor, colors.secondaryColor, colors.tertiaryColor,
        ).map { it.toArgb() }
        val best = candidates.maxByOrNull { saturationOf(it) } ?: return null
        if (saturationOf(best) < MIN_SATURATION) return null
        return Color(tone(best, dark))
    }

    private fun saturationOf(argb: Int): Float {
        val hsv = FloatArray(3)
        android.graphics.Color.colorToHSV(argb, hsv)
        return hsv[1]
    }

    /**
     * Keep the hue, fix the rest.
     *
     * The wallpaper's own colour is whatever it is -- a dark navy, a washed-out
     * pastel -- and an accent has to carry text and small controls on a black
     * or near-white background. Only the hue survives; the saturation gets a
     * floor so it stays a colour, and the value is set where it is legible
     * against the theme it is going on.
     */
    private fun tone(argb: Int, dark: Boolean): Int {
        val hsv = FloatArray(3)
        android.graphics.Color.colorToHSV(argb, hsv)
        hsv[1] = hsv[1].coerceIn(0.45f, 0.95f)
        hsv[2] = if (dark) hsv[2].coerceIn(0.78f, 1f) else hsv[2].coerceIn(0.45f, 0.72f)
        return android.graphics.Color.HSVToColor(hsv)
    }

    /** Below this a colour is a grey with a rounding error, not a hue. */
    private const val MIN_SATURATION = 0.12f
}

/**
 * The system accent, kept current when the wallpaper changes.
 *
 * Changing the wallpaper is exactly when a user expects an app that says it
 * follows the system to change with it, and the platform offers the callback
 * for it -- so this listens rather than reading once and going stale until the
 * next launch.
 */
@Composable
fun rememberSystemAccent(dark: Boolean): Color? {
    val context = LocalContext.current
    var accent by remember(context, dark) {
        mutableStateOf(SystemAccent.of(context, dark))
    }
    DisposableEffect(context, dark) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) {
            return@DisposableEffect onDispose { }
        }
        val manager = runCatching { WallpaperManager.getInstance(context) }.getOrNull()
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val listener = WallpaperManager.OnColorsChangedListener { _, which ->
            if (which and WallpaperManager.FLAG_SYSTEM != 0) {
                accent = SystemAccent.of(context, dark)
            }
        }
        runCatching { manager?.addOnColorsChangedListener(listener, handler) }
        onDispose { runCatching { manager?.removeOnColorsChangedListener(listener) } }
    }
    return accent
}
