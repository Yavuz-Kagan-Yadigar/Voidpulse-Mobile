package org.voidpulse

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.background
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.util.UnstableApi
import androidx.activity.result.IntentSenderRequest
import org.voidpulse.audio.AudioProbe
import org.voidpulse.tags.TagIo
import org.voidpulse.work.MetadataFetchWorker
import org.voidpulse.ui.BlackoutOverlay
import org.voidpulse.ui.EqScreen
import org.voidpulse.ui.LyricsEditDialog
import org.voidpulse.ui.RenameDialog
import org.voidpulse.ui.ShellCallbacks
import org.voidpulse.ui.TagEditDialog
import org.voidpulse.ui.TrackAction
import org.voidpulse.ui.TrackContextSheet
import org.voidpulse.ui.SettingsSheet
import org.voidpulse.ui.VoidPulseShell
import org.voidpulse.ui.UiSettings
import org.voidpulse.ui.rememberAudioInfo
import org.voidpulse.ui.MainViewModel
import org.voidpulse.ui.NowPlayingScreen
import org.voidpulse.ui.theme.VoidPulseTheme

/** The audio-library read permission, which moved in API 33. */
private val AUDIO_PERMISSION =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) Manifest.permission.READ_MEDIA_AUDIO
    else Manifest.permission.READ_EXTERNAL_STORAGE

class MainActivity : ComponentActivity() {
    /**
     * The most recent "Open With" URI, or null when the app was launched
     * normally. A flow rather than a plain field because the intent can also
     * arrive while the activity is already up (onNewIntent).
     */
    /**
     * The file an ACTION_VIEW intent asked for, tagged with which delivery it
     * came from.
     *
     * The tag is what makes "the activity was recreated and this flow replayed
     * its value" distinguishable from "the user opened this file again". The
     * URI alone cannot tell them apart, and treating them the same meant a
     * file opened once could never be opened again for the life of the
     * process -- tapping it in a file manager a second time did nothing at
     * all.
     */
    private val openUri =
        kotlinx.coroutines.flow.MutableStateFlow<org.voidpulse.ui.OpenRequest?>(null)

    // Process-scoped, not per-activity.
    //
    // As an instance field this reset to zero every time the activity was
    // recreated, while the view model that compares against it did not -- so
    // after one recreation every delivery looked older than the last one
    // handled and was dropped. Measured on a second device, where the activity
    // is recreated between intents: the first file played and nothing after it
    // ever did.
    private companion object {
        var openSeq = 0L
    }

    private fun requestOpen(intent: android.content.Intent?) {
        uriOf(intent)?.let { openUri.value = org.voidpulse.ui.OpenRequest(it, ++openSeq) }
    }

    override fun onStart() {
        super.onStart()
        // Not viewModelRef: that is only set once composition has run, which
        // is after the first onStart and never again after a re-creation.
        androidx.lifecycle.ViewModelProvider(this)[MainViewModel::class.java].uiActive.value = true
    }

    override fun onStop() {
        super.onStop()
        androidx.lifecycle.ViewModelProvider(this)[MainViewModel::class.java].uiActive.value = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Boot.mark("activity onCreate")
        // Started here rather than from the view model's constructor: it is a
        // DataStore read on IO that everything on screen waits for, and from
        // the view model it did not begin until the first composition had
        // already been laid out -- 340 ms of file read serialised after 560 ms
        // of Compose startup instead of running underneath it.
        org.voidpulse.data.SettingsStore.start(applicationContext)
        // The same view model the composition will ask for, told to start
        // scanning now. Only with the permission already in hand: without it
        // the scan would come back short and the grant that follows would have
        // to redo it anyway, which is what the effect in the composition is
        // still there for.
        val vm = androidx.lifecycle.ViewModelProvider(this)[MainViewModel::class.java]
        // Bound here rather than from a `LaunchedEffect`, which does not run
        // until the first composition is laid out -- measured at 1.5 s after
        // the gates opened, with nothing else happening in between.
        //
        // This was tried once before and reverted: binding early put the
        // service's onCreate inside the library scan, and `buildPlayer()`
        // -- normally 130 ms -- took nine and a half seconds because the scan
        // had the dispatcher. That was a reason to stop the scan from
        // monopolising the machine, which [MainViewModel.scanDispatcher] now
        // does, rather than a reason to bind late.
        //
        // Binding needs no audio permission -- it is this app's own service --
        // and an ACTION_VIEW file has to play even when the library permission
        // was refused, so it is not behind the check below.
        vm.connect()
        if (ContextCompat.checkSelfPermission(this, AUDIO_PERMISSION) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            vm.autoScan()
        }
        enableEdgeToEdge()
        org.voidpulse.library.CoverLoader.attach(this)
        requestOpen(intent)
        setContent { VoidPulseTheme { VoidPulseApp(openUri = openUri) } }
    }

