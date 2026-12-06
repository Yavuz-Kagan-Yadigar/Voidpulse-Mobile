package org.voidpulse.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DriveFileRenameOutline
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lyrics
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.voidpulse.library.Track
import org.voidpulse.ui.theme.VoidTheme

/** What a long press on a track can do, mirroring the desktop context menu. */
sealed interface TrackAction {
    data object Play : TrackAction
    data object PlayNext : TrackAction
    data object AddToQueue : TrackAction
    data class AddToPlaylist(val playlistId: Long) : TrackAction
    data class RemoveFromPlaylist(val playlistId: Long) : TrackAction
    data object EditTags : TrackAction
    data object EditLyrics : TrackAction
    data object Rename : TrackAction
}

/**
 * Long-press menu for a track.
 *
 * The desktop shows a QMenu at the cursor (main_window.py:707), including a
 * nested "Add to Playlist" submenu. A menu placed at a finger's position is a
 * poor fit on a touch screen -- the gesture is already correct there
 * (LongPressFilter), only the presentation changes -- so this is a sheet.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrackContextSheet(
    track: Track,
    playlists: List<Playlist>,
    currentPlaylistId: Long?,
    onAction: (TrackAction) -> Unit,
    onDismiss: () -> Unit,
) {
    val p = VoidTheme.palette
    var playlistPicker by remember { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = p.bg2,
        contentColor = p.fg,
    ) {
        Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
                Text(track.title, color = p.fg, fontSize = 15.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    listOf(track.artist, track.album).filter { it.isNotBlank() }
                        .joinToString(" · "),
                    color = p.fg2, fontSize = 12.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            HorizontalDivider(color = p.border)

            if (playlistPicker) {
                if (playlists.isEmpty()) {
                    Row(Modifier.fillMaxWidth().padding(20.dp)) {
                        Text("Henüz çalma listesi yok", color = p.fg2, fontSize = 13.sp)
                    }
                } else {
                    playlists.forEach { pl ->
                        ActionItem(Icons.AutoMirrored.Filled.PlaylistAdd, pl.label) {
                            onAction(TrackAction.AddToPlaylist(pl.id)); onDismiss()
                        }
                    }
                }
            } else {
                ActionItem(Icons.Default.PlayArrow, "Çal") {
                    onAction(TrackAction.Play); onDismiss()
                }
                ActionItem(Icons.AutoMirrored.Filled.QueueMusic, "Sıradaki olarak çal") {
                    onAction(TrackAction.PlayNext); onDismiss()
                }
                ActionItem(Icons.Default.Add, "Kuyruğa ekle") {
                    onAction(TrackAction.AddToQueue); onDismiss()
                }
                ActionItem(Icons.AutoMirrored.Filled.PlaylistAdd, "Çalma listesine ekle") {
                    playlistPicker = true
                }
                if (currentPlaylistId != null) {
                    ActionItem(Icons.AutoMirrored.Filled.PlaylistAdd, "Bu listeden çıkar") {
                        onAction(TrackAction.RemoveFromPlaylist(currentPlaylistId)); onDismiss()
                    }
                }
                HorizontalDivider(color = p.border)
                ActionItem(Icons.Default.Edit, "Etiketleri düzenle") {
                    onAction(TrackAction.EditTags); onDismiss()
                }
                ActionItem(Icons.Default.Lyrics, "Şarkı sözünü düzenle") {
                    onAction(TrackAction.EditLyrics); onDismiss()
                }
                ActionItem(Icons.Default.DriveFileRenameOutline, "Yeniden adlandır") {
                    onAction(TrackAction.Rename); onDismiss()
                }
            }
        }
    }
}

@Composable
private fun ActionItem(icon: ImageVector, label: String, onClick: () -> Unit) {
    val p = VoidTheme.palette
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = p.fg2, modifier = Modifier.size(19.dp))
        Spacer(Modifier.width(14.dp))
        Text(label, color = p.fg, fontSize = 14.sp)
    }
}
