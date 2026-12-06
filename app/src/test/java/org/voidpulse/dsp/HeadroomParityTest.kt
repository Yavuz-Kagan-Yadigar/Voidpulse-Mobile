package org.voidpulse.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Parity test against `player.py`'s `_eq_headroom_db` and
 * `_effective_preamp_linear`.
 *
 * The fixture is produced by binding those unbound methods to a stand-in
 * object and calling the shipping implementations (see
 * scratchpad/gen_dsp_fixtures.py), so this compares against the real desktop
 * behaviour rather than a second transcription of it.
 */
class HeadroomParityTest {

    private data class Case(
        val name: String,
        val fs: Double,
        val eqEnabled: Boolean,
        val bands: List<EqBand>,
        val preampDb: Double,
        val limiter: Boolean,
        val loudNorm: Boolean,
        val trackGain: Double,
        val expectedHeadroomDb: Double,
        val expectedPreampLinear: Double,
    )

    private fun loadCases(): List<Case> {
        val stream = javaClass.classLoader!!.getResourceAsStream("headroom_reference.csv")
            ?: error("headroom_reference.csv not on the test classpath")
        return stream.bufferedReader().useLines { lines ->
            lines.filterNot { it.isBlank() || it.startsWith("#") }.map { line ->
                val p = line.split(';')
                val bands = if (p[3] == "-") emptyList() else p[3].split('|').map { b ->
                    val f = b.split(':')
                    EqBand(f[0].toDouble(), f[1].toDouble(), f[2].toDouble(), f[3].toInt())
                }
                Case(
                    name = p[0], fs = p[1].toDouble(), eqEnabled = p[2] == "1", bands = bands,
                    preampDb = p[4].toDouble(), limiter = p[5] == "1", loudNorm = p[6] == "1",
                    trackGain = p[7].toDouble(),
                    expectedHeadroomDb = p[8].toDouble(), expectedPreampLinear = p[9].toDouble(),
                )
            }.toList()
        }
    }

    @Test
    fun `headroom and preamp match player_py`() {
        val cases = loadCases()
        assertTrue("fixture looks empty -- regenerate it", cases.size > 500)

        for (c in cases) {
            val where = "${c.name} fs=${c.fs} eq=${c.eqEnabled} preamp=${c.preampDb} " +
                "lim=${c.limiter} norm=${c.loudNorm} tg=${c.trackGain}"

            val hr = Headroom.eqHeadroomDb(c.bands, c.fs, c.eqEnabled)
            // The magnitude response goes through a complex divide and a max()
            // over a few hundred grid points; last-bit divergence between numpy
            // and this is expected and irrelevant at dB scale.
            assertEquals("$where: headroom diverged", c.expectedHeadroomDb, hr, 1e-9)

            val pre = Headroom.effectivePreampLinear(
                c.preampDb, hr, c.limiter, c.loudNorm, c.trackGain,
            )
            assertEquals(
                "$where: preamp diverged", c.expectedPreampLinear, pre,
                1e-12 * maxOf(1.0, c.expectedPreampLinear),
            )
        }
        println("HeadroomParityTest: ${cases.size} cases")
    }

    @Test
    fun `net-attenuating chain never becomes a boost`() {
        val cuts = listOf(EqBand(100.0, -6.0, 1.0), EqBand(3000.0, -4.0, 2.0))
        assertEquals(0.0, Headroom.eqHeadroomDb(cuts, 48000.0, true), 0.0)
    }

    @Test
    fun `probe grid stays below Nyquist at 44_1k`() {
        val grid = Headroom.probeGrid(44100.0)
        assertTrue("grid must not reach Nyquist", grid.last() < 44100.0 / 2.0)
        assertTrue(grid.first() >= Headroom.EQ_FREQ_MIN)
    }
}
