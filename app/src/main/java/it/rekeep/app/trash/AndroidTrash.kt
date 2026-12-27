package it.rekeep.app.trash

import android.app.PendingIntent
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import androidx.annotation.RequiresApi
import it.rekeep.app.categories.DuplicateFinder
import it.rekeep.app.categories.MediaStoreContent
import it.rekeep.app.categories.scope
import it.rekeep.app.index.IndexDao
import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.index.ReKeepIndexDatabase
import it.rekeep.app.media.MediaCoverage
import it.rekeep.app.media.MediaKind
import it.rekeep.app.media.MediaReadException
import it.rekeep.app.media.MediaScope
import it.rekeep.app.media.MediaStoreSource
import it.rekeep.app.permissions.MediaPermissions
import it.rekeep.app.review.MediaKey
import it.rekeep.app.review.key
import it.rekeep.app.work.ScanAccess
import it.rekeep.app.work.coverage
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class AndroidTrashSource(private val context: Context) : TrashSource {
    private val resolver = context.contentResolver
    private val media = MediaStoreSource(context)
    private val content = MediaStoreContent(context)
    private val access = ScanAccess(context)

    override val supported get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    override fun now() = SystemClock.elapsedRealtime()

    override fun readsLocation() = MediaPermissions.readsLocation(context)

    override suspend fun copiesOf(items: List<IndexedMedia>, onProgress: suspend (done: Int, total: Int) -> Unit) =
        withFinder { copiesOf(items, onProgress) }

    override suspend fun changedSince(items: List<IndexedMedia>) = withFinder { changedSince(items) }

    private suspend fun <T> withFinder(read: suspend DuplicateFinder.() -> T): T =
        withIndex { DuplicateFinder(media, content, it, access::grants).read() }

    private suspend fun <T> withIndex(read: suspend (IndexDao) -> T): T = withContext(Dispatchers.IO) {
        val database = ReKeepIndexDatabase.open(context)
        try {
            read(database.indexDao())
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
                        val now = found[item.id]
                        item.key to when {
                            now == null -> absent
                            now.place == Place.BIN && now.size != item.size -> Place.BIN_CHANGED
                            else -> now.place
                        }
                    }
                }
            }
        }.toMap()
    }

    override suspend fun withCopyInBin(items: List<IndexedMedia>): Set<MediaKey> = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || items.isEmpty()) return@withContext emptySet()
        val bin = binned(items.mapNotNullTo(mutableSetOf()) { it.size })
        items.filter { item ->
            // What cannot be compared can be a copy.
            bin[item.size].orEmpty().any { (scope, id) -> sameContent(item.scope(), item.id, scope, id) != false }
        }.mapTo(mutableSetOf()) { it.key }
    }

    override suspend fun copyOf(binned: IndexedMedia): IndexedMedia? = withIndex { dao ->
        val size = binned.size ?: return@withIndex null
        dao.ofSize(media.volumes(), size).firstOrNull { item ->
            isAsIndexed(item) && sameContent(item.scope(), item.id, binned.scope(), binned.id) == true && isAsIndexed(item)
        }
    }

    /** Everything of these sizes in the bin of the system, whoever moved it. */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun binned(sizes: Set<Long>): Map<Long, List<Pair<MediaScope, Long>>> {
        val scopes = media.volumes().flatMap { volume -> MediaKind.entries.map { MediaScope(volume, it) } }
        val found = mutableMapOf<Long, MutableList<Pair<MediaScope, Long>>>()
        for (scope in scopes) for (some in sizes.chunked(MAX_IDS)) {
            val query = Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaColumns.SIZE} IN (${some.joinToString()})")
                putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_ONLY)
            }
            val rows = resolver.query(scope.collection(), arrayOf(MediaColumns._ID, MediaColumns.SIZE), query, null)
                ?: throw MediaReadException.CursorUnavailable()
            rows.use { while (it.moveToNext()) found.getOrPut(it.getLong(1)) { mutableListOf() } += scope to it.getLong(0) }
        }
        return found
    }

    /** Null when one of them cannot be read. */
    private suspend fun sameContent(scope: MediaScope, id: Long, other: MediaScope, otherId: Long): Boolean? = try {
        content.open(scope, id).use { a -> content.open(other, otherId).use { b -> sameBytes(a, b) } }
    } catch (stop: CancellationException) {
        throw stop
    } catch (_: IOException) {
        null
    } catch (_: RuntimeException) {
        // The provider runs in another process.
        null
    }

    /** Size and place of each file, also of those in the bin. */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun find(scope: MediaScope, ids: List<Long>): Map<Long, Found> {
        val query = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaColumns._ID} IN (${ids.joinToString()})")
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
        }
        val columns = arrayOf(MediaColumns._ID, MediaColumns.SIZE, MediaColumns.IS_TRASHED, MediaColumns.DATE_MODIFIED)
        val rows = resolver.query(scope.collection(), columns, query, null) ?: throw MediaReadException.CursorUnavailable()
        return rows.use {
            buildMap {
                while (it.moveToNext()) {
                    val size = if (it.isNull(1)) null else it.getLong(1)
                    val modified = if (it.isNull(3)) null else it.getLong(3)
                    put(it.getLong(0), Found(size, modified, if (it.getInt(2) == 1) Place.BIN else Place.SHOWN))
                }
            }
        }
    }

    override suspend fun opens(media: IndexedMedia): Boolean = withContext(Dispatchers.IO) {
        try {
            isAsIndexed(media) && content.open(media.scope(), media.id).use { it.read() >= 0 }
        } catch (_: IOException) {
            false
        } catch (_: MediaReadException) {
            false
        } catch (_: RuntimeException) {
            // The provider runs in another process.
            false
        }
    }

    override suspend fun intact(items: List<IndexedMedia>): Set<MediaKey> = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return@withContext emptySet()
        val mounted = media.volumes()
        items.groupBy { it.scope() }.filterKeys { it.volume in mounted }.flatMap { (scope, own) ->
            own.chunked(MAX_IDS).flatMap { some ->
                val found = find(scope, some.map { it.id })
                some.filter { item ->
                    found[item.id]?.let { it.place == Place.SHOWN && it.size == item.size && it.modified == item.dateModified } == true
                }
            }
        }.mapTo(mutableSetOf()) { it.key }
    }

    /** Not the generation, which changes also when the user makes the file a favourite. */
    private fun isAsIndexed(item: IndexedMedia): Boolean {
        val row = media.item(item.scope(), item.id)
        return row != null && row.size == item.size && row.dateModified == item.dateModified
    }

    private class Found(val size: Long?, val modified: Long?, val place: Place)

    private companion object {
        /** SQLite accepts a longer list, but the whole text travels to another process. */
        const val MAX_IDS = 500
    }
}

