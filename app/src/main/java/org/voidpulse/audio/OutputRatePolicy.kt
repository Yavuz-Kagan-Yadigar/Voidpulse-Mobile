package org.voidpulse.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.util.Log
import org.voidpulse.ui.UiSettings

/**
 * Decides which rate the output is opened at.
 *
 * The rule this port was held to: *we* resample, never Android and never the
 * audio API. Keeping that true turned out to need one correction, and it came
 * from a loopback measurement rather than from reading documentation.
 *
 * The first version of this asked [AudioDeviceInfo.getSampleRates] which rates
 * the routed device supports and picked the file's own rate when it was in the
 * list. Measured on the SM-X207 with a Bluetooth sink: that list is
 * `44100,48000,88200,96000`, the AudioFlinger output thread for the device is
 * running at **44100**, and a 48 kHz file therefore opened a 48 kHz stream that
 * AudioFlinger quietly resampled down. A rate the device supports is not the
 * same thing as the rate it is currently running -- and only the second one is
 * safe. (Poweramp, on the same device and the same file, opens its output at
 * 44100 and does the conversion itself; that comparison is what exposed this.)
 *
 * So the target is what AAudio grants for an *unspecified* request, which is
 * the output's real rate, and soxr closes the rest of the distance. What the
 * "adaptive sample rate" switch changes is only whether the file's own rate is
 * tried first on a device that would actually honour it:
 *
 *  - **on**  -- ask for the file's rate when the routed output is already
 *    running at it, so nothing resamples at all; otherwise the output's rate.
 *  - **off** -- always the output's rate.
 *
 * Either way nobody but soxr converts anything.
 */
object OutputRatePolicy {

    private const val TAG = "VoidPulseRate"

    /**
     * The probe opens and closes a real AAudio stream, which is not free and
     * cannot be done on the audio thread for every buffer. The routed output
     * changes rarely -- a headset going in, a Bluetooth sink connecting -- and
     * both of those come through [AudioManager]'s device list, so the cached
     * answer is keyed on it.
     */
    // Volatile because the writer and the readers are different threads by
    // construction: [prime] runs on the service's IO scope and everything that
    // reads these runs on the playback thread inside `configure()`. It matters
    // it never blocks waiting for that write: a missing answer is answered
    // from the persisted cache or by the file's own rate instead.
    @Volatile
    private var cachedRate = 0


    @Volatile
    private var cachedKey = ""

    /**
     * The last rate a probe actually measured, kept across [forget].
     *
     * [forget] says "this measurement may be stale", and it used to say it by
     * setting the rate to zero -- which is not "stale", it is "unknown", and
     * the two have opposite consequences. Unknown means the file goes out at
     * its own rate into an output nobody has measured, and on a device whose
     * mixer offers us nothing that is AudioFlinger's resampler by another
     * name. Stale means one soxr conversion into a rate that has probably not
     * changed.
     *
     * Measured on a Redmi Note 8 Pro: the probe answered 48000, a device event
     * a second later cleared it, [prime]'s five-second rate limit refused to
     * replace it, and every track after that logged "44100 plays untouched"
     * and opened a 44100 stream on the 48000 mixer thread --
     * `dumpsys media.audio_flinger` showing our track at SRate 44100 under
     * "Sample rate: 48000 Hz", BitPerfect false.
     *
     * So the number survives a cache invalidation and is only dropped when the
     * output it describes actually goes away ([outputRemoved]) -- where
     * keeping it would be worse, since the rate of a DAC that has been
     * unplugged says nothing about the speaker that replaced it.
     */
    @Volatile
    private var measuredRate = 0

