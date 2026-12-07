package org.voidpulse.library

import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.voidpulse.tags.TagIo

/**
 * Recursive scan of a user-picked folder, the Android form of `scan_folder()`
 * (library.py:572).
 *
 * The desktop walks the directory with `os.walk` and reads every file's tags
 * with mutagen. Scoped storage rules out the walk, but SAF's
 * `buildChildDocumentsUsingTree` gives the same thing over a tree the user has
 * granted: a listing that recurses into subdirectories.
 *
 * Files the system already indexed keep their MediaStore identity -- matched
 * on display name and size -- so a folder playlist and the library agree on
 * what a track *is*, and covers and playlists built elsewhere still point at
 * the same rows. Only what MediaStore has never seen gets read from the file
 * and given a synthetic id.
 *
 * **Reading those files is the whole cost of a scan**, and it is paid twice
 * over unless something is done about it: 59 ms a file on the test tablet, so
 * 13.3 seconds of a 14-second cold start for a 252-file card. Two things
 * address that, in this order:
 *
 *  - [FolderTagCache] remembers what each file said last time, so a launch
 *    that finds the card unchanged reads nothing at all and the scan is just
 *    the directory listing.
 *  - What genuinely has to be read is read on [READERS] threads rather than
 *    one. These are SAF opens waiting on a slow card as much as they are
 *    parsing, so they overlap well.
 */
class FolderScanner(private val context: Context) {

    /** Extensions the desktop build accepts (`SUPPORTED_EXT`, constants.py:665). */
    private val supported = setOf("flac", "mp3", "opus", "m4a", "aac", "ogg", "wav", "wave")

    data class Result(
        /** Folder name, which becomes the playlist label -- as `ScanThread` does. */
        val label: String,
        /** Every track in the folder, in the order found. */
        val tracks: List<Track>,
        /** The subset that MediaStore did not already know about. */
        val newTracks: List<Track>,
    )

    /** One audio file the listing turned up, before anything has been read. */
    private class Entry(
        val docId: String,
        val uri: Uri,
        val name: String,
        val ext: String,
        val size: Long,
    )

    /** @param known the current library, used to keep identities stable. */
    suspend fun scan(treeUri: Uri, known: List<Track>): Result = scan(treeUri) { known }

    /**
     * @param known the current library, awaited only once the listing is done.
     *
     * Lazily, because the two are independent: the MediaStore query that
     * produces it and the SAF listing below are both provider round-trips of
     * several hundred milliseconds, and running them one after the other made
     * the scan the sum of the two rather than the longer of them.
     */
    suspend fun scan(
        treeUri: Uri,
        known: suspend () -> List<Track>,
    ): Result = withContext(Dispatchers.IO) {
        val docId = DocumentsContract.getTreeDocumentId(treeUri)
        val label = displayNameOf(treeUri, docId) ?: treeUri.lastPathSegment
            ?.substringAfterLast('/')?.substringAfterLast(':') ?: "Folder"

        val started = android.os.SystemClock.elapsedRealtime()
        val entries = ArrayList<Entry>()
        walk(treeUri, docId, entries, depth = 0)
        val listedMs = android.os.SystemClock.elapsedRealtime() - started

        // Name plus size is the cheap join that survives a content:// URI
        // having nothing to do with a path. Two files sharing both are the
        // same recording for these purposes.
        val library = known()
        val byNameSize = HashMap<String, Track>(library.size * 2)
        for (t in library) {
            byNameSize["${t.displayPath.substringAfterLast('/')}:${t.sizeBytes}"] = t
        }

        val cache = FolderTagCache.load(context)
        // Slot per entry, filled either from what is already known or by a
        // reader below; the order of the listing is the order of the result.
        val resolved = arrayOfNulls<Track>(entries.size)
        val toRead = ArrayList<Int>()
        for (i in entries.indices) {
            val e = entries[i]
            val existing = byNameSize["${e.name}:${e.size}"]
            if (existing != null) {
                resolved[i] = existing
                continue
            }
            val cached = cache.get(e.docId, e.size)
            if (cached != null) resolved[i] = trackOf(e, cached) else toRead += i
        }

        if (toRead.isNotEmpty()) readInto(entries, toRead, resolved, cache)
        cache.retainOnly(docId, entries.mapTo(HashSet(entries.size)) { it.docId })
        FolderTagCache.save(context, cache)

        val found = ArrayList<Track>(entries.size)
        val fresh = ArrayList<Track>()
        for (i in entries.indices) {
            val track = resolved[i] ?: continue
            found += track
            // "New" means MediaStore has never seen it, cached or not: those
            // are the tracks the library has to carry itself.
            if (byNameSize["${entries[i].name}:${entries[i].size}"] == null) fresh += track
        }
        Log.i(
            TAG,
            "scanned \"$label\" in ${android.os.SystemClock.elapsedRealtime() - started} ms:" +
                " ${found.size} files (listed in $listedMs ms," +
                " ${toRead.size} read from disk, ${found.size - toRead.size} already known)",
        )
        Result(label, found, fresh)
    }

