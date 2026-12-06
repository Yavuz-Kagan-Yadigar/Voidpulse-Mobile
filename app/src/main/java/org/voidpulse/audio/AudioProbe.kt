package org.voidpulse.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.util.Log

/** What the device actually granted, as opposed to what was requested. */
data class ProbeResult(
    val requestedRate: Int,
    val opened: Boolean,
    val result: String,
    val api: String = "",
    val sharingMode: String = "",
    val performanceMode: String = "",
    val mmapUsed: Boolean = false,
    val mmapSupported: Boolean = false,
    val sampleRate: Int = 0,
    val framesPerBurst: Int = 0,
    val deviceId: Int = 0,
    val raw: String = "",
) {
    /** True only when the mixer -- and anything attached to it -- is out of the path. */
    val bypassesMixer: Boolean get() = opened && sharingMode == "EXCLUSIVE" && mmapUsed
}

/**
 * Which rate to open the output at, and who does the conversion.
 *
 * Measured trap (SM-X207): in SHARED mode AAudio accepts *any* requested rate
 * and reports it straight back -- asking for 192 kHz on a speaker whose only
 * rate is 48 kHz returns `sampleRate=192000`. AudioFlinger simply resamples
 * behind us. So the stream's own `sampleRate` cannot be used to decide whether
 * a rate was really honoured; the authority is what [AudioDeviceInfo] declares.
 *
 * The rule the desktop build lives by (`_resolve_rate_plan`, player.py:1780)
 * therefore becomes: only ever ask for a rate the device actually lists, and
 * let soxr cover the difference.
 */
data class OutputRatePlan(
    val fileRate: Int,
    val outputRate: Int,
    val deviceRates: List<Int>,
    /** True when the file plays out untouched -- no resampling by anyone. */
    val passthrough: Boolean,
)

/**
 * Probes the output path via Oboe.
 *
 * Requesting `EXCLUSIVE` + `LOW_LATENCY` is a request, not a guarantee: Oboe
 * falls back to `SHARED` without erroring, which silently puts the AudioFlinger
 * mixer -- and any OEM post-processing hanging off it -- back in the path. The
 * only honest way to know is to open a stream and read back what was granted.
 */
object AudioProbe {

    /**
     * Loaded on first probe rather than at class-init.
     *
     * Two reasons: the rate-planning half of this object is pure logic that
     * unit tests exercise without a device, and a missing native library
     * should degrade the probe rather than take the app down at class load.
     */
    private val nativeReady: Boolean by lazy {
        runCatching { System.loadLibrary("voidpulse_audio") }
            .onFailure { Log.w(TAG, "native probe unavailable: ${it.message}") }
            .isSuccess
    }

    /** Format request: 0 = float, 1 = 16-bit. */
    const val FORMAT_FLOAT = 0
    const val FORMAT_I16 = 1

    /** Sharing request: 0 = exclusive, 1 = shared. */
    const val SHARING_EXCLUSIVE = 0
    const val SHARING_SHARED = 1

    /** Performance request: 0 = low latency, 1 = none, 2 = power saving. */
    const val PERF_LOW_LATENCY = 0
    const val PERF_NONE = 1
    const val PERF_POWER_SAVING = 2

    private external fun nativeProbe(
        requestedRate: Int, deviceId: Int,
        formatCode: Int, sharingCode: Int, perfCode: Int, channelCount: Int,
    ): String

    fun probe(
        requestedRate: Int = 0,
        deviceId: Int = 0,
        format: Int = FORMAT_FLOAT,
        sharing: Int = SHARING_EXCLUSIVE,
        perf: Int = PERF_LOW_LATENCY,
        channels: Int = 2,
    ): ProbeResult {
        if (!nativeReady) {
            return ProbeResult(requestedRate, opened = false, result = "native library missing")
        }
        val raw = nativeProbe(requestedRate, deviceId, format, sharing, perf, channels)
        val f = raw.split(';').mapNotNull {
            val i = it.indexOf('='); if (i < 0) null else it.substring(0, i) to it.substring(i + 1)
        }.toMap()

        return ProbeResult(
            requestedRate = f["requestedRate"]?.toIntOrNull() ?: 0,
            opened = f["opened"] == "true",
            result = f["result"].orEmpty(),
            api = f["api"].orEmpty(),
            sharingMode = f["sharingMode"].orEmpty(),
            performanceMode = f["performanceMode"].orEmpty(),
            mmapUsed = f["mmapUsed"] == "true",
            mmapSupported = f["mmapSupported"] == "true",
            sampleRate = f["sampleRate"]?.toIntOrNull() ?: 0,
            framesPerBurst = f["framesPerBurst"]?.toIntOrNull() ?: 0,
            deviceId = f["deviceId"]?.toIntOrNull() ?: 0,
            raw = raw,
        )
    }

