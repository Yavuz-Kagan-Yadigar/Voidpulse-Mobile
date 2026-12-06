package org.voidpulse.net

import java.util.concurrent.TimeUnit
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * Shared HTTP plumbing for the metadata and lyrics sources.
 *
 * Mirrors the three helpers every desktop source funnels through
 * (`_get_bytes` / `_get` / `_get_json`, constants.py:986-1011), including the
 * spoofed desktop User-Agent -- several of the lyrics sites are HTML scrapes
 * that behave differently, or refuse outright, without one.
 */
object Http {

    private const val USER_AGENT = "Mozilla/5.0 (X11; Linux x86_64) VoidPulse/2.0"

    /** MusicBrainz asks for a contactable UA and rate-limits by it. */
    private const val MB_USER_AGENT = "VoidPulse/2.0 (+https://github.com/voidpulse)"

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    /** Test seam: rewrite outbound URLs at a local server. */
    @Volatile
    var urlRewriter: ((String) -> String)? = null

    private fun resolve(url: String) = urlRewriter?.invoke(url) ?: url

    fun getBytes(url: String, headers: Map<String, String> = emptyMap()): ByteArray? = try {
        val builder = Request.Builder().url(resolve(url))
        builder.header("User-Agent", headers["User-Agent"] ?: USER_AGENT)
        headers.forEach { (k, v) -> if (k != "User-Agent") builder.header(k, v) }
        client.newCall(builder.build()).execute().use { r ->
            if (r.isSuccessful) {
                r.body.bytes()
            } else {
                // A source that answers "no" is normal; a source that answers
                // with an error code is worth seeing, because otherwise a
                // blocked or rate-limited endpoint is indistinguishable from
                // one that simply has no match.
                Log.i(TAG, "HTTP ${r.code} ${shorten(url)}")
                null
            }
        }
    } catch (e: Exception) {
        Log.w(TAG, "HTTP ${e.javaClass.simpleName}: ${e.message} ${shorten(url)}")
        null
    }

    private fun shorten(url: String) = url.take(90)

    fun getString(url: String, headers: Map<String, String> = emptyMap()): String? =
        getBytes(url, headers)?.toString(Charsets.UTF_8)

    fun getJson(url: String, headers: Map<String, String> = emptyMap()): JSONObject? =
        runCatching { JSONObject(getString(url, headers) ?: return null) }.getOrNull()

    /** MusicBrainz endpoints want their own UA and an explicit JSON Accept. */
    fun getMusicBrainzJson(url: String): JSONObject? = getJson(
        url,
        mapOf("User-Agent" to MB_USER_AGENT, "Accept" to "application/json"),
    )

    private const val TAG = "VoidPulseNet"

    fun encode(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")
}

/**
 * A string field, with an explicit JSON null read as absent.
 *
 * `optString` does not do that: Android's org.json stringifies the null
 * sentinel, so a field that is present and null comes back as the four
 * characters "null". LrcLib answers exactly that for `syncedLyrics` on a
 * plain-only entry -- which is how the literal text "null" ended up embedded
 * in files as their lyrics, non-blank and therefore never questioned.
 */
fun JSONObject.string(name: String): String =
    if (isNull(name)) "" else optString(name)
