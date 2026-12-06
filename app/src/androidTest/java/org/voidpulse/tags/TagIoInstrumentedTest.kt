package org.voidpulse.tags

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * End-to-end check of the TagLib bridge on a real device.
 *
 * This is the risk the whole fetching feature rests on: the desktop build
 * writes tags in place with mutagen, which scoped storage forbids, so
 * everything now goes through a file descriptor into TagLib. Getting that
 * wrong does not fail loudly -- it corrupts the user's music. So each write is
 * followed by a re-read, and the audio properties are checked to confirm the
 * stream survived, not just that the tag parsed.
 *
 * Files are copied into app-private storage first: that isolates the native
 * path from SAF permissions, which are tested separately through the UI.
 */
@RunWith(AndroidJUnit4::class)
class TagIoInstrumentedTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var workDir: File

    @Before
    fun setUp() {
        workDir = File(context.cacheDir, "tagio-test").apply {
            deleteRecursively()
            mkdirs()
        }
    }

    private fun asset(name: String): File {
        val out = File(workDir, name)
        InstrumentationRegistry.getInstrumentation().context.assets.open(name).use { input ->
            out.outputStream().use { input.copyTo(it) }
        }
        return out
    }

    private fun uriOf(file: File): Uri = Uri.fromFile(file)

    /**
     * What a FLAC file says about itself, read without TagLib.
     *
     * TagLib confirming a file TagLib just wrote is close to circular: a
     * container it mangles in a way its own reader tolerates would still pass.
     * This walks the metadata blocks by hand and checks the audio frames are
     * still where they should be, so corruption cannot slip through quietly.
     */
    private data class FlacFacts(
        val sampleRate: Int,
        val channels: Int,
        val totalSamples: Long,
        val pictureBlocks: Int,
        val pictureIsJpeg: Boolean,
        val audioFrameSyncOk: Boolean,
    )

    private fun inspectFlac(file: File): FlacFacts {
        val b = file.readBytes()
        assertTrue("missing fLaC magic", b.size > 4 && String(b, 0, 4) == "fLaC")

        var pos = 4
        var sampleRate = 0
        var channels = 0
        var totalSamples = 0L
        var pictures = 0
        var pictureJpeg = false
        var last = false

        while (!last && pos + 4 <= b.size) {
            val header = b[pos].toInt() and 0xFF
            last = header and 0x80 != 0
            val type = header and 0x7F
            val len = ((b[pos + 1].toInt() and 0xFF) shl 16) or
                ((b[pos + 2].toInt() and 0xFF) shl 8) or
                (b[pos + 3].toInt() and 0xFF)
            val body = pos + 4
            assertTrue("metadata block runs past EOF", body + len <= b.size)

            when (type) {
                0 -> { // STREAMINFO: rate is 20 bits at byte 10, then 3 bits of
                       // channel count and 5 of bit depth, then 36 bits of samples.
                    sampleRate = ((b[body + 10].toInt() and 0xFF) shl 12) or
                        ((b[body + 11].toInt() and 0xFF) shl 4) or
                        ((b[body + 12].toInt() and 0xFF) shr 4)
                    channels = ((b[body + 12].toInt() shr 1) and 0x07) + 1
                    totalSamples =
                        ((b[body + 13].toLong() and 0x0F) shl 32) or
                        ((b[body + 14].toLong() and 0xFF) shl 24) or
                        ((b[body + 15].toLong() and 0xFF) shl 16) or
                        ((b[body + 16].toLong() and 0xFF) shl 8) or
                        (b[body + 17].toLong() and 0xFF)
                }
                6 -> { // PICTURE
                    pictures++
                    val mimeLen = ((b[body + 4].toInt() and 0xFF) shl 24) or
                        ((b[body + 5].toInt() and 0xFF) shl 16) or
                        ((b[body + 6].toInt() and 0xFF) shl 8) or
                        (b[body + 7].toInt() and 0xFF)
                    val mime = String(b, body + 8, mimeLen)
                    if (mime.contains("jpeg", ignoreCase = true)) pictureJpeg = true
                }
            }
            pos = body + len
        }

        // First audio frame must start with the 14-bit sync code 0b11111111111110.
        val syncOk = pos + 1 < b.size &&
            (b[pos].toInt() and 0xFF) == 0xFF &&
            ((b[pos + 1].toInt() and 0xFC) == 0xF8)

        return FlacFacts(sampleRate, channels, totalSamples, pictures, pictureJpeg, syncOk)
    }

    @Test
    fun readsTagsAndAudioPropertiesFromFlac() {
        val info = TagIo.readTags(context, uriOf(asset("test.flac")))
        assertNotNull("TagLib could not read the FLAC", info)
        assertEquals("Sine 440", info!!.title)
        assertEquals("VoidPulse Test", info.artist)
        assertEquals("Signals", info.album)
        assertEquals(44100, info.sampleRate)
        assertEquals(2, info.channels)
        assertTrue("duration looks wrong: ${info.lengthMs}", info.lengthMs in 11_000..13_000)
        assertFalse(info.hasPicture)
    }

    @Test
    fun writesTagsWithoutDamagingTheStream() {
        val file = asset("test.flac")
        val before = TagIo.readTags(context, uriOf(file))!!
        val sizeBefore = file.length()

        val result = TagIo.writeTags(
            context, uriOf(file),
            title = "Yeni Başlık", artist = "Yeni Sanatçı", year = 2026,
        )
        assertEquals(WriteResult.Success, result)

        val after = TagIo.readTags(context, uriOf(file))
        assertNotNull("file no longer parses after writing", after)
        assertEquals("Yeni Başlık", after!!.title)
        assertEquals("Yeni Sanatçı", after.artist)
        assertEquals(2026, after.year)
        // Untouched fields must survive.
        assertEquals(before.album, after.album)
        // The audio stream itself must be intact, not merely the tag.
        assertEquals(before.sampleRate, after.sampleRate)
        assertEquals(before.channels, after.channels)
        assertEquals(before.lengthMs, after.lengthMs)
        assertTrue("file shrank suspiciously", file.length() > sizeBefore / 2)
    }

    @Test
    fun embedsAndRemovesCoverArtInFlac() {
        val file = asset("test.flac")
        val cover = InstrumentationRegistry.getInstrumentation().context.assets
            .open("cover.jpg").use { it.readBytes() }
        val lengthBefore = TagIo.readTags(context, uriOf(file))!!.lengthMs

        assertEquals(WriteResult.Success, TagIo.embedCover(context, uriOf(file), cover))
        val withCover = TagIo.readTags(context, uriOf(file))
        assertNotNull(withCover)
        assertTrue("cover not reported after embedding", withCover!!.hasPicture)
        assertEquals("audio changed while embedding art", lengthBefore, withCover.lengthMs)

        assertEquals(WriteResult.Success, TagIo.embedCover(context, uriOf(file), null))
        val stripped = TagIo.readTags(context, uriOf(file))
        assertNotNull(stripped)
        assertFalse("cover still present after clearing", stripped!!.hasPicture)
    }

    @Test
    fun embedsCoverArtInMp3() {
        // ID3 APIC rather than a FLAC picture block: the same call has to work
        // across containers, which is the point of the complex-property API.
        val file = asset("test.mp3")
        val cover = InstrumentationRegistry.getInstrumentation().context.assets
            .open("cover.jpg").use { it.readBytes() }
        assertEquals(WriteResult.Success, TagIo.embedCover(context, uriOf(file), cover))
        val info = TagIo.readTags(context, uriOf(file))
        assertNotNull(info)
        assertTrue(info!!.hasPicture)
        assertEquals(44100, info.sampleRate)
    }

    @Test
    fun writtenFlacIsStillAValidContainer() {
        val file = asset("test.flac")
        val cover = InstrumentationRegistry.getInstrumentation().context.assets
            .open("cover.jpg").use { it.readBytes() }
        val before = inspectFlac(file)

        TagIo.writeTags(context, uriOf(file), title = "Konteyner testi", artist = "VP")
        TagIo.embedCover(context, uriOf(file), cover)
        TagIo.embedLyrics(context, uriOf(file), "[00:01.00]satır")

        val after = inspectFlac(file)
        assertEquals("sample rate changed", before.sampleRate, after.sampleRate)
        assertEquals("channel count changed", before.channels, after.channels)
        assertEquals("audio length changed", before.totalSamples, after.totalSamples)
        assertEquals("expected exactly one picture block", 1, after.pictureBlocks)
        assertTrue("picture block is not JPEG", after.pictureIsJpeg)
        assertTrue("audio frames no longer start where the metadata ends", after.audioFrameSyncOk)
    }

    @Test
    fun embedsLyrics() {
        val file = asset("test.flac")
        val text = "[00:12.34]İlk satır\n[00:15.00]İkinci satır"
        assertEquals(WriteResult.Success, TagIo.embedLyrics(context, uriOf(file), text))
        assertNotNull("file broken after writing lyrics", TagIo.readTags(context, uriOf(file)))
    }

    @Test
    fun repeatedWritesDoNotLeakDescriptors() {
        // TagLib closes the fd in its destructor and the Kotlin side detaches
        // rather than closing, so a mistake here shows up as exhaustion rather
        // than an error. 200 write/read cycles is well past the default limit.
        val file = asset("test.flac")
        repeat(200) { i ->
            assertEquals(
                "write $i failed",
                WriteResult.Success,
                TagIo.writeTags(context, uriOf(file), title = "T$i"),
            )
            assertNotNull("read $i failed", TagIo.readTags(context, uriOf(file)))
        }
        assertEquals("T199", TagIo.readTags(context, uriOf(file))!!.title)
    }

    @Test
    fun writesReplayGainThatComesBackAsANumber() {
        val flac = asset("test.flac")
        assertNull("fixture should start with no gain", TagIo.readTags(context, uriOf(flac))?.replayGainTrackDb)

        val result = TagIo.writeReplayGain(context, uriOf(flac), gainDb = -7.28, peak = 0.9876)
        assertTrue("write failed: $result", result is WriteResult.Success)

        // Read back through the parser the player uses, not through the raw
        // string: the point of the tag is the number the loudness stage gets.
        val info = TagIo.readTags(context, uriOf(flac))
        assertNotNull(info)
        assertEquals(-7.28, info!!.replayGainTrackDb!!, 1e-9)

        // The stream itself must be untouched, same as the other writers.
        val facts = inspectFlac(flac)
        assertTrue("audio frames missing after the write", facts.audioFrameSyncOk)
    }
}
