package org.voidpulse.dsp

/**
 * Mid/side stereo width, ported from `player_dsp.py`'s `_StereoWidthBin`.
 *
 * With M = (L+R)/2 and S = w*(L-R)/2, the outputs are L' = M+S and R' = M-S.
 * The matrix is applied in place ([processInPlace]) so a steady-state frame
 * allocates nothing, which matters in an audio callback.
 */
class StereoWidth(width: Int = 50) {

    /** -100 -> mono, 0 -> unity, +100 -> widest. */
    var width: Int = width.coerceIn(-100, 100)
        set(value) { field = value.coerceIn(-100, 100) }

    /** Matrix coefficient derived from [width]. */
    val factor: Double get() = (width + 100) / 100.0

    /** True when the matrix is a no-op and the buffer can pass through untouched. */
    val isUnity: Boolean get() = kotlin.math.abs(factor - 1.0) < 2e-6

    /**
     * Apply the width matrix to [length] interleaved F32 stereo samples of
     * [buf], in place.
     *
     * In place because this runs on the audio thread: the previous shape
     * returned a fresh array and the caller handed it a copy of the buffer, so
     * a steady stream of music allocated two arrays per decoded block -- the
     * class docstring promised the opposite. Nothing here needs the input
     * again once a frame is written, so no scratch is needed either.
     *
     * A [length] that is not whole stereo frames is left alone, matching the
     * Python probe's `OK` return.
     */
    fun processInPlace(buf: FloatArray, length: Int, w: Double = factor) {
        if (length < 2 || length % 2 != 0) return
        // The Python side multiplies a float32 array by a Python float, which
        // numpy narrows to float32 before the multiply -- so narrow here too.
        val halfW = (0.5 * w).toFloat()
        var i = 0
        while (i + 1 < length) {
            val l = buf[i]
            val r = buf[i + 1]
            val m = (l + r) * 0.5f
            val sSide = (l - r) * halfW
            buf[i] = m + sSide
            buf[i + 1] = m - sSide
            i += 2
        }
    }

    /**
     * The same matrix over a copy, for the parity tests.
     *
     * Returns null for a buffer that is not whole stereo frames -- the caller
     * passes it through unchanged.
     */
    fun process(src: FloatArray, w: Double = factor): FloatArray? {
        if (src.size < 2 || src.size % 2 != 0) return null
        return src.copyOf().also { processInPlace(it, it.size, w) }
    }
}
