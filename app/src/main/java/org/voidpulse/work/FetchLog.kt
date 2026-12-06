package org.voidpulse.work

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * The running commentary a batch fetch produces, one state per job type.
 *
 * The desktop keeps this inside the dialog (`fetch_popups.py`): a scrolling
 * list of `OK <track>` / `FAIL <track>` lines that the worker appends to as it
 * goes. WorkManager cannot carry it -- `setProgress` holds only the latest
 * `Data` and that is capped at 10 KB -- so the log lives here instead, in the
 * app process the worker already runs in, and the dialog observes it.
 *
 * Losing the log when the process dies is the same deal the desktop makes: its
 * log does not survive a restart either. What must survive -- the work itself
 * and its progress -- is WorkManager's job, not this object's.
 */
object FetchLog {

    /** How a single track turned out. Colours the line, as on the desktop. */
    enum class Level { OK, SKIP, FAIL }

    data class Entry(val text: String, val level: Level)

    data class State(
        val running: Boolean = false,
        /** Tracks completed so far, 1-based while a track is in flight. */
        val done: Int = 0,
        val total: Int = 0,
        /** The track being worked on right now. */
        val current: String = "",
        val entries: List<Entry> = emptyList(),
        /** The closing summary, once there is one. */
        val result: String = "",
    ) {
        val fraction: Float get() = if (total > 0) done.toFloat() / total else 0f
    }

    /**
     * Bounded: a library-wide fetch is tens of thousands of lines, and the
     * dialog shows a 140 dp window onto the tail of it. The oldest lines are
     * dropped in blocks rather than one at a time so a big run does not copy
     * the whole list on every single track.
     */
    private const val MAX_ENTRIES = 600
    private const val TRIM_TO = 400

    private val flows: Map<MetadataFetchWorker.Job, MutableStateFlow<State>> =
        MetadataFetchWorker.Job.entries.associateWith { MutableStateFlow(State()) }

    fun state(job: MetadataFetchWorker.Job): StateFlow<State> = flows.getValue(job)

    fun start(job: MetadataFetchWorker.Job, total: Int) {
        flows.getValue(job).value = State(running = true, total = total)
    }

    fun progress(job: MetadataFetchWorker.Job, done: Int, total: Int, current: String) {
        flows.getValue(job).update {
            it.copy(running = true, done = done, total = total, current = current)
        }
    }

    fun add(job: MetadataFetchWorker.Job, text: String, level: Level) {
        flows.getValue(job).update { s ->
            val next = if (s.entries.size >= MAX_ENTRIES) {
                s.entries.takeLast(TRIM_TO - 1) + Entry(text, level)
            } else {
                s.entries + Entry(text, level)
            }
            s.copy(entries = next)
        }
    }

    fun finish(job: MetadataFetchWorker.Job, result: String) {
        flows.getValue(job).update {
            it.copy(running = false, done = it.total, current = "", result = result)
        }
    }

    /**
     * A cancelled run keeps its progress: the log is the point of the popup.
     *
     * A no-op once the run has already reported an outcome, so the worker can
     * call this from a `finally` without overwriting the summary of a run that
     * completed normally.
     */
    fun stopped(job: MetadataFetchWorker.Job, result: String) {
        flows.getValue(job).update {
            if (!it.running) it else it.copy(running = false, current = "", result = result)
        }
    }
}
