package org.voidpulse.audio

import android.util.Log
import java.nio.ByteBuffer

/**
 * One open AAudio stream, owned by native code.
 *
 * A thin handle over `bitperfect_output.cpp`: the decisions that make the
 * stream bit-perfect live there, and this side only carries data across and
 * reports back what the device actually granted.
 *
 * Not thread-safe. Media3 drives one of these from its renderer thread; the
 * only other thread that touches the native object is Oboe's callback, and the
 * two meet in the ring buffer rather than here.
 */
class BitPerfectOutput private constructor(private var handle: Long) {

    /** Semicolon-separated `key=value` read back from the open stream. */
    private val fields: Map<String, String> by lazy {
        nativeDescribe(handle).split(';').mapNotNull {
            val i = it.indexOf('=')
            if (i < 0) null else it.substring(0, i) to it.substring(i + 1)
        }.toMap()
    }

    val sampleRate: Int get() = nativeSampleRate(handle)
    val bufferFrames: Long get() = nativeBufferFrames(handle)

    /** EXCLUSIVE means AudioFlinger's mixer, and its effects, are not in the path. */
    val exclusive: Boolean get() = fields["sharingMode"] == "EXCLUSIVE"
    val mmap: Boolean get() = fields["mmapUsed"] == "true"

    /**
     * Whether the MMAP read-back means anything.
     *
     * Oboe reaches AAudio's MMAP query through a non-public symbol; where that
     * is missing the answer is "unknown", and reporting that as "no" would be
     * a different claim than the one we can support.
     */
    val mmapQueryAvailable: Boolean get() = fields["mmapQueryAvailable"] == "true"

    /** True when the device refused the source's own sample format. */
    val converting: Boolean get() = fields["converting"] == "true"

    val format: String get() = fields["format"].orEmpty()
    val performanceMode: String get() = fields["performanceMode"].orEmpty()
    val framesPerBurst: Int get() = fields["framesPerBurst"]?.toIntOrNull() ?: 0
    val deviceId: Int get() = fields["deviceId"]?.toIntOrNull() ?: 0
    val description: String get() = nativeDescribe(handle)

    /**
     * The claim this whole path exists to make, in one place.
     *
     * Exclusive and MMAP together are what take the stream out of the mixer;
     * a format conversion on our side means the samples reaching the DAC are
     * no longer the samples that were decoded.
     */
    val bitPerfect: Boolean get() = exclusive && mmap && !converting

    /** @return bytes taken, which is less than offered when the ring is full. */
    fun write(buffer: ByteBuffer): Int {
        val bytes = buffer.remaining()
        if (bytes == 0) return 0
        val written = nativeWrite(handle, buffer, buffer.position(), bytes)
        if (written < 0) {
            Log.e(TAG, "write: not a direct buffer")
            return 0
        }
        buffer.position(buffer.position() + written)
        return written
    }

    fun play() = nativePlay(handle)
    fun pause() = nativePause(handle)

    /** End of stream: play out what is buffered, then let the position finish. */
    fun stop() = nativeStop(handle)

    fun flush() = nativeFlush(handle)
    fun setVolume(volume: Float) = nativeSetVolume(handle, volume)

    /** Frames heard so far -- what is still in the hardware buffer is excluded. */
    fun positionFrames(): Long = nativePositionFrames(handle)

    fun isStalled(): Boolean = nativeIsStalled(handle)
    fun underrunCount(): Int = nativeUnderrunCount(handle)
    fun isDisconnected(): Boolean = nativeIsDisconnected(handle)

    /**
     * Tell this stream a newer one owns the device now.
     *
     * Called on the outgoing output when the next one opens. Without it a
     * stream disconnected by our own rate change rebuilds itself at its old
     * rate and takes the hardware with it -- measured as every track after a
     * 96 kHz one being resampled by AudioFlinger.
     */
    fun supersede() {
        if (handle != 0L) nativeSupersede(handle)
    }

    /** True once a newer output has taken the device; this one plays silence. */
    fun isSuperseded(): Boolean = handle != 0L && nativeIsSuperseded(handle)

