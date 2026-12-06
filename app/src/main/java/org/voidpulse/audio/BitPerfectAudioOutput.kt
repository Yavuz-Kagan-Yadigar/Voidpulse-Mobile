package org.voidpulse.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Media3's output stage, backed by AAudio instead of AudioTrack.
 *
 * Media3 1.11 factored the platform out of [androidx.media3.exoplayer.audio.DefaultAudioSink]
 * into [AudioOutput]; this is the seam that lets the sink keep doing the
 * timing, gapless trimming and buffer bookkeeping while the samples leave
 * through a stream AudioTrack cannot open -- an exclusive, MMAP-backed one,
 * which is the only path that AudioFlinger does not mix and therefore the only
 * one the OEM's output-mix effects (Dolby Atmos, SoundAlive) cannot reach.
 *
 * What is *not* here matters as much as what is: no resampling (the rate is
 * settled upstream by [OutputRatePolicy] and soxr), no format conversion
 * unless the device refused the source's own format, no volume multiply at
 * unity, no session for an effect to attach to.
 */
@UnstableApi
class BitPerfectAudioOutput(
    private val output: BitPerfectOutput,
    /** Only to ask what rate the device is running; see [runningAtOutputRate]. */
    private val context: Context,
    /**
     * Called when the stream has been rebuilt under us.
     *
     * A rebuild reopens at this stream's own rate, and the reason for one is
     * usually that the audio server died -- which is also the moment the
     * device is most likely to have come back running something else. The
     * initial open is rate-checked; without this, a rebuilt stream never is.
     */
    private val onRebuilt: () -> Unit = {},
    /** Undoes whatever [PreferredMixer] was asked for on this device. */
    private val onRelease: () -> Unit = {},
) : AudioOutput {

    private val listeners = CopyOnWriteArraySet<AudioOutput.Listener>()

    /**
     * Frames handed to [write], for the underrun and position bookkeeping the
     * native side cannot do: it never sees a frame count that was refused.
     */
    private var reportedUnderruns = 0
    private var seenRebuilds = 0
    private var wasExclusive = output.exclusive
    private var positionAdvancingReported = false
    private var released = false

    override fun play() {
        output.play()
    }

    override fun pause() {
        output.pause()
    }

    override fun write(
        buffer: ByteBuffer,
        encodedAccessUnitCount: Int,
        presentationTimeUs: Long,
    ): Boolean {
        val remaining = buffer.remaining()
        if (output.isDisconnected()) {
            // A routing change (headset out) tore the stream down. Media3
            // recreates the output when a write reports a recoverable failure,
            // which is exactly the right response here.
            throw AudioOutput.WriteException(
                /* errorCode= */ android.media.AudioTrack.ERROR_DEAD_OBJECT,
                /* isRecoverable= */ true,
            )
        }
        maybeReportUnderrun()
        val rebuilds = output.rebuildCount()
        if (rebuilds != seenRebuilds) {
            seenRebuilds = rebuilds
            onRebuilt()
            // Exclusive in, something else out, a few seconds after opening:
            // see [BitPerfectOutput.noteExclusiveLost].
            val exclusiveNow = output.isExclusiveNow()
            if (wasExclusive && !exclusiveNow) BitPerfectOutput.noteExclusiveLost()
            wasExclusive = exclusiveNow
        }
        val written = output.write(buffer)
        return written == remaining
    }

    /**
     * Whether the device is still running the rate this output was opened at.
     *
     * Answered from the mixer preference in force, which is the platform's own
     * account of the rate it opened the output at. When nothing is in force
     * there is nothing to contradict, and the output is taken at its word.
     */
    private fun runningAtOutputRate(): Boolean {
        // An exclusive stream is clocked by the hardware, not by the mixer the
        // preference describes.
        if (output.exclusive) return true
        val inForce = PreferredMixer.claimedRate(context)
        if (inForce <= 0) return true
        if (inForce == output.sampleRate) return true
        Log.i(
            TAG,
            "not reusing the ${output.sampleRate} Hz output: the device is on $inForce Hz now",
        )
        return false
    }

    override fun flush() {
        output.flush()
        positionAdvancingReported = false
        reportedUnderruns = 0
    }

    override fun stop() {
        output.stop()
    }

    override fun release() {
        if (released) return
        released = true
        output.release()
        onRelease()
        listeners.forEach { it.onReleased() }
    }

    override fun setVolume(volume: Float) {
        // Passed straight through: the native side treats exactly 1.0 as a
        // branch that touches nothing, so a fade costs bit-perfection only
        // while it is actually running.
        //
        // On a USB DAC this is the *only* attenuation there is -- Android
        // treats such an output as fixed-volume, so the system slider and the
        // volume keys do nothing. If this never arrives below 1.0, playback is
        // at full scale no matter where the app's slider sits.
        // Not logged: a fade calls this on every ramp step, and the log line
        // that was here buried everything else in the audio trace.
        output.setVolume(volume)
    }

    override fun isOffloadedPlayback(): Boolean = false

    /** No session at all -- which is the point; effects cannot attach to one. */
    override fun getAudioSessionId(): Int = C.AUDIO_SESSION_ID_UNSET

    override fun getSampleRate(): Int = output.sampleRate

    override fun getBufferSizeInFrames(): Long = output.bufferFrames

    override fun getPositionUs(): Long {
        val frames = output.positionFrames()
        val rate = output.sampleRate
        if (rate <= 0) return 0
        val positionUs = Util.sampleCountToDurationUs(frames, rate)
        if (!positionAdvancingReported && frames > 0) {
            positionAdvancingReported = true
            val startMs = System.currentTimeMillis() - positionUs / 1000
            listeners.forEach { it.onPositionAdvancing(startMs) }
        }
        return positionUs
    }

    override fun getPlaybackParameters(): PlaybackParameters = PlaybackParameters.DEFAULT

    override fun isStalled(): Boolean = output.isStalled()

    override fun addListener(listener: AudioOutput.Listener) {
        listeners.add(listener)
    }

    override fun removeListener(listener: AudioOutput.Listener) {
        listeners.remove(listener)
    }

    override fun setPlaybackParameters(playbackParams: PlaybackParameters) {
        // Declined on purpose: the config asks the sink to do speed changes in
        // sonic instead, so an AAudio stream never has to be reopened at a
        // rate the device did not declare. See [BitPerfectAudioOutputProvider].
    }

    override fun setOffloadDelayPadding(delayInFrames: Int, paddingInFrames: Int) = Unit

    override fun setOffloadEndOfStream() = Unit

    override fun setPlayerId(playerId: PlayerId) = Unit

    override fun canReuseAudioOutput(
        currentConfig: AudioOutputProvider.OutputConfig,
        newFormat: AudioOutputProvider.FormatConfig,
        newConfig: AudioOutputProvider.OutputConfig,
    ): Boolean = newConfig == currentConfig &&
        !output.isDisconnected() &&
        // A superseded output plays silence by design, so handing it back for
        // a new configuration would lose the track rather than reuse a stream.
        !output.isSuperseded() &&
        // ...and the device must still be running the rate this stream was
        // opened at. Matching configurations are not enough: the hardware can
        // have been reconfigured underneath a perfectly good output, and
        // reusing it then leaves a 44.1 kHz stream feeding a 48 kHz device
        // for AudioFlinger to close the gap -- measured, as a `SYSTEM` row on
        // a track the audit could see no other fault in.
        runningAtOutputRate()

    override fun attachAuxEffect(effectId: Int) {
        // An auxiliary effect is a send into the platform's effect engine --
        // the thing this output exists to stay out of.
        Log.w(TAG, "ignoring aux effect $effectId on the bit-perfect output")
    }

    override fun setAuxEffectSendLevel(level: Float) = Unit

    override fun setPreferredDevice(preferredDevice: AudioDeviceInfo?) {
        // An open AAudio stream cannot be re-routed; the device is chosen when
        // the stream is opened (see the provider). Media3 reconfigures the
        // sink on a routing change, which reopens through the provider.
    }

    private fun maybeReportUnderrun() {
        val count = output.underrunCount()
        if (count > reportedUnderruns) {
            reportedUnderruns = count
            listeners.forEach { it.onUnderrun() }
        }
    }

    // What this output granted is reported by the *provider*, which is the
    // object the settings screen can reach ([BitPerfectAudioOutputProvider]'s
    // `lastStatus` / `lastOutputWasBitPerfect`). The two accessors that used to
    // sit here duplicated it on an instance nothing outside Media3 holds, and
    // nothing ever called them.

    private companion object {

        const val TAG = "VoidPulseBitPerfect"
    }
}

