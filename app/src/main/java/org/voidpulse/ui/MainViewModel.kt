package org.voidpulse.ui

import android.app.Application
import android.content.ComponentName
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.voidpulse.library.MediaStoreScanner
import org.voidpulse.library.Track
import org.voidpulse.lyrics.LyricsSources
import org.voidpulse.playback.PlaybackModes
import org.voidpulse.playback.PlaybackService
import org.voidpulse.audio.DspSettings
import org.voidpulse.data.SettingsStore
import org.voidpulse.tags.TagIo

/** What the UI needs to know about playback, independent of the player object. */
/**
 * Playback state that changes on events, not on the clock.
 *
 * The playing position deliberately lives outside this: it moves four times a
 * second, and folding it in here meant every tick produced a new instance and
 * recomposed the whole shell -- library table included -- for a number only
 * the seek bar and the lyrics pane read. It is [MainViewModel.position]
 * instead, and consumers collect the flow themselves so the recomposition
 * stops at them.
 */
data class PlaybackUiState(
    val isPlaying: Boolean = false,
    val currentTrackId: Long = -1,
    val title: String = "",
    val artist: String = "",
    val durationMs: Long = 0,
    val shuffle: Boolean = false,
    val repeatMode: Int = Player.REPEAT_MODE_OFF,
)

/** How many unplayable files in a row before the player gives up. */
private const val MAX_CONSECUTIVE_ERRORS = 5

/** Library sort keys, matching the desktop sort bar. */
/**
 * Sort fields.
 *
 * The last two exist only for the list view's header: the desktop's sort bar
 * (gallery mode) offers five, its table header seven (views.py:17).
 */
enum class SortKey { TITLE, ARTIST, ALBUM, LENGTH, TYPE, SAMPLE_RATE, BIT_DEPTH }

@UnstableApi
class MainViewModel(app: Application) : AndroidViewModel(app) {

    private var controller: MediaController? = null

    /**
     * Flips once the MediaController is usable.
     *
     * An "Open With" intent arrives before the service connection completes, so
     * the handler has to wait for this rather than silently dropping the file.
     */
    private val connected = MutableStateFlow(false)

    private val _tracks = MutableStateFlow<List<Track>>(emptyList())
    private val _query = MutableStateFlow("")
    private val _scanning = MutableStateFlow(false)
    private val _playback = MutableStateFlow(PlaybackUiState())
    // Backed by the persisted settings rather than owned here, so the sort you
    // left the app on is the sort you come back to.
    private val _sortKey = UiSettings.sortKey
    private val _sortAsc = UiSettings.sortAsc
    private val _playlists = MutableStateFlow<List<Playlist>>(emptyList())

