package org.voidpulse.viz

import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.min

/**
 * Real-input FFT with a Hann window, producing magnitudes in dBFS.
 *
 * Stands in for the desktop build's `spectrum` GStreamer element. Android's
 * own [android.media.audiofx.Visualizer] is deliberately not used: it is
 * 8-bit, capped at 1024 samples, and needs `RECORD_AUDIO` -- a microphone
 * permission on a music player is a red flag in review, and the resolution
 * would be a downgrade besides.
 *
 * This is not bit-identical to the GStreamer element (window and scaling
 * details differ), and does not need to be: the stages that shape what the
 * user sees -- bin-to-bar mapping, inertia, normalisation, gamma -- are ported
 * exactly in [SpectrumMapper]. This only has to deliver a comparable spectrum.
 *
 * Radix-2 Cooley-Tukey, iterative, with the twiddle factors and bit-reversal
 * permutation precomputed: one analyser frame allocates nothing.
 */
class Fft(private val size: Int = SpectrumMapper.FFT_BANDS * 2) {

    private val re = FloatArray(size)
    private val im = FloatArray(size)
    private val window = FloatArray(size)
    private val reverse = IntArray(size)
    private val cosTable = FloatArray(size / 2)
    private val sinTable = FloatArray(size / 2)
    private val magnitudes = FloatArray(size / 2)

    /**
     * How many bins the caller actually reads.
     *
     * The bar mapping stops at 20 kHz, which at 48 kHz is bin 843 of 1024 --
     * the remaining sixth was being converted to dB every frame and thrown
     * away. The transform itself still covers the whole spectrum; only the
     * magnitude stage is trimmed, and the bins past the cut keep the floor
     * value so a caller that reads them anyway sees silence rather than
     * whatever was there last.
     */
    @Volatile
    var activeBins: Int = size / 2
        set(value) {
            val v = value.coerceIn(1, size / 2)
            if (v == field) return
            field = v
            java.util.Arrays.fill(magnitudes, v, size / 2, SpectrumMapper.MIN_DB.toFloat())
        }

    init {
        require(size > 0 && size and (size - 1) == 0) { "FFT size must be a power of two" }

        for (i in 0 until size) {
            // Periodic Hann: sidelobes low enough that a pure tone does not
            // smear across neighbouring display bars.
            window[i] = (0.5 - 0.5 * cos(2.0 * Math.PI * i / size)).toFloat()
        }
        var j = 0
        for (i in 0 until size) {
            reverse[i] = j
            var bit = size shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j or bit
        }
        for (i in 0 until size / 2) {
            val angle = -2.0 * Math.PI * i / size
            cosTable[i] = cos(angle).toFloat()
            sinTable[i] = kotlin.math.sin(angle).toFloat()
        }
    }

    /**
     * Analyse [samples] (mono, at least [size] values from [offset]) and return
     * magnitudes in dBFS, floored at [SpectrumMapper.MIN_DB].
     *
     * The returned array is reused between calls.
     */
    fun analyse(samples: FloatArray, offset: Int = 0): FloatArray {
        val n = min(size, samples.size - offset)
        for (i in 0 until n) re[reverse[i]] = samples[offset + i] * window[i]
        for (i in n until size) re[reverse[i]] = 0f
        java.util.Arrays.fill(im, 0f)

        var len = 2
        while (len <= size) {
            val step = size / len
            val half = len / 2
            var i = 0
            while (i < size) {
                var k = 0
                for (jj in i until i + half) {
                    val wr = cosTable[k]
                    val wi = sinTable[k]
                    val idx = jj + half
                    val tr = re[idx] * wr - im[idx] * wi
                    val ti = re[idx] * wi + im[idx] * wr
                    re[idx] = re[jj] - tr
                    im[idx] = im[jj] - ti
                    re[jj] += tr
                    im[jj] += ti
                    k += step
                }
                i += len
            }
            len = len shl 1
        }

        // Coherent gain of the Hann window is 0.5, so undo it to keep a
        // full-scale sine reading near 0 dBFS instead of -6.
        val scale = 2.0f / (size * 0.5f)
        // Squared, so the magnitude never needs a square root: dB from power is
        // 10*log10 instead of 20*log10, and the result is identical. `hypot` in
        // particular is not an intrinsic on ART -- it carries overflow-safe
        // scaling this can never need, at a few times the cost of the multiply.
        val powerScale = (scale * scale).toDouble()
        val floorDb = SpectrumMapper.MIN_DB.toFloat()
        for (i in 0 until activeBins) {
            val power = re[i] * re[i] + im[i] * im[i]
            magnitudes[i] =
                if (power <= 1e-18f) floorDb
                else (10.0 * log10(power * powerScale)).toFloat().coerceAtLeast(floorDb)
        }
        return magnitudes
    }
}