    /**
     * Hardware-keyboard shortcuts, the same set the desktop binds
     * (main_window.py:2479).
     *
     * Media keys are not here: `MediaSession` already receives them, from the
     * headset and over Bluetooth AVRCP as well, and handling them twice would
     * toggle playback twice. These are the ones a keyboard adds -- tablets take
     * keyboard covers, and on those the app was inert.
     */
    // androidx marks ComponentActivity.dispatchKeyEvent @RestrictTo, but an
    // override has to call through or key dispatch stops for the whole window.
    // Overriding it is the documented way to see keys before the view tree.
    @Suppress("RestrictedApi")
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        // `dispatchKeyEvent`, not `onKeyDown`: Compose's view takes focus and
        // consumes keys before they ever reach the Activity callback -- Space
        // simply did nothing. This sees the event first, and hands on anything
        // it does not claim.
        if (event.action != android.view.KeyEvent.ACTION_DOWN || event.repeatCount != 0) {
            return super.dispatchKeyEvent(event)
        }
        val vm = viewModelRef ?: return super.dispatchKeyEvent(event)
        // A focused text field keeps its keys: space in the search box is a
        // space, not a play/pause.
        if (searchHasFocus) return super.dispatchKeyEvent(event)
        when (event.keyCode) {
            android.view.KeyEvent.KEYCODE_SPACE -> vm.togglePlayPause()
            android.view.KeyEvent.KEYCODE_DPAD_LEFT -> vm.seekBy(-5_000)
            android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> vm.seekBy(5_000)
            android.view.KeyEvent.KEYCODE_LEFT_BRACKET -> vm.previous()
            android.view.KeyEvent.KEYCODE_RIGHT_BRACKET -> vm.next()
            android.view.KeyEvent.KEYCODE_F ->
                if (event.isCtrlPressed) org.voidpulse.ui.UiEvents.focusSearch()
                else return super.dispatchKeyEvent(event)
            else -> return super.dispatchKeyEvent(event)
        }
        return true
    }

    /** Set by the search field so its own typing is never a shortcut. */
    @Volatile
    var searchHasFocus: Boolean = false

    /**
     * The view model the shortcuts talk to.
     *
     * `onKeyDown` is an Activity callback, outside composition, so it cannot
     * ask for the view model the way a composable does.
     */
    var viewModelRef: org.voidpulse.ui.MainViewModel? = null

    /**
     * The platform's own "the user did something" hook, used for the blackout
     * overlay's idle timer -- see [org.voidpulse.ui.UserInteraction].
     */
    override fun onUserInteraction() {
        super.onUserInteraction()
        org.voidpulse.ui.UserInteraction.touched()
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        requestOpen(intent)
    }

    private fun uriOf(intent: android.content.Intent?): android.net.Uri? =
        if (intent?.action == android.content.Intent.ACTION_VIEW) intent.data else null
}

