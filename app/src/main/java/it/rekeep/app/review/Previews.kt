package it.rekeep.app.review

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.index.MediaKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlin.math.max

/** Small images of the items. They stay in memory only, and null means that there is none to show. */
internal class Previews(context: Context) {
    private val app = context.applicationContext
    private val resolver = app.contentResolver
    private val turns = Semaphore(PARALLEL)
    private val cache = object : LruCache<Pair<IndexedMedia, Int>, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 8 / 1024).toInt(),
    ) {
        override fun sizeOf(key: Pair<IndexedMedia, Int>, value: Bitmap) = value.byteCount / 1024
    }

    suspend fun load(media: IndexedMedia, pixels: Int): Bitmap? {
        cache[media to pixels]?.let { return it }
        return turns.withPermit {
            val signal = CancellationSignal()
            try {
                coroutineScope {
                    // Ends with the caller, while the reading may still run.
                    val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            awaitCancellation()
                        } finally {
                            signal.cancel()
                        }
                    }
                    try {
                        runInterruptible(Dispatchers.IO) { read(media, pixels, signal) }
                    } finally {
                        watcher.cancel()
                    }
                }?.also { cache.put(media to pixels, it) }
            } catch (stop: CancellationException) {
                throw stop
            } catch (_: Exception) {
                // Damaged, removed, or no longer visible to the app.
                null
            } catch (_: OutOfMemoryError) {
                null
            }
        }
    }

    private fun read(media: IndexedMedia, pixels: Int, signal: CancellationSignal): Bitmap? {
        val collection = when (media.kind) {
            MediaKind.IMAGE -> MediaStore.Images.Media.getContentUri(media.volume)
            MediaKind.VIDEO -> MediaStore.Video.Media.getContentUri(media.volume)
        }
        val uri = ContentUris.withAppendedId(collection, media.id)
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> resolver.loadThumbnail(uri, Size(pixels, pixels), signal)
            media.kind == MediaKind.IMAGE -> photo(uri, pixels)
            else -> video(uri, pixels)
        }
    }

    private fun photo(uri: Uri, pixels: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val options = BitmapFactory.Options().apply {
            inSampleSize = max(1, Integer.highestOneBit(max(bounds.outWidth, bounds.outHeight) / pixels))
        }
        val bitmap = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null
        val degrees = when (orientation(uri)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> return bitmap
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, Matrix().apply { postRotate(degrees) }, true)
    }

    private fun orientation(uri: Uri): Int = try {
        resolver.openInputStream(uri)?.use {
            ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } ?: ExifInterface.ORIENTATION_NORMAL
    } catch (_: Exception) {
        ExifInterface.ORIENTATION_NORMAL
    }

    private fun video(uri: Uri, pixels: Int): Bitmap? {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(app, uri)
            val frame = retriever.frameAtTime ?: return null
            val scale = pixels.toFloat() / max(frame.width, frame.height)
            if (scale >= 1) return frame
            return Bitmap.createScaledBitmap(
                frame, max(1, (frame.width * scale).toInt()), max(1, (frame.height * scale).toInt()), true,
            )
        } finally {
            retriever.release()
        }
    }

    private companion object {
        const val PARALLEL = 4
    }
}
