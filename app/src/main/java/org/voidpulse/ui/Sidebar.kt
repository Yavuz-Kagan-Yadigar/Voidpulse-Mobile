package org.voidpulse.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import org.voidpulse.ui.theme.VoidTheme
import org.voidpulse.ui.theme.rememberShape

/** A named set of tracks. Mirrors the desktop's PlaylistPage list. */
data class Playlist(
    val id: Long,
    val label: String,
    val trackIds: List<Long> = emptyList(),
    /**
     * The SAF tree this playlist mirrors, for the ones made by "Klasör Ekle".
     *
     * A refresh re-walks the folder and folds whatever is new into the same
     * playlist, so files dropped into it by another app turn up here without
     * having to add the folder again. Null for hand-made playlists, which a
     * refresh must not touch.
     */
    val sourceUri: String? = null,
    /**
     * Tracks put here by hand, kept apart from the ones the folder scan finds.
     *
     * A folder playlist is rebuilt from its folder on every library refresh,
     * so anything added to it by hand used to vanish at the next scan -- the
     * list is derived from the folder, and the derivation had no idea the user
     * had contributed to it. These are re-applied after each sync, which is
     * also why a hand-added track has to be recorded even when it is already
     * in the folder's own list: the two can only be told apart by remembering.
     */
    val extraTrackIds: List<Long> = emptyList(),
)

/**
 * The library sidebar, ported from `sidebar.py`.
 *
 * Same shape as the desktop: the app name, LIBRARY with All Tracks, then
 * PLAYLISTS each with a remove affordance, and one collapsed menu of
 * library actions sitting beside the playlists.
 */
