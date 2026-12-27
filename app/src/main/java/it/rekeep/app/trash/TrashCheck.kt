package it.rekeep.app.trash

import it.rekeep.app.categories.Copies
import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.review.Choice
import it.rekeep.app.review.Choices
import it.rekeep.app.review.key

/** Why a marked file stays where it is. */
enum class StayReason {
    /** Hidden, removed or modified since it was marked. */
    CHANGED,

    /** It may have copies, but it could not be read to compare them. */
    UNREADABLE,

    /** All its copies were marked. */
    LAST_COPY,

    /** It was marked as a copy, and no identical file was found now. */
    NO_COPY,

    /** It looks like a copy, but the system hides whether only one of them has the location. */
    LOCATION,
}

/** A file that can go, and the identical one that stays. Null when it never had a copy. */
data class Leaving(val media: IndexedMedia, val copy: IndexedMedia?)

data class CheckedMarks(val leaving: List<Leaving>, val staying: List<Pair<IndexedMedia, StayReason>>)

internal fun Choices.marked(): List<IndexedMedia> =
    marks.values.filter { it.choice == Choice.BIN }.map { it.media }

/** What can go to the bin of all that is marked, given the files as they were just read. */
internal fun Choices.checked(copies: Copies, readsLocation: Boolean): CheckedMarks {
    val marked = marked()
    val keys = marked.mapTo(mutableSetOf()) { it.key }
    val changed = copies.changed.mapTo(mutableSetOf()) { it.key }
    val unreadable = copies.unreadable.mapTo(mutableSetOf()) { it.key }
    val groupOf = copies.groups.flatMap { group -> group.map { it.key to group } }.toMap()
    val leaving = mutableListOf<Leaving>()
    val staying = mutableListOf<Pair<IndexedMedia, StayReason>>()
    for (media in marked) {
        val group = groupOf[media.key]
        // Only a file that is not marked can stay in place of the others. Without one, the first marked file stays.
        val copy = group?.let { files ->
            files.filter { it.key !in keys }.let { free -> free.firstOrNull { of(it) == Choice.KEEP } ?: free.firstOrNull() }
                ?: files.first()
        }
        val reason = when {
            media.key in changed -> StayReason.CHANGED
            media.key in unreadable -> StayReason.UNREADABLE
            copy == null -> if (hasCopies(media)) StayReason.NO_COPY else null
            !readsLocation -> StayReason.LOCATION
            copy.key == media.key -> StayReason.LAST_COPY
            else -> null
        }
        if (reason == null) leaving += Leaving(media, copy) else staying += media to reason
    }
    return CheckedMarks(leaving, staying)
}
