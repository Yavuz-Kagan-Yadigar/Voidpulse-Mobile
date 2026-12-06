package org.voidpulse.library

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.LruCache
import java.io.File
import android.util.Size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher

/**
 * Album cover loading, following the desktop `AsyncCoverLoader` design
 * (cover_art.py:589): one memory-cached master per album, decoded off the main
 * thread, rendered down by the view.
 *
 * The desktop build keys its cache on `sha1(resolved file path)` and keeps a
 * 220 px JPEG master on disk. Neither carries over unchanged: a `content://`
 * URI has no resolvable path, and Android already keeps a thumbnail cache
 * behind `loadThumbnail`. So the key becomes the album id and the disk tier is
 * left to the platform.
 */
object CoverLoader {

    /** Master size, a little above the desktop's 220 px for denser screens. */
    private const val MASTER_PX = 256

    /**
     * Sized in entries rather than bytes: every master is the same dimensions,
     * so entry count is a direct proxy for memory and much cheaper to reason
     * about than summing allocation sizes.
     */
    private val cache = object : LruCache<Long, CoverResult>(96) {}

    /**
     * Two low-priority threads, not `Dispatchers.IO`.
     *
     * A fling brings forty rows on screen at once. On IO's pool that became
     * forty concurrent thumbnail decodes plus, in accent mode, forty
     * 65,000-pixel recolour passes -- all competing with the thread drawing
     * the frame, which measured at 150 ms a frame. Bounded and de-prioritised,
     * covers arrive a little later and the list scrolls. This is what the
     * desktop does too: `AsyncCoverLoader` hands its tasks to a bounded
     * QThreadPool rather than spawning one per request (cover_art.py:611).
     *
     * Four rather than two: most of what these threads do on a first fill is
     * *wait* -- on the provider for a thumbnail, on the card for the bytes --
     * so the extra pair overlaps that waiting rather than competing for the
     * CPU, and the de-prioritisation still keeps them off the frame.
     */
    private val decodePool = java.util.concurrent.Executors.newFixedThreadPool(4) { r ->
        Thread({
            // Nice, but not in the background cgroup: these threads share a map
            // with the UI thread, and a starved lock holder stalls the frame.
            android.os.Process.setThreadPriority(
                android.os.Process.THREAD_PRIORITY_LESS_FAVORABLE
            )
            r.run()
        }, "voidpulse-cover").apply { isDaemon = true }
    }
    private val decodeDispatcher = decodePool.asCoroutineDispatcher()
    private val loaderScope = CoroutineScope(SupervisorJob() + decodeDispatcher)

    /**
     * Loads already running, by cache key.
     *
     * Thirty rows of the same album asked for the same bitmap thirty times;
     * now the first starts the decode and the rest await it.
     */
    private val inFlight = java.util.concurrent.ConcurrentHashMap<Long, Deferred<ImageBitmap?>>()

    /**
     * Bumped whenever a cover finishes loading.
     *
     * A list that draws itself rather than composing a widget per row has no
     * per-row state to update, so it reads this instead: one write per decoded
     * cover, not one per frame.
     */
    val version = androidx.compose.runtime.mutableIntStateOf(0)

    /** Distinguishes "not loaded yet" from "loaded, and there is no art". */
    private class CoverResult(val bitmap: ImageBitmap?)

    /**
     * Cache key: the album where there is one, so a gallery of one album
     * decodes once, and the track otherwise.
     */
    fun keyOf(track: Track, tint: Int): Long =
        (if (track.albumId != 0L) track.albumId else -track.id) * 31 + tint

    /**
     * What is already decoded, without suspending.
     *
     * Scrolling asks for the same albums over and over. Going through the
     * suspend path for a hit costs a coroutine launch and a second
     * composition of the row (null first, bitmap after) for a value that was
     * sitting in memory the whole time.
     */
    fun peek(track: Track, accent: Int? = null): ImageBitmap? =
        cache.get(keyOf(track, accent ?: 0))?.bitmap

    /**
     * Start a load without awaiting it.
     *
     * For the canvas-drawn list, which has no coroutine per row: it asks for
     * what is visible while drawing and picks the answer up from [peek] on a
     * later frame, woken by [version].
     */
    fun requestAsync(track: Track, accent: Int? = null) {
        val key = keyOf(track, accent ?: 0)
        if (cache.get(key) != null || inFlight.containsKey(key)) return
        val ctx = appContext ?: return
        inFlight.computeIfAbsent(key) {
            loaderScope.async {
                // finally, not a plain call at the end: a decode that throws
                // -- an OOM on a huge cover, a provider dying mid-read -- left
                // the failed Deferred in the map forever, and every later
                // request for that album returned early on it. The cover could
                // then never load again for the life of the process.
                try {
                    val plain = decode(ctx, track)
                    val out =
                        if (accent == null || plain == null) plain
                        else recolor(plain, accent, true)
                    cache.put(key, CoverResult(out))
                    version.intValue++
                    out
                } finally {
                    inFlight.remove(key)
                }
            }
        }
    }

