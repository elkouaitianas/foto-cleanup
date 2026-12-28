package it.rekeep.app.video

import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** What the editor needs to know of a video. The sides are those on screen, after the rotation. */
data class VideoInfo(
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val bytes: Long?,
    val hasAudio: Boolean = true,
    /** Null when the file does not say it. */
    val frameRate: Float? = null,
    /** Clockwise degrees from the images in the file to those on screen. */
    val rotation: Int = 0,
    /** When the last image appears, which is before the end. Null when it is not known. */
    val lastImageMs: Long? = null,
    /** The format in which the images can be encoded again. Null when it is not known. */
    val format: String? = null,
    /** Whether a new file can take the images as they are. */
    val copiesImages: Boolean = true,
    /** From the first image to the last one, in the file that is saved. Null when it is not known. */
    val images: LongRange? = null,
    /** From the first sound to the last one, in the same way. Null when it is not known. */
    val sound: LongRange? = null,
) {
    val whole get() = Trim(0, durationMs)

    /** A shorter part would be easy to choose by mistake. A shorter video is used whole. */
    internal val shortest get() = minOf(SHORTEST_MS, durationMs)
}

/** The part of the video that is kept, in milliseconds. */
data class Trim(val startMs: Long, val endMs: Long) {
    val lengthMs get() = endMs - startMs
}

/** False when only sounds are left, before the first image or after the last one. There is no video to save then. */
fun VideoInfo.hasImages(trim: Trim) = images == null || (trim.startMs <= images.last && trim.endMs > images.first)

/** False also when the sound ends before the part, or begins after it. Media3 would wait for it in vain. */
fun VideoInfo.hasSound(trim: Trim) = hasAudio &&
    (sound == null || (trim.startMs < sound.last - LEAST_SOUND_MS && trim.endMs > sound.first + LEAST_SOUND_MS))

enum class Edge { START, END }

/** Moves one edge, and never the other one. The result is always inside the video and long enough. */
fun VideoInfo.moved(trim: Trim, edge: Edge, toMs: Long): Trim = when (edge) {
    Edge.START -> trim.copy(startMs = toMs.coerceIn(0, trim.endMs - shortest))
    Edge.END -> trim.copy(endMs = toMs.coerceIn(trim.startMs + shortest, durationMs))
}

enum class Quality(internal val shortSide: Int?, internal val bitsPerSecond: Long) {
    /** Only cut. */
    ORIGINAL(null, 0),
    FULL_HD(1080, 6_000_000),
    HD(720, 3_000_000),
    SD(480, 1_200_000),
}

/** The qualities that make this video smaller. A video is never enlarged, nor given more data than it has. */
fun VideoInfo.qualities(): List<Quality> = Quality.entries.filter { quality ->
    quality.shortSide == null || (
        quality.shortSide <= minOf(width, height) &&
            (bytes == null || estimate(whole, quality)!! < bytes * WORTH_IT)
        )
}

/** Width and height after the change of quality, with the same proportions. Encoders only accept even numbers. */
fun VideoInfo.sides(quality: Quality): Pair<Int, Int> {
    val scale = (quality.shortSide ?: return width to height).toDouble() / minOf(width, height)
    return even(width, scale) to even(height, scale)
}

private fun even(side: Int, scale: Double) = ((side * scale / 2).roundToInt() * 2).coerceIn(2, maxOf(2, side / 2 * 2))

/** Bytes, approximately. Null when the size of the original is not known. */
fun VideoInfo.estimate(trim: Trim, quality: Quality): Long? {
    if (quality.shortSide == null) return bytes?.let { (it.toDouble() * trim.lengthMs / durationMs).roundToLong() }
    return (bitrate(quality) + if (hasAudio) AUDIO_BITS else 0) * trim.lengthMs / 8_000
}

/** More images in a second need more data. */
internal fun VideoInfo.bitrate(quality: Quality): Long =
    if ((frameRate ?: 0f) > FAST_FRAMES) quality.bitsPerSecond * 3 / 2 else quality.bitsPerSecond

private const val SHORTEST_MS = 1_000L
private const val LEAST_SOUND_MS = 100L
internal const val AUDIO_BITS = 128_000L
private const val FAST_FRAMES = 45f

/** A smaller gain is not worth a loss of quality. */
private const val WORTH_IT = 0.8
