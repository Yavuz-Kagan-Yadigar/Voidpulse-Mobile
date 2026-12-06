package org.voidpulse.viz

/**
 * Collects PCM from the audio path for the analyser.
 *
 * Sits where the desktop build's spectrum tap does: on the signal *before* the
 * volume stage, so the bars follow real amplitude rather than the fade ramp
 * (player.py:597 hangs the element off playbin's `audio-filter` for exactly
 * this reason).
 *
 * **The reader is paced by the clock, not by the decoder.** Audio does not
 * arrive here smoothly: [feed] is called once per decoder block, which is 1024
 * frames for AAC but 4096 or 8192 for FLAC -- eleven or six calls a second.
 * The first two versions of this class handed over *the newest* window
 * whenever a block landed, so the visualiser received one genuinely new
 * spectrum per block and the smoothing filter invented everything in between:
 * simulated against a 60 Hz panel, 47 spectra a second on AAC, 10.8 on FLAC,
 * with only 18% of displayed frames carrying new information. That is what a
 * "low fps" visualiser actually looks like -- the frames were being drawn, they
 * just had nothing new in them.
 *
 * A block is not one instant of audio, though; it is 85 ms of it, and the
 * hops inside it are spectra that have not been heard yet. So the reader keeps
 * a cursor and advances it by the *real time elapsed* since the last window,
 * which spreads one FLAC block across the five frames it will be heard over:
 * 60 spectra a second at every block size, every frame carrying new
 * information. The cursor trails the write head by up to one block, which is
 * tens of milliseconds -- against an output path that is already a couple of
 * hundred milliseconds ahead of the speaker, that moves the picture towards
 * what is being heard, not away from it.
 *
 * The audio thread must not allocate and must not block, so all it does is copy
 * samples into the ring and publish one counter. The window is assembled on the
 * analyser thread.
 */
class SpectrumTap {

    /**
     * Twenty-four windows, and the size is set by the *slowest clock* the ring
     * has to hold [MIN_LAG_S] of, not by the block size.
     *
     * It was twelve, which is 256 ms of 96 kHz audio -- and since the cushion
     * may be no more than a third of the ring, it capped the cushion at 85 ms
     * exactly where the audio clock runs fastest and 85 ms buys the fewest
     * frames. Twenty-four windows is 512 ms at 96 kHz, so the cushion below is
     * free to be the same *duration* at every rate up to 96 kHz rather than the
     * same sample count. 192 KB.
     */
    private val ring = FloatArray(WINDOW * 24)
    private val window = FloatArray(WINDOW)

    /**
     * Total frames ever written. The audio thread's single publish point: one
     * volatile store per [feed] call rather than one per hop, and it doubles as
     * the position the reader measures its cursor against.
     */
    @Volatile
    private var written = 0L

    /** Sample position the last window ended at. Analyser thread only. */
    private var readAt = 0L

    /**
     * The backlog the reader keeps between itself and the decoder, in samples.
     *
     * It has to cover two different things, and only the first of them is
     * about block size. Between two blocks the write head does not move while
     * the cursor keeps walking, so the backlog drains by one block and refills
     * when the next lands: a backlog smaller than a block runs dry every time.
     * That is the `1.5 * block` term.
     *
     * The second is that the decoder does not actually deliver on a metronome.
     * It tops the output up in bursts and then goes quiet, and on a loaded
     * device it misses its wake-ups outright -- and for as long as it is quiet
     * the cursor keeps walking at *playback speed*. So what the cushion really
     * has to be measured in is time, not blocks, and sizing it in blocks alone
     * is what made the visualiser's frame rate a property of the codec:
     *
     *      format            1.5 * block      cushion
     *      FLAC  44.1/16     6144 samples     139 ms
     *      FLAC  96/24       6144 samples      64 ms
     *      MP3   44.1        1728 samples      39 ms
     *      AAC   44.1        1536 samples      35 ms
     *      Opus  48           1440 samples      30 ms
     *
     * Simulated against a producer that stalls 200 ms twice a second, that
     * table is 60 spectra a second for 44.1 kHz FLAC and 38-46 for every other
     * row -- which is the report this fixes, codec for codec. [MIN_LAG_S] puts
     * a floor under it in time, so every format now gets the 140 ms that only
     * 44.1 kHz FLAC used to get by accident.
     *
     * It is also the visualiser's latency, which is why the floor is 140 ms and
     * not half a second: the output path is already a couple of hundred
     * milliseconds ahead of the speaker.
     */
    @Volatile
    private var lag = WINDOW