    /**
     * Application context for [requestAsync], which has no caller to take one
     * from. Set once at startup; an application context holds nothing that
     * could leak an activity.
     */
    @Volatile
    private var appContext: Context? = null

    fun attach(context: Context) {
        if (appContext == null) appContext = context.applicationContext
    }

    /** True once the answer is known, including "this track has no art". */
    fun isCached(track: Track, accent: Int? = null): Boolean =
        cache.get(keyOf(track, accent ?: 0)) != null

    /**
     * Cover for [track], optionally recoloured towards [accent].
     *
     * The accent mode is the desktop build's signature look
     * (`_recolor_pixmap`, cover_art.py:436): artwork is mapped through a
     * luminance ramp in the accent's own hue, so a wall of covers reads as one
     * palette instead of a patchwork.
     */
    suspend fun load(
        context: Context,
        track: Track,
        accent: Int? = null,
        darkMode: Boolean = true,
    ): ImageBitmap? {
        val key = keyOf(track, accent ?: 0)
        cache.get(key)?.let { return it.bitmap }

        val job = inFlight.computeIfAbsent(key) {
            loaderScope.async {
                try {
                    val plain = decode(context, track)
                    val out =
                        if (accent == null || plain == null) plain
                        else recolor(plain, accent, darkMode)
                    cache.put(key, CoverResult(out))
                    version.intValue++
                    out
                } finally {
                    inFlight.remove(key)
                }
            }
        }
        // A cover that cannot be decoded is a missing cover, not a crash in
        // whatever composable happened to ask for it.
        return runCatching { job.await() }.getOrNull()
    }

    /**
     * Map every pixel's luminance through an accent ramp.
     *
     * Dark mode runs black (v=0) to the accent at full value; light mode runs
     * the accent up to white, dropping saturation as luminance rises. Built as
     * a 256-entry lookup because the alternative -- an HSV conversion per
     * pixel -- is the same maths done 65,000 times for 256 distinct answers.
     */
    private fun recolor(src: ImageBitmap, accent: Int, darkMode: Boolean): ImageBitmap {
        val hsv = FloatArray(3)
        android.graphics.Color.colorToHSV(accent, hsv)
        val lut = IntArray(256)
        for (v in 0 until 256) {
            lut[v] = if (darkMode) {
                android.graphics.Color.HSVToColor(floatArrayOf(hsv[0], hsv[1], v / 255f))
            } else {
                android.graphics.Color.HSVToColor(
                    floatArrayOf(hsv[0], hsv[1] * (255 - v) / 255f, 1f)
                )
            }
        }

        val bmp = src.asAndroidBitmap().copy(Bitmap.Config.ARGB_8888, true)
        val w = bmp.width
        val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        for (i in pixels.indices) {
            val c = pixels[i]
            val a = c ushr 24
            // Rec. 601 luma, matching QColor's own value/greyscale conversion.
            val v = ((c shr 16 and 0xFF) * 299 + (c shr 8 and 0xFF) * 587 +
                (c and 0xFF) * 114) / 1000
            pixels[i] = (a shl 24) or (lut[v.coerceIn(0, 255)] and 0x00FFFFFF)
        }
        bmp.setPixels(pixels, 0, w, 0, 0, w, h)
        return bmp.asImageBitmap()
    }

    /**
     * Where a decoded master lives between launches.
     *
     * The desktop keeps a 220 px JPEG per cover on disk (cover_art.py:589) and
     * this port left that tier "to the platform" -- which turned out to mean
     * every cold start decoded the whole visible library again, and a gallery
     * filled in over several seconds each time. The memory cache only ever
     * survived the process.
     *
     * Keyed on the album, or the track where there is no album, and always the
     * *plain* master: the accent recolour is a lookup-table pass over 65,000
     * pixels, which is cheap enough to redo and would otherwise need a copy on
     * disk per accent colour.
     */
    private fun diskFile(context: Context, track: Track): File {
        val dir = File(context.cacheDir, "covers")
        if (!dir.exists()) dir.mkdirs()
        val name = if (track.albumId != 0L) "a${track.albumId}" else "t${track.id}"
        return File(dir, "$name.jpg")
    }

    /** [found] separates "no entry" from "there is no art for this one". */
    private class DiskHit(val found: Boolean, val bitmap: Bitmap?)

    private fun diskRead(context: Context, track: Track): DiskHit {
        val file = runCatching { diskFile(context, track) }.getOrNull()
            ?: return DiskHit(false, null)
        if (!file.exists()) return DiskHit(false, null)
        // An empty file is the note we leave for a track with no artwork, so
        // the next launch does not open the file again to find that out.
        if (file.length() == 0L) return DiskHit(true, null)
        val bitmap = runCatching { BitmapFactory.decodeFile(file.path) }.getOrNull()
        return if (bitmap == null) DiskHit(false, null) else DiskHit(true, bitmap)
    }

