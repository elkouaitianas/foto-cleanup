package it.rekeep.app.categories

import it.rekeep.app.index.IndexDao
import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.media.MediaReadException
import it.rekeep.app.media.MediaScope
import it.rekeep.app.media.MediaSource
import it.rekeep.app.permissions.MediaAccess
import it.rekeep.app.work.indexed
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Two or more items whose bytes were all compared and are the same. */
data class DuplicateGroup(val size: Long, val items: List<IndexedMedia>)

/** Every indexed item that shares its size with another one is in exactly one of the four counts. */
data class DuplicateReport(
    val groups: List<DuplicateGroup>,
    /** Compared with at least one other item. */
    val compared: Int,
    /** Could not be opened, or read in time up to the size that MediaStore reports. */
    val unreadable: Int,
    /** Hidden, removed or modified since the last scan. */
    val changed: Int,
    /** Readable, but all the others of the same size are [unreadable] or [changed]. */
    val alone: Int,
    /** Not compared at all, because MediaStore does not know their size. */
    val unknownSize: Int,
    val missing: MissingMedia,
    /** The scans it comes from, to recognize a later one. */
    internal val scans: Map<MediaScope, String> = emptyMap(),
)

/** Which files are the same as some given ones, just read. Every given item without a copy is in none of these. */
internal class Copies(
    val groups: List<List<IndexedMedia>>,
    /** Hidden, removed or modified since they were indexed. */
    val changed: Set<IndexedMedia>,
    /** Not compared, so nothing tells whether they have copies. */
    val unreadable: Set<IndexedMedia>,
    /** Where other copies can be that were not looked at. */
    val missing: MissingMedia = MissingMedia(),
) {
    /** Leaves out files that changed after they were read. The others of their group were still compared. */
    fun without(lost: Set<IndexedMedia>) =
        if (lost.isEmpty()) this else Copies(
            groups.map { it - lost }.filter { it.size > 1 }, changed + lost, unreadable, missing,
        )
}

/**
 * Finds identical files among the indexed items of the mounted volumes. Empty files are left out.
 * It only reads, and keeps nothing.
 */
