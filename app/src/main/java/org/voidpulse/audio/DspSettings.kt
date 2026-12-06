package org.voidpulse.audio

import kotlinx.coroutines.flow.MutableStateFlow
import org.voidpulse.dsp.EqBand
import org.voidpulse.dsp.EqType
import org.voidpulse.viz.SpectrumTap

/**
 * Live DSP settings, shared between the UI and the playback service.
 *
 * A singleton rather than session custom commands: the service is declared
 * without `android:process`, so it shares this process with the UI and a plain
 * object is both correct and far less ceremony than marshalling ten bands
 * through a Bundle on every slider tick. If the service is ever moved to its
 * own process this has to become `MediaController.sendCustomCommand`.
 *
 * Persisted by [org.voidpulse.data.SettingsStore], which loads these at
 * startup and then writes each one as it changes.
 */
object DspSettings {

    /** The desktop default band layout: ten peaks on ISO centres. */
    /**
     * No bands at all, which is where the desktop starts too.
     *
     * `config.json` has no `default_eq_bands` on a fresh install
     * (controlbar.py:928), so the popup opens empty and the user adds what they
     * want. A pre-filled ten-band graphic EQ would be a different instrument
     * from the parametric one this is.
     */
    fun defaultBands(): List<EqBand> = emptyList()

    /**
     * The analyser tap, shared between the audio path that fills it and the
     * UI that drains it -- same-process singleton, for the same reason the
     * settings above are.
     */
    val spectrumTap = SpectrumTap()

    /**
     * Visualiser controls, mirroring the desktop's viz settings.
     *
     * On by default: it fills the transport bar and is the thing that makes
     * the player look like VoidPulse rather than a generic list.
     */
    val vizEnabled = MutableStateFlow(true)
    val vizStyle = MutableStateFlow(VizStyle.BARS)
    val vizInertia = MutableStateFlow(0.5f)
    val vizLogScale = MutableStateFlow(true)

    /**
     * Picture delay, in milliseconds.
     *
     * Bluetooth headsets and USB DACs run hundreds of milliseconds behind; the
     * desktop exposes this so the bars can be pulled back to match what is
     * actually being heard rather than what was just decoded.
     */
    val vizDelayMs = MutableStateFlow(0)

    /** Overall bar height scale, the desktop's "Brightness". */
    /**
     * The play/pause fade's current level, 0..1.
     *
     * The desktop scales bar *height* by this (player.py:2679) and explains
     * why in a long comment: the fade is a dB change, but against a -70 dB
     * floor half volume is only 5% of bar height, so the bars would look frozen
     * for four fifths of the ramp and then fall off a cliff. Scaling height
     * makes them track what is actually being heard.
     *
     * A flow rather than a parameter so the analyser can read it inside its
     * loop; passing it in would restart the coroutine on every ramp step and
     * reset the smoothing.
     */
    val vizFadeGain = MutableStateFlow(1f)

    val vizBrightness = MutableStateFlow(0.4f)

    /**
     * Stop analysing when the app is not in front.
     *
     * The desktop calls this "Bck. Opt." and it exists for the same reason
     * here: an FFT per frame is wasted work behind a lock screen.
     */
    val vizBackgroundOpt = MutableStateFlow(true)

    val eqEnabled = MutableStateFlow(false)
    val bands = MutableStateFlow(defaultBands())
    val preampDb = MutableStateFlow(0.0)
    val limiterEnabled = MutableStateFlow(false)
    val stereoEnabled = MutableStateFlow(false)
    val stereoWidth = MutableStateFlow(50)
    val loudnessNorm = MutableStateFlow(false)

    /**
     * The current track's ReplayGain, in dB, read from its tags.
     *
     * 0.0 means "no tag", which is also a no-op gain, so callers need not tell
     * untagged from an explicit 0 dB -- the same convention as the desktop's
     * `rg_track_gain_db` (cover_art.py).
     */
    val trackGainDb = MutableStateFlow(0.0)

