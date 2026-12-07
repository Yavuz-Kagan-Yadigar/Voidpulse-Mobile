package org.voidpulse.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.view.View
import android.widget.RemoteViews
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withSave
import androidx.core.net.toUri
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.media3.common.Player
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.voidpulse.MainActivity
import org.voidpulse.R
import org.voidpulse.library.CoverLoader
import org.voidpulse.library.Track
import org.voidpulse.tags.TagIo
import org.voidpulse.ui.UiSettings

/**
 * Draws the home-screen widget.
 *
 * RemoteViews rather than Glance: the card has to answer to the app's own
 * palette, accent and corner-radius slider, and that means painting -- a
 * rounded rect at an arbitrary radius with an arbitrary alpha, optionally with
 * the artwork behind it. Glance would compile that down to RemoteViews anyway,
 * and only after adding a dependency and a second theming system next to
 * [org.voidpulse.ui.theme.VoidPulseTheme].
 *
 * Updates are pushed, never polled: [org.voidpulse.playback.PlaybackService]
 * calls [publish] when the player emits an event, which is why the provider
 * declares `updatePeriodMillis="0"`.
 */
object VoidPulseWidget {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null

    /** Last state pushed, so an event storm redraws once. */
    @Volatile
    private var current: NowPlaying? = null

    /** Longest side the card bitmap is painted at; see [build]. */
    private const val MAX_CARD_PX = 900f

    /**
     * How finely the bar can be tapped: a twelfth of the track, which is about
     * fifteen seconds of a three-minute song.
     *
     * It was a twentieth, and on a widget three hundred pixels wide that is a
     * fifteen-pixel target -- narrower than a fingertip, so the taps landed on
     * the card behind it and opened the app instead. Fewer, wider slices are
     * the trade: accuracy nobody can aim for buys nothing.
     */
    private const val SEEK_SEGMENTS = 12


    /** How much of the corner radius a rounded edge steals: 1 - 1/√2. */
    private const val CORNER_INSET = 0.293f

    /** Painted width of the bar; it is stretched to the widget by fitXY. */
    private const val SEEK_BAR_PX = 400

    /**
     * Painted height of the seek row, and of the bar inside it.
     *
     * The bitmap is stretched to the row by fitXY, so the bar's share of the
     * bitmap is its share of the row: half of it, where the bar used to be the
     * whole thing. Thickness is not something RemoteViews can be told below
     * API 31 -- `setViewLayoutHeight` starts there -- so the transparent margin
     * is how it is expressed.
     */
    private const val SEEK_BOX_PX = 20
    private const val SEEK_FILL_PX = 10

    /** Half opacity: present behind the text, not competing with it. */
    private const val VIZ_ALPHA = 128

    /**
     * How far the secondary text is pulled towards the foreground colour.
     *
     * 0 would be the palette's own muted grey, 1 the title's colour. 0.72
     * lands on roughly #D5D5D5 against the dark theme -- clearly a grey, and
     * clearly readable over a wallpaper -- while keeping the title a step
     * brighter than the lines under it.
     */
    private const val SECONDARY_LIFT = 0.72f

    /**
     * Longest side the spectrum is painted at before it is stretched.
     *
     * Held down deliberately: at [WidgetSpectrum.FPS] this bitmap crosses
     * Binder thirty times a second, and the picture is a few dozen soft bars
     * -- there is no detail here for the extra pixels to carry.
     */
    private const val VIZ_MAX_PX = 240

    /** Floor for the shorter side, so a wide, short card still has resolution. */
    private const val VIZ_MIN_SHORT_PX = 72f

    /**
     * Bars in the widget's spectrum.
     *
     * A home-screen card is a few hundred pixels wide and the picture is
     * stretched to it, so bars past this are thinner than the stretch that
     * follows -- and every one of them is FFT work and Binder traffic spent on
     * detail nobody can resolve. Fewer bars is what buys the frame rate.
     */
    private const val VIZ_BARS = 64

    /** Used until the launcher reports the cell it actually gave us. */
    private const val DEFAULT_WIDTH_DP = 250
    private const val DEFAULT_HEIGHT_DP = 110

