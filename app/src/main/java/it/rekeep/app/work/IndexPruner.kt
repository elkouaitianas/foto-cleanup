package it.rekeep.app.work

import it.rekeep.app.index.IndexDao
import it.rekeep.app.index.MediaKind as IndexKind
import it.rekeep.app.index.SELECTED_SCAN_SCOPE
import it.rekeep.app.media.MediaCoverage
import it.rekeep.app.media.MediaKind
import it.rekeep.app.media.MediaScope
import it.rekeep.app.media.MediaSource
import it.rekeep.app.permissions.MediaAccess
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Removes from the index what the user no longer lets the app see. Rows of a detached volume stay,
 * because removing a memory card does not withdraw the access.
 */
internal class IndexPruner(
    private val source: MediaSource,
    private val dao: IndexDao,
    private val access: () -> MediaAccess,
    /** Runs before anything is removed, so that no earlier result outlives its rows. */
    private val beforeRemoval: () -> Unit,
) {
    // Room 2.7 can leave the index locked when a write is cancelled.
    suspend fun prune() = withContext(NonCancellable) {
        val grants = access()
        for (kind in MediaKind.entries) {
            when (grants.coverage(kind)) {
                MediaCoverage.FULL -> Unit
                MediaCoverage.SELECTED -> keepSelected(kind)
                null -> dao.volumes(kind.indexed()).forEach { remove(it, kind.indexed()) }
            }
        }
    }

    private suspend fun keepSelected(kind: MediaKind) {
        val mounted = source.volumes()
        for (volume in dao.volumes(kind.indexed())) {
            if (volume in mounted) {
                val visible = source.visibleIds(MediaScope(volume, kind)).toHashSet()
                val hidden = dao.ids(volume, kind.indexed()).filterNot(visible::contains)
                if (hidden.isNotEmpty()) remove(volume, kind.indexed(), hidden)
            } else if (dao.checkpoint(volume, kind.indexed())?.scope != SELECTED_SCAN_SCOPE) {
                // Read with a wider access than the current one, and impossible to compare now.
                remove(volume, kind.indexed())
            }
        }
    }

    private suspend fun remove(volume: String, kind: IndexKind, ids: List<Long>? = null) {
        beforeRemoval()
        dao.forget(volume, kind, ids)
    }
}

internal fun MediaKind.indexed(): IndexKind = when (this) {
    MediaKind.IMAGE -> IndexKind.IMAGE
    MediaKind.VIDEO -> IndexKind.VIDEO
}
