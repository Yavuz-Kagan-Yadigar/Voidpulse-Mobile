package org.voidpulse.viz

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FftTest {

    private val fs = 48000.0
    private val fft = Fft()
    private val size = SpectrumMapper.FFT_BANDS * 2

    private fun tone(freq: Double, amp: Double = 1.0) =
        FloatArray(size) { (amp * sin(2.0 * PI * freq * it / fs)).toFloat() }

    @Test
    fun `a pure tone peaks in the bin its frequency belongs to`() {
        for (freq in listOf(440.0, 1000.0, 5000.0, 12000.0)) {
            val mags = fft.analyse(tone(freq))
            val peakBin = mags.indices.maxByOrNull { mags[it] }!!
            val expected = (freq / (fs / 2.0) * SpectrumMapper.FFT_BANDS).toInt()
            assertEquals("freq=$freq", expected.toDouble(), peakBin.toDouble(), 1.0)
        }
    }

    @Test
    fun `a full-scale tone reads near zero dBFS`() {
        val mags = fft.analyse(tone(1000.0))
        val peak = mags.max()
        // Window scaling is compensated, so a full-scale sine should land close
        // to 0 dBFS rather than the -6 an uncompensated Hann would give.
        assertTrue("expected near 0 dBFS, got $peak", peak in -3f..1f)
    }

    @Test
    fun `silence floors at MIN_DB`() {
        val mags = fft.analyse(FloatArray(size))
        assertTrue(mags.all { it == SpectrumMapper.MIN_DB.toFloat() })
    }

    @Test
    fun `a quieter tone reads proportionally lower`() {
        val loud = fft.analyse(tone(1000.0, 1.0)).max()
        val quiet = fft.analyse(tone(1000.0, 0.1)).max()
        // A tenth of the amplitude is 20 dB down.
        assertEquals(-20.0, (quiet - loud).toDouble(), 1.0)
    }
}

class SpectrumMapperTest {

    private fun flat(db: Float) = FloatArray(SpectrumMapper.FFT_BANDS) { db }

    @Test
    fun `silence maps to zero height`() {
        val m = SpectrumMapper()
        m.pushSpectrum(flat(SpectrumMapper.MIN_DB.toFloat()))
        // No inertia so the first frame lands on the target immediately.
        val bars = m.computeFrame(1.0, inertia = 0f)
        assertTrue(bars.all { it == 0f })
    }

    @Test
    fun `full scale maps to full height`() {
        val m = SpectrumMapper()
        m.pushSpectrum(flat(0f))
        val bars = m.computeFrame(1.0, inertia = 0f)
        assertTrue(bars.all { kotlin.math.abs(it - 1f) < 1e-5f })
    }

    @Test
    fun `gamma bends the midpoint upwards`() {
        val m = SpectrumMapper()
        m.pushSpectrum(flat((SpectrumMapper.MIN_DB / 2).toFloat()))
        val linear = m.computeFrame(1.0, inertia = 0f, gamma = 1f)[0]
        m.reset()
        m.pushSpectrum(flat((SpectrumMapper.MIN_DB / 2).toFloat()))
        val curved = m.computeFrame(1.0, inertia = 0f, gamma = SpectrumMapper.VIZ_GAMMA)[0]
        assertEquals(0.5f, linear, 1e-5f)
        assertTrue("gamma < 1 should lift midlevels, got $curved", curved > linear)
    }

    @Test
    fun `inertia settles at the same speed whatever the frame rate`() {
        // The EMA exponent is scaled by elapsed time, so ten 60 fps steps and
        // one step of the same total duration must land in the same place.
        val fast = SpectrumMapper().apply { pushSpectrum(flat(0f)) }
        repeat(10) { fast.computeFrame(1.0 / 600.0, inertia = 0.5f) }
        val fastBar = fast.computeFrame(0.0, inertia = 0.5f)[0]

        val slow = SpectrumMapper().apply { pushSpectrum(flat(0f)) }
        val slowBar = slow.computeFrame(10.0 / 600.0, inertia = 0.5f)[0]

        assertEquals(slowBar, fastBar, 0.02f)
    }

    @Test
    fun `the fade level scales the bars`() {
        val m = SpectrumMapper()
        m.pushSpectrum(flat(0f))
        val full = m.computeFrame(1.0, inertia = 0f, gain = 1f)[0]
        m.reset()
        m.pushSpectrum(flat(0f))
        val half = m.computeFrame(1.0, inertia = 0f, gain = 0.5f)[0]
        assertEquals(full * 0.5f, half, 1e-5f)
    }

    @Test
    fun `log mapping puts low frequencies across many bars`() {
        val m = SpectrumMapper()
        m.configure(48000, logScale = true)
        // A 100 Hz tone: in log mode it should land well inside the display,
        // not squashed against bar 0 the way linear mapping would.
        val mags = FloatArray(SpectrumMapper.FFT_BANDS) { SpectrumMapper.MIN_DB.toFloat() }
        val bin = (100.0 / 24000.0 * SpectrumMapper.FFT_BANDS).toInt()
        mags[bin] = 0f
        m.pushSpectrum(mags)
        val bars = m.computeFrame(1.0, inertia = 0f)
        val peak = bars.indices.maxByOrNull { bars[it] }!!
        assertTrue("100 Hz should not sit at the very edge, got bar $peak", peak > 10)
    }
}
