package it.rekeep.app.categories

import android.net.Uri
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.index.MediaKind as IndexKind
import it.rekeep.app.index.ReKeepIndexDatabase
import it.rekeep.app.media.GrantedMedia
import it.rekeep.app.media.MediaKind
import it.rekeep.app.media.MediaReadException
import it.rekeep.app.media.MediaRow
import it.rekeep.app.media.MediaScope
import it.rekeep.app.media.MediaSnapshot
import it.rekeep.app.media.MediaSource
import it.rekeep.app.permissions.MediaAccess
import it.rekeep.app.permissions.MediaAccessStatus
import it.rekeep.app.review.Choice
import it.rekeep.app.review.Choices
import it.rekeep.app.review.ReviewCategory
import it.rekeep.app.review.ReviewMessage
import it.rekeep.app.review.ReviewResult
import it.rekeep.app.review.ReviewSession
import it.rekeep.app.review.ReviewSource
import it.rekeep.app.review.ReviewStore
import it.rekeep.app.review.decodeChoices
import it.rekeep.app.review.encode
import it.rekeep.app.work.IndexPruner
import it.rekeep.app.work.IndexScanner
import it.rekeep.app.work.coverage
import java.io.FileNotFoundException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DuplicateFinderTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val database = Room.inMemoryDatabaseBuilder(context, ReKeepIndexDatabase::class.java).build()
    private val dao = database.indexDao()
    private var access = FULL
    private val gallery = Gallery()
    private val finder = DuplicateFinder(gallery, gallery, dao, { access })

    @After
    fun close() = database.close()

    @Test
    fun groupsOnlyIdenticalBytes() = runBlocking {
        val long = bytes(200_000)
        gallery.photos(
            1L to bytes(300), 2L to bytes(300), 3L to bytes(300, 299),
            4L to long, 5L to bytes(200_000, 199_999), 6L to long.copyOf(), 7L to bytes(200_000, 0),
            8L to bytes(200_000, 199_999), 9L to bytes(301),
            // A whole number of blocks, where the end is found only by the next read.
            10L to bytes(131_072), 11L to bytes(131_072),
        )
        gallery.videos(12L to bytes(300), 13L to bytes(500))
        scan()
        val report = finder.find()
        assertEquals(listOf(listOf(4L, 6L), listOf(5L, 8L), listOf(10L, 11L), listOf(1L, 2L, 12L)), ids(report))
        assertEquals(listOf(200_000L, 200_000L, 131_072L, 300L), report.groups.map { it.size })
        assertEquals(11 to 0, report.compared to report.unreadable)
        assertTrue("A size of its own needs no reading", gallery.opened.none { it == 9L || it == 13L })
        assertEquals("Every stream is closed", 0, gallery.open)
    }

    /** What the bin asks right before moving a file, whatever was found earlier. */
    @Test
    fun findsTheCopiesOfSomeFiles() = runBlocking {
        gallery.photos(
            1L to bytes(300), 2L to bytes(300), 3L to bytes(300, 299), 4L to bytes(300),
            5L to bytes(400), 6L to bytes(400), 7L to bytes(500), 8L to bytes(600), 9L to bytes(0),
        )
        gallery.videos(12L to bytes(300))
        gallery.unknownSize = setOf(8)
        scan()
        suspend fun given(vararg ids: Long) = ids.map { dao.item("synthetic", it)!! }
        suspend fun copies(items: List<IndexedMedia>) = finder.copiesOf(items).let { found ->
            Triple(found.groups.map { group -> group.map { it.id } }, found.changed.map { it.id }, found.unreadable.map { it.id })
        }
        val some = given(1, 3, 7, 9)
        assertEquals(Triple(listOf(listOf(1L, 2L, 4L, 12L)), emptyList<Long>(), emptyList<Long>()), copies(some))
        assertTrue("Only files of the same size are read", gallery.opened.all { it in setOf(1L, 2L, 3L, 4L, 12L) })
        // Nothing tells whether the last one has copies.
        assertEquals(Triple(listOf(listOf(5L, 6L)), emptyList<Long>(), listOf(8L)), copies(given(5, 8)))

        // Every call reads the files as they are now.
        gallery.failOpen = { id, _ -> IOException().takeIf { id == 2L } }
        gallery.generations = mapOf(4L to 9L)
        gallery.hidden = setOf(7)
        val (groups, changed, unreadable) = copies(some)
        assertEquals(listOf(listOf(1L, 12L)), groups)
        assertEquals(setOf(4L, 7L) to listOf(2L), changed.toSet() to unreadable)
        // A file that changes while the others are read is in no group.
        gallery.failOpen = { _, _ -> null }
        gallery.generations = emptyMap()
        gallery.opened.clear()
        // Five openings for the first block of each file, then two for each of three comparisons.
        gallery.beforeOpen = { if (gallery.opened.size == 10) gallery.generations = mapOf(1L to 9L) }
        assertEquals(listOf(listOf(2L, 4L, 12L)), copies(given(1)).first)
        assertTrue("${gallery.opened}", gallery.opened.size > 11)
        // The last look before the system asks reads no content.
        gallery.generations = mapOf(2L to 9L)
        gallery.hidden = setOf(4)
        gallery.opened.clear()
        val read = given(1, 2, 4, 12)
        val lost = finder.changedSince(read)
        assertEquals(setOf(2L, 4L), lost.map { it.id }.toSet())
        assertEquals(emptyList<Long>(), gallery.opened)
        val left = Copies(listOf(read, given(5, 6)), emptySet(), emptySet()).without(lost + given(5))
        assertEquals(listOf(listOf(1L, 12L)), left.groups.map { group -> group.map { it.id } })
        assertEquals(setOf(2L, 4L, 5L), left.changed.map { it.id }.toSet())
        assertEquals(0, gallery.open)
    }

    @Test
    fun leavesOutEmptyAndUnknownSizes() = runBlocking {
        gallery.photos(1L to bytes(0), 2L to bytes(0), 3L to bytes(9), 4L to bytes(9))
        gallery.unknownSize = setOf(3, 4)
        scan()
        assertEquals(DuplicateReport(emptyList(), 0, 0, 0, 0, unknownSize = 2, MissingMedia()), finder.find().copy(scans = emptyMap()))
        assertEquals(emptyList<Long>(), gallery.opened)
    }

    @Test
    fun anUnreachableFileIsCountedAndDoesNotHideTheOthers() = runBlocking {
        for (failure in listOf(FileNotFoundException(), SecurityException(), IllegalStateException())) {
            for (broken in 1L..3L) {
                gallery.photos(1L to bytes(90_000), 2L to bytes(90_000), 3L to bytes(90_000))
                scan()
                // Broken from the start, or only when the whole file is read.
                gallery.failOpen = { id, _ -> failure.takeIf { id == broken } }
                assertReport(listOf((1L..3L) - broken), unreadable = 1)
                gallery.failOpen = { id, time -> failure.takeIf { id == broken && time > 1 } }
                assertReport(listOf((1L..3L) - broken), unreadable = 1)
                gallery.failOpen = { _, _ -> null }
                gallery.failRead = broken
                assertReport(listOf((1L..3L) - broken), unreadable = 1)
                gallery.failRead = null
            }
        }
    }

    @Test
    fun opensNothingOnceTheAccessIsWithdrawn() = runBlocking {
        gallery.photos(1L to bytes(300), 2L to bytes(300), 3L to bytes(300))
        scan()
        for (after in 0..6) {
            access = FULL
            gallery.opened.clear()
            gallery.beforeOpen = { if (gallery.opened.size == after) access = NONE }
            if (after == 0) access = NONE
            try {
                finder.find()
                fail("Expected to stop after $after files")
            } catch (_: MediaReadException.AccessChanged) {
            }
            assertTrue("Opened ${gallery.opened}", gallery.opened.size <= after + 1)
        }
    }

    /** Between the reading of the index and the opening of the file. */
    @Test
    fun doesNotOpenWhatLeftTheSelection() = runBlocking<Unit> {
        access = SELECTED
        gallery.photos(1L to bytes(300), 2L to bytes(300), 3L to bytes(300))
        scan()
        gallery.hidden = setOf(2)
        assertReport(listOf(listOf(1L, 3L)), changed = 1)
        assertTrue(2L !in gallery.opened)

        // Hidden after it was compared.
        gallery.hidden = emptySet()
        gallery.opened.clear()
        gallery.beforeOpen = { if (gallery.opened.size == 6) gallery.hidden = setOf(1) }
        try {
            finder.find()
            fail("Expected to stop with a different selection")
        } catch (_: MediaReadException.AccessChanged) {
        }

        // With a full access the file was removed, or moved to the bin.
        access = FULL
        gallery.hidden = emptySet()
        gallery.beforeOpen = {}
        scan()
        gallery.beforeOpen = { if (gallery.opened.size == 6) gallery.hidden = setOf(1) }
        assertReport(listOf(listOf(2L, 3L)), changed = 1)
    }

    @Test
    fun ignoresDetachedVolumesAndWithdrawnKinds() = runBlocking {
        gallery.card = true
        gallery.photos(1L to bytes(300), 2L to bytes(300))
        gallery.videos(3L to bytes(400), 4L to bytes(400))
        scan()
        assertEquals(listOf(listOf(3L, 4L, 3L, 4L), listOf(1L, 2L, 1L, 2L)), ids(finder.find()))
        gallery.card = false
        access = MediaAccess(true, false, false, MediaAccessStatus.PARTIAL)
        gallery.opened.clear()
        val missing = assertReport(listOf(listOf(1L, 2L))).missing
        assertEquals(MissingMedia(denied = setOf(MediaKind.VIDEO), detached = setOf("card")), missing)
        assertEquals(setOf(1L, 2L), gallery.opened.toSet())
    }

    @Test
    fun earlierGroupsLoseWhatChangedOrLeftTheIndex() = runBlocking {
        gallery.photos(1L to bytes(300), 2L to bytes(300), 3L to bytes(300))
        scan()
        val report = finder.find()
        assertEquals(report, finder.recheck(report))

        gallery.date = mapOf(3L to 99L)
        val two = finder.recheck(report)
        assertEquals(listOf(listOf(1L, 2L)), ids(two))
        assertEquals(listOf(2, 1, 0), listOf(two.compared, two.changed, two.alone))
        gallery.date = mapOf(2L to 99L, 3L to 99L)
        val none = finder.recheck(report)
        assertEquals(emptyList<List<Long>>(), ids(none))
        assertEquals(listOf(0, 2, 1), listOf(none.compared, none.changed, none.alone))
        gallery.date = emptyMap()

        // The rows are removed with the access, and stay out when it returns.
        access = NONE
        try {
            finder.recheck(report)
            fail("Expected to stop without access")
        } catch (_: MediaReadException.AccessChanged) {
        }
        IndexPruner(gallery, dao, { access }, {}).prune()
        access = FULL
        val returned = finder.recheck(report)
        assertEquals(emptyList<List<Long>>(), ids(returned))
        assertEquals(MediaKind.entries.toSet(), returned.missing.unfinished.map { it.kind }.toSet())
    }

    /** An earlier result says again what it leaves out, and does not pass for a complete one. */
    @Test
    fun anEarlierResultSaysWhatItLeavesOutNow() = runBlocking {
        val photos = MediaScope("synthetic", MediaKind.IMAGE)
        gallery.card = true
        gallery.photos(1L to bytes(300), 2L to bytes(300))
        scan()
        val report = finder.find()
        assertTrue(finder.recheck(report).missing.isEmpty())

        gallery.photos(1L to bytes(300), 2L to bytes(300), 3L to bytes(300))
        gallery.generations = mapOf(3L to gallery.generation + 1)
        val outdated = finder.recheck(report)
        assertEquals(ids(report), ids(outdated))
        assertEquals(setOf(photos, photos.copy(volume = "card")), outdated.missing.outdated)
        // The new scan knows the third copy, but this result does not.
        scan()
        assertTrue(photos in finder.recheck(report).missing.unfinished)
        assertTrue(finder.find().missing.isEmpty())

        val later = finder.find()
        gallery.card = false
        val removed = finder.recheck(later)
        assertEquals(listOf(listOf(1L, 2L, 3L)), ids(removed))
        assertEquals(3 to setOf("card"), removed.changed to removed.missing.detached)

        // During the check itself.
        gallery.card = true
        for (loss in listOf({ gallery.card = false }, { access = MediaAccess(true, false, false, MediaAccessStatus.PARTIAL) })) {
            var pages = 0
            gallery.beforePage = { if (++pages == 2) loss() }
            try {
                finder.recheck(later)
                fail("Expected to stop")
            } catch (_: MediaReadException) {
            }
            gallery.beforePage = {}
            gallery.card = true
            access = FULL
        }
    }

    /** Android reads a long result in parts, and a scan can add rows between them. */
    @Test
    fun aScanDuringTheReadRepeatsNoItem() = runBlocking {
        val name = "synthetic-duplicates.db"
        context.deleteDatabase(name)
        val file = Room.databaseBuilder(context, ReKeepIndexDatabase::class.java, name).build()
        try {
            val writable = file.openHelper.writableDatabase
            fun insert(first: Int, count: Int) = writable.execSQL("""
                WITH RECURSIVE n(i) AS (SELECT $first UNION ALL SELECT i + 1 FROM n WHERE i + 1 < ${first + count})
                INSERT INTO indexed_media SELECT 'synthetic', i, 'IMAGE', 1000 + i / 2, 5, 1,
                    '00000000-0000-0000-0000-000000000000' FROM n
            """)
            insert(0, 30_000)
            repeat(5) {
                val writer = launch(Dispatchers.IO) {
                    var next = 30_000
                    while (isActive && next < 60_000) {
                        // Larger than all the others, so that every row already read moves forward.
                        insert(next, 200)
                        next += 200
                        delay(10)
                    }
                }
                val rows = file.indexDao().sharingSize(setOf("synthetic"), setOf(IndexKind.IMAGE))
                writer.cancelAndJoin()
                writable.execSQL("DELETE FROM indexed_media WHERE id >= 30000")
                assertTrue("${rows.size} rows", rows.size >= 30_000)
                assertEquals("Items read twice", 0, rows.size - rows.distinctBy { it.id }.size)
            }
        } finally {
            file.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun aFileThatDoesNotEndAtItsSizeIsUnreadable() = runBlocking {
        for (end in listOf(100, 65_536, 100_000, 199_999, 200_001)) {
            gallery.photos(1L to bytes(200_000), 2L to bytes(200_000, 150_000), 3L to bytes(200_000))
            scan()
            gallery.actual = { file -> file.copyOf(end) }
            val report = finder.find()
            assertEquals(emptyList<List<Long>>(), ids(report))
            // Files already found different, or left alone, need not be read to their end.
            assertTrue("$end", report.unreadable >= 1)
            assertEquals("$end", 3, report.compared + report.unreadable + report.alone)
            gallery.actual = { it }
            assertReport(listOf(listOf(1L, 3L)))
        }
    }

    /** The first file equals the second when they are compared, and the third a moment later. */
    @Test
    fun filesComparedWithAChangingOneAreComparedAgain() = runBlocking {
        val before = bytes(200_000)
        val after = bytes(200_000, 150_000)
        gallery.photos(1L to before, 2L to before, 3L to after, 4L to after)
        scan()
        gallery.beforeOpen = {
            // Three opened for their first block, one more for the last item, and then the first pair.
            if (gallery.opened.size == 6) gallery.photos(1L to after, 2L to before, 3L to after, 4L to after)
        }
        // MediaStore reports the change only at the end.
        gallery.beforeItem = { if (gallery.opened.size == 10) gallery.generations = mapOf(1L to 2L) }
        val report = finder.find()
        assertEquals(listOf(listOf(3L, 4L)), ids(report))
        assertEquals(3 to 1, report.compared to report.changed)
    }

    @Test
    fun aNewGenerationOrIndexRowMakesAnItemOld() = runBlocking {
        gallery.photos(1L to bytes(300), 2L to bytes(300), 3L to bytes(300))
        scan()
        val report = finder.find()
        gallery.generations = mapOf(2L to 2L)
        assertEquals(listOf(listOf(1L, 3L)), ids(finder.recheck(report)))
        gallery.generations = emptyMap()
        for (change in listOf("size = 301", "dateModified = 6", "generation = 2", "kind = 'VIDEO'")) {
            database.openHelper.writableDatabase.execSQL("UPDATE indexed_media SET $change WHERE id = 3")
            assertEquals(change, listOf(listOf(1L, 2L)), ids(finder.recheck(report)))
            database.openHelper.writableDatabase.execSQL(
                "UPDATE indexed_media SET size = 300, dateModified = 5, generation = 1, kind = 'IMAGE' WHERE id = 3",
            )
        }
        assertEquals(report, finder.recheck(report))
    }

    @Test
    fun aFailingCloseChangesNothing() = runBlocking {
        gallery.photos(1L to bytes(300), 2L to bytes(300))
        scan()
        for (failure in listOf(IOException(), IllegalStateException())) {
            gallery.failClose = failure
            assertReport(listOf(listOf(1L, 2L)))
        }
    }

    @Test
    fun aFileWithNothingLeftToCompareIsCountedApart() = runBlocking {
        gallery.photos(
            1L to bytes(300), 2L to bytes(300), 3L to bytes(400), 4L to bytes(400), 5L to bytes(500), 6L to bytes(500),
        )
        scan()
        gallery.hidden = setOf(4)
        gallery.failOpen = { id, _ -> FileNotFoundException().takeIf { id == 2L } }
        val report = assertReport(listOf(listOf(5L, 6L)), unreadable = 1, changed = 1)
        assertEquals(2 to 2, report.compared to report.alone)
    }

    /** Otherwise all the files would look unreadable, or changed, in a report that seems complete. */
    @Test
    fun failsWhenAVolumeOrMediaStoreIsLost() = runBlocking {
        gallery.photos(1L to bytes(300), 2L to bytes(300), 3L to bytes(300))
        for (after in 0..6) for (provider in listOf(false, true)) {
            gallery.card = true
            gallery.failItem = null
            gallery.beforeOpen = {}
            scan()
            gallery.beforeOpen = {
                if (gallery.opened.size == after) {
                    if (provider) gallery.failItem = MediaReadException.CursorUnavailable() else gallery.card = false
                }
            }
            try {
                finder.find()
                fail("Expected to stop after $after files")
            } catch (failure: MediaReadException) {
                assertEquals(
                    if (provider) MediaReadException.CursorUnavailable::class else MediaReadException.VolumeUnavailable::class,
                    failure::class,
                )
            }
            assertEquals(0, gallery.open)
        }
    }

    @Test
    fun saysWhatTheResultLeavesOut() = runBlocking {
        val photos = MediaScope("synthetic", MediaKind.IMAGE)
        val videos = MediaScope("synthetic", MediaKind.VIDEO)
        gallery.photos(1L to bytes(300), 2L to bytes(300))
        assertEquals(MissingMedia(unfinished = setOf(photos, videos)), finder.find().missing)
        scan()
        assertTrue(finder.find().missing.isEmpty())

        val writable = database.openHelper.writableDatabase
        writable.execSQL("UPDATE scan_checkpoint SET pending = 1 WHERE kind = 'VIDEO'")
        assertEquals(MissingMedia(unfinished = setOf(videos)), finder.find().missing)
        scan()
        // Another scan starts and ends while the files are read.
        gallery.beforeOpen = {
            val pending = if (gallery.opened.size == 1) 1 else 0
            writable.execSQL("UPDATE scan_checkpoint SET pending = $pending WHERE kind = 'IMAGE'")
        }
        writable.execSQL("UPDATE scan_checkpoint SET pending = 1 WHERE kind = 'IMAGE'")
        assertEquals(MissingMedia(unfinished = setOf(photos)), finder.find().missing)
        // Or it only starts.
        gallery.beforeOpen = {}
        scan()
        gallery.beforeOpen = { writable.execSQL("UPDATE scan_checkpoint SET pending = 1 WHERE kind = 'IMAGE'") }
        assertEquals(MissingMedia(unfinished = setOf(photos)), finder.find().missing)
        gallery.beforeOpen = {}
        scan()
        writable.execSQL("UPDATE scan_checkpoint SET mediaStoreVersion = 'old' WHERE kind = 'IMAGE'")
        assertEquals(MissingMedia(unfinished = setOf(photos)), finder.find().missing)
        scan()
        access = SELECTED
        assertEquals(
            MissingMedia(unfinished = setOf(photos, videos), selected = MediaKind.entries.toSet()), finder.find().missing,
        )
        scan()
        assertEquals(MissingMedia(selected = MediaKind.entries.toSet()), finder.find().missing)
    }

    /** The most common case: a photo is taken, or a copy is saved, after the scan. */
    @Test
    fun saysThatSomethingIsNewerThanTheScan() = runBlocking {
        val photos = MissingMedia(outdated = setOf(MediaScope("synthetic", MediaKind.IMAGE)))
        for (grants in listOf(FULL, SELECTED)) for (generations in listOf(true, false)) {
            val name = "$grants $generations"
            access = grants
            gallery.hasGenerations = generations
            val selected = if (grants == FULL) emptySet() else MediaKind.entries.toSet()
            gallery.photos(1L to bytes(300), 2L to bytes(400))
            gallery.videos(8L to bytes(500))
            scan()
            assertEquals(name, MissingMedia(selected = selected), finder.find().missing)
            // Unlike a new file, a removed one is only counted.
            gallery.photos(1L to bytes(300))
            assertEquals(name, MissingMedia(selected = selected), finder.find().missing)

            gallery.photos(1L to bytes(300), 2L to bytes(400), 3L to bytes(300))
            gallery.generations = mapOf(3L to gallery.generation + 1)
            val added = finder.find()
            assertEquals(name, emptyList<List<Long>>(), ids(added))
            assertEquals(name, photos.copy(selected = selected), added.missing)
            scan()
            assertEquals(name, listOf(listOf(1L, 3L)), ids(finder.find()))

            // A file of a size of its own becomes a copy of another one.
            gallery.photos(1L to bytes(300), 2L to bytes(300), 3L to bytes(301))
            scan()
            gallery.photos(1L to bytes(300), 2L to bytes(300), 3L to bytes(300))
            gallery.generations = mapOf(3L to gallery.generation + 1)
            assertEquals(name, photos.copy(selected = selected), finder.find().missing)
            gallery.generations = emptyMap()
        }
    }

    @Test
    fun aScanThatStartsAndEndsMeanwhileIsReported() = runBlocking {
        gallery.photos(1L to bytes(300), 2L to bytes(300))
        scan()
        gallery.beforeOpen = {
            if (gallery.opened.size == 1) database.openHelper.writableDatabase.execSQL(
                "UPDATE scan_checkpoint SET reconciliationToken = 'another' WHERE kind = 'IMAGE'",
            )
        }
        assertEquals(setOf(MediaScope("synthetic", MediaKind.IMAGE)), finder.find().missing.unfinished)
    }

    @Test
    fun onlyVolumesWithItemsAreDetached() = runBlocking {
        gallery.photos(1L to bytes(300), 2L to bytes(300))
        gallery.card = true
        scan()
        val writable = database.openHelper.writableDatabase
        // Rows left by Android 9, where all the storage was one volume.
        writable.execSQL("""
            INSERT INTO indexed_media SELECT 'external', id, kind, size, dateModified, generation, reconciliationToken
            FROM indexed_media WHERE volume = 'synthetic'
        """)
        gallery.card = false
        assertEquals(MissingMedia(detached = setOf("card")), finder.find().missing)
        // The card was scanned, and was empty.
        writable.execSQL("DELETE FROM indexed_media WHERE volume = 'card'")
        assertTrue(finder.find().missing.isEmpty())
    }

    @Test
    fun recheckingFailsWhenMediaStoreDoesNotAnswer() = runBlocking<Unit> {
        gallery.photos(1L to bytes(300), 2L to bytes(300))
        scan()
        val report = finder.find()
        gallery.beforePage = { throw MediaReadException.CursorUnavailable() }
        try {
            finder.recheck(report)
            fail("Expected to fail")
        } catch (_: MediaReadException.CursorUnavailable) {
        }
    }

    @Test
    fun stopsInTheMiddleOfAFileWhenCancelled() = runBlocking {
        gallery.photos(1L to bytes(5_000_000), 2L to bytes(5_000_000))
        scan()
        var read = 0L
        val job = launch(start = CoroutineStart.LAZY) { finder.find() }
        gallery.afterRead = { count ->
            read += count
            if (read > 1_000_000) job.cancel()
            // The cancellation comes from another thread.
            Thread.sleep(5)
        }
        job.join()
        assertTrue(job.isCancelled)
        // The thread that reads closes the files by itself.
        awaitClosed()
        assertTrue("Read $read bytes", read < 1_500_000)
    }

    /** On Android 10 opening a file sometimes never ends. */
    @Test
    fun aFileThatNeverAnswersIsLeftOut() = runBlocking {
        for (whileReading in listOf(false, true)) {
            gallery.photos(*(1L..4L).map { it to bytes(200_000) }.toTypedArray())
            scan()
            val answer = CountDownLatch(1)
            val wait: (Long) -> Unit = { if (it == 2L) answer.await() }
            if (whileReading) gallery.beforeRead = wait else gallery.beforeItemOpen = wait
            try {
                val finder = DuplicateFinder(gallery, gallery, dao, { access }, LIMIT_MS)
                val report = finder.find()
                assertEquals(listOf(listOf(1L, 3L, 4L)), ids(report))
                assertEquals(1, report.unreadable)
                // It still does not answer, so it is not opened again.
                gallery.opened.clear()
                assertEquals(listOf(listOf(1L, 3L, 4L)), ids(finder.find()))
                assertTrue(2L !in gallery.opened)
                // Nobody can say whether it has copies.
                val all = (1L..4L).map { dao.item("synthetic", it)!! }
                val copies = finder.copiesOf(all)
                assertEquals(listOf(2L), copies.unreadable.map { it.id })
                assertEquals(listOf(listOf(1L, 3L, 4L)), copies.groups.map { group -> group.map { it.id } })
            } finally {
                answer.countDown()
            }
            awaitClosed()
            gallery.beforeRead = {}
            gallery.beforeItemOpen = {}
            assertReport(listOf(listOf(1L, 2L, 3L, 4L)))
        }
    }

    /** With the permission Android 10 opens the file in another way. */
    @Test
    fun aStuckFileIsTriedAgainWithTheLocation() = runBlocking {
        gallery.photos(1L to bytes(300), 2L to bytes(300))
        scan()
        val answer = CountDownLatch(1)
        gallery.isWhole = false
        gallery.beforeItemOpen = { if (!gallery.isWhole) answer.await() }
        try {
            val finder = DuplicateFinder(gallery, gallery, dao, { access }, LIMIT_MS)
            assertEquals(emptyList<List<Long>>(), ids(finder.find()))
            gallery.isWhole = true
            assertEquals(listOf(listOf(1L, 2L)), ids(finder.find()))
        } finally {
            answer.countDown()
        }
        awaitClosed()
    }

    @Test
    fun aProviderThatNeverAnswersStopsTheSearch() = runBlocking {
        gallery.photos(*(1L..20L).map { it to bytes(300) }.toTypedArray())
        scan()
        val answer = CountDownLatch(1)
        gallery.beforeItemOpen = { answer.await() }
        try {
            DuplicateFinder(gallery, gallery, dao, { access }, LIMIT_MS).find()
            fail("Expected to stop")
        } catch (_: MediaReadException.ProviderFailed) {
        } finally {
            answer.countDown()
        }
        assertEquals(FileReads.MOST_LEFT, gallery.opened.size)
        awaitClosed()
    }

    /** Opening the first file can take long. */
    @Test
    fun doesNotOpenWhatLeftWhileTheOtherOneOpened() = runBlocking {
        gallery.photos(1L to bytes(300), 2L to bytes(300))
        scan()
        gallery.beforeOpen = { if (gallery.opened.size == 2) gallery.hidden = setOf(2) }
        assertReport(emptyList(), changed = 1)
        assertEquals(listOf(1L, 2L, 1L), gallery.opened)
    }

    @Test
    fun aSlowFileIsStillRead() = runBlocking {
        gallery.photos(1L to bytes(200_000), 2L to bytes(200_000))
        scan()
        gallery.beforeRead = { Thread.sleep(LIMIT_MS / 10) }
        val finder = DuplicateFinder(gallery, gallery, dao, { access }, LIMIT_MS)
        assertEquals(listOf(listOf(1L, 2L)), ids(finder.find()))
    }

    @Test
    fun cancellingDoesNotWaitForAFile() = runBlocking<Unit> {
        gallery.photos(1L to bytes(300), 2L to bytes(300))
        scan()
        val answer = CountDownLatch(1)
        val waiting = CompletableDeferred<Unit>()
        gallery.beforeItemOpen = { waiting.complete(Unit); answer.await() }
        try {
            val job = launch(Dispatchers.IO) { finder.find() }
            waiting.await()
            // Much less than the limit of ten seconds.
            withTimeout(5_000) { job.cancelAndJoin() }
        } finally {
            answer.countDown()
        }
        awaitClosed()
        gallery.beforeItemOpen = {}
        assertReport(listOf(listOf(1L, 2L)))
    }

    /** With the real check, which dissolves a group of two when one of them changes or is missing. */
    @Test
    fun aGroupThatACheckDissolvesStaysProtected() = runBlocking {
        for (changes in listOf(true, false)) for (newProcess in listOf(true, false)) {
            val label = "$changes $newProcess"
            gallery.photos(1L to bytes(300), 2L to bytes(300))
            scan()
            val store = Store()
            var session = ReviewSession(this, Source(), store)
            session.openAndWait(ReviewCategory.DUPLICATES)
            assertEquals(label, listOf(listOf(1L, 2L)), session.groups())

            if (changes) gallery.generations = mapOf(1L to gallery.generation + 1) else gallery.hidden = setOf(1L)
            session.openAndWait(ReviewCategory.DUPLICATES)
            assertEquals(label, emptyList<List<Long>>(), session.groups())
            gallery.hidden = emptySet()
            scan()

            if (newProcess) session = ReviewSession(this, Source(), store)
            session.openAndWait(ReviewCategory.SCREENSHOTS)
            val (first, second) = listOf(1L, 2L).map { dao.item("synthetic", it)!! }
            session.choose(first, Choice.BIN)
            session.choose(second, Choice.BIN)
            assertTrue(label, listOf(first, second).any { session.state.value.choices.of(it) == null })
            assertEquals(label, ReviewMessage.REFUSED_LAST_COPY, session.state.value.message)

            // A new search finds them again, and then one of them can be marked.
            session.openAndWait(ReviewCategory.DUPLICATES)
            session.searchAgain()
            session.awaitResult()
            assertEquals(label, listOf(listOf(1L, 2L)), session.groups())
            session.choose(second, Choice.BIN)
            session.choose(first, Choice.BIN)
            assertEquals(label, listOf(null, Choice.BIN), listOf(first, second).map(session.state.value.choices::of))
        }
    }

    private suspend fun ReviewSession.openAndWait(category: ReviewCategory) {
        open(category)
        awaitResult()
    }

    private suspend fun ReviewSession.awaitResult() = withTimeout(10_000) {
        state.first { it.result !is ReviewResult.Working }
        assertTrue("${state.value.result}", state.value.result is ReviewResult.Ready)
    }

    private fun ReviewSession.groups() = (state.value.result as ReviewResult.Ready).groups.map { group -> group.map { it.id } }

    private inner class Source : ReviewSource {
        override suspend fun duplicates(onProgress: suspend (Int, Int) -> Unit) = finder.find(onProgress)
        override suspend fun recheck(report: DuplicateReport) = finder.recheck(report)
        override suspend fun similar(onProgress: suspend (Int, Int) -> Unit) = error("Not used")
        override suspend fun videos(order: VideoOrder) = error("Not used")
        override fun readsLocation() = true

        override fun epoch() = "epoch"

        /** Every photo that is in the index. */
        override suspend fun provenance() = ProvenanceReport(
            dao.collection("synthetic", IndexKind.IMAGE).map { CategoryItem(it, Evidence.PROBABLE) }, emptyList(), 0, 0, MissingMedia(),
        )
    }

    /** Goes through the text of the real file. */
    private class Store : ReviewStore {
        private var text = ""
        override suspend fun load(epoch: String) = decodeChoices(text, epoch) ?: Choices()
        override fun save(epoch: String, choices: Choices) { text = choices.encode(epoch) }
    }

    private suspend fun assertReport(groups: List<List<Long>>, unreadable: Int = 0, changed: Int = 0): DuplicateReport {
        gallery.times.clear()
        val report = finder.find()
        assertEquals(groups, ids(report))
        assertEquals(unreadable to changed, report.unreadable to report.changed)
        assertEquals(0, gallery.open)
        return report
    }

    /** What is left behind closes its files when it ends. */
    private suspend fun awaitClosed() = withTimeout(5_000) { while (gallery.open > 0 || gallery.waiting > 0) delay(10) }

    private suspend fun scan() {
        gallery.generation++
        IndexScanner(gallery, dao, { access }).scan {}
        gallery.opened.clear()
    }

    private fun ids(report: DuplicateReport) = report.groups.map { it.ids() }
    private fun DuplicateGroup.ids() = items.map(IndexedMedia::id)

    /** The same bytes each time, except for the one at [changed]. */
    private fun bytes(size: Int, changed: Int = -1) =
        ByteArray(size) { (it * 31 + it / 256).toByte() }.also { if (changed >= 0) it[changed]++ }

    private inner class Gallery : MediaSource, MediaContent {
        private var files = mapOf<MediaKind, Map<Long, ByteArray>>()
        var generation = 0L
        var hasGenerations = true
        var card = false
        var hidden = emptySet<Long>()
        var unknownSize = emptySet<Long>()
        var date = emptyMap<Long, Long>()
        var generations = emptyMap<Long, Long>()
        var beforeOpen: () -> Unit = {}
        override var isWhole = true
        var beforeItemOpen: (Long) -> Unit = {}
        var beforeRead: (Long) -> Unit = {}
        var beforeItem: () -> Unit = {}
        var beforePage: () -> Unit = {}
        var failItem: MediaReadException? = null
        var afterRead: (Int) -> Unit = {}
        var failClose: Exception? = null

        /** What the stream returns for the bytes of a file. */
        var actual: (ByteArray) -> ByteArray = { it }
        var failOpen: (id: Long, time: Int) -> Exception? = { _, _ -> null }
        var failRead: Long? = null
        val opened: MutableList<Long> = Collections.synchronizedList(mutableListOf<Long>())
        val times = mutableMapOf<Long, Int>()
        private val streams = AtomicInteger()
        private val calls = AtomicInteger()
        val open get() = streams.get()
        val waiting get() = calls.get()

        fun photos(vararg items: Pair<Long, ByteArray>) { files = files + (MediaKind.IMAGE to items.toMap()) }
        fun videos(vararg items: Pair<Long, ByteArray>) { files = files + (MediaKind.VIDEO to items.toMap()) }

        override fun volumes() = if (card) setOf("card", "synthetic") else setOf("synthetic")

        override fun snapshot(scope: MediaScope) =
            MediaSnapshot("synthetic-version", generation.takeIf { hasGenerations }, access.coverage(scope.kind) ?: throw MediaReadException.AccessChanged())

        override fun page(scope: MediaScope, afterId: Long, limit: Int, changedSince: Long?): List<MediaRow> {
            beforePage()
            if (access.coverage(scope.kind) == null) throw MediaReadException.AccessChanged()
            if (scope.volume !in volumes()) throw MediaReadException.VolumeUnavailable()
            return visible(scope).filter { it.key > afterId }.toSortedMap().entries.map { (id, file) ->
                MediaRow(id, file.size.toLong().takeIf { id !in unknownSize }, date[id] ?: 5, (generations[id] ?: 1).takeIf { hasGenerations })
            }.filter { changedSince == null || it.generation!! > changedSince }.take(limit)
        }

        override fun item(scope: MediaScope, id: Long): MediaRow? {
            beforeItem()
            failItem?.let { throw it }
            return super.item(scope, id)
        }

        override fun count(scope: MediaScope) = visible(scope).size.toLong()

        private fun visible(scope: MediaScope) = files[scope.kind].orEmpty().filterKeys { it !in hidden }

        override fun readGrantedUri(uri: Uri): GrantedMedia? = null

        override fun open(scope: MediaScope, id: Long): InputStream {
            beforeOpen()
            opened += id
            val time = times.merge(id, 1, Int::plus)!!
            failOpen(id, time)?.let { throw it }
            calls.incrementAndGet()
            try {
                beforeItemOpen(id)
                streams.incrementAndGet()
            } finally {
                calls.decrementAndGet()
            }
            return object : FilterInputStream(actual(files.getValue(scope.kind).getValue(id)).inputStream()) {
                private var total = 0

                /** Returns less than asked, as a real provider can. */
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    beforeRead(id)
                    if (id == failRead && total > 70_000) throw IOException()
                    return super.read(buffer, offset, minOf(length, 7_001)).also {
                        total += it
                        afterRead(it)
                    }
                }

                override fun close() {
                    streams.decrementAndGet()
                    super.close()
                    failClose?.let { throw it }
                }
            }
        }
    }

    private companion object {
        const val LIMIT_MS = 1_000L
        val FULL = MediaAccess(true, true, false, MediaAccessStatus.GRANTED)
        val SELECTED = MediaAccess(false, false, true, MediaAccessStatus.PARTIAL)
        val NONE = MediaAccess(false, false, false, MediaAccessStatus.REVOKED)
    }
}