    /**
     * @return the rate to open the output at, given the decoded file's rate.
     */
    fun outputRateFor(
        context: Context,
        fileRate: Int,
        encoding: Int,
        /**
         * False for callers that only want to *show* the plan.
         *
         * Deciding the rate now claims the mixer, which reopens the output --
         * a real side effect, and not one a settings screen redrawing itself
         * should be causing.
         */
        claimMixer: Boolean = true,
    ): Int {
        // Steering the device is behind the bit-perfect switch, and the
        // reason is measured rather than cautious.
        //
        // `setPreferredMixerAttributes` is what makes the output run at the
        // file's rate, and on this device it is also what takes the system
        // audio server down: `AudioPolicy timeout listAudioPorts`, SIGABRT,
        // `Audioserver died`. Eight rate changes produced two restarts even
        // after the query storms around it were removed -- and every restart
        // re-enumerates the DAC, disconnects the stream and interrupts
        // playback. The restart counter on the test device reached 131.
        //
        // So it is a choice, not a default: switch on for the output to follow
        // the file's rate exactly, leave off for soxr to convert into whatever
        // the output already runs. The second is worse on paper and is the one
        // that plays music without the audio server falling over.
        val mayClaim = claimMixer && UiSettings.bitPerfectOutput.value
        if (fileRate <= 0) return fileRate
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return fileRate

        // Exclusive for every rate, by converting: the endpoint's rate, with
        // soxr doing the work. Never left to AAudio, which converts an
        // exclusive stream opened at another rate on its own -- see
        // [UiSettings.exclusiveConvert].
        if (UiSettings.bitPerfectOutput.value && UiSettings.exclusiveConvert.value) {
            val exclusiveRate = BitPerfectOutput.exclusiveTargetRate(
                PreferredMixer.routedDevice(context)?.id ?: 0,
            )
            if (exclusiveRate > 0) {
                Log.i(
                    TAG,
                    if (exclusiveRate == fileRate) "$fileRate -> $exclusiveRate (exclusive runs it)"
                    else "$fileRate -> $exclusiveRate (exclusive's rate; soxr converts)",
                )
                return exclusiveRate
            }
        }


        // The rule, in full:
        //
        //   the output supports the file's rate  -> run the output at it, and
        //                                           nobody resamples at all
        //   it does not                          -> run the output at its
        //                                           highest, soxr converts
        //
        // "Supports" means the platform will *open* the output there --
        // [PreferredMixer.offeredRates], not the device's advertised list,
        // which includes rates it will not switch to.
        val offered = offeredRates(context)
        val native = nativeRate(context)

        if (offered.isEmpty() || !UiSettings.adaptiveSampleRate.value) {
            // Nothing to steer. Match what the output runs so soxr converts
            // once; if even that is unknown, send the file out at its own rate
            // -- any other number is a guess that a second conversion has to
            // undo. (Guessing the mixer property here is what sent a 44.1 kHz
            // file to 48 kHz on a 96 kHz DAC: soxr 44.1->48, then AudioFlinger
            // 48->96, two conversions and the first one pointless.)
            // A device that declares exactly one rate is running it -- there
            // is nothing else it could be doing. That covers every built-in
            // output (the speaker and the headphone jack here both declare
            // 48000 alone) without opening a stream to ask, and it is the
            // answer that was missing: falling through to the file's own rate
            // left 44.1 kHz streams on a 48 kHz speaker for AudioFlinger to
            // convert. A device that declares several -- a USB DAC -- says
            // nothing this way, and the probe remains the only authority.
            // The routed device's own list, not the priority-ranked guess.
            // [routedOutputRates] picks the highest-priority *connected*
            // output, which with a Bluetooth sink still paired is the sink --
            // even while audio plays out of the speaker. Asking it here
            // reported four rates for a device declaring one, and the rule
            // below never fired.
            val declared = PreferredMixer.routedDevice(context)
                ?.sampleRates?.toList()?.sorted().orEmpty()
            val target = when {
                native > 0 -> native
                declared.size == 1 -> declared.first()
                else -> fileRate
            }
            // The inputs, not just the conclusion.
            //
            // "plays untouched" is the one answer here that can be a fault
            // rather than a result -- it means the file goes out at its own
            // rate into an output nobody measured, which is AudioFlinger's
            // resampler by another name. Which of the three terms was missing
            // is the whole diagnosis, and it used to be invisible.
            if (target == fileRate) {
                Log.i(
                    TAG,
                    "$fileRate plays untouched (native=$native cached=$cachedRate " +
                        "keyMatch=${cachedKey.isEmpty() || deviceKey(context) == cachedKey} " +
                        "declared=$declared adaptive=${UiSettings.adaptiveSampleRate.value})",
                )
            } else {
                Log.i(TAG, "$fileRate -> $target (what the output runs; soxr converts)")
            }
            return target
        }

        val target = if (fileRate in offered) fileRate else offered.max()
        // An exclusive stream at this rate needs no claim, and the claim is
        // what resets a USB DAC under it.
        val routedNow = PreferredMixer.routedDevice(context)
        if (mayClaim && BitPerfectOutput.exclusivePlannedAt(
                routedNow?.id ?: 0, target,
            )
        ) {
            Log.i(TAG, "$fileRate -> $target (exclusive; mixer left alone)")
            return target
        }
        // Claim first, and never skip it because the cached rate agrees.
        //
        // Skipping on the cache is the bug the audit found: it said 44100
        // while the hardware had drifted to 96000, so the stream opened at
        // 44100 and AudioFlinger resampled it -- `SYSTEM (44100->96000)`, on
        // every track once the two had diverged. The platform's own state is
        // the only thing worth trusting, and asking is cheap:
        // [PreferredMixer.claim] returns straight away when the preference it
        // would set is already in force.
        //
        // Splitting these two apart was tried and was much worse. The idea was
        // to open the stream only at a rate the device was already confirmed
        // to be running and to send the claim in the background, so a stream
        // could never open ahead of the hardware. It inverted the race instead
        // of removing it: the "confirmed" rate is the preference we ourselves
        // set, so it went stale the moment the background claim landed, and
        // the stream then ran at the old rate while the hardware moved to the
        // new one. Measured over the same twenty-eight tracks: fifteen
        // `SYSTEM` rows against one. Claim and open stay together.
        // Not while something else is still playing.
        //
        // Claiming reconfigures the device, which disconnects every stream on
        // it -- and Media3 configures the sink for the next track long before
        // the current one ends, so "now" here can be fifteen seconds of music
        // too early. See [BitPerfectOutput.aStreamIsPlayingAtAnotherRate] for
        // what that measured like. The rate is still *planned* as though the
        // claim had gone through, because the provider asks for it again a few
        // hundred milliseconds before the new stream opens, by which time the
        // old one is gone and there is nothing left to tear down.
        if (mayClaim && BitPerfectOutput.aStreamIsPlayingAtAnotherRate(target)) {
            Log.i(
                TAG,
                "$fileRate -> $target, claimed later: a stream is still playing and " +
                    "reconfiguring the device now would tear it down",
            )
            return target
        }

        if (claim(context, target, encoding, mayClaim)) {
            Log.i(
                TAG,
                if (target == fileRate) "$fileRate -> $fileRate (the output runs it; no resampling)"
                else "$fileRate -> $target (highest the output offers of " +
                    "${offered.sorted().joinToString(",")}; soxr converts)",
            )
            return target
        }

        // The claim did not go through. What the output is running now decides
        // the rate, and the *preference in force* is the only account of that
        // worth trusting -- a granted preference is the platform telling us the
        // rate it opened the output at.
        // What to convert into when the claim did not go through.
        //
        // Three orderings have been measured here and none of them fixes the
        // rows this is trying to fix, which is itself the finding: the choice
        // of fallback rate is not what is wrong.
        //
        //   preference in force   3 `SYSTEM` rows of 28
        //   a fresh probe first   6 -- and the probe did produce the intended
        //                         soxr conversions; the hardware was on its
        //                         own default output regardless
        //   a spaced reconfigure  5, with half the audio-server deaths
        //
        // Every failing row has the DAC on the 96 kHz 24-bit output it opens
        // for itself, which is where AudioFlinger puts our stream once the
        // mixer preference is gone -- and it is gone because the audio server
        // died, which on this device it does about once per two rate changes.
        // No rate chosen here can match an output nobody told us about. The
        // preference in force is kept because it is the cheapest of the three
        // and measured the best of them.
        val inForce = PreferredMixer.claimedRate(context)
        val fallback = when {
            inForce > 0 -> inForce
            native > 0 -> native
            else -> target
        }
        Log.w(TAG, "$target was not granted; $fileRate -> $fallback instead")
        return fallback
    }

