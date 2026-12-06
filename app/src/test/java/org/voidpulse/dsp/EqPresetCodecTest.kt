package org.voidpulse.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * EQ preset codec tests.
 *
 * The type tables and band colours are pinned to `preset_reference.csv`, which
 * is generated from the shipping `eq.py` and Qt's own HSV conversion. The
 * clamping/defaulting rules are asserted directly against the contract
 * documented in `_import_json_profile`.
 */
class EqPresetCodecTest {

    private fun reference(): Map<String, String> =
        javaClass.classLoader!!.getResourceAsStream("preset_reference.csv")!!
            .bufferedReader().useLines { lines ->
                lines.filterNot { it.isBlank() || it.startsWith("#") }
                    .map { it.substringBefore('=') to it.substringAfter('=') }
                    .toMap()
            }

    @Test
    fun `band type tables match eq_py`() {
        val ref = reference()
        // Round-trip every internal type through the external numbering.
        for (internal in 0..5) {
            val jt = ref["internal_to_json:$internal"]?.toInt()
                ?: error("missing internal_to_json:$internal")
            val backTo = ref["json_to_internal:$jt"]?.toInt()
                ?: error("missing json_to_internal:$jt")
            val json = """[{"bands":[{"frequency":1000,"type":$jt}]}]"""
            val parsed = EqPresetCodec.parse(json).single().preset.bands.single()
            assertEquals("json type $jt", backTo, parsed.type)

            val exported = EqPresetCodec.export(
                EqPreset("t", 0.0, listOf(EqBand(1000.0, 0.0, 1.0, internal)))
            )
            assertTrue("internal $internal should export as $jt",
                exported.contains("\"type\": $jt"))
        }
    }

    @Test
    fun `band colours match Qt`() {
        val ref = reference()
        for (n in 1..10) {
            for (idx in 0 until n) {
                val expected = ref["color:$n,$idx"]?.toInt() ?: error("missing color:$n,$idx")
                assertEquals("n=$n idx=$idx", expected, EqPresetCodec.bandColorArgb(idx, n))
            }
        }
    }

    @Test
    fun `values are clamped to the EQ ranges`() {
        val json = """
            [{"name":"clamp","bands":[
              {"frequency":5,"gain":-99,"q":0.001,"type":3},
              {"frequency":99999,"gain":99,"q":9999,"type":3}
            ]}]
        """.trimIndent()
        val bands = EqPresetCodec.parse(json).single().preset.bands
        assertEquals(EqPresetCodec.EQ_FREQ_MIN, bands[0].f0, 0.0)
        assertEquals(EqPresetCodec.EQ_GAIN_MIN, bands[0].gainDb, 0.0)
        assertEquals(EqPresetCodec.EQ_Q_MIN, bands[0].q, 0.0)
        assertEquals(EqPresetCodec.EQ_FREQ_MAX, bands[1].f0, 0.0)
        assertEquals(EqPresetCodec.EQ_GAIN_MAX, bands[1].gainDb, 0.0)
        assertEquals(EqPresetCodec.EQ_Q_MAX, bands[1].q, 0.0)
    }

    @Test
    fun `missing optional fields take their documented defaults`() {
        val b = EqPresetCodec.parse("""[{"bands":[{"frequency":1000}]}]""")
            .single().preset.bands.single()
        assertEquals(0.0, b.gainDb, 0.0)   // gain defaults to 0.0
        assertEquals(1.0, b.q, 0.0)        // q defaults to 1.0
        assertEquals(EqType.PEAK, b.type)  // type defaults to 3 -> peak
    }

    @Test
    fun `bands without a frequency are skipped not fatal`() {
        val r = EqPresetCodec.parse(
            """[{"bands":[{"gain":3},{"frequency":1000},{"frequency":"nope"}]}]"""
        ).single()
        assertEquals(1, r.preset.bands.size)
        assertEquals(2, r.skipped)
    }

    @Test
    fun `band count is truncated to the EQ maximum`() {
        val bands = (1..14).joinToString(",") { """{"frequency":${it * 100}}""" }
        val r = EqPresetCodec.parse("""[{"bands":[$bands]}]""").single()
        assertEquals(EqPresetCodec.MAX_EQ_BANDS, r.preset.bands.size)
        assertEquals(4, r.truncated)
    }

    @Test
    fun `a bare object is accepted as well as an array`() {
        val asObject = EqPresetCodec.parse("""{"name":"solo","bands":[{"frequency":1000}]}""")
        assertEquals(1, asObject.size)
        assertEquals("solo", asObject.single().preset.name)
    }

    @Test
    fun `multiple presets are all returned so the caller can choose`() {
        val json = """
            [{"name":"a","bands":[{"frequency":100}]},
             {"name":"b","bands":[{"frequency":200}]}]
        """.trimIndent()
        assertEquals(listOf("a", "b"), EqPresetCodec.parse(json).map { it.preset.name })
    }

    @Test
    fun `garbage and empty presets yield nothing`() {
        assertTrue(EqPresetCodec.parse("not json").isEmpty())
        assertTrue(EqPresetCodec.parse("[]").isEmpty())
        assertTrue(EqPresetCodec.parse("""[{"bands":[]}]""").isEmpty())
        assertTrue(EqPresetCodec.parse("""[{"name":"no bands"}]""").isEmpty())
    }

    @Test
    fun `export round-trips back through parse`() {
        val original = EqPreset(
            name = "round trip",
            preampDb = -3.25,
            bands = listOf(
                EqBand(31.5, 4.0, 1.0, EqType.LOWSHELF),
                EqBand(1000.0, -2.5, 2.0, EqType.PEAK),
                EqBand(16000.0, 7.0, 0.7, EqType.HIGHSHELF),
                EqBand(60.0, 0.0, 0.707, EqType.HIGHPASS),
                EqBand(9000.0, 0.0, 8.0, EqType.NOTCH),
            ),
        )
        val back = EqPresetCodec.parse(EqPresetCodec.export(original)).single().preset
        assertEquals(original.name, back.name)
        assertEquals(original.preampDb, back.preampDb, 1e-9)
        assertEquals(original.bands.size, back.bands.size)
        for (i in original.bands.indices) {
            assertEquals(original.bands[i].f0, back.bands[i].f0, 1e-6)
            assertEquals(original.bands[i].gainDb, back.bands[i].gainDb, 1e-9)
            assertEquals(original.bands[i].q, back.bands[i].q, 1e-9)
            assertEquals(original.bands[i].type, back.bands[i].type)
        }
    }
}
