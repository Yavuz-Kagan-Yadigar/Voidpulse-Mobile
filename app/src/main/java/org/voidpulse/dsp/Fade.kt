package org.voidpulse.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * The equal-power ramp both fades in this app are built on.
 *
 * A linear ramp dips in perceived loudness through the middle, which is why
 * the desktop uses a sin/cos pair for its play/pause fade (player.py:637) and
 * for the crossfade (player.py:1171). The two used to be written out
 * separately here, and the play/pause one had its curve applied from the wrong
 * end: on a fade *out* it started at silence, swelled back to full volume over
 * the whole fade, and then cut. One function, so there is one place for that
 * to be right.
 */
object Fade {

    /**
     * Where a fade from [from] to [to] stands at [t], with `t` in 0..1.
     *
     * Rising uses sin, falling uses cos, and both are anchored so that `t = 0`
     * is [from] and `t = 1` is [to] -- for a rising and a falling pair run
     * together (a crossfade) the sum of their squares stays at 1, which is
     * what "equal power" means.
     */
    fun equalPower(from: Float, to: Float, t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        val angle = x * PI.toFloat() / 2f
        return if (to >= from) from + (to - from) * sin(angle)
        else to + (from - to) * cos(angle)
    }
}