@Composable
fun Sidebar(
    playlists: List<Playlist>,
    selectedId: Long?,
    trackCount: Int,
    onSelectLibrary: () -> Unit,
    onSelectPlaylist: (Playlist) -> Unit,
    onRemovePlaylist: (Playlist) -> Unit,
    /** Long press on a playlist renames it, as the desktop's hold menu does. */
    onRenamePlaylist: (Playlist, String) -> Unit,
    /** Reorder in the sidebar, the desktop's hold-menu Move Up / Move Down. */
    onMovePlaylist: (from: Int, to: Int) -> Unit,
    onCreatePlaylist: () -> Unit,
    onAddFolder: () -> Unit,
    onImportM3u: () -> Unit,
    onExportM3u: () -> Unit,
    onRefresh: () -> Unit,
    /**
     * Batch library jobs (covers, lyrics, tags, gain), moved here from the
     * settings sheet: they act on the library, so they sit with it.
     */
    onFetch: (org.voidpulse.work.MetadataFetchWorker.Job) -> Unit,
    /** Batch rename over the visible library, the desktop's "Rename…". */
    onRenameLibrary: () -> Unit,
    /** Library filter, moved here from the header row above the track list. */
    query: String,
    onQueryChange: (String) -> Unit,
    /**
     * Lay the sidebar out as a band rather than a column.
     *
     * Upright the sidebar is a strip across the screen, and a strip is the
     * wrong shape for a stack of full-width rows: the rows are wider than any
     * label in them and there is only room for three or four before the band
     * has eaten the library. Across, everything is a chip on a line that
     * scrolls sideways, and the band costs a fifth of the height.
     */
    horizontal: Boolean = false,
    modifier: Modifier = Modifier,
) {
    if (horizontal) {
        SidebarBand(
            playlists, selectedId, trackCount, onSelectLibrary, onSelectPlaylist,
            onRemovePlaylist, onRenamePlaylist, onMovePlaylist, onCreatePlaylist,
            onAddFolder, onImportM3u, onExportM3u, onRefresh, onFetch, onRenameLibrary,
            query, onQueryChange,
            modifier,
        )
        return
    }
    val p = VoidTheme.palette
    Column(modifier.fillMaxHeight().background(p.bg2).padding(horizontal = 8.dp)) {
        Spacer(Modifier.height(12.dp))
        Text("VoidPulse", color = p.fg, fontSize = 18.sp)
        Text("Android", color = p.fg2, fontSize = 10.sp)
        Spacer(Modifier.height(12.dp))

        // The filter sits with the library it filters. It had a whole bar of
        // its own above the track list, sharing it with five buttons that are
        // all reachable elsewhere.
        val activity = androidx.activity.compose.LocalActivity.current
            as? org.voidpulse.MainActivity
        val searchFocus = remember { androidx.compose.ui.focus.FocusRequester() }
        LaunchedEffect(Unit) {
            UiEvents.focusSearch.collect { searchFocus.requestFocus() }
        }
        OutlinedTextField(
            value = query,
            onValueChange = onQueryChange,
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(searchFocus)
                // The activity's key handler has to know, or Space in the
                // search box would pause playback instead of typing.
                .onFocusChanged { state -> activity?.searchHasFocus = state.isFocused },
            placeholder = { Text("Ara", fontSize = 12.sp) },
            singleLine = true,
            textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp),
            shape = rememberShape(24.dp),
        )
        Spacer(Modifier.height(12.dp))

        SectionLabel("LIBRARY")
        SidebarRow(
            label = "All Tracks",
            trailing = "$trackCount",
            selected = selectedId == null,
            onClick = onSelectLibrary,
        )

        Spacer(Modifier.height(12.dp))
        // The menu button shares the label row rather than taking a row of
        // its own: the list under it is what this column exists for.
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SectionLabel("PLAYLISTS")
            LibraryMenuButton(
                onAddFolder, onImportM3u, onCreatePlaylist, onRefresh, onExportM3u,
                onFetch, onRenameLibrary,
            )
        }
        var renaming by remember { mutableStateOf<Playlist?>(null) }
        var menuIndex by remember { mutableStateOf(-1) }
        LazyColumn(Modifier.weight(1f)) {
            itemsIndexed(playlists, key = { _, pl -> pl.id }) { index, pl ->
                Box {
                    SidebarRow(
                        label = pl.label,
                        trailing = "${pl.trackIds.size}",
                        selected = pl.id == selectedId,
                        onClick = { onSelectPlaylist(pl) },
                        onLongClick = { menuIndex = index },
                        onRemove = { onRemovePlaylist(pl) },
                    )
                    // The desktop's hold menu on a playlist row: rename, then
                    // the two move actions (sidebar.py:287).
                    DropdownMenu(menuIndex == index, { menuIndex = -1 }) {
                        SidebarMenuItem("✎  Yeniden adlandır", true) {
                            renaming = pl; menuIndex = -1
                        }
                        HorizontalDivider(color = p.border)
                        SidebarMenuItem("▲  Yukarı", index > 0) {
                            onMovePlaylist(index, index - 1); menuIndex = -1
                        }
                        SidebarMenuItem("▼  Aşağı", index < playlists.lastIndex) {
                            onMovePlaylist(index, index + 1); menuIndex = -1
                        }
                        HorizontalDivider(color = p.border)
                        SidebarMenuItem("✕  Kaldır", true) {
                            onRemovePlaylist(pl); menuIndex = -1
                        }
                    }
                }
            }
        }
        renaming?.let { pl ->
            RenamePlaylistDialog(
                current = pl.label,
                onConfirm = { name -> onRenamePlaylist(pl, name); renaming = null },
                onDismiss = { renaming = null },
            )
        }

    }
}

/**
 * The sidebar as a horizontal band, for portrait.
 *
 * One scrolling line and a filter: the sources, the playlists and the one
 * menu chip all share the line, and the ones past the edge are reached by
 * pushing it sideways rather than by making the band taller -- which is the
 * whole point, since the band's height comes straight out of the library's.
 * the band taller -- which is the whole point, since the band's height comes
 * straight out of the library's.
 */
