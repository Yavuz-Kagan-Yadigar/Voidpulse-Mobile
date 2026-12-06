package org.voidpulse.viz

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.voidpulse.audio.DspSettings

/**
 * Runs the analyser off the UI thread and publishes bar heights.
 *
 * A 2048-point FFT is roughly 11,000 butterfly operations. Doing that inside
 * the frame callback -- which is where this started -- puts it on the critical
 * path of every frame and shows up exactly as reported: low frame rate with
 * periodic stalls. So the FFT runs on [Dispatchers.Default] and the UI only
 * reads the result.
 *
 * Frames are published by invalidating the draw nodes directly rather than by
 * handing out a new array or bumping a snapshot state: the bars are read once
 * per draw, and allocating 256 floats sixty times a second is pure GC pressure
 * for no benefit.
 */

class SpectrumEngine {

    private val fft = Fft()
    private val mapper = SpectrumMapper()
    private val governor = VizGovernor()

    /** How many entries of [bars] are meaningful this frame. */
    var barCount: Int = SpectrumMapper.VIZ_BANDS
        private set

    /** Frames a second the app is presenting, and updates it is producing. */
    val displayHz: Float get() = governor.displayHz
    val updateHz: Float get() = governor.updateHz
    val qualityLevel: Int get() = governor.level

    /** Read by the visualiser during draw. Owned by the frame-clock loop. */
    val bars = FloatArray(SpectrumMapper.VIZ_BANDS)

    /**
     * Draw nodes to repaint when the bars move, and the geometry they measured.
     *
     * Repainting used to go through a Compose `mutableIntStateOf` the frame
     * clock bumped. That works, but a snapshot write is not a local event:
     * applying it advances the global snapshot and runs every registered
     * apply-observer -- every `derivedStateOf`, every `snapshotFlow`, and the
     * recomposer's own scope lookup across every live composition -- to decide
     * that nothing but this one Canvas cared. Paying that on the main thread
     * sixty times a second scales with the size of the rest of the UI, which is
     * why the visualiser got slower as the app grew. Invalidating the draw node
     * by hand skips the snapshot system entirely.
     *
     * The nodes also carry how many bars they can resolve and how tall they
     * are, measured. That used to be pushed the other way, each node reporting
     * during its draw and the engine taking the smallest report of the frame --
     * which made the bar count depend on *which nodes happened to draw in that
     * frame*. Opening or closing the blackout overlay put a frame's worth of
     * one canvas's answer onto the other, and the transport bar visibly changed
     * bar count and switched its bar ends between square and rounded before
     * settling. Reading the geometry from the attached nodes instead means it
     * can only change when one attaches, detaches or is resized.
     *
     * Registered on attach and read on the frame clock -- both main thread, so
     * a plain list is enough.
     */
    private val sinks = ArrayList<VizSink>(3)

    internal fun addSink(sink: VizSink) {
        sinks.add(sink)
        governor.notePerturbation()
    }

    internal fun removeSink(sink: VizSink) {
        sinks.remove(sink)
        governor.notePerturbation()
    }

    private fun invalidateSinks() {
        for (i in sinks.indices) sinks[i].invalidateViz()
    }

    /**
     * The most recent FFT result, waiting to be folded in.
     *
     * The analyser thread fills it, the frame clock drains it. The lock is held
     * only for the array copy, which is a few microseconds -- the FFT itself
     * happens outside it.
     */
    private val pending = FloatArray(SpectrumMapper.FFT_BANDS)
    private val pendingLock = Any()

    /**
     * Whether [pending] holds a spectrum the frame clock has not taken yet.
     *
     * A flow rather than a plain flag so the analyser can *wait* on it. It used
     * to spin -- `if (pendingReady) { delay(2); continue }` -- and the wait is
     * the common case, not the exception: the transform takes about a
     * millisecond and the frame that drains it is up to sixteen away, so the
     * loop woke seven or eight times per displayed frame, four hundred times a
     * second, to look at one boolean. Suspending on the flow costs one
     * resumption per frame and nothing in between.
     */
    private val pendingReady = MutableStateFlow(false)