    init {
        SettingsStore.start(app)
        // Every change to the library (scan, added folder, tag edit) is kept
        // for the next launch. Debounced: a scan and its follow-ups land as one write.
        @OptIn(kotlinx.coroutines.FlowPreview::class)
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            _tracks.drop(1).debounce(1_500).collect { tracks ->
                val root = scannedRoot ?: return@collect
                if (tracks.isEmpty() || tracks === cachedTracks) return@collect
                org.voidpulse.library.LibraryCache.save(app, root, tracks)
            }
        }
        viewModelScope.launch {
            SettingsStore.playlists.collect { _playlists.value = it }
        }
        // Sorting by a column MediaStore does not carry means reading every
        // file, so the read is started when that sort is chosen rather than
        // one row at a time as the user scrolls past them -- which would
        // re-sort the list under their finger for as long as it took.
        viewModelScope.launch {
            combine(_sortKey, _tracks) { key, tracks -> key to tracks }.collect { (key, tracks) ->
                if (key == SortKey.SAMPLE_RATE || key == SortKey.BIT_DEPTH) {
                    // IO, not Default: queuing a library consults the
                    // SharedPreferences tier once per track.
                    withContext(kotlinx.coroutines.Dispatchers.IO) {
                        org.voidpulse.library.AudioPropsIndex.prefetch(app, tracks)
                    }
                }
            }
        }
    }
    private val _selectedPlaylist = UiSettings.selectedPlaylist
    private val _queue = MutableStateFlow<List<Track>>(emptyList())
    private val _lyrics = MutableStateFlow<LyricsState>(LyricsState.Idle)
    private val _status = MutableStateFlow("")

    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()
    val playback: StateFlow<PlaybackUiState> = _playback.asStateFlow()
    val query: StateFlow<String> = _query.asStateFlow()
    val sortKey: StateFlow<SortKey> = _sortKey.asStateFlow()
    val sortAsc: StateFlow<Boolean> = _sortAsc.asStateFlow()
    val playlists: StateFlow<List<Playlist>> = _playlists.asStateFlow()
    val selectedPlaylist: StateFlow<Long?> = _selectedPlaylist.asStateFlow()
    val queue: StateFlow<List<Track>> = _queue.asStateFlow()
    val lyrics: StateFlow<LyricsState> = _lyrics.asStateFlow()

    /** Transient one-line feedback, the desktop's status bar. */
    val status: StateFlow<String> = _status.asStateFlow()

    fun clearStatus() { _status.value = "" }

    /**
     * New sample rates and bit depths arriving, but only while the list is
     * sorted by one of them.
     *
     * Both fields are read off the file lazily as rows are drawn
     * ([org.voidpulse.library.AudioPropsIndex]); a sort on either has to be
     * redone as the answers land. It is kept behind the sort key because the
     * index ticks once per row read -- forty times during a fling -- and
     * re-sorting the whole library on each of those, for a column nobody is
     * sorting by, would be the most expensive thing a scroll could do.
     */
    @OptIn(
        kotlinx.coroutines.ExperimentalCoroutinesApi::class,
        kotlinx.coroutines.FlowPreview::class,
    )
    private val propsTick: kotlinx.coroutines.flow.Flow<Int> =
        _sortKey.flatMapLatest { key ->
            if (key == SortKey.SAMPLE_RATE || key == SortKey.BIT_DEPTH) {
                // Coalesced: a burst of reads is one re-sort, not forty.
                // `onStart` because debounce delays its *first* value too, and
                // combine holds the whole list back until every input has one
                // -- the library would come up blank for a quarter of a second
                // on a launch that happened to be left on this sort.
                org.voidpulse.library.AudioPropsIndex.revision
                    .debounce(250)
                    .onStart { emit(0) }
            } else {
                kotlinx.coroutines.flow.flowOf(0)
            }
        }

    /** Library filtered by the search box, recomputed only when either changes. */
    val visibleTracks: StateFlow<List<Track>> =
        combine(
            _tracks, _query, _sortKey, _sortAsc, _selectedPlaylist, _playlists, propsTick,
        ) { values ->
            @Suppress("UNCHECKED_CAST")
            val tracks = values[0] as List<Track>
            val q = values[1] as String
            val sort = values[2] as SortKey
            val asc = values[3] as Boolean
            val plId = values[4] as Long?
            @Suppress("UNCHECKED_CAST")
            val lists = values[5] as List<Playlist>
            val scoped = if (plId == null) tracks else {
                val ids = lists.firstOrNull { it.id == plId }?.trackIds?.toSet() ?: emptySet()
                tracks.filter { it.id in ids }
            }
            val needle = q.trim().lowercase()
            val filtered =
                if (needle.isEmpty()) scoped else scoped.filter { needle in it.searchKey }
            val comparator: Comparator<Track> = when (sort) {
                SortKey.TITLE -> compareBy { it.title.lowercase() }
                SortKey.ARTIST -> compareBy(
                    { it.artist.lowercase() }, { it.album.lowercase() }, { it.trackNumber },
                )
                SortKey.ALBUM -> compareBy({ it.album.lowercase() }, { it.trackNumber })
                SortKey.LENGTH -> compareBy { it.duration }
                SortKey.TYPE -> compareBy({ it.fileType }, { it.title.lowercase() })
                // Through the index, not off the Track: MediaStore has no
                // column for either, so the record carries 0 for every row it
                // found and sorting on that compared nothing at all while the
                // table's own cells showed the real numbers.
                SortKey.SAMPLE_RATE -> compareBy(
                    { org.voidpulse.library.AudioPropsIndex.sampleRateOf(it) },
                    { it.title.lowercase() },
                )
                SortKey.BIT_DEPTH -> compareBy(
                    { org.voidpulse.library.AudioPropsIndex.bitDepthOf(it) },
                    { it.title.lowercase() },
                )
            }
            // Descending reverses the whole comparator, tie-breakers included,
            // which is what `sorted(..., reverse=True)` does on the desktop
            // (views.py:1729) -- not just the primary field.
            filtered.sortedWith(if (asc) comparator else comparator.reversed())
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * The track that is playing, resolved against the whole library.
     *
     * Deliberately not looked up in [visibleTracks]: that is the search- and
     * playlist-filtered view, so typing in the search box or opening a
     * playlist used to make the control bar's cover and format read-out vanish
     * mid-song. What is playing does not depend on what is being browsed.
     */
    val currentTrack: StateFlow<Track?> =
        combine(_tracks, _playback, _queue) { tracks, state, queue ->
            val id = state.currentTrackId
            tracks.firstOrNull { it.id == id } ?: queue.firstOrNull { it.id == id }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** The whole library, whatever is selected -- the sidebar's All Tracks. */
    val libraryCount: StateFlow<Int> = _tracks.map { it.size }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    /**
     * Tracks in the current scope, before the search box narrows it.
     *
     * The desktop's count label reports the open page's own track count
     * (`set_track_count(len(page.tracks))`, main_window.py:2124), so with a
     * playlist selected it is that playlist's size -- not the whole library's.
     */
    val trackCount: StateFlow<Int> =
        combine(_tracks, _selectedPlaylist, _playlists) { tracks, plId, lists ->
            if (plId == null) tracks.size
            else {
                val ids = lists.firstOrNull { it.id == plId }?.trackIds?.toSet() ?: emptySet()
                tracks.count { it.id in ids }
            }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    /** Consecutive failures, so a queue of broken files cannot spin forever. */
    private var errorRun = 0

    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            // Any successful playback clears the run: the guard below is about
            // a *streak* of failures, not a total.
            if (player.isPlaying) {
                errorRun = 0
                // Something played: whatever failed before is forgiven, and
                // the next failure on this item earns its own retry.
                lastFailedItem = -1
            }
            pushState()
        }

        /**
         * A file that will not play should say so and be stepped over.
         *
         * ExoPlayer's default is to stop the player, which on a queue means one
         * corrupt file ends the listening session in silence with nothing on
         * screen to explain it. The desktop puts its playback errors in the
         * status bar (main_window.py:1771); this does the same and moves on,
         * with a cap so a queue of unplayable files cannot loop.
         */
        /** The item a retry has already been spent on; -1 when none. */
        private var lastFailedItem = -1

        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
            val name = currentTrack.value?.title.orEmpty()
            _status.value = buildString {
                append("Çalınamadı")
                if (name.isNotBlank()) append(": ").append(name)
                append(" (").append(error.errorCodeName).append(")")
            }
            val c = controller ?: return
            errorRun++

            // Retry this track before giving up on it.
            //
            // Skipping straight to the next one treats every error as "this
            // file is broken", and most of them are not: an output that was
            // torn down mid-write, a decoder that lost its instance, a device
            // that re-enumerated. All of those come back on the next attempt,
            // which is exactly what the symptom looked like -- opus, m4a and
            // mp3 files skipped at random and playing fine when picked again.
            // One retry costs a moment; skipping costs the track.
            val item = c.currentMediaItemIndex
            if (item != lastFailedItem) {
                lastFailedItem = item
                _status.value += " — yeniden deneniyor"
                c.prepare()
                c.play()
                return
            }

            if (errorRun > MAX_CONSECUTIVE_ERRORS || !c.hasNextMediaItem()) {
                _status.value += " — durduruldu"
                return
            }
            lastFailedItem = -1
            c.seekToNextMediaItem()
            c.prepare()
            c.play()
        }
    }

    fun connect() {
        if (controller != null) return
        org.voidpulse.Boot.mark("controller: connect() called")
        val token = SessionToken(
            getApplication(),
            ComponentName(getApplication(), PlaybackService::class.java),
        )
        val future = MediaController.Builder(getApplication(), token).buildAsync()
        future.addListener({
            controller = future.get().also { it.addListener(listener) }
            controller?.volume = UiSettings.volumeGain()
            // Repeat is the service's to apply -- see [userRepeatMode]. Shuffle
            // still goes through the controller because Media3 keeps the
            // shuffled order on the player and the session is the way to it.
            controller?.shuffleModeEnabled = PlaybackModes.shuffle.value
            pushState()
            startPositionTicker()
            bindPlaybackSettings()
            org.voidpulse.Boot.mark("controller: connected")
            connected.value = true
        }, MoreExecutors.directExecutor())
    }

    /**
     * The player only emits events on state changes, so a steady playing
     * position needs its own tick. 250 ms is enough for a smooth seek bar
     * without waking the CPU the way a frame-rate poll would.
     */
    /**
     * Apply the playback settings that need a live controller.
     *
     * Only the volume now: the fade ramps and the sleep timer both moved to
     * the service, which outlives this. The volume stays because it is the
     * controller's own property.
     */
    private fun bindPlaybackSettings() {
        viewModelScope.launch {
            UiSettings.volumePercent.collect { pct ->
                controller?.volume = UiSettings.volumeGain(pct)
            }
        }
    }

    /**
     * Seconds left on the sleep timer.
     *
     * The countdown itself belongs to the service: running it here meant it was
     * cancelled with the view model, so a timer set and then left with the
     * screen off never fired -- which is the only way a sleep timer is used.
     * This is the read-through the settings sheet already expected.
     */
    val sleepRemainingSec: StateFlow<Int> = PlaybackModes.sleepRemainingSec.asStateFlow()

    /**
     * Fade out and stop.
     *
     * The ramp itself is the service's (PlaybackService.FadingPlayer): a fade
     * that lived here only happened when the app's own transport was the thing
     * being pressed, and the notification, the widget and a headset button all
     * cut instead.
     */
    fun fadeOutAndPause() {
        controller?.pause()
    }

    /**
     * The seek bar's second hand, running only while there is a second hand to
     * move.
     *
     * It used to be an unconditional `while (true) { delay(250) }`, which woke
     * the process four times a second for the life of the view model -- paused,
     * backgrounded, library idle -- to discover each time that nothing was
     * playing. `collectLatest` suspends the loop outright instead and the
     * player's own event restarts it, so a paused app costs nothing.
     */
    /**
     * Whether the activity is on screen. The seek bar's clock has no reader
     * when it is not -- screen off, another app in front -- and ticking it
     * four times a second for the length of an album is wakeups for nothing.
     * It resumes, with an immediate refresh, the moment the UI is back.
     */
    val uiActive = MutableStateFlow(true)

    private fun startPositionTicker() = viewModelScope.launch {
        kotlinx.coroutines.flow.combine(
            _playback.map { it.isPlaying }.distinctUntilChanged(), uiActive,
        ) { playing, active -> playing && active }
            .distinctUntilChanged()
            .collectLatest { ticking ->
            if (!ticking) return@collectLatest
            while (true) {
                controller?.let { c -> if (c.isPlaying) pushState() }
                delay(250)
            }
        }
    }

    private val _position = MutableStateFlow(0L)

    /** Playing position in ms, ticking on its own so it recomposes only its readers. */
    val position: StateFlow<Long> = _position.asStateFlow()

    private var lastLyricsTrackId = -1L

    // Declared here rather than with the other init work: it reads
    // [currentTrack] and [lastLyricsTrackId], both of which are initialised
    // further down the class.
    init {
        // Lyrics and gain follow the resolved track, not the player event that
        // announced it.
        //
        // They used to be refreshed from `pushState`, which resolves the id
        // against the library -- and on a cold resume (process killed, player
        // still on the same track) the library is empty at that moment. The
        // miss was cached in `lastLyricsTrackId`, the scan finished a moment
        // later, and nothing ever asked again: the panel stayed empty for the
        // rest of the session. `currentTrack` re-emits when the scan lands,
        // which is exactly the signal that was missing.
        viewModelScope.launch {
            currentTrack.collect { t ->
                val id = t?.id ?: -1L
                if (id == lastLyricsTrackId) return@collect
                lastLyricsTrackId = id
                refreshLyrics(t)
                refreshTrackGain(t)
            }
        }
    }

    private fun pushState() {
        val c = controller ?: return
        val md: MediaMetadata? = c.currentMediaItem?.mediaMetadata
        val id = c.currentMediaItem?.mediaId?.toLongOrNull() ?: -1
        _position.value = c.currentPosition.coerceAtLeast(0)
        syncQueue(c)
        val next = PlaybackUiState(
            isPlaying = c.isPlaying,
            currentTrackId = id,
            title = md?.title?.toString().orEmpty(),
            artist = md?.artist?.toString().orEmpty(),
            durationMs = c.duration.let { if (it > 0) it else 0 },
            shuffle = PlaybackModes.shuffle.value,
            repeatMode = userRepeatMode,
        )
        // Assigning an equal value to a StateFlow is a no-op, so this is only
        // belt and braces -- but it makes the intent explicit: the ticker must
        // not touch this flow at all in the common case.
        if (next != _playback.value) _playback.value = next
    }

    /**
     * Keep the queue honest as playback moves through it.
     *
     * Only two things can happen without us asking: the player starts a queued
     * track (it stops being queued), or the crossfade hands the whole list to
     * the other player, which drops the block. The second is why the block size
     * is re-derived rather than trusted.
     */
    private fun syncQueue(c: MediaController) {
        consumeQueuedIfStarted(c)
        val queued = _queue.value
        val start = c.currentMediaItemIndex + 1
        val count = c.mediaItemCount

        // The common case, answered by walking: the block after the current
        // item still *is* the queue, in order. This is called from every
        // position tick, and the previous shape built three intermediate lists
        // to reach the same conclusion four times a second.
        var matched = 0
        while (matched < queued.size) {
            val at = start + matched
            if (at >= count) break
            if (c.getMediaItemAt(at).mediaId != queued[matched].id.toString()) break
            matched++
        }
        if (matched == queued.size) return

        // Out of step: work out how much of the block is still ours -- entries
        // that belong to the queue but have moved within it -- and rebuild.
        val ids = queued.mapTo(HashSet(queued.size)) { it.id.toString() }
        var block = 0
        while (block < queued.size) {
            val at = start + block
            if (at >= count || c.getMediaItemAt(at).mediaId !in ids) break
            block++
        }
        queueBlockSize = block
        syncQueueBlock()
    }

    /**
     * Put the saved queue back.
     *
     * The desktop restores the queue on launch and marks the playing row but
     * does not resume (main_window.py:2455) -- opening a player should not
     * start making noise. Order is the whole point of a queue, so nothing here
     * sorts, and entries whose track has since disappeared are dropped.
     */
    private fun restoreQueue() {
        if (_queue.value.isNotEmpty()) return
        val ids = SettingsStore.queueIds.value
        if (ids.isEmpty()) return
        val byId = _tracks.value.associateBy { it.id }
        val tracks = ids.mapNotNull { byId[it] }
        if (tracks.isEmpty()) return
        _queue.value = tracks
        syncQueueBlock()
    }

    /**
     * Which folder the library on screen was built from, so the two callers
     * below cannot scan it twice.
     */
    private var scannedRoot: String? = null
    /** What [scanLibrary] loaded from the cache, so it is not written straight back. */
    @Volatile private var cachedTracks: List<Track>? = null
    private var autoScanStarted = false

    /**
     * Scan as soon as the settings say where, without waiting for a frame.
     *
     * Called from `MainActivity.onCreate` rather than from a `LaunchedEffect`,
     * and that is the whole point: effect bodies are dispatched on Compose's
     * frame clock, so every one of them waits for the first layout and draw of
     * the shell to finish -- 1.1 seconds of it on the test tablet, in which
     * nothing about the library had started. The scan does not need the UI to
     * exist, so it no longer waits for it.
     */
    fun autoScan() {
        if (autoScanStarted) return
        autoScanStarted = true
        // Off the main thread, and not as a detail: `viewModelScope` is
        // `Main.immediate`, so waiting for the settings file here and then
        // starting the scan put both behind whatever the main thread was doing
        // -- which at this moment is the first layout of the whole shell. The
        // scan touches nothing that belongs to the UI thread until it is done.
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.Default) {
            SettingsStore.loaded.first { it }
            scanLibrary().join()
        }
    }

    /**
     * @param force re-read even a folder that has already been scanned, for
     *   the sidebar's Refresh and for anything that edited files on disk.
     */
    /**
     * The scan runs here, and nowhere near the whole machine.
     *
     * On `Dispatchers.Default` it took every core it could get, and the cost
     * showed up somewhere that looks unrelated: building the two ExoPlayers in
     * the playback service, which happens on a cold start at the same time,
     * took **9.5 seconds** while the scan was reading 225 files. The same
     * construction takes about 250 ms when the scan is not competing with it.
     * Nothing about indexing a library is urgent enough to starve the thing
     * that makes sound.
     *
     * Two threads, because the work is mostly waiting on the filesystem
     * anyway, and leaving the rest of the pool alone is the entire point.
     */
    private val scanDispatcher =
        kotlinx.coroutines.Dispatchers.IO.limitedParallelism(2)

    /**
     * How long the scan waits for the playback service before going ahead.
     *
     * A ceiling, not an expectation: the service is up in a couple of hundred
     * milliseconds, and if something goes wrong with it the library still has
     * to appear.
     */
    private val PLAYERS_FIRST_TIMEOUT_MS = 5_000L

    fun scanLibrary(force: Boolean = false) =
        viewModelScope.launch(scanDispatcher) {
        val root = UiSettings.musicRoot.value
        if (root.isBlank()) return@launch

        // A launch shows the library the last scan left behind instead of
        // scanning again; only Refresh or a new music folder rescans.
        if (!force && root != scannedRoot && !_scanning.value) {
            val cached = org.voidpulse.library.LibraryCache.load(getApplication(), root)
            if (cached != null) {
                scannedRoot = root
                cachedTracks = cached
                _tracks.value = cached
                org.voidpulse.Boot.mark("library from cache")
                if (!connected.value) {
                    kotlinx.coroutines.withTimeoutOrNull(PLAYERS_FIRST_TIMEOUT_MS) {
                        connected.first { it }
                    }
                }
                withContext(kotlinx.coroutines.Dispatchers.Main) { restoreQueue() }
                return@launch
            }
        }

        // The players come first.
        //
        // Confining the scan to two threads stopped it from starving
        // `buildPlayer()` in the debug build, where the service started late
        // enough to miss the worst of it anyway. A release build starts the
        // service at 184 ms, right into the middle of the scan, and the same
        // starvation came back: player construction took 4.8 s against the
        // 130 ms it takes unopposed, and first audio went from 1.6 s to 8.6 s.
        // Two threads of file reading is still enough to hold up the one thing
        // the user is waiting for.
        //
        // The controller connecting is the signal that the service's onCreate
        // has finished, which is to say that the players exist. Bounded, so a
        // service that never arrives cannot cost the library entirely.
        if (!connected.value) {
            kotlinx.coroutines.withTimeoutOrNull(PLAYERS_FIRST_TIMEOUT_MS) {
                connected.first { it }
            }
        }
        // Two callers reach this -- [autoScan] and the composition, once its
        // gates are open -- and on a normal launch both fire for the same
        // folder. Whichever is second finds the work already done or running.
        if (!force && (_scanning.value || root == scannedRoot)) return@launch
        scannedRoot = root
        _scanning.value = true
        org.voidpulse.Boot.mark("scan started")
        val started = android.os.SystemClock.elapsedRealtime()
        var indexedMs = 0L
        try {
            // Started, not awaited: the folder walk below is a second provider
            // round-trip that does not need this until it has finished
            // listing, so the two overlap instead of queueing.
            val indexing = async(scanDispatcher) {
                MediaStoreScanner(getApplication()).scan(root)
                    .also { indexedMs = android.os.SystemClock.elapsedRealtime() - started }
            }
            // Folders the user added are re-walked here, not just at add time:
            // MediaStore does not index every tree, and replacing the library
            // with only its rows would drop those tracks on the next refresh.
            // This is what `_refresh_library` does with `_known_paths`
            // (main_window.py:1181).
            val extra = ArrayList<Track>()
            val scanner = org.voidpulse.library.FolderScanner(getApplication())
            // Resolved on first use, which is inside the first folder scan.
            suspend fun indexed(): List<Track> = indexing.await()
            // uri -> (folder name, ids), the name being how playlists made
            // before folders were remembered by URI are matched up.
            val scanned = LinkedHashMap<String, Pair<String, List<Long>>>()
            for (uri in SettingsStore.folders.value) {
                val result = runCatching {
                    scanner.scan(android.net.Uri.parse(uri)) { indexed() + extra }
                }.getOrNull() ?: continue
                extra += result.newTracks
                scanned[uri] = result.label to result.tracks.map { it.id }
            }
            val indexedTracks = indexed()
            _tracks.value = indexedTracks + extra
            android.util.Log.i(
                "VoidPulseScan",
                "library ready in ${android.os.SystemClock.elapsedRealtime() - started} ms" +
                    " (MediaStore ${indexedTracks.size} rows in $indexedMs ms," +
                    " folders +${extra.size} new)",
            )
            org.voidpulse.Boot.mark("library in the view model")
            syncFolderPlaylists(scanned)
            // Back on the main thread for this one step: it projects the queue
            // into the player, and a MediaController may only be touched from
            // the thread that built it.
            withContext(kotlinx.coroutines.Dispatchers.Main) { restoreQueue() }
        } finally {
            _scanning.value = false
        }
    }

    /**
     * Add a folder as a playlist, the way the desktop does it.
     *
     * `_add_folder_dialog` -> `ScanThread` -> `_on_scan_done` builds a new
     * `PlaylistPage` labelled with the folder name, adds it to the sidebar, and
     * folds its tracks into the library (main_window.py:1143, :1199). Adding a
     * folder that only re-indexed the library -- which is all this used to do --
     * gave the user no way to see what they had just added.
     */
    fun addFolder(treeUri: android.net.Uri) = viewModelScope.launch {
        _scanning.value = true
        try {
            val known = _tracks.value
            val result = org.voidpulse.library.FolderScanner(getApplication())
                .scan(treeUri, known)
            if (result.tracks.isEmpty()) {
                _status.value = "Desteklenen ses dosyası bulunamadı"
                return@launch
            }
            // New files first, so the playlist's ids all resolve against the
            // library the moment it appears.
            if (result.newTracks.isNotEmpty()) _tracks.value = known + result.newTracks

            val folders = SettingsStore.folders.value
            val uri = treeUri.toString()
            if (uri !in folders) SettingsStore.setFolders(getApplication(), folders + uri)

            // Re-adding a folder refreshes the playlist it already made rather
            // than stacking a second one with the same name.
            val existing = _playlists.value.firstOrNull {
                it.sourceUri == uri || it.label == result.label
            }
            val ids = result.tracks.map { it.id }
            // Carried out of the branch rather than looked up again afterwards.
            // Selecting by label crashed on a folder whose playlist the user had
            // renamed: [existing] matches on the URI as well, so the list that
            // comes back may hold no entry with the folder's own name and
            // `first { it.label == ... }` threw NoSuchElementException -- inside
            // a coroutine, so it took the app down.
            val targetId: Long
            val updated =
                if (existing != null) {
                    targetId = existing.id
                    _playlists.value.map {
                        // Re-adding the folder is a sync too, so it keeps the
                        // hand-added tracks the same way a refresh does.
                        if (it.id == existing.id) it.copy(
                            trackIds = ids + it.extraTrackIds.filterNot { extra -> extra in ids },
                            sourceUri = uri,
                        ) else it
                    }
                } else {
                    val id = (_playlists.value.maxOfOrNull { it.id } ?: 0L) + 1
                    targetId = id
                    _playlists.value + Playlist(id, result.label, ids, sourceUri = uri)
                }
            SettingsStore.setPlaylists(getApplication(), updated)
            _selectedPlaylist.value = targetId
            _status.value = "\"${result.label}\" — ${result.tracks.size} parça yüklendi"
        } finally {
            _scanning.value = false
        }
    }

    /**
     * Fold what a refresh found back into each folder's own playlist.
     *
     * A folder playlist is a view of a directory, so a refresh is what makes it
     * true again: files added to the folder by another app appear in it, and
     * files deleted from disk leave it. Hand-made playlists have no
     * [Playlist.sourceUri] and are never touched.
     */
    private fun syncFolderPlaylists(scanned: Map<String, Pair<String, List<Long>>>) {
        if (scanned.isEmpty()) return
        var added = 0
        val updated = _playlists.value.map { playlist ->
            // By URI where it is known, by folder name otherwise: playlists
            // made before the URI was recorded would never sync again, and
            // re-adding the folder to fix that is not something a user should
            // have to work out. Matching by name also stamps the URI on, so
            // this only happens once.
            val match = when {
                playlist.sourceUri != null ->
                    scanned[playlist.sourceUri]?.let { playlist.sourceUri to it.second }
                else ->
                    scanned.entries.firstOrNull { it.value.first == playlist.label }
                        ?.let { it.key to it.value.second }
            } ?: return@map playlist
            val uri = match.first
            // What the folder holds, plus what the user put here by hand. The
            // sync used to be a replacement, so a track added to a folder
            // playlist survived exactly until the next scan.
            val folderIds = match.second
            val ids = folderIds + playlist.extraTrackIds.filterNot { it in folderIds }
            if (ids == playlist.trackIds && playlist.sourceUri == uri) return@map playlist
            added += (folderIds.toSet() - playlist.trackIds.toSet()).size
            playlist.copy(trackIds = ids, sourceUri = uri)
        }
        if (updated == _playlists.value) return
        SettingsStore.setPlaylists(getApplication(), updated)
        if (added > 0) _status.value = "$added yeni parça klasör listelerine eklendi"
    }

    fun setQuery(q: String) { _query.value = q }

    /**
     * Play [track], with the visible list behind it so next/previous work.
     *
     * This is the desktop's "page": the list you are browsing. It is *not* the
     * queue -- the queue is the short list of things you asked for next, and it
     * sits on top (see [addToQueue]).
     */
    fun play(track: Track) {
        val c = controller ?: return
        val list = visibleTracks.value
        val index = list.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
        c.setMediaItems(list.map(::toMediaItem), index, 0)
        c.prepare()
        c.play()
        // Whatever was queued still comes next; the page underneath changed.
        syncQueueBlock()
    }

    /** Jump straight to a queued entry. */
    fun playQueueIndex(index: Int) {
        val c = controller ?: return
        if (index !in _queue.value.indices) return
        // The block sits immediately after the current item, in queue order.
        val at = c.currentMediaItemIndex + 1 + index
        if (at >= c.mediaItemCount) return
        c.seekTo(at, 0)
        c.play()
        // Everything up to and including it has left the queue.
        //
        // [consumeQueuedIfStarted] only ever looks at the head, because the
        // only other way a queued track starts is by the one before it
        // finishing. Jumping into the middle skips past several at once, and
        // none of them were being dropped: the next sync found the head no
        // longer matching, rebuilt the block from the whole queue, and
        // re-inserted the track that was playing *and* the ones jumped over
        // straight after it -- so picking the third entry played it, then
        // played the first three again.
        val consumed = index + 1
        _queue.value = _queue.value.drop(consumed)
        queueBlockSize = (queueBlockSize - consumed).coerceAtLeast(0)
        SettingsStore.setQueue(getApplication(), _queue.value.map { it.id })
    }

    /** Reorder the queue; the block in the player follows. */
    fun moveQueueItem(from: Int, to: Int) {
        if (from == to) return
        val list = _queue.value.toMutableList()
        if (from !in list.indices) return
        list.add(to.coerceIn(0, list.size - 1), list.removeAt(from))
        _queue.value = list
        syncQueueBlock()
    }

    /**
     * Drop one entry from the queue.
     *
     * The desktop's queue hold-menu has this next to the move actions
     * (queue_panel.py:424); without it the only way to undo an accidental
     * enqueue was to clear the lot.
     */
    fun removeQueueItem(index: Int) {
        if (index !in _queue.value.indices) return
        _queue.value = _queue.value.toMutableList().also { it.removeAt(index) }
        syncQueueBlock()
    }

    fun clearQueue() {
        _queue.value = emptyList()
        syncQueueBlock()
    }

    /**
     * Put the queue into the player as a block right after what is playing.
     *
     * The desktop keeps the queue outside the player entirely and pops from it
     * when a track ends (`_advance`, main_window.py:1890). ExoPlayer has one
     * list, and everything that makes playback good here -- gapless, the
     * crossfade handover, next/previous, shuffle -- is built on it, so the
     * queue is *projected* into that list instead: the queued tracks sit
     * immediately after the current one and the page continues after them.
     * Rebuilding the block on every change keeps the two in step, and a track
     * is dropped from the queue as it starts, which is what makes a queue a
     * queue rather than a second playlist.
     */
    private var queueBlockSize = 0

    private fun syncQueueBlock() {
        val c = controller ?: return
        val start = (c.currentMediaItemIndex + 1).coerceAtMost(c.mediaItemCount)
        if (queueBlockSize > 0) {
            val end = (start + queueBlockSize).coerceAtMost(c.mediaItemCount)
            if (end > start) runCatching { c.removeMediaItems(start, end) }
        }
        val queued = _queue.value
        queueBlockSize = queued.size
        if (queued.isNotEmpty()) {
            runCatching { c.addMediaItems(start, queued.map(::toMediaItem)) }
            // Restoring a saved queue into an idle player: give it something to
            // resume from without starting it, which is what the desktop does
            // on launch.
            if (c.playbackState == Player.STATE_IDLE) c.prepare()
        }
        SettingsStore.setQueue(getApplication(), queued.map { it.id })
    }

    /**
     * A queued track has started, so it is no longer queued.
     *
     * Called from the player's transition callback. The desktop pops the entry
     * as playback takes it off the queue for exactly this reason: Clear, a
     * drained queue and a closed panel then all end in the same place.
     */
    private fun consumeQueuedIfStarted(c: MediaController) {
        val head = _queue.value.firstOrNull() ?: return
        if (c.currentMediaItem?.mediaId != head.id.toString()) return
        _queue.value = _queue.value.drop(1)
        queueBlockSize = (queueBlockSize - 1).coerceAtLeast(0)
        SettingsStore.setQueue(getApplication(), _queue.value.map { it.id })
    }

    /**
     * Clicking the active sort flips its direction; a different one starts
     * ascending again -- the desktop's header behaviour (views.py:1709).
     */
    fun setSort(key: SortKey) {
        if (_sortKey.value == key) _sortAsc.value = !_sortAsc.value
        else { _sortKey.value = key; _sortAsc.value = true }
    }

    /**
     * Load a PowerAmp/Wavelet/AutoEQ preset.
     *
     * Multi-preset files load the first entry, matching the desktop's default
     * when the chooser is skipped; the counts it reports are the ones the
     * desktop shows in its tooltip.
     */
    fun importEqJson(uri: android.net.Uri) = viewModelScope.launch {
        val text = withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                getApplication<Application>().contentResolver.openInputStream(uri)
                    ?.bufferedReader()?.readText()
            }.getOrNull()
        }
        if (text.isNullOrBlank()) { _status.value = "Dosya okunamadı"; return@launch }
        val presets = org.voidpulse.dsp.EqPresetCodec.parse(text)
        val first = presets.firstOrNull()
        if (first == null) { _status.value = "Geçerli EQ profili bulunamadı"; return@launch }

        DspSettings.bands.value = first.preset.bands
        if (first.preset.preampDb != 0.0) DspSettings.preampDb.value = first.preset.preampDb
        if (first.preset.name.isNotBlank()) {
            org.voidpulse.audio.EqProfiles.current.value = first.preset.name
        }
        _status.value = buildString {
            append("${first.preset.bands.size} bant içe aktarıldı")
            if (first.skipped > 0) append(" · ${first.skipped} geçersiz")
            if (first.truncated > 0) append(" · ${first.truncated} kırpıldı")
        }
    }

    fun exportEqJson(uri: android.net.Uri) = viewModelScope.launch {
        val preset = org.voidpulse.dsp.EqPreset(
            name = org.voidpulse.audio.EqProfiles.current.value.ifBlank { "VoidPulse EQ" },
            preampDb = DspSettings.preampDb.value,
            bands = DspSettings.bands.value,
        )
        val ok = withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                getApplication<Application>().contentResolver.openOutputStream(uri, "wt")
                    ?.bufferedWriter()?.use { it.write(org.voidpulse.dsp.EqPresetCodec.export(preset)) }
                true
            }.getOrDefault(false)
        }
        _status.value = if (ok) "EQ profili dışa aktarıldı" else "Dışa aktarma başarısız"
    }

    fun createPlaylist(label: String) {
        val id = (_playlists.value.maxOfOrNull { it.id } ?: 0L) + 1
        SettingsStore.setPlaylists(getApplication(), _playlists.value + Playlist(id, label))
    }

    fun renamePlaylist(playlist: Playlist, label: String) {
        SettingsStore.setPlaylists(
            getApplication(),
            _playlists.value.map { if (it.id == playlist.id) it.copy(label = label) else it },
        )
    }

    fun movePlaylist(from: Int, to: Int) {
        val current = _playlists.value
        if (from !in current.indices || to !in current.indices || from == to) return
        SettingsStore.setPlaylists(
            getApplication(),
            current.toMutableList().also { it.add(to, it.removeAt(from)) },
        )
    }

    fun removePlaylist(playlist: Playlist) {
        SettingsStore.setPlaylists(
            getApplication(), _playlists.value.filterNot { it.id == playlist.id },
        )
        if (_selectedPlaylist.value == playlist.id) _selectedPlaylist.value = null
    }

    /** Add [tracks] to [playlistId], skipping ones already there. */
    fun addToPlaylist(playlistId: Long, tracks: List<Track>) {
        val ids = tracks.map { it.id }
        val updated = _playlists.value.map { pl ->
            if (pl.id != playlistId) pl
            else pl.copy(
                trackIds = (pl.trackIds + ids).distinct(),
                // Recorded for every list, not just the folder-backed ones: a
                // playlist can be pointed at a folder later, and by then this
                // is the only record of what was put there by hand.
                extraTrackIds = (pl.extraTrackIds + ids).distinct(),
            )
        }
        SettingsStore.setPlaylists(getApplication(), updated)
    }

    fun removeFromPlaylist(playlistId: Long, trackId: Long) {
        val updated = _playlists.value.map { pl ->
            if (pl.id != playlistId) pl
            else pl.copy(
                trackIds = pl.trackIds - trackId,
                // Dropped from the manual list as well, or the next refresh
                // would put it straight back.
                extraTrackIds = pl.extraTrackIds - trackId,
            )
        }
        SettingsStore.setPlaylists(getApplication(), updated)
    }

    /**
     * The last intent delivery that was acted on.
     *
     * A set of URIs used to live here, which stopped a recreated activity from
     * replaying its intent -- and also stopped the same file from ever being
     * opened twice. Deliveries are numbered instead, so a replay is ignored
     * and a second tap on the same file is not.
     */
    private var lastOpenDelivery = 0L

    /**
     * Handle an "Open With" intent: add the file to the library and play it.
     *
     * The desktop stops short of playing (main_window.py:2276) purely to dodge
     * a GStreamer state-change race it describes in that comment. There is no
     * such race here, and on Android ACTION_VIEW means "play this" -- a file
     * manager tap that only highlighted a row would read as a failure. The
     * track is still merged into the library either way, so it stays reachable
     * after playback ends.
     */
    fun openUri(uri: android.net.Uri, deliveryId: Long) = viewModelScope.launch {
        if (deliveryId <= lastOpenDelivery) return@launch
        lastOpenDelivery = deliveryId
        openUriNow(uri)
    }

    private suspend fun openUriNow(uri: android.net.Uri) {
        connected.first { it }
        // Off the main thread: resolving reads the file's header and tags, and
        // doing that here put disk I/O in front of the one thing this function
        // exists to do.
        val resolved = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            org.voidpulse.library.OpenWith.resolve(getApplication(), uri)
        }
        org.voidpulse.Boot.mark("openUri: file resolved")
        when (val r = resolved) {
            is org.voidpulse.library.OpenWith.Result.Unsupported ->
                _status.value =
                    if (r.ext.isEmpty()) "Desteklenmeyen dosya: ${r.name}"
                    else "Desteklenmeyen biçim \"${r.ext}\" — ${r.name}"
            is org.voidpulse.library.OpenWith.Result.Failed ->
                _status.value = "Dosya okunamadı: ${r.name}"
            is org.voidpulse.library.OpenWith.Result.Ok -> {
                // Merge rather than replace: the library keeps whatever the
                // scan found, and re-opening the same file does not duplicate
                // it (the URI is the identity, as everywhere else).
                val existing = _tracks.value.firstOrNull { it.uri == r.track.uri }
                if (existing == null) _tracks.value = _tracks.value + r.track
                val track = existing ?: r.track
                _query.value = ""
                _selectedPlaylist.value = null
                // The queue for an opened file is that file: the library order
                // around it is arbitrary, so "next" should not wander into it.
                controller?.let { c ->
                    c.setMediaItems(listOf(toMediaItem(track)), 0, 0)
                    c.prepare()
                    c.play()
                    org.voidpulse.Boot.mark("openUri: play() returned")
                    _queue.value = listOf(track)
                }
                _status.value = "▶  ${track.artist}  —  ${track.title}"
            }
        }
    }

    /** Put [track] at the head of the queue -- the next thing that plays. */
    fun playNext(track: Track) {
        _queue.value = listOf(track) + _queue.value.filterNot { it.id == track.id }
        standDownRepeatOne()
        syncQueueBlock()
    }

    /**
     * Queueing something under Repeat One turns Repeat One off.
     *
     * Otherwise the player loops the current item and never reaches the queue,
     * so the enqueue does nothing at all -- the desktop's "the queue runs ahead
     * of repeat" rule (main_window.py:1900). It happens here, on the action,
     * rather than being applied continuously behind the player's back; see
     * [PlaybackModes.yieldToQueue].
     */
    private fun standDownRepeatOne() {
        if (PlaybackModes.yieldToQueue()) {
            _status.value = "Kuyruk için tek parça tekrarı kapatıldı"
        }
    }

    fun addToQueue(track: Track) = addToQueue(track, -1)

    /**
     * Add [track] to the queue at [index], or at the end when it is negative.
     *
     * The desktop's queue takes an insert row from a drop (queue_panel.py), so
     * dropping between two tracks puts the new one there rather than at the
     * bottom of the list.
     */
    fun addToQueue(track: Track, index: Int) {
        val list = _queue.value.toMutableList()
        val at = if (index < 0) list.size else index.coerceIn(0, list.size)
        list.add(at, track)
        _queue.value = list
        standDownRepeatOne()
        syncQueueBlock()
    }

    /**
     * Rename files to [pattern].
     *
     * SAF exposes rename through DocumentsContract rather than File.renameTo,
     * and only for documents in a tree the user has granted -- MediaStore URIs
     * cannot be renamed this way, so those are reported as skipped rather than
     * failing the whole batch.
     */
    fun renameTracks(tracks: List<Track>, pattern: String) = viewModelScope.launch {
        var renamed = 0
        var skipped = 0
        withContext(kotlinx.coroutines.Dispatchers.IO) {
            tracks.forEach { track ->
                // Null means every tag the pattern named was missing; the
                // desktop skips those rather than writing a file called nothing.
                val newName = org.voidpulse.library.RenamePattern.apply(pattern, track)
                if (newName == null) {
                    skipped++
                    return@forEach
                }
                val ok = runCatching {
                    android.provider.DocumentsContract.renameDocument(
                        getApplication<Application>().contentResolver, track.uri, newName,
                    ) != null
                }.getOrDefault(false)
                if (ok) renamed++ else skipped++
            }
        }
        _status.value = "$renamed yeniden adlandırıldı" +
            if (skipped > 0) ", $skipped atlandı (izin yok)" else ""
        scanLibrary()
    }

    /** Re-read one track's tags after an edit, so the library reflects it. */
    fun refreshTrack(trackId: Long) = viewModelScope.launch {
        val current = _tracks.value.firstOrNull { it.id == trackId } ?: return@launch
        val info = withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { TagIo.readTags(getApplication(), current.uri) }.getOrNull()
        } ?: return@launch
        _tracks.value = _tracks.value.map {
            if (it.id != trackId) it
            else it.copy(
                title = info.title.ifBlank { it.title },
                artist = info.artist,
                album = info.album,
            )
        }
        // The folder scan remembers what this file used to say, and it is
        // trusted on the next launch -- so an edit has to take it back out or
        // the old title returns after a restart.
        withContext(kotlinx.coroutines.Dispatchers.IO) {
            org.voidpulse.library.FolderTagCache.forget(getApplication(), current.uri)
        }
        org.voidpulse.library.CoverLoader.clear()
    }

    fun selectPlaylist(id: Long?) { _selectedPlaylist.value = id }

    /** Import an M3U as a new playlist named after the file. */
    fun importM3u(uri: android.net.Uri, label: String) = viewModelScope.launch {
        val matched = withContext(kotlinx.coroutines.Dispatchers.IO) {
            org.voidpulse.library.M3u.import(getApplication(), uri, _tracks.value)
        }
        if (matched.isEmpty()) {
            _status.value = "M3U'da eşleşen parça bulunamadı"
            return@launch
        }
        val id = (_playlists.value.maxOfOrNull { it.id } ?: 0L) + 1
        SettingsStore.setPlaylists(
            getApplication(),
            _playlists.value + Playlist(id, label, matched.map { it.id }),
        )
        _status.value = "${matched.size} parça içe aktarıldı"
    }

    /** Export whatever is currently visible. */
    fun exportM3u(uri: android.net.Uri) = viewModelScope.launch {
        val list = visibleTracks.value
        val ok = withContext(kotlinx.coroutines.Dispatchers.IO) {
            org.voidpulse.library.M3u.export(getApplication(), uri, list)
        }
        _status.value = if (ok) "${list.size} parça dışa aktarıldı" else "Dışa aktarma başarısız"
    }

    /**
     * Fetch lyrics for the current track.
     *
     * Embedded tags win: a file the user has already tagged should not be
     * second-guessed by the network, which is also the desktop's order
     * (lyrics.py checks `_extract_embedded_lyrics` before any source).
     */
    private var gainJob: kotlinx.coroutines.Job? = null

    /**
     * Loudness normalization reads the track's own REPLAYGAIN_TRACK_GAIN tag.
     *
     * The desktop keeps this on the Track record because mutagen already read
     * the whole tag block during the scan (cover_art.read_metadata). MediaStore
     * exposes no ReplayGain column, so the tag is read here instead -- once per
     * track change, off the main thread, the same call site that reads embedded
     * lyrics.
     *
     * Absent tag means 0.0 dB, which is a no-op gain, so the switch simply does
     * nothing on untagged files rather than guessing. (The desktop analyses
     * such files with rganalysis; that path needs libebur128 and is not built
     * yet -- player.py:1484 `_analyze_loudness_async`.)
     */
    private fun refreshTrackGain(track: Track?) {
        gainJob?.cancel()
        if (track == null) {
            DspSettings.trackGainDb.value = 0.0
            return
        }
        // The value from the scan wins when present; only otherwise is the file
        // opened, so a library that already carries the gain costs no IO.
        if (track.rgTrackGainDb != 0.0) {
            DspSettings.trackGainDb.value = track.rgTrackGainDb
            return
        }
        gainJob = viewModelScope.launch {
            val db = withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { TagIo.readTags(getApplication(), track.uri) }
                    .getOrNull()?.replayGainTrackDb
            }
            DspSettings.trackGainDb.value = db ?: 0.0
        }
    }

    private var lyricsJob: kotlinx.coroutines.Job? = null

    private fun refreshLyrics(track: Track?) {
        lyricsJob?.cancel()
        if (track == null) {
            _lyrics.value = LyricsState.Idle
            return
        }
        _lyrics.value = LyricsState.Loading
        lyricsJob = viewModelScope.launch {
            // Embedded first, always. A file the user has already tagged is the
            // authority; going to the network first would replace their own
            // lyrics with a guess, and would also be slower for no gain.
            val embedded = withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { TagIo.readLyrics(getApplication(), track.uri) }.getOrNull()
            }
            if (!embedded.isNullOrBlank()) {
                val synced = org.voidpulse.lyrics.Lrc.parse(embedded)
                _lyrics.value =
                    if (synced != null) LyricsState.Synced(synced, "gömülü")
                    else LyricsState.Plain(embedded, "gömülü")
                return@launch
            }

            // Nothing in the file: only now is the network worth asking, and
            // only if the user has left auto-fetch on.
            if (!UiSettings.autoLyrics.value) {
                _lyrics.value = LyricsState.Empty("Gömülü şarkı sözü yok")
                return@launch
            }
            val online = runCatching {
                LyricsSources.fetch(
                    track.artist, track.title, track.album, track.duration.toInt(),
                )
            }.getOrNull()

            val synced = online?.synced
            val plain = online?.plain
            _lyrics.value = when {
                synced != null -> LyricsState.Synced(synced, online.source)
                !plain.isNullOrBlank() -> LyricsState.Plain(plain, online.source)
                else -> LyricsState.Empty()
            }
        }
    }

    private fun toMediaItem(t: Track): MediaItem = MediaItem.Builder()
        .setMediaId(t.id.toString())
        .setUri(t.uri)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(t.title)
                .setArtist(t.artist)
                .setAlbumTitle(t.album)
                // The album id and the extension, for surfaces that only ever
                // see the MediaItem -- the home-screen widget reads its cover
                // and its format line out of these.
                .setExtras(org.voidpulse.widget.TrackExtras.of(t))
                .build()
        )
        .build()

    /**
     * Plain play/pause: the fade is applied on the other side of the session,
     * so pressing this and pressing the widget's play button behave the same.
     */
    fun togglePlayPause() {
        val c = controller ?: return
        if (c.isPlaying) c.pause() else c.play()
    }

    fun next() = controller?.seekToNextMediaItem()
    fun previous() = controller?.seekToPreviousMediaItem()
    fun seekTo(ms: Long) = controller?.seekTo(ms)

    /** Relative seek, for the keyboard's arrow keys. */
    fun seekBy(deltaMs: Long) {
        val c = controller ?: return
        c.seekTo((c.currentPosition + deltaMs).coerceAtLeast(0))
    }

    fun toggleShuffle() {
        val c = controller ?: return
        val next = !c.shuffleModeEnabled
        // Mirrored into PlaybackModes so the widget and a freshly built player
        // both see the choice, not just this controller.
        PlaybackModes.shuffle.value = next
        c.shuffleModeEnabled = next
    }

    /**
     * The repeat mode the *user* chose.
     *
     * Kept separately because a queued track has to outrank Repeat One: with
     * the player looping one item it would never reach the queue, so queueing
     * something under Repeat One would do nothing, forever. The desktop states
     * the rule outright -- the queue runs ahead of both repeat and shuffle
     * (main_window.py:1900). So Repeat One is held back while anything is
     * queued, and the button still shows what the user picked.
     */
    private val userRepeatMode: Int get() = PlaybackModes.userRepeat.value

    /**
     * Repeat is applied to the players by the service, not from here.
     *
     * Setting it on the [MediaController] only ever reached whichever player the
     * session happened to point at, and only once the controller had connected
     * -- the second player a crossfade hands over to was left on whatever it was
     * built with. The service watches [PlaybackModes.userRepeat] instead, so the
     * mode lands on both players and on any player built later, and the widget's
     * copy of the control works the same way the transport bar's does.
     */

    fun cycleRepeat() {
        PlaybackModes.cycle()
        pushState()
    }

    override fun onCleared() {
        controller?.removeListener(listener)
        controller?.release()
        controller = null
        super.onCleared()
    }
}
