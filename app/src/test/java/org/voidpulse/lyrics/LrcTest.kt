package org.voidpulse.lyrics

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Parity test against `lyrics.py`'s `_lrc_parse`.
 *
 * Fixtures come from running the shipping parser, so the awkward cases it
 * already handles -- several stamps on one line, `mm:ss:cc` separators,
 * metadata lines, missing centiseconds -- stay handled.
 */
class LrcParityTest {

    private fun reference(): JSONObject =
        JSONObject(
            javaClass.classLoader!!.getResourceAsStream("lrc_reference.json")!!
                .bufferedReader().readText()
        )

    private val cases = mapOf(
        "simple" to "[00:12.00]First\n[00:15.50]Second",
        "multi_stamp" to "[00:12.00][01:45.00]Chorus",
        "colon_centis" to "[00:12:34]Odd separator",
        "metadata_lines" to "[ar:Artist]\n[ti:Title]\n[00:05.00]Real line",
        "unsorted" to "[01:00.00]Later\n[00:10.00]Earlier",
        "empty_text" to "[00:03.00]",
        "plain_only" to "Just some plain lyrics\nno timestamps here",
        "blank" to "",
        "leading_space" to "   [00:09.90]Indented",
        "three_digit_min" to "[100:00.00]Very late",
        "hour_ish" to "[61:05.25]Past an hour",
        "no_centis" to "[02:07]No centiseconds",
    )

    @Test
    fun `parses exactly as lyrics_py does`() {
        val ref = reference()
        for ((name, text) in cases) {
            val expected = if (ref.isNull(name)) null else ref.getJSONArray(name)
            val actual = Lrc.parse(text)

            if (expected == null) {
                assertNull("$name: expected no stamps", actual)
                continue
            }
            assertTrue("$name: expected lines, got null", actual != null)
            assertEquals("$name: line count", expected.length(), actual!!.size)
            for (i in 0 until expected.length()) {
                val pair: JSONArray = expected.getJSONArray(i)
                assertEquals("$name[$i] time", pair.getInt(0), actual[i].timeMs)
                assertEquals("$name[$i] text", pair.getString(1), actual[i].text)
            }
        }
    }

    @Test
    fun `a repeated chorus keeps both timings and loses the bracket`() {
        val lines = Lrc.parse("[00:12.00][01:45.00]Chorus")!!
        assertEquals(2, lines.size)
        assertEquals(listOf(12_000, 105_000), lines.map { it.timeMs })
        assertTrue("bracket leaked into the text", lines.all { it.text == "Chorus" })
    }

    @Test
    fun `plain lyrics are not mistaken for synced`() {
        assertTrue(!Lrc.isSynced("Just words\nmore words"))
        assertTrue(Lrc.isSynced("[00:01.00]Words"))
    }

    @Test
    fun `active line tracks playback position`() {
        val lines = Lrc.parse("[00:10.00]A\n[00:20.00]B\n[00:30.00]C")!!
        assertEquals(-1, Lrc.activeIndex(lines, 0))
        assertEquals(-1, Lrc.activeIndex(lines, 9_999))
        assertEquals(0, Lrc.activeIndex(lines, 10_000))
        assertEquals(0, Lrc.activeIndex(lines, 19_999))
        assertEquals(1, Lrc.activeIndex(lines, 20_000))
        assertEquals(2, Lrc.activeIndex(lines, 999_999))
        assertEquals(-1, Lrc.activeIndex(emptyList(), 5_000))
    }

    @Test
    fun `recognises the timestamps this app itself writes`() {
        // The fetch and edit paths format stamps as [mm:ss.cc]; if isSynced did
        // not accept that shape the editor would label its own output "plain"
        // and a save could drop the timings.
        val ours = "[00:12.00]Satır bir\n[00:15.50]Satır iki"
        assertTrue("our own LRC should read as synced", Lrc.isSynced(ours))
        val parsed = Lrc.parse(ours)!!
        assertEquals(2, parsed.size)
        assertEquals(12_000, parsed[0].timeMs)
        assertEquals(15_500, parsed[1].timeMs)
        assertEquals("Satır bir", parsed[0].text)
    }

    @Test
    fun `plain text is not mistaken for synced`() {
        assertFalse(Lrc.isSynced("Just some words\nand more of them"))
        // A metadata-only header carries no timings either.
        assertFalse(Lrc.isSynced("[ar:Radiohead]\n[ti:Creep]"))
    }
}
