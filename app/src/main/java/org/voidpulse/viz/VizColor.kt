package org.voidpulse.viz

import kotlin.math.max
import kotlin.math.min

/**
 * The visualiser's bar colour, from the accent and the brightness slider.
 *
 * Brightness on the desktop is not a height or an alpha: it walks the bar
 * colour along an HSV ramp from a dim, desaturated accent up to the vivid one
 * (controlbar.py:1222). The bars keep their full height at every setting -- it
 * changes how loud the colour is, not how loud the music looks, which is the
 * whole point of having it separate from inertia.
 *
 * Light mode gets its own ramp because the dark one bottoms out near black,
 * which on a light background is the *most* prominent it can be rather than
 * the least. There it runs from a near-background tint up to a readable
 * accent, touching neither white nor black.
 */
object VizColor {

    /**
     * @param accentArgb the accent colour
     * @param brightness slider position, 0..1 (the desktop stores 0..100)
     * @param dark whether the palette in effect is dark -- the desktop uses
     *   `is_effective_dark()` rather than the dark/light switch, because under
     *   a system theme the visible palette can disagree with the toggle
     * @param backgroundArgb the background the bars are drawn on; only read in
     *   light mode, where the low end of the ramp is derived from it
     */
    fun barColorArgb(
        accentArgb: Int,
        brightness: Float,
        dark: Boolean,
        backgroundArgb: Int,
    ): Int {
        val t = brightness.coerceIn(0f, 1f).toDouble()
        val (h, s, v) = rgbToHsv(accentArgb)

        return if (dark) {
            // Dim desaturated accent up to the vivid accent, never black.
            val value = max(0.10, v * (0.15 + 0.85 * t))
            val sat = s * (0.50 + 0.50 * t)
            hsvToArgb(h, sat, value)
        } else {
            val bgL = lightness(backgroundArgb)
            val v0 = max(0.50, bgL * 0.90)   // near-background, never white
            val s0 = s * 0.20
            val v1 = max(0.30, v * 0.65)     // vivid but not too dark
            val s1 = s * 0.85
            hsvToArgb(h, s0 + t * (s1 - s0), v0 + t * (v1 - v0))
        }
    }

    /** HSL lightness, which is what `QColor.lightnessF()` returns. */
    private fun lightness(argb: Int): Double {
        val r = ((argb shr 16) and 0xFF) / 255.0
        val g = ((argb shr 8) and 0xFF) / 255.0
        val b = (argb and 0xFF) / 255.0
        return (max(r, max(g, b)) + min(r, min(g, b))) / 2.0
    }

    private fun rgbToHsv(argb: Int): Triple<Double, Double, Double> {
        val r = ((argb shr 16) and 0xFF) / 255.0
        val g = ((argb shr 8) and 0xFF) / 255.0
        val b = (argb and 0xFF) / 255.0
        val mx = max(r, max(g, b))
        val mn = min(r, min(g, b))
        val d = mx - mn
        // Qt reports hue -1 for greys; here 0 stands in, and with s == 0 the
        // hue is unused anyway.
        val h = when {
            d == 0.0 -> 0.0
            mx == r -> ((g - b) / d / 6.0 + 1.0) % 1.0
            mx == g -> ((b - r) / d + 2.0) / 6.0
            else -> ((r - g) / d + 4.0) / 6.0
        }
        val s = if (mx == 0.0) 0.0 else d / mx
        return Triple(h, s, mx)
    }

    /**
     * HSV to ARGB the way `QColor.setHsvF` does it.
     *
     * Qt quantises the hue to 1/100 of a degree and rounds each channel
     * straight to 8 bits (not through 16), so a naive conversion lands a step
     * away on some colours -- the same quirk the EQ band colours had to match
     * (EqPresetCodec.bandColorArgb).
     */
    private fun hsvToArgb(hIn: Double, sIn: Double, vIn: Double): Int {
        val s = sIn.coerceIn(0.0, 1.0)
        val v = vIn.coerceIn(0.0, 1.0)
        // Qt stores hue as an int in 1/100 degree units.
        val hDeg = Math.round(hIn.coerceIn(0.0, 1.0) * 360.0 * 100.0) / 100.0
        val c = v * s
        val hp = (hDeg / 60.0) % 6.0
        val x = c * (1.0 - Math.abs(hp % 2.0 - 1.0))
        val (r1, g1, b1) = when (hp.toInt()) {
            0 -> Triple(c, x, 0.0)
            1 -> Triple(x, c, 0.0)
            2 -> Triple(0.0, c, x)
            3 -> Triple(0.0, x, c)
            4 -> Triple(x, 0.0, c)
            else -> Triple(c, 0.0, x)
        }
        val m = v - c
        fun ch(f: Double) = Math.round((f + m) * 255.0).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (ch(r1) shl 16) or (ch(g1) shl 8) or ch(b1)
    }


    /**
     * True when the palette actually on screen is a dark one.
     *
     * Ported from `is_effective_dark()` (constants.py:566), including its test:
     * HSV value below 128. The desktop asks the background rather than the
     * dark/light switch because a system theme can put a light palette on
     * screen while the switch still reads dark -- and on Android "system"
     * likewise means Material You, which decides the same thing independently.
     */
    fun isDarkBackground(argb: Int): Boolean {
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        return max(r, max(g, b)) < 128
    }
}
