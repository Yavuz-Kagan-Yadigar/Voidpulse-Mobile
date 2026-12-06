package org.voidpulse.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Equalizer
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.Lyrics
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.RepeatOne
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.Player
import org.voidpulse.audio.DspSettings
import org.voidpulse.library.Track
import org.voidpulse.ui.theme.VoidTheme
import org.voidpulse.ui.theme.rememberShape
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import org.voidpulse.viz.SpectrumVisualizer
import org.voidpulse.viz.rememberSpectrumEngine

/**
 * The transport bar, laid out as the desktop one is (controlbar.py).
 *
 * The spectrum is not a widget sitting next to the controls -- it fills the
 * bar, and the transport sits on top of it. That is the desktop's defining
 * look, and it is why the visualiser is drawn first and the controls after.
 *
 * The seek bar is a thin full-width line above the bar rather than a Material
 * slider: at this width a track-and-thumb slider reads as a scrollbar.
 */
@Composable
fun ControlBar(
    state: PlaybackUiState,
    /** Position flow, collected at the leaf so the tick recomposes only it. */
    position: kotlinx.coroutines.flow.StateFlow<Long>,
    track: Track?,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onSeek: (Long) -> Unit,
    onToggleShuffle: () -> Unit,
    onCycleRepeat: () -> Unit,
    onOpenEq: () -> Unit,
    onOpenQueue: () -> Unit,
    onOpenLyrics: () -> Unit,
    onOpenNowPlaying: () -> Unit,
    onOpenSettings: () -> Unit,
    onBlackout: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = VoidTheme.palette
    val coverMode by UiSettings.coverMode.collectAsState()
    val vizOn by DspSettings.vizEnabled.collectAsState()
    val vizStyle by DspSettings.vizStyle.collectAsState()
    val barHeight by UiSettings.controlBarHeight.collectAsState()

    val engine = rememberSpectrumEngine(enabled = vizOn && state.isPlaying)

    Column(modifier.fillMaxWidth().background(p.bg)) {
        SeekLine(state, position, onSeek)

        // Whatever the seam above the bar was dragged to. The visualiser is
        // laid out with fillMaxSize inside this box, so its height is this one.
        BoxWithConstraints(Modifier.fillMaxWidth().height(barHeight.dp)) {
            // A phone cannot hold the cover, a readable title, five transport
            // buttons and six more besides -- at full size. So everything but
            // the title shrinks until the title has room again: the cover, the
            // glyphs and the text all scale together, and every action stays
            // where it was.
            //
            // Folding the secondary actions into an overflow menu was the old
            // answer, and it was the worse one: shuffle and repeat -- controls
            // you toggle mid-listen -- went two taps away and off the surface
            // you were looking at, on exactly the screens where the bar is the
            // only player UI on show.
            // The two halves are weighted equally so the transport lands on
            // the bar's centre line, which means the six action icons have to
            // fit in *half* of what the transport leaves -- not in whatever is
            // left over. Sizing against the raw width instead cut the last
            // icon off the right edge at 360 dp, which is the width this is
            // for.
            //
            //   6u <= (W - (4u + 1.3u)) / 2   =>   u <= W / 17.3
            val avail = maxWidth - BAR_PADDING * 2
            val btn = minOf(BTN_FULL, avail / BUTTONS_PER_WIDTH).coerceAtLeast(18.dp)
            val scale = btn / BTN_FULL
            val glyph = btn * (GLYPH_FULL / BTN_FULL)
            val playSize = btn * (PLAY_FULL / BTN_FULL)
            // The cover is the bar's height less a hairline of padding, not a
            // multiple of the button: the artwork is the one thing in here
            // that gets better the bigger it is, and the bar is draggable
            // precisely so it can be made big. Capped at a quarter of the
            // width so a tall bar on a narrow screen does not leave the title
            // with nothing -- at 96 dp tall and 360 dp wide the cap is what is
            // binding, and above that the bar's own height is.
            val coverSize = minOf(maxHeight - COVER_PADDING * 2, maxWidth / 4)
                .coerceAtLeast(24.dp)
            val titleSize = (14 * scale).coerceAtLeast(10f).sp
            val artistSize = (11 * scale).coerceAtLeast(9f).sp

            // Not while the now-playing screen or the blackout overlay is up:
            // they are opaque and full-screen, and this would be a second
            // spectrum drawn per frame for pixels nobody can see.
            if (vizOn && !org.voidpulse.viz.VizOcclusion.active) {
                SpectrumVisualizer(
                    engine = engine,
                    // Brightness lives in the colour, as on the desktop.
                    color = org.voidpulse.viz.rememberVizBarColor(),
                    style = vizStyle,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            Row(
                Modifier.fillMaxSize().padding(horizontal = BAR_PADDING),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // ── now playing ──────────────────────────────────────────────
                //
                // This side and the cluster on the right carry the same weight
                // so that the transport in between lands on the bar's centre
                // line. Weighting only one side, which is what this did before,
                // centres the transport on whatever is left over instead -- it
                // sat a good hundred pixels left of centre, moving with the
                // length of the track title.
                Row(
                    Modifier.weight(1f).clickable(onClick = onOpenNowPlaying),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ControlCover(track, coverMode, coverSize)
                    Spacer(Modifier.width((10.dp * scale).coerceAtLeast(6.dp)))
                    Column {
                        Text(
                            state.title.ifBlank { "—" },
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            fontSize = titleSize, color = p.fg,
                        )
                        Text(
                            state.artist, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            fontSize = artistSize, color = p.fg2,
                        )
                    }
                }

                // ── transport ────────────────────────────────────────────────
                BarIcon(
                    Icons.Default.Shuffle, "Karıştır", btn, glyph,
                    tint = if (state.shuffle) p.accent else p.fg2,
                    onClick = onToggleShuffle,
                )
                BarIcon(Icons.Default.SkipPrevious, "Önceki", btn, glyph, p.fg, onPrevious)
                PlayButton(state.isPlaying, playSize, onPlayPause)
                BarIcon(Icons.Default.SkipNext, "Sonraki", btn, glyph, p.fg, onNext)
                BarIcon(
                    if (state.repeatMode == Player.REPEAT_MODE_ONE) Icons.Default.RepeatOne
                    else Icons.Default.Repeat,
                    "Tekrar", btn, glyph,
                    tint = if (state.repeatMode == Player.REPEAT_MODE_OFF) p.fg2 else p.accent,
                    onClick = onCycleRepeat,
                )

                // ── right cluster ────────────────────────────────────────────
                Row(
                    Modifier.weight(1f),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BarIcon(Icons.Default.Equalizer, "DSP", btn, glyph, p.fg2, onOpenEq)
                    BarIcon(Icons.Default.Lyrics, "Sözler", btn, glyph, p.fg2, onOpenLyrics)
                    BarIcon(Icons.AutoMirrored.Filled.QueueMusic, "Kuyruk", btn, glyph, p.fg2, onOpenQueue)
                    BarIcon(Icons.Default.DarkMode, "Karart", btn, glyph, p.fg2, onBlackout)
                    BarIcon(Icons.Default.Settings, "Ayarlar", btn, glyph, p.fg2, onOpenSettings)
                    BarIcon(
                        Icons.Default.Fullscreen, "Tam ekran", btn, glyph, p.fg2,
                        onOpenNowPlaying,
                    )
                }
            }
        }
    }
}

/**
 * One transport or action button, sized by the bar rather than by Material.
 *
 * `IconButton` cannot be made smaller than 48 dp -- it enforces its own
 * minimum touch target -- which is exactly the constraint that pushed half the
 * bar into an overflow menu before.
 */
@Composable
private fun BarIcon(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    description: String,
    button: Dp,
    glyph: Dp,
    tint: Color,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .size(button)
            .clip(rememberShape(button / 2))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, description, tint = tint, modifier = Modifier.size(glyph))
    }
}

