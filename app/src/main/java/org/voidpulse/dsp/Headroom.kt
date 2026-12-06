package org.voidpulse.dsp

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** One parametric EQ band. Mirrors the `(f0, gain, q, type)` tuples in player.py. */
data class EqBand(
    val f0: Double,
    val gainDb: Double,
    val q: Double,
    val type: Int = EqType.PEAK,
)

/**
 * Automatic EQ headroom, ported from `player.py:1378-1474`.
 *
 * Summing the per-band gain sliders would be wrong in both directions:
 * overlapping bands reinforce each other beyond either slider, while
 * well-separated bands never add up at all. So we evaluate the actual cascaded
 * biquad response -- the same coefficients that feed the filters -- on a log
 * frequency grid and take its peak.
 */
object Headroom {

    // Mirrors constants.py
    const val EQ_FREQ_MIN = 20.0
    const val EQ_FREQ_MAX = 22000.0
    const val EQ_Q_MAX = 10.0

    // Mirrors Player._NYQUIST_MARGIN / _PROBE_PER_PEAK / _PROBE_MIN_POINTS
    private const val NYQUIST_MARGIN = 0.4995
    private const val PROBE_PER_PEAK = 8.0
    private const val PROBE_MIN_POINTS = 64

    /**
     * Log-spaced probe frequencies (Hz).
     *
     * Resolution is derived rather than picked: a band at [EQ_Q_MAX] has a
     * -3 dB bandwidth of f0/Q, so its narrowest possible peak spans
     * log10(1 + 1/EQ_Q_MAX) decades. Sampling that at [PROBE_PER_PEAK] points
     * guarantees the peak is never missed between grid points, at any fs.
     */
    fun probeGrid(fs: Double): DoubleArray {
        val lo = EQ_FREQ_MIN
        val hi = min(EQ_FREQ_MAX, fs * NYQUIST_MARGIN)
        if (hi <= lo) return doubleArrayOf(lo)

        val decades = log10(hi / lo)
        val perDecade = PROBE_PER_PEAK / log10(1.0 + 1.0 / EQ_Q_MAX)
        val n = max(PROBE_MIN_POINTS.toDouble(), ceil(decades * perDecade)).toInt()

        // numpy.logspace == 10 ** linspace(...), and linspace pins its last
        // element to the stop value rather than accumulating step error.
        val start = log10(lo)
        val stop = log10(hi)
        val out = DoubleArray(n)
        if (n == 1) {
            out[0] = Math.pow(10.0, start)
            return out
        }
        val step = (stop - start) / (n - 1)
        for (i in 0 until n) out[i] = Math.pow(10.0, start + i * step)
        out[n - 1] = Math.pow(10.0, stop)
        return out
    }

    /**
     * Attenuation (dB, >= 0) needed so the EQ chain cannot exceed 0 dBFS.
     *
     * Returns 0.0 when the EQ is disabled or the chain is net-attenuating --
     * cuts must not be turned into a volume boost.
     */
    fun eqHeadroomDb(bands: List<EqBand>, fs: Double, eqEnabled: Boolean): Double {
        if (!eqEnabled || bands.isEmpty()) return 0.0

        val grid = probeGrid(fs)
        val mag = DoubleArray(grid.size) { 1.0 }

        for (band in bands) {
            // Gain-type bands sitting at exactly 0 dB are bypassed in the
            // filter chain too (player.py:1607), so they contribute nothing.
            if (band.gainDb == 0.0 &&
                (band.type == EqType.PEAK || band.type == EqType.LOWSHELF || band.type == EqType.HIGHSHELF)
            ) continue

            val c = eqBandCoefficients(fs, band.f0, band.gainDb, band.q, band.type) ?: continue

            for (i in grid.indices) {
                val w = 2.0 * Math.PI * grid[i] / fs
                // z1 = exp(-jw), z2 = z1^2
                val z1r = cos(w); val z1i = -sin(w)
                val z2r = z1r * z1r - z1i * z1i
                val z2i = 2.0 * z1r * z1i

                val numR = c.b0 + c.b1 * z1r + c.b2 * z2r
                val numI = c.b1 * z1i + c.b2 * z2i
                val denR = 1.0 + c.a1 * z1r + c.a2 * z2r
                val denI = c.a1 * z1i + c.a2 * z2i

                // |num/den| -- hypot keeps this stable at the extremes of the grid
                val h = hypot(numR, numI) / hypot(denR, denI)
                // numpy nan_to_num(h, nan=1.0, posinf=1.0)
                mag[i] *= if (h.isNaN() || h == Double.POSITIVE_INFINITY) 1.0 else h
            }
        }

        var peak = Double.NEGATIVE_INFINITY
        for (v in mag) if (v > peak) peak = v
        if (!peak.isFinite() || peak <= 1.0) return 0.0
        return 20.0 * log10(peak)
    }