    /**
     * Left/right balance, -100 (full left) to +100 (full right).
     *
     * The desktop's `audiopanorama` stage (player.py:1845), configured with
     * method=0 so it pans without downmixing to mono.
     */
    val balance = MutableStateFlow(0)

    fun updateBand(index: Int, transform: (EqBand) -> EqBand) {
        bands.value = bands.value.toMutableList().also { it[index] = transform(it[index]) }
    }

    /** Draw styles carried over from the desktop visualiser. */
    enum class VizStyle { BARS, FILL, LINE, LINE_FILL }

    fun setLoudnessNorm(on: Boolean) { loudnessNorm.value = on }

    /**
     * Add a band.
     *
     * Placed at the geometric centre of the widest gap in the current layout,
     * so a new band lands somewhere useful instead of on top of an existing
     * one. Capped at [org.voidpulse.dsp.EqPresetCodec.MAX_EQ_BANDS], which is
     * what the filter chain and the preset format both assume.
     */
    fun addBand() {
        val current = bands.value
        if (current.size >= org.voidpulse.dsp.EqPresetCodec.MAX_EQ_BANDS) return
        val sorted = current.sortedBy { it.f0 }
        val f = when {
            sorted.isEmpty() -> 1000.0
            else -> {
                var bestGap = 0.0
                var bestF = 1000.0
                var prev = 20.0
                for (b in sorted) {
                    val gap = kotlin.math.ln(b.f0 / prev)
                    if (gap > bestGap) { bestGap = gap; bestF = kotlin.math.sqrt(prev * b.f0) }
                    prev = b.f0
                }
                val tailGap = kotlin.math.ln(20000.0 / prev)
                if (tailGap > bestGap) kotlin.math.sqrt(prev * 20000.0) else bestF
            }
        }
        bands.value = current + EqBand(f0 = f, gainDb = 0.0, q = 1.0, type = EqType.PEAK)
    }

    /**
     * Remove a band. Every band can go, including the last one -- an empty EQ
     * is a valid state, and the desktop's is empty until you add to it.
     */
    fun removeBand(index: Int) {
        val current = bands.value
        if (index !in current.indices) return
        bands.value = current.filterIndexed { i, _ -> i != index }
    }

    fun removeLastBand() {
        if (bands.value.isNotEmpty()) removeBand(bands.value.lastIndex)
    }
}

/**
 * Saved EQ profiles.
 *
 * The desktop keeps named profiles next to the bands with Save / Delete /
 * Set Default (eq.py), and the name shown in the combo is what a preset import
 * fills in.
 */
object EqProfiles {

    data class Profile(val name: String, val bands: List<EqBand>, val preampDb: Double)

    val all = MutableStateFlow<List<Profile>>(emptyList())
    val current = MutableStateFlow("")
    val defaultName = MutableStateFlow("")

    fun save(name: String) {
        if (name.isBlank()) return
        val entry = Profile(name.trim(), DspSettings.bands.value, DspSettings.preampDb.value)
        all.value = all.value.filterNot { it.name == entry.name } + entry
        current.value = entry.name
    }

    fun load(name: String) {
        val p = all.value.firstOrNull { it.name == name } ?: return
        DspSettings.bands.value = p.bands
        DspSettings.preampDb.value = p.preampDb
        current.value = p.name
    }

    fun delete(name: String) {
        all.value = all.value.filterNot { it.name == name }
        if (current.value == name) current.value = ""
        if (defaultName.value == name) defaultName.value = ""
    }

    fun setDefault(name: String) { defaultName.value = name }

    /**
     * Start a profile from nothing: no bands, no preamp, no name.
     *
     * "New profile" used to clear the name and leave the curve alone, which
     * made it a "save this under another name" -- useful, but not what it
     * says. Building one up from silence is what the band list and its "+ Add
     * Band" button are for.
     */
    fun startNew() {
        DspSettings.bands.value = emptyList()
        DspSettings.preampDb.value = 0.0
        current.value = ""
    }
}
