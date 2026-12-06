package org.voidpulse.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.voidpulse.audio.AudioProbe
import org.voidpulse.audio.DspSettings
import org.voidpulse.data.SettingsStore
import org.voidpulse.ui.UiSettings

/**
 * Debug-build hook for the loopback rig (`android/tools/loopback`).
 *
 * Measuring an output path means playing the same file through two
 * configurations and comparing what comes back, which means switching the
 * configuration from a script rather than by hand -- twenty taps between two
 * captures is how measurements end up not being repeated. This exists only in
 * the debug source set; release builds have no such receiver.
 *
 *   adb shell am broadcast -a org.voidpulse.debug.SET \
 *       -n org.voidpulse/.debug.LoopbackReceiver \
 *       --ez bitperfect true --ez neutral true
 *
 *   adb shell am broadcast -a org.voidpulse.debug.STATUS \
 *       -n org.voidpulse/.debug.LoopbackReceiver
 */
class LoopbackReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        // The receiver is routinely the first thing to run in a cold process,
        // and the store loads asynchronously -- writing the settings before
        // that load lands means the load overwrites them a moment later, which
        // is a measurement of the wrong configuration and no error anywhere.
        // Measured: the first version of this did exactly that.
        val pending = goAsync()
        SettingsStore.start(context.applicationContext)
        CoroutineScope(Dispatchers.Default).launch {
            try {
                val loaded = withTimeoutOrNull(WAIT_FOR_STORE_MS) {
                    SettingsStore.loaded.first { it }
                }
                if (loaded == null) Log.w(TAG, "settings store did not load in time")
                when (intent.action) {
                    ACTION_SET -> applySettings(intent)
                    ACTION_STATUS -> Unit
                    ACTION_PROBE -> probeExclusive(context)
                    else -> Log.w(TAG, "unknown action ${intent.action}")
                }
                // The values are persisted by a collector on each flow, and
                // the caller force-stops this process straight afterwards.
                // Measured: at 500 ms the write was still in flight often
                // enough that a run silently measured the *previous* mode --
                // which is the worst kind of wrong, because nothing errors.
                // run.sh verifies the value after the restart as well.
                delay(PERSIST_GRACE_MS)
                logState()
            } finally {
                pending.finish()
            }
        }
    }

    private fun applySettings(intent: Intent) {
        if (intent.hasExtra(EXTRA_BITPERFECT)) {
            UiSettings.bitPerfectOutput.value = intent.getBooleanExtra(EXTRA_BITPERFECT, false)
        }
        if (intent.hasExtra(EXTRA_ADAPTIVE_RATE)) {
            UiSettings.adaptiveSampleRate.value =
                intent.getBooleanExtra(EXTRA_ADAPTIVE_RATE, false)
        }
        // "Neutral" is the control condition: our own chain contributes
        // nothing, so whatever a capture still shows was done by something
        // else. Without it a comparison between the two output paths also
        // carries the difference between "our EQ ran" and "it did not".
        if (intent.getBooleanExtra(EXTRA_NEUTRAL, false)) {
            DspSettings.eqEnabled.value = false
            DspSettings.limiterEnabled.value = false
            DspSettings.loudnessNorm.value = false
            DspSettings.stereoEnabled.value = false
            DspSettings.balance.value = 0
            DspSettings.preampDb.value = 0.0
        }
    }

    /**
     * Ask the routed output, in every combination, whether it will grant an
     * exclusive stream.
     *
     * The player asks once and takes the first answer, which is the right
     * thing for playback and the wrong thing for finding out *why* the answer
     * is no. This pins every probe to the device audio is actually routed to
     * and walks the rates it declares, so "this DAC has no exclusive path"
     * becomes a measurement instead of an inference.
     */
    private fun probeExclusive(context: Context) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        val routed = org.voidpulse.audio.PreferredMixer.routedDevice(context)
        Log.i(TAG, "probe: routed device id=${routed?.id} type=${routed?.type} (${routed?.productName})")
        Log.i(
            TAG,
            "probe: aaudio.mmap_policy is a system property; " +
                "mmapQueryAvailable below says whether the read-back means anything",
        )
        val rates = routed?.sampleRates?.toList()?.sorted().orEmpty().ifEmpty {
            listOf(44100, 48000, 96000)
        }
        val id = routed?.id ?: 0
        for (rate in rates) {
            for (fmt in listOf(AudioProbe.FORMAT_I16, AudioProbe.FORMAT_FLOAT)) {
                for (perf in listOf(AudioProbe.PERF_LOW_LATENCY, AudioProbe.PERF_NONE)) {
                    val p = AudioProbe.probe(
                        requestedRate = rate,
                        deviceId = id,
                        format = fmt,
                        sharing = AudioProbe.SHARING_EXCLUSIVE,
                        perf = perf,
                    )
                    Log.i(
                        TAG,
                        "probe EXCL rate=$rate fmt=${if (fmt == AudioProbe.FORMAT_I16) "I16" else "F32"} " +
                            "perf=${if (perf == AudioProbe.PERF_NONE) "NONE" else "LOWLAT"} -> " +
                            "opened=${p.opened} sharing=${p.sharingMode} mmap=${p.mmapUsed} " +
                            "mmapQueryAvailable=${p.mmapSupported} got=${p.sampleRate} " +
                            "burst=${p.framesPerBurst} result=${p.result}",
                    )
                }
            }
        }
        Log.i(TAG, org.voidpulse.audio.PreferredMixer.report(context))
    }

    private fun logState() {
        Log.i(
            TAG,
            "bitperfect=${UiSettings.bitPerfectOutput.value} " +
                "adaptiveRate=${UiSettings.adaptiveSampleRate.value} " +
                "eq=${DspSettings.eqEnabled.value} " +
                "limiter=${DspSettings.limiterEnabled.value} " +
                "loudness=${DspSettings.loudnessNorm.value} " +
                "stereo=${DspSettings.stereoEnabled.value} " +
                "balance=${DspSettings.balance.value} " +
                "preampDb=${DspSettings.preampDb.value}",
        )
    }

    private companion object {
        const val TAG = "VoidPulseLoopback"
        const val ACTION_SET = "org.voidpulse.debug.SET"
        const val ACTION_STATUS = "org.voidpulse.debug.STATUS"
        const val ACTION_PROBE = "org.voidpulse.debug.PROBE"
        const val EXTRA_BITPERFECT = "bitperfect"
        const val EXTRA_ADAPTIVE_RATE = "adaptive_rate"
        const val EXTRA_NEUTRAL = "neutral"
        const val WAIT_FOR_STORE_MS = 5_000L
        const val PERSIST_GRACE_MS = 2_000L
    }
}
