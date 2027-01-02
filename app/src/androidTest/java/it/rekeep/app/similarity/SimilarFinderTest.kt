package it.rekeep.app.similarity

import android.net.Uri
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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
import java.io.IOException
import java.util.Collections
import java.util.Random
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SimilarFinderTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val database = Room.inMemoryDatabaseBuilder(context, ReKeepIndexDatabase::class.java).build()
    private val dao = database.indexDao()
    @Volatile private var access = FULL
    private val gallery = Gallery()
    private val finder = SimilarFinder(gallery, gallery, dao, { access }, 120_000)

    @After
    fun close() = database.close()

    @Test
    fun groupsSimilarPhotosAndCountsTheOthers() = runBlocking {
        gallery.photos = mapOf(
            1L to Photo(1, size = 10), 2L to Photo(2, size = 50), 3L to Photo(1, light = 0.9, size = 20),
            4L to Photo(3), 5L to Photo(2, light = 1.1, size = 60), 6L to Photo(1, light = 0.8, size = 5),
            7L to Photo(plain = true), 8L to Photo(1, failure = IOException()), 9L to Photo(1, failure = OutOfMemoryError()),
        )
        scan()
        gallery.hidden = setOf(4)
        val steps = mutableListOf<Pair<Int, Int>>()
        val report = finder.find { done, total -> steps += done to total }
        // The group that takes most space comes first.
        assertEquals(listOf(listOf(2L, 5L), listOf(1L, 3L, 6L)), report.ids())
        assertEquals(listOf(1, 2, 1), listOf(report.changed, report.unreadable, report.plain))
        assertEquals((0..8).map { it to 8 }, steps)
        // The videos are not compared, and nothing may suggest that they are.
        assertTrue(gallery.read.none { it > 9 })
    }

    @Test
    fun readsOnlyNewAndChangedPhotosAgain() = runBlocking {
        gallery.photos = mapOf(1L to Photo(1), 2L to Photo(1, light = 0.9), 3L to Photo(plain = true), 4L to Photo(2))
        scan()
        assertEquals(listOf(listOf(1L, 2L)), finder.find().ids())
        gallery.read.clear()
        val steps = mutableListOf<Pair<Int, Int>>()
        val again = finder.find { done, total -> steps += done to total }
        assertEquals(listOf(listOf(1L, 2L)) to 1, again.ids() to again.plain)
        assertEquals(listOf(4 to 4), steps)
        assertEquals(emptyList<Long>(), gallery.read)

        // The second one now shows another scene, and a new one joins it.
        gallery.photos = gallery.photos + mapOf(2L to Photo(2, light = 0.9, generation = 2), 5L to Photo(1, light = 1.1))
        scan()
        assertEquals(setOf(listOf(2L, 4L), listOf(1L, 5L)), finder.find().ids().toSet())
        assertEquals(setOf(2L, 5L), gallery.read.toSet())
        assertEquals(5, dao.fingerprints("synthetic", Fingerprint.VERSION).size)
    }

    @Test
    fun anInterruptedSearchGoesOn() = runBlocking {
        gallery.photos = (1L..30L).associateWith { Photo(it.toInt() % 3) }
        scan()
        val half = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.IO) { finder.find { done, _ -> if (done == 12) half.complete(Unit) } }
        half.await()
        job.cancelAndJoin()
        val saved = dao.fingerprints("synthetic", Fingerprint.VERSION).map { it.id }.toSet()
        assertTrue("$saved", saved.size >= 12)
        gallery.read.clear()
        assertEquals(3, finder.find().groups.size)
        // What was read but not yet saved is read again.
        assertEquals((1L..30L).toSet() - saved, gallery.read.toSet())
    }

    @Test
    fun aPhotoThatNeverAnswersIsLeftOut() = runBlocking {
        val finder = SimilarFinder(gallery, gallery, dao, { access }, LIMIT_MS)
        gallery.photos = (1L..6L).associateWith { Photo(1) }
        scan()
        val answer = CountDownLatch(1)
        gallery.beforeRead = { if (it == 2L) answer.await() }
        try {
            val report = finder.find()
            assertEquals(listOf(listOf(1L, 3L, 4L, 5L, 6L)) to 1, report.ids() to report.unreadable)
        } finally {
            answer.countDown()
        }
        gallery.beforeRead = {}
        withTimeout(10_000) { while (finder.find().unreadable > 0) Thread.sleep(10) }
    }

    /** As it was read, it is no longer the one in the gallery. */
    @Test
    fun aPhotoThatChangesWhileItIsReadIsNotKept() = runBlocking {
        for (removed in listOf(false, true)) {
            gallery.photos = mapOf(1L to Photo(1), 2L to Photo(1), 3L to Photo(1))
            gallery.hidden = emptySet()
            dao.forget("synthetic", it.rekeep.app.index.MediaKind.IMAGE)
            scan()
            gallery.beforeRead = {
                if (it == 2L) {
                    if (removed) gallery.hidden = setOf(2) else gallery.photos = gallery.photos + (2L to Photo(1, generation = 9))
                }
            }
            val report = finder.find()
            assertEquals(listOf(listOf(1L, 3L)) to 1, report.ids() to report.changed)
            assertEquals(setOf(1L, 3L), dao.fingerprints("synthetic", Fingerprint.VERSION).map { it.id }.toSet())
            gallery.beforeRead = {}
        }
    }

    @Test
    fun withoutAccessNothingIsKept() = runBlocking {
        gallery.photos = (1L..10L).associateWith { Photo(1) }
        scan()
        gallery.beforeRead = { if (gallery.read.size == 5) access = NONE }
        try {
            finder.find()
            fail("Expected to stop")
        } catch (_: MediaReadException.AccessChanged) {
        }
        gallery.beforeRead = {}
        assertTrue(gallery.read.size < 8)
        IndexPruner(gallery, dao, { access }) {}.prune()
        assertEquals(0, dao.fingerprints("synthetic", Fingerprint.VERSION).size)

        // Only two of them are allowed now.
        access = FULL
        scan()
        finder.find()
        access = SELECTED
        gallery.hidden = (3L..10L).toSet()
        IndexPruner(gallery, dao, { access }) {}.prune()
        assertEquals(setOf(1L, 2L), dao.fingerprints("synthetic", Fingerprint.VERSION).map { it.id }.toSet())
    }

    private suspend fun scan() {
        IndexScanner(gallery, dao, { access }).scan {}
        gallery.read.clear()
    }

    private fun SimilarReport.ids() = groups.map { group -> group.map { it.id } }

    private class Photo(
        val scene: Int = 0, val light: Double = 1.0, val plain: Boolean = false, val size: Long = 10,
        val generation: Long = 1, val failure: Throwable? = null,
    )

    private inner class Gallery : MediaSource, PhotoPixels {
        @Volatile var photos = mapOf<Long, Photo>()
        @Volatile var hidden = emptySet<Long>()
        @Volatile var beforeRead: (Long) -> Unit = {}
        val read: MutableList<Long> = Collections.synchronizedList(mutableListOf())

        override fun read(scope: MediaScope, id: Long): Pixels {
            read += id
            val photo = photos.getValue(id)
            beforeRead(id)
            photo.failure?.let { throw it }
            val random = Random(photo.scene.toLong())
            val things = List(25) { DoubleArray(6) { random.nextDouble() } }
            val argb = IntArray(SIDE * SIDE) { index ->
                val x = index % SIDE / SIDE.toDouble()
                val y = index / SIDE / SIDE.toDouble()
                val thing = things.lastOrNull { (x - it[0]) * (x - it[0]) + (y - it[1]) * (y - it[1]) < 0.05 * it[2] }
                fun channel(number: Int) =
                    ((if (photo.plain || thing == null) 100.0 else thing[number] * 200) * photo.light).toInt().coerceIn(0, 255)
                (0xFF shl 24) or (channel(3) shl 16) or (channel(4) shl 8) or channel(5)
            }
            return Pixels(argb, SIDE, SIDE)
        }

        override fun volumes() = setOf("synthetic")
        override fun snapshot(scope: MediaScope) =
            MediaSnapshot(
                "v", photos.values.maxOfOrNull { it.generation } ?: 1,
                access.coverage(scope.kind) ?: throw MediaReadException.AccessChanged(),
            )
        override fun count(scope: MediaScope) = visible(scope).size.toLong()
        override fun readGrantedUri(uri: Uri): GrantedMedia? = null

        override fun page(scope: MediaScope, afterId: Long, limit: Int, changedSince: Long?): List<MediaRow> {
            if (access.coverage(scope.kind) == null) throw MediaReadException.AccessChanged()
            return visible(scope).filter { it.id > afterId && (changedSince == null || it.generation!! > changedSince) }.take(limit)
        }

        /** One video too, which has the same number as no photo. */
        private fun visible(scope: MediaScope) = if (scope.kind == MediaKind.VIDEO) listOf(MediaRow(100, 10, 5, 1)) else {
            photos.toSortedMap().filterKeys { it !in hidden }.map { (id, photo) -> MediaRow(id, photo.size, 5, photo.generation) }
        }
    }

    private companion object {
        /** Only for the photo that never answers: a slow emulator can take seconds for the others. */
        const val LIMIT_MS = 10_000L
        const val SIDE = 96
        val FULL = MediaAccess(true, true, false, MediaAccessStatus.GRANTED)
        val SELECTED = MediaAccess(false, false, true, MediaAccessStatus.PARTIAL)
        val NONE = MediaAccess(false, false, false, MediaAccessStatus.REVOKED)
    }
}