internal class DuplicateFinder(
    source: MediaSource,
    private val content: MediaContent,
    private val dao: IndexDao,
    private val access: () -> MediaAccess,
    limitMs: Long = FileReads.LIMIT_MS,
) {
    private val reads = FileReads(limitMs) { content.isWhole }
    private val current = CurrentIndex(source, dao, access)

    /** Fails with a [MediaReadException] if the access, a volume or MediaStore is lost before the end. */
    suspend fun find(onProgress: suspend (done: Int, total: Int) -> Unit = { _, _ -> }): DuplicateReport {
        val reading = current.read { view ->
            val kinds = view.kinds.mapTo(mutableSetOf()) { it.indexed() }
            val candidates = dao.sharingSize(view.volumes, kinds)
            val sizes = candidates.groupBy { requireNotNull(it.size) }
            val run = Run(view.grants)
            val groups = mutableListOf<DuplicateGroup>()
            var done = 0
            for ((size, items) in sizes) {
                run.identical(items).mapTo(groups) { DuplicateGroup(size, it) }
                done += items.size
                onProgress(done, candidates.size)
            }
            val confirmed = groups.flatMap { group ->
                run.confirm(group.items).map { DuplicateGroup(group.size, it) }
            }
            val alone = sizes.values.count { items -> items.count { it !in run.lost } == 1 }
            DuplicateReport(
                groups = confirmed,
                compared = candidates.size - run.lost.size - alone,
                unreadable = run.lost.values.count { it == Loss.UNREADABLE },
                changed = run.lost.values.count { it == Loss.CHANGED },
                alone = alone,
                unknownSize = dao.countUnknownSizes(view.volumes, kinds),
                missing = MissingMedia(),
            )
        }
        return reading.value.copy(missing = reading.missing, scans = reading.scans)
    }

    /**
     * The earlier report without the items that left the index, changed, or are no longer shown to the app,
     * and with what it leaves out now. Call it before using that report. It does not read the files again, so
     * it finds no new group. Fails like [find], and then the earlier report is no longer valid.
     */
    suspend fun recheck(report: DuplicateReport): DuplicateReport {
        val reading = current.read(report.scans) { view ->
            val items = report.groups.flatMap { it.items }
            val kept = current.stillCurrent(view, items)
            val groups = report.groups.map { group -> group.copy(items = group.items.filter { it in kept }) }
            val dropped = items.size - kept.size
            val alone = groups.count { it.items.size == 1 }
            report.copy(
                groups = groups.filter { it.items.size > 1 },
                compared = report.compared - dropped - alone,
                changed = report.changed + dropped,
                alone = report.alone + alone,
            )
        }
        return reading.value.copy(missing = reading.missing)
    }

    /**
     * Reads these items again, together with every indexed item of the same size, whatever an earlier search
     * found. Fails like [find].
     */
    suspend fun copiesOf(items: List<IndexedMedia>, onProgress: suspend (done: Int, total: Int) -> Unit = { _, _ -> }): Copies {
        val reading = current.read { view ->
            val valid = current.stillCurrent(view, items)
            val sizes = valid.mapTo(mutableSetOf()) { it.size }
            val candidates = dao.sharingSize(view.volumes, view.kinds.mapTo(mutableSetOf()) { it.indexed() })
                .filter { it.size in sizes }
            val run = Run(view.grants)
            var done = 0
            val groups = candidates.groupBy { it.size }.values.flatMap { same ->
                run.identical(same).flatMap { run.confirm(it) }.also {
                    done += same.size
                    onProgress(done, candidates.size)
                }
            }
            Copies(
                groups,
                changed = (items - valid).toSet() + run.lost.filterValues { it == Loss.CHANGED }.keys,
                unreadable = valid.filterTo(mutableSetOf()) { it.size == null } +
                    run.lost.filterValues { it == Loss.UNREADABLE }.keys,
            )
        }
        return reading.value.run { Copies(groups, changed, unreadable, reading.missing) }
    }

    /** Which of these files are not as they were, also in the index. Quick, because it reads no content. */
    suspend fun changedSince(items: List<IndexedMedia>): Set<IndexedMedia> =
        items.toSet() - current.read { view -> current.stillCurrent(view, items) }.value

    private enum class Loss { UNREADABLE, CHANGED }

    private inner class Run(private val grants: MediaAccess) {
        val lost = mutableMapOf<IndexedMedia, Loss>()

        suspend fun identical(items: List<IndexedMedia>): List<List<IndexedMedia>> {
            // The first block separates almost all different files, and each of them is opened only once.
            val sameStart = items.groupBy { item ->
                readable { read(item) { it.open(item).use { file -> it.start(file) } } }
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
                    if (reference in lost) break
                    if (equal != null) (if (equal) same else different) += item
                }
                left = if (reference in lost) left.filter { it !in lost } else different.also { sets += same }
            }
            return sets.filter { it.size > 1 }
        }

        /**
         * Drops what changed since it was read. If this is the file that the others were compared with, it may
         * have changed between two comparisons, so the others are compared again.
         */
        suspend fun confirm(items: List<IndexedMedia>): List<List<IndexedMedia>> {
            val kept = items.filter { item -> current.isCurrent(item).also { if (!it) lost[item] = Loss.CHANGED } }
            return when {
                kept.size < 2 -> emptyList()
                kept.first() == items.first() -> listOf(kept)
                else -> compareAll(kept).flatMap { confirm(it) }
            }
        }

        private suspend fun sameBytes(first: IndexedMedia, second: IndexedMedia): Boolean =
            read(first, second) { it.open(first).use { a -> it.open(second).use { b -> it.sameBytes(a, b) } } }

        private fun FileReads.Progress.sameBytes(first: Opened, second: Opened): Boolean {
            while (true) {
                val count = first.fill(left)
                if (second.fill(right) != count || !sameBlock(count)) return false
                // The blocks were full, or both files end here.
                if (count < FileReads.BLOCK_SIZE) return true
            }
        }

        private fun FileReads.Progress.sameBlock(count: Int): Boolean =
            ByteBuffer.wrap(left, 0, count) == ByteBuffer.wrap(right, 0, count)

        private fun FileReads.Progress.start(file: Opened): ByteBuffer {
            val count = file.fill(left)
            return ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").apply { update(left, 0, count) }.digest())
        }

        private suspend fun <T> read(vararg items: IndexedMedia, block: (FileReads.Progress) -> T): T {
            currentCoroutineContext().ensureActive()
            return try {
                reads.read(*Array(items.size) { items[it].file() }, block = block)
            } catch (failure: FileReads.Stuck) {
                throw Lost(items.first { it.file() == failure.file }, Loss.UNREADABLE, failure)
            }
        }

        private fun FileReads.Progress.open(item: IndexedMedia): Opened {
            next(item.file())
            // Just before, because opening the one it is compared with can take long.
            if (access() != grants) throw MediaReadException.AccessChanged()
            if (!current.isShown(item)) throw Lost(item, Loss.CHANGED)
            next(item.file())
            return Opened(item, this, reading(item) { content.open(item.scope(), item.id) })
        }

        private inline fun <T> readable(read: () -> T): T? = try {
            read()
        } catch (failure: Lost) {
            lost[failure.item] = failure.loss
            null
        }
    }

    private class Lost(val item: IndexedMedia, val loss: Loss, cause: Exception? = null) : Exception(cause)

    private class Opened(
        private val item: IndexedMedia,
        private val progress: FileReads.Progress,
        private val stream: InputStream,
    ) : AutoCloseable {
        private var total = 0L

        /**
         * Fills the block unless the file ends first, because a stream can return less than asked. A file
         * that does not end at its known size was not read whole, or is no longer the indexed one.
         */
        fun fill(block: ByteArray): Int {
            var count = 0
            while (count < block.size) {
                progress.next(item.file())
                val read = reading(item) { stream.read(block, count, block.size - count) }
                if (read < 0) break
                count += read
            }
            total += count
            if (total > item.size!! || (count < block.size && total != item.size)) {
                throw Lost(item, Loss.UNREADABLE, EOFException())
            }
            return count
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
        fun IndexedMedia.file() = FileId(scope(), id)

        /** The provider runs in another process, and can also fail with runtime exceptions. */
        inline fun <T> reading(item: IndexedMedia, read: () -> T): T = try {
            read()
        } catch (failure: IOException) {
            throw Lost(item, Loss.UNREADABLE, failure)
        } catch (failure: RuntimeException) {
            throw Lost(item, Loss.UNREADABLE, failure)
        }
    }
}
