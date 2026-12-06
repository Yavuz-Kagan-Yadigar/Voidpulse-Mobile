package org.voidpulse.ui

import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Everything the desktop SETTINGS popup holds (settings_popup.py), grouped the
 * same way so the panel reads the same: OVERLAY, VIEW, AUDIO INFO,
 * VISUALIZATION, FETCH, PLAYBACK.
 *
 * A singleton for the same reason [org.voidpulse.audio.DspSettings] is one --
 * the playback service and the UI share a process, and these are read from
 * both. Persisted by [org.voidpulse.data.SettingsStore].
 */
object UiSettings {

    /**
     * The desktop's three view modes: `classic`, `gallery_z`, `gallery_s`
     * (settings_popup.py's `view_mode_changed`). The two gallery modes differ
     * only in how cards are ordered across a row.
     */
    enum class Layout { LIST, GALLERY, GALLERY_SNAKE }
    enum class ThemeMode { DARK, LIGHT, SYSTEM }

    /** Cover treatment: none, the artwork itself, or recoloured to the accent. */
    enum class CoverMode { OFF, COVER, ACCENT }

    // ── LAYOUT ───────────────────────────────────────────────────────────────
    /**
     * Where the user dragged the seams, in dp.
     *
     * The desktop saves its `QSplitter` sizes with the rest of the config
     * (main_window.py:2145) and restores them on launch. These were
     * `rememberSaveable` locals, which survives a rotation and nothing else:
     * every cold start put the panes back at the defaults.
     */
    val sidebarWidth = MutableStateFlow(230f)
    val dockWidth = MutableStateFlow(330f)

    /**
     * The same two panes, sized for a portrait screen, in dp.
     *
     * A tall narrow screen cannot give a sidebar and a dock a *column* each and
     * still leave a library between them, so upright the two fold into bands
     * instead -- the dock across the top, the sidebar across the bottom. They
     * are separate numbers from the widths on purpose: the same pane wants a
     * very different size as a 230 dp column and as a 300 dp band, and sharing
     * one figure meant every rotation resized both panes to something nobody
     * had chosen.
     */
    val sidebarHeight = MutableStateFlow(UNSET_BAND)
    val dockHeight = MutableStateFlow(UNSET_BAND)

    /**
     * "Never dragged", so the shell can size a band against the screen.
     *
     * A fixed dp default cannot serve both ends of the range: 190 dp is a fifth
     * of a phone's height and a *twelfth* of the test tablet's, which runs a
     * 1920 px panel at a 139 dpi override and is therefore some 2200 dp tall --
     * measured there, the sidebar band came up too short to show a single
     * playlist. So the first size is a fraction of the height the shell
     * actually has, and this sentinel is how it knows the user has not chosen
     * one yet. Zero could not be the sentinel: zero is a band the user dragged
     * shut, which has to survive a restart.
     */
    const val UNSET_BAND = -1f

    /**
     * How the dock divides between lyrics and queue -- top to bottom in
     * landscape, left to right in portrait, and the same number either way.
     */
    val lyricsWeight = MutableStateFlow(1.4f)

    // ── BROWSING ─────────────────────────────────────────────────────────────
    /**
     * Sort column and direction, and which playlist is open.
     *
     * The desktop remembers all three; here they lived in the view model and
     * died with the process, so every launch reset you to Title-ascending on
     * the whole library no matter what you were looking at.
     */
    val sortKey = MutableStateFlow(SortKey.TITLE)
    val sortAsc = MutableStateFlow(true)
    val selectedPlaylist = MutableStateFlow<Long?>(null)

    // ── VIEW ─────────────────────────────────────────────────────────────────
    val layout = MutableStateFlow(Layout.LIST)
    /** Row height in the list, in dp. Desktop calls it "List size". */
    val listSize = MutableStateFlow(44)
    /**
     * List-view column widths as fractions of the table width.
     *
     * The desktop's table has draggable dividers and remembers where you put
     * them (`col_widths_changed`, views.py:693); these are its defaults, in the
     * same order: Length, Title, Artist, Album, Sample Rate, Bit Depth, Type.
     */
    val columnRatios = MutableStateFlow(
        listOf(72f, 260f, 180f, 180f, 92f, 82f, 62f).map { it / 928f }
    )

