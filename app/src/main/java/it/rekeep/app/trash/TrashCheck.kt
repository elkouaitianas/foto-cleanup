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

    /** An identical file is in the bin, and no other copy is left. */
    COPY_IN_BIN,
}

/** A file that can go, and the identical one that stays. Null when it never had a copy. */
data class Leaving(val media: IndexedMedia, val copy: IndexedMedia?)

data class CheckedMarks(
    val leaving: List<Leaving>,
    val staying: List<Pair<IndexedMedia, StayReason>>,
    /** Where a file that seems to have no copy can still have one. */
    val missing: MissingMedia = MissingMedia(),
    /** How many [leaving] have no known copy, while a file that can be one could not be read. */
    val unsure: Int = 0,
) {
    /** Whether the user has to know something before the system asks. */
    val needsAttention get() = leaving.isEmpty() || staying.isNotEmpty() || !missing.isEmpty() || unsure > 0

    /** What was checked in more than one part. */
    operator fun plus(other: CheckedMarks) = CheckedMarks(
        leaving + other.leaving, staying + other.staying,
        MissingMedia(
            missing.unfinished + other.missing.unfinished, missing.outdated + other.missing.outdated,
            missing.denied + other.missing.denied, missing.selected + other.missing.selected,
            missing.detached + other.missing.detached,
        ),
        unsure + other.unsure,
    )

    /** Keeps the files that seemed to have a copy during the reading, and now do not, for any other reason. */
    fun stayingUnless(alone: Set<MediaKey>): CheckedMarks {
        val (surprise, rest) = leaving.partition { it.copy == null && it.media.key !in alone }
        return copy(leaving = rest, staying = staying + surprise.map { it.media to StayReason.NO_COPY })
    }
}

internal fun Choices.marked(): List<IndexedMedia> =
    marks.values.filter { it.choice == Choice.BIN }.map { it.media }

/**
 * What can go to the bin of these marked [items], given the files as they were just read. [relied] are the files
 * of which an identical one is still in the bin.
 */
internal fun Choices.checked(
    copies: Copies,
    readsLocation: Boolean,
    relied: Set<MediaKey> = emptySet(),
    items: List<IndexedMedia> = marked(),
): CheckedMarks {
    val keys = marked().mapTo(mutableSetOf()) { it.key }
    val unknown = (copies.changed + copies.unreadable).mapTo(mutableSetOf()) { it.size }
    val changed = copies.changed.mapTo(mutableSetOf()) { it.key }
    val unreadable = copies.unreadable.mapTo(mutableSetOf()) { it.key }
    val groupOf = copies.groups.flatMap { group -> group.map { it.key to group } }.toMap()
    val leaving = mutableListOf<Leaving>()
    val staying = mutableListOf<Pair<IndexedMedia, StayReason>>()
    for (media in items) {
        val group = groupOf[media.key]
        // Only a file that is not marked can stay in place of the others. Without one, the first marked file stays.
        val copy = group?.let { files ->
            files.filter { it.key !in keys }.let { free -> free.firstOrNull { of(it) == Choice.KEEP } ?: free.lasting() }
                ?: files.lasting()
        }
        val reason = when {
            media.key in changed -> StayReason.CHANGED
            media.key in unreadable -> StayReason.UNREADABLE
            copy == null -> when {
                hasCopies(media) -> StayReason.NO_COPY
                media.key in relied -> StayReason.COPY_IN_BIN
                !readsLocation && (!copies.missing.isEmpty() || media.mayBeAmong(unknown)) -> StayReason.LOCATION
                else -> null
            }
            !readsLocation -> StayReason.LOCATION
            // With another copy that stays, that one takes its place for the files in the bin too.
            copy.key == media.key -> StayReason.LAST_COPY
            else -> null
        }
        if (reason == null) leaving += Leaving(media, copy) else staying += media to reason
    }
    return CheckedMarks(
        leaving, staying, copies.missing, unsure = leaving.count { it.copy == null && it.media.mayBeAmong(unknown) },
    )
}

/** Whether a copy of this file can be among others of these sizes. */
private fun IndexedMedia.mayBeAmong(sizes: Set<Long?>) = null in sizes || size in sizes

/** The memory of the phone is always there, unlike a card. */
private fun List<IndexedMedia>.lasting() = firstOrNull { it.volume == PHONE } ?: firstOrNull()

/** MediaStore.VOLUME_EXTERNAL_PRIMARY, which has this name since Android 10. */
private const val PHONE = "external_primary"