// `@UnstableApi`, not `@OptIn(UnstableApi::class)`: Media3's marker is not a
// `@RequiresOptIn` annotation, so the opt-in form compiled to nothing at all
// and the compiler said so.
@UnstableApi
@Composable
private fun VoidPulseApp(
    vm: MainViewModel = viewModel(),
    openUri: kotlinx.coroutines.flow.StateFlow<org.voidpulse.ui.OpenRequest?> =
        kotlinx.coroutines.flow.MutableStateFlow(null),
) {
    val context = LocalContext.current
    // Hands the activity's key handler something to call.
    val hostActivity = androidx.activity.compose.LocalActivity.current as? MainActivity
    DisposableEffect(vm, hostActivity) {
        val activity = hostActivity
        activity?.viewModelRef = vm
        onDispose { activity?.viewModelRef = null }
    }
    var granted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, AUDIO_PERMISSION) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    val request = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted = it }

    // The output-path probe, only when someone has asked for it:
    //
    //     adb shell setprop log.tag.VoidPulseProbe DEBUG
    //
    // It opens and closes twenty-odd AAudio streams to find out what the
    // device will grant, which is a second or more of the audio HAL's
    // attention -- spent on every cold start, in parallel with the library
    // scan, for a report nobody reads unless they are debugging the output
    // path. What the *app* needs from it is asked for in the settings sheet,
    // one probe at a time (rememberAudioInfo).
    LaunchedEffect(Unit) {
        if (!android.util.Log.isLoggable("VoidPulseProbe", android.util.Log.DEBUG)) {
            return@LaunchedEffect
        }
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { AudioProbe.fullReport(context) }
        }
    }

    // The folder the library is read from. Blank means it has never been
    // picked, which is what the gate below is for -- but only once the stored
    // settings have actually been read, or every launch would flash the gate
    // before the saved path arrived.
    val musicRoot by UiSettings.musicRoot.collectAsStateWithLifecycle()
    val settingsLoaded by org.voidpulse.data.SettingsStore.loaded.collectAsStateWithLifecycle()
    val rootPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            context.contentResolver.takePersistableUriPermission(
                uri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
            org.voidpulse.library.MediaStoreScanner.pathOf(uri)?.let {
                UiSettings.musicRoot.value = it
            }
        }
    }

    // The scan is kicked off *before* the session is connected, and that
    // order is the point. `connect()` binds the playback service, and a bind
    // runs the service's onCreate on this very thread -- two ExoPlayers, a
    // MediaSession and a restored queue, measured at 1.2 seconds on the test
    // tablet. Behind it, the effect that starts the scan could not even reach
    // its first line, so the library waited on the player rather than on
    // anything to do with the library. Started first, the scan's own IO runs
    // *during* that bind instead of after it.
    //
    // Re-scans when the folder changes, which is also how the first pick and a
    // later change in settings take effect.
    LaunchedEffect(granted, settingsLoaded, musicRoot) {
        if (granted && settingsLoaded && musicRoot.isNotBlank()) vm.scanLibrary()
    }
    LaunchedEffect(granted) {
        if (granted) vm.connect() else request.launch(AUDIO_PERMISSION)
    }

    // Handled ahead of the permission gate on purpose: an ACTION_VIEW intent
    // carries its own read grant for that one URI, so an opened file must play
    // even when the library permission has been refused.
    LaunchedEffect(Unit) {
        openUri.collect { r -> if (r != null) { vm.connect(); vm.openUri(r.uri, r.id) } }
    }

    Boot.mark("first composition")
    if (!granted) {
        PermissionGate { request.launch(AUDIO_PERMISSION) }
        return
    }
    if (!settingsLoaded) return
    Boot.mark("settings loaded")
    if (musicRoot.isBlank()) {
        MusicFolderGate { rootPicker.launch(null) }
        return
    }

    Boot.mark("gates passed")
    val tracks by vm.visibleTracks.collectAsStateWithLifecycle()
    val total by vm.trackCount.collectAsStateWithLifecycle()
    val scanning by vm.scanning.collectAsStateWithLifecycle()
    val query by vm.query.collectAsStateWithLifecycle()
    val playback by vm.playback.collectAsStateWithLifecycle()

    var nowPlayingOpen by rememberSaveable { mutableStateOf(false) }
    var eqOpen by rememberSaveable { mutableStateOf(false) }
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    var blackoutOpen by rememberSaveable { mutableStateOf(false) }

    // The batch-fetch popup: which job it is showing, if any. Opening it does
    // not start anything -- the desktop's dialog waits for Start too.
    var fetchDialog by remember { mutableStateOf<MetadataFetchWorker.Job?>(null) }

    // Writing tags into media the app does not own needs the user's consent,
    // per file, on Android 11+. `createWriteRequest` asks once for a whole
    // batch, so the ask is made when a screen that writes is *opened* rather
    // than when it tries to write: a tag editor that only discovers the
    // problem on Save, or a fetch that logs a permission failure per file, is
    // a dialog the user has to back out of and redo.
    var afterGrant by remember { mutableStateOf<(() -> Unit)?>(null) }

    val writeAccess = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val next = afterGrant
        afterGrant = null
        // Refused is not a reason to hide the screen: the user may only want
        // to look, and the ones that can still work read-only do.
        next?.invoke()
    }

    /**
     * Ask for write access to [uris], then run [then] either way.
     *
     * Below API 30 the storage permission already covers writing, and
     * `requestWriteAccess` says so by returning null.
     */
    fun withWriteAccess(uris: List<android.net.Uri>, then: () -> Unit) {
        val sender = if (uris.isEmpty()) null else TagIo.requestWriteAccess(context, uris)
        if (sender == null) {
            then()
            return
        }
        afterGrant = then
        writeAccess.launch(IntentSenderRequest.Builder(sender).build())
    }

    // Log lines are named from the tags, not the file name the desktop uses.
    // Half this library lives on a FAT card and was named for it -- "Hey
    // G__n__l Edip Akbayram" on disk, "Hey Gönül" / "Edip Akbayram" in the
    // tags -- so the file name would print the mangling rather than the track.
    // The file name is still the fallback for anything with no tags at all.
    fun queueItems() = tracks.map { t ->
        val label = listOf(t.title, t.artist).filter { it.isNotBlank() }.joinToString(" — ")
        MetadataFetchWorker.Item(
            t.uri,
            label.ifBlank {
                t.displayPath.substringAfterLast('/').substringBeforeLast('.').ifBlank { "?" }
            },
        )
    }

    // Permission was taken when the popup opened, so Start just starts.
    fun startFetch(job: MetadataFetchWorker.Job, force: Boolean = false) {
        val items = queueItems()
        if (items.isEmpty()) return
        MetadataFetchWorker.enqueue(
            context, job, items,
            lastFmKey = UiSettings.lastFmApiKey.value, force = force,
        )
    }

    // The player only knows a media id; the cover lives on the library row.
    val currentTrack by vm.currentTrack.collectAsStateWithLifecycle()

    val playlists by vm.playlists.collectAsStateWithLifecycle()
    val selectedPlaylist by vm.selectedPlaylist.collectAsStateWithLifecycle()
    val queue by vm.queue.collectAsStateWithLifecycle()
    val lyrics by vm.lyrics.collectAsStateWithLifecycle()
    val sortKey by vm.sortKey.collectAsStateWithLifecycle()
    val sortAsc by vm.sortAsc.collectAsStateWithLifecycle()
    val libraryCount by vm.libraryCount.collectAsStateWithLifecycle()
    var newPlaylistDialog by remember { mutableStateOf(false) }
    val sleepRemaining by vm.sleepRemainingSec.collectAsStateWithLifecycle()
    val status by vm.status.collectAsStateWithLifecycle()
    var contextTrack by remember { mutableStateOf<org.voidpulse.library.Track?>(null) }
    var tagEditTrack by remember { mutableStateOf<org.voidpulse.library.Track?>(null) }
    var lyricsEditTrack by remember { mutableStateOf<org.voidpulse.library.Track?>(null) }
    var renameTracks by remember { mutableStateOf<List<org.voidpulse.library.Track>?>(null) }

    // SAF folder picking. MediaStore already covers the shared library, so
    // this is for folders it does not index; the grant is persisted so the
    // choice survives a restart.
    val m3uImporter = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val name = uri.lastPathSegment?.substringAfterLast('/')
                ?.substringBeforeLast('.') ?: "Playlist"
            vm.importM3u(uri, name)
        }
    }
    val m3uExporter = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("audio/x-mpegurl")
    ) { uri -> if (uri != null) vm.exportM3u(uri) }

    val eqImporter = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) vm.importEqJson(uri) }
    val eqExporter = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri -> if (uri != null) vm.exportEqJson(uri) }

    val folderPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            context.contentResolver.takePersistableUriPermission(
                uri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
            // The desktop turns an added folder into a playlist of its own
            // (main_window.py:1199); a bare re-index would leave the user with
            // no sign anything happened.
            vm.addFolder(uri)
        }
    }

    VoidPulseShell(
        tracks = tracks,
        total = total,
        scanning = scanning,
        query = query,
        playback = playback,
        currentTrack = currentTrack,
        playlists = playlists,
        selectedPlaylist = selectedPlaylist,
        queue = queue,
        lyrics = lyrics,
        sortKey = sortKey,
        sortAsc = sortAsc,
        libraryCount = libraryCount,
        // The flow itself, not a collected value: the position ticks four
        // times a second and collecting it here would recompose the whole
        // shell -- library table included -- on every tick.
        position = vm.position,
        status = status,
        onStatusShown = vm::clearStatus,
        blackoutOpen = blackoutOpen,
        callbacks = ShellCallbacks(
            onQueryChange = vm::setQuery,
            onRescan = { vm.scanLibrary(force = true) },
            onOpenEq = { eqOpen = true },
            onOpenSettings = { settingsOpen = true },
            onFetch = { job ->
                withWriteAccess(tracks.map { it.uri }) { fetchDialog = job }
            },
            onPlay = vm::play,
            onLongPress = { contextTrack = it },
            onLongPressCancel = { contextTrack = null },
            onPlayPause = vm::togglePlayPause,
            onNext = { vm.next() },
            onPrevious = { vm.previous() },
            onSeek = { vm.seekTo(it) },
            onToggleShuffle = { vm.toggleShuffle() },
            onCycleRepeat = { vm.cycleRepeat() },
            onOpenNowPlaying = { nowPlayingOpen = true },
            onBlackout = { blackoutOpen = true },
            onSort = vm::setSort,
            onSelectPlaylist = vm::selectPlaylist,
            onRemovePlaylist = vm::removePlaylist,
            onRenamePlaylist = vm::renamePlaylist,
            onMovePlaylist = vm::movePlaylist,
            onCreatePlaylist = { newPlaylistDialog = true },
            onAddFolder = { folderPicker.launch(null) },
            onImportM3u = { m3uImporter.launch(arrayOf("*/*")) },
            onExportM3u = { m3uExporter.launch("voidpulse.m3u8") },
            // A batch rename needs the same write permission the tag and gain
            // fetches ask for, and it works on the list the user can see.
            onRenameLibrary = {
                withWriteAccess(tracks.map { it.uri }) { renameTracks = tracks }
            },
            onPlayQueueIndex = vm::playQueueIndex,
            onClearQueue = vm::clearQueue,
            onRemoveQueueItem = vm::removeQueueItem,
            onAddToQueue = { t, at -> vm.addToQueue(t, at) },
            onMoveQueueItem = vm::moveQueueItem,
        ),
    )

    contextTrack?.let { track ->
        TrackContextSheet(
            track = track,
            playlists = playlists,
            currentPlaylistId = selectedPlaylist,
            onAction = { action ->
                when (action) {
                    is TrackAction.Play -> vm.play(track)
                    is TrackAction.PlayNext -> vm.playNext(track)
                    is TrackAction.AddToQueue -> vm.addToQueue(track)
                    is TrackAction.AddToPlaylist -> vm.addToPlaylist(action.playlistId, listOf(track))
                    is TrackAction.RemoveFromPlaylist ->
                        vm.removeFromPlaylist(action.playlistId, track.id)
                    is TrackAction.EditTags ->
                        withWriteAccess(listOf(track.uri)) { tagEditTrack = track }
                    is TrackAction.EditLyrics ->
                        withWriteAccess(listOf(track.uri)) { lyricsEditTrack = track }
                    is TrackAction.Rename ->
                        withWriteAccess(listOf(track.uri)) { renameTracks = listOf(track) }
                }
            },
            onDismiss = { contextTrack = null },
        )
    }

    tagEditTrack?.let { track ->
        TagEditDialog(
            track = track,
            onSaved = { vm.refreshTrack(track.id); tagEditTrack = null },
            onDismiss = { tagEditTrack = null },
        )
    }

    lyricsEditTrack?.let { track ->
        // The dialog reads the track's own embedded lyrics; it used to be
        // seeded from the now-playing state, which showed -- and would have
        // saved -- the wrong words on any other row.
        LyricsEditDialog(
            track = track,
            onSaved = { lyricsEditTrack = null },
            onDismiss = { lyricsEditTrack = null },
        )
    }

    renameTracks?.let { list ->
        RenameDialog(
            tracks = list,
            onConfirm = { pattern -> vm.renameTracks(list, pattern); renameTracks = null },
            onDismiss = { renameTracks = null },
        )
    }

    if (newPlaylistDialog) {
        NewPlaylistDialog(
            onConfirm = { vm.createPlaylist(it); newPlaylistDialog = false },
            onDismiss = { newPlaylistDialog = false },
        )
    }

    if (settingsOpen) {
        SettingsSheet(
            audioInfo = rememberAudioInfo(
                sampleRate = currentTrack?.sampleRate ?: 0,
                bitDepth = currentTrack?.bitDepth ?: 0,
                fileType = currentTrack?.fileType.orEmpty(),
            ),
            sleepRemainingSec = sleepRemaining,
            onDismiss = { settingsOpen = false },
        )
    }

    fetchDialog?.let { job ->
        org.voidpulse.ui.FetchDialog(
            job = job,
            trackCount = tracks.size,
            onStart = { force -> startFetch(job, force) },
            onCancel = { MetadataFetchWorker.cancel(context, job) },
            // Dismissing only closes the window; the run keeps going in
            // WorkManager and the strip above the transport bar leads back to
            // it. That is the desktop's "Run in background" button.
            onDismiss = { fetchDialog = null },
        )
    }

    // The output being rebuilt: playback stops for a second or two while the
    // platform reopens the device at another rate, and a player that goes
    // quiet without saying why looks broken. See [OutputStatus].
    val outputSwitching by org.voidpulse.audio.OutputStatus.switching.collectAsStateWithLifecycle()
    val outputDetail by org.voidpulse.audio.OutputStatus.detail.collectAsStateWithLifecycle()
    if (outputSwitching) {
        androidx.compose.foundation.layout.Box(
            Modifier
                .fillMaxSize()
                .background(androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.55f)),
            contentAlignment = androidx.compose.ui.Alignment.Center,
        ) {
            androidx.compose.foundation.layout.Column(
                horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
            ) {
                androidx.compose.material3.CircularProgressIndicator(
                    color = org.voidpulse.ui.theme.VoidTheme.palette.accent,
                    strokeWidth = 3.dp,
                )
                androidx.compose.foundation.layout.Spacer(Modifier.height(12.dp))
                androidx.compose.material3.Text(
                    if (outputDetail.isBlank()) "Çıkış hazırlanıyor…"
                    else "Çıkış $outputDetail için hazırlanıyor…",
                    color = org.voidpulse.ui.theme.VoidTheme.palette.fg,
                    fontSize = 13.sp,
                )
            }
        }
    }

    if (blackoutOpen) {
        val overlayScale by org.voidpulse.ui.UiSettings.overlayScale.collectAsStateWithLifecycle()
        val overlayClock by org.voidpulse.ui.UiSettings.overlayClock.collectAsStateWithLifecycle()
        val overlayViz by org.voidpulse.ui.UiSettings.overlayViz.collectAsStateWithLifecycle()
        val overlayLyricsOn by org.voidpulse.ui.UiSettings.overlayLyrics.collectAsStateWithLifecycle()
        BlackoutOverlay(
            state = playback,
            position = vm.position,
            scalePercent = overlayScale,
            showClock = overlayClock,
            showViz = overlayViz,
            lyrics = lyrics,
            showLyrics = overlayLyricsOn,
            onDismiss = { blackoutOpen = false },
        )
    }
    AnimatedVisibility(
        visible = nowPlayingOpen,
        enter = slideInVertically { it },
        exit = slideOutVertically { it },
    ) {
        NowPlayingScreen(
            state = playback,
            position = vm.position,
            track = currentTrack,
            lyrics = lyrics,
            onPlayPause = vm::togglePlayPause,
            onNext = { vm.next() },
            onPrevious = { vm.previous() },
            onSeek = { vm.seekTo(it) },
            onBlackout = { blackoutOpen = true },
        )
    }
    if (nowPlayingOpen) {
        androidx.activity.compose.BackHandler { nowPlayingOpen = false }
    }

    AnimatedVisibility(
        visible = eqOpen,
        enter = slideInVertically { it },
        exit = slideOutVertically { it },
    ) {
        EqScreen(
            onBack = { eqOpen = false },
            onImportJson = { eqImporter.launch(arrayOf("application/json", "*/*")) },
            onExportJson = { eqExporter.launch("voidpulse-eq.json") },
            sampleRate = currentTrack?.sampleRate ?: 0,
        )
    }
    if (eqOpen) {
        androidx.activity.compose.BackHandler { eqOpen = false }
    }
}