    /**
     * The cell the launcher actually gave the widget, in dp.
     *
     * For the settings preview, which was drawing the card at its own
     * on-screen size -- 340 x 170 dp of a settings sheet -- while the widget
     * on the home screen is whatever the user dragged it to. Everything the
     * card does is a function of that number: the corner radius, the icon
     * sizes, the cover's share of the row, and every "is there room for this
     * line" threshold. At the wrong size the preview was not a preview of
     * anything.
     *
     * Falls back to the defaults when no widget has been placed yet, which is
     * the same guess [render] makes.
     */
    /**
     * The cell the launcher gave a widget, in dp, for the current orientation.
     *
     * The options carry the portrait size as MIN_WIDTH x MAX_HEIGHT and the
     * landscape one as MAX_WIDTH x MIN_HEIGHT. Reading the portrait pair in
     * every orientation meant that after a rotation the card was painted at
     * the wrong aspect and then stretched back by the ImageView's fitXY --
     * which is exactly what turns the rounded corners into ellipses. Falls
     * back to the portrait pair (then the defaults) when a launcher does not
     * report the transpose.
     */
    private fun cellDp(context: Context, options: android.os.Bundle?): Pair<Int, Int> {
        fun opt(key: String): Int = options?.getInt(key, 0)?.takeIf { it > 0 } ?: 0
        val portraitW = opt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH)
        val portraitH = opt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT)
        val landscape = context.resources.configuration.orientation ==
            android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val w = (if (landscape) opt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH) else 0)
            .takeIf { it > 0 } ?: portraitW
        val h = (if (landscape) opt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT) else 0)
            .takeIf { it > 0 } ?: portraitH
        return (w.takeIf { it > 0 } ?: DEFAULT_WIDTH_DP) to
            (h.takeIf { it > 0 } ?: DEFAULT_HEIGHT_DP)
    }

    fun cellSizeDp(context: Context): Pair<Int, Int> {
        val manager = AppWidgetManager.getInstance(context)
            ?: return DEFAULT_WIDTH_DP to DEFAULT_HEIGHT_DP
        val ids = runCatching {
            manager.getAppWidgetIds(ComponentName(context, VoidPulseWidgetProvider::class.java))
        }.getOrNull() ?: IntArray(0)
        for (id in ids) {
            val options = manager.getAppWidgetOptions(id) ?: continue
            if (options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0) > 0) {
                return cellDp(context, options)
            }
        }
        return DEFAULT_WIDTH_DP to DEFAULT_HEIGHT_DP
    }

    /**
     * Follow the system theme and wallpaper while this process is alive.
     *
     * Every colour on the card is resolved when it is drawn, so the widget only
     * follows the system if something asks it to redraw -- and nothing did.
     * After a dark/light switch or a wallpaper palette change the home screen
     * kept the old picture until the widget settings were opened (which calls
     * [refresh]). The app's own UI has listened for the wallpaper for the same
     * reason ([org.voidpulse.ui.theme.rememberSystemAccent]); this is the
     * widget's listener, registered once per process.
     */
    private val watchingTheme = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun watchTheme(context: Context) {
        if (!watchingTheme.compareAndSet(false, true)) return
        val app = context.applicationContext
        app.registerComponentCallbacks(object : android.content.ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
                // uiMode carries the dark/light switch; the refresh re-reads it.
                refresh(app)
            }

            override fun onLowMemory() {}
        })
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
            val manager = runCatching {
                android.app.WallpaperManager.getInstance(app)
            }.getOrNull()
            manager?.addOnColorsChangedListener(
                { _, which ->
                    if (which and android.app.WallpaperManager.FLAG_SYSTEM != 0) refresh(app)
                },
                android.os.Handler(android.os.Looper.getMainLooper()),
            )
        }
    }

    /** Sample rate and bit depth, which cost a TagLib open each (AudioProps). */
    private val infoCache = java.util.concurrent.ConcurrentHashMap<Long, String>()

    /** State changed: remember it, persist it, redraw. */
    fun publish(context: Context, state: NowPlaying) {
        val previous = current
        if (state == previous) return
        current = state
        val app = context.applicationContext

        // Position moves once a second while playing; everything else moves on
        // an event. Comparing without the clock separates the two, so a tick
        // repaints a 400x20 bar instead of the whole card.
        val onlyTheClockMoved = previous != null && previous.withoutClock() == state.withoutClock()
        if (onlyTheClockMoved) {
            // Saved at a coarser rate than it is drawn: this is a crash
            // fallback, not a scrubber, and a SharedPreferences write a second
            // for the life of every track is not worth the accuracy.
            if (kotlin.math.abs(state.positionMs - lastSavedPosition) > 5_000) {
                lastSavedPosition = state.positionMs
                NowPlaying.save(app, state)
            }
            updateProgressOnly(app)
            return
        }
        lastSavedPosition = state.positionMs
        NowPlaying.save(app, state)
        refresh(app)
    }

    private var lastSavedPosition = 0L

    /**
     * What the widget is showing right now.
     *
     * Falls back to the saved snapshot, so a receiver running in a fresh
     * process still knows which repeat mode the user is looking at.
     */
    fun snapshot(context: Context): NowPlaying =
        current ?: NowPlaying.load(context.applicationContext).also { current = it }

    /**
     * Apply a mode the widget itself just changed.
     *
     * Shuffle and repeat are the two controls whose result the player cannot
     * always report back: with nothing loaded the service publishes nothing at
     * all, and repeat is the user's choice rather than the player's setting
     * (PlaybackModes). Without this the icon stayed on the old value until
     * something started playing.
     */
    fun applyModes(context: Context, repeatMode: Int? = null, shuffle: Boolean? = null) {
        val base = snapshot(context)
        publish(
            context,
            base.copy(
                repeatMode = repeatMode ?: base.repeatMode,
                shuffle = shuffle ?: base.shuffle,
            ),
        )
    }

    /**
     * Repaint the seek bar and nothing else.
     *
     * `partiallyUpdateAppWidget` merges these actions into the views the
     * launcher already holds, so the card, the cover and the text are left
     * exactly as they are -- which is the whole point of having a tick.
     */
    private fun updateProgressOnly(context: Context) {
        val state = current ?: return
        progressJob?.cancel()
        progressJob = scope.launch {
            val manager = AppWidgetManager.getInstance(context) ?: return@launch
            val ids = manager.getAppWidgetIds(
                ComponentName(context, VoidPulseWidgetProvider::class.java)
            )
            if (ids.isEmpty()) return@launch
            val config = WidgetConfig.read(context)
            if (!config.showProgress && !config.showLyric) return@launch
            val views = RemoteViews(context.packageName, R.layout.widget_player)
            if (config.showProgress) {
                views.setImageViewBitmap(R.id.widget_seek_bar, paintSeekBar(config, state))
                views.setTextViewText(R.id.widget_time_elapsed, clock(state.positionMs))
                views.setTextViewText(R.id.widget_time_total, clock(state.durationMs))
            }
            // The lyric moves with the clock, so it rides the same partial
            // update rather than repainting the card every few seconds.
            if (config.showLyric) {
                val lyric = state.lyricLine
                views.setViewVisibility(
                    R.id.widget_lyric, if (lyric.isNotBlank()) View.VISIBLE else View.GONE,
                )
                views.setTextViewText(R.id.widget_lyric, lyric)
            }
            ids.forEach { id ->
                runCatching { manager.partiallyUpdateAppWidget(id, views) }
            }
        }
    }

    private var progressJob: Job? = null

    /** Redraw from whatever the current state and settings are. */
    fun refresh(context: Context) {
        val app = context.applicationContext
        // Once per process: keeps the card following the system theme and
        // wallpaper instead of waiting for the settings screen to be opened.
        watchTheme(app)
        // One redraw in flight at a time: a slider drag in the settings sheet
        // fires these faster than a cover decode completes, and the last one
        // is the only one whose result matters.
        job?.cancel()
        job = scope.launch { render(app) }
    }

    private suspend fun render(context: Context) {
        val manager = AppWidgetManager.getInstance(context) ?: return
        val ids = manager.getAppWidgetIds(
            ComponentName(context, VoidPulseWidgetProvider::class.java)
        )
        if (ids.isEmpty()) return

        val config = WidgetConfig.read(context)
        val state = snapshot(context)
        val cover = loadCover(context, state, config)
        val info = if (config.showFileInfo) fileInfo(context, state) else ""

        startViz(context, config, state)

        ids.forEach { id ->
            val options = manager.getAppWidgetOptions(id)
            // The cell in the orientation the launcher is drawing us in: see
            // [cellDp]. Using the portrait pair after a rotation painted the
            // wrong aspect, and fitXY stretched the corners.
            val (widthDp, heightDp) = cellDp(context, options)
            val views = build(context, widthDp, heightDp, config, state, cover, info)
            runCatching { manager.updateAppWidget(id, views) }
        }
    }

    /**
     * The very same RemoteViews the home screen gets, for the live preview in
     * [WidgetSettingsActivity].
     *
     * Deliberately not a Compose re-creation of the card: a preview that is
     * drawn by different code is a preview of different code, and every
     * setting here is about how the RemoteViews turn out.
     */
    suspend fun preview(context: Context, widthDp: Int, heightDp: Int): RemoteViews {
        val app = context.applicationContext
        val config = WidgetConfig.read(app)
        val state = snapshot(app)
        val cover = loadCover(app, state, config)
        val info = if (config.showFileInfo) fileInfo(app, state) else ""
        return build(app, widthDp, heightDp, config, state, cover, info)
    }

    /**
     * The artwork, recoloured when the widget is in accent mode -- the same
     * treatment the library's covers get (CoverLoader.recolor).
     */
    private suspend fun loadCover(
        context: Context,
        state: NowPlaying,
        config: WidgetConfig,
    ): Bitmap? {
        val wanted = config.coverMode != UiSettings.CoverMode.OFF || config.coverAsBackground
        if (!wanted || state.uri.isBlank()) return null
        val track = Track(
            id = state.trackId,
            uri = state.uri.toUri(),
            albumId = state.albumId,
        )
        val tint = if (config.coverMode == UiSettings.CoverMode.ACCENT) config.accent else null
        return runCatching {
            CoverLoader.load(context, track, tint, config.darkTheme)?.asAndroidBitmap()
        }.getOrNull()
    }

    /** `FLAC · 44.1 kHz · 16-bit`, read from the file the way the list does. */
    private suspend fun fileInfo(context: Context, state: NowPlaying): String {
        if (!state.hasTrack) return ""
        infoCache[state.trackId]?.let { return it }
        val tags = withContext(Dispatchers.IO) {
            runCatching { TagIo.readTags(context, state.uri.toUri()) }.getOrNull()
        }
        val text = buildList {
            if (state.fileType.isNotBlank()) add(state.fileType.uppercase())
            val rate = tags?.sampleRate ?: 0
            if (rate > 0) {
                val k = rate / 1000.0
                add(if (k % 1.0 != 0.0) "%.1f kHz".format(k) else "${k.toInt()} kHz")
            }
            val depth = tags?.bitsPerSample ?: 0
            if (depth > 0) add("$depth-bit")
        }.joinToString(" · ")
        if (state.trackId >= 0) infoCache[state.trackId] = text
        return text
    }

    // ── drawing ─────────────────────────────────────────────────────────────

    private fun build(
        context: Context,
        widthDp: Int,
        heightDp: Int,
        config: WidgetConfig,
        state: NowPlaying,
        cover: Bitmap?,
        info: String,
    ): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.widget_player)
        val p = config.palette
        val density = context.resources.displayMetrics.density
        val widthPx = (widthDp * density).toInt().coerceIn(1, 1600)
        val heightPx = (heightDp * density).toInt().coerceIn(1, 1600)

        // Painted below the widget's own resolution and stretched back up by
        // fitXY. RemoteViews bitmaps are capped at a fraction of the screen's
        // own byte size, and a tablet-sized widget painted 1:1 would spend
        // most of that budget on a rounded rectangle. Scaling both sides by
        // the same factor keeps the corners circular.
        val paintScale = minOf(1f, MAX_CARD_PX / maxOf(widthPx, heightPx).toFloat())
        val cardWidth = (widthPx * paintScale).toInt().coerceAtLeast(1)
        val cardHeight = (heightPx * paintScale).toInt().coerceAtLeast(1)

        // Everything sits inside the card's own curve. A rounded rect of
        // radius r cuts (1 - 1/√2)·r out of each corner, so that much is added
        // to a thin base inset -- which is why the seek bar's end labels used
        // to hang over the edge of a pill-shaped widget while the same padding
        // looked fine on a square one.
        val cornerRadiusPx = minOf(widthPx, heightPx) / 2f *
            config.cornerPercent.coerceIn(0, 100) / 100f
        // Negative is allowed, and is the point of the slider going below
        // zero: at 0 there is still the corner allowance below, and outside
        // our reach the launcher adds a default widget margin of its own that
        // no app can switch off. Pulling the padding negative eats the corner
        // allowance first and then pushes the content out to the card's edge,
        // which is as far as anything here can go.
        val inset = (config.outerPadding.coerceIn(-24, 40) * density +
            cornerRadiusPx * CORNER_INSET).toInt()
        views.setViewPadding(R.id.widget_content, inset, inset, inset, inset)
        views.setImageViewBitmap(
            R.id.widget_bg,
            paintCard(
                cardWidth,
                cardHeight,
                // Half the short side at 100%, which is a pill -- the same
                // thing the app's own slider does to a card at full travel.
                radius = cornerRadiusPx * paintScale,
                config = config,
                cover = cover.takeIf { config.coverAsBackground },
            ),
        )
        views.setInt(
            R.id.widget_bg, "setImageAlpha",
            (config.bgOpacity.coerceIn(0, 100) * 255 / 100),
        )

        // ── spectrum ────────────────────────────────────────────────────────
        //
        // Only while something is playing: a widget cannot animate on its own,
        // so a paused spectrum is a still picture of a moment that has passed.
        val showViz = config.showViz && state.isPlaying
        views.setViewVisibility(R.id.widget_viz, if (showViz) View.VISIBLE else View.GONE)
        if (showViz) {
            views.setInt(R.id.widget_viz, "setImageAlpha", VIZ_ALPHA)
            views.setImageViewBitmap(
                R.id.widget_viz,
                paintViz(widthPx, heightPx, config),
            )
        }

        // Artwork beside the text. When it is the background instead, a second
        // copy next to the title is just the same picture twice.
        val showArt = config.coverMode != UiSettings.CoverMode.OFF &&
            !config.coverAsBackground && cover != null
        views.setViewVisibility(R.id.widget_cover, if (showArt) View.VISIBLE else View.GONE)
        // `showArt` already implies a cover -- it is one of its terms.
        if (showArt) {
            views.setImageViewBitmap(R.id.widget_cover, roundCover(cover, config))
        }

        // Below these the card has no room left for anything but the title and
        // the transport, whatever the switches say. The seek row eats into
        // that budget, so the thresholds move up with it -- otherwise turning
        // the bar on silently pushed the album and format lines out of a short
        // widget instead of the widget admitting it had run out of room.
        val showSeek = config.showProgress && heightDp >= 100
        // The lyric costs a line of its own, and only says anything when the
        // file carries timestamped words, so it comes out of the same budget.
        val showLyric = config.showLyric && state.lyricLine.isNotBlank() && heightDp >= 92
        val seekRoom = (if (showSeek) 40 else 0) + (if (showLyric) 18 else 0)
        val roomForSecondary = heightDp >= 92 + seekRoom
        val roomForThird = heightDp >= 108 + seekRoom

        val fg = p.fg.toArgb()
        // The palette's muted foreground is tuned for text on a *panel* --
        // against the widget's dark card, under the launcher's wallpaper, it
        // read as barely-there dark grey. The secondary lines are pulled most
        // of the way to the foreground instead, which is a very light grey in
        // the dark theme and a dark one in the light theme: the same relation
        // either way, legible in both.
        val fg2 = blend(p.fg2.toArgb(), fg, SECONDARY_LIFT)
        // The icons keep the real muted colour: they are shapes, not text, and
        // lifting an "off" shuffle icon towards the foreground would make it
        // look switched on.
        val icon2 = p.fg2.toArgb()

        // TextView.setGravity is remotable, so the alignment is a per-line
        // property rather than something the layout has to be rebuilt for.
        // Vertical centring is kept, hence the OR: replacing the gravity
        // outright would drop the lines to the top of their own rows.
        val gravity = android.view.Gravity.CENTER_VERTICAL or when (config.textAlign) {
            WidgetSettings.TextAlign.START -> android.view.Gravity.START
            WidgetSettings.TextAlign.CENTER -> android.view.Gravity.CENTER_HORIZONTAL
            WidgetSettings.TextAlign.END -> android.view.Gravity.END
        }
        // The three lines under the title step down a point each, the way the
        // gallery card's own text does.
        val body = config.bodySize.toFloat()
        listOf(
            R.id.widget_title to config.titleSize.toFloat(),
            R.id.widget_artist to body,
            R.id.widget_album to (body - 1f).coerceAtLeast(7f),
            R.id.widget_info to (body - 2f).coerceAtLeast(7f),
        ).forEach { (id, size) ->
            views.setInt(id, "setGravity", gravity)
            views.setTextViewTextSize(id, android.util.TypedValue.COMPLEX_UNIT_SP, size)
        }

        views.setTextViewText(
            R.id.widget_title,
            if (state.hasTrack) state.title.ifBlank { "—" } else "VoidPulse",
        )
        views.setTextColor(R.id.widget_title, fg)
        views.setViewVisibility(
            R.id.widget_title, if (config.showTitle) View.VISIBLE else View.GONE,
        )

        val artist = state.artist
        val showArtist = config.showArtist && artist.isNotBlank() && roomForSecondary
        views.setTextViewText(R.id.widget_artist, artist)
        views.setTextColor(R.id.widget_artist, fg2)
        views.setViewVisibility(
            R.id.widget_artist, if (showArtist) View.VISIBLE else View.GONE,
        )

        val showAlbum = config.showAlbum && state.album.isNotBlank() && roomForThird
        views.setTextViewText(R.id.widget_album, state.album)
        views.setTextColor(R.id.widget_album, fg2)
        views.setViewVisibility(R.id.widget_album, if (showAlbum) View.VISIBLE else View.GONE)

        val showInfo = config.showFileInfo && info.isNotBlank() && roomForThird
        views.setTextViewText(R.id.widget_info, info)
        // The foreground colour, not the accent: the format line is
        // information, and colouring it like a control made it read as one.
        views.setTextColor(R.id.widget_info, fg)
        views.setViewVisibility(R.id.widget_info, if (showInfo) View.VISIBLE else View.GONE)

        // ── transport ───────────────────────────────────────────────────────
        //
        // Drawn into bitmaps rather than set as resources and tinted: the size
        // is a setting, and an ImageView cannot be resized through RemoteViews
        // below API 31. A wrap_content view takes the size of what it is given,
        // so the bitmap *is* the size control -- and the tint comes for free.
        val iconPx = (config.buttonSize * density).toInt().coerceIn(8, 200)
        val playPx = (iconPx * 4) / 3
        views.setImageViewBitmap(
            R.id.widget_play,
            icon(
                context,
                if (state.isPlaying) R.drawable.ic_widget_pause else R.drawable.ic_widget_play,
                playPx, fg,
            ),
        )
        views.setImageViewBitmap(
            R.id.widget_prev, icon(context, R.drawable.ic_widget_prev, iconPx, fg),
        )
        views.setImageViewBitmap(
            R.id.widget_next, icon(context, R.drawable.ic_widget_next, iconPx, fg),
        )
        // Active-state colouring, exactly as the transport bar does it
        // (ControlBar.kt:153): accent when on, muted when off.
        views.setImageViewBitmap(
            R.id.widget_shuffle,
            icon(
                context, R.drawable.ic_widget_shuffle, iconPx,
                if (state.shuffle) config.accent else icon2,
            ),
        )
        views.setImageViewBitmap(
            R.id.widget_repeat,
            icon(
                context,
                if (state.repeatMode == Player.REPEAT_MODE_ONE) R.drawable.ic_widget_repeat_one
                else R.drawable.ic_widget_repeat,
                iconPx,
                if (state.repeatMode == Player.REPEAT_MODE_OFF) icon2 else config.accent,
            ),
        )
        views.setViewVisibility(
            R.id.widget_shuffle,
            if (config.showShuffle && widthDp >= 200) View.VISIBLE else View.GONE,
        )
        views.setViewVisibility(
            R.id.widget_repeat,
            if (config.showRepeat && widthDp >= 200) View.VISIBLE else View.GONE,
        )

        // The transport sits lower when the bar is above it: without the gap
        // the two read as one block of controls, and the row's own 4dp margin
        // is a separation between icons, not between parts.
        views.setViewPadding(
            R.id.widget_controls, 0, if (showSeek) (6 * density).toInt() else 0, 0, 0,
        )

        // ── the line being sung ─────────────────────────────────────────────
        //
        // White, where everything else on the card is grey: it is the one line
        // that changes with the music, and it should read as the live thing.
        views.setViewVisibility(
            R.id.widget_lyric, if (showLyric) View.VISIBLE else View.GONE,
        )
        views.setTextViewText(R.id.widget_lyric, state.lyricLine)
        views.setTextColor(R.id.widget_lyric, fg)
        views.setInt(R.id.widget_lyric, "setGravity", gravity)
        views.setTextViewTextSize(
            R.id.widget_lyric, android.util.TypedValue.COMPLEX_UNIT_SP, body,
        )

        // ── seek bar ────────────────────────────────────────────────────────
        views.setViewVisibility(
            R.id.widget_seek_wrap, if (showSeek) View.VISIBLE else View.GONE,
        )
        if (showSeek) {
            views.setImageViewBitmap(R.id.widget_seek_bar, paintSeekBar(config, state))
            views.setTextViewText(R.id.widget_time_elapsed, clock(state.positionMs))
            views.setTextViewText(R.id.widget_time_total, clock(state.durationMs))
            views.setTextColor(R.id.widget_time_elapsed, fg2)
            views.setTextColor(R.id.widget_time_total, fg2)
            // The strip is rebuilt rather than reused: RemoteViews has no way
            // to address a child that was added by a previous update.
            views.removeAllViews(R.id.widget_seek_touch)
            for (i in 0 until SEEK_SEGMENTS) {
                val segment = RemoteViews(context.packageName, R.layout.widget_seek_segment)
                segment.setOnClickPendingIntent(
                    R.id.widget_seek_segment,
                    seekIntent(context, i),
                )
                views.addView(R.id.widget_seek_touch, segment)
            }
        }

        views.setOnClickPendingIntent(R.id.widget_root, openApp(context))
        views.setOnClickPendingIntent(
            R.id.widget_play, command(context, VoidPulseWidgetProvider.ACTION_PLAY_PAUSE),
        )
        views.setOnClickPendingIntent(
            R.id.widget_next, command(context, VoidPulseWidgetProvider.ACTION_NEXT),
        )
        views.setOnClickPendingIntent(
            R.id.widget_prev, command(context, VoidPulseWidgetProvider.ACTION_PREVIOUS),
        )
        views.setOnClickPendingIntent(
            R.id.widget_shuffle, command(context, VoidPulseWidgetProvider.ACTION_SHUFFLE),
        )
        views.setOnClickPendingIntent(
            R.id.widget_repeat, command(context, VoidPulseWidgetProvider.ACTION_REPEAT),
        )
        return views
    }

    /**
     * The card itself: a rounded rect in the theme's background colour, with
     * the artwork behind it when that is switched on.
     *
     * Painted rather than assembled from drawables because the radius is a
     * *slider* in this app (VoidRadius, constants.py's RAD_PCT) -- a shape
     * drawable would have to guess it at build time, and a nine-patch cannot
     * carry a colour that changes with the accent.
     *
     * Opacity is applied by the ImageView rather than baked in, so the whole
     * card -- artwork included -- fades together.
     */
    private fun paintCard(
        width: Int,
        height: Int,
        radius: Float,
        config: WidgetConfig,
        cover: Bitmap?,
    ): Bitmap {
        val bmp = createBitmap(width, height)
        val canvas = Canvas(bmp)
        val rect = RectF(0f, 0f, width.toFloat(), height.toFloat())
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        paint.color = config.palette.bg.toArgb()
        canvas.drawRoundRect(rect, radius, radius, paint)

        if (cover != null && cover.width > 0 && cover.height > 0) canvas.withSave {
            // clipPath with a rounded rect keeps the artwork inside the same
            // corners as the card underneath it.
            val path = android.graphics.Path().apply {
                addRoundRect(rect, radius, radius, android.graphics.Path.Direction.CW)
            }
            clipPath(path)
            // Centre-crop: the cover is square and the card is not, so fitting
            // it would leave the theme colour showing down both sides.
            val scale = maxOf(width / cover.width.toFloat(), height / cover.height.toFloat())
            val matrix = Matrix().apply {
                setScale(scale, scale)
                postTranslate(
                    (width - cover.width * scale) / 2f,
                    (height - cover.height * scale) / 2f,
                )
            }
            drawBitmap(cover, matrix, Paint(Paint.FILTER_BITMAP_FLAG))
            // Scrim in the theme's own background colour: darkens under a dark
            // theme and lightens under a light one, so the text keeps its
            // contrast either way.
            paint.color = Color.argb(
                config.coverDim.coerceIn(0, 100) * 255 / 100,
                Color.red(config.palette.bg.toArgb()),
                Color.green(config.palette.bg.toArgb()),
                Color.blue(config.palette.bg.toArgb()),
            )
            drawRect(rect, paint)
        }
        return bmp
    }

    /**
     * The seek bar, painted like everything else here.
     *
     * A ProgressBar cannot be tinted through RemoteViews below API 31, and the
     * accent is a setting -- so the bar is a bitmap: a track in the muted
     * foreground colour and a fill in the accent, both rounded to their own
     * height so they read as one pill.
     */
    private fun paintSeekBar(config: WidgetConfig, state: NowPlaying): Bitmap {
        val width = SEEK_BAR_PX
        val bmp = createBitmap(width, SEEK_BOX_PX)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val top = (SEEK_BOX_PX - SEEK_FILL_PX) / 2f
        val bottom = top + SEEK_FILL_PX
        // The same slider the card and the cover answer to: at 0 the bar is a
        // rectangle, at 100 a pill, and it stops looking like a control from a
        // different app.
        val radius = SEEK_FILL_PX / 2f * config.cornerPercent.coerceIn(0, 100) / 100f

        paint.color = Color.argb(
            70,
            Color.red(config.palette.fg2.toArgb()),
            Color.green(config.palette.fg2.toArgb()),
            Color.blue(config.palette.fg2.toArgb()),
        )
        canvas.drawRoundRect(RectF(0f, top, width.toFloat(), bottom), radius, radius, paint)

        val fraction =
            if (state.durationMs <= 0) 0f
            else (state.positionMs.toFloat() / state.durationMs).coerceIn(0f, 1f)
        if (fraction > 0f) {
            paint.color = config.accent
            canvas.drawRoundRect(
                // Never narrower than its own height, so a track that has just
                // started shows a dot rather than a sliver of nothing.
                RectF(0f, top, maxOf(width * fraction, SEEK_FILL_PX.toFloat()), bottom),
                radius, radius, paint,
            )
        }
        return bmp
    }

    /**
     * The spectrum, drawn the way the app draws it, at a quarter's opacity.
     *
     * Painted small and stretched: this bitmap crosses Binder several times a
     * second, and at [WidgetSpectrum.FPS] a full-resolution card would be more
     * traffic than the picture is worth. The bars are wide and soft, so the
     * scaling does not show.
     */
    private fun paintViz(widthPx: Int, heightPx: Int, config: WidgetConfig): Bitmap {
        val scale = vizScale(widthPx, heightPx)
        val width = (widthPx * scale).toInt().coerceAtLeast(1)
        val height = (heightPx * scale).toInt().coerceAtLeast(1)
        val bmp = createBitmap(width, height)
        val canvas = Canvas(bmp)
        // The card's own curve, on the card's own scale. Without the clip the
        // bars ran square across corners the background had already rounded.
        val radius = minOf(widthPx, heightPx) / 2f *
            config.cornerPercent.coerceIn(0, 100) / 100f * scale
        canvas.clipPath(
            android.graphics.Path().apply {
                addRoundRect(
                    RectF(0f, 0f, width.toFloat(), height.toFloat()),
                    radius, radius, android.graphics.Path.Direction.CW,
                )
            }
        )
        val bars = WidgetSpectrum.bars
        val n = minOf(WidgetSpectrum.barCount, bars.size)
        if (n <= 0) return bmp
        val color = org.voidpulse.viz.VizColor.barColorArgb(
            accentArgb = config.accent,
            brightness = config.vizBrightness,
            dark = config.darkTheme,
            backgroundArgb = config.palette.bg.toArgb(),
        )
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
        val h = height.toFloat()
        // Every band the analyser produced, spread over the whole width
        // whatever that width is: the slot is a float and the last bar ends on
        // the right edge, so no part of the spectrum is left off the card.
        val slot = width.toFloat() / n

        when (config.vizStyle) {
            org.voidpulse.audio.DspSettings.VizStyle.BARS -> {
                // A quarter of the slot, and never so much that a narrow card
                // turns the bars into hairlines.
                val gap = (slot * 0.25f).coerceIn(0f, 2f).coerceAtMost(slot * 0.4f)
                for (i in 0 until n) {
                    val top = h - h * bars[i].coerceIn(0f, 1f)
                    canvas.drawRect(i * slot, top, (i + 1) * slot - gap, h, paint)
                }
            }
            else -> {
                // The curve spans the full width: first band on the left edge,
                // last on the right, rather than each sitting half a slot in.
                val step = if (n > 1) width.toFloat() / (n - 1) else 0f
                val path = android.graphics.Path()
                path.moveTo(0f, h)
                for (i in 0 until n) {
                    path.lineTo(i * step, h - h * bars[i].coerceIn(0f, 1f))
                }
                path.lineTo(width.toFloat(), h)
                val style = config.vizStyle
                if (style != org.voidpulse.audio.DspSettings.VizStyle.LINE) {
                    path.close()
                    canvas.drawPath(path, paint)
                }
                if (style != org.voidpulse.audio.DspSettings.VizStyle.FILL) {
                    canvas.drawPath(
                        path,
                        Paint(paint).apply {
                            this.style = Paint.Style.STROKE
                            strokeWidth = 2f
                        },
                    )
                }
            }
        }
        return bmp
    }

    /**
     * How the spectrum bitmap relates to the card.
     *
     * Both sides are scaled by the same factor, as [paintCard] does: the
     * bitmap is stretched back by fitXY, and scaling the sides independently
     * would turn the rounded corners it is clipped to into ellipses that no
     * longer follow the card's.
     *
     * The short side has a floor as well as the long side having a ceiling. A
     * 4x1 widget is six times wider than it is tall, and scaling it by the
     * long side alone left about forty pixels of height for the bars to be
     * quantised into -- every bar stepping in visible 2% jumps once it was
     * stretched back up.
     */
    private fun vizScale(widthPx: Int, heightPx: Int): Float {
        val long = maxOf(widthPx, heightPx).coerceAtLeast(1)
        val short = minOf(widthPx, heightPx).coerceAtLeast(1)
        val byLong = VIZ_MAX_PX.toFloat() / long.toFloat()
        val byShort = VIZ_MIN_SHORT_PX / short.toFloat()
        return minOf(1f, maxOf(byLong, byShort))
    }

    /**
     * Keep the spectrum moving while something is playing.
     *
     * Its own loop rather than a ride on the seek tick: the bar moves once a
     * second and only when the user asked for it, and the spectrum is neither.
     * Everything else on the card stays exactly as it is -- this pushes one
     * ImageView.
     */
    private fun startViz(context: Context, config: WidgetConfig, state: NowPlaying) {
        WidgetSpectrum.stop()
        if (!config.showViz || !state.isPlaying) return
        val manager = AppWidgetManager.getInstance(context) ?: return
        val ids = manager.getAppWidgetIds(
            ComponentName(context, VoidPulseWidgetProvider::class.java)
        )
        if (ids.isEmpty()) return
        val density = context.resources.displayMetrics.density
        // Per instance, not one bitmap for all of them: two widgets of
        // different shapes share nothing but the bars, and fitXY would stretch
        // one of them into the other's aspect.
        val cells = ids.map { id ->
            val (widthDp, heightDp) = cellDp(context, manager.getAppWidgetOptions(id))
            Triple(id, (widthDp * density).toInt(), (heightDp * density).toInt())
        }
        WidgetSpectrum.start(VIZ_BARS) {
            cells.forEach { (id, widthPx, heightPx) ->
                val views = RemoteViews(context.packageName, R.layout.widget_player)
                views.setInt(R.id.widget_viz, "setImageAlpha", VIZ_ALPHA)
                views.setImageViewBitmap(R.id.widget_viz, paintViz(widthPx, heightPx, config))
                runCatching { manager.partiallyUpdateAppWidget(id, views) }
            }
        }
    }

    /** [amount] of the way from [from] to [to], per channel. */
    private fun blend(from: Int, to: Int, amount: Float): Int {
        val t = amount.coerceIn(0f, 1f)
        fun mix(a: Int, b: Int) = (a + (b - a) * t).toInt().coerceIn(0, 255)
        return Color.argb(
            255,
            mix(Color.red(from), Color.red(to)),
            mix(Color.green(from), Color.green(to)),
            mix(Color.blue(from), Color.blue(to)),
        )
    }

    /** `m:ss`, or `h:mm:ss` past an hour -- Track.durationString's format. */
    private fun clock(ms: Long): String {
        if (ms <= 0) return "0:00"
        val total = (ms / 1000).toInt()
        val h = total / 3600
        val m = (total % 3600) / 60
        val sec = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    /** A vector drawable rendered at [sizePx] and tinted; see the transport. */
    private fun icon(context: Context, resId: Int, sizePx: Int, tint: Int): Bitmap {
        val bmp = createBitmap(sizePx, sizePx)
        val drawable = androidx.core.content.ContextCompat.getDrawable(context, resId)
            ?: return bmp
        drawable.mutate()
        drawable.setBounds(0, 0, sizePx, sizePx)
        drawable.setTint(tint)
        drawable.draw(Canvas(bmp))
        return bmp
    }

    /** Artwork with the app's corner radius on it; at 100% that is a circle. */
    private fun roundCover(cover: Bitmap, config: WidgetConfig): Bitmap {
        val size = minOf(cover.width, cover.height)
        val out = createBitmap(size, size)
        val canvas = Canvas(out)
        val rect = RectF(0f, 0f, size.toFloat(), size.toFloat())
        val radius = size / 2f * config.cornerPercent.coerceIn(0, 100) / 100f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        canvas.drawRoundRect(rect, radius, radius, paint.apply { color = Color.BLACK })
        paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
        val src = android.graphics.Rect(
            (cover.width - size) / 2, (cover.height - size) / 2,
            (cover.width - size) / 2 + size, (cover.height - size) / 2 + size,
        )
        canvas.drawBitmap(cover, src, rect, paint)
        return out
    }

    // ── intents ─────────────────────────────────────────────────────────────

    private fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        0,
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /**
     * One PendingIntent per action.
     *
     * The request code has to differ per action: PendingIntents that match on
     * everything but extras are the *same* PendingIntent, so a shared code
     * would leave every button doing whatever the last one registered.
     */
    /** Tapping segment [index] seeks to the middle of the slice it covers. */
    private fun seekIntent(context: Context, index: Int): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            VoidPulseWidgetProvider.ACTION_SEEK.hashCode() + index,
            Intent(context, VoidPulseWidgetProvider::class.java)
                .setAction(VoidPulseWidgetProvider.ACTION_SEEK)
                .putExtra(
                    VoidPulseWidgetProvider.EXTRA_SEEK_FRACTION,
                    (index + 0.5f) / SEEK_SEGMENTS,
                ),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun command(context: Context, action: String): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            action.hashCode(),
            Intent(context, VoidPulseWidgetProvider::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
}
