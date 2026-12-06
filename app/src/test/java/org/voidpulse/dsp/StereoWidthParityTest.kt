package org.voidpulse.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Parity test against `player_dsp.py`'s `_StereoWidthBin._process`.
 *
 * Samples travel as hex float literals so the fixture is bit-exact rather than
 * decimal-rounded -- this is float32 maths and the comparison is exact.
 */
class StereoWidthParityTest {

    private data class Case(val width: Int, val input: FloatArray, val expected: FloatArray?)

    private fun parseSamples(s: String): FloatArray =
        if (s.isEmpty()) FloatArray(0)
        else s.split(',').map { java.lang.Double.parseDouble(it).toFloat() }.toFloatArray()

    private fun loadCases(): List<Case> {
        val stream = javaClass.classLoader!!.getResourceAsStream("stereo_width_reference.csv")
            ?: error("stereo_width_reference.csv not on the test classpath")
        return stream.bufferedReader().useLines { lines ->
            lines.filterNot { it.isBlank() || it.startsWith("#") }.map { line ->
                val p = line.split(';')
                Case(
                    width = p[0].toInt(),
                    input = parseSamples(p[1]),
                    expected = if (p[2] == "null") null else parseSamples(p[2]),
                )
            }.toList()
        }
    }

    @Test
    fun `mid-side matrix matches player_dsp_py bit for bit`() {
        val cases = loadCases()
        assertTrue("fixture looks empty -- regenerate it", cases.size > 20)

        var nulls = 0
        for (c in cases) {
            val sw = StereoWidth(c.width)
            val out = sw.process(c.input)
            val where = "width=${c.width} n=${c.input.size}"

            if (c.expected == null) {
                assertNull("$where: Python returned None, Kotlin returned a buffer", out)
                nulls++
                continue
            }
            assertTrue("$where: expected a buffer, got null", out != null)
            assertEquals("$where: length", c.expected.size, out!!.size)
            for (i in c.expected.indices) {
                assertEquals("$where: sample $i", c.expected[i], out[i], 0.0f)
            }
        }
        println("StereoWidthParityTest: ${cases.size} cases, $nulls pass-through")
    }

    @Test
    fun `unity width is detected as a no-op`() {
        assertTrue(StereoWidth(0).isUnity)
        assertTrue(!StereoWidth(1).isUnity)
        assertTrue(!StereoWidth(-100).isUnity)
    }

    @Test
    fun `full negative width collapses to mono`() {
        val sw = StereoWidth(-100)
        val out = sw.process(floatArrayOf(1.0f, -1.0f, 0.5f, 0.25f))!!
        assertEquals(out[0], out[1], 0.0f)
        assertEquals(out[2], out[3], 0.0f)
    }
}
