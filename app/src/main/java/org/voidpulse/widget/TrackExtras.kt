package org.voidpulse.widget

import android.os.Bundle
import androidx.media3.common.MediaItem
import org.voidpulse.library.Track

/**
 * The two fields the widget needs that [androidx.media3.common.MediaMetadata]
 * has no home for.
 *
 * Title, artist and album are standard metadata and the notification uses them
 * too. The album id (which keys the cover cache) and the file's extension are
 * ours, so they ride along in the extras bundle -- the alternative would be the
 * playback service querying MediaStore for a row the library already read.
 */
object TrackExtras {

    private const val KEY_ALBUM_ID = "voidpulse.album_id"
    private const val KEY_FILE_TYPE = "voidpulse.file_type"

    /**
     * The file's sample rate, carried so the crossfade can see it coming.
     *
     * A crossfade plays two tracks at once, and with the bit-perfect output on
     * each one asks the device to run at its own rate. The device runs one
     * rate, so the two fight and AudioFlinger resamples the loser -- measured
     * on every rate-changing hand-over. Deciding that needs the incoming
     * track's rate *before* it is decoded, which is what this carries.
     */
    private const val KEY_SAMPLE_RATE = "voidpulse.sample_rate"

    fun of(track: Track): Bundle = of(track.albumId, track.fileType, track.sampleRate)

    /** For the service, which rebuilds items from a saved snapshot. */
    fun of(albumId: Long, fileType: String, sampleRate: Int = 0): Bundle = Bundle().apply {
        putLong(KEY_ALBUM_ID, albumId)
        putString(KEY_FILE_TYPE, fileType)
        putInt(KEY_SAMPLE_RATE, sampleRate)
    }

    fun albumId(extras: Bundle?): Long = extras?.getLong(KEY_ALBUM_ID, 0L) ?: 0L

    fun fileType(extras: Bundle?): String = extras?.getString(KEY_FILE_TYPE).orEmpty()

    /** 0 when unknown -- a snapshot restored from disk may not carry it. */
    fun sampleRate(extras: Bundle?): Int = extras?.getInt(KEY_SAMPLE_RATE, 0) ?: 0

    /** The rate of the file behind [item], or 0 when it is not known. */
    fun sampleRateOf(item: MediaItem?): Int = sampleRate(item?.mediaMetadata?.extras)

    /** The playing file, which only the in-process player still carries. */
    fun uriOf(item: MediaItem?): String =
        item?.localConfiguration?.uri?.toString().orEmpty()
}