@Composable
private fun SidebarBand(
    playlists: List<Playlist>,
    selectedId: Long?,
    trackCount: Int,
    onSelectLibrary: () -> Unit,
    onSelectPlaylist: (Playlist) -> Unit,
    onRemovePlaylist: (Playlist) -> Unit,
    onRenamePlaylist: (Playlist, String) -> Unit,
    onMovePlaylist: (from: Int, to: Int) -> Unit,
    onCreatePlaylist: () -> Unit,
    onAddFolder: () -> Unit,
    onImportM3u: () -> Unit,
    onExportM3u: () -> Unit,
    onRefresh: () -> Unit,
    onFetch: (org.voidpulse.work.MetadataFetchWorker.Job) -> Unit,
    onRenameLibrary: () -> Unit,
    query: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = VoidTheme.palette
    var renaming by remember { mutableStateOf<Playlist?>(null) }
    var menuIndex by remember { mutableStateOf(-1) }
    val activity = androidx.activity.compose.LocalActivity.current
        as? org.voidpulse.MainActivity
    val searchFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(Unit) { UiEvents.focusSearch.collect { searchFocus.requestFocus() } }

    Column(
        modifier
            .fillMaxHeight()
            .background(p.bg2)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // The filter keeps a line of its own: it is the one control here that
        // wants to be as wide as it can get, and a text field on a scrolling
        // line is a text field that runs away while you type in it.
        BasicSearchField(query, onQueryChange, searchFocus) { focused ->
            activity?.searchHasFocus = focused
        }

        Row(
            Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // The management chip leads the line: it is the one thing here
            // that is not a source to select, and it has to stay reachable
            // while playlists push the line sideways.
            LibraryMenuChip(
                onAddFolder, onImportM3u, onCreatePlaylist, onRefresh, onExportM3u,
                onFetch, onRenameLibrary,
            )
            SidebarChip("All Tracks", "$trackCount", selectedId == null, onSelectLibrary)
            playlists.forEachIndexed { index, pl ->
                Box {
                    SidebarChip(
                        pl.label, "${pl.trackIds.size}", pl.id == selectedId,
                        onClick = { onSelectPlaylist(pl) },
                        onLongClick = { menuIndex = index },
                    )
                    // Same hold menu as the column form; on a chip it is the
                    // only way to reach rename, move and remove.
                    DropdownMenu(menuIndex == index, { menuIndex = -1 }) {
                        SidebarMenuItem("✎  Yeniden adlandır", true) {
                            renaming = pl; menuIndex = -1
                        }
                        HorizontalDivider(color = p.border)
                        SidebarMenuItem("◀  Sola", index > 0) {
                            onMovePlaylist(index, index - 1); menuIndex = -1
                        }
                        SidebarMenuItem("▶  Sağa", index < playlists.lastIndex) {
                            onMovePlaylist(index, index + 1); menuIndex = -1
                        }
                        HorizontalDivider(color = p.border)
                        SidebarMenuItem("✕  Kaldır", true) {
                            onRemovePlaylist(pl); menuIndex = -1
                        }
                    }
                }
            }
        }
    }

    renaming?.let { pl ->
        RenamePlaylistDialog(
            current = pl.label,
            onConfirm = { name -> onRenamePlaylist(pl, name); renaming = null },
            onDismiss = { renaming = null },
        )
    }
}

/** The filter, sized for a band rather than for Material's 56 dp default. */
@Composable
private fun BasicSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    focusRequester: androidx.compose.ui.focus.FocusRequester,
    onFocusChange: (Boolean) -> Unit,
) {
    val p = VoidTheme.palette
    val shape = rememberShape(20.dp)
    Box(
        Modifier
            .fillMaxWidth()
            .height(38.dp)
            .clip(shape)
            .background(p.bg3)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (query.isEmpty()) Text("Ara", color = p.fg2, fontSize = 13.sp)
        androidx.compose.foundation.text.BasicTextField(
            value = query,
            onValueChange = onQueryChange,
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(focusRequester)
                .onFocusChanged { onFocusChange(it.isFocused) },
            textStyle = androidx.compose.ui.text.TextStyle(color = p.fg, fontSize = 13.sp),
            cursorBrush = androidx.compose.ui.graphics.SolidColor(p.accent),
        )
    }
}

