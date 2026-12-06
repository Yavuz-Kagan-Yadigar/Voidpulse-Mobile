package org.voidpulse.viz

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The bar-colour ramp against the desktop's.
 *
 * The reference values come from running the ramp through the real `QColor`,
 * so this pins both the maths and Qt's rounding.
 */
class VizColorTest {

    @Test
    fun `matches the desktop brightness ramp`() {
        val text = javaClass.classLoader!!
            .getResourceAsStream("vizcolor_reference.json")!!.reader().readText()
        val cases = JSONArray(text)
        assertTrue(cases.length() > 50)
        var worst = 0
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val got = VizColor.barColorArgb(
                accentArgb = parseHex(c.getString("accent")),
                brightness = c.getInt("brightness") / 100f,
                dark = c.getBoolean("dark"),
                backgroundArgb = parseHex(c.getString("bg")),
            )
            val want = parseHex(c.getString("expected"))
            // Per channel, since a whole-int compare hides which one drifted.
            for (shift in intArrayOf(16, 8, 0)) {
                val d = kotlin.math.abs(((got shr shift) and 0xFF) - ((want shr shift) and 0xFF))
                if (d > worst) worst = d
            }
            assertEquals(
                "accent=${c.getString("accent")} dark=${c.getBoolean("dark")} " +
                    "bg=${c.getString("bg")} brightness=${c.getInt("brightness")}",
                "#%06X".format(want and 0xFFFFFF), "#%06X".format(got and 0xFFFFFF),
            )
        }
        assertEquals("channel drift", 0, worst)
    }

    private fun parseHex(s: String): Int =
        (0xFF shl 24) or s.removePrefix("#").toInt(16)
}
