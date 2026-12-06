package org.voidpulse.audio

import android.content.ContentUris
import android.net.Uri
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * ReplayGain measurement against a signal whose level is known exactly.
 *
 * The fixture is the 440 Hz sine written by the DSP verification run: its peak
 * is 0.08838, which the sink's own diagnostic printed independently. A sine's
 * loudness follows from its peak -- RMS is peak/√2 and the ITU-R BS.1770
 * formula adds the -0.691 dB offset -- so both numbers here are derived, not
 * recorded from this code's own output.
 *
 * Runs on a device because the meter is native and the decode goes through the
 * platform codecs.
 */
@RunWith(AndroidJUnit4::class)
class LoudnessInstrumentedTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun findTestTone(): Uri? {
        val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        context.contentResolver.query(
            collection,
            arrayOf(MediaStore.Audio.Media._ID),
            "${MediaStore.Audio.Media.DISPLAY_NAME} = ?",
            arrayOf("a_sine440_44k.flac"),
            null,
        )?.use { c ->
            if (c.moveToFirst()) return ContentUris.withAppendedId(collection, c.getLong(0))
        }
        return null
    }

    @Test
    fun measuresAKnownSine() {
        val uri = findTestTone()
        // The fixture is pushed by the verification setup, not by the test.
        assumeTrue("a_sine440_44k.flac not on this device", uri != null)

        val result = runBlocking { LoudnessAnalyzer().analyse(context, uri!!) }
        assertNotNull("analysis returned nothing", result)
        result!!

        // Sample peak is exact: the tone's amplitude, as the sink measured it.
        assertEquals("sample peak", 0.08838, result.peak, 0.002)

        // A 440 Hz sine sits near the flat part of the K-weighting curve, so
        // the integrated loudness follows from the amplitude alone. The tone is
        // *stereo* with the same signal in both channels, and BS.1770 sums the
        // channel powers rather than averaging them, so it is 3 dB above the
        // mono figure:
        //   -0.691 + 10*log10(2 * (0.08838/sqrt(2))^2) = -21.76 LUFS
        // (The first run of this test read -21.753 against a mono expectation
        // of -24.8; the meter was right and the arithmetic here was missing the
        // second channel, which is exactly the sort of thing worth pinning.)
        assertEquals("integrated loudness", -21.76, result.lufs, 0.15)

        // ReplayGain 2.0: the gain is whatever brings the track to -18 LUFS.
        assertEquals("gain follows from the loudness", -18.0 - result.lufs, result.gainDb, 1e-9)
        assertTrue("a quiet tone should ask for a boost", result.gainDb > 0)
    }

    @Test
    fun silenceProducesNoGain() {
        // Nothing to measure is not the same as "0 dB": writing a gain from an
        // unmeasurable file would be a fabricated number.
        val result = runBlocking {
            LoudnessAnalyzer().analyse(context, Uri.parse("content://media/external/audio/media/0"))
        }
        assertEquals(null, result)
    }
}
