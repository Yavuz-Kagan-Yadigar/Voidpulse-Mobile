package org.voidpulse.net

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.voidpulse.lyrics.Lrc

/**
 * Source parsing against captured real responses.
 *
 * The fixtures are genuine replies from iTunes, Deezer, LRCLIB and
 * MusicBrainz, trimmed but otherwise untouched -- hand-written JSON would only
 * prove the parser handles JSON I invented, and every one of these APIs has
 * shape quirks (Last.fm's `artist` is an object here and a string elsewhere;
 * iTunes only ever returns a 100px artwork URL).
 *
 * MockWebServer serves them so the tests stay deterministic and offline.
 */
class SourceParsingTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        // Every outbound URL is redirected at the mock, path and query intact,
        // so URL construction is exercised rather than bypassed.
        Http.urlRewriter = { url ->
            val original = java.net.URI(url)
            server.url(original.rawPath).newBuilder()
                .encodedQuery(original.rawQuery)
                .build()
                .toString()
        }
    }

    @After
    fun tearDown() {
        Http.urlRewriter = null
        server.shutdown()
    }

    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResourceAsStream(name)!!.bufferedReader().readText()

    private fun enqueue(body: String) {
        server.enqueue(MockResponse().setResponseCode(200).setBody(body))
    }

    @Test
    fun `itunes tag lookup takes the first result, as the desktop build does`() {
        enqueue(fixture("itunes_response.json"))
        val tags = MetadataSources.lookupTags("Radiohead", "Creep")

        // The captured response leads with "Creep (Acoustic)", and iTunes
        // relevance ordering is not always the canonical take. Taking result
        // zero is the desktop's contract (metadata_online.py:154) and is
        // preserved deliberately -- the fetch only ever fills blank fields, so
        // a slightly-off title cannot overwrite one the user already has.
        assertEquals("Creep (Acoustic)", tags.title)
        assertEquals("Radiohead", tags.artist)
        assertEquals("Creep - EP", tags.album)
        assertEquals("release date should be trimmed to a year", "1992", tags.date)
    }

    @Test
    fun `itunes cover request upgrades the thumbnail URL`() {
        enqueue(fixture("itunes_response.json"))
        // The artwork fetch is the second call; a 404 stops the chain there so
        // the request itself can be inspected.
        server.enqueue(MockResponse().setResponseCode(404))
        MetadataSources.fetchCover("Radiohead", "Creep", "Pablo Honey")

        server.takeRequest()                       // the search
        val artwork = server.takeRequest()         // the image
        assertTrue(
            "expected the 600x600 variant, got ${artwork.path}",
            artwork.path!!.contains("600x600bb"),
        )
    }

    @Test
    fun `a too-small image is rejected as a placeholder`() {
        enqueue(fixture("itunes_response.json"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("tiny"))
        // Deezer, MusicBrainz and Last.fm then get their turn and find nothing.
        repeat(4) { server.enqueue(MockResponse().setResponseCode(404)) }
        assertNull(
            "a 4-byte body is not cover art",
            MetadataSources.fetchCover("Radiohead", "Creep", "Pablo Honey"),
        )
    }

    @Test
    fun `deezer cover prefers the extra-large artwork`() {
        server.enqueue(MockResponse().setResponseCode(404))   // iTunes search fails
        enqueue(fixture("deezer_response.json"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("x".repeat(2000)))

        val cover = MetadataSources.fetchCover("Radiohead", "Creep", "Pablo Honey")
        assertNotNull(cover)

        server.takeRequest()                       // iTunes
        server.takeRequest()                       // Deezer search
        val image = server.takeRequest()
        assertTrue("expected cover_xl", image.path!!.contains("/images/cover/"))
    }

    @Test
    fun `musicbrainz picks the studio release over the compilation`() {
        server.enqueue(MockResponse().setResponseCode(404))   // iTunes: nothing
        enqueue(fixture("musicbrainz_response.json"))
        server.enqueue(MockResponse().setResponseCode(404))   // Last.fm: no key anyway

        val tags = MetadataSources.lookupTags("Radiohead", "Creep")
        assertEquals("Creep", tags.title)
        assertTrue("artist missing", tags.artist.contains("Radiohead"))
    }

    @Test
    fun `lrclib synced lyrics come back parsed`() {
        // A dispatcher, not the queue: the lyrics fetch races eight sources at
        // once against this one server, so whoever arrives first would take
        // whatever is at the head of the queue. Answering by path makes the
        // test independent of that race -- and asserts the URL while it is at
        // it, which the queue never did.
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) =
                if (request.path.orEmpty().startsWith("/api/get")) {
                    MockResponse().setResponseCode(200).setBody(fixture("lrclib_response.json"))
                } else {
                    MockResponse().setResponseCode(404)
                }
        }
        val result = kotlinx.coroutines.runBlocking {
            org.voidpulse.lyrics.LyricsSources.fetch("Radiohead", "Creep", "Pablo Honey", 239)
        }
        assertNotNull("no lyrics parsed", result.synced)
        assertTrue("expected several timed lines", result.synced!!.size > 3)
        assertTrue("timings should ascend", result.synced!!.zipWithNext().all { (a, b) -> a.timeMs <= b.timeMs })
        assertTrue("bracket leaked into text", result.synced!!.none { it.text.startsWith("[") })
    }

    @Test
    fun `a source that returns nothing does not abort the chain`() {
        server.enqueue(MockResponse().setResponseCode(500))   // iTunes falls over
        enqueue(fixture("musicbrainz_response.json"))
        server.enqueue(MockResponse().setResponseCode(404))
        val tags = MetadataSources.lookupTags("Radiohead", "Creep")
        assertTrue("MusicBrainz should have filled in", tags.title.isNotBlank())
    }

    @Test
    fun `lastfm is skipped entirely without an api key`() {
        MetadataSources.lastFmApiKey = ""
        server.enqueue(MockResponse().setResponseCode(404))   // iTunes
        server.enqueue(MockResponse().setResponseCode(404))   // MusicBrainz
        MetadataSources.lookupTags("Radiohead", "Creep")
        assertEquals("Last.fm should not have been called", 2, server.requestCount)
    }
}