    private fun diskWrite(context: Context, track: Track, bitmap: Bitmap?) {
        runCatching {
            val file = diskFile(context, track)
            if (bitmap == null) {
                file.createNewFile()
            } else {
                java.io.FileOutputStream(file).use {
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 88, it)
                }
            }
        }
    }

    /**
     * Forget a cover, in memory and on disk.
     *
     * For when the art itself changes under us -- a fetched cover written into
     * the file's tags is the same track with different artwork, and a cache
     * that never hears about it shows the old one forever.
     */
    fun invalidate(context: Context, track: Track) {
        // Every tint, not just the plain one. The key folds the accent colour
        // in ([keyOf]), so removing `keyOf(track, 0)` left the recoloured copy
        // sitting in the cache -- and in accent mode that is the copy every
        // surface draws, so a freshly written cover kept showing the old
        // artwork. The tints in play cannot be enumerated from here and the
        // cache is 96 entries that rebuild themselves, so it goes wholesale.
        cache.evictAll()
        runCatching { diskFile(context, track).delete() }
        version.intValue++
    }

    private fun decode(context: Context, track: Track): ImageBitmap? {
        val hit = diskRead(context, track)
        // Cropped on the way out of the disk tier as well, not only on the way
        // in: a cache written before this existed is full of rectangles, and
        // a crop of something already square costs one comparison.
        if (hit.found) return squareCrop(hit.bitmap)?.asImageBitmap()
        val decoded = squareCrop(decodeFromSource(context, track))
        diskWrite(context, track, decoded)
        return decoded?.asImageBitmap()
    }

    /**
     * The largest centred square of [src].
     *
     * Every surface that draws a cover draws it into a square -- the gallery
     * card, the list row, the transport bar, the widget -- and the ones that
     * paint to a canvas were stretching the bitmap to fill that square, which
     * turns a 3000x2000 back-cover scan or a 16:9 video thumbnail into
     * something visibly squashed. Cropping is the only answer that keeps the
     * subject's proportions; scaling to fit would letterbox instead, and a
     * wall of covers with black bars around half of them reads as broken.
     *
     * Done here rather than at each draw site so it happens once per cover
     * instead of once per frame, and so the disk tier stores the square.
     */
    private fun squareCrop(src: Bitmap?): Bitmap? {
        if (src == null) return null
        val side = minOf(src.width, src.height)
        if (side <= 0 || (src.width == side && src.height == side)) return src
        return runCatching {
            Bitmap.createBitmap(src, (src.width - side) / 2, (src.height - side) / 2, side, side)
        }.getOrDefault(src)
    }

    private fun decodeFromSource(context: Context, track: Track): Bitmap? {
        // API 29+ hands back a thumbnail the platform may already have cached.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                return context.contentResolver
                    .loadThumbnail(track.uri, Size(MASTER_PX, MASTER_PX), null)
            }
        }
        // Older releases, and anything the thumbnail path cannot serve: pull
        // the picture frame out of the tags ourselves.
        // MediaMetadataRetriever only became Closeable in API 29, so release
        // it by hand to keep one code path across the whole minSdk range.
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, track.uri)
            retriever.embeddedPicture?.let { decodeSampled(it) }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    /** Decode bounds first so a 3000 px cover never lands in memory full size. */
    private fun decodeSampled(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        var half = maxOf(bounds.outWidth, bounds.outHeight) / 2
        while (half >= MASTER_PX) {
            sample *= 2
            half /= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    fun clear() = cache.evictAll()

    /**
     * Throw away every cached cover, on disk as well.
     *
     * For when artwork is written into the files themselves -- a fetched cover
     * or a hand-edited one. The disk tier remembers "this track has no art" as
     * an empty file, so without this an embedded cover would never show up.
     */
    fun clearDisk(context: Context) {
        cache.evictAll()
        runCatching { File(context.cacheDir, "covers").deleteRecursively() }
        version.intValue++
    }
}

/**
 * Cover for [track], or null while loading or when the track has no art.
 *
 * Keyed on the album so scrolling a gallery of one album decodes once.
 */
@Composable
fun rememberCover(track: Track, accent: Int? = null): State<ImageBitmap?> {
    val context = LocalContext.current
    val key = CoverLoader.keyOf(track, accent ?: 0)
    // `remember(key)`, not `produceState`: produceState remembers its state
    // *without* the key, so on a key change the old value stays until the
    // producer overwrites it -- and the producer skipped the write when the new
    // cover was already cached. The control bar kept showing the first track's
    // artwork for the rest of the session. Re-initialising on the key gives
    // the cached bitmap immediately and no stale frame.
    val state = remember(key) { mutableStateOf(CoverLoader.peek(track, accent)) }
    LaunchedEffect(key) {
        if (!CoverLoader.isCached(track, accent)) {
            state.value = CoverLoader.load(context, track, accent)
        }
    }
    return state
}
