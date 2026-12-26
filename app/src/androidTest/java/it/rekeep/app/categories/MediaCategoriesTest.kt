package it.rekeep.app.categories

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
import it.rekeep.app.media.MediaSignalSource
import it.rekeep.app.media.MediaSignals
import it.rekeep.app.media.MediaSnapshot
import it.rekeep.app.media.MediaSource
import it.rekeep.app.permissions.MediaAccess
import it.rekeep.app.permissions.MediaAccessStatus
import it.rekeep.app.work.IndexScanner
import it.rekeep.app.work.coverage
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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
            listOf(3L to Evidence.PROBABLE, 6L to Evidence.UNCERTAIN, 7L to Evidence.UNCERTAIN), report.whatsApp.ids(),
        )
        assertEquals(1, report.unknown)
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
        assertEquals(listOf(5L, 4L, 3L, 2L), categories.videos(VideoOrder.LARGEST).map { it.id })
        gallery.hidden = setOf(4)
        assertEquals(listOf(5L, 3L, 2L), categories.videos(VideoOrder.LARGEST).map { it.id })
        access = MediaAccess(true, false, false, MediaAccessStatus.PARTIAL)
        assertEquals(emptyList<Long>(), categories.videos(VideoOrder.LARGEST).map { it.id })
    }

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
            for (changed in listOf(MediaAccess(true, false, false, MediaAccessStatus.PARTIAL), NONE)) {
                access = FULL
                gallery.afterRead = { access = changed }
                try {
                    read()
                    fail("Expected to stop with $changed")
                } catch (_: MediaReadException.AccessChanged) {
                }
                gallery.afterRead = {}
            }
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
        var afterRead: () -> Unit = {}

        override fun volumes() = setOf("synthetic")
        override fun snapshot(scope: MediaScope) = MediaSnapshot("v", 1, access.coverage(scope.kind)!!)
        override fun count(scope: MediaScope) = visible(scope).size.toLong()
        override fun readGrantedUri(uri: Uri): GrantedMedia? = null

        override fun page(scope: MediaScope, afterId: Long, limit: Int, changedSince: Long?): List<MediaRow> =
            read(scope, afterId, limit).filter { changedSince == null }.map { MediaRow(it.first, it.first, 5, 1) }

        override fun signals(scope: MediaScope, afterId: Long, limit: Int) = read(scope, afterId, limit)

        private fun read(scope: MediaScope, afterId: Long, limit: Int): List<Pair<Long, MediaSignals>> {
            if (access.coverage(scope.kind) == null) throw MediaReadException.AccessChanged()
            return visible(scope).toList().filter { it.first > afterId }.take(limit).also { afterRead() }
        }

        private fun visible(scope: MediaScope) =
            (if (scope.kind == MediaKind.IMAGE) photos else videos).filterKeys { it !in hidden }.toSortedMap()
    }

    private companion object {
        val FULL = MediaAccess(true, true, false, MediaAccessStatus.GRANTED)
        val NONE = MediaAccess(false, false, false, MediaAccessStatus.REVOKED)
    }
}
