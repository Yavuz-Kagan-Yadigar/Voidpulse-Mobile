package org.voidpulse.audio

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The balance stage against the real `audiopanorama` element.
 *
 * The fixture was captured by pushing known stereo frames through a live
 * GStreamer pipeline configured exactly as `player.py:1845-1851` configures it
 * (method=0, panorama = balance/100), so this pins the Kotlin port to the
 * element the desktop runs rather than to an assumed pan law.
 *
 * That distinction mattered: method=0 turned out to cross-mix (panning left
 * folds the right channel into the left) instead of merely attenuating the far
 * channel, which is what a "simple" pan usually means.
 */
class BalanceParityTest {

    private data class Case(
        val balance: Int,
        val inL: Float, val inR: Float,
        val outL: Float, val outR: Float,
    )

    private fun cases(): List<Case> =
        javaClass.classLoader!!.getResourceAsStream("panorama_reference.csv")!!
            .bufferedReader().readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .map { line ->
                val f = line.split(';')
                Case(
                    balance = f[0].toInt(),
                    inL = parseHex(f[1]), inR = parseHex(f[2]),
                    outL = parseHex(f[3]), outR = parseHex(f[4]),
                )
            }

    /** Hex float literals survive the Python -> Kotlin trip without rounding. */
    private fun parseHex(s: String): Float = java.lang.Double.parseDouble(s).toFloat()

    @Test
    fun `matches the gst audiopanorama element`() {
        val all = cases()
        assertTrue("fixture is empty", all.size > 50)
        for (c in all) {
            val chain = DspChain().apply { onFormat(44100, 2); setBalance(c.balance) }
            val buf = floatArrayOf(c.inL, c.inR)
            // The matrix alone: the chain's gain staging is a separate stage
            // (pinned by DspChainTest), and this fixture is the pan law.
            chain.applyBalance(buf, buf.size)
            // Float arithmetic in a different order can differ in the last ulp;
            // the element itself works in float, so the tolerance is scaled to
            // the magnitude rather than absolute.
            val tol = 1e-6f * maxOf(1f, abs(c.outL), abs(c.outR))
            assertEquals("L @ balance=${c.balance} in=(${c.inL},${c.inR})",
                c.outL, buf[0], tol)
            assertEquals("R @ balance=${c.balance} in=(${c.inL},${c.inR})",
                c.outR, buf[1], tol)
        }
    }

    @Test
    fun `centre is a bit-exact pass-through`() {
        val chain = DspChain().apply { onFormat(44100, 2); setBalance(0) }
        val buf = floatArrayOf(0.3f, -0.7f, 1f, -1f)
        val copy = buf.copyOf()
        chain.process(buf, buf.size)
        assertArrayEqualsExact(copy, buf)
    }

    private fun assertArrayEqualsExact(expected: FloatArray, actual: FloatArray) {
        for (i in expected.indices) {
            assertEquals("sample $i", expected[i].toDouble(), actual[i].toDouble(), 0.0)
        }
    }
}
