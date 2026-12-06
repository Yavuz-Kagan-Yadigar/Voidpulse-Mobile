package org.voidpulse.dsp

import java.math.BigDecimal
import java.math.RoundingMode
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** A parametric EQ preset: a name, a preamp trim, and up to [EqPresetCodec.MAX_EQ_BANDS] bands. */
data class EqPreset(
    val name: String,
    val preampDb: Double,
    val bands: List<EqBand>,
)

/** One parsed preset plus what had to be thrown away to get there. */
data class EqPresetImport(
    val preset: EqPreset,
    val skipped: Int,
    val truncated: Int,
)

/**
 * PowerAmp / Wavelet / AutoEQ parametric EQ preset codec, ported from
 * `eq.py:600-800`.
 *
 * Format:
 * ```
 * [{"name": "...", "preamp": 0.0, "parametric": true, "bands": [
 *     {"type": 3, "frequency": 1000, "q": 1.0, "gain": -3.0, ...}, ...
 * ]}]
 * ```
 * A bare object (rather than a one-element array) is also accepted.
 */
object EqPresetCodec {

    // Mirrors constants.py
    const val MAX_EQ_BANDS = 10
    const val EQ_FREQ_MIN = 20.0
    const val EQ_FREQ_MAX = 22000.0
    const val EQ_GAIN_MIN = -10.0
    const val EQ_GAIN_MAX = 10.0
    const val EQ_Q_MIN = 0.1
    const val EQ_Q_MAX = 10.0

    /**
     * External band-type integers to [EqType]. The two numberings differ:
     * externally 0 is low shelf and 3 is peak, internally 0 is peak and 1 is
     * low shelf. Code 5 is an alternate high-shelf used by some exporters.
     */
    private val JSON_TO_INTERNAL = mapOf(
        0 to EqType.LOWSHELF,
        1 to EqType.HIGHSHELF,
        2 to EqType.LOWPASS,
        3 to EqType.PEAK,
        4 to EqType.HIGHPASS,
        5 to EqType.HIGHSHELF,
        6 to EqType.NOTCH,
    )

    private val INTERNAL_TO_JSON = mapOf(
        EqType.PEAK to 3,
        EqType.LOWSHELF to 0,
        EqType.HIGHSHELF to 1,
        EqType.LOWPASS to 2,
        EqType.HIGHPASS to 4,
        EqType.NOTCH to 6,
    )

    /**
     * Parse every preset in [json].
     *
     * Returns an empty list when the document is not a preset at all. A preset
     * whose bands are all unparseable is dropped too -- matching the desktop
     * build, which refuses the import rather than loading an empty EQ.
     */
    fun parse(json: String): List<EqPresetImport> {
        val root = try {
            JSONTokener(json).nextValue()
        } catch (_: Exception) {
            return emptyList()
        }
        val presets = when (root) {
            is JSONObject -> listOf(root)
            is JSONArray -> (0 until root.length()).mapNotNull { root.optJSONObject(it) }
            else -> return emptyList()
        }
        return presets.mapNotNull { parseOne(it) }
    }

    private fun parseOne(obj: JSONObject): EqPresetImport? {
        val raw = obj.optJSONArray("bands") ?: return null
        if (raw.length() == 0) return null

        val bands = ArrayList<EqBand>()
        var skipped = 0
        for (i in 0 until raw.length()) {
            val b = raw.optJSONObject(i)
            // `frequency` is the only required field; anything malformed is
            // counted and skipped rather than failing the whole import.
            val freqRaw = b?.opt("frequency")
            val freq = asDouble(freqRaw)
            if (freq == null) {
                skipped++
                continue
            }
            val gain = asDouble(b.opt("gain")) ?: 0.0
            val q = asDouble(b.opt("q")) ?: 1.0
            val jtype = asDouble(b.opt("type"))?.toInt() ?: 3

            bands.add(
                EqBand(
                    f0 = freq.coerceIn(EQ_FREQ_MIN, EQ_FREQ_MAX),
                    gainDb = gain.coerceIn(EQ_GAIN_MIN, EQ_GAIN_MAX),
                    q = q.coerceIn(EQ_Q_MIN, EQ_Q_MAX),
                    type = JSON_TO_INTERNAL[jtype] ?: EqType.PEAK,
                )
            )
        }
        if (bands.isEmpty()) return null

        val truncated = maxOf(0, bands.size - MAX_EQ_BANDS)
        val kept = if (truncated > 0) bands.subList(0, MAX_EQ_BANDS).toList() else bands

        return EqPresetImport(
            preset = EqPreset(
                name = obj.optString("name", "").trim(),
                preampDb = asDouble(obj.opt("preamp")) ?: 0.0,
                bands = kept,
            ),
            skipped = skipped,
            truncated = truncated,
        )
    }

