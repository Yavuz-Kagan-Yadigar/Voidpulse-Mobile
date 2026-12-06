package org.voidpulse.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.voidpulse.audio.DspSettings
import org.voidpulse.audio.EqProfiles
import org.voidpulse.dsp.EqBand
import org.voidpulse.net.MetadataSources
import org.voidpulse.ui.Playlist
import org.voidpulse.ui.UiSettings
import org.voidpulse.ui.theme.VoidRadius
import org.voidpulse.widget.VoidPulseWidget
import org.voidpulse.widget.WidgetSettings

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore("voidpulse")

/**
 * Persists everything the desktop keeps in `~/.config/voidpulse/config.json`.
 *
 * Same idea, different mechanism: DataStore instead of a hand-edited JSON file,
 * because on Android there is no config directory a user would open. The set of
 * keys mirrors `_save_config` (main_window.py:2145) so nothing silently stops
 * being remembered.
 *
 * Loading is one-shot at startup; saving is a collector per setting, so a
 * slider drag writes as it moves rather than needing an explicit save.
 */
object SettingsStore {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Internal, not private: [org.voidpulse.widget.WidgetConfig] reads a
     * handful of these directly. The widget is drawn in processes that never
     * ran [start] -- after a reboot the launcher asks for an update and the
     * live settings objects are all still at their defaults -- so it needs the
     * file itself, and the keys have to be nameable to read it.
     */
    internal object Keys {
        val layout = stringPreferencesKey("layout")
        val columnRatios = stringPreferencesKey("column_ratios")
        val outputDeviceId = intPreferencesKey("output_device_id")
        val outputDeviceType = intPreferencesKey("output_device_type")
        val listSize = intPreferencesKey("list_size")
        val gallerySize = intPreferencesKey("gallery_size")
        val controlBarHeight = intPreferencesKey("control_bar_height")
        val themeMode = stringPreferencesKey("theme_mode")
        val coverMode = stringPreferencesKey("cover_mode")
        val accent = intPreferencesKey("accent")
        val corners = intPreferencesKey("corners")
        val showArtist = booleanPreferencesKey("show_artist")
        val showAlbums = booleanPreferencesKey("show_albums")
        val showInfo = booleanPreferencesKey("show_info")

        val overlayViz = booleanPreferencesKey("overlay_viz")
        val overlayLyrics = booleanPreferencesKey("overlay_lyrics")
        val overlayClock = booleanPreferencesKey("overlay_clock")
        val overlayScale = intPreferencesKey("overlay_scale")
        val overlayAuto = booleanPreferencesKey("overlay_auto")
        val overlayTimeout = intPreferencesKey("overlay_timeout")

        val crossfade = intPreferencesKey("crossfade_ms")
        val fade = intPreferencesKey("fade_ms")
        val sleepTimer = intPreferencesKey("sleep_min")
        val volume = intPreferencesKey("volume")

        val musicRoot = stringPreferencesKey("music_root")
        val autoLyrics = booleanPreferencesKey("auto_lyrics")
        val lastFm = stringPreferencesKey("lastfm_key")

        val eqEnabled = booleanPreferencesKey("eq_enabled")
        val eqBands = stringPreferencesKey("eq_bands")
        val preamp = stringPreferencesKey("preamp_db")
        val limiter = booleanPreferencesKey("limiter")
        val stereoOn = booleanPreferencesKey("stereo_on")
        val stereoWidth = intPreferencesKey("stereo_width")
        val loudnessNorm = booleanPreferencesKey("loudness_norm")
        val balance = intPreferencesKey("balance")

        val vizEnabled = booleanPreferencesKey("viz_enabled")
        val vizStyle = stringPreferencesKey("viz_style")
        val vizInertia = floatPreferencesKey("viz_inertia")
        val vizLog = booleanPreferencesKey("viz_log")
        val vizDelay = intPreferencesKey("viz_delay")
        val vizBrightness = floatPreferencesKey("viz_brightness")
        val vizBackgroundOpt = booleanPreferencesKey("viz_bck_opt")

        val playlists = stringPreferencesKey("playlists")
        val folders = stringPreferencesKey("folders")
        val queue = stringPreferencesKey("queue")
        val lyricsPanelOpen = booleanPreferencesKey("lyrics_panel_open")
        val queuePanelOpen = booleanPreferencesKey("queue_panel_open")
        val eqProfiles = stringPreferencesKey("eq_profiles")
        val eqProfileCurrent = stringPreferencesKey("eq_profile_current")
        val eqProfileDefault = stringPreferencesKey("eq_profile_default")

