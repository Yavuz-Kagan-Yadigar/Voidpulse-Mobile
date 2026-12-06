package org.voidpulse.lyrics

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.voidpulse.net.Http
import org.voidpulse.net.string

/** Lyrics for a track: synced when available, otherwise plain. */
data class LyricsResult(
    val synced: List<LrcLine>? = null,
    val plain: String? = null,
    val source: String = "",
) {
    val isEmpty: Boolean get() = synced == null && plain.isNullOrBlank()
}

/**
 * Online lyrics lookup, ported from `lyrics.py`.
 *
 * Two phases, matching the desktop build: the fast JSON APIs run in parallel
 * first, and only if none of them answers do the slower HTML scrapers start.
 * A synced result always beats a plain one, and once a plain result arrives the
 * remaining sources get a short grace period to turn up a synced version --
 * otherwise a fast plain hit would permanently mask a synced one.
 */
object LyricsSources {

    private const val FAST_TIMEOUT_MS = 8_000L
    private const val SLOW_TIMEOUT_MS = 14_000L

    /** Grace after a plain hit, in case a synced result is still in flight. */
    private const val SYNCED_GRACE_MS = 2_000L

    suspend fun fetch(
        artist: String,
        title: String,
        album: String = "",
        durationSec: Int = 0,
    ): LyricsResult = coroutineScope {
        val fast = listOf<Pair<String, () -> LyricsResult?>>(
            "LrcLib (exact)" to { lrcLibExact(artist, title, album, durationSec) },
            "LrcLib (search)" to { lrcLibSearch(artist, title) },
            "Lyrics.ovh" to { lyricsOvh(artist, title) },
        )
        val slow = listOf<Pair<String, () -> LyricsResult?>>(
            "Genius" to { genius(artist, title) },
            "AZLyrics" to { azLyrics(artist, title) },
            "SongLyrics" to { songLyrics(artist, title) },
            // letras.mus.br is the one with real coverage outside English --
            // worth having for a library that is not.
            "Letras" to { letras(artist, title) },
        )

        race(fast, FAST_TIMEOUT_MS)?.let { return@coroutineScope it }
        race(slow, SLOW_TIMEOUT_MS) ?: LyricsResult()
    }

    /**
     * Run [sources] in parallel and return the best answer within [timeoutMs].
     *
     * "Best" means synced if any source produced it. A plain result is held and
     * returned only once the grace period passes without a synced one.
     */
    private suspend fun race(
        sources: List<Pair<String, () -> LyricsResult?>>,
        timeoutMs: Long,
    ): LyricsResult? = coroutineScope {
        // Answers arrive on a channel, in the order they are *ready*.
        //
        // They used to be awaited in list order, which quietly made the whole
        // tier as slow as its first source: with lrclib timing out at eight
        // seconds -- which the logs show happening constantly on a poor
        // connection -- lyrics.ovh's answer half a second in was never read,
        // the tier's own timeout expired, and a result that had been sitting
        // in hand the whole time was thrown away as a miss.
        val answers = kotlinx.coroutines.channels.Channel<LyricsResult>(sources.size)
        val jobs = sources.map { (name, fn) ->
            launch(Dispatchers.IO) {
                val r = runCatching { fn() }.getOrNull()
                    ?.takeUnless { it.isEmpty }
                    ?.copy(source = name)
                // An empty result is the "nothing here" answer: the channel
                // carries a value per source either way, so the loop below
                // always knows when everyone has reported.
                answers.send(r ?: LyricsResult())
            }
        }

        fun done(): Nothing? {
            jobs.forEach { it.cancel() }
            answers.close()
            return null
        }

        var plain: LyricsResult? = null
        val start = System.nanoTime()
        // Once something plain is in hand the tier stops waiting on the full
        // timeout and gives the rest only a moment to beat it with a synced
        // version -- the same grace as before, now applied to whoever is
        // actually still running.
        var graceEnd = Long.MAX_VALUE
        repeat(sources.size) {
            val elapsed = (System.nanoTime() - start) / 1_000_000
            val budget = minOf(timeoutMs - elapsed, graceEnd - elapsed)
            if (budget <= 0) return@repeat
            val r = withTimeoutOrNull(budget) { answers.receive() } ?: return@repeat
            if (r.isEmpty) return@repeat
            if (r.synced != null) {
                jobs.forEach { j -> j.cancel() }
                answers.close()
                return@coroutineScope r
            }
            if (plain == null) {
                plain = r
                graceEnd = (System.nanoTime() - start) / 1_000_000 + SYNCED_GRACE_MS
            }
        }
        done()
        plain
    }

    private fun fromText(text: String?): LyricsResult? {
        if (text.isNullOrBlank()) return null
        // Belt and braces against the same JSON-null trap in any source that
        // is added later: four characters spelling "null" are not lyrics.
        if (text.trim().equals("null", ignoreCase = true)) return null
        val synced = Lrc.parse(text)
        return if (synced != null) LyricsResult(synced = synced)
        else LyricsResult(plain = text.trim())
    }

    // ── Fast JSON sources ────────────────────────────────────────────────────

    private fun lrcLibExact(
        artist: String,
        title: String,
        album: String,
        durationSec: Int,
    ): LyricsResult? {
        val url = buildString {
            append("https://lrclib.net/api/get?")
            append("artist_name=").append(Http.encode(artist))
            append("&track_name=").append(Http.encode(title))
            if (album.isNotBlank()) append("&album_name=").append(Http.encode(album))
            if (durationSec > 0) append("&duration=").append(durationSec)
        }
        val d = Http.getJson(url) ?: return null
        return fromText(d.string("syncedLyrics").ifBlank { d.string("plainLyrics") })
    }

