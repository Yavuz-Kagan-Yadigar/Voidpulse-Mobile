package org.voidpulse.library

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.ui.platform.LocalContext
import org.voidpulse.tags.TagIo

/** Sample rate and bit depth, the two list columns MediaStore does not carry. */
data class AudioProps(val sampleRate: Int, val bitDepth: Int) {

    /** `44.1 kHz` / `48 kHz` -- `sr_str()` (cover_art.py:58), trailing .0 dropped. */
    fun sampleRateString(): String {
        if (sampleRate <= 0) return ""
        val k = sampleRate / 1000.0
        return if (k % 1.0 != 0.0) "%.1f kHz".format(k) else "${k.toInt()} kHz"
    }

    /** `16-bit`, empty for lossy formats -- `bd_str()` (cover_art.py:63). */
    fun bitDepthString(): String = if (bitDepth > 0) "$bitDepth-bit" else ""

    companion object {
        val Unknown = AudioProps(0, 0)
    }
}

/**
 * Everything read so far, and the one thread that reads it.
 *
 * The desktop gets both fields for free: `read_metadata()` opens every file
 * with mutagen during the scan, which is also why its scan takes seconds. This
 * port scans through MediaStore instead -- milliseconds for a whole library,
 * but MediaStore has no column for either field, so they are read per file,
 * lazily, and remembered here.
 *
 * Two things about *how* they are read, both measured rather than assumed:
 *
 *  - **One reader thread, not `Dispatchers.IO`.** A fling brings forty new rows
 *    on screen at once; on IO's pool that became forty concurrent SAF opens and
 *    TagLib parses, and the frame time went from 19 ms to 200 ms. The column is
 *    worth a row of text, not the scroll.
 *  - **Newest request first.** Rows flung past no longer matter, so visible
 *    rows are taken from the tail of the queue while a bulk [prefetch] queues
 *    at the head -- what the user is looking at now always wins.
 *
 * Process-wide rather than per-composition because the view model outlives any
 * one screen: the library's sort reads these too (see [sampleRateOf]), and two
 * caches would each pay for the same TagLib open.
 */
object AudioPropsIndex {

    private val known = java.util.concurrent.ConcurrentHashMap<Long, AudioProps>()
    private val requested = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()

    /** Pending reads. Taken from the tail: what is on screen now wins. */
    private val pending = java.util.concurrent.LinkedBlockingDeque<Pair<Context, Track>>()

    /**
     * Bumped once per read that lands.
     *
     * A `StateFlow` rather than Compose state because the view model observes
     * it as well as the drawing code; [AudioPropsCache] mirrors it into a
     * Compose state for the canvas.
     */
    val revision = kotlinx.coroutines.flow.MutableStateFlow(0)

    private val reader = Thread({
        // Nice-but-schedulable rather than the background cgroup: a thread in
        // the background group can be starved for hundreds of milliseconds,
        // and this one is on the path to a visible cell.
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_LESS_FAVORABLE)
        while (true) {
            // Nothing left to read: hand the batched disk writes over before
            // going to sleep, so the answers are on disk by the time anything
            // could restart the process.
            if (pending.isEmpty()) PropsDisk.flush()
            val (context, track) =
                try { pending.takeLast() } catch (_: InterruptedException) { break }
            if (known.containsKey(track.id)) continue
            val props = PropsDisk.get(context, track.id) ?: run {
                val info = runCatching { TagIo.readTags(context, track.uri) }.getOrNull()
                AudioProps(info?.sampleRate ?: 0, info?.bitsPerSample ?: 0).also {
                    // A file with no readable properties is not written out:
                    // it is more likely a read that failed than a truth worth
                    // remembering.
                    if (it.sampleRate > 0) PropsDisk.put(context, track.id, it)
                }
            }
            put(track.id, props)
        }
    }, "voidpulse-props").apply { isDaemon = true; start() }

    operator fun get(trackId: Long): AudioProps? = known[trackId]

    fun contains(trackId: Long): Boolean = known.containsKey(trackId)

    fun put(trackId: Long, props: AudioProps) {
        known[trackId] = props
        revision.value++
    }

    /** Read [track] soon, because a row for it is on screen right now. */
    fun request(context: Context, track: Track) {
        if (!claim(track)) return
        pending.putLast(context.applicationContext to track)
    }

    /**
     * Read all of [tracks] eventually, behind anything on screen.
     *
     * For the library sort: ordering by sample rate can only be right once
     * every row's rate is known, and waiting for the user to scroll past each
     * one would re-sort the list under them a hundred times over.
     */
    fun prefetch(context: Context, tracks: List<Track>) {
        for (track in tracks) {
            if (!claim(track)) continue
            pending.putFirst(context.applicationContext to track)
        }
    }

    /**
     * Take responsibility for [track], or report that there is nothing to do.
     *
     * An answer the scan already carried is filled in here rather than
     * queued; everything else goes to the reader, including the questions the
     * disk tier can answer -- see below for why that is not done here.
     */
    private fun claim(track: Track): Boolean {
        if (known.containsKey(track.id) || !requested.add(track.id)) return false
        if (track.sampleRate > 0) {
            put(track.id, AudioProps(track.sampleRate, track.bitDepth))
            return false
        }
        // The disk tier is deliberately *not* consulted here. [request] is
        // called from inside the list's draw, once per row that has no answer
        // yet, and the first call to it opens the SharedPreferences file --
        // a synchronous parse of every track this library has ever read,
        // on the frame's own thread. The reader thread checks the same tier
        // before it opens a file ([reader]), so the answer is found in exactly
        // the same place; queuing one entry is all this costs instead.
        return true
    }

    /**
     * The rate to sort [track] by: what the scan knew, or what has been read
     * since. Zero still means "not known yet", which sorts as the desktop's
     * empty cell does -- first ascending, last descending.
     */
    fun sampleRateOf(track: Track): Int =
        if (track.sampleRate > 0) track.sampleRate else known[track.id]?.sampleRate ?: 0

    fun bitDepthOf(track: Track): Int =
        if (track.bitDepth > 0) track.bitDepth else known[track.id]?.bitDepth ?: 0
}