    /**
     * Delay ring, for matching the picture to Bluetooth or DAC latency.
     *
     * The desktop exposes this as "Delay" in milliseconds; a headset that is
     * 200 ms behind makes an undelayed visualiser look wrong rather than the
     * audio look late.
     */
    private var delayRing: Array<FloatArray> = emptyArray()
    private var delayWrite = 0

    /**
     * Last published heights, quantised to pixels.
     *
     * A frame whose bars land on the same pixel rows as the last one is
     * invisible, so publishing it only costs a GPU pass. The desktop makes the
     * same check before calling update() (controlbar.py:1477); through quiet
     * passages it removes most frames outright.
     */
    private var lastQuantised = IntArray(SpectrumMapper.VIZ_BANDS) { -1 }

    /**
     * Tallest visualiser on screen, so the "did anything move" check quantises
     * against the pixels actually being drawn. A maximum, because a change too
     * small for the 40 dp overlay may still be a whole pixel on the 110 dp bar.
     */
    private var pixelHeight: Int = 200

    /**
     * Analyser loop.
     *
     * The settings are read from their flows *inside* [tick] rather than
     * captured as parameters: moving the inertia or brightness slider has to
     * change what is on screen while the finger is still down, and restarting
     * the coroutine on every slider tick would both stutter and reset the
     * smoothing state.
     */
    suspend fun run(tap: SpectrumTap) = withContext(Dispatchers.Default) {
        // Seeded from the clock rather than a sentinel. An earlier version
        // used Int.MAX_VALUE for "first time round, take whatever is newest",
        // which worked only while the tap clamped an over-long advance back to
        // the write head. Once the tap started refusing to move past the
        // decoder instead of clamping, that sentinel became a deadlock: the
        // analyser coroutine restarts whenever it is re-keyed, came back with
        // the cursor already set, asked to advance two billion samples, was
        // told there was nothing that new, and never advanced again. Measured
        // on the tablet as a visualiser frozen at zero transforms a second.
        var lastTakeNs = System.nanoTime()
        while (isActive) {
            // One transform per displayed frame, no more.
            //
            // The gate is what sets the analyser's rate: the tap will hand over
            // a window as often as it is asked, and asking on a `delay(2)` loop
            // would run 250 FFTs a second to feed a screen that can show 60.
            // Waiting for the frame clock to drain the last result pins the two
            // together, so the transform rate follows the panel -- 60 on a
            // 60 Hz screen, 120 on a 120 Hz one, and nothing at all while the
            // bars are still.
            pendingReady.first { !it }
            // How far to step the tap's cursor: the real time since the last
            // window. Decoded audio arrives in blocks -- 93 ms of it at once
            // for FLAC on this tablet -- and stepping by elapsed time spreads
            // that block over the frames it will be heard in, instead of
            // showing its last hop and discarding the seven before it. The tap
            // converts the time to samples itself, against the rate it has
            // measured the audio arriving at.
            val now = System.nanoTime()
            val window = tap.takeWindow(now - lastTakeNs)
            if (window == null) {
                // Nothing decoded yet, or less than a sample's worth of time
                // has passed. Either way there is nothing to transform.
                delay(2)
                continue
            }
            lastTakeNs = now
            transforms++
            val mags = fft.analyse(window)
            synchronized(pendingLock) {
                System.arraycopy(mags, 0, pending, 0, minOf(mags.size, pending.size))
            }
            pendingReady.value = true
        }
    }

