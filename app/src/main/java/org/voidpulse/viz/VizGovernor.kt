package org.voidpulse.viz

import android.util.Log
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Keeps the visualiser at an update rate the device can actually hold.
 *
 * A visualiser cannot be tuned once for every phone. The same 256 bars that
 * cost nothing on a flagship are the difference between 60 and 40 fps on a
 * Unisoc tablet with a Mali G52, and a build that always asks for 60 gets
 * neither: it misses the deadline, Choreographer hands back a stuttering
 * 40-something, and the picture looks worse than an honest 30 would.
 *
 * So the rate is not a constant, it is a measurement. Every frame reports how
 * long the last one took; once a second the governor compares what the app is
 * presenting against what it asked for, and steps the visualiser down until the
 * two agree. Stepping down is cheap in appearance and large in cost:
 *
 *  - [L_FULL]  60 updates a second, every bar
 *  - [L_HALF]  30 updates a second, every bar          -- half the FFTs, half the draws
 *  - [L_COARSE] 30 updates a second, half the bars     -- half the geometry again
 *  - [L_MIN]   30 updates a second, a quarter of them  -- the floor
 *
 * 30 is the floor rather than something lower because it is what the desktop
 * build's `spectrum` element runs at natively (`SPECTRUM_INTERVAL_S`): at the
 * bottom of this ladder the Android build is still doing what the desktop does,
 * with a quarter of the bars.
 *
 * Promotion is deliberately reluctant. Dropping to 30 usually *restores* the
 * app's frame rate, which would immediately look like grounds to go back to 60,
 * and the visualiser would spend its life oscillating between the two. So each
 * demotion sets a dwell that doubles, and only after sitting quietly through it
 * does the governor try again.
 */
internal class VizGovernor {

    /** Current step on the ladder. */
    var level: Int = L_FULL
        private set

    /** Frames a second the app is presenting, measured. */
    var displayHz: Float = 60f
        private set

    /** Updates a second the visualiser is producing, measured. */
    var updateHz: Float = 0f
        private set

    private var dtEma = 1.0 / 60.0
    private var framesSinceUpdate = 0
    private var badWindows = 0
    private var skipWindows = 0
    private var windowElapsed = 0.0
    private var updatesThisWindow = 0
    private var dwellSeconds = 0.0
    private var nextDwell = FIRST_DWELL_S
    private var cleanWindows = 0

    /**
     * What the panel is capable of, as Android reports it.
     *
     * Every threshold here is relative to this rather than to 60. A phone in a
     * power-saving 48 Hz mode, or one of the many budget panels that run at 90,
     * is not a device in trouble -- but against a fixed "below 50 fps is bad"
     * rule the 48 Hz one would be driven to the bottom of the ladder on its
     * first second of playback, and the 90 Hz one would never step down at all
     * until it was already dropping a third of its frames.
     */
    var panelHz: Float = 60f
        set(value) {
            field = value.coerceIn(24f, 240f)
        }

    /**
     * Update once every this many displayed frames.
     *
     * Counted in frames rather than measured in milliseconds, because a screen
     * cannot show an update at any other moment: asking a 48 Hz panel for "30
     * a second" gets 24, since the only rates available to it are 48, 24, 16.
     * A frame divisor makes the floor a property of the arithmetic instead of
     * an approximation -- the reduced level takes the *largest* divisor whose
     * rate is still at or above [HALF_HZ], so it never lands below 30 unless
     * the panel itself is below 30.
     *
     *      panel   full rate        reduced rate
     *      48 Hz   /1 = 48/s        /1 = 48/s   (no rate to give back)
     *      60 Hz   /1 = 60/s        /2 = 30/s
     *      90 Hz   /2 = 45/s        /3 = 30/s
     *     120 Hz   /2 = 60/s        /4 = 30/s
     *
     * The panel's *nominal* rate sets that table, but the divisor is then
     * capped by what the device is actually presenting. A phone with a 120 Hz
     * panel that only manages 60 fps would otherwise take the 120 Hz row,
     * divide the 60 frames it really has by four, and show 15 updates a second
     * while believing it was showing 30 -- which is how a floor gets missed.
     *
     * Recomputed once a second along with the rest of the review rather than
     * per frame, so a display rate hovering on a boundary cannot make it
     * alternate from one frame to the next.
     */
    private var activeDivisor = 1

    private fun chooseDivisor(): Int {
        val nominal =
            if (level == L_FULL) ceil(panelHz / FULL_HZ).toInt()
            else floor(panelHz / HALF_HZ).toInt()
        // Floor, not rounding: this cap exists to keep the update rate above
        // the floor, and rounding up would step over it by half a divisor.
        val floorCap = floor(displayHz / MIN_UPDATE_HZ).toInt().coerceAtLeast(1)
        return nominal.coerceAtLeast(1).coerceAtMost(floorCap)
    }

    /** How far to shift the bar count down at this level. */
    val bandShift: Int
        get() = when (level) {
            L_COARSE -> 1
            L_MIN -> 2
            else -> 0
        }

    /**
     * Fold in one displayed frame.
     *
     * @param dtSeconds real time since the previous frame
     * @return true when this frame should carry a visualiser update
     */
    fun onFrame(dtSeconds: Double): Boolean {
        // Clamped before it reaches the average: a single 400 ms hitch from a
        // GC or a cold page is not evidence about what the device can sustain,
        // and letting it into the EMA would demote on one bad frame.
        val dt = dtSeconds.coerceIn(0.0, 0.25)
        dtEma += (dt - dtEma) * 0.1
        displayHz = (1.0 / dtEma.coerceAtLeast(1e-4)).toFloat()

        windowElapsed += dt

        if (windowElapsed >= WINDOW_S) {
            updateHz = (updatesThisWindow / windowElapsed).toFloat()
            review()
            updatesThisWindow = 0
            windowElapsed = 0.0
        }

        if (++framesSinceUpdate < activeDivisor) return false
        framesSinceUpdate = 0
        updatesThisWindow++
        return true
    }