    /** Cell height in the gallery, in dp. */
    val gallerySize = MutableStateFlow(130)
    val themeMode = MutableStateFlow(ThemeMode.DARK)
    val coverMode = MutableStateFlow(CoverMode.COVER)
    /** Accent colour as ARGB; drives the whole palette and the cover tint. */
    val accentArgb = MutableStateFlow(0xFFE03030.toInt())

    // Gallery text rows, the three hand-editable flags in config.json.
    /**
     * Whether the right dock's two panels are up.
     *
     * The desktop saves these with the rest of its config
     * (`lyrics_panel_open` / `queue_panel_open`, main_window.py:2161); they
     * were session-only here, so the layout reset on every launch.
     */
    val lyricsPanelOpen = MutableStateFlow(true)
    val queuePanelOpen = MutableStateFlow(true)

    /**
     * Height of the transport bar's visualiser area, in dp.
     *
     * Dragged by the seam above the bar, and persisted: the desktop's control
     * bar is a `QSplitter` pane like the others, so where you leave it is where
     * it should be next launch. The visualiser fills whatever this is, which is
     * the point of being able to drag it -- the spectrum is the reason to make
     * the bar tall.
     */
    val controlBarHeight = MutableStateFlow(96)

    val showArtistOnGallery = MutableStateFlow(true)
    val showAlbumsOnGallery = MutableStateFlow(true)
    val showFileInfoOnGallery = MutableStateFlow(true)

    // ── OVERLAY (OLED blackout) ──────────────────────────────────────────────
    val overlayViz = MutableStateFlow(false)
    val overlayLyrics = MutableStateFlow(false)
    val overlayClock = MutableStateFlow(true)
    /** 50-200%, matching the desktop slider. */
    val overlayScale = MutableStateFlow(100)
    val overlayAutoTimeout = MutableStateFlow(false)
    /** Seconds of inactivity before the overlay takes over. */
    val overlayTimeoutSec = MutableStateFlow(60)

    // ── PLAYBACK ─────────────────────────────────────────────────────────────
    val crossfadeMs = MutableStateFlow(0)
    val fadeMs = MutableStateFlow(0)

    /**
     * Whether the two volume ramps are available at all.
     *
     * They are not, with Hi-Res Output on, and the reason is the device's one
     * clock. A crossfade has two streams open at once, each asking the device
     * to run at its own file's rate; the fade's own ramp is the other half of
     * it -- a `setVolume` below unity is the one thing on this path that stops
     * the samples being the file's own. Both were measured tearing streams
     * down mid-track: the hand-over reconfigures the device, the stream that
     * was playing comes back disconnected, and what the user sees is a
     * transition that never happens, a couple of retries and a skipped track.
     *
     * So the switch owns them rather than fighting them. The stored values are
     * left alone -- turning Hi-Res Output back off restores whatever the user
     * had chosen -- and everything that acts on them reads the two functions
     * below instead of the flows.
     */
    val fadesLocked: Boolean get() = bitPerfectOutput.value

    /** Crossfade actually in effect; 0 whenever [fadesLocked]. */
    fun crossfadeMsInEffect(): Int = if (fadesLocked) 0 else crossfadeMs.value

    /** Fade actually in effect; 0 whenever [fadesLocked]. */
    fun fadeMsInEffect(): Int = if (fadesLocked) 0 else fadeMs.value
    /** Minutes; 0 is off. */
    val sleepTimerMin = MutableStateFlow(0)
    val volumePercent = MutableStateFlow(80)

    /**
     * The slider position as a gain the ear agrees with.
     *
     * A slider that sets amplitude directly is unusable: half way down is
     * −6 dB, which barely sounds quieter, and the whole useful range crowds
     * into the bottom tenth. It matters more than usual here, because on a USB
     * DAC Android reports the output as fixed-volume -- the system slider and
     * the volume keys do nothing at all, so this is the only control there is.
     *
     * Cubic is the usual approximation of the perceptual curve: half way is
     * −18 dB, a quarter is −36 dB, and 0 is silence.
     */
    fun volumeGain(percent: Int = volumePercent.value): Float {
        val p = (percent / 100f).coerceIn(0f, 1f)
        return p * p * p
    }

    /**
     * Ask the output for the file's own rate when the device supports it.
     *
     * The desktop's "Adaptive Sample Rate": with it off the output stays at
     * whatever the device defaults to and everything is resampled to that;
     * with it on the stream is opened at a rate the device declares and soxr
     * covers only the remaining difference.
     */
    val adaptiveSampleRate = MutableStateFlow(false)

