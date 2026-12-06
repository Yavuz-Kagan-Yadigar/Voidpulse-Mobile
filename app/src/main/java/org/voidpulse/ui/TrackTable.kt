package org.voidpulse.ui

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.voidpulse.library.AudioProps
import org.voidpulse.library.AudioPropsCache
import org.voidpulse.library.CoverLoader
import org.voidpulse.library.Track
import org.voidpulse.library.rememberAudioPropsCache
import org.voidpulse.ui.theme.LocalVoidRadiusPercent
import org.voidpulse.ui.theme.VoidPalette
import org.voidpulse.ui.theme.VoidTheme

/**
 * The desktop's list view: a real table, and drawn the way the desktop draws
 * it.
 *
 * `TrackTable` (views.py:690) has seven columns -- Length, Title, Artist,
 * Album, Sample Rate, Bit Depth, Type -- with a header that sorts on click and
 * the cover drawn inside the Title cell.
 *
 * **The rows are painted, not composed, and the scroll is virtual.** This is
 * the same conclusion `GalleryView` reached on the desktop: *"all cards drawn
 * in a single paintEvent. Virtual scroll -- only computes geometry, never
 * creates per-card widgets"* (views.py:995). A `LazyColumn` here meant a
 * composable per row, and with the display density this tablet is set to,
 * forty-three rows are on screen at once; composing that many per frame during
 * a fling cost ~35 ms a frame against the 8 ms the system Settings app manages
 * on the same device. The profile was flat -- no hotspot, just thousands of
 * modifier-node constructions and measure passes -- which is what "too many
 * nodes" looks like.
 *
 * So the whole list is one `Canvas`. Scrolling moves a float that only the draw
 * reads, so a drag recomposes and re-measures nothing at all.
 */
/** Below this the columns stop shrinking and the table scrolls sideways. */
private val MIN_TABLE_WIDTH = 720.dp

/**
 * Rows whose fitted strings are kept.
 *
 * Enough for several screens either side of where the list is, so a scroll
 * back and forth costs no re-measuring, and small enough that the memory is a
 * constant rather than a function of the library's size.
 */
private const val TEXT_CACHE_ROWS = 400

private enum class Column(val label: String, val sort: SortKey) {
    LENGTH("Length", SortKey.LENGTH),
    TITLE("Title", SortKey.TITLE),
    ARTIST("Artist", SortKey.ARTIST),
    ALBUM("Album", SortKey.ALBUM),
    SAMPLE_RATE("Sample Rate", SortKey.SAMPLE_RATE),
    BIT_DEPTH("Bit Depth", SortKey.BIT_DEPTH),
    TYPE("Type", SortKey.TYPE),
}

