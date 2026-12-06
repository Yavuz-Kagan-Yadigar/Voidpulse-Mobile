package org.voidpulse.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.voidpulse.library.Track
import org.voidpulse.tags.TagIo
import org.voidpulse.tags.WriteResult
import org.voidpulse.ui.theme.VoidTheme
import org.voidpulse.ui.theme.rememberShape

/**
 * Tag editor, ported from `dialogs_edit.py`'s TagEditDialog.
 *
 * Fields are loaded from the file itself rather than from the library index:
 * the index carries what MediaStore scraped, which can lag what is actually in
 * the tags -- and this dialog writes back into those tags.
 *
 * Artwork is edited here too, as it is on the desktop: a preview with "set from
 * file", "search online" and "remove" beside it. Cover changes are applied on
 * Save with the rest, so backing out of the dialog backs out of everything --
 * the desktop keeps the same `_cover_action` pending state for that reason.
 */
@Composable
fun TagEditDialog(
    track: Track,
    onSaved: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var title by remember { mutableStateOf(track.title) }
    var artist by remember { mutableStateOf(track.artist) }
    var album by remember { mutableStateOf(track.album) }
    var genre by remember { mutableStateOf("") }
    var year by remember { mutableStateOf(if (track.year > 0) track.year.toString() else "") }
    var loading by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    // 'keep' until the user touches the artwork; the bytes ride along until Save.
    var coverAction by remember { mutableStateOf(CoverAction.KEEP) }
    var newCover by remember { mutableStateOf<ByteArray?>(null) }
    var coverBusy by remember { mutableStateOf(false) }
    var tagsBusy by remember { mutableStateOf(false) }
    var lyricsBusy by remember { mutableStateOf(false) }
    val currentCover = org.voidpulse.library.rememberCover(track).value

    val pickCover = rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val bytes = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openInputStream(uri)?.use { it.readBytes() } }
                    .getOrNull()
            }
            if (bytes == null) error = "Görsel okunamadı"
            else {
                newCover = bytes
                coverAction = CoverAction.SET
            }
        }
    }

    LaunchedEffect(track.id) {
        val info = withContext(Dispatchers.IO) { TagIo.readTags(context, track.uri) }
        if (info != null) {
            title = info.title
            artist = info.artist
            album = info.album
            genre = info.genre
            year = if (info.year > 0) info.year.toString() else ""
        }
        loading = false
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Etiketleri düzenle") },
        text = {
            if (loading) {
                Box(Modifier.fillMaxWidth().height(120.dp), Alignment_Center) {
                    CircularProgressIndicator(color = VoidTheme.palette.accent)
                }
            } else {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    CoverEditor(
                        cover = currentCover,
                        pendingBytes = newCover,
                        action = coverAction,
                        busy = coverBusy,
                        onPick = { pickCover.launch(arrayOf("image/*")) },
                        onSearch = {
                            coverBusy = true
                            scope.launch {
                                val bytes = withContext(Dispatchers.IO) {
                                    org.voidpulse.net.MetadataSources.fetchCover(
                                        artist.ifBlank { track.artist },
                                        title.ifBlank { track.title },
                                        album.ifBlank { track.album },
                                    )
                                }
                                coverBusy = false
                                if (bytes == null) error = "Kapak bulunamadı"
                                else { newCover = bytes; coverAction = CoverAction.SET }
                            }
                        },
                        onRemove = { newCover = null; coverAction = CoverAction.REMOVE },
                    )
                    Spacer(Modifier.height(10.dp))
                    // Fills blanks only, exactly as the desktop's Auto-fill does
                    // (dialogs_edit.py:305) -- a guess must not overwrite a tag
                    // the user has already curated.
                    DialogButton(
                        if (tagsBusy) "Aranıyor…" else "Etiketleri otomatik doldur",
                        enabled = !tagsBusy,
                    ) {
                        tagsBusy = true
                        scope.launch {
                            val tags = withContext(Dispatchers.IO) {
                                org.voidpulse.net.MetadataSources.lookupTags(
                                    artist.ifBlank { track.artist },
                                    title.ifBlank { track.title },
                                )
                            }
                            tagsBusy = false
                            if (title.isBlank() && tags.title.isNotBlank()) title = tags.title
                            if (artist.isBlank() && tags.artist.isNotBlank()) artist = tags.artist
                            if (album.isBlank() && tags.album.isNotBlank()) album = tags.album
                            if (year.isBlank() && tags.date.isNotBlank()) year = tags.date
                            if (tags.isEmpty) error = "Sonuç bulunamadı"
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    // The desktop keeps a per-track lyrics fetch here too
                    // (dialogs_edit.py:320). It writes straight into the file:
                    // unlike the tag fields there is nothing to review first,
                    // and a synced result beats a plain one even if it is slow
                    // to arrive, so every source is waited out.
                    DialogButton(
                        if (lyricsBusy) "Aranıyor…" else "Şarkı sözü çek",
                        enabled = !lyricsBusy,
                    ) {
                        lyricsBusy = true
                        scope.launch {
                            val text = withContext(Dispatchers.IO) {
                                val found = org.voidpulse.lyrics.LyricsSources.fetch(
                                    artist.ifBlank { track.artist },
                                    title.ifBlank { track.title },
                                    album.ifBlank { track.album },
                                    track.duration.toInt(),
                                )
                                found.synced?.joinToString("\n") { line ->
                                    val cs = line.timeMs / 10
                                    "[%02d:%02d.%02d]%s".format(
                                        cs / 6000, (cs / 100) % 60, cs % 100, line.text,
                                    )
                                } ?: found.plain
                            }
                            if (text.isNullOrBlank()) error = "Şarkı sözü bulunamadı"
                            else {
                                val r = withContext(Dispatchers.IO) {
                                    TagIo.embedLyrics(context, track.uri, text)
                                }
                                error = when (r) {
                                    is WriteResult.Success -> "Şarkı sözü kaydedildi"
                                    is WriteResult.NeedsPermission ->
                                        "Bu dosyaya yazmak için izin gerekiyor"
                                    is WriteResult.Failed -> r.reason
                                }
                            }
                            lyricsBusy = false
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Field("Başlık", title) { title = it }
                    Field("Sanatçı", artist) { artist = it }
                    Field("Albüm", album) { album = it }
                    Field("Tür", genre) { genre = it }
                    Field("Yıl", year) { year = it.filter(Char::isDigit).take(4) }
                    error?.let {
                        Spacer(Modifier.height(8.dp))
                        Text(it, color = VoidTheme.palette.accent, fontSize = 12.sp)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !loading && !saving,
                onClick = {
                    saving = true
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            val tagged = TagIo.writeTags(
                                context, track.uri,
                                title = title, artist = artist, album = album, genre = genre,
                                year = year.toIntOrNull() ?: -1,
                            )
                            // The artwork is a second write; a failure there
                            // must not be reported as success just because the
                            // text fields landed.
                            when (coverAction) {
                                CoverAction.KEEP -> tagged
                                CoverAction.REMOVE ->
                                    TagIo.embedCover(context, track.uri, null)
                                CoverAction.SET ->
                                    newCover?.let { TagIo.embedCover(context, track.uri, it) }
                                        ?: tagged
                            }.let { coverResult ->
                                if (tagged is WriteResult.Success) coverResult else tagged
                            }
                        }
                        if (coverAction != CoverAction.KEEP) {
                            // The cache still holds the old artwork for this
                            // album key, so the list would keep showing it --
                            // on disk too, now that masters outlive the process.
                            org.voidpulse.library.CoverLoader.invalidate(context, track)
                            org.voidpulse.library.CoverLoader.clear()
                        }
                        saving = false
                        when (result) {
                            is WriteResult.Success -> onSaved()
                            is WriteResult.NeedsPermission ->
                                error = "Bu dosyaya yazmak için izin gerekiyor"
                            is WriteResult.Failed -> error = result.reason
                        }
                    }
                },
            ) { Text(if (saving) "Kaydediliyor…" else "Kaydet") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Vazgeç") } },
    )
}

/**
 * Lyrics editor, ported from `dialogs_edit.py`'s LyricsEditDialog.
 *
 * Plain and LRC share one box because they share one tag; the header just says
 * which one the current text parses as, so timestamps are not lost silently.
 */
@Composable
fun LyricsEditDialog(
    track: Track,
    onSaved: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var text by remember(track.id) { mutableStateOf("") }
    var loading by remember(track.id) { mutableStateOf(true) }
    // Read from *this* track, not from whatever is playing. The caller used to
    // seed it from the now-playing lyrics state, so opening the editor on any
    // other row showed the wrong words -- and saving would have written them
    // into that row's file.
    LaunchedEffect(track.id) {
        val embedded = withContext(Dispatchers.IO) {
            runCatching { TagIo.readLyrics(context, track.uri) }.getOrNull()
        }
        text = embedded.orEmpty()
        loading = false
    }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val synced = remember(text) { org.voidpulse.lyrics.Lrc.isSynced(text) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text("Şarkı sözü")
                Text(
                    if (synced) "senkronize (LRC)" else "düz metin",
                    color = if (synced) VoidTheme.palette.accent else VoidTheme.palette.fg2,
                    fontSize = 11.sp,
                )
            }
        },
        text = {
            Column {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    enabled = !loading,
                    modifier = Modifier.fillMaxWidth().height(280.dp),
                    placeholder = {
                        Text(if (loading) "Okunuyor…" else "[00:12.00]Satır…")
                    },
                )
                error?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, color = VoidTheme.palette.accent, fontSize = 12.sp)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !saving && !loading,
                onClick = {
                    saving = true
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            TagIo.embedLyrics(context, track.uri, text)
                        }
                        saving = false
                        when (result) {
                            is WriteResult.Success -> onSaved()
                            is WriteResult.NeedsPermission ->
                                error = "Bu dosyaya yazmak için izin gerekiyor"
                            is WriteResult.Failed -> error = result.reason
                        }
                    }
                },
            ) { Text(if (saving) "Kaydediliyor…" else "Kaydet") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Vazgeç") } },
    )
}

