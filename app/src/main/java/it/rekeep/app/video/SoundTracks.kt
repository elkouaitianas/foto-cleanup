package it.rekeep.app.video

import android.system.ErrnoException
import android.system.Os
import java.io.FileDescriptor

/**
 * Whether an MP4 or MOV file says that it has a sound. Android and Media3 do not mention one that they cannot read, for
 * example the 24-bit sound of some cameras, and the new video would lose it in silence.
 */
internal fun FileDescriptor.declaresSound(): Boolean = try {
    declaresSound(Os.fstat(this).st_size) { at, count ->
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
    false
}

/** [read] gives null beyond the end of the file. */
internal fun declaresSound(size: Long, read: (at: Long, count: Int) -> ByteArray?): Boolean {
    var left = MOST_BOXES

    /** Looks in the boxes with this path. The last one says what the track contains. */
    fun search(from: Long, to: Long, path: List<String>): Boolean {
        var at = from
        while (at + HEADER <= to && left-- > 0) {
            val header = read(at, HEADER) ?: return false
            var start = at + HEADER
            val length = when (val short = header.number(0, 4)) {
                0L -> to - at
                1L -> (read(start, 8) ?: return false).number(0, 8).also { start += 8 }
                else -> short
            }
            if (length < start - at || length > to - at) return false
            if (String(header, 4, 4, Charsets.ISO_8859_1) == path.first()) {
                if (path.size > 1) {
                    if (search(start, at + length, path.drop(1))) return true
                } else if (length >= start - at + 12) {
                    val kind = read(start + 8, 4) ?: return false
                    return String(kind, Charsets.ISO_8859_1) == "soun"
                }
            }
            at += length
        }
        return false
    }
    return search(0, size, listOf("moov", "trak", "mdia", "hdlr"))
}

private fun ByteArray.number(from: Int, count: Int): Long =
    (from until from + count).fold(0L) { sum, index -> sum shl 8 or (this[index].toLong() and 0xff) }

private const val HEADER = 8

/** More than any real file needs before its tracks. A damaged one ends here. */
private const val MOST_BOXES = 10_000