        val sidebarWidth = floatPreferencesKey("sidebar_width")
        val dockWidth = floatPreferencesKey("dock_width")
        val sidebarHeight = floatPreferencesKey("sidebar_height")
        val dockHeight = floatPreferencesKey("dock_height")
        val lyricsWeight = floatPreferencesKey("lyrics_weight")
        val sortKey = stringPreferencesKey("sort_key")
        val sortAsc = booleanPreferencesKey("sort_asc")
        val selectedPlaylist = longPreferencesKey("selected_playlist")
        val adaptiveRate = booleanPreferencesKey("adaptive_rate")
        val bitPerfect = booleanPreferencesKey("bit_perfect_output")
        val disableDsp = booleanPreferencesKey("bit_perfect_disable_dsp")
        val exclusive = booleanPreferencesKey("exclusive_output")
        val exclusiveConvert = booleanPreferencesKey("exclusive_convert")
        val mixerCaps = stringPreferencesKey("mixer_caps")
        val outputRate = stringPreferencesKey("output_rate_caps")
        val repeatMode = intPreferencesKey("repeat_mode")
        val shuffle = booleanPreferencesKey("shuffle")

        val widgetOpacity = intPreferencesKey("widget_opacity")
        val widgetCorners = intPreferencesKey("widget_corners")
        val widgetPadding = intPreferencesKey("widget_padding")
        val widgetViz = booleanPreferencesKey("widget_viz")
        val widgetTextAlign = stringPreferencesKey("widget_text_align")
        val widgetTitleSize = intPreferencesKey("widget_title_size")
        val widgetBodySize = intPreferencesKey("widget_body_size")
        val widgetButtonSize = intPreferencesKey("widget_button_size")
        val widgetCoverMode = stringPreferencesKey("widget_cover_mode")
        val widgetCoverBg = booleanPreferencesKey("widget_cover_bg")
        val widgetCoverDim = intPreferencesKey("widget_cover_dim")
        val widgetShowTitle = booleanPreferencesKey("widget_show_title")
        val widgetShowArtist = booleanPreferencesKey("widget_show_artist")
        val widgetShowAlbum = booleanPreferencesKey("widget_show_album")
        val widgetShowInfo = booleanPreferencesKey("widget_show_info")
        val widgetShowShuffle = booleanPreferencesKey("widget_show_shuffle")
        val widgetShowRepeat = booleanPreferencesKey("widget_show_repeat")
        val widgetShowProgress = booleanPreferencesKey("widget_show_progress")
        val widgetShowLyric = booleanPreferencesKey("widget_show_lyric")
    }

    /**
     * Flips once [start] has read the file into the settings objects.
     *
     * The widget uses it to decide where to read from: with the app running
     * the live flows are ahead of the file (a DataStore write lands
     * asynchronously, so redrawing straight after a slider move would use the
     * previous value), and without it they are meaningless.
     */
    private val loadedFlow = MutableStateFlow(false)
    val loaded: kotlinx.coroutines.flow.StateFlow<Boolean> = loadedFlow

    /** The stored preferences, for readers that cannot wait for [start]. */
    internal suspend fun rawPrefs(context: Context): Preferences =
        context.dataStore.data.first()

    private val playlistsFlow = MutableStateFlow<List<Playlist>>(emptyList())
    val playlists: kotlinx.coroutines.flow.StateFlow<List<Playlist>> = playlistsFlow

    /**
     * SAF tree URIs the user has added, the counterpart to the desktop's
     * `_known_paths` (main_window.py:66). A library refresh re-walks these, so
     * files outside MediaStore do not vanish on the next scan.
     */
    private val foldersFlow = MutableStateFlow<List<String>>(emptyList())
    val folders: kotlinx.coroutines.flow.StateFlow<List<String>> = foldersFlow

    /**
     * The play queue, by track id.
     *
     * The desktop saves the queue with the rest of its config and rebuilds it
     * on launch (main_window.py:2163, :2455); losing it on every restart makes
     * a queue something you cannot rely on.
     *
     * No position is stored alongside it, unlike the desktop's: here the queue
     * is what comes *next*, projected into the player after whatever is on
     * (MainViewModel.syncQueueBlock), so there is no index into it to keep.
     */
    private val queueFlow = MutableStateFlow<List<Long>>(emptyList())
    val queueIds: kotlinx.coroutines.flow.StateFlow<List<Long>> = queueFlow

