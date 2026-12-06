package org.voidpulse.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.os.Build
import android.util.Log

/**
 * Android 14's own bit-perfect switch.
 *
 * Requesting `SharingMode::Exclusive` from AAudio is a hint the platform is
 * free to ignore, and on the SM-X207 it always does -- every combination of
 * format, sharing and performance mode comes back SHARED (measured; see
 * [AudioProbe.fullReport]). API 34 added the mechanism that actually decides
 * it: an app declares the *mixer behaviour* it wants for a device, and
 * `MIXER_BEHAVIOR_BIT_PERFECT` tells AudioFlinger to open an output that is
 * neither mixed nor processed. It is the same flag Samsung's AudioFlinger dump
 * prints per track as `BitPerfect`, and the reason `libswdap.so` -- Dolby's DAP
 * -- does not get a copy of the buffer.
 *
 * Whether it exists at all is per device and per format: a USB DAC usually
 * offers it, a built-in speaker rarely does, and Bluetooth never can. So this
 * asks first, and says out loud when the answer is no rather than opening a
 * stream that quietly is not what it claims.
 *
 * The preference is scoped to this app's [AudioAttributes] and the device, and
 * has to be cleared again -- it outlives the stream otherwise, and a preference
 * left behind changes how the *next* app's audio is routed.
 */
object PreferredMixer {

    private const val TAG = "VoidPulseBitPerfect"

    /** How long a routing answer is reused before asking again. */
    private const val ROUTED_TTL_MS = 400L

    /**
     * The output device list, asked of the platform at most a few times a
     * second.
     *
     * Every call is a `listAudioPorts` round trip into the audio policy
     * service, and a single `configure()` used to make four of them --
     * [routedDevice], [noteActualDevice], [request] and the rate policy's
     * device key each asked separately. Under a run of tracks that changes
     * rate, the service answered `AudioPolicy timeout listAudioPorts` and took
     * `audioserver` down with it: two deaths and two timeouts across
     * twenty-eight tracks, measured. The list cannot meaningfully change
     * between two questions a fraction of a second apart, so they share one
     * answer.
     *
     * Invalidated outright whenever a device really is added or removed, so
     * the saving never costs correctness.
     */
    private const val DEVICE_LIST_TTL_MS = 300L

    @Volatile
    private var deviceList: Array<AudioDeviceInfo> = emptyArray()

    // The stamp is half of the same fact as the list above, and was the half
    // without a memory barrier: a thread could see a fresh timestamp against
    // the previous list and hand out devices that had already been replaced.
    @Volatile
    private var deviceListAt = 0L

