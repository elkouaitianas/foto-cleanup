package it.rekeep.app.media

import android.net.Uri

enum class MediaKind { IMAGE, VIDEO }

enum class MediaCoverage { FULL, SELECTED }

data class MediaScope(val volume: String, val kind: MediaKind)

data class MediaSnapshot(
    val version: String?,
    val generation: Long?,
    val coverage: MediaCoverage,
)

data class MediaRow(
    val id: Long,
    val size: Long?,
    val dateModified: Long?,
    val generation: Long?,
)

data class GrantedMedia(val uri: Uri, val mimeType: String?, val size: Long?)

sealed class MediaReadException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class AccessChanged(cause: SecurityException? = null) :
        MediaReadException("Media access is unavailable or changed", cause)

    class VolumeUnavailable(cause: IllegalArgumentException? = null) :
        MediaReadException("The MediaStore volume is unavailable", cause)

    class CursorUnavailable : MediaReadException("The media provider did not return a cursor")

    class ProviderFailed(cause: RuntimeException) :
        MediaReadException("The media provider failed", cause)

    class SnapshotChanged : MediaReadException("The MediaStore version changed while taking a snapshot")

    class InvalidRow : MediaReadException("The media provider returned an invalid row ID")
}

/**
 * Synchronous, read-only media operations. Call from a background thread. Any failed operation
 * invalidates that result for reconciliation. Selected access does not establish full coverage.
 */
interface MediaSource {
    fun volumes(): Set<String>
    fun snapshot(scope: MediaScope): MediaSnapshot
    fun page(scope: MediaScope, afterId: Long, limit: Int, changedSince: Long? = null): List<MediaRow>
    fun count(scope: MediaScope): Long

    /** The item as it is now, or null when it is no longer shown. */
    fun item(scope: MediaScope, id: Long): MediaRow? = page(scope, id - 1, 1).firstOrNull()?.takeIf { it.id == id }
    fun readGrantedUri(uri: Uri): GrantedMedia?
}

/** What MediaStore says about where an item comes from. Any value can be missing. */
data class MediaSignals(
    /** Folder without the file name, for example "DCIM/Screenshots/". */
    val folder: String?,
    val name: String?,
    val owner: String? = null,
)

/** Read-only, with the same rules as [MediaSource]. Returns the items after [afterId] in ID order. */
interface MediaSignalSource {
    fun signals(scope: MediaScope, afterId: Long, limit: Int): List<Pair<Long, MediaSignals>>
}
