package it.rekeep.app.video

import android.system.ErrnoException
import android.system.Os
import java.io.FileDescriptor

/** What an MP4 or MOV file says of a track, also when neither Android nor Media3 can read it. */
internal class Mp4Track(
    /** "vide" or "soun", or something else. */
    val kind: String?,
    /** How long its images or sounds last in the file, including what is hidden and without the wait. */
    val lengthMs: Long,
    /** Which parts of it are shown, in order. None when it is shown whole. */
    val edits: List<Edit>,
) {
    /** [fromMs] is the moment in the track, or null for a wait without images. Zero long means until the end. */
    class Edit(val lengthMs: Long, val fromMs: Long?)

    private val shown = edits.filter { it.fromMs != null }.let { all -> all.filter { it.lengthMs > 0 }.ifEmpty { all } }

    /** How long it waits before it begins. */
    val waitMs = edits.takeWhile { it.fromMs == null }.sumOf { it.lengthMs }

    /** What is hidden before the beginning is not told here, because some formats begin a little later than zero. */
    val hidesMiddleOrEnd = shown.size > 1 ||
        shown.any { it.lengthMs > 0 && lengthMs - it.fromMs!! - it.lengthMs > HIDDEN_END_MS }

    private companion object {
        /** Less is a matter of rounding, and a new video is accepted with this difference too. */
        const val HIDDEN_END_MS = 500
    }
}

/** Empty when it is another kind of file. */
internal fun FileDescriptor.mp4Tracks(): List<Mp4Track> = try {
    mp4Tracks(Os.fstat(this).st_size) { at, count ->
        // Does not move the position, which the other readers use.
        val bytes = ByteArray(count)
        var done = 0
        while (done < count) {
            val read = Os.pread(this, bytes, done, count - done, at + done)
            if (read <= 0) break
            done += read
        }
        bytes.takeIf { done == count }
    }
} catch (_: ErrnoException) {
    emptyList()
}

/** [read] gives null beyond the end of the file. */
internal fun mp4Tracks(size: Long, read: (at: Long, count: Int) -> ByteArray?): List<Mp4Track> = Mp4Reader(read).tracks(size)

private class Box(val name: String, val from: Long, val to: Long)

private class Mp4Reader(private val read: (Long, Int) -> ByteArray?) {
    private var left = MOST_BOXES

    fun tracks(size: Long): List<Mp4Track> {
        val movie = boxes(0, size).firstOrNull { it.name == "moov" } ?: return emptyList()
        val parts = boxes(movie.from, movie.to).toList()
        val scale = parts.firstOrNull { it.name == "mvhd" }?.let(::scaleAndLength)?.first
        return parts.filter { it.name == "trak" }.map { track(it, scale) }
    }

    private fun track(box: Box, movieScale: Long?): Mp4Track {
        val parts = boxes(box.from, box.to).toList()
        val media = parts.firstOrNull { it.name == "mdia" }?.let { boxes(it.from, it.to).toList() }.orEmpty()
        val (scale, told) = media.firstOrNull { it.name == "mdhd" }?.let(::scaleAndLength) ?: (null to 0L)
        val list = parts.firstOrNull { it.name == "edts" }?.let { edits -> boxes(edits.from, edits.to).firstOrNull { it.name == "elst" } }
        val edits = if (list == null || scale == null || movieScale == null) emptyList() else edits(list, scale, movieScale)
        // Some writers, as Android since version 11, tell a length that includes the wait. The samples do not.
        val length = media.firstOrNull { it.name == "minf" }?.let(::samplesLength)
        return Mp4Track(
            kind = media.firstOrNull { it.name == "hdlr" }?.part(8, 4)?.let { String(it, Charsets.ISO_8859_1) },
            lengthMs = if (scale == null) 0 else (length ?: told).toMs(scale),
            edits = edits,
        )
    }

    /** The sum of how long each sample lasts. Null when the file does not say it here. */
    private fun samplesLength(information: Box): Long? {
        val table = boxes(information.from, information.to).firstOrNull { it.name == "stbl" } ?: return null
        val times = boxes(table.from, table.to).firstOrNull { it.name == "stts" } ?: return null
        val count = times.part(4, 4)?.number(0, 4)?.takeIf { it in 1..MOST_TIMES } ?: return null
        val runs = times.part(8, count.toInt() * 8) ?: return null
        return (0 until count.toInt()).sumOf { runs.number(it * 8, 4) * runs.number(it * 8 + 4, 4) }.takeIf { it > 0 }
    }

    private fun edits(box: Box, scale: Long, movieScale: Long): List<Mp4Track.Edit> {
        val head = box.part(0, 8) ?: return emptyList()
        val wide = if (head[0].toInt() == 1) 8 else 4
        return (0 until minOf(head.number(4, 4), MOST_EDITS)).mapNotNull { index ->
            val edit = box.part(8 + index * (2 * wide + 4), 2 * wide) ?: return@mapNotNull null
            // All ones, which is minus one, for a wait.
            val from = if (wide == 8) edit.number(8, 8) else edit.number(4, 4).toInt().toLong()
            Mp4Track.Edit(edit.number(0, wide).toMs(movieScale), if (from < 0) null else from.toMs(scale))
        }
    }

    /** The movie and its tracks have them in the same place. Null when the scale makes no sense. */
    private fun scaleAndLength(box: Box): Pair<Long, Long>? {
        val version = box.part(0, 1)?.single()?.toInt() ?: return null
        val wide = if (version == 1) 8 else 4
        val numbers = box.part(4L + 2 * wide, 4 + wide) ?: return null
        val length = numbers.number(4, wide)
        // All ones when it is not known.
        val known = if (wide == 8) length >= 0 else length != 0xffff_ffffL
        return numbers.number(0, 4).takeIf { it > 0 }?.let { it to if (known) length else 0 }
    }

    private fun boxes(from: Long, to: Long): Sequence<Box> = sequence {
        var at = from
        while (at + HEADER <= to && left-- > 0) {
            val header = read(at, HEADER) ?: return@sequence
            var start = at + HEADER
            val length = when (val short = header.number(0, 4)) {
                0L -> to - at
                1L -> (read(start, 8) ?: return@sequence).number(0, 8).also { start += 8 }
                else -> short
            }
            if (length < start - at || length > to - at) return@sequence
            yield(Box(String(header, 4, 4, Charsets.ISO_8859_1), start, at + length))
            at += length
        }
    }

    private fun Box.part(at: Long, count: Int) = if (from + at + count > to) null else read(from + at, count)

    private companion object {
        const val HEADER = 8

        /** More than any real file needs before its tracks. A damaged one ends here. */
        const val MOST_BOXES = 10_000
        const val MOST_EDITS = 1_000L

        /** Hours of images with different durations, in 4 MB. */
        const val MOST_TIMES = 500_000L
    }
}

private fun ByteArray.number(from: Int, count: Int): Long =
    (from until from + count).fold(0L) { sum, index -> sum shl 8 or (this[index].toLong() and 0xff) }

/** In two steps, because the product can be too large. */
private fun Long.toMs(scale: Long) = this / scale * 1_000 + this % scale * 1_000 / scale
