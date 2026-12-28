package it.rekeep.app.video

import android.content.ContentUris
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.MediaExtractorCompat
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.transformer.DefaultMuxer
import it.rekeep.app.categories.scope
import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.media.MediaReadException
import it.rekeep.app.media.MediaStoreSource
import java.io.FileDescriptor
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
            context.openVideo(media).use { context.videoInfo(it.fileDescriptor, media.size) }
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
internal fun Context.videoInfo(file: FileDescriptor, bytes: Long?): VideoInfo? {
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
        val saved = whatIsSaved(file)
        return VideoInfo(
            durationMs = duration,
            width = if (turned) height else width,
            height = if (turned) width else height,
            bytes = bytes?.takeIf { it > 0 },
            hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) != null,
            frameRate = images?.frameRate,
            rotation = rotation,
            lastImageMs = images?.lastMs,
            format = saved?.format ?: images?.format?.sampleMimeType,
            // Media3 saves some files that its own reader of formats cannot describe.
            copiesImages = saved?.copiesImages ?: (images != null && images.format.isCopied()),
            images = saved?.images,
        )
    } finally {
        retriever.release()
    }
}

private const val MOST_SAMPLES = 2_000

@OptIn(UnstableApi::class)
private class Images(val frameRate: Float?, val lastMs: Long?, val format: Format)

/** Null when Android cannot tell. The estimate and the preview of the end are then less precise. */
@OptIn(UnstableApi::class)
private fun images(file: FileDescriptor): Images? {
    val extractor = MediaExtractor()
    return try {
        extractor.setDataSource(file)
        val track = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
        } ?: return null
        val format = extractor.getTrackFormat(track)
        Images(format.frameRate(), extractor.lastImageMs(track, format), MediaFormatUtil.createFormatFromMediaFormat(format))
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

/** Reads only the times of the last images, which are not always in order. Gives up when they are too many. */
private fun MediaExtractor.lastImageMs(track: Int, format: MediaFormat): Long? {
    if (!format.containsKey(MediaFormat.KEY_DURATION)) return null
    selectTrack(track)
    seekTo(format.getLong(MediaFormat.KEY_DURATION), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
    var last = -1L
    var images = 0
    while (sampleTime >= 0) {
        if (++images > MOST_SAMPLES) return null
        last = maxOf(last, sampleTime)
        if (!advance()) break
    }
    return (last / 1_000).takeIf { last >= 0 }
}

private class Saved(val format: String?, val copiesImages: Boolean, val images: LongRange?)

/**
 * What a new file can take, read as Media3 does when it saves. Android up to version 10 does not tell the shape of the
 * pixels, and reads other times when a track begins late. Null when Media3 cannot describe the file.
 */
@OptIn(UnstableApi::class)
private fun Context.whatIsSaved(file: FileDescriptor): Saved? {
    val extractor = MediaExtractorCompat(this)
    return try {
        extractor.setDataSource(file)
        val formats = (0 until extractor.trackCount).map { extractor.getTrackFormat(it) }
        val end = formats.maxOf { if (it.containsKey(MediaFormat.KEY_DURATION)) it.getLong(MediaFormat.KEY_DURATION) else 0 }
        val track = formats.indexOfFirst { it.isA("video/") }.takeIf { it >= 0 } ?: return null
        val format = MediaFormatUtil.createFormatFromMediaFormat(formats[track])
        // Dolby Vision often has images that are also ordinary H.265.
        val alternative = MediaCodecUtil.getAlternativeCodecMimeType(format)
        Saved(
            format = alternative ?: format.sampleMimeType,
            copiesImages = format.isCopied(),
            images = extractor.rangeMs(track, end),
        )
    } catch (_: IOException) {
        null
    } catch (_: RuntimeException) {
        null
    } finally {
        extractor.release()
    }
}

private fun MediaFormat.isA(kind: String) = getString(MediaFormat.KEY_MIME)?.startsWith(kind) == true

/** Whether Media3 puts these images in a new file without encoding them again. The conditions are its own. */
@OptIn(UnstableApi::class)
private fun Format.isCopied(): Boolean {
    val taken = DefaultMuxer.Factory().getSupportedSampleMimeTypes(C.TRACK_TYPE_VIDEO)
    return (sampleMimeType in taken || MediaCodecUtil.getAlternativeCodecMimeType(this) in taken) && pixelWidthHeightRatio == 1f
}

private const val LEAST_SOUND_US = 100_000L

/**
 * Reads the part until it finds some sound. Without any, Media3 would wait for it in vain. False only when everything has
 * been read, because the new video is then saved without sound.
 */
@OptIn(UnstableApi::class)
internal suspend fun Context.hasSound(video: Uri, trim: Trim): Boolean {
    val extractor = MediaExtractorCompat(this)
    return try {
        extractor.setDataSource(this, video, null)
        val sounds = (0 until extractor.trackCount).filterTo(mutableSetOf()) { extractor.getTrackFormat(it).isA("audio/") }
        // The images are read too, only to stop soon when the user cancels.
        for (track in 0 until extractor.trackCount) extractor.selectTrack(track)
        extractor.seekTo(trim.startMs * 1_000, MediaExtractorCompat.SEEK_TO_PREVIOUS_SYNC)
        val first = mutableMapOf<Int, Long>()
        while (sounds.isNotEmpty() && extractor.sampleTrackIndex >= 0) {
            currentCoroutineContext().ensureActive()
            val (track, time) = extractor.sampleTrackIndex to extractor.sampleTime
            if (track in sounds) {
                if (time >= trim.endMs * 1_000) sounds -= track
                else if (time >= trim.startMs * 1_000 && time - first.getOrPut(track) { time } >= LEAST_SOUND_US) return true
            }
            if (!extractor.advance()) break
        }
        false
    } catch (_: IOException) {
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: RuntimeException) {
        true
    } finally {
        extractor.release()
    }
}

/** From the first to the last sample. Reads only the ends, and gives up when the last ones are too many. */
@OptIn(UnstableApi::class)
private fun MediaExtractorCompat.rangeMs(track: Int, endUs: Long): LongRange? {
    selectTrack(track)
    try {
        seekTo(0, MediaExtractorCompat.SEEK_TO_PREVIOUS_SYNC)
        // Times can be negative, so they do not tell the end of the file.
        if (sampleTrackIndex < 0) return null
        val first = sampleTime
        seekTo(endUs, MediaExtractorCompat.SEEK_TO_PREVIOUS_SYNC)
        if (sampleTrackIndex < 0) return null
        var last = first
        var samples = 0
        while (sampleTrackIndex >= 0) {
            if (++samples > MOST_SAMPLES) return null
            last = maxOf(last, sampleTime)
            if (!advance()) break
        }
        return first / 1_000..last / 1_000
    } finally {
        unselectTrack(track)
    }
}
