package org.voidpulse.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Equalizer
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.Image
import androidx.compose.ui.layout.ContentScale
import org.voidpulse.library.Track
import org.voidpulse.work.MetadataFetchWorker
import org.voidpulse.library.rememberCover
import androidx.compose.runtime.collectAsState
import org.voidpulse.audio.DspSettings
import org.voidpulse.ui.theme.VoidTheme
import org.voidpulse.ui.theme.rememberShape
import org.voidpulse.viz.SpectrumVisualizer
import org.voidpulse.viz.rememberSpectrumEngine

/**
 * Album art, shaped by the global corner radius.
 *
 * [fullRadius] is the radius this cover would have at 100% -- half its own
 * size, so the slider turns it into a circle at the top end and a square at
 * the bottom. Nothing here picks a shape; that is the point of the slider.
 */
@Composable
internal fun CoverBox(
    track: Track?,
    size: Dp,
    modifier: Modifier = Modifier,
    accentCovers: Boolean = false,
    /**
     * Passed in rather than collected here. Every cell drew one of these, so
     * collecting the setting inside meant a flow collector per visible row.
     */
    coversOn: Boolean = true,
) {
    val p = VoidTheme.palette
    val accent = if (accentCovers) p.accent.toArgb() else null
    // "Off" means no artwork at all -- not a placeholder where the artwork
    // would be. The desktop leaves the space out entirely and shifts the text
    // left (views.py:1387: the cover block is inside `if self._cover_on`), so
    // there is nothing to draw here either.
    if (!coversOn) return
    val cover = track?.let { rememberCover(it, accent).value }
    val shape = rememberShape(size / 2)

    Box(
        modifier.size(size).clip(shape).background(p.bg3),
        contentAlignment = Alignment.Center,
    ) {
        if (cover != null) {
            Image(
                bitmap = cover,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        } else {
            Icon(
                Icons.Default.MusicNote, null,
                tint = p.fg2,
                modifier = Modifier.size(size * 0.42f),
            )
        }
    }
}

/**
 * One library entry: a cover on the left, the text block centred beside it,
 * the whole cell a rounded rect whose radius is half its height at 100%.
 *
 * This is the desktop gallery cell (views.py:1309-1455) rather than a Material
 * card -- same fill/border states (BG2 idle, SEL playing, accent border while
 * playing) and the same stacked title/artist/album/format block.
 */
@Composable
fun LibraryScreen(
    tracks: List<Track>,
    total: Int,
    scanning: Boolean,
    query: String,
    playingId: Long,
    sortKey: SortKey,
    sortAsc: Boolean,
    onSort: (SortKey) -> Unit,
    onQueryChange: (String) -> Unit,
    onPlay: (Track) -> Unit,
    onLongPress: (Track) -> Unit = {},
    /** The long press turned into a drag; whatever it opened should close. */
    onLongPressCancel: () -> Unit = {},
    onDropOnQueue: (Track, Int) -> Unit = { _, _ -> },
    modifier: Modifier = Modifier,
) {
    val p = VoidTheme.palette
    val listSize by UiSettings.listSize.collectAsState()
    val gallerySize by UiSettings.gallerySize.collectAsState()
    val coverMode by UiSettings.coverMode.collectAsState()
    val accentCovers = coverMode == UiSettings.CoverMode.ACCENT
    val coversOn = coverMode != UiSettings.CoverMode.OFF
    val showArtist by UiSettings.showArtistOnGallery.collectAsState()
    val showAlbums by UiSettings.showAlbumsOnGallery.collectAsState()
    val showInfo by UiSettings.showFileInfoOnGallery.collectAsState()
    val layout by UiSettings.layout.collectAsState()

    // Insets are applied once, by the shell: doing it here as well would
    // inset the library a second time inside an already-inset column.
    // No header row of its own. Search moved to the sidebar, where the rest of
    // the library's controls already live; the view toggle and the fetch menu
    // moved to the sort bar; and the equaliser, settings and rescan buttons
    // were a second copy of three that are already in the transport bar and
    // the sidebar.
    Column(modifier.fillMaxSize()) {

        if (scanning) LinearProgressIndicator(Modifier.fillMaxWidth())

        Text(
            text = if (query.isBlank()) "$total tracks" else "${tracks.size} / $total tracks",
            style = MaterialTheme.typography.labelMedium,
            color = p.fg2,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
        )

        if (tracks.isNotEmpty()) org.voidpulse.Boot.mark("library composed")
        when {
            tracks.isEmpty() && !scanning -> EmptyState(query.isNotBlank())
            // The list view is the desktop's seven-column table, not a
            // narrower stack of cards: the columns are the reason to switch to
            // it (views.py:690).
            layout == UiSettings.Layout.LIST ->
                TrackTable(
                    tracks = tracks,
                    playingId = playingId,
                    rowHeight = listSize.dp,
                    accentCovers = accentCovers,
                    coversOn = coversOn,
                    sortKey = sortKey,
                    sortAsc = sortAsc,
                    onSort = onSort,
                    onPlay = onPlay,
                    onLongPress = onLongPress,
                    onLongPressCancel = onLongPressCancel,
                    onDropOnQueue = onDropOnQueue,
                )
            else ->
                // Painted, not composed -- see TrackGallery, and the desktop's
                // own GalleryView, which does the same thing for the same
                // reason (views.py:995).
                TrackGallery(
                    tracks = tracks,
                    playingId = playingId,
                    cardHeight = gallerySize.dp,
                    accentCovers = accentCovers,
                    coversOn = coversOn,
                    showArtist = showArtist,
                    showAlbum = showAlbums,
                    showFormat = showInfo,
                    snake = layout == UiSettings.Layout.GALLERY_SNAKE,
                    onPlay = onPlay,
                    onLongPress = onLongPress,
                    onLongPressCancel = onLongPressCancel,
                    onDropOnQueue = onDropOnQueue,
                )
        }
    }
}

@Composable
private fun EmptyState(filtered: Boolean) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                Icons.Default.MusicNote,
                contentDescription = null,
                modifier = Modifier.size(48.dp),
                tint = VoidTheme.palette.fg2,
            )
            Spacer(Modifier.height(12.dp))
            Text(
                if (filtered) "No matching tracks" else "Library is empty",
                color = VoidTheme.palette.fg2,
            )
        }
    }
}

