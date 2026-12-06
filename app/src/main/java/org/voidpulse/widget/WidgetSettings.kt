package org.voidpulse.widget

import android.content.Context
import android.content.res.Configuration
import kotlinx.coroutines.flow.MutableStateFlow
import org.voidpulse.data.SettingsStore
import androidx.compose.ui.graphics.toArgb
import org.voidpulse.ui.UiSettings
import org.voidpulse.ui.theme.DarkPalette
import org.voidpulse.ui.theme.LightPalette
import org.voidpulse.ui.theme.VoidPalette

/**
 * The widget's own settings, edited from the hidden WIDGET block in the
 * settings sheet and persisted with everything else by [SettingsStore].
 *
 * Separate flows from [UiSettings]'s gallery switches on purpose: the same
 * three questions (artist? album? file info?) get asked of the widget, but a
 * widget three centimetres tall and a gallery card are not the same surface,
 * and tying them together would mean turning album names off on the home
 * screen also turned them off in the library.
 */
object WidgetSettings {

    /** Where the text sits when it has room to spare. */
    enum class TextAlign { START, CENTER, END }

    /** Card opacity, 0 fully transparent to 100 solid. */
    val bgOpacity = MutableStateFlow(88)

    /**
     * The widget's own corner radius, in the same 0-100 the app's slider uses.
     *
     * Separate from [VoidRadius] on purpose: the home screen is not the app.
     * Launchers round their own cells, wallpapers differ, and the shape that
     * suits a phone's home screen is not the one that suits a list row.
     */
    val cornerPercent = MutableStateFlow(30)

    val textAlign = MutableStateFlow(TextAlign.START)

    /**
     * How far the content keeps from the card's edge, in dp.
     *
     * The corner allowance is added on top of this at draw time -- a strongly
     * rounded card curves into its own content -- so this is the flat part of
     * the inset, and the only part worth a slider.
     *
     * Goes negative on purpose: the launcher adds its own margin around every
     * widget and there is no way to decline it, so the only lever left is to
     * pull our content back out towards the card's edge.
     */
    val outerPadding = MutableStateFlow(8)

    /**
     * The spectrum, behind everything, off by default.
     *
     * Off because it is the only thing here that costs power while the screen
     * is on and the app is not: a home-screen widget cannot animate, so it has
     * to be pushed a new bitmap several times a second to move at all.
     */
    val showViz = MutableStateFlow(false)

    /** Transport icon size in dp; the play button is drawn a third larger. */
    val buttonSize = MutableStateFlow(24)

    /** Title size in sp. */
    val titleSize = MutableStateFlow(15)

    /**
     * Size of the three lines under the title, in sp.
     *
     * One slider rather than three: they are a hierarchy, not independent
     * choices, so the album sits a point under the artist and the format line
     * a point under that -- which is what [org.voidpulse.ui.TrackGallery] does
     * with its own card text.
     */
    val bodySize = MutableStateFlow(12)

    /** Artwork treatment, the same three the library offers. */
    val coverMode = MutableStateFlow(UiSettings.CoverMode.COVER)

    /** Blow the artwork up behind the whole card instead of beside the text. */
    val coverAsBackground = MutableStateFlow(false)

    /**
     * How hard the background artwork is pushed towards the theme's own
     * background colour. Without it, white-hot covers eat the text.
     */
    val coverDim = MutableStateFlow(55)

    val showTitle = MutableStateFlow(true)
    val showArtist = MutableStateFlow(true)
    val showAlbum = MutableStateFlow(true)
    val showFileInfo = MutableStateFlow(true)
    val showShuffle = MutableStateFlow(true)

    /**
     * One line of synced lyrics, above the seek bar.
     *
     * Off by default for the same reason the bar is: keeping it honest costs a
     * tick a second while playing, and it only says anything at all for files
     * that carry timestamped words.
     */
    val showLyric = MutableStateFlow(false)

    /**
     * The seek bar, off by default.
     *
     * It is the one part of the widget that costs something to keep honest: a
     * bar that moves needs a tick a second while playing, where everything
     * else here is drawn on an event and then forgotten.
     */
    val showProgress = MutableStateFlow(false)
    val showRepeat = MutableStateFlow(true)
}

