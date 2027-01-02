package it.rekeep.app.similarity

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import androidx.annotation.RequiresApi
import it.rekeep.app.categories.mediaUri
import it.rekeep.app.media.MediaScope
import it.rekeep.app.permissions.MediaPermissions
import java.io.FileNotFoundException
import java.io.IOException
import kotlin.math.max
import kotlin.math.min

/** A small version of a photo, turned as the user sees it. */
internal class Pixels(val argb: IntArray, val width: Int, val height: Int)

/** Read-only. Can fail with any exception, as the provider runs in another process. */
internal fun interface PhotoPixels {
    fun read(scope: MediaScope, id: Long): Pixels

    /** Whether the files are opened as they are. */
    val isWhole: Boolean get() = true
}

/**
 * Decodes the photo itself. The small image of the gallery can come from inside the file, where some editors leave
 * the one of the photo before the changes.
 */
internal class MediaStorePhotos(context: Context) : PhotoPixels {
    private val app = context.applicationContext
    private val resolver = app.contentResolver

    override val isWhole get() = MediaPermissions.readsLocation(app)

    override fun read(scope: MediaScope, id: Long) = read(mediaUri(scope, id, isWhole))

    fun read(uri: Uri): Pixels {
        val bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) decode(uri) else decodeBeforeAndroid9(uri)
        try {
            val argb = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(argb, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            return Pixels(argb, bitmap.width, bitmap.height)
        } finally {
            bitmap.recycle()
        }
    }

    /** Also turns the photo as its file says. */
    @RequiresApi(Build.VERSION_CODES.P)
    private fun decode(uri: Uri): Bitmap =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetSampleSize(sample(info.size.width, info.size.height))
        }

    private fun decodeBeforeAndroid9(uri: Uri): Bitmap {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open(uri).use { BitmapFactory.decodeStream(it, null, options) }
        if (options.outWidth <= 0 || options.outHeight <= 0) throw IOException("Not an image")
        options.inJustDecodeBounds = false
        options.inSampleSize = sample(options.outWidth, options.outHeight)
        val bitmap = open(uri).use { BitmapFactory.decodeStream(it, null, options) } ?: throw IOException("Not an image")
        val turn = turn(uri) ?: return bitmap
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, turn, true).also { bitmap.recycle() }
    }

    private fun open(uri: Uri) = resolver.openInputStream(uri) ?: throw FileNotFoundException()

    private fun turn(uri: Uri): Matrix? {
        val orientation = try {
            open(uri).use { ExifInterface(it) }
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (_: IOException) {
            // Not every format has it.
            return null
        }
        val (degrees, mirrored) = when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> 0f to true
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f to false
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> 180f to true
            ExifInterface.ORIENTATION_TRANSPOSE -> 270f to true
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f to false
            ExifInterface.ORIENTATION_TRANSVERSE -> 90f to true
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f to false
            else -> return null
        }
        return Matrix().apply {
            if (mirrored) postScale(-1f, 1f)
            postRotate(degrees)
        }
    }

    private companion object {
        /** More than the fingerprint needs, because each step of the reduction is rough. */
        const val SHORT_SIDE = 128

        /** For very long photos, which would take too much memory. */
        const val LONG_SIDE = 2_048

        fun sample(width: Int, height: Int) =
            maxOf(1, min(width, height) / SHORT_SIDE, (max(width, height) + LONG_SIDE - 1) / LONG_SIDE)
    }
}
