package org.voidpulse.ui

/**
 * When the user last touched the app.
 *
 * Fed by `Activity.onUserInteraction`, which the platform calls for every
 * touch and key event before the event is dispatched. That is deliberately not
 * a Compose `pointerInput`: a pointer node at the top of the tree makes every
 * move event walk and re-cache the whole hit path, and on a fling that was the
 * single largest cost on the main thread.
 *
 * A plain volatile field, read by the blackout watchdog on its own schedule --
 * nothing here is Compose state, so touching the screen recomposes nothing.
 */
object UserInteraction {

    @Volatile
    private var lastMs: Long = System.currentTimeMillis()

    fun touched() { lastMs = System.currentTimeMillis() }

    fun idleMs(): Long = System.currentTimeMillis() - lastMs
}
