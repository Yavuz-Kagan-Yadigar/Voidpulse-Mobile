package org.voidpulse.widget

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import android.widget.RemoteViews
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import org.voidpulse.data.SettingsStore
import org.voidpulse.ui.Choice
import org.voidpulse.ui.IntSlider
import org.voidpulse.ui.Section
import org.voidpulse.ui.SwitchRow
import org.voidpulse.ui.UiSettings
import org.voidpulse.ui.theme.VoidPulseTheme
import org.voidpulse.ui.theme.VoidTheme
import org.voidpulse.ui.theme.rememberShape

/**
 * The widget's own settings page.
 *
 * Declared as the provider's `android:configure`, which is what puts a
 * "Settings" entry behind a long-press on the widget itself -- these settings
 * belong to the thing on the home screen, not to the player's settings sheet,
 * and a widget nobody placed should not be adding rows to that sheet.
 *
 * With `configuration_optional` in the provider info this is *not* shown while
 * the widget is being placed (API 31+); it opens on reconfigure. Below that
 * the launcher opens it once at placement, which is why the result is set
 * before anything is drawn -- see [onCreate].
 */
class WidgetSettingsActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val appWidgetId = intent?.extras?.getInt(
            AppWidgetManager.EXTRA_APPWIDGET_ID,
            AppWidgetManager.INVALID_APPWIDGET_ID,
        ) ?: AppWidgetManager.INVALID_APPWIDGET_ID

        // Answered up front, not on the way out: on the placement path a
        // cancelled configuration means the launcher drops the widget, and
        // backing out of a screen full of already-applied settings should not
        // take the widget with it.
        setResult(
            RESULT_OK,
            Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId),
        )

        // The activity can be the first thing that runs in this process -- the
        // player need never have been opened -- so the settings have to be
        // loaded here as well as in the view model.
        SettingsStore.start(applicationContext)

        setContent {
            VoidPulseTheme {
                WidgetSettingsScreen(onDone = { finish() })
            }
        }
    }
}

