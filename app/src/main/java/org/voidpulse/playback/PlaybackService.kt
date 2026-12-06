package org.voidpulse.playback

import android.content.Intent
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.voidpulse.audio.DspAudioSink
import org.voidpulse.audio.DspChain
import org.voidpulse.audio.DspSettings
import org.voidpulse.audio.VoidPulseAudioOutputProvider
import org.voidpulse.widget.NowPlaying
import org.voidpulse.widget.TrackExtras
import org.voidpulse.widget.VoidPulseWidget

/**
 * Foreground playback service.
 *
 * This is the Android counterpart to `mpris.py`: where the desktop build hand-
 * rolled an MPRIS2 D-Bus interface (290 lines of introspection XML and manual
 * PropertiesChanged emission), MediaSession gives the notification, lock
 * screen, Bluetooth AVRCP and Android Auto surfaces for free.
 *
 * It also solves what the desktop never had to: on Android the process is
 * killed when the UI goes away unless playback runs in a started foreground
 * service.
 */
@UnstableApi
class PlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /**
     * One processing chain per player.
     *
     * There are two players so a crossfade can overlap them (see [Crossfader]),
     * and each needs its own filter state -- sharing one chain would run the
     * outgoing track's tail through delay lines the incoming track is also
     * writing to.
     *
     * Applied by [DspAudioSink], which wraps the real sink -- Media3 1.11's
     * own processor chain never configures processors handed to it.
     */
    private val chains = mutableListOf<DspChain>()

    /** chain[i] belongs to the player built in the same call. */
    private val chainOf = mutableMapOf<ExoPlayer, DspChain>()

    /**
     * The output provider of the most recently built player.
     *
     * Kept only so the settings screen can report what the device actually
     * granted -- "asked for an exclusive stream" and "got one" are different
     * claims, and on the test hardware they have not been the same one.
     */
    @Volatile
    var outputProvider: VoidPulseAudioOutputProvider? = null
        private set

    /** How hard [refreshOutputsUntilAnswered] tries, and how often. */
    private companion object {
        const val REFRESH_ATTEMPTS = 20
        const val REFRESH_INTERVAL_MS = 150L

        /** [Crossfader.watch]'s two rates: hunting for a boundary, and asleep. */
        const val POLL_ARMED_MS = 100L
        const val POLL_IDLE_MS = 1_000L

        /**
         * How early the next track's sample rate is asked for.
         *
         * Long enough for the device to finish reconfiguring before the next
         * stream opens -- the failure it exists to prevent was a stream opened
         * 30 ms after its grant and attached to the previous rate's thread --
         * and short enough that the outgoing track loses only its tail to the
         * reconfiguration. See [Crossfader.readyNextRate].
         */
        const val READY_RATE_LEAD_MS = 1_500L
    }

    /** What [reopenOutput] last armed the players for, so it runs once. */
    private var bitPerfectArmed = false

    /** The player the session currently points at, and its stand-in. */
    private lateinit var active: ExoPlayer
    private lateinit var idle: ExoPlayer
    private lateinit var crossfader: Crossfader

    /**
     * The fading facade in front of each player.
     *
     * The session is handed one of these rather than the ExoPlayer itself, so
     * that a play or a pause fades whoever asked for it -- the app, the
     * notification, the widget, a Bluetooth remote. The fade used to live in
     * the view model, which meant it only happened when the app's own transport
     * bar was the one being pressed.
     */
    private val facadeOf = mutableMapOf<ExoPlayer, FadingPlayer>()

    /**
     * The volume the user asked for, which is not the volume the player is at
     * while a fade is running. Every ramp here interpolates towards it.
     */
    @Volatile
    private var targetVolume = 1f

    /** [DUCK] while another app holds transient focus with ducking, else 1. */
    @Volatile
    private var duckGain = 1f

    /**
     * What the players are actually set to when no fade is running. Ramps
     * read it every tick, so a duck that lands mid-fade is kept instead of
     * being overwritten by the next step.
     */
    private val outVolume: Float get() = targetVolume * duckGain

    /** Apply [outVolume] now, unless a ramp is running and will pick it up. */
    private fun applyOutVolume() {
        if (crossfader.isFading || facadeOf[active]?.isRamping == true) return
        active.volume = outVolume
    }

    override fun onCreate() {
        super.onCreate()
        org.voidpulse.Boot.mark("service: onCreate")
        // Before any sink can ask for a rate: see BitPerfectOutput.exclusiveRateHint.
        org.voidpulse.audio.BitPerfectOutput.exclusiveRateHint =
            (getSystemService(android.content.Context.AUDIO_SERVICE) as? android.media.AudioManager)
                ?.getProperty(android.media.AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
                ?.toIntOrNull() ?: 0
        // The service can be the first thing in the process -- a widget tap
        // starts it without ever opening the UI -- and until this runs the DSP
        // chain, the repeat mode and shuffle are all at their defaults rather
        // than at what the user left them on. Guarded against a second call,
        // so the view model doing this too is free.
        org.voidpulse.data.SettingsStore.start(applicationContext)
        // Before the players exist, because the first one to configure asks
        // which rates the output can be opened at and the async load is not
        // reliably there yet.
        org.voidpulse.data.SettingsStore.primeOutputCaches(applicationContext)
        org.voidpulse.Boot.mark("service: caches primed")
        watchOutputDevices()
        active = buildPlayer()
        idle = buildPlayer()
        org.voidpulse.Boot.mark("service: players built")
        chainOf[idle]?.feedsSpectrum = false

        mediaSession = MediaSession.Builder(this, facadeOf.getValue(active)).build()
        crossfader = Crossfader()
        observeDspSettings()
        publishToWidget()
        restoreLastSession()
        watchPositionForWidget()
        org.voidpulse.Boot.mark("service: onCreate done")
    }

    /**
     * Feeds the home-screen widget.
     *
     * On both players, because the crossfade hands the session over mid-fade
     * (see [Crossfader]) -- a listener on whichever one was active at startup
     * would go quiet the first time a fade happened. Events from the player
     * that is *not* the session's are ignored: the outgoing track's tail is
     * not what the home screen should be naming.
     */
    private val widgetListener = object : androidx.media3.common.Player.Listener {
        override fun onEvents(
            player: androidx.media3.common.Player,
            events: androidx.media3.common.Player.Events,
        ) {
            // Against `active`, not the session's player: the session holds a
            // facade now, and the listener is on the ExoPlayer behind it.
            if (player !== active) return
            publishToWidget()
        }
    }

    /**
     * Put back what was playing when the process last died.
     *
     * Without this the widget's play button was inert from a cold home screen:
     * the service starts with an empty player, and only the view model knew
     * how to rebuild a queue -- so pressing play started a service that had
     * nothing to play, and nothing happened at all.
     *
     * Nothing is *started* here, exactly as the desktop restores its queue
     * without resuming (main_window.py:2455). The position is restored too,
     * because a play button that jumps back to the top of the track is not
     * where the user left off.
     */
    private fun restoreLastSession() {
        if (active.mediaItemCount > 0) return
        val snapshot = NowPlaying.load(this)
        if (!snapshot.hasTrack || snapshot.uri.isBlank()) return
        scope.launch {
            if (active.mediaItemCount > 0) return@launch
            val items = mutableListOf(mediaItemOf(snapshot))
            // Whatever was queued up next, resolved straight out of MediaStore
            // -- the library scan belongs to the UI, which may never run.
            val queued = runCatching {
                org.voidpulse.library.MediaStoreScanner(this@PlaybackService)
                    .byIds(org.voidpulse.data.SettingsStore.queueIds.value)
            }.getOrDefault(emptyList())
            queued.filter { it.id.toString() != snapshot.trackId.toString() }
                .forEach { items += mediaItemOf(it) }
            if (active.mediaItemCount > 0) return@launch
            active.setMediaItems(items, 0, snapshot.positionMs)
            active.prepare()
        }
    }

    private fun mediaItemOf(s: NowPlaying) = androidx.media3.common.MediaItem.Builder()
        .setMediaId(s.trackId.toString())
        .setUri(android.net.Uri.parse(s.uri))
        .setMediaMetadata(
            androidx.media3.common.MediaMetadata.Builder()
                .setTitle(s.title)
                .setArtist(s.artist)
                .setAlbumTitle(s.album)
                .setExtras(TrackExtras.of(s.albumId, s.fileType))
                .build()
        )
        .build()

    private fun mediaItemOf(t: org.voidpulse.library.Track) =
        androidx.media3.common.MediaItem.Builder()
            .setMediaId(t.id.toString())
            .setUri(t.uri)
            .setMediaMetadata(
                androidx.media3.common.MediaMetadata.Builder()
                    .setTitle(t.title)
                    .setArtist(t.artist)
                    .setAlbumTitle(t.album)
                    .setExtras(TrackExtras.of(t))
                    .build()
            )
            .build()

    /**
     * A second hand for the widget's seek bar.
     *
     * The player emits events, not ticks, so a bar that moves needs its own
     * clock. It runs only while something is playing and only while the bar is
     * switched on, and what it publishes takes the cheap path through
     * [VoidPulseWidget] -- a partial update of one small bitmap rather than a
     * whole card.
     */
    private fun watchPositionForWidget() {
        scope.launch {
            while (true) {
                delay(1000)
                // The lyric line moves with the clock too, so either switch
                // is a reason to tick.
                if (!org.voidpulse.widget.WidgetSettings.showProgress.value &&
                    !org.voidpulse.widget.WidgetSettings.showLyric.value
                ) continue
                val player = mediaSession?.player ?: continue
                if (!player.isPlaying) continue
                publishToWidget()
            }
        }
    }

    // ── the widget's lyric line ─────────────────────────────────────────────
    //
    // Read here rather than taken from the UI's own lyrics pane: the widget
    // outlives the UI, and a line that only updates while the app is open
    // would be worse than none. Embedded words only -- a home-screen tick is
    // not a place to go to the network.

    @Volatile
    private var lyricLines: List<org.voidpulse.lyrics.LrcLine>? = null

    /** Which item [lyricLines] belongs to, so a track change reloads once. */
    private var lyricsFor: String? = null

    private fun ensureLyrics(item: androidx.media3.common.MediaItem?) {
        if (!org.voidpulse.widget.WidgetSettings.showLyric.value) return
        val id = item?.mediaId
        if (id == lyricsFor) return
        lyricsFor = id
        lyricLines = null
        val uri = TrackExtras.uriOf(item).takeIf { it.isNotBlank() } ?: return
        scope.launch {
            val parsed = withContext(Dispatchers.IO) {
                runCatching {
                    org.voidpulse.tags.TagIo.readLyrics(
                        this@PlaybackService, android.net.Uri.parse(uri),
                    )
                }.getOrNull()?.let { org.voidpulse.lyrics.Lrc.parse(it) }
            }
            // Still the same track by the time the file came back.
            if (lyricsFor == id) {
                lyricLines = parsed
                publishToWidget()
            }
        }
    }

    private fun lyricAt(positionMs: Long): String {
        if (!org.voidpulse.widget.WidgetSettings.showLyric.value) return ""
        val lines = lyricLines ?: return ""
        val at = org.voidpulse.lyrics.Lrc.activeIndex(lines, positionMs.toInt())
        return lines.getOrNull(at)?.text.orEmpty()
    }

    private fun publishToWidget() {
        val player = if (::active.isInitialized) active else return
        // Nothing loaded is not the same as nothing to show: the service is
        // started with an empty player (a widget tap does that), and
        // publishing that would wipe the track the home screen was showing
        // before the process died. Silence is left as it was, paused.
        val item = player.currentMediaItem ?: return
        ensureLyrics(item)
        val metadata = item.mediaMetadata
        VoidPulseWidget.publish(
            this,
            NowPlaying(
                trackId = item.mediaId.toLongOrNull() ?: -1,
                uri = TrackExtras.uriOf(item),
                albumId = TrackExtras.albumId(metadata.extras),
                title = metadata.title?.toString().orEmpty(),
                artist = metadata.artist?.toString().orEmpty(),
                album = metadata.albumTitle?.toString().orEmpty(),
                fileType = TrackExtras.fileType(metadata.extras),
                isPlaying = facadeOf[player]?.isPlaying ?: player.isPlaying,
                positionMs = player.currentPosition.coerceAtLeast(0),
                durationMs = player.duration.let { if (it > 0) it else 0 },
                // The preference, not the player's copy of it: a player that
                // has just been built has not been told yet.
                shuffle = PlaybackModes.shuffle.value,
                // What the user picked, which under a queued track is not what
                // the player is set to -- see PlaybackModes.
                repeatMode = PlaybackModes.userRepeat.value,
                lyricLine = lyricAt(player.currentPosition.coerceAtLeast(0)),
            ),
        )
    }

    private fun buildPlayer(): ExoPlayer {
        val chain = DspChain().also { chains += it }
        val renderers = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: android.content.Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): androidx.media3.exoplayer.audio.AudioSink {
                // The DSP runs in a decorator rather than Media3's processor
                // chain -- see DspAudioSink for why.
                //
                // Float output is ON, so a 24-bit source stays 24-bit: the
                // decoder is asked for FLOAT and, where it honours that, the
                // sink is configured FLOAT. Measured on the Redmi Note 9S
                // (2026-12-07) through a Simgot USB DAC: a 24-bit FLAC arrives
                // as `pcmEncoding=4`, DspAudioSink verifies the claim against
                // the samples ("FLOAT claim checked ... peak 0.72"), and the
                // AudioTrack is FLOAT; an MP3 on the same device reports
                // `pcmEncoding=2` honestly, so the request costs it nothing.
                //
                // The caveat is the platform's: some decoders (measured on the
                // SM-X207) report FLOAT while still handing over 16-bit PCM.
                // DspAudioSink checks the claim against the data and reads such
                // buffers as 16-bit, so their *values* stay right. What cannot
                // be repaired downstream is Media3's frame accounting for that
                // stream, which is why this switch was once turned off wholesale.
                // It is on again because the lie is device/codec-specific and
                // the 24-bit loss of leaving it off is paid on every track.
                // Sample *rate* is unaffected either way.
                val provider = VoidPulseAudioOutputProvider(context)
                outputProvider = provider
                val real = DefaultAudioSink.Builder(context)
                    .setAudioOutputProvider(provider)
                    .setEnableFloatOutput(true)
                    .build()
                return DspAudioSink(chain, real, context)
            }
        }.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)

        val player = ExoPlayer.Builder(this)
            .setRenderersFactory(renderers)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                // Focus is handled by the service, not by each player. Two
                // players that each manage their own focus cannot crossfade:
                // the incoming one's focus request lands on the outgoing one
                // as AUDIOFOCUS_LOSS, which pauses it on the spot -- the fade
                // out vanishes and a gap opens where the overlap should be.
                /* handleAudioFocus = */ false,
            )
            .setHandleAudioBecomingNoisy(true)
            .build()
        chainOf[player] = chain
        facadeOf[player] = FadingPlayer(player)
        player.shuffleModeEnabled = PlaybackModes.shuffle.value
        player.repeatMode = PlaybackModes.playerRepeat()
        player.addListener(widgetListener)
        return player
    }

    /**
     * Push UI changes into the processor chain as they happen.
     *
     * Every stage recomputes the preamp from the EQ's current peak, so these
     * cannot be applied independently -- combine() keeps them consistent.
     */
    /**
     * Make the sink build a fresh output.
     *
     * [androidx.media3.exoplayer.audio.DefaultAudioSink] only asks the
     * provider for an output when it *configures*, which happens on a format
     * change and not on a settings change -- so flipping the bit-perfect
     * switch mid-track would otherwise keep playing through the output that
     * was already open, and appear to do nothing until the next track.
     *
     * Stopping and re-preparing is the public API that releases the sink; it
     * costs the rebuffering gap you can hear when Poweramp switches output
     * mode, for the same reason.
     */
    private fun reopenOutput() {
        for (player in listOf(active, idle)) {
            if (player.mediaItemCount == 0) continue
            val wasPlaying = player.playWhenReady
            val index = player.currentMediaItemIndex
            val position = player.currentPosition
            player.stop()
            player.prepare()
            player.seekTo(index, position)
            player.playWhenReady = wasPlaying
        }
    }

    /**
     * Keep [org.voidpulse.audio.PreferredMixer]'s view of the outputs current.
     *
     * The rate policy asks it, on the audio thread, which rates the routed
     * output can be opened at -- and the platform answers that question with
     * an empty list while it is busy reopening an output, which is exactly
     * when a device has just been plugged in. Reading it here, off that
     * thread and on the event that changes it, means the answer is already
     * cached by the time it is needed.
     */
    private fun watchOutputDevices() {
        val am = getSystemService(android.content.Context.AUDIO_SERVICE)
            as? android.media.AudioManager ?: return
        refreshOutputs()
        am.registerAudioDeviceCallback(
            object : android.media.AudioDeviceCallback() {
                override fun onAudioDevicesAdded(added: Array<out android.media.AudioDeviceInfo>?) {
                    refreshOutputs()
                    org.voidpulse.audio.OutputRatePolicy.forget()
                    // Ask the new output for an exclusive stream, even though
                    // the last one refused.
                    //
                    // [BitPerfectOutput] stops asking for the process once any
                    // device says no, because a refused attempt is a full open
                    // and close against the audio policy service and this
                    // device's falls over when it is pushed. What was missing
                    // was ever taking that back: the built-in speaker refuses,
                    // always, so the first track played before a DAC was
                    // plugged in decided the answer for the whole session --
                    // and the DAC, which is the only output here that *can*
                    // grant exclusive, was then never once asked. Hi-Res
                    // Output could not do the thing it exists for.
                    org.voidpulse.audio.BitPerfectOutput.forgetExclusiveVerdict()
                }

                override fun onAudioDevicesRemoved(
                    removed: Array<out android.media.AudioDeviceInfo>?,
                ) {
                    removed?.forEach { outputProvider?.releaseDevice(it) }
                    refreshOutputs()
                    org.voidpulse.audio.OutputRatePolicy.outputRemoved()
                }
            },
            null,
        )
    }

    /**
     * Read the outputs' capabilities once, off the audio thread.
     *
     * This used to retry twenty times whenever nothing reported mixer
     * attributes, which is the normal answer for every built-in output and
     * every Bluetooth sink. Eighty `getSupportedMixerAttributes` calls per
     * device event turned out to be enough to time out the audio policy
     * service: `AudioPolicy timeout listAudioPorts`, then a SIGABRT, then
     * `Audioserver died` -- 128 restarts in one session. Each restart
     * re-enumerates every device, which raises another device event, which
     * started the queries again. That loop is behind most of what went wrong
     * here: the DAC changing id constantly, streams disconnecting, tracks
     * stalling for tens of seconds and audio arriving as noise.
     *
     * One pass per event. The answer is cached and persisted anyway.
     */
    /** Only one refresh at a time; device events arrive in bursts. */
    private var refreshJob: Job? = null

    private fun refreshOutputs() {
        refreshJob?.cancel()
        refreshJob = scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            // A device event is the one moment the shared device list is
            // genuinely stale; everywhere else it is reused for a fraction of
            // a second to keep the policy service from being asked the same
            // question four times per track.
            org.voidpulse.audio.PreferredMixer.forgetDeviceList()
            // The outputs changing is also what an audio-server restart looks
            // like from here, and a restart drops every mixer preference. The
            // belief that one is still in force has to go with it, or the next
            // track opens at a rate nothing is running.
            org.voidpulse.audio.PreferredMixer.forgetClaim()
            // Wait the probe's rate limit out rather than skipping it.
            //
            // The device event has just thrown the measured output rate away
            // ([OutputRatePolicy.forget], from the callback that got us here),
            // and [prime] refuses to probe within five seconds of the last
            // attempt. A second device event inside that window -- which is
            // what a burst *is* -- therefore wiped the answer and then
            // declined to replace it, and nothing else ever asks again.
            //
            // Measured on a Redmi Note 8 Pro: the rate was probed at 48000 a
            // second and a half before the second burst arrived, and from
            // then on every track logged "44100 plays untouched" and opened a
            // 44100 stream on a 48000 mixer thread -- AudioFlinger resampling
            // every file, which is the one thing this player does not allow.
            // `dumpsys media.audio_flinger` showed it plainly: our track at
            // SRate 44100 on AudioOut_15, "Sample rate: 48000 Hz".
            //
            // Bursts still cost one probe, not one per event: [refreshJob] is
            // cancelled by the next event, so only the last one gets here.
            val wait = org.voidpulse.audio.OutputRatePolicy.primeBackoffMs()
            if (wait > 0) delay(wait)
            org.voidpulse.audio.OutputRatePolicy.prime(this@PlaybackService)
            org.voidpulse.audio.PreferredMixer.refresh(this@PlaybackService)
        }
    }

    private fun observeDspSettings() {
        scope.launch {
            combine(
                DspSettings.bands,
                DspSettings.eqEnabled,
                DspSettings.preampDb,
                DspSettings.limiterEnabled,
                DspSettings.loudnessNorm,
                DspSettings.trackGainDb,
            ) { values -> values }.collect { v ->
                @Suppress("UNCHECKED_CAST")
                chains.forEach { dsp ->
                    dsp.setEq(v[0] as List<org.voidpulse.dsp.EqBand>, v[1] as Boolean)
                    dsp.setPreampDb(v[2] as Double)
                    dsp.setLimiterEnabled(v[3] as Boolean)
                    // The track's own gain, not a hardcoded zero -- otherwise
                    // the loudness switch is a control that does nothing.
                    dsp.setLoudnessNorm(v[4] as Boolean, v[5] as Double)
                }
            }
        }
        scope.launch {
            combine(DspSettings.stereoWidth, DspSettings.stereoEnabled) { w, on -> w to on }
                .collect { (w, on) -> chains.forEach { it.setStereoWidth(w, on) } }
        }
        scope.launch {
            DspSettings.balance.collect { b -> chains.forEach { it.setBalance(b) } }
        }
        // Bit-perfect mode, onto the chains and onto the output.
        //
        // Two halves that have to move together: the chain stops processing
        // (our own EQ in the path is no more bit-perfect than Dolby's), and
        // the sink is made to reconfigure so the next buffer goes out through
        // the other provider. Without the re-arm the switch would appear to do
        // nothing until the next track -- [DefaultAudioSink.configure] is only
        // called on a format change.
        scope.launch {
            // Two switches, two different jobs.
            //
            // `bitPerfectOutput` decides which *provider* the sink writes
            // through, so it alone re-arms the output. `disableDsp` decides
            // only whether our own processing stays in the path; changing it
            // needs no reopen, because the chain reads the flag on every
            // buffer. Driving both from one collector keeps them from
            // disagreeing about what the chain should be doing.
            combine(
                org.voidpulse.ui.UiSettings.bitPerfectOutput,
                org.voidpulse.ui.UiSettings.disableDsp,
            ) { on, skipDsp -> on to skipDsp }
                .collect { (on, skipDsp) ->
                    val quiet = on && skipDsp
                    chains.forEach { it.bitPerfect = quiet }
                    if (bitPerfectArmed != on) {
                        bitPerfectArmed = on
                        // Turning Hi-Res Output on takes the crossfade away
                        // from under any fade that is running: two streams
                        // open across the reopen below is exactly the
                        // hand-over this mode cannot survive. Ending it here
                        // leaves one player with the track and the other
                        // stopped, which is what [reopenOutput] expects.
                        if (on) crossfader.abort()
                        reopenOutput()
                    }
                }
        }
        // Repeat and shuffle, straight onto both players.
        //
        // These used to arrive only through the MediaController, which meant
        // they reached whichever player the session pointed at and no other:
        // the stand-in a crossfade hands over to kept whatever it was built
        // with, and a mode chosen before the controller connected -- from the
        // widget, from a restored setting -- reached nothing at all. They are
        // preferences, like everything else in this block, so they are applied
        // like everything else in this block.
        scope.launch {
            PlaybackModes.userRepeat.collect {
                val mode = PlaybackModes.playerRepeat()
                active.repeatMode = mode
                idle.repeatMode = mode
                publishToWidget()
            }
        }
        scope.launch {
            PlaybackModes.shuffle.collect {
                active.shuffleModeEnabled = it
                idle.shuffleModeEnabled = it
            }
        }
        watchSleepTimer()
        // Switching the widget's lyric line on mid-track has to load the words
        // it is about; switching it off drops them.
        scope.launch {
            org.voidpulse.widget.WidgetSettings.showLyric.collect { on ->
                lyricsFor = null
                if (!on) lyricLines = null
                ensureLyrics(active.currentMediaItem)
                publishToWidget()
            }
        }
        // The chosen output, re-resolved on every change: ids do not survive a
        // replug, so the saved type is what actually finds the device again.
        scope.launch {
            combine(
                org.voidpulse.ui.UiSettings.outputDeviceId,
                org.voidpulse.ui.UiSettings.outputDeviceType,
            ) { id, _ -> id }.collect {
                val device = org.voidpulse.audio.OutputDevices.preferred(this@PlaybackService)
                active.setPreferredAudioDevice(device)
                idle.setPreferredAudioDevice(device)
            }
        }
    }

    private var sleepJob: Job? = null

    /**
     * The sleep timer, on the service's clock.
     *
     * It used to run in the view model's scope, which is cancelled when the UI
     * goes away -- and a foreground service keeps playing after that. So the
     * one way a sleep timer is actually used, set it and put the screen down,
     * was the one way it never fired.
     *
     * It also only counts while something is playing. The setting is persisted
     * (the slider has to show what was picked), so it is restored on every
     * launch and re-arms itself; a timer that runs down against silence would
     * then pause a player that was not playing, and one paused halfway through
     * a listening session would carry on counting while nothing happened. A
     * sleep timer measures listening, not wall time.
     */
    private fun watchSleepTimer() {
        scope.launch {
            org.voidpulse.ui.UiSettings.sleepTimerMin.collect { minutes ->
                sleepJob?.cancel()
                if (minutes <= 0) {
                    PlaybackModes.sleepRemainingSec.value = 0
                    return@collect
                }
                sleepJob = scope.launch {
                    var left = minutes * 60
                    PlaybackModes.sleepRemainingSec.value = left
                    while (left > 0) {
                        delay(1000)
                        if (!active.isPlaying) continue
                        left--
                        PlaybackModes.sleepRemainingSec.value = left
                    }
                    PlaybackModes.sleepRemainingSec.value = 0
                    // Through the facade, so the fade applies -- the same
                    // pause the notification's button gets.
                    facadeOf.getValue(active).pause()
                    // Last, because assigning this re-enters the collector
                    // above and cancels the coroutine this line is in.
                    org.voidpulse.ui.UiSettings.sleepTimerMin.value = 0
                }
            }
        }
    }

    // ── audio focus ─────────────────────────────────────────────────────────
    //
    // Held once, by the service, rather than by each ExoPlayer. Media3 will
    // manage focus per player, and with two of them a crossfade cannot work:
    // the incoming player's request is a loss for the outgoing one, which then
    // pauses itself mid-fade. So the players are built without it and this
    // takes the job on for both -- which also means focus is requested once at
    // the start of a listening session rather than handed back and forth
    // across every track boundary.

    private val audioManager by lazy {
        getSystemService(AUDIO_SERVICE) as android.media.AudioManager
    }

    private var focusRequest: android.media.AudioFocusRequest? = null
    private var hasFocus = false

    /** Set when *we* paused for a transient loss, so we know to resume. */
    private var pausedForFocus = false

    private val focusListener = android.media.AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            android.media.AudioManager.AUDIOFOCUS_LOSS -> {
                hasFocus = false
                duckGain = 1f
                pausedForFocus = false
                active.pause()
                idle.pause()
            }
            android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                // The facade, not the player: mid fade-out the player is still
                // running, but the user has already paused.
                pausedForFocus = facadeOf.getValue(active).isPlaying
                active.pause()
                idle.pause()
            }
            android.media.AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                // Ducked rather than paused: a navigation prompt over quiet
                // music is what the platform is asking for here.
                duckGain = DUCK
                applyOutVolume()
            }
            android.media.AudioManager.AUDIOFOCUS_GAIN -> {
                hasFocus = true
                duckGain = 1f
                applyOutVolume()
                if (pausedForFocus) {
                    pausedForFocus = false
                    facadeOf.getValue(active).play()
                }
            }
        }
    }

    /** How far a duck drops the volume; the platform suggests "quiet". */
    private val DUCK = 0.2f

    /** True when playback may proceed. */
    private fun requestFocus(): Boolean {
        if (hasFocus) return true
        // A permanent loss leaves the old request registered: it was never
        // abandoned, only marked lost. Overwriting [focusRequest] with a new
        // one would strand it -- the listener stays attached and nothing can
        // ever release it again -- so the old one goes first.
        focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        focusRequest = null
        val attributes = android.media.AudioAttributes.Builder()
            .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val request = android.media.AudioFocusRequest.Builder(
            android.media.AudioManager.AUDIOFOCUS_GAIN
        )
            .setAudioAttributes(attributes)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener(
                focusListener, android.os.Handler(android.os.Looper.getMainLooper()),
            )
            .build()
        focusRequest = request
        hasFocus = audioManager.requestAudioFocus(request) ==
            android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        // A fresh grant means nobody is ducking us any more. Kept from an old
        // request, a duck that never got its GAIN left playback at -14 dB.
        if (hasFocus) duckGain = 1f
        return hasFocus
    }

    /** Let go once nothing is playing, so another app can have the output. */
    private fun releaseFocusIfIdle() {
        if (active.isPlaying || idle.isPlaying || pausedForFocus) return
        focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        focusRequest = null
        hasFocus = false
    }

    /**
     * Volume ramp on one player, the desktop's play/pause fade (player.py:637).
     *
     * The curve is [org.voidpulse.dsp.Fade], the same one the crossfade uses --
     * a linear ramp dips in perceived loudness through the middle.
     */
    private suspend fun ramp(
        player: ExoPlayer,
        from: Float,
        /**
         * Read every tick rather than taken once.
         *
         * A fade in ends at "the volume the user wants", and the user is
         * allowed to change that while it runs. [FadingPlayer.setVolume]
         * cannot apply a change during a ramp -- the next tick would overwrite
         * it -- so it records the new value and leaves it to the ramp, which
         * has to actually look. Taking the destination once meant a slider
         * moved during a fade did nothing *and* left the player on the old
         * volume afterwards, with nothing scheduled to correct it.
         */
        to: () -> Float,
        durationMs: Int,
        /** False for a second ramp running alongside the main one. */
        viz: Boolean = true,
    ) {
        // Wall clock, not a step count. Sixteen milliseconds of `delay` is at
        // least sixteen, and under load rather more, so counting steps made a
        // five second fade take six or seven -- audible as a fade that keeps
        // going after the button was pressed. The crossfade has always been
        // timed this way; this is the same clock.
        val started = System.nanoTime()
        val span = durationMs.coerceAtLeast(1).toDouble()
        while (true) {
            val x = ((System.nanoTime() - started) / 1e6 / span).coerceIn(0.0, 1.0).toFloat()
            val end = to()
            val v = org.voidpulse.dsp.Fade.equalPower(from, end, x).coerceIn(0f, 1f)
            player.volume = v
            // The visualiser fades with the sound, which is what the desktop
            // means by "fade in / out, with viz animation".
            if (viz) {
                val reference = outVolume.coerceAtLeast(1e-4f)
                DspSettings.vizFadeGain.value = (v / reference).coerceIn(0f, 1f)
            }
            if (x >= 1f) break
            delay(16)
        }
    }

    /**
     * A player that fades instead of cutting.
     *
     * Everything reaches playback through the session, and the session reaches
     * the player through this -- so the fade applies to the notification, the
     * widget, a headset button and the app's own transport alike, and the
     * crossfade applies to a manual skip and not only to a track running out.
     */
    private inner class FadingPlayer(
        private val real: ExoPlayer,
    ) : androidx.media3.common.ForwardingPlayer(real) {

        private var job: Job? = null

        /**
         * A pause was asked for and its fade-out is still running.
         *
         * The player underneath is still playing, but everything outside --
         * session, notification, widget, the app's toggle -- is told it is
         * paused. Before, they saw "playing" until the ramp ended, so a second
         * tap on play/pause sent *pause* again and restarted the fade instead
         * of resuming.
         */
        var fadingOut = false
            private set

        /** The session's listeners, so the fade-out can be announced at once. */
        private val listeners = mutableListOf<androidx.media3.common.Player.Listener>()

        override fun addListener(listener: androidx.media3.common.Player.Listener) {
            super.addListener(listener)
            listeners += listener
        }

        override fun removeListener(listener: androidx.media3.common.Player.Listener) {
            super.removeListener(listener)
            listeners -= listener
        }

        override fun getPlayWhenReady(): Boolean = !fadingOut && real.playWhenReady

        override fun isPlaying(): Boolean = !fadingOut && real.isPlaying

        private fun setFadingOut(on: Boolean) {
            if (fadingOut == on) return
            fadingOut = on
            val pwr = playWhenReady
            val playing = isPlaying
            for (l in listeners.toList()) {
                l.onPlayWhenReadyChanged(
                    pwr, androidx.media3.common.Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST,
                )
                l.onIsPlayingChanged(playing)
            }
            if (real === active) publishToWidget()
        }

        /**
         * Drop this player's ramp where it stands. For the crossfader, which
         * takes the volume over; two ramps on one player flickered between
         * their values every tick.
         */
        val isRamping: Boolean get() = job?.isActive == true

        fun cancelRamp() {
            job?.cancel()
            job = null
            setFadingOut(false)
        }

        override fun play() {
            // Nothing starts without focus: playing into a phone call is worse
            // than not playing at all.
            if (!requestFocus()) return
            // Already playing: leave it alone. This used to drop the volume to
            // zero and fade in again -- a dip on every duplicate play (focus
            // regain, a buffering toggle, a double tap).
            if (real.playWhenReady && !fadingOut) return
            val resumingFadeOut = fadingOut
            job?.cancel()
            setFadingOut(false)
            val ms = org.voidpulse.ui.UiSettings.fadeMsInEffect()
            // Mid-crossfade the incoming player is already ramping; starting a
            // second ramp on it would fight the first.
            if (ms <= 0 || crossfader.isFading) {
                if (!crossfader.isFading) real.volume = outVolume
                DspSettings.vizFadeGain.value = 1f
                real.play()
                return
            }
            // Play pressed during a fade-out: rise from where the fade-out got
            // to. Starting from silence cut the sound to zero and back.
            val from = if (resumingFadeOut) real.volume else 0f
            real.volume = from
            real.play()
            job = scope.launch { ramp(real, from, { outVolume }, ms) }
        }

        override fun pause() {
            // Already on the way out: a second pause must not restart the fade.
            if (fadingOut) return
            // A pause mid-crossfade takes the outgoing tail down with it;
            // before, the old track kept playing on its own after the pause.
            crossfader.fadeOutTail(org.voidpulse.ui.UiSettings.fadeMsInEffect())
            job?.cancel()
            job = null
            if (!real.playWhenReady) {
                real.pause()
                return
            }
            // Never longer than the track has left, or the fade runs into the
            // next track and the player pauses a few seconds into it.
            val left = if (real.duration > 0) real.duration - real.currentPosition else Long.MAX_VALUE
            val ms = minOf(org.voidpulse.ui.UiSettings.fadeMsInEffect().toLong(), left).toInt()
            if (ms <= 0) {
                real.pause()
                real.volume = outVolume
                DspSettings.vizFadeGain.value = 1f
                releaseFocusIfIdle()
                return
            }
            setFadingOut(true)
            job = scope.launch {
                ramp(real, real.volume, { 0f }, ms)
                real.pause()
                // Put the volume back straight away: the next play must not
                // begin at silence with no ramp scheduled to lift it.
                real.volume = outVolume
                DspSettings.vizFadeGain.value = 1f
                setFadingOut(false)
                releaseFocusIfIdle()
            }
        }

        override fun stop() {
            job?.cancel()
            job = null
            setFadingOut(false)
            crossfader.abort()
            real.volume = outVolume
            DspSettings.vizFadeGain.value = 1f
            super.stop()
        }

        override fun setPlayWhenReady(playWhenReady: Boolean) {
            if (playWhenReady) play() else pause()
        }

        /**
         * The volume the user set, not where a ramp happens to be.
         *
         * Reporting the live value would have the app's slider jump around
         * during a fade, and a `setVolume` mid-fade would be overwritten by
         * the next step of the ramp -- so the ramps read this instead.
         */
        override fun getVolume(): Float = targetVolume

        override fun setVolume(volume: Float) {
            targetVolume = volume.coerceIn(0f, 1f)
            if (job?.isActive != true && !crossfader.isFading) real.volume = outVolume
        }

        // ── skips ───────────────────────────────────────────────────────────
        //
        // A skip is a track change like any other, so it gets the crossfade
        // rather than a cut. Falling through to the real seek is what happens
        // when the crossfade is off, nothing is playing, or one is already
        // running.

        override fun seekToNextMediaItem() {
            if (!crossfader.startNow(real.nextMediaItemIndex)) super.seekToNextMediaItem()
        }

        override fun seekToNext() {
            if (!crossfader.startNow(real.nextMediaItemIndex)) super.seekToNext()
        }

        override fun seekToPreviousMediaItem() {
            if (!crossfader.startNow(real.previousMediaItemIndex)) super.seekToPreviousMediaItem()
        }

        override fun seekToPrevious() {
            // Past the threshold "previous" means "start this track again",
            // which is a seek, not a track change.
            val restarts = real.currentPosition > real.maxSeekToPreviousPosition
            if (restarts || !crossfader.startNow(real.previousMediaItemIndex)) {
                super.seekToPrevious()
            }
        }

        // ── a new queue ─────────────────────────────────────────────────────
        //
        // Picking a track in the library replaces the whole list, which is the
        // most common track change of all; it used to be the one that cut.

        override fun setMediaItems(
            mediaItems: MutableList<androidx.media3.common.MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ) {
            if (!crossfader.startWith(mediaItems, startIndex, startPositionMs)) {
                super.setMediaItems(mediaItems, startIndex, startPositionMs)
            }
        }
    }

    /**
     * Overlapping crossfade, the desktop's ghost-pipeline trick (player.py:1171).
     *
     * There, the live GStreamer pipeline is *handed away* to a ghost that fades
     * itself out while a fresh pipeline starts the next track alongside it.
     * Neither stream is seeked or re-decoded, which is why it does not glitch.
     *
     * The same shape here: two ExoPlayers. The one the session points at keeps
     * playing the outgoing track untouched and fades out; the other is loaded
     * with the rest of the queue, starts from the top of the next track at
     * silence and fades in. When the fade begins the session is pointed at the
     * incoming player, so the notification and the UI move on with the music.
     *
     * The volume curves are the desktop's equal-power pair, so the sum stays
     * flat instead of dipping in the middle the way a linear pair does.
     */
    private inner class Crossfader {

        private var job: Job? = null
        private var fading = false

        /** So a fade already under way is not restarted from underneath. */
        val isFading: Boolean get() = fading

        init {
            scope.launch { watch() }
        }

        /**
         * Cross into [toIndex] now, because the user asked for it.
         *
         * Returns false when there is nothing to cross into or no reason to --
         * the caller then does the plain seek it was going to do anyway.
         */
        fun startNow(toIndex: Int): Boolean {
            val ms = org.voidpulse.ui.UiSettings.crossfadeMsInEffect()
            if (ms <= 0 || fading) return false
            val player = active
            // The facade: a player fading out to a pause is still running, but
            // a skip then should land paused on the next track, not crossfade.
            if (!facadeOf.getValue(player).isPlaying) return false
            if (toIndex == androidx.media3.common.C.INDEX_UNSET) return false
            if (toIndex !in 0 until player.mediaItemCount) return false
            if (wouldFightOverTheRate(player.currentMediaItem, player.getMediaItemAt(toIndex))) {
                return false
            }
            start(ms, toIndex)
            return true
        }

        /**
         * Cross into a whole new list: picking a track in the library.
         *
         * The incoming player is loaded with what was asked for and fades up
         * while the outgoing one plays its last seconds, exactly as it does at
         * the end of a track. Returns false when the crossfade is off or
         * nothing is playing to fade *from*.
         */
        fun startWith(
            items: List<androidx.media3.common.MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): Boolean {
            val ms = org.voidpulse.ui.UiSettings.crossfadeMsInEffect()
            if (ms <= 0 || fading || items.isEmpty()) return false
            val outgoing = active
            if (!facadeOf.getValue(outgoing).isPlaying) return false
            val index = if (startIndex == androidx.media3.common.C.INDEX_UNSET) 0 else startIndex
            if (index !in items.indices) return false
            // Re-selecting what is already playing should not fade into itself.
            if (items[index].mediaId == outgoing.currentMediaItem?.mediaId) return false
            if (wouldFightOverTheRate(outgoing.currentMediaItem, items[index])) return false
            handOver(outgoing, items, index, startPositionMs, ms)
            return true
        }

        fun cancel() {
            job?.cancel()
            job = null
            tailJob?.cancel()
        }

        /** The outgoing track's fade-out after a pause cut the crossfade short. */
        private var tailJob: Job? = null

        /**
         * Pause during a crossfade: stop the crossfade and fade the outgoing
         * track out over [ms] alongside the incoming one's own pause fade.
         */
        fun fadeOutTail(ms: Int) {
            if (!fading) return
            job?.cancel()
            job = null
            fading = false
            val outgoing = idle
            if (ms <= 0) {
                outgoing.stop()
                outgoing.clearMediaItems()
                outgoing.volume = outVolume
                return
            }
            tailJob = scope.launch {
                ramp(outgoing, outgoing.volume, { 0f }, ms, viz = false)
                outgoing.stop()
                outgoing.clearMediaItems()
                outgoing.volume = outVolume
                releaseFocusIfIdle()
            }
        }

        /**
         * End a fade in progress right now, with nothing left half-faded.
         *
         * [cancel] alone drops the ramp where it stands: `fading` stays true
         * for good, so no later crossfade can ever start, and both players
         * keep whatever volume the last step happened to write. That is fine
         * on the way to [onDestroy] and wrong everywhere else -- in
         * particular when Hi-Res Output is switched on mid-fade, which takes
         * the crossfade away while one is running.
         */
        fun abort() {
            job?.cancel()
            job = null
            val hadTail = tailJob?.isActive == true
            tailJob?.cancel()
            tailJob = null
            if (!fading && !hadTail) return
            fading = false
            val target = outVolume
            // The session was handed over the moment the fade began, so
            // [active] is the track that should survive it.
            active.volume = target
            idle.stop()
            idle.clearMediaItems()
            idle.volume = target
        }

        /**
         * Poll for the boundary.
         *
         * 100 ms is close enough: the fade is hundreds of milliseconds long, so
         * a tenth of a second of jitter in when it starts is inaudible, and a
         * listener on every position change does not exist.
         *
         * The interval is only 100 ms when there is a boundary to catch. This
         * is a foreground service, so the loop lives as long as the process
         * does, and at a flat tenth of a second it woke the CPU ten times a
         * second through every pause, every gap between listening sessions and
         * every configuration with the crossfade switched off -- to re-read two
         * fields and go back to sleep. Idle it now ticks once a second, and the
         * re-arm costs at most that much of the first track's tail, which is
         * minutes away from the boundary it is watching for.
         */
        private var lastRemainingMs = 0L

        private suspend fun watch() {
            while (true) {
                // Read before the sleep only to choose its length; everything
                // the decision rests on is read again after it, because a
                // crossfade may have handed [active] over in the meantime.
                // The look-ahead in [readyNextRate] needs the same 100 ms
                // resolution the fade does -- its window is 1.5 s wide, and a
                // once-a-second poll can walk past most of it -- so Hi-Res
                // Output arms the loop even though it has no crossfade to
                // catch. That look-ahead is the whole reason a rate change
                // does not tear the next stream down.
                val armed = !fading && facadeOf.getValue(active).isPlaying &&
                    (org.voidpulse.ui.UiSettings.crossfadeMsInEffect() > 0 ||
                        org.voidpulse.ui.UiSettings.bitPerfectOutput.value)
                // Battery: 10 wakeups a second are only needed near the end
                // of a track; far from it, sleep up to the idle period.
                val margin = maxOf(org.voidpulse.ui.UiSettings.crossfadeMsInEffect(), 0) + 3_000L
                delay(
                    if (armed) (lastRemainingMs - margin).coerceIn(POLL_ARMED_MS, POLL_IDLE_MS)
                    else POLL_IDLE_MS,
                )
                if (fading) continue
                val p = active
                // A pause fading out near the end must not start a crossfade
                // into the next track.
                if (!facadeOf.getValue(p).isPlaying) continue
                // Where the track is about to go. Media3's navigation getters
                // answer as though Repeat One were off -- that is what makes
                // "next" a real next while the mode is on -- so the boundary
                // has to ask for itself, or the crossfade at the end of a
                // looping track would carry playback into the following one
                // and Repeat One would never repeat at all.
                val toIndex = boundaryTargetOf(p)
                if (toIndex == androidx.media3.common.C.INDEX_UNSET) continue
                val duration = p.duration
                if (duration == androidx.media3.common.C.TIME_UNSET || duration <= 0) continue
                val remaining = duration - p.currentPosition
                lastRemainingMs = remaining
                readyNextRate(p, toIndex, remaining)
                val ms = org.voidpulse.ui.UiSettings.crossfadeMsInEffect()
                if (ms <= 0) continue
                if (remaining !in 1..ms.toLong()) continue
                if (wouldFightOverTheRate(p.currentMediaItem, p.getMediaItemAt(toIndex))) continue
                start(ms, toIndex)
            }
        }

        /**
         * What the player will move into when this track runs out.
         *
         * Repeat One loops the item it is on, which no navigation getter will
         * say: `hasNextMediaItem` is false on the last track and
         * `nextMediaItemIndex` points at the *following* one everywhere else.
         * INDEX_UNSET means there is no boundary to prepare for.
         */
        private fun boundaryTargetOf(p: ExoPlayer): Int {
            if (p.repeatMode == androidx.media3.common.Player.REPEAT_MODE_ONE) {
                return p.currentMediaItemIndex
            }
            if (!p.hasNextMediaItem()) return androidx.media3.common.C.INDEX_UNSET
            return p.nextMediaItemIndex
        }

        /** The next track whose rate has already been asked for. */
        private var rateReadyFor: String? = null

        /**
         * Ask the device for the next track's rate while this one finishes.
         *
         * Granting a rate preference reconfigures the device asynchronously,
         * and the stream that opens milliseconds later can still land on the
         * thread the previous rate was running on -- measured, and worth a
         * whole track of AudioFlinger resampling when it happens. Asking a
         * little early gives the reconfiguration room to complete, without
         * putting a wait back on the playback thread.
         *
         * The window is deliberately short. A reconfiguration disconnects the
         * stream that is playing *now*, so asking early costs the outgoing
         * track its last second or so, rebuilt against a device already set to
         * the incoming rate. Weighed against the incoming track otherwise
         * being resampled from end to end, the tail is the cheaper thing to
         * spend -- but it is a real cost, so it is spent as late as it can be
         * and only when the two rates actually differ.
         */
        private fun readyNextRate(p: ExoPlayer, nextIndex: Int, remaining: Long) {
            if (remaining !in 1..READY_RATE_LEAD_MS) return
            if (nextIndex == androidx.media3.common.C.INDEX_UNSET) return
            val next = p.getMediaItemAt(nextIndex)
            val to = org.voidpulse.widget.TrackExtras.sampleRateOf(next)
            val from = org.voidpulse.widget.TrackExtras.sampleRateOf(p.currentMediaItem)
            if (to <= 0 || from == to) return
            if (rateReadyFor == next.mediaId) return
            rateReadyFor = next.mediaId
            // Off the main thread. [watch] runs on Dispatchers.Main.immediate,
            // and this call ends in `setPreferredMixerAttributes`, which the
            // platform's own counters put at an average of 1.9 s and a worst
            // case of 9.1 s -- a track boundary that freezes the UI for a
            // second or more, on the thread Android watches for ANRs. The
            // guard above is set first, so moving the work does not let a
            // second launch through.
            scope.launch(Dispatchers.IO) {
                org.voidpulse.audio.OutputRatePolicy.prepareFor(applicationContext, to)
            }
        }

        /**
         * Whether crossfading into the next track would cost it its rate.
         *
         * A crossfade has two tracks playing at once. With the bit-perfect
         * output on, each opens a stream at its own file's rate and asks the
         * device to run there -- and the device runs one rate. Measured on a
         * 96 kHz track handing over to a 44.1 kHz one: the outgoing stream held
         * the hardware at 96000 and AudioFlinger resampled the incoming track
         * for its whole length. Playing the same sequence with a pause between
         * the tracks, so only one stream was ever open, every rate matched its
         * hardware exactly.
         *
         * So a hand-over between two different rates is done as a cut rather
         * than a fade. It costs the fade on those boundaries only -- tracks of
         * the same rate, which is most of an album, still crossfade -- and it
         * is the only way both tracks can play at their own rate on a device
         * with one clock.
         *
         * An unknown rate is not treated as a mismatch: a snapshot restored
         * from disk may not carry one, and refusing to fade on missing data
         * would quietly disable the feature.
         */
        private fun wouldFightOverTheRate(
            fromItem: androidx.media3.common.MediaItem?,
            toItem: androidx.media3.common.MediaItem?,
        ): Boolean {
            if (!org.voidpulse.ui.UiSettings.bitPerfectOutput.value) return false
            val from = org.voidpulse.widget.TrackExtras.sampleRateOf(fromItem)
            val to = org.voidpulse.widget.TrackExtras.sampleRateOf(toItem)
            if (from <= 0 || to <= 0 || from == to) return false
            android.util.Log.i(
                "VoidPulseXfade",
                "cutting instead of fading: $from Hz -> $to Hz, so each plays at its own rate",
            )
            return true
        }

        /**
         * @param remaining how much of the outgoing track is left; the fade is
         *   clamped to it so the outgoing side is never still audible at full
         *   volume when it runs out.
         */
        private fun start(crossfadeMs: Int, toIndex: Int) {
            val outgoing = active
            if (toIndex == androidx.media3.common.C.INDEX_UNSET) return
            val items = (0 until outgoing.mediaItemCount).map { outgoing.getMediaItemAt(it) }
            handOver(outgoing, items, toIndex, 0, crossfadeMs)
        }

        /**
         * The hand-over itself: the incoming player takes the queue and the
         * session, the outgoing one keeps playing its tail and fades out.
         */
        private fun handOver(
            outgoing: ExoPlayer,
            items: List<androidx.media3.common.MediaItem>,
            toIndex: Int,
            startPositionMs: Long,
            crossfadeMs: Int,
        ) {
            val incoming = idle
            // A tail still fading on this player from a paused crossfade would
            // stop it under the new track when it finished.
            tailJob?.cancel()
            tailJob = null
            // The crossfade owns both volumes from here. A fade-in still running
            // on the outgoing player fought this ramp tick by tick.
            facadeOf[outgoing]?.cancelRamp()
            facadeOf[incoming]?.cancelRamp()
            // Where the outgoing side starts, relative to the target: below it
            // when a fade-in was cut short. Starting from the target jumped up.
            val outScale =
                if (outVolume > 0f) (outgoing.volume / outVolume).coerceIn(0f, 1f) else 0f
            fading = true
            android.util.Log.i(
                "VoidPulseXfade",
                "crossfade ${crossfadeMs}ms: index ${outgoing.currentMediaItemIndex} -> $toIndex",
            )

            incoming.repeatMode = outgoing.repeatMode
            incoming.shuffleModeEnabled = outgoing.shuffleModeEnabled
            // ...and the outgoing player stops repeating, because its only job
            // now is to finish the tail it is on. Left as it was, Repeat One
            // looped that tail underneath the fade and Repeat All wrapped it
            // round to the top of the truncated queue -- in both cases a
            // second track playing at fade volume against the one that had
            // just taken over. The mode is read back off [incoming] on the
            // next hand-over, and the collector on [PlaybackModes.userRepeat]
            // puts it back on both players whenever the user changes it.
            outgoing.repeatMode = androidx.media3.common.Player.REPEAT_MODE_OFF
            incoming.volume = 0f
            incoming.setMediaItems(items, toIndex, startPositionMs)
            incoming.prepare()
            incoming.play()

            // Nothing left for the outgoing player to advance into, so it stops
            // at the end of the track it is on instead of starting the next one
            // underneath the crossfade. [items] was taken before this, so the
            // incoming player still gets the whole queue.
            if (outgoing.mediaItemCount > outgoing.currentMediaItemIndex + 1) {
                outgoing.removeMediaItems(
                    outgoing.currentMediaItemIndex + 1, outgoing.mediaItemCount,
                )
            }

            // The session follows the incoming track immediately: from here on
            // it is the one that owns the queue, and a notification still
            // showing the outgoing title would be lying about what comes next.
            active = incoming
            idle = outgoing
            chainOf[incoming]?.feedsSpectrum = true
            chainOf[outgoing]?.feedsSpectrum = false
            mediaSession?.player = facadeOf.getValue(incoming)

            job?.cancel()
            job = scope.launch {
                // However much of the outgoing track is actually left: the
                // fade must not still be running at full volume when it ends.
                val left =
                    if (outgoing.duration == androidx.media3.common.C.TIME_UNSET) Long.MAX_VALUE
                    else (outgoing.duration - outgoing.currentPosition).coerceAtLeast(1)
                val duration = minOf(crossfadeMs.toLong(), left).coerceAtLeast(1)
                val steps = (duration / 16).toInt().coerceAtLeast(1)
                var ticks = 0
                val started = System.nanoTime()
                while (true) {
                    val x = ((System.nanoTime() - started) / 1e6 / duration)
                        .coerceIn(0.0, 1.0).toFloat()
                    // Read on every tick, not captured before the loop: the
                    // volume slider is live during a crossfade, and
                    // [FadingPlayer.setVolume] leaves applying a change to
                    // whichever ramp is running. Held from before the fade, a
                    // slider moved during one did nothing and the new value
                    // was then overwritten by the stale one at the end.
                    val target = outVolume
                    // Equal power: the sum of the pair's squares stays flat,
                    // where a linear pair dips ~3 dB halfway through
                    // (player.py:_fade_curve).
                    incoming.volume = org.voidpulse.dsp.Fade.equalPower(0f, target, x)
                    outgoing.volume = org.voidpulse.dsp.Fade.equalPower(target, 0f, x) * outScale
                    // Both players are meant to be audible through the whole
                    // fade; if the outgoing one stops early the overlap is
                    // gone, and that is exactly what a focus conflict looks
                    // like from the outside. Sampled at the midpoint, which is
                    // where it would show.
                    if (ticks++ == steps / 2) {
                        android.util.Log.i(
                            "VoidPulseXfade",
                            "mid: out(playing=%b vol=%.2f) in(playing=%b vol=%.2f)".format(
                                outgoing.isPlaying, outgoing.volume,
                                incoming.isPlaying, incoming.volume,
                            ),
                        )
                    }
                    if (x >= 1f) break
                    delay(16)
                }
                outgoing.stop()
                outgoing.clearMediaItems()
                outgoing.volume = outVolume
                // ...and the player that survives lands on the volume the user
                // has now, which is not necessarily the one the fade started
                // from.
                incoming.volume = outVolume
                fading = false
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        // Swiping the app away while paused should not leave a dead
        // notification behind; while playing, playback deliberately continues.
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        focusRequest = null
        // Nothing is playing once this returns, and a widget left showing a
        // pause button would be one tap that does nothing.
        VoidPulseWidget.publish(this, NowPlaying.load(this))
        crossfader.cancel()
        scope.cancel()
        mediaSession?.release()
        mediaSession = null
        active.release()
        idle.release()
        super.onDestroy()
    }
}