/**
 * Everything a redraw needs, resolved once per update.
 *
 * A snapshot rather than the flows themselves because the widget is also drawn
 * in a process that never opened the UI -- after a reboot the launcher asks for
 * an update and nothing has run [SettingsStore.start], so the live flows are
 * all at their defaults. [read] handles both cases.
 */
data class WidgetConfig(
    val palette: VoidPalette,
    val darkTheme: Boolean,
    val accent: Int,
    val cornerPercent: Int,
    val bgOpacity: Int,
    val textAlign: WidgetSettings.TextAlign,
    val outerPadding: Int,
    val showViz: Boolean,
    /** The app's visualiser style and brightness; the widget follows them. */
    val vizStyle: org.voidpulse.audio.DspSettings.VizStyle,
    val vizBrightness: Float,
    val titleSize: Int,
    val bodySize: Int,
    val buttonSize: Int,
    val coverMode: UiSettings.CoverMode,
    val coverAsBackground: Boolean,
    val coverDim: Int,
    val showTitle: Boolean,
    val showArtist: Boolean,
    val showAlbum: Boolean,
    val showFileInfo: Boolean,
    val showShuffle: Boolean,
    val showRepeat: Boolean,
    val showProgress: Boolean,
    val showLyric: Boolean,
) {
    companion object {

        suspend fun read(context: Context): WidgetConfig {
            // With the app running the live flows are the truth: a DataStore
            // write lands asynchronously, so reading the file straight after a
            // slider move would draw the previous value.
            return if (SettingsStore.loaded.value) fromLiveSettings(context)
            else fromStore(context)
        }

        private fun fromLiveSettings(context: Context): WidgetConfig {
            val dark = isDark(context, UiSettings.themeMode.value)
            return WidgetConfig(
                palette = if (dark) DarkPalette else LightPalette,
                darkTheme = dark,
                accent = accentFor(
                    context, UiSettings.themeMode.value, UiSettings.accentArgb.value,
                ),
                cornerPercent = WidgetSettings.cornerPercent.value,
                bgOpacity = WidgetSettings.bgOpacity.value,
                textAlign = WidgetSettings.textAlign.value,
                outerPadding = WidgetSettings.outerPadding.value,
                showViz = WidgetSettings.showViz.value,
                vizStyle = org.voidpulse.audio.DspSettings.vizStyle.value,
                vizBrightness = org.voidpulse.audio.DspSettings.vizBrightness.value,
                titleSize = WidgetSettings.titleSize.value,
                bodySize = WidgetSettings.bodySize.value,
                buttonSize = WidgetSettings.buttonSize.value,
                coverMode = WidgetSettings.coverMode.value,
                coverAsBackground = WidgetSettings.coverAsBackground.value,
                coverDim = WidgetSettings.coverDim.value,
                showTitle = WidgetSettings.showTitle.value,
                showArtist = WidgetSettings.showArtist.value,
                showAlbum = WidgetSettings.showAlbum.value,
                showFileInfo = WidgetSettings.showFileInfo.value,
                showShuffle = WidgetSettings.showShuffle.value,
                showRepeat = WidgetSettings.showRepeat.value,
                showProgress = WidgetSettings.showProgress.value,
                showLyric = WidgetSettings.showLyric.value,
            )
        }

        private suspend fun fromStore(context: Context): WidgetConfig {
            val p = SettingsStore.rawPrefs(context)
            val mode = p[SettingsStore.Keys.themeMode]
                ?.let { runCatching { UiSettings.ThemeMode.valueOf(it) }.getOrNull() }
                ?: UiSettings.ThemeMode.DARK
            val dark = isDark(context, mode)
            return WidgetConfig(
                palette = if (dark) DarkPalette else LightPalette,
                darkTheme = dark,
                accent = accentFor(
                    context, mode,
                    p[SettingsStore.Keys.accent] ?: UiSettings.accentArgb.value,
                ),
                cornerPercent = p[SettingsStore.Keys.widgetCorners]
                    ?: WidgetSettings.cornerPercent.value,
                bgOpacity = p[SettingsStore.Keys.widgetOpacity]
                    ?: WidgetSettings.bgOpacity.value,
                textAlign = p[SettingsStore.Keys.widgetTextAlign]
                    ?.let { runCatching { WidgetSettings.TextAlign.valueOf(it) }.getOrNull() }
                    ?: WidgetSettings.textAlign.value,
                outerPadding = p[SettingsStore.Keys.widgetPadding]
                    ?: WidgetSettings.outerPadding.value,
                showViz = p[SettingsStore.Keys.widgetViz]
                    ?: WidgetSettings.showViz.value,
                vizStyle = p[SettingsStore.Keys.vizStyle]
                    ?.let {
                        runCatching {
                            org.voidpulse.audio.DspSettings.VizStyle.valueOf(it)
                        }.getOrNull()
                    }
                    ?: org.voidpulse.audio.DspSettings.vizStyle.value,
                vizBrightness = p[SettingsStore.Keys.vizBrightness]
                    ?: org.voidpulse.audio.DspSettings.vizBrightness.value,
                titleSize = p[SettingsStore.Keys.widgetTitleSize]
                    ?: WidgetSettings.titleSize.value,
                bodySize = p[SettingsStore.Keys.widgetBodySize]
                    ?: WidgetSettings.bodySize.value,
                buttonSize = p[SettingsStore.Keys.widgetButtonSize]
                    ?: WidgetSettings.buttonSize.value,
                coverMode = p[SettingsStore.Keys.widgetCoverMode]
                    ?.let { runCatching { UiSettings.CoverMode.valueOf(it) }.getOrNull() }
                    ?: WidgetSettings.coverMode.value,
                coverAsBackground = p[SettingsStore.Keys.widgetCoverBg]
                    ?: WidgetSettings.coverAsBackground.value,
                coverDim = p[SettingsStore.Keys.widgetCoverDim]
                    ?: WidgetSettings.coverDim.value,
                showTitle = p[SettingsStore.Keys.widgetShowTitle]
                    ?: WidgetSettings.showTitle.value,
                showArtist = p[SettingsStore.Keys.widgetShowArtist]
                    ?: WidgetSettings.showArtist.value,
                showAlbum = p[SettingsStore.Keys.widgetShowAlbum]
                    ?: WidgetSettings.showAlbum.value,
                showFileInfo = p[SettingsStore.Keys.widgetShowInfo]
                    ?: WidgetSettings.showFileInfo.value,
                showShuffle = p[SettingsStore.Keys.widgetShowShuffle]
                    ?: WidgetSettings.showShuffle.value,
                showRepeat = p[SettingsStore.Keys.widgetShowRepeat]
                    ?: WidgetSettings.showRepeat.value,
                showProgress = p[SettingsStore.Keys.widgetShowProgress]
                    ?: WidgetSettings.showProgress.value,
                showLyric = p[SettingsStore.Keys.widgetShowLyric]
                    ?: WidgetSettings.showLyric.value,
            )
        }

        private fun isDark(context: Context, mode: UiSettings.ThemeMode): Boolean = when (mode) {
            UiSettings.ThemeMode.DARK -> true
            UiSettings.ThemeMode.LIGHT -> false
            UiSettings.ThemeMode.SYSTEM ->
                (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                    Configuration.UI_MODE_NIGHT_YES
        }

        /**
         * In system mode the widget takes the accent from the same place the
         * app does -- the wallpaper, through
         * [org.voidpulse.ui.theme.SystemAccent] -- so the card on the home
         * screen and the app behind it are never a different colour. It used
         * to read `system_accent1_*` directly, which on most ROMs is the AOSP
         * default rather than anything to do with this device's wallpaper.
         */
        private fun accentFor(context: Context, mode: UiSettings.ThemeMode, saved: Int): Int {
            if (mode != UiSettings.ThemeMode.SYSTEM) return saved
            val dark = isDark(context, mode)
            org.voidpulse.ui.theme.SystemAccent.of(context, dark)?.let { return it.toArgb() }
            if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S) return saved
            val res = if (dark) android.R.color.system_accent1_200
            else android.R.color.system_accent1_600
            return runCatching { context.getColor(res) }.getOrDefault(saved)
        }
    }
}