/** Reads both to the end or to the first difference. */
internal suspend fun sameBytes(first: InputStream, second: InputStream): Boolean {
    val left = ByteArray(BLOCK_SIZE)
    val right = ByteArray(BLOCK_SIZE)
    while (true) {
        currentCoroutineContext().ensureActive()
        val count = first.fill(left)
        if (second.fill(right) != count || ByteBuffer.wrap(left, 0, count) != ByteBuffer.wrap(right, 0, count)) return false
        if (count < BLOCK_SIZE) return true
    }
}

/** Fills the block unless the file ends first, because a stream can return less than asked. */
private fun InputStream.fill(block: ByteArray): Int {
    var count = 0
    while (count < block.size) {
        val read = read(block, count, block.size - count)
        if (read < 0) break
        count += read
    }
    return count
}

private const val BLOCK_SIZE = 64 * 1024

/** The only way ReKeep moves a file: Android shows the files, and the user agrees or not. */
@RequiresApi(Build.VERSION_CODES.R)
internal fun trashRequest(resolver: ContentResolver, request: TrashStep.Asking): PendingIntent =
    MediaStore.createTrashRequest(
        resolver,
        request.items.map { ContentUris.withAppendedId(it.scope().collection(), it.id) },
        request.asked == Asked.TRASH,
    )

private fun MediaScope.collection(): Uri = when (kind) {
    MediaKind.IMAGE -> MediaStore.Images.Media.getContentUri(volume)
    MediaKind.VIDEO -> MediaStore.Video.Media.getContentUri(volume)
}
