package org.voidpulse.library

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.voidpulse.tags.TagIo

/**
 * Turns an "Open With" URI into a [Track].
 *
 * The desktop takes a filesystem path from argv and hands it straight to
 * `read_metadata()` (main_window.py:2245). Here the handle is a content URI
 * from another app, so the name has to be queried from the provider and the
 * tags read through the descriptor -- but the resulting record is the same
 * shape, so the rest of the app cannot tell the two apart.
 */
object OpenWith {

    /** Extensions the player can decode, kept in step with [MediaStoreScanner]. */
    private val supported = setOf("flac", "mp3", "opus", "m4a", "aac", "ogg", "wav", "wave")

    /** Why a URI was refused, so the status line can say something useful. */
    sealed interface Result {
        data class Ok(val track: Track) : Result
        data class Unsupported(val name: String, val ext: String) : Result
        data class Failed(val name: String) : Result
    }

    suspend fun resolve(context: Context, uri: Uri): Result = withContext(Dispatchers.IO) {
        val name = displayName(context, uri) ?: uri.lastPathSegment.orEmpty()
        val ext = name.substringAfterLast('.', "").lowercase()

        // An extension is only evidence when there is one. Providers that hand
        // out opaque names (`document/1234`) still carry a MIME type, so that
        // is the fallback rather than a reason to refuse the file.
        val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull().orEmpty()
        val playable = when {
            ext.isNotEmpty() -> ext in supported
            else -> mime.startsWith("audio/") || mime.endsWith("ogg")
        }
        if (!playable) return@withContext Result.Unsupported(name, ext)

        val tags = runCatching { TagIo.readTags(context, uri) }.getOrNull()
            ?: return@withContext Result.Failed(name)

        Result.Ok(
            Track(
                // Negative ids cannot collide with MediaStore's, so an opened
                // file never shadows a library entry that happens to share a row
                // id. The URI stays the real identity either way.
                id = -(uri.toString().hashCode().toLong() and 0x7fffffffL) - 1,
                uri = uri,
                title = tags.title.ifBlank { name.substringBeforeLast('.') },
                artist = tags.artist,
                album = tags.album,
                duration = tags.lengthMs / 1000.0,
                sampleRate = tags.sampleRate,
                fileType = ext.uppercase().ifEmpty { mime.substringAfterLast('/').uppercase() },
                trackNumber = tags.track,
                year = tags.year,
                displayPath = name,
                rgTrackGainDb = tags.replayGainTrackDb ?: 0.0,
            )
        )
    }

    private fun displayName(context: Context, uri: Uri): String? {
        if (uri.scheme == ContentResolver.SCHEME_FILE) return uri.lastPathSegment
        return runCatching {
            context.contentResolver.query(
                uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null,
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()
    }
}
