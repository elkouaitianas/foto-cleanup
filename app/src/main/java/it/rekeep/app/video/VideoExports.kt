package it.rekeep.app.video

import it.rekeep.app.index.IndexedMedia
import java.io.IOException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ExportRequest(
    val media: IndexedMedia, val info: VideoInfo, val trim: Trim, val quality: Quality,
    /** False only when the user asks for it. ReKeep never decides on its own that there is nothing to hear. */
    val withSound: Boolean = true,
)

enum class ExportProblem {
    /** Hidden, removed or modified before the end. */
    SOURCE_CHANGED,
    NO_SPACE,

    /** This device cannot decode or encode it. */
    UNSUPPORTED,

    /** Written, but not as it was asked. */
    WRONG_RESULT,
    NOT_SAVED,

    /** The sound of the original does not arrive in the new video, maybe because the part has none. */
    NO_SOUND,

    /** Android did not let ReKeep work, or stopped it. */
    STOPPED,
}

sealed interface ExportState {
    data object Idle : ExportState

    /** [percent] is null when it is not known. */
    data class Running(val request: ExportRequest, val percent: Int? = null) : ExportState

    /** [request] tells which video it was, because the user can be looking at another one. */
    data class Done(val bytes: Long, val request: ExportRequest) : ExportState

    /** [silent] is the same request without sound, when the user can choose it. */
    data class Failed(val problem: ExportProblem, val silent: ExportRequest? = null) : ExportState
}

/** [aboutImages] when it is known that the sound is not the reason. */
internal class UnsupportedVideoException(cause: Throwable, val aboutImages: Boolean = false) : IOException(cause)

/** The images and the sounds could not be put together. Also when Media3 waits in vain for one of them. */
internal class MuxingException(cause: Throwable) : IOException(cause)

/** One export at a time, in a private file until it is complete. */
internal interface ExportTools {
    /** Only what an earlier export left unfinished. */
    suspend fun cleanUp()

    fun freeBytes(): Long

    /** Writes the private file. Fails with an [IOException]. */
    suspend fun encode(request: ExportRequest, onProgress: (Int) -> Unit)

    /** The private file, or null when it is not a video. */
    suspend fun result(): VideoInfo?

    /**
     * Copies the private file to a new one in the gallery, which nobody sees before it is whole.
     * Fails with a [CancellationException] when it is no longer wanted, but never after the new file is visible.
     */
    suspend fun publish(isWanted: () -> Boolean)
}