@Composable
fun TrackTable(
    tracks: List<Track>,
    playingId: Long,
    rowHeight: Dp,
    accentCovers: Boolean,
    coversOn: Boolean,
    sortKey: SortKey,
    sortAsc: Boolean,
    onSort: (SortKey) -> Unit,
    onPlay: (Track) -> Unit,
    onLongPress: (Track) -> Unit,
    /** Called when a long press turns into a drag, so the menu can back out. */
    onLongPressCancel: () -> Unit,
    onDropOnQueue: (Track, Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = VoidTheme.palette
    val propsCache = rememberAudioPropsCache()
    val hScroll = rememberScrollState()
    val density = LocalDensity.current
    val radiusPct = LocalVoidRadiusPercent.current

    // The row is sized in dp but its text follows the system font scale, so the
    // height has to follow it too or the lines draw outside the row.
    // Column widths are the user's: the header's dividers drag them, as the
    // desktop's do (views.py:693).
    val ratios by UiSettings.columnRatios.collectAsState()
    val fontScale = density.fontScale.coerceIn(1f, 1.6f)
    val rowPx = with(density) { (rowHeight * fontScale).toPx() }
    // See TrackGallery: the rows are painted, so sp has to be converted by
    // hand or the cell text is sized in raw device pixels.
    val sp = with(density) { 1.sp.toPx() }
    val paints = remember(p, rowPx, sp) { RowPaints(p, rowPx, sp) }
    val accentArgb = if (accentCovers) p.accent.toArgb() else null

    BoxWithConstraints(modifier.fillMaxSize()) {
        val tableWidth = maxOf(maxWidth, MIN_TABLE_WIDTH)
        // A FloatArray, not a List<Float>: the seven cell widths are read once
        // per column per row per frame, and through a boxed list that is an
        // unbox on every one of them -- forty-odd rows on screen at this
        // display density, sixty times a second.
        val widths = remember(tableWidth, density, ratios) {
            with(density) { FloatArray(ratios.size) { (tableWidth * ratios[it]).toPx() } }
        }
        val widthsDp = remember(tableWidth, ratios) { ratios.map { tableWidth * it } }
        val fits = tableWidth <= maxWidth

        Row(
            if (fits) Modifier.fillMaxSize()
            else Modifier.fillMaxSize().horizontalScroll(hScroll)
        ) {
            Column(Modifier.width(tableWidth)) {
                Header(widthsDp, tableWidth, sortKey, sortAsc, onSort)
                HorizontalDivider(color = p.border)
                TrackCanvas(
                    tracks = tracks,
                    playingId = playingId,
                    rowPx = rowPx,
                    widths = widths,
                    radiusPct = radiusPct,
                    coversOn = coversOn,
                    accentArgb = accentArgb,
                    palette = p,
                    paints = paints,
                    propsCache = propsCache,
                    onPlay = onPlay,
                    onLongPress = onLongPress,
                    onLongPressCancel = onLongPressCancel,
                    onDropOnQueue = onDropOnQueue,
                )
            }
        }
    }
}

/**
 * The list itself: one canvas, a float for the scroll position, and geometry.
 */
@Composable
private fun TrackCanvas(
    tracks: List<Track>,
    playingId: Long,
    rowPx: Float,
    widths: FloatArray,
    radiusPct: Int,
    coversOn: Boolean,
    accentArgb: Int?,
    palette: VoidPalette,
    paints: RowPaints,
    propsCache: AudioPropsCache,
    onPlay: (Track) -> Unit,
    onLongPress: (Track) -> Unit,
    onLongPressCancel: () -> Unit,
    onDropOnQueue: (Track, Int) -> Unit,
) {
    // Read only inside the draw and the gesture handlers, so moving it neither
    // recomposes nor re-measures anything.
    var offset by remember { mutableFloatStateOf(0f) }
    var viewport by remember { mutableFloatStateOf(0f) }
    val total = tracks.size * rowPx

    // Back to the top when the *contents* change -- a search, a playlist, a
    // finished scan -- and not merely when the list object does.
    //
    // It used to key on `tracks` itself, which is a fresh instance on every
    // re-sort. Sorting by sample rate or bit depth re-sorts each time a batch
    // of those reads lands (MainViewModel.propsTick), so on a large library
    // the list was thrown back to row one every quarter of a second for as
    // long as the read-ahead ran, and there was no way to scroll through it.
    // A re-order is not a new list to the person looking at it, so the offset
    // is kept and merely clamped.
    LaunchedEffect(tracks.size) { offset = 0f }
    LaunchedEffect(tracks, rowPx) {
        val max = (tracks.size * rowPx - viewport).coerceAtLeast(0f)
        if (offset > max) offset = max
    }

    val scrollState = rememberScrollableState { delta ->
        val max = (total - viewport).coerceAtLeast(0f)
        val next = (offset - delta).coerceIn(0f, max)
        val consumed = offset - next
        offset = next
        consumed
    }

    /** Track under a tap, or null past the end of the list. */
    fun trackAt(y: Float): Track? {
        val index = ((offset + y) / rowPx).toInt()
        return tracks.getOrNull(index)
    }

    // Elision measures text, so the strings are built once per visible row and
    // kept until the row scrolls away; a cache keyed by track survives the
    // scroll back and forth.
    // Bounded: this used to be a plain HashMap, so scrolling a ten-thousand
    // track library once left ten thousand seven-string records in memory for
    // the life of the screen. A few hundred covers every direction a finger
    // can fling from where it is.
    val textCache = remember(tracks, widths, paints, coversOn) {
        android.util.LruCache<Long, RowText>(TEXT_CACHE_ROWS)
    }

    // Long press opens the context menu; long press plus movement drags the
    // track to the queue, as it does on the desktop.
    val dragSource = rememberLibraryDragSource(
        // The row height as well as the list: `trackAt` divides by it, and a
        // stale one picks the wrong row (see TrackGallery).
        key = tracks to rowPx,
        trackAt = { pos -> trackAt(pos.y) },
        onLongPress = onLongPress,
        onLongPressCancel = onLongPressCancel,
        onDropOnQueue = onDropOnQueue,
    )

    Canvas(
        Modifier
            .fillMaxSize()
            // No background fill: the shell already paints the window in this
            // colour, and a second full-screen fill under a list that covers it
            // anyway is a whole layer of overdraw on a tile-based GPU.
            .scrollable(scrollState, Orientation.Vertical)
            .clipToBounds()
            .pointerInput(tracks, rowPx) {
                // Double tap, as on the desktop (views.py's itemDoubleClicked):
                // a single tap on a list you are scrolling is too easy to fire
                // by accident, and starting a track is not an undoable thing.
                detectTapGestures(onDoubleTap = { pos -> trackAt(pos.y)?.let(onPlay) })
            }
            .then(dragSource)
    ) {
        viewport = size.height
        // Reading these ties the draw to a cover or a sample rate arriving --
        // one write per loaded item rather than any per-frame state at all.
        @Suppress("UNUSED_EXPRESSION") CoverLoader.version.intValue
        @Suppress("UNUSED_EXPRESSION") propsCache.version.intValue

        val first = (offset / rowPx).toInt().coerceAtLeast(0)
        val last = ((offset + size.height) / rowPx).toInt().coerceAtMost(tracks.lastIndex)
        if (first > last) return@Canvas

        val pad = rowPx * 0.14f
        val coverSide = if (coversOn) rowPx - pad * 2 else 0f
        // Once per frame rather than once per row: the seven columns add up to
        // the same table width for every row on screen.
        var rowWidth = 0f
        for (w in widths) rowWidth += w

        drawIntoCanvas { canvas ->
            val c = canvas.nativeCanvas
            for (i in first..last) {
                val t = tracks[i]
                val top = i * rowPx - offset
                val playing = t.id == playingId
                val main = if (playing) paints.accent else paints.primaryBold
                val sub = if (playing) paints.accentSub else paints.secondary

                val props = propsCache.peek(t.id)
                if (props == null) propsCache.request(t)
                var text = textCache.get(t.id)
                // Built on the first draw, and once more if the sample rate
                // arrived after that -- the flag is the cheapest way to notice.
                if (text == null || (props != null && !text.hasProps)) {
                    text = buildRowText(
                        t, props ?: AudioProps.Unknown, widths, pad, coverSide, main, sub,
                    )
                    textCache.put(t.id, text)
                }

                val cover =
                    if (!coversOn) null
                    else CoverLoader.peek(t, accentArgb).also {
                        if (it == null && !CoverLoader.isCached(t, accentArgb)) {
                            CoverLoader.requestAsync(t, accentArgb)
                        }
                    }

                drawRow(
                    c, text, cover, top, rowPx, widths, rowWidth, pad, coverSide,
                    radiusPct, playing, coversOn, palette, paints, main, sub,
                )
            }
        }
    }
}

@Composable
private fun Header(
    widths: List<Dp>,
    tableWidth: Dp,
    sortKey: SortKey,
    sortAsc: Boolean,
    onSort: (SortKey) -> Unit,
) {
    val p = VoidTheme.palette
    Row(
        Modifier.fillMaxWidth().background(p.bg2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column.entries.forEachIndexed { i, col ->
            val active = col.sort == sortKey
            Text(
                // The arrow marks the column the order actually comes from;
                // one on every header would claim they all have a direction.
                if (active) col.label + if (sortAsc) " ▲" else " ▼" else col.label,
                modifier = Modifier
                    .width(widths[i])
                    .clickable { onSort(col.sort) }
                    .padding(horizontal = 6.dp, vertical = 6.dp),
                color = if (active) p.accent else p.fg2,
                fontSize = 13.sp,
                fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (i < Column.entries.lastIndex) {
                ColumnDivider(index = i, tableWidth = tableWidth)
            }
        }
    }
}

/**
 * A draggable seam between two header cells.
 *
 * Non-cascading, like Qt's: a drag moves width between this column and the one
 * to its right and leaves the rest alone (views.py:730 sets
 * `setCascadingSectionResizes(False)` for the same reason).
 */
@Composable
private fun ColumnDivider(index: Int, tableWidth: Dp) {
    val p = VoidTheme.palette
    var dragging by remember { mutableStateOf(false) }
    val minRatio = 0.03f

    Box(
        Modifier
            .width(12.dp)
            .height(26.dp)
            .pointerInput(index, tableWidth) {
                detectDragGestures(
                    onDragStart = { dragging = true },
                    onDragEnd = { dragging = false },
                    onDragCancel = { dragging = false },
                ) { change, drag ->
                    change.consume()
                    val delta = (drag.x / tableWidth.toPx())
                    val current = UiSettings.columnRatios.value
                    val left = current[index] + delta
                    val right = current[index + 1] - delta
                    if (left >= minRatio && right >= minRatio) {
                        UiSettings.columnRatios.value = current.toMutableList().also {
                            it[index] = left
                            it[index + 1] = right
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .width(if (dragging) 2.dp else 1.dp)
                .height(16.dp)
                .background(if (dragging) p.accent else p.border)
        )
    }
}

/**
 * Cached text paints. Sizes come from the row height so the table stays
 * proportional at any list-size setting, which is how the desktop derives its
 * cell fonts too.
 */
private class RowPaints(palette: VoidPalette, rowPx: Float, sp: Float) {
    // Proportional to the row, bounded in sp. The bounds used to be device
    // pixels: on a 2.0-density screen the 26 px ceiling was a 13 sp ceiling,
    // and it was the binding constraint at every row height the slider offers.
    private val size = (rowPx * 0.34f).coerceIn(13f * sp, 20f * sp)

    val primaryBold = paint(palette.fg.toArgb(), size, bold = true)
    val secondary = paint(palette.fg2.toArgb(), size * 0.95f, bold = false)
    val accent = paint(palette.accent.toArgb(), size, bold = true)
    val accentSub = paint(palette.accent.toArgb(), size * 0.95f, bold = true)

    /** Cover placeholder, for tracks with no artwork. */
    val placeholder = Paint().apply {
        isAntiAlias = true
        color = palette.bg3.toArgb()
    }
    val placeholderGlyph = paint(palette.fg2.toArgb(), size * 1.1f, bold = false)
    val divider = Paint().apply { color = palette.border.copy(alpha = 0.35f).toArgb() }
    val selection = Paint().apply { color = palette.sel.toArgb() }

    /** Reused for the rounded cover clip; see the gallery's note. */
    val clip = android.graphics.Path()

    /**
     * Destination rectangle for the cover blit.
     *
     * Reused for the same reason [clip] is: forty-odd rows are on screen at
     * this display density, so a fresh one per row was a couple of thousand
     * throwaway objects a second through a fling -- allocated on the thread
     * that has 16 ms to finish the frame.
     */
    val coverRect = android.graphics.RectF()

    private fun paint(argb: Int, px: Float, bold: Boolean) = Paint().apply {
        isAntiAlias = true
        color = argb
        textSize = px
        typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }
}

/**
 * The strings a row draws, already fitted to their columns.
 *
 * Elision calls `Paint.measureText`, which shapes the whole string; doing that
 * for seven cells on every frame is the single most expensive thing a scroll
 * could do, so it happens once per row and is kept.
 */
private class RowText(
    val duration: String,
    val title: String,
    val artist: String,
    val album: String,
    val sampleRate: String,
    val bitDepth: String,
    val type: String,
    /** False while the sample rate and bit depth are still unread. */
    val hasProps: Boolean,
)

private fun buildRowText(
    t: Track,
    props: AudioProps,
    widths: FloatArray,
    pad: Float,
    coverSide: Float,
    main: Paint,
    sub: Paint,
): RowText {
    val titleIndent = if (coverSide > 0f) coverSide + pad * 2 else pad
    return RowText(
        duration = elide(t.durationString(), main, widths[0] - pad * 2),
        title = elide(t.title, main, widths[1] - titleIndent - pad),
        artist = elide(t.artist, sub, widths[2] - pad * 2),
        album = elide(t.album, sub, widths[3] - pad * 2),
        sampleRate = elide(props.sampleRateString(), sub, widths[4] - pad * 2),
        bitDepth = elide(props.bitDepthString(), sub, widths[5] - pad * 2),
        type = elide(t.fileType, sub, widths[6] - pad * 2),
        hasProps = props.sampleRate > 0,
    )
}

/** Fit [text] to [maxWidth], adding an ellipsis when it does not. */
private fun elide(text: String, paint: Paint, maxWidth: Float): String {
    if (text.isEmpty() || maxWidth <= 0f) return ""
    if (paint.measureText(text) <= maxWidth) return text
    val fits = paint.breakText(text, true, maxWidth - paint.measureText("…"), null)
    return text.substring(0, fits.coerceAtLeast(0)) + "…"
}

private fun drawRow(
    c: android.graphics.Canvas,
    text: RowText,
    cover: ImageBitmap?,
    top: Float,
    rowPx: Float,
    widths: FloatArray,
    /** The columns' total, hoisted out of the per-row loop by the caller. */
    rowWidth: Float,
    pad: Float,
    coverSide: Float,
    radiusPct: Int,
    isPlaying: Boolean,
    coversOn: Boolean,
    palette: VoidPalette,
    paints: RowPaints,
    main: Paint,
    sub: Paint,
) {
    // The playing row goes accent and bold across every column, as
    // set_playing_row() does (views.py:970).
    if (isPlaying) c.drawRect(0f, top, rowWidth, top + rowPx, paints.selection)

    val baseline = top + rowPx / 2f - (main.descent() + main.ascent()) / 2f
    val baseSub = top + rowPx / 2f - (sub.descent() + sub.ascent()) / 2f
    var x = 0f

    fun cell(s: String, w: Float, paint: Paint, y: Float) {
        if (s.isNotEmpty()) c.drawText(s, x + pad, y, paint)
        x += w
    }

    cell(text.duration, widths[0], main, baseline)

    // Title cell carries the cover, the way the desktop's delegate draws it.
    val titleStart = x
    var textX = titleStart + pad
    if (coversOn) {
        val left = titleStart + pad
        val cTop = top + pad
        val r = coverSide / 2f * radiusPct / 100f
        if (cover != null) {
            c.save()
            paints.clip.reset()
            paints.clip.addRoundRect(
                left, cTop, left + coverSide, cTop + coverSide, r, r,
                android.graphics.Path.Direction.CW,
            )
            c.clipPath(paints.clip)
            paints.coverRect.set(left, cTop, left + coverSide, cTop + coverSide)
            c.drawBitmap(cover.asAndroidBitmap(), null, paints.coverRect, null)
            c.restore()
        } else {
            c.drawRoundRect(
                left, cTop, left + coverSide, cTop + coverSide, r, r, paints.placeholder,
            )
            val glyph = "♪"
            val gw = paints.placeholderGlyph.measureText(glyph)
            c.drawText(
                glyph,
                left + (coverSide - gw) / 2f,
                cTop + coverSide / 2f -
                    (paints.placeholderGlyph.descent() + paints.placeholderGlyph.ascent()) / 2f,
                paints.placeholderGlyph,
            )
        }
        textX = left + coverSide + pad
    }
    if (text.title.isNotEmpty()) c.drawText(text.title, textX, baseline, main)
    x = titleStart + widths[1]

    cell(text.artist, widths[2], sub, baseSub)
    cell(text.album, widths[3], sub, baseSub)
    cell(text.sampleRate, widths[4], sub, baseSub)
    cell(text.bitDepth, widths[5], sub, baseSub)
    cell(text.type, widths[6], sub, baseSub)

    c.drawLine(0f, top + rowPx - 1f, rowWidth, top + rowPx - 1f, paints.divider)
}
