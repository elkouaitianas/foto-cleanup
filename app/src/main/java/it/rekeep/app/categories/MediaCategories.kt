package it.rekeep.app.categories

import it.rekeep.app.index.IndexDao
import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.media.MediaKind
import it.rekeep.app.media.MediaReadException
import it.rekeep.app.media.MediaScope
import it.rekeep.app.media.MediaSignalSource
import it.rekeep.app.media.MediaSignals
import it.rekeep.app.media.MediaSource
import it.rekeep.app.permissions.MediaAccess
import it.rekeep.app.work.indexed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** [evidence] is never [Evidence.NONE] or [Evidence.UNKNOWN]. */
data class CategoryItem(val media: IndexedMedia, val evidence: Evidence)

/** An item can be in both lists. */
data class ProvenanceReport(
    val screenshots: List<CategoryItem>,
    val whatsApp: List<CategoryItem>,
    /** Items for which at least one of the two answers is [Evidence.UNKNOWN]. */
    val unknown: Int,
    /** Items hidden, removed or modified since the last scan. They are in no list. */
    val changed: Int,
    val missing: MissingMedia,
)

/** [changed] as in [ProvenanceReport]. */
data class VideoReport(val videos: List<IndexedMedia>, val changed: Int, val missing: MissingMedia)

enum class VideoOrder { LARGEST, SMALLEST, NEWEST, OLDEST }

/**
 * Sorts the indexed items that MediaStore still shows unchanged. Folders and names are read when needed and
 * never stored. Both functions fail with a [MediaReadException] if the access, a volume or MediaStore is
 * lost before the end.
 */
internal class MediaCategories(
    source: MediaSource,
    private val signals: MediaSignalSource,
    private val dao: IndexDao,
    access: () -> MediaAccess,
) {
    private val current = CurrentIndex(source, dao, access)

    suspend fun provenance(): ProvenanceReport {
        val screenshots = mutableListOf<CategoryItem>()
        val whatsApp = mutableListOf<CategoryItem>()
        var unknown = 0
        val (changed, missing) = current.read { view ->
            val found = view.scopes.associateWith { signals(it) }
            unchanged(view.scopes) { scope, media ->
                val signal = found.getValue(scope)[media.id] ?: return@unchanged false
                val answers = mutableListOf(signal.whatsApp().also { whatsApp.addMatch(media, it) })
                if (scope.kind == MediaKind.IMAGE) {
                    answers += signal.screenshot().also { screenshots.addMatch(media, it) }
                }
                if (Evidence.UNKNOWN in answers) unknown++
                true
            }
        }
        return ProvenanceReport(screenshots, whatsApp, unknown, changed, missing)
    }

    /** Equal values, and then unknown ones, always keep the same order. */
    suspend fun videos(order: VideoOrder): VideoReport {
        val videos = mutableListOf<IndexedMedia>()
        val (changed, missing) = current.read { view ->
            unchanged(view.scopes.filter { it.kind == MediaKind.VIDEO }) { _, media -> videos.add(media) }
        }
        return VideoReport(videos.sortedWith(order.comparator()), changed, missing)
    }

    /**
     * Drops what changed since these items were listed. Call it before using an earlier result. It asks for
     * one item at a time. Fails with a [MediaReadException] if MediaStore does not answer.
     */
    suspend fun retainCurrent(items: List<IndexedMedia>): List<IndexedMedia> = withContext(Dispatchers.IO) {
        items.filter { current.isStillCurrent(it) }
    }

    /** Passes on the unchanged items, and returns how many were not, or were not accepted. */
    private suspend fun unchanged(scopes: List<MediaScope>, accept: (MediaScope, IndexedMedia) -> Boolean): Int =
        scopes.sumOf { scope ->
            val indexed = dao.collection(scope.volume, scope.kind.indexed())
            indexed.size - current.unchanged(scope, indexed).count { accept(scope, it) }
        }

    private suspend fun signals(scope: MediaScope): Map<Long, MediaSignals> {
        val found = HashMap<Long, MediaSignals>()
        var last = -1L
        do {
            currentCoroutineContext().ensureActive()
            val page = signals.signals(scope, last, PAGE_SIZE)
            found += page
            last = page.lastOrNull()?.first ?: last
        } while (page.size == PAGE_SIZE)
        return found
    }

    private fun MutableList<CategoryItem>.addMatch(media: IndexedMedia, evidence: Evidence) {
        if (evidence == Evidence.PROBABLE || evidence == Evidence.UNCERTAIN) this += CategoryItem(media, evidence)
    }

    private companion object {
        const val PAGE_SIZE = 500
    }
}

internal fun VideoOrder.comparator(): Comparator<IndexedMedia> {
    val value: (IndexedMedia) -> Long? = when (this) {
        VideoOrder.LARGEST, VideoOrder.SMALLEST -> { media -> media.size }
        VideoOrder.NEWEST, VideoOrder.OLDEST -> { media -> media.dateModified }
    }
    val direction: Comparator<Long> = when (this) {
        VideoOrder.LARGEST, VideoOrder.NEWEST -> reverseOrder()
        VideoOrder.SMALLEST, VideoOrder.OLDEST -> naturalOrder()
    }
    return compareBy(nullsLast(direction), value).thenBy { it.volume }.thenBy { it.id }
}
