package org.voidpulse.tags

import android.app.RecoverableSecurityException
import android.content.ContentResolver
import android.content.Context
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log

/** Tags and audio properties as TagLib sees them. */
data class TagInfo(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val comment: String = "",
    val genre: String = "",
    val year: Int = 0,
    val track: Int = 0,
    val lengthMs: Long = 0,
    val bitrate: Int = 0,
    val sampleRate: Int = 0,
    val channels: Int = 0,
    /** 0 for lossy formats, which have no bit depth. */
    val bitsPerSample: Int = 0,
    val replayGainTrackDb: Double? = null,
    val replayGainAlbumDb: Double? = null,
    val hasPicture: Boolean = false,
)

/**
 * The outcome of a write.
 *
 * [NeedsPermission] is not a failure: on Android 11+ writing to media the app
 * does not own throws until the user grants access for those specific files.
 * The caller is expected to launch the returned sender and retry, which is why
 * this is a distinct case rather than folded into [Failed].
 */
sealed interface WriteResult {
    data object Success : WriteResult
    data class NeedsPermission(val request: IntentSender) : WriteResult
    data class Failed(val reason: String) : WriteResult
}

/**
 * Tag read/write for `content://` URIs.
 *
 * Replaces the desktop build's mutagen calls (metadata_online.py:222-389),
 * which write in place to absolute paths -- something scoped storage does not
 * allow. TagLib works from a file descriptor, so SAF's ParcelFileDescriptor
 * plugs straight in and no path is ever needed.
 */
object TagIo {

    private val nativeReady: Boolean by lazy {
        runCatching { System.loadLibrary("voidpulse_audio") }
            .onFailure { Log.w(TAG, "tag native library unavailable: ${it.message}") }
            .isSuccess
    }

    private external fun nativeReadTags(fd: Int): String
    private external fun nativeWriteTags(
        fd: Int, title: String?, artist: String?, album: String?, genre: String?,
        year: Int, track: Int,
    ): Boolean
    private external fun nativeEmbedCover(fd: Int, data: ByteArray?, mimeType: String): Boolean
    private external fun nativeEmbedLyrics(fd: Int, lyrics: String): Boolean
    private external fun nativeReadLyrics(fd: Int): String
    private external fun nativeWriteReplayGain(
        fd: Int, gain: String, peak: String, reference: String,
    ): Boolean

    fun readTags(context: Context, uri: Uri): TagInfo? {
        if (!nativeReady) return null
        return withFd(context, uri, "r") { fd -> parse(nativeReadTags(fd)) }
            .let { if (it is FdResult.Ok) it.value else null }
    }

    /**
     * Write ReplayGain tags measured by [org.voidpulse.audio.LoudnessAnalyzer].
     *
     * Same permission dance as the other writers: on Android 11+ media the app
     * does not own needs the user's consent, which is why this can come back
     * [WriteResult.NeedsPermission].
     */
    fun writeReplayGain(
        context: Context,
        uri: Uri,
        gainDb: Double,
        peak: Double,
    ): WriteResult = write(context, uri) { fd ->
        nativeWriteReplayGain(
            fd,
            "%.2f dB".format(java.util.Locale.US, gainDb),
            "%.6f".format(java.util.Locale.US, peak),
            "-18.00 LUFS",
        )
    }

    /** Embedded lyrics, or null when the file carries none. */
    fun readLyrics(context: Context, uri: Uri): String? {
        if (!nativeReady) return null
        val r = withFd(context, uri, "r") { fd -> nativeReadLyrics(fd) }
        return (r as? FdResult.Ok)?.value?.takeIf { it.isNotBlank() }
    }

    /** Null fields are left untouched; empty strings clear them. */
    fun writeTags(
        context: Context,
        uri: Uri,
        title: String? = null,
        artist: String? = null,
        album: String? = null,
        genre: String? = null,
        year: Int = -1,
        track: Int = -1,
    ): WriteResult = write(context, uri) { fd ->
        nativeWriteTags(fd, title, artist, album, genre, year, track)
    }

    /** Pass null [data] to strip existing artwork. */
    fun embedCover(
        context: Context,
        uri: Uri,
        data: ByteArray?,
        mimeType: String = "image/jpeg",
    ): WriteResult = write(context, uri) { fd -> nativeEmbedCover(fd, data, mimeType) }

    fun embedLyrics(context: Context, uri: Uri, lyrics: String): WriteResult =
        write(context, uri) { fd -> nativeEmbedLyrics(fd, lyrics) }

