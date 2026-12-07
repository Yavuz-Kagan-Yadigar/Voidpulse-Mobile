package org.voidpulse.work

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import org.voidpulse.R
import org.voidpulse.lyrics.LyricsSources
import org.voidpulse.net.MetadataSources
import org.voidpulse.audio.LoudnessAnalyzer
import org.voidpulse.tags.TagIo
import org.voidpulse.tags.WriteResult

/**
 * Batch cover / tag / lyrics fetching.
 *
 * Replaces the four `Library*FetchWorker` classes in `fetch_popups.py`, which
 * are QObjects driven by a dialog and stop when the window closes. WorkManager
 * survives the UI going away -- the desktop build had to hand-manage that
 * (`_check_and_restore_background`, fetch_popups.py:224); here it is the
 * default, which is what you want when tagging a few hundred files.
 *
 * Per-track outcomes go to [FetchLog] as they happen, so the popup shows the
 * same running log the desktop dialog does instead of a bare counter.
 */
class MetadataFetchWorker(
    context: Context,
    params: androidx.work.WorkerParameters,
) : CoroutineWorker(context, params) {

    enum class Job { COVER, TAGS, LYRICS, GAIN }

    /** One queued track: what to open, and what to call it in the log. */
    data class Item(val uri: Uri, val name: String)

    /** What one track turned into, with the sentence the log line needs. */
    private sealed interface Step {
        data class Wrote(val detail: String = "") : Step
        data class Skipped(val reason: String) : Step
        data class Failed(val reason: String) : Step
        data class NeedsPermission(val reason: String) : Step
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val job = runCatching { Job.valueOf(inputData.getString(KEY_JOB).orEmpty()) }
            .getOrNull() ?: return@withContext Result.failure()
        val queue = readQueue(applicationContext, job)
        if (queue.isEmpty()) return@withContext Result.success()

        MetadataSources.lastFmApiKey = inputData.getString(KEY_LASTFM_KEY).orEmpty()
        val force = inputData.getBoolean(KEY_FORCE, false)

        var found = 0
        var needsPermission = 0
        var processed = 0
        var skipped = 0
        FetchLog.start(job, queue.size)
        try {
            var lastReport = 0L
            queue.forEachIndexed { index, item ->
                if (isStopped) return@forEachIndexed
                // Rate-limited, and deliberately not per track. Both of these
                // are expensive out of proportion to what they say: the
                // notification is a binder round trip the platform itself
                // throttles, and `setProgress` is a row written into
                // WorkManager's Room database. A library-wide run is thousands
                // of tracks, so per track that was thousands of database
                // writes and notification posts for a counter nobody can read
                // changing that fast. The running log ([FetchLog]) is in
                // memory and stays per track.
                val now = android.os.SystemClock.elapsedRealtime()
                if (index == 0 || now - lastReport >= REPORT_INTERVAL_MS) {
                    lastReport = now
                    setForeground(foregroundInfo(job, index, queue.size))
                    setProgress(workDataOf(KEY_PROGRESS to index, KEY_TOTAL to queue.size))
                }
                FetchLog.progress(job, index + 1, queue.size, item.name)

                when (val step = runCatching { processOne(job, item.uri, force) }
                    .getOrElse { Step.Failed(it.message ?: it.javaClass.simpleName) }) {
                    is Step.Wrote -> {
                        found++
                        FetchLog.add(job, "OK    ${item.name}${step.detail}", FetchLog.Level.OK)
                    }
                    // Only with Force on. Without it a skip is the normal
                    // case -- most of the library already has what is being
                    // fetched -- and hundreds of "already there" lines bury
                    // the handful that actually say something. With Force on
                    // a skip is a surprise, so then it is worth a line.
                    is Step.Skipped -> {
                        skipped++
                        if (force) {
                            FetchLog.add(
                                job, "SKIP  ${item.name} — ${step.reason}", FetchLog.Level.SKIP,
                            )
                        }
                    }
                    is Step.NeedsPermission -> {
                        needsPermission++
                        FetchLog.add(job, "PERM  ${item.name} — ${step.reason}", FetchLog.Level.FAIL)
                    }
                    // Not while stopping: cancelling mid-track surfaces as a
                    // "Job was cancelled" failure on whatever was in flight,
                    // which reads as the track's own fault.
                    is Step.Failed ->
                        if (!isStopped) {
                            FetchLog.add(
                                job, "FAIL  ${item.name} — ${step.reason}", FetchLog.Level.FAIL,
                            )
                        }
                }
                processed = index + 1
            }
        } finally {
            // Cancelling the work cancels this coroutine, so the loop can stop
            // anywhere -- including inside a network call, which never returns
            // to the `isStopped` check. `stopped` is a no-op once the run has
            // reported its own outcome, so a normal finish is left alone.
            FetchLog.stopped(job, "Cancelled — $processed/${queue.size}, $found results")
        }
        if (isStopped) return@withContext Result.success(summary(found, processed, needsPermission))
        // Artwork written into the files makes every cached cover for them a
        // lie -- including the empty-file notes saying they had none.
        if (job == Job.COVER && found > 0) {
            org.voidpulse.library.CoverLoader.clearDisk(applicationContext)
        }
        // Same for the scan's own memory of what these files said.
        if (job == Job.TAGS && found > 0) {
            org.voidpulse.library.FolderTagCache.clear(applicationContext)
        }
        setProgress(workDataOf(KEY_PROGRESS to queue.size, KEY_TOTAL to queue.size))
        FetchLog.finish(job, finishedMessage(job, found, queue.size, needsPermission, skipped))
        Result.success(summary(found, queue.size, needsPermission))
    }

    private fun finishedMessage(
        job: Job,
        found: Int,
        total: Int,
        denied: Int,
        skipped: Int,
    ): String {
        val head = when (job) {
            Job.COVER -> "Found cover art for $found of $total tracks."
            Job.TAGS -> "Updated tags for $found of $total tracks."
            Job.LYRICS -> "Embedded lyrics for $found of $total tracks."
            Job.GAIN -> "Measured gain for $found of $total tracks."
        }
        // The skipped count belongs in the summary even though the lines
        // themselves are hidden: without it a library that already has
        // everything reports "0" over an empty log, which reads as a run that
        // failed rather than one with nothing to do.
        return buildString {
            append(head)
            if (skipped > 0) append("  ($skipped skipped)")
            if (denied > 0) append("  ($denied awaiting file write permission)")
        }
    }

    private suspend fun processOne(job: Job, uri: Uri, force: Boolean): Step {
        // Existing tags are the search terms; without artist or title there is
        // nothing to look up, so skip rather than guess from the filename.
        val info = TagIo.readTags(applicationContext, uri)
            ?: return Step.Failed("could not read tags")
        // A failure, not a skip: nothing can be looked up for this file and
        // the user is the only one who can fix it, so it stays in the log
        // whether or not Force is on.
        if (job != Job.GAIN && info.artist.isBlank() && info.title.isBlank()) {
            return Step.Failed("no artist/title to search with")
        }

        val detail: String
        val result: WriteResult = when (job) {
            Job.COVER -> {
                // Never overwrite existing art -- unless the user asked for it
                // with Force, which is what that checkbox means.
                if (info.hasPicture && !force) return Step.Skipped("cover already present")
                val bytes = MetadataSources.fetchCover(
                    info.artist, info.title, info.album, stop = { isStopped },
                ) ?: return Step.Failed("no cover in sources")
                detail = "  [%d KB]".format(bytes.size / 1024)
                TagIo.embedCover(applicationContext, uri, bytes)
            }
            Job.TAGS -> {
                val complete = info.title.isNotBlank() && info.artist.isNotBlank() &&
                    info.album.isNotBlank()
                if (complete && !force) return Step.Skipped("tags complete")
                val tags = MetadataSources.lookupTags(
                    info.artist, info.title, stop = { isStopped },
                )
                if (tags.isEmpty) return Step.Failed("no online match")
                // Only fill blanks: an online guess must not overwrite a tag
                // the user has already curated. Force is the exception, and
                // then only where the lookup actually returned something.
                val title = (if (force) tags.title else info.title.ifBlank { tags.title })
                    .takeIf { it.isNotBlank() && it != info.title }
                val artist = (if (force) tags.artist else info.artist.ifBlank { tags.artist })
                    .takeIf { it.isNotBlank() && it != info.artist }
                val album = (if (force) tags.album else info.album.ifBlank { tags.album })
                    .takeIf { it.isNotBlank() && it != info.album }
                val year = if (info.year == 0 || force) tags.date.toIntOrNull() ?: -1 else -1
                val filled = buildList {
                    title?.let { add("title=$it") }
                    artist?.let { add("artist=$it") }
                    album?.let { add("album=$it") }
                    if (year > 0 && year != info.year) add("year=$year")
                }
                if (filled.isEmpty()) return Step.Skipped("no new info")
                detail = "  [${filled.joinToString(", ")}]"
                TagIo.writeTags(
                    applicationContext, uri,
                    title = title, artist = artist, album = album, year = year,
                )
            }
            Job.LYRICS -> {
                // The desktop skips tracks that already carry lyrics
                // (fetch_popups.py's lyrics worker); fetching for all of them
                // was both slower and a way to lose hand-edited words.
                val existing = TagIo.readLyrics(applicationContext, uri)?.trim()
                // "null" counts as empty: earlier runs wrote that string into
                // files whenever LrcLib answered with a JSON null, and those
                // files would otherwise be skipped forever as already done.
                val hasLyrics = !existing.isNullOrBlank() &&
                    !existing.equals("null", ignoreCase = true)
                if (!force && hasLyrics) return Step.Skipped("lyrics already embedded")
                val lyrics = LyricsSources.fetch(
                    info.artist, info.title, info.album, (info.lengthMs / 1000).toInt(),
                )
                val text = lyrics.synced
                    ?.joinToString("\n") { line ->
                        val cs = line.timeMs / 10
                        "[%02d:%02d.%02d]%s".format(
                            cs / 6000, (cs / 100) % 60, cs % 100, line.text,
                        )
                    }
                    ?: lyrics.plain
                if (text.isNullOrBlank()) return Step.Failed("no lyrics in sources")
                val kind = if (lyrics.synced != null) "synced" else "plain"
                detail = "  [${lyrics.source.ifBlank { "?" }}, $kind]"
                TagIo.embedLyrics(applicationContext, uri, text)
            }
            Job.GAIN -> {
                // A file that already carries a gain is left alone, the way the
                // cover job refuses to overwrite existing art: measuring is
                // cheap to redo, but a tag the user (or another tool) wrote is
                // theirs.
                if (info.replayGainTrackDb != null && !force) {
                    return Step.Skipped("gain tag already present")
                }
                val measured = LoudnessAnalyzer().analyse(applicationContext, uri)
                    ?: return Step.Failed("could not decode")
                detail = "  [%+.2f dB]".format(measured.gainDb)
                TagIo.writeReplayGain(
                    applicationContext, uri, measured.gainDb, measured.peak,
                )
            }
        }
        return when (result) {
            is WriteResult.Success -> Step.Wrote(detail)
            is WriteResult.NeedsPermission -> Step.NeedsPermission("no permission to write to file")
            is WriteResult.Failed -> Step.Failed(result.reason.ifBlank { "could not write" })
        }
    }

    private fun summary(found: Int, processed: Int, needsPermission: Int): Data =
        workDataOf(
            KEY_FOUND to found,
            KEY_PROCESSED to processed,
            KEY_NEEDS_PERMISSION to needsPermission,
        )

    /** Created once per run rather than once per track; see the loop above. */
    private var channelReady = false

    private fun foregroundInfo(job: Job, index: Int, total: Int): ForegroundInfo {
        if (!channelReady) {
            channelReady = true
            val manager = applicationContext
                .getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            // minSdk is 26, so the channel is always required.
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Metadata", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setContentTitle(label(job))
            .setContentText("$index / $total")
            .setSmallIcon(R.drawable.ic_stat_voidpulse)
            .setProgress(total, index, false)
            .setOngoing(true)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        const val KEY_JOB = "job"
        const val KEY_LASTFM_KEY = "lastfm"
        const val KEY_FORCE = "force"
        const val KEY_PROGRESS = "progress"
        const val KEY_TOTAL = "total"
        const val KEY_FOUND = "found"
        const val KEY_PROCESSED = "processed"
        const val KEY_NEEDS_PERMISSION = "needsPermission"

        private const val CHANNEL = "voidpulse_metadata"
        private const val NOTIFICATION_ID = 4201

        /** How often the notification and WorkManager's progress row are updated. */
        private const val REPORT_INTERVAL_MS = 500L

        fun label(job: Job): String = when (job) {
            Job.COVER -> "Searching for cover art"
            Job.TAGS -> "Searching for tags"
            Job.LYRICS -> "Searching for lyrics"
            Job.GAIN -> "Measuring loudness"
        }

        fun uniqueName(job: Job): String = "voidpulse-fetch-${job.name}"

        /**
         * The queue lives in a file, not in the request's input data.
         *
         * `Data` is capped at 10 KB (`Data.MAX_DATA_BYTES`) and a `content://`
         * media URI is around 45 bytes, so a library-wide fetch -- the only
         * kind anyone runs -- threw on `build()` at roughly two hundred
         * tracks. A file has no such ceiling and, unlike an in-memory handoff,
         * still reads back after WorkManager restarts the worker.
         */
        private fun queueFile(context: Context, job: Job) =
            File(context.filesDir, "fetch-queue-${job.name}.tsv")

        private fun readQueue(context: Context, job: Job): List<Item> =
            runCatching {
                queueFile(context, job).readLines().mapNotNull { line ->
                    if (line.isBlank()) return@mapNotNull null
                    val tab = line.indexOf('\t')
                    if (tab < 0) Item(Uri.parse(line), line)
                    else Item(Uri.parse(line.substring(0, tab)), line.substring(tab + 1))
                }
            }.getOrDefault(emptyList())

        /** Unique per job type, so a second request replaces rather than doubles up. */
        fun enqueue(
            context: Context,
            job: Job,
            items: List<Item>,
            lastFmKey: String = "",
            force: Boolean = false,
        ) {
            runCatching {
                queueFile(context, job).writeText(
                    items.joinToString("\n") { "${it.uri}\t${it.name.replace('\t', ' ')}" }
                )
            }
            val request = OneTimeWorkRequestBuilder<MetadataFetchWorker>()
                .setInputData(
                    workDataOf(
                        KEY_JOB to job.name,
                        KEY_LASTFM_KEY to lastFmKey,
                        KEY_FORCE to force,
                    )
                )
                // The unique name is not a tag by default -- it lives in
                // WorkManager's own name table -- so a WorkInfo carries no
                // hint of which job it is. The progress strip needs that to
                // label itself and to reopen the right popup.
                .addTag(uniqueName(job))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                uniqueName(job),
                androidx.work.ExistingWorkPolicy.REPLACE,
                request,
            )
        }

        fun cancel(context: Context, job: Job) {
            WorkManager.getInstance(context).cancelUniqueWork(uniqueName(job))
        }
    }
}
