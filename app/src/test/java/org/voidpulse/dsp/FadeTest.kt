package org.voidpulse.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The fade curve, which was wrong in a way nothing could catch: a fade-out
 * that starts at silence and ends at full volume still "works" as far as any
 * type checker is concerned, and you only hear it.
 */
class FadeTest {

    @Test
    fun `endpoints are the ends, in both directions`() {
        assertEquals(0f, Fade.equalPower(0f, 1f, 0f), 1e-6f)
        assertEquals(1f, Fade.equalPower(0f, 1f, 1f), 1e-6f)
        // The regression: this used to return `to` at t=0 and `from` at t=1.
        assertEquals(1f, Fade.equalPower(1f, 0f, 0f), 1e-6f)
        assertEquals(0f, Fade.equalPower(1f, 0f, 1f), 1e-6f)
    }

    @Test
    fun `a fade out only ever falls`() {
        var previous = Float.MAX_VALUE
        for (i in 0..100) {
            val v = Fade.equalPower(0.8f, 0f, i / 100f)
            assertTrue("rose at t=${i / 100f}: $previous -> $v", v <= previous + 1e-6f)
            previous = v
        }
    }

    @Test
    fun `a fade in only ever rises`() {
        var previous = -1f
        for (i in 0..100) {
            val v = Fade.equalPower(0f, 0.8f, i / 100f)
            assertTrue("fell at t=${i / 100f}: $previous -> $v", v >= previous - 1e-6f)
            previous = v
        }
    }

    @Test
    fun `a crossfading pair keeps its power flat`() {
        for (i in 0..100) {
            val t = i / 100f
            val incoming = Fade.equalPower(0f, 1f, t)
            val outgoing = Fade.equalPower(1f, 0f, t)
            assertEquals(1f, incoming * incoming + outgoing * outgoing, 1e-5f)
        }
    }

    @Test
    fun `t outside the unit range is clamped`() {
        assertEquals(0.5f, Fade.equalPower(0.5f, 0f, -1f), 1e-6f)
        assertEquals(0f, Fade.equalPower(0.5f, 0f, 2f), 1e-6f)
    }
}
