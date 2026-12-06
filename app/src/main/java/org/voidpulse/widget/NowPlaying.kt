package org.voidpulse.widget

import android.content.Context
import androidx.core.content.edit
import androidx.media3.common.Player

/**
 * What the widget draws, flattened out of the player.
 *
 * A value class rather than a peek at the player because the widget outlives
 * it: the launcher asks for a redraw after a reboot, long before anything has
 * built a session. The last snapshot is written to disk on every change and
 * read back then, so the home screen shows the track you left off on rather
 * than an empty card.
 */
data class NowPlaying(
    val trackId: Long = -1,
    val uri: String = "",
    val albumId: Long = 0,
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val fileType: String = "",
    val isPlaying: Boolean = false,
    /**
     * Where playback was, in ms, and how long the track is.
     *
     * Saved with the rest: the service can be started by a widget tap long
     * after the process died, and resuming a track from the top because
     * nothing remembered the position is not resuming it.
     */
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val shuffle: Boolean = false,
    val repeatMode: Int = Player.REPEAT_MODE_OFF,
    /**
     * The synced lyric line at [positionMs], or blank when there is none.
     *
     * Resolved by the playback service rather than the UI: the widget is live
     * when the app is not, and the words are only worth showing if they keep
     * up with the track on their own.
     */
    val lyricLine: String = "",
) {
    val hasTrack: Boolean get() = trackId >= 0 || title.isNotBlank()

    /**
     * Everything except what moves with the clock, for "did anything change?".
     *
     * The lyric belongs on this side of the line with the position: it changes
     * every few seconds while a track plays, and repainting the whole card --
     * cover decode included -- for one line of text is exactly what the cheap
     * partial update exists to avoid.
     */
    fun withoutClock(): NowPlaying = copy(positionMs = 0, durationMs = 0, lyricLine = "")

    companion object {
        private const val PREFS = "voidpulse_widget"

        /**
         * Deliberately not DataStore: this is written from a player callback
         * and read from a broadcast receiver, both of which want an answer now
         * rather than a coroutine, and it is six fields of throwaway state --
         * not user settings.
         */
        private fun prefs(context: Context) =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        fun save(context: Context, s: NowPlaying) {
            prefs(context).edit {
                putLong("track_id", s.trackId)
                putString("uri", s.uri)
                putLong("album_id", s.albumId)
                putString("title", s.title)
                putString("artist", s.artist)
                putString("album", s.album)
                putString("file_type", s.fileType)
                putLong("position", s.positionMs)
                putLong("duration", s.durationMs)
                putBoolean("shuffle", s.shuffle)
                putInt("repeat", s.repeatMode)
            }
        }

        /**
         * The restored state is never "playing": nothing is, until a session
         * exists again, and a play triangle on a silent widget is a lie the
         * user would tap twice to fix.
         */
        fun load(context: Context): NowPlaying {
            val p = prefs(context)
            return NowPlaying(
                trackId = p.getLong("track_id", -1),
                uri = p.getString("uri", "").orEmpty(),
                albumId = p.getLong("album_id", 0),
                title = p.getString("title", "").orEmpty(),
                artist = p.getString("artist", "").orEmpty(),
                album = p.getString("album", "").orEmpty(),
                fileType = p.getString("file_type", "").orEmpty(),
                positionMs = p.getLong("position", 0),
                durationMs = p.getLong("duration", 0),
                isPlaying = false,
                shuffle = p.getBoolean("shuffle", false),
                repeatMode = p.getInt("repeat", Player.REPEAT_MODE_OFF),
            )
        }
    }
}
