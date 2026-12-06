package org.voidpulse.ui

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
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
 * The gallery, drawn the way the desktop draws it.
 *
 * `GalleryView`'s own docstring is the specification: *"High-performance
 * gallery: all cards drawn in a single paintEvent. Virtual scroll -- only
 * computes geometry, never creates per-card widgets"* (views.py:995). The
 * first port used a `LazyVerticalGrid` of composables and measured 36 ms a
 * frame while flinging on a tablet where the system Settings app manages 8 ms;
 * the profile had no hotspot, just tens of thousands of modifier nodes being
 * built, measured and placed. Painting the cards removes all of it.
 *
 * Layout is `_recompute_layout` (views.py:1191) line for line: the size slider
 * sets the card height, a 2:1 nominal width decides the column count, then the
 * cards stretch to fill the row exactly.
 */
private const val CARD_H_MIN = 80f
private const val CARD_H_MAX = 220f
private const val GAP = 8f
private const val MARGIN = 12f

/** Cards whose fitted strings are kept; see TrackTable's TEXT_CACHE_ROWS. */
private const val CARD_TEXT_CACHE = 300

@Composable
fun TrackGallery(
    tracks: List<Track>,
    playingId: Long,
    cardHeight: Dp,
    accentCovers: Boolean,
    coversOn: Boolean,
    showArtist: Boolean,
    showAlbum: Boolean,
    showFormat: Boolean,
    /**
     * Boustrophedon ordering: odd rows run right-to-left, so the eye carries on
     * from where the previous row ended. The desktop's `gallery_s` mode
     * (`_visual_col`, views.py:1227).
     */
    snake: Boolean,
    onPlay: (Track) -> Unit,
    onLongPress: (Track) -> Unit,
    /** Called when a long press turns into a drag, so the menu can back out. */
    onLongPressCancel: () -> Unit,
    onDropOnQueue: (Track, Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = VoidTheme.palette
    val density = LocalDensity.current
    val radiusPct = LocalVoidRadiusPercent.current
    val propsCache = rememberAudioPropsCache()
    val accentArgb = if (accentCovers) palette.accent.toArgb() else null

    val scale = density.density
    // One scaled pixel, which is the density *and* the user's font-size
    // setting. The card text is painted onto a canvas rather than composed, so
    // nothing converts sp for it -- the sizes below were raw device pixels,
    // which is why the gallery's type stayed the same physical size as the
    // screen got denser and ignored the accessibility font scale outright. On
    // this tablet's 2.0 density a 16 px title was an 8 sp title.
    val sp = with(density) { 1.sp.toPx() }
    val cardHDesired = with(density) { cardHeight.toPx() }
        .coerceIn(CARD_H_MIN * scale, CARD_H_MAX * scale)
    val gap = GAP * scale
    val margin = MARGIN * scale

    var offset by remember { mutableFloatStateOf(0f) }
    var viewport by remember { mutableFloatStateOf(0f) }
    var geometry by remember { mutableStateOfGeometry() }

    // Back to the top when the contents change, not when the list object does
    // -- a re-sort produces a new instance and is not a new page to the person
    // looking at it. See TrackTable for the sort that made this visible.
    LaunchedEffect(tracks.size) { offset = 0f }
    LaunchedEffect(tracks, geometry) {
        val max = (geometry.totalHeight - viewport).coerceAtLeast(0f)
        if (offset > max) offset = max
    }

    val scrollState = rememberScrollableState { delta ->
        val max = (geometry.totalHeight - viewport).coerceAtLeast(0f)
        val next = (offset - delta).coerceIn(0f, max)
        val consumed = offset - next
        offset = next
        consumed
    }

    fun trackAt(x: Float, y: Float): Track? {
        val g = geometry
        if (g.columns == 0) return null
        val row = ((offset + y - margin) / (g.cardHeight + gap)).toInt()
        val visualCol = ((x - margin) / (g.cardWidth + gap)).toInt()
        if (row < 0 || visualCol < 0 || visualCol >= g.columns) return null
        val col =
            if (snake && row % 2 == 1) g.columns - 1 - visualCol else visualCol
        return tracks.getOrNull(row * g.columns + col)
    }

    val paints = remember(palette, geometry.cardHeight, sp) {
        CardPaints(palette, geometry.cardHeight.coerceAtLeast(1f), sp)
    }
    // Bounded, like the table's: an unbounded map keeps a record per card the
    // user has ever scrolled past, which on a large library is the whole
    // library. See TrackTable.TEXT_CACHE_ROWS.
    //
    // `coversOn` is a key because it decides where the text starts: with the
    // cover on, every string is elided to the space beside it. Left out, the
    // cache handed back strings fitted to the full card width the moment the
    // cover was switched on, and they ran over the artwork and off the card.
    // `sp` is the same kind of key -- the font size is part of what the strings
    // were fitted to, and a font-scale change rebuilds the paints but would
    // not otherwise rebuild what was elided with them.
    val textCache = remember(tracks, geometry, coversOn, sp, showArtist, showAlbum, showFormat) {
        android.util.LruCache<Long, CardText>(CARD_TEXT_CACHE)
    }

    // Long press opens the context menu; long press plus movement drags the
    // card to the queue, as it does on the desktop.
    val dragSource = rememberLibraryDragSource(
        // Everything `trackAt` reads, not just the geometry. A pointerInput
        // block is only rebuilt when its key changes, so with the geometry
        // alone a re-sort -- or any change that leaves the cards the same size
        // -- left the gesture holding the list it was built with: the picture
        // was right and the long press opened the track that used to be there.
        key = Triple(tracks, geometry, snake),
        trackAt = { pos -> trackAt(pos.x, pos.y) },
        onLongPress = onLongPress,
        onLongPressCancel = onLongPressCancel,
        onDropOnQueue = onDropOnQueue,
    )

    Canvas(
        modifier
            .fillMaxSize()
            // Compose does not clip a draw to its own bounds. The cards are
            // painted at scroll offsets, so the row scrolling out of the top
            // was drawn straight over the sort bar above it.
            .clipToBounds()
            // See TrackTable: the shell already painted this colour.
            .scrollable(scrollState, Orientation.Vertical)
            .pointerInput(tracks, geometry, snake) {
                // Double tap, as on the desktop (views.py's itemDoubleClicked):
                // a single tap on a grid you are scrolling is too easy to fire
                // by accident, and starting a track is not an undoable thing.
                detectTapGestures(onDoubleTap = { pos -> trackAt(pos.x, pos.y)?.let(onPlay) })
            }
            .then(dragSource)
    ) {
        viewport = size.height
        @Suppress("UNUSED_EXPRESSION") CoverLoader.version.intValue
        @Suppress("UNUSED_EXPRESSION") propsCache.version.intValue

        val g = layoutFor(size.width, cardHDesired, gap, margin, scale, tracks.size)
        if (g != geometry) geometry = g
        if (g.columns == 0 || tracks.isEmpty()) return@Canvas

        val stride = g.cardHeight + gap
        val firstRow = (((offset - margin) / stride).toInt()).coerceAtLeast(0)
        val lastRow = (((offset + size.height - margin) / stride).toInt())
            .coerceAtMost((tracks.size - 1) / g.columns)

        val coverPad = 4f * scale
        val coverSize = (g.cardHeight - coverPad * 2 - 4f * scale).coerceAtLeast(8f * scale)

        drawIntoCanvas { canvas ->
            val c = canvas.nativeCanvas
            org.voidpulse.Boot.mark("gallery painted")
            for (row in firstRow..lastRow) {
                for (col in 0 until g.columns) {
                    val index = row * g.columns + col
                    if (index >= tracks.size) break
                    val t = tracks[index]
                    val visualCol =
                        if (snake && row % 2 == 1) g.columns - 1 - col else col
                    val x = margin + visualCol * (g.cardWidth + gap)
                    val y = margin + row * stride - offset
                    val playing = t.id == playingId

                    val props = propsCache.peek(t.id)
                    if (props == null && showFormat) propsCache.request(t)
                    val cached = textCache.get(t.id)
                    val text =
                        if (cached != null && (cached.hasProps || props == null)) cached
                        else buildCardText(
                            t, props ?: AudioProps.Unknown, g, coverSize, coverPad, scale,
                            paints, coversOn, showArtist, showAlbum, showFormat,
                        ).also { textCache.put(t.id, it) }

                    val cover =
                        if (!coversOn) null
                        else CoverLoader.peek(t, accentArgb).also {
                            if (it == null && !CoverLoader.isCached(t, accentArgb)) {
                                CoverLoader.requestAsync(t, accentArgb)
                            }
                        }

                    drawCard(
                        c, t, text, cover, x, y, g, coverSize, coverPad, scale,
                        radiusPct, playing, coversOn, paints,
                    )
                }
            }
        }
    }
}

/** Column count and card size, from `_recompute_layout` (views.py:1191). */
private data class GalleryGeometry(
    val columns: Int,
    val cardWidth: Float,
    val cardHeight: Float,
    val totalHeight: Float,
)

private fun mutableStateOfGeometry() =
    androidx.compose.runtime.mutableStateOf(GalleryGeometry(0, 0f, 0f, 0f))

private fun layoutFor(
    width: Float,
    cardHDesired: Float,
    gap: Float,
    margin: Float,
    scale: Float,
    count: Int,
): GalleryGeometry {
    val avail = width - margin * 2
    if (avail <= 0f) return GalleryGeometry(0, 0f, 0f, 0f)
    // The slider sets the height; a 2:1 nominal width decides the column count,
    // then cards stretch to fill the row exactly.
    val nominalW = cardHDesired * 2
    val columns = ((avail + gap) / (nominalW + gap)).toInt().coerceAtLeast(1)
    val cardW = ((avail - gap * (columns - 1)) / columns)
        .coerceAtLeast(CARD_H_MIN * 2 * scale)
    val cardH = minOf(cardHDesired, maxOf(CARD_H_MIN * scale, cardW / 2f))
    val rows = ((count + columns - 1) / columns).coerceAtLeast(1)
    val total = margin * 2 + rows * cardH + maxOf(0, rows - 1) * gap
    return GalleryGeometry(columns, cardW, cardH, total)
}

/**
 * @param sp one scaled pixel: the sizes are declared in sp and converted here,
 *   so the card text follows the display density and the system font scale the
 *   way every composed label in the app already does.
 */
private class CardPaints(palette: VoidPalette, cardH: Float, sp: Float) {
    // Still proportional to the card -- a taller card gets bigger type, which
    // is what the size slider is for -- but the bounds are sp now, and set
    // where a track title is comfortable to read at arm's length rather than
    // where it merely fits.
    val titleSize = (cardH / 7f).coerceIn(15f * sp, 22f * sp)
    val artistSize = (cardH / 9f).coerceIn(12f * sp, 17f * sp)
    val infoSize = (cardH / 11f).coerceIn(10f * sp, 14f * sp)

    val title = paint(palette.fg.toArgb(), titleSize, bold = true)
    val titlePlaying = paint(palette.accent.toArgb(), titleSize, bold = true)
    val sub = paint(palette.fg2.toArgb(), artistSize, bold = false)
    val subPlaying = paint(palette.accent.toArgb(), artistSize, bold = false)
    val info = paint(palette.fg2.toArgb(), infoSize, bold = false)
    val infoPlaying = paint(palette.accent.toArgb(), infoSize, bold = false)

    val cardFill = Paint().apply { isAntiAlias = true; color = palette.bg2.toArgb() }
    val cardFillPlaying = Paint().apply { isAntiAlias = true; color = palette.sel.toArgb() }
    val border = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.STROKE
        color = palette.border.toArgb()
    }
    val borderPlaying = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.STROKE
        color = palette.accent.toArgb()
    }
    val coverPlaceholder = Paint().apply { isAntiAlias = true; color = palette.bg3.toArgb() }
    val coverGlyph = paint(palette.fg2.toArgb(), titleSize * 1.4f, bold = false)

    /**
     * One reusable path for the rounded cover clip.
     *
     * `reset` + `addRoundRect` per card costs nothing; allocating a Path per
     * card per frame is the kind of garbage that shows up as a GC pause mid
     * fling.
     */
    val clip = android.graphics.Path()

    /** And one reusable destination rect for the blit, for the same reason. */
    val coverRect = android.graphics.RectF()

    private fun paint(argb: Int, px: Float, bold: Boolean) = Paint().apply {
        isAntiAlias = true
        color = argb
        textSize = px
        typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }
}

