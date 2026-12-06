package org.voidpulse.audio

import android.util.Log
import kotlin.math.ceil

/**
 * Streaming sample-rate conversion through libsoxr, at VHQ.
 *
 * This is the whole reason libsoxr is vendored: the rule the desktop build
 * follows -- and the one this port was explicitly held to -- is that sample
 * rate conversion is *ours*, never the platform's. The output is opened at a
 * rate the device actually declares, and whatever difference is left is closed
 * here, in the same library and at the same quality setting the desktop uses
 * (resampler.py:109, `quality='VHQ'`).
 *
 * One instance owns one native stream and is not thread-safe; the audio path
 * uses it from a single thread.
 */
class Soxr private constructor(
    private var handle: Long,
    val inRate: Int,
    val outRate: Int,
    val channels: Int,
) {

    /** Interleaved output, grown as needed and reused across buffers. */
    private var out = FloatArray(0)

    val ratio: Double get() = outRate.toDouble() / inRate.toDouble()

    /** Scratch for the native side's {consumed, produced} report. */
    private val counts = IntArray(2)

    /**
     * Resample [inFrames] frames of interleaved float from [input].
     *
     * Returns a buffer this instance owns, valid until the next call, and the
     * number of frames written to it -- the array itself is longer. A frame
     * count of -1 means the native call failed.
     *
     * The loop is not defensive padding: soxr takes only as much input as its
     * output buffer has room for, so the buffer is grown and the conversion
     * resumed from where it stopped rather than assuming one call suffices.
     */
    fun process(input: FloatArray, inFrames: Int): Pair<FloatArray, Int> =
        convert(input, inFrames)

    /**
     * Push the filter's tail out at end of stream.
     *
     * Without this the last few milliseconds of every track stay inside the
     * filter -- inaudible on its own, but on a gapless album it is a gap.
     */
    fun drain(): Pair<FloatArray, Int> = convert(null, 0)

    private fun convert(input: FloatArray?, inFrames: Int): Pair<FloatArray, Int> {
        ensureCapacity(estimateFrames(inFrames))
        var inPos = 0
        var outPos = 0
        // A hang here is a hang on the audio thread. The loop is expected to
        // converge in a handful of rounds -- every non-progressing round grows
        // the output buffer -- but the invariant that guarantees it lives in
        // estimateFrames(), one edit away. Failing the buffer (which the sink
        // already handles by dropping it) is better than never returning.
        var spins = 0
        while (true) {
            if (++spins > MAX_SPINS) {
                Log.e(TAG, "soxr made no progress in $MAX_SPINS rounds; failing this buffer")
                return out to -1
            }
            val capacity = out.size / channels - outPos
            if (capacity <= 0) {
                ensureCapacity(out.size / channels * 2)
                continue
            }
            val rc = nativeProcess(
                handle, input, inPos, inFrames - inPos, out, outPos, capacity, counts,
            )
            if (rc != 0) return out to -1
            inPos += counts[0]
            outPos += counts[1]
            if (inPos >= inFrames) {
                // A full output buffer can hold back frames even after all the
                // input is in, so keep going while it is still producing.
                if (counts[1] < capacity) return out to outPos
                ensureCapacity(out.size / channels * 2)
            } else if (counts[0] == 0 && counts[1] == 0) {
                // No progress with input left: only more room can help.
                ensureCapacity(out.size / channels * 2)
            }
        }
    }

    /** Ratio plus the filter's delay, the size one call is expected to need. */
    private fun estimateFrames(inFrames: Int): Int =
        ceil(inFrames * ratio).toInt() + ceil(nativeDelay(handle)).toInt() + 64

    private fun ensureCapacity(frames: Int) {
        val needed = frames * channels
        if (out.size < needed) out = out.copyOf(needed)
    }

    /** Drop the filter state after a seek, keeping the configuration. */
    fun clear() {
        if (handle != 0L) nativeClear(handle)
    }

    fun release() {
        if (handle != 0L) {
            nativeDelete(handle)
            handle = 0L
        }
    }

    private external fun nativeProcess(
        handle: Long,
        input: FloatArray?, inOffsetFrames: Int, inFrames: Int,
        output: FloatArray, outOffsetFrames: Int, outCapacityFrames: Int,
        counts: IntArray,
    ): Int

    private external fun nativeClear(handle: Long)
    private external fun nativeDelete(handle: Long)
    private external fun nativeDelay(handle: Long): Double

    companion object {
        private const val TAG = "VoidPulseSoxr"

        /**
         * Rounds of `soxr_process` before the buffer is declared stuck.
         *
         * Each round either consumes input, produces output, or doubles the
         * output buffer, so a real conversion converges in a few dozen at the
         * very worst; this is far past that and still finite.
         */
        private const val MAX_SPINS = 256

        private val ready: Boolean by lazy {
            runCatching { System.loadLibrary("voidpulse_audio") }
                .onFailure { Log.e(TAG, "native library unavailable", it) }
                .isSuccess
        }

        /**
         * Open a converter, or null when the rates are equal (nothing to do),
         * the arguments make no sense, or the native side failed.
         *
         * Returning null for equal rates is the bypass the desktop has as an
         * explicit branch: with no conversion in the path not a single sample
         * is touched.
         */
        fun create(inRate: Int, outRate: Int, channels: Int): Soxr? {
            if (!ready) return null
            if (inRate <= 0 || outRate <= 0 || channels <= 0) return null
            if (inRate == outRate) return null
            val instance = Soxr(0L, inRate, outRate, channels)
            instance.handle = instance.nativeCreate(inRate, outRate, channels)
            return if (instance.handle == 0L) null else instance
        }
    }

    private external fun nativeCreate(inRate: Int, outRate: Int, channels: Int): Long
}
