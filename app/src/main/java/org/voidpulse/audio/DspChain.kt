package org.voidpulse.audio

import org.voidpulse.dsp.BiquadFilter
import org.voidpulse.dsp.EqBand
import org.voidpulse.dsp.Headroom
import org.voidpulse.dsp.Limiter
import org.voidpulse.dsp.StereoWidth
import org.voidpulse.viz.SpectrumTap

/**
 * The VoidPulse processing chain, in the order player.py builds it
 * (`_make_sink_bin`, player.py:1819-1981):
 *
 *     preamp -> EQ -> stereo width -> limiter
 *
 * The ordering is not arbitrary. The preamp sits *before* the filters so
 * pulling it down by the EQ's peak lands the loudest point of the curve at
 * 0 dBFS. The limiter sits *after* stereo width because M/S widening can add
 * up to +6 dB and a limiter ahead of it could not catch those overs.
 *
 * Everything runs in float32, matching the desktop chain, which forces
 * `audio/x-raw,format=F32LE` before its filters. [DspAudioSink] does the
 * conversion at the edges -- the Android equivalent of the `audioconvert`
 * elements wrapping the GStreamer chain.
 */
class DspChain {

    @Volatile private var filter = BiquadFilter(2)
    private val stereo = StereoWidth(0)
    private val limiter = Limiter()

    /**
     * Analyser tap.
     *
     * Fed *before* the gain stage, matching the desktop build: the spectrum
     * hangs off playbin's audio-filter, ahead of the volume element, so the
     * bars follow the material's real amplitude rather than the fade ramp.
     */
    val spectrum: SpectrumTap get() = DspSettings.spectrumTap

    /**
     * Whether this chain feeds the analyser.
     *
     * During a crossfade two chains are running; only the one behind the
     * player the session points at feeds the tap. Two writers into a
     * double-buffered tap would interleave halves of two different tracks,
     * which looks like noise rather than like a crossfade.
     */
    @Volatile var feedsSpectrum = true

    /**
     * Bit-perfect mode: the chain reads, and stops writing.
     *
     * An equaliser of ours in the path is no more bit-perfect than Dolby's, so
     * when [org.voidpulse.ui.UiSettings.bitPerfectOutput] is on every
     * processing stage below is skipped and only the analyser tap runs -- it
     * copies, it never modifies. The decode/encode round trip [DspAudioSink]
     * does around this is exact for both encodings it handles (an int16 and
     * its float division by 2^15 map back and forth without loss), so the
     * spectrum can stay lit without costing a single bit.
     */
    @Volatile var bitPerfect = false

    // Volatile throughout: every one of these is written from the UI's thread
    // as the user moves a control and read from the audio thread inside
    // [process]. Without it the audio thread is free to keep a stale copy for
    // as long as its loop runs, which is the difference between a slider that
    // takes effect and one that appears not to work at all.
    @Volatile private var bands: List<EqBand> = emptyList()
    @Volatile private var eqEnabled = false
    @Volatile private var stereoEnabled = false
    @Volatile private var limiterEnabled = false
    @Volatile private var preampDb = 0.0
    @Volatile private var loudnessNorm = false
    @Volatile private var trackGainDb = 0.0
    @Volatile private var balance = 0

    @Volatile private var sampleRate = 48000
    @Volatile private var channelCount = 2
    @Volatile private var gain = 1.0f

    /**
     * True when the chain must run.
     *
     * The analyser counts: even with every processing stage off, the buffers
     * still have to be walked to feed the spectrum.
     */
    val isActive: Boolean
        get() = if (bitPerfect) feedsSpectrum && spectrum.enabled else
            (feedsSpectrum && spectrum.enabled) ||
            balance != 0 ||
            (eqEnabled && filter.isActive) ||
            (stereoEnabled && !stereo.isUnity && channelCount == 2) ||
            limiterEnabled ||
            gain != 1.0f

    fun onFormat(sampleRate: Int, channelCount: Int) {
        this.sampleRate = sampleRate
        this.channelCount = channelCount
        filter = BiquadFilter(channelCount)
        rebuild()
    }

    /** Zero the delay lines. Call on seek, not on parameter changes. */
    fun flush() {
        filter.reset()
        spectrum.reset()
    }

