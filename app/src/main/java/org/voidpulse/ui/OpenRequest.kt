package org.voidpulse.ui

import android.net.Uri

/**
 * One ACTION_VIEW delivery: the file, and which delivery it was.
 *
 * [id] increases with every intent the activity receives. It is what lets the
 * view model ignore a value replayed by a recreated activity while still
 * acting on the same file being opened again.
 */
data class OpenRequest(val uri: Uri, val id: Long)
