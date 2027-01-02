package it.rekeep.app.review

import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.index.MediaKind

data class MediaKey(val volume: String, val id: Long)

internal val IndexedMedia.key get() = MediaKey(volume, id)

enum class Choice {
    /** Protected: it cannot be marked for the bin until the user removes this choice. */
    KEEP,

    /** Marked for the bin. Nothing is moved by marking. */
    BIN,
}

enum class Refusal { KEPT, LAST_COPY }

/** A choice about the item as it was. If the item changes, it is no longer marked for the bin. */
data class Mark(val media: IndexedMedia, val choice: Choice)

/**
 * What the user decided, the same in every category. In each known group of identical files at least one is
 * never marked for the bin, whatever the category it is marked from. A group is known until the next search,
 * also when a later check no longer shows it whole.
 */
class Choices private constructor(
    val marks: Map<MediaKey, Mark>,
    val groups: List<List<IndexedMedia>>,
    /** Files that the last check did not find in their group. They may be gone, so they protect no other copy. */
    val unconfirmed: Set<MediaKey>,
    /** Shared by all the choices about the same groups, because it takes time to build. */
    private val groupOf: Lazy<Map<MediaKey, List<IndexedMedia>>>,
    /**
     * The groups of the last search of similar photos. They protect no photo: the user only learns when none is left.
     * Here because the marks last as long.
     */
    val similar: List<List<IndexedMedia>>,
    /** What ReKeep moved from [similar] to the bin. It stays in its group, because it can come back. */
    val gone: Set<MediaKey>,
) {
    constructor(
        marks: Map<MediaKey, Mark> = emptyMap(),
        groups: List<List<IndexedMedia>> = emptyList(),
        unconfirmed: Set<MediaKey> = emptySet(),
        similar: List<List<IndexedMedia>> = emptyList(),
        gone: Set<MediaKey> = emptySet(),
    ) : this(
        marks, groups, unconfirmed, lazy { groups.flatMap { group -> group.map { it.key to group } }.toMap() }, similar, gone,
    )

    /** Groups of similar photos of which every one is marked for the bin. */
    val wholeGroups: Int by lazy { similar.count(::allMarked) }

    /** Whether this was the last photo of a similar group that the user had not marked. */
    fun endsAGroup(media: IndexedMedia): Boolean = similar.any { group -> group.any { it.key == media.key } && allMarked(group) }

    /** Also if a photo changed after the search, because the group is still about it. */
    private fun allMarked(group: List<IndexedMedia>) = group.filter { it.key !in gone }
        .let { left -> left.isNotEmpty() && left.all { marks[it.key]?.choice == Choice.BIN } }

    /**
     * Uses the groups of a new search. It does not see those of which at most one photo is out of the bin. Nor the
     * photos of a removed card: a group that was marked as a whole still has to warn.
     */
    fun withSimilar(found: List<List<IndexedMedia>>): Choices {
        val keys = found.flatMapTo(mutableSetOf()) { group -> group.map { it.key } }
        val unseen = similar.filter { group ->
            val left = group.filter { it.key !in gone }
            (left.size < 2 && left.size < group.size || allMarked(group)) && left.none { it.key in keys }
        }
        val now = unseen + found.map { group ->
            val own = group.mapTo(mutableSetOf()) { it.key }
            val away = similar.filter { old -> old.any { it.key in own } }.flatten().filter { it.key in gone && it.key !in own }
            group + away.distinctBy { it.key }
        }
        val known = now.flatMapTo(mutableSetOf()) { group -> group.map { it.key } }
        return Choices(marks, groups, unconfirmed, groupOf, now, (gone intersect known) - keys)
    }

    /** Whether other copies were found, also if they are no longer there. */
    fun hasCopies(media: IndexedMedia): Boolean = media.key in groupOf.value

    /** After these files moved to the bin, or came [back]. Until a new search they protect no copy of theirs. */
    fun without(moved: Set<MediaKey>, back: Set<MediaKey> = emptySet()): Choices =
        Choices(
            marks - moved, groups, unconfirmed + (moved intersect groupOf.value.keys), groupOf,
            similar, gone + (moved - back).filter { key -> similar.any { group -> group.any { it.key == key } } } - back,
        ).withACopyLeft()

    fun of(media: IndexedMedia): Choice? = marks.choiceOf(media)

    /** Whether all of these are marked for the bin. */
    fun marksAll(items: List<IndexedMedia>): Boolean = items.all { of(it) == Choice.BIN }

    fun refusal(media: IndexedMedia): Refusal? = marks.refusal(media)

    /** Null removes the choice. Check [refusal] before marking for the bin. */
    fun with(items: List<IndexedMedia>, choice: Choice?): Choices {
        require(choice != Choice.BIN || (items.size == 1 && refusal(items.single()) == null))
        return withMarks(if (choice == null) marks - items.map { it.key }.toSet()
        else marks + items.associate { it.key to Mark(it, choice) })
    }

    /** Puts earlier marks back, except those that would now leave a group without a file. */
    fun restored(earlier: Map<MediaKey, Mark?>): Choices {
        val result = marks.toMutableMap()
        result -= earlier.keys
        for ((key, mark) in earlier) {
            if (mark != null && (mark.choice == Choice.KEEP || result.refusal(mark.media) == null)) result[key] = mark
        }
        return withMarks(result)
    }

    /** Whether a file that was confirmed in a known group is in none of these. */
    fun losesSomeOf(found: List<List<IndexedMedia>>): Boolean = (left(found) - unconfirmed).isNotEmpty()

    /** Without what was marked for the bin before a change of these files. */
    fun withCurrent(items: List<IndexedMedia>): Choices {
        val changed = items.filter { marks[it.key]?.choice == Choice.BIN && of(it) == null }
        return if (changed.isEmpty()) this else withMarks(marks - changed.map { it.key }.toSet())
    }

    /**
     * Uses the groups of a new search. A file that left its group may now be the only copy, so it is no longer
     * marked for the bin. Nor is one file of a group that was marked as a whole before it was known.
     */
    fun withGroups(found: List<List<IndexedMedia>>): Choices =
        Choices(marks.withoutBin(left(found)), found, similar = similar, gone = gone).withCurrent(found.flatten()).withACopyLeft()

    /** Uses what a check of the known groups still found. The files keep their group, because they still exist. */
    fun withConfirmed(found: List<List<IndexedMedia>>): Choices {
        val left = left(found)
        return Choices(marks.withoutBin(left - unconfirmed), groups, left, groupOf, similar, gone)
            .withCurrent(found.flatten()).withACopyLeft()
    }

    private fun withACopyLeft(): Choices {
        val released = groups.flatMapTo(mutableSetOf()) { group ->
            val confirmed = group.filter { it.key !in unconfirmed }
            when {
                confirmed.any { marks[it.key]?.choice != Choice.BIN } -> emptyList()
                confirmed.isNotEmpty() -> listOf(confirmed.lasting()!!.key)
                else -> group.map { it.key }
            }
        }
        return if (released.isEmpty()) this else withMarks(marks.withoutBin(released))
    }

    private fun Map<MediaKey, Mark>.withoutBin(keys: Set<MediaKey>) =
        filterNot { (key, mark) -> key in keys && mark.choice == Choice.BIN }

    override fun equals(other: Any?) = other is Choices && marks == other.marks && groups == other.groups &&
        unconfirmed == other.unconfirmed && similar == other.similar && gone == other.gone

    override fun hashCode() = marks.hashCode()

    private fun withMarks(marks: Map<MediaKey, Mark>) = Choices(marks, groups, unconfirmed, groupOf, similar, gone)

    private fun left(found: List<List<IndexedMedia>>): Set<MediaKey> =
        groupOf.value.keys - found.flatMapTo(mutableSetOf()) { group -> group.map { it.key } }

    /** The group can know a copy as it was before or after a change, so its marks count for any version. */
    private fun Map<MediaKey, Mark>.refusal(media: IndexedMedia): Refusal? = when {
        choiceOf(media) == Choice.KEEP -> Refusal.KEPT
        groupOf.value[media.key]?.none {
            it.key != media.key && it.key !in unconfirmed && this[it.key]?.choice != Choice.BIN
        } == true -> Refusal.LAST_COPY
        else -> null
    }

    /** A kept file stays kept also after a change, because the user has not said otherwise. */
    private fun Map<MediaKey, Mark>.choiceOf(media: IndexedMedia): Choice? =
        this[media.key]?.takeIf { it.choice == Choice.KEEP || it.media.isSameAs(media) }?.choice
}

