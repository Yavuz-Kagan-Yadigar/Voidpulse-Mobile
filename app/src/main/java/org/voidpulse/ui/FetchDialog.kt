package org.voidpulse.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.voidpulse.net.MetadataSources
import org.voidpulse.ui.theme.VoidTheme
import org.voidpulse.ui.theme.rememberShape
import org.voidpulse.work.FetchLog
import org.voidpulse.work.MetadataFetchWorker

/** Green and red are outcome colours, not theme colours -- as on the desktop. */
private val OkGreen = Color(0xFF55BB55)
private val FailRed = Color(0xFFBB3333)

/**
 * The batch-fetch popup, ported from `_BaseFetchPopup` (fetch_popups.py:26).
 *
 * Same anatomy as the desktop dialog: the Last.fm key with its live green/red
 * verification, a line saying what is about to be checked, the track in flight,
 * a percentage bar, the scrolling per-track log, and Start / Cancel / Force /
 * "Run in background".
 *
 * The log is the reason this exists. A fetch over a few hundred files fails
 * per file for per-file reasons -- no match, artwork already present, no write
 * permission -- and a bare progress counter reports none of them.
 *
 * Closing while a run is going does not stop it: WorkManager keeps going and
 * [FetchLog] keeps recording, so reopening drops straight back into the live
 * run the way the desktop's `_check_and_restore_background` does.
 */
@Composable
fun FetchDialog(
    job: MetadataFetchWorker.Job,
    /** How many tracks the run would cover -- the current library selection. */
    trackCount: Int,
    onStart: (force: Boolean) -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    val p = VoidTheme.palette
    val state by FetchLog.state(job).collectAsState()
    var force by remember { mutableStateOf(false) }
    // Between the tap and the worker's first line there is a gap -- the write
    // permission dialog, then WorkManager scheduling it -- and with Start
    // still live in that gap a second tap replaces the run that was starting.
    var starting by remember { mutableStateOf(false) }
    LaunchedEffect(state.running) { if (state.running) starting = false }
    LaunchedEffect(starting) {
        // A run held back by WorkManager (no network, say) would otherwise
        // leave Start disabled for good.
        if (starting) { delay(8_000); starting = false }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            Modifier
                // Capped, not just proportional: on a tablet 94% of the window
                // is a dialog a foot wide, with the log lines swimming in it.
                // 460 dp is the desktop popup's own minimum width (450 px).
                .fillMaxWidth(0.94f)
                .widthIn(max = 460.dp)
                .background(p.bg2, rememberShape(20.dp))
                .border(1.dp, p.border2, rememberShape(20.dp))
                .padding(horizontal = 18.dp, vertical = 16.dp),
        ) {
            Text(title(job), color = p.fg, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(12.dp))

            // Every popup carries it on the desktop, because Last.fm is a
            // source for covers and tags both and is simply skipped without a
            // key -- silently, which is the part worth fixing here.
            LastFmField()
            Spacer(Modifier.height(10.dp))

            Text(info(job, trackCount), color = p.fg2, fontSize = 12.sp)
            Spacer(Modifier.height(8.dp))

            Text(
                when {
                    state.running -> "[${state.done}/${state.total}]  ${state.current}"
                    starting -> "Starting…"
                    state.result.isNotBlank() -> "Done."
                    else -> " "
                },
                color = p.fg, fontSize = 12.sp,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(8.dp))

            ProgressBar(state)
            Spacer(Modifier.height(10.dp))

            // The log absorbs whatever height is left: a short phone in
            // landscape gets a smaller window onto it rather than a dialog
            // whose buttons are off the bottom of the screen.
            LogBox(
                state.entries,
                Modifier.weight(1f, fill = false).heightIn(min = 96.dp, max = 160.dp),
            )

            if (state.result.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(state.result, color = p.fg2, fontSize = 11.sp)
            }

            Spacer(Modifier.height(12.dp))
            // Its own line, unlike the desktop's single button row: on a phone
            // the four controls together are wider than the dialog, and a Row
            // lays the surplus past the edge rather than wrapping it.
            //
            // Only meaningful at Start -- the desktop copies the checkbox into
            // `self._force` there (fetch_popups.py:277) -- so it is dead while
            // a run is going rather than quietly ignored.
            ForceCheck(force, enabled = !state.running) { force = it }
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                PillButton(
                    "Start",
                    enabled = !state.running && !starting && trackCount > 0,
                ) { starting = true; onStart(force) }
                Spacer(Modifier.width(6.dp))
                PillButton("Cancel", enabled = state.running) { starting = false; onCancel() }
                Spacer(Modifier.weight(1f))
                PillButton(
                    // Two lines while it is running, as in the desktop dialog:
                    // on one line the label is wider than what is left of a
                    // phone's dialog after Start and Cancel.
                    if (state.running) "Run in\nbackground" else "Close",
                    onClick = onDismiss,
                )
            }
        }
    }
}

private fun title(job: MetadataFetchWorker.Job): String = when (job) {
    MetadataFetchWorker.Job.COVER -> "Fetch Cover Art"
    MetadataFetchWorker.Job.TAGS -> "Fetch Missing Tags"
    MetadataFetchWorker.Job.LYRICS -> "Fetch Lyrics"
    MetadataFetchWorker.Job.GAIN -> "Measure Loudness (ReplayGain)"
}

