package org.voidpulse.widget

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.voidpulse.audio.DspSettings
import org.voidpulse.viz.Fft
import org.voidpulse.viz.SpectrumMapper

/**
 * The analyser behind the widget's spectrum.
 *
 * Deliberately not [org.voidpulse.viz.SpectrumEngine]: that one is built to
 * feed a 60 Hz screen and paces itself against the frame clock. A home-screen
 * widget has no frame clock at all -- every frame is a bitmap pushed across
 * Binder to the launcher -- so this runs its own slow loop and does the same
 * two steps by hand: one FFT, one bar mapping, at [FPS] a second.
 *
 * It reads the same [org.voidpulse.viz.SpectrumTap] the app's visualisers do.
 * `takeWindow` hands each window to one caller, so while the app is open the
 * two share: at this rate the widget takes about five of the sixty windows a
 * second the UI would otherwise get, which is not a rate anyone can see.
 */
object WidgetSpectrum {

    /**
     * Frames a second. Every one of them costs a bitmap over Binder, which is
     * why the picture is small and the bars are few -- that budget is what
     * pays for this number.
     */
    const val FPS = 30
    const val FRAME_MS = 1000L / FPS

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val fft = Fft()
    private val mapper = SpectrumMapper()
    private var job: Job? = null

    /** Bar heights in 0..1, written by the loop and read by the painter. */
    @Volatile
    var bars: FloatArray = FloatArray(SpectrumMapper.VIZ_BANDS)
        private set

    /** Zero until the first frame: nothing to draw is better than 256 zeroes. */
    @Volatile
    var barCount: Int = 0
        private set

    /**
     * Start analysing, calling [onFrame] each time the bars move.
     *
     * The tap is retained for as long as this loop runs and released in
     * [stop]. It used to be switched *on* here every frame and never off,
     * because the app's visualisers shared one flag with this loop and turned
     * it off on their way out -- which left the tap running for the life of
     * the process once the widget had ever drawn, and with it the whole
     * per-buffer DSP path. The tap counts its readers now, so both sides can
     * come and go independently.
     */
    fun start(bandCount: Int, onFrame: () -> Unit) {
        stop()
        val tap = DspSettings.spectrumTap
        tap.retain()
        job = scope.launch {
            mapper.reset()
            var last = System.nanoTime()
            while (isActive) {
                val now = System.nanoTime()
                val frameStart = now
                val window = tap.takeWindow(now - last)
                val dt = (now - last) / 1e9
                last = now
                mapper.configure(
                    tap.inputRate,
                    logScale = DspSettings.vizLogScale.value,
                    bands = bandCount,
                )
                if (window != null) mapper.pushSpectrum(fft.analyse(window))
                val frame = mapper.computeFrame(dt, DspSettings.vizInertia.value)
                // The mapper's own count, not the one asked for: it clamps to
                // its floor, and copying out the requested number instead
                // would publish the bottom of the spectrum as if it were all
                // of it -- the top octaves silently missing.
                val n = mapper.bandCount
                bars = frame.copyOf(n)
                barCount = n
                onFrame()
                // Paced from the start of the frame, not from its end: the FFT
                // and the bitmap push are not free, and sleeping a whole frame
                // *after* them lands well under the rate this is set to.
                val spent = (System.nanoTime() - frameStart) / 1_000_000
                delay((FRAME_MS - spent).coerceAtLeast(0))
            }
        }
    }

    fun stop() {
        // Released once per [start], however the loop ended.
        if (job != null) DspSettings.spectrumTap.release()
        job?.cancel()
        job = null
    }
}
