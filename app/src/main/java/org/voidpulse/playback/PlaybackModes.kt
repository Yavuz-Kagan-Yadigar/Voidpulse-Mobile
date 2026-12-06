package org.voidpulse.playback

import androidx.media3.common.Player
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Shuffle/repeat state that outlives any one surface.
 *
 * Repeat used to be a private field on [org.voidpulse.ui.MainViewModel], which
 * was fine while the transport bar was the only thing that could cycle it. The
 * home-screen widget can too, and it runs when no view model exists -- so the
 * *user's* choice lives here, next to [org.voidpulse.audio.DspSettings] and
 * [org.voidpulse.ui.UiSettings], and whoever has a player applies it.
 */
object PlaybackModes {

    /** What the user picked, which is not always what the player is set to. */
    val userRepeat = MutableStateFlow(Player.REPEAT_MODE_OFF)

    /**
     * Shuffle, held here rather than read back off the player.
     *
     * Media3 keeps it on the player, and a player is exactly what does not
     * survive: with nothing loaded the session service stops as soon as the
     * last controller unbinds, so every widget tap built a *new* player whose
     * shuffle was false and turning it "off" turned it on again. It is a
     * preference the way repeat is, and it is applied to whichever player
     * turns up.
     */
    val shuffle = MutableStateFlow(false)

    /**
     * Seconds left on the sleep timer, or 0 when none is running.
     *
     * Here rather than on [org.voidpulse.ui.MainViewModel], for the same
     * reason repeat is: the countdown used to live in `viewModelScope`, which
     * dies with the UI. Playback does not -- it is a foreground service -- so
     * a timer set and then left with the screen off never fired, which is the
     * only way anyone uses a sleep timer. The service owns the clock now and
     * this is what it publishes; the settings sheet reads it through the view
     * model exactly as before.
     */
    val sleepRemainingSec = MutableStateFlow(0)

    /**
     * Enqueuing something has to be able to interrupt Repeat One.
     *
     * The desktop states the rule outright -- the queue runs ahead of both
     * repeat and shuffle (main_window.py:1900) -- and this port implemented it
     * by silently reporting OFF to the player whenever the queue was non-empty.
     * That is a different rule, and a broken one: the queue *persists*, so once
     * anything had ever been queued and not played out, Repeat One was dead for
     * good, with the button still lit to say it was on. Both halves of the
     * report -- "repeat and repeat track do not work" -- come out of that, since
     * a restored queue also leaves the player with a block of items after the
     * current one that Repeat All then loops instead of the page.
     *
     * So the rule now fires on the *action* rather than on the state: putting
     * something in the queue while Repeat One is on turns Repeat One off, once,
     * visibly. Nothing is silently overridden, and a queue sitting there from
     * last week does not veto a mode the user just picked.
     *
     * @return true when the mode was actually stood down, so the caller can say
     *   so in the status line.
     */
    fun yieldToQueue(): Boolean {
        if (userRepeat.value != Player.REPEAT_MODE_ONE) return false
        userRepeat.value = Player.REPEAT_MODE_OFF
        return true
    }

    /** OFF → ALL → ONE → OFF, the desktop's cycle. */
    fun cycle(): Int = cycleFrom(userRepeat.value)

    /**
     * Cycle starting from [from] rather than from what this object holds.
     *
     * For the widget: its receiver can run in a process that has just been
     * started, where this object is at its default and the mode the user is
     * looking at on the home screen is the only true answer. Cycling from the
     * field would step from OFF no matter what the widget was showing.
     */
    fun cycleFrom(from: Int): Int {
        userRepeat.value = when (from) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
        return userRepeat.value
    }

    /**
     * The mode to set on a player, which is now simply the mode the user chose.
     *
     * It used to differ from [userRepeat]; see [yieldToQueue] for why it no
     * longer does. Kept as a function because three call sites read it and the
     * distinction between "what is displayed" and "what the player is set to"
     * is worth keeping visible.
     */
    fun playerRepeat(): Int = userRepeat.value
}