    /**
     * Advance the bars by [dtSeconds] and return true when the picture changed.
     *
     * Called from the visualiser's frame-clock loop, on the main thread. The
     * smoothing, the bar mapping and the delay ring all live here now; only the
     * FFT is on the analyser thread.
     *
     * This used to be a `delay(16)` loop on `Dispatchers.Default` that bumped a
     * counter the UI watched. `delay(16)` is not the frame clock: on a busy
     * dispatcher it drifts to twenty-odd milliseconds, and since the screen only
     * redrew when that loop said something changed, the visualiser ran at a
     * measured 36 fps on a 60 Hz panel. Driving it from `withFrameNanos` ties
     * one step of easing to one displayed frame, which is what the desktop's
     * render timer does.
     */
    fun tick(dtSeconds: Double, sampleRate: Int, gain: Float): Boolean {
        // Settings are read here rather than captured: moving the inertia
        // slider has to change what is on screen while the finger is still
        // down, and restarting a coroutine per tick would reset the smoothing.
        val inertia = DspSettings.vizInertia.value
        val logScale = DspSettings.vizLogScale.value
        val delayMs = DspSettings.vizDelayMs.value
        // Applied after the EMA, not before: inertia is there to smooth the
        // FFT's own jitter, and running the fade through it too would drag the
        // bars behind the ramp by the inertia time constant.
        val fade = DspSettings.vizFadeGain.value

        // Geometry from the canvases themselves. The smallest bar count of the
        // ones on screen: a count that suits the transport bar is unusable on
        // the 220 dp blackout overlay, whereas the reverse merely costs the
        // wider one detail it can afford. Only one is ever on screen at a time
        // (see [VizOcclusion]); this is what keeps it right if that changes.
        var budget = 0
        var tallest = 1
        for (i in sinks.indices) {
            val b = sinks[i].vizBarBudget
            if (b > 0 && (budget == 0 || b < budget)) budget = b
            val h = sinks[i].vizPixelHeight
            if (h > tallest) tallest = h
        }
        if (budget == 0) budget = SpectrumMapper.VIZ_BANDS
        pixelHeight = tallest

        // Bars: what the pixels can show, stepped down by however much the
        // governor says this device can afford.
        val bands = (budget shr governor.bandShift)
            .coerceIn(SpectrumMapper.MIN_BANDS, SpectrumMapper.VIZ_BANDS)
        mapper.configure(sampleRate, logScale, bands)
        if (mapper.bandCount != barCount) {
            barCount = mapper.bandCount
            // The bars moved to different columns, so nothing known about the
            // old ones says whether the picture changed.
            java.util.Arrays.fill(lastQuantised, -1)
        }
        // The analyser only has to resolve the bins the bar mapping actually
        // reads; above 20 kHz there are none.
        fft.activeBins = mapper.usedBins
        ensureDelayRing(delayMs)

        if (pendingReady.value) {
            synchronized(pendingLock) { mapper.pushSpectrum(pending) }
            // After the copy, never before: the flag is what releases the
            // analyser to overwrite [pending].
            pendingReady.value = false
        }

        // Brightness is deliberately *not* folded in here: on the desktop it
        // colours the bars (VizColor), it does not shorten them.
        val frame = mapper.computeFrame(dtSeconds, inertia, gain = gain * fade)
        publish(frame, delayMs)
        return changedOnScreen()
    }

    /**
     * One displayed frame. Returns true when the picture needs repainting.
     *
     * The governor decides whether this frame carries an update at all; the
     * time of the frames it skipped is carried forward, so the easing still
     * advances by real elapsed time and dropping to 30 Hz changes the bars'
     * settling speed not at all.
     */
    fun onFrame(
        dtSeconds: Double,
        panelHz: Float,
        gain: Float,
        tap: SpectrumTap,
    ): Boolean {
        governor.panelHz = panelHz
        stats(dtSeconds, tap)
        pendingDt += dtSeconds
        if (!governor.onFrame(dtSeconds)) return false
        val dt = pendingDt
        pendingDt = 0.0
        // The tap's rate, not the caller's: the bar-to-frequency tables are
        // built from the rate the analysed samples are actually at, which is
        // the decoder's, and the callers only ever guessed 48 kHz.
        return tick(dt, tap.inputRate, gain)
    }

    private var pendingDt = 0.0

    /** Transforms actually run. Written by the analyser, read by the stats. */
    @Volatile
    private var transforms = 0L
    private var statsElapsed = 0.0
    private var statsAtTransforms = 0L
    private var statsAtFeeds = 0L

