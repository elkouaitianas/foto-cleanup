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

/** A choice about the item as it was. If the item changes, the choice is no longer valid. */
data class Mark(val media: IndexedMedia, val choice: Choice)

/**
 * What the user decided, the same in every category. In each known group of identical files at least one is
 * never marked for the bin, whatever the category it is marked from.
 */
data class Choices(
    val marks: Map<MediaKey, Mark> = emptyMap(),
    val groups: List<List<IndexedMedia>> = emptyList(),
) {
    private val groupOf: Map<MediaKey, List<IndexedMedia>> by lazy {
        groups.flatMap { group -> group.map { it.key to group } }.toMap()
    }

    fun of(media: IndexedMedia): Choice? = marks[media.key]?.takeIf { it.media.isSameAs(media) }?.choice

    fun refusal(media: IndexedMedia): Refusal? = when {
        of(media) == Choice.KEEP -> Refusal.KEPT
        groupOf[media.key]?.none { it.key != media.key && of(it) != Choice.BIN } == true -> Refusal.LAST_COPY
        else -> null
    }

    /** Null removes the choice. Check [refusal] before marking for the bin. */
    fun with(items: List<IndexedMedia>, choice: Choice?): Choices {
        require(choice != Choice.BIN || (items.size == 1 && refusal(items.single()) == null))
        return copy(marks = if (choice == null) marks - items.map { it.key }.toSet()
        else marks + items.associate { it.key to Mark(it, choice) })
    }

    /** Puts earlier marks back, except those that would now leave a group without a file. */
    fun restored(earlier: Map<MediaKey, Mark?>): Choices = earlier.entries.fold(
        copy(marks = marks - earlier.keys),
    ) { choices, (key, mark) ->
        if (mark == null || (mark.choice == Choice.BIN && choices.refusal(mark.media) != null)) choices
        else choices.copy(marks = choices.marks + (key to mark))
    }

    /**
     * Uses the groups of a new report. A file that left its group may now be the only copy, so it is no longer
     * marked for the bin. Nor is the first file of a group that was marked as a whole before it was known.
     */
    fun withGroups(found: List<List<IndexedMedia>>): Choices {
        val inGroup = found.flatMapTo(mutableSetOf()) { group -> group.map { it.key } }
        val left = groupOf.keys - inGroup
        val kept = copy(marks = marks.filterNot { (key, mark) -> key in left && mark.choice == Choice.BIN }, groups = found)
        val full = found.filter { group -> group.all { kept.of(it) == Choice.BIN } }
        return kept.copy(marks = kept.marks - full.map { it.first().key }.toSet())
    }
}

/** The scan token is left out, because every scan changes it. */
internal fun IndexedMedia.isSameAs(other: IndexedMedia) =
    key == other.key && kind == other.kind && size == other.size && dateModified == other.dateModified &&
        generation == other.generation

/**
 * One line for each marked item, and for the other files of its group, because the protection of the last copy
 * must also hold in a new process. Only the values that are already in the index are written.
 */
internal fun Choices.encode(epoch: String): String = buildString {
    appendLine("$FORMAT|$epoch")
    val grouped = groups.filter { group -> group.any { it.key in marks } }
    grouped.forEachIndexed { index, group -> group.forEach { appendLine(line(index, marks[it.key]?.choice, it)) } }
    val written = grouped.flatMapTo(mutableSetOf()) { group -> group.map { it.key } }
    marks.filterKeys { it !in written }.values.forEach { appendLine(line(null, it.choice, it.media)) }
}

/** Null when it cannot be read whole, or belongs to an index from which something was removed. */
internal fun decodeChoices(text: String, epoch: String): Choices? = try {
    val lines = text.lines().dropLastWhile { it.isEmpty() }
    require(lines.firstOrNull() == "$FORMAT|$epoch")
    val marks = mutableMapOf<MediaKey, Mark>()
    val groups = sortedMapOf<Int, MutableList<IndexedMedia>>()
    for (line in lines.drop(1)) {
        val fields = line.split('|')
        require(fields.size == 8)
        val media = IndexedMedia(
            volume = fields[2], id = fields[3].toLong(), kind = MediaKind.valueOf(fields[4]),
            size = fields[5].optionalLong(), dateModified = fields[6].optionalLong(),
            generation = fields[7].optionalLong(), reconciliationToken = "",
        )
        if (fields[0].isNotEmpty()) groups.getOrPut(fields[0].toInt()) { mutableListOf() } += media
        if (fields[1].isNotEmpty()) marks[media.key] = Mark(media, Choice.valueOf(fields[1]))
    }
    Choices(marks, groups.values.toList())
} catch (_: IllegalArgumentException) {
    null
}

private fun line(group: Int?, choice: Choice?, media: IndexedMedia) = listOf(
    group, choice, media.volume, media.id, media.kind, media.size, media.dateModified, media.generation,
).joinToString("|") { it?.toString().orEmpty() }

private fun String.optionalLong(): Long? = if (isEmpty()) null else toLong()

private const val FORMAT = "rekeep-choices-1"
