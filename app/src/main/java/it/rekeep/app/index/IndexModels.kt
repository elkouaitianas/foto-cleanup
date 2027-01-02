package it.rekeep.app.index

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index

/**
 * Every row of this collection was visible as a selection when it was last read or compared.
 * Before T-110 the value was "SELECTED", which could also keep rows outside the selection.
 */
internal const val SELECTED_SCAN_SCOPE = "SELECTED_ONLY"

internal const val FULL_SCAN_SCOPE = "FULL"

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

/**
 * What a photo looks like, for the version of it described by [size], [dateModified] and [generation]. It leaves
 * the index together with the row of the photo. An empty [code] means that there is too little to compare.
 */
@Entity(
    tableName = "photo_fingerprint",
    primaryKeys = ["volume", "id"],
    foreignKeys = [
        ForeignKey(
            entity = IndexedMedia::class,
            parentColumns = ["volume", "id"],
            childColumns = ["volume", "id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
class PhotoFingerprint(
    val volume: String,
    val id: Long,
    val size: Long?,
    val dateModified: Long?,
    val generation: Long?,
    /** How [code] was made. */
    val version: Int,
    val code: ByteArray,
) {
    fun isOf(media: IndexedMedia) = volume == media.volume && id == media.id && size == media.size &&
        dateModified == media.dateModified && generation == media.generation
}

data class MediaTotal(val kind: MediaKind, val count: Long, val bytes: Long)