private class CardText(
    val title: String,
    val artist: String,
    val album: String,
    val info: String,
    val hasProps: Boolean,
)

private fun buildCardText(
    t: Track,
    props: AudioProps,
    g: GalleryGeometry,
    coverSize: Float,
    coverPad: Float,
    scale: Float,
    paints: CardPaints,
    coversOn: Boolean,
    showArtist: Boolean,
    showAlbum: Boolean,
    showFormat: Boolean,
): CardText {
    val textX = if (coversOn) coverPad + 2f * scale + coverSize + 8f * scale else 10f * scale
    val w = (g.cardWidth - textX - 8f * scale).coerceAtLeast(10f)
    val parts = buildList {
        if (t.fileType.isNotBlank()) add(t.fileType.uppercase())
        if (props.sampleRate > 0) add("%.1fkHz".format(props.sampleRate / 1000f))
        if (props.bitDepth > 0) add("${props.bitDepth}bit")
    }
    return CardText(
        title = elideText(t.title, paints.title, w),
        artist = if (showArtist) elideText(t.artist, paints.sub, w) else "",
        album = if (showAlbum && g.cardHeight >= 72f * scale) {
            elideText(t.album, paints.sub, w)
        } else "",
        info = if (showFormat && g.cardHeight >= 60f * scale) parts.joinToString("  ") else "",
        hasProps = props.sampleRate > 0,
    )
}