    private var blockEma = 0.0

    /**
     * Decoder blocks handed over so far.
     *
     * Only read by the stats line, but it is the number that matters when
     * judging this class: the previous design published exactly one spectrum
     * per [feed] call, so this counter *is* the rate it could have managed.
     */
    @Volatile
    var feedCount = 0L
        private set

    /**
     * Sample rate of the audio being fed in, as the decoder declares it.
     *
     * The reader has to walk the ring at the speed the audio is played, and
     * this is the only number that says what that is. It is not the rate the
     * UI thinks it is: the analyser is started with a hard-coded 48 kHz, while
     * the chain that feeds this tap runs before the resampler and therefore at
     * the file's own rate -- 44.1 kHz for most of a FLAC library. Pacing the
     * cursor 9% fast ran it into the write head every few frames and cost a
     * third of the spectra, measured on the tablet. So the rate arrives with
     * the audio rather than being guessed alongside it.
     */
    @Volatile
    var inputRate: Int = 48_000
        private set

    /**
     * Readers currently drawing a spectrum.
     *
     * Counted rather than set, because there are two independent kinds of
     * reader -- the app's visualisers and the home-screen widget's own loop --
     * and neither can see the other. As a plain flag the app's dispose handler
     * switched the tap off while the widget was still drawing from it, and the
     * widget's loop worked around that by re-asserting the flag on every
     * frame; when the *widget* stopped, nothing switched the tap off at all
     * and [org.voidpulse.audio.DspChain.isActive] stayed true for the life of
     * the process, so every decoded buffer kept paying for a spectrum nobody
     * was looking at.
     */
    private val readers = java.util.concurrent.atomic.AtomicInteger(0)

    /** True while anything is drawing this tap. */
    val enabled: Boolean get() = readers.get() > 0

    /** Start reading. Balance with [release]. */
    fun retain() {
        if (readers.getAndIncrement() == 0) reset()
    }

    /** Stop reading; the tap goes quiet once the last reader has let go. */
    fun release() {
        if (readers.decrementAndGet() < 0) readers.set(0)
    }

    /**
     * Feed interleaved PCM from the audio thread.
     *
     * Channels are averaged to mono: the display is a single spectrum, and
     * summing without averaging would clip the analyser on loud stereo.
     */
    fun feed(buf: FloatArray, length: Int, channels: Int, sampleRate: Int) {
        if (!enabled || channels <= 0) return
        if (sampleRate > 0 && sampleRate != inputRate) inputRate = sampleRate
        val total = written
        var w = (total % ring.size).toInt()
        var i = 0
        var n = 0L
        while (i + channels <= length) {
            var sum = 0f
            for (c in 0 until channels) sum += buf[i + c]
            ring[w] = sum / channels
            w++
            if (w == ring.size) w = 0
            n++
            i += channels
        }
        feedCount++
        if (n > 0) {
            blockEma = if (blockEma == 0.0) n.toDouble() else blockEma + (n - blockEma) * 0.05
            // Whichever is larger: one and a half decoder blocks, or the time
            // floor. The rate is the one that came in with the audio, so the
            // floor means the same number of milliseconds at 44.1 kHz as at
            // 96 kHz -- which is the whole point of it.
            val want = maxOf(blockEma * 1.5, inputRate * MIN_LAG_S)
            lag = want.toInt().coerceIn(WINDOW / 2, ring.size / 3)
        }
        // Publishes every sample written above, in one store.
        written = total + n
    }