    /**
     * Claim the rate a track *about to start* will need, before it starts.
     *
     * The claim at configure time is correct but late. Granting a preference
     * reconfigures the device asynchronously -- it re-enumerates and its
     * output thread is rebuilt -- and the stream opens tens of milliseconds
     * later, which is not always long enough: measured, a 44.1 kHz stream
     * opened 30 ms after its grant and was attached to the 96 kHz thread the
     * previous track had been using, where AudioFlinger resampled it for the
     * whole track. The same transition with three quarters of a second in
     * between landed on the right thread every time.
     *
     * Waiting those milliseconds on the playback thread is what this port
     * spent a long time removing, so the wait is moved instead of reinstated:
     * the rate is asked for while the previous track is still playing, and by
     * the time the sink configures, the preference is already in force and
     * [claim] returns without touching the hardware at all.
     *
     * Safe to call often -- an unchanged preference is recognised and costs
     * nothing.
     */
    fun prepareFor(context: Context, fileRate: Int) {
        if (fileRate <= 0) return
        if (!UiSettings.bitPerfectOutput.value || !UiSettings.adaptiveSampleRate.value) return
        val offered = offeredRates(context)
        if (offered.isEmpty()) return
        val target = if (fileRate in offered) fileRate else offered.max()
        val routedNow = PreferredMixer.routedDevice(context)
        // Under "convert for exclusive" every track goes out at the one rate
        // the exclusive endpoint runs; there is no rate to ready.
        if (UiSettings.exclusiveConvert.value &&
            BitPerfectOutput.exclusiveTargetRate(routedNow?.id ?: 0) > 0
        ) return
        if (BitPerfectOutput.exclusivePlannedAt(routedNow?.id ?: 0, target)) return
        // The encoding the sink actually opens with: float output is off, so
        // every stream reaching the device is 16-bit PCM.
        if (claim(context, target, android.media.AudioFormat.ENCODING_PCM_16BIT, allowed = true)) {
            Log.i(TAG, "readied $target Hz for the next track")
        }
    }