    /**
     * The rate an exclusive stream on [deviceId] is actually clocked at, or 0
     * when the device grants none.
     *
     * An exclusive (MMAP) endpoint runs at one fixed rate and refuses to open
     * at any other: measured on a USB DAC, a 44.1 kHz request answered
     * `openMmapStream() returned status=-38, suggested sample_rate=48000`. So
     * the rate cannot be chosen from the file; it has to be asked for.
     */
    fun exclusiveRate(deviceId: Int): Int {
        val p = probe(
            requestedRate = 0, deviceId = deviceId,
            format = FORMAT_I16, sharing = SHARING_EXCLUSIVE, perf = PERF_LOW_LATENCY,
        )
        return if (p.opened && p.sharingMode == "EXCLUSIVE") p.sampleRate else 0
    }

    /**
     * The rate the routed output is *actually running at*.
     *
     * Not the same question as "which rates does the device support", and the
     * difference is not academic. Measured on the SM-X207 with the tablet
     * paired to a Bluetooth sink: [AudioDeviceInfo.getSampleRates] lists
     * 44100, 48000, 88200 and 96000, and the AudioFlinger output thread for
     * that device is running at 44100. Open a stream at 48000 -- a rate the
     * device genuinely supports -- and AudioFlinger resamples it down, which
     * is the one thing this project does not allow anyone else to do.
     *
     * Asking AAudio for *no particular rate* is what gets the real answer: an
     * unspecified request is answered with the output's own rate rather than
     * echoed back like a specified one is.
     *
     * @return the granted rate, or 0 when no stream could be opened.
     */
    fun nativeOutputRate(deviceId: Int = 0): Int {
        val p = probe(requestedRate = 0, deviceId = deviceId, sharing = SHARING_SHARED)
        return if (p.opened) p.sampleRate else 0
    }

    /**
     * Pick the output rate for [fileRate] on [device].
     *
     * Prefers an exact match so nothing resamples at all. Otherwise takes the
     * lowest declared rate that is still above the file's -- upsampling is
     * gentler than downsampling -- and falls back to the highest available
     * when the file is above everything the device offers. Either way *we*
     * resample, never the system.
     */
    fun planRate(fileRate: Int, device: AudioDeviceInfo): OutputRatePlan =
        planRate(fileRate, device.sampleRates.toList())

    /** Rate-list overload, kept free of Android types so it can be unit tested. */
    fun planRate(fileRate: Int, deviceRates: List<Int>): OutputRatePlan {
        val rates = deviceRates.sorted()
        // An empty list means the device declares no restriction; trust the
        // file rate rather than inventing one.
        if (rates.isEmpty()) {
            return OutputRatePlan(fileRate, fileRate, rates, passthrough = true)
        }
        if (fileRate in rates) {
            return OutputRatePlan(fileRate, fileRate, rates, passthrough = true)
        }
        val target = rates.firstOrNull { it > fileRate } ?: rates.last()
        return OutputRatePlan(fileRate, target, rates, passthrough = false)
    }

