package org.voidpulse.ui

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/**
 * One-shot UI requests that come from outside composition.
 *
 * Only the keyboard needs this so far: `Activity.onKeyDown` runs outside the
 * composition and has no way to reach a `FocusRequester` directly, so Ctrl+F
 * posts here and the search field listens.
 */
object UiEvents {

    private val _focusSearch = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val focusSearch: SharedFlow<Unit> = _focusSearch

    fun focusSearch() { _focusSearch.tryEmit(Unit) }
}
