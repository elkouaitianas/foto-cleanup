package it.rekeep.app.trash

import it.rekeep.app.categories.FileId
import it.rekeep.app.categories.FileReads
import it.rekeep.app.categories.MediaContent
import it.rekeep.app.media.MediaReadException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.CancellationException

/**
 * Reads files that can also be in the bin. Fails with a [MediaReadException] if the provider does not answer.
 * Not for more than one read at a time.
 */
internal class FileContents(private val content: MediaContent, limitMs: Long = FileReads.LIMIT_MS) {
    private val reads = FileReads(limitMs) { content.isWhole }

    /** Null when one of them cannot be read, or does not answer in time. */
    suspend fun same(first: FileId, second: FileId): Boolean? = orNull {
        reads.read(first, second) {
            it.open(first).use { a ->
                it.open(second).use { b ->
                    sameBytes(a, b, it.left, it.right) { isFirst -> it.next(if (isFirst) first else second) }
                }
            }
        }
    }

    /** Whether it has something to read. */
    suspend fun opens(file: FileId): Boolean = orNull {
        reads.read(file) { progress ->
            progress.open(file).use {
                progress.next(file)
                it.read() >= 0
            }
        }
    } == true

    private fun FileReads.Progress.open(file: FileId): InputStream {
        next(file)
        return content.open(file.scope, file.id)
    }

    private suspend fun orNull(read: suspend () -> Boolean): Boolean? = try {
        read()
    } catch (stop: CancellationException) {
        throw stop
    } catch (_: FileReads.Stuck) {
        null
    } catch (_: IOException) {
        null
    } catch (_: RuntimeException) {
        // The provider runs in another process.
        null
    }
}

/** Reads both to the end or to the first difference. Calls [step] before each read, with true for the first one. */
internal fun sameBytes(
    first: InputStream,
    second: InputStream,
    left: ByteArray = ByteArray(FileReads.BLOCK_SIZE),
    right: ByteArray = ByteArray(FileReads.BLOCK_SIZE),
    step: (isFirst: Boolean) -> Unit = {},
): Boolean {
    while (true) {
        val count = first.fill(left) { step(true) }
        if (second.fill(right) { step(false) } != count) return false
        if (ByteBuffer.wrap(left, 0, count) != ByteBuffer.wrap(right, 0, count)) return false
        if (count < left.size) return true
    }
}

/** Fills the block unless the file ends first, because a stream can return less than asked. */
private inline fun InputStream.fill(block: ByteArray, step: () -> Unit): Int {
    var count = 0
    while (count < block.size) {
        step()
        val read = read(block, count, block.size - count)
        if (read < 0) break
        count += read
    }
    return count
}