    /**
     * Bit-perfect output: AAudio EXCLUSIVE + MMAP instead of an AudioTrack.
     *
     * The port's stated audio goal (see the plan's Phase 0) in one switch. An
     * exclusive stream is not mixed by AudioFlinger, which is where the OEM's
     * output-mix post-processing lives -- Dolby Atmos and SoundAlive on the
     * Samsung test device. It also turns *our* processing off: an equaliser of
     * our own in the path is no more bit-perfect than Dolby's, so the chain is
     * reduced to the analyser tap, which only reads.
     *
     * Off by default. It is a real trade: the EQ, the limiter, the stereo
     * expander and the balance control all stop applying, and on a device with
     * no exclusive path it cannot deliver what it promises -- see
     * [requireExclusiveOutput].
     */
    val bitPerfectOutput = MutableStateFlow(false)

    /**
     * Whether Hi-Res Output may ask for an EXCLUSIVE (MMAP) stream.
     *
     * On by default, since that is what the mode always did. An exclusive
     * stream is the one way to leave the mixer out of the path, and its price
     * is a callback every ~2 ms for the whole track -- the CPU never gets to
     * sleep. Off opens a shared stream that moves in ~20 ms bursts: the rate
     * still follows the file, the battery lasts noticeably longer.
     */
    val exclusiveOutput = MutableStateFlow(true)

    /**
     * Whether exclusive also covers files whose rate the exclusive endpoint
     * does not run, by converting them to its rate with soxr first.
     *
     * Off by default. Exclusive endpoints are fixed-rate (48 kHz on the device
     * this was measured on); without this a 44.1 kHz file plays shared, at its
     * own rate, untouched. With it the file is resampled -- by our own VHQ
     * soxr, never by AAudio's built-in converter, which an exclusive stream
     * opened at another rate silently falls back to -- in exchange for
     * exclusive's ~2 ms callbacks and mixer bypass.
     */
    val exclusiveConvert = MutableStateFlow(false)

    /**
     * Whether bit-perfect mode also switches *our own* DSP off.
     *
     * Two different wishes hide behind one switch. One is "nothing may touch
     * these samples", which means our equaliser has to go too -- an EQ of ours
     * in the path is no more bit-perfect than Dolby's. The other is "keep the
     * system out of it, but I still want my own tone controls": the rate is
     * still set exactly, the platform's effects are still bypassed, and the
     * only processing left is the one the listener asked for.
     *
     * Default on, because it is what the bit-perfect switch has always meant
     * here and turning it off is a deliberate loosening.
     */
    val disableDsp = MutableStateFlow(true)

    /*
     * A second thing this switch decides, worth knowing before turning it on:
     * it is also what lets the player set the *output device's* sample rate,
     * so the file's rate reaches the hardware untouched. On the Samsung build
     * this was developed against, that mechanism
     * (`setPreferredMixerAttributes`) intermittently takes the system audio
     * server down -- measured, with the restart counter climbing past 130 and
     * playback interrupted each time. With the switch off, soxr converts into
     * whatever rate the output is already running, which is one conversion by
     * us instead of none, and no restarts.
     */



    /**
     * Preferred output, by `AudioDeviceInfo.id`, or 0 for "let the system
     * route it".
     *
     * The desktop picks an ALSA device from a combo box (settings_popup.py's
     * `output_device_changed`); the Android counterpart is asking the player to
     * prefer one of the outputs `AudioManager` reports. Ids are not stable
     * across reboots or replugs, so the *type* is stored alongside and used to
     * re-find the device -- an id alone would silently stop matching.
     */
    val outputDeviceId = MutableStateFlow(0)
    val outputDeviceType = MutableStateFlow(0)

    // ── LIBRARY ──────────────────────────────────────────────────────────────
    /**
     * Absolute path of the folder the library is read from, blank until the
     * user picks one.
     *
     * MediaStore indexes every audio file on the device, notification blips and
     * WhatsApp voice notes included, and there is no flag that separates music
     * from those reliably (`IS_MUSIC` is set on plenty of them). What the user
     * calls their library is a folder, so that is what is asked for and every
     * scan is filtered to it.
     */
    val musicRoot = MutableStateFlow("")

    // ── FETCH ────────────────────────────────────────────────────────────────
    val autoLyrics = MutableStateFlow(true)
    val lastFmApiKey = MutableStateFlow("")
}
