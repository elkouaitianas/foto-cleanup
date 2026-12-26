package it.rekeep.app.categories

import android.content.ContentUris
import android.content.Context
import android.provider.MediaStore
import it.rekeep.app.media.MediaKind
import it.rekeep.app.media.MediaScope
import java.io.FileNotFoundException
import java.io.InputStream

/** Read-only access to the bytes of one item. */
internal fun interface MediaContent {
    fun open(scope: MediaScope, id: Long): InputStream
}

/**
 * From Android 10 the system blanks the location inside the files it opens for an app without
 * ACCESS_MEDIA_LOCATION. Two files that differ only there look identical to ReKeep.
 */
internal class MediaStoreContent(context: Context) : MediaContent {
    private val resolver = context.applicationContext.contentResolver

    override fun open(scope: MediaScope, id: Long): InputStream {
        val collection = when (scope.kind) {
            MediaKind.IMAGE -> MediaStore.Images.Media.getContentUri(scope.volume)
            MediaKind.VIDEO -> MediaStore.Video.Media.getContentUri(scope.volume)
        }
        return resolver.openInputStream(ContentUris.withAppendedId(collection, id)) ?: throw FileNotFoundException()
    }
}