/**
 * Opens [BitPerfectAudioOutput]s, and decides what to ask the device for.
 *
 * Exclusive is always attempted first and a shared stream is always accepted
 * when it is refused -- there is no switch, because there is no useful second
 * answer: a device that will not grant exclusive gains nothing from being
 * denied playback, and [BitPerfectOutput.bitPerfect] reports which one it got.
 */
@UnstableApi
class BitPerfectAudioOutputProvider(
    private val context: Context,
    private val bufferMs: Int = DEFAULT_BUFFER_MS,
) : AudioOutputProvider {

    private val listeners = CopyOnWriteArraySet<AudioOutputProvider.Listener>()

    init {
        // The rate an exclusive endpoint is expected to run at: the platform's
        // own output rate, asked of the platform rather than assumed.
        BitPerfectOutput.exclusiveRateHint =
            (context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager)
                ?.getProperty(android.media.AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
                ?.toIntOrNull() ?: 0
    }

    /**
     * The device the last [getOutputConfig] was asked about.
     *
     * [AudioOutputProvider.OutputConfig] carries no device, and the two calls
     * are made back to back by the sink for one configuration, so this is how
     * a preferred device reaches [getAudioOutput].
     */
    private var preferredDevice: android.media.AudioDeviceInfo? = null

    /**
     * The stream that owned the device before the current one.
     *
     * Weak, because the provider outlives every output it hands out and the
     * sink is what decides when one dies; this only needs to reach a stream
     * that is still playing.
     */
    private var previousOutput: java.lang.ref.WeakReference<BitPerfectOutput>? = null

    /**
     * Rebuild events seen across *all* outputs, and when the run began.
     *
     * Kept here rather than on the output, because the thing being detected
     * outlives any one of them: when the platform will not let a stream stay
     * open, Media3 discards the output and asks for another, so per-output
     * counters reset before they ever reach a threshold. Measured: twenty-four
     * opens and twelve rebuilds for a single track, with the detector on the
     * output never once firing.
     */
    private var rebuildRunStartedAt = 0L
    private var rebuildsInRun = 0
    private var gaveUpTheClaim = false

    /**
     * Give the mixer preference back when streams will not stay open.
     *
     * A rebuild or two is ordinary -- claiming a rate reconfigures the device
     * and disconnects whatever was on it. Streams disconnected the instant
     * they open, over and over, are something else: measured after changing
     * the system's sound-effect mode, which tears the effect chain down and
     * then refuses to let any stream of ours live. No audio at all until the
     * app was restarted.
     *
     * The preference is the only thing still being asked of the platform at
     * that point, so it is what gets let go. The cost is the exact rate --
     * soxr converts instead, which is our own conversion -- and that is worth
     * more than silence. Once per provider: if the stream still will not stay,
     * the fault is not ours to fix from here.
     */
    private fun noticeThrashing() {
        if (gaveUpTheClaim) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (rebuildRunStartedAt == 0L || now - rebuildRunStartedAt > THRASH_WINDOW_MS) {
            rebuildRunStartedAt = now
            rebuildsInRun = 1
            return
        }
        if (++rebuildsInRun < THRASH_REBUILDS) return
        gaveUpTheClaim = true
        Log.w(
            TAG,
            "$rebuildsInRun stream rebuilds in ${now - rebuildRunStartedAt} ms and none of them " +
                "stayed open; giving the mixer preference back",
        )
        PreferredMixer.releaseAll(context)
    }

    /** The mixer preference currently in force, so it is not re-requested. */
    private var preference: Pair<android.media.AudioDeviceInfo, android.media.AudioMixerAttributes>? = null

    /** The most recent open, so the UI can report what the device granted. */
    @Volatile
    var lastStatus: String = "not opened"
        private set

    @Volatile
    var lastOutputWasBitPerfect: Boolean = false
        private set

    override fun getFormatSupport(
        formatConfig: AudioOutputProvider.FormatConfig,
    ): AudioOutputProvider.FormatSupport {
        val format = formatConfig.format
        val supported = MimeTypes.AUDIO_RAW == format.sampleMimeType &&
            Util.isEncodingLinearPcm(format.pcmEncoding) &&
            format.channelCount > 0 &&
            format.sampleRate > 0
        // Offload is a compressed stream handed to a DSP that decodes and
        // post-processes it -- the opposite of this path, so it is never
        // offered, and encoded passthrough is left to the ordinary sink.
        return AudioOutputProvider.FormatSupport.Builder()
            .setFormatSupportLevel(
                if (supported) AudioOutputProvider.FORMAT_SUPPORTED_DIRECTLY
                else AudioOutputProvider.FORMAT_UNSUPPORTED
            )
            .setIsFormatSupportedForOffload(false)
            .build()
    }

    override fun getOutputConfig(
        formatConfig: AudioOutputProvider.FormatConfig,
    ): AudioOutputProvider.OutputConfig {
        val format = formatConfig.format
        if (MimeTypes.AUDIO_RAW != format.sampleMimeType ||
            !Util.isEncodingLinearPcm(format.pcmEncoding)
        ) {
            throw AudioOutputProvider.ConfigurationException(
                "bit-perfect output takes linear PCM only, got ${format.sampleMimeType}" +
                    " (pcmEncoding=${format.pcmEncoding})"
            )
        }
        preferredDevice = formatConfig.preferredDevice

        val channelMask = Util.getAudioTrackChannelConfig(format.channelCount)
        val frameSize = Util.getPcmFrameSize(format.pcmEncoding, format.channelCount)
        val bufferFrames = (format.sampleRate.toLong() * bufferMs / 1000).toInt()

        return AudioOutputProvider.OutputConfig.Builder()
            // Exactly the format the sink produces: choosing anything else
            // here would put a conversion in the path.
            .setEncoding(format.pcmEncoding)
            .setSampleRate(format.sampleRate)
            .setChannelMask(channelMask)
            .setBufferSize(bufferFrames * frameSize)
            .setAudioAttributes(formatConfig.audioAttributes)
            .setAudioSessionId(C.AUDIO_SESSION_ID_UNSET)
            .setVirtualDeviceId(formatConfig.virtualDeviceId)
            .setIsOffload(false)
            .setIsTunneling(false)
            // Speed changes go through sonic in the sink rather than through
            // the output: an AAudio stream reopened at rate * speed would be
            // asking the device for a rate it never declared.
            .setUsePlaybackParameters(false)
            .setUseOffloadGapless(false)
            .build()
    }

    override fun getAudioOutput(
        config: AudioOutputProvider.OutputConfig,
    ): AudioOutput {
        val channelCount = channelCountOf(config.channelMask)
        val sourceEncoding = when (config.encoding) {
            C.ENCODING_PCM_16BIT -> BitPerfectOutput.ENCODING_I16
            C.ENCODING_PCM_FLOAT -> BitPerfectOutput.ENCODING_FLOAT
            else -> throw AudioOutputProvider.InitializationException(
                IllegalArgumentException("unsupported encoding ${config.encoding}")
            )
        }
        val frameSize = Util.getPcmFrameSize(config.encoding, channelCount)
        val ringFrames = if (frameSize > 0) config.bufferSize / frameSize else 0

        // Ask the platform for a bit-perfect mixer on the device audio is
        // actually routed to, *before* opening the stream: AAudio decides
        // EXCLUSIVE against the preference that is already in place, so asking
        // afterwards would change nothing about the stream we just opened.
      return OutputStatus.during("%.1f kHz".format(config.sampleRate / 1000f)) {
        val device = preferredDevice ?: PreferredMixer.routedDevice(context)
        if (device != null) {
            val mixer = PreferredMixer.mixerAttributesFor(
                context, device, config.encoding, config.channelMask, config.sampleRate,
            )
            if (BitPerfectOutput.exclusivePlannedAt(device.id, config.sampleRate)) {
                Log.i(TAG, "exclusive at ${config.sampleRate} Hz; mixer left alone")
            } else if (mixer == null) {
                Log.i(
                    TAG,
                    "device ${device.id} (type=${device.type}) offers no mixer attributes " +
                        "for encoding=${config.encoding}; the stream can only be shared",
                )
            } else if (PreferredMixer.claimedRate(context) == config.sampleRate) {
                // Already claimed by the rate policy, which is the only place
                // allowed to ask -- deciding the rate and claiming it are one
                // step, so that a refusal turns into soxr rather than into
                // AudioFlinger resampling behind us.
                Log.i(TAG, "output already claimed at ${config.sampleRate} Hz")
            } else if (OutputRatePolicy.knownOutputRate() == config.sampleRate) {
                // Already there. Asking anyway makes the platform close and
                // reopen the output, which disconnects any stream still on it
                // -- measured under the stress run as `write failed: -6` and a
                // dead renderer, caused by our own request.
                Log.i(
                    TAG,
                    "output already at ${config.sampleRate} Hz; no mixer preference needed",
                )
            } else {
                applyPreference(device, mixer)
            }
        }

        val output = BitPerfectOutput.open(
            sampleRate = config.sampleRate,
            channelCount = channelCount,
            sourceEncoding = sourceEncoding,
            deviceId = device?.id ?: 0,
            ringFrames = ringFrames,
            allowSharedFallback = true,
        ) ?: run {
            lastStatus = "open failed"
            lastOutputWasBitPerfect = false
            throw AudioOutputProvider.InitializationException()
        }

        // The output that was on the device until a moment ago is told to
        // stand down before this one starts using it.
        //
        // Both are alive at once by design: a crossfade keeps the outgoing
        // track playing for over a second after the incoming one starts. If
        // the rates differ, opening this stream reconfigured the device and
        // disconnected that one -- which then rebuilds itself at its own rate
        // and takes the hardware back. Measured: a 96 kHz stream reopening
        // 150 ms after a 44.1 kHz one, leaving the new track resampled by
        // AudioFlinger for its whole length.
        previousOutput?.get()?.let {
            if (it !== output) it.supersede()
        }
        previousOutput = java.lang.ref.WeakReference(output)

        // ...and check, once the stream has settled, that the device really
        // went where it was asked to.
        verifyOutputRate(output, output.deviceId, config.sampleRate)

        // Feed the real routing back: the platform's own answer has been
        // wrong here, and this is the ground truth.
        PreferredMixer.noteActualDevice(context, output.deviceId)
        lastStatus = output.description
        lastOutputWasBitPerfect = output.bitPerfect
        Log.i(
            TAG,
            "output open: ${config.sampleRate} Hz ${channelCount}ch " +
                "encoding=${config.encoding} ring=${output.bufferFrames} frames -> " +
                "${output.description}, bitPerfect=${output.bitPerfect}",
        )
        if (!output.bitPerfect) {
            // Said out loud rather than quietly downgraded: the whole point of
            // the setting is a claim about the path, and this is where it stops
            // being true.
            Log.w(
                TAG,
                "not bit-perfect: exclusive=${output.exclusive} mmap=${output.mmap} " +
                    "(mmapQueryAvailable=${output.mmapQueryAvailable}) " +
                    "converting=${output.converting}",
            )
        }
        BitPerfectAudioOutput(output, context) {
            // The rebuilt stream is running at the rate it was opened with;
            // whether the device still is, is the same question the open asked.
            verifyOutputRate(output, output.deviceId, output.sampleRate)
            noticeThrashing()
        }
      }
    }

    /**
     * Measure what the device is actually running, after opening a stream on it.
     *
     * Everything upstream of this predicts the output rate -- from the mixer
     * preference we asked for, from what was granted, from what was probed
     * earlier -- and all three predictions have been measured wrong. They go
     * wrong the same way: this device's audio server dies about once per two
     * rate changes, the DAC comes back on its own default output (96 kHz,
     * 24-bit packed), and nothing tells the app. The stream then opens at the
     * predicted rate, AudioFlinger resamples it, and the prediction is still
     * believed for every track after it.
     *
     * So this stops predicting and measures: a stream opened with no rate
     * requested comes back at the rate the device is running. When that
     * disagrees with the rate we just opened at, the measurement is recorded
     * and the remembered claim is dropped, so the next track is decided on the
     * fact and the preference is asked for again rather than assumed.
     *
     * Deliberately not applied to the track already playing. Forcing Media3 to
     * rebuild an output mid-track is the mechanism that once played two tracks
     * at full volume into each other; the cost of leaving this one alone is a
     * single resampled track, and the next one is right.
     *
     * On its own thread, after a pause, and rate-limited: the measurement
     * opens a real stream, and probing this device eagerly is what made its
     * policy service time out in the first place.
     */
    private val verifyThread = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "VoidPulseRateVerify").apply { isDaemon = true }
    }

    @Volatile
    private var verifyQueued = false
    private var lastVerifyAt = 0L

    private fun verifyOutputRate(stream: BitPerfectOutput, deviceId: Int, openedAt: Int) {
        // An exclusive (MMAP) stream is clocked by the hardware itself and never
        // meets the mixer, so the rate the mixer thread happens to run at says
        // nothing about it. "Correcting" the device to follow it reconfigures
        // the output under the stream -- measured: the exclusive stream was
        // torn down seconds after opening and came back shared.
        if (stream.exclusive) return
        if (deviceId <= 0 || openedAt <= 0 || verifyQueued) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastVerifyAt < VERIFY_INTERVAL_MS) return
        lastVerifyAt = now
        verifyQueued = true
        verifyThread.execute {
            runCatching {
                // Let the stream that was just opened settle first: measuring
                // into the middle of a reconfiguration answers about neither
                // the old output nor the new one.
                Thread.sleep(VERIFY_SETTLE_MS)
                // The stream this check belongs to may have been handed over
                // while we waited. Its rate is then the *previous* track's,
                // and "correcting" the device to it drags the hardware back
                // and starts a fight with the track that is actually playing
                // -- measured on a 96 kHz to 44.1 kHz hand-over, where the
                // outgoing stream's check claimed 96000 after the incoming one
                // had already been granted 44100.
                if (stream.isSuperseded()) {
                    Log.i(TAG, "rate check skipped: the $openedAt Hz stream has been superseded")
                    return@runCatching
                }
                // ...and the same for one that has been released outright. A
                // released stream cannot be marked superseded -- there is no
                // handle left to mark -- so this is the only thing standing
                // between a finished track's measurement and the hardware
                // being dragged back to its rate. See [BitPerfectOutput.released].
                if (stream.released) {
                    Log.i(TAG, "rate check skipped: the $openedAt Hz stream has been released")
                    return@runCatching
                }
                val measured = AudioProbe.nativeOutputRate(deviceId)
                Log.i(TAG, "rate check: opened=$openedAt measured=$measured device=$deviceId")
                if (measured > 0 && measured != openedAt) {
                    Log.w(
                        TAG,
                        "opened at $openedAt Hz but device $deviceId is running $measured Hz; " +
                            "asking the device to follow the stream",
                    )
                    recover(deviceId, openedAt)
                }
            }.onFailure { Log.w(TAG, "output rate check failed", it) }
            verifyQueued = false
        }
    }

    /**
     * Move the hardware to the rate the stream is already running at.
     *
     * The other direction was the obvious one -- tell Media3 the output is
     * unusable and let it rebuild against the measured rate -- and it is the
     * one not taken. Rebuilding an output underneath a playing track is the
     * mechanism that once dropped a crossfade's volume ramp and played two
     * tracks at full level into each other; nothing about a sample rate is
     * worth reintroducing that.
     *
     * Pushing the device instead leaves the audio path completely untouched.
     * The stream keeps running, its samples keep being written, and the only
     * thing that changes is which rate the output underneath it is clocked at
     * -- which is what should have happened when the rate was first claimed.
     * The remembered claim is dropped first, because it is the belief that
     * stopped the request from being sent again.
     */
    private fun recover(deviceId: Int, streamRate: Int) {
        PreferredMixer.forgetClaim()
        val device = PreferredMixer.outputs(context).firstOrNull { it.id == deviceId }
            ?: PreferredMixer.routedDevice(context)
            ?: return
        val granted = PreferredMixer.claim(
            context,
            device,
            android.media.AudioFormat.ENCODING_PCM_16BIT,
            AudioFormat.CHANNEL_OUT_STEREO,
            streamRate,
        )
        Log.i(TAG, "recovery claim for $streamRate Hz: granted=$granted")
    }

    override fun addListener(listener: AudioOutputProvider.Listener) {
        listeners.add(listener)
    }

    override fun removeListener(listener: AudioOutputProvider.Listener) {
        listeners.remove(listener)
    }

    /**
     * Set [mixer] on [device], unless that is already what is in force.
     *
     * Re-requesting an identical preference is not free: the platform reopens
     * the output, and while it does, `getSupportedMixerAttributes` answers
     * with an empty list. Media3 builds a new output for every format change,
     * so clearing and re-setting around each one had the device churning
     * between tracks -- and the track *after* a rate change planned its rate
     * as though the device offered nothing. The preference is held instead,
     * and given back in [release].
     */
    private fun applyPreference(
        device: android.media.AudioDeviceInfo,
        mixer: android.media.AudioMixerAttributes,
    ) {
        val current = preference
        if (current != null && current.first.id == device.id && current.second == mixer) return
        if (current != null && current.first.id != device.id) {
            PreferredMixer.clear(context, current.first)
        }
        if (PreferredMixer.request(context, device, mixer)) {
            preference = device to mixer
            // Let the platform finish. Granting the preference starts a
            // teardown-and-reopen of the output, and a stream opened into the
            // middle of it lands on the output being destroyed: it comes back
            // disconnected and the first write throws, which Media3 surfaces as
            // a dead renderer. Measured under the stress run -- every failure
            // was a track whose rate had just been requested.
            //
            // This blocks the playback thread, which is exactly when there is
            // no audio to keep flowing anyway; [OutputStatus] has the spinner
            // up for the whole of it.
            runCatching { Thread.sleep(SETTLE_MS) }
        }
    }

    override fun release() {
        // The preference is deliberately *not* given back here.
        //
        // Media3 releases a provider when the sink is released, which happens
        // every time playback stops -- and clearing costs real time: the
        // platform's own counters put `clearPreferredMixerAttributes` at an
        // average of 1.9 s and a worst case of 9.1 s, because it tears the
        // output down and reopens it. Measured worse than slow, too: after a
        // few set/clear cycles this device stopped reporting *any* mixer
        // attributes for the DAC at all, so the next track could no longer
        // find out which rates it could be opened at.
        //
        // The platform clears the preference itself when the device is
        // unplugged or the process dies, and [releaseDevice] covers the case
        // where it is unplugged while we are still running.
        listeners.clear()
    }

    /** Hand a device's mixer back, for the one case that needs it. */
    fun releaseDevice(device: android.media.AudioDeviceInfo) {
        val current = preference ?: return
        if (current.first.id != device.id) return
        PreferredMixer.clear(context, device)
        preference = null
    }

    private fun channelCountOf(channelMask: Int): Int = when (channelMask) {
        AudioFormat.CHANNEL_OUT_MONO -> 1
        AudioFormat.CHANNEL_OUT_STEREO -> 2
        else -> Integer.bitCount(channelMask)
    }

    companion object {
        private const val TAG = "VoidPulseBitPerfect"

        /**
         * How long the just-opened stream is left alone before its rate is
         * measured. Long enough for a reconfiguration to have finished, so the
         * answer describes the output that ended up carrying the audio.
         */
        const val VERIFY_SETTLE_MS = 700L

        /**
         * The shortest gap between two measurements. Each one opens a real
         * stream, and this device's policy service is the thing that falls
         * over when it is asked too much.
         */
        const val VERIFY_INTERVAL_MS = 4_000L

        /** Rebuilds inside [THRASH_WINDOW_MS] that mean no stream is surviving. */
        const val THRASH_REBUILDS = 4
        const val THRASH_WINDOW_MS = 6_000L


        /**
         * How much audio the ring holds.
         *
         * An exclusive stream's own buffer is a few bursts -- single-digit
         * milliseconds -- and Media3's renderer only wakes every 10 ms or so,
         * so the ring is what stands between a scheduling hiccup and an
         * audible dropout. 250 ms is the desktop build's latency-time budget
         * rounded to something a phone can hold without a visible seek delay.
         */
        const val DEFAULT_BUFFER_MS = 250

        /**
         * How long the platform is given to reopen an output after a mixer
         * preference is granted.
         */
        const val SETTLE_MS = 350L
    }
}
