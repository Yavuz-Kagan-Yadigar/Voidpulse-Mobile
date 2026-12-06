package org.voidpulse.audio

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * ReplayGain measurement, the counterpart to `_run_rganalysis`
 * (player_dsp.py:139).
 *
 * The desktop shells out to `rganalysis`, which implements ReplayGain 1.0.
 * There is no such tool on Android, so the file is decoded with the platform
 * codecs and measured with libebur128 -- EBU R128, i.e. ReplayGain 2.0. Same
 * idea, defined reference (-18 LUFS), and levels can differ from RG 1.0 by
 * around a decibel. The writer records the reference alongside the gain so the
 * number is checkable rather than merely present.
 *
 * Decoding is done with `MediaExtractor` + `MediaCodec` rather than ExoPlayer:
 * this is an offline measurement over a whole library, and a player would
 * insist on doing it in real time.
 */
class LoudnessAnalyzer {

    data class Result(val gainDb: Double, val peak: Double, val lufs: Double)

    private external fun nativeCreate(channels: Int, sampleRate: Int): Long
    private external fun nativeAdd(handle: Long, pcm: ShortArray, frames: Int): Int
    private external fun nativeLoudness(handle: Long): Double
    private external fun nativePeak(handle: Long): Double
    private external fun nativeDestroy(handle: Long)

    /**
     * Measure [uri], or null when it cannot be decoded or is too short for an
     * integrated measurement (R128 needs a few hundred milliseconds).
     */
    suspend fun analyse(context: Context, uri: Uri): Result? = withContext(Dispatchers.IO) {
        if (!ready) return@withContext null
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var handle = 0L
        try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                extractor.setDataSource(pfd.fileDescriptor)
            } ?: return@withContext null

            val track = (0 until extractor.trackCount).firstOrNull { i ->
                extractor.getTrackFormat(i)
                    .getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")
            } ?: return@withContext null
            extractor.selectTrack(track)

            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return@withContext null
            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(format, null, null, 0)
                start()
            }

            val info = MediaCodec.BufferInfo()
            var sawInputEnd = false
            var sawOutputEnd = false
            var pcm = ShortArray(0)
            // Taken from the format-changed callback and kept. Asking the
            // codec for its output format inside the buffer loop builds a
            // fresh MediaFormat per buffer -- thousands of them per track,
            // for a number that only changes when this callback fires.
            var outChannels = 0

            while (!sawOutputEnd) {
                if (!sawInputEnd) {
                    val inIndex = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (inIndex >= 0) {
                        val buffer = codec.getInputBuffer(inIndex)!!
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(
                                inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            sawInputEnd = true
                        } else {
                            codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                when (val outIndex = codec.dequeueOutputBuffer(info, TIMEOUT_US)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        // The real channel count and rate only become known
                        // here; configuring the meter before this would use the
                        // container's claim rather than the decoder's output.
                        val out = codec.outputFormat
                        val channels = out.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        val rate = out.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        if (handle != 0L) nativeDestroy(handle)
                        handle = nativeCreate(channels, rate)
                        if (handle == 0L) return@withContext null
                        outChannels = channels
                    }
                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    else -> {
                        if (outIndex >= 0) {
                            val buffer = codec.getOutputBuffer(outIndex)!!
                            if (info.size > 0 && handle != 0L && outChannels > 0) {
                                val shorts = info.size / 2
                                if (pcm.size < shorts) pcm = ShortArray(shorts)
                                buffer.order(ByteOrder.nativeOrder())
                                    .asShortBuffer().get(pcm, 0, shorts)
                                nativeAdd(handle, pcm, shorts / outChannels)
                            }
                            codec.releaseOutputBuffer(outIndex, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                sawOutputEnd = true
                            }
                        }
                    }
                }
            }

            if (handle == 0L) return@withContext null
            val lufs = nativeLoudness(handle)
            // -70 is libebur128's "silence" sentinel and NaN means it never had
            // enough audio; neither is a gain worth writing into a file.
            if (lufs.isNaN() || lufs <= -70.0) return@withContext null
            val peak = nativePeak(handle)
            Result(gainDb = REFERENCE_LUFS - lufs, peak = peak, lufs = lufs)
        } catch (e: Exception) {
            Log.w(TAG, "analysis failed for $uri", e)
            null
        } finally {
            if (handle != 0L) nativeDestroy(handle)
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    private companion object {
        const val TAG = "VoidPulseGain"
        const val TIMEOUT_US = 10_000L

        /** ReplayGain 2.0 / EBU R128 reference level. */
        const val REFERENCE_LUFS = -18.0

        val ready: Boolean by lazy {
            runCatching { System.loadLibrary("voidpulse_audio") }
                .onFailure { Log.e(TAG, "native library unavailable", it) }
                .isSuccess
        }
    }
}