    /** What [prime] last saw the routed output running at, or 0 if unknown. */
    fun knownOutputRate(): Int = cachedRate

    /**
     * Record the rate the output was just made to run at.
     *
     * A granted mixer preference is not a reason to forget the rate -- it is
     * the moment we know it best. Clearing it instead left the next track
     * comparing against a stale value, deciding the output was already at its
     * rate, and opening a stream the hardware then resampled: the audit showed
     * `44100 I16` against a 96000 output, `SYSTEM (44100->96000)`.
     */
    fun noteOutputRate(rate: Int) {
        if (rate > 0) {
            cachedRate = rate
            cachedKey = ""
        }
    }

    /**
     * Invalidate the cache; the routed output may have changed under us.
     *
     * [measuredRate] deliberately survives this -- see its documentation.
     */
    fun forget() {
        cachedKey = ""
        cachedRate = 0
    }

    /**
     * A device really went away: stop standing by for it.
     *
     * Distinct from [forget], which only says the probed rate is stale. This
     * also drops the remembered capability list, so a genuinely unplugged DAC
     * does not make every later configure wait for it to come back.
     */
    fun outputRemoved() {
        forget()
        // The output that measurement described is gone, so unlike [forget]
        // this really does leave us with nothing to fall back on.
        measuredRate = 0
        PreferredMixer.forgetDeviceList()
        lastOffered = emptySet()
        lastOfferedAt = 0L
    }

    /**
     * The last non-empty answer, and when it was given.
     *
     * Volatile for the same reason [cachedRate] is: this is written from the
     * renderer thread inside `configure()`, from the IO scope that readies the
     * next track's rate, and from the device-event handler -- three threads,
     * where a stale read plans a track's rate against an output list that has
     * already been replaced.
     */
    @Volatile
    private var lastOffered: Set<Int> = emptySet()

    @Volatile
    private var lastOfferedAt = 0L