/** The memory of the phone is always there, unlike a card. */
internal fun List<IndexedMedia>.lasting() = firstOrNull { it.volume == PHONE } ?: firstOrNull()

/** MediaStore.VOLUME_EXTERNAL_PRIMARY, which has this name since Android 10. */
private const val PHONE = "external_primary"

/** The scan token is left out, because every scan changes it. */
internal fun IndexedMedia.isSameAs(other: IndexedMedia) =
    key == other.key && kind == other.kind && size == other.size && dateModified == other.dateModified &&
        generation == other.generation

/**
 * One line for each marked item and for each file of a known group, because the protection of the last copy must
 * also hold in a new process. So must the warning about the similar photos, which have lines of their own.
 * Only the values that are already in the index are written.
 */
internal fun Choices.encode(epoch: String): String {
    val written = groups.flatMapTo(mutableSetOf()) { group -> group.map { it.key } }
    val lines = groups.flatMapIndexed { index, group ->
        group.map { line(index, marks[it.key], it) + if (it.key in unconfirmed) "|?" else "|" }
    } + marks.filterKeys { it !in written }.values.map { line(null, it, it.media) + "|" } + similar.flatMapIndexed { index, group ->
        group.map { SIMILAR + line(index, null, it) + if (it.key in gone) "|?" else "|" }
    }
    return (listOf("$FORMAT|$epoch|${lines.size}") + lines).joinToString("\n", postfix = "\n")
}