/**
 * Full-width seek line.
 *
 * Dragging is handled directly rather than through a Slider so the whole
 * width is a hit target -- the desktop's JumpSlider behaves the same way,
 * jumping to wherever you touch instead of requiring you to catch the handle.
 */
@Composable
private fun SeekLine(
    state: PlaybackUiState,
    position: kotlinx.coroutines.flow.StateFlow<Long>,
    onSeek: (Long) -> Unit,
) {
    // Collected here rather than passed in: the seek line is the only part of
    // the control bar that has to move with the clock.
    val positionMs by position.collectAsState()
    val p = VoidTheme.palette
    var dragFraction by remember { mutableStateOf<Float?>(null) }
    var width by remember { mutableFloatStateOf(1f) }
    val dragging = dragFraction != null

    val fraction = dragFraction
        ?: if (state.durationMs > 0) positionMs.toFloat() / state.durationMs else 0f

    // Elapsed | line | total, inset from the screen edges so the knob at 0:00
    // and at the end is not under the bezel or the edge-swipe zone.
    Row(
        Modifier.fillMaxWidth().padding(horizontal = BAR_PADDING),
        verticalAlignment = Alignment.CenterVertically,
    ) {
    val labelShown = if (dragging) (fraction * state.durationMs).toLong() else positionMs
    Text(fmt(labelShown), fontSize = 11.sp, color = p.fg2, maxLines = 1)
    Spacer(Modifier.width(8.dp))
    Box(
        Modifier
            .weight(1f)
            .height(18.dp)
            // Measured here rather than in the gesture handler: the knob has to
            // know where to sit before anyone has touched the bar.
            .onSizeChanged { width = it.width.toFloat().coerceAtLeast(1f) }
            .pointerInput(state.durationMs) {
                width = size.width.toFloat()
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        dragFraction = (offset.x / size.width).coerceIn(0f, 1f)
                    },
                    onDragEnd = {
                        dragFraction?.let { onSeek((it * state.durationMs).toLong()) }
                        dragFraction = null
                    },
                    onDragCancel = { dragFraction = null },
                ) { change, _ ->
                    dragFraction = (change.position.x / size.width).coerceIn(0f, 1f)
                }
            }
            .pointerInput(state.durationMs) {
                detectTapGestures { offset ->
                    onSeek(((offset.x / size.width).coerceIn(0f, 1f) * state.durationMs).toLong())
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.fillMaxWidth().height(2.dp).background(p.border))
        Box(
            Modifier
                .fillMaxWidth(fraction.coerceIn(0f, 1f))
                .height(2.dp)
                .background(p.accent)
                .align(Alignment.CenterStart),
        )

        // The knob. The line alone gave no clue that it could be dragged, and
        // no feedback that it was being dragged -- the fill just moved. It
        // takes its corners from the radius slider like the rest of the app,
        // and grows while held so the finger covering it is not the only sign
        // anything is happening.
        val knob = if (dragging) KNOB_DRAG else KNOB_IDLE
        val knobPx = with(LocalDensity.current) { knob.toPx() }
        Box(
            Modifier
                .align(Alignment.CenterStart)
                .offset {
                    IntOffset(
                        (fraction.coerceIn(0f, 1f) * width - knobPx / 2f).roundToInt(),
                        0,
                    )
                }
                .size(knob)
                .background(p.accent, rememberShape(knob / 2)),
        )
    }
    Spacer(Modifier.width(8.dp))
    Text(fmt(state.durationMs), fontSize = 11.sp, color = p.fg2, maxLines = 1)
    }
}