    /**
     * Read the files nothing could answer for, [READERS] at a time.
     *
     * Results go straight into their slots, so nothing has to be merged back
     * in order afterwards.
     */
    private suspend fun readInto(
        entries: List<Entry>,
        indices: List<Int>,
        resolved: Array<Track?>,
        cache: FolderTagCache.Store,
    ) = coroutineScope {
        val next = java.util.concurrent.atomic.AtomicInteger(0)
        (0 until minOf(READERS, indices.size)).map {
            async(Dispatchers.IO) {
                while (true) {
                    val at = next.getAndIncrement()
                    if (at >= indices.size) return@async
                    val i = indices[at]
                    val e = entries[i]
                    val tags = runCatching { TagIo.readTags(context, e.uri) }.getOrNull()
                    if (tags == null) {
                        Log.w(TAG, "no tags readable: ${e.name}")
                        // Still cached, and still a track: an unreadable file
                        // is a fact about the file, not a reason to open it
                        // again on every launch for the same answer.
                    }
                    val entry = FolderTagCache.Entry(
                        size = e.size,
                        title = tags?.title?.ifBlank { null } ?: e.name.substringBeforeLast('.'),
                        artist = tags?.artist.orEmpty(),
                        album = tags?.album.orEmpty(),
                        lengthMs = tags?.lengthMs ?: 0L,
                        sampleRate = tags?.sampleRate ?: 0,
                        bitDepth = tags?.bitsPerSample ?: 0,
                        trackNumber = tags?.track ?: 0,
                        year = tags?.year ?: 0,
                        replayGainDb = tags?.replayGainTrackDb ?: 0.0,
                    )
                    cache.put(e.docId, entry)
                    resolved[i] = trackOf(e, entry)
                }
            }
        }.awaitAll()
    }

    private fun walk(
        treeUri: Uri,
        parentId: String,
        out: MutableList<Entry>,
        depth: Int,
    ) {
        // Deep enough for any real music library; the bound is here so a
        // symlink loop in a provider cannot spin forever.
        if (depth > 12) return
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        val cursor: Cursor = runCatching {
            context.contentResolver.query(children, projection, null, null, null)
        }.getOrNull() ?: return

        // Subdirectories are collected first and recursed into after the
        // cursor is closed: providers are allowed to cap how many cursors an
        // app holds open at once, and a deep tree would otherwise hold one per
        // level.
        val subdirs = ArrayList<String>()
        cursor.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0) ?: continue
                val name = c.getString(1) ?: continue
                val mime = c.getString(2) ?: ""
                val size = if (c.isNull(3)) 0L else c.getLong(3)
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    subdirs += id
                    continue
                }
                val ext = name.substringAfterLast('.', "").lowercase()
                if (ext !in supported) continue
                out += Entry(id, DocumentsContract.buildDocumentUriUsingTree(treeUri, id),
                    name, ext, size)
            }
        }
        for (id in subdirs) walk(treeUri, id, out, depth + 1)
    }

    /** A track MediaStore has never indexed, from whatever the file said. */
    private fun trackOf(e: Entry, tags: FolderTagCache.Entry): Track = Track(
        // Negative, so a synthetic id can never collide with a MediaStore
        // row id -- the same convention OpenWith uses.
        id = -(e.uri.toString().hashCode().toLong() and 0x7fffffffL) - 1,
        uri = e.uri,
        title = tags.title,
        artist = tags.artist,
        album = tags.album,
        duration = tags.lengthMs / 1000.0,
        sampleRate = tags.sampleRate,
        bitDepth = tags.bitDepth,
        fileType = e.ext.uppercase(),
        trackNumber = tags.trackNumber,
        year = tags.year,
        displayPath = e.name,
        sizeBytes = e.size,
        rgTrackGainDb = tags.replayGainDb,
    )

    private fun displayNameOf(treeUri: Uri, docId: String): String? = runCatching {
        val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        context.contentResolver.query(
            uri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null,
        )?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()

    private companion object {
        const val TAG = "VoidPulseScan"

        /**
         * Files read at once on a first run.
         *
         * These threads spend most of their time waiting on a card, not on the
         * CPU, so more of them than cores still helps -- but a SAF provider
         * answers through one binder thread pool, and past a handful the
         * queueing moves rather than shrinks.
         */
        const val READERS = 6
    }
}
