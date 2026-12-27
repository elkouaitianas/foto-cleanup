package it.rekeep.app.categories

import it.rekeep.app.index.FULL_SCAN_SCOPE
import it.rekeep.app.index.IndexDao
import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.index.MediaKind as IndexKind
import it.rekeep.app.index.SELECTED_SCAN_SCOPE
import it.rekeep.app.index.ScanCheckpoint
import it.rekeep.app.media.MediaCoverage
import it.rekeep.app.media.MediaKind
import it.rekeep.app.media.MediaReadException
import it.rekeep.app.media.MediaRow
import it.rekeep.app.media.MediaScope
import it.rekeep.app.media.MediaSource
import it.rekeep.app.permissions.MediaAccess
import it.rekeep.app.work.coverage
import it.rekeep.app.work.indexed
import it.rekeep.app.work.selectionDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** What a result leaves out. Unless [isEmpty], an empty result does not mean that there is nothing to find. */
data class MissingMedia(
    /** Collections without a finished scan made with the current access, or scanned again meanwhile. */
    val unfinished: Set<MediaScope> = emptySet(),
    /** Collections with items added or modified after their last scan. */
    val outdated: Set<MediaScope> = emptySet(),
    /** Kinds that the app cannot see. */
    val denied: Set<MediaKind> = emptySet(),
    /** Kinds of which the app sees only the items selected by the user. */
    val selected: Set<MediaKind> = emptySet(),
    /** Volumes with indexed items that are not mounted now. */
    val detached: Set<String> = emptySet(),
) {
    fun isEmpty() = this == MissingMedia()
}

/** [scans] identifies the scans that [value] comes from. */
internal class Reading<T>(val value: T, val missing: MissingMedia, val scans: Map<MediaScope, String>)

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
     * or the mounted volumes change before the end. A different selection is a change of the grants. Until the
     * last look at MediaStore, that is: whoever keeps a result has to check it again before using it.
     *
     * With [earlier], the scans of a result made before, what was scanned again since then is also unfinished.
     */
    suspend fun <T> read(
        earlier: Map<MediaScope, String>? = null,
        result: suspend (View) -> T,
    ): Reading<T> = withContext(Dispatchers.IO) {
        val view = View(access(), source.volumes())
        if (view.kinds.isEmpty()) throw MediaReadException.AccessChanged()
        if (view.volumes.isEmpty()) throw MediaReadException.VolumeUnavailable()
        val before = checkpoints(view)
        val selection = source.selectionDigest(view.volumes, view.grants)
        val value = result(view)
        val after = checkpoints(view)
        // Every scan has its own token, so this also finds one that started and ended meanwhile.
        val unfinished = view.scopes.filterTo(mutableSetOf()) { scope ->
            before[scope] != after[scope] || !isFinished(scope, after[scope]) ||
                (earlier != null && earlier[scope] != after[scope]?.reconciliationToken)
        }
        val missing = MissingMedia(
            unfinished = unfinished,
            outdated = (view.scopes - unfinished).filterTo(mutableSetOf()) {
                isOutdated(it, requireNotNull(after[it]))
            },
            denied = MediaKind.entries.toSet() - view.kinds.toSet(),
            selected = view.kinds.filterTo(mutableSetOf()) { view.grants.coverage(it) == MediaCoverage.SELECTED },
            detached = dao.volumesWithItems(view.kinds.mapTo(mutableSetOf()) { it.indexed() }).toSet() -
                view.volumes - VOLUME_BEFORE_ANDROID_10,
        )
        if (source.selectionDigest(view.volumes, view.grants) != selection) throw MediaReadException.AccessChanged()
        if (access() != view.grants) throw MediaReadException.AccessChanged()
        if (source.volumes() != view.volumes) throw MediaReadException.VolumeUnavailable()
        Reading(value, missing, after.mapNotNull { (scope, scan) ->
            scan?.let { scope to it.reconciliationToken }
        }.toMap())
    }

    private suspend fun checkpoints(view: View): Map<MediaScope, ScanCheckpoint?> =
        view.scopes.associateWith { dao.checkpoint(it.volume, it.kind.indexed()) }

    private fun isFinished(scope: MediaScope, checkpoint: ScanCheckpoint?): Boolean {
        val snapshot = source.snapshot(scope)
        val expected = if (snapshot.coverage == MediaCoverage.SELECTED) SELECTED_SCAN_SCOPE else FULL_SCAN_SCOPE
        return checkpoint != null && !checkpoint.pending && checkpoint.scope == expected &&
            checkpoint.mediaStoreVersion == snapshot.version
    }

    private suspend fun isOutdated(scope: MediaScope, checkpoint: ScanCheckpoint): Boolean {
        checkpoint.completedGeneration?.let {
            return source.page(scope, afterId = -1, limit = 1, changedSince = it).isNotEmpty()
        }
        // Before Android 11, and for a selection, nothing tells what is new.
        val indexed = dao.collection(scope.volume, scope.kind.indexed()).associateBy { it.id }
        return shown(scope).values.any { row -> indexed[row.id]?.isShownAs(row) != true }
    }

    /** The [items] of this collection that MediaStore still shows unchanged. */
    suspend fun unchanged(scope: MediaScope, items: List<IndexedMedia>): List<IndexedMedia> {
        val shown = shown(scope)
        return items.filter { it.isShownAs(shown[it.id]) }
    }

    private suspend fun shown(scope: MediaScope): Map<Long, MediaRow> {
        val shown = HashMap<Long, MediaRow>()
        var last = -1L
        do {
            currentCoroutineContext().ensureActive()
            val page = source.page(scope, last, PAGE_SIZE)
            page.associateByTo(shown) { it.id }
            last = page.lastOrNull()?.id ?: last
        } while (page.size == PAGE_SIZE)
        return shown
    }

    /** Asks MediaStore again, because the index can still hold what the user has just hidden. */
    fun isShown(item: IndexedMedia): Boolean = item.isShownAs(source.item(item.scope(), item.id))

    suspend fun isCurrent(item: IndexedMedia): Boolean {
        val row = dao.item(item.volume, item.id)
        return row != null && row.sameContentAs(item) && isShown(item)
    }

    /** The [items] of an earlier result that are still as they were, also in the index. */
    suspend fun stillCurrent(view: View, items: List<IndexedMedia>): Set<IndexedMedia> =
        items.groupBy { it.scope() }.filterKeys { it in view.scopes }
            .flatMap { (scope, own) -> unchanged(scope, own) }
            .filterTo(mutableSetOf()) { dao.item(it.volume, it.id)?.sameContentAs(it) == true }

    private fun IndexedMedia.isShownAs(row: MediaRow?) =
        row != null && row.size?.takeIf { it >= 0 } == size && row.dateModified == dateModified &&
            row.generation == generation

    private fun IndexedMedia.sameContentAs(other: IndexedMedia) =
        kind == other.kind && size == other.size && dateModified == other.dateModified &&
            generation == other.generation

    private companion object {
        const val PAGE_SIZE = 2_000

        /** The only volume up to Android 9. Its rows can stay in the index after the update to Android 10. */
        const val VOLUME_BEFORE_ANDROID_10 = "external"
    }
}

internal fun IndexedMedia.scope() = MediaScope(
    volume,
    when (kind) {
        IndexKind.IMAGE -> MediaKind.IMAGE
        IndexKind.VIDEO -> MediaKind.VIDEO
    },
)
