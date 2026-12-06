package org.voidpulse.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.voidpulse.lyrics.LrcLine
import org.voidpulse.lyrics.Lrc
import org.voidpulse.ui.theme.VoidTheme

/** What the lyrics panel is currently showing. */
sealed interface LyricsState {
    data object Idle : LyricsState
    data object Loading : LyricsState
    data class Synced(val lines: List<LrcLine>, val source: String = "") : LyricsState
    data class Plain(val text: String, val source: String = "") : LyricsState
    data class Empty(val reason: String = "Şarkı sözü bulunamadı") : LyricsState
}

/**
 * Lyrics display, ported from `lyrics.py`'s LyricsPanel.
 *
 * Synced lyrics centre on the active line and dim the rest, and tapping a line
 * seeks to it -- the desktop's ClickableLyricLine. Plain lyrics just scroll.
 */
@Composable
fun LyricsPanel(
    state: LyricsState,
    /**
     * The position flow rather than a value: collected here, so the four ticks
     * a second stop at this panel instead of recomposing everything above it.
     */
    position: kotlinx.coroutines.flow.StateFlow<Long>,
    title: String,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = VoidTheme.palette
    Column(modifier.fillMaxSize().background(p.bg2)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                title.ifBlank { "Şarkı sözü" },
                Modifier.weight(1f),
                color = p.fg2, fontSize = 11.sp, maxLines = 1,
            )
            if (state is LyricsState.Synced) {
                Text("synced", color = p.accent, fontSize = 9.sp)
            }
        }
        HorizontalDivider(color = p.border)

        when (state) {
            is LyricsState.Loading ->
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = p.accent, strokeWidth = 2.dp)
                }
            is LyricsState.Idle, is LyricsState.Empty ->
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        (state as? LyricsState.Empty)?.reason ?: "—",
                        color = p.fg2, fontSize = 12.sp,
                    )
                }
            is LyricsState.Plain ->
                Text(
                    state.text,
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                        .padding(16.dp),
                    color = p.fg, fontSize = 13.sp, textAlign = TextAlign.Center,
                )
            is LyricsState.Synced -> SyncedLyrics(state.lines, position, onSeek)
        }
    }
}

@Composable
private fun SyncedLyrics(
    lines: List<LrcLine>,
    positionFlow: kotlinx.coroutines.flow.StateFlow<Long>,
    onSeek: (Long) -> Unit,
) {
    val positionMs by positionFlow.collectAsState()
    val p = VoidTheme.palette
    val active = remember(lines, positionMs) { Lrc.activeIndex(lines, positionMs.toInt()) }
    val listState = rememberLazyListState()

    // Keep the active line *in* the middle, measured rather than guessed.
    //
    // This used to scroll to `active - 3`, which centres the line only when
    // the panel happens to show about seven of them. It does not: the panel is
    // a different height on every screen, and the line height moves with the
    // display's density and font scale, so the active line sat above or below
    // centre depending on the device. Placing it by pixels -- half the
    // viewport, less half the line -- lands it in the middle on all of them.
    //
    // Animated so a jump between verses reads as movement rather than a cut.
    LaunchedEffect(active) {
        if (active < 0) return@LaunchedEffect
        val info = listState.layoutInfo
        val viewport = info.viewportEndOffset - info.viewportStartOffset
        // The line's own height when it is on screen; any line's, when it is
        // not yet -- they are the same height until one wraps.
        val lineHeight = info.visibleItemsInfo.firstOrNull { it.index == active }?.size
            ?: info.visibleItemsInfo.firstOrNull()?.size
            ?: 0
        if (viewport <= 0) {
            // Nothing laid out yet to measure against; the next position tick
            // arrives in well under a second and centres it properly.
            listState.animateScrollToItem(active)
            return@LaunchedEffect
        }
        listState.animateScrollToItem(active, -(viewport - lineHeight) / 2)
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        state = listState,
        contentPadding = PaddingValues(vertical = 24.dp, horizontal = 16.dp),
    ) {
        itemsIndexed(lines) { index, line ->
            val isActive = index == active
            // Accent for the line being sung, as the desktop paints it (RED in
            // lyrics.py's delegate) and as the blackout overlay already did.
            // Plain foreground made the active line the same colour as every
            // other piece of text on the screen.
            val color by animateColorAsState(
                if (isActive) p.accent else p.fg2.copy(alpha = 0.55f),
                label = "lyricColor",
            )
            Text(
                line.text.ifBlank { "·" },
                Modifier
                    .fillMaxWidth()
                    .clickable { onSeek(line.timeMs.toLong()) }
                    .padding(vertical = 6.dp),
                color = color,
                fontSize = if (isActive) 15.sp else 13.sp,
                textAlign = TextAlign.Center,
            )
        }
    }
}