@Composable
private fun SidebarChip(
    label: String,
    trailing: String,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
) {
    val p = VoidTheme.palette
    val shape = rememberShape(18.dp)
    Row(
        Modifier
            .height(36.dp)
            .clip(shape)
            .background(if (selected) p.sel else p.bg3)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick ?: {})
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            color = if (selected) p.accent else p.fg,
            fontSize = 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 180.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(trailing, color = p.fg2, fontSize = 10.sp)
    }
}


@Composable
private fun SectionLabel(text: String) {
    Text(
        text,
        color = VoidTheme.palette.fg2,
        fontSize = 10.sp,
        modifier = Modifier.padding(start = 6.dp, bottom = 4.dp),
    )
}

@Composable
private fun SidebarRow(
    label: String,
    trailing: String,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    onRemove: (() -> Unit)? = null,
) {
    val p = VoidTheme.palette
    val shape = rememberShape(18.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .height(36.dp)
            .clip(shape)
            .background(if (selected) p.sel else Color_Transparent)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick ?: {})
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            Modifier.weight(1f),
            color = if (selected) p.accent else p.fg,
            fontSize = 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(trailing, color = p.fg2, fontSize = 10.sp)
        if (onRemove != null) {
            IconButton(onRemove, Modifier.size(24.dp)) {
                Icon(Icons.Default.Close, "Kaldır", tint = p.fg2, modifier = Modifier.size(14.dp))
            }
        }
    }
}


/**
 * The library-management menu button, for the column form.
 *
 * Ported from the desktop's LibraryPopup (library_popup.py): the five actions
 * this sidebar used to pin to its bottom, plus the batch fetches the settings
 * sheet used to carry, behind one collapsed menu. The label takes two lines so
 * the button stays narrow next to the section label.
 */
@Composable
private fun LibraryMenuButton(
    onAddFolder: () -> Unit,
    onImportM3u: () -> Unit,
    onCreatePlaylist: () -> Unit,
    onRefresh: () -> Unit,
    onExportM3u: () -> Unit,
    onFetch: (org.voidpulse.work.MetadataFetchWorker.Job) -> Unit,
    onRenameLibrary: () -> Unit,
) {
    val p = VoidTheme.palette
    val shape = rememberShape(16.dp)
    var open by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier
                .height(40.dp)
                .clip(shape)
                .background(p.bg3)
                .border(1.dp, p.border, shape)
                .clickable { open = true }
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Default.Menu, null, tint = p.fg2, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(6.dp))
            Text(
                "Kütüphane\nYönetimi",
                color = if (open) p.accent else p.fg2,
                fontSize = 11.sp,
                lineHeight = 12.sp,
                maxLines = 2,
            )
        }
        LibraryMenuDropdown(
            open, { open = false },
            onAddFolder, onImportM3u, onCreatePlaylist, onRefresh, onExportM3u,
            onFetch, onRenameLibrary,
        )
    }
}

/** The same menu, hung off a chip for the portrait band. */
@Composable
private fun LibraryMenuChip(
    onAddFolder: () -> Unit,
    onImportM3u: () -> Unit,
    onCreatePlaylist: () -> Unit,
    onRefresh: () -> Unit,
    onExportM3u: () -> Unit,
    onFetch: (org.voidpulse.work.MetadataFetchWorker.Job) -> Unit,
    onRenameLibrary: () -> Unit,
) {
    val p = VoidTheme.palette
    val shape = rememberShape(18.dp)
    var open by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier
                .height(40.dp)
                .clip(shape)
                .background(if (open) p.sel else p.bg3)
                .clickable { open = true }
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Default.Menu, null,
                tint = if (open) p.accent else p.fg2,
                modifier = Modifier.size(15.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                "Kütüphane\nYönetimi",
                color = if (open) p.accent else p.fg2,
                fontSize = 11.sp,
                lineHeight = 12.sp,
                maxLines = 2,
            )
        }
        LibraryMenuDropdown(
            open, { open = false },
            onAddFolder, onImportM3u, onCreatePlaylist, onRefresh, onExportM3u,
            onFetch, onRenameLibrary,
        )
    }
}

