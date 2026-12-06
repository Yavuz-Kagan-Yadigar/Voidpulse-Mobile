package org.voidpulse.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.voidpulse.ui.theme.VoidTheme

/**
 * A draggable divider, the Android form of `QSplitter`'s handle.
 *
 * The desktop shell is three `QSplitter` panes and the user is expected to
 * drag the seams (`main_window.py:159` sets their starting sizes). A plain
 * divider looks the same but does nothing, so this is the divider *and* the
 * handle: a bar to look at, with a wider invisible grab area around it,
 * because the visible bar is a mouse-sized affordance and this is a
 * touchscreen.
 *
 * The size is owned by the caller so it can persist it. What this reports is
 * **the total movement since the seam was grabbed**, not a per-event delta, so
 * the caller sets `sizeAtGrab + total` and the seam is on the finger by
 * construction. Deltas were what it reported before, and three separate things
 * ate them:
 *
 *  - `Modifier.pointerInput(Unit)` never restarts, so the running gesture kept
 *    calling the *first* composition's `onDrag` -- a closure over that
 *    composition's pane sizes. [rememberUpdatedState] is the fix for that half.
 *  - a delta added to a size that a clamp had since overridden is a delta
 *    thrown away, and they only ever get thrown away in one direction.
 *  - `detectDragGestures` swallows the touch slop before its first report, so
 *    the seam ended up permanently that far behind the finger.
 *
 * Measured on the tablet before this: a 300 px drag moved the band 133 px, and
 * a 100 px drag moved it 22 px the *wrong* way.
 */
/**
 * The grab area -- in dp, unlike the bar it wraps.
 *
 * The bar is chrome and wants to be the same weight on every screen, but the
 * thing grabbing it is a fingertip, and a fingertip is the same size on every
 * screen too. At ten device pixels this was 11 dp on the tablet's stretched
 * 139 dpi and 3.3 dp on a 3x phone -- a seam that could not be caught at all on
 * the denser screen. 20 dp is under half Material's 48 dp target, which is as
 * far as it can go before it becomes a band of the library that does not answer
 * to touch.
 */
private val HANDLE_TOUCH = 20.dp

/**
 * Thickness of the visible bar, in device pixels rather than dp.
 *
 * A seam is a piece of chrome, not content: it wants to be the same weight on
 * every screen the way a window border is, and in dp it would grow with the
 * density until it looked like a panel of its own on a phone.
 */
private const val HANDLE_PX = 5

/**
 * The seam's colour, from the palette rather than hardcoded.
 *
 * #2B2B2B on an OLED black background is 43/255 of grey across five pixels:
 * technically drawn, and reported as missing. A collapsed pane leans on its
 * seam being findable -- it is the only way back -- so it is drawn in the
 * muted foreground when there is nothing beside it, and in the border colour
 * when it is a divider between two things that are already visible.
 */
@Composable
private fun handleColor(prominent: Boolean): androidx.compose.ui.graphics.Color {
    val p = VoidTheme.palette
    return if (prominent) p.fg2 else p.border2
}

/**
 * @param onDragStart the seam has been grabbed; the caller records the size it
 *   is about to resize *from*, because everything after is measured against it.
 * @param onDrag total movement since the grab, signed along the axis.
 * @param onDragEnd the finger is up, which is when a pane decides whether it
 *   is small enough to close.
 */
@Composable
fun VerticalSplitter(
    onDrag: (Dp) -> Unit,
    modifier: Modifier = Modifier,
    onDragStart: () -> Unit = {},
    onDragEnd: () -> Unit = {},
    /** True when the pane beside it is collapsed and this is all that is left. */
    prominent: Boolean = false,
) {
    val p = VoidTheme.palette
    val idle = handleColor(prominent)
    val density = LocalDensity.current
    var dragging by remember { mutableStateOf(false) }
    // The gesture coroutine outlives every recomposition, so it has to reach
    // the *current* callbacks rather than the ones it was born with.
    val report by rememberUpdatedState(onDrag)
    val grab by rememberUpdatedState(onDragStart)
    val release by rememberUpdatedState(onDragEnd)

    Box(
        modifier
            .width(HANDLE_TOUCH)
            .fillMaxHeight()
            .pointerInput(Unit) {
                awaitEachGesture {
                    // No touch slop: this is a handle, it exists to be dragged,
                    // and slop here is a fixed offset between the seam and the
                    // finger for the rest of the gesture.
                    val down = awaitFirstDown(requireUnconsumed = false)
                    var total = 0f
                    dragging = true
                    grab()
                    drag(down.id) { change ->
                        change.consume()
                        total += change.position.x - change.previousPosition.x
                        report(total.toDp())
                    }
                    dragging = false
                    release()
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .width(with(density) { HANDLE_PX.toDp() })
                .fillMaxHeight()
                .background(if (dragging) p.accent else idle)
        )
    }
}

/**
 * The same, for a seam between stacked panes.
 *
 * It carries [onDragStart] and [onDragEnd] for the same reason the vertical one
 * does: upright, the sidebar and the dock are stacked bands whose seams are
 * these, and a band decides whether it is small enough to close when the finger
 * comes up rather than while it is still moving.
 */
@Composable
fun HorizontalSplitter(
    onDrag: (Dp) -> Unit,
    modifier: Modifier = Modifier,
    onDragStart: () -> Unit = {},
    onDragEnd: () -> Unit = {},
    prominent: Boolean = false,
) {
    val p = VoidTheme.palette
    val idle = handleColor(prominent)
    val density = LocalDensity.current
    var dragging by remember { mutableStateOf(false) }
    val report by rememberUpdatedState(onDrag)
    val grab by rememberUpdatedState(onDragStart)
    val release by rememberUpdatedState(onDragEnd)

    Box(
        modifier
            .height(HANDLE_TOUCH)
            .fillMaxWidth()
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    var total = 0f
                    dragging = true
                    grab()
                    drag(down.id) { change ->
                        change.consume()
                        total += change.position.y - change.previousPosition.y
                        report(total.toDp())
                    }
                    dragging = false
                    release()
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .height(with(density) { HANDLE_PX.toDp() })
                .fillMaxWidth()
                .background(if (dragging) p.accent else idle)
        )
    }
}