@Composable
fun NowPlayingScreen(
    state: PlaybackUiState,
    /** Position flow, collected at the leaf so the tick recomposes only it. */
    position: kotlinx.coroutines.flow.StateFlow<Long>,
    track: Track?,
    /** What the lyrics pane is showing, so the full screen can show it too. */
    lyrics: LyricsState,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onSeek: (Long) -> Unit,
    onBlackout: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val p = VoidTheme.palette
    val coverMode by UiSettings.coverMode.collectAsState()
    val accentCovers = coverMode == UiSettings.CoverMode.ACCENT
    val coversOn = coverMode != UiSettings.CoverMode.OFF
    org.voidpulse.viz.VizOcclusion.CoversShell()

    val vizOn by DspSettings.vizEnabled.collectAsState()
    val vizStyle by DspSettings.vizStyle.collectAsState()
    val engine = rememberSpectrumEngine(enabled = vizOn && state.isPlaying)

    val hasLyrics = lyrics is LyricsState.Synced || lyrics is LyricsState.Plain

    BoxWithConstraints(modifier.fillMaxSize().background(p.bg)) {
        // The spectrum *is* the background here, at a fraction of its usual
        // strength. On the transport bar it is the subject and the controls sit
        // on it; full screen the track is the subject, so the bars run the
        // whole height behind everything and are dimmed to where they read as
        // movement rather than as something to look at.
        if (vizOn) {
            SpectrumVisualizer(
                engine = engine,
                color = org.voidpulse.viz.rememberVizBarColor()
                    .copy(alpha = BACKGROUND_VIZ_ALPHA),
                style = vizStyle,
                modifier = Modifier
                    .fillMaxSize()
                    // The style still cycles on a tap, as it did when the
                    // spectrum was its own strip -- it is just the whole
                    // backdrop that takes the tap now. The controls above are
                    // hit first, so this only fires on the empty space.
                    .clickable {
                        val all = DspSettings.VizStyle.entries
                        DspSettings.vizStyle.value =
                            all[(all.indexOf(vizStyle) + 1) % all.size]
                    },
            )
        }

        // With words on screen the artwork gives up some of its size: a cover
        // at 62% of the short side and three or four lines of lyrics do not
        // both fit on a phone, and the lyrics are the thing that changes.
        val coverSize = (minOf(maxWidth, maxHeight) * (if (hasLyrics) 0.40f else 0.62f))
            .coerceIn(150.dp, 420.dp)

        Column(
            Modifier.fillMaxSize()
                .statusBarsPadding().navigationBarsPadding().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(8.dp))
            CoverBox(track = track, size = coverSize, accentCovers = accentCovers,
                coversOn = coversOn)
            Spacer(Modifier.height(14.dp))
            Text(
                state.title.ifBlank { "—" },
                style = MaterialTheme.typography.headlineSmall,
                color = p.fg, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Text(state.artist, style = MaterialTheme.typography.bodyLarge, color = p.fg2)

            // Between the cover and the seek bar, taking whatever height is
            // left over -- which is what makes this the one part of the screen
            // that grows on a tablet instead of leaving a gap.
            NowPlayingLyrics(
                lyrics = lyrics,
                position = position,
                onSeek = onSeek,
                modifier = Modifier.weight(1f, fill = true).fillMaxWidth(),
            )

            SeekRow(position, state.durationMs, onSeek)

            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onPrevious, Modifier.size(56.dp)) {
                    Icon(Icons.Default.SkipPrevious, "Previous", tint = p.fg,
                        modifier = Modifier.size(36.dp))
                }
                Spacer(Modifier.width(12.dp))
                PlayButton(state.isPlaying, 72.dp, onPlayPause)
                Spacer(Modifier.width(12.dp))
                IconButton(onNext, Modifier.size(56.dp)) {
                    Icon(Icons.Default.SkipNext, "Next", tint = p.fg,
                        modifier = Modifier.size(36.dp))
                }
            }

            IconButton(onBlackout) {
                Icon(Icons.Default.DarkMode, "OLED blackout", tint = p.fg2)
            }
        }
    }
}

