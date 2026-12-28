package it.rekeep.app.video

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.annotation.OptIn
import androidx.annotation.RequiresApi
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.permissions.MediaPermissions
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/** With the permission the new video keeps the location too. Without it Android hides the location. */
internal fun Context.originalVideo(media: IndexedMedia): Uri {
    val uri = ContentUris.withAppendedId(MediaStore.Video.Media.getContentUri(media.volume), media.id)
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && MediaPermissions.readsLocation(this)) {
        MediaStore.setRequireOriginal(uri)
    } else {
        uri
    }
}

@OptIn(UnstableApi::class)
internal class AndroidExportTools(
    private val context: Context,
    private val uriOf: (IndexedMedia) -> Uri = context::originalVideo,
    private val newName: () -> String = { "ReKeep_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date()) },
) : ExportTools {
    /** Nobody else can see it, so no scan, search or bin finds it. */
    private val file = File(context.cacheDir, "video-export.mp4")

    override fun freeBytes() = context.cacheDir.usableSpace

    override suspend fun cleanUp() = withContext(Dispatchers.IO) {
        file.delete()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) deleteUnfinished() else unfinishedFile().delete()
        } catch (failure: RuntimeException) {
            throw IOException(failure)
        }
        Unit
    }

    override suspend fun hasSound(request: ExportRequest) = withContext(Dispatchers.IO) {
        context.hasSound(uriOf(request.media), request.trim)
    }

    override suspend fun encode(request: ExportRequest, withSound: Boolean, onProgress: (Int) -> Unit) = withContext(Dispatchers.Main) {
        coroutineScope {
            var transformer: Transformer? = null
            val progress = launch {
                val holder = ProgressHolder()
                while (isActive) {
                    if (transformer?.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) onProgress(holder.progress)
                    delay(PROGRESS_MS)
                }
            }
            try {
                suspendCancellableCoroutine { waiting ->
                    transformer = transformer(request, waiting).also { it.start(edited(request, withSound), file.path) }
                }
            } finally {
                progress.cancel()
                // Does nothing after the end. Otherwise it returns when nothing writes the file any more.
                transformer?.cancel()
            }
        }
    }

    private fun transformer(request: ExportRequest, waiting: CancellableContinuation<Unit>): Transformer {
        val builder = Transformer.Builder(context)
        request.videoBitrate()?.let { bitrate ->
            if (!canEncode(request)) builder.setVideoMimeType(MimeTypes.VIDEO_H264)
            // Settings of its own also make Media3 encode a video that already has the right size.
            builder.setEncoderFactory(
                DefaultEncoderFactory.Builder(context)
                    .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(bitrate).build())
                    .build(),
            )
        }
        return builder.addListener(object : Transformer.Listener {
            override fun onCompleted(composition: Composition, exportResult: ExportResult) = waiting.resume(Unit)

            override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) =
                waiting.resumeWithException(
                    if (exportException.errorCode >= ExportException.ERROR_CODE_MUXING_FAILED) IOException(exportException)
                    else UnsupportedVideoException(exportException),
                )
        }).build()
    }

    /**
     * Whether this device encodes the format of the original at the size that was asked. Otherwise Media3 would choose a
     * smaller size. The encoders of old formats stop at 176 × 144, those of H.264 are in every device.
     */
    private fun canEncode(request: ExportRequest): Boolean {
        val format = request.info.format?.takeIf { it == MimeTypes.VIDEO_H264 || it == MimeTypes.VIDEO_H265 } ?: return false
        val (width, height) = request.info.sides(request.quality)
        // Media3 encodes the images lying down, and turns them in the file.
        val asked = MediaFormat.createVideoFormat(format, max(width, height), min(width, height))
        return MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(asked) != null
    }

    private fun edited(request: ExportRequest, withSound: Boolean): EditedMediaItem {
        val (info, trim) = request.info to request.trim
        val part = MediaItem.ClippingConfiguration.Builder().setStartPositionMs(trim.startMs)
        if (trim.endMs < info.durationMs) part.setEndPositionMs(trim.endMs)
        val item = MediaItem.Builder().setUri(uriOf(request.media)).setClippingConfiguration(part.build()).build()
        val (width, height) = info.sides(request.quality)
        val effects = if (request.quality == Quality.ORIGINAL) Effects.EMPTY else {
            Effects(emptyList(), listOf(Presentation.createForWidthAndHeight(width, height, Presentation.LAYOUT_SCALE_TO_FIT)))
        }
        return EditedMediaItem.Builder(item).setEffects(effects)
            .setRemoveAudio(!withSound).build()
    }

    override suspend fun result(): VideoInfo? = withContext(Dispatchers.IO) {
        try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use {
                context.videoInfo(it.fileDescriptor, file.length())
            }
        } catch (_: IOException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    override suspend fun publish(isWanted: () -> Boolean) = withContext(Dispatchers.IO) {
        val name = newName()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) publishPending(name, isWanted) else publishFile(name, isWanted)
        } catch (failure: RuntimeException) {
            throw if (failure is CancellationException) failure else IOException(failure)
        }
    }

    /** Android shows a pending file only to the app that is writing it, and never writes over another one. */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun publishPending(name: String, isWanted: () -> Boolean) {
        val resolver = context.contentResolver
        val created = resolver.insert(collection(), ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "$name.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, FOLDER)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }) ?: throw IOException()
        val output = resolver.openFileDescriptor(created, "w") ?: throw IOException()
        ParcelFileDescriptor.AutoCloseOutputStream(output).use { target ->
            file.inputStream().use { copy(it, target, isWanted) }
            target.fd.sync()
        }
        val visible = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
        if (resolver.update(created, visible, null, null) != 1) throw IOException()
    }

    /** Only ReKeep's own files that were never finished, one by one and only if they still are so. */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun deleteUnfinished() {
        val resolver = context.contentResolver
        val ids = mutableListOf<Long>()
        unfinished()?.use { while (it.moveToNext()) ids += it.getLong(0) }
        @Suppress("DEPRECATION")
        val all = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) MediaStore.setIncludePending(collection()) else collection()
        for (id in ids) {
            resolver.delete(ContentUris.withAppendedId(all, id), "$UNFINISHED AND $OWNED", arrayOf(context.packageName))
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun unfinished(): Cursor? {
        val columns = arrayOf(MediaStore.Video.Media._ID)
        val own = arrayOf(context.packageName)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            @Suppress("DEPRECATION")
            return context.contentResolver.query(
                MediaStore.setIncludePending(collection()), columns, "$UNFINISHED AND $OWNED", own, null,
            )
        }
        return context.contentResolver.query(collection(), columns, Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_ONLY)
            putString(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION, "$UNFINISHED AND $OWNED")
            putStringArray(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, own)
        }, null)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun collection(): Uri = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    @Suppress("DEPRECATION")
    private fun folder() = File(Environment.getExternalStorageDirectory(), FOLDER)

    /** Android 8 and 9. A name with a dot is not part of the gallery. */
    private fun unfinishedFile() = File(folder(), ".rekeep-export.tmp")

    private suspend fun publishFile(name: String, isWanted: () -> Boolean) {
        val unfinished = unfinishedFile()
        folder().mkdirs()
        unfinished.outputStream().use { target ->
            file.inputStream().use { copy(it, target, isWanted) }
            target.fd.sync()
        }
        // Reserves a name that nobody has, so that the renaming never replaces a file of the user.
        val target = (sequenceOf(name) + generateSequence(1) { it + 1 }.map { "$name ($it)" })
            .map { File(folder(), "$it.mp4") }.first { it.createNewFile() }
        if (!unfinished.renameTo(target)) {
            target.delete()
            throw IOException()
        }
        suspendCancellableCoroutine { waiting ->
            MediaScannerConnection.scanFile(context, arrayOf(target.path), arrayOf("video/mp4")) { _, _ ->
                if (waiting.isActive) waiting.resume(Unit)
            }
        }
    }

    private fun copy(from: InputStream, to: OutputStream, isWanted: () -> Boolean) {
        val buffer = ByteArray(1 shl 18)
        while (true) {
            if (!isWanted()) throw CancellationException()
            val count = from.read(buffer)
            if (count < 0) return
            to.write(buffer, 0, count)
        }
    }

    internal companion object {
        const val FOLDER = "Movies/ReKeep"
        private const val PROGRESS_MS = 300L
        private const val UNFINISHED = "${MediaStore.MediaColumns.IS_PENDING} = 1"
        private const val OWNED = "${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ?"
    }
}
