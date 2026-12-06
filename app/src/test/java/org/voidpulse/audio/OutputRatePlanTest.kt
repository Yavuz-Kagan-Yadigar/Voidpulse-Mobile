package org.voidpulse.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Output rate planning, the Android counterpart to `_resolve_rate_plan`
 * (player.py:1780).
 *
 * The rule this encodes: only ever open the output at a rate the device
 * actually declares, and let soxr cover the difference. Measured on SM-X207,
 * AAudio in SHARED mode happily accepts 192 kHz on a 48 kHz-only speaker and
 * reports it back as granted -- so the stream's own sample rate cannot be
 * trusted, and planning has to go off the device's declared list.
 */
class OutputRatePlanTest {

    /** Samsung Tab A8's built-in speaker: a single rate. */
    private val speakerOnly48 = listOf(48000)

    /** A USB DAC-ish device with a fuller ladder. */
    private val hiRes = listOf(44100, 48000, 88200, 96000, 176400, 192000)

    @Test
    fun `an exactly supported rate passes through untouched`() {
        val p = AudioProbe.planRate(48000, speakerOnly48)
        assertEquals(48000, p.outputRate)
        assertTrue(p.passthrough)
    }

    @Test
    fun `everything else is resampled to the one rate the device has`() {
        for (r in listOf(44100, 88200, 96000, 176400, 192000)) {
            val p = AudioProbe.planRate(r, speakerOnly48)
            assertEquals("file=$r", 48000, p.outputRate)
            assertFalse(p.passthrough)
        }
    }

    @Test
    fun `a hi-res ladder plays every matching rate untouched`() {
        for (r in hiRes) {
            val p = AudioProbe.planRate(r, hiRes)
            assertEquals(r, p.outputRate)
            assertTrue("file=$r should be bit-exact", p.passthrough)
        }
    }

    @Test
    fun `an unsupported rate upsamples rather than downsamples`() {
        // 64 kHz is not in the ladder; 88.2 is the next step up. Upsampling is
        // gentler than dropping to 48.
        val p = AudioProbe.planRate(64000, hiRes)
        assertEquals(88200, p.outputRate)
        assertFalse(p.passthrough)
    }

    @Test
    fun `a rate above everything the device offers falls back to its highest`() {
        val p = AudioProbe.planRate(384000, hiRes)
        assertEquals(192000, p.outputRate)
        assertFalse(p.passthrough)
    }

    @Test
    fun `an undeclared rate list is trusted rather than second-guessed`() {
        val p = AudioProbe.planRate(96000, emptyList())
        assertEquals(96000, p.outputRate)
        assertTrue(p.passthrough)
    }
}
