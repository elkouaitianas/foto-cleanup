package it.rekeep.app.work

import it.rekeep.app.index.FULL_SCAN_SCOPE
import it.rekeep.app.index.IndexDao
import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.index.MediaKind as IndexKind
import it.rekeep.app.index.MediaTotal
import it.rekeep.app.index.ScanCheckpoint
import it.rekeep.app.index.SELECTED_SCAN_SCOPE
import it.rekeep.app.media.MediaCoverage
import it.rekeep.app.media.MediaKind
import it.rekeep.app.media.MediaReadException
import it.rekeep.app.media.MediaScope
import it.rekeep.app.media.MediaSnapshot
import it.rekeep.app.media.MediaSource
import it.rekeep.app.permissions.MediaAccess
import java.util.UUID
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class IndexScanner(
    private val source: MediaSource,
    private val dao: IndexDao,
    private val access: () -> MediaAccess,
    private val pageSize: Int = 256,
) {
    suspend fun scan(onProgress: suspend (Long) -> Unit): ScanResult {
        val grants = access()
        val coverages = MediaKind.entries.associateWith(grants::coverage)
        if (coverages.values.all { it == null }) throw MediaReadException.AccessChanged()

        val volumes = source.volumes()
        // Without storage there is nothing to read, which is not the same as an empty gallery.
        if (volumes.isEmpty()) throw MediaReadException.VolumeUnavailable()
        val scopes = volumes.sorted().flatMap { volume ->
            coverages.mapNotNull { (kind, coverage) -> coverage?.let { MediaScope(volume, kind) to it } }
        }.toMap()
        val collected = mutableMapOf<MediaScope, Collected>()
        var processed = 0L
        suspend fun progress(count: Int) {
            processed = cappedAdd(processed, count.toLong())
            onProgress(processed)
        }
        // A collection can change while the others are read. Repeat only those that did.
        var outdated = scopes.keys.toList()
        for (round in 1..MAX_ROUNDS) {
            for (scope in outdated) {
                collected[scope] = collect(scope, scopes.getValue(scope), grants, ::progress)
            }
            outdated = scopes.keys.filterNot { isCurrent(it, collected.getValue(it)) }
            if (outdated.isEmpty()) break
        }
        if (outdated.isNotEmpty()) throw MediaReadException.SnapshotChanged()

        verifyAccess(grants)
        if (source.volumes() != volumes) throw MediaReadException.VolumeUnavailable()
        for ((scope, result) in collected) verifySnapshot(scope, result.snapshot, grants)
        val totals = collected.values.map { it.total }

        fun sum(kind: IndexKind, value: (MediaTotal) -> Long): Long =
            totals.filter { it.kind == kind }.fold(0L) { total, part -> cappedAdd(total, value(part)) }

        return ScanResult(
            ScanTotals(
                photoCount = sum(IndexKind.IMAGE, MediaTotal::count),
                videoCount = sum(IndexKind.VIDEO, MediaTotal::count),
                photoBytes = sum(IndexKind.IMAGE, MediaTotal::bytes),
                videoBytes = sum(IndexKind.VIDEO, MediaTotal::bytes),
            ),
            processed,
            volumes,
            selectionDigest(buildMap { for ((scope, result) in collected) result.selected?.let { put(scope, it) } }),
        )
    }

    /** [selected] holds the IDs of a selection, whose changes MediaStore does not report. */
    private class Collected(val snapshot: MediaSnapshot, val total: MediaTotal, val selected: List<Long>?)

    private sealed interface Pass {
        data class Complete(val total: MediaTotal, val selected: List<Long>?) : Pass
        /** Items of this collection changed after the pass started. */
        data object Changed : Pass
        /** The index holds different items although none changed: some were removed or deselected. */
        data object Removed : Pass
    }

    /** Reads the collection, then what changed meanwhile, until the index matches it. */
    private suspend fun collect(
        scope: MediaScope,
        coverage: MediaCoverage,
        grants: MediaAccess,
        progress: suspend (Int) -> Unit,
    ): Collected {
        var forceFull = false
        var removals = 0
        for (attempt in 1..MAX_PASSES) {
            val snapshot = source.snapshot(scope)
            if (snapshot.coverage != coverage) throw MediaReadException.AccessChanged()
            when (val pass = readPass(scope, snapshot, grants, forceFull, progress)) {
                is Pass.Complete -> return Collected(snapshot, pass.total, pass.selected)
                Pass.Changed -> {
                    forceFull = false
                    // Changes often come in bursts.
                    if (attempt > 1) delay(CATCH_UP_DELAY_MS)
                }
                Pass.Removed -> {
                    if (++removals == MAX_REMOVALS) break
                    forceFull = true
                }
            }
        }
        throw MediaReadException.SnapshotChanged()
    }

    private suspend fun readPass(
        scope: MediaScope,
        snapshot: MediaSnapshot,
        grants: MediaAccess,
        forceFull: Boolean,
        progress: suspend (Int) -> Unit,
    ): Pass {
        val kind = scope.kind.indexed()
        val selected = snapshot.coverage == MediaCoverage.SELECTED
        val old = dao.checkpoint(scope.volume, kind)
        val sameProvider = snapshot.version != null && snapshot.version == old?.mediaStoreVersion
        val versionedFull = !selected && sameProvider && snapshot.generation != null && old?.scope == FULL_SCAN_SCOPE
        // Everything after the target of the interrupted scan is read again below, so its position stays valid.
        val resume = !forceFull && versionedFull && old?.pending == true &&
            old.targetGeneration?.let { it <= requireNotNull(snapshot.generation) } == true
        val previousGeneration = old?.completedGeneration
        val canDelta = !forceFull && versionedFull && old?.pending == false &&
            previousGeneration != null && snapshot.generation?.let { it >= previousGeneration } == true

        var checkpoint = if (resume) requireNotNull(old) else ScanCheckpoint(
            volume = scope.volume,
            kind = kind,
            scope = if (selected) SELECTED_SCAN_SCOPE else FULL_SCAN_SCOPE,
            mediaStoreVersion = snapshot.version,
            targetGeneration = snapshot.generation,
            completedGeneration = previousGeneration.takeIf { canDelta },
            reconciliationToken = UUID.randomUUID().toString(),
            full = !selected && !canDelta,
        ).also {
            verifyAccess(grants)
            if (!commit { dao.begin(old, it) }) throw MediaReadException.SnapshotChanged()
        }

        val changedSince = checkpoint.completedGeneration.takeUnless { checkpoint.full || selected }
        while (true) {
            verifyAccess(grants)
            val page = source.page(scope, checkpoint.lastId, pageSize, changedSince)
            verifySnapshot(scope, snapshot, grants)
            if (page.isEmpty()) break
            val rows = page.map { row ->
                IndexedMedia(
                    scope.volume, row.id, kind, row.size?.takeIf { it >= 0 },
                    row.dateModified, row.generation, checkpoint.reconciliationToken,
                )
            }
            if (!commit { dao.applyPage(checkpoint, rows) }) throw MediaReadException.SnapshotChanged()
            checkpoint = checkpoint.copy(lastId = rows.last().id)
            progress(rows.size)
        }

        val token = checkpoint.reconciliationToken.takeIf { checkpoint.full || selected }
        val indexed = dao.collectionTotal(scope.volume, kind, token)
        // Count first: an item added before the count is then still visible as a change.
        val count = source.count(scope)
        val changed = checkpoint.targetGeneration?.let { hasChanged(scope, it) } == true
        verifySnapshot(scope, snapshot, grants)
        if (!changed && indexed.count != count) {
            if (snapshot.generation == null) throw MediaReadException.SnapshotChanged()
            return Pass.Removed
        }
        // Selected items have no completed generation to continue from, so they are read again.
        if (changed && selected) return Pass.Changed
        val ids = if (selected) mutableListOf<Long>() else null
        if (selected || snapshot.generation == null) {
            val matches = hasSameMembers(scope, kind, checkpoint.reconciliationToken, grants) { ids?.addAll(it) }
            verifySnapshot(scope, snapshot, grants)
            if (!matches) {
                if (selected) return Pass.Removed
                throw MediaReadException.SnapshotChanged()
            }
        }
        if (!commit { dao.finish(checkpoint) }) throw MediaReadException.SnapshotChanged()
        return if (changed) Pass.Changed else Pass.Complete(indexed, ids)
    }

    private fun hasChanged(scope: MediaScope, generation: Long): Boolean =
        source.page(scope, afterId = -1, limit = 1, changedSince = generation).isNotEmpty()

    // Providers without generations cannot tell, as before Android 11.
    private fun isCurrent(scope: MediaScope, result: Collected): Boolean {
        if (result.selected != null && source.visibleIds(scope) != result.selected) return false
        val generation = result.snapshot.generation ?: return true
        return source.count(scope) == result.total.count && !hasChanged(scope, generation)
    }

    /**
     * Room 2.7 can leave the write transaction open when it is cancelled, which locks the index until
     * the process ends. Pausing therefore takes effect between commits.
     */
    private suspend fun commit(write: suspend () -> Boolean): Boolean = withContext(NonCancellable) { write() }

    // Selected grants and legacy providers can change visible membership without a generation change.
    private suspend fun hasSameMembers(
        scope: MediaScope,
        kind: IndexKind,
        token: String,
        grants: MediaAccess,
        onPage: (List<Long>) -> Unit,
    ): Boolean {
        var afterId = -1L
        while (true) {
            verifyAccess(grants)
            val visible = source.page(scope, afterId, pageSize).map { it.id }
            val indexed = dao.collectionIds(scope.volume, kind, token, afterId, pageSize)
            if (visible != indexed) return false
            onPage(visible)
            afterId = visible.lastOrNull() ?: return true
        }
    }

    /** The generation covers the whole volume, also files that are not media, so it may advance during a scan. */
    private suspend fun verifySnapshot(scope: MediaScope, expected: MediaSnapshot, grants: MediaAccess) {
        verifyAccess(grants)
        val current = source.snapshot(scope)
        if (current.coverage != expected.coverage) throw MediaReadException.AccessChanged()
        if (current.version != expected.version) throw MediaReadException.SnapshotChanged()
        verifyAccess(grants)
    }

    private suspend fun verifyAccess(grants: MediaAccess) {
        currentCoroutineContext().ensureActive()
        if (access() != grants) throw MediaReadException.AccessChanged()
    }

    private fun cappedAdd(left: Long, right: Long): Long =
        left + right.coerceAtMost(Long.MAX_VALUE - left)

    private companion object {
        const val MAX_ROUNDS = 5
        const val MAX_PASSES = 20
        const val MAX_REMOVALS = 3
        const val CATCH_UP_DELAY_MS = 250L
    }
}

internal data class ScanResult(
    val totals: ScanTotals,
    val processed: Long,
    val volumes: Set<String>,
    /** See [selectionDigest]. */
    val selection: String,
)