private fun elideText(text: String, paint: Paint, maxWidth: Float): String {
    if (text.isEmpty() || maxWidth <= 0f) return ""
    if (paint.measureText(text) <= maxWidth) return text
    val fits = paint.breakText(text, true, maxWidth - paint.measureText("…"), null)
    return text.substring(0, fits.coerceAtLeast(0)) + "…"
}

private fun drawCard(
    c: android.graphics.Canvas,
    track: Track,
    text: CardText,
    cover: androidx.compose.ui.graphics.ImageBitmap?,
    x: Float,
    y: Float,
    g: GalleryGeometry,
    coverSize: Float,
    coverPad: Float,
    scale: Float,
    radiusPct: Int,
    playing: Boolean,
    coversOn: Boolean,
    paints: CardPaints,
) {
    val h = g.cardHeight
    val w = g.cardWidth
    // Both radii scale with the element, so 100% reaches a true pill.
    val cardR = h / 2f * radiusPct / 100f
    val coverR = coverSize / 2f * radiusPct / 100f

    c.drawRoundRect(
        x, y, x + w, y + h, cardR, cardR,
        if (playing) paints.cardFillPlaying else paints.cardFill,
    )

    var textX = x + 10f * scale
    if (coversOn) {
        val cx = x + coverPad + 2f * scale
        val cy = y + (h - coverSize) / 2f
        if (cover != null) {
            c.save()
            paints.clip.reset()
            paints.clip.addRoundRect(
                cx, cy, cx + coverSize, cy + coverSize, coverR, coverR,
                android.graphics.Path.Direction.CW,
            )
            c.clipPath(paints.clip)
            paints.coverRect.set(cx, cy, cx + coverSize, cy + coverSize)
            c.drawBitmap(cover.asAndroidBitmap(), null, paints.coverRect, null)
            c.restore()
        } else {
            c.drawRoundRect(
                cx, cy, cx + coverSize, cy + coverSize, coverR, coverR, paints.coverPlaceholder,
            )
            val glyph = "♪"
            val gw = paints.coverGlyph.measureText(glyph)
            c.drawText(
                glyph, cx + (coverSize - gw) / 2f,
                cy + coverSize / 2f -
                    (paints.coverGlyph.descent() + paints.coverGlyph.ascent()) / 2f,
                paints.coverGlyph,
            )
        }
        textX = cx + coverSize + 8f * scale
    }

    // Border last, over the cover: the artwork sits close enough to the rounded
    // edge to paint over the outline.
    val strokePaint = if (playing) paints.borderPlaying else paints.border
    strokePaint.strokeWidth = if (playing) 1.5f * scale else 1f * scale
    c.drawRoundRect(x, y, x + w, y + h, cardR, cardR, strokePaint)

    val titlePaint = if (playing) paints.titlePlaying else paints.title
    // The playing card fills with SEL, which sits close enough to FG2 in some
    // palettes that the sub-lines vanish, so they follow the title's colour.
    val subPaint = if (playing) paints.subPlaying else paints.sub
    val infoPaint = if (playing) paints.infoPlaying else paints.info

    val gapY = 4f * scale
    var blockH = paints.titleSize
    if (text.artist.isNotEmpty()) blockH += gapY + paints.artistSize
    if (text.album.isNotEmpty()) blockH += gapY + paints.artistSize
    if (text.info.isNotEmpty()) blockH += gapY + paints.infoSize

    var ty = y + (h - blockH) / 2f + paints.titleSize
    c.drawText(text.title, textX, ty, titlePaint)
    if (text.artist.isNotEmpty()) {
        ty += gapY + paints.artistSize
        c.drawText(text.artist, textX, ty, subPaint)
    }
    if (text.album.isNotEmpty()) {
        ty += gapY + paints.artistSize
        c.drawText(text.album, textX, ty, subPaint)
    }
    if (text.info.isNotEmpty()) {
        ty += gapY + paints.infoSize
        c.drawText(text.info, textX, ty, infoPaint)
    }
}