@Composable
private fun PermissionGate(onRequest: () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(32.dp),
        ) {
            Text("VoidPulse müzik kütüphanenize erişmek için izin istiyor.")
            Spacer(Modifier.height(16.dp))
            Button(onClick = onRequest) { Text("İzin ver") }
        }
    }
}

/**
 * First-run folder pick.
 *
 * MediaStore's audio index is not a music library: notification tones, ringtones
 * and messenger voice notes all sit in it with `IS_MUSIC` set. The desktop build
 * never had this problem -- it scans folders the user names -- so this asks the
 * same question the desktop's "Add Folder" does, just before there is a library
 * rather than after.
 */
@Composable
private fun MusicFolderGate(onPick: () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(32.dp),
        ) {
            Text("Müzik klasörünüzü seçin.")
            Spacer(Modifier.height(6.dp))
            Text(
                "Kütüphane yalnızca bu klasörün altındaki dosyalardan oluşur; " +
                    "bildirim ve zil sesleri dışarıda kalır.",
                color = org.voidpulse.ui.theme.VoidTheme.palette.fg2,
            )
            Spacer(Modifier.height(16.dp))
            Button(onClick = onPick) { Text("Klasör seç") }
        }
    }
}

/** Name prompt for a new playlist, the desktop's "Create New Playlist" flow. */
@Composable
private fun NewPlaylistDialog(onConfirm: (String) -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf("") }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Yeni çalma listesi") },
        text = {
            androidx.compose.material3.OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                singleLine = true,
                placeholder = { Text("Ad") },
            )
        },
        confirmButton = {
            androidx.compose.material3.TextButton(
                onClick = { if (name.isNotBlank()) onConfirm(name.trim()) },
            ) { Text("Oluştur") }
        },
        dismissButton = {
            androidx.compose.material3.TextButton(onClick = onDismiss) { Text("Vazgeç") }
        },
    )
}
