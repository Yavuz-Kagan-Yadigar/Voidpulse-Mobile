package org.voidpulse.audio

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.voidpulse.dsp.EqBand
import org.voidpulse.dsp.EqType
import org.voidpulse.dsp.Limiter

/**
 * Behaviour of the assembled chain.
 *
 * The individual stages are pinned to the desktop build by the parity tests in
 * `org.voidpulse.dsp`; what this covers is the wiring -- stage order, the
 * bypass contract, and the preamp/headroom interaction that is easy to get
 * backwards.
 */
class DspChainTest {

    private val fs = 44100
    private fun sine(freq: Double, n: Int, amp: Float = 0.5f) = FloatArray(n) {
        // interleaved stereo, same content both channels
        (amp * sin(2.0 * Math.PI * freq * (it / 2) / fs)).toFloat()
    }

    private fun peak(a: FloatArray) = a.fold(0f) { m, v -> maxOf(m, abs(v)) }

    private fun chain() = DspChain().apply { onFormat(fs, 2) }

    @Test
    fun `an all-off chain is a bit-exact pass-through`() {
        val c = chain()
        assertFalse(c.isActive)
        val buf = sine(440.0, 2048)
        val copy = buf.copyOf()
        c.process(buf, buf.size)
        for (i in buf.indices) assertEquals(copy[i], buf[i], 0.0f)
    }

    @Test
    fun `a low band boost pulls the preamp down by its headroom`() {
        // Reproduces the on-device measurement: a 32 Hz peak at +9.4 dB barely
        // touches a 440 Hz tone, so the audible result is the preamp pulldown.
        val bands = listOf(EqBand(32.0, 9.4, 1.0, EqType.PEAK))
        fun measuredDb(limiter: Boolean): Double {
            val c = chain()
            c.setLimiterEnabled(limiter)
            c.setEq(bands, enabled = true)
            val buf = sine(440.0, 8192)
            val before = peak(buf)
            c.process(buf, buf.size)
            return 20.0 * log10((peak(buf) / before).toDouble())
        }

        // Preamp is -headroom; the band still has a small positive tail at
        // 440 Hz, so the net sits just above the raw pulldown.
        val withoutLimiter = measuredDb(false)
        assertTrue("expected roughly -9 dB, got $withoutLimiter", withoutLimiter in -10.0..-7.5)
        // With the limiter on the staging also reserves its ceiling, so the
        // brick wall stays a safety net rather than shaving every transient.
        val withLimiter = measuredDb(true)
        assertTrue("expected roughly -10.4 dB, got $withLimiter", withLimiter in -11.0..-9.0)
    }

    @Test
    fun `headroom is applied with the limiter off too`() {
        // Gain staging is not dynamics processing: a boosted band must be
        // pulled back before the final F32 -> S16 conversion whether or not
        // the limiter is in the chain (player.py, commit 2151123).
        val bands = listOf(EqBand(1000.0, 8.0, 1.0, EqType.PEAK))
        val withLimiter = chain().apply {
            setLimiterEnabled(true); setEq(bands, true)
        }
        val without = chain().apply {
            setLimiterEnabled(false); setEq(bands, true)
        }
        val raw = sine(1000.0, 4096)
        val a = raw.copyOf(); val b = raw.copyOf()
        withLimiter.process(a, a.size)
        without.process(b, b.size)
        // At the band's own centre the +8 dB boost and the -8 dB staging
        // cancel, so the peak stays flat -- unstaged it would be 2.5x.
        assertTrue("limiter-off must still stage gain: ${peak(b)} vs ${peak(raw)}",
            peak(b) < peak(raw) * 1.3)
        assertTrue("limiter-on reserves one more dB", peak(a) < peak(b))
    }

    @Test
    fun `stereo width gain joins the headroom budget`() {
        // w = (100 + 100)/100 = 2 -> +6.02 dB worst case, so the preamp must
        // come down by that much. On correlated stereo the matrix itself is
        // unity, which leaves exactly the pulldown to measure.
        val c = chain()
        c.setStereoWidth(100, enabled = true)
        val buf = sine(1000.0, 4096)
        val before = peak(buf)
        c.process(buf, buf.size)
        val deltaDb = 20.0 * log10((peak(buf) / before).toDouble())
        assertEquals(-6.02, deltaDb, 0.1)
    }

    @Test
    fun `balance gain joins the headroom budget`() {
        // The cross-mix sums the two channels at the favoured side, so full
        // pan can reach +6.02 dB. With correlated stereo the matrix gain is
        // exactly (1 + a) on that side, which the staging must cancel.
        for (balance in intArrayOf(-100, -50, 50, 100)) {
            val c = chain()
            c.setBalance(balance)
            val buf = sine(1000.0, 4096)
            val before = peak(buf)
            c.process(buf, buf.size)
            assertEquals("balance $balance", before, peak(buf), 1e-5f)
        }
    }

    @Test
    fun `disabling the width stage gives its headroom back`() {
        val c = chain()
        c.setStereoWidth(100, enabled = true)
        c.setStereoWidth(100, enabled = false)
        val buf = sine(1000.0, 4096)
        val before = peak(buf)
        c.process(buf, buf.size)
        assertEquals(before, peak(buf), 0.0f)
    }

    @Test
    fun `limiter clamps to the shared ceiling`() {
        val c = chain()
        c.setLimiterEnabled(true)
        val buf = FloatArray(64) { if (it % 2 == 0) 2.0f else -2.0f }
        c.process(buf, buf.size)
        assertEquals(Limiter().threshold, peak(buf), 0.0f)
    }

    @Test
    fun `stereo width only engages when enabled and non-unity`() {
        val c = chain()
        c.setStereoWidth(0, enabled = true)
        assertFalse("unity width is a no-op", c.isActive)
        c.setStereoWidth(60, enabled = true)
        assertTrue(c.isActive)
        c.setStereoWidth(60, enabled = false)
        assertFalse(c.isActive)
    }

    @Test
    fun `filter state survives across buffers`() {
        val bands = listOf(EqBand(1000.0, 6.0, 2.0, EqType.PEAK))
        val input = sine(1000.0, 512)

        val whole = chain().apply { setEq(bands, true) }
        val a = input.copyOf(); whole.process(a, a.size)

        val split = chain().apply { setEq(bands, true) }
        val b = input.copyOf()
        split.process(b, 256)
        val tail = b.copyOfRange(256, 512)
        split.process(tail, tail.size)
        tail.copyInto(b, 256)

        for (i in a.indices) assertEquals("sample $i", a[i], b[i], 0.0f)
    }
}
