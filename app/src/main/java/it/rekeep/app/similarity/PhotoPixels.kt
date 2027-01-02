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

/**
 * The mean of blocks of [step] x [step] pixels, or a little more, on white where the photo is transparent. Writing
 * would change with the size of the file if one pixel every [step] were taken. [read] gives some rows at a time,
 * because a whole photo takes a lot of memory.
 */
internal fun meanOfBlocks(
    width: Int, height: Int, step: Int, read: (into: IntArray, row: Int, rows: Int) -> Unit,
): Pixels {
    val columns = maxOf(1, width / step)
    val rows = maxOf(1, height / step)
    val argb = IntArray(columns * rows)
    val band = IntArray(width * ((height + rows - 1) / rows))
    for (row in 0 until rows) {
        val top = (row.toLong() * height / rows).toInt()
        val bottom = ((row + 1L) * height / rows).toInt()
        read(band, top, bottom - top)
        for (column in 0 until columns) {
            val left = (column.toLong() * width / columns).toInt()
            val right = ((column + 1L) * width / columns).toInt()
            var red = 0L
            var green = 0L
            var blue = 0L
            for (y in 0 until bottom - top) for (x in left until right) {
                val pixel = band[y * width + x]
                val alpha = pixel ushr 24
                val white = 255 * (255 - alpha)
                red += (pixel ushr 16 and 0xFF) * alpha + white
                green += (pixel ushr 8 and 0xFF) * alpha + white
                blue += (pixel and 0xFF) * alpha + white
            }
            val all = 255L * (bottom - top) * (right - left)
            fun mean(sum: Long) = ((sum + all / 2) / all).toInt()
            argb[row * columns + column] = 0xFF shl 24 or (mean(red) shl 16) or (mean(green) shl 8) or mean(blue)
        }
    }
    return Pixels(argb, columns, rows)
}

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

    fun read(uri: Uri): Pixels =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) reduced(decode(uri)) else readBeforeAndroid9(uri)

    private fun reduced(bitmap: Bitmap): Pixels {
        try {
            val width = bitmap.width
            val height = bitmap.height
            var step = max(1, min(width, height) / SHORT_SIDE)
            while (width.toLong() / step * (height / step) > MOST_REDUCED_PIXELS) step++
            return meanOfBlocks(width, height, step) { into, row, rows -> bitmap.getPixels(into, 0, width, 0, row, width, rows) }
        } finally {
            bitmap.recycle()
        }
    }

    /** Also turns the photo as its file says. */
    @RequiresApi(Build.VERSION_CODES.P)
    private fun decode(uri: Uri): Bitmap =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetSampleSize(sample(info.size.width, info.size.height, info.mimeType))
        }

    private fun readBeforeAndroid9(uri: Uri): Pixels {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open(uri).use { BitmapFactory.decodeStream(it, null, options) }
        if (options.outWidth <= 0 || options.outHeight <= 0) throw IOException("Not an image")
        options.inJustDecodeBounds = false
        options.inSampleSize = sample(options.outWidth, options.outHeight, options.outMimeType)
        val bitmap = open(uri).use { BitmapFactory.decodeStream(it, null, options) } ?: throw IOException("Not an image")
        val pixels = reduced(bitmap)
        val turn = turn(uri) ?: return pixels
        val small = Bitmap.createBitmap(pixels.argb, pixels.width, pixels.height, Bitmap.Config.ARGB_8888)
        return reduced(Bitmap.createBitmap(small, 0, 0, small.width, small.height, turn, true))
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
        /** Twice what the fingerprint needs to find writing. Less than twice this is left as it is. */
        const val SHORT_SIDE = 320

        /** For very long photos. */
        const val MOST_REDUCED_PIXELS = 1_000_000

        /** For the other formats, which are read whole: 12 megapixels take 50 MB. */
        const val MOST_DECODED_PIXELS = 12_500_000

        /** Up to this the decoder of JPEG files makes the mean. */
        const val LARGEST_JPEG_SAMPLE = 8

        /**
         * A power of two. With the other formats Android takes one pixel every so many instead of their mean: so it is
         * left for the photos that would take too much memory.
         */
        fun sample(width: Int, height: Int, type: String?): Int {
            var sample = 1
            while (
                width.toLong() / sample * (height / sample) > MOST_DECODED_PIXELS ||
                type == "image/jpeg" && sample < LARGEST_JPEG_SAMPLE && min(width, height) / (2 * sample) >= SHORT_SIDE
            ) sample *= 2
            return sample
        }
    }
}
