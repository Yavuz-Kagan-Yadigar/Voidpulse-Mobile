package org.voidpulse.library

import android.content.Context
import android.net.Uri
import java.io.BufferedReader

/**
 * M3U/M3U8 reading and writing, ported from `library.py`'s `parse_m3u` and the
 * writer in `_save_config`.
 *
 * The desktop resolves relative entries against the playlist's own directory
 * and keeps absolute paths as they are. A `content://` URI has neither a
 * directory nor a path, so matching is done against the library index by
 * filename instead -- an M3U written on a desktop still finds its tracks here,
 * which a literal path comparison never would.
 */
object M3u {

    /** Resolve the entries in [uri] against [library]. */
    fun import(context: Context, uri: Uri, library: List<Track>): List<Track> {
        val names = readEntries(context, uri)
        if (names.isEmpty()) return emptyList()

        // Index by basename, lowercased: the same track on two machines shares
        // a filename far more reliably than it shares a path.
        val byName = library.groupBy { it.displayPath.substringAfterLast('/').lowercase() }
        val byTitle = library.groupBy { it.title.lowercase() }

        return names.mapNotNull { entry ->
            val base = entry.substringAfterLast('/').substringAfterLast('\\').lowercase()
            byName[base]?.firstOrNull()
                ?: byTitle[base.substringBeforeLast('.')]?.firstOrNull()
        }.distinctBy { it.id }
    }

    private fun readEntries(context: Context, uri: Uri): List<String> = runCatching {
        context.contentResolver.openInputStream(uri)?.use { stream ->
            stream.bufferedReader().useLines { lines ->
                lines.map(String::trim)
                    .filter { it.isNotEmpty() && !it.startsWith("#") }
                    .toList()
            }
        }.orEmpty()
    }.getOrDefault(emptyList())

    /**
     * Write [tracks] as extended M3U.
     *
     * `#EXTINF` carries duration and "artist - title" exactly as the desktop
     * writes it, so a playlist exported here opens correctly there.
     */
    fun export(context: Context, uri: Uri, tracks: List<Track>): Boolean = runCatching {
        context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
            out.bufferedWriter().use { w ->
                w.appendLine("#EXTM3U")
                tracks.forEach { t ->
                    w.appendLine("#EXTINF:${t.duration.toInt()},${t.artist} - ${t.title}")
                    w.appendLine(t.displayPath)
                }
            }
        } != null
    }.getOrDefault(false)
}