private fun info(job: MetadataFetchWorker.Job, count: Int): String = when (job) {
    // No pre-scan: reading every file's tags to count what is missing costs
    // exactly as much as the fetch itself, so the desktop does not do it
    // either (fetch_popups.py:470) -- the log reports what was skipped.
    MetadataFetchWorker.Job.COVER ->
        "$count tracks will be scanned for missing cover art; those with cover art are skipped."
    MetadataFetchWorker.Job.TAGS ->
        "$count tracks will be scanned for missing tags; those with title, artist and album " +
            "filled are skipped."
    MetadataFetchWorker.Job.LYRICS ->
        "$count tracks will be scanned for missing lyrics; those with embedded lyrics are skipped."
    MetadataFetchWorker.Job.GAIN ->
        "$count tracks will be measured; those with a gain tag are skipped. Each track is " +
            "decoded once at full speed, usually in under a second."
}

/**
 * The Last.fm key, verified the moment it is complete.
 *
 * The desktop tests it as soon as the field hits 32 characters and paints the
 * border green or red (fetch_popups.py:157). Same here, and the key is written
 * straight into the shared setting, so it is the same key the settings sheet
 * shows and the worker uses.
 */
@Composable
private fun LastFmField() {
    val p = VoidTheme.palette
    val key by UiSettings.lastFmApiKey.collectAsState()
    var valid by remember { mutableStateOf<Boolean?>(null) }

    LaunchedEffect(key) {
        if (key.length != 32) {
            valid = null
            return@LaunchedEffect
        }
        // A short settle: the field is typed into, or pasted, and firing on
        // every intermediate 32-character state would be a request each.
        delay(250)
        valid = withContext(Dispatchers.IO) { MetadataSources.testLastFmKey(key) }
    }

    val border = when (valid) {
        true -> OkGreen
        false -> FailRed
        null -> p.border
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Last.fm key:", Modifier.width(78.dp), color = p.fg2, fontSize = 11.sp)
        BasicTextField(
            value = key,
            onValueChange = { UiSettings.lastFmApiKey.value = it.trim() },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            textStyle = TextStyle(color = p.fg, fontSize = 12.sp),
            cursorBrush = SolidColor(p.accent),
            modifier = Modifier
                .weight(1f)
                .height(34.dp)
                .background(p.bg3, rememberShape(10.dp))
                .border(if (valid == null) 1.dp else 2.dp, border, rememberShape(10.dp))
                .padding(horizontal = 8.dp),
            decorationBox = { inner ->
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterStart) {
                    if (key.isEmpty()) {
                        Text("API key (optional)", color = p.fg2, fontSize = 12.sp)
                    }
                    inner()
                }
            },
        )
    }
}

/** Track, fill and centred percentage -- the desktop's QProgressBar. */
@Composable
private fun ProgressBar(state: FetchLog.State) {
    val p = VoidTheme.palette
    val shape = rememberShape(8.dp)
    Box(
        Modifier
            .fillMaxWidth()
            .height(22.dp)
            .background(p.bg3, shape)
            .border(1.dp, p.border, shape)
            .clip(shape),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .fillMaxWidth(state.fraction.coerceIn(0f, 1f))
                .fillMaxHeight()
                .background(p.accent, shape)
                .align(Alignment.CenterStart),
        )
        Text("%d%%".format((state.fraction * 100).toInt()), color = p.fg, fontSize = 11.sp)
    }
}

/**
 * The scrolling log.
 *
 * Pinned to the bottom while it is being written -- but only while the user has
 * not scrolled up to read something, which auto-scrolling would yank away.
 *
 * Not monospace, tempting as it is for the `OK` / `FAIL` column: the system
 * monospace face on this device has no Turkish glyphs, so every ö, ş and ı in
 * a file name came out as a missing-glyph box. The theme font renders them.
 */
@Composable
private fun LogBox(entries: List<FetchLog.Entry>, modifier: Modifier = Modifier) {
    val p = VoidTheme.palette
    val listState = rememberLazyListState()
    val shape = rememberShape(10.dp)

    val atBottom by remember {
        derivedStateOf {
            val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()
            last == null || last.index >= listState.layoutInfo.totalItemsCount - 2
        }
    }
    LaunchedEffect(entries.size) {
        if (entries.isNotEmpty() && atBottom) listState.scrollToItem(entries.lastIndex)
    }

    LazyColumn(
        state = listState,
        modifier = modifier
            .fillMaxWidth()
            .background(p.bg, shape)
            .border(1.dp, p.border, shape)
            .padding(vertical = 4.dp),
    ) {
        items(entries) { entry ->
            Text(
                entry.text,
                color = when (entry.level) {
                    FetchLog.Level.OK -> OkGreen
                    FetchLog.Level.SKIP -> p.fg2
                    FetchLog.Level.FAIL -> FailRed
                },
                fontSize = 11.sp,
                lineHeight = 14.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 1.dp),
            )
        }
    }
}

@Composable
private fun PillButton(
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val p = VoidTheme.palette
    val shape = rememberShape(16.dp)
    Box(
        Modifier
            .clip(shape)
            .background(p.bg3)
            .border(1.dp, if (enabled) p.border else p.bg3, shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (enabled) p.fg else p.fg2.copy(alpha = 0.45f),
            fontSize = 12.sp,
            lineHeight = 14.sp,
        )
    }
}

@Composable
private fun ForceCheck(checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    val p = VoidTheme.palette
    val shape = rememberShape(5.dp)
    Row(
        Modifier.clickable(enabled = enabled) { onChange(!checked) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(15.dp)
                .background(if (checked) p.accent else Color.Transparent, shape)
                .border(1.dp, if (enabled) p.border2 else p.border, shape),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            "Force (re-fetch everything)",
            color = if (enabled) p.fg2 else p.fg2.copy(alpha = 0.45f),
            fontSize = 11.sp,
        )
    }
}