    /**
     * The rates the routed output can be opened at, held steady across a
     * re-enumeration.
     *
     * Reconfiguring an output makes the device disappear from the platform's
     * list for a moment, and a plan made in that window is made against the
     * built-in speaker. A device does not change what it can do in the second
     * it takes to re-enumerate, so a recent answer stands in for an empty one.
     */
    private fun offeredRates(context: Context): Set<Int> {
        var device = PreferredMixer.routedDevice(context)
        var live = device?.let { PreferredMixer.offeredRates(context, it) }.orEmpty()

        // An empty answer while a capable device was here moments ago means it
        // is re-enumerating, not gone -- this DAC does that after every rate
        // change. Asking again beats concluding it offers nothing, which sent
        // a 96 kHz file to whatever the output happened to be running.
        //
        // The grace window below covers it without waiting for anything. An
        // earlier version re-queried the platform in a sleep loop instead,
        // which is a stall on the playback thread every time a track starts --
        // measured as multi-second waits before the first sample.
        val now = android.os.SystemClock.elapsedRealtime()
        if (live.isNotEmpty()) {
            lastOffered = live
            lastOfferedAt = now
            return live
        }
        if (lastOffered.isNotEmpty() && now - lastOfferedAt < OFFERED_GRACE_MS) {
            Log.i(TAG, "output not listed right now; standing by ${lastOffered.sorted()}")
            return lastOffered
        }
        // A cold start, where nothing is in memory. If the platform cannot even
        // name a routed device it is mid-enumeration and the remembered one is
        // the best guess there is; when it *can* name one that offers nothing,
        // that is a real answer and guessing over it would be worse.
        if (device == null) {
            val remembered = PreferredMixer.rememberedRates()
            if (remembered.isNotEmpty()) {
                Log.i(TAG, "no routed device yet; using remembered ${remembered.sorted()}")
                return remembered
            }
        }
        return emptySet()
    }

    private const val OFFERED_GRACE_MS = 4_000L
    private const val LIST_RETRIES = 4
    private const val LIST_RETRY_MS = 150L

    /** Ask the platform to run the output at [rate]; false means it will not. */
    /**
     * Ask the platform to run the output at [rate], retrying across a
     * re-enumeration.
     *
     * Granting a rate makes this DAC disappear and come back with a new id --
     * observed all session, thirteen different ids for one device. Ask during
     * that window and there is no device to ask about, so the rate falls back
     * to whatever the output happens to be running: a 44.1 kHz file sent to
     * 48 kHz on a DAC that supports 44.1, which is the complaint this exists
     * to fix. The device returns in well under a second, so it is worth
     * waiting for rather than giving up on.
     *
     * Blocking the playback thread here is the same trade as everywhere else
     * One attempt, and no waiting for anything. Retrying across the device's
     * re-enumeration did win the odd rate back, and it cost a sleep on the
     * playback thread at every track change; together with the other waits
     * this path had grown, starting a track took seconds. A rate that cannot
     * be claimed right now costs one track played through soxr. A stalled
     * playback thread costs the music.
     */
    private fun claim(context: Context, rate: Int, encoding: Int, allowed: Boolean): Boolean {
        if (!allowed) return false
        val device = PreferredMixer.routedDevice(context) ?: return false
        return PreferredMixer.claim(
            context, device, encoding, android.media.AudioFormat.CHANNEL_OUT_STEREO, rate,
        )
    }

    private fun nativeRate(context: Context): Int {
        val current =
            if (cachedKey.isEmpty() || deviceKey(context) == cachedKey) cachedRate else 0
        // A stale measurement beats no measurement: see [measuredRate].
        return if (current > 0) current else measuredRate
    }

    // Through the shared list: this runs on every configure, and asking the
    // policy service separately here was one of the four `listAudioPorts`
    // round trips a single track start used to make.
    // Sorted, so the key describes the set of outputs and not the order the
    // platform happened to list them in. `getDevices` makes no promise about
    // that order, and an unstable key silently throws away a measured rate --
    // the same failure [prime]'s rate limit used to cause, by a different
    // route.
    private fun deviceKey(context: Context): String =
        PreferredMixer.outputs(context).map { "${it.id}:${it.type}" }.sorted().joinToString(",")

