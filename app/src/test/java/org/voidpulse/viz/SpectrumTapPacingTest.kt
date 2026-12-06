package org.voidpulse.viz

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The tap has to hand over one window per displayed frame whatever the codec.
 *
 * It did not: the reader's cushion was derived from the decoder's block size
 * alone, so it came out as a *duration* of 139 ms for 44.1 kHz FLAC and 30-64 ms
 * for everything else -- and a cushion shorter than the producer's stalls runs
 * dry, at which point the cursor has nothing new to move onto and the frame is
 * refused. On the reported device that read as a 60 fps visualiser on FLAC and
 * a visibly slower one on Opus, AAC, MP3 and 96 kHz FLAC.
 *
 * These tests drive the tap with a producer that behaves like a real one --
 * bursts into an output buffer, and stalls the way a loaded playback thread
 * does -- and hold it to a rate close to the frame clock's on every format.
 */
class SpectrumTapPacingTest {

    private val frameNs = 1_000_000_000L / 60

    /**
     * @param stallMs how long the producer goes silent, twice a second
     * @return windows handed over per second, against 60 frames asked for
     */
    private fun spectraPerSecond(rate: Int, blockFrames: Int, stallMs: Long): Double {
        val tap = SpectrumTap().apply { retain() }
        val block = FloatArray(blockFrames * 2)
        var now = 0L
        var lastTake = 0L
        var taken = 0
        // Seconds of audio sitting in the output buffer, drained in real time.
        var buffered = 0.0
        var nextTopUp = 0L
        var stallUntil = -1L
        var nextStall = 500_000_000L
        val seconds = 20L

        while (now < seconds * 1_000_000_000L) {
            val previous = now
            now += frameNs
            buffered = (buffered - (now - previous) / 1e9).coerceAtLeast(0.0)

            if (stallMs > 0 && now > nextStall) {
                stallUntil = now + stallMs * 1_000_000
                nextStall = now + 500_000_000L
            }
            while (nextTopUp < now && now >= stallUntil) {
                while (buffered < OUTPUT_BUFFER_S) {
                    tap.feed(block, block.size, 2, rate)
                    buffered += blockFrames.toDouble() / rate
                }
                nextTopUp += 10_000_000
            }
            if (nextTopUp < now) nextTopUp = now

            if (tap.takeWindow(now - lastTake) != null) {
                taken++
                lastTake = now
            }
        }
        return taken.toDouble() / seconds
    }

    /** rate, decoder block size in frames -- the formats named in the report. */
    private val formats = listOf(
        Triple("FLAC 44.1/16", 44100, 4096),
        Triple("FLAC 96/24", 96000, 4096),
        Triple("MP3 44.1", 44100, 1152),
        Triple("AAC 44.1", 44100, 1024),
        Triple("Opus 48", 48000, 960),
    )

    @Test
    fun `every format keeps up with the frame clock when the producer is steady`() {
        for ((name, rate, block) in formats) {
            val rateOut = spectraPerSecond(rate, block, stallMs = 0)
            assertTrue("$name: $rateOut windows/s", rateOut >= 59.0)
        }
    }

    @Test
    fun `no format loses frames to a stalling producer`() {
        // 200 ms twice a second is a heavy stall -- far worse than a real
        // playback thread misses -- and it is what separated the formats
        // before: 60 for 44.1 kHz FLAC, 38-46 for the rest.
        for ((name, rate, block) in formats) {
            val rateOut = spectraPerSecond(rate, block, stallMs = 200)
            assertTrue("$name: $rateOut windows/s", rateOut >= 59.0)
        }
    }

    private companion object {
        /** What the sink keeps buffered ahead of the speaker. */
        const val OUTPUT_BUFFER_S = 0.25
    }
}
