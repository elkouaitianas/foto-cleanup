package it.rekeep.app.trash

import android.app.PendingIntent
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import androidx.annotation.RequiresApi
import it.rekeep.app.categories.DuplicateFinder
import it.rekeep.app.categories.MediaStoreContent
import it.rekeep.app.categories.scope
import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.index.ReKeepIndexDatabase
import it.rekeep.app.media.MediaCoverage
import it.rekeep.app.media.MediaReadException
import it.rekeep.app.media.MediaScope
import it.rekeep.app.media.MediaStoreSource
import it.rekeep.app.permissions.MediaPermissions
import it.rekeep.app.review.MediaKey
import it.rekeep.app.review.key
import it.rekeep.app.work.ScanAccess
import it.rekeep.app.work.coverage
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class AndroidTrashSource(private val context: Context) : TrashSource {
    private val resolver = context.contentResolver
    private val media = MediaStoreSource(context)
    private val content = MediaStoreContent(context)
    private val access = ScanAccess(context)

    override val supported get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    override fun readsLocation() = MediaPermissions.readsLocation(context)

    override suspend fun copiesOf(items: List<IndexedMedia>, onProgress: suspend (done: Int, total: Int) -> Unit) =
        withFinder { copiesOf(items, onProgress) }

    override suspend fun changedSince(items: List<IndexedMedia>) = withFinder { changedSince(items) }

    private suspend fun <T> withFinder(read: suspend DuplicateFinder.() -> T): T = withContext(Dispatchers.IO) {
        val database = ReKeepIndexDatabase.open(context)
        try {
            DuplicateFinder(media, content, database.indexDao(), access::grants).read()
        } finally {
            database.close()
        }
    }

    override suspend fun places(items: List<IndexedMedia>): Map<MediaKey, Place> = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return@withContext emptyMap()
        val mounted = media.volumes()
        val grants = access.grants()
        items.groupBy { it.scope() }.flatMap { (scope, own) ->
            if (scope.volume !in mounted) own.map { it.key to Place.AWAY } else {
                // An access given only once ends with the app, and the files are still in the bin.
                val absent = if (grants.coverage(scope.kind) == MediaCoverage.FULL) Place.GONE else Place.AWAY
                own.chunked(MAX_IDS).flatMap { some ->
                    val found = find(scope, some.map { it.id })
                    some.map { item ->
                        val (size, place) = found[item.id] ?: (item.size to absent)
                        item.key to if (place == Place.BIN && size != item.size) Place.BIN_CHANGED else place
                    }
                }
            }
        }.toMap()
    }

    /** Size and place of each file, also of those in the bin. */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun find(scope: MediaScope, ids: List<Long>): Map<Long, Pair<Long?, Place>> {
        val query = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaColumns._ID} IN (${ids.joinToString()})")
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
        }
        val columns = arrayOf(MediaColumns._ID, MediaColumns.SIZE, MediaColumns.IS_TRASHED)
        val rows = resolver.query(scope.collection(), columns, query, null) ?: throw MediaReadException.CursorUnavailable()
        return rows.use {
            buildMap {
                while (it.moveToNext()) {
                    val size = if (it.isNull(1)) null else it.getLong(1)
                    put(it.getLong(0), size to if (it.getInt(2) == 1) Place.BIN else Place.SHOWN)
                }
            }
        }
    }

    override suspend fun opens(media: IndexedMedia): Boolean = withContext(Dispatchers.IO) {
        try {
            val row = this@AndroidTrashSource.media.item(media.scope(), media.id)
            // Not the generation, which changes also when the user makes the file a favourite.
            row != null && row.size == media.size && row.dateModified == media.dateModified &&
                content.open(media.scope(), media.id).use { it.read() >= 0 }
        } catch (_: IOException) {
            false
        } catch (_: MediaReadException) {
            false
        } catch (_: RuntimeException) {
            // The provider runs in another process.
            false
        }
    }

    private companion object {
        /** SQLite accepts a longer list, but the whole text travels to another process. */
        const val MAX_IDS = 500
    }
}

/** The only way ReKeep moves a file: Android shows the files, and the user agrees or not. */
@RequiresApi(Build.VERSION_CODES.R)
internal fun trashRequest(resolver: ContentResolver, request: TrashStep.Asking): PendingIntent =
    MediaStore.createTrashRequest(
        resolver,
        request.items.map { ContentUris.withAppendedId(it.scope().collection(), it.id) },
        request.asked == Asked.TRASH,
    )

private fun MediaScope.collection(): Uri = when (kind) {
    it.rekeep.app.media.MediaKind.IMAGE -> MediaStore.Images.Media.getContentUri(volume)
    it.rekeep.app.media.MediaKind.VIDEO -> MediaStore.Video.Media.getContentUri(volume)
}