/** The new video is never called a copy, because it is not identical to the original. */
internal class VideoExports(
    private val scope: CoroutineScope,
    private val source: VideoSource,
    private val tools: ExportTools,
    private val onPublished: () -> Unit,
) {
    private val mutable = MutableStateFlow<ExportState>(ExportState.Idle)
    val state: StateFlow<ExportState> = mutable.asStateFlow()

    private var work: Job? = null
    private var stopped = false

    /** Returns false when another export is running. */
    fun start(request: ExportRequest): Boolean {
        if (state.value is ExportState.Running) return false
        val before = work
        stopped = false
        mutable.value = ExportState.Running(request)
        // Started when [work] is set, because it can begin at once and has to be cancellable from then.
        val next = scope.launch(start = CoroutineStart.LAZY) {
            mutable.value = try {
                // The one before may still be cleaning up.
                before?.join()
                export(request)
            } catch (cancelled: CancellationException) {
                mutable.value = if (stopped) ExportState.Failed(ExportProblem.STOPPED) else ExportState.Idle
                throw cancelled
            }
        }
        work = next
        next.start()
        return true
    }

    fun cancel() {
        work?.cancel()
    }

    /** Not the choice of the user. */
    fun stop() {
        stopped = true
        cancel()
    }

    /** After the user has seen the outcome. */
    fun dismiss() {
        if (state.value !is ExportState.Running) mutable.value = ExportState.Idle
    }

    /** In a new process nothing is running, and what is unfinished stays so. */
    fun forgetUnfinished() {
        if (work == null) work = scope.launch { quietly { tools.cleanUp() } }
    }

    private suspend fun export(request: ExportRequest): ExportState {
        try {
            tools.cleanUp()
            if (!isSame(request)) return ExportState.Failed(ExportProblem.SOURCE_CHANGED)
            // The private file and the new one exist together for a moment.
            val needed = (request.info.estimate(request.trim, request.quality) ?: 0) * 2 * MARGIN
            if (tools.freeBytes() < needed + SPARE_BYTES) return ExportState.Failed(ExportProblem.NO_SPACE)
            tools.encode(request) { percent ->
                if (state.value is ExportState.Running) mutable.value = ExportState.Running(request, percent.coerceIn(0, 100))
            }
            val result = tools.result()
            if (result == null || !request.isMetBy(result)) {
                val onlySoundIsMissing = result != null && request.silent().isMetBy(result)
                return failed(
                    request, if (onlySoundIsMissing) ExportProblem.NO_SOUND else ExportProblem.WRONG_RESULT,
                    aboutImages = result != null && !request.hasSidesOf(result),
                )
            }
            // The original can change while it is read.
            if (!isSame(request)) return ExportState.Failed(ExportProblem.SOURCE_CHANGED)
            // A new video that is already in the gallery is told as saved, even if the user cancels at that moment.
            val job = currentCoroutineContext()[Job]
            withContext(NonCancellable) { tools.publish { job?.isActive != false } }
            onPublished()
            return ExportState.Done(result.bytes ?: 0, request)
        } catch (failure: IOException) {
            return when {
                tools.freeBytes() < SPARE_BYTES / 2 -> ExportState.Failed(ExportProblem.NO_SPACE)
                failure is UnsupportedVideoException -> failed(request, ExportProblem.UNSUPPORTED, failure.aboutImages)
                failure is MuxingException && request.needsSound() -> failed(request, ExportProblem.NO_SOUND)
                else -> ExportState.Failed(ExportProblem.NOT_SAVED)
            }
        } finally {
            withContext(NonCancellable) { quietly { tools.cleanUp() } }
        }
    }

    /** Often it is the sound that cannot be read or written, but Media3 does not always say it. */
    private suspend fun failed(request: ExportRequest, problem: ExportProblem, aboutImages: Boolean = false) =
        // An original that changes or disappears looks like a video that cannot be read.
        if (!isSame(request)) ExportState.Failed(ExportProblem.SOURCE_CHANGED)
        else ExportState.Failed(problem, request.silent().takeIf { request.needsSound() && !aboutImages })

    private suspend fun isSame(request: ExportRequest) = source.read(request.media) == VideoReading.Found(request.info)

    private suspend fun quietly(action: suspend () -> Unit) = try {
        action()
    } catch (_: IOException) {
        // It is tried again before the next export.
    }

    private companion object {
        const val MARGIN = 1.2
        const val SPARE_BYTES = 50_000_000L
    }
}

/** Length and size as they were asked. Encoders may only round the sides, never choose a smaller video. */
internal fun ExportRequest.isMetBy(result: VideoInfo): Boolean =
    abs(result.durationMs - trim.lengthMs) <= max(500, trim.lengthMs / 100) && hasSidesOf(result) &&
        (result.hasAudio || !needsSound())

private fun ExportRequest.hasSidesOf(result: VideoInfo): Boolean {
    val (width, height) = info.sides(quality)
    val sameShape = abs(result.width.toDouble() / result.height - width.toDouble() / height) < 0.03
    return sameShape && abs(result.width - width) <= rounding(width) && abs(result.height - height) <= rounding(height)
}

private fun ExportRequest.needsSound() = withSound && (info.hasAudio || info.hasUnknownAudio)

private fun ExportRequest.silent() = copy(withSound = false)

/** Encoders like multiples of 16. For a small video that would hide a real loss. */
private fun rounding(side: Int) = min(16, side / 8)

/** Null when the images can stay as they are in the file: nothing is lost, and it takes little time. */
internal fun ExportRequest.videoBitrate(): Int? = when {
    quality != Quality.ORIGINAL -> info.bitrate(quality)
    // The first image of a part depends on those before it, so the part has to be encoded again.
    // A copy would also show again what another app had hidden at the beginning.
    trim.startMs > 0 || !info.copiesImages || (info.images?.first ?: 0) < 0 -> info.bytes?.let { it * 8_000 / info.durationMs - if (info.hasAudio) AUDIO_BITS else 0 }
        ?: Quality.FULL_HD.bitsPerSecond
    else -> null
}?.let { min(max(it, 200_000), 100_000_000).toInt() }