    private fun lrcLibSearch(artist: String, title: String): LyricsResult? {
        val body = Http.getString(
            "https://lrclib.net/api/search?artist_name=${Http.encode(artist)}" +
                "&track_name=${Http.encode(title)}"
        ) ?: return null
        val arr = runCatching { JSONArray(body) }.getOrNull() ?: return null
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            fromText(o.string("syncedLyrics").ifBlank { o.string("plainLyrics") })
                ?.let { return it }
        }
        return null
    }

    private fun lyricsOvh(artist: String, title: String): LyricsResult? {
        val d = Http.getJson(
            "https://api.lyrics.ovh/v1/${Http.encode(artist)}/${Http.encode(title)}"
        ) ?: return null
        return fromText(d.string("lyrics"))
    }

    // ── Slow HTML scrapers ───────────────────────────────────────────────────

    private fun genius(artist: String, title: String): LyricsResult? {
        val search = Http.getString(
            "https://genius.com/api/search/song?q=${Http.encode("$artist $title")}"
        ) ?: return null
        val path = Regex("\"path\":\"(/[^\"]+lyrics)\"").find(search)
            ?.groupValues?.get(1)?.replace("\\/", "/") ?: return null
        val page = Http.getString("https://genius.com$path") ?: return null
        val blocks = Regex("""<div data-lyrics-container="true"[^>]*>(.*?)</div>""",
            RegexOption.DOT_MATCHES_ALL).findAll(page).map { it.groupValues[1] }.toList()
        if (blocks.isEmpty()) return null
        return fromText(blocks.joinToString("\n").stripHtml())
    }

    private fun azLyrics(artist: String, title: String): LyricsResult? {
        fun slug(s: String) = asciiFold(s).replace(Regex("[^a-z0-9]"), "")
        val page = Http.getString(
            "https://www.azlyrics.com/lyrics/${slug(artist)}/${slug(title)}.html"
        ) ?: return null
        // AZLyrics marks the block with a comment rather than a class.
        val body = page.substringAfter("that's why we can't do that", missingDelimiterValue = "")
            .substringAfter("-->", missingDelimiterValue = "")
            .substringBefore("</div>", missingDelimiterValue = "")
        val text = body.stripHtml()
        // Same 30-character floor the desktop puts on this source
        // (lyrics.py:179): the page exists even when the song does not.
        if (text.length <= 30) return null
        return fromText(text)
    }

    /** `_src_songlyrics` (lyrics.py:183). */
    private fun songLyrics(artist: String, title: String): LyricsResult? {
        val page = Http.getString(
            "https://www.songlyrics.com/${dashSlug(artist)}/${dashSlug(title)}-lyrics/"
        ) ?: return null
        val body = Regex(
            "<p id=\"songLyricsDiv\"[^>]*>(.*?)</p>", RegexOption.DOT_MATCHES_ALL,
        ).find(page)?.groupValues?.get(1) ?: return null
        val text = body.stripHtml()
        // The site answers a miss with a page, not a 404, so the placeholder
        // text has to be recognised -- as the desktop does.
        if (text.contains("not found", ignoreCase = true)) return null
        // Scrapers answer a miss with a page, not an error, so a handful of
        // characters is a nav fragment rather than a lyric. The desktop uses
        // the same 30-character floor on both of these.
        if (text.length <= 30) return null
        return fromText(text)
    }

    /** `_src_letras` (lyrics.py:198). */
    private fun letras(artist: String, title: String): LyricsResult? {
        val page = Http.getString(
            "https://www.letras.mus.br/${dashSlug(artist)}/${dashSlug(title)}/"
        ) ?: return null
        val body = Regex(
            "<div class=\"lyric-original\">(.*?)</div>", RegexOption.DOT_MATCHES_ALL,
        ).find(page)?.groupValues?.get(1) ?: return null
        val text = body.stripHtml()
        if (text.length <= 30) return null
        return fromText(text)
    }

    /** Slug with hyphens, as those two sites build their URLs. */
    private fun dashSlug(s: String) =
        asciiFold(s).replace(Regex("[^a-z0-9-]"), "-").replace(Regex("-+"), "-").trim('-')

    /**
     * Latin letters with their accents dropped, lowercased.
     *
     * The three scrapers build a URL out of the artist and the title, and they
     * spell them in ASCII. Stripping non-ASCII instead of folding it -- which
     * is what this did -- turned "Şebnem Ferah" into "ebnem-ferah" and
     * "Yalnız" into "yaln-z": a 404 every time, for every track by every
     * artist whose name is not English. Measured against this library, that
     * was four of the seven sources permanently unavailable.
     *
     * The two Turkish letters that need help are the dotless ı and the dotted
     * İ: neither decomposes, so NFD leaves them to be stripped. Everything
     * else -- ş, ğ, ü, ö, ç, and every accented Latin letter besides -- comes
     * apart into a base letter and a mark that the filter then drops.
     */
    private fun asciiFold(s: String): String {
        val pre = s.replace('ı', 'i').replace('İ', 'i').lowercase(java.util.Locale.ROOT)
        return java.text.Normalizer.normalize(pre, java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
    }

    private fun String.stripHtml(): String =
        replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("<[^>]+>"), "")
            .replace("&amp;", "&").replace("&quot;", "\"")
            .replace("&#x27;", "'").replace("&#039;", "'")
            .replace("&lt;", "<").replace("&gt;", ">")
            .lines().joinToString("\n") { it.trim() }
            .trim()
}
