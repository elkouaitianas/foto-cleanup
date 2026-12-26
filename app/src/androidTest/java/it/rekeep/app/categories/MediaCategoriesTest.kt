package it.rekeep.app.categories

import android.net.Uri
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import it.rekeep.app.index.MediaKind as IndexKind
import it.rekeep.app.index.ReKeepIndexDatabase
import it.rekeep.app.media.GrantedMedia
import it.rekeep.app.media.MediaKind
import it.rekeep.app.media.MediaReadException
import it.rekeep.app.media.MediaRow
import it.rekeep.app.media.MediaScope
import it.rekeep.app.media.MediaSignalSource
import it.rekeep.app.media.MediaSignals
import it.rekeep.app.media.MediaSnapshot
import it.rekeep.app.media.MediaSource
import it.rekeep.app.permissions.MediaAccess
import it.rekeep.app.permissions.MediaAccessStatus
import it.rekeep.app.work.IndexScanner
import it.rekeep.app.work.coverage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MediaCategoriesTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val database = Room.inMemoryDatabaseBuilder(context, ReKeepIndexDatabase::class.java).build()
    private val dao = database.indexDao()
    private var access = FULL
    private val gallery = Gallery()
    private val categories = MediaCategories(gallery, gallery, dao, { access })

    @After
    fun close() = database.close()

    @Test
    fun separatesProbableUncertainAndUnknownOrigins() = runBlocking {
        gallery.photos = mapOf(
            1L to MediaSignals("DCIM/Screenshots/", "a.png"),
            2L to MediaSignals("Download/", "Screenshot_1.png"),
            3L to MediaSignals("Pictures/WhatsApp Images/", "b.jpg"),
            4L to MediaSignals("DCIM/Camera/", "c.jpg"),
            5L to MediaSignals(null, null),
            // Known to WhatsApp, but not whether it is a screenshot.
            8L to MediaSignals(null, null, "com.whatsapp"),
            // Both at once.
            6L to MediaSignals("DCIM/Screenshots/", "IMG-20260102-WA0001.jpg"),
        )
        // A video is never a screenshot.
        gallery.videos = mapOf(7L to MediaSignals("DCIM/Screenshots/", "VID-20260102-WA0001.mp4"))
        scan()
        val report = categories.provenance()
        assertEquals(
            listOf(1L to Evidence.PROBABLE, 2L to Evidence.UNCERTAIN, 6L to Evidence.PROBABLE), report.screenshots.ids(),
        )
        assertEquals(
            listOf(3L to Evidence.PROBABLE, 6L to Evidence.UNCERTAIN, 8L to Evidence.PROBABLE, 7L to Evidence.UNCERTAIN),
            report.whatsApp.ids(),
        )
        assertEquals(2, report.unknown)
    }

    @Test
    fun readsEveryPage() = runBlocking {
        gallery.photos = (1L..1_500L).associateWith { MediaSignals("DCIM/Screenshots/", "$it.png") }
        scan()
        assertEquals((1L..1_500L).toList(), categories.provenance().screenshots.map { it.media.id })
    }

    @Test
    fun ordersOnlyTheVideosShownNow() = runBlocking {
        gallery.photos = mapOf(1L to MediaSignals(null, null))
        gallery.videos = (2L..5L).associateWith { MediaSignals(null, null) }
        scan()
        assertEquals(listOf(5L, 4L, 3L, 2L) to 0, largest())
        gallery.hidden = setOf(4)
        assertEquals(listOf(5L, 3L, 2L) to 1, largest())
        access = MediaAccess(true, false, false, MediaAccessStatus.PARTIAL)
        assertEquals(emptyList<Long>() to 0, largest())
        assertEquals(setOf(MediaKind.VIDEO), categories.videos(VideoOrder.LARGEST).missing.denied)
    }

    /** The old size would put it in the wrong place until the next scan. */
    @Test
    fun aModifiedItemLeavesEveryList() = runBlocking {
        gallery.photos = mapOf(1L to SCREENSHOT, 2L to SCREENSHOT)
        gallery.videos = (3L..5L).associateWith { MediaSignals("Movies/", "$it.mp4") }
        scan()
        val videos = categories.videos(VideoOrder.LARGEST).videos
        gallery.sizes = mapOf(2L to 9_000, 5L to 1)
        assertEquals(listOf(4L, 3L) to 1, largest())
        val report = categories.provenance()
        assertEquals(listOf(1L) to 2, report.screenshots.map { it.media.id } to report.changed)
        assertEquals(listOf(4L, 3L), categories.retainCurrent(videos).map { it.id })
        access = NONE
        assertEquals(emptyList<Any>(), categories.retainCurrent(videos))
    }

    /** After its items were read, and before the end. */
    @Test
    fun aRemovedVolumeOrANarrowerSelectionLeavesNothingBehind() = runBlocking {
        gallery.photos = mapOf(1L to SCREENSHOT, 2L to SCREENSHOT)
        gallery.videos = mapOf(3L to SCREENSHOT, 4L to SCREENSHOT)
        gallery.card = true
        scan()
        var failures = 0
        for (read in listOf<suspend () -> Any>({ categories.provenance() }, { categories.videos(VideoOrder.NEWEST) })) {
            for (after in 1..4) {
                gallery.card = true
                var reads = 0
                gallery.afterRead = { if (++reads == after) gallery.card = false }
                try {
                    read()
                    assertTrue("Removed after $reads of $after reads", reads < after)
                } catch (_: MediaReadException.VolumeUnavailable) {
                    failures++
                }
                gallery.afterRead = {}
            }
        }
        assertTrue("$failures", failures >= 5)

        gallery.card = false
        access = MediaAccess(false, false, true, MediaAccessStatus.PARTIAL)
        scan()
        for (read in listOf<suspend () -> Any>({ categories.provenance() }, { categories.videos(VideoOrder.NEWEST) })) {
            var reads = 0
            gallery.afterRead = { reads++ }
            read()
            val total = reads
            // The last look at each kind comes at the very end. What is hidden later is as if hidden after the result.
            for (after in 1..total - 2) for (hidden in 1L..4L) {
                reads = 0
                gallery.afterRead = { if (++reads == after) gallery.hidden = setOf(hidden) }
                try {
                    read()
                    // Hidden before anything was noted, when the read had not really started.
                    assertTrue("$hidden hidden after $after of $total reads", after <= 2)
                } catch (_: MediaReadException.AccessChanged) {
                }
                gallery.hidden = emptySet()
            }
            gallery.afterRead = {}
        }
    }

    @Test
    fun saysThatSomethingIsNewerThanTheScan() = runBlocking {
        gallery.photos = mapOf(1L to SCREENSHOT)
        gallery.videos = mapOf(2L to SCREENSHOT)
        scan()
        assertTrue(categories.provenance().missing.isEmpty())
        gallery.videos += 3L to SCREENSHOT
        gallery.generations = mapOf(3L to 2L)
        val outdated = MissingMedia(outdated = setOf(MediaScope("synthetic", MediaKind.VIDEO)))
        assertEquals(outdated, categories.provenance().missing)
        assertEquals(outdated, categories.videos(VideoOrder.LARGEST).missing)
        // The new scan stopped while it was reading the photos.
        database.openHelper.writableDatabase.execSQL("UPDATE scan_checkpoint SET pending = 1 WHERE kind = 'IMAGE'")
        assertEquals(
            outdated.copy(unfinished = setOf(MediaScope("synthetic", MediaKind.IMAGE))), categories.provenance().missing,
        )
    }

    @Test
    fun readsOnlyTheKindsAndVolumesNowAccessible() = runBlocking {
        gallery.card = true
        gallery.photos = mapOf(1L to SCREENSHOT)
        gallery.videos = mapOf(2L to MediaSignals("Pictures/WhatsApp/", "a.mp4"))
        scan()
        val report = categories.provenance()
        assertEquals(listOf("card", "synthetic"), report.screenshots.map { it.media.volume })
        assertEquals(listOf("card", "synthetic"), report.whatsApp.map { it.media.volume })
        assertTrue(report.missing.isEmpty())

        access = MediaAccess(true, false, false, MediaAccessStatus.PARTIAL)
        gallery.card = false
        val partial = categories.provenance()
        assertEquals(1 to 0, partial.screenshots.size to partial.whatsApp.size)
        assertEquals(MissingMedia(denied = setOf(MediaKind.VIDEO), detached = setOf("card")), partial.missing)
    }

    /** Android reads a long result in parts, and a scan can add rows between them. */
    @Test
    fun aScanDuringTheReadRepeatsNoItem() = runBlocking {
        val name = "synthetic-categories.db"
        context.deleteDatabase(name)
        val file = Room.databaseBuilder(context, ReKeepIndexDatabase::class.java, name).build()
        try {
            val writable = file.openHelper.writableDatabase
            fun insert(first: Int, count: Int) = writable.execSQL("""
                WITH RECURSIVE n(i) AS (SELECT $first UNION ALL SELECT i + 1 FROM n WHERE i + 1 < ${first + count})
                INSERT INTO indexed_media SELECT 'synthetic', i, 'IMAGE', 1000, 5, 1,
                    '00000000-0000-0000-0000-000000000000' FROM n
            """)
            insert(30_000, 30_000)
            repeat(5) {
                val writer = launch(Dispatchers.IO) {
                    var next = 30_000
                    while (isActive && next > 0) {
                        // Before all the others, so that every row already read moves forward.
                        next -= 200
                        insert(next, 200)
                        delay(10)
                    }
                }
                val rows = file.indexDao().collection("synthetic", IndexKind.IMAGE)
                writer.cancelAndJoin()
                writable.execSQL("DELETE FROM indexed_media WHERE id < 30000")
                assertTrue("${rows.size} rows", rows.size >= 30_000)
                assertEquals("Items read twice", 0, rows.size - rows.distinctBy { it.id }.size)
            }
        } finally {
            file.close()
            context.deleteDatabase(name)
        }
    }

    private suspend fun largest() = categories.videos(VideoOrder.LARGEST).let { it.videos.map { video -> video.id } to it.changed }

    @Test
    fun hiddenOrUnindexedItemsAreInNoCategory() = runBlocking {
        val screenshot = MediaSignals("DCIM/Screenshots/", "a.png")
        gallery.photos = mapOf(1L to screenshot, 2L to screenshot)
        scan()
        gallery.photos += 3L to screenshot
        gallery.hidden = setOf(1)
        assertEquals(listOf(2L), categories.provenance().screenshots.map { it.media.id })
    }

    @Test
    fun stopsWhenTheAccessChanges() = runBlocking {
        gallery.photos = mapOf(1L to MediaSignals(null, null))
        gallery.videos = mapOf(2L to MediaSignals(null, null))
        scan()
        for (read in listOf<suspend () -> Any>({ categories.provenance() }, { categories.videos(VideoOrder.NEWEST) })) {
            val photosOnly = MediaAccess(true, false, false, MediaAccessStatus.PARTIAL)
            // A wider access matters too: the videos would seem to be denied, or to be none.
            for ((initial, changed) in listOf(FULL to photosOnly, FULL to NONE, photosOnly to FULL)) {
                access = initial
                gallery.afterRead = { access = changed }
                gallery.afterVolumes = { access = changed }
                try {
                    read()
                    fail("Expected to stop with $changed")
                } catch (_: MediaReadException.AccessChanged) {
                }
                gallery.afterRead = {}
                gallery.afterVolumes = {}
            }
            access = NONE
            try {
                read()
                fail("Expected to stop without access")
            } catch (_: MediaReadException.AccessChanged) {
            }
        }
    }

    private suspend fun scan() = IndexScanner(gallery, dao, { access }).scan {}

    private fun List<CategoryItem>.ids() = map { it.media.id to it.evidence }

    private inner class Gallery : MediaSource, MediaSignalSource {
        var photos = mapOf<Long, MediaSignals>()
        var videos = mapOf<Long, MediaSignals>()
        var hidden = emptySet<Long>()
        var card = false
        var sizes = emptyMap<Long, Long>()
        var generations = emptyMap<Long, Long>()
        var afterRead: () -> Unit = {}
        var afterVolumes: () -> Unit = {}

        override fun volumes() =
            (if (card) setOf("synthetic", "card") else setOf("synthetic")).also { afterVolumes() }
        override fun snapshot(scope: MediaScope) = MediaSnapshot("v", 1, access.coverage(scope.kind) ?: throw MediaReadException.AccessChanged())
        override fun count(scope: MediaScope) = visible(scope).size.toLong()
        override fun readGrantedUri(uri: Uri): GrantedMedia? = null

        override fun page(scope: MediaScope, afterId: Long, limit: Int, changedSince: Long?): List<MediaRow> =
            read(scope, afterId, Int.MAX_VALUE)
                .map { MediaRow(it.first, sizes[it.first] ?: it.first, 5, generations[it.first] ?: 1) }
                .filter { changedSince == null || it.generation!! > changedSince }
                .take(limit)

        override fun signals(scope: MediaScope, afterId: Long, limit: Int) = read(scope, afterId, limit)

        private fun read(scope: MediaScope, afterId: Long, limit: Int): List<Pair<Long, MediaSignals>> {
            if (access.coverage(scope.kind) == null) throw MediaReadException.AccessChanged()
            if (scope.volume !in volumes()) throw MediaReadException.VolumeUnavailable()
            return visible(scope).toList().filter { it.first > afterId }.take(limit).also { afterRead() }
        }

        private fun visible(scope: MediaScope) =
            (if (scope.kind == MediaKind.IMAGE) photos else videos).filterKeys { it !in hidden }.toSortedMap()
    }

    private companion object {
        val SCREENSHOT = MediaSignals("DCIM/Screenshots/", "a.png")
        val FULL = MediaAccess(true, true, false, MediaAccessStatus.GRANTED)
        val NONE = MediaAccess(false, false, false, MediaAccessStatus.REVOKED)
    }
}
