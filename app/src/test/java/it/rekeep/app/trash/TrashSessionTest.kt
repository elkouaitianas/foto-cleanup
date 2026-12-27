package it.rekeep.app.trash

import it.rekeep.app.categories.Copies
import it.rekeep.app.categories.MissingMedia
import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.index.MediaKind
import it.rekeep.app.review.Choice
import it.rekeep.app.review.Choices
import it.rekeep.app.review.Mark
import it.rekeep.app.review.MediaKey
import it.rekeep.app.review.key
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrashSessionTest {
    /** 1, 2 and 3 are identical, 4 and 5 too, and 6 has no copy. */
    private val items = (1L..6L).map { IndexedMedia("card", it, MediaKind.IMAGE, 10, 5, 1, "") }
    private val source = Source()
    private val log = Log()
    private val review = Review()
    private var changes = 0
    private var session = session()
    private val step get() = session.state.value.step

    private fun session() = TrashSession(CoroutineScope(Dispatchers.Unconfined), source, log, review) { changes++ }

    private fun mark(vararg ids: Int, known: Boolean = true) {
        review.choices = Choices(
            ids.associate { items[it - 1].key to Mark(items[it - 1], Choice.BIN) },
            if (known) source.groups else emptyList(),
        )
    }

    private fun ids(files: List<IndexedMedia>) = files.map { it.id.toInt() }

    private fun atRisk() = ids(session.state.value.atRisk.map { it.media })

    /** What the user sees after the check. */
    private fun checked(): Pair<List<Int>, Map<Int, StayReason>> = (step as TrashStep.Checked).marks.let { marks ->
        ids(marks.leaving.map { it.media }) to marks.staying.associate { (media, reason) -> media.id.toInt() to reason }
    }

    /** The user agrees in the system dialog, or closes it. */
    private fun answer(vararg moved: Int, place: Place = Place.BIN) {
        assertTrue(session.launching())
        moved.forEach { source.places[items[it - 1].key] = place }
        session.answered()
    }

    @Test
    fun verifiedFilesAreAskedAtOnceAndLeaveTheReview() {
        mark(1, 2, 6)
        session.move()
        assertEquals(listOf(1, 2, 6), ids((step as TrashStep.Asking).items))
        // Written before the dialog, with the copy that stays.
        assertEquals(listOf(Asked.TRASH), log.saved.map { it.asked }.distinct())
        assertEquals(listOf(3L, 3L, null), log.saved.map { it.copy?.id })
        assertEquals(0, changes)

        answer(1, 2, 6)
        assertEquals(TrashStep.Moved(3, 0), step)
        assertEquals(items.filter { it.id in setOf(1L, 2L, 6L) }.map { it.key }.toSet(), review.moved.single())
        assertEquals(1, changes)
        assertEquals(listOf(1, 2, 6), ids(session.state.value.inBin.map { it.media }))
    }

    @Test
    fun aRefusalMovesNothing() {
        mark(1)
        session.move()
        answer()
        assertEquals(TrashStep.Moved(0, 1), step)
        assertEquals(emptyList<Any>(), review.moved)
        assertEquals(0, changes)
        assertEquals(emptyList<TrashEntry>(), log.saved)
        // The marks are still there for another try.
        session.move()
        assertTrue(step is TrashStep.Asking)
    }

    @Test
    fun oneCopyAlwaysStays() {
        // Also when all were marked before the group was known.
        mark(1, 2, 3, 4, 5, known = false)
        session.move()
        assertEquals(listOf(2, 3, 5) to mapOf(1 to StayReason.LAST_COPY, 4 to StayReason.LAST_COPY), checked())
    }

    @Test
    fun aKeptCopyIsTheOneThatStays() {
        mark(1)
        review.choices = Choices(review.choices.marks + (items[2].key to Mark(items[2], Choice.KEEP)), source.groups)
        session.move()
        assertEquals(3L, log.saved.single().copy?.id)
    }

    @Test
    fun whatCannotBeVerifiedStays() {
        mark(1, 4, 5, 6)
        source.changed = setOf(items[0])
        source.unreadable = setOf(items[5])
        // The copies of 4 and 5 are gone, for example with their card.
        source.found = listOf(items.subList(1, 3))
        session.move()
        assertEquals(emptyList<Int>() to mapOf(
            1 to StayReason.CHANGED, 4 to StayReason.NO_COPY, 5 to StayReason.NO_COPY, 6 to StayReason.UNREADABLE,
        ), checked())
        // Nothing can go, so there is nothing to ask.
        session.move()
        assertTrue(step is TrashStep.Checked)
        assertEquals(emptyList<TrashEntry>(), log.saved)
    }

    @Test
    fun withoutTheLocationOnlyFilesWithoutCopiesGo() {
        source.location = false
        mark(1, 6)
        session.move()
        assertEquals(listOf(6) to mapOf(1 to StayReason.LOCATION), checked())
        // Also for a copy that no earlier search knew.
        mark(1, known = false)
        session.move()
        assertEquals(emptyList<Int>() to mapOf(1 to StayReason.LOCATION), checked())
    }

    @Test
    fun theFilesAreReadAgainRightBeforeTheDialog() {
        mark(1, 4, 5)
        session.move()
        assertEquals(listOf(1, 5) to mapOf(4 to StayReason.LAST_COPY), checked())
        assertEquals(1, source.checks)
        // One more file stays, so the user decides again.
        source.changed = setOf(items[0])
        source.found = listOf(items.subList(3, 5))
        session.move()
        assertEquals(listOf(5) to mapOf(1 to StayReason.CHANGED, 4 to StayReason.LAST_COPY), checked())
        session.move()
        assertEquals(3, source.checks)
        assertEquals(listOf(5), ids((step as TrashStep.Asking).items))
    }

    @Test
    fun aLostCopyIsTold() {
        mark(1, 4)
        session.move()
        source.closed = setOf(items[1])
        answer(1, 4)
        val moved = step as TrashStep.Moved
        assertEquals(2, moved.count)
        assertEquals(listOf(1), atRisk())
        session.restore(session.state.value.atRisk)
        // A refusal does not hide the warning, and a return to the page neither.
        answer()
        assertEquals(TrashStep.Restored(0, 1), step)
        assertEquals(listOf(1), atRisk())
        session.close()
        session.resume()
        assertEquals(listOf(1), atRisk())
        session.restore(session.state.value.atRisk)
        assertEquals(TrashStep.Asking(listOf(items[0]), Asked.RESTORE), step)
        answer(1, place = Place.SHOWN)
        assertEquals(TrashStep.Restored(1, 0), step)
        assertEquals(emptyList<Int>(), atRisk())
        assertEquals(listOf(4), ids(session.state.value.inBin.map { it.media }))
    }

    @Test
    fun aRestoreCanBeRefused() {
        mark(1)
        session.move()
        answer(1)
        session.restore(session.state.value.inBin)
        answer()
        assertEquals(TrashStep.Restored(0, 1), step)
        assertEquals(listOf(1), ids(session.state.value.inBin.map { it.media }))
        assertEquals(listOf<Asked?>(null), log.saved.map { it.asked })
    }

    @Test
    fun aPartialMoveIsToldAsItIs() {
        mark(1, 6)
        session.move()
        answer(6)
        assertEquals(TrashStep.Moved(1, 1), step)
        assertEquals(setOf(items[5].key), review.moved.single())
    }

    @Test
    fun aNewProcessFindsWhatMoved() {
        mark(1, 6)
        session.move()
        assertTrue(session.launching())
        // The process ends with the dialog open, and no answer ever arrives.
        items.filter { it.id in setOf(1L, 6L) }.forEach { source.places[it.key] = Place.BIN }
        source.closed = setOf(items[1])
        session = session()
        session.resume()
        assertTrue(session.state.value.open)
        assertEquals(2, (step as TrashStep.Moved).count)
        assertEquals(listOf(1), atRisk())
        assertEquals(1, changes)
        // Only once.
        session.resume()
        assertEquals(1, changes)
        session.answered()
        assertEquals(2, (step as TrashStep.Moved).count)
    }

    @Test
    fun aNewProcessWithTheDialogStillOpenWaits() {
        mark(1)
        session.move()
        session.launching()
        session = session()
        session.resume()
        assertEquals(TrashStep.Idle, step)
        source.places[items[0].key] = Place.BIN
        session.answered()
        assertEquals(TrashStep.Moved(1, 0), step)
    }

    @Test
    fun anOutcomeThatCannotBeReadIsNotGuessed() {
        mark(1)
        session.move()
        source.failure = IllegalStateException()
        answer(1)
        assertEquals(TrashStep.Failed(asked = true), step)
        assertEquals(emptyList<Any>(), review.moved)
        source.failure = null
        session.resume()
        assertEquals(TrashStep.Moved(1, 0), step)
    }

    @Test
    fun nothingIsAskedWithoutTheWrittenList() {
        mark(1)
        log.failure = IOException()
        session.move()
        assertEquals(TrashStep.Failed(asked = false), step)
        assertFalse(session.launching())
    }

    @Test
    fun aRequestThatWaitedIsCheckedAgain() {
        mark(1)
        session.move()
        // The app left the screen before the dialog opened. Nothing changed in a short time.
        source.time = TrashSession.MAX_WAIT
        session.resume()
        assertEquals(1, source.checks)
        assertEquals(listOf(1), ids((step as TrashStep.Asking).items))
        // After a long one the files are read again.
        source.time++
        session.resume()
        assertEquals(2, source.checks)
        assertTrue(step is TrashStep.Asking)
        // Also when the copy that stays changed.
        source.lost = setOf(items[1])
        source.whileReading = { source.lost = emptySet(); source.found = emptyList() }
        session.resume()
        assertEquals(3, source.checks)
        assertEquals(emptyList<Int>() to mapOf(1 to StayReason.NO_COPY), checked())
        source.found = null
        source.whileReading = {}
        session.move()
        assertEquals(4, source.checks)
        assertTrue(step is TrashStep.Asking)
        // And when the location is no longer read.
        source.location = false
        session.resume()
        assertEquals(emptyList<Int>() to mapOf(1 to StayReason.LOCATION), checked())
        source.location = true
        session.move()
        assertEquals(6, source.checks)
        // The dialog opens once, also with a new activity.
        assertTrue(session.launching())
        assertFalse(session.launching())
        session.resume()
        assertEquals(6, source.checks)
    }

    @Test
    fun leavingThePageStopsTheCheck() {
        mark(1)
        source.gate = CompletableDeferred()
        session.open()
        session.move()
        assertEquals(TrashStep.Checking(1, 3), step)
        assertTrue(session.close())
        source.gate!!.complete(Unit)
        assertEquals(TrashStep.Idle, step)
        assertFalse(session.close())
        assertEquals(emptyList<TrashEntry>(), log.saved)
    }

    @Test
    fun theSystemReceivesALimitedNumberOfFiles() {
        val many = (1L..TrashSession.MAX_ITEMS + 5L).map { items[0].copy(id = it) }
        review.choices = Choices(many.associate { it.key to Mark(it, Choice.BIN) })
        source.found = emptyList()
        session.move()
        assertEquals(TrashSession.MAX_ITEMS, (step as TrashStep.Asking).items.size)
        // The others are not read for this request.
        assertEquals(listOf(TrashSession.MAX_ITEMS), source.read)
    }

    @Test
    fun filesThatStayDoNotHoldBackTheOthers() {
        val many = (1L..TrashSession.MAX_ITEMS + 5L).map { items[0].copy(id = it) }
        review.choices = Choices(many.associate { it.key to Mark(it, Choice.BIN) })
        source.found = emptyList()
        source.binned = many.take(TrashSession.MAX_ITEMS).mapTo(mutableSetOf()) { it.key }
        session.move()
        val marks = (step as TrashStep.Checked).marks
        assertEquals(5 to TrashSession.MAX_ITEMS, marks.leaving.size to marks.staying.size)
        session.move()
        answer(*IntArray(0))
        // They are read last from now on.
        source.read.clear()
        session.move()
        assertEquals(5, (step as TrashStep.Checked).marks.leaving.size)
        assertEquals(1, source.read.size)
    }

    @Test
    fun aCopyInTheBinOfAndroidCountsWithoutTheList() {
        source.found = emptyList()
        source.binned = setOf(items[0].key)
        mark(1, 6, known = false)
        for (damaged in listOf(false, true)) {
            log.damaged = damaged
            session.move()
            assertEquals(listOf(6) to mapOf(1 to StayReason.COPY_IN_BIN), checked())
            session.forgetCheck()
        }
        // With another copy that stays, it can go.
        log.damaged = false
        source.found = null
        session.move()
        assertEquals(listOf(1, 6), ids((step as TrashStep.Asking).items))
    }

    @Test
    fun aFileThatCannotBeSeenKeepsItsPossibleCopies() {
        mark(1)
        session.move()
        answer(1)
        // The card with 1 is removed, and another app changes 2. Only 3 is still identical to 1.
        source.places[items[0].key] = Place.AWAY
        source.edited = setOf(items[1].key)
        source.found = emptyList()
        mark(3, known = false)
        session.move()
        assertEquals(emptyList<Int>() to mapOf(3 to StayReason.COPY_IN_BIN), checked())
        // One of another size is no copy.
        val other = items[5].copy(size = 11)
        review.choices = Choices(mapOf(other.key to Mark(other, Choice.BIN)))
        session.move()
        assertEquals(listOf(6), ids((step as TrashStep.Asking).items))
        answer()
        // With the copy that stayed, the others are free.
        source.edited = emptySet()
        mark(3, known = false)
        session.move()
        assertEquals(listOf(3), ids((step as TrashStep.Asking).items))
    }

    @Test
    fun aFileThatCannotBeSeenAndHadNoCopyKeepsThoseOfItsSize() {
        source.found = emptyList()
        mark(6)
        session.move()
        answer(6)
        source.places[items[5].key] = Place.AWAY
        mark(3, known = false)
        session.move()
        assertEquals(emptyList<Int>() to mapOf(3 to StayReason.COPY_IN_BIN), checked())
    }

    @Test
    fun aCopyThatCannotBeReadTakesNoPlace() {
        mark(1)
        session.move()
        answer(1)
        source.places[items[0].key] = Place.AWAY
        source.unreadable = setOf(items[1])
        source.found = emptyList()
        mark(3, known = false)
        repeat(2) { session.move() }
        assertEquals(emptyList<Int>() to mapOf(3 to StayReason.COPY_IN_BIN), checked())
    }

    /** 2 was the copy of 1, and then became the copy of another file. */
    @Test
    fun eachVersionOfACopyCountsOnItsOwn() {
        val now = items[1].copy(size = 11)
        val other = items[5].copy(size = 11)
        // Whatever the order in the list.
        for (first in listOf(true, false)) {
            val entries = listOf(TrashEntry(items[0], items[1], null), TrashEntry(other, now, null))
            log.saved = if (first) entries else entries.reversed()
            source.versions = mapOf(now.key to now)
            source.places.putAll(entries.associate { it.media.key to Place.BIN })
            session = session()
            session.resume()
            assertEquals(listOf(1), atRisk())
            source.places.putAll(entries.associate { it.media.key to Place.AWAY })
            source.found = emptyList()
            mark(3, known = false)
            session.move()
            assertEquals(emptyList<Int>() to mapOf(3 to StayReason.COPY_IN_BIN), checked())
        }
    }

    @Test
    fun aSearchStoppedByAReturnIsDoneAgain() {
        mark(1)
        session.move()
        answer(1)
        source.edited = setOf(items[1].key)
        source.copies = mapOf(items[0].key to items[2])
        source.searchGate = CompletableDeferred()
        session.resume()
        assertEquals(listOf(1), atRisk())
        source.searchGate = null
        session.resume()
        assertEquals(emptyList<Int>(), atRisk())
        assertEquals(2, source.searches)
    }

    @Test
    fun aChangedFileIsNoLongerTheCopyOfTheOneInTheBin() {
        mark(4)
        session.move()
        answer(4)
        val changed = items[4].copy(size = 11)
        source.found = emptyList()
        source.edited = setOf(changed.key)
        review.choices = Choices(mapOf(changed.key to Mark(changed, Choice.BIN)))
        session.move()
        assertEquals(listOf(5), ids((step as TrashStep.Asking).items))
    }

    @Test
    fun aSearchWithoutResultIsNotRepeatedAtOnce() {
        mark(1)
        session.move()
        answer(1)
        source.edited = setOf(items[1].key)
        repeat(3) { session.resume() }
        assertEquals(1, source.searches)
        source.time += TrashSession.MAX_WAIT + 1
        source.copies = mapOf(items[0].key to items[2])
        session.resume()
        assertEquals(2, source.searches)
        assertEquals(emptyList<Int>(), atRisk())
    }

    @Test
    fun oneCopyStaysAlsoWhenTheOthersAreReadLater() {
        val half = TrashSession.MAX_ITEMS
        val many = (1L..2L * half).map { items[0].copy(id = it) }
        review.choices = Choices(many.associate { it.key to Mark(it, Choice.BIN) })
        source.found = (0 until half).map { listOf(many[it], many[it + half]) }
        session.move()
        val marks = (step as TrashStep.Checked).marks
        assertEquals(many.drop(half), marks.leaving.map { it.media })
        assertEquals(many.take(half), marks.staying.map { it.first })
    }

    @Test
    fun aFileThatReachesTheBinDuringTheCheckCounts() {
        mark(4)
        session.move()
        assertTrue(session.launching())
        session.answered()
        // An earlier request is still in the list, and Android moves its file only now.
        log.saved = listOf(TrashEntry(items[3], items[4], Asked.TRASH))
        source.found = emptyList()
        source.whileReading = { source.places[items[3].key] = Place.BIN }
        mark(5, known = false)
        session.move()
        assertEquals(emptyList<Int>() to mapOf(5 to StayReason.COPY_IN_BIN), checked())
    }

    @Test
    fun aCopyLostWhileReadingIsNotAFileWithoutCopies() {
        // Its group was never known, so nothing else tells that it had a copy.
        mark(4, known = false)
        source.lost = setOf(items[4])
        session.move()
        assertEquals(emptyList<Int>() to mapOf(4 to StayReason.NO_COPY), checked())
    }

    @Test
    fun anotherIdenticalFileTakesThePlaceOfALostCopy() {
        mark(1)
        session.move()
        answer(1)
        source.changed = setOf(items[1])
        source.closed = setOf(items[1])
        source.copies = mapOf(items[0].key to items[2])
        session.resume()
        // Opened once and never changed since: not opened again.
        assertEquals(emptyList<Int>(), atRisk())
        source.edited = setOf(items[1].key)
        session.resume()
        assertEquals(emptyList<Int>(), atRisk())
        assertEquals(listOf(3L), log.saved.map { it.copy?.id })
        assertEquals(listOf(3L), session.state.value.inBin.map { it.copy?.id })
        // Without another one, the warning stays.
        source.edited += items[2].key
        source.copies = emptyMap()
        session.resume()
        assertEquals(listOf(1), atRisk())
    }

    @Test
    fun aReturnDoesNotReadTheSameCopiesAgain() {
        mark(1, 4)
        session.move()
        answer(1, 4)
        assertEquals(listOf(2, 5), ids(source.openings))
        repeat(3) { session.resume() }
        assertEquals(2, source.openings.size)
        // While one is being looked at, the others become a single one.
        source.placesGate = CompletableDeferred()
        source.looks = 0
        repeat(5) { session.resume() }
        source.placesGate!!.complete(Unit)
        assertEquals(2, source.looks)
    }

    @Test
    fun aFileThatNeverComesBackCanBeForgotten() {
        mark(4)
        session.move()
        answer(4)
        source.places[items[3].key] = Place.AWAY
        session.resume()
        assertEquals(listOf(4), ids(session.state.value.away.map { it.media }))
        session.forget(session.state.value.away)
        assertEquals(emptyList<TrashEntry>(), session.state.value.away)
        assertEquals(emptyList<TrashEntry>(), log.saved)
        source.found = emptyList()
        mark(5, known = false)
        session.move()
        assertEquals(listOf(5), ids((step as TrashStep.Asking).items))
    }

    @Test
    fun theCopyInThePhoneIsPreferred() {
        val phone = items[2].copy(volume = "external_primary")
        source.found = listOf(listOf(items[0], items[1], phone))
        mark(1)
        session.move()
        assertEquals(phone, log.saved.single().copy)
        // Also when all are marked.
        session = session()
        review.choices = Choices(listOf(items[0], items[1], phone).associate { it.key to Mark(it, Choice.BIN) })
        session.move()
        assertEquals(phone, (step as TrashStep.Checked).marks.staying.single().first)
    }

    @Test
    fun aPossibleCopyThatCannotBeReadIsTold() {
        source.found = emptyList()
        source.unreadable = setOf(items[0].copy(size = 11))
        mark(6)
        session.move()
        assertTrue(step is TrashStep.Asking)
        session = session()
        source.unreadable = setOf(items[0])
        session.move()
        assertEquals(1, (step as TrashStep.Checked).marks.unsure)
        session.move()
        assertTrue(step is TrashStep.Asking)
    }

    @Test
    fun bytesAreComparedToTheEnd() = kotlinx.coroutines.runBlocking {
        val bytes = ByteArray(200_000) { (it % 251).toByte() }
        // A stream that returns less than asked.
        fun slow(of: ByteArray) = object : java.io.ByteArrayInputStream(of) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, 1_000))
        }
        assertTrue(sameBytes(slow(bytes), bytes.inputStream()))
        assertTrue(sameBytes(slow(ByteArray(0)), ByteArray(0).inputStream()))
        assertFalse(sameBytes(slow(bytes), bytes.copyOf(bytes.size - 1).inputStream()))
        assertFalse(sameBytes(slow(bytes), bytes.copyOf().also { it[it.size - 1]++ }.inputStream()))
    }

    @Test
    fun whatLeftTheBinElsewhereIsForgotten() {
        mark(1, 4, 6)
        session.move()
        answer(1, 4, 6)
        source.places[items[0].key] = Place.SHOWN
        source.places[items[3].key] = Place.GONE
        source.places[items[5].key] = Place.AWAY
        session.resume()
        assertEquals(emptyList<TrashEntry>(), session.state.value.inBin)
        // Its card can come back.
        assertEquals(listOf(6), ids(log.saved.map { it.media }))
        // Also after another request.
        mark(2)
        session.move()
        assertEquals(listOf(6, 2), ids(log.saved.map { it.media }))
    }

    @Test
    fun theCopyOfAFileInTheBinStays() {
        mark(4)
        session.move()
        answer(4)
        // A new search no longer sees the group, and the user marks the other file in another category.
        source.found = emptyList()
        mark(5, known = false)
        session.move()
        assertEquals(emptyList<Int>() to mapOf(5 to StayReason.COPY_IN_BIN), checked())
        // Also when the bin cannot be seen now.
        source.places[items[3].key] = Place.AWAY
        session.move()
        assertEquals(emptyList<Int>() to mapOf(5 to StayReason.COPY_IN_BIN), checked())
        // After the first one is back, the user can choose again.
        source.places[items[3].key] = Place.SHOWN
        session.move()
        assertEquals(listOf(5), ids((step as TrashStep.Asking).items))
    }

    @Test
    fun anotherCopyCanTakeThePlaceOfTheOneThatStayed() {
        mark(1)
        session.move()
        assertEquals(2L, log.saved.single().copy?.id)
        answer(1)
        source.found = listOf(items.subList(1, 3))
        mark(2)
        session.move()
        answer(2)
        assertEquals(listOf(3L, 3L), log.saved.map { it.copy?.id })
        assertEquals(emptyList<Int>(), atRisk())
        // Now 3 stays for both.
        source.found = emptyList()
        mark(3, known = false)
        session.move()
        assertEquals(emptyList<Int>() to mapOf(3 to StayReason.COPY_IN_BIN), checked())
    }

    @Test
    fun aChangedFileDoesNotHandOverItsPlace() {
        mark(1)
        session.move()
        answer(1)
        log.saved = log.saved.map { it.copy(copy = items[1].copy(dateModified = 1)) }
        source.edited = setOf(items[1].key)
        source.found = listOf(items.subList(1, 3))
        mark(2)
        session.move()
        answer(2)
        assertEquals(listOf(1), atRisk())
    }

    @Test
    fun anUnknownOutcomeIsNotCalledARefusal() {
        mark(1, 4, 6)
        session.move()
        source.places[items[0].key] = Place.AWAY
        source.places[items[3].key] = Place.BIN_CHANGED
        answer()
        assertEquals(TrashStep.Moved(1, 1, 1), step)
        // It is in the bin, but no longer the file that was compared.
        assertEquals(listOf(4), atRisk())
        // The refusal of a later request is told as such.
        session.restore(session.state.value.inBin)
        answer()
        assertEquals(TrashStep.Restored(0, 1), step)
        // The card comes back.
        source.places[items[0].key] = Place.BIN
        session.resume()
        assertEquals(TrashStep.Moved(1), step)
        assertTrue(items[0].key in review.moved.last())
    }

    @Test
    fun aChangeAfterTheReadingStopsTheFile() {
        mark(1, 4, 6)
        // The copy that stays, and a marked file.
        source.lost = setOf(items[4], items[5])
        session.move()
        assertEquals(listOf(1) to mapOf(4 to StayReason.NO_COPY, 6 to StayReason.CHANGED), checked())
    }

    @Test
    fun anIncompleteSearchIsToldFirst() {
        source.missing = MissingMedia(detached = setOf("other"))
        mark(6)
        session.move()
        assertEquals(source.missing, (step as TrashStep.Checked).marks.missing)
        source.location = false
        session.move()
        // The unseen file can be a copy with another location.
        assertEquals(emptyList<Int>() to mapOf(6 to StayReason.LOCATION), checked())
        source.missing = MissingMedia()
        source.unreadable = setOf(items[2])
        session.move()
        assertEquals(emptyList<Int>() to mapOf(6 to StayReason.LOCATION), checked())
        source.unreadable = emptySet()
        session.move()
        assertTrue(step is TrashStep.Asking)
    }

    @Test
    fun aPermissionLostDuringTheCheckCounts() {
        source.whileReading = { source.location = false }
        mark(1)
        session.move()
        assertEquals(emptyList<Int>() to mapOf(1 to StayReason.LOCATION), checked())
    }

    @Test
    fun anOutcomeNeverReadIsVerifiedWithTheNextOne() {
        mark(1)
        session.move()
        source.failure = IllegalStateException()
        answer(1)
        source.failure = null
        source.closed = setOf(items[1])
        mark(6)
        session.move()
        answer(6)
        assertEquals(TrashStep.Moved(2), step)
        assertEquals(listOf(1), atRisk())
    }

    @Test
    fun aLostListIsTold() {
        log.damaged = true
        session.resume()
        assertTrue(session.state.value.listLost)
        assertEquals(TrashStep.Idle, step)
    }

    @Test
    fun withoutASystemBinNothingIsOffered() {
        source.supported = false
        mark(1)
        session.move()
        session.restore(listOf(TrashEntry(items[0], null, null)))
        session.resume()
        assertEquals(TrashStep.Idle, step)
        assertEquals(0, source.checks)
    }

    @Test
    fun theListSurvivesAsWritten() {
        val entries = listOf(
            TrashEntry(items[0], items[1], Asked.TRASH),
            TrashEntry(items[2].copy(size = null, dateModified = null, generation = null), null, Asked.RESTORE),
            TrashEntry(items[3].copy(kind = MediaKind.VIDEO), items[4], null),
        )
        assertEquals(entries, decodeTrash(entries.encode()))
        val lines = entries.encode().lines()
        assertNull(decodeTrash((lines.take(2)).joinToString("\n")))
        assertNull(decodeTrash(entries.encode().replace("IMAGE", "SOUND")))
        assertNull(decodeTrash(""))
    }

    private inner class Source : TrashSource {
        val groups = listOf(items.take(3), items.subList(3, 5))
        override var supported = true
        var location = true
        var found: List<List<IndexedMedia>>? = null
        var changed = emptySet<IndexedMedia>()
        var unreadable = emptySet<IndexedMedia>()
        var closed = emptySet<IndexedMedia>()
        var lost = emptySet<IndexedMedia>()
        var missing = MissingMedia()
        var whileReading: () -> Unit = {}
        val places = mutableMapOf<MediaKey, Place>()
        var checks = 0
        var failure: Exception? = null
        var gate: CompletableDeferred<Unit>? = null

        var time = 0L
        var binned = emptySet<MediaKey>()
        var copies = emptyMap<MediaKey, IndexedMedia>()
        var edited = emptySet<MediaKey>()
        val read = mutableListOf<Int>()
        val openings = mutableListOf<IndexedMedia>()
        var searches = 0
        var searchGate: CompletableDeferred<Unit>? = null

        /** What a file is now, if another app wrote it again. */
        var versions = emptyMap<MediaKey, IndexedMedia>()
        var looks = 0
        var placesGate: CompletableDeferred<Unit>? = null

        override fun now() = time

        override fun readsLocation() = location

        override suspend fun withCopyInBin(items: List<IndexedMedia>) = items.map { it.key }.toSet() intersect binned

        override suspend fun copyOf(binned: IndexedMedia): IndexedMedia? {
            searches++
            searchGate?.await()
            return copies[binned.key]
        }

        override suspend fun intact(items: List<IndexedMedia>) =
            items.filter { it.key !in edited && (versions[it.key] ?: it) == it }.toSet()

        override suspend fun copiesOf(
            items: List<IndexedMedia>,
            onProgress: suspend (done: Int, total: Int) -> Unit,
        ): Copies {
            checks++
            read += items.size
            onProgress(1, 3)
            gate?.await()
            failure?.let { throw it }
            whileReading()
            return Copies(found ?: groups, changed, unreadable, missing)
        }

        override suspend fun changedSince(items: List<IndexedMedia>) = lost intersect items.toSet()

        override suspend fun places(items: List<IndexedMedia>): Map<MediaKey, Place> {
            looks++
            placesGate?.await()
            failure?.let { throw it }
            return items.associate { it.key to (places[it.key] ?: Place.SHOWN) }
        }

        override suspend fun opens(media: IndexedMedia): Boolean {
            openings += media
            return media !in closed
        }
    }

    /** Goes through the text of the real file. */
    private class Log : TrashLog {
        var saved = emptyList<TrashEntry>()
        var failure: IOException? = null

        var damaged = false

        override suspend fun load() = if (damaged) null else requireNotNull(decodeTrash(saved.encode()))

        override suspend fun save(entries: List<TrashEntry>) {
            failure?.let { throw it }
            saved = entries
        }
    }

    private class Review : Marked {
        var choices = Choices()
        val moved = mutableListOf<Set<MediaKey>>()

        override suspend fun choices() = choices

        override suspend fun moved(files: Set<MediaKey>) {
            moved += files
            choices = choices.without(files)
        }
    }
}