/** Null when it cannot be read whole, or belongs to an index from which something was removed. */
internal fun decodeChoices(text: String, epoch: String): Choices? = try {
    val lines = text.lines().dropLastWhile { it.isEmpty() }
    require(lines.firstOrNull() == "$FORMAT|$epoch|${lines.size - 1}")
    val marks = mutableMapOf<MediaKey, Mark>()
    val unconfirmed = mutableSetOf<MediaKey>()
    val groups = sortedMapOf<Int, MutableList<IndexedMedia>>()
    val similar = sortedMapOf<Int, MutableList<IndexedMedia>>()
    val gone = mutableSetOf<MediaKey>()
    for (line in lines.drop(1)) {
        val fields = line.split('|')
        require(fields.size == 9 && fields[8] in setOf("", "?"))
        val media = IndexedMedia(
            volume = fields[2], id = fields[3].toLong(), kind = MediaKind.valueOf(fields[4]),
            size = fields[5].optionalLong(), dateModified = fields[6].optionalLong(),
            generation = fields[7].optionalLong(), reconciliationToken = "",
        )
        if (fields[0].startsWith(SIMILAR)) {
            similar.getOrPut(fields[0].removePrefix(SIMILAR).toInt()) { mutableListOf() } += media
            if (fields[8].isNotEmpty()) gone += media.key
            continue
        }
        if (fields[0].isNotEmpty()) groups.getOrPut(fields[0].toInt()) { mutableListOf() } += media
        if (fields[8].isNotEmpty()) unconfirmed += media.key
        if (fields[1].isNotEmpty()) marks[media.key] = Mark(media, Choice.valueOf(fields[1]))
    }
    Choices(marks, groups.values.toList(), unconfirmed, similar.values.toList(), gone)
} catch (_: IllegalArgumentException) {
    null
}

/** The mark can be about the file before a change, and only that one says whether the mark still holds. */
private fun line(group: Int?, mark: Mark?, media: IndexedMedia) = (mark?.media ?: media).let { listOf(
    group, mark?.choice, it.volume, it.id, it.kind, it.size, it.dateModified, it.generation,
) }.joinToString("|") { it?.toString().orEmpty() }

private fun String.optionalLong(): Long? = if (isEmpty()) null else toLong()

private const val FORMAT = "rekeep-choices-2"

/** Before the number of the group. Earlier versions did not write such lines. */
private const val SIMILAR = "~"
