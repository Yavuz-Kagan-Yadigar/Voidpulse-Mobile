package org.voidpulse.viz

import kotlin.math.log10
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Turns FFT magnitudes into display bar heights.
 *
 * Direct port of the desktop build's mapping stages -- the frequency tables
 * from `ControlBar._precompute_bars` (controlbar.py:1002) and the per-frame
 * pipeline from `Player._compute_viz_frame` (player.py:2565):
 *
 *  1. release one queued spectrum frame at the analyser's own cadence
 *  2. one EMA step towards it, exponent scaled by real elapsed time
 *  3. interpolate [FFT_BANDS] bins to [VIZ_BANDS] bars
 *  4. clip and normalise dB to [0, 1]
 *  5. perceptual gamma
 *  6. scale by the fade ramp's level
 *
 * Everything works in place on preallocated arrays: this runs 60 times a
 * second and per-frame allocation would show up as jank.
 */
class SpectrumMapper {

    private var sampleRate = 48000.0
    private var logScale = true

    /**
     * Bars actually produced, which is not always [VIZ_BANDS].
     *
     * 256 bars is the desktop's count and what a wide layout deserves, but the
     * blackout overlay is 220 dp across and a 720p transport bar is 720 pixels:
     * at that width a "bar" is one pixel with a fractional gap, so most of the
     * mapping and most of the geometry is spent on detail the screen cannot
     * show. The governor also pulls this down when the device is struggling,
     * where it is the largest lever there is -- halving the bars halves the
     * per-bar loop and the vertex count together.
     */
    var bandCount = VIZ_BANDS
        private set

    // Interpolation tables: bar d reads bins [binLo[d]] and [binHi[d]],
    // blended by binFrac[d].
    private val binLo = IntArray(VIZ_BANDS)
    private val binHi = IntArray(VIZ_BANDS)
    private val binFrac = FloatArray(VIZ_BANDS)

    /** Smoothed spectrum, in dB, one entry per FFT band. */
    private val smoothed = FloatArray(FFT_BANDS) { MIN_DB.toFloat() }

    /** Latest raw frame, in dB, that [smoothed] is chasing. */
    private val target = FloatArray(FFT_BANDS) { MIN_DB.toFloat() }

    private val bars = FloatArray(VIZ_BANDS)

    /**
     * One past the highest bin any bar reads.
     *
     * The tables stop at 20 kHz, so at 48 kHz a sixth of the spectrum is never
     * looked at. Everything downstream -- the analyser's dB conversion, the
     * smoothing loop -- is bounded by this instead of by the transform size.
     */
    var usedBins = FFT_BANDS
        private set

    /**
     * The dB-to-height curve, tabulated.
     *
     * Clip, normalise and gamma is one function of one variable that runs 256
     * times a frame, and `Math.pow` on a fractional exponent is a few hundred
     * cycles of it. A table with linear interpolation reproduces it to about
     * 1e-7 -- three orders of magnitude finer than a pixel -- for two loads and
     * a multiply-add.
     */
    private val curve = FloatArray(CURVE_STEPS + 1)
    private var curveGamma = Float.NaN

    init {
        rebuildTables()
        rebuildCurve(VIZ_GAMMA)
    }

    fun configure(
        sampleRate: Int,
        logScale: Boolean = this.logScale,
        bands: Int = this.bandCount,
    ) {
        val n = bands.coerceIn(MIN_BANDS, VIZ_BANDS)
        if (sampleRate == this.sampleRate.toInt() && logScale == this.logScale &&
            n == this.bandCount
        ) return
        this.sampleRate = sampleRate.toDouble()
        this.logScale = logScale
        this.bandCount = n
        rebuildTables()
    }

    /** Drop the smoothing state, e.g. on stop, so the next track starts flat. */
    fun reset() {
        smoothed.fill(MIN_DB.toFloat())
        target.fill(MIN_DB.toFloat())
        bars.fill(0f)
    }

    /** Hand in a fresh analyser frame ([FFT_BANDS] magnitudes in dB). */
    fun pushSpectrum(magnitudesDb: FloatArray) {
        val n = min(magnitudesDb.size, FFT_BANDS)
        System.arraycopy(magnitudesDb, 0, target, 0, n)
        if (n < FFT_BANDS) java.util.Arrays.fill(target, n, FFT_BANDS, MIN_DB.toFloat())
    }

