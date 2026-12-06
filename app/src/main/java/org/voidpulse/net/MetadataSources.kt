package org.voidpulse.net

import org.json.JSONArray
import org.json.JSONObject

/** Tags found online. Empty strings mean "this source had nothing". */
data class OnlineTags(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val date: String = "",
) {
    val isEmpty: Boolean get() = title.isBlank() && artist.isBlank() && album.isBlank()
}

/**
 * Cover art and tag lookup, ported from `metadata_online.py`.
 *
 * Source order is not arbitrary and is preserved: iTunes first because its
 * album data is the most reliable, then MusicBrainz, then Last.fm. Each source
 * only fills fields still missing, and the lookup stops as soon as
 * title/artist/album are all present.
 */
object MetadataSources {

    /** Set from settings; Last.fm sources are skipped while it is blank. */
    @Volatile
    var lastFmApiKey: String = ""

    /**
     * True when [key] is accepted by Last.fm.
     *
     * The desktop tests a candidate key against a known track and colours the
     * field green or red (fetch_popups.py:169) rather than letting the user
     * discover a bad key as silently missing results. Same probe here.
     */
    fun testLastFmKey(key: String): Boolean {
        if (key.isBlank()) return false
        val d = Http.getJson(
            "https://ws.audioscrobbler.com/2.0/?method=track.getinfo" +
                "&artist=${Http.encode("Radiohead")}&track=${Http.encode("Creep")}" +
                "&api_key=${Http.encode(key.trim())}&format=json"
        ) ?: return false
        return !d.has("error") && d.has("track")
    }

    /** Anything smaller than this is a placeholder or an error page, not art. */
    private const val MIN_COVER_BYTES = 1000

    // ── Cover art ────────────────────────────────────────────────────────────

    fun fetchCover(
        artist: String,
        title: String,
        album: String,
        stop: () -> Boolean = { false },
    ): ByteArray? {
        val sources: List<() -> ByteArray?> = listOf(
            { coverFromItunes(artist, title) },
            { coverFromDeezer(artist, title) },
            { coverFromMusicBrainz(artist, album) },
            { coverFromLastFm(artist, album) },
        )
        for (source in sources) {
            if (stop()) return null
            runCatching { source() }.getOrNull()?.let { return it }
        }
        return null
    }

    private fun ByteArray?.acceptable(): ByteArray? =
        if (this != null && size > MIN_COVER_BYTES) this else null

    private fun coverFromItunes(artist: String, title: String): ByteArray? {
        val q = Http.encode("$artist $title")
        val d = Http.getJson(
            "https://itunes.apple.com/search?term=$q&media=music&entity=song&limit=5"
        ) ?: return null
        for (item in d.optJSONArray("results").objects()) {
            val url = item.string("artworkUrl100")
            if (url.isNotBlank()) {
                // The search API only ever returns a thumbnail URL; the same
                // path serves larger art if you ask for it.
                Http.getBytes(url.replace("100x100bb", "600x600bb")).acceptable()
                    ?.let { return it }
            }
        }
        return null
    }

    private fun coverFromDeezer(artist: String, title: String): ByteArray? {
        val q = Http.encode("artist:\"$artist\" track:\"$title\"")
        val d = Http.getJson("https://api.deezer.com/search?q=$q&limit=3") ?: return null
        for (item in d.optJSONArray("data").objects()) {
            val album = item.optJSONObject("album") ?: continue
            val url = album.string("cover_xl").ifBlank { album.string("cover_big") }
            if (url.isNotBlank()) Http.getBytes(url).acceptable()?.let { return it }
        }
        return null
    }

    private fun coverFromMusicBrainz(artist: String, album: String): ByteArray? {
        val q = Http.encode("artist:\"$artist\" AND release:\"$album\"")
        val d = Http.getMusicBrainzJson(
            "https://musicbrainz.org/ws/2/release/?query=$q&limit=5&fmt=json"
        ) ?: return null
        for (rel in d.optJSONArray("releases").objects().take(3)) {
            val mbid = rel.string("id")
            if (mbid.isBlank()) continue
            Http.getBytes(
                "https://coverartarchive.org/release/$mbid/front-500",
                mapOf("User-Agent" to "VoidPulse/2.0"),
            ).acceptable()?.let { return it }
        }
        return null
    }

    private fun coverFromLastFm(artist: String, album: String): ByteArray? {
        val key = lastFmApiKey.trim()
        if (key.isEmpty()) return null
        val d = Http.getJson(
            "https://ws.audioscrobbler.com/2.0/?method=album.getinfo" +
                "&artist=${Http.encode(artist)}&album=${Http.encode(album)}" +
                "&api_key=$key&format=json"
        ) ?: return null
        val images = d.optJSONObject("album")?.optJSONArray("image") ?: return null
        // Largest last, so walk backwards.
        for (i in images.length() - 1 downTo 0) {
            val url = images.optJSONObject(i)?.string("#text").orEmpty()
            if (url.isNotBlank() && !url.contains("noimage")) {
                Http.getBytes(url).acceptable()?.let { return it }
            }
        }
        return null
    }

    // ── Tag lookup ───────────────────────────────────────────────────────────

