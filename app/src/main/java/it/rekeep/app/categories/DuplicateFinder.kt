package it.rekeep.app.categories

import it.rekeep.app.index.IndexDao
import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.index.MediaKind as IndexKind
import it.rekeep.app.media.MediaKind
import it.rekeep.app.media.MediaReadException
import it.rekeep.app.media.MediaScope
import it.rekeep.app.media.MediaSource
import it.rekeep.app.permissions.MediaAccess
import it.rekeep.app.work.coverage
import it.rekeep.app.work.indexed
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Two or more items whose bytes were all compared and are the same. */
data class DuplicateGroup(val size: Long, val items: List<IndexedMedia>)

/**
 * [unreadable] items share their size with others, but could not be compared to the end or changed meanwhile.
 * They are in no group.
 */
data class DuplicateReport(val groups: List<DuplicateGroup>, val compared: Int, val unreadable: Int)

/**
 * Finds identical files among the indexed items of the mounted volumes. Items without a known size
 * and empty files are left out. It only reads, and keeps nothing.
 */
internal class DuplicateFinder(
    private val source: MediaSource,
    private val content: MediaContent,
    private val dao: IndexDao,
    private val access: () -> MediaAccess,
) {
    /** Fails with [MediaReadException.AccessChanged] if the grants change before the end. */
    suspend fun find(onProgress: suspend (done: Int, total: Int) -> Unit = { _, _ -> }): DuplicateReport =
        withContext(Dispatchers.IO) {
            val grants = access()
            val kinds = MediaKind.entries.filter { grants.coverage(it) != null }.mapTo(mutableSetOf()) { it.indexed() }
            if (kinds.isEmpty()) throw MediaReadException.AccessChanged()
            val volumes = source.volumes()
            if (volumes.isEmpty()) throw MediaReadException.VolumeUnavailable()

            val candidates = dao.sharingSize(volumes, kinds)
            val run = Run(grants)
            val groups = mutableListOf<DuplicateGroup>()
            var done = 0
            for ((size, items) in candidates.groupBy { requireNotNull(it.size) }) {
                run.identical(items).mapTo(groups) { DuplicateGroup(size, it) }
                done += items.size
                onProgress(done, candidates.size)
            }
            val current = groups.flatMap { group ->
                run.confirm(group.items).map { DuplicateGroup(group.size, it) }
            }
            if (access() != grants) throw MediaReadException.AccessChanged()
            DuplicateReport(current, candidates.size - run.unreadable.size, run.unreadable.size)
        }

    /**
     * Drops the items that left the index, changed, or are no longer shown to the app. Call it before
     * using groups found earlier.
     */
    suspend fun retainCurrent(groups: List<DuplicateGroup>): List<DuplicateGroup> = withContext(Dispatchers.IO) {
        groups.mapNotNull { group ->
            val items = group.items.filter { isCurrent(it) }
            if (items.size > 1) group.copy(items = items) else null
        }
    }

    private suspend fun isCurrent(item: IndexedMedia): Boolean {
        val row = dao.item(item.volume, item.id)
        return row != null && row.sameContentAs(item) && isShown(item)
    }

    /** Asks MediaStore again, because the index can still hold what the user has just hidden. */
    private fun isShown(item: IndexedMedia): Boolean = try {
        val row = source.item(item.scope(), item.id)
        row != null && row.size == item.size && row.dateModified == item.dateModified &&
            row.generation == item.generation
    } catch (_: MediaReadException) {
        false
    }

    private inner class Run(private val grants: MediaAccess) {
        val unreadable = mutableSetOf<IndexedMedia>()
        private val left = ByteArray(BLOCK_SIZE)
        private val right = ByteArray(BLOCK_SIZE)

        suspend fun identical(items: List<IndexedMedia>): List<List<IndexedMedia>> {
            // The first block separates almost all different files, and each of them is opened only once.
            val sameStart = items.groupBy { item ->
                readable { open(item).use { start(it) } }
            }
            return sameStart.filterKeys { it != null }.values.filter { it.size > 1 }.flatMap { compareAll(it) }
        }

        /** Compares every file with the first one of its set. If that one is lost, the others start again. */
        private suspend fun compareAll(items: List<IndexedMedia>): List<List<IndexedMedia>> {
            val sets = mutableListOf<List<IndexedMedia>>()
            var left = items
            while (left.size > 1) {
                val reference = left.first()
                val same = mutableListOf(reference)
                val different = mutableListOf<IndexedMedia>()
                for (item in left.drop(1)) {
                    val equal = readable { sameBytes(reference, item) }
                    if (reference in unreadable) break
                    if (equal != null) (if (equal) same else different) += item
                }
                left = if (reference in unreadable) left.filter { it !in unreadable } else different.also { sets += same }
            }
            return sets.filter { it.size > 1 }
        }

        /**
         * Drops what changed since it was read. If this is the file that the others were compared with, it may
         * have changed between two comparisons, so the others are compared again.
         */
        suspend fun confirm(items: List<IndexedMedia>): List<List<IndexedMedia>> {
            val current = items.filter { item -> isCurrent(item).also { if (!it) unreadable += item } }
            return when {
                current.size < 2 -> emptyList()
                current.first() == items.first() -> listOf(current)
                else -> compareAll(current).flatMap { confirm(it) }
            }
        }

        private suspend fun sameBytes(first: IndexedMedia, second: IndexedMedia): Boolean =
            open(first).use { a -> open(second).use { b -> sameBytes(a, b) } }

        private suspend fun sameBytes(first: Opened, second: Opened): Boolean {
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = first.fill(left)
                if (second.fill(right) != count || !sameBlock(count)) return false
                // The blocks were full, or both files end here.
                if (count < BLOCK_SIZE) return true
            }
        }

        private fun sameBlock(count: Int): Boolean =
            ByteBuffer.wrap(left, 0, count) == ByteBuffer.wrap(right, 0, count)

        private fun start(file: Opened): ByteBuffer {
            val count = file.fill(left)
            return ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").apply { update(left, 0, count) }.digest())
        }

        private suspend fun open(item: IndexedMedia): Opened {
            currentCoroutineContext().ensureActive()
            if (access() != grants) throw MediaReadException.AccessChanged()
            if (!isShown(item)) throw Unreadable(item)
            return Opened(item, reading(item) { content.open(item.scope(), item.id) })
        }

        private inline fun <T> readable(read: () -> T): T? = try {
            read()
        } catch (failure: Unreadable) {
            unreadable += failure.item
            null
        }
    }

    private class Unreadable(val item: IndexedMedia, cause: Exception? = null) : Exception(cause)

    private class Opened(private val item: IndexedMedia, private val stream: InputStream) : AutoCloseable {
        private var total = 0L

        /**
         * Fills the block unless the file ends first, because a stream can return less than asked. A file
         * that does not end at its known size was not read whole, or is no longer the indexed one.
         */
        fun fill(block: ByteArray): Int = reading(item) {
            var count = 0
            while (count < block.size) {
                val read = stream.read(block, count, block.size - count)
                if (read < 0) break
                count += read
            }
            total += count
            if (total > item.size!! || (count < block.size && total != item.size)) throw EOFException()
            count
        }

        override fun close() {
            try {
                stream.close()
            } catch (_: Exception) {
                // Everything needed was already read.
            }
        }
    }

    private companion object {
        const val BLOCK_SIZE = 64 * 1024

        fun IndexedMedia.sameContentAs(other: IndexedMedia) =
            kind == other.kind && size == other.size && dateModified == other.dateModified &&
                generation == other.generation

        fun IndexedMedia.scope() = MediaScope(
            volume,
            when (kind) {
                IndexKind.IMAGE -> MediaKind.IMAGE
                IndexKind.VIDEO -> MediaKind.VIDEO
            },
        )

        /** The provider runs in another process, and can also fail with runtime exceptions. */
        inline fun <T> reading(item: IndexedMedia, read: () -> T): T = try {
            read()
        } catch (failure: IOException) {
            throw Unreadable(item, failure)
        } catch (failure: RuntimeException) {
            throw Unreadable(item, failure)
        }
    }
}
