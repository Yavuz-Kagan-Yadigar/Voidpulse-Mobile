package org.voidpulse

import android.os.SystemClock
import android.util.Log

/**
 * Where the time goes between the launcher's tap and a library on screen.
 *
 * Startup is a chain of things waiting on each other -- the settings file, the
 * MediaStore query, a SAF listing, the first composition -- and a stopwatch on
 * any one of them says nothing about which one the user is actually waiting
 * for. Every stage marks itself here instead, against one clock, so the answer
 * is a single line of logcat rather than a guess.
 *
 * Silent unless asked for:
 *
 *     adb shell setprop log.tag.VoidPulseBoot INFO
 */
object Boot {

    private const val TAG = "VoidPulseBoot"

    /** Class-load time, which is as close to process start as this can get. */
    private val started = SystemClock.elapsedRealtime()

    private var last = started

    /** Stages already reported, so a recomposition does not repeat one. */
    private val seen = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun mark(stage: String) {
        if (!Log.isLoggable(TAG, Log.INFO)) return
        if (!seen.add(stage)) return
        val now = SystemClock.elapsedRealtime()
        Log.i(TAG, "%5d ms  (+%4d)  %s".format(now - started, now - last, stage))
        last = now
    }
}