    /**
     * One line a second describing what the visualiser is really doing.
     *
     * Off unless someone asks for it -- `adb shell setprop log.tag.VizStats
     * DEBUG` -- so it costs an `isLoggable` check per frame in a normal build.
     * The interesting number is `spectra`: it is what the analyser managed,
     * against `blocks`, which is how often the decoder handed over audio and
     * therefore the ceiling the previous tap was stuck at.
     */
    private fun stats(dtSeconds: Double, tap: SpectrumTap) {
        statsElapsed += dtSeconds
        if (statsElapsed < 1.0) return
        if (android.util.Log.isLoggable(STATS_TAG, android.util.Log.DEBUG)) {
            val spectra = (transforms - statsAtTransforms) / statsElapsed
            val blocks = (tap.feedCount - statsAtFeeds) / statsElapsed
            android.util.Log.d(
                STATS_TAG,
                "panel ${"%.1f".format(governor.displayHz)} fps," +
                    " viz ${"%.1f".format(governor.updateHz)} updates/s," +
                    " ${"%.1f".format(spectra)} spectra/s," +
                    " ${"%.1f".format(blocks)} decoder blocks/s," +
                    " level ${governor.level}, $barCount bars, ${tap.debugState()}",
            )
        }
        statsAtTransforms = transforms
        statsAtFeeds = tap.feedCount
        statsElapsed = 0.0
    }

    /** Repaint every visualiser reading this engine. Main thread. */
    fun invalidate() = invalidateSinks()

    /**
     * True when the bars would render differently than last published.
     *
     * The desktop makes the same check before calling update()
     * (controlbar.py:1477) and quantises to whole pixels, because it paints
     * into an integer-pixel buffer. This quantises to whole pixels too, but it
     * had to earn the right to: while the bars were antialiased rectangles at
     * float coordinates a sub-pixel move was still a visible move, and rounding
     * the check to whole pixels threw away frames that did differ on screen --
     * measured at 412 frames per ten seconds against 587 with the check at
     * quarter-pixel resolution. Now that the bars are snapped to the pixel grid
     * (SpectrumVisualizer.drawBars) the two agree exactly: a frame that lands on
     * the same rows *is* the same pixels, and skipping it costs nothing at all.
     *
     * Through silence, a pause or a held note this stops producing frames
     * outright, which is the point of the check.
     */
    private fun changedOnScreen(): Boolean {
        val h = pixelHeight
        var changed = false
        for (i in 0 until barCount) {
            val q = (bars[i] * h + 0.5f).toInt()
            if (q != lastQuantised[i]) {
                lastQuantised[i] = q
                changed = true
            }
        }
        return changed
    }

    /** Push through the delay ring, then copy out whatever is due now. */
    private fun publish(frame: FloatArray, delayMs: Int) {
        if (delayRing.isEmpty()) {
            frame.copyInto(bars)
            return
        }
        frame.copyInto(delayRing[delayWrite])
        delayWrite = (delayWrite + 1) % delayRing.size
        delayRing[delayWrite].copyInto(bars)
    }

    private fun ensureDelayRing(delayMs: Int) {
        val slots = (delayMs / 16).coerceIn(0, 240)
        if (slots == delayRing.size) return
        delayRing = Array(slots) { FloatArray(SpectrumMapper.VIZ_BANDS) }
        delayWrite = 0
    }

    fun reset() {
        pendingReady.value = false
        mapper.reset()
        java.util.Arrays.fill(bars, 0f)
        java.util.Arrays.fill(lastQuantised, -1)
        pixelHeight = 1
        pendingDt = 0.0
        statsElapsed = 0.0
        governor.reset()
        invalidateSinks()
    }
}

/**
 * The one analyser in the process.
 *
 * There are three visualisers in the app -- the transport bar, the now-playing
 * screen and the blackout overlay -- and two of them are routinely on screen at
 * once, because both of the latter are drawn *over* a shell that keeps the
 * transport bar composed. Each used to build its own [SpectrumEngine], which
 * meant two FFT loops and two frame clocks, and, worse, two readers on the one
 * [SpectrumTap]: `takeWindow()` hands each window to exactly one caller, so the
 * two engines halved each other's update rate and the bars visibly stepped.
 * They also shared the tap's enable flag, so leaving the now-playing screen ran
 * the other engine's dispose handler and switched the tap off underneath the
 * transport bar, which then sat still until playback was toggled.
 *
 * One engine, one analyser, however many visualisers are drawing it.
 */