/**
 * Sample rate and bit depth, remembered between launches.
 *
 * Each of these costs a SAF open and a TagLib parse, and the index above only
 * ever lives as long as the process -- so every cold start read the tags of
 * every visible row again, and the two columns filled in over a second or two
 * each time. They are properties of the file, so the answer keeps: what
 * invalidates it is a new file, which arrives with a new MediaStore id.
 */
private object PropsDisk {

    private const val PREFS = "voidpulse_props"

    /**
     * Entries batched into one write.
     *
     * `apply()` per entry is not a cheap write: SharedPreferences serialises
     * the *entire* map to XML each time, and this map grows to one entry per
     * track in the library. Sorting a five-thousand-track library by sample
     * rate therefore queued five thousand rewrites of a file that was getting
     * longer with every one of them -- hundreds of megabytes written for
     * twenty kilobytes of answers. Batched, that is one write per sixty-odd
     * tracks, and one more when the reader runs out of work.
     */
    private const val FLUSH_EVERY = 64

    @Volatile
    private var prefs: android.content.SharedPreferences? = null

    /** Both fields below are the reader thread's alone; see [AudioPropsIndex]. */
    private var editor: android.content.SharedPreferences.Editor? = null
    private var batched = 0

    private fun prefs(context: Context): android.content.SharedPreferences =
        prefs ?: synchronized(this) {
            prefs ?: context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE).also { prefs = it }
        }

    fun get(context: Context, id: Long): AudioProps? {
        val raw = runCatching { prefs(context).getString(id.toString(), null) }.getOrNull()
            ?: return null
        val parts = raw.split(':')
        if (parts.size != 2) return null
        val rate = parts[0].toIntOrNull() ?: return null
        val depth = parts[1].toIntOrNull() ?: return null
        return AudioProps(rate, depth)
    }

    fun put(context: Context, id: Long, props: AudioProps) {
        runCatching {
            val e = editor ?: prefs(context).edit().also { editor = it }
            e.putString(id.toString(), "${props.sampleRate}:${props.bitDepth}")
            if (++batched >= FLUSH_EVERY) flush()
        }
    }

    /**
     * Hand the batch over. `apply()`, from the reader thread: this is a cache,
     * and a write that lands a moment later costs nothing.
     */
    fun flush() {
        val e = editor ?: return
        editor = null
        batched = 0
        runCatching { e.apply() }
    }
}

/**
 * The drawing side's view of [AudioPropsIndex].
 *
 * The canvas-drawn list and gallery have no per-row state to update, so they
 * read [version] inside the draw instead: one write per read that lands, and
 * the frame that follows picks the answers up through [peek].
 */
class AudioPropsCache(private val context: Context, scope: kotlinx.coroutines.CoroutineScope) {

    val version = androidx.compose.runtime.mutableIntStateOf(0)

    init {
        scope.launch {
            AudioPropsIndex.revision.collect { version.intValue = it }
        }
    }

    /** What is already known for [trackId], without reading anything. */
    fun peek(trackId: Long): AudioProps? = AudioPropsIndex[trackId]

    /** Ask for [track]'s properties because a row for it is being drawn. */
    fun request(track: Track) = AudioPropsIndex.request(context, track)
}

/** One handle per composition; the index behind it is the process's. */
@Composable
fun rememberAudioPropsCache(): AudioPropsCache {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    return remember(context, scope) { AudioPropsCache(context, scope) }
}
