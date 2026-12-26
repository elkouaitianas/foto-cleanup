package it.rekeep.app.categories

import it.rekeep.app.index.FULL_SCAN_SCOPE
import it.rekeep.app.index.IndexDao
import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.index.MediaKind as IndexKind
import it.rekeep.app.index.SELECTED_SCAN_SCOPE
import it.rekeep.app.media.MediaCoverage
import it.rekeep.app.media.MediaKind
import it.rekeep.app.media.MediaReadException
import it.rekeep.app.media.MediaRow
import it.rekeep.app.media.MediaScope
import it.rekeep.app.media.MediaSource
import it.rekeep.app.permissions.MediaAccess
import it.rekeep.app.work.coverage
import it.rekeep.app.work.indexed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** What a result leaves out. Unless [isEmpty], an empty result does not mean that there is nothing to find. */
data class MissingMedia(
    /** Collections without a finished scan made with the current access. */
    val unfinished: Set<MediaScope> = emptySet(),
    /** Kinds that the app cannot see. */
    val denied: Set<MediaKind> = emptySet(),
    /** Kinds of which the app sees only the items selected by the user. */
    val selected: Set<MediaKind> = emptySet(),
    /** Volumes with indexed items that are not mounted now. */
    val detached: Set<String> = emptySet(),
) {
    fun isEmpty() = this == MissingMedia()
}

/** Reads the index together with what MediaStore shows now. An item that differs belongs to no result. */
internal class CurrentIndex(
    private val source: MediaSource,
    private val dao: IndexDao,
    private val access: () -> MediaAccess,
) {
    class View(val grants: MediaAccess, val volumes: Set<String>) {
        val kinds = MediaKind.entries.filter { grants.coverage(it) != null }
        val scopes = volumes.sorted().flatMap { volume -> kinds.map { MediaScope(volume, it) } }
    }

    /**
     * Fails with [MediaReadException.AccessChanged] or [MediaReadException.VolumeUnavailable] if the grants
     * or the mounted volumes change before the end.
     */
    suspend fun <T> read(result: suspend (View) -> T): Pair<T, MissingMedia> = withContext(Dispatchers.IO) {
        val view = View(access(), source.volumes())
        if (view.kinds.isEmpty()) throw MediaReadException.AccessChanged()
        if (view.volumes.isEmpty()) throw MediaReadException.VolumeUnavailable()
        val before = unfinished(view)
        val value = result(view)
        val missing = MissingMedia(
            // A scan can start or end meanwhile.
            unfinished = before + unfinished(view),
            denied = MediaKind.entries.toSet() - view.kinds.toSet(),
            selected = view.kinds.filterTo(mutableSetOf()) { view.grants.coverage(it) == MediaCoverage.SELECTED },
            detached = view.kinds.flatMapTo(mutableSetOf()) { dao.volumes(it.indexed()) } - view.volumes,
        )
        if (access() != view.grants) throw MediaReadException.AccessChanged()
        if (source.volumes() != view.volumes) throw MediaReadException.VolumeUnavailable()
        value to missing
    }

    private suspend fun unfinished(view: View): Set<MediaScope> = view.scopes.filterTo(mutableSetOf()) { scope ->
        val checkpoint = dao.checkpoint(scope.volume, scope.kind.indexed())
        val snapshot = source.snapshot(scope)
        val expected = if (snapshot.coverage == MediaCoverage.SELECTED) SELECTED_SCAN_SCOPE else FULL_SCAN_SCOPE
        checkpoint == null || checkpoint.pending || checkpoint.scope != expected ||
            checkpoint.mediaStoreVersion != snapshot.version
    }

    /** The [items] of this collection that MediaStore still shows unchanged. */
    suspend fun unchanged(scope: MediaScope, items: List<IndexedMedia>): List<IndexedMedia> {
        val shown = HashMap<Long, MediaRow>()
        var last = -1L
        do {
            currentCoroutineContext().ensureActive()
            val page = source.page(scope, last, PAGE_SIZE)
            page.associateByTo(shown) { it.id }
            last = page.lastOrNull()?.id ?: last
        } while (page.size == PAGE_SIZE)
        return items.filter { it.isShownAs(shown[it.id]) }
    }

    /** Asks MediaStore again, because the index can still hold what the user has just hidden. */
    fun isShown(item: IndexedMedia): Boolean = item.isShownAs(source.item(item.scope(), item.id))

    suspend fun isCurrent(item: IndexedMedia): Boolean {
        val row = dao.item(item.volume, item.id)
        return row != null && row.sameContentAs(item) && isShown(item)
    }

    /** For items of an earlier result, which can also lose their access or volume. */
    suspend fun isStillCurrent(item: IndexedMedia): Boolean = try {
        isCurrent(item)
    } catch (_: MediaReadException.AccessChanged) {
        false
    } catch (_: MediaReadException.VolumeUnavailable) {
        false
    }

    private fun IndexedMedia.isShownAs(row: MediaRow?) =
        row != null && row.size?.takeIf { it >= 0 } == size && row.dateModified == dateModified &&
            row.generation == generation

    private fun IndexedMedia.sameContentAs(other: IndexedMedia) =
        kind == other.kind && size == other.size && dateModified == other.dateModified &&
            generation == other.generation

    private companion object {
        const val PAGE_SIZE = 2_000
    }
}

internal fun IndexedMedia.scope() = MediaScope(
    volume,
    when (kind) {
        IndexKind.IMAGE -> MediaKind.IMAGE
        IndexKind.VIDEO -> MediaKind.VIDEO
    },
)
