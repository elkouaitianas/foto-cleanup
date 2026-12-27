package it.rekeep.app.video

import android.content.ContentUris
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import it.rekeep.app.categories.scope
import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.media.MediaReadException
import it.rekeep.app.media.MediaStoreSource
import java.io.FileDescriptor
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Opens the file only to read it. */
internal fun Context.openVideo(media: IndexedMedia): ParcelFileDescriptor {
    val uri = ContentUris.withAppendedId(MediaStore.Video.Media.getContentUri(media.volume), media.id)
    return contentResolver.openFileDescriptor(uri, "r") ?: throw FileNotFoundException()
}

internal class AndroidVideoSource(private val context: Context) : VideoSource {
    private val source = MediaStoreSource(context)

    override suspend fun read(media: IndexedMedia): VideoReading = withContext(Dispatchers.IO) {
        if (!isAsIndexed(media)) return@withContext VideoReading.Gone
        val info = try {
            context.openVideo(media).use { videoInfo(it.fileDescriptor, media.size) }
        } catch (_: IOException) {
            null
        } catch (_: RuntimeException) {
            // The provider and the parser run in other processes.
            null
        }
        // What was read has to belong to the video that the user chose.
        if (!isAsIndexed(media)) VideoReading.Gone else info?.let { VideoReading.Found(it) } ?: VideoReading.Unreadable
    }

    /** Not the generation, which changes also when the user makes the file a favourite. */
    private fun isAsIndexed(media: IndexedMedia): Boolean = try {
        val row = source.item(media.scope(), media.id)
        row != null && row.size == media.size && row.dateModified == media.dateModified
    } catch (_: MediaReadException) {
        false
    } catch (_: RuntimeException) {
        false
    }
}

/** Null when there are no images or no duration. */
internal fun videoInfo(file: FileDescriptor, bytes: Long?): VideoInfo? {
    val retriever = MediaMetadataRetriever()
    try {
        retriever.setDataSource(file)
        fun number(key: Int) = retriever.extractMetadata(key)?.toLongOrNull()?.takeIf { it > 0 }
        val duration = number(MediaMetadataRetriever.METADATA_KEY_DURATION) ?: return null
        val width = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toInt() ?: return null
        val height = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toInt() ?: return null
        val rotation = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toInt() ?: 0
        val turned = rotation % 180 != 0
        return VideoInfo(
            durationMs = duration,
            width = if (turned) height else width,
            height = if (turned) width else height,
            bytes = bytes?.takeIf { it > 0 },
            hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) != null,
            frameRate = frameRate(file),
            rotation = rotation,
        )
    } finally {
        retriever.release()
    }
}

private fun frameRate(file: FileDescriptor): Float? {
    val extractor = MediaExtractor()
    return try {
        extractor.setDataSource(file)
        (0 until extractor.trackCount).map(extractor::getTrackFormat)
            .firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
            ?.takeIf { it.containsKey(MediaFormat.KEY_FRAME_RATE) }
            ?.let {
                // An integer or a decimal number, depending on the format.
                try {
                    it.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat()
                } catch (_: ClassCastException) {
                    it.getFloat(MediaFormat.KEY_FRAME_RATE)
                }
            }?.takeIf { it > 0 }
    } catch (_: IOException) {
        // It only makes the estimate less precise.
        null
    } catch (_: RuntimeException) {
        null
    } finally {
        extractor.release()
    }
}
