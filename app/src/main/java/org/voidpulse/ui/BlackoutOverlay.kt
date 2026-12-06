package org.voidpulse.ui

import android.app.Activity
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.util.Locale
import kotlin.random.Random
import kotlinx.coroutines.delay
import org.voidpulse.audio.DspSettings
import org.voidpulse.ui.theme.VoidTheme
import org.voidpulse.viz.SpectrumVisualizer
import org.voidpulse.viz.rememberSpectrumEngine

/**
 * OLED burn-in protection overlay, ported from `blackout_overlay.py`.
 *
 * Everything but the clock, track and progress readout is switched off, and
 * that block drifts to a new random position on every cycle so no pixel holds
 * a bright value for long. Timings follow the desktop build exactly:
 * 800 ms fade in, 8 s visible, 600 ms fade out, then reposition and repeat.
 *
 * The desktop needed `BypassWindowManagerHint` (X11-only) plus a manually
 * placed frameless window to get here. On Android it is a full-screen
 * composable with the system bars hidden -- simpler, and it works.
 */
@Composable
fun BlackoutOverlay(
    state: PlaybackUiState,
    /** Position flow, collected at the leaf so the tick recomposes only it. */
    position: kotlinx.coroutines.flow.StateFlow<Long>,
    scalePercent: Int = 100,
    showClock: Boolean = true,
    showViz: Boolean = false,
    lyrics: LyricsState = LyricsState.Idle,
    showLyrics: Boolean = false,
    onDismiss: () -> Unit,
) {
    val p = VoidTheme.palette
    val context = LocalContext.current
    val density = LocalDensity.current
    val positionMs by position.collectAsState()

    // Black, full-screen and on top: the shell's own visualiser underneath has
    // nothing to contribute while this is up.
    org.voidpulse.viz.VizOcclusion.CoversShell()

    // Immersive and awake for as long as the overlay is up. Both are undone on
    // the way out, including when the composable leaves for any other reason.
    DisposableEffect(Unit) {
        val activity = context as? Activity
        val window = activity?.window
        val controller = window?.let { WindowInsetsControllerCompat(it, it.decorView) }
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        controller?.apply {
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            controller?.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    var canvasSize by remember { mutableStateOf(IntOffset.Zero) }
    var blockSize by remember { mutableStateOf(IntOffset.Zero) }
    var offset by remember { mutableStateOf(IntOffset.Zero) }
    val alpha = remember { Animatable(0f) }

    // Fade cycle. Repositioning happens while invisible, so the block never
    // appears to jump.
    //
    // Keyed on the canvas alone, and *not* on the block's own size: the block
    // contains a clock and a position readout, so its width changes as the
    // digits do -- which restarted this effect every second or so and moved
    // the block while it was still at full opacity. That was the teleporting.
    // The size is read inside the loop instead, where it is only used to pick
    // the next spot.
    LaunchedEffect(canvasSize) {
        if (canvasSize == IntOffset.Zero) return@LaunchedEffect
        while (true) {
            // Whatever interrupted the cycle, the move happens at zero: fade
            // out first if anything is still showing.
            if (alpha.value > 0f) alpha.animateTo(0f, tween(FADE_OUT_MS))
            val maxX = (canvasSize.x - blockSize.x).coerceAtLeast(1)
            val maxY = (canvasSize.y - blockSize.y).coerceAtLeast(1)
            offset = IntOffset(Random.nextInt(maxX), Random.nextInt(maxY))
            alpha.animateTo(1f, tween(FADE_IN_MS))
            delay(HOLD_MS)
            alpha.animateTo(0f, tween(FADE_OUT_MS))
        }
    }

    BackHandler(onBack = onDismiss)

    val scale = (scalePercent.coerceIn(50, 200)) / 100f
    val maxWidthDp = androidx.compose.ui.platform.LocalConfiguration.current
        .screenWidthDp.toFloat()

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onSizeChanged { canvasSize = IntOffset(it.width, it.height) }
            // Any touch dismisses, matching the desktop's mousePressEvent.
            .pointerInput(Unit) { detectTapGestures { onDismiss() } },
    ) {
        // The desktop lays the overlay out inside a fixed block -- 520 px wide
        // or the screen less a margin, whichever is smaller -- and centres
        // everything horizontally in it (blackout_overlay.py:200, and the
        // AlignHCenter on every drawText). Ours was a left-aligned column of
        // whatever width its contents happened to be, with the progress bar
        // pinned at 220 dp regardless, so nothing lined up with anything.
        //
        // The band heights below are the desktop's own offsets: clock 34,
        // title 28, artist 24, three lyric lines of 20, a 16-band that holds
        // the elapsed/total times, then a 4 px bar with the spectrum hanging
        // off it.
        // Clamped after the scale, not before. The desktop's rule is
        // `min(520, screen - 60)` and then multiply by the scale factor
        // (blackout_overlay.py:200), which on a 360 dp phone at 125% asks for a
        // 375 dp block -- wider than the screen, with the elapsed and total
        // times sliced off at both edges.
        val blockW = (minOf(520f, maxWidthDp - 60f).coerceAtLeast(160f) * scale)
            .coerceAtMost(maxWidthDp - 24f)
            .coerceAtLeast(160f)
            .dp
        val barW = blockW - (20 * scale).dp

        Column(
            Modifier
                .offset { offset }
                .alpha(alpha.value)
                .onSizeChanged { blockSize = IntOffset(it.width, it.height) }
                .width(blockW),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (showClock) {
                // Seconds, and therefore a ticking clock: the desktop runs a
                // one-second QTimer against `HH:mm:ss`
                // (blackout_overlay.py:60, :273). This read the time only when
                // the block moved to a new corner, which with seconds on screen
                // would have been visibly wrong for minutes at a time.
                var now by remember { mutableStateOf("") }
                LaunchedEffect(Unit) {
                    val fmt = java.text.SimpleDateFormat("HH:mm:ss", Locale.getDefault())
                    while (true) {
                        now = fmt.format(java.util.Date())
                        delay(1000L - System.currentTimeMillis() % 1000L)
                    }
                }
                Band(34 * scale) {
                    Text(
                        now,
                        color = p.accent,
                        fontSize = (22 * scale).sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }

            Band(28 * scale) {
                Text(
                    state.title.ifBlank { "—" },
                    color = p.accent,
                    fontSize = (18 * scale).sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                )
            }

            Band(24 * scale) {
                Text(
                    state.artist,
                    color = p.accent.copy(alpha = 0.7f),
                    fontSize = (14 * scale).sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                )
            }

            // Three lines of context: what just passed, what is on now, what
            // comes next. Any more would defeat the point of the overlay.
            if (showLyrics && lyrics is LyricsState.Synced) {
                val active = org.voidpulse.lyrics.Lrc
                    .activeIndex(lyrics.lines, positionMs.toInt())
                for (offsetIdx in -1..1) {
                    Band(20 * scale) {
                        val i = active + offsetIdx
                        if (i in lyrics.lines.indices) {
                            Text(
                                lyrics.lines[i].text,
                                color = if (offsetIdx == 0) p.accent
                                        else p.accent.copy(alpha = 0.45f),
                                fontSize = (13 * scale).sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                // Centred as text, not just as a box: the line
                                // is given the bar's full width so it elides at
                                // the same place the desktop does, and without
                                // this it then sat left-aligned inside it.
                                textAlign = TextAlign.Center,
                                modifier = Modifier.width(barW),
                            )
                        }
                    }
                }
            }

            // Elapsed and total, at the two ends of the bar and just above it.
            //
            // Sized by its text rather than pinned to the desktop's 16 px band:
            // that band was measured for a 12 px bitmap font, and forcing a
            // 12 sp Compose line into it left the digits sitting on top of the
            // progress bar instead of above it.
            Row(
                Modifier.width(barW),
                verticalAlignment = Alignment.Bottom,
            ) {
                Text(
                    fmtMs(positionMs),
                    color = p.accent,
                    fontSize = (12 * scale).sp,
                    maxLines = 1,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    fmtMs(state.durationMs),
                    color = p.accent,
                    fontSize = (12 * scale).sp,
                    maxLines = 1,
                )
            }

            val progress = if (state.durationMs > 0)
                positionMs.toFloat() / state.durationMs else 0f
            Box(
                Modifier
                    .width(barW)
                    .height((4 * scale).dp)
                    .clip(MaterialTheme.shapes.extraSmall)
                    .background(p.accent.copy(alpha = 0.25f)),
            ) {
                Box(
                    Modifier
                        .fillMaxHeight()
                        .fillMaxWidth(progress.coerceIn(0f, 1f))
                        .background(p.accent),
                )
            }

            if (showViz) {
                val engine = rememberSpectrumEngine(enabled = state.isPlaying)
                // The style the user picked, not a hard-coded one: the desktop
                // reads the same `_viz_type` for the overlay as for the docked
                // bar (blackout_overlay.py:332), so switching to Line in
                // settings -- or by tapping the now-playing spectrum -- changes
                // both.
                val vizStyle by DspSettings.vizStyle.collectAsState()
                SpectrumVisualizer(
                    engine = engine,
                    // Brightness lives in the colour, as on the desktop.
                    color = org.voidpulse.viz.rememberVizBarColor(),
                    style = vizStyle,
                    // Hanging off the progress bar rather than standing under
                    // it, and flush against it: the desktop docks the overlay
                    // spectrum at the bar's lower edge and grows it downwards
                    // (blackout_overlay.py:326), which is what makes it read as
                    // part of the bar instead of a second widget.
                    inverted = true,
                    modifier = Modifier.width(barW).height((60 * scale).dp),
                )
            }
        }
    }
}

private const val FADE_IN_MS = 800
private const val HOLD_MS = 8_000L
private const val FADE_OUT_MS = 600

/**
 * One row of the overlay's layout, at the height the desktop gives it.
 *
 * The desktop paints into fixed rectangles rather than stacking widgets, so
 * the vertical rhythm is part of the design: keeping the bands means the
 * clock, title and artist sit where they do there whatever the text does.
 */
@Composable
private fun Band(heightDp: Float, content: @Composable () -> Unit) {
    Box(
        Modifier.fillMaxWidth().heightIn(min = heightDp.dp),
        contentAlignment = Alignment.Center,
    ) { content() }
}

/** `m:ss`, as the desktop's `_fmt_ms`. */
private fun fmtMs(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(total / 60, total % 60)
}
