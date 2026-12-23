package it.rekeep.app.work

import android.net.Uri
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import it.rekeep.app.index.MediaKind as IndexKind
import it.rekeep.app.index.ReKeepIndexDatabase
import it.rekeep.app.index.ScanCheckpoint
import it.rekeep.app.media.GrantedMedia
import it.rekeep.app.media.MediaCoverage
import it.rekeep.app.media.MediaKind
import it.rekeep.app.media.MediaReadException
import it.rekeep.app.media.MediaRow
import it.rekeep.app.media.MediaScope
import it.rekeep.app.media.MediaSnapshot
import it.rekeep.app.media.MediaSource
import it.rekeep.app.permissions.MediaAccess
import it.rekeep.app.permissions.MediaAccessStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class IndexScannerTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val database = Room.inMemoryDatabaseBuilder(context, ReKeepIndexDatabase::class.java).build()
    private val dao = database.indexDao()
    private val source = SyntheticSource()
    private var access = MediaAccess(true, false, false, MediaAccessStatus.PARTIAL)
    private val scanner = IndexScanner(source, dao, { access }, pageSize = 2)

    @After
    fun close() = database.close()

    @Test
    fun resumesSameGenerationAndReconcilesWhenDeltaMissesRemoval() = runBlocking {
        source.items = listOf(row(1), row(2), row(3))
        try {
            scanner.scan { throw CancellationException() }
            fail("Expected interruption")
        } catch (_: CancellationException) {
            assertEquals(2L, requireNotNull(dao.checkpoint("synthetic", IndexKind.IMAGE)).lastId)
        }

        source.queries.clear()
        assertEquals(3L, scanner.scan {}.totals.photoCount)
        assertEquals(2L to null, source.queries.first())

        source.queries.clear()
        assertEquals(3L, scanner.scan {}.totals.photoCount)
        assertEquals(listOf(-1L to 1L), source.queries)

        source.generation = 2
        source.items = listOf(row(1), row(3), row(4, 2))
        source.queries.clear()
        assertEquals(3L, scanner.scan {}.totals.photoCount)
        assertEquals(MediaSnapshot("synthetic-version", 2, MediaCoverage.FULL), source.snapshot(image()))
        assertTrue(source.queries.any { it.second == 1L })
        assertTrue(source.queries.any { it.second == null })
    }

    @Test
    fun limitedVisibilityUsesFreshTokenAndPreservesUnseenRows() = runBlocking {
        source.items = listOf(row(1), row(2), row(3))
        assertEquals(3L, scanner.scan {}.totals.photoCount)
        access = MediaAccess(false, false, true, MediaAccessStatus.PARTIAL)
        source.coverage = MediaCoverage.SELECTED
        source.items = listOf(row(2))
        assertEquals(1L, scanner.scan {}.totals.photoCount)
        assertEquals(3L, dao.collectionTotal("synthetic", IndexKind.IMAGE, null).count)

        source.items = listOf(row(3))
        assertEquals(1L, scanner.scan {}.totals.photoCount)
        val checkpoint = requireNotNull(dao.checkpoint("synthetic", IndexKind.IMAGE))
        assertEquals(
            listOf(3L),
            dao.collectionIds("synthetic", IndexKind.IMAGE, checkpoint.reconciliationToken, -1, 2),
        )
        assertEquals(3L, dao.collectionTotal("synthetic", IndexKind.IMAGE, null).count)
    }

    @Test
    fun revocationAndUnmountInterruptWithoutCompletingCheckpoint() = runBlocking {
        source.items = listOf(row(1), row(2), row(3))
        try {
            scanner.scan { access = MediaAccess(false, false, false, MediaAccessStatus.REVOKED) }
            fail("Expected revoked access")
        } catch (_: MediaReadException.AccessChanged) {
            assertTrue(requireNotNull(dao.checkpoint("synthetic", IndexKind.IMAGE)).pending)
        }

        access = MediaAccess(true, false, false, MediaAccessStatus.PARTIAL)
        source.items += row(4)
        try {
            scanner.scan { source.mounted = false }
            fail("Expected a detached volume")
        } catch (_: MediaReadException.VolumeUnavailable) {
            assertTrue(requireNotNull(dao.checkpoint("synthetic", IndexKind.IMAGE)).pending)
        }
    }

    @Test
    fun cancelledScansNeverLeaveTheIndexLocked() = runBlocking {
        val name = "cancelled-scan-test.db"
        source.items = List(4_000) { row(it + 1L) }
        try {
            repeat(20) { attempt ->
                val interrupted = CoroutineScope(Dispatchers.IO).launch { scanFile(name) }
                delay(20L + attempt * 5)
                interrupted.cancelAndJoin()
                // A separate connection fails here if the cancelled transaction is still open.
                val database = openFile(name)
                try {
                    val old = database.indexDao().checkpoint("synthetic", IndexKind.IMAGE)
                    val next = ScanCheckpoint(
                        "synthetic", IndexKind.IMAGE, "FULL", "other-version", 1, null, "probe-$attempt", full = true,
                    )
                    assertTrue(database.indexDao().begin(old, next))
                } finally {
                    database.close()
                }
            }
            assertEquals(4_000L, scanFile(name).totals.photoCount)
        } finally {
            context.deleteDatabase(name)
        }
        Unit
    }

    private fun openFile(name: String) =
        Room.databaseBuilder(context, ReKeepIndexDatabase::class.java, name).build()

    private suspend fun scanFile(name: String): ScanResult {
        val database = openFile(name)
        try {
            return IndexScanner(source, database.indexDao(), { access }, pageSize = 64).scan {}
        } finally {
            database.close()
        }
    }

    private fun row(id: Long, generation: Long = 1) = MediaRow(id, id, null, generation)
    private fun image() = MediaScope("synthetic", MediaKind.IMAGE)

    private class SyntheticSource : MediaSource {
        var items = emptyList<MediaRow>()
        var generation = 1L
        var coverage = MediaCoverage.FULL
        var mounted = true
        val queries = mutableListOf<Pair<Long, Long?>>()

        override fun volumes() = if (mounted) setOf("synthetic") else emptySet()

        override fun snapshot(scope: MediaScope): MediaSnapshot {
            if (!mounted) throw MediaReadException.VolumeUnavailable()
            return MediaSnapshot("synthetic-version", generation, coverage)
        }

        override fun page(
            scope: MediaScope, afterId: Long, limit: Int, changedSince: Long?,
        ): List<MediaRow> {
            if (!mounted) throw MediaReadException.VolumeUnavailable()
            queries += afterId to changedSince
            if (scope.kind != MediaKind.IMAGE) return emptyList()
            return items.filter { it.id > afterId && (changedSince == null || it.generation!! > changedSince) }
                .take(limit)
        }

        override fun count(scope: MediaScope): Long =
            if (scope.kind == MediaKind.IMAGE) items.size.toLong() else 0L

        override fun readGrantedUri(uri: Uri): GrantedMedia? = null
    }
}