/** Accent outline and glyph over a faint accent fill. */
@Composable
internal fun PlayButton(isPlaying: Boolean, size: Dp, onClick: () -> Unit) {
    val p = VoidTheme.palette
    // Same radius rule as every other button: the corner-radius slider decides.
    val shape = rememberShape(size / 2)
    Box(
        Modifier
            .size(size)
            .clip(shape)
            .background(p.accent.copy(alpha = 0.08f))
            .border((size * 0.05f).coerceAtLeast(1.5.dp), p.accent, shape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
            if (isPlaying) "Duraklat" else "Çal",
            tint = p.accent,
            modifier = Modifier.size(size * 0.5f),
        )
    }
}

@Composable
private fun ControlCover(track: Track?, coverMode: UiSettings.CoverMode, size: Dp) {
    // "Kapalı" removes the artwork, it does not replace it with a placeholder;
    // the transport simply starts where the cover would have been.
    if (coverMode == UiSettings.CoverMode.OFF) return
    val p = VoidTheme.palette
    val shape = rememberShape(size / 2)
    val accent = if (coverMode == UiSettings.CoverMode.ACCENT) p.accent.toArgb() else null
    val cover = track?.let { org.voidpulse.library.rememberCover(it, accent).value }
    Box(
        Modifier.size(size).clip(shape).background(p.bg3),
        contentAlignment = Alignment.Center,
    ) {
        if (cover != null) {
            androidx.compose.foundation.Image(
                bitmap = cover,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                // Held back so the spectrum behind it stays readable through
                // the artwork: at this size the cover covers a quarter of the
                // bar, and the bars are the reason the bar is tall.
                alpha = COVER_ALPHA,
                contentScale = androidx.compose.ui.layout.ContentScale.Crop,
            )
        } else {
            Icon(
                Icons.AutoMirrored.Filled.QueueMusic, null,
                tint = p.fg2, modifier = Modifier.size(size * 0.42f),
            )
        }
    }
}

private val KNOB_IDLE = 10.dp
private val KNOB_DRAG = 14.dp

/**
 * What the bar holds at full size, and the width one button costs.
 *
 * Everything is sized off the button: the glyph inside it, the play button,
 * the cover and the type all keep their full-size ratios to it. So the bar has
 * exactly one thing to solve for -- how wide a button may be before the six
 * action icons no longer fit in half of what the transport leaves.
 *
 * [BUTTONS_PER_WIDTH] is that answer: ten buttons, one of them 1.3x for play,
 * across two equally weighted halves. Full size returns at about 700 dp, which
 * is where the bar stopped needing to shrink before.
 */
private val BAR_PADDING = 12.dp
private val BTN_FULL = 40.dp
private val GLYPH_FULL = 24.dp
private val PLAY_FULL = 52.dp
private const val BUTTONS_PER_WIDTH = 17.3f

/** Breathing room above and below the cover, and all it gets. */
private val COVER_PADDING = 4.dp

/** How much of the spectrum shows through the artwork. */
private const val COVER_ALPHA = 0.75f
