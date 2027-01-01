package it.rekeep.app.categories

import android.content.ContentUris
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import it.rekeep.app.media.MediaKind
import it.rekeep.app.media.MediaScope
import it.rekeep.app.permissions.MediaPermissions
import java.io.FileNotFoundException
import java.io.InputStream

/** Read-only access to the bytes of one item. */
internal fun interface MediaContent {
    fun open(scope: MediaScope, id: Long): InputStream

    /** Whether the files are opened as they are. */
    val isWhole: Boolean get() = true
}

/**
 * From Android 10 the system blanks the location inside the files it opens for an app without
 * ACCESS_MEDIA_LOCATION. With it, opening fails unless the file is given as it is.
 */
internal class MediaStoreContent(context: Context) : MediaContent {
    private val app = context.applicationContext
    private val resolver = app.contentResolver

    override val isWhole get() = MediaPermissions.readsLocation(app)

    override fun open(scope: MediaScope, id: Long): InputStream {
        val collection = when (scope.kind) {
            MediaKind.IMAGE -> MediaStore.Images.Media.getContentUri(scope.volume)
            MediaKind.VIDEO -> MediaStore.Video.Media.getContentUri(scope.volume)
        }
        val item = ContentUris.withAppendedId(collection, id)
        val original = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && isWhole) {
            MediaStore.setRequireOriginal(item)
        } else {
            item
        }
        return resolver.openInputStream(original) ?: throw FileNotFoundException()
    }
}