    /**
     * The next [WINDOW] samples, or null if the cursor has nothing new to move
     * onto.
     *
     * [elapsedNanos] is the real time since the caller's last window; it is
     * converted here, against [inputRate], so the picture advances at the speed
     * the audio is actually played rather than at the speed it is decoded.
     */
    fun takeWindow(elapsedNanos: Long): FloatArray? {
        val advanceSamples = elapsedNanos * inputRate / 1_000_000_000L
        val w = written
        val lag = this.lag
        if (w < WINDOW + lag) return null

        // Stay two windows clear of the write head's wrap point: the audio
        // thread may be filling the ring while this copy runs, and a torn
        // window is a visible glitch.
        val oldest = w - ring.size + WINDOW * 2

        // ...and a little way behind the newest sample, deliberately.
        //
        // The decoder delivers a block of audio, then nothing until the next
        // one, but on average it delivers at exactly the speed the audio plays
        // -- which is also the speed this cursor walks. So the cursor needs a
        // backlog to walk through, and it has to *keep* it: the first version
        // clamped the cursor flush against the write head whenever it got
        // there, which spent the backlog and left nothing to read until the
        // next block landed. Measured on a Galaxy Tab A8 playing FLAC, that
        // cost a quarter of the frames -- 45 spectra a second against a panel
        // showing 60.
        //
        // So the cushion is established once, and a frame with nothing new in
        // it returns empty-handed rather than eating into it.
        // Where the cursor wants to be: one backlog behind the newest sample.
        val target = w - lag

        var at = readAt + advanceSamples
        // Residual trim. With the right rate this is nearly always zero; it is
        // here so that a rate that is briefly wrong -- across a track change
        // into a different one, say -- closes itself out over a tenth of a
        // second instead of parking the cursor against one end of the range.
        at += (target - at) / 8

        if (readAt == 0L || at > w || at < oldest) {
            // No cursor yet, or it has drifted out of the audio the ring still
            // holds -- ahead of the decoder, or so far behind that the window
            // would tear. Either way, take the cushion afresh rather than
            // clamping flush to one end of the range.
            at = w - lag
        }
        if (at <= readAt) return null
        readAt = at

        val end = (at % ring.size).toInt()
        val start = (end - WINDOW + ring.size) % ring.size
        if (start + WINDOW <= ring.size) {
            System.arraycopy(ring, start, window, 0, WINDOW)
        } else {
            val head = ring.size - start
            System.arraycopy(ring, start, window, 0, head)
            System.arraycopy(ring, 0, window, head, WINDOW - head)
        }
        return window
    }

    /**
     * Written/read positions, for the stats line only.
     *
     * The block size and the cushion's *duration* are in here because they are
     * the two numbers that decide whether the reader can hold 60 spectra a
     * second, and both are properties of the file being played rather than of
     * the device -- so a report of "low fps on this codec" is answerable from
     * one line of logcat instead of a rebuild.
     */
    fun debugState(): String = "lag=${written - readAt}/$lag" +
        " (${"%.0f".format(lag * 1000.0 / inputRate.coerceAtLeast(1))} ms)" +
        " block=${blockEma.toInt()} rate=$inputRate"

    fun reset() {
        written = 0L
        readAt = 0L
        java.util.Arrays.fill(ring, 0f)
    }

    private companion object {
        const val WINDOW = SpectrumMapper.FFT_BANDS * 2

        /**
         * Time floor under the cushion, in seconds.
         *
         * 140 ms, which is what 4096-frame FLAC blocks at 44.1 kHz already
         * bought -- the one configuration that held 60 spectra a second before
         * this floor existed. It is the visualiser's latency as well, so it is
         * set to what is known to work and no more.
         */
        const val MIN_LAG_S = 0.14
    }
}