    /**
     * Produce the next frame of bar heights in [0, 1].
     *
     * [dtSeconds] is the real time since the previous call; [inertia] is the
     * EMA factor defined per analyser interval, so raising it to
     * `dt / interval` keeps the settling speed identical whatever the render
     * cadence is. [gain] is the play/pause fade level -- the analyser taps the
     * signal before the volume stage, so a fade never reaches the FFT and has
     * to be applied here or the bars keep dancing through a fade-out.
     */
    fun computeFrame(
        dtSeconds: Double,
        inertia: Float,
        gamma: Float = VIZ_GAMMA,
        gain: Float = 1f,
    ): FloatArray {
        val alpha = inertia.coerceIn(0f, 1f)
        val exp = (dtSeconds / SPECTRUM_INTERVAL_S).coerceIn(0.0, 8.0)
        val ea = when {
            alpha <= 0f -> 0f
            alpha >= 1f -> 1f
            else -> alpha.toDouble().pow(exp).toFloat()
        }

        val eb = 1f - ea
        for (i in 0 until usedBins) {
            smoothed[i] = smoothed[i] * ea + target[i] * eb
        }

        if (gamma != curveGamma) rebuildCurve(gamma)
        val floorDb = MIN_DB.toFloat()
        // dB straight to a table index, so the clip, the normalisation and the
        // gamma are one lookup.
        val toIndex = (-CURVE_STEPS / MIN_DB).toFloat()
        for (d in 0 until bandCount) {
            val a = smoothed[binLo[d]]
            val b = smoothed[binHi[d]]
            val v = (a + (b - a) * binFrac[d]).coerceIn(floorDb, 0f)

            val pos = (v - floorDb) * toIndex
            val k = pos.toInt().coerceIn(0, CURVE_STEPS - 1)
            val f = pos - k
            bars[d] = (curve[k] + (curve[k + 1] - curve[k]) * f) * gain
        }
        return bars
    }

    /**
     * Frequency tables.
     *
     * Log mode spaces the bars evenly in log frequency between 20 Hz and
     * 20 kHz and takes each bar's geometric centre; linear mode spreads the
     * bins evenly up to 20 kHz. Both then split the fractional bin index into
     * a floor and a remainder so the per-frame step is two gathers and a
     * multiply-add rather than an interpolation.
     */
    private fun rebuildTables() {
        val fsHalf = sampleRate / 2.0
        for (d in 0 until bandCount) {
            val frac: Double = if (logScale) {
                val logMin = log10(F_MIN)
                val logRange = log10(F_MAX) - logMin
                val fLo = 10.0.pow(logMin + d.toDouble() / bandCount * logRange)
                val fHi = 10.0.pow(logMin + (d + 1).toDouble() / bandCount * logRange)
                sqrt(fLo * fHi) * FFT_BANDS / fsHalf
            } else {
                d * (F_MAX / fsHalf) * FFT_BANDS / bandCount
            }
            val lo = frac.toInt().coerceIn(0, FFT_BANDS - 1)
            binLo[d] = lo
            binHi[d] = min(lo + 1, FFT_BANDS - 1)
            binFrac[d] = (frac - lo).toFloat()
        }
        val used = binHi[bandCount - 1] + 1
        // A lower sample rate pushes 20 kHz further up the bin range, so bins
        // that were never smoothed can come into use; they would otherwise
        // carry whatever the last configuration left in them.
        if (used > usedBins) {
            java.util.Arrays.fill(smoothed, usedBins, used, MIN_DB.toFloat())
            java.util.Arrays.fill(target, usedBins, used, MIN_DB.toFloat())
        }
        usedBins = used
    }

    /** Tabulate `x^gamma` over the normalised height range. */
    private fun rebuildCurve(gamma: Float) {
        curveGamma = gamma
        if (gamma == 1f) {
            for (k in curve.indices) curve[k] = k.toFloat() / CURVE_STEPS
        } else {
            val g = gamma.toDouble()
            for (k in curve.indices) curve[k] = (k.toDouble() / CURVE_STEPS).pow(g).toFloat()
        }
    }

    companion object {
        /** Display bars at full quality. Mirrors `VIZ_BANDS` in constants.py. */
        const val VIZ_BANDS = 256

        /**
         * Fewer than this and the spectrum stops being one: at 32 bars a whole
         * octave lands in a single column.
         */
        const val MIN_BANDS = 32

        /**
         * Analyser bands.
         *
         * The desktop asks its `spectrum` element for 2048 (`GST_BANDS`), but
         * that is four bins per display bar at the top of the range and eight
         * at the bottom -- resolution the bar mapping throws away immediately.
         * 1024 still leaves every bar oversampled and halves the FFT: a
         * 2048-point transform instead of 4096, so roughly 45% of the work.
         */
        const val FFT_BANDS = 1024

        /** Floor of the displayed dB range (`MIN_DB`). */
        const val MIN_DB = -70.0

        /** Perceptual curve applied to the normalised height (`VIZ_GAMMA`). */
        const val VIZ_GAMMA = 0.7f

        /** The analyser's own cadence: 30 Hz, as the desktop spectrum element. */
        const val SPECTRUM_INTERVAL_S = 1.0 / 30.0

        /**
         * Resolution of the dB-to-height table. 1024 steps over 70 dB is
         * 0.07 dB apart, well inside a pixel once the interpolation is added.
         */
        private const val CURVE_STEPS = 1024

        private const val F_MIN = 20.0
        private const val F_MAX = 20000.0
    }
}