    private fun review() {
        // A window the caller has disowned: something appeared or went away and
        // the frames since are about that, not about this.
        if (skipWindows > 0) {
            skipWindows--
            cleanWindows = 0
            badWindows = 0
            activeDivisor = chooseDivisor()
            return
        }

        if (displayHz >= panelHz * PROMOTE_FRACTION) cleanWindows++ else cleanWindows = 0
        if (displayHz < panelHz * DEGRADE_FRACTION) badWindows++ else badWindows = 0
        activeDivisor = chooseDivisor()

        // Two windows, not one. A single rough second is a garbage collection,
        // a track change or a screen sliding in -- none of which say anything
        // about what this device can hold for the next minute.
        if (badWindows >= BAD_WINDOWS_TO_DEMOTE && level < L_MIN) {
            val from = level
            level++
            cleanWindows = 0
            badWindows = 0
            dwellSeconds = nextDwell
            nextDwell = (nextDwell * 2).coerceAtMost(MAX_DWELL_S)
            activeDivisor = chooseDivisor()
            logLevel(from)
            return
        }
        if (level == L_FULL) {
            // Healthy at the top: forget the history, so a rough patch an hour
            // ago does not make the next recovery slow.
            nextDwell = FIRST_DWELL_S
            return
        }
        if (dwellSeconds > 0) {
            dwellSeconds -= WINDOW_S
            return
        }
        // Climbing back needs evidence, not one good second. At the level below
        // this one the visualiser costs roughly twice as much, so "the panel is
        // fine right now" is circular -- it is fine *because* we stepped down.
        // Simulated against a load that appears and clears, one clean window
        // was enough to make it hunt between levels; three settles it, at the
        // cost of a few seconds of recovery.
        if (cleanWindows >= CLEAN_WINDOWS_TO_PROMOTE) {
            val from = level
            level--
            cleanWindows = 0
            dwellSeconds = PROMOTE_DWELL_S
            activeDivisor = chooseDivisor()
            logLevel(from)
        }
    }

    /**
     * Something on screen changed; ignore the frames either side of it.
     *
     * Opening or closing a full-screen surface costs real frames -- 28 fps
     * presented across the blackout overlay's slide, measured on the tablet --
     * but they are the cost of the transition, not of the visualiser. Judged as
     * evidence they stepped the ladder down three levels in four seconds, and
     * the dwell then held the bars at a quarter count for half a minute after
     * everything was smooth again.
     */
    fun notePerturbation() {
        skipWindows = SKIP_WINDOWS_AFTER_CHANGE
        cleanWindows = 0
        badWindows = 0
        windowElapsed = 0.0
        updatesThisWindow = 0
        dtEma = 1.0 / panelHz.toDouble()
    }

    private fun logLevel(from: Int) {
        Log.i(
            TAG,
            "viz $from -> $level: ${"%.0f".format(displayHz)} fps presented on a" +
                " ${"%.0f".format(panelHz)} Hz panel, now every $activeDivisor frame(s)," +
                " ${SpectrumMapper.VIZ_BANDS shr bandShift} bars",
        )
    }

    fun reset() {
        level = L_FULL
        dtEma = 1.0 / 60.0
        framesSinceUpdate = 0
        badWindows = 0
        skipWindows = 0
        activeDivisor = 1
        windowElapsed = 0.0
        updatesThisWindow = 0
        dwellSeconds = 0.0
        nextDwell = FIRST_DWELL_S
        cleanWindows = 0
    }

    companion object {
        const val L_FULL = 0
        const val L_HALF = 1
        const val L_COARSE = 2
        const val L_MIN = 3

        /** Cap, not a target: a 120 Hz panel gains nothing from 120 spectra. */
        const val FULL_HZ = 60.0

        /** The floor, and the desktop build's native analyser rate. */
        const val HALF_HZ = 30.0

        /**
         * How far below the floor a divisor may land, as a rate.
         *
         * A 60 Hz panel presenting a measured 58 fps is a 60 Hz panel; halving
         * it gives 29 updates a second, and refusing that on the grounds that
         * it is not quite 30 would leave the largest lever on the ladder
         * permanently unavailable to exactly the devices that need it. Ten per
         * cent is enough slack for a panel that drops the occasional frame and
         * far too little to hide a device running at half rate.
         */
        private const val MIN_UPDATE_HZ = 27.0f

        /**
         * Missing frames often enough to be visible: at 0.85 a 60 Hz panel has
         * to fall to 51 fps, which is one dropped frame in six.
         */
        private const val DEGRADE_FRACTION = 0.85f

        /** Only climb back when the panel is essentially clean. */
        private const val PROMOTE_FRACTION = 0.95f

        private const val WINDOW_S = 1.0

        /** How long to sit at a level after stepping down, before trying back. */
        private const val FIRST_DWELL_S = 5.0
        private const val MAX_DWELL_S = 120.0

        /** And after stepping back up, before trying the next step. */
        private const val PROMOTE_DWELL_S = 3.0

        private const val CLEAN_WINDOWS_TO_PROMOTE = 3

        /** Consecutive bad windows before stepping down. */
        private const val BAD_WINDOWS_TO_DEMOTE = 2

        /** Windows to disregard after a visualiser appears or disappears. */
        private const val SKIP_WINDOWS_AFTER_CHANGE = 2

        private const val TAG = "VizGovernor"
    }
}
