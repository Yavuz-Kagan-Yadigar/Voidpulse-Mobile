package org.voidpulse.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import org.voidpulse.library.Track
import org.voidpulse.ui.theme.VoidTheme
import org.voidpulse.ui.theme.rememberShape

/**
 * The app shell.
 *
 * Wide screens get the desktop's three-pane arrangement -- sidebar, library,
 * and a right dock holding lyrics over the queue -- because that is what
 * VoidPulse looks like and a tablet has the room for it. Narrow screens keep
 * the same panels but reach them through a drawer and sheets rather than
 * shrinking all three into nothing.
 */
@Composable
fun VoidPulseShell(
    tracks: List<Track>,
    total: Int,
    scanning: Boolean,
    query: String,
    playback: PlaybackUiState,
    currentTrack: Track?,
    playlists: List<Playlist>,
    selectedPlaylist: Long?,
    queue: List<Track>,
    lyrics: LyricsState,
    /** Ticks four times a second; passed as a flow so only its readers recompose. */
    position: kotlinx.coroutines.flow.StateFlow<Long>,
    sortKey: SortKey,
    sortAsc: Boolean,
    /** Whole-library count for the sidebar, independent of the selection. */
    libraryCount: Int,
    status: String,
    onStatusShown: () -> Unit,
    /**
     * Whether the blackout overlay is already up.
     *
     * The idle watchdog below needs it: the effect ends when it fires, and
     * without a key that changes on the way back it never re-armed -- the
     * timeout worked exactly once per launch and then stayed dead for the rest
     * of the session.
     */
    blackoutOpen: Boolean,
    callbacks: ShellCallbacks,
) {
    // Idle detection for the auto-blackout. The desktop watches mouse, touch
    // and tablet events (main_window.py:2039).
    //
    // It used to do that with a shell-wide `pointerInput` awaiting every event
    // at the Initial pass. That is the most expensive way to ask the question:
    // profiling a fling showed the main thread spending more time in Compose's
    // pointer hit-testing (`NodeParent.buildCache`, `ancestorToLocal`,
    // `hitTest`) than in anything else, because a node at the very top of the
    // tree lengthens the hit path for every single move event.
    //
    // `Activity.onUserInteraction` answers the same question for free -- the
    // platform already calls it -- so the timestamp now comes from
    // [UserInteraction] and composition sees no pointer nodes at all.
    val autoOverlay by UiSettings.overlayAutoTimeout.collectAsState()
    val overlayTimeout by UiSettings.overlayTimeoutSec.collectAsState()

    // [blackoutOpen] is a key, not just a guard: the effect returns once it has
    // opened the overlay, so the only thing that can start a second watch is
    // the overlay closing again.
    LaunchedEffect(autoOverlay, overlayTimeout, blackoutOpen) {
        if (!autoOverlay || blackoutOpen) return@LaunchedEffect
        while (true) {
            val waitMs = overlayTimeout * 1000L - UserInteraction.idleMs()
            if (waitMs <= 0) {
                callbacks.onBlackout()
                return@LaunchedEffect
            }
            kotlinx.coroutines.delay(waitMs)
        }
    }

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(VoidTheme.palette.bg)
    ) {
        // One layout at every width, as on the desktop. There used to be a
        // second one below 840dp -- the sidebar behind a drawer, lyrics and
        // queue behind bottom sheets -- and it was a different app in the same
        // binary: the seams were gone, the panels could not be sized, and
        // nothing on screen said they existed. Now the panes just get smaller,
        // and past the point where a pane is worth drawing it collapses to its
        // seam, which is still there to drag back out.
        //
        // Persisted, not just remembered: the desktop saves which dock panels
        // are open with the rest of its config, so the layout is where you left
        // it rather than reset on every launch.
        val dockLyrics by UiSettings.lyricsPanelOpen.collectAsState()
        val dockQueue by UiSettings.queuePanelOpen.collectAsState()

        /**
         * Which way the two side panes fold.
         *
         * Upright there is no width to give a sidebar and a dock a column each
         * and still leave a library between them -- three columns on a phone is
         * three slivers. So upright they become bands instead: the sidebar
         * across the top, the dock across the bottom with lyrics and queue side
         * by side in it, and the library keeping the middle. Landscape is
         * unchanged, because landscape has the width the desktop assumes.
         */
        val portrait = maxHeight > maxWidth

        // Pane sizes, dragged by the splitters. The desktop starts its
        // QSplitter at [230, 1050, 0] (main_window.py:159); these are the same
        // proportions, and like there they are the user's to change -- and,
        // now, to keep: these were `rememberSaveable`, which survives a
        // rotation but not a restart.
        //
        // Two pairs, one per orientation: see UiSettings.sidebarHeight.
        val sidebarWidth by UiSettings.sidebarWidth.collectAsState()
        val dockWidth by UiSettings.dockWidth.collectAsState()
        val sidebarHeight by UiSettings.sidebarHeight.collectAsState()
        val dockHeight by UiSettings.dockHeight.collectAsState()
        val lyricsWeight by UiSettings.lyricsWeight.collectAsState()
        val barHeightDp by UiSettings.controlBarHeight.collectAsState()

        // Everything below is written against "the axis the panes are stacked
        // on", so the collapse rules, the push-the-other-pane rule and the
        // transport bar's toggles are one implementation rather than two.
        // How far a seam may be dragged. Portrait's dock cap is larger because
        // a band is measured against the screen's long side; portrait's sidebar
        // cap is *smaller*, because upright the sidebar is three fixed lines of
        // chips (see Sidebar's `horizontal`) and height past that is dead space
        // taken off the library. It is applied to the stored size as well as to
        // the drag, so a size left over from the column form corrects itself.
        val sidebarCap = if (portrait) 240f else 480f
        val dockCap = if (portrait) 1000f else 620f

        // Bands are sized against the screen until the user drags one; see
        // UiSettings.UNSET_BAND. Clamped at both ends so a very tall display
        // does not hand a third of itself to the queue and a short one still
        // gets a band worth drawing.
        val storedDock =
            if (!portrait) dockWidth
            else if (dockHeight != UiSettings.UNSET_BAND) dockHeight
            else (maxHeight.value * 0.30f).coerceIn(220f, 420f)
        val storedSidebar = (
            if (!portrait) sidebarWidth
            else if (sidebarHeight != UiSettings.UNSET_BAND) sidebarHeight
            // Three fixed lines of chrome, not a list: the band's first size is
            // what its contents need, and its contents no longer grow.
            else SIDEBAR_BAND_DEFAULT
            ).coerceAtMost(sidebarCap)
        val paneMin = if (portrait) PANE_MIN_BAND.value else PANE_MIN.value
        val sidebarReopen =
            if (portrait) SIDEBAR_REOPEN_BAND.value else SIDEBAR_REOPEN.value
        val dockReopen = if (portrait) DOCK_REOPEN_BAND.value else DOCK_REOPEN.value

        // What the panes are actually given, which is not always what they
        // were dragged to: a phone cannot honour a 230dp sidebar and a 320dp
        // dock and still have a library, so [MIN_LIBRARY_WIDTH] is taken off
        // the top and what is left is handed out.
        //
        // The dock is served first. Scaling both back by the same factor was
        // the obvious answer and the wrong one: on a phone it left two panes
        // too narrow to read anything in, and it meant tapping "lyrics" could
        // produce a pane the user could not see. The dock is only ever on
        // screen because it was asked for; the sidebar is standing furniture,
        // so the sidebar is what gives way.
        // The width says how much room the dock has; the two flags say what is
        // in it. Keeping them separate is what lets a dock that was dragged
        // shut come back with the same panels it had -- it used to clear both
        // flags on the way out, so it always reopened as lyrics-only whatever
        // had been in there.
        val dockWanted = if (dockLyrics || dockQueue) storedDock else 0f
        val room =
            if (portrait) {
                // The transport bar comes out of the budget as well: upright it
                // is stacked with the panes rather than beside them, and a
                // 360 dp bar with a 300 dp dock over it would leave a phone no
                // library at all.
                (maxHeight.value - MIN_LIBRARY_HEIGHT.value - barHeightDp - SEAM_ALLOWANCE * 2)
                    .coerceAtLeast(0f)
            } else {
                (maxWidth.value - MIN_LIBRARY_WIDTH.value - SEAM_ALLOWANCE).coerceAtLeast(0f)
            }
        // Below [PANE_MIN] a pane is a sliver with a word broken across four
        // lines in it -- worse than not being there, since its seam is still
        // on screen to drag it back.
        // While a seam is held the pane follows the finger all the way down to
        // nothing; the collapse threshold is applied when the finger comes up.
        // Applying it during the drag was what made the sidebar unusable: at
        // 110dp the pane vanished, the value it was being dragged from became
        // 0, the next delta put it back, and the seam bounced between the two
        // without ever closing.
        var draggingSidebar by remember { mutableStateOf(false) }
        var draggingDock by remember { mutableStateOf(false) }

        val dockFits = minOf(dockWanted, room)
        val dockShown =
            if (draggingDock) dockFits else dockFits.takeIf { it >= paneMin } ?: 0f
        val sidebarFits = minOf(storedSidebar, room - dockShown).coerceAtLeast(0f)
        val sidebarShown =
            if (draggingSidebar) sidebarFits
            else sidebarFits.takeIf { it >= paneMin } ?: 0f

        /**
         * What each pane measured when its seam was grabbed.
         *
         * The seams report total movement since the grab (see [VerticalSplitter]),
         * so a size is `grab + total` and nothing accumulates. A plain array
         * rather than state: it is written in the same gesture callback whose
         * next event reads it, and a state write would not be visible until the
         * recomposition after -- which is exactly the frame of deltas that used
         * to go missing. Index 0 is the sidebar, 1 the dock.
         */
        val grabbedAt = remember { FloatArray(4) }

        /** Reads back whichever of the two stored sizes this orientation uses. */
        fun dockSize(): Float =
            if (portrait) UiSettings.dockHeight.value else UiSettings.dockWidth.value

        fun sidebarSize(): Float =
            if (portrait) UiSettings.sidebarHeight.value else UiSettings.sidebarWidth.value

        /** Writes to whichever of the two stored sizes this orientation uses. */
        fun setDockSize(value: Float) {
            if (portrait) UiSettings.dockHeight.value = value
            else UiSettings.dockWidth.value = value
        }

        fun setSidebarSize(value: Float) {
            if (portrait) UiSettings.sidebarHeight.value = value
            else UiSettings.sidebarWidth.value = value
        }

        // Dragging a seam pushes the pane on the other side, the way a real
        // splitter does. Without this the sidebar simply could not be opened
        // on a phone with the dock up: the dock had taken the whole budget,
        // the clamp above gave the sidebar nothing, and the seam moved a
        // number that never reached the screen.
        /**
         * Both of these keep the stored size equal to the size on screen.
         *
         * They used to store whatever was asked for and let the layout clamp it
         * on the way out, so once the budget was full the seam went on moving a
         * number nobody could see -- and dragging back did nothing until that
         * invisible surplus had been unwound. What cannot be granted is pushed
         * onto the other pane, and what the other pane cannot give is refused.
         */
        fun resizeSidebar(next: Float) {
            var want = next.coerceIn(0f, sidebarCap)
            val over = want + dockShown - room
            if (over > 0f) {
                val give = minOf(over, dockShown)
                setDockSize(dockShown - give)
                want = (want - (over - give)).coerceAtLeast(0f)
            }
            setSidebarSize(want)
        }

        fun resizeDock(next: Float) {
            var want = next.coerceIn(0f, dockCap)
            val over = want + sidebarShown - room
            if (over > 0f) {
                val give = minOf(over, sidebarShown)
                setSidebarSize(sidebarShown - give)
                want = (want - (over - give)).coerceAtLeast(0f)
            }
            setDockSize(want)
            // Pulled out from nothing: the seam has to decide what the dock is
            // for, and lyrics is what the desktop shows there by default.
            if (want >= paneMin && !dockLyrics && !dockQueue) {
                UiSettings.lyricsPanelOpen.value = true
            }
        }

        val library: @Composable (Modifier) -> Unit = { mod ->
            Column(mod) {
                SortBar(
                    sortKey = sortKey,
                    sortAsc = sortAsc,
                    // The scope's count, not the filtered one: the desktop's
                    // filter hides rows without changing what the page holds.
                    count = total,
                    // Only while the sidebar is collapsed: with the pane on
                    // screen the button would open what is already open.
                    showMenu = sidebarShown <= 0f,
                    onSort = callbacks.onSort,
                    onShowSidebar = { resizeSidebar(maxOf(storedSidebar, sidebarReopen)) },
                )
                LibraryScreen(
                    tracks = tracks,
                    total = total,
                    scanning = scanning,
                    query = query,
                    playingId = playback.currentTrackId,
                    sortKey = sortKey,
                    sortAsc = sortAsc,
                    onSort = callbacks.onSort,
                    onQueryChange = callbacks.onQueryChange,
                    onPlay = callbacks.onPlay,
                    onLongPress = callbacks.onLongPress,
                    onLongPressCancel = callbacks.onLongPressCancel,
                    onDropOnQueue = callbacks.onAddToQueue,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        val sidebarPane: @Composable (Modifier) -> Unit = { mod ->
            Sidebar(
                playlists = playlists,
                selectedId = selectedPlaylist,
                trackCount = libraryCount,
                onSelectLibrary = { callbacks.onSelectPlaylist(null) },
                onSelectPlaylist = { callbacks.onSelectPlaylist(it.id) },
                onRemovePlaylist = callbacks.onRemovePlaylist,
                onRenamePlaylist = callbacks.onRenamePlaylist,
                onMovePlaylist = callbacks.onMovePlaylist,
                onCreatePlaylist = callbacks.onCreatePlaylist,
                onAddFolder = callbacks.onAddFolder,
                onImportM3u = callbacks.onImportM3u,
                onExportM3u = callbacks.onExportM3u,
                onRefresh = callbacks.onRescan,
                onFetch = callbacks.onFetch,
                onRenameLibrary = callbacks.onRenameLibrary,
                query = query,
                onQueryChange = callbacks.onQueryChange,
                horizontal = portrait,
                modifier = mod,
            )
        }

        /**
         * The dock's contents: lyrics and queue, and the seam between them.
         *
         * The two panes divide the dock along its *long* side, which is not the
         * same side in both orientations -- stacked in a landscape column,
         * side by side in a portrait band. [UiSettings.lyricsWeight] is the
         * same number either way, so the split the user drags in one carries
         * into the other.
         */
        val dockPanels: @Composable (Modifier) -> Unit = { mod ->
            val lyricsPane: @Composable (Modifier) -> Unit = { m ->
                LyricsPanel(
                    state = lyrics,
                    position = position,
                    title = playback.title,
                    onSeek = callbacks.onSeek,
                    modifier = m,
                )
            }
            val queuePane: @Composable (Modifier) -> Unit = { m ->
                QueuePanel(
                    upcoming = queue,
                    currentIndex = queue.indexOfFirst { it.id == playback.currentTrackId },
                    onPlayAt = callbacks.onPlayQueueIndex,
                    onClear = callbacks.onClearQueue,
                    onMove = callbacks.onMoveQueueItem,
                    onRemove = callbacks.onRemoveQueueItem,
                    modifier = m,
                )
            }
            // The seam moves weight from one pane to the other, so both
            // branches drive the same setting; only the axis differs.
            //
            // Weight is not a distance, so a fixed "weight per dp" made this
            // seam move at some unrelated speed. Converted through the dock's
            // own extent instead: the fraction the finger is at *is* the
            // fraction the panes get, and w = f / (1 - f) is the weight that
            // produces it.
            val extent =
                if (portrait) maxWidth.value
                else (maxHeight.value - barHeightDp - DOCK_CHROME).coerceAtLeast(1f)
            val onSlideGrab = { grabbedAt[2] = extent * lyricsWeight / (lyricsWeight + 1f) }
            val slide: (Dp) -> Unit = { total ->
                val f = ((grabbedAt[2] + total.value) / extent).coerceIn(0.15f, 0.85f)
                UiSettings.lyricsWeight.value = f / (1f - f)
            }
            if (portrait) {
                Row(mod) {
                    if (dockLyrics) lyricsPane(Modifier.weight(lyricsWeight).fillMaxHeight())
                    if (dockLyrics && dockQueue) {
                        VerticalSplitter(onDrag = slide, onDragStart = onSlideGrab)
                    }
                    if (dockQueue) queuePane(Modifier.weight(1f).fillMaxHeight())
                }
            } else {
                Column(mod) {
                    if (dockLyrics) lyricsPane(Modifier.weight(lyricsWeight))
                    if (dockLyrics && dockQueue) {
                        HorizontalSplitter(onDrag = slide, onDragStart = onSlideGrab)
                    }
                    if (dockQueue) queuePane(Modifier.weight(1f))
                }
            }
        }

        // Snapped to what is on screen at the grab, so the movement that
        // follows is measured from where the seam actually is rather than from
        // a stored size the clamp has been overriding.
        val onSidebarGrab = {
            draggingSidebar = true
            grabbedAt[0] = sidebarShown
            setSidebarSize(sidebarShown)
        }
        val onSidebarRelease = {
            draggingSidebar = false
            if (sidebarSize() < paneMin) setSidebarSize(0f)
            // The sidebar may have pushed the dock down to nothing on its way
            // out. Same rule as the dock's own seam: the size closes, the
            // contents are remembered.
            if (dockSize() < paneMin) setDockSize(0f)
        }
        val onDockGrab = {
            draggingDock = true
            grabbedAt[1] = dockShown
            setDockSize(dockShown)
        }
        val onDockRelease = {
            draggingDock = false
            // Dragged shut: the size goes to zero and the panel flags are left
            // as they are, so the next drag out brings back whatever was in the
            // dock -- lyrics, queue, or both. Clearing the flags here is what
            // made it always reopen as lyrics alone.
            if (dockSize() < paneMin) setDockSize(0f)
        }

        // Insets belong here, not on the sort bar: with them applied one pane
        // deep, the sidebar and the right dock still started under the status
        // bar (measured -- the sidebar title sat on top of the clock).
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            if (portrait) {
                // Sidebar across the top, dock across the bottom, both full
                // width. Every seam is drawn whether or not its pane is -- it
                // is the only way back once a band has been dragged shut.
                if (sidebarShown > 0f) {
                    sidebarPane(Modifier.fillMaxWidth().height(sidebarShown.dp))
                }
                HorizontalSplitter(
                    prominent = sidebarShown <= 0f,
                    onDragStart = onSidebarGrab,
                    onDragEnd = onSidebarRelease,
                    // The sidebar is above the seam, so dragging down grows it.
                    onDrag = { total -> resizeSidebar(grabbedAt[0] + total.value) },
                )

                library(Modifier.fillMaxWidth().weight(1f))

                HorizontalSplitter(
                    prominent = dockShown <= 0f,
                    onDragStart = onDockGrab,
                    onDragEnd = onDockRelease,
                    // The dock is below the seam, so the sign flips: drag up to
                    // grow it, which is towards the finger.
                    onDrag = { total -> resizeDock(grabbedAt[1] - total.value) },
                )
                if (dockShown > 0f) dockPanels(Modifier.fillMaxWidth().height(dockShown.dp))
            } else Row(Modifier.weight(1f)) {
                if (sidebarShown > 0f) sidebarPane(Modifier.width(sidebarShown.dp))
                VerticalSplitter(
                    // Louder when the pane is shut: then the seam is not a
                    // divider between two visible things, it is the only sign
                    // the sidebar exists at all.
                    prominent = sidebarShown <= 0f,
                    onDragStart = onSidebarGrab,
                    onDragEnd = onSidebarRelease,
                    onDrag = { total -> resizeSidebar(grabbedAt[0] + total.value) },
                )

                library(Modifier.weight(1f).fillMaxHeight())

                // Dragging right narrows the dock, so the sign flips. Dragged
                // out from nothing it opens the lyrics panel; dragged shut it
                // closes both, rather than leaving a zero-width dock the
                // transport buttons still think is open.
                VerticalSplitter(
                    prominent = dockShown <= 0f,
                    onDragStart = onDockGrab,
                    onDragEnd = onDockRelease,
                    onDrag = { total -> resizeDock(grabbedAt[1] - total.value) },
                )
                if (dockShown > 0f) dockPanels(Modifier.width(dockShown.dp).fillMaxHeight())
            }

            StatusStrip(status, onStatusShown)
            FetchProgressBar(onOpen = callbacks.onFetch)

            // The transport bar is a pane like the others, so it gets a seam,
            // and it is measured from the grab like the others. Dragging up
            // makes it taller, which is why the movement is subtracted: the bar
            // grows towards the finger, not away from it.
            //
            // This one kept a running accumulator of its own, which was right
            // while the seam reported per-event deltas and became a runaway the
            // moment it started reporting the total since the grab -- every
            // event re-subtracted the whole journey. Anchoring it to
            // [grabbedAt] is both the fix and the same rule the other three
            // seams follow.
            HorizontalSplitter(
                onDragStart = { grabbedAt[3] = UiSettings.controlBarHeight.value.toFloat() },
                onDrag = { total ->
                    UiSettings.controlBarHeight.value = (grabbedAt[3] - total.value)
                        .coerceIn(CONTROL_BAR_MIN, CONTROL_BAR_MAX)
                        .roundToInt()
                },
            )

            ControlBar(
                state = playback,
                position = position,
                track = currentTrack,
                onPlayPause = callbacks.onPlayPause,
                onNext = callbacks.onNext,
                onPrevious = callbacks.onPrevious,
                onSeek = callbacks.onSeek,
                onToggleShuffle = callbacks.onToggleShuffle,
                onCycleRepeat = callbacks.onCycleRepeat,
                onOpenEq = callbacks.onOpenEq,
                // The dock is the only place these live now, at every width.
                // Reopening also pushes the dock back to a usable width, or a
                // panel toggled on after the seam was dragged shut would come
                // back with nothing to draw in.
                // What the button toggles is what is *on screen*, not the
                // stored flag: with the dock dragged shut its flags are still
                // set -- that is how it remembers its contents -- and toggling
                // those would have turned "show the queue" into "hide it".
                onOpenQueue = {
                    if (dockShown > 0f && dockQueue) {
                        UiSettings.queuePanelOpen.value = false
                        if (!dockLyrics) setDockSize(0f)
                    } else {
                        UiSettings.queuePanelOpen.value = true
                        resizeDock(maxOf(storedDock, dockReopen))
                    }
                },
                onOpenLyrics = {
                    if (dockShown > 0f && dockLyrics) {
                        UiSettings.lyricsPanelOpen.value = false
                        if (!dockQueue) setDockSize(0f)
                    } else {
                        UiSettings.lyricsPanelOpen.value = true
                        resizeDock(maxOf(storedDock, dockReopen))
                    }
                },
                onOpenNowPlaying = callbacks.onOpenNowPlaying,
                onOpenSettings = callbacks.onOpenSettings,
                onBlackout = callbacks.onBlackout,
            )
        }

        // The ghost that follows the finger during a queue drag. Drawn last
        // so it floats over both panes, and positioned in window coordinates
        // because the drag crosses from one pane into the other.
        QueueDrag.track?.let { dragged ->
            val ghostW = 220.dp
            with(LocalDensity.current) {
                Box(
                    Modifier
                        .offset {
                            androidx.compose.ui.unit.IntOffset(
                                (QueueDrag.position.x - ghostW.toPx() / 2).toInt(),
                                (QueueDrag.position.y - 20.dp.toPx()).toInt(),
                            )
                        }
                        .width(ghostW)
                        .background(
                            VoidTheme.palette.bg3,
                            rememberShape(20.dp),
                        )
                        .border(
                            1.dp,
                            VoidTheme.palette.accent,
                            rememberShape(20.dp),
                        )
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Text(
                        dragged.title,
                        color = VoidTheme.palette.fg,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                }
            }
        }

    }
}

/**
 * One-line transient feedback, the desktop's status bar.
 *
 * Auto-clears rather than needing dismissal: these are outcomes ("12 renamed"),
 * not errors that need acknowledging.
 */
@Composable
private fun StatusStrip(status: String, onShown: () -> Unit) {
    val p = VoidTheme.palette
    LaunchedEffect(status) {
        if (status.isNotBlank()) {
            kotlinx.coroutines.delay(4000)
            onShown()
        }
    }
    androidx.compose.animation.AnimatedVisibility(visible = status.isNotBlank()) {
        Text(
            status,
            Modifier.fillMaxWidth().background(p.bg3).padding(horizontal = 14.dp, vertical = 6.dp),
            color = p.fg,
            fontSize = 13.sp,
        )
    }
}

/**
 * How the shell shares its width.
 *
 * [MIN_LIBRARY_WIDTH] is what the library keeps whatever the side panes were
 * dragged to -- below it the sort chips and a track title have nowhere to go.
 * [PANE_MIN] is the width under which a pane stops being worth drawing and
 * collapses to its seam. The reopen widths are what a collapsed pane comes
 * back at when it is asked for by button rather than by drag.
 */
private val MIN_LIBRARY_WIDTH = 200.dp
private val PANE_MIN = 110.dp
private val SIDEBAR_REOPEN = 200.dp
private val DOCK_REOPEN = 240.dp

/**
 * The same three, for the portrait bands.
 *
 * A band is measured against the screen's *height*, which is the long side, so
 * the numbers are not the widths: the library keeps more of it
 * ([MIN_LIBRARY_HEIGHT]) because a list needs rows to be a list, and a band is
 * worth drawing at a smaller size than a column is ([PANE_MIN_BAND]) because it
 * has the full width to lay its contents out across.
 */
private val MIN_LIBRARY_HEIGHT = 220.dp

/** Filter line, chip line, action line, and the padding around them. */
private const val SIDEBAR_BAND_DEFAULT = 140f
private val PANE_MIN_BAND = 84.dp
private val SIDEBAR_REOPEN_BAND = SIDEBAR_BAND_DEFAULT.dp
private val DOCK_REOPEN_BAND = 300.dp

/** The two seams, plus the slack that keeps a rounding error off the library. */
private const val SEAM_ALLOWANCE = 16f

/**
 * Roughly what the status strip, the fetch bar and the seams take out of the
 * dock's height in landscape -- enough to convert the inner seam's travel into
 * a fraction without measuring, which would cost a layout pass per frame.
 */
private const val DOCK_CHROME = 40f

private val SORT_BAR_KEYS = listOf(
    SortKey.TITLE, SortKey.ARTIST, SortKey.ALBUM, SortKey.LENGTH, SortKey.TYPE,
)

/**
 * The desktop's sort strip: "Sort by: Title Artist Album Length Type" on the
 * left, the visible count on the right.
 *
 * Nothing else. The view toggle and the fetch menu used to sit here after the
 * old header row was dropped, but they were two more things competing with the
 * chips for a phone's width -- and both already live in the settings sheet
 * (VIEW > Yerleşim, FETCH), which is where the desktop keeps them too.
 */
@Composable
private fun SortBar(
    sortKey: SortKey,
    sortAsc: Boolean,
    count: Int,
    showMenu: Boolean,
    onSort: (SortKey) -> Unit,
    onShowSidebar: () -> Unit,
) {
    val p = VoidTheme.palette
    Row(
        Modifier
            .fillMaxWidth()
            .background(p.bg2)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showMenu) {
            IconButton(onShowSidebar, Modifier.size(32.dp)) {
                Icon(Icons.Default.Menu, "Kenar çubuğu", tint = p.fg2,
                    modifier = Modifier.size(18.dp))
            }
            Spacer(Modifier.width(4.dp))
        }
        Text("Sort by:", color = p.fg2, fontSize = 13.sp)
        Spacer(Modifier.width(6.dp))
        // The five the desktop's sort bar offers; sample rate and bit depth
        // exist only as list-view column headers (views.py:1697).
        //
        // Scrollable, and weighted so the count keeps its room: on a phone
        // the five chips are wider than the bar, and a Row lays the surplus
        // past the edge rather than shrinking it -- the count was off-screen
        // with no way to reach it.
        Row(
            Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SORT_BAR_KEYS.forEach { key ->
                SortChip(key, key == sortKey, sortAsc) { onSort(key) }
                Spacer(Modifier.width(4.dp))
            }
        }
        Spacer(Modifier.width(6.dp))
        Text("$count tracks", color = p.fg2, fontSize = 13.sp)
    }
}

@Composable
private fun SortChip(
    key: SortKey,
    selected: Boolean,
    ascending: Boolean,
    onClick: () -> Unit,
) {
    val p = VoidTheme.palette
    val shape = rememberShape(14.dp)
    Box(
        Modifier
            .clip(shape)
            .background(if (selected) p.accent else p.bg3)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        val label = when (key) {
            SortKey.TITLE -> "Title"
            SortKey.ARTIST -> "Artist"
            SortKey.ALBUM -> "Album"
            SortKey.LENGTH -> "Length"
            SortKey.TYPE -> "Type"
            SortKey.SAMPLE_RATE -> "Sample Rate"
            SortKey.BIT_DEPTH -> "Bit Depth"
        }
        Text(
            // The arrow only on the active chip, as on the desktop: an arrow on
            // every chip would claim they all have a direction.
            if (selected) label + if (ascending) " ▲" else " ▼" else label,
            color = if (selected) androidx.compose.ui.graphics.Color.White else p.fg,
            fontSize = 13.sp,
        )
    }
}

/** Everything the shell needs to call back into. */
data class ShellCallbacks(
    val onQueryChange: (String) -> Unit,
    val onRescan: () -> Unit,
    val onOpenEq: () -> Unit,
    val onOpenSettings: () -> Unit,
    /** Reopens the fetch popup for a job -- the progress strip taps into it. */
    val onFetch: (org.voidpulse.work.MetadataFetchWorker.Job) -> Unit,
    val onPlay: (Track) -> Unit,
    val onLongPress: (Track) -> Unit,
    /** The long press became a drag; close whatever it opened. */
    val onLongPressCancel: () -> Unit,
    val onPlayPause: () -> Unit,
    val onNext: () -> Unit,
    val onPrevious: () -> Unit,
    val onSeek: (Long) -> Unit,
    val onToggleShuffle: () -> Unit,
    val onCycleRepeat: () -> Unit,
    val onOpenNowPlaying: () -> Unit,
    val onBlackout: () -> Unit,
    val onSort: (SortKey) -> Unit,
    val onSelectPlaylist: (Long?) -> Unit,
    val onRemovePlaylist: (Playlist) -> Unit,
    val onRenamePlaylist: (Playlist, String) -> Unit,
    val onMovePlaylist: (Int, Int) -> Unit,
    val onCreatePlaylist: () -> Unit,
    val onAddFolder: () -> Unit,
    val onImportM3u: () -> Unit,
    val onExportM3u: () -> Unit,
    /**
     * Batch rename over the visible library, the desktop's "Rename…".
     * Reached from the sidebar's Library Management menu now that the settings
     * sheet no longer carries it.
     */
    val onRenameLibrary: () -> Unit,
    val onPlayQueueIndex: (Int) -> Unit,
    val onClearQueue: () -> Unit,
    val onRemoveQueueItem: (Int) -> Unit,
    /** A track dropped onto the queue panel. */
    val onAddToQueue: (Track, Int) -> Unit,
    val onMoveQueueItem: (Int, Int) -> Unit,
)

/**
 * How far the transport bar may be dragged.
 *
 * The floor is what the row of controls needs to stay usable -- below it the
 * play button and the track title start colliding. The ceiling keeps the
 * spectrum from eating a small tablet's whole library view.
 */
private const val CONTROL_BAR_MIN = 64f
private const val CONTROL_BAR_MAX = 360f