/**
 * The menu body, styled like the desktop popup and this app's other menus:
 * bg3 fill, a 2dp accent border, and a radius taken from the global corner
 * radius (rememberShape). Hairlines split the groups the way the desktop popup
 * does: sources, then playlist operations, then the batch fetches, then rename.
 *
 * The fetch entries are verbs ("Kapakları çek" rather than the settings
 * sheet's bare "Kapak"), because in a menu an entry is an action rather than a
 * chip sitting under a heading.
 */
@Composable
private fun LibraryMenuDropdown(
    expanded: Boolean,
    onDismiss: () -> Unit,
    onAddFolder: () -> Unit,
    onImportM3u: () -> Unit,
    onCreatePlaylist: () -> Unit,
    onRefresh: () -> Unit,
    onExportM3u: () -> Unit,
    onFetch: (org.voidpulse.work.MetadataFetchWorker.Job) -> Unit,
    onRenameLibrary: () -> Unit,
) {
    val p = VoidTheme.palette
    val shape = rememberShape(12.dp)
    DropdownMenu(
        expanded, onDismiss,
        modifier = Modifier.border(2.dp, p.accent, shape),
        containerColor = p.bg3,
        shape = shape,
    ) {
        SidebarMenuItem("+  Klasör Ekle", true) { onAddFolder(); onDismiss() }
        SidebarMenuItem("+  M3U İçe Aktar", true) { onImportM3u(); onDismiss() }
        HorizontalDivider(color = p.border2)
        SidebarMenuItem("+  Yeni Çalma Listesi", true) { onCreatePlaylist(); onDismiss() }
        SidebarMenuItem("↺  Kütüphaneyi Yenile", true) { onRefresh(); onDismiss() }
        SidebarMenuItem("↑  M3U8 Olarak Dışa Aktar", true) { onExportM3u(); onDismiss() }
        HorizontalDivider(color = p.border2)
        SidebarMenuItem("⇩  Kapakları çek", true) {
            onFetch(org.voidpulse.work.MetadataFetchWorker.Job.COVER); onDismiss()
        }
        SidebarMenuItem("⇩  Sözleri çek", true) {
            onFetch(org.voidpulse.work.MetadataFetchWorker.Job.LYRICS); onDismiss()
        }
        SidebarMenuItem("⇩  Etiketleri çek", true) {
            onFetch(org.voidpulse.work.MetadataFetchWorker.Job.TAGS); onDismiss()
        }
        SidebarMenuItem("⇩  Kazanç ölçü", true) {
            onFetch(org.voidpulse.work.MetadataFetchWorker.Job.GAIN); onDismiss()
        }
        HorizontalDivider(color = p.border2)
        SidebarMenuItem("✎  Yeniden adlandır…", true) {
            onRenameLibrary(); onDismiss()
        }
    }
}

private val Color_Transparent = androidx.compose.ui.graphics.Color.Transparent

/**
 * Rename a playlist.
 *
 * The desktop asks with a QInputDialog from the sidebar's hold menu
 * (sidebar.py:308); a long press is the same gesture here.
 */
@Composable
private fun RenamePlaylistDialog(
    current: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val p = VoidTheme.palette
    var name by remember(current) { mutableStateOf(current) }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = p.bg2,
        title = { Text("Çalma listesini yeniden adlandır", color = p.fg, fontSize = 15.sp) },
        text = {
            androidx.compose.material3.OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                singleLine = true,
                shape = rememberShape(16.dp),
            )
        },
        confirmButton = {
            androidx.compose.material3.TextButton(
                onClick = { if (name.isNotBlank()) onConfirm(name.trim()) },
            ) { Text("Kaydet", color = p.accent) }
        },
        dismissButton = {
            androidx.compose.material3.TextButton(onDismiss) { Text("Vazgeç", color = p.fg2) }
        },
    )
}

@Composable
private fun SidebarMenuItem(label: String, enabled: Boolean, onClick: () -> Unit) {
    val p = VoidTheme.palette
    DropdownMenuItem(
        text = { Text(label, color = if (enabled) p.fg else p.border2, fontSize = 12.sp) },
        enabled = enabled,
        onClick = onClick,
    )
}
