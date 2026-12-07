package org.voidpulse.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.zIndex
import kotlin.math.roundToInt
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.voidpulse.library.Track
import org.voidpulse.ui.theme.VoidTheme

/**
 * The play queue, ported from `queue_panel.py`.
 *
 * Header carries the count and a Clear action, exactly as the desktop's
 * "Up Next · N tracks · Clear" strip does; rows are numbered and show
 * artist and duration under the title.
 */
@Composable
fun QueuePanel(
    upcoming: List<Track>,
    currentIndex: Int,
    onPlayAt: (Int) -> Unit,
    onClear: () -> Unit,
    onMove: (from: Int, to: Int) -> Unit = { _, _ -> },
    /** Drop one entry, the desktop's "Remove from Queue". */
    onRemove: (Int) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val p = VoidTheme.palette
    // The panel publishes where it is so a drag from the library knows when the
    // finger is over it -- the drop-target half of the desktop's `_QueueList`.
    val over = QueueDrag.overQueue && QueueDrag.track != null
    Column(
        modifier
            .fillMaxSize()
            .onGloballyPositioned { QueueDrag.queueBounds = it.boundsInWindow() }
            .background(if (over) p.bg3 else p.bg2)
            .then(
                if (over) Modifier.border(1.5.dp, p.accent)
                else Modifier
            )
    ) {
        if (over) {
            Text(
                "Drop into queue",
                Modifier.fillMaxWidth().padding(vertical = 4.dp),
                color = p.accent,
                fontSize = 11.sp,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Up Next", Modifier.weight(1f), color = p.fg2, fontSize = 11.sp)
            Text("${upcoming.size} tracks", color = p.fg2, fontSize = 10.sp)
            Spacer(Modifier.width(10.dp))
            Text(
                "Clear",
                Modifier.clickable(onClick = onClear),
                color = p.accent,
                fontSize = 10.sp,
            )
        }
        HorizontalDivider(color = p.border)

        if (upcoming.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("Queue is empty", color = p.fg2, fontSize = 12.sp)
            }
            return@Column
        }

        // Long-press then drag reorders, the touch equivalent of the desktop's
        // drag-and-drop queue (queue_panel.py). The row lifts under the finger
        // so it is obvious the gesture took, which is the same affordance
        // LongPressFilter gives on the desktop.
        // The desktop's hold menu on a queue row: play, the four move actions
        // and remove (queue_panel.py:412). Reordering by dragging is the touch
        // gesture; the menu is how you move a row precisely, or across a long
        // queue where dragging would mean scrolling with a finger down.
        var menuIndex by remember { mutableStateOf(-1) }
        var dragIndex by remember { mutableStateOf(-1) }
        var dragOffset by remember { mutableFloatStateOf(0f) }
        val rowHeightPx = with(LocalDensity.current) { 46.dp.toPx() }

        LazyColumn(
            Modifier
                .fillMaxSize()
                // The list's own top and pitch, so a drop from the library can
                // be placed at a row rather than only appended.
                .onGloballyPositioned {
                    QueueDrag.listTop = it.boundsInWindow().top
                    QueueDrag.rowHeight = rowHeightPx
                }
        ) {
            itemsIndexed(upcoming, key = { _, t -> t.id }) { index, track ->
                val playing = index == currentIndex
                val dragging = index == dragIndex
                Row(
                    Modifier
                        .fillMaxWidth()
                        .zIndex(if (dragging) 1f else 0f)
                        .offset { IntOffset(0, if (dragging) dragOffset.toInt() else 0) }
                        // One long-press handler, not two: a second
                        // `detectTapGestures(onLongPress)` alongside this would
                        // never fire, because whichever gesture detector claims
                        // the pointer first keeps it. So the hold does both --
                        // move the finger and it reorders, hold still and it
                        // opens the menu. Same split as the library list.
                        .pointerInput(track.id, upcoming.size) {
                            // Both endings are handled the same way. A hold
                            // that never moves ends in onDragCancel here, not
                            // onDragEnd -- the LazyColumn's scroll consumes the
                            // up before the drag detector sees it -- so keying
                            // the menu off onDragEnd alone made it unreachable.
                            fun finish() {
                                if (kotlin.math.abs(dragOffset) < rowHeightPx / 2f) {
                                    menuIndex = index
                                } else {
                                    val moved = (dragOffset / rowHeightPx).roundToInt()
                                    val target = (index + moved).coerceIn(0, upcoming.lastIndex)
                                    if (target != index) onMove(index, target)
                                }
                                dragIndex = -1
                                dragOffset = 0f
                            }
                            detectDragGesturesAfterLongPress(
                                onDragStart = { dragIndex = index; dragOffset = 0f },
                                onDragEnd = { finish() },
                                onDragCancel = { finish() },
                            ) { change, drag ->
                                change.consume()
                                dragOffset += drag.y
                            }
                        }
                        // `detectTapGestures`, not `clickable`: clickable treats
                        // any press-and-release as a click regardless of how
                        // long it was held, so holding a row played it and ate
                        // the up event the long-press menu was waiting for.
                        .pointerInput(track.id) {
                            detectTapGestures(onTap = { onPlayAt(index) })
                        }
                        .background(
                            when {
                                dragging -> p.bg4
                                playing -> p.sel
                                else -> p.bg2
                            }
                        )
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "${index + 1}.",
                        Modifier.width(24.dp),
                        color = p.fg2,
                        fontSize = 10.sp,
                    )
                    Column(Modifier.weight(1f)) {
                        Text(
                            track.title,
                            color = if (playing) p.accent else p.fg,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            listOf(track.artist, track.durationString())
                                .filter { it.isNotBlank() }.joinToString(" · "),
                            color = p.fg2,
                            fontSize = 10.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    androidx.compose.material3.DropdownMenu(
                        expanded = menuIndex == index,
                        onDismissRequest = { menuIndex = -1 },
                    ) {
                        QueueMenuItem("▶  Play", true) { onPlayAt(index); menuIndex = -1 }
                        QueueMenuItem("⤒  Move to top", index > 0) {
                            onMove(index, 0); menuIndex = -1
                        }
                        QueueMenuItem("▲  Up", index > 0) {
                            onMove(index, index - 1); menuIndex = -1
                        }
                        QueueMenuItem("▼  Down", index < upcoming.lastIndex) {
                            onMove(index, index + 1); menuIndex = -1
                        }
                        QueueMenuItem("⤓  Move to bottom", index < upcoming.lastIndex) {
                            onMove(index, upcoming.lastIndex); menuIndex = -1
                        }
                        HorizontalDivider(color = p.border)
                        QueueMenuItem("✕  Remove from queue", true) {
                            onRemove(index); menuIndex = -1
                        }
                        QueueMenuItem("✕  Clear queue", true) {
                            onClear(); menuIndex = -1
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QueueMenuItem(label: String, enabled: Boolean, onClick: () -> Unit) {
    val p = VoidTheme.palette
    androidx.compose.material3.DropdownMenuItem(
        text = {
            Text(label, color = if (enabled) p.fg else p.border2, fontSize = 12.sp)
        },
        enabled = enabled,
        onClick = onClick,
    )
}
