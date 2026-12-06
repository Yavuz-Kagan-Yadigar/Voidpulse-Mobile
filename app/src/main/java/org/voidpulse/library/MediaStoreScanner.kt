package org.voidpulse.library

import android.content.ContentUris
import android.content.Context
import android.database.Cursor
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Library enumeration via MediaStore.
 *
 * This replaces `scan_folder()` (library.py:572), which walked the filesystem
 * with `os.walk`. Scoped storage rules that out, and it would be wasted work
 * anyway: the system already maintains an index, so a single query returns in
 * milliseconds what a walk would take seconds to rebuild.
 *
 * Folders the user adds through SAF that MediaStore does not know about will
 * need a second, DocumentsContract-based source -- see the plan, section 4.4.
 */
class MediaStoreScanner(private val context: Context) {

    /** Extensions the desktop build accepts (`SUPPORTED_EXT`, constants.py:665). */
    private val supportedExtensions = setOf(
        "flac", "mp3", "opus", "m4a", "aac", "ogg", "wav", "wave",
        // aiff/aif are deliberately absent: Media3 has no AIFF extractor.
        // See the plan, section 3.8.
    )

    private val projection = arrayOf(
        MediaStore.Audio.Media._ID,
        MediaStore.Audio.Media.TITLE,
        MediaStore.Audio.Media.ARTIST,
        MediaStore.Audio.Media.ALBUM,
        MediaStore.Audio.Media.ALBUM_ID,
        MediaStore.Audio.Media.DURATION,
        MediaStore.Audio.Media.TRACK,
        MediaStore.Audio.Media.YEAR,
        MediaStore.Audio.Media.SIZE,
        MediaStore.Audio.Media.DATA,
        MediaStore.Audio.Media.MIME_TYPE,
        MediaStore.Audio.Media.DISPLAY_NAME,
    )

    /**
     * @param root absolute path of the user's music folder. Everything outside
     *   it is left out: `IS_MUSIC` is set on notification tones, ringtones and
     *   messenger voice notes too, so on its own it returns a library full of
     *   things nobody would call music.
     */
    suspend fun scan(root: String): List<Track> = withContext(Dispatchers.IO) {
        val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        var selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0"
        var args: Array<String>? = null
        if (root.isNotBlank()) {
            // DATA rather than RELATIVE_PATH: that column only exists from API
            // 29 and this runs from 26. It is deprecated for *writing*, which
            // is not what a filter does.
            selection += " AND ${MediaStore.Audio.Media.DATA} LIKE ?"
            args = arrayOf("${root.trimEnd('/')}/%")
        }
        val order = "${MediaStore.Audio.Media.ARTIST} COLLATE NOCASE ASC, " +
            "${MediaStore.Audio.Media.ALBUM} COLLATE NOCASE ASC, " +
            "${MediaStore.Audio.Media.TRACK} ASC"

        val out = ArrayList<Track>()
        context.contentResolver.query(collection, projection, selection, args, order)
            ?.use { c ->
                val cols = Columns(c)
                while (c.moveToNext()) readTrack(c, cols, collection)?.let(out::add)
            }
        out
    }

    companion object {
        /**
         * The filesystem path behind a SAF tree URI.
         *
         * The picker hands back `content://…/tree/primary%3AMusic`, and
         * MediaStore rows carry `/storage/emulated/0/Music/…`. The document id
         * is `volume:relative-path`, which is enough to rebuild the second from
         * the first -- "primary" being the built-in storage, anything else a
         * card mounted under its own id.
         */
        fun pathOf(treeUri: android.net.Uri): String? {
            val docId = runCatching {
                android.provider.DocumentsContract.getTreeDocumentId(treeUri)
            }.getOrNull() ?: return null
            val volume = docId.substringBefore(':')
            val relative = docId.substringAfter(':', "")
            val base =
                if (volume.equals("primary", ignoreCase = true)) {
                    android.os.Environment.getExternalStorageDirectory().absolutePath
                } else {
                    "/storage/$volume"
                }
            return if (relative.isBlank()) base else "$base/${relative.trimEnd('/')}"
        }
    }