@Composable
private fun WidgetSettingsScreen(onDone: () -> Unit) {
    val p = VoidTheme.palette
    val context = LocalContext.current
    // Bumped after every settings change, which is what re-renders the
    // preview -- the settings are plain flows, but what the preview shows is
    // the *result* of running them through the renderer.
    var tick by remember { mutableIntStateOf(0) }

    Column(
        Modifier
            .fillMaxSize()
            .background(p.bg)
            .systemBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
            .padding(bottom = 32.dp),
    ) {
        Text(
            "WIDGET",
            Modifier.fillMaxWidth().padding(top = 16.dp),
            color = p.fg2,
            fontSize = 12.sp,
            textAlign = TextAlign.Center,
        )
        Text(
            "Home screen widget",
            Modifier.fillMaxWidth().padding(bottom = 12.dp),
            color = p.fg2,
            fontSize = 11.sp,
            textAlign = TextAlign.Center,
        )

        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            WidgetPreview(tick)
        }

        Section("APPEARANCE")
        IntSlider("Background", WidgetSettings.bgOpacity, 0..100) {
            // Stated as transparency, which is how the setting is thought
            // about, while what is stored is the alpha that gets applied.
            if (it >= 100) "opaque" else "%${100 - it} transparent"
        }
        Choice("Cover", WidgetSettings.coverMode, UiSettings.CoverMode.entries) {
            when (it) {
                UiSettings.CoverMode.OFF -> "Off"
                UiSettings.CoverMode.COVER -> "Cover"
                UiSettings.CoverMode.ACCENT -> "Accent"
            }
        }
        SwitchRow("Cover as background", WidgetSettings.coverAsBackground)
        IntSlider("Cover dim", WidgetSettings.coverDim, 0..100) { "$it%" }
        // The widget's own, not the app's: a home screen rounds its cells
        // however the launcher likes, and the shape that suits it is rarely
        // the one that suits a list row.
        IntSlider("Corners", WidgetSettings.cornerPercent, 0..100) { "$it%" }
        // The flat part of the inset only: a rounded card adds its own corner
        // allowance on top, which is why the content of a pill-shaped widget
        // sits further in than this number alone would suggest.
        IntSlider("Outer padding", WidgetSettings.outerPadding, -16..32) { "${it}dp" }
        Text(
            "Even at zero, part of the remaining spacing is the corner allowance, " +
                "and the rest is the margin the launcher gives widgets on its own " +
                "-- negative values take back both.",
            Modifier.fillMaxWidth().padding(start = 4.dp, bottom = 4.dp),
            color = p.fg2,
            fontSize = 10.sp,
        )

        Section("TEXT")
        Choice(
            "Alignment",
            WidgetSettings.textAlign,
            WidgetSettings.TextAlign.entries,
        ) {
            when (it) {
                WidgetSettings.TextAlign.START -> "Left"
                WidgetSettings.TextAlign.CENTER -> "Center"
                WidgetSettings.TextAlign.END -> "Right"
            }
        }
        IntSlider("Title size", WidgetSettings.titleSize, 10..26) { "${it}sp" }
        IntSlider("Body lines", WidgetSettings.bodySize, 8..20) { "${it}sp" }
        IntSlider("Button size", WidgetSettings.buttonSize, 14..48) { "${it}dp" }

        Section("SHOW")
        SwitchRow("Track name", WidgetSettings.showTitle)
        SwitchRow("Artist", WidgetSettings.showArtist)
        SwitchRow("Album", WidgetSettings.showAlbum)
        SwitchRow("File info", WidgetSettings.showFileInfo)
        SwitchRow("Shuffle button", WidgetSettings.showShuffle)
        SwitchRow("Repeat button", WidgetSettings.showRepeat)
        SwitchRow("Progress bar", WidgetSettings.showProgress)
        SwitchRow("Lyrics (single line)", WidgetSettings.showLyric)
        SwitchRow("Visualization", WidgetSettings.showViz)
        Text(
            "Drawn in the background at 25% opacity while playing; the type, " +
                "inertia and brightness come from the app's visualization settings.",
            Modifier.fillMaxWidth().padding(start = 4.dp, bottom = 4.dp),
            color = p.fg2,
            fontSize = 10.sp,
        )
        Text(
            "Tap the bar to seek. While enabled it refreshes once a second " +
                "during playback.",
            Modifier.fillMaxWidth().padding(start = 4.dp, bottom = 4.dp),
            color = p.fg2,
            fontSize = 10.sp,
        )

        Text(
            "The theme and accent colour come from the app's settings.",
            Modifier.fillMaxWidth().padding(top = 12.dp),
            color = p.fg2,
            fontSize = 11.sp,
        )

        val shape = rememberShape(18.dp)
        Text(
            "Done",
            Modifier
                .fillMaxWidth()
                .padding(top = 16.dp)
                .clip(shape)
                .background(p.accent)
                .clickable(onClick = onDone)
                .padding(vertical = 12.dp),
            color = androidx.compose.ui.graphics.Color.White,
            fontSize = 14.sp,
            textAlign = TextAlign.Center,
        )
    }

    // Repaint as the controls move. Debounced through collectLatest rather
    // than fired per change: a drag emits faster than a cover decode finishes,
    // and only the value the finger stopped on is worth drawing.
    LaunchedEffect(Unit) {
        combine(
            // Every setting the renderer reads has to be in here: one left
            // out is a control that silently does nothing until something
            // else happens to trigger a redraw.
            listOf<Flow<Any>>(
                WidgetSettings.bgOpacity,
                WidgetSettings.cornerPercent,
                WidgetSettings.textAlign,
                WidgetSettings.outerPadding,
                WidgetSettings.showViz,
                WidgetSettings.titleSize,
                WidgetSettings.bodySize,
                WidgetSettings.buttonSize,
                WidgetSettings.coverMode,
                WidgetSettings.coverAsBackground,
                WidgetSettings.coverDim,
                WidgetSettings.showTitle,
                WidgetSettings.showArtist,
                WidgetSettings.showAlbum,
                WidgetSettings.showFileInfo,
                WidgetSettings.showShuffle,
                WidgetSettings.showRepeat,
                WidgetSettings.showProgress,
                WidgetSettings.showLyric,
                UiSettings.themeMode,
                UiSettings.accentArgb,
            )
        ) { it }.collectLatest {
            delay(120)
            VoidPulseWidget.refresh(context)
            tick++
        }
    }
}

