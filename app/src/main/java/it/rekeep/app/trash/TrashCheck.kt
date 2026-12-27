package it.rekeep.app.trash

import it.rekeep.app.categories.Copies
import it.rekeep.app.categories.MissingMedia
import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.review.Choice
import it.rekeep.app.review.Choices
import it.rekeep.app.review.MediaKey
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

    /** It looks like a copy, or can be one, but the system hides whether only one of them has the location. */
    LOCATION,

    /** An identical file went to the bin because this one stayed. */
    COPY_IN_BIN,
}

/** A file that can go, and the identical one that stays. Null when it never had a copy. */
data class Leaving(val media: IndexedMedia, val copy: IndexedMedia?)

data class CheckedMarks(
    val leaving: List<Leaving>,
    val staying: List<Pair<IndexedMedia, StayReason>>,
    /** Where a file that seems to have no copy can still have one. */
    val missing: MissingMedia = MissingMedia(),
) {
    /** Whether the user has to know something before the system asks. */
    val needsAttention get() = leaving.isEmpty() || staying.isNotEmpty() || !missing.isEmpty()
}

internal fun Choices.marked(): List<IndexedMedia> =
    marks.values.filter { it.choice == Choice.BIN }.map { it.media }

/**
 * What can go to the bin of all that is marked, given the files as they were just read. [relied] are the files
 * that stayed in place of others that are still in the bin.
 */
internal fun Choices.checked(copies: Copies, readsLocation: Boolean, relied: Set<MediaKey> = emptySet()): CheckedMarks {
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
            copy == null -> when {
                hasCopies(media) -> StayReason.NO_COPY
                media.key in relied -> StayReason.COPY_IN_BIN
                !readsLocation && copies.canHideOneOf(media) -> StayReason.LOCATION
                else -> null
            }
            !readsLocation -> StayReason.LOCATION
            // With another copy that stays, that one takes its place for the files in the bin too.
            copy.key == media.key -> StayReason.LAST_COPY
            else -> null
        }
        if (reason == null) leaving += Leaving(media, copy) else staying += media to reason
    }
    return CheckedMarks(leaving, staying, copies.missing)
}

/** Whether a copy of [media] can be among the files that were not compared. */
private fun Copies.canHideOneOf(media: IndexedMedia) =
    !missing.isEmpty() || (changed + unreadable).any { it.size == null || it.size == media.size }