    /**
     * Just these ids, in the order they were asked for.
     *
     * For the playback service, which restores the saved queue without the
     * library ever being scanned -- a widget tap starts it with no UI in the
     * process, and a full scan to find a dozen rows would be the wrong trade.
     */
    suspend fun byIds(ids: List<Long>): List<Track> = withContext(Dispatchers.IO) {
        if (ids.isEmpty()) return@withContext emptyList()
        val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val selection = "${MediaStore.Audio.Media._ID} IN (${ids.joinToString(",")})"
        val found = HashMap<Long, Track>(ids.size)
        context.contentResolver.query(collection, projection, selection, null, null)
            ?.use { c ->
                val cols = Columns(c)
                while (c.moveToNext()) {
                    readTrack(c, cols, collection)?.let { found[it.id] = it }
                }
            }
        // The saved order is the queue; a row that has since been deleted is
        // dropped rather than leaving a gap the player would stall on.
        ids.mapNotNull { found[it] }
    }

    /**
     * Column positions, resolved once per cursor.
     *
     * [Cursor.getColumnIndex] is a name lookup -- a linear walk of the column
     * array comparing strings -- and every field below used to do one per row.
     * At twelve columns that is twelve string comparisons times the size of the
     * library, on the thread the first screen is waiting for, to answer a
     * question that cannot change between rows.
     */
    private class Columns(c: Cursor) {
        val id = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
        val title = c.getColumnIndex(MediaStore.Audio.Media.TITLE)
        val artist = c.getColumnIndex(MediaStore.Audio.Media.ARTIST)
        val album = c.getColumnIndex(MediaStore.Audio.Media.ALBUM)
        val albumId = c.getColumnIndex(MediaStore.Audio.Media.ALBUM_ID)
        val duration = c.getColumnIndex(MediaStore.Audio.Media.DURATION)
        val track = c.getColumnIndex(MediaStore.Audio.Media.TRACK)
        val year = c.getColumnIndex(MediaStore.Audio.Media.YEAR)
        val size = c.getColumnIndex(MediaStore.Audio.Media.SIZE)
        val data = c.getColumnIndex(MediaStore.Audio.Media.DATA)
        val displayName = c.getColumnIndex(MediaStore.Audio.Media.DISPLAY_NAME)
    }

    private fun readTrack(c: Cursor, cols: Columns, collection: android.net.Uri): Track? {
        val name = c.stringOrEmpty(cols.displayName)
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext.isNotEmpty() && ext !in supportedExtensions) return null

        val id = c.getLong(cols.id)
        val path = c.stringOrEmpty(cols.data)
        return Track(
            id = id,
            uri = ContentUris.withAppendedId(collection, id),
            title = c.stringOrEmpty(cols.title).ifBlank { name },
            artist = c.stringOrEmpty(cols.artist),
            album = c.stringOrEmpty(cols.album),
            albumId = c.longOrZero(cols.albumId),
            // MediaStore reports milliseconds; the desktop model is seconds.
            duration = c.longOrZero(cols.duration) / 1000.0,
            trackNumber = c.intOrZero(cols.track),
            year = c.intOrZero(cols.year),
            sizeBytes = c.longOrZero(cols.size),
            fileType = ext.uppercase(),
            displayPath = path.ifBlank { name },
        )
    }

    private fun Cursor.stringOrEmpty(i: Int): String =
        if (i < 0 || isNull(i)) "" else getString(i) ?: ""

    private fun Cursor.longOrZero(i: Int): Long = if (i < 0 || isNull(i)) 0L else getLong(i)

    private fun Cursor.intOrZero(i: Int): Int = if (i < 0 || isNull(i)) 0 else getInt(i)
}
