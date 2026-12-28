package it.rekeep.app.video

import android.content.ContentUris
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.Build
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
        val images = images(file)
        return VideoInfo(
            durationMs = duration,
            width = if (turned) height else width,
            height = if (turned) width else height,
            bytes = bytes?.takeIf { it > 0 },
            hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) != null,
            frameRate = images?.frameRate,
            rotation = rotation,
            lastImageMs = images?.lastMs,
            format = images?.format,
            copiesImages = images?.areCopied == true,
            sound = images?.sound,
        )
    } finally {
        retriever.release()
    }
}

private const val MOST_SAMPLES = 2_000

private class Images(
    val frameRate: Float?, val lastMs: Long?, val format: String?, val areCopied: Boolean, val sound: LongRange?,
)

/** Null when Android cannot tell. The estimate and the preview of the end are then less precise. */
private fun images(file: FileDescriptor): Images? {
    val extractor = MediaExtractor()
    return try {
        extractor.setDataSource(file)
        fun track(kind: String) = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith(kind) == true
        }
        val track = track("video/") ?: return null
        val format = extractor.getTrackFormat(track)
        val last = extractor.lastMs(track)
        extractor.unselectTrack(track)
        Images(
            format.frameRate(), last, format.getString(MediaFormat.KEY_MIME), format.canBeCopied(),
            track("audio/")?.let { extractor.rangeMs(it) },
        )
    } catch (_: IOException) {
        null
    } catch (_: RuntimeException) {
        null
    } finally {
        extractor.release()
    }
}

/** An integer or a decimal number, depending on the format. */
private fun MediaFormat.frameRate(): Float? {
    if (!containsKey(MediaFormat.KEY_FRAME_RATE)) return null
    return try {
        getInteger(MediaFormat.KEY_FRAME_RATE).toFloat()
    } catch (_: ClassCastException) {
        getFloat(MediaFormat.KEY_FRAME_RATE)
    }.takeIf { it > 0 }
}

/** Whether Media3 puts these images in a new MP4 without encoding them again. */
private fun MediaFormat.canBeCopied(): Boolean {
    val known = when (getString(MediaFormat.KEY_MIME)) {
        MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC,
        MediaFormat.MIMETYPE_VIDEO_MPEG4, MediaFormat.MIMETYPE_VIDEO_H263 -> true
        "video/av01" -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        else -> false
    }
    fun side(key: String) = if (containsKey(key)) getInteger(key) else 1
    return known && side("sar-width") == side("sar-height")
}

private fun MediaExtractor.rangeMs(track: Int): LongRange? {
    selectTrack(track)
    seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
    val first = sampleTime.takeIf { it >= 0 } ?: return null
    return lastMs(track)?.let { first / 1_000..it }
}

/** Reads only the last times, because images are not always in order. Gives up when they are too many. */
private fun MediaExtractor.lastMs(track: Int): Long? {
    val format = getTrackFormat(track)
    if (!format.containsKey(MediaFormat.KEY_DURATION)) return null
    selectTrack(track)
    seekTo(format.getLong(MediaFormat.KEY_DURATION), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
    var last = -1L
    var samples = 0
    while (sampleTime >= 0) {
        if (++samples > MOST_SAMPLES) return null
        last = maxOf(last, sampleTime)
        if (!advance()) break
    }
    return (last / 1_000).takeIf { last >= 0 }
}
