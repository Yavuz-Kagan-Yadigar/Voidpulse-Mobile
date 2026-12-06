package org.voidpulse.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Parity test against the real GStreamer `audiodynamic` element.
 *
 * The fixture was captured by running samples through an actual pipeline
 * configured exactly as player.py configures it, so this pins the Kotlin
 * limiter to measured behaviour rather than to an interpretation of the
 * element's documentation.
 */
class LimiterParityTest {

    private fun loadPairs(): List<Pair<Float, Float>> {
        val stream = javaClass.classLoader!!.getResourceAsStream("limiter_reference.csv")
            ?: error("limiter_reference.csv not on the test classpath")
        return stream.bufferedReader().useLines { lines ->
            lines.filterNot { it.isBlank() || it.startsWith("#") }.map { line ->
                val p = line.split(';')
                java.lang.Double.parseDouble(p[0]).toFloat() to
                    java.lang.Double.parseDouble(p[1]).toFloat()
            }.toList()
        }
    }

    @Test
    fun `output matches the gst audiodynamic element bit for bit`() {
        val pairs = loadPairs()
        assertTrue("fixture looks empty -- regenerate it", pairs.size >= 20)

        val limiter = Limiter()
        val input = pairs.map { it.first }.toFloatArray()
        val expected = pairs.map { it.second }.toFloatArray()

        limiter.process(input)
        for (i in expected.indices) {
            assertEquals("sample $i (in=${pairs[i].first})", expected[i], input[i], 0.0f)
        }
        println("LimiterParityTest: ${pairs.size} samples")
    }

    @Test
    fun `ceiling sits one dB below full scale`() {
        val l = Limiter()
        // 10^(-1/20) = 0.891250938..., narrowed to float32
        assertEquals(0.8912509f, l.threshold, 1e-7f)
    }

    @Test
    fun `signal below the ceiling passes through untouched`() {
        val l = Limiter()
        val buf = floatArrayOf(0.0f, 0.5f, -0.5f, 0.7f, -0.89f)
        val copy = buf.copyOf()
        val clipped = l.process(buf)
        assertEquals(0, clipped)
        for (i in buf.indices) assertEquals(copy[i], buf[i], 0.0f)
    }
}