/**
 * The card as the launcher will draw it.
 *
 * `RemoteViews.apply` inflates the real thing in this process, so the preview
 * is the widget rather than a Compose imitation of it -- alignment, text
 * sizes, the painted background and its transparency all come out of the same
 * code the home screen runs.
 */
@Composable
private fun WidgetPreview(tick: Int) {
    val context = LocalContext.current
    val p = VoidTheme.palette
    var views by remember { mutableStateOf<RemoteViews?>(null) }

    // The size of the widget the user actually has, not the size of this
    // preview box. Everything the card computes hangs off it -- the corner
    // radius, the icon sizes, the cover's share of the row, and every "is
    // there room for another line" threshold -- so a preview laid out at some
    // other size shows a card the home screen will never draw. The card is
    // built at the real dp size and the *result* is scaled down to fit here,
    // which is how a launcher previews one too.
    val (cellWidthDp, cellHeightDp) = remember(tick) { VoidPulseWidget.cellSizeDp(context) }

    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        // Never enlarged: a small widget shown bigger than it is would misread
        // just as badly in the other direction.
        val scale = (maxWidth.value / cellWidthDp.toFloat()).coerceAtMost(1f)
        val shownWidth = (cellWidthDp * scale).dp
        val shownHeight = (cellHeightDp * scale).dp

        LaunchedEffect(tick, cellWidthDp, cellHeightDp) {
            views = runCatching {
                VoidPulseWidget.preview(context, cellWidthDp, cellHeightDp)
            }.getOrNull()
        }

        Box(
            Modifier
                .size(shownWidth, shownHeight)
                // A fixed, small radius rather than the app's shape: rounding
                // the backdrop by the app's own corner slider clipped the card
                // inside it, and the card's corners are one of the things being
                // previewed.
                .clip(RoundedCornerShape(6.dp))
                .checkerboard(p.bg3, p.bg2),
        ) {
            AndroidView(
                factory = { FrameLayout(it) },
                update = { frame ->
                    frame.removeAllViews()
                    val rv = views ?: return@AndroidView
                    runCatching {
                        val child = rv.apply(frame.context, frame)
                        // Laid out at the home screen's own pixel size -- this
                        // is where the density comes in, and why the bitmaps
                        // the card paints are the ones it will really paint --
                        // then scaled as a whole, pivoting on the top-left so
                        // the card fills the box from its corner.
                        val density = frame.resources.displayMetrics.density
                        child.layoutParams = FrameLayout.LayoutParams(
                            (cellWidthDp * density).toInt().coerceAtLeast(1),
                            (cellHeightDp * density).toInt().coerceAtLeast(1),
                        )
                        child.pivotX = 0f
                        child.pivotY = 0f
                        child.scaleX = scale
                        child.scaleY = scale
                        frame.addView(child)
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}


/**
 * Transparency has to be visible against *something*; a flat panel behind the
 * card would make a 50% alpha look like a solid colour.
 */
private fun Modifier.checkerboard(a: Color, b: Color): Modifier = drawBehind {
    val square = 14.dp.toPx()
    drawRect(a)
    var y = 0f
    var row = 0
    while (y < size.height) {
        var x = if (row % 2 == 0) 0f else square
        while (x < size.width) {
            drawRect(
                color = b,
                topLeft = Offset(x, y),
                size = Size(
                    minOf(square, size.width - x),
                    minOf(square, size.height - y),
                ),
            )
            x += square * 2
        }
        y += square
        row++
    }
}
