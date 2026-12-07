package org.voidpulse.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.withContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.work.WorkInfo
import androidx.work.WorkManager
import org.voidpulse.ui.theme.VoidTheme
import org.voidpulse.work.FetchLog
import org.voidpulse.work.MetadataFetchWorker

/**
 * Live progress for the batch fetch jobs.
 *
 * The popup ([FetchDialog]) is where the detail lives; this is what is left on
 * screen once it has been sent to the background, so it stays a one-line strip.
 * Tapping it opens the popup again on the job it is reporting -- otherwise a
 * backgrounded run has no way back to its own log.
 */
@Composable
fun FetchProgressBar(
    onOpen: (MetadataFetchWorker.Job) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val p = VoidTheme.palette

    // `WorkManager.getInstance` is not a getter: the first call builds the
    // whole library -- a Room database, its executors, its schedulers -- and
    // measured 1.2 seconds on the test tablet. Doing that from `remember` put
    // it on the main thread *during the first composition*, ahead of every
    // effect the app has, so the library scan could not even start until
    // WorkManager was up. Nothing on this strip needs it before there is a job
    // to report, so it is built off the main thread and the strip stays empty
    // until it is ready.
    val manager by produceState<WorkManager?>(initialValue = null, context) {
        value = withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { WorkManager.getInstance(context) }.getOrNull()
        }
    }

    val infos by produceState(initialValue = emptyList<WorkInfo>(), manager) {
        val wm = manager ?: return@produceState
        val names = MetadataFetchWorker.Job.entries.map(MetadataFetchWorker::uniqueName)
        kotlinx.coroutines.flow.combine(
            names.map { wm.getWorkInfosForUniqueWorkFlow(it) }
        ) { arrays -> arrays.toList().flatten() }.collect { value = it }
    }

    val running = infos.filter { it.state == WorkInfo.State.RUNNING }
    val finished = infos.lastOrNull { it.state == WorkInfo.State.SUCCEEDED }
    var dismissedAt by remember { mutableStateOf<String?>(null) }

    // WorkManager keeps a finished job's record for days, so a bare
    // "SUCCEEDED exists" test put last week's summary back on screen at every
    // launch. [FetchLog] only remembers this session's runs, which is what a
    // summary strip is for.
    //
    // Collected, not read: the worker writes its summary and then finishes, so
    // reading `.value` during composition raced the WorkInfo that triggered
    // the recomposition and could leave the strip blank until something else
    // recomposed it.
    val finishedJob = finished?.let(::jobOf)
    val logState by remember(finishedJob) {
        finishedJob?.let { FetchLog.state(it) }
            ?: kotlinx.coroutines.flow.MutableStateFlow(FetchLog.State())
    }.collectAsStateWithLifecycle()
    val summary = logState.result
    val showSummary = finished != null && summary.isNotBlank() &&
        finished.id.toString() != dismissedAt

    AnimatedVisibility(visible = running.isNotEmpty() || showSummary, modifier = modifier) {
        Column(Modifier.fillMaxWidth().background(p.bg3)) {
            if (running.isNotEmpty()) {
                val info = running.first()
                val done = info.progress.getInt(MetadataFetchWorker.KEY_PROGRESS, 0)
                val total = info.progress.getInt(MetadataFetchWorker.KEY_TOTAL, 0)
                val job = jobOf(info)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { job?.let(onOpen) }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        job?.let(MetadataFetchWorker::label) ?: "Fetching",
                        Modifier.weight(1f),
                        color = p.fg, fontSize = 12.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    Text("$done / $total", color = p.fg2, fontSize = 11.sp)
                    Spacer(Modifier.width(10.dp))
                    // The desktop's fetch popups have a Cancel button; a batch
                    // over a few hundred files with no way to stop it is a
                    // trap, and the worker already checks `isStopped` between
                    // sources so it stops promptly rather than at the end.
                    Icon(
                        Icons.Default.Close,
                        "Cancel",
                        tint = p.fg2,
                        modifier = Modifier
                            .size(16.dp)
                            .clickable {
                                val wm = manager ?: return@clickable
                                MetadataFetchWorker.Job.entries.forEach {
                                    wm.cancelUniqueWork(MetadataFetchWorker.uniqueName(it))
                                }
                            },
                    )
                }
                LinearProgressIndicator(
                    progress = { if (total > 0) done.toFloat() / total else 0f },
                    modifier = Modifier.fillMaxWidth().height(2.dp),
                    color = p.accent,
                    trackColor = p.border,
                    drawStopIndicator = {},
                )
            } else if (finished != null) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        summary,
                        Modifier.weight(1f),
                        color = p.fg2, fontSize = 12.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    Icon(
                        Icons.Default.Close, "Close",
                        tint = p.fg2,
                        modifier = Modifier
                            .size(16.dp)
                            .clickable { dismissedAt = finished.id.toString() },
                    )
                }
            }
        }
    }
}

/**
 * Which job a [WorkInfo] belongs to.
 *
 * Matched on the tag the enqueue adds, not on the unique work name: that name
 * is not part of a WorkInfo, which is why this used to label every run "Searching
 * for tags" regardless of what was running.
 */
private fun jobOf(info: WorkInfo): MetadataFetchWorker.Job? =
    MetadataFetchWorker.Job.entries.firstOrNull { job ->
        MetadataFetchWorker.uniqueName(job) in info.tags
    }
