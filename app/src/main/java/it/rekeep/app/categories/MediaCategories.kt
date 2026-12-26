package it.rekeep.app.categories

import it.rekeep.app.index.IndexDao
import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.media.MediaKind
import it.rekeep.app.media.MediaReadException
import it.rekeep.app.media.MediaScope
import it.rekeep.app.media.MediaSignalSource
import it.rekeep.app.media.MediaSource
import it.rekeep.app.permissions.MediaAccess
import it.rekeep.app.work.coverage
import it.rekeep.app.work.indexed
import it.rekeep.app.work.visibleIds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** [evidence] is never [Evidence.NONE] or [Evidence.UNKNOWN]. */
data class CategoryItem(val media: IndexedMedia, val evidence: Evidence)

/** An item can be in both lists. [unknown] items have neither a folder nor a name to judge by. */
data class ProvenanceReport(
    val screenshots: List<CategoryItem>,
    val whatsApp: List<CategoryItem>,
    val unknown: Int,
)

enum class VideoOrder { LARGEST, SMALLEST, NEWEST, OLDEST }

/**
 * Sorts the indexed items that the app can see now. Folders and names are read when needed and never stored.
 * Both functions fail with [MediaReadException.AccessChanged] if the grants change before the end.
 */
internal class MediaCategories(
    private val source: MediaSource,
    private val signals: MediaSignalSource,
    private val dao: IndexDao,
    private val access: () -> MediaAccess,
) {
    suspend fun provenance(): ProvenanceReport = withStableAccess { grants ->
        val screenshots = mutableListOf<CategoryItem>()
        val whatsApp = mutableListOf<CategoryItem>()
        var unknown = 0
        for (volume in mounted()) {
            for (kind in MediaKind.entries.filter { grants.coverage(it) != null }) {
                val rows = dao.collection(volume, kind.indexed()).associateBy { it.id }
                var last = -1L
                do {
                    currentCoroutineContext().ensureActive()
                    val page = signals.signals(MediaScope(volume, kind), last, PAGE_SIZE)
                    for ((id, found) in page) {
                        last = id
                        val media = rows[id] ?: continue
                        val fromWhatsApp = found.whatsApp()
                        if (fromWhatsApp == Evidence.UNKNOWN) unknown++
                        whatsApp.addMatch(media, fromWhatsApp)
                        if (kind == MediaKind.IMAGE) screenshots.addMatch(media, found.screenshot())
                    }
                } while (page.size == PAGE_SIZE)
            }
        }
        ProvenanceReport(screenshots, whatsApp, unknown)
    }

    /** Equal values, and then unknown ones, always keep the same order. */
    suspend fun videos(order: VideoOrder): List<IndexedMedia> = withStableAccess { grants ->
        if (grants.coverage(MediaKind.VIDEO) == null) return@withStableAccess emptyList()
        mounted().flatMap { volume ->
            val visible = source.visibleIds(MediaScope(volume, MediaKind.VIDEO)).toHashSet()
            dao.collection(volume, MediaKind.VIDEO.indexed()).filter { it.id in visible }
        }.sortedWith(order.comparator())
    }

    private fun mounted(): List<String> =
        source.volumes().ifEmpty { throw MediaReadException.VolumeUnavailable() }.sorted()

    private suspend fun <T> withStableAccess(read: suspend (MediaAccess) -> T): T = withContext(Dispatchers.IO) {
        val grants = access()
        if (MediaKind.entries.all { grants.coverage(it) == null }) throw MediaReadException.AccessChanged()
        read(grants).also { if (access() != grants) throw MediaReadException.AccessChanged() }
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
