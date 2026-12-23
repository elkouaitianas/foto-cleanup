package it.rekeep.app.index

import androidx.room.Entity
import androidx.room.Index

internal const val SELECTED_SCAN_SCOPE = "SELECTED"

enum class MediaKind { IMAGE, VIDEO }

@Entity(
    tableName = "indexed_media",
    primaryKeys = ["volume", "id"],
    indices = [
        Index(value = ["volume", "kind", "reconciliationToken"]),
        Index(value = ["kind"]),
    ],
)
data class IndexedMedia(
    val volume: String,
    val id: Long,
    val kind: MediaKind,
    val size: Long?,
    val dateModified: Long?,
    val generation: Long?,
    val reconciliationToken: String,
)

@Entity(tableName = "scan_checkpoint", primaryKeys = ["volume", "kind"])
data class ScanCheckpoint(
    val volume: String,
    val kind: MediaKind,
    val scope: String,
    val mediaStoreVersion: String?,
    val targetGeneration: Long?,
    val completedGeneration: Long?,
    val reconciliationToken: String,
    val lastId: Long = -1,
    val pending: Boolean = true,
    val full: Boolean,
)

data class MediaTotal(val kind: MediaKind, val count: Long, val bytes: Long)
