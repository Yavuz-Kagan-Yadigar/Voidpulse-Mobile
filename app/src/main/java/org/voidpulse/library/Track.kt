package org.voidpulse.library

import android.net.Uri

/**
 * One playable track, mirroring the desktop `Track` dataclass (cover_art.py).
 *
 * The desktop build keys everything off an absolute filesystem path. On Android
 * that becomes a `content://` URI, so [uri] is the identity and [displayPath]
 * exists only for showing the user where a file lives.
 */
data class Track(
    val id: Long,
    val uri: Uri,
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    /** Seconds, matching the desktop field. */
    val duration: Double = 0.0,
    val sampleRate: Int = 0,
    val bitDepth: Int = 0,
    val fileType: String = "",
    val albumId: Long = 0,
    val trackNumber: Int = 0,
    val year: Int = 0,
    val displayPath: String = "",
    val sizeBytes: Long = 0,
    /**
     * ReplayGain track gain in dB. 0.0 means absent, which is also a no-op
     * gain, so callers need not tell untagged from an explicit 0 dB.
     */
    val rgTrackGainDb: Double = 0.0,
) {
    /**
     * Lowercased title/artist/album/filename haystack for substring search.
     *
     * Fields are joined with '\n', which a single-line search field cannot
     * produce, so a query can never match across a field boundary.
     */
    val searchKey: String by lazy(LazyThreadSafetyMode.NONE) {
        buildString {
            append(title.lowercase()); append('\n')
            append(artist.lowercase()); append('\n')
            append(album.lowercase()); append('\n')
            append(displayPath.substringAfterLast('/').lowercase())
        }
    }

    /** `m:ss`, or `h:mm:ss` past an hour -- same formatting as `dur_str()`. */
    fun durationString(): String {
        val t = duration.toInt()
        val h = t / 3600
        val m = (t % 3600) / 60
        val s = t % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }
}
