package org.voidpulse.audio

import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Runs [DspChain] over the PCM on its way to the real sink.
 *
 * Why a decorator instead of Media3's own `AudioProcessor` chain: on Media3
 * 1.11, processors handed to `DefaultAudioSink.Builder` -- via either
 * `setAudioProcessors` or `setAudioProcessorChain` -- never get `configure()`
 * called. Verified on an emulator (API 37) and on real hardware (Samsung
 * SM-X207, API 34), with 16- and 24-bit sources and no offload in play. That
 * release reworked the sink API (`AudioSinkConfig`, `AudioOutputProvider`), so
 * rather than depend on internals that moved, this intercepts at the one point
 * the interface guarantees: [handleBuffer].
 *
 * Conversion at the edges mirrors the desktop pipeline, which wraps its filter
 * chain in `audioconvert` elements to force F32LE and convert back.
 */
@UnstableApi
class DspAudioSink(
    private val chain: DspChain,
    sink: AudioSink,
    /**
     * Used to ask the platform which rates the output declares. Null disables
     * resampling entirely, which is what the unit tests want.
     */
    private val context: android.content.Context? = null,
) : ForwardingAudioSink(sink) {

    /** What the decoder *says* it hands us. */
    private var encoding = C.ENCODING_PCM_16BIT

    /**
     * What it actually hands us, which is not always the same thing.
     *
     * Measured on SM-X207: with float output enabled, Media3 reports
     * `pcmEncoding=FLOAT` for material whose decoder is still producing 16-bit
     * PCM. Reading those bytes as float gives 3.4e38 -- garbage samples at half
     * the frame count, which is audibly distortion playing at the wrong speed.
     * There is no flag that reveals it, so the claim is checked against the
     * data: real float audio lives in +/-1, and nothing in a music file is
     * 1e38. See [verifyFloatClaim].
     */
    private var inEncoding = C.ENCODING_PCM_16BIT

    /** False until a FLOAT claim has been checked against actual samples. */
    private var floatVerified = true

    /**
     * What we hand the real sink, which is the same thing unless soxr ran.
     *
     * Rounding a resampled stream back to 16 bits would throw away precision
     * the resampler just spent work producing, for no gain: once a sample has
     * been through an SRC it is not the file's sample any more, so there is
     * nothing left to be bit-perfect about, and float is what AudioFlinger
     * mixes in anyway. On this project's test device -- whose output runs at
     * 44100 -- that is every 48 kHz file, so it is not a corner case.
     *
     * When soxr is *not* in the path this stays equal to [encoding], and a
     * 16-bit file goes to the DAC as the same 16-bit words it was stored as.
     */
    private var outEncoding = C.ENCODING_PCM_16BIT
    private var supported = false
    private var channelCount = 2

    /**
     * Sample-rate conversion, or null when the file already plays out at the
     * device's rate.
     *
     * This is the stage that makes the port's central rule true: the output is
     * opened at a rate the device declares, and the difference is closed here
     * rather than by AudioFlinger. See [OutputRatePolicy].
     */
    private var soxr: Soxr? = null

    /** End-of-stream tail, held across the retried [playToEndOfStream] calls. */
    private var tail: ByteBuffer? = null
    private var drained = false
    private var lastPresentationTimeUs = 0L

    /**
     * The upstream buffer currently mid-flight.
     *
     * The sink may consume a buffer partially and be handed the same instance
     * again; processing it twice would apply the chain twice to whatever is
     * left. Identity tracking keeps each buffer processed exactly once.
     */
    private var inFlight: ByteBuffer? = null

    /**
     * Whether [inFlight] is going downstream untouched.
     *
     * Decided once, when the buffer first arrives, and held until the sink has
     * taken all of it -- because [DefaultAudioSink.handleBuffer] asserts that a
     * partially consumed buffer is handed back as *the same instance*, and the
     * test that chooses the path can flip between two calls about one buffer.
     * `chain.isActive` is the moving part: it goes true the moment a visualiser
     * appears, which routinely happens a few hundred milliseconds into a track
     * started from an "Open With". The sink was then given the raw buffer,
     * refused it half-consumed, and handed the *processed* copy on the retry --
     *
     *     IllegalArgumentException at DefaultAudioSink.handleBuffer
     *     ExoPlaybackException: Unexpected runtime error
     *
     * -- which stops playback dead a second or two in. Reproduced on SM-X207
     * with an Opus file; nothing about it is codec-specific, it is a race
     * against whenever the chain switches on.
     */
    private var passThrough = false

    /**
     * Processed copy handed downstream.
     *
     * We do not write into the upstream buffer: it can be read-only (measured
     * on SM-X207 with an MP3 -- `java.nio.ReadOnlyBufferException`), and even
     * when writable it belongs to the decoder, which may reuse or re-read it.
     * Consumption is mirrored back onto the original so the caller's position
     * still tracks what the sink actually took.
     */
    private var processed: ByteBuffer? = null
    private var scratch = FloatArray(0)

    /**
     * Peak in/out for the first few buffers after a format change.
     *
     * Whether the chain is genuinely mutating the stream is otherwise
     * invisible without a loopback rig, and "the log says configure ran" is
     * not the same claim. Bounded so it never becomes steady-state spam.
     */
    private var buffersToReport = 0

    override fun configure(config: AudioSink.AudioSinkConfig) {
        val format = config.format
        encoding = format.pcmEncoding
        inEncoding = encoding
        floatVerified = encoding != C.ENCODING_PCM_FLOAT
        supported = encoding == C.ENCODING_PCM_16BIT || encoding == C.ENCODING_PCM_FLOAT
        channelCount = format.channelCount
        chain.onFormat(format.sampleRate, format.channelCount)
        buffersToReport = REPORT_BUFFERS

        soxr?.release()
        soxr = null
        tail = null
        drained = false

        // Resampling only makes sense once the samples are ours to touch; on
        // an encoding we cannot decode, everything below is a pass-through.
        val outRate =
            if (supported && context != null)
                // The encoding matters: it decides which of the device's
                // mixer entries can be claimed, and a 24-bit DAC asked with a
                // 16-bit entry runs 16-bit.
                // Inside the spinner: this is where the slow part now lives.
                // Deciding the rate claims the mixer, waits for the platform
                // to reopen the output and retries across the device
                // re-enumerating -- all of it before the output is even asked
                // for, which is why raising the flag only around the open put
                // the spinner up after the wait was over.
                OutputStatus.during("%.1f kHz".format(format.sampleRate / 1000f)) {
                    OutputRatePolicy.outputRateFor(context, format.sampleRate, encoding)
                }
            else format.sampleRate

        // Always the encoding we were handed.
        //
        // This used to become FLOAT whenever soxr ran, to avoid requantising a
        // freshly resampled stream. That is only safe when the sink downstream
        // was built expecting float -- and it is not: float output is off, so
        // Media3 puts a `ToInt16PcmAudioProcessor` in the pipeline that does
        // not take FLOAT input. The float bytes reached a 16-bit AudioTrack
        // unconverted, which is heard as loud noise on everything that needed
        // resampling. Requantising to 16 bits costs a fraction of a bit of
        // resampler precision; the alternative cost the whole signal.
        outEncoding = encoding
        var outgoing = config
        if (outRate != format.sampleRate) {
            val r = Soxr.create(format.sampleRate, outRate, format.channelCount)
            if (r != null) {
                soxr = r
                outgoing = config.withFormat(retimedFormat(format, outRate, r.ratio))
            } else {
                // Falling back silently would hand the rate decision back to
                // the system, which is the one thing this stage exists to
                // prevent -- so it is said out loud.
                Log.w(TAG, "soxr unavailable: ${format.sampleRate} Hz goes out unconverted")
            }
        }

        Log.i(
            TAG,
            "configure: ${format.sampleRate} Hz, ${format.channelCount} ch, " +
                "pcmEncoding=$encoding -> out $outEncoding" +
                (soxr?.let { " -> soxr ${it.inRate}->${it.outRate}" } ?: " -> rate passthrough") +
                if (supported) ", DSP active" else ", DSP passthrough",
        )
        super.configure(outgoing)
    }

    /**
     * The format as the real sink will see it: the new rate, and the gapless
     * trim counts scaled to match.
     *
     * `encoderDelay`/`encoderPadding` are frame counts the sink trims off the
     * ends for gapless playback. They are counted in *source* frames, so after
     * a rate change they have to be rescaled or the trim lands in the wrong
     * place -- audibly, at every album track boundary.
     */
    private fun retimedFormat(
        format: androidx.media3.common.Format,
        outRate: Int,
        ratio: Double,
    ): androidx.media3.common.Format = format.buildUpon()
        .setSampleRate(outRate)
        .setPcmEncoding(outEncoding)
        .setEncoderDelay(Math.round(format.encoderDelay * ratio).toInt().coerceAtLeast(0))
        .setEncoderPadding(Math.round(format.encoderPadding * ratio).toInt().coerceAtLeast(0))
        .build()

    /**
     * [AudioSink.AudioSinkConfig.Builder] takes the format only at
     * construction, so a retimed config has to be rebuilt field by field.
     *
     * `setPreferredBufferSizeOverride` is deprecated in Media3 1.11 with
     * nothing to replace it: the only other way to carry the value across is
     * the package-private copy constructor. Dropping it instead would silently
     * discard a buffer size the renderer asked for, so it is suppressed rather
     * than left to bury the warnings that do mean something.
     */
    @Suppress("DEPRECATION")
    private fun AudioSink.AudioSinkConfig.withFormat(
        format: androidx.media3.common.Format,
    ): AudioSink.AudioSinkConfig =
        AudioSink.AudioSinkConfig.Builder(format)
            .setPreferredBufferSizeOverride(preferredBufferSizeOverride)
            .setOutputChannelMapping(outputChannelMapping)
            .setTimeline(timeline)
            .setMediaPeriodId(mediaPeriodId)
            .build()

    override fun handleBuffer(
        buffer: ByteBuffer,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int,
    ): Boolean {
        lastPresentationTimeUs = presentationTimeUs
        if (buffer !== inFlight) {
            // A new upstream buffer: choose the path now and commit to it for
            // as long as the sink keeps handing this one back. See [passThrough].
            inFlight = buffer
            // An unverified FLOAT claim can never pass through: the bytes
            // would reach the sink unchecked, and if the claim is wrong they
            // are noise. The same goes for a claim already found wrong, where
            // every buffer has to be re-encoded into what the sink expects.
            passThrough = !supported ||
                (!chain.isActive && soxr == null && floatVerified && inEncoding == outEncoding)
            if (!passThrough) buildProcessed(buffer)
        }
        if (passThrough) {
            val taken = super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
            if (taken) inFlight = null
            return taken
        }
        val out = processed ?: return super.handleBuffer(
            buffer, presentationTimeUs, encodedAccessUnitCount,
        )

        val before = out.position()
        val consumed = super.handleBuffer(out, presentationTimeUs, encodedAccessUnitCount)
        if (consumed && out.hasRemaining()) {
            // The sink flushed itself and reported the buffer as taken,
            // having taken none of it.
            //
            // [DefaultAudioSink.handleBuffer] does exactly that when
            // `AudioOutput.isStalled()` comes back true -- "Resetting stalled
            // audio output", `flush()`, `return true`. That flush is its own,
            // so this decorator never sees it: soxr's filter state and the
            // chain's delay lines would carry the discarded audio into
            // whatever plays next, and the byte mapping below would advance
            // the caller by nothing while telling it the buffer was consumed
            // -- a stall answered with a click and a stuck position.
            Log.w(TAG, "the sink reset a stalled output; dropping this buffer with it")
            dropLocalState()
            buffer.position(buffer.limit())
            inFlight = null
            return true
        }
        if (soxr == null) {
            // Bytes taken downstream map back onto the caller's buffer, scaled
            // by the two sample sizes -- which differ whenever a FLOAT claim
            // turned out to be 16-bit data.
            val taken = (out.position() - before).toLong() *
                bytesPerSample(inEncoding) / bytesPerSample(outEncoding)
            buffer.position(buffer.position() + taken.toInt())
        } else if (consumed) {
            // Under a rate change there is no such mapping, so consumption is
            // all-or-nothing: the input was fully absorbed by soxr when the
            // output was built, and the caller is only told so once the sink
            // has taken every resampled byte.
            buffer.position(buffer.limit())
        }
        if (consumed) inFlight = null
        return consumed
    }

    /**
     * Push soxr's tail before letting the sink finish.
     *
     * The filter holds a few milliseconds of audio internally. Dropping it is
     * inaudible on a single track and a gap on a gapless album, so the tail is
     * written first -- retried across calls, since the renderer calls this
     * repeatedly until [isEnded].
     */
    override fun playToEndOfStream() {
        val r = soxr
        if (r != null && !drained) {
            var t = tail
            if (t == null) {
                val (samples, frames) = r.drain()
                t = if (frames > 0) encode(samples, frames * channelCount) else EMPTY
                tail = t
            }
            if (t.hasRemaining()) {
                super.handleBuffer(t, lastPresentationTimeUs, 1)
                if (t.hasRemaining()) return
            }
            drained = true
        }
        super.playToEndOfStream()
    }

    override fun flush() {
        inFlight = null
        dropLocalState()
        super.flush()
    }

    /**
     * Everything [flush] resets on this side of the decorator.
     *
     * Split out because the sink can flush *itself* -- to reset a stalled
     * output -- without that ever reaching this class, and the two have to
     * throw away the same audio or the next buffer is filtered through the
     * discarded one's tail.
     */
    private fun dropLocalState() {
        passThrough = false
        tail = null
        drained = false
        soxr?.clear()
        chain.flush()
    }

    override fun reset() {
        inFlight = null
        passThrough = false
        tail = null
        drained = false
        soxr?.release()
        soxr = null
        chain.flush()
        super.reset()
    }

    /** Decode to float, run the chain, resample, encode for the real sink. */
    private fun buildProcessed(source: ByteBuffer) {
        if (!floatVerified) verifyFloatClaim(source)
        val n = source.remaining() / bytesPerSample(inEncoding)
        if (scratch.size < n) scratch = FloatArray(n)
        decode(source, n)

        val peakIn = if (buffersToReport > 0) peak(scratch, n) else 0f
        if (chain.isActive) chain.process(scratch, n)
        if (buffersToReport > 0) reportPeak(peakIn, peak(scratch, n), n)

        val r = soxr
        if (r == null) {
            processed = encodeInto(processed, scratch, n)
            return
        }
        val (out, frames) = r.process(scratch, n / channelCount)
        if (frames < 0) {
            // Emitting the unresampled samples would play them at the wrong
            // speed, which is worse than a dropped buffer.
            Log.e(TAG, "soxr failed on a $n-sample buffer; dropping it")
            processed = encodeInto(processed, out, 0)
            return
        }
        processed = encodeInto(processed, out, frames * channelCount)
    }

    private var shorts = ShortArray(0)
    private fun bytesPerSample(enc: Int) = if (enc == C.ENCODING_PCM_FLOAT) 4 else 2

    /**
     * Decide whether a declared FLOAT buffer really contains float.
     *
     * A 16-bit sample read as a float comes out denormal or astronomically
     * large depending on where the bits land; either way it is nowhere near
     * the +/-1 that audio lives in. One buffer is enough to tell, and the
     * answer holds until the next [configure].
     */
    private fun verifyFloatClaim(source: ByteBuffer) {
        val view = source.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
        val checked = minOf(view.remaining(), VERIFY_SAMPLES)
        var worst = 0f
        var nonZero = 0
        var outOfBand = 0
        for (i in 0 until checked) {
            val v = view.get(i)
            val a = kotlin.math.abs(v)
            if (a > 0f) {
                nonZero++
                // Real audio lives between roughly 1e-6 and 1.0. A 16-bit pair
                // reinterpreted as a float takes its exponent from the upper
                // sample, so it lands either denormal-tiny or astronomically
                // large -- almost never in between. The ratio is a far better
                // discriminator than a single outrageous value, which a quiet
                // passage can fail to produce.
                if (a > IMPLAUSIBLE || a < DENORMAL) outOfBand++
            }
            if (v.isNaN() || a > IMPLAUSIBLE) {
                Log.w(
                    TAG,
                    "the decoder declared FLOAT and produced 16-bit PCM " +
                        "(sample $i reads $v); reading it as 16-bit instead",
                )
                inEncoding = C.ENCODING_PCM_16BIT
                floatVerified = true
                return
            }
            worst = maxOf(worst, kotlin.math.abs(v))
        }
        // Silence proves nothing: zero bytes read as float are zero, and read
        // as 16-bit they are zero too. The first version concluded from
        // whatever the first buffer held, which for a track with a quiet
        // opening was silence -- it declared the claim genuine and the audio
        // turned to noise two buffers later, at 3.3e38. Anything below
        // [SIGNIFICANT] is also inconclusive: a 16-bit pair reinterpreted as a
        // float commonly lands on a denormal, which is small rather than
        // absurd. So the verdict waits for a buffer with something in it.
        if (nonZero >= MIN_SAMPLES_TO_JUDGE && outOfBand * 100 / nonZero >= OUT_OF_BAND_PERCENT) {
            Log.w(
                TAG,
                "the decoder declared FLOAT and produced 16-bit PCM " +
                    "($outOfBand of $nonZero samples outside the audio range); " +
                    "reading it as 16-bit instead",
            )
            inEncoding = C.ENCODING_PCM_16BIT
            floatVerified = true
            return
        }
        if (worst < SIGNIFICANT) return
        floatVerified = true
        Log.i(TAG, "FLOAT claim checked over $checked samples, peak %.4f".format(worst))
    }

    /** Read [n] samples out of [source] into [scratch], normalised to ±1. */
    private fun decode(source: ByteBuffer, n: Int) {
        val view = source.duplicate().order(ByteOrder.nativeOrder())
        when (inEncoding) {
            C.ENCODING_PCM_16BIT -> {
                // Bulk copy, then a plain array loop: per-sample
                // ShortBuffer.get() was the biggest cost after soxr.
                if (shorts.size < n) shorts = ShortArray(n)
                view.asShortBuffer().get(shorts, 0, n)
                val sh = shorts
                val sc = scratch
                for (i in 0 until n) sc[i] = sh[i] * (1f / 32768f)
            }
            C.ENCODING_PCM_FLOAT -> view.asFloatBuffer().get(scratch, 0, n)
        }
    }

    /**
     * Write [n] samples of [samples] into a direct buffer in the sink's
     * encoding, reusing [existing] when it is large enough.
     */
    private fun encodeInto(existing: ByteBuffer?, samples: FloatArray, n: Int): ByteBuffer {
        val bytesPerSample = if (outEncoding == C.ENCODING_PCM_FLOAT) 4 else 2
        val bytes = n * bytesPerSample
        var out = existing
        if (out == null || out.capacity() < bytes) {
            out = ByteBuffer.allocateDirect(maxOf(bytes, 1)).order(ByteOrder.nativeOrder())
        }
        out.clear()
        out.limit(bytes)
        when (outEncoding) {
            C.ENCODING_PCM_16BIT -> {
                if (shorts.size < n) shorts = ShortArray(n)
                val sh = shorts
                // Round-to-nearest with the float magic-number trick: adding
                // 1.5 * 2^23 leaves the rounded integer in the low mantissa
                // bits. `Math.round` was the second-largest cost of the whole
                // audio thread. Ties go to even instead of up -- a sub-LSB
                // difference, and only on exact .5 values.
                for (i in 0 until n) {
                    val v = (samples[i] * 32768f).coerceIn(-32768f, 32767f)
                    sh[i] = (java.lang.Float.floatToRawIntBits(v + ROUND_MAGIC) - ROUND_MAGIC_BITS).toShort()
                }
                out.asShortBuffer().put(sh, 0, n)
            }
            C.ENCODING_PCM_FLOAT -> out.asFloatBuffer().put(samples, 0, n)
        }
        out.position(0)
        return out
    }

    /** A standalone encode, for the end-of-stream tail. */
    private fun encode(samples: FloatArray, n: Int): ByteBuffer = encodeInto(null, samples, n)

    private fun peak(a: FloatArray, n: Int): Float {
        var p = 0f
        for (i in 0 until n) { val v = kotlin.math.abs(a[i]); if (v > p) p = v }
        return p
    }

    private fun reportPeak(before: Float, after: Float, samples: Int) {
        buffersToReport--
        val deltaDb = 20.0 * Math.log10((after / before.coerceAtLeast(1e-9f)).toDouble())
        Log.i(
            TAG,
            "buffer[$samples]: peak %.5f -> %.5f (%+.2f dB)".format(before, after, deltaDb),
        )
    }

    private companion object {
        const val TAG = "VoidPulseDsp"
        const val ROUND_MAGIC = 12582912f          // 1.5 * 2^23
        const val ROUND_MAGIC_BITS = 0x4B400000
        const val REPORT_BUFFERS = 4

        /** Samples inspected before a FLOAT claim is believed. */
        const val VERIFY_SAMPLES = 256

        /** No music sample is this loud; only a misread integer is. */
        const val IMPLAUSIBLE = 1.5f

        /** Below this a value is a denormal, not audio. */
        const val DENORMAL = 1e-20f

        /** How many non-zero samples before the ratio below means anything. */
        const val MIN_SAMPLES_TO_JUDGE = 32

        /** Above this share of out-of-range samples, the claim is false. */
        const val OUT_OF_BAND_PERCENT = 5

        /**
         * Below this a buffer decides nothing -- it is silence, or the
         * denormal a misread 16-bit pair turns into.
         */
        const val SIGNIFICANT = 1e-5f

        val EMPTY: ByteBuffer = ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder())
    }
}
