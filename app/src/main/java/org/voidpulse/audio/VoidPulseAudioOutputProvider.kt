package org.voidpulse.audio

import android.content.Context
import android.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider
import org.voidpulse.ui.UiSettings

/**
 * Chooses, per configuration, which output the sink writes through.
 *
 * Two providers live behind this one: Media3's own AudioTrack provider, and
 * [BitPerfectAudioOutputProvider]. Which one is used is decided once per
 * configuration -- the sink asks for an [AudioOutputProvider.OutputConfig] and
 * then for the output built from it, back to back, and answering those two
 * from different providers would build an output for a config it never saw.
 *
 * Degrading is deliberate and loud: if the bit-perfect open fails -- no
 * exclusive path on the device, or `requireExclusive` refusing a shared one --
 * the AudioTrack output is built from the same config instead, so playback
 * continues rather than erroring out, and the log says which one won.
 */
@UnstableApi
class VoidPulseAudioOutputProvider(context: Context) : AudioOutputProvider {

    private val appContext = context.applicationContext
    private val fallback = AudioTrackAudioOutputProvider.Builder(context).build()

    private val bitPerfect: BitPerfectAudioOutputProvider
        get() = bitPerfectProvider

    private val bitPerfectProvider = BitPerfectAudioOutputProvider(
        context = context.applicationContext,
    )

    /** Which provider produced the config the sink is about to build from. */
    private var useBitPerfectForNextOutput = false

    /**
     * What the last open actually granted, for the settings screen.
     *
     * Deliberately a fact rather than the setting's value: "asked for
     * bit-perfect" and "got an exclusive MMAP stream" are different claims,
     * and on the SM-X207 test device they have never been the same one.
     */
    @Volatile
    var status: String = "not opened"
        private set

    @Volatile
    var lastOutputWasBitPerfect: Boolean = false
        private set

    private fun wantBitPerfect(): Boolean = UiSettings.bitPerfectOutput.value

    override fun getFormatSupport(
        formatConfig: AudioOutputProvider.FormatConfig,
    ): AudioOutputProvider.FormatSupport =
        if (wantBitPerfect()) {
            val support = bitPerfect.getFormatSupport(formatConfig)
            // A format the exclusive path cannot take -- an encoded stream for
            // passthrough -- is still playable, by decoding it to PCM, so the
            // AudioTrack provider's answer stands in.
            if (support.supportLevel != AudioOutputProvider.FORMAT_UNSUPPORTED) support
            else fallback.getFormatSupport(formatConfig)
        } else {
            fallback.getFormatSupport(formatConfig)
        }

    override fun getOutputConfig(
        formatConfig: AudioOutputProvider.FormatConfig,
    ): AudioOutputProvider.OutputConfig {
        if (wantBitPerfect()) {
            runCatching { bitPerfect.getOutputConfig(formatConfig) }
                .onSuccess {
                    useBitPerfectForNextOutput = true
                    return it
                }
                .onFailure {
                    Log.i(TAG, "bit-perfect config declined: ${it.message}")
                }
        }
        useBitPerfectForNextOutput = false
        return fallback.getOutputConfig(formatConfig)
    }

    override fun getAudioOutput(config: AudioOutputProvider.OutputConfig): AudioOutput {
        if (useBitPerfectForNextOutput) {
            try {
                val output = bitPerfect.getAudioOutput(config)
                status = bitPerfect.lastStatus
                lastOutputWasBitPerfect = bitPerfect.lastOutputWasBitPerfect
                return output
            } catch (e: Throwable) {
                // Deliberately every throwable, not only the declared
                // InitializationException. The open path calls into the audio
                // policy service -- `setPreferredMixerAttributes`,
                // `getSupportedMixerAttributes`, an AAudio open -- and on this
                // hardware that service times out and takes `audioserver` with
                // it. What comes back then is whatever the platform felt like
                // throwing, and anything this does not catch leaves the sink
                // with no output: Media3 reports a dead renderer, the UI
                // retries the track a couple of times and then skips it, which
                // is exactly the symptom Hi-Res Output was reported for.
                // Degrading to AudioTrack costs the rate; it does not cost the
                // track.
                if (e is kotlinx.coroutines.CancellationException) throw e
                Log.w(
                    TAG,
                    "bit-perfect output unavailable (${bitPerfect.lastStatus}); " +
                        "falling back to AudioTrack",
                    e,
                )
                status = "AudioTrack (bit-perfect open failed)"
                lastOutputWasBitPerfect = false
            }
        }
        if (wantBitPerfect() && !useBitPerfectForNextOutput) {
            // Said out loud: the switch is on and the exclusive path was not
            // even attempted, which the audit could only see as a row reading
            // `AudioTrack` with no reason beside it.
            Log.i(
                TAG,
                "bit-perfect is on but its config was declined for " +
                    "${config.sampleRate} Hz encoding=${config.encoding}; " +
                    "using AudioTrack",
            )
        }
        val output = fallback.getAudioOutput(config)
        status = "AudioTrack (${config.sampleRate} Hz, encoding=${config.encoding})"
        lastOutputWasBitPerfect = false
        return output
    }

    override fun addListener(listener: AudioOutputProvider.Listener) {
        fallback.addListener(listener)
        bitPerfect.addListener(listener)
    }

    override fun removeListener(listener: AudioOutputProvider.Listener) {
        fallback.removeListener(listener)
        bitPerfect.removeListener(listener)
    }

    override fun setClock(clock: androidx.media3.common.util.Clock) {
        fallback.setClock(clock)
    }

    override fun release() {
        fallback.release()
        bitPerfect.release()
    }

    /** A device has gone away; give its mixer preference back with it. */
    fun releaseDevice(device: android.media.AudioDeviceInfo) {
        bitPerfect.releaseDevice(device)
    }

    private companion object {
        const val TAG = "VoidPulseBitPerfect"
    }
}
