package org.voidpulse.library

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * What the last folder scan read out of each file.
 *
 * MediaStore answers a whole library in milliseconds; a SAF tree does not. Its
 * listing is cheap, but every file the system has never indexed has to be
 * opened and parsed with TagLib to get a title, and that is 59 ms a file
 * measured on the test tablet -- 13.3 seconds of a 14-second cold start for a
 * 252-file card, *every single launch*, re-deriving answers that had not
 * changed since the last one.
 *
 * So they are kept. The key is the SAF document id, which is stable for as
 * long as the file stays where it is, and the size is stored with it as the
 * validity check: a file whose length changed has been rewritten and is read
 * again. Anything else -- a new file, a moved one, a card that was reformatted
 * -- simply misses and is read once.
 *
 * Deliberately a plain JSON file rather than DataStore or a database: it is
 * written once per scan, read once per scan, and never observed.
 */
internal object FolderTagCache {

    private const val FILE = "folder-tags.json"
    private const val TAG = "VoidPulseScan"

    /** One file's remembered tags. Size is the validity check, not a field. */
    class Entry(
        val size: Long,
        val title: String,
        val artist: String,
        val album: String,
        val lengthMs: Long,
        val sampleRate: Int,
        val bitDepth: Int,
        val trackNumber: Int,
        val year: Int,
        val replayGainDb: Double,
    )

    /**
     * The whole cache, mutated in place by a scan and written back once.
     *
     * Not thread-safe by itself; the scan hands it to its workers behind a
     * lock, which is cheap next to the read it is protecting.
     */
    class Store(private val entries: MutableMap<String, Entry>) {

        @Volatile
        var dirty = false
            private set

        fun get(docId: String, size: Long): Entry? =
            entries[docId]?.takeIf { it.size == size }

        @Synchronized
        fun put(docId: String, entry: Entry) {
            entries[docId] = entry
            dirty = true
        }

        @Synchronized
        fun forget(docId: String) {
            if (entries.remove(docId) != null) dirty = true
        }

        /**
         * Drop entries for files the scan no longer saw.
         *
         * Without it a card that is reorganised now and then grows a cache of
         * documents that no longer exist, and it is only ever written, never
         * read.
         */
        @Synchronized
        fun retainOnly(treeDocId: String, seen: Set<String>) {
            // Only this tree's entries: the cache is shared by every folder, and
            // dropping everything unseen wiped the other folders on each scan,
            // so every launch re-read every file.
            val prefix = treeDocId.trimEnd('/') + "/"
            val gone = entries.keys.filter { it.startsWith(prefix) && it !in seen }
            if (gone.isEmpty()) return
            gone.forEach { entries.remove(it) }
            dirty = true
        }

        @Synchronized
        fun toJson(): String {
            val root = JSONObject()
            entries.forEach { (docId, e) ->
                root.put(
                    docId,
                    JSONObject()
                        .put("s", e.size)
                        .put("t", e.title)
                        .put("a", e.artist)
                        .put("b", e.album)
                        .put("d", e.lengthMs)
                        .put("r", e.sampleRate)
                        .put("p", e.bitDepth)
                        .put("n", e.trackNumber)
                        .put("y", e.year)
                        .put("g", e.replayGainDb)
                )
            }
            return root.toString()
        }
    }

    private fun file(context: Context) = File(context.filesDir, FILE)

    fun load(context: Context): Store {
        val entries = HashMap<String, Entry>()
        runCatching {
            val f = file(context)
            if (!f.exists()) return@runCatching
            val root = JSONObject(f.readText())
            val keys = root.keys()
            while (keys.hasNext()) {
                val docId = keys.next()
                val o = root.optJSONObject(docId) ?: continue
                entries[docId] = Entry(
                    size = o.optLong("s", -1),
                    title = o.optString("t"),
                    artist = o.optString("a"),
                    album = o.optString("b"),
                    lengthMs = o.optLong("d", 0),
                    sampleRate = o.optInt("r", 0),
                    bitDepth = o.optInt("p", 0),
                    trackNumber = o.optInt("n", 0),
                    year = o.optInt("y", 0),
                    replayGainDb = o.optDouble("g", 0.0),
                )
            }
        }.onFailure { Log.w(TAG, "tag cache unreadable, starting empty: ${it.message}") }
        return Store(entries)
    }

    fun save(context: Context, store: Store) {
        if (!store.dirty) return
        runCatching { file(context).writeText(store.toJson()) }
            .onFailure { Log.w(TAG, "tag cache not written: ${it.message}") }
    }

    /**
     * Forget one file, because something rewrote its tags.
     *
     * The cache's whole premise is that a file's tags do not change behind our
     * back -- so when *we* change them, it has to be told, or the next launch
     * would put the old title back.
     */
    fun forget(context: Context, docId: String) {
        val store = load(context)
        store.forget(docId)
        save(context, store)
    }

    /** The same, for a caller that has the file's URI rather than its id. */
    fun forget(context: Context, uri: android.net.Uri) {
        val docId = runCatching {
            android.provider.DocumentsContract.getDocumentId(uri)
        }.getOrNull() ?: return
        forget(context, docId)
    }

    /** Drop everything, for a batch that rewrote tags across the library. */
    fun clear(context: Context) {
        runCatching { file(context).delete() }
    }
}