    /**
     * Magnitude response of the cascade in dB, for the EQ graph.
     *
     * Shares the skip rules with [eqHeadroomDb] so the curve the user sees is
     * the curve the audio actually gets -- a 0 dB gain band is bypassed in
     * both, and a band whose parameters are unusable is dropped in both.
     */
    fun responseDb(bands: List<EqBand>, fs: Double, freqs: DoubleArray): DoubleArray {
        val out = DoubleArray(freqs.size)
        val mag = DoubleArray(freqs.size) { 1.0 }
        for (band in bands) {
            if (band.gainDb == 0.0 &&
                (band.type == EqType.PEAK || band.type == EqType.LOWSHELF || band.type == EqType.HIGHSHELF)
            ) continue
            val c = eqBandCoefficients(fs, band.f0, band.gainDb, band.q, band.type) ?: continue
            for (i in freqs.indices) {
                val w = 2.0 * Math.PI * freqs[i] / fs
                val z1r = cos(w); val z1i = -sin(w)
                val z2r = z1r * z1r - z1i * z1i
                val z2i = 2.0 * z1r * z1i
                val numR = c.b0 + c.b1 * z1r + c.b2 * z2r
                val numI = c.b1 * z1i + c.b2 * z2i
                val denR = 1.0 + c.a1 * z1r + c.a2 * z2r
                val denI = c.a1 * z1i + c.a2 * z2i
                val h = hypot(numR, numI) / hypot(denR, denI)
                mag[i] *= if (h.isNaN() || h == Double.POSITIVE_INFINITY) 1.0 else h
            }
        }
        for (i in out.indices) out[i] = 20.0 * log10(mag[i].coerceAtLeast(1e-12))
        return out
    }

    /** Log-spaced frequencies for drawing, independent of the probe grid. */
    fun graphFrequencies(count: Int, fs: Double): DoubleArray {
        val lo = EQ_FREQ_MIN
        val hi = min(EQ_FREQ_MAX, fs * NYQUIST_MARGIN)
        val start = log10(lo); val stop = log10(hi)
        val step = (stop - start) / (count - 1)
        return DoubleArray(count) { Math.pow(10.0, start + it * step) }
    }

    /**
     * Worst-case sample gain of the mid/side width matrix, dB (>= 0).
     *
     * [StereoWidth] computes L' = 0.5(1+w)L + 0.5(1-w)R with
     * w = (width + 100)/100, so for w > 1 the largest output for input peaks
     * of P is w*P, reached on fully anti-phase material. That gain sits
     * *after* the preamp and EQ, so it has to join the same headroom budget
     * or a widened image clips even with a flat EQ. Narrowing (w <= 1) can
     * only lower peaks and contributes nothing.
     *
     * Mono content is skipped: the side signal is identically zero, so the
     * matrix is unity for any w. Unknown channel counts keep the bound.
     *
     * Ported from `_stereo_width_headroom_db` (player.py, commit 2151123).
     */
    fun stereoWidthHeadroomDb(width: Int, enabled: Boolean, channelCount: Int): Double {
        if (!enabled || channelCount == 1) return 0.0
        val w = (width.coerceIn(-100, 100) + 100) / 100.0
        if (w <= 1.0) return 0.0
        return 20.0 * log10(w)
    }

    /**
     * Worst-case sample gain of the balance matrix, dB (>= 0).
     *
     * [org.voidpulse.audio.DspChain]'s balance stage cross-mixes at
     * |pan| = a: the favoured channel becomes L + a*R, so for single-channel
     * peaks of P it can reach (1 + a)P, and at full pan both channels are
     * summed (+6.02 dB). The other channel is only scaled down, so the
     * favoured one is the bound.
     *
     * The desktop's headroom budget does not include its panorama stage; this
     * one does, because the user asked for balance to be safe and it is a
     * post-preamp gain exactly like the EQ and the width matrix.
     */
    fun balanceHeadroomDb(balance: Int): Double {
        val a = abs(balance.coerceIn(-100, 100)) / 100.0
        if (a == 0.0) return 0.0
        return 20.0 * log10(1.0 + a)
    }

    /**
     * Linear gain for the preamp stage, ported from `_effective_preamp_linear`.
     *
     * The preamp sits *before* the filters, so pulling it down by the chain's
     * peak lands the loudest point of the EQ curve at 0 dBFS instead of well
     * above it.
     *
     * [headroomDb] is the *combined* peak of everything the preamp feeds: the
     * EQ cascade ([eqHeadroomDb]) plus the mid/side width matrix
     * ([stereoWidthHeadroomDb]). The desktop applies it whenever the chain has
     * net positive gain, limiter or not (player.py, commit 2151123): gain
     * staging is not dynamics processing, and leaving it to the Limiter switch
     * meant boosted profiles hard-clipped in the final F32 -> S16 conversion --
     * heard as "less dynamic range" than a player that stages gain internally.
     *
     * When the limiter *is* on, the pull-down is padded by its ceiling, so the
     * brick wall stays a last-resort safety net instead of shaving every loud
     * transient.
     *
     * The loudness-norm gain shares this headroom budget rather than being an
     * independent offset: a loud track's negative gain already pulls the signal
     * away from 0 dBFS before the EQ sees it, so subtracting the full headroom
     * on top would cut twice for the same protection.
     */
    fun effectivePreampLinear(
        preampDb: Double,
        headroomDb: Double,
        limiterEnabled: Boolean,
        loudnessNormEnabled: Boolean,
        trackGainDb: Double,
    ): Double {
        var db = preampDb
        val loudGain = if (loudnessNormEnabled) trackGainDb else 0.0
        var headroom = headroomDb
        if (limiterEnabled && headroom > 0.0) {
            headroom += abs(Limiter.LIMITER_CEILING_DBFS)
        }
        db -= max(0.0, headroom + loudGain)
        db += loudGain
        return Math.pow(10.0, db / 20.0)
    }
}
