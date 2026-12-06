package org.voidpulse.lyrics

/** One timed lyric line. */
data class LrcLine(val timeMs: Int, val text: String)

/**
 * LRC parsing, ported from `lyrics.py:21-45`.
 */
object Lrc {

    // Seconds may be written mm:ss.cc or mm:ss:cc -- both are in the wild.
    private val STAMP = Regex("""\[(\d+):(\d+(?:[.:]\d+)?)]""")

    /**
     * Parse LRC text into time-sorted lines, or null if it carries no stamps.
     *
     * A line may hold several timestamps -- `[00:12.00][01:45.00]Chorus` is how
     * LRC files avoid repeating a chorus -- so every leading stamp becomes its
     * own entry. Matching only the first would lose the later timing *and*
     * leave its bracket sitting in the displayed text.
     */
    fun parse(text: String): List<LrcLine>? {
        val out = ArrayList<LrcLine>()
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            val stamps = ArrayList<Int>()
            var pos = 0
            while (true) {
                val m = STAMP.matchAt(line, pos) ?: break
                val minutes = m.groupValues[1].toIntOrNull() ?: break
                val seconds = m.groupValues[2].replace(':', '.').toDoubleOrNull() ?: break
                stamps += minutes * 60_000 + Math.round(seconds * 1000).toInt()
                pos = m.range.last + 1
            }
            // No stamps: a metadata line like [ar:...] or plain text.
            if (stamps.isEmpty()) continue
            val body = line.substring(pos).trim()
            for (ms in stamps) out += LrcLine(ms, body)
        }
        return if (out.isEmpty()) null else out.sortedBy { it.timeMs }
    }

    /** True when [text] looks like LRC rather than plain lyrics. */
    fun isSynced(text: String): Boolean = parse(text) != null

    /** Index of the line active at [positionMs], or -1 before the first. */
    fun activeIndex(lines: List<LrcLine>, positionMs: Int): Int {
        if (lines.isEmpty() || positionMs < lines[0].timeMs) return -1
        // Binary search: this runs on every position tick.
        var lo = 0
        var hi = lines.size - 1
        var found = 0
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            if (lines[mid].timeMs <= positionMs) {
                found = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return found
    }
}
