package org.voidpulse.library

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Filename patterns against the desktop's own expansion.
 *
 * The fixture was produced by running `_build_new_filename` out of the shipping
 * `library.py` -- the function source is lifted from the file rather than
 * copied, so a change there breaks this rather than quietly diverging. The
 * cases cover the part that is easy to get wrong: what happens to the
 * separators around a tag that is missing.
 */
class RenamePatternTest {

    private fun cases(): JSONArray = JSONArray(
        javaClass.classLoader!!.getResourceAsStream("rename_reference.json")!!
            .bufferedReader().readText()
    )

    @Test
    fun `matches the desktop expansion`() {
        val all = cases()
        assertTrue("fixture is empty", all.length() > 20)
        for (i in 0 until all.length()) {
            val c = all.getJSONObject(i)
            assertEquals(
                "pattern ${c.getString("pattern")} on ${c.getString("filename")}",
                c.getString("expected"),
                RenamePattern.expand(
                    c.getString("pattern"),
                    fileName = c.getString("filename"),
                    artist = c.getString("artist"),
                    title = c.getString("title"),
                    album = c.getString("album"),
                ),
            )
        }
    }

    @Test
    fun `keeps the extension and skips a name that resolves to nothing`() {
        assertEquals(
            "Radiohead - Creep.flac",
            RenamePattern.apply("%A - %T", "01 - Creep.flac", "Radiohead", "Creep", ""),
        )
        assertEquals(
            null,
            RenamePattern.apply("%A - %T", "no tags.wav", "", "", ""),
        )
    }

    @Test
    fun `flags tokens the desktop would reject`() {
        assertEquals(emptyList<String>(), RenamePattern.invalidTokens("%A - %T (%C)"))
        assertEquals(listOf("%X"), RenamePattern.invalidTokens("%A %X"))
        // A trailing bare '%' is a typo too, not a literal.
        assertEquals(listOf("%"), RenamePattern.invalidTokens("%T %"))
    }
}