    /**
     * Ask the user for write access to [uris] in one dialog.
     *
     * Batch work is the whole point: the desktop build fires cover, tag and
     * lyrics writes across a whole library, and asking per file would be
     * unusable. `createWriteRequest` takes a collection for exactly this.
     *
     * **Only MediaStore items may be in that collection.** The platform throws
     *
     *     IllegalArgumentException: All requested items must be referenced by
     *     specific ID
     *
     * on anything else, and it throws it from the click handler, so it took the
     * app down. A library scanned out of a SAF folder is full of
     * `document/...` URIs -- files MediaStore never indexed -- and every one of
     * them hit that: opening the tag editor, the lyrics editor or the rename
     * dialog on such a track crashed, as did any batch fetch over a library
     * containing one.
     *
     * Those documents do not need this dialog at all: the persisted tree grant
     * the folder was added with already covers writing to them. So they are
     * left out of the ask rather than allowed to break it, and a request that
     * still fails degrades to "no dialog" -- the write itself then reports
     * [WriteResult.NeedsPermission] rather than the whole screen refusing to
     * open.
     */
    fun requestWriteAccess(context: Context, uris: Collection<Uri>): IntentSender? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val media = uris.filter(::isMediaStoreItem)
        if (media.isEmpty()) return null
        return runCatching {
            MediaStore.createWriteRequest(context.contentResolver, media).intentSender
        }.onFailure {
            Log.w(TAG, "createWriteRequest refused ${media.size} item(s): ${it.message}")
        }.getOrNull()
    }

    /** A `content://media/...` row with an id on the end, which is all the ask takes. */
    private fun isMediaStoreItem(uri: Uri): Boolean =
        uri.authority == MediaStore.AUTHORITY &&
            runCatching { android.content.ContentUris.parseId(uri) }.getOrNull() != null

    private inline fun write(
        context: Context,
        uri: Uri,
        crossinline body: (Int) -> Boolean,
    ): WriteResult {
        if (!nativeReady) return WriteResult.Failed("native library missing")
        return when (val r = withFd(context, uri, "rw") { fd -> body(fd) }) {
            is FdResult.Ok ->
                if (r.value) WriteResult.Success else WriteResult.Failed("TagLib refused the save")
            is FdResult.NeedsPermission -> WriteResult.NeedsPermission(r.request)
            is FdResult.Error -> WriteResult.Failed(r.reason)
        }
    }

    private sealed interface FdResult<out T> {
        data class Ok<T>(val value: T) : FdResult<T>
        data class NeedsPermission(val request: IntentSender) : FdResult<Nothing>
        data class Error(val reason: String) : FdResult<Nothing>
    }

    /**
     * Open [uri] and hand the raw descriptor to [body].
     *
     * The fd is detached deliberately: TagLib's FileStream closes the
     * descriptor in its destructor, so ownership has to move across the JNI
     * boundary. Closing the ParcelFileDescriptor here as well would be a
     * double close.
     */
    private inline fun <T> withFd(
        context: Context,
        uri: Uri,
        mode: String,
        crossinline body: (Int) -> T,
    ): FdResult<T> {
        val resolver: ContentResolver = context.contentResolver
        return try {
            val pfd = resolver.openFileDescriptor(uri, mode)
                ?: return FdResult.Error("could not open $uri")
            val fd = pfd.detachFd()
            FdResult.Ok(body(fd))
        } catch (e: SecurityException) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                e is RecoverableSecurityException
            ) {
                FdResult.NeedsPermission(e.userAction.actionIntent.intentSender)
            } else {
                FdResult.Error("permission denied: ${e.message}")
            }
        } catch (e: Exception) {
            FdResult.Error(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun parse(raw: String): TagInfo? {
        val f = HashMap<String, String>()
        var key = StringBuilder()
        var value = StringBuilder()
        var inValue = false
        var escaped = false
        for (c in raw) {
            when {
                escaped -> {
                    (if (inValue) value else key).append(if (c == 'n') '\n' else c)
                    escaped = false
                }
                c == '\\' -> escaped = true
                c == '=' && !inValue -> inValue = true
                c == ';' -> {
                    if (key.isNotEmpty()) f[key.toString()] = value.toString()
                    key = StringBuilder(); value = StringBuilder(); inValue = false
                }
                else -> (if (inValue) value else key).append(c)
            }
        }
        if (key.isNotEmpty()) f[key.toString()] = value.toString()

        if (f["ok"] != "true") {
            Log.w(TAG, "read failed: ${f["error"] ?: raw}")
            return null
        }
        return TagInfo(
            title = f["title"].orEmpty(),
            artist = f["artist"].orEmpty(),
            album = f["album"].orEmpty(),
            comment = f["comment"].orEmpty(),
            genre = f["genre"].orEmpty(),
            year = f["year"]?.toIntOrNull() ?: 0,
            track = f["track"]?.toIntOrNull() ?: 0,
            lengthMs = f["lengthMs"]?.toLongOrNull() ?: 0,
            bitrate = f["bitrate"]?.toIntOrNull() ?: 0,
            sampleRate = f["sampleRate"]?.toIntOrNull() ?: 0,
            channels = f["channels"]?.toIntOrNull() ?: 0,
            bitsPerSample = f["bitsPerSample"]?.toIntOrNull() ?: 0,
            replayGainTrackDb = f["REPLAYGAIN_TRACK_GAIN"]?.let(::parseGain),
            replayGainAlbumDb = f["REPLAYGAIN_ALBUM_GAIN"]?.let(::parseGain),
            hasPicture = f["hasPicture"] == "true",
        )
    }

    /** ReplayGain tags carry a unit, e.g. `-7.28 dB`. */
    private fun parseGain(raw: String): Double? =
        raw.trim().removeSuffix("dB").trim().toDoubleOrNull()

    private const val TAG = "VoidPulseTags"
}