    /**
     * How long until [prime] would be allowed to probe again, in ms.
     *
     * For the caller that has just invalidated the cache and needs it refilled:
     * see [prime]'s rate limit, and the failure that came of treating it as a
     * reason to skip rather than a reason to wait.
     */
    fun primeBackoffMs(): Long {
        if (cachedRate > 0) return 0
        val since = android.os.SystemClock.elapsedRealtime() - lastPrimeAt
        return (PRIME_INTERVAL_MS - since).coerceAtLeast(0)
    }

    /**
     * Find out what the routed output is running at, off the audio thread.
     *
     * Call from a background scope when the service starts and whenever the
     * outputs change; everything else reads the answer.
     */
    @Volatile
    private var lastPrimeAt = 0L

    fun prime(context: Context) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val key = deviceKey(context)

        // Rate-limited, because this is not a cheap question: it opens and
        // closes a real AAudio stream to ask it. Device events arrive in
        // bursts -- and every audio-server restart re-enumerates everything,
        // raising another burst -- so an unguarded probe here feeds the very
        // loop it is trying to observe. Measured: with the app closed the
        // audio server survives indefinitely; with it open and probing on
        // every event, `AudioPolicy timeout listAudioPorts` and a restart.
        val now = android.os.SystemClock.elapsedRealtime()
        if (key == cachedKey && cachedRate > 0) return
        if (now - lastPrimeAt < PRIME_INTERVAL_MS) return
        lastPrimeAt = now
        // Pinned to the device media is actually routed to. An unpinned probe
        // opens wherever AAudio feels like, which is not always the routed
        // output: measured with a DAC plugged in but audio going to Bluetooth,
        // where it answered 96000 -- the DAC's rate -- and every file was
        // upsampled to 96 kHz by soxr and then resampled back down by
        // AudioFlinger for the Bluetooth link.
        val routed = PreferredMixer.routedDevice(context)
        val rate = AudioProbe.nativeOutputRate(routed?.id ?: 0)
        if (rate > 0 && (rate != cachedRate || key != cachedKey)) {
            cachedRate = rate
            cachedKey = key
            measuredRate = rate
            Log.i(TAG, "routed output (device ${routed?.id ?: 0}) runs at $rate Hz")
            // Kept on disk for the same reason the mixer attributes are: the
            // probe opens a stream, which cannot happen on the audio thread,
            // and a cold start configures its first track before any
            // background probe can land.
            org.voidpulse.data.SettingsStore.putOutputRate(context, "$rate")
        }
    }

    /** The probe opens a stream; once every few seconds is plenty. */
    private const val PRIME_INTERVAL_MS = 5_000L

    /** Restore what [prime] last found, during the settings load. */
    /**
     * Restore what [prime] last found, during the settings load.
     *
     * Deliberately unkeyed. The first attempt keyed this on the output device
     * list, which re-enumerates -- new ids -- every time a rate changes, so the
     * restored key never matched and the value was never used. It is only ever
     * a stand-in until [prime] runs anyway, and it is only consulted when the
     * device offers no rates of its own.
     */
    fun restore(blob: String) {
        val rate = blob.trim().toIntOrNull() ?: return
        if (rate <= 0) return
        if (cachedRate <= 0) cachedRate = rate
        // A persisted probe is still a probe, and on a cold start it is the
        // only one there is until the background one lands.
        if (measuredRate <= 0) measuredRate = rate
    }

    /** `PROPERTY_OUTPUT_SAMPLE_RATE`: the rate AudioFlinger's *primary* mixer
     *  runs at, which is not the routed output's when that is not the primary
     *  one -- 48000 here while the Bluetooth thread ran at 44100. */
    private fun mixRate(am: AudioManager): Int =
        am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 0

    /**
     * Rates declared by the output that audio is most likely routed to.
     *
     * Kept for the log line and for the settings sheet: it is what the device
     * *can* do, which is worth showing next to what it is actually doing.
     */
    fun routedOutputRates(am: AudioManager): List<Int> {
        val devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val ranked = devices.sortedBy { priority(it.type) }
        val chosen = ranked.firstOrNull() ?: return emptyList()
        return chosen.sampleRates.toList().sorted()
    }

    private fun priority(type: Int): Int = when (type) {
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> 0
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> 1
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> 2
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> 8
        else -> 5
    }
}
