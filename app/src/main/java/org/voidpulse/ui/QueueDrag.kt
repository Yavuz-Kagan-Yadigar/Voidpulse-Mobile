package org.voidpulse.ui

import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalViewConfiguration
import org.voidpulse.library.Track

/**
 * Dragging a track from the library onto the play queue.
 *
 * The desktop makes its library views drag sources and the queue a drop target
 * (`tracks_mime_data` / `QUEUE_MIME`, views.py; `_QueueList`, queue_panel.py).
 * Compose's own drag-and-drop API is built for carrying a ClipData between
 * windows; inside one window a shared piece of state is simpler and lets the
 * ghost follow the finger exactly.
 *
 * An object because there is one drag at a time in one window -- the same
 * reason the settings holders are objects.
 */
object QueueDrag {

    /** The track being dragged, or null when nothing is. */
    var track: Track? by mutableStateOf(null)
        private set

    /** Finger position in window coordinates, for drawing the ghost. */
    var position: Offset by mutableStateOf(Offset.Zero)
        private set

    /** Where the queue is on screen, published by the panel itself. */
    var queueBounds: Rect? = null

    /** Top of the queue's *list* in window coordinates, and its row pitch. */
    var listTop: Float = 0f
    var rowHeight: Float = 1f

    /**
     * Where in the queue a drop would land.
     *
     * The desktop's queue accepts a drop at a row, not just at the end
     * (`(list, int)` -- "filepaths, insert row; -1 = append", queue_panel.py),
     * so dropping between two tracks puts the new one there.
     */
    fun dropIndex(): Int {
        if (rowHeight <= 0f) return -1
        val y = position.y - listTop
        if (y < 0f) return 0
        return (y / rowHeight).toInt()
    }

    /** True while the finger is over the queue -- the panel highlights on it. */
    var overQueue: Boolean by mutableStateOf(false)
        private set

    fun begin(track: Track, at: Offset) {
        this.track = track
        moveTo(at)
    }

    fun moveTo(at: Offset) {
        position = at
        overQueue = queueBounds?.contains(at) == true
    }

    /** @return the track if it was dropped on the queue, null otherwise. */
    fun finish(): Track? {
        val dropped = if (overQueue) track else null
        track = null
        overQueue = false
        return dropped
    }

    fun cancel() {
        track = null
        overQueue = false
    }
}

/**
 * Long press on a library item: the context menu, and a drag to the queue if
 * the finger carries on moving.
 *
 * The menu opens *at the press*, not when the finger comes up. It used to wait
 * for the lift so that a hold-and-drag could mean something else -- but that
 * made every long press feel broken, and it made a finger resting on the list
 * (which is how a fling ends) open a menu the user never asked for. A long
 * press on Android has an instant, and this is it.
 *
 * The drag then takes over from the menu rather than competing with it: once
 * the finger moves past the touch slop, [onLongPressCancel] closes what just
 * opened and the queue ghost picks the gesture up.
 *
 * @param trackAt maps a position inside this element to a track, or null.
 */
@Composable
fun rememberLibraryDragSource(
    key: Any?,
    trackAt: (Offset) -> Track?,
    onLongPress: (Track) -> Unit,
    onLongPressCancel: () -> Unit,
    onDropOnQueue: (Track, Int) -> Unit,
): Modifier {
    var origin by remember { mutableStateOf(Offset.Zero) }
    val slop = LocalViewConfiguration.current.touchSlop
    val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current

    return Modifier
        .onGloballyPositioned { origin = it.positionInWindow() }
        .pointerInput(key, slop) {
            var candidate: Track? = null
            var moved = false
            var start = Offset.Zero
            // Both endings run the same code: a gesture that never moved has
            // already opened its menu, and one that did has a ghost to drop.
            fun finish() {
                if (moved) {
                    val at = QueueDrag.dropIndex()
                    QueueDrag.finish()?.let { onDropOnQueue(it, at) }
                }
                QueueDrag.cancel()
                candidate = null
            }
            detectDragGesturesAfterLongPress(
                onDragStart = { pos ->
                    candidate = trackAt(pos)
                    moved = false
                    start = pos
                    candidate?.let {
                        haptics.performHapticFeedback(
                            androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress
                        )
                        onLongPress(it)
                    }
                },
                onDragEnd = { finish() },
                onDragCancel = { finish() },
            ) { change, _ ->
                val t = candidate ?: return@detectDragGesturesAfterLongPress
                val here = change.position
                if (!moved && (here - start).getDistance() > slop) {
                    moved = true
                    // The menu opened on the press; this gesture turned out to
                    // be a drag, so take it back.
                    onLongPressCancel()
                    QueueDrag.begin(t, origin + here)
                }
                if (moved) QueueDrag.moveTo(origin + here)
            }
        }
}
