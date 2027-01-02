package it.rekeep.app.index

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import it.rekeep.app.similarity.Fingerprint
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
        WHERE volume IN (:volumes) AND kind IN (:kinds)
        GROUP BY kind
    """)
    abstract fun observeTotals(volumes: Set<String>, kinds: Set<MediaKind>): Flow<List<MediaTotal>>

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

    /** All volumes with anything stored for this kind, also those now detached. */
    @Query("""
        SELECT volume FROM indexed_media WHERE kind = :kind
        UNION SELECT volume FROM scan_checkpoint WHERE kind = :kind
    """)
    abstract suspend fun volumes(kind: MediaKind): List<String>

    @Query("SELECT DISTINCT volume FROM indexed_media WHERE kind IN (:kinds)")
    abstract suspend fun volumesWithItems(kinds: Set<MediaKind>): List<String>

    @Query("SELECT id FROM indexed_media WHERE volume = :volume AND kind = :kind")
    abstract suspend fun ids(volume: String, kind: MediaKind): List<Long>

    /**
     * Items that share their size with another one, largest first. An empty or unknown size is no match.
     * Android reads a long result in several queries. Only a transaction stops a scan from writing between
     * them, which would return some items twice.
     */
    @Transaction
    @Query("""
        SELECT * FROM indexed_media
        WHERE volume IN (:volumes) AND kind IN (:kinds) AND size IN (
            SELECT size FROM indexed_media
            WHERE volume IN (:volumes) AND kind IN (:kinds) AND size > 0
            GROUP BY size HAVING COUNT(*) > 1
        )
        ORDER BY size DESC, volume, id
    """)
    abstract suspend fun sharingSize(volumes: Set<String>, kinds: Set<MediaKind>): List<IndexedMedia>

    @Query("SELECT * FROM indexed_media WHERE volume IN (:volumes) AND size = :size ORDER BY volume, id")
    abstract suspend fun ofSize(volumes: Set<String>, size: Long): List<IndexedMedia>

    @Query("SELECT COUNT(*) FROM indexed_media WHERE volume IN (:volumes) AND kind IN (:kinds) AND size IS NULL")
    abstract suspend fun countUnknownSizes(volumes: Set<String>, kinds: Set<MediaKind>): Int

    /** In one transaction for the same reason as [sharingSize]. */
    @Transaction
    @Query("SELECT * FROM indexed_media WHERE volume = :volume AND kind = :kind ORDER BY id")
    abstract suspend fun collection(volume: String, kind: MediaKind): List<IndexedMedia>

    @Query("SELECT * FROM indexed_media WHERE volume = :volume AND id = :id")
    abstract suspend fun item(volume: String, id: Long): IndexedMedia?

    /** In one transaction for the same reason as [sharingSize]. */
    @Transaction
    @Query("SELECT * FROM photo_fingerprint WHERE volume = :volume AND version = :version")
    abstract suspend fun fingerprints(volume: String, version: Int): List<PhotoFingerprint>

    /** Only if the photo is still in the index as it was read. The user can withdraw the access meanwhile. */
    @Query("""
        INSERT OR REPLACE INTO photo_fingerprint (volume, id, size, dateModified, generation, version, code)
        SELECT volume, id, size, dateModified, generation, :version, :code FROM indexed_media
        WHERE volume = :volume AND id = :id AND size IS :size AND dateModified IS :dateModified
            AND generation IS :generation
    """)
    abstract suspend fun saveFingerprint(
        volume: String, id: Long, size: Long?, dateModified: Long?, generation: Long?, version: Int, code: ByteArray,
    )

    /** Those of photos that changed, or made in another way. */
    @Query("""
        DELETE FROM photo_fingerprint WHERE version != :version OR NOT EXISTS (
            SELECT 1 FROM indexed_media AS media
            WHERE media.volume = photo_fingerprint.volume AND media.id = photo_fingerprint.id
                AND media.size IS photo_fingerprint.size AND media.dateModified IS photo_fingerprint.dateModified
                AND media.generation IS photo_fingerprint.generation
        )
    """)
    abstract suspend fun deleteOldFingerprints(version: Int)

    @Upsert
    protected abstract suspend fun writeCheckpoint(checkpoint: ScanCheckpoint)

    @Upsert
    protected abstract suspend fun writeRows(rows: List<IndexedMedia>)

    @Query("""
        DELETE FROM indexed_media
        WHERE volume = :volume AND kind = :kind AND reconciliationToken != :token
    """)
    protected abstract suspend fun deleteObsolete(volume: String, kind: MediaKind, token: String)

    @Query("DELETE FROM indexed_media WHERE volume = :volume AND kind = :kind")
    protected abstract suspend fun deleteCollection(volume: String, kind: MediaKind)

    @Query("DELETE FROM indexed_media WHERE volume = :volume AND kind = :kind AND id IN (:ids)")
    protected abstract suspend fun deleteRows(volume: String, kind: MediaKind, ids: List<Long>)

    @Query("DELETE FROM scan_checkpoint WHERE volume = :volume AND kind = :kind")
    protected abstract suspend fun deleteCheckpoint(volume: String, kind: MediaKind)

    /**
     * Removes the whole collection after the user withdrew the access to it. Without its checkpoint
     * the next scan reads it from the start.
     */
    @Transaction
    open suspend fun forget(volume: String, kind: MediaKind) {
        deleteCollection(volume, kind)
        deleteCheckpoint(volume, kind)
    }

    /**
     * Removes the [hidden] items of a collection just compared with the selection. The new checkpoint records
     * that only selected items are left, and still makes the next scan read the collection from the start.
     */
    @Transaction
    open suspend fun keepSelection(volume: String, kind: MediaKind, hidden: List<Long>, token: String) {
        hidden.chunked(MAX_ARGUMENTS).forEach { deleteRows(volume, kind, it) }
        writeCheckpoint(ScanCheckpoint(
            volume = volume, kind = kind, scope = SELECTED_SCAN_SCOPE, mediaStoreVersion = null,
            targetGeneration = null, completedGeneration = null, reconciliationToken = token, full = false,
        ))
    }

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
     * source scope and snapshot before calling. Delta completion retains unobserved rows. A finished
     * selection drops them, because the user no longer shows them to the app.
     */
    @Transaction
    open suspend fun finish(expected: ScanCheckpoint): Boolean {
        if (!expected.pending || checkpoint(expected.volume, expected.kind) != expected) return false
        if (expected.full || expected.scope == SELECTED_SCAN_SCOPE) {
            deleteObsolete(expected.volume, expected.kind, expected.reconciliationToken)
        }
        writeCheckpoint(expected.copy(
            completedGeneration = expected.targetGeneration.takeUnless { expected.scope == SELECTED_SCAN_SCOPE },
            pending = false,
        ))
        if (expected.kind == MediaKind.IMAGE) deleteOldFingerprints(Fingerprint.VERSION)
        return true
    }

    private companion object {
        /** SQLite accepts at most 999 arguments before Android 12. */
        const val MAX_ARGUMENTS = 900
    }
}