    /**
     * True once [release] has run: this stream is gone, not merely quiet.
     *
     * Distinct from [isSuperseded], and the distinction was a measured fault.
     * A stream that is *released* cannot be superseded -- [supersede] needs a
     * handle to write the flag through, so it silently does nothing, and
     * [isSuperseded] then answers false for the rest of the object's life. The
     * post-open rate check reads that as "still the output that matters" and
     * corrects the hardware to the dead stream's rate.
     *
     * Measured on a Simgot DAC handing 48 kHz over to 44.1 kHz: the outgoing
     * stream was released, the incoming one opened at 44100 and the device
     * followed it, and then the outgoing stream's check -- scheduled 700 ms
     * earlier -- woke up, saw 44100 against its own 48000 and claimed the DAC
     * back to 48000. `rate check: opened=48000 measured=44100`,
     * `recovery claim for 48000 Hz: granted=true`, and the track that was
     * actually playing spent its whole length being resampled by AudioFlinger.
     */
    val released: Boolean get() = handle == 0L

    /**
     * How many times the stream has been rebuilt under us.
     *
     * A rebuild reopens at the rate this stream was created with, and an
     * audio-server restart -- the usual reason for one -- can leave the device
     * running something else. The caller watches this so a rebuilt stream gets
     * the same rate check a freshly opened one does.
     */
    fun rebuildCount(): Int = if (handle == 0L) 0 else nativeRebuildCount(handle)

    fun release() {
        if (handle != 0L) {
            nativeClose(handle)
            handle = 0L
            noteClosed(openedAtRate)
        }
    }

    /** The rate this stream was opened at, for the live-rate register. */
    private var openedAtRate = 0

    private external fun nativeDescribe(handle: Long): String
    private external fun nativeIsExclusive(handle: Long): Boolean

    /** Live, unlike [exclusive]: the stream can be rebuilt as something else. */
    fun isExclusiveNow(): Boolean = handle != 0L && nativeIsExclusive(handle)
    private external fun nativeWrite(handle: Long, buffer: ByteBuffer, offset: Int, bytes: Int): Int
    private external fun nativePlay(handle: Long)
    private external fun nativePause(handle: Long)
    private external fun nativeStop(handle: Long)
    private external fun nativeFlush(handle: Long)
    private external fun nativeClose(handle: Long)
    private external fun nativeSetVolume(handle: Long, volume: Float)
    private external fun nativePositionFrames(handle: Long): Long
    private external fun nativeBufferFrames(handle: Long): Long
    private external fun nativeSampleRate(handle: Long): Int
    private external fun nativeIsStalled(handle: Long): Boolean
    private external fun nativeUnderrunCount(handle: Long): Int
    private external fun nativeIsDisconnected(handle: Long): Boolean
    private external fun nativeSupersede(handle: Long)
    private external fun nativeIsSuperseded(handle: Long): Boolean
    private external fun nativeRebuildCount(handle: Long): Int

