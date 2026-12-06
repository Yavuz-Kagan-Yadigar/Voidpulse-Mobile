package org.voidpulse.net

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MusicBrainz release preference, ported from `_mb_rel_score` /`_mb_rec_score`
 * (metadata_online.py:102-117).
 *
 * This is the piece that keeps a track from being tagged with a compilation's
 * name when the studio album exists, so the ordering is worth pinning.
 */
class MetadataSourcesTest {

    private fun release(primary: String?, vararg secondary: String): JSONObject {
        val group = JSONObject()
        if (primary != null) group.put("primary-type", primary)
        if (secondary.isNotEmpty()) {
            group.put("secondary-types", org.json.JSONArray(secondary.toList()))
        }
        return JSONObject().put("release-group", group)
    }

    @Test
    fun `a clean studio release scores best`() {
        assertEquals(0, MetadataSources.releaseScore(release("Album")))
        assertEquals(0, MetadataSources.releaseScore(release("Single")))
        assertEquals(0, MetadataSources.releaseScore(release("EP")))
    }

    @Test
    fun `an awkward secondary type demotes even a studio primary`() {
        assertEquals(1, MetadataSources.releaseScore(release("Album", "Live")))
        assertEquals(1, MetadataSources.releaseScore(release("Album", "Compilation")))
        assertEquals(1, MetadataSources.releaseScore(release("Album", "DJ-mix")))
    }

    @Test
    fun `an unknown primary is still preferred over a bad secondary`() {
        val unknownPrimary = MetadataSources.releaseScore(release("Broadcast"))
        val badSecondary = MetadataSources.releaseScore(release("Broadcast", "Live"))
        assertEquals(2, unknownPrimary)
        assertEquals(3, badSecondary)
        assertTrue(unknownPrimary < badSecondary)
    }

    @Test
    fun `ordering puts the studio album ahead of the live compilation`() {
        val candidates = listOf(
            release("Album", "Compilation"),
            release("Album"),
            release("Broadcast", "Live"),
            release("Single"),
        )
        val best = candidates.minByOrNull(MetadataSources::releaseScore)!!
        assertEquals("Album", best.getJSONObject("release-group").getString("primary-type"))
        assertEquals(0, MetadataSources.releaseScore(best))
    }

    @Test
    fun `a recording is scored by its best release`() {
        val rec = JSONObject().put(
            "releases",
            org.json.JSONArray(listOf(release("Album", "Live"), release("Album"))),
        )
        assertEquals(0, MetadataSources.recordingScore(rec))
    }

    @Test
    fun `a recording with no releases sorts last`() {
        assertEquals(99, MetadataSources.recordingScore(JSONObject()))
    }
}
