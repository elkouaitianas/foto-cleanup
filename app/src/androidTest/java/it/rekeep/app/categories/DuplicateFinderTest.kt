package it.rekeep.app.categories

import android.net.Uri
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import it.rekeep.app.index.IndexedMedia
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
import it.rekeep.app.work.IndexPruner
import it.rekeep.app.work.IndexScanner
import it.rekeep.app.work.coverage
import java.io.FileNotFoundException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.runBlocking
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

    @Test
    fun leavesOutEmptyAndUnknownSizes() = runBlocking {
        gallery.photos(1L to bytes(0), 2L to bytes(0), 3L to bytes(9), 4L to bytes(9))
        gallery.unknownSize = setOf(3, 4)
        scan()
        assertEquals(DuplicateReport(emptyList(), 0, 0), finder.find())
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
    fun doesNotOpenWhatLeftTheSelection() = runBlocking {
        access = SELECTED
        gallery.photos(1L to bytes(300), 2L to bytes(300), 3L to bytes(300))
        scan()
        gallery.hidden = setOf(2)
        assertReport(listOf(listOf(1L, 3L)), unreadable = 1)
        assertTrue(2L !in gallery.opened)

        // Hidden after it was compared.
        gallery.hidden = emptySet()
        gallery.opened.clear()
        gallery.beforeOpen = { if (gallery.opened.size == 6) gallery.hidden = setOf(1) }
        assertEquals(listOf(listOf(2L, 3L)), ids(finder.find()))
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
        assertReport(listOf(listOf(1L, 2L)), unreadable = 0)
        assertEquals(setOf(1L, 2L), gallery.opened.toSet())
    }

    @Test
    fun earlierGroupsLoseWhatChangedOrLeftTheIndex() = runBlocking {
        gallery.photos(1L to bytes(300), 2L to bytes(300), 3L to bytes(300))
        scan()
        val groups = finder.find().groups
        assertEquals(groups, finder.retainCurrent(groups))

        gallery.date = mapOf(3L to 99L)
        assertEquals(listOf(listOf(1L, 2L)), finder.retainCurrent(groups).map { it.ids() })
        gallery.date = emptyMap()

        // The rows are removed with the access, and stay out when it returns.
        access = NONE
        assertEquals(emptyList<DuplicateGroup>(), finder.retainCurrent(groups))
        IndexPruner(gallery, dao, { access }, {}).prune()
        access = FULL
        assertEquals(emptyList<DuplicateGroup>(), finder.retainCurrent(groups))
    }

    private suspend fun assertReport(groups: List<List<Long>>, unreadable: Int) {
        gallery.times.clear()
        val report = finder.find()
        assertEquals(groups, ids(report))
        assertEquals(unreadable, report.unreadable)
        assertEquals(0, gallery.open)
    }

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
        var card = false
        var hidden = emptySet<Long>()
        var unknownSize = emptySet<Long>()
        var date = emptyMap<Long, Long>()
        var beforeOpen: () -> Unit = {}
        var failOpen: (id: Long, time: Int) -> Exception? = { _, _ -> null }
        var failRead: Long? = null
        val opened = mutableListOf<Long>()
        val times = mutableMapOf<Long, Int>()
        var open = 0

        fun photos(vararg items: Pair<Long, ByteArray>) { files = files + (MediaKind.IMAGE to items.toMap()) }
        fun videos(vararg items: Pair<Long, ByteArray>) { files = files + (MediaKind.VIDEO to items.toMap()) }

        override fun volumes() = if (card) setOf("card", "synthetic") else setOf("synthetic")

        override fun snapshot(scope: MediaScope) =
            MediaSnapshot("synthetic-version", generation, access.coverage(scope.kind)!!)

        override fun page(scope: MediaScope, afterId: Long, limit: Int, changedSince: Long?): List<MediaRow> {
            if (access.coverage(scope.kind) == null) throw MediaReadException.AccessChanged()
            if (scope.volume !in volumes()) throw MediaReadException.VolumeUnavailable()
            return visible(scope).filter { it.key > afterId }.toSortedMap().entries.take(limit).map { (id, file) ->
                MediaRow(id, file.size.toLong().takeIf { id !in unknownSize }, date[id] ?: 5, 1)
            }.filter { changedSince == null || changedSince < 1 }
        }

        override fun count(scope: MediaScope) = visible(scope).size.toLong()

        private fun visible(scope: MediaScope) = files[scope.kind].orEmpty().filterKeys { it !in hidden }

        override fun readGrantedUri(uri: Uri): GrantedMedia? = null

        override fun open(scope: MediaScope, id: Long): InputStream {
            beforeOpen()
            opened += id
            val time = times.merge(id, 1, Int::plus)!!
            failOpen(id, time)?.let { throw it }
            open++
            return object : FilterInputStream(files.getValue(scope.kind).getValue(id).inputStream()) {
                private var total = 0

                /** Returns less than asked, as a real provider can. */
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (id == failRead && total > 70_000) throw IOException()
                    return super.read(buffer, offset, minOf(length, 7_001)).also { total += it }
                }

                override fun close() {
                    open--
                    super.close()
                }
            }
        }
    }

    private companion object {
        val FULL = MediaAccess(true, true, false, MediaAccessStatus.GRANTED)
        val SELECTED = MediaAccess(false, false, true, MediaAccessStatus.PARTIAL)
        val NONE = MediaAccess(false, false, false, MediaAccessStatus.REVOKED)
    }
}
