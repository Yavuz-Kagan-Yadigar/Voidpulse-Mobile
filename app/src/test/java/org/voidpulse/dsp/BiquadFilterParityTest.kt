package org.voidpulse.dsp

import kotlin.math.abs
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Parity test against the real GStreamer `audioiirfilter` element.
 *
 * Coefficients and input samples were pushed through an actual pipeline and
 * the output captured (see scratchpad/gen_iir_fixture.py), so this pins the
 * Kotlin difference equation to measured behaviour -- including whichever
 * direct form GStreamer uses internally.
 *
 * The tolerance is not bit-exact on purpose: GStreamer accumulates in Float
 * where this accumulates in Double, so the two drift in the low bits of a
 * recursive filter. The bar is that the difference stays far below anything
 * audible, and far below what a wrong sign or a swapped coefficient produces.
 */
class BiquadFilterParityTest {

    private data class Chain(
        val name: String,
        val sections: List<BiquadCoefficients>,
        val input: FloatArray,
        val expected: FloatArray,
    )

    private fun samples(s: String) =
        s.split(',').map { java.lang.Double.parseDouble(it).toFloat() }.toFloatArray()

    private fun loadChains(): List<Chain> {
        val stream = javaClass.classLoader!!.getResourceAsStream("iir_reference.csv")
            ?: error("iir_reference.csv not on the test classpath")
        return stream.bufferedReader().useLines { lines ->
            lines.filterNot { it.isBlank() || it.startsWith("#") }.map { line ->
                val p = line.split(';')
                Chain(
                    name = p[0],
                    sections = p[1].split('|').map { c ->
                        val f = c.split(':').map(String::toDouble)
                        BiquadCoefficients(f[0], f[1], f[2], f[3], f[4])
                    },
                    input = samples(p[2]),
                    expected = samples(p[3]),
                )
            }.toList()
        }
    }

    @Test
    fun `cascade output tracks the gst audioiirfilter chain`() {
        val chains = loadChains()
        assertTrue("fixture looks empty -- regenerate it", chains.isNotEmpty())

        for (c in chains) {
            val filter = BiquadFilter(channels = 2)
            filter.setSections(c.sections)
            val buf = c.input.copyOf()
            filter.process(buf)

            var maxErr = 0.0
            var peak = 0.0
            for (i in c.expected.indices) {
                maxErr = maxOf(maxErr, abs(buf[i] - c.expected[i]).toDouble())
                peak = maxOf(peak, abs(c.expected[i]).toDouble())
            }
            val errDb = 20.0 * Math.log10(maxErr / peak.coerceAtLeast(1e-12))
            println("BiquadFilterParityTest: ${c.name} maxErr=$maxErr (${"%.1f".format(errDb)} dB below peak)")
            // -120 dB is ~20 bits down: comfortably below the 16-bit noise
            // floor, and orders of magnitude tighter than any real mistake.
            assertTrue(
                "${c.name}: diverged from audioiirfilter by $maxErr (${errDb} dB below peak)",
                errDb < -120.0,
            )
        }
    }

    @Test
    fun `an empty cascade is a pass-through`() {
        val f = BiquadFilter(2)
        assertTrue(!f.isActive)
        val buf = floatArrayOf(0.1f, -0.2f, 0.3f, -0.4f)
        val copy = buf.copyOf()
        f.process(buf)
        for (i in buf.indices) assertTrue(buf[i] == copy[i])
    }

    @Test
    fun `zero-gain bands are dropped from the cascade`() {
        val f = BiquadFilter(2)
        f.setBands(
            listOf(
                EqBand(1000.0, 0.0, 1.0, EqType.PEAK),       // bypassed
                EqBand(200.0, 0.0, 0.7, EqType.LOWSHELF),    // bypassed
                EqBand(60.0, 0.0, 0.707, EqType.HIGHPASS),   // kept: gain is n/a
            ),
            48000.0,
        )
        assertTrue("only the high-pass should survive", f.isActive)
        val g = BiquadFilter(2)
        g.setBands(listOf(EqBand(1000.0, 0.0, 1.0, EqType.PEAK)), 48000.0)
        assertTrue("an all-bypassed cascade is inactive", !g.isActive)
    }
}
