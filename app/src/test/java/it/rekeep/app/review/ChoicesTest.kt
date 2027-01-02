package it.rekeep.app.review

import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.index.MediaKind
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChoicesTest {
    private fun photo(id: Long, size: Long? = 10, token: String = "t", generation: Long? = null) =
        IndexedMedia("card", id, MediaKind.IMAGE, size, 5, generation, token)

    private val items = (1L..6L).map { photo(it) }
    private val grouped = Choices().withGroups(listOf(items.take(3), items.subList(3, 5)))

    @Test
    fun theLastCopyIsNeverMarked() {
        val two = grouped.with(listOf(items[0]), Choice.BIN).with(listOf(items[1]), Choice.BIN)
        assertEquals(Refusal.LAST_COPY, two.refusal(items[2]))
        // Outside a group there is nothing to protect.
        assertNull(two.refusal(items[5]))
        assertNull(two.with(listOf(items[0]), null).refusal(items[2]))
    }

    @Test
    fun aKeptItemIsProtectedUntilTheChoiceIsRemoved() {
        val kept = grouped.with(listOf(items[5]), Choice.KEEP)
        assertEquals(Refusal.KEPT, kept.refusal(items[5]))
        assertNull(kept.with(listOf(items[5]), null).refusal(items[5]))
    }

    /** Until a new search a file that moved, or came back, does not count as the copy that stays. */
    @Test
    fun aMovedFileProtectsNoCopy() {
        val moved = grouped.with(listOf(items[0]), Choice.BIN).without(setOf(items[0].key))
        assertNull(moved.of(items[0]))
        assertNull(moved.refusal(items[1]))
        assertEquals(Refusal.LAST_COPY, moved.with(listOf(items[1]), Choice.BIN).refusal(items[2]))
        // A mark that would now take the last copy is removed.
        val marked = grouped.with(listOf(items[3]), Choice.BIN).without(setOf(items[4].key))
        assertNull(marked.of(items[3]))
        assertEquals(Refusal.LAST_COPY, marked.refusal(items[3]))
    }

    /** A photo in the bin does not hide that all the others of its group are marked, also after a search of the copies. */
    @Test
    fun aPhotoInTheBinStaysOutOfTheCount() {
        val searched = grouped.withSimilar(listOf(listOf(items[3], items[4], items[5]))).without(setOf(items[5].key))
        val known = searched.groups
        for (choices in listOf(searched, searched.withGroups(emptyList()), searched.withGroups(known.take(1)), searched.withConfirmed(known.take(1)))) {
            assertEquals(setOf(items[5].key), choices.gone)
            val marked = choices.withGroups(emptyList()).with(listOf(items[3]), Choice.BIN)
            assertEquals(0, marked.wholeGroups)
            assertEquals(1, marked.with(listOf(items[4]), Choice.BIN).wholeGroups)
        }
    }

    /** Whatever the user does, every known group keeps a file, also when files change and in a new process. */
    @Test
    fun noSequenceBreaksTheProtections() {
        repeat(300) { seed ->
            val random = Random(seed)
            var choices = grouped
            val history = mutableListOf<Map<MediaKey, Mark?>>()
            val items = items.toMutableList()
            repeat(60) { step ->
                if (random.nextInt(5) == 0) {
                    val changed = random.nextInt(items.size)
                    items[changed] = photo(items[changed].id, generation = step.toLong())
                }
                if (random.nextInt(10) == 0) choices = decodeChoices(choices.encode("e"), "e")!!
                if (random.nextInt(5) == 0) choices = choices.withCurrent(items.shuffled(random).take(3))
                val item = items.random(random)
                val before = choices
                when (random.nextInt(5)) {
                    0, 1 -> if (choices.refusal(item) == null) choices = choices.with(listOf(item), Choice.BIN)
                    2 -> choices = choices.with(listOf(item), Choice.KEEP)
                    3 -> choices = choices.with(choices.groups.random(random), listOf(Choice.KEEP, null).random(random))
                    4 -> history.removeLastOrNull()?.let { choices = choices.restored(it) }
                }
                if (choices !== before) history += items.associate { it.key to before.marks[it.key] }
                if (random.nextInt(10) == 0) {
                    val shuffled = items.shuffled(random)
                    choices = choices.withGroups(listOf(shuffled.take(2), shuffled.subList(2, 5)))
                }
                if (random.nextInt(8) == 0) {
                    // Some files are not confirmed, and a group with one file left is not shown.
                    choices = choices.withConfirmed(choices.groups.map { group -> group.filter { random.nextInt(3) > 0 } }.filter { it.size > 1 })
                }
                for (group in choices.groups) {
                    // A copy that may be gone does not count.
                    val safe = group.any { it.key !in choices.unconfirmed && choices.marks[it.key]?.choice != Choice.BIN }
                    assertTrue("$seed", safe || group.none { choices.marks[it.key]?.choice == Choice.BIN })
                    val current = items.filter { item -> group.any { it.key == item.key } }
                    assertTrue("$seed", current.any { choices.of(it) != Choice.BIN })
                }
            }
        }
    }

    @Test
    fun theCopyInThePhoneStaysWhenAllWereMarked() {
        val phone = photo(7).copy(volume = "external_primary")
        val both = listOf(items[0], phone)
        val marked = Choices(both.associate { it.key to Mark(it, Choice.BIN) }).withGroups(listOf(both))
        assertEquals(setOf(items[0].key), marked.marks.keys)
    }

    @Test
    fun aChangedCopyStillCountsAsMarked() {
        val changed = photo(4, generation = 2)
        // The group still knows the copy as it was.
        assertEquals(Refusal.LAST_COPY, grouped.with(listOf(changed), Choice.BIN).refusal(items[4]))

        // The group is new and the mark is not: the mark must go, and must not be saved in place of the copy.
        val renewed = grouped.with(listOf(items[3]), Choice.BIN).withGroups(listOf(listOf(changed, items[4])))
        assertEquals(emptyMap<MediaKey, Mark>(), renewed.marks)
        val read = decodeChoices(renewed.encode("e"), "e")!!
        assertEquals(renewed.groups.flatten().map { it.generation }, read.groups.flatten().map { it.generation })
        assertEquals(Refusal.LAST_COPY, read.with(listOf(changed), Choice.BIN).refusal(items[4]))
    }

    /** Files that a check leaves out can still exist, or come back. */
    @Test
    fun aGroupIsKnownUntilTheNextSearch() {
        val marked = grouped.with(listOf(items[3]), Choice.BIN)
        val checked = marked.withConfirmed(listOf(items.take(3)))
        // Nothing says which of the two still exists, so none of them can go.
        assertNull(checked.of(items[3]))
        for (choices in listOf(checked, decodeChoices(checked.encode("e"), "e")!!)) {
            assertEquals(listOf(Refusal.LAST_COPY, Refusal.LAST_COPY), items.subList(3, 5).map(choices::refusal))
            assertNull(choices.refusal(items[0]))
        }
        // Of three copies one is not confirmed. It can be marked, but it protects no other.
        val two = grouped.withConfirmed(listOf(items.take(2))).with(listOf(items[0]), Choice.BIN)
        assertEquals(listOf(Refusal.LAST_COPY, null), listOf(items[1], items[2]).map(two::refusal))

        // What was marked before may now be the only copy.
        assertNull(grouped.with(listOf(items[2]), Choice.BIN).withConfirmed(listOf(items.take(2))).of(items[2]))

        assertNull(checked.withConfirmed(checked.groups).refusal(items[3]))
        assertNull(checked.withGroups(listOf(items.take(3))).refusal(items[3]))
    }

    @Test
    fun aChoiceIsAboutTheItemAsItWas() {
        val marked = Choices().with(listOf(items[0]), Choice.BIN).with(listOf(items[1]), Choice.KEEP)
        assertEquals(Choice.BIN, marked.of(photo(1, token = "later")))
        assertNull(marked.of(photo(1, size = 11)))
        // A protection stays until the user removes it.
        assertEquals(Refusal.KEPT, marked.refusal(photo(2, size = 11)))
        assertEquals(Choice.KEEP, decodeChoices(marked.encode("e"), "e")!!.of(photo(2, size = 11)))
    }

    @Test
    fun newGroupsReleaseWhatMayNowBeTheOnlyCopy() {
        val marked = grouped.with(listOf(items[0]), Choice.BIN).with(listOf(items[3]), Choice.BIN)
            .with(listOf(items[4]), Choice.KEEP)
        // The other files of the second group are gone, and the first one lost a file.
        val later = marked.withGroups(listOf(items.take(2)))
        assertEquals(setOf(items[0].key, items[4].key), later.marks.keys)

        // Marked as screenshots before anything was compared.
        val before = Choices().with(listOf(items[0]), Choice.BIN).with(listOf(items[1]), Choice.BIN)
        val found = before.withGroups(listOf(items.take(2)))
        assertEquals(listOf(null, Choice.BIN), items.take(2).map(found::of))
    }

    @Test
    fun savedChoicesKeepTheirGroups() {
        val choices = grouped.with(listOf(items[0]), Choice.BIN).with(listOf(items[1]), Choice.BIN)
            .with(listOf(photo(9, size = null)), Choice.KEEP)
        val read = requireNotNull(decodeChoices(choices.encode("epoch"), "epoch"))
        assertEquals(choices.marks.mapValues { it.value.choice }, read.marks.mapValues { it.value.choice })
        assertEquals(Choice.KEEP, read.of(photo(9, size = null)))
        assertEquals(Refusal.LAST_COPY, read.refusal(items[2]))
        assertNull(read.refusal(items[3]))
        // Nothing was chosen in the second group, but it is protected as well.
        assertEquals(Refusal.LAST_COPY, read.with(listOf(items[3]), Choice.BIN).refusal(items[4]))
    }

    @Test
    fun damagedOrOlderFilesAreNotRead() {
        val text = Choices().with(listOf(items[0]), Choice.BIN).encode("epoch")
        assertNull(decodeChoices(text, "another"))
        // Without its last line a file would look complete.
        val group = grouped.with(listOf(items[0]), Choice.BIN).encode("epoch")
        assertNull(decodeChoices(group.trimEnd().substringBeforeLast('\n') + "\n", "epoch"))
        for (bad in listOf("", "x", text.trimEnd().dropLast(3), text.replace("BIN", "DELETE"), text.replace("|1|", "|one|"))) {
            assertNull(bad, decodeChoices(bad, "epoch"))
        }
        assertEquals(Choices(), decodeChoices(Choices().encode("epoch"), "epoch"))
    }
}
