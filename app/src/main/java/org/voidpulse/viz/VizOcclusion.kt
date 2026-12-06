package org.voidpulse.viz

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue

/**
 * Whether an opaque full-screen surface is covering the shell.
 *
 * The now-playing screen and the blackout overlay are drawn *over* the shell,
 * which keeps the transport bar composed underneath them. Its visualiser
 * therefore kept being invalidated and redrawn sixty times a second behind an
 * opaque screen -- a second full spectrum, on the same frame budget, for pixels
 * nobody can see. Compose has no notion of "something is on top of me", so the
 * screens that do the covering say so.
 *
 * Only the *drawing* is skipped. The transport bar stays subscribed to the
 * shared engine, because the screen on top is drawing the same bars and the
 * analyser has to keep running for it.
 */
object VizOcclusion {

    private var covers by mutableIntStateOf(0)

    /** True while a full-screen surface is covering the shell. */
    val active: Boolean get() = covers > 0

    /** Call from a composable that fills the screen opaquely. */
    @Composable
    fun CoversShell() {
        DisposableEffect(Unit) {
            covers++
            onDispose { covers-- }
        }
    }
}
