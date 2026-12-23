package it.rekeep.app.index

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
abstract class IndexDao {
    @Query("SELECT * FROM scan_checkpoint WHERE volume = :volume AND kind = :kind")
    abstract suspend fun checkpoint(volume: String, kind: MediaKind): ScanCheckpoint?

    // Sum two 32-bit components so adding very large files does not overflow SUM(size).
    // SQLite promotes overflowing arithmetic and the final cast saturates it at Long.MAX_VALUE.
    @Query("""
        SELECT kind, COUNT(*) AS count,
            CAST(COALESCE(SUM(size >> 32) * 4294967296 + SUM(size & 4294967295), 0)
                AS INTEGER) AS bytes
        FROM indexed_media
        GROUP BY kind
    """)
    abstract fun observeTotals(): Flow<List<MediaTotal>>

    @Query("""
        SELECT :kind AS kind, COUNT(*) AS count,
            CAST(COALESCE(SUM(size >> 32) * 4294967296 + SUM(size & 4294967295), 0)
                AS INTEGER) AS bytes
        FROM indexed_media
        WHERE volume = :volume AND kind = :kind
            AND (:token IS NULL OR reconciliationToken = :token)
    """)
    abstract suspend fun collectionTotal(volume: String, kind: MediaKind, token: String?): MediaTotal

    @Query("""
        SELECT id FROM indexed_media
        WHERE volume = :volume AND kind = :kind AND reconciliationToken = :token AND id > :afterId
        ORDER BY id LIMIT :limit
    """)
    abstract suspend fun collectionIds(
        volume: String, kind: MediaKind, token: String, afterId: Long, limit: Int,
    ): List<Long>

    @Upsert
    protected abstract suspend fun writeCheckpoint(checkpoint: ScanCheckpoint)

    @Upsert
    protected abstract suspend fun writeRows(rows: List<IndexedMedia>)

    @Query("""
        DELETE FROM indexed_media
        WHERE volume = :volume AND kind = :kind AND reconciliationToken != :token
    """)
    protected abstract suspend fun deleteObsolete(volume: String, kind: MediaKind, token: String)

    /**
     * Starts or replaces a scan if the persisted checkpoint is still [expected].
     * Each new scan uses a fresh reconciliation token.
     */
    @Transaction
    open suspend fun begin(expected: ScanCheckpoint?, next: ScanCheckpoint): Boolean {
        require(next.pending && next.lastId == -1L)
        require(next.reconciliationToken.isNotBlank())
        require(expected == null || (next.volume == expected.volume && next.kind == expected.kind))
        require(next.reconciliationToken != expected?.reconciliationToken)
        if (next.scope == SELECTED_SCAN_SCOPE) {
            require(!next.full && next.completedGeneration == null)
        } else require(next.full || (
            expected != null &&
                expected.scope == next.scope &&
                next.mediaStoreVersion != null &&
                expected.mediaStoreVersion == next.mediaStoreVersion &&
                next.completedGeneration != null &&
                expected.completedGeneration == next.completedGeneration &&
                next.targetGeneration != null &&
                next.targetGeneration >= next.completedGeneration
            ))
        if (checkpoint(next.volume, next.kind) != expected) return false
        writeCheckpoint(next)
        return true
    }

    /** Commits the sorted page and its resume position together. */
    @Transaction
    open suspend fun applyPage(expected: ScanCheckpoint, rows: List<IndexedMedia>): Boolean {
        if (!expected.pending || checkpoint(expected.volume, expected.kind) != expected) return false
        require(rows.isNotEmpty())
        var previousId = expected.lastId
        for (row in rows) {
            require(row.volume == expected.volume && row.kind == expected.kind)
            require(row.reconciliationToken == expected.reconciliationToken)
            require(row.id > previousId)
            require(row.size == null || row.size >= 0)
            previousId = row.id
        }
        writeRows(rows)
        writeCheckpoint(expected.copy(lastId = previousId))
        return true
    }

    /**
     * Commits a verified scan. The caller must reach the end of the source and verify the
     * source scope and snapshot before calling. Delta completion retains unobserved rows.
     */
    @Transaction
    open suspend fun finish(expected: ScanCheckpoint): Boolean {
        if (!expected.pending || checkpoint(expected.volume, expected.kind) != expected) return false
        if (expected.full) {
            deleteObsolete(expected.volume, expected.kind, expected.reconciliationToken)
        }
        writeCheckpoint(expected.copy(
            completedGeneration = expected.targetGeneration.takeUnless { expected.scope == SELECTED_SCAN_SCOPE },
            pending = false,
        ))
        return true
    }
}