    /** Peak gain of the current EQ curve, in dB. */
    fun headroomDb(): Double =
        Headroom.eqHeadroomDb(bands, sampleRate.toDouble(), eqEnabled)

    private fun rebuild() {
        if (eqEnabled) filter.setBands(bands, sampleRate.toDouble())
        else filter.setSections(emptyList())
        // The combined peak of everything downstream of the preamp: the EQ
        // cascade, the mid/side width matrix and the balance cross-mix. All
        // three are gain stages the final F32 -> S16 conversion would
        // otherwise clip (player.py:1793).
        val headroom = headroomDb() +
            Headroom.stereoWidthHeadroomDb(stereo.width, stereoEnabled, channelCount) +
            Headroom.balanceHeadroomDb(balance)
        gain = Headroom.effectivePreampLinear(
            preampDb, headroom, limiterEnabled, loudnessNorm, trackGainDb,
        ).toFloat()
    }

    fun setEq(newBands: List<EqBand>, enabled: Boolean) {
        bands = newBands
        eqEnabled = enabled
        rebuild()
    }

    fun setPreampDb(db: Double) { preampDb = db; rebuild() }

    fun setLimiterEnabled(enabled: Boolean) { limiterEnabled = enabled; rebuild() }

    fun setStereoWidth(value: Int, enabled: Boolean) {
        stereo.width = value
        stereoEnabled = enabled
        // The width matrix is a gain stage after the preamp, so the staging
        // budget changes with it -- see rebuild().
        rebuild()
    }

    fun setLoudnessNorm(enabled: Boolean, gainDb: Double) {
        loudnessNorm = enabled
        trackGainDb = gainDb
        rebuild()
    }

    fun setBalance(value: Int) {
        balance = value.coerceIn(-100, 100)
        // The cross-mix can add up to +6 dB, so the staging budget moves with it.
        rebuild()
    }

    /**
     * Run the chain over [buf] in place. [length] is a whole number of frames'
     * worth of interleaved samples.
     */
    fun process(buf: FloatArray, length: Int) {
        if (feedsSpectrum) spectrum.feed(buf, length, channelCount, sampleRate)
        if (bitPerfect) return
        if (gain != 1.0f) {
            val g = gain
            for (i in 0 until length) buf[i] *= g
        }
        // Balance sits where the desktop's audiopanorama does: after the
        // preamp, before the EQ (player.py builds pan at :2199 and the EQ bin
        // at :2213). It used to run after the width stage here.
        if (balance != 0 && channelCount == 2) applyBalance(buf, length)
        if (eqEnabled) filter.process(buf, length)
        // In place: this used to copy the buffer in and copy the result back
        // out, two allocations per decoded block on the audio thread.
        if (stereoEnabled && channelCount == 2 && !stereo.isUnity) {
            stereo.processInPlace(buf, length)
        }
        if (limiterEnabled) limiter.process(buf, length)
    }

    /**
     * Stereo balance, matching `audiopanorama` with method=0 on stereo input.
     *
     * Not a pan law: measured against the real element, method=0 *cross-mixes*.
     * Panning left keeps the left channel whole and folds the right into it,
     * while the right fades out -- so at full left both channels are audible in
     * the left speaker instead of half the mix disappearing. The matrix, with
     * `a = |pan|`:
     *
     *     pan < 0:  L' = L + a*R      R' = (1-a)*R
     *     pan > 0:  L' = (1-a)*L      R' = a*L + R
     *
     * (method=1, the psychoacoustic one, is the plain far-channel attenuation
     * people usually expect; the desktop deliberately does not use it.)
     */
    internal fun applyBalance(buf: FloatArray, length: Int) {
        val pan = balance / 100f
        val a = kotlin.math.abs(pan)
        var i = 0
        if (pan < 0f) {
            while (i + 1 < length) {
                val l = buf[i]; val r = buf[i + 1]
                buf[i] = l + a * r
                buf[i + 1] = (1f - a) * r
                i += 2
            }
        } else {
            while (i + 1 < length) {
                val l = buf[i]; val r = buf[i + 1]
                buf[i] = (1f - a) * l
                buf[i + 1] = a * l + r
                i += 2
            }
        }
    }
}
