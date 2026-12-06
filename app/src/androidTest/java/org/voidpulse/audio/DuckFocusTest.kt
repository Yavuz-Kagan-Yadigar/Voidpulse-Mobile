package org.voidpulse.audio

import android.content.ComponentName
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.provider.MediaStore
import androidx.media3.common.MediaItem
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.voidpulse.playback.PlaybackService

/**
 * A transient "may duck" focus request from elsewhere must drop the player's
 * volume until focus comes back, and a duck must not outlive our own focus
 * being given up and taken again.
 *
 * Reads the track volume (the "L dB" column) out of AudioFlinger's dump, so it
 * measures what the mixer actually applies.
 */
@RunWith(AndroidJUnit4::class)
class DuckFocusTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private fun shell(cmd: String): String =
        instrumentation.uiAutomation.executeShellCommand(cmd).use { fd ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().readText()
        }

    /** Track volume in dB for this process's active AudioTrack, or null. */
    private fun trackDb(): Double? {
        val pid = android.os.Process.myPid()
        val row = shell("dumpsys media.audio_flinger").lines().firstOrNull {
            Regex("""^\s+\d+\s+yes\s+$pid/""").containsMatchIn(it)
        } ?: return null
        // Id Active pid/ uid Session Port S Flags Format Chn SRate ST Usg CT Gdb Ldb
        val f = row.trim().split(Regex("\\s+"))
        return f.getOrNull(15)?.let { if (it == "-inf") Double.NEGATIVE_INFINITY else it.toDouble() }
    }

    private fun settle(ms: Long) = Thread.sleep(ms)

    @Test
    fun duckLowersVolumeAndGainRestoresIt() {
        val uri = context.contentResolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Audio.Media._ID), "${MediaStore.Audio.Media.IS_MUSIC} != 0",
            null, null,
        )?.use { c ->
            if (c.moveToFirst()) android.content.ContentUris.withAppendedId(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, c.getLong(0),
            ) else null
        }
        assumeTrue("no music on device", uri != null)

        // Hi-Res Output applies volume in its native stream, where the mixer
        // dump cannot see it. Off for the test, restored after.
        kotlinx.coroutines.runBlocking {
            org.voidpulse.data.SettingsStore.start(context)
            org.voidpulse.data.SettingsStore.loaded.first { it }
        }
        val hiRes = org.voidpulse.ui.UiSettings.bitPerfectOutput
        val hiResWas = hiRes.value
        instrumentation.runOnMainSync { hiRes.value = false }

        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val controller = MediaController.Builder(context, token).buildAsync().get()
        try {
            instrumentation.runOnMainSync {
                controller.setMediaItem(MediaItem.fromUri(uri!!))
                controller.prepare()
                controller.play()
            }
            settle(4_000)
            val normal = trackDb()
            assertTrue("no active track: $normal", normal != null && normal.isFinite())

            val am = context.getSystemService(AudioManager::class.java)
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                        .build(),
                )
                .setOnAudioFocusChangeListener {}
                .build()
            assertTrue(am.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            settle(1_500)
            val ducked = trackDb()!!
            am.abandonAudioFocusRequest(request)
            settle(1_500)
            val restored = trackDb()!!

            // Duck again, then pause and play: pausing gives focus up, playing
            // takes it back, and the old duck must not survive that.
            assertTrue(am.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            settle(1_500)
            instrumentation.runOnMainSync { controller.pause() }
            settle(4_000)
            instrumentation.runOnMainSync { controller.play() }
            settle(4_000)
            val afterRetake = trackDb()!!
            am.abandonAudioFocusRequest(request)

            android.util.Log.i(
                "DuckFocusTest",
                "normal=$normal ducked=$ducked restored=$restored afterRetake=$afterRetake",
            )
            // DUCK = 0.2, about -14 dB.
            assertTrue("not ducked: $normal -> $ducked", ducked < normal!! - 10)
            assertTrue("not restored: $restored vs $normal", kotlin.math.abs(restored - normal) < 0.5)
            assertTrue("stale duck: $afterRetake", kotlin.math.abs(afterRetake - normal) < 0.5)
        } finally {
            instrumentation.runOnMainSync {
                controller.pause()
                controller.release()
                hiRes.value = hiResWas
            }
        }
    }
}