private object SharedSpectrum {
    val engine = SpectrumEngine()

    /**
     * Visualisers currently on screen, oldest first; the head drives the loops.
     *
     * Snapshot state so that a visualiser appearing or disappearing recomposes
     * the others and the driver role is handed over rather than lost. Written
     * only when a screen opens or closes.
     */
    val subscribers = mutableStateListOf<Any>()
}

/**
 * Join the shared analyser for as long as [enabled] holds, and hand back the
 * engine.
 *
 * The first caller on screen drives [SpectrumEngine.tick] from the frame clock;
 * every caller reads `bars` during the draw that triggers.
 */
@Composable
fun rememberSpectrumEngine(
    enabled: Boolean,
    gain: Float = 1f,
): SpectrumEngine {
    val engine = SharedSpectrum.engine
    val tap = DspSettings.spectrumTap
    val token = remember { Any() }

    // "Bck. Opt." on the desktop: an FFT per frame behind a lock screen is
    // wasted battery, so the analyser stops with the lifecycle unless the user
    // has turned the optimisation off.
    val backgroundOpt by DspSettings.vizBackgroundOpt.collectAsState()
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    var foreground by androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableStateOf(true)
    }
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_START -> foreground = true
                androidx.lifecycle.Lifecycle.Event.ON_STOP -> foreground = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val active = enabled && (foreground || !backgroundOpt)

    DisposableEffect(token, active) {
        if (active) {
            SharedSpectrum.subscribers.add(token)
            tap.retain()
        }
        onDispose {
            if (active) {
                SharedSpectrum.subscribers.remove(token)
                tap.release()
            }
            // Only the last one out resets the engine. The tap itself counts
            // its own readers, so the widget's loop is not switched off here.
            if (SharedSpectrum.subscribers.isEmpty()) engine.reset()
        }
    }

    val driving = active && SharedSpectrum.subscribers.firstOrNull() === token

    LaunchedEffect(driving) {
        if (!driving) return@LaunchedEffect
        engine.run(tap)
    }

    // The frame clock, not a timer. One resume of this loop is one displayed
    // frame, so one step of easing lands on screen per frame instead of
    // whatever a background `delay(16)` happened to deliver -- which measured
    // as 36 fps on a 60 Hz panel.
    val view = androidx.compose.ui.platform.LocalView.current
    LaunchedEffect(driving, gain) {
        if (!driving) return@LaunchedEffect
        var lastNanos = 0L
        var panelHz = 60f
        var sincePanelCheck = Int.MAX_VALUE
        while (true) {
            val now = withFrameNanos { it }
            val dt =
                if (lastNanos == 0L) SpectrumMapper.SPECTRUM_INTERVAL_S
                else (now - lastNanos) / 1_000_000_000.0
            lastNanos = now
            // Re-read about once a second, not per frame: phones switch
            // refresh rate under battery saver and by content, and asking the
            // display for it goes through DisplayManager.
            if (++sincePanelCheck > 60) {
                sincePanelCheck = 0
                panelHz = view.display?.refreshRate ?: 60f
            }
            // Only repaint when the bars would land on different pixels:
            // through a quiet passage that removes most frames outright, the
            // same check the desktop makes before calling update()
            // (controlbar.py:1477).
            if (engine.onFrame(dt, panelHz, gain, tap)) engine.invalidate()
        }
    }

    return engine
}

private const val STATS_TAG = "VizStats"

/**
 * A canvas drawing one engine's spectrum.
 *
 * The engine pulls geometry from these rather than being pushed it during
 * draw, so the bar count is a property of what is on screen instead of what
 * happened to repaint this frame.
 */
internal interface VizSink {
    fun invalidateViz()

    /** Bars this canvas can resolve; 0 until it has been measured. */
    val vizBarBudget: Int

    /** Its height in pixels; 0 until it has been measured. */
    val vizPixelHeight: Int
}
