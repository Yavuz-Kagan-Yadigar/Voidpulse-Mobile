package org.voidpulse.dsp

/**
 * Brick-wall limiter, standing in for the desktop build's `audiodynamic`
 * element (player.py:1866-1893).
 *
 * That element is configured as a hard-knee compressor with ratio = 0.0, which
 * makes its transfer function
 *
 *     out = threshold + (in - threshold) * ratio
 *
 * collapse to a hard clip at +/- threshold. This was confirmed by pushing known
 * samples through the real GStreamer element rather than read off its source
 * (see scratchpad/gen_limiter_fixture.py, and `limiter_reference.csv`).
 *
 * Placement matters: this sits *after* the stereo-width stage, because M/S
 * widening adds up to +6 dB and a limiter ahead of it could not catch those
 * overs.
 */
class Limiter(ceilingDbFs: Double = LIMITER_CEILING_DBFS) {

    /**
     * Linear ceiling. Narrowed to Float deliberately -- the GStreamer element
     * carries it as a single-precision value, so a Double threshold here would
     * clip a hair higher than the desktop build does.
     */
    val threshold: Float = Math.pow(10.0, ceilingDbFs / 20.0).toFloat()

    /** Clip [buf] in place. Returns the number of samples that were limited. */
    fun process(buf: FloatArray, length: Int = buf.size): Int {
        var clipped = 0
        for (i in 0 until length) {
            val v = buf[i]
            if (v > threshold) {
                buf[i] = threshold
                clipped++
            } else if (v < -threshold) {
                buf[i] = -threshold
                clipped++
            }
        }
        return clipped
    }

    companion object {
        /** Mirrors `LIMITER_CEILING_DBFS` in constants.py. */
        const val LIMITER_CEILING_DBFS = -1.0
    }
}
