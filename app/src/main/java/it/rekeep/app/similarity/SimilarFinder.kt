package it.rekeep.app.similarity

import android.database.SQLException
import it.rekeep.app.categories.CurrentIndex
import it.rekeep.app.categories.FileId
import it.rekeep.app.categories.FileReads
import it.rekeep.app.categories.MissingMedia
import it.rekeep.app.categories.scope
import it.rekeep.app.index.IndexDao
import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.media.MediaKind
import it.rekeep.app.media.MediaReadException
import it.rekeep.app.media.MediaSource
import it.rekeep.app.permissions.MediaAccess
import it.rekeep.app.review.isSameAs
import it.rekeep.app.work.indexed
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class SimilarReport(
    /** All the photos of a group are similar to each other. The groups that take most space come first. */
    val groups: List<List<IndexedMedia>>,
    /** Hidden, removed or modified since the last scan. */
    val changed: Int,
    /** Could not be opened or decoded in time. */
    val unreadable: Int,
    /** With too little in them to compare. */
    val plain: Int,
    val missing: MissingMedia,
)

/** The last groups, because the user often comes back to them and comparing many photos takes time. */
internal class SimilarMemory {
    @Volatile private var last: Pair<List<IndexedMedia>, List<List<IndexedMedia>>>? = null

    fun groups(photos: List<IndexedMedia>, find: () -> List<List<IndexedMedia>>): List<List<IndexedMedia>> =
        last?.takeIf { (before, _) -> before.size == photos.size && before.indices.all { before[it].isSameAs(photos[it]) } }?.second
            ?: find().also { last = photos to it }
}

/**
 * Finds similar photos among the indexed ones of the mounted volumes. It only reads them, and keeps a fingerprint of
 * each one in the index, so that the next search reads only new and changed photos. Similar does not mean identical.
 */
internal class SimilarFinder(
    source: MediaSource,
    private val photos: PhotoPixels,
    private val dao: IndexDao,
    private val access: () -> MediaAccess,
    private val limitMs: Long = FileReads.LIMIT_MS,
    private val memory: SimilarMemory = SimilarMemory(),
) {
    private val current = CurrentIndex(source, dao, access)

    /**
     * Fails with a [MediaReadException] if the access, a volume or MediaStore is lost before the end. What was read
     * until then is kept, also when it is cancelled.
     */
    suspend fun find(onProgress: suspend (done: Int, total: Int) -> Unit = { _, _ -> }): SimilarReport {
        val reading = current.read { view ->
            val scopes = view.scopes.filter { it.kind == MediaKind.IMAGE }
            val indexed = scopes.associateWith { dao.collection(it.volume, it.kind.indexed()) }
            val shown = indexed.flatMap { (scope, items) -> current.unchanged(scope, items) }
            withContext(NonCancellable) { saving { dao.deleteOldFingerprints(Fingerprint.VERSION) } }
            val saved = scopes.flatMap { dao.fingerprints(it.volume, Fingerprint.VERSION) }
                .associateBy { it.volume to it.id }
            val codes = ConcurrentHashMap<IndexedMedia, ByteArray>()
            for (media in shown) {
                saved[media.volume to media.id]?.takeIf { it.isOf(media) }?.let { codes[media] = it.code }
            }
            val lost = Reader(view.grants, codes, shown.size, onProgress).read(shown.filterNot(codes::containsKey))

            val known = shown.filter { codes[it]?.isNotEmpty() == true }.sortedWith(ORDER)
            val context = currentCoroutineContext()
            val found = memory.groups(known) {
                similarGroups(known.map { codes.getValue(it) }) { context.ensureActive() }
                    .map { group -> group.map { known[it] } }
            }
            // The reading can take long.
            val kept = current.stillCurrent(view, found.flatten())
            SimilarReport(
                groups = found.map { group -> group.filter { it in kept } }.filter { it.size > 1 }
                    .sortedByDescending { group -> group.sumOf { it.size ?: 0 } },
                changed = indexed.values.sumOf { it.size } - shown.size + found.sumOf { it.size } - kept.size +
                    lost.values.count { it == Loss.CHANGED },
                unreadable = lost.values.count { it == Loss.UNREADABLE },
                plain = codes.values.count { it.isEmpty() },
                missing = MissingMedia(),
            )
        }
        return reading.value.copy(missing = reading.missing)
    }

    private enum class Loss { UNREADABLE, CHANGED }

    private inner class Reader(
        private val grants: MediaAccess,
        private val codes: MutableMap<IndexedMedia, ByteArray>,
        private val total: Int,
        private val onProgress: suspend (done: Int, total: Int) -> Unit,
    ) {
        private val lost = ConcurrentHashMap<IndexedMedia, Loss>()
        private val done = AtomicInteger(codes.size)
        private val reporting = Mutex()

        suspend fun read(items: List<IndexedMedia>): Map<IndexedMedia, Loss> {
            onProgress(done.get(), total)
            coroutineScope {
                val waiting = Channel<IndexedMedia>()
                // Each one has its own reads, because they do not take more than one at a time.
                repeat(PARALLEL) {
                    launch {
                        val reads = FileReads(limitMs) { photos.isWhole }
                        for (media in waiting) {
                            val loss = add(media, reads)
                            if (loss != null) lost[media] = loss
                            reporting.withLock { onProgress(done.incrementAndGet(), total) }
                        }
                    }
                }
                items.forEach { waiting.send(it) }
                waiting.close()
            }
            return lost
        }

        private suspend fun add(media: IndexedMedia, reads: FileReads): Loss? {
            if (access() != grants) throw MediaReadException.AccessChanged()
            val file = FileId(media.scope(), media.id)
            val code = try {
                reads.read(file) { progress ->
                    progress.next(file)
                    if (!current.isShown(media)) return@read null
                    progress.next(file)
                    photos.read(file.scope, file.id).let { Fingerprint.of(it.argb, it.width, it.height) }
                } ?: return Loss.CHANGED
            } catch (failure: MediaReadException) {
                throw failure
            } catch (stop: CancellationException) {
                throw stop
            } catch (_: Exception) {
                return Loss.UNREADABLE
            } catch (_: OutOfMemoryError) {
                return Loss.UNREADABLE
            }
            // Otherwise it may be the fingerprint of the photo after a change.
            if (!current.isShown(media)) return Loss.CHANGED
            codes[media] = code
            // Room 2.7 can leave the index locked when a write is cancelled.
            withContext(NonCancellable) {
                saving {
                    dao.saveFingerprint(
                        media.volume, media.id, media.size, media.dateModified, media.generation, Fingerprint.VERSION, code,
                    )
                }
            }
            return null
        }
    }

    private companion object {
        const val PARALLEL = 2

        /** Photos taken one after the other are compared first, and always in the same order. */
        val ORDER = compareBy(nullsLast<Long>()) { media: IndexedMedia -> media.dateModified }
            .thenBy { it.volume }.thenBy { it.id }

        /** Without space the search still works, and the next one reads the photos again. */
        suspend fun saving(write: suspend () -> Unit) {
            try {
                write()
            } catch (_: SQLException) {
                // Nothing to undo.
            }
        }
    }
}
