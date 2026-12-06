package org.voidpulse.audio

import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Whether the audio output is being rebuilt right now.
 *
 * Changing the rate a device runs at is not instant and not ours to speed up:
 * the platform closes the output, asks the HAL to reopen it at the new rate,
 * and re-enumerates the device on the way. Measured on a USB DAC, that is a
 * second or two, and `clearPreferredMixerAttributes` alone has been timed by
 * the platform's own counters at up to 9 s.
 *
 * None of it blocks the UI thread any more, but playback does stop for the
 * duration, and a player that goes silent with no explanation looks broken. So
 * the wait is shown rather than hidden -- the desktop build does the same with
 * its loading spinner.
 */
object OutputStatus {

    /** True while an output is being opened; the UI shows a spinner for it. */
    val switching = MutableStateFlow(false)

    /** What is being opened, for the spinner's caption. */
    val detail = MutableStateFlow("")

    /**
     * How many opens are in flight, so the last one out clears the spinner.
     *
     * A plain boolean was wrong in both directions. One track's configure
     * wraps this around the rate decision and then the output open wraps it
     * again a moment later, and during a crossfade two players do all of that
     * at once on two renderer threads -- so whichever finished first said
     * "done" while the other was still waiting, and the spinner vanished in
     * the middle of the pause it exists to explain.
     */
    @PublishedApi
    internal val depth = java.util.concurrent.atomic.AtomicInteger(0)

    inline fun <T> during(what: String, block: () -> T): T {
        depth.incrementAndGet()
        switching.value = true
        detail.value = what
        return try {
            block()
        } finally {
            if (depth.decrementAndGet() <= 0) {
                depth.set(0)
                switching.value = false
                detail.value = ""
            }
        }
    }
}