    /** Numbers may arrive as JSON numbers or as strings; anything else is invalid. */
    private fun asDouble(v: Any?): Double? = when (v) {
        null, JSONObject.NULL -> null
        is Number -> v.toDouble()
        is String -> v.trim().toDoubleOrNull()
        else -> null
    }

    /** Serialise [preset] in the PowerAmp-compatible format. */
    fun export(preset: EqPreset): String {
        val bands = JSONArray()
        val n = preset.bands.size
        preset.bands.forEachIndexed { idx, band ->
            bands.put(
                JSONObject()
                    .put("type", INTERNAL_TO_JSON[band.type] ?: 3)
                    .put("channels", 0)
                    .put("frequency", round(band.f0, 6))
                    .put("q", round(band.q, 9))
                    .put("gain", round(band.gainDb, 9))
                    .put("color", bandColorArgb(idx, n))
            )
        }
        val obj = JSONObject()
            .put("name", preset.name.ifBlank { "VoidPulse EQ" })
            .put("preamp", round(preset.preampDb, 2))
            .put("parametric", true)
            .put("bands", bands)
        return JSONArray().put(obj).toString(1)
    }

    /**
     * The per-band hue the EQ graph draws, packed as signed 32-bit ARGB.
     *
     * hue = (idx * 360 / n) % 360 at saturation 0.8, value 1.0. PowerAmp
     * expects a signed value, so anything above 0x7FFFFFFF wraps negative.
     */
    fun bandColorArgb(idx: Int, bandCount: Int): Int {
        val hue = (idx * 360.0 / maxOf(1, bandCount)) % 360.0
        val (r, g, b) = hsvToRgb8(hue, 0.8, 1.0)
        // Alpha is always 0xFF, so this always overflows into the sign bit --
        // Kotlin's Int is already two's complement, which is exactly the
        // wrap the Python side does by hand.
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    /**
     * HSV to 8-bit RGB, matching `QColor.fromHsvF(h, s, v)` followed by
     * `.red()/.green()/.blue()`.
     *
     * Two Qt details this has to reproduce, both found by comparing against
     * real QColor output rather than from the docs:
     *  - hue is stored in hundredths of a degree, so it is quantised first;
     *  - each channel rounds straight to 8 bits, not through 16.
     */
    private fun hsvToRgb8(hueDegRaw: Double, s: Double, v: Double): Triple<Int, Int, Int> {
        // QColor::fromHsvF stores hue as qRound(h * 36000) / 100 degrees.
        val hueDeg = Math.round(hueDegRaw / 360.0 * 36000.0) / 100.0
        val h = hueDeg / 60.0
        val i = Math.floor(h).toInt()
        val f = h - i
        val p = v * (1.0 - s)
        val q = v * (1.0 - s * f)
        val t = v * (1.0 - s * (1.0 - f))
        val (rf, gf, bf) = when (i % 6) {
            0 -> Triple(v, t, p)
            1 -> Triple(q, v, p)
            2 -> Triple(p, v, t)
            3 -> Triple(p, q, v)
            4 -> Triple(t, p, v)
            else -> Triple(v, p, q)
        }
        return Triple(to8(rf), to8(gf), to8(bf))
    }

    private fun to8(x: Double): Int =
        Math.round(x * 255.0).toInt().coerceIn(0, 255)

    /** Python's round(): half-to-even, unlike Kotlin's round-half-up. */
    private fun round(x: Double, digits: Int): Double =
        BigDecimal(x).setScale(digits, RoundingMode.HALF_EVEN).toDouble()
}
