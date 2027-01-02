package it.rekeep.app.review

import it.rekeep.app.R
import it.rekeep.app.categories.CategoryItem
import it.rekeep.app.categories.DuplicateGroup
import it.rekeep.app.categories.DuplicateReport
import it.rekeep.app.categories.Evidence
import it.rekeep.app.categories.MissingMedia
import it.rekeep.app.categories.ProvenanceReport
import it.rekeep.app.categories.VideoOrder
import it.rekeep.app.categories.VideoReport
import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.index.MediaKind as IndexKind
import it.rekeep.app.media.MediaKind
import it.rekeep.app.media.MediaReadException
import it.rekeep.app.media.MediaScope
import it.rekeep.app.work.ScanIssue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import it.rekeep.app.similarity.SimilarReport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReviewSessionTest {
    private val items = (1L..5L).map { IndexedMedia("card", it, IndexKind.IMAGE, 10, 5, 1, "t") }
    private val source = Source()
    private val store = Store()
    private var session = ReviewSession(CoroutineScope(Dispatchers.Unconfined), source, store)
    private val state get() = session.state.value
    private val ready get() = state.result as ReviewResult.Ready

    @Test
    fun anEarlierSearchIsCheckedAgainEveryTimeItIsShown() {
        session.open(ReviewCategory.DUPLICATES)
        assertEquals(listOf("find"), source.calls)
        session.resume()
        session.back()
        session.open(ReviewCategory.DUPLICATES)
        assertEquals(listOf("find", "recheck", "recheck"), source.calls)
        session.searchAgain()
        assertEquals("find", source.calls.last())

        // What is missing now takes the place of what was missing then.
        source.missing = MissingMedia(outdated = setOf(MediaScope("card", MediaKind.IMAGE)))
        session.resume()
        assertEquals(source.missing, ready.missing)
    }

    /** The user chose so: a warning, and no protection. */
    @Test
    fun aWholeGroupOfSimilarPhotosCanBeMarkedWithAWarning() {
        session.open(ReviewCategory.SIMILAR)
        assertEquals(source.groups, ready.groups)
        assertEquals(LeftOut(changed = 2, unreadable = 3, plain = 4), ready.leftOut)
        assertTrue("Nothing is chosen in advance", state.choices.marks.isEmpty())
        session.choose(items[3], Choice.BIN)
        assertEquals(ReviewMessage.MARKED to 0, state.message to state.choices.wholeGroups)
        session.choose(items[4], Choice.BIN)
        assertEquals(ReviewMessage.MARKED_GROUP to 1, state.message to state.choices.wholeGroups)

        // Also from another category, and until one of them is no longer marked.
        session.back()
        session.open(ReviewCategory.SCREENSHOTS)
        assertEquals(1, state.choices.wholeGroups)
        session.undo()
        assertEquals(0, state.choices.wholeGroups)
        session.choose(items[4], Choice.BIN)
        assertEquals(ReviewMessage.MARKED_GROUP, state.message)

        source.epoch = "second"
        session.checkEpoch()
        assertEquals(emptyList<Any>() to 0, state.choices.similar to state.choices.wholeGroups)
    }

    /** The marks stay after the app is closed, so the warning must too. Also without opening the category again. */
    @Test
    fun aNewProcessStillWarnsAboutAWholeGroup() {
        session.open(ReviewCategory.SIMILAR)
        session.choose(items[3], Choice.BIN)
        session.choose(items[4], Choice.BIN)
        session = ReviewSession(CoroutineScope(Dispatchers.Unconfined), source, store)
        session.checkEpoch()
        assertEquals(1, state.choices.wholeGroups)
        session.undo()
        session.unmark(listOf(items[4]))
        assertEquals(0, state.choices.wholeGroups)
        session.choose(items[4], Choice.BIN)
        assertEquals(ReviewMessage.MARKED_GROUP, state.message)
    }

    /** One of three photos is left alone when the others move to the bin: it is still the last one. */
    @Test
    fun whatIsLeftOfASimilarGroupStillWarns() {
        source.groups = listOf(items.take(3), items.drop(3))
        for (searched in listOf(false, true)) {
            session = ReviewSession(CoroutineScope(Dispatchers.Unconfined), source, Store())
            source.groups = listOf(items.take(3), items.drop(3))
            session.open(ReviewCategory.SIMILAR)
            session.choose(items[0], Choice.BIN)
            session.choose(items[1], Choice.BIN)
            assertEquals(ReviewMessage.MARKED, state.message)
            runBlocking { session.moved(setOf(items[0].key, items[1].key)) }
            assertEquals(0, state.choices.wholeGroups)
            if (searched) {
                source.groups = listOf(items.drop(3))
                session.open(ReviewCategory.SIMILAR)
            }
            session.choose(items[2], Choice.BIN)
            assertEquals(ReviewMessage.MARKED_GROUP to 1, state.message to state.choices.wholeGroups)
            runBlocking { session.moved(setOf(items[2].key)) }
            assertEquals(0, state.choices.wholeGroups)
        }
    }

    /** What came back from the bin is again in its group, also after a search that did not see it. */
    @Test
    fun aSimilarGroupIsWholeAgainAfterItsPhotosComeBack() {
        val all = items.take(3)
        val keys = all.map { it.key }
        for (searched in listOf(false, true)) for (away in listOf(1, 2, 3)) {
            source.groups = listOf(all, items.drop(3))
            session = ReviewSession(CoroutineScope(Dispatchers.Unconfined), source, Store())
            session.open(ReviewCategory.SIMILAR)
            runBlocking { session.moved(keys.take(away).toSet()) }
            if (searched) {
                source.groups = listOfNotNull(all.drop(away).takeIf { it.size > 1 }, items.drop(3))
                session.open(ReviewCategory.SIMILAR)
            }
            val saved = state.choices
            assertEquals(saved.gone, decodeChoices(saved.encode("e"), "e")?.gone)
            runBlocking { session.moved(keys.take(away).toSet(), back = keys.take(away).toSet()) }
            source.groups = listOf(items.drop(3))
            session.open(ReviewCategory.DUPLICATES)
            runBlocking { session.restored() }
            val name = "$away away, searched: $searched"
            for (item in all.reversed()) {
                assertEquals(name, 0, state.choices.wholeGroups)
                session.choose(item, Choice.BIN)
            }
            assertEquals(name, ReviewMessage.MARKED_GROUP to 1, state.message to state.choices.wholeGroups)
        }
    }

    /** As when a card is removed: what was marked is still a whole group. */
    @Test
    fun aMarkedGroupThatASearchNoLongerSeesStillWarns() {
        source.groups = listOf(items.take(2))
        session.open(ReviewCategory.SIMILAR)
        items.take(2).forEach { session.choose(it, Choice.BIN) }
        source.groups = listOf(items.drop(3))
        session.open(ReviewCategory.SIMILAR)
        assertEquals(1, state.choices.wholeGroups)
        session.choose(items[0], null)
        assertEquals(0, state.choices.wholeGroups)
    }

    /** The search of identical files says nothing about similar photos. */
    @Test
    fun anotherSearchKeepsTheSimilarGroups() {
        session.open(ReviewCategory.SIMILAR)
        val groups = state.choices.similar
        assertTrue(groups.isNotEmpty())
        source.groups = listOf(items.take(2))
        session.open(ReviewCategory.DUPLICATES)
        assertEquals(groups, state.choices.similar)
    }

    /** Identical files stay protected, also when they are found as similar photos. */
    @Test
    fun similarPhotosDoNotWeakenTheProtectionOfIdenticalOnes() {
        session.open(ReviewCategory.DUPLICATES)
        session.back()
        session.open(ReviewCategory.SIMILAR)
        session.choose(items[3], Choice.BIN)
        session.choose(items[4], Choice.BIN)
        assertEquals(ReviewMessage.REFUSED_LAST_COPY to null, state.message to state.choices.of(items[4]))
        session.protect(items.take(3), true)
        session.choose(items[0], Choice.BIN)
        assertEquals(ReviewMessage.REFUSED_KEPT, state.message)
    }

    @Test
    fun aSearchOfSimilarPhotosIsMadeAgainEveryTimeItIsShown() {
        session.open(ReviewCategory.SIMILAR)
        session.choose(items[3], Choice.BIN)
        session.choose(items[4], Choice.BIN)
        // The fourth one changed, so its mark is gone too.
        source.groups = listOf(listOf(items[3].copy(size = 11), items[4]))
        session.resume()
        assertEquals(listOf("similar", "similar"), source.calls)
        assertEquals(source.groups to 0, ready.groups to state.choices.wholeGroups)
        assertEquals(ReviewMessage.RELEASED, state.message)
        source.failure = MediaReadException.AccessChanged()
        session.searchAgain()
        assertEquals(ReviewResult.Failed(ScanIssue.ACCESS_CHANGED), state.result)
    }

    /** Also while the first search goes on, because it can be waiting for the files that need the permission. */
    @Test
    fun theAccessToTheLocationBeginsANewSearch() {
        source.location = false
        source.gate = CompletableDeferred()
        session.open(ReviewCategory.DUPLICATES)
        session.resume()
        assertEquals(listOf("find"), source.calls)
        source.location = true
        session.resume()
        assertEquals(listOf("find", "find"), source.calls)
        source.gate!!.complete(Unit)
        assertEquals(2, ready.groups.size)
        session.resume()
        assertEquals("recheck", source.calls.last())
        source.location = false
        session.resume()
        assertEquals("find", source.calls.last())
    }

    @Test
    fun categoriesAreListedAgainAndNotKept() {
        for (category in listOf(ReviewCategory.SCREENSHOTS, ReviewCategory.WHATSAPP, ReviewCategory.VIDEOS)) {
            source.calls.clear()
            session.open(category)
            session.resume()
            assertEquals("$category", 2, source.calls.size)
        }
        session.sort(VideoOrder.OLDEST)
        assertEquals("OLDEST", source.calls.last())
    }

    @Test
    fun aFailureShowsNoEarlierResult() {
        for ((failure, issue) in mapOf(
            MediaReadException.AccessChanged() to ScanIssue.ACCESS_CHANGED,
            MediaReadException.VolumeUnavailable() to ScanIssue.VOLUME_CHANGED,
            MediaReadException.CursorUnavailable() to ScanIssue.SOURCE_UNAVAILABLE,
            IllegalStateException() to ScanIssue.SOURCE_UNAVAILABLE,
        )) {
            session.open(ReviewCategory.DUPLICATES)
            source.failure = failure
            session.resume()
            assertEquals(ReviewResult.Failed(issue), state.result)
            source.failure = null
            source.calls.clear()
            session.resume()
            assertEquals("The earlier groups are used again", listOf("find"), source.calls)
        }
    }

    @Test
    fun removingItemsFromTheIndexForgetsGroupsAndChoices() {
        session.open(ReviewCategory.DUPLICATES)
        session.choose(items[0], Choice.BIN)
        source.epoch = "later"
        source.calls.clear()
        session.checkEpoch()
        assertEquals(listOf("find"), source.calls)
        assertEquals(emptyMap<Any, Any>(), state.choices.marks)
        assertFalse(state.canUndo)
        assertEquals("later" to emptyMap<MediaKey, Mark>(), store.saved!!.first to store.saved!!.second.marks)

        // Also when it happens during the search.
        source.during = { source.epoch = "even later" }
        session.searchAgain()
        assertEquals(ReviewResult.Failed(ScanIssue.ACCESS_CHANGED), state.result)
    }

    @Test
    fun choicesMoveOnAndUndoComesBack() {
        session.open(ReviewCategory.DUPLICATES)
        session.showNextToReview()
        assertEquals(0, state.position)
        session.choose(items[0], Choice.BIN)
        session.choose(items[1], Choice.BIN)
        assertEquals(2, state.position)
        session.choose(items[2], Choice.BIN)
        assertEquals(2 to ReviewMessage.REFUSED_LAST_COPY, state.position to state.message)
        session.choose(items[2], Choice.KEEP)
        assertEquals(3, state.position)
        session.show(2)
        session.choose(items[2], Choice.BIN)
        assertEquals(2 to ReviewMessage.REFUSED_KEPT, state.position to state.message)

        repeat(3) { session.undo() }
        assertEquals(0 to ReviewMessage.UNDONE, state.position to state.message)
        assertEquals(emptyMap<Any, Any>(), state.choices.marks)
        assertFalse(state.canUndo)
        session.undo()
    }

    @Test
    fun allTheMarksForTheBinGoAwayTogether() {
        session.open(ReviewCategory.DUPLICATES)
        session.choose(items[0], Choice.BIN)
        session.choose(items[2], Choice.KEEP)
        session.choose(items[3], Choice.BIN)
        // Only a mark for the bin goes away.
        session.unmark(listOf(items[2]))
        assertEquals(3, state.choices.marks.size)
        session.unmark(listOf(items[0], items[2]))
        assertEquals(setOf(items[2].key, items[3].key), state.choices.marks.keys)
        session.undo()
        session.unmark(items)
        assertEquals(listOf(Choice.KEEP), state.choices.marks.values.map { it.choice })
        session.undo()
        assertEquals(3, state.choices.marks.size)
    }

    @Test
    fun theEndIsASummaryAndNextSkipsWhatIsDecided() {
        session.open(ReviewCategory.DUPLICATES)
        session.choose(items[0], Choice.KEEP)
        assertNull(state.position)
        session.showNextToReview()
        assertEquals(1, state.position)
        for (item in items.drop(1)) session.choose(item, Choice.KEEP)
        assertEquals(5, state.position)
        session.resume()
        assertEquals(5, state.position)
        session.back()
        assertNull(state.position)
        session.showNextToReview()
        assertEquals(5, state.position)
        assertTrue(session.back() && session.back())
        assertFalse(session.back())
    }

    /** The protection is the same from every category. */
    @Test
    fun theLastCopyIsProtectedAlsoAsAScreenshot() {
        session.open(ReviewCategory.DUPLICATES)
        session.choose(items[0], Choice.BIN)
        session.choose(items[1], Choice.BIN)
        session.back()
        session.open(ReviewCategory.SCREENSHOTS)
        session.choose(items[2], Choice.BIN)
        assertEquals(ReviewMessage.REFUSED_LAST_COPY, state.message)

        // Also in a new process, before anything is searched.
        session = ReviewSession(CoroutineScope(Dispatchers.Unconfined), source, store)
        session.open(ReviewCategory.SCREENSHOTS)
        assertEquals(Choice.BIN, state.choices.of(items[0]))
        session.choose(items[2], Choice.BIN)
        assertEquals(ReviewMessage.REFUSED_LAST_COPY, state.message)
    }

    @Test
    fun protectingAGroupPrevailsOverEarlierMarks() {
        session.open(ReviewCategory.DUPLICATES)
        session.choose(items[0], Choice.BIN)
        session.protect(ready.groups[0], true)
        for (item in ready.groups[0]) {
            session.choose(item, Choice.BIN)
            assertEquals(Choice.KEEP, state.choices.of(item))
        }
        session.undo()
        assertEquals(listOf(Choice.BIN, null, null), ready.groups[0].map(state.choices::of))
    }

    @Test
    fun theItemShownStaysOrIsReportedGone() {
        session.open(ReviewCategory.DUPLICATES)
        session.show(4)
        source.groups = listOf(items.take(2), items.subList(3, 5))
        session.resume()
        assertEquals(3, state.position)
        source.groups = listOf(items.take(2))
        session.resume()
        assertNull(state.position)
        assertEquals(ReviewMessage.ITEM_GONE, state.message)
    }

    /** The groups are saved also when nothing was chosen in them. */
    @Test
    fun aNewProcessProtectsGroupsWithoutChoices() {
        session.open(ReviewCategory.DUPLICATES)
        session = ReviewSession(CoroutineScope(Dispatchers.Unconfined), source, store)
        session.open(ReviewCategory.SCREENSHOTS)
        session.choose(items[3], Choice.BIN)
        session.choose(items[4], Choice.BIN)
        assertEquals(Choice.BIN to null, state.choices.of(items[3]) to state.choices.of(items[4]))
        assertEquals(ReviewMessage.REFUSED_LAST_COPY, state.message)
    }

    /** MediaStore can change a file without changing its content. */
    @Test
    fun aChangedCopyDoesNotOpenAWayAroundTheProtection() {
        for (newProcess in listOf(false, true)) {
            session = ReviewSession(CoroutineScope(Dispatchers.Unconfined), source, Store())
            source.screenshots = items.drop(3)
            source.groups = listOf(items.take(3), items.drop(3))
            session.open(ReviewCategory.DUPLICATES)
            session.choose(items[3], Choice.BIN)
            val changed = items[3].copy(generation = 2)
            source.screenshots = listOf(changed, items[4])
            source.groups = listOf(items.take(3), source.screenshots)
            if (newProcess) {
                session.searchAgain()
                assertEquals(ReviewMessage.RELEASED, state.message)
                val saved = Store().apply { save(source.epoch, state.choices) }
                session = ReviewSession(CoroutineScope(Dispatchers.Unconfined), source, saved)
            }
            session.open(ReviewCategory.SCREENSHOTS)
            // What is shown as free is free, and the old choice cannot come back.
            assertNull(state.choices.marks[changed.key])
            assertFalse(state.canUndo)
            session.choose(changed, Choice.BIN)
            session.choose(items[4], Choice.BIN)
            assertEquals(Choice.BIN to null, state.choices.of(changed) to state.choices.of(items[4]))
            assertEquals(ReviewMessage.REFUSED_LAST_COPY, state.message)
        }
    }

    @Test
    fun whatACardTookAwayComesBackWithIt() {
        session.open(ReviewCategory.DUPLICATES)
        source.hidden = setOf(4, 5)
        source.missing = MissingMedia(detached = setOf("card"))
        session.resume()
        assertEquals(1, ready.groups.size)
        source.hidden = emptySet()
        source.missing = MissingMedia()
        session.resume()
        assertEquals(source.groups, ready.groups)
    }

    /** A reader that does not notice the cancellation can still answer. */
    @Test
    fun aCancelledSearchChangesNothingLater() {
        for (failure in listOf(null, MediaReadException.VolumeUnavailable())) {
            val gate = CompletableDeferred<Unit>()
            session = ReviewSession(CoroutineScope(Dispatchers.Unconfined), source, Store())
            source.gate = gate
            source.deaf = true
            session.open(ReviewCategory.DUPLICATES)
            session.back()
            session.open(ReviewCategory.VIDEOS)
            val shown = state
            source.late = failure
            gate.complete(Unit)
            assertEquals(shown, state)
        }
    }

    @Test
    fun undoDoesNotMarkWhatMayNowBeTheOnlyCopy() {
        session.open(ReviewCategory.DUPLICATES)
        session.choose(items[4], Choice.BIN)
        session.choose(items[4], null)
        source.groups = listOf(items.take(3))
        session.resume()
        assertFalse(state.canUndo)
        session.undo()
        assertNull(state.choices.of(items[4]))
    }

    @Test
    fun equalOutcomesAreToldApart() {
        session.open(ReviewCategory.DUPLICATES)
        session.choose(items[0], Choice.KEEP)
        session.choose(items[0], Choice.BIN)
        val first = state
        session.choose(items[0], Choice.BIN)
        assertEquals(first.message to first.messages + 1, state.message to state.messages)
    }

    /** Nothing can be chosen while the results are not known. */
    @Test
    fun aRunningSearchIsNotStartedTwiceAndStopsOnLeaving() {
        val gate = CompletableDeferred<Unit>()
        source.gate = gate
        session.open(ReviewCategory.DUPLICATES)
        session.resume()
        assertEquals(listOf("find"), source.calls)
        assertEquals(ReviewResult.Working(1, 5), state.result)
        session.showNextToReview()
        assertNull(state.position)
        session.back()
        gate.complete(Unit)
        assertNull(state.category)
        assertEquals(ReviewResult.Working(), state.result)
    }

    /** Clearing everything must not bring back what was saved before. */
    @Test
    fun savedChoicesAreReadOnce() {
        session.open(ReviewCategory.DUPLICATES)
        session.choose(items[0], Choice.BIN)
        store.frozen = true
        session.choose(items[0], null)
        session.resume()
        assertEquals(emptyMap<Any, Any>(), state.choices.marks)
    }

    @Test
    fun likelyItemsComeFirstAndUncertainOnesAreTold() {
        session.open(ReviewCategory.SCREENSHOTS)
        assertEquals(listOf(3L, 1L, 2L), ready.items.map { it.media.id })
        assertEquals(listOf(Evidence.PROBABLE, Evidence.UNCERTAIN, Evidence.UNCERTAIN), ready.items.map { it.evidence })
        assertEquals("Something is already chosen", emptyMap<Any, Any>(), state.choices.marks)
        assertEquals(LeftOut(changed = 2, unknownOrigin = 7), ready.leftOut)
    }

    @Test
    fun onlyWhatConcernsTheCategoryIsMissing() {
        val scopes = MediaKind.entries.map { MediaScope("card", it) }.toSet()
        source.missing = MissingMedia(scopes, scopes, setOf(MediaKind.IMAGE), setOf(MediaKind.VIDEO), setOf("card"))
        session.open(ReviewCategory.VIDEOS)
        val videos = setOf(MediaScope("card", MediaKind.VIDEO))
        assertEquals(MissingMedia(videos, videos, emptySet(), setOf(MediaKind.VIDEO), setOf("card")), ready.missing)
        assertEquals(
            listOf(R.string.missing_unfinished, R.string.missing_outdated, R.string.missing_selected, R.string.missing_detached),
            missingTexts(ready.missing),
        )
        assertEquals(listOf(R.string.missing_photos, R.string.missing_videos), missingTexts(MissingMedia(denied = MediaKind.entries.toSet())))
        assertEquals(emptyList<Int>(), missingTexts(MissingMedia()))
    }

    @Test
    fun everythingLeftOutIsTold() {
        assertEquals(5, leftOutTexts(LeftOut(1, 2, 3, 4, 5)).toSet().size)
        assertEquals(emptyList<Any>(), leftOutTexts(LeftOut()))
        assertTrue(R.string.about_location in aboutTexts(ReviewCategory.DUPLICATES, readsLocation = false, hasBin = false))
        assertFalse(R.string.about_location in aboutTexts(ReviewCategory.DUPLICATES, readsLocation = true, hasBin = true))
    }

    private inner class Source : ReviewSource {
        val calls = mutableListOf<String>()
        var groups = listOf(items.take(3), items.drop(3))
        var screenshots = items.take(3)
        var missing = MissingMedia()
        var failure: Exception? = null
        var epoch = "first"
        var during = {}
        var gate: CompletableDeferred<Unit>? = null
        var hidden = emptySet<Long>()
        var deaf = false
        var location = true
        var late: Exception? = null

        private fun report() = DuplicateReport(groups.map { DuplicateGroup(10, it) }, 5, 0, 0, 0, 0, missing)

        private fun call(name: String) {
            calls += name
            during()
            failure?.let { throw it }
        }

        override suspend fun duplicates(onProgress: suspend (Int, Int) -> Unit): DuplicateReport {
            call("find")
            onProgress(1, 5)
            if (deaf) withContext(NonCancellable) { gate?.await() } else gate?.await()
            onProgress(2, 5)
            late?.let { throw it }
            return report()
        }

        override suspend fun recheck(report: DuplicateReport): DuplicateReport {
            call("recheck")
            // Like the real one, it only removes from the report that it is given.
            val now = groups.flatten().filter { it.id !in hidden }.toSet()
            return report.copy(
                groups = report.groups.map { group -> group.copy(items = group.items.filter { it in now }) }.filter { it.items.size > 1 },
                missing = missing,
            )
        }

        override suspend fun similar(onProgress: suspend (Int, Int) -> Unit): SimilarReport {
            call("similar")
            onProgress(1, 5)
            return SimilarReport(groups, 2, 3, 4, missing)
        }

        override suspend fun provenance(): ProvenanceReport {
            call("provenance")
            val found = listOf(Evidence.UNCERTAIN, Evidence.UNCERTAIN, Evidence.PROBABLE)
                .mapIndexed { index, evidence -> CategoryItem(screenshots.getOrElse(index) { items[index] }, evidence) }
            return ProvenanceReport(found, found, 7, 2, missing)
        }

        override suspend fun videos(order: VideoOrder): VideoReport {
            call(order.name)
            return VideoReport(emptyList(), 0, missing)
        }

        override fun readsLocation() = location

        override fun epoch() = epoch
    }

    /** Goes through the text of the real file. */
    private class Store : ReviewStore {
        var saved: Pair<String, Choices>? = null
        var frozen = false

        override suspend fun load(epoch: String) =
            saved?.let { (at, choices) -> decodeChoices(choices.encode(at), epoch) } ?: Choices()

        override fun save(epoch: String, choices: Choices) {
            if (!frozen) saved = epoch to choices
        }
    }
}