/**
 * Batch rename, ported from `library.py`'s RenamePopup.
 *
 * The pattern language is the desktop's `%F` / `%A` / `%T` / `%C` -- see
 * [org.voidpulse.library.RenamePattern]. A preview of the first few results is
 * shown because a rename across a library is not something to run blind.
 */
@Composable
fun RenameDialog(
    tracks: List<Track>,
    onConfirm: (pattern: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var pattern by remember { mutableStateOf("%A - %T") }
    val preview = remember(pattern, tracks) {
        tracks.take(4).map {
            org.voidpulse.library.RenamePattern.apply(pattern, it) ?: "—"
        }
    }
    val bad = remember(pattern) {
        org.voidpulse.library.RenamePattern.invalidTokens(pattern)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Toplu yeniden adlandır") },
        text = {
            Column {
                OutlinedTextField(
                    value = pattern,
                    onValueChange = { pattern = it },
                    label = { Text("Desen") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "%F dosya adı · %A sanatçı · %T başlık · %C albüm",
                    color = VoidTheme.palette.fg2, fontSize = 11.sp,
                )
                if (bad.isNotEmpty()) {
                    // The desktop refuses to run on an unknown token rather
                    // than expanding it to nothing (library.py:74): a typo'd
                    // %X would quietly delete part of every filename.
                    Text(
                        "Geçersiz: " + bad.joinToString(" "),
                        color = VoidTheme.palette.accent, fontSize = 11.sp,
                    )
                }
                Spacer(Modifier.height(12.dp))
                Text("Önizleme (${tracks.size} dosya):",
                    color = VoidTheme.palette.fg2, fontSize = 11.sp)
                preview.forEach {
                    Text(
                        it, color = VoidTheme.palette.fg, fontSize = 12.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = bad.isEmpty() && pattern.isNotBlank(),
                onClick = { onConfirm(pattern) },
            ) { Text("Yeniden adlandır") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Vazgeç") } },
    )
}

@Composable
private fun Field(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
    )
}

private val Alignment_Center = androidx.compose.ui.Alignment.Center

/** What Save should do to the artwork -- the desktop's `_cover_action`. */
private enum class CoverAction { KEEP, SET, REMOVE }

/**
 * Artwork preview with the three things the desktop offers beside it: set from
 * a file, search online for this one track, remove.
 */
@Composable
private fun CoverEditor(
    cover: ImageBitmap?,
    pendingBytes: ByteArray?,
    action: CoverAction,
    busy: Boolean,
    onPick: () -> Unit,
    onSearch: () -> Unit,
    onRemove: () -> Unit,
) {
    val p = VoidTheme.palette
    val shape = rememberShape(48.dp)
    // The pending bytes win: what Save will write is what should be on screen.
    val shown: ImageBitmap? = remember(pendingBytes, cover, action) {
        when (action) {
            CoverAction.REMOVE -> null
            CoverAction.SET -> pendingBytes?.let {
                runCatching {
                    android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap()
                }.getOrNull()
            }
            CoverAction.KEEP -> cover
        }
    }

    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(96.dp).clip(shape).background(p.bg3).border(1.dp, p.border, shape),
            contentAlignment = Alignment.Center,
        ) {
            when {
                busy -> CircularProgressIndicator(
                    color = p.accent, modifier = Modifier.size(24.dp), strokeWidth = 2.dp,
                )
                shown != null -> Image(
                    bitmap = shown,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
                else -> Text(
                    if (action == CoverAction.REMOVE) "Kaldırıldı" else "Kapak yok",
                    color = p.fg2, fontSize = 10.sp,
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            DialogButton("Dosyadan seç", enabled = !busy, onClick = onPick)
            Spacer(Modifier.height(6.dp))
            DialogButton("İnternette ara", enabled = !busy, onClick = onSearch)
            Spacer(Modifier.height(6.dp))
            DialogButton("Kapağı kaldır", enabled = !busy, onClick = onRemove)
        }
    }
}

@Composable
private fun DialogButton(label: String, enabled: Boolean = true, onClick: () -> Unit) {
    val p = VoidTheme.palette
    val shape = rememberShape(16.dp)
    Box(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(p.bg3)
            .border(1.dp, p.border, shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = if (enabled) p.fg else p.border2, fontSize = 12.sp)
    }
}
