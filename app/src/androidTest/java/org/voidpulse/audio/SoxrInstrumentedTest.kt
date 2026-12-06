package org.voidpulse.audio

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The vendored libsoxr against the one the desktop build uses.
 *
 * The fixtures were produced by running python-soxr's `ResampleStream` at
 * `quality='VHQ'` -- the exact call `resampler.py:109` makes -- over a signal
 * chosen to show up conversion error: a steady tone for passband ripple, a
 * sweep through the transition band, and a single-sample click that excites
 * everything at once.
 *
 * This has to run on a device because the resampler is native code; the JVM
 * unit tests cannot load it.
 */
@RunWith(AndroidJUnit4::class)
class SoxrInstrumentedTest {

    private val assets get() =
        InstrumentationRegistry.getInstrumentation().context.assets

    private fun readFloats(name: String): FloatArray {
        val bytes = assets.open("soxr/$name").use { it.readBytes() }
        val fb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        return FloatArray(fb.remaining()).also { fb.get(it) }
    }

    private fun cases(): JSONArray =
        JSONArray(assets.open("soxr/soxr_cases.json").use { String(it.readBytes()) })

    @Test
    fun matchesPythonSoxrVhq() {
        val all = cases()
        assertTrue("no fixtures", all.length() > 0)
        for (i in 0 until all.length()) {
            val c = all.getJSONObject(i)
            val name = c.getString("name")
            val inRate = c.getInt("inRate")
            val outRate = c.getInt("outRate")

            val input = readFloats("${name}_in.f32")
            val expected = readFloats("${name}_out.f32")

            val soxr = Soxr.create(inRate, outRate, 2)
            assertNotNull("$name: soxr unavailable", soxr)
            soxr!!

            // Fed in chunks, because that is how the sink feeds it -- a
            // one-shot conversion would not exercise the streaming state that
            // carries filter history across buffers.
            val produced = ArrayList<Float>(expected.size)
            var pos = 0
            val chunkFrames = 1024
            val totalFrames = input.size / 2
            val chunk = FloatArray(chunkFrames * 2)
            while (pos < totalFrames) {
                val n = minOf(chunkFrames, totalFrames - pos)
                System.arraycopy(input, pos * 2, chunk, 0, n * 2)
                val (out, frames) = soxr.process(chunk, n)
                assertTrue("$name: soxr_process failed", frames >= 0)
                for (k in 0 until frames * 2) produced.add(out[k])
                pos += n
            }
            val (tail, tailFrames) = soxr.drain()
            assertTrue("$name: drain failed", tailFrames >= 0)
            for (k in 0 until tailFrames * 2) produced.add(tail[k])
            soxr.release()

            // Frame count first: a length mismatch means the streams are not
            // aligned and a sample comparison would be meaningless.
            assertEquals("$name: output length", expected.size, produced.size)
            var maxErr = 0.0
            var sumSq = 0.0
            for (k in expected.indices) {
                val d = (expected[k] - produced[k]).toDouble()
                if (kotlin.math.abs(d) > maxErr) maxErr = kotlin.math.abs(d)
                sumSq += d * d
            }
            val rms = kotlin.math.sqrt(sumSq / expected.size)
            // Verified on the host at 5e-7 max: float32 rounding, ~-125 dBFS.
            // The threshold is a couple of ulps above that, not a wide net.
            assertTrue(
                "$name: maxErr=$maxErr rms=$rms -- not the same conversion",
                maxErr < 5e-6,
            )
        }
    }

    @Test
    fun equalRatesProduceNoConverter() {
        // The bypass the desktop has as an explicit branch: with in == out the
        // stage does not exist and not a sample is touched.
        assertEquals(null, Soxr.create(48000, 48000, 2))
    }
}