/**
 * The slider and the two clocks, in a composable of their own.
 *
 * Collecting the position where it is *used* is the whole point of passing a
 * flow down instead of a value: read in the screen's own body, as it was, the
 * quarter-second tick recomposed everything -- the artwork, the title, the
 * transport, the lyric window -- for a number two `Text`s and a slider read.
 */
@Composable
private fun SeekRow(
    position: kotlinx.coroutines.flow.StateFlow<Long>,
    durationMs: Long,
    onSeek: (Long) -> Unit,
) {
    val p = VoidTheme.palette
    var scrubbing by remember { mutableStateOf(false) }
    var scrubPos by remember { mutableFloatStateOf(0f) }
    val positionMs by position.collectAsState()
    val shown = if (scrubbing) scrubPos else positionMs.toFloat()
    VoidSlider(
        value = shown,
        onValueChange = { scrubbing = true; scrubPos = it },
        onValueChangeFinished = { scrubbing = false; onSeek(scrubPos.toLong()) },
        valueRange = 0f..(durationMs.coerceAtLeast(1)).toFloat(),
        modifier = Modifier.fillMaxWidth(),
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(fmt(shown.toLong()), style = MaterialTheme.typography.labelMedium, color = p.fg2)
        Text(fmt(durationMs), style = MaterialTheme.typography.labelMedium, color = p.fg2)
    }
}

/**
 * The words, between the artwork and the seek bar.
 *
 * Synced lyrics are shown as a window around the line being sung rather than a
 * scrolling list: this is a screen you glance at, the interesting line is
 * always in the middle, and a list that animates itself under the cover is
 * more movement than a now-playing screen wants. Tapping a line seeks to it,
 * the same gesture the docked lyrics pane offers.
 *
 * Plain lyrics have no timing to centre on, so they scroll.
 */
@Composable
private fun NowPlayingLyrics(
    lyrics: LyricsState,
    position: kotlinx.coroutines.flow.StateFlow<Long>,
    onSeek: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = VoidTheme.palette
    when (lyrics) {
        is LyricsState.Synced -> {
            val positionMs by position.collectAsState()
            val active = remember(lyrics.lines, positionMs) {
                org.voidpulse.lyrics.Lrc.activeIndex(lyrics.lines, positionMs.toInt())
            }
            Column(
                modifier.padding(vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                for (offset in -LYRIC_WINDOW..LYRIC_WINDOW) {
                    val i = active + offset
                    val line = lyrics.lines.getOrNull(i)
                    val isActive = offset == 0 && line != null
                    Text(
                        line?.text?.ifBlank { "·" }.orEmpty(),
                        Modifier
                            .fillMaxWidth()
                            .let { m ->
                                if (line == null) m
                                else m.clickable { onSeek(line.timeMs.toLong()) }
                            }
                            .padding(vertical = 4.dp),
                        color = if (isActive) p.accent
                        // Further from the line being sung is further from
                        // full strength, so the eye lands on the middle one
                        // without having to look for it.
                        else p.fg2.copy(alpha = 0.62f - 0.14f * kotlin.math.abs(offset)),
                        fontSize = if (isActive) 19.sp else 14.sp,
                        fontWeight = if (isActive) FontWeight.Bold else FontWeight.Normal,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    )
                }
            }
        }
        is LyricsState.Plain -> {
            Box(modifier.padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
                Text(
                    lyrics.text,
                    Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    color = p.fg2,
                    fontSize = 14.sp,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
            }
        }
        // Nothing to say: the space goes back to the cover and the controls
        // rather than sitting empty.
        else -> Spacer(modifier)
    }
}

/** Lines shown either side of the one being sung. */
private const val LYRIC_WINDOW = 2

/**
 * How strong the full-screen backdrop's spectrum is.
 *
 * Low enough that a title reads over it without a scrim, high enough that the
 * movement is unmistakable -- it is the same bars the transport draws at full
 * strength, doing a different job.
 */
private const val BACKGROUND_VIZ_ALPHA = 0.22f

internal fun fmt(ms: Long): String {
    val t = (ms / 1000).coerceAtLeast(0)
    val h = t / 3600; val m = (t % 3600) / 60; val s = t % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}
