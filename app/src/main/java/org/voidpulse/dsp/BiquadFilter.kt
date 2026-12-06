package org.voidpulse.dsp

/**
 * A cascade of biquad sections applied to interleaved PCM, standing in for the
 * desktop build's chain of `audioiirfilter` elements (player.py:1983-2017).
 *
 * Direct Form I, matching the difference equation the coefficients are
 * normalised for:
 *
 *     y[n] = b0*x[n] + b1*x[n-1] + b2*x[n-2] - a1*y[n-1] - a2*y[n-2]
 *
 * State is per channel per section, so it survives across buffers -- resetting
 * it mid-stream would click. History is kept in Double even though samples are
 * Float: a Float accumulator loses enough in a high-Q section for the error to
 * be audible after a few seconds of feedback.
 */
class BiquadFilter(private val channels: Int) {

    /**
     * Coefficients and their delay lines, swapped as one.
     *
     * The settings arrive on the main thread while [process] runs on the audio
     * thread, and the two used to be four separate fields: a cascade replaced
     * with a different number of sections could be seen half-updated -- new
     * coefficient array, old state arrays -- which indexes past the end of the
     * shorter one and takes playback down with it. One immutable object behind
     * one volatile reference makes the swap atomic, and costs the audio thread
     * a single read per buffer.
     *
     * The state is a separate object so a coefficient-only change can *share*
     * it with the cascade it replaces. Copying it instead (the previous shape)
     * read the delay lines while the audio thread was writing them, which can
     * tear a set of history values and clicks the EQ on every slider move.
     */
    private class State(sections: Int, channels: Int) {
        // [section][channel] -> x1, x2, y1, y2
        val x1 = Array(sections) { DoubleArray(channels) }
        val x2 = Array(sections) { DoubleArray(channels) }
        val y1 = Array(sections) { DoubleArray(channels) }
        val y2 = Array(sections) { DoubleArray(channels) }
    }

    private class Cascade(val sections: Array<BiquadCoefficients>, val state: State)

    @Volatile
    private var cascade = Cascade(emptyArray(), State(0, channels))

    /** True when there is something to do and the buffer cannot pass through. */
    val isActive: Boolean get() = cascade.sections.isNotEmpty()

    /**
     * Replace the cascade.
     *
     * Sections are matched positionally, so a coefficient change on band 3
     * leaves the other bands' history intact -- the same live-update behaviour
     * as pushing new `b`/`a` properties into the GStreamer elements. Only a
     * change in the *number* of sections builds new delay lines, because only
     * then is the old history meaningless.
     */
    fun setSections(newSections: List<BiquadCoefficients>) {
        val current = cascade
        val sections = newSections.toTypedArray()
        // Same shape: keep the history by *sharing* it with the new cascade.
        // A copy would read the arrays the audio thread is writing (it keeps
        // them in locals for a whole channel pass), so a slider move could
        // splice half of one buffer's state into the next -- a click. Sharing
        // hands the same arrays to whichever cascade is current; nothing is
        // duplicated and nothing is torn.
        cascade = if (sections.size == current.sections.size) {
            Cascade(sections, current.state)
        } else {
            Cascade(sections, State(sections.size, channels))
        }
    }

    /**
     * Build the cascade from EQ bands, dropping the ones the desktop build
     * bypasses: gain-type bands sitting at exactly 0 dB, and any band whose
     * parameters produce a maths error.
     */
    fun setBands(bands: List<EqBand>, fs: Double) {
        setSections(
            bands.mapNotNull { b ->
                if (b.gainDb == 0.0 &&
                    (b.type == EqType.PEAK || b.type == EqType.LOWSHELF || b.type == EqType.HIGHSHELF)
                ) null
                else eqBandCoefficients(fs, b.f0, b.gainDb, b.q, b.type)
            }
        )
    }

    /** Zero the delay lines. Call on seek or format change, not on parameter changes. */
    fun reset() {
        val s = cascade.state
        for (i in s.x1.indices) {
            java.util.Arrays.fill(s.x1[i], 0.0)
            java.util.Arrays.fill(s.x2[i], 0.0)
            java.util.Arrays.fill(s.y1[i], 0.0)
            java.util.Arrays.fill(s.y2[i], 0.0)
        }
    }

    /** Filter [buf] in place. [length] must be a whole number of frames. */
    fun process(buf: FloatArray, length: Int = buf.size) {
        // Read once: a swap halfway through a buffer would apply two different
        // cascades to two halves of it.
        val c = cascade
        val sections = c.sections
        if (sections.isEmpty()) return
        val st = c.state
        for (s in sections.indices) {
            val co = sections[s]
            val sx1 = st.x1[s]; val sx2 = st.x2[s]; val sy1 = st.y1[s]; val sy2 = st.y2[s]
            val b0 = co.b0; val b1 = co.b1; val b2 = co.b2; val a1 = co.a1; val a2 = co.a2
            // One channel at a time with its history in locals: the state
            // stays in registers instead of round-tripping through four
            // arrays per sample, which was the cost of the whole EQ.
            for (ch in 0 until channels) {
                var x1 = sx1[ch]; var x2 = sx2[ch]; var y1 = sy1[ch]; var y2 = sy2[ch]
                var i = ch
                while (i < length) {
                    val x = buf[i].toDouble()
                    val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
                    x2 = x1; x1 = x
                    y2 = y1; y1 = y
                    buf[i] = y.toFloat()
                    i += channels
                }
                sx1[ch] = x1; sx2[ch] = x2; sy1[ch] = y1; sy2[ch] = y2
            }
        }
    }
}
