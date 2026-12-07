package org.voidpulse.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.core.content.ContextCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import org.voidpulse.playback.PlaybackModes
import org.voidpulse.playback.PlaybackService

/**
 * The widget's receiver: redraw requests from the launcher, and the taps.
 *
 * Commands go through a short-lived [MediaController] rather than the view
 * model, because the widget is live when the UI is not -- the session is the
 * only thing both surfaces can agree on. Connecting also starts the playback
 * service, which is what makes the play button work from a cold home screen.
 */
@UnstableApi
class VoidPulseWidgetProvider : AppWidgetProvider() {

    companion object {
        const val ACTION_PLAY_PAUSE = "org.voidpulse.widget.PLAY_PAUSE"
        const val ACTION_NEXT = "org.voidpulse.widget.NEXT"
        const val ACTION_PREVIOUS = "org.voidpulse.widget.PREVIOUS"
        const val ACTION_SHUFFLE = "org.voidpulse.widget.SHUFFLE"
        const val ACTION_REPEAT = "org.voidpulse.widget.REPEAT"
        const val ACTION_SEEK = "org.voidpulse.widget.SEEK"

        /** Where in the track to land, 0..1. */
        const val EXTRA_SEEK_FRACTION = "fraction"

        /**
         * How long the controller is kept alive after issuing its command.
         *
         * A `release()` in the same tick can outrun the command on its way to
         * the session; the session then answers a controller that is already
         * gone and the tap does nothing. A second is far more than the round
         * trip needs and still well inside the ten a broadcast is given.
         */
        private const val CONTROLLER_LINGER_MS = 1_000L
    }

    override fun onUpdate(
        context: Context,
        manager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        VoidPulseWidget.refresh(context)
    }

    /** Resized: the card is painted at the widget's own size, so repaint it. */
    override fun onAppWidgetOptionsChanged(
        context: Context,
        manager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle,
    ) {
        VoidPulseWidget.refresh(context)
    }

    override fun onEnabled(context: Context) {
        VoidPulseWidget.refresh(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_PLAY_PAUSE -> withController(context) { c ->
                if (c.isPlaying) c.pause() else { c.prepare(); c.play() }
            }
            ACTION_SEEK -> {
                val fraction = intent.getFloatExtra(EXTRA_SEEK_FRACTION, -1f)
                if (fraction >= 0f) withController(context) { c ->
                    // The player's own duration when it has one, the widget's
                    // copy when it does not -- and it usually does not.
                    //
                    // This is a controller built one instant ago for this one
                    // broadcast: the session's state arrives with it, but the
                    // timeline does not always, so `duration` reads back as
                    // TIME_UNSET and the whole tap turned into a no-op. Every
                    // other button here works because none of them ask the
                    // player anything, which is exactly why this was the one
                    // control that did nothing.
                    val duration = c.duration.takeIf { it > 0 }
                        ?: VoidPulseWidget.snapshot(context).durationMs
                    if (duration > 0) c.seekTo((duration * fraction).toLong())
                }
            }
            ACTION_NEXT -> withController(context) { it.seekToNextMediaItem() }
            ACTION_PREVIOUS -> withController(context) { it.seekToPreviousMediaItem() }
            ACTION_SHUFFLE -> withController(context) { c ->
                // Flipped from what the widget shows, for the same reason
                // repeat is: the player this reaches may have been built a
                // moment ago and know nothing of the last tap.
                val next = !VoidPulseWidget.snapshot(context).shuffle
                PlaybackModes.shuffle.value = next
                c.shuffleModeEnabled = next
                VoidPulseWidget.applyModes(context, shuffle = next)
            }
            ACTION_REPEAT -> withController(context) { c ->
                // Through PlaybackModes so the transport bar and the widget
                // cycle the same value -- and so Repeat One still yields to a
                // queued track, which is the rule the desktop states. The
                // cycle starts from what the widget is showing, which is the
                // only mode this process is sure of.
                val next = PlaybackModes.cycleFrom(
                    VoidPulseWidget.snapshot(context).repeatMode,
                )
                c.repeatMode = PlaybackModes.playerRepeat()
                // The player only reports what it was *set* to, and that is
                // not always what the user picked, so the redraw cannot wait
                // for the session's own event.
                VoidPulseWidget.applyModes(context, repeatMode = next)
            }
            // The system theme or wallpaper changed: the card's colours are
            // resolved at draw time, so it has to be asked to draw again.
            // Delivered to a manifest receiver only on some versions, which is
            // why VoidPulseWidget also watches the configuration in-process.
            Intent.ACTION_CONFIGURATION_CHANGED -> VoidPulseWidget.refresh(context)
            else -> super.onReceive(context, intent)
        }
    }

    /**
     * Connect, do one thing, let go.
     *
     * `goAsync` keeps the receiver alive across the connection, which is
     * asynchronous by construction -- doing this without it would release the
     * process before the controller ever bound.
     */
    private fun withController(context: Context, block: (MediaController) -> Unit) {
        val pending = goAsync()
        val app = context.applicationContext
        val token = SessionToken(app, ComponentName(app, PlaybackService::class.java))
        val future = MediaController.Builder(app, token).buildAsync()
        val executor = ContextCompat.getMainExecutor(app)
        future.addListener({
            val controller = runCatching { future.get() }.getOrNull()
            if (controller == null) {
                pending.finish()
                return@addListener
            }
            runCatching { block(controller) }
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                runCatching { controller.release() }
                pending.finish()
            }, CONTROLLER_LINGER_MS)
        }, executor)
    }
}
