package org.voidpulse.library

import android.content.Context
import android.net.Uri
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * The library as it stood after the last scan, so a launch can show it without
 * scanning again. A rescan happens only when the user asks for one (Refresh),
 * when the music folder changes, or when there is no cache yet.
 *
 * ponytail: files added or deleted by other apps show up only after Refresh;
 * compare MediaStore.getGeneration() on launch if that ever matters.
 */
object LibraryCache {
    private const val FILE = "library.json"

    private fun file(context: Context) = File(context.filesDir, FILE)

    /** The cached tracks, or null if there is none for [root]. */
    fun load(context: Context, root: String): List<Track>? = runCatching {
        val f = file(context)
        if (!f.exists()) return null
        val o = JSONObject(f.readText())
        if (o.optString("root") != root) return null
        val arr = o.getJSONArray("tracks")
        List(arr.length()) { i ->
            val t = arr.getJSONObject(i)
            Track(
                id = t.getLong("id"),
                uri = Uri.parse(t.getString("u")),
                title = t.optString("t"),
                artist = t.optString("a"),
                album = t.optString("b"),
                duration = t.optDouble("d", 0.0),
                sampleRate = t.optInt("r"),
                bitDepth = t.optInt("p"),
                fileType = t.optString("f"),
                albumId = t.optLong("al"),
                trackNumber = t.optInt("n"),
                year = t.optInt("y"),
                displayPath = t.optString("path"),
                sizeBytes = t.optLong("s"),
                rgTrackGainDb = t.optDouble("g", 0.0),
            )
        }.takeIf { it.isNotEmpty() }
    }.onFailure { Log.w("VoidPulseScan", "library cache unreadable: ${it.message}") }.getOrNull()

    fun save(context: Context, root: String, tracks: List<Track>) {
        val arr = JSONArray()
        for (t in tracks) {
            arr.put(
                JSONObject()
                    .put("id", t.id).put("u", t.uri.toString())
                    .put("t", t.title).put("a", t.artist).put("b", t.album)
                    .put("d", t.duration).put("r", t.sampleRate).put("p", t.bitDepth)
                    .put("f", t.fileType).put("al", t.albumId).put("n", t.trackNumber)
                    .put("y", t.year).put("path", t.displayPath).put("s", t.sizeBytes)
                    .put("g", t.rgTrackGainDb)
            )
        }
        val json = JSONObject().put("root", root).put("tracks", arr).toString()
        // Write-then-rename, so a kill mid-write leaves the old cache intact.
        runCatching {
            val tmp = File(context.filesDir, "$FILE.tmp")
            tmp.writeText(json)
            tmp.renameTo(file(context))
        }.onFailure { Log.w("VoidPulseScan", "library cache not saved: ${it.message}") }
    }
}