    /**
     * Probe every rate the desktop build cares about, plus a report of the
     * output devices the platform says it has.
     *
     * This is the Android counterpart to `probe_alsa_hw_rate()` (alsa.py:113):
     * same question -- which rates does this output actually take -- asked of
     * the platform instead of `aplay --dump-hw-params`.
     */
    fun fullReport(context: Context): String {
        val rates = intArrayOf(44100, 48000, 88200, 96000, 176400, 192000)
        val sb = StringBuilder()

        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        sb.appendLine("--- output devices ---")
        for (d in am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            sb.appendLine(
                "id=${d.id} type=${deviceTypeName(d.type)} " +
                    "rates=${d.sampleRates.joinToString(",").ifEmpty { "unrestricted" }} " +
                    "encodings=${d.encodings.joinToString(",")} " +
                    "channels=${d.channelCounts.joinToString(",").ifEmpty { "unrestricted" }}"
            )
        }

        // Android 14's own bit-perfect switch, which is what actually decides
        // whether AAudio will grant EXCLUSIVE -- asking Oboe for it is only a
        // hint the platform is free to ignore (see PreferredMixer).
        sb.appendLine("--- routed output's own rate ---")
        sb.appendLine(
            "AAudio grants ${nativeOutputRate()} Hz for an unspecified request; " +
                "anything else is resampled by AudioFlinger"
        )

        sb.appendLine("--- preferred mixer attributes (API 34 bit-perfect) ---")
        sb.append(PreferredMixer.report(context))

        // Sweep the combinations MMAP is known to be picky about. If none of
        // these yields it, the device has no exclusive path for us.
        // Is the MMAP read-back even usable? Oboe reaches AAudio's MMAP query
        // through a non-public symbol; where that is unavailable, mmapUsed is
        // "unknown" rather than "false", and saying so matters.
        val instrument = probe(0)
        sb.appendLine(
            "--- instrument check: mmapQueryAvailable=${instrument.mmapSupported} " +
                "(false => mmapUsed readings are inconclusive) ---"
        )
        sb.appendLine("--- mmap combination sweep (at device native rate) ---")
        val nativeRate = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            ?.sampleRates?.minOrNull() ?: 48000
        for (fmt in listOf(FORMAT_FLOAT, FORMAT_I16)) {
            for (shr in listOf(SHARING_EXCLUSIVE, SHARING_SHARED)) {
                for (pf in listOf(PERF_LOW_LATENCY, PERF_NONE)) {
                    val p = probe(nativeRate, format = fmt, sharing = shr, perf = pf)
                    sb.appendLine(
                        "req[fmt=${if (fmt == FORMAT_I16) "I16" else "F32"} " +
                            "shr=${if (shr == SHARING_SHARED) "SHARED" else "EXCL"} " +
                            "perf=${if (pf == PERF_NONE) "NONE" else "LOWLAT"}] -> " +
                            "got sharing=${p.sharingMode} perf=${p.performanceMode} " +
                            "mmap=${p.mmapUsed} burst=${p.framesPerBurst}"
                    )
                }
            }
        }

        sb.appendLine("--- exclusive/mmap probe ---")
        for (r in rates) {
            val p = probe(r)
            sb.appendLine(
                "req=$r -> ${if (p.opened) "ok" else "FAILED(${p.result})"} " +
                    "reported=${p.sampleRate} sharing=${p.sharingMode} mmap=${p.mmapUsed} " +
                    "perf=${p.performanceMode} api=${p.api} burst=${p.framesPerBurst} " +
                    "| bypassesMixer=${p.bypassesMixer}"
            )
        }

        // What the stream reports is not what the hardware runs at in SHARED
        // mode, so plan against the device's declared rates instead.
        val out = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            ?: am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull()
        if (out != null) {
            sb.appendLine("--- rate plan (device=${deviceTypeName(out.type)}) ---")
            for (r in rates) {
                val plan = planRate(r, out)
                sb.appendLine(
                    "file=$r -> output=${plan.outputRate} " +
                        if (plan.passthrough) "(passthrough, soxr bypassed)"
                        else "(soxr ${r}->${plan.outputRate})"
                )
            }
        }
        val report = sb.toString()
        report.lineSequence().forEach { Log.i(TAG, it) }
        return report
    }

    private fun deviceTypeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "SPEAKER"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "HEADPHONES"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "HEADSET"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB_DEVICE"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB_HEADSET"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "BT_A2DP"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "BLE_HEADSET"
        else -> "type$type"
    }

    private const val TAG = "VoidPulseProbe"
}
