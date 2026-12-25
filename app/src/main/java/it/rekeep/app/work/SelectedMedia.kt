package it.rekeep.app.work

import it.rekeep.app.media.MediaCoverage
import it.rekeep.app.media.MediaKind
import it.rekeep.app.media.MediaScope
import it.rekeep.app.media.MediaSource
import it.rekeep.app.permissions.MediaAccess
import java.nio.ByteBuffer
import java.security.MessageDigest

/** What the current grants show of this kind, or null when they show nothing. */
internal fun MediaAccess.coverage(kind: MediaKind): MediaCoverage? = when {
    if (kind == MediaKind.IMAGE) photos else videos -> MediaCoverage.FULL
    selected -> MediaCoverage.SELECTED
    else -> null
}

/** Android does not report when the user changes the selected items, so they have to be listed. */
internal fun MediaSource.visibleIds(scope: MediaScope): List<Long> = buildList {
    do {
        val page = page(scope, lastOrNull() ?: -1, VISIBLE_PAGE_SIZE)
        page.mapTo(this) { it.id }
    } while (page.size == VISIBLE_PAGE_SIZE)
}

/** Identifies the selected items now visible. Empty when no kind depends on a selection. */
internal fun MediaSource.selectionDigest(volumes: Set<String>, access: MediaAccess): String =
    selectionDigest(
        MediaKind.entries.filter { access.coverage(it) == MediaCoverage.SELECTED }
            .flatMap { kind -> volumes.map { MediaScope(it, kind) } }
            .associateWith(::visibleIds),
    )

internal fun selectionDigest(selected: Map<MediaScope, List<Long>>): String {
    if (selected.isEmpty()) return ""
    val digest = MessageDigest.getInstance("SHA-256")
    for ((scope, ids) in selected.toSortedMap(compareBy({ it.volume }, { it.kind }))) {
        digest.update("${scope.volume}|${scope.kind}|${ids.size}|".toByteArray())
        val number = ByteBuffer.allocate(Long.SIZE_BYTES)
        for (id in ids) digest.update(number.putLong(0, id).array())
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

private const val VISIBLE_PAGE_SIZE = 2_000
