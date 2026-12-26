package it.rekeep.app.media

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Process
import android.provider.BaseColumns
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import android.provider.OpenableColumns
import it.rekeep.app.permissions.MediaAccess
import it.rekeep.app.permissions.MediaPermissions

class MediaStoreSource internal constructor(private val backend: MediaStoreBackend) :
    MediaSource, MediaSignalSource {
    constructor(context: Context) : this(AndroidMediaStoreBackend(context.applicationContext))

    override fun volumes(): Set<String> = protectAccess(backend::volumes)

    override fun snapshot(scope: MediaScope): MediaSnapshot = readCollection(scope) { coverage ->
        val version = backend.version(scope.volume)
        val generation = backend.generation(scope.volume)
        if (generation != null && (version == null || version != backend.version(scope.volume))) {
            throw MediaReadException.SnapshotChanged()
        }
        MediaSnapshot(version, generation, coverage)
    }

    override fun page(
        scope: MediaScope,
        afterId: Long,
        limit: Int,
        changedSince: Long?,
    ): List<MediaRow> {
        require(afterId >= -1)
        require(limit > 0)
        require(changedSince == null || changedSince >= 0)
        return readCollection(scope) {
            backend.page(scope, afterId, limit, changedSince).withCursor { it.rows(afterId, limit) }
        }
    }

    override fun item(scope: MediaScope, id: Long): MediaRow? = readCollection(scope) {
        backend.item(scope, id).withCursor { it.rows(id - 1, 1) }.firstOrNull()?.takeIf { it.id == id }
    }

    private fun Cursor.rows(afterId: Long, limit: Int): List<MediaRow> {
        val idColumn = getColumnIndex(BaseColumns._ID)
        val sizeColumn = getColumnIndex(MediaColumns.SIZE)
        val dateColumn = getColumnIndex(MediaColumns.DATE_MODIFIED)
        val generationColumn = getColumnIndex(MediaColumns.GENERATION_MODIFIED)
        return buildList {
            var previousId = afterId
            while (size < limit && moveToNext()) {
                val id = optionalLong(idColumn) ?: throw MediaReadException.InvalidRow()
                if (id <= previousId) throw MediaReadException.InvalidRow()
                add(MediaRow(id, optionalLong(sizeColumn), optionalLong(dateColumn), optionalLong(generationColumn)))
                previousId = id
            }
        }
    }

    override fun signals(scope: MediaScope, afterId: Long, limit: Int): List<Pair<Long, MediaSignals>> {
        require(afterId >= -1)
        require(limit > 0)
        return readCollection(scope) {
            backend.signals(scope, afterId, limit).withCursor { cursor ->
                val idColumn = cursor.getColumnIndex(BaseColumns._ID)
                val folderColumn = cursor.getColumnIndex(MediaColumns.RELATIVE_PATH)
                @Suppress("DEPRECATION")
                val pathColumn = cursor.getColumnIndex(MediaColumns.DATA)
                val nameColumn = cursor.getColumnIndex(MediaColumns.DISPLAY_NAME)
                val ownerColumn = cursor.getColumnIndex(MediaColumns.OWNER_PACKAGE_NAME)
                buildList {
                    var previousId = afterId
                    while (size < limit && cursor.moveToNext()) {
                        val id = cursor.optionalLong(idColumn) ?: throw MediaReadException.InvalidRow()
                        if (id <= previousId) throw MediaReadException.InvalidRow()
                        val folder = cursor.optionalString(folderColumn)
                            ?: cursor.optionalString(pathColumn)?.substringBeforeLast('/', "")
                        add(id to MediaSignals(
                            folder, cursor.optionalString(nameColumn), cursor.optionalString(ownerColumn),
                        ))
                        previousId = id
                    }
                }
            }
        }
    }

    override fun count(scope: MediaScope): Long = readCollection(scope) {
        backend.count(scope).withCursor { it.count.toLong() }
    }

    override fun readGrantedUri(uri: Uri): GrantedMedia? {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT)
        return protectAccess { readUri(uri) }
    }

    private fun readUri(uri: Uri): GrantedMedia? {
        if (!backend.hasUriGrant(uri)) throw MediaReadException.AccessChanged()
        val media = backend.grantedUri(uri).withCursor { cursor ->
            if (!cursor.moveToFirst()) null else {
                val size = cursor.optionalLong(cursor.getColumnIndex(OpenableColumns.SIZE))
                GrantedMedia(uri, backend.mimeType(uri), size)
            }
        }
        if (!backend.hasUriGrant(uri)) throw MediaReadException.AccessChanged()
        return media
    }

    private fun <T> readCollection(scope: MediaScope, read: (MediaCoverage) -> T): T = protectAccess {
        checkVolume(scope.volume)
        val before = coverage(scope.kind)
        val result = try {
            read(before)
        } catch (failure: IllegalArgumentException) {
            if (scope.volume !in backend.volumes()) throw MediaReadException.VolumeUnavailable(failure)
            throw failure
        } catch (failure: MediaReadException.CursorUnavailable) {
            checkVolume(scope.volume)
            if (coverage(scope.kind) != before) throw MediaReadException.AccessChanged()
            throw failure
        }
        checkVolume(scope.volume)
        if (coverage(scope.kind) != before) throw MediaReadException.AccessChanged()
        result
    }

    private fun checkVolume(volume: String) {
        if (volume !in backend.volumes()) throw MediaReadException.VolumeUnavailable()
    }

    private fun coverage(kind: MediaKind): MediaCoverage {
        val access = backend.access()
        val full = when (kind) {
            MediaKind.IMAGE -> access.photos
            MediaKind.VIDEO -> access.videos
        }
        return when {
            full -> MediaCoverage.FULL
            access.selected -> MediaCoverage.SELECTED
            else -> throw MediaReadException.AccessChanged()
        }
    }

    /** The provider runs in another process and can fail in many ways, for example before it attaches a volume. */
    private inline fun <T> protectAccess(operation: () -> T): T = try {
        operation()
    } catch (failure: SecurityException) {
        throw MediaReadException.AccessChanged(failure)
    } catch (failure: RuntimeException) {
        throw MediaReadException.ProviderFailed(failure)
    }

    private inline fun <T> Cursor?.withCursor(block: (Cursor) -> T): T =
        (this ?: throw MediaReadException.CursorUnavailable()).use(block)

    private fun Cursor.optionalLong(column: Int): Long? =
        if (column < 0 || isNull(column)) null else getLong(column)

    private fun Cursor.optionalString(column: Int): String? =
        if (column < 0 || isNull(column)) null else getString(column)
}

