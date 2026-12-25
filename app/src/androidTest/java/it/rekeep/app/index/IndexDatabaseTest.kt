package it.rekeep.app.index

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class IndexDatabaseTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "test-index-${UUID.randomUUID()}.db"
    private lateinit var database: ReKeepIndexDatabase

    @Before
    fun open() {
        database = Room.databaseBuilder(context, ReKeepIndexDatabase::class.java, name).build()
    }

    @After
    fun cleanup() {
        database.close()
        context.deleteDatabase(name)
    }

    @Test
    fun resumeAcrossReopenAndRejectRepeatedPage() = runBlocking {
        var dao = database.indexDao()
        val primary = scan("external_primary", "primary-first")
        val secondary = scan("synthetic_card", "secondary-first")
        assertTrue(dao.begin(null, primary))
        assertTrue(dao.begin(null, secondary))
        assertTrue(dao.applyPage(primary, listOf(row(primary, 5, 23))))
        assertTrue(dao.applyPage(secondary, listOf(row(secondary, 5, 11))))
        assertTrue(dao.finish(secondary.copy(lastId = 5)))

        database.close()
        open()
        dao = database.indexDao()
        val resume = requireNotNull(dao.checkpoint(primary.volume, primary.kind))
        assertEquals(primary.copy(lastId = 5), resume)
        assertFalse(dao.applyPage(primary, listOf(row(primary, 5, 23))))
        assertFalse(dao.finish(primary))
        assertTrue(dao.applyPage(resume, listOf(row(primary, 8, 3))))
        assertTrue(dao.finish(resume.copy(lastId = 8)))

        assertEquals(listOf(MediaTotal(MediaKind.IMAGE, 3, 37)), dao.observeTotals(ALL_VOLUMES, MediaKind.entries.toSet()).first())
        assertEquals(
            primary.copy(lastId = 8, completedGeneration = 10, pending = false),
            dao.checkpoint(primary.volume, primary.kind),
        )
    }

    @Test
    fun onlyFinishedFullScanDropsUnobservedRowsInItsCollection() = runBlocking {
        val dao = database.indexDao()
        val primary = scan("external_primary", "primary-first")
        val video = scan("external_primary", "video-first", MediaKind.VIDEO)
        val secondary = scan("synthetic_card", "secondary-first")
        val completed = complete(
            dao, primary, listOf(row(primary, 5, 20), row(primary, 8, 10)),
        )
        complete(dao, video, listOf(row(video, 9, 17)))
        complete(dao, secondary, listOf(row(secondary, 8, 3)))

        val delta = completed.copy(
            targetGeneration = 11, reconciliationToken = "primary-delta", lastId = -1,
            pending = true, full = false,
        )
        assertTrue(dao.begin(completed, delta))
        assertTrue(dao.applyPage(delta, listOf(row(delta, 5, 25))))
        assertTrue(dao.finish(delta.copy(lastId = 5)))
        assertEquals(MediaTotal(MediaKind.IMAGE, 3, 38), dao.observeTotals(ALL_VOLUMES, MediaKind.entries.toSet()).first().imageTotal())

        val deltaDone = requireNotNull(dao.checkpoint(primary.volume, primary.kind))
        val full = scan(primary.volume, "primary-full").copy(targetGeneration = 12)
        assertTrue(dao.begin(deltaDone, full))
        assertTrue(dao.applyPage(full, listOf(row(full, 5, 25))))
        assertEquals(MediaTotal(MediaKind.IMAGE, 3, 38), dao.observeTotals(ALL_VOLUMES, MediaKind.entries.toSet()).first().imageTotal())

        val resume = full.copy(lastId = 5)
        val restart = full.copy(reconciliationToken = "primary-restarted")
        assertTrue(dao.begin(resume, restart))
        assertFalse(dao.finish(resume))
        assertTrue(dao.applyPage(restart, listOf(row(restart, 5, 25))))
        assertTrue(dao.finish(restart.copy(lastId = 5)))
        assertEquals(
            setOf(MediaTotal(MediaKind.IMAGE, 2, 28), MediaTotal(MediaKind.VIDEO, 1, 17)),
            dao.observeTotals(ALL_VOLUMES, MediaKind.entries.toSet()).first().toSet(),
        )
    }

    @Test
    fun byteTotalsHandleUnknownSizesAndSaturateAtLongMax() = runBlocking {
        val dao = database.indexDao()
        val image = scan("external_primary", "image-bytes")
        assertTrue(dao.begin(null, image))
        assertTrue(dao.applyPage(image, listOf(row(image, 1, Long.MAX_VALUE - 10), row(image, 2, null))))
        assertEquals(
            MediaTotal(MediaKind.IMAGE, 2, Long.MAX_VALUE - 10),
            dao.observeTotals(ALL_VOLUMES, MediaKind.entries.toSet()).first().imageTotal(),
        )
        assertTrue(dao.applyPage(image.copy(lastId = 2), listOf(row(image, 3, Long.MAX_VALUE))))
        assertEquals(
            MediaTotal(MediaKind.IMAGE, 3, Long.MAX_VALUE),
            dao.observeTotals(ALL_VOLUMES, MediaKind.entries.toSet()).first().imageTotal(),
        )
    }

    @Test
    fun totalsCoverOnlyTheRequestedVolumesAndKinds() = runBlocking {
        val dao = database.indexDao()
        for (volume in ALL_VOLUMES) for (kind in MediaKind.entries) {
            val scan = scan(volume, "$volume-$kind", kind)
            complete(dao, scan, listOf(row(scan, if (kind == MediaKind.IMAGE) 1 else 2, 7)))
        }
        assertEquals(
            listOf(MediaTotal(MediaKind.IMAGE, 1, 7)),
            dao.observeTotals(setOf("external_primary"), setOf(MediaKind.IMAGE)).first(),
        )
        assertEquals(emptyList<MediaTotal>(), dao.observeTotals(emptySet(), MediaKind.entries.toSet()).first())
    }

    /** More rows than SQLite accepts as arguments of one statement. */
    @Test
    fun keepsOnlyTheSelectedRowsAmongMany() = runBlocking {
        val dao = database.indexDao()
        val image = scan("external_primary", "image")
        val video = scan("external_primary", "video", MediaKind.VIDEO)
        complete(dao, image, List(2_500) { row(image, it + 1L, 1) })
        complete(dao, video, listOf(row(video, 9_000, 1)))

        dao.keepSelection(image.volume, MediaKind.IMAGE, List(2_499) { it + 1L }, "selection")
        assertEquals(listOf(2_500L), dao.ids(image.volume, MediaKind.IMAGE))
        val checkpoint = requireNotNull(dao.checkpoint(image.volume, MediaKind.IMAGE))
        assertEquals(SELECTED_SCAN_SCOPE, checkpoint.scope)
        assertTrue(checkpoint.pending)
        assertEquals(listOf(9_000L), dao.ids(video.volume, MediaKind.VIDEO))
        assertFalse(requireNotNull(dao.checkpoint(video.volume, MediaKind.VIDEO)).pending)

        dao.forget(video.volume, MediaKind.VIDEO)
        assertEquals(emptyList<String>(), dao.volumes(MediaKind.VIDEO))
        assertEquals(null, dao.checkpoint(video.volume, MediaKind.VIDEO))
    }

    private fun scan(volume: String, token: String, kind: MediaKind = MediaKind.IMAGE) =
        ScanCheckpoint(
            volume = volume, kind = kind, scope = "full", mediaStoreVersion = "synthetic-v1",
            targetGeneration = 10, completedGeneration = null, reconciliationToken = token,
            full = true,
        )

    private fun row(scan: ScanCheckpoint, id: Long, size: Long?) =
        IndexedMedia(scan.volume, id, scan.kind, size, null, scan.targetGeneration, scan.reconciliationToken)

    private fun List<MediaTotal>.imageTotal() = single { it.kind == MediaKind.IMAGE }

    private suspend fun complete(
        dao: IndexDao,
        scan: ScanCheckpoint,
        rows: List<IndexedMedia>,
    ): ScanCheckpoint {
        assertTrue(dao.begin(null, scan))
        assertTrue(dao.applyPage(scan, rows))
        assertTrue(dao.finish(scan.copy(lastId = rows.last().id)))
        return requireNotNull(dao.checkpoint(scan.volume, scan.kind))
    }

    private companion object {
        val ALL_VOLUMES = setOf("external_primary", "synthetic_card")
    }
}
