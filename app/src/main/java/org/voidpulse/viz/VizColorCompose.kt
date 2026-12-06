package org.voidpulse.viz

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import org.voidpulse.audio.DspSettings
import org.voidpulse.ui.theme.VoidTheme

/**
 * [VizColor.barColorArgb] wired to the live palette and brightness slider.
 *
 * Recomputed only when one of its inputs changes, so dragging the slider
 * repaints while an untouched frame costs nothing.
 */
@Composable
fun rememberVizBarColor(): Color {
    val palette = VoidTheme.palette
    val brightness by DspSettings.vizBrightness.collectAsState()
    val accent = palette.accent
    val bg = palette.bg
    return remember(accent, bg, brightness) {
        Color(
            VizColor.barColorArgb(
                accentArgb = accent.toArgb(),
                brightness = brightness,
                dark = VizColor.isDarkBackground(bg.toArgb()),
                backgroundArgb = bg.toArgb(),
            )
        )
    }
}