internal interface MediaStoreBackend {
    fun volumes(): Set<String>
    fun access(): MediaAccess
    fun version(volume: String): String?
    fun generation(volume: String): Long?
    fun page(scope: MediaScope, afterId: Long, limit: Int, changedSince: Long?): Cursor?
    fun item(scope: MediaScope, id: Long): Cursor?
    fun signals(scope: MediaScope, afterId: Long, limit: Int): Cursor?
    fun count(scope: MediaScope): Cursor?
    fun hasUriGrant(uri: Uri): Boolean
    fun grantedUri(uri: Uri): Cursor?
    fun mimeType(uri: Uri): String?
}

private class AndroidMediaStoreBackend(private val context: Context) : MediaStoreBackend {
    private val resolver: ContentResolver get() = context.contentResolver

    override fun volumes(): Set<String> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return MediaStore.getExternalVolumeNames(context)
        }
        return when (Environment.getExternalStorageState()) {
            Environment.MEDIA_MOUNTED, Environment.MEDIA_MOUNTED_READ_ONLY -> setOf("external")
            else -> emptySet()
        }
    }

    override fun access(): MediaAccess = MediaPermissions.read(context)

    override fun version(volume: String): String? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        MediaStore.getVersion(context, volume)
    } else {
        null
    }

    override fun generation(volume: String): Long? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        MediaStore.getGeneration(context, volume)
    } else {
        null
    }

    override fun page(scope: MediaScope, afterId: Long, limit: Int, changedSince: Long?): Cursor? {
        val projection = arrayOf(BaseColumns._ID, MediaColumns.SIZE, MediaColumns.DATE_MODIFIED)
        val selection = "${BaseColumns._ID} > ?"
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            require(changedSince == null) { "MediaStore generations require Android 11" }
            // Older providers support an ordered cursor with an ID predicate. The caller
            // reads at most one page and closes the cursor.
            return resolver.query(collection(scope), projection, selection, arrayOf(afterId.toString()), SORT)
        }

        val args = Bundle().apply {
            putString(
                ContentResolver.QUERY_ARG_SQL_SELECTION,
                if (changedSince == null) selection else "$selection AND ${MediaColumns.GENERATION_MODIFIED} > ?",
            )
            putStringArray(
                ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
                if (changedSince == null) arrayOf(afterId.toString())
                else arrayOf(afterId.toString(), changedSince.toString()),
            )
            putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(BaseColumns._ID))
            putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, ContentResolver.QUERY_SORT_DIRECTION_ASCENDING)
            putInt(ContentResolver.QUERY_ARG_LIMIT, limit)
        }
        return resolver.query(collection(scope), projection + MediaColumns.GENERATION_MODIFIED, args, null)
    }

    /** Asks for one ID, because before Android 11 a page query goes through all the following items. */
    override fun item(scope: MediaScope, id: Long): Cursor? {
        val projection = arrayOf(BaseColumns._ID, MediaColumns.SIZE, MediaColumns.DATE_MODIFIED)
        return resolver.query(
            collection(scope),
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) projection
            else projection + MediaColumns.GENERATION_MODIFIED,
            "${BaseColumns._ID} = ?", arrayOf(id.toString()), null,
        )
    }

    /** Android 10 replaces the path with a folder, and adds the app that saved the item. */
    override fun signals(scope: MediaScope, afterId: Long, limit: Int): Cursor? {
        val selection = "${BaseColumns._ID} > ?"
        val arguments = arrayOf(afterId.toString())
        @Suppress("DEPRECATION")
        val projection = arrayOf(BaseColumns._ID, MediaColumns.DISPLAY_NAME) +
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) arrayOf(MediaColumns.DATA)
            else arrayOf(MediaColumns.RELATIVE_PATH, MediaColumns.OWNER_PACKAGE_NAME)
        // As in page().
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return resolver.query(collection(scope), projection, selection, arguments, SORT)
        }
        val args = Bundle().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arguments)
            putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(BaseColumns._ID))
            putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, ContentResolver.QUERY_SORT_DIRECTION_ASCENDING)
            putInt(ContentResolver.QUERY_ARG_LIMIT, limit)
        }
        return resolver.query(collection(scope), projection, args, null)
    }

    override fun count(scope: MediaScope): Cursor? =
        resolver.query(collection(scope), arrayOf(BaseColumns._ID), null, null, null)

    override fun hasUriGrant(uri: Uri): Boolean =
        context.checkUriPermission(
            uri,
            Process.myPid(),
            Process.myUid(),
            Intent.FLAG_GRANT_READ_URI_PERMISSION,
        ) == PackageManager.PERMISSION_GRANTED

    override fun grantedUri(uri: Uri): Cursor? =
        resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)

    override fun mimeType(uri: Uri): String? = resolver.getType(uri)

    private fun collection(scope: MediaScope): Uri = when (scope.kind) {
        MediaKind.IMAGE -> MediaStore.Images.Media.getContentUri(scope.volume)
        MediaKind.VIDEO -> MediaStore.Video.Media.getContentUri(scope.volume)
    }

    private companion object {
        const val SORT = "${BaseColumns._ID} ASC"
    }
}