    companion object {
        private const val TAG = "VoidPulseBitPerfect"

        /** Sample encodings the native side accepts, mirroring `SourceEncoding`. */
        const val ENCODING_I16 = 0
        const val ENCODING_FLOAT = 1

        private val ready: Boolean by lazy {
            runCatching { System.loadLibrary("voidpulse_audio") }
                .onFailure { Log.e(TAG, "native library unavailable", it) }
                .isSuccess
        }

        /**
         * Open a stream, or null when the device would not give us one.
         *
         * @param allowSharedFallback when false, an exclusive stream is the
         *   only acceptable outcome -- a device without one falls back to the
         *   normal sink rather than pretending. When true, a shared stream is
         *   taken and [bitPerfect] reports false.
         */
        /**
         * Whether an exclusive stream is still worth asking for.
         *
         * Asking is not free: a refused attempt is a full open and close
         * against the audio policy service, and the open path tries two of
         * them before settling for a shared stream. On a device that never
         * grants exclusive that is two wasted round trips per track, on top of
         * the one that works -- and this device's policy service answers
         * `AudioPolicy timeout listAudioPorts` and takes `audioserver` down
         * with it when it is pushed. Measured: with this path in use the
         * server restarted twice over ten tracks; with it off, never.
         *
         * So exclusive is asked for once. If the device refuses, later opens
         * go straight to the stream it will actually give.
         */
        @Volatile
        private var exclusiveWorthTrying = true

        /**
         * The rate an exclusive endpoint is expected to run at: the platform's
         * own output rate. Set by the provider (it has a context). There is no
         * probing -- every MMAP open, even one that is thrown away, is a thread
         * creation the audio server may not survive.
         */
        @Volatile
        var exclusiveRateHint = 0

        /** Per output device: the rate its exclusive endpoint runs at, 0 = none. */
        private val exclusiveRates = java.util.concurrent.ConcurrentHashMap<Int, Int>()

        /**
         * Asked of the device rather than assumed: an exclusive open with no
         * rate requested is answered with the endpoint's own. One real open
         * and close per device, remembered -- including a refusal.
         */
        /**
         * Whether an exclusive stream will be tried for [rate] on [deviceId].
         *
         * The mixer preference must then be left alone: an exclusive stream
         * never meets the mixer, and setting one reconfigures the USB device
         * -- measured, every claim was followed by the DAC resetting and
         * coming back under a new id, taking the exclusive stream with it.
         */
        /**
         * The rate exclusive would run at on [deviceId], or 0 when it is off,
         * refused, or not offered there. What the rate policy converts to when
         * the user asked for that.
         */
        fun exclusiveTargetRate(deviceId: Int): Int =
            if (org.voidpulse.ui.UiSettings.exclusiveOutput.value && exclusiveWorthTrying)
                exclusiveRateOf(deviceId) else 0

        fun exclusivePlannedAt(deviceId: Int, rate: Int): Boolean =
            org.voidpulse.ui.UiSettings.exclusiveOutput.value &&
                exclusiveWorthTrying && exclusiveRateOf(deviceId) == rate


        /**
         * Outputs where exclusive can bring the audio server down.
         *
         * Measured on a Redmi Note 9S with a USB DAC (a USB headset to the
         * platform): with another app's audio in play, starting an MMAP stream
         * on such an output made `audioserver` abort -- `pre_lock: invalid
         * mutex order (previous) MelReporter_Mutex (new) ThreadBase_Mutex`, from
         * `MmapPlaybackThread::startMelComputation_l`, the sound-dose
         * computation the platform runs on headphone patches. With nothing else
         * using audio the same stream opened, paused, resumed and changed
         * track across a dozen starts without one. Each abort restarts the
         * server and re-enumerates the DAC, so it is worth saying out loud, and
         * worth stopping after twice ([noteExclusiveLost]). Types are numeric
         * because the newest are above this app's minSdk.
         */
        fun exclusiveRiskyFor(deviceType: Int): Boolean = deviceType in HEADPHONE_TYPES

        private val HEADPHONE_TYPES = setOf(3, 4, 8, 22, 23, 26, 30)

        /** Never reset by a device change: the crash re-enumerates the DAC itself. */
        private var losses = 0

        /**
         * An exclusive stream was lost within seconds of opening. Twice in a
         * row and exclusive is dropped for this run -- the alternative is
         * feeding the same crash again on every track.
         */
        fun noteExclusiveLost() {
            if (++losses >= 2) {
                Log.w(TAG, "exclusive lost twice right after opening; not asking again this run")
                exclusiveWorthTrying = false
            }
        }

        private fun exclusiveRateOf(deviceId: Int): Int {
            if (deviceId <= 0) return 0
            // Not cached while the hint is still unknown: the first configure of
            // a run can come before the output provider has been created, and
            // a cached 0 reads as "this device refused exclusive" for the rest
            // of the run.
            if (exclusiveRateHint <= 0) return 0
            return exclusiveRates.getOrPut(deviceId) { exclusiveRateHint }
        }

        @JvmStatic
        private external fun nativeSetLowPower(on: Boolean)

        fun open(
            sampleRate: Int,
            channelCount: Int,
            sourceEncoding: Int,
            deviceId: Int,
            ringFrames: Int,
            allowSharedFallback: Boolean,
        ): BitPerfectOutput? {
            if (!ready) return null
            val wantExclusive = org.voidpulse.ui.UiSettings.exclusiveOutput.value
            val instance = BitPerfectOutput(0L)
            // Exclusive only where the device's exclusive endpoint runs this
            // very rate. The endpoint is fixed-rate: asking it for another one
            // is refused, and the refused attempt can leave the endpoint
            // half-open, which then refuses the *next* request too -- the
            // "sometimes exclusive, sometimes not" this used to produce.
            //
            // Measured again on the 9S + Simgot DAC: exclusive at the
            // endpoint's own 48 kHz runs and stays bit-perfect; asking for
            // 44.1 kHz is granted once and the stream dies immediately, after
            // which the endpoint answers ErrorInternal. The hint-based gate
            // below is the correct policy for that hardware.
            val exclusiveRate = if (wantExclusive && exclusiveWorthTrying) exclusiveRateOf(deviceId) else 0
            val tryExclusive = exclusiveRate == sampleRate
            if (wantExclusive && exclusiveWorthTrying && !tryExclusive) {
                Log.i(
                    TAG,
                    "exclusive on device $deviceId runs at $exclusiveRate Hz only; " +
                        "$sampleRate Hz opens shared, at its own rate",
                )
            }
            // Shared streams without the low-latency flag move in ~20 ms bursts.
            nativeSetLowPower(!tryExclusive)
            val handle = instance.nativeOpen(
                sampleRate, channelCount, sourceEncoding, deviceId, ringFrames,
                allowSharedFallback, tryExclusive,
            )
            if (handle == 0L) return null
            instance.handle = handle
            instance.openedAtRate = instance.sampleRate
            noteOpened(instance.openedAtRate)
            if (tryExclusive) {
                if (!instance.exclusive) {
                    // Asked at the rate the endpoint should run and refused:
                    // not asked again for this device until a device change
                    // ([forgetExclusiveVerdict]) -- every attempt is an MMAP
                    // thread creation the audio server may not survive.
                    exclusiveRates[deviceId] = 0
                    Log.i(TAG, "device $deviceId refused exclusive; not asking again for it")
                } else {
                    Log.i(TAG, "exclusive granted at $sampleRate Hz on device $deviceId")
                }
            }
            return instance
        }

        /** A new device may well answer differently. */
        fun forgetExclusiveVerdict() {
            exclusiveWorthTrying = losses < 2
            exclusiveRates.clear()
        }

        /**
         * The rates streams are open at *right now*, across every output.
         *
         * For the one question the rate policy could not answer and needed to:
         * "is there audio playing that claiming this rate would destroy?"
         *
         * Media3 configures the sink for the next track as soon as the decoder
         * reaches its format, which under gapless playback is while the
         * current one is still playing -- measured on a Simgot DAC at fifteen
         * seconds before the boundary, not the second and a half the rate
         * look-ahead is sized for. Claiming the next track's rate there
         * reconfigures the device under the stream that is still playing: it
         * is disconnected, rebuilds itself at its own rate, is disconnected
         * again, and the two fight for the rest of the track. Measured:
         * thirty-seven rebuilds over fifteen and a half seconds, no audio, and
         * a spinner saying the output was being prepared -- which is exactly
         * what "sometimes it says it is setting the output rate and will not
         * play" looks like from the outside.
         *
         * So the claim is deferred while this says something else is playing.
         * Nothing is lost by waiting: the provider claims the rate again in
         * [BitPerfectAudioOutputProvider.getAudioOutput], a few hundred
         * milliseconds before the new stream opens and after the old one has
         * been released.
         */
        private val liveRates = java.util.concurrent.ConcurrentHashMap<Int, Int>()

        private fun noteOpened(rate: Int) {
            if (rate > 0) liveRates.merge(rate, 1, Int::plus)
        }

        private fun noteClosed(rate: Int) {
            if (rate <= 0) return
            liveRates.computeIfPresent(rate) { _, n -> if (n <= 1) null else n - 1 }
        }

        /** True when a stream is open at some rate other than [rate]. */
        fun aStreamIsPlayingAtAnotherRate(rate: Int): Boolean =
            liveRates.keys.any { it != rate }
    }

    private external fun nativeOpen(
        sampleRate: Int,
        channelCount: Int,
        sourceEncoding: Int,
        deviceId: Int,
        ringFrames: Int,
        allowSharedFallback: Boolean,
        tryExclusive: Boolean,
    ): Long
}
