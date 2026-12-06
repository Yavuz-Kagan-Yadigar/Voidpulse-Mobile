package org.voidpulse.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Biquad filter coefficients for the parametric EQ.
 *
 * Direct port of the desktop build's `eq_filters.py`. Every function returns
 * coefficients normalised to a0 = 1, following the Audio EQ Cookbook
 * (Robert Bristow-Johnson).
 *
 * Fidelity note: the Python original relies on float division raising
 * ZeroDivisionError to signal bad parameters, which `eq_band_coefficients`
 * turns into None. Kotlin produces Infinity/NaN instead of throwing, so
 * [BiquadCoefficients.of] checks for non-finite values and returns null —
 * reproducing the Python contract exactly.
 */
data class BiquadCoefficients(
    val b0: Double,
    val b1: Double,
    val b2: Double,
    val a1: Double,
    val a2: Double,
) {
    companion object {
        /** Normalise by a0, or return null if that yields a non-finite value. */
        internal fun of(b0: Double, b1: Double, b2: Double, a0: Double, a1: Double, a2: Double): BiquadCoefficients? {
            val c = BiquadCoefficients(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
            val finite = c.b0.isFinite() && c.b1.isFinite() && c.b2.isFinite() &&
                c.a1.isFinite() && c.a2.isFinite()
            return if (finite) c else null
        }
    }
}

/** Filter types, matching the `EQ_TYPE_*` constants in `constants.py`. */
object EqType {
    const val PEAK = 0
    const val LOWSHELF = 1
    const val HIGHSHELF = 2
    const val LOWPASS = 3
    const val HIGHPASS = 4
    const val NOTCH = 5
}

/** Peaking (bell) filter: boosts or cuts a band centred on f0. */
fun peakingCoefficients(fs: Double, f0: Double, gainDb: Double, q: Double): BiquadCoefficients? {
    val a = Math.pow(10.0, gainDb / 40.0)
    val w0 = 2.0 * PI * f0 / fs
    val alpha = sin(w0) / (2.0 * q)
    val cosW = cos(w0)
    val b1 = -2.0 * cosW
    return BiquadCoefficients.of(
        b0 = 1.0 + alpha * a,
        b1 = b1,
        b2 = 1.0 - alpha * a,
        a0 = 1.0 + alpha / a,
        a1 = b1,
        a2 = 1.0 - alpha / a,
    )
}

/** Low-shelf filter: shifts everything below f0 by gainDb. */
fun lowshelfCoefficients(fs: Double, f0: Double, gainDb: Double, q: Double): BiquadCoefficients? {
    val a = Math.pow(10.0, gainDb / 40.0)
    val w0 = 2.0 * PI * f0 / fs
    val cosW = cos(w0)
    val alpha = sin(w0) / (2.0 * q)
    val sq = 2.0 * sqrt(a) * alpha
    return BiquadCoefficients.of(
        b0 = a * ((a + 1.0) - (a - 1.0) * cosW + sq),
        b1 = 2.0 * a * ((a - 1.0) - (a + 1.0) * cosW),
        b2 = a * ((a + 1.0) - (a - 1.0) * cosW - sq),
        a0 = (a + 1.0) + (a - 1.0) * cosW + sq,
        a1 = -2.0 * ((a - 1.0) + (a + 1.0) * cosW),
        a2 = (a + 1.0) + (a - 1.0) * cosW - sq,
    )
}

/** High-shelf filter: shifts everything above f0 by gainDb. */
fun highshelfCoefficients(fs: Double, f0: Double, gainDb: Double, q: Double): BiquadCoefficients? {
    val a = Math.pow(10.0, gainDb / 40.0)
    val w0 = 2.0 * PI * f0 / fs
    val cosW = cos(w0)
    val alpha = sin(w0) / (2.0 * q)
    val sq = 2.0 * sqrt(a) * alpha
    return BiquadCoefficients.of(
        b0 = a * ((a + 1.0) + (a - 1.0) * cosW + sq),
        b1 = -2.0 * a * ((a - 1.0) + (a + 1.0) * cosW),
        b2 = a * ((a + 1.0) + (a - 1.0) * cosW - sq),
        a0 = (a + 1.0) - (a - 1.0) * cosW + sq,
        a1 = 2.0 * ((a - 1.0) - (a + 1.0) * cosW),
        a2 = (a + 1.0) - (a - 1.0) * cosW - sq,
    )
}

/** 2nd-order low-pass. Gain does not apply. */
fun lowpassCoefficients(fs: Double, f0: Double, q: Double): BiquadCoefficients? {
    val w0 = 2.0 * PI * f0 / fs
    val cosW = cos(w0)
    val alpha = sin(w0) / (2.0 * q)
    return BiquadCoefficients.of(
        b0 = (1.0 - cosW) / 2.0,
        b1 = 1.0 - cosW,
        b2 = (1.0 - cosW) / 2.0,
        a0 = 1.0 + alpha,
        a1 = -2.0 * cosW,
        a2 = 1.0 - alpha,
    )
}

/** 2nd-order high-pass. Gain does not apply. */
fun highpassCoefficients(fs: Double, f0: Double, q: Double): BiquadCoefficients? {
    val w0 = 2.0 * PI * f0 / fs
    val cosW = cos(w0)
    val alpha = sin(w0) / (2.0 * q)
    return BiquadCoefficients.of(
        b0 = (1.0 + cosW) / 2.0,
        b1 = -(1.0 + cosW),
        b2 = (1.0 + cosW) / 2.0,
        a0 = 1.0 + alpha,
        a1 = -2.0 * cosW,
        a2 = 1.0 - alpha,
    )
}

/** Notch (band-stop): rejects a narrow band at f0. Gain does not apply. */
fun notchCoefficients(fs: Double, f0: Double, q: Double): BiquadCoefficients? {
    val w0 = 2.0 * PI * f0 / fs
    val cosW = cos(w0)
    val alpha = sin(w0) / (2.0 * q)
    val b1 = -2.0 * cosW
    return BiquadCoefficients.of(
        b0 = 1.0,
        b1 = b1,
        b2 = 1.0,
        a0 = 1.0 + alpha,
        a1 = b1,
        a2 = 1.0 - alpha,
    )
}

/**
 * Coefficients for one EQ band, dispatched on [filterType].
 *
 * Returns null if the parameters produce a maths error (e.g. f0 at or above
 * Nyquist). Unknown types fall back to peaking, matching the Python dispatch.
 */
fun eqBandCoefficients(
    fs: Double,
    f0: Double,
    gainDb: Double,
    q: Double,
    filterType: Int,
): BiquadCoefficients? = when (filterType) {
    EqType.LOWSHELF -> lowshelfCoefficients(fs, f0, gainDb, q)
    EqType.HIGHSHELF -> highshelfCoefficients(fs, f0, gainDb, q)
    EqType.LOWPASS -> lowpassCoefficients(fs, f0, q)
    EqType.HIGHPASS -> highpassCoefficients(fs, f0, q)
    EqType.NOTCH -> notchCoefficients(fs, f0, q)
    else -> peakingCoefficients(fs, f0, gainDb, q)
}
