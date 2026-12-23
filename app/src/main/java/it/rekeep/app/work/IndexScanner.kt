package it.rekeep.app.work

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
        val coverages = mapOf(
            MediaKind.IMAGE to coverage(grants.photos, grants.selected),
            MediaKind.VIDEO to coverage(grants.videos, grants.selected),
        )
        if (coverages.values.all { it == null }) throw MediaReadException.AccessChanged()

        val volumes = source.volumes()
        val snapshots = mutableMapOf<MediaScope, MediaSnapshot>()
        val totals = mutableListOf<MediaTotal>()
        var processed = 0L
        suspend fun progress(count: Int) {
            processed = cappedAdd(processed, count.toLong())
            onProgress(processed)
        }
        for (volume in volumes.sorted()) {
            for ((kind, coverage) in coverages) {
                if (coverage == null) continue
                val scope = MediaScope(volume, kind)
                val snapshot = source.snapshot(scope)
                if (coverage != snapshot.coverage) throw MediaReadException.AccessChanged()
                snapshots[scope] = snapshot
                val scopedTotal = collect(scope, snapshot, grants, forceFull = false, ::progress)
                    ?: collect(scope, snapshot, grants, forceFull = true, ::progress)
                    ?: throw MediaReadException.SnapshotChanged()
                totals += scopedTotal
            }
        }

        verifyAccess(grants)
        if (source.volumes() != volumes) throw MediaReadException.VolumeUnavailable()
        for ((scope, snapshot) in snapshots) verifySnapshot(scope, snapshot, grants)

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
        )
    }

    private suspend fun collect(
        scope: MediaScope,
        snapshot: MediaSnapshot,
        grants: MediaAccess,
        forceFull: Boolean,
        progress: suspend (Int) -> Unit,
    ): MediaTotal? {
        val kind = when (scope.kind) {
            MediaKind.IMAGE -> IndexKind.IMAGE
            MediaKind.VIDEO -> IndexKind.VIDEO
        }
        val selected = snapshot.coverage == MediaCoverage.SELECTED
        val old = dao.checkpoint(scope.volume, kind)
        val sameProvider = snapshot.version != null && snapshot.version == old?.mediaStoreVersion
        val versionedFull = !selected && sameProvider && snapshot.generation != null && old?.scope == FULL_SCOPE
        val resume = !forceFull && versionedFull && old?.pending == true &&
            old.targetGeneration == snapshot.generation
        val previousGeneration = old?.completedGeneration
        val canDelta = !forceFull && versionedFull && old?.pending == false &&
            previousGeneration != null && snapshot.generation?.let { it >= previousGeneration } == true

        var checkpoint = if (resume) requireNotNull(old) else ScanCheckpoint(
            volume = scope.volume,
            kind = kind,
            scope = if (selected) SELECTED_SCAN_SCOPE else FULL_SCOPE,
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
            if (page.any { row ->
                    val generation = row.generation
                    snapshot.generation != null && generation != null && generation > snapshot.generation
                }
            ) throw MediaReadException.SnapshotChanged()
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
        if (indexed.count != source.count(scope)) {
            verifySnapshot(scope, snapshot, grants)
            if (changedSince != null) return null
            throw MediaReadException.SnapshotChanged()
        }
        if (selected || snapshot.generation == null) {
            verifyMembership(scope, kind, checkpoint.reconciliationToken, grants)
        }
        verifySnapshot(scope, snapshot, grants)
        if (!commit { dao.finish(checkpoint) }) throw MediaReadException.SnapshotChanged()
        return indexed
    }

    /**
     * Room 2.7 can leave the write transaction open when it is cancelled, which locks the index until
     * the process ends. Pausing therefore takes effect between commits.
     */
    private suspend fun commit(write: suspend () -> Boolean): Boolean = withContext(NonCancellable) { write() }

    // Selected grants and legacy providers can change visible membership without a generation change.
    private suspend fun verifyMembership(
        scope: MediaScope,
        kind: IndexKind,
        token: String,
        grants: MediaAccess,
    ) {
        var afterId = -1L
        while (true) {
            verifyAccess(grants)
            val visible = source.page(scope, afterId, pageSize).map { it.id }
            val indexed = dao.collectionIds(scope.volume, kind, token, afterId, pageSize)
            if (visible != indexed) throw MediaReadException.SnapshotChanged()
            afterId = visible.lastOrNull() ?: return
        }
    }

    private suspend fun verifySnapshot(scope: MediaScope, expected: MediaSnapshot, grants: MediaAccess) {
        verifyAccess(grants)
        val current = source.snapshot(scope)
        if (current.coverage != expected.coverage) throw MediaReadException.AccessChanged()
        if (current != expected) throw MediaReadException.SnapshotChanged()
        verifyAccess(grants)
    }

    private suspend fun verifyAccess(grants: MediaAccess) {
        currentCoroutineContext().ensureActive()
        if (access() != grants) throw MediaReadException.AccessChanged()
    }

    private fun coverage(full: Boolean, selected: Boolean): MediaCoverage? = when {
        full -> MediaCoverage.FULL
        selected -> MediaCoverage.SELECTED
        else -> null
    }

    private fun cappedAdd(left: Long, right: Long): Long =
        left + right.coerceAtMost(Long.MAX_VALUE - left)

    private companion object {
        const val FULL_SCOPE = "FULL"
    }
}

internal data class ScanResult(val totals: ScanTotals, val processed: Long, val volumes: Set<String>)