    fun outputs(context: Context): Array<AudioDeviceInfo> {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - deviceListAt < DEVICE_LIST_TTL_MS && deviceList.isNotEmpty()) return deviceList
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return deviceList
        val fresh = runCatching { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }
            .getOrDefault(emptyArray())
        if (fresh.isNotEmpty()) {
            deviceList = fresh
            deviceListAt = now
        }
        return fresh.ifEmpty { deviceList }
    }

    /**
     * Forget that a preference is in force, without asking for it back.
     *
     * [claimed] is this object's belief, and it survives things that destroy
     * the thing it describes. An audio-server restart drops every preference
     * and reopens the DAC on its own default output -- 96 kHz, 24-bit packed
     * -- while this still says the device is on 44.1 and the early return in
     * [claim] keeps it from ever asking again. The result is a preference that
     * exists only here: every later track opens at a rate the hardware left
     * behind, and AudioFlinger resamples all of them.
     *
     * Called whenever the device list changes, which is what an audio-server
     * restart looks like from inside the app. Re-asserting costs one request
     * on the next track that needs a rate; believing a dead preference costs
     * every track after it.
     */
    // Asking the platform instead -- `getPreferredMixerAttributes` on every
    // configure -- was tried and removed. Across a full twenty-eight track run
    // it never once disagreed with [claimed], not even after the audio server
    // had died nine times: the call reports the preference that was *stored*,
    // not whether the output still honours it. It cost a binder round trip per
    // track and told us nothing. The device list changing is the only signal
    // available here that the thing has actually been rebuilt.
    fun forgetClaim() {
        if (claimed != null) Log.i(TAG, "dropping the remembered claim; the outputs changed")
        claimed = null
        claimedDevice = null
        claimedAt = 0L
    }

    /** A device came or went: the remembered list is no longer the truth. */
    fun forgetDeviceList() {
        deviceListAt = 0L
        deviceList = emptyArray()
    }

    /** Media playback, which is the only thing this app opens an output for. */
    val attributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    private val supported: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE

    /**
     * What each device last told us it can do, keyed by something that
     * survives a re-enumeration.
     *
     * `getSupportedMixerAttributes()` returns an empty list while the platform
     * is reopening the output -- which is exactly when we ask, because setting
     * a preference is what reopens it. Measured with a USB DAC: the 44.1 kHz
     * track before it got its rate honoured, the 48 kHz track right after came
     * back "no attributes" and was resampled instead. A device does not lose
     * capabilities halfway through a song, so an empty answer is treated as no
     * answer and the last real one stands.
     *
     * Keyed on type and product name rather than id: the id changes every time
     * the device is re-enumerated, which the reconfiguration does.
     */
    private val attributeCache = java.util.concurrent.ConcurrentHashMap<String, List<AudioMixerAttributes>>()

    private fun cacheKey(device: AudioDeviceInfo) =
        "${device.type}:${device.productName.toString().filter { it.isLetterOrDigit() || it == ' ' || it == '-' }}"

    /**
     * The cache as text, and back again.
     *
     * The in-process cache dies with the process, and the platform's own
     * answer is empty exactly when a cold start needs it -- while an output is
     * being reopened, which is what setting a rate preference does. So the
     * answer is kept on disk and restored during [org.voidpulse.data.SettingsStore.start],
     * before anything configures. Measured failure without it: a 48 kHz file
     * started right after a 44.1 kHz one planned its rate as though the DAC
     * offered nothing and was resampled to 96 kHz by the system.
     *
     * `AudioMixerAttributes` is rebuilt from the four numbers that define it;
     * the platform matches a preference against its supported list by value,
     * so a rebuilt one is as good as the one it handed out.
     */
    fun serialize(): String {
        // The version check is spelled out rather than hidden behind
        // [supported]: lint follows an inline SDK_INT comparison and nothing else.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return ""
        return attributeCache.entries.joinToString("\n") { (key, list) ->
            key + "#" + list.joinToString(";") {
                "${it.mixerBehavior},${it.format.encoding},${it.format.sampleRate}," +
                    "${it.format.channelMask}"
            }
        }
    }

    fun restore(blob: String) {
        if (!supported) return
        for (line in blob.split("\n")) {
            val hash = line.lastIndexOf('#')
            if (hash <= 0) continue
            val key = line.substring(0, hash)
            val entries = line.substring(hash + 1).split(";").mapNotNull { tuple ->
                val n = tuple.split(",").mapNotNull { it.toIntOrNull() }
                if (n.size != 4) return@mapNotNull null
                runCatching {
                    AudioMixerAttributes.Builder(
                        AudioFormat.Builder()
                            .setEncoding(n[1])
                            .setSampleRate(n[2])
                            .setChannelMask(n[3])
                            .build()
                    ).setMixerBehavior(n[0]).build()
                }.getOrNull()
            }
            // Only as a stand-in: a live answer always replaces it.
            if (entries.isNotEmpty()) attributeCache.putIfAbsent(key, entries)
        }
        Log.i(TAG, "restored mixer attributes for ${attributeCache.size} device(s)")
    }

    /** The device's mixer attributes, remembered across a reconfiguration. */
    private fun attributesOf(context: Context, device: AudioDeviceInfo): List<AudioMixerAttributes> {
        if (!supported) return emptyList()
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return emptyList()
        val fresh = runCatching { am.getSupportedMixerAttributes(device) }
            .onFailure { Log.w(TAG, "getSupportedMixerAttributes failed", it) }
            .getOrDefault(emptyList())
        if (fresh.isNotEmpty()) {
            val key = cacheKey(device)
            if (attributeCache.put(key, fresh) != fresh) {
                org.voidpulse.data.SettingsStore.putMixerCaps(context, serialize())
            }
            return fresh
        }
        return attributeCache[cacheKey(device)].orEmpty()
    }

    /**
     * The output audio for [attributes] is actually routed to, or null.
     *
     * `getAudioDevicesForAttributes` is API 33; below that -- and when the
     * platform declines to answer -- the caller falls back to letting AAudio
     * route the stream itself, which is what it would have done anyway.
     */
    // Volatile: the renderer thread opens outputs through here, the rate
    // look-ahead readies the next track's rate on an IO thread, and the
    // post-open check runs on its own -- three threads reading and writing
    // this state, where a stale read is a claim re-requested or skipped.
    @Volatile
    private var routedCache: AudioDeviceInfo? = null
    @Volatile
    private var routedCacheAt = 0L

    /**
     * The device an actual stream last opened on.
     *
     * `getAudioDevicesForAttributes` is not reliable here: with a USB DAC
     * connected and carrying the audio, it answered with the built-in speaker
     * -- and a rate policy that believed it planned every track against a
     * 48 kHz output while a 44.1/48/96 DAC did the playing. The one fact that
     * cannot be wrong is where a stream actually landed, which AAudio reports
     * on the stream itself.
     */
    @Volatile
    private var actualDeviceKey: String? = null

    /** The device a claim was just granted on, and when. */
    @Volatile
    private var claimedDevice: AudioDeviceInfo? = null
    @Volatile
    private var claimedAt = 0L

    /**
     * How long a just-reconfigured device keeps its place as the output.
     *
     * Long enough to cover the re-enumeration a claim causes -- observed at
     * well under a second -- with room for the platform to settle.
     */
    private const val CLAIM_GRACE_MS = 6_000L

    /**
     * Remember where a stream landed, by something that outlives the device.
     *
     * Pinning on the id does not work: every reconfiguration re-enumerates the
     * device and hands it a new one, so the pin came loose at exactly the
     * moment a rate changed -- and the next track planned against whatever the
     * platform's unreliable answer was, usually the built-in speaker. The
     * type-and-name key survives it.
     */
    fun noteActualDevice(context: Context, id: Int) {
        if (id <= 0) return
        val device = outputs(context).firstOrNull { it.id == id } ?: return
        val key = cacheKey(device)
        val justClaimed = claimedDevice
        if (justClaimed != null &&
            android.os.SystemClock.elapsedRealtime() - claimedAt < CLAIM_GRACE_MS &&
            key != cacheKey(justClaimed)
        ) {
            // A stream that landed on the speaker while our device was away
            // re-enumerating says nothing about where playback belongs.
            Log.i(TAG, "ignoring a stream on $key during ${cacheKey(justClaimed)}'s reset")
            return
        }
        if (key != actualDeviceKey) {
            actualDeviceKey = key
            routedCacheAt = 0L
            Log.i(TAG, "streams are landing on $key")
        }
    }

    /**
     * The routed output, asked of the platform at most a few times a second.
     *
     * Every caller in the rate path wanted this, and each call is a binder
     * round trip into the audio policy service -- which, asked often enough,
     * times out and takes `audioserver` down with it. Routing does not change
     * between two questions a hundred milliseconds apart.
     */
    fun routedDevice(context: Context): AudioDeviceInfo? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - routedCacheAt < ROUTED_TTL_MS) return routedCache
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
        // The platform answers with a *list*, and its order is not a ranking:
        // with a USB DAC connected and carrying media it still put the
        // built-in speaker first, so taking the head of it planned every rate
        // against the wrong output. Ranked by what actually wins routing.
        val outputs = outputs(context)

        // A device we have just reconfigured is still the output, even while
        // it is re-enumerating and the platform is naming something else.
        //
        // Answering this *before* the query above, so the audio policy service
        // is not asked to enumerate while it is mid-reconfiguration, was tried
        // and reverted. The saving is real -- the crash this device dies of is
        // a `listAudioPorts` timeout -- but it costs the one thing the lookup
        // is for: the device's id changes on every re-enumeration, and the
        // remembered object carries the old one. Streams then open against an
        // id that no longer exists. Measured: eighteen `none` rows against a
        // baseline of twenty to twenty-four, and eight tracks that never
        // started at all.
        val justClaimed = claimedDevice
        if (justClaimed != null && now - claimedAt < CLAIM_GRACE_MS) {
            val live = outputs.firstOrNull { cacheKey(it) == cacheKey(justClaimed) }
            routedCacheAt = now
            routedCache = live ?: justClaimed
            return routedCache
        }

        // Where our streams actually land wins over what the platform says
        // routing is, whenever the two disagree.
        outputs.firstOrNull { cacheKey(it) == actualDeviceKey }?.let {
            routedCacheAt = now
            routedCache = it
            return it
        }

        val routed = runCatching {
            am.getAudioDevicesForAttributes(attributes).minByOrNull { priority(it.type) }
        }.getOrNull()
        routedCacheAt = now
        // A named device is the answer, even when it offers nothing.
        //
        // An earlier version treated "offers nothing" as "probably wrong" and
        // went looking for a device that did -- which, with a DAC plugged in
        // and audio routed to Bluetooth, planned every rate against the DAC
        // and claimed mixers on an output nothing was playing through.
        // Measured: `44100 -> 44100 (the output runs it)` while the routed
        // device was `bt_a2dp`. The scan below is only for the case it was
        // written for, where the platform names no device at all because one
        // is re-enumerating.
        if (routed != null) {
            if (routedCache?.id != routed.id) {
                Log.i(TAG, "routed device: ${routed.id} type=${routed.type} (${routed.productName})")
            }
            routedCache = routed
            return routed
        }

        val ranked = outputs.sortedBy { priority(it.type) }
        return ranked.firstOrNull { offeredRates(context, it).isNotEmpty() }
            .also { routedCache = it }
    }

    /** The order AudioPolicy itself routes media in: plugged-in wins. */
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

    /**
     * Every rate the routed device will let us *ask* an output to run at.
     *
     * This is the list that matters for rate planning, and it is not the same
     * as [AudioDeviceInfo.getSampleRates]. The device list says what the
     * hardware can do; this one says which of those the platform will open an
     * output for on request. Measured with a Simgot USB DAC: the device list
     * and this list agree (44100, 48000, 96000), while the built-in speaker
     * and headphone outputs declare 48000 and offer *nothing* here -- which is
     * exactly why asking them for another rate got the track resampled instead
     * of the output reconfigured.
     */
    fun offeredRates(context: Context, device: AudioDeviceInfo): Set<Int> {
        if (!supported) return emptySet()
        return attributesOf(context, device)
            .mapNotNull { it.format.sampleRate.takeIf { rate -> rate > 0 } }
            .toSet()
    }

    /**
     * The device's mixer attributes for [encoding]/[channelMask], or null when
     * it has none.
     *
     * Bit-perfect entries win where they exist -- that is the behaviour that
     * takes the mixer out of the path entirely. Where they do not, a `DEFAULT`
     * entry is still worth naming: the platform opens the output with the
     * format the preference names, so asking for one at the file's own rate is
     * how a 96 kHz file gets a 96 kHz output instead of a resampled one. It is
     * the difference between a rate being *supported* and being *run*.
     */
    fun mixerAttributesFor(
        context: Context,
        device: AudioDeviceInfo,
        encoding: Int,
        channelMask: Int,
        sampleRate: Int,
    ): AudioMixerAttributes? {
        if (!supported) return null
        val offered = attributesOf(context, device)
        if (offered.isEmpty()) return null

        val bitPerfect = offered.filter {
            it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT
        }
        // Bit-perfect first, everything else second, so the ranking below runs
        // over the better behaviour before it settles for the other.
        val ranked = if (bitPerfect.isNotEmpty()) bitPerfect else offered
        if (ranked.isEmpty()) return null

        // The entries are the device's own -- a preference has to name one of
        // them verbatim or the platform refuses it -- and the one we name is
        // the format the *output* is opened in, so the choice decides the
        // DAC's bit depth as much as its rate.
        //
        // Which is why the search runs by encoding first, widest-first, rather
        // than by "whatever matches the rate". Measured on a Simgot DAC that
        // offers PCM_16 and PCM_24_BIT_PACKED at each rate: a float stream
        // (which is what a 24-bit source becomes) found no float entry, fell
        // through to a rate-only match, took the first one -- PCM_16 -- and
        // opened the DAC's 96 kHz output at 16 bits. The rate was right and
        // eight bits were gone.
        val widestFirst = listOf(
            AudioFormat.ENCODING_PCM_FLOAT,
            AudioFormat.ENCODING_PCM_32BIT,
            AudioFormat.ENCODING_PCM_24BIT_PACKED,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val encodingOrder = when (encoding) {
            // A 16-bit source is best served by a 16-bit output: it is the
            // only one where nothing converts at all. Wider containers hold it
            // exactly too, so they follow rather than being refused.
            AudioFormat.ENCODING_PCM_16BIT ->
                listOf(AudioFormat.ENCODING_PCM_16BIT) + (widestFirst - AudioFormat.ENCODING_PCM_16BIT)
            else -> listOf(encoding) + (widestFirst - encoding)
        }

        for (enc in encodingOrder) {
            val byEncoding = ranked.filter { it.format.encoding == enc }
            if (byEncoding.isEmpty()) continue
            val hit = byEncoding.firstOrNull {
                it.format.channelMask == channelMask && it.format.sampleRate == sampleRate
            } ?: byEncoding.firstOrNull { it.format.sampleRate == sampleRate }
            ?: continue
            if (enc != encoding) {
                Log.i(
                    TAG,
                    "device ${device.id}: no mixer entry for encoding=$encoding at " +
                        "$sampleRate Hz; opening the output as encoding=$enc instead",
                )
            }
            return hit
        }
        // Nothing at this rate in any encoding: the rate is what matters most,
        // so fall back to anything the device will run.
        return ranked.firstOrNull { it.format.sampleRate == sampleRate } ?: ranked.firstOrNull()
    }

    /**
     * Ask for [mixer] on [device].
     *
     * @return true when the platform accepted it, which is when the next
     *   stream on this device can come back EXCLUSIVE.
     */
    fun request(context: Context, stale: AudioDeviceInfo, mixer: AudioMixerAttributes): Boolean {
        if (!supported) return false
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        // Ids churn: every reconfiguration re-enumerates the device, and this
        // one has been 7545, 24, 22, 26, 249, 130 and 20 within an hour. A
        // preference asked for on the id we happened to be holding comes back
        // `granted=false` and the rate silently never changes -- measured.
        // So the object is re-resolved against the live list first.
        val device = outputs(context).firstOrNull { cacheKey(it) == cacheKey(stale) } ?: stale
        return runCatching { am.setPreferredMixerAttributes(attributes, device, mixer) }
            .onFailure { Log.w(TAG, "setPreferredMixerAttributes failed", it) }
            .getOrDefault(false)
            .also {
                Log.i(TAG, "preferred mixer on device ${device.id}: granted=$it ($mixer)")
                // A granted preference reconfigures the output to exactly the
                // rate it names, so this is the one moment the rate is known
                // for certain -- recorded, not discarded.
                if (it) OutputRatePolicy.noteOutputRate(mixer.format.sampleRate)
            }
    }

    /** The claim currently in force: device key to the attributes granted. */
    @Volatile
    private var claimed: Pair<String, AudioMixerAttributes>? = null



    /**
     * Make the routed output run at [rate], and say whether it will.
     *
     * This is deliberately the same step as deciding the rate. Choosing a rate
     * and *then* asking for it separately means that when the ask is refused
     * -- and it is, during churn -- the stream still opens at the rate we
     * chose while the output runs at another, and AudioFlinger closes the gap.
     * That is the system resampling behind us, which is the one thing this
     * player does not allow. So the rate is only chosen if it was granted, and
     * the caller falls back to soxr otherwise.
     *
     * @return true when the output is, or is being, opened at [rate].
     */
    fun claim(
        context: Context,
        device: AudioDeviceInfo,
        encoding: Int,
        channelMask: Int,
        rate: Int,
    ): Boolean {
        if (!supported) return false
        val attrs = mixerAttributesFor(context, device, encoding, channelMask, rate)
            ?: return false
        val key = cacheKey(device)
        if (claimed?.first == key && claimed?.second == attrs) return true

        // Reconfigurations are spaced, because this HAL cannot take them
        // back to back.
        //
        // The history is worth keeping straight. A twenty-second gap was the
        // first attempt; it kept the audio server alive and cost thirteen of
        // thirty-two tracks a soxr conversion into a rate the DAC could have
        // run, which was the complaint that started all this. Removing it
        // entirely fixed that -- every rate honoured, no soxr at all -- and
        // brought back what it had been hiding: `setPreferredMixerAttributes`
        // on this device takes `audioserver` down about once per two rate
        // changes. Measured, eight deaths across twenty-eight alternating
        // tracks. Each death drops the preference, AudioFlinger opens the
        // DAC's own default output -- 96 kHz, 24-bit packed -- and the next
        // stream lands there and is resampled into it. Every remaining
        // `SYSTEM` row in the audit was one of those.
        //
        // So the gap is back, but sized against what it is actually for.
        // Short enough that a rate change is honoured within a track or two
        // rather than a whole album side, long enough that the hardware is not
        // asked to rebuild itself twice in a few seconds. A track that falls
        // inside it plays through soxr -- our own conversion, correct and
        // inaudible -- instead of through AudioFlinger's, which is the
        // distinction this player exists to keep.
        // No gap between reconfigurations, and this has now been measured
        // twice rather than argued.
        //
        // The case for one is real: `setPreferredMixerAttributes` takes this
        // device's audio server down, and once it starts dying a track that
        // began in 150 ms takes thirty seconds. The first attempt at a gap was
        // reverted because a deferred claim left the track resampled by
        // AudioFlinger. The second attempt was made *after* the post-open
        // check could correct that, so the trade should have been free -- and
        // it still lost, on every count: deaths rose from 2 to 10, `none` rows
        // fell from 24 to 15, and the tracks that could not be measured at all
        // more than doubled. Deferring the reconfiguration does not prevent
        // it; it moves it into the next track's startup, where it collides
        // with the stream being opened.
        if (!request(context, device, attrs)) {
            Log.w(TAG, "refused a $rate Hz mixer on device ${device.id}; soxr will convert")
            return false
        }
        claimed = key to attrs
        // Granting it makes this device vanish from the platform's lists for a
        // moment while it re-enumerates, and routing falls back to the speaker
        // until it returns. We caused that, we know it is temporary, and a
        // track configuring inside the window must not be planned against the
        // speaker -- so the device stays "the one we are playing through" for
        // a few seconds regardless of what the platform answers.
        claimedDevice = device
        claimedAt = android.os.SystemClock.elapsedRealtime()
        routedCacheAt = 0L
        // No sleep waiting for the platform to finish reopening the output.
        // It avoided one stream rebuild and cost every track change a third of
        // a second on the playback thread; the native side rebuilds a
        // disconnected stream by itself and nobody hears it.
        return true
    }

    /**
     * When the hardware was last reconfigured by a granted claim.
     *
     * The rate policy uses it to tell a probe that still describes the current
     * hardware from one taken before the last change: a measurement older than
     * this grant is describing an output that no longer exists.
     */
    fun lastGrantAt(): Long = claimedAt

    /** The rate currently claimed, or 0. */
    /**
     * The rate in force *on the device audio is routed to*, or 0.
     *
     * Device-scoped, because a claim is. Answering with a preference held on
     * another output is how a 48 kHz file bound for the built-in speaker came
     * to be resampled to 44100 -- the rate a DAC, sitting unplugged from the
     * signal path, had been claimed at.
     */
    fun claimedRate(context: Context): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return 0
        val held = claimed ?: return 0
        val device = routedDevice(context) ?: return 0
        if (held.first != cacheKey(device)) return 0
        return held.second.format.sampleRate
    }


    /**
     * Drop every preference this app holds, on whatever device holds one.
     *
     * The escape hatch for when the platform will not let a stream live while
     * a preference is in force. The caller does not know which device is at
     * fault -- it only knows its stream keeps dying -- so all of them go.
     */
    fun releaseAll(context: Context) {
        if (!supported) return
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        for (d in outputs(context)) {
            runCatching { am.clearPreferredMixerAttributes(attributes, d) }
        }
        forgetClaim()
        OutputRatePolicy.forget()
        Log.i(TAG, "released every mixer preference")
    }

    /** Give the device back to whatever the platform would do with it. */
    fun clear(context: Context, device: AudioDeviceInfo) {
        if (!supported) return
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching { am.clearPreferredMixerAttributes(attributes, device) }
            .onFailure { Log.w(TAG, "clearPreferredMixerAttributes failed", it) }
        if (claimed?.first == cacheKey(device)) {
            claimed = null
            claimedDevice = null
            claimedAt = 0L
        }
        OutputRatePolicy.forget()
    }

    /**
     * Read every output device's attributes into the cache.
     *
     * Called when the service starts and whenever a device is added or
     * removed, so the answer is already in hand by the time a track configures
     * -- on the audio thread, where waiting for the platform to finish
     * reopening an output is not an option. Without this a cold start with a
     * DAC already plugged in asks once, gets the empty list the platform
     * returns mid-reconfiguration, and plans the rate as if the device offered
     * nothing.
     */
    /**
     * Every rate any remembered device can be opened at.
     *
     * Only devices that offered something are ever cached -- the built-in
     * outputs offer nothing and never land here -- so this is "what the DAC we
     * know about can do". Used as a last resort when the platform cannot name
     * a routed device at all, which happens for a moment while one is being
     * re-enumerated.
     */
    fun rememberedRates(): Set<Int> {
        // Spelled out rather than deferred to [supported]: lint follows an
        // inline SDK_INT comparison and nothing else.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return emptySet()
        return attributeCache.values.flatten()
            .mapNotNull { it.format.sampleRate.takeIf { r -> r > 0 } }
            .toSet()
    }

    fun refresh(context: Context): Boolean {
        if (!supported) return false
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return false
        var found = false
        var inconclusive = false
        for (d in outputs(context)) {
            val rates = attributesOf(context, d)
                .mapNotNull { it.format.sampleRate.takeIf { r -> r > 0 } }
                .distinct().sorted()
            if (rates.isNotEmpty()) found = true
            // A device we have seen offer something, now answering nothing, is
            // mid-re-enumeration: worth asking again. A device that never had
            // anything -- every built-in output, every Bluetooth sink -- is a
            // conclusive no, and retrying it is three seconds of nothing on
            // every device event. That is what made playback stutter with the
            // DAC unplugged.
            if (rates.isEmpty() && attributeCache.containsKey(cacheKey(d))) inconclusive = true
            Log.i(
                TAG,
                "refresh: device ${d.id} type=${d.type} (${d.productName}) offers " +
                    rates.joinToString(",").ifEmpty { "no mixer attributes" },
            )
        }
        return found || !inconclusive
    }

    /** True when a listed device is known to be capable but answered nothing. */
    fun answeringInconclusively(context: Context): Boolean {
        if (!supported) return false
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return outputs(context)
            .any { attributeCache.containsKey(cacheKey(it)) && offeredRates(context, it).isEmpty() }
    }

    /** One line per output device, for the probe report and the settings sheet. */
    fun report(context: Context): String {
        if (!supported) return "preferred mixer attributes need API 34; this is ${Build.VERSION.SDK_INT}"
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return "no AudioManager"
        val sb = StringBuilder()
        val routed = routedDevice(context)
        sb.appendLine("routed device for media: ${routed?.id ?: "unknown"} (type=${routed?.type})")
        for (d in outputs(context)) {
            val offered = attributesOf(context, d)
            val text = offered.joinToString("; ") {
                val behaviour =
                    if (it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT)
                        "BIT_PERFECT" else "DEFAULT"
                "$behaviour enc=${it.format.encoding} rate=${it.format.sampleRate} " +
                    "mask=${it.format.channelMask}"
            }
            sb.appendLine("id=${d.id} type=${d.type}: ${text.ifEmpty { "no mixer attributes" }}")
        }
        return sb.toString()
    }
}