    /**
     * Guards against a second load.
     *
     * Two entry points call this now -- the view model and the widget's
     * configuration activity, either of which can be the first thing to run in
     * the process -- and a second call would start a second set of collectors,
     * so every setting would be written twice.
     */
    @Volatile
    private var started = false

    /** Read persisted values into the live settings objects, then keep writing. */
    /**
     * Remember what the outputs said they can do, across process deaths.
     *
     * Written by [org.voidpulse.audio.PreferredMixer], which cannot reach a
     * DataStore from the audio thread and must not: the value is read back
     * during [start], long before any track configures.
     */
    /**
     * Read back what the outputs can do, before anything can ask.
     *
     * The rest of the store loads asynchronously, which is right for
     * everything it holds except this: the first track of a cold start
     * configures within a few hundred milliseconds, and if the output
     * capabilities have not landed by then the rate is planned as though the
     * device offered none -- measured as a 96 kHz file played at 48 kHz. It is
     * one small read of a file the process is about to read anyway, bounded so
     * a wedged DataStore cannot hold up the service.
     */
    fun primeOutputCaches(context: Context) {
        // Blocking, and measured to be worth it.
        //
        // Making it asynchronous was tried, to get the service's onCreate off
        // the main thread during a cold start -- three seconds of it, with the
        // media controller and the first composition queued behind. It bought
        // nothing: cold start to first audio stayed at seven to eleven
        // seconds, so the stall was never the thing holding playback up. And
        // it cost what the comment below always said it would: the first
        // tracks were planned before the device's mixer capabilities had been
        // restored, so `offeredRates` came back empty and the rate was
        // guessed. The audit went from no `SYSTEM` rows to two.
        //
        // The wait stays until something is found that actually explains the
        // cold start.
        kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withTimeoutOrNull(PRIME_TIMEOUT_MS) {
                val prefs = rawPrefs(context.applicationContext)
                val caps = prefs[Keys.mixerCaps]
                val rate = prefs[Keys.outputRate]
                caps?.let { org.voidpulse.audio.PreferredMixer.restore(it) }
                rate?.let { org.voidpulse.audio.OutputRatePolicy.restore(it) }
                android.util.Log.i(
                    "VoidPulseRate",
                    "primed output caches: mixer=${caps != null} rate=${rate ?: "none"}",
                )
            }
        }
    }

    /**
     * Long enough for a cold DataStore, short enough to be invisible.
     *
     * 250 ms was too tight: the first read of a fresh process regularly missed
     * it, nothing was restored, and the rate had to be guessed from the mixer
     * property -- the one case that can put the system's resampler back in the
     * path. A service's onCreate has seconds before anything complains and
     * this runs once per process.
     */
    private const val PRIME_TIMEOUT_MS = 1_500L

    fun putOutputRate(context: Context, blob: String) {
        scope.launch {
            runCatching { context.applicationContext.dataStore.edit { it[Keys.outputRate] = blob } }
        }
    }

    fun putMixerCaps(context: Context, blob: String) {
        scope.launch {
            runCatching { context.applicationContext.dataStore.edit { it[Keys.mixerCaps] = blob } }
        }
    }

    fun start(context: Context) {
        synchronized(this) {
            if (started) return
            started = true
        }
        scope.launch {
            val prefs = context.dataStore.data.first()

            prefs[Keys.layout]?.let { runCatching { UiSettings.layout.value = UiSettings.Layout.valueOf(it) } }
            prefs[Keys.outputDeviceId]?.let { UiSettings.outputDeviceId.value = it }
            prefs[Keys.adaptiveRate]?.let { UiSettings.adaptiveSampleRate.value = it }
            prefs[Keys.bitPerfect]?.let { UiSettings.bitPerfectOutput.value = it }
            prefs[Keys.disableDsp]?.let { UiSettings.disableDsp.value = it }
            prefs[Keys.exclusive]?.let { UiSettings.exclusiveOutput.value = it }
            prefs[Keys.exclusiveConvert]?.let { UiSettings.exclusiveConvert.value = it }
            prefs[Keys.mixerCaps]?.let { org.voidpulse.audio.PreferredMixer.restore(it) }
            prefs[Keys.outputRate]?.let { org.voidpulse.audio.OutputRatePolicy.restore(it) }
            prefs[Keys.sidebarWidth]?.let { UiSettings.sidebarWidth.value = it }
            prefs[Keys.dockWidth]?.let { UiSettings.dockWidth.value = it }
            prefs[Keys.sidebarHeight]?.let { UiSettings.sidebarHeight.value = it }
            prefs[Keys.dockHeight]?.let { UiSettings.dockHeight.value = it }
            prefs[Keys.lyricsWeight]?.let { UiSettings.lyricsWeight.value = it }
            prefs[Keys.sortKey]?.let {
                runCatching { UiSettings.sortKey.value = org.voidpulse.ui.SortKey.valueOf(it) }
            }
            prefs[Keys.sortAsc]?.let { UiSettings.sortAsc.value = it }
            prefs[Keys.outputDeviceType]?.let { UiSettings.outputDeviceType.value = it }
            prefs[Keys.columnRatios]?.let { raw ->
                runCatching {
                    val parsed = raw.split(',').map { it.toFloat() }
                    // A stored list from a different column count would lay the
                    // table out wrong, so it is ignored rather than patched.
                    if (parsed.size == UiSettings.columnRatios.value.size) {
                        UiSettings.columnRatios.value = parsed
                    }
                }
            }
            prefs[Keys.listSize]?.let { UiSettings.listSize.value = it }
            prefs[Keys.gallerySize]?.let { UiSettings.gallerySize.value = it }
            prefs[Keys.controlBarHeight]?.let { UiSettings.controlBarHeight.value = it }
            prefs[Keys.themeMode]?.let { runCatching { UiSettings.themeMode.value = UiSettings.ThemeMode.valueOf(it) } }
            prefs[Keys.coverMode]?.let { runCatching { UiSettings.coverMode.value = UiSettings.CoverMode.valueOf(it) } }
            prefs[Keys.accent]?.let { UiSettings.accentArgb.value = it }
            prefs[Keys.corners]?.let { VoidRadius.percent.value = it }
            prefs[Keys.showArtist]?.let { UiSettings.showArtistOnGallery.value = it }
            prefs[Keys.showAlbums]?.let { UiSettings.showAlbumsOnGallery.value = it }
            prefs[Keys.showInfo]?.let { UiSettings.showFileInfoOnGallery.value = it }

            prefs[Keys.overlayViz]?.let { UiSettings.overlayViz.value = it }
            prefs[Keys.overlayLyrics]?.let { UiSettings.overlayLyrics.value = it }
            prefs[Keys.overlayClock]?.let { UiSettings.overlayClock.value = it }
            prefs[Keys.overlayScale]?.let { UiSettings.overlayScale.value = it }
            prefs[Keys.overlayAuto]?.let { UiSettings.overlayAutoTimeout.value = it }
            prefs[Keys.overlayTimeout]?.let { UiSettings.overlayTimeoutSec.value = it }

            prefs[Keys.crossfade]?.let { UiSettings.crossfadeMs.value = it }
            prefs[Keys.fade]?.let { UiSettings.fadeMs.value = it }
            prefs[Keys.sleepTimer]?.let { UiSettings.sleepTimerMin.value = it }
            prefs[Keys.volume]?.let { UiSettings.volumePercent.value = it }

            prefs[Keys.musicRoot]?.let { UiSettings.musicRoot.value = it }
            prefs[Keys.autoLyrics]?.let { UiSettings.autoLyrics.value = it }
            prefs[Keys.lastFm]?.let {
                UiSettings.lastFmApiKey.value = it
                MetadataSources.lastFmApiKey = it
            }

            prefs[Keys.eqEnabled]?.let { DspSettings.eqEnabled.value = it }
            prefs[Keys.eqBands]?.let { json ->
                runCatching {
                    val arr = JSONArray(json)
                    DspSettings.bands.value = (0 until arr.length()).map { i ->
                        val o = arr.getJSONObject(i)
                        EqBand(o.getDouble("f"), o.getDouble("g"), o.getDouble("q"), o.getInt("t"))
                    }
                }
            }
            prefs[Keys.preamp]?.let { DspSettings.preampDb.value = it.toDoubleOrNull() ?: 0.0 }
            prefs[Keys.limiter]?.let { DspSettings.limiterEnabled.value = it }
            prefs[Keys.stereoOn]?.let { DspSettings.stereoEnabled.value = it }
            prefs[Keys.stereoWidth]?.let { DspSettings.stereoWidth.value = it }
            prefs[Keys.loudnessNorm]?.let { DspSettings.loudnessNorm.value = it }
            prefs[Keys.balance]?.let { DspSettings.balance.value = it }

            prefs[Keys.vizEnabled]?.let { DspSettings.vizEnabled.value = it }
            prefs[Keys.vizStyle]?.let {
                runCatching { DspSettings.vizStyle.value = DspSettings.VizStyle.valueOf(it) }
            }
            prefs[Keys.vizInertia]?.let { DspSettings.vizInertia.value = it }
            prefs[Keys.vizLog]?.let { DspSettings.vizLogScale.value = it }
            prefs[Keys.vizDelay]?.let { DspSettings.vizDelayMs.value = it }
            prefs[Keys.vizBrightness]?.let { DspSettings.vizBrightness.value = it }
            prefs[Keys.vizBackgroundOpt]?.let { DspSettings.vizBackgroundOpt.value = it }

            prefs[Keys.eqProfiles]?.let { json ->
                runCatching {
                    val arr = JSONArray(json)
                    EqProfiles.all.value = (0 until arr.length()).map { i ->
                        val o = arr.getJSONObject(i)
                        val bandsArr = o.getJSONArray("bands")
                        EqProfiles.Profile(
                            name = o.getString("name"),
                            preampDb = o.optDouble("preamp", 0.0),
                            bands = (0 until bandsArr.length()).map { k ->
                                val bo = bandsArr.getJSONObject(k)
                                EqBand(
                                    bo.getDouble("f"), bo.getDouble("g"),
                                    bo.getDouble("q"), bo.getInt("t"),
                                )
                            },
                        )
                    }
                }
            }
            prefs[Keys.eqProfileCurrent]?.let { EqProfiles.current.value = it }
            prefs[Keys.eqProfileDefault]?.let { name ->
                EqProfiles.defaultName.value = name
                // A default profile is only useful if it is actually applied at
                // launch, which is what "Set Default" means on the desktop.
                if (prefs[Keys.eqBands] == null) EqProfiles.load(name)
            }

            prefs[Keys.playlists]?.let { json ->
                runCatching {
                    val arr = JSONArray(json)
                    playlistsFlow.value = (0 until arr.length()).map { i ->
                        val o = arr.getJSONObject(i)
                        val ids = o.getJSONArray("tracks")
                        val extra = o.optJSONArray("extra")
                        Playlist(
                            id = o.getLong("id"),
                            label = o.getString("label"),
                            trackIds = (0 until ids.length()).map { ids.getLong(it) },
                            sourceUri = o.optString("source").ifBlank { null },
                            extraTrackIds = extra?.let { a ->
                                (0 until a.length()).map { a.getLong(it) }
                            }.orEmpty(),
                        )
                    }
                }
            }

            // After the playlists, and only if it still exists: a saved id
            // whose playlist has since been deleted would leave the library
            // showing an empty scope with no way back to it.
            prefs[Keys.selectedPlaylist]?.let { id ->
                if (id != 0L && playlistsFlow.value.any { it.id == id }) {
                    UiSettings.selectedPlaylist.value = id
                }
            }

            prefs[Keys.queue]?.let { raw ->
                runCatching {
                    queueFlow.value =
                        raw.split(',').filter { it.isNotBlank() }.map { it.toLong() }
                }
            }
                prefs[Keys.lyricsPanelOpen]?.let { UiSettings.lyricsPanelOpen.value = it }
            prefs[Keys.queuePanelOpen]?.let { UiSettings.queuePanelOpen.value = it }
            prefs[Keys.folders]?.let { json ->
                runCatching {
                    val arr = JSONArray(json)
                    foldersFlow.value = (0 until arr.length()).map { arr.getString(it) }
                }
            }

            // The repeat mode the user chose, which used to reset to OFF on
            // every launch: it is a setting, not player state, and the widget
            // now shows it on the home screen where a silent reset is visible.
            prefs[Keys.repeatMode]?.let {
                org.voidpulse.playback.PlaybackModes.userRepeat.value = it
            }
            prefs[Keys.shuffle]?.let {
                org.voidpulse.playback.PlaybackModes.shuffle.value = it
            }

            prefs[Keys.widgetOpacity]?.let { WidgetSettings.bgOpacity.value = it }
            prefs[Keys.widgetCorners]?.let { WidgetSettings.cornerPercent.value = it }
            prefs[Keys.widgetTextAlign]?.let {
                runCatching {
                    WidgetSettings.textAlign.value = WidgetSettings.TextAlign.valueOf(it)
                }
            }
            prefs[Keys.widgetPadding]?.let { WidgetSettings.outerPadding.value = it }
            prefs[Keys.widgetViz]?.let { WidgetSettings.showViz.value = it }
            prefs[Keys.widgetTitleSize]?.let { WidgetSettings.titleSize.value = it }
            prefs[Keys.widgetBodySize]?.let { WidgetSettings.bodySize.value = it }
            prefs[Keys.widgetButtonSize]?.let { WidgetSettings.buttonSize.value = it }
            prefs[Keys.widgetCoverMode]?.let {
                runCatching { WidgetSettings.coverMode.value = UiSettings.CoverMode.valueOf(it) }
            }
            prefs[Keys.widgetCoverBg]?.let { WidgetSettings.coverAsBackground.value = it }
            prefs[Keys.widgetCoverDim]?.let { WidgetSettings.coverDim.value = it }
            prefs[Keys.widgetShowTitle]?.let { WidgetSettings.showTitle.value = it }
            prefs[Keys.widgetShowArtist]?.let { WidgetSettings.showArtist.value = it }
            prefs[Keys.widgetShowAlbum]?.let { WidgetSettings.showAlbum.value = it }
            prefs[Keys.widgetShowInfo]?.let { WidgetSettings.showFileInfo.value = it }
            prefs[Keys.widgetShowShuffle]?.let { WidgetSettings.showShuffle.value = it }
            prefs[Keys.widgetShowRepeat]?.let { WidgetSettings.showRepeat.value = it }
            prefs[Keys.widgetShowProgress]?.let { WidgetSettings.showProgress.value = it }
            prefs[Keys.widgetShowLyric]?.let { WidgetSettings.showLyric.value = it }

            // Collectors first, `loaded` second. [observeAll] deliberately
            // skips each flow's first emission -- that is the value it just
            // read back, and writing it out again would be a round trip on
            // every launch. But a writer that waits for `loaded` and sets a
            // value straight away used to land in the gap between the two
            // lines, where its value *became* the first emission and was
            // skipped: the setting changed in memory, was never persisted, and
            // came back at the old value on the next launch. Measured with the
            // loopback rig, which does exactly that -- wait for the store,
            // set the output rate, restart the app -- and kept measuring the
            // previous configuration with nothing to show for it.
            observeAll(context)
            loadedFlow.value = true
            // Everything the widget draws with has just changed underneath it.
            VoidPulseWidget.refresh(context)
        }
    }

    fun setPlaylists(context: Context, lists: List<Playlist>) {
        playlistsFlow.value = lists
        scope.launch {
            val arr = JSONArray()
            lists.forEach { pl ->
                arr.put(
                    JSONObject()
                        .put("id", pl.id)
                        .put("label", pl.label)
                        .put("tracks", JSONArray(pl.trackIds))
                        .put("extra", JSONArray(pl.extraTrackIds))
                        .put("source", pl.sourceUri ?: "")
                )
            }
            context.dataStore.edit { it[Keys.playlists] = arr.toString() }
        }
    }

    fun setQueue(context: Context, ids: List<Long>) {
        if (ids == queueFlow.value) return
        queueFlow.value = ids
        scope.launch {
            context.dataStore.edit { it[Keys.queue] = ids.joinToString(",") }
        }
    }

    fun setFolders(context: Context, uris: List<String>) {
        foldersFlow.value = uris
        scope.launch {
            context.dataStore.edit { it[Keys.folders] = JSONArray(uris).toString() }
        }
    }

    /**
     * How long a setting has to hold still before it is written.
     *
     * Every one of the watchers below used to write on each emission, and a
     * good third of these settings are behind a slider or a splitter seam: a
     * drag moves the value once per frame, and a Preferences DataStore `edit`
     * is a serialise-and-fsync of the *whole* file. Dragging the sidebar seam
     * across a tablet therefore queued sixty full-file rewrites a second and
     * went on flushing them after the finger came up.
     *
     * A drag is one decision, so it is one write. Short enough that nothing a
     * user could do in the meantime reaches the store first, and the exposure
     * to a process death inside the window is the same exposure the write's own
     * asynchrony already carries.
     */
    private const val WRITE_SETTLE_MS = 350L

    @OptIn(kotlinx.coroutines.FlowPreview::class)
    private fun observeAll(context: Context) {
        fun <T> watch(flow: kotlinx.coroutines.flow.StateFlow<T>, write: (MutablePreferences, T) -> Unit) {
            scope.launch {
                // `drop(1)`: the first emission is what was just loaded, and
                // writing it back would be a no-op round trip on every launch.
                flow.drop(1)
                    .debounce(WRITE_SETTLE_MS)
                    .collect { value -> context.dataStore.edit { write(it, value) } }
            }
        }

        watch(UiSettings.layout) { p, v -> p[Keys.layout] = v.name }
        watch(UiSettings.adaptiveSampleRate) { p, v -> p[Keys.adaptiveRate] = v }
        watch(UiSettings.bitPerfectOutput) { p, v -> p[Keys.bitPerfect] = v }
        watch(UiSettings.disableDsp) { p, v -> p[Keys.disableDsp] = v }
        watch(UiSettings.exclusiveOutput) { p, v -> p[Keys.exclusive] = v }
        watch(UiSettings.exclusiveConvert) { p, v -> p[Keys.exclusiveConvert] = v }
        watch(UiSettings.sidebarWidth) { p, v -> p[Keys.sidebarWidth] = v }
        watch(UiSettings.dockWidth) { p, v -> p[Keys.dockWidth] = v }
        watch(UiSettings.sidebarHeight) { p, v -> p[Keys.sidebarHeight] = v }
        watch(UiSettings.dockHeight) { p, v -> p[Keys.dockHeight] = v }
        watch(UiSettings.lyricsWeight) { p, v -> p[Keys.lyricsWeight] = v }
        watch(UiSettings.sortKey) { p, v -> p[Keys.sortKey] = v.name }
        watch(UiSettings.sortAsc) { p, v -> p[Keys.sortAsc] = v }
        // 0 stands for "the whole library": DataStore has no nullable key, and
        // a playlist id is never 0.
        watch(UiSettings.selectedPlaylist) { p, v -> p[Keys.selectedPlaylist] = v ?: 0L }
        watch(UiSettings.columnRatios) { p, v -> p[Keys.columnRatios] = v.joinToString(",") }
        watch(UiSettings.lyricsPanelOpen) { p, v -> p[Keys.lyricsPanelOpen] = v }
        watch(UiSettings.queuePanelOpen) { p, v -> p[Keys.queuePanelOpen] = v }
        watch(UiSettings.outputDeviceId) { p, v -> p[Keys.outputDeviceId] = v }
        watch(UiSettings.outputDeviceType) { p, v -> p[Keys.outputDeviceType] = v }
        watch(UiSettings.listSize) { p, v -> p[Keys.listSize] = v }
        watch(UiSettings.gallerySize) { p, v -> p[Keys.gallerySize] = v }
        watch(UiSettings.controlBarHeight) { p, v -> p[Keys.controlBarHeight] = v }
        watch(UiSettings.themeMode) { p, v -> p[Keys.themeMode] = v.name }
        watch(UiSettings.coverMode) { p, v -> p[Keys.coverMode] = v.name }
        watch(UiSettings.accentArgb) { p, v -> p[Keys.accent] = v }
        watch(VoidRadius.percent) { p, v -> p[Keys.corners] = v }
        watch(UiSettings.showArtistOnGallery) { p, v -> p[Keys.showArtist] = v }
        watch(UiSettings.showAlbumsOnGallery) { p, v -> p[Keys.showAlbums] = v }
        watch(UiSettings.showFileInfoOnGallery) { p, v -> p[Keys.showInfo] = v }

        watch(UiSettings.overlayViz) { p, v -> p[Keys.overlayViz] = v }
        watch(UiSettings.overlayLyrics) { p, v -> p[Keys.overlayLyrics] = v }
        watch(UiSettings.overlayClock) { p, v -> p[Keys.overlayClock] = v }
        watch(UiSettings.overlayScale) { p, v -> p[Keys.overlayScale] = v }
        watch(UiSettings.overlayAutoTimeout) { p, v -> p[Keys.overlayAuto] = v }
        watch(UiSettings.overlayTimeoutSec) { p, v -> p[Keys.overlayTimeout] = v }

        watch(UiSettings.crossfadeMs) { p, v -> p[Keys.crossfade] = v }
        watch(UiSettings.fadeMs) { p, v -> p[Keys.fade] = v }
        watch(UiSettings.sleepTimerMin) { p, v -> p[Keys.sleepTimer] = v }
        watch(UiSettings.volumePercent) { p, v -> p[Keys.volume] = v }

        watch(UiSettings.musicRoot) { p, v -> p[Keys.musicRoot] = v }
        watch(UiSettings.autoLyrics) { p, v -> p[Keys.autoLyrics] = v }
        watch(UiSettings.lastFmApiKey) { p, v ->
            p[Keys.lastFm] = v
            MetadataSources.lastFmApiKey = v
        }

        watch(DspSettings.eqEnabled) { p, v -> p[Keys.eqEnabled] = v }
        watch(DspSettings.bands) { p, v ->
            val arr = JSONArray()
            v.forEach { b ->
                arr.put(
                    JSONObject().put("f", b.f0).put("g", b.gainDb).put("q", b.q).put("t", b.type)
                )
            }
            p[Keys.eqBands] = arr.toString()
        }
        watch(DspSettings.preampDb) { p, v -> p[Keys.preamp] = v.toString() }
        watch(DspSettings.limiterEnabled) { p, v -> p[Keys.limiter] = v }
        watch(DspSettings.stereoEnabled) { p, v -> p[Keys.stereoOn] = v }
        watch(DspSettings.stereoWidth) { p, v -> p[Keys.stereoWidth] = v }
        watch(DspSettings.loudnessNorm) { p, v -> p[Keys.loudnessNorm] = v }
        watch(DspSettings.balance) { p, v -> p[Keys.balance] = v }

        watch(DspSettings.vizEnabled) { p, v -> p[Keys.vizEnabled] = v }
        watch(DspSettings.vizStyle) { p, v -> p[Keys.vizStyle] = v.name }
        watch(DspSettings.vizInertia) { p, v -> p[Keys.vizInertia] = v }
        watch(DspSettings.vizLogScale) { p, v -> p[Keys.vizLog] = v }
        watch(DspSettings.vizDelayMs) { p, v -> p[Keys.vizDelay] = v }
        watch(DspSettings.vizBrightness) { p, v -> p[Keys.vizBrightness] = v }
        watch(DspSettings.vizBackgroundOpt) { p, v -> p[Keys.vizBackgroundOpt] = v }

        watch(EqProfiles.all) { p, v ->
            val arr = JSONArray()
            v.forEach { prof ->
                val bandsArr = JSONArray()
                prof.bands.forEach { b ->
                    bandsArr.put(
                        JSONObject().put("f", b.f0).put("g", b.gainDb)
                            .put("q", b.q).put("t", b.type)
                    )
                }
                arr.put(
                    JSONObject().put("name", prof.name)
                        .put("preamp", prof.preampDb).put("bands", bandsArr)
                )
            }
            p[Keys.eqProfiles] = arr.toString()
        }
        watch(org.voidpulse.playback.PlaybackModes.userRepeat) { p, v -> p[Keys.repeatMode] = v }
        watch(org.voidpulse.playback.PlaybackModes.shuffle) { p, v -> p[Keys.shuffle] = v }
        watch(WidgetSettings.bgOpacity) { p, v -> p[Keys.widgetOpacity] = v }
        watch(WidgetSettings.cornerPercent) { p, v -> p[Keys.widgetCorners] = v }
        watch(WidgetSettings.textAlign) { p, v -> p[Keys.widgetTextAlign] = v.name }
        watch(WidgetSettings.outerPadding) { p, v -> p[Keys.widgetPadding] = v }
        watch(WidgetSettings.showViz) { p, v -> p[Keys.widgetViz] = v }
        watch(WidgetSettings.titleSize) { p, v -> p[Keys.widgetTitleSize] = v }
        watch(WidgetSettings.bodySize) { p, v -> p[Keys.widgetBodySize] = v }
        watch(WidgetSettings.buttonSize) { p, v -> p[Keys.widgetButtonSize] = v }
        watch(WidgetSettings.coverMode) { p, v -> p[Keys.widgetCoverMode] = v.name }
        watch(WidgetSettings.coverAsBackground) { p, v -> p[Keys.widgetCoverBg] = v }
        watch(WidgetSettings.coverDim) { p, v -> p[Keys.widgetCoverDim] = v }
        watch(WidgetSettings.showTitle) { p, v -> p[Keys.widgetShowTitle] = v }
        watch(WidgetSettings.showArtist) { p, v -> p[Keys.widgetShowArtist] = v }
        watch(WidgetSettings.showAlbum) { p, v -> p[Keys.widgetShowAlbum] = v }
        watch(WidgetSettings.showFileInfo) { p, v -> p[Keys.widgetShowInfo] = v }
        watch(WidgetSettings.showShuffle) { p, v -> p[Keys.widgetShowShuffle] = v }
        watch(WidgetSettings.showRepeat) { p, v -> p[Keys.widgetShowRepeat] = v }
        watch(WidgetSettings.showProgress) { p, v -> p[Keys.widgetShowProgress] = v }
        watch(WidgetSettings.showLyric) { p, v -> p[Keys.widgetShowLyric] = v }

        watch(EqProfiles.current) { p, v -> p[Keys.eqProfileCurrent] = v }
        watch(EqProfiles.defaultName) { p, v -> p[Keys.eqProfileDefault] = v }
    }
}