    fun lookupTags(
        artist: String,
        title: String,
        stop: () -> Boolean = { false },
    ): OnlineTags {
        var merged = OnlineTags()
        val sources: List<() -> OnlineTags> = listOf(
            { tagsFromItunes(artist, title) },      // best album accuracy
            { tagsFromMusicBrainz(artist, title) }, // fallback
            { tagsFromLastFm(artist, title) },      // fallback
        )
        for (source in sources) {
            if (stop()) break
            // Everything already filled: no reason to keep asking.
            if (merged.title.isNotBlank() && merged.artist.isNotBlank() &&
                merged.album.isNotBlank()
            ) break
            val r = runCatching { source() }.getOrNull() ?: continue
            if (r.isEmpty) continue
            merged = OnlineTags(
                title = merged.title.ifBlank { r.title },
                artist = merged.artist.ifBlank { r.artist },
                album = merged.album.ifBlank { r.album },
                date = merged.date.ifBlank { r.date },
            )
        }
        return merged
    }

    private fun tagsFromItunes(artist: String, title: String): OnlineTags {
        val q = Http.encode("$artist $title")
        val d = Http.getJson(
            "https://itunes.apple.com/search?term=$q&media=music&entity=song&limit=5"
        ) ?: return OnlineTags()
        val item = d.optJSONArray("results").objects().firstOrNull() ?: return OnlineTags()
        return OnlineTags(
            title = item.string("trackName").trim(),
            artist = item.string("artistName").trim(),
            album = item.string("collectionName").trim(),
            date = item.string("releaseDate").take(4),
        )
    }

    private fun tagsFromMusicBrainz(artist: String, title: String): OnlineTags {
        val q = Http.encode("recording:\"$title\" AND artist:\"$artist\"")
        val d = Http.getMusicBrainzJson(
            "https://musicbrainz.org/ws/2/recording/?query=$q&limit=5&fmt=json"
        ) ?: return OnlineTags()

        val recordings = d.optJSONArray("recordings").objects().take(5)
        if (recordings.isEmpty()) return OnlineTags()

        val best = recordings.minByOrNull(::recordingScore) ?: return OnlineTags()
        val bestTitle = best.string("title").trim()
        val credited = best.optJSONArray("artist-credit").objects().firstOrNull()
            ?.optJSONObject("artist")?.string("name")?.trim().orEmpty()

        val releases = best.optJSONArray("releases").objects().sortedBy(::releaseScore)
        var album = ""
        var date = ""
        // Prefer a release that is not live/compilation/etc.
        for (rel in releases) {
            if (secondaryTypes(rel).none { it in MB_BAD_SECONDARY }) {
                album = rel.string("title").trim()
                date = rel.string("date").take(4)
                break
            }
        }
        if (album.isBlank() && releases.isNotEmpty()) {
            album = releases[0].string("title").trim()
            date = releases[0].string("date").take(4)
        }
        return if (bestTitle.isNotBlank() || credited.isNotBlank()) {
            OnlineTags(bestTitle, credited, album, date)
        } else {
            OnlineTags()
        }
    }

    private fun tagsFromLastFm(artist: String, title: String): OnlineTags {
        val key = lastFmApiKey.trim()
        if (key.isEmpty()) return OnlineTags()
        val d = Http.getJson(
            "https://ws.audioscrobbler.com/2.0/?method=track.getinfo" +
                "&artist=${Http.encode(artist)}&track=${Http.encode(title)}" +
                "&api_key=$key&format=json"
        ) ?: return OnlineTags()
        val track = d.optJSONObject("track") ?: return OnlineTags()
        // `artist` is an object on track.getinfo but a bare string elsewhere.
        val artistName = track.optJSONObject("artist")?.string("name")?.trim()
            ?: track.string("artist").trim()
        return OnlineTags(
            title = track.string("name").trim(),
            artist = artistName,
            album = track.optJSONObject("album")?.string("title")?.trim().orEmpty(),
            date = "",
        )
    }

    // ── MusicBrainz release preference ───────────────────────────────────────

    private val MB_BAD_SECONDARY =
        setOf("Live", "Compilation", "DJ-mix", "Mixtape/Street", "Demo")
    private val MB_GOOD_PRIMARY = setOf("Album", "Single", "EP")

    private fun secondaryTypes(release: JSONObject): Set<String> =
        release.optJSONObject("release-group")
            ?.optJSONArray("secondary-types")
            ?.let { arr -> (0 until arr.length()).mapNotNull { arr.optString(it) }.toSet() }
            ?: emptySet()

    /**
     * Rank a release by how likely it is to be the canonical one. Lower wins.
     *
     * A studio album/single/EP with no awkward secondary type is ideal; a live
     * album or compilation is what we most want to avoid, because tagging a
     * track with a compilation's name is worse than leaving the field empty.
     */
    internal fun releaseScore(release: JSONObject): Int {
        val primary = release.optJSONObject("release-group")?.string("primary-type").orEmpty()
        val bad = secondaryTypes(release).any { it in MB_BAD_SECONDARY }
        val good = primary in MB_GOOD_PRIMARY
        return when {
            good && !bad -> 0
            good && bad -> 1
            !bad -> 2
            else -> 3
        }
    }

    /** A recording is only as good as its best release. */
    internal fun recordingScore(recording: JSONObject): Int =
        recording.optJSONArray("releases").objects()
            .minOfOrNull(::releaseScore) ?: 99

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList()
        else (0 until length()).mapNotNull { optJSONObject(it) }
}
