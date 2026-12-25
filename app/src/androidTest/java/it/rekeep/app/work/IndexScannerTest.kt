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
import kotlin.random.Random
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
        val unchanged = scanner.scan {}
        assertEquals(3L, unchanged.totals.photoCount)
        assertEquals(0L, unchanged.processed)
        assertEquals(setOf(-1L to 1L), source.queries.toSet())

        source.generation = 2
        source.items = listOf(row(1), row(3), row(4, 2))
        source.queries.clear()
        assertEquals(3L, scanner.scan {}.totals.photoCount)
        assertEquals(MediaSnapshot("synthetic-version", 2, MediaCoverage.FULL), source.snapshot(image()))
        assertTrue(source.queries.any { it.second == 1L })
        assertTrue(source.queries.any { it.second == null })
    }

    @Test
    fun aFinishedSelectionForgetsWhatItDoesNotShow() = runBlocking {
        source.items = listOf(row(1), row(2), row(3))
        assertEquals(3L, scanner.scan {}.totals.photoCount)
        select(row(2))
        val first = scanner.scan {}
        assertEquals(1L, first.totals.photoCount)
        assertIndexMatchesSource()

        source.items = listOf(row(3))
        val second = scanner.scan {}
        assertEquals(1L, second.totals.photoCount)
        assertIndexMatchesSource()
        assertTrue(first.selection != second.selection)
        assertEquals(second.selection, scanner.scan {}.selection)
    }

    /** MediaStore reports neither a new count nor a new generation when one item replaces another. */
    @Test
    fun noticesASelectionReplacedDuringTheScan() = runBlocking {
        select(row(1), row(2), row(3))
        source.videos = listOf(row(10))
        for (at in 1..30) {
            source.items = listOf(row(1), row(2), row(3))
            var queries = 0
            source.afterQuery = { if (++queries == at) source.items = listOf(row(1), row(2), row(4)) }
            val result = scanner.scan {}
            source.afterQuery = {}
            if (queries < at) {
                assertTrue("The scan ended after $queries queries", at > 10)
                break
            }
            if (result.selection == source.selectionDigest(setOf("synthetic"), access)) {
                assertIndexMatchesSource()
            } else {
                // Too late for the scan, but the result no longer matches when it is shown.
                assertTrue("Missed after query $at of $queries", queries - at < 8)
                assertEquals(listOf("IMAGE:1:1", "IMAGE:2:2", "IMAGE:3:3", "VIDEO:10:10"), indexRows())
            }
        }
    }

    @Test
    fun aSelectionIsRecognizedByItsItems() {
        select(row(1), row(2))
        fun digest() = source.selectionDigest(source.volumes(), access)
        val before = digest()
        assertEquals(before, digest())
        source.items = listOf(row(1), row(3))
        assertTrue(before != digest())
        source.items = listOf(row(1))
        source.videos = listOf(row(2))
        assertTrue(before != digest())
        source.items = List(4_001) { row(it + 1L) }
        val many = digest()
        source.items = source.items.dropLast(1) + row(5_000)
        assertTrue(many != digest())

        access = FULL
        assertEquals("", digest())
    }

    @Test
    fun forgetsAWithdrawnKindOnEveryVolume() = runBlocking {
        access = FULL
        source.card = true
        source.items = listOf(row(1), row(2))
        source.videos = listOf(row(10))
        scanner.scan {}
        source.card = false
        assertEquals(0, prune())
        assertEquals(6, indexRows().size)

        access = MediaAccess(true, false, false, MediaAccessStatus.PARTIAL)
        assertEquals(2, prune())
        assertEquals(List(2) { listOf("IMAGE:1:1", "IMAGE:2:2") }.flatten().sorted(), indexRows())
        assertEquals(0, prune())

        access = NONE
        assertEquals(2, prune())
        assertEquals(emptyList<String>(), indexRows())
        assertEquals(null, dao.checkpoint("synthetic", IndexKind.IMAGE))

        access = FULL
        assertEquals(2L, scanner.scan {}.totals.photoCount)
        assertIndexMatchesSource()
    }

    @Test
    fun forgetsDeselectedItemsAndReadsThemAgainLater() = runBlocking {
        source.items = listOf(row(1), row(2), row(3))
        scanner.scan {}
        select(row(1), row(2))
        assertEquals(1, prune())
        assertIndexMatchesSource()
        assertEquals(0, prune())

        // As many items as the index still holds, but not the same ones.
        access = MediaAccess(true, false, false, MediaAccessStatus.PARTIAL)
        source.coverage = MediaCoverage.FULL
        source.items = listOf(row(1), row(3))
        assertEquals(2L, scanner.scan {}.totals.photoCount)
        assertIndexMatchesSource()
    }

    @Test
    fun keepsTheSelectionOfADetachedCardButNotItsFullScan() = runBlocking {
        source.card = true
        source.items = listOf(row(1), row(2))
        scanner.scan {}
        select(row(1))
        source.card = false
        assertEquals("Hidden here, and everything on the card", 2, prune())
        assertIndexMatchesSource()

        source.card = true
        scanner.scan {}
        source.card = false
        assertEquals(0, prune())
        assertEquals(listOf("IMAGE:1:1", "IMAGE:1:1"), indexRows())
    }

    @Test
    fun keepsWhatIsStillSelectedOnACardDetachedAfterAComparison() = runBlocking {
        source.card = true
        source.items = listOf(row(1), row(2), row(3))
        select(row(1), row(2), row(3))
        scanner.scan {}
        select(row(1), row(2))
        assertEquals(2, prune())
        source.card = false
        assertEquals(0, prune())
        assertEquals(List(2) { listOf("IMAGE:1:1", "IMAGE:2:2") }.flatten().sorted(), indexRows())

        // The same after full access, also when nothing had to be removed, and with no storage at all.
        access = FULL
        source.coverage = MediaCoverage.FULL
        source.card = true
        scanner.scan {}
        select(row(1), row(2))
        assertEquals(0, prune())
        source.mounted = false
        assertEquals(0, prune())
        assertEquals(4, indexRows().size)

        source.mounted = true
        assertEquals(4L, scanner.scan {}.totals.photoCount)
    }

    /** Before T-110 a scan of a selection could keep other rows. They cannot be told apart on a detached card. */
    @Test
    fun doesNotTrustTheSelectionOfAnEarlierVersion() = runBlocking {
        source.card = true
        select(row(1))
        scanner.scan {}
        database.openHelper.writableDatabase.execSQL("UPDATE scan_checkpoint SET scope = 'SELECTED'")
        source.card = false
        assertEquals("Photos and videos of the card", 2, prune())
        assertIndexMatchesSource()
        source.mounted = false
        assertEquals(0, prune())
        assertEquals(1, indexRows().size)
    }

    @Test
    fun aFailedComparisonRemovesNothing() = runBlocking {
        source.items = listOf(row(1), row(2))
        scanner.scan {}
        select(row(1))
        source.afterQuery = { throw MediaReadException.CursorUnavailable() }
        try {
            prune()
            fail("Expected an unreadable gallery")
        } catch (_: MediaReadException.CursorUnavailable) {
            assertEquals(2, indexRows().size)
        }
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
    fun missingStorageIsNotAnEmptyGallery() = runBlocking {
        source.items = listOf(row(1), row(2), row(3))
        scanner.scan {}
        source.mounted = false
        try {
            scanner.scan {}
            fail("Expected missing storage")
        } catch (_: MediaReadException.VolumeUnavailable) {
            assertIndexMatchesSource()
        }

        source.mounted = true
        source.items = emptyList()
        source.generation = 2
        assertEquals(0L, scanner.scan {}.totals.photoCount)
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

    @Test
    fun unrelatedChangesNeitherStopNorRepeatTheScan() = runBlocking {
        source.items = List(9) { row(it + 1L) }
        source.videos = List(3) { row(it + 20L) }
        access = MediaAccess(true, true, false, MediaAccessStatus.GRANTED)
        source.afterQuery = { source.generation++ }
        assertEquals(12L, scanner.scan {}.processed)
        assertIndexMatchesSource()
        assertEquals(0L, scanner.scan {}.processed)

        // The same holds for selected items.
        access = MediaAccess(false, false, true, MediaAccessStatus.PARTIAL)
        source.coverage = MediaCoverage.SELECTED
        assertEquals(12L, scanner.scan {}.processed)
    }

    @Test
    fun readsOnlyWhatChangedDuringTheScan() = runBlocking {
        source.items = List(6) { row(it + 1L) }
        val result = scanner.scan { processed ->
            if (processed == 4L) {
                source.generation = 3
                source.items = listOf(row(1), MediaRow(2, 200, null, 2)) + source.items.drop(2) + row(7, 3)
            }
        }
        assertEquals(ScanTotals(7, 0, 226, 0), result.totals)
        // Six items and a new one, then the two changes.
        assertEquals(9L, result.processed)
        assertIndexMatchesSource()
    }

    @Test
    fun reconcilesItemsRemovedDuringTheScan() = runBlocking {
        source.items = List(6) { row(it + 1L) }
        var removed = false
        val result = scanner.scan { processed ->
            if (processed == 4L && !removed) {
                removed = true
                source.generation++
                source.items = source.items.drop(1)
            }
        }
        assertEquals(5L, result.totals.photoCount)
        assertIndexMatchesSource()
    }

    @Test
    fun noticesPhotosChangedWhileVideosAreRead() = runBlocking {
        access = MediaAccess(true, true, false, MediaAccessStatus.GRANTED)
        for (change in listOf<(List<MediaRow>) -> List<MediaRow>>(
            { it + row(9, ++source.generation) },
            { it.drop(1) },
        )) {
            source.items = List(3) { row(it + 1L) }
            source.videos = List(3) { row(it + 20L, ++source.generation) }
            var pending = true
            source.afterQuery = { scope ->
                if (pending && scope.kind == MediaKind.VIDEO) {
                    pending = false
                    source.items = change(source.items)
                }
            }
            val totals = scanner.scan {}.totals
            assertTrue(!pending)
            assertEquals(source.items.size.toLong(), totals.photoCount)
            assertIndexMatchesSource()
        }
    }

    @Test
    fun resumesFromTheSavedPositionAfterOtherChanges() = runBlocking {
        source.items = List(6) { row(it + 1L) }
        try {
            scanner.scan { if (it == 4L) throw CancellationException() }
            fail("Expected interruption")
        } catch (_: CancellationException) {
        }
        source.generation = 2
        source.items = listOf(MediaRow(1, 100, null, 2)) + source.items.drop(1)
        source.queries.clear()
        val result = scanner.scan {}
        assertEquals(4L to null, source.queries.first())
        assertEquals(3L, result.processed)
        assertEquals(ScanTotals(6, 0, 120, 0), result.totals)
        assertIndexMatchesSource()
    }

    @Test
    fun readsASelectionAgainWhenItChanges() = runBlocking {
        access = MediaAccess(false, false, true, MediaAccessStatus.PARTIAL)
        source.coverage = MediaCoverage.SELECTED
        source.items = List(4) { row(it + 1L) }
        val result = scanner.scan { processed ->
            if (processed == 4L) {
                source.generation = 2
                source.items = listOf(MediaRow(1, 100, null, 2)) + source.items.drop(1)
            }
        }
        assertEquals(ScanTotals(4, 0, 109, 0), result.totals)
    }

    @Test
    fun givesUpWhenPhotosNeverStopChangingAndKeepsItsWork() = runBlocking {
        source.items = List(6) { row(it + 1L) }
        source.afterQuery = {
            source.generation++
            source.items = listOf(row(1, source.generation)) + source.items.drop(1)
        }
        try {
            scanner.scan {}
            fail("Expected an unstable source")
        } catch (_: MediaReadException.SnapshotChanged) {
        }
        source.afterQuery = {}
        assertTrue(scanner.scan {}.processed <= 2)
        assertIndexMatchesSource()
    }

    @Test
    fun aRebuiltProviderStillStopsTheScan() = runBlocking {
        source.items = List(6) { row(it + 1L) }
        try {
            scanner.scan { source.version = "rebuilt" }
            fail("Expected another provider version")
        } catch (_: MediaReadException.SnapshotChanged) {
        }
        assertEquals(6L, scanner.scan {}.processed)
        assertIndexMatchesSource()
    }

    /** Whatever changes and wherever the scan stops, a finished scan holds a state that really existed. */
    @Test
    fun randomChangesAndInterruptionsNeverLeaveAWrongIndex() = runBlocking {
        access = MediaAccess(true, true, false, MediaAccessStatus.GRANTED)
        for (seed in 0 until 60) {
            val random = Random(seed)
            var nextId = 1_000L * (seed + 1)
            source.version = "seed-$seed"
            source.afterQuery = {}
            source.items = List(random.nextInt(12)) { row(nextId++, source.generation) }
            source.videos = List(random.nextInt(6)) { row(nextId++, source.generation) }
            var changes = 0
            val states = mutableSetOf(source.rows())
            source.afterQuery = {
                if (changes > 0 && random.nextInt(3) == 0) {
                    changes--
                    source.generation++
                    fun List<MediaRow>.changed(): List<MediaRow> {
                        val at = if (isEmpty()) -1 else random.nextInt(size)
                        return when (random.nextInt(4)) {
                            0 -> this + row(nextId++, source.generation)
                            1 -> filterIndexed { index, _ -> index != at }
                            2 -> mapIndexed { index, item ->
                                if (index == at) MediaRow(item.id, nextId, null, source.generation) else item
                            }
                            else -> this
                        }
                    }
                    if (random.nextBoolean()) source.items = source.items.changed()
                    else source.videos = source.videos.changed()
                    states += source.rows()
                }
            }
            repeat(4) {
                changes = random.nextInt(8)
                states.clear()
                states += source.rows()
                val stopAt = random.nextInt(24)
                try {
                    scanner.scan { if (it >= stopAt && random.nextBoolean()) throw CancellationException() }
                    val indexed = indexRows()
                    assertTrue("Seed $seed: $indexed is none of $states", indexed in states)
                } catch (_: CancellationException) {
                } catch (_: MediaReadException.SnapshotChanged) {
                }
            }
            changes = 0
            scanner.scan {}
            assertEquals("Seed $seed", source.rows(), indexRows())
        }
    }

    /** Returns how many collections lost rows. */
    private suspend fun prune(): Int {
        var removals = 0
        IndexPruner(source, dao, { access }, { removals++ }).prune()
        return removals
    }

    private fun select(vararg photos: MediaRow) {
        access = MediaAccess(false, false, true, MediaAccessStatus.PARTIAL)
        source.coverage = MediaCoverage.SELECTED
        source.items = photos.toList()
    }

    private fun assertIndexMatchesSource() = assertEquals(source.rows(), indexRows())

    private fun indexRows(): List<String> =
        database.openHelper.readableDatabase.query("SELECT kind || ':' || id || ':' || size FROM indexed_media").use {
            buildList { while (it.moveToNext()) add(it.getString(0)) }.sorted()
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
        var videos = emptyList<MediaRow>()
        var version = "synthetic-version"
        /** Runs after each answer, when the real provider could change too. */
        var afterQuery: (MediaScope) -> Unit = {}
        var generation = 1L
        var coverage = MediaCoverage.FULL
        var mounted = true
        val queries = mutableListOf<Pair<Long, Long?>>()

        /** A second volume with the same items. */
        var card = false

        override fun volumes() = when {
            !mounted -> emptySet()
            card -> setOf("card", "synthetic")
            else -> setOf("synthetic")
        }

        override fun snapshot(scope: MediaScope): MediaSnapshot {
            if (!mounted) throw MediaReadException.VolumeUnavailable()
            return MediaSnapshot(version, generation, coverage)
        }

        override fun page(
            scope: MediaScope, afterId: Long, limit: Int, changedSince: Long?,
        ): List<MediaRow> {
            if (!mounted) throw MediaReadException.VolumeUnavailable()
            queries += afterId to changedSince
            return items(scope)
                .filter { it.id > afterId && (changedSince == null || it.generation!! > changedSince) }
                .take(limit)
                .also { afterQuery(scope) }
        }

        override fun count(scope: MediaScope): Long =
            items(scope).size.toLong().also { afterQuery(scope) }

        fun rows() = (items.map { "IMAGE:${it.id}:${it.size}" } + videos.map { "VIDEO:${it.id}:${it.size}" }).sorted()

        private fun items(scope: MediaScope) = if (scope.kind == MediaKind.IMAGE) items else videos

        override fun readGrantedUri(uri: Uri): GrantedMedia? = null
    }

    private companion object {
        val FULL = MediaAccess(true, true, false, MediaAccessStatus.GRANTED)
        val NONE = MediaAccess(false, false, false, MediaAccessStatus.REVOKED)
    }
}
