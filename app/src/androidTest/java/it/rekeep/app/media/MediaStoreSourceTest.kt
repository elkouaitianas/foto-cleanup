package it.rekeep.app.media

import android.database.MatrixCursor
import android.database.sqlite.SQLiteFullException
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import it.rekeep.app.permissions.MediaAccess
import it.rekeep.app.permissions.MediaAccessStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException

@RunWith(AndroidJUnit4::class)
class MediaStoreSourceTest {
    private val photos = MediaScope("external_primary", MediaKind.IMAGE)
    private val backend = FixtureBackend()
    private val source = MediaStoreSource(backend)

    @Test
    fun pageFollowsKeysetBoundaryAndStopsAtLimitEvenWhenProviderReturnsMore() {
        val cursor = rows(2, 5, 9)
        backend.readPage = { scope, afterId, limit, changedSince ->
            assertEquals(photos, scope)
            assertEquals(1L, afterId)
            assertEquals(2, limit)
            assertEquals(7L, changedSince)
            cursor
        }
        assertEquals(
            listOf(MediaRow(2, 2048, 15, 8), MediaRow(5, 2048, 15, 8)),
            source.page(photos, afterId = 1, limit = 2, changedSince = 7),
        )
        assertTrue(cursor.isClosed)
    }

    @Test
    fun emptyPageIsSuccessfulAndMissingOptionalValuesStayNullable() {
        val empty = rows()
        backend.readPage = { _, _, _, _ -> empty }
        assertTrue(source.page(photos, afterId = 100, limit = 5).isEmpty())
        assertTrue(empty.isClosed)

        val cursor = MatrixCursor(arrayOf("_id", "_size"))
        cursor.addRow(arrayOf(12L, null))
        backend.readPage = { _, _, _, _ -> cursor }
        assertEquals(listOf(MediaRow(12, null, null, null)), source.page(photos, -1, 5))
        assertTrue(cursor.isClosed)
    }

    @Test
    fun nullCursorAndUnavailableVolumeCannotBeMistakenForEmptyResults() {
        backend.readPage = { _, _, _, _ -> null }
        assertThrows(MediaReadException.CursorUnavailable::class.java) {
            source.page(photos, -1, 5)
        }

        backend.readPage = { _, _, _, _ ->
            backend.mounted = emptySet()
            null
        }
        assertThrows(MediaReadException.VolumeUnavailable::class.java) {
            source.page(photos, -1, 5)
        }
        assertThrows(MediaReadException.VolumeUnavailable::class.java) {
            source.count(photos)
        }
    }

    @Test
    fun rejectsMissingOrOutOfOrderIdsAndClosesCursors() {
        for (cursor in listOf(MatrixCursor(arrayOf("_size")).apply { addRow(arrayOf(12L)) }, rows(5, 3))) {
            backend.readPage = { _, _, _, _ -> cursor }
            assertThrows(MediaReadException.InvalidRow::class.java) { source.page(photos, -1, 5) }
            assertTrue(cursor.isClosed)
        }
    }

    @Test
    fun deniesUnapprovedKindBeforeQueryAndAbortsIfCoverageChangesDuringRead() {
        backend.grants = MediaAccess(true, false, false, MediaAccessStatus.PARTIAL)
        val video = photos.copy(kind = MediaKind.VIDEO)
        assertThrows(MediaReadException.AccessChanged::class.java) {
            source.page(video, -1, 5)
        }
        val cursor = rows(8)
        backend.readPage = { _, _, _, _ ->
            backend.grants = MediaAccess(false, false, true, MediaAccessStatus.PARTIAL)
            cursor
        }
        assertThrows(MediaReadException.AccessChanged::class.java) { source.page(photos, -1, 5) }
        assertTrue(cursor.isClosed)
    }

    @Test
    fun convertsSecurityFailureToAccessStopButPropagatesIoFailure() {
        val cause = SecurityException()
        backend.readPage = { _, _, _, _ -> throw cause }
        val stop = assertThrows(MediaReadException.AccessChanged::class.java) { source.page(photos, -1, 5) }
        assertSame(cause, stop.cause)

        val failure = IOException()
        backend.readPage = { _, _, _, _ -> throw failure }
        assertSame(failure, assertThrows(IOException::class.java) { source.page(photos, -1, 5) })
    }

    /** For example, the volume is mounted but the provider has not attached it yet. */
    @Test
    fun reportsAFailingProviderAsUnreadable() {
        for (cause in listOf(IllegalArgumentException("Volume external_primary not found"),
            SQLiteFullException(), IllegalStateException())) {
            backend.readPage = { _, _, _, _ -> throw cause }
            val stop = assertThrows(MediaReadException.ProviderFailed::class.java) { source.page(photos, -1, 5) }
            assertSame(cause, stop.cause)
            backend.readGeneration = { throw cause }
            assertThrows(MediaReadException.ProviderFailed::class.java) { source.snapshot(photos) }
        }
    }

    @Test
    fun snapshotAndCountCarrySelectedScopeAndRejectVersionReset() {
        backend.grants = MediaAccess(false, false, true, MediaAccessStatus.PARTIAL)
        assertEquals(MediaSnapshot("v1", 10L, MediaCoverage.SELECTED), source.snapshot(photos))
        assertEquals(3L, source.count(photos))
        backend.readGeneration = {
            backend.currentVersion = "v2"
            0L
        }
        assertThrows(MediaReadException.SnapshotChanged::class.java) { source.snapshot(photos) }
    }

    @Test
    fun grantedUriCanBeReadIndependentlyAndMissingUriStaysMissing() {
        val uri = Uri.parse("content://fixture.provider/synthetic/42")
        backend.grants = MediaAccess(false, false, false, MediaAccessStatus.DENIED)
        assertThrows(MediaReadException.AccessChanged::class.java) { source.readGrantedUri(uri) }

        backend.uriAllowed = true
        val cursor = MatrixCursor(arrayOf("_size")).apply { addRow(arrayOf(24L)) }
        backend.uriCursor = cursor
        assertEquals(GrantedMedia(uri, "image/png", 24), source.readGrantedUri(uri))
        assertTrue(cursor.isClosed)

        backend.uriCursor = MatrixCursor(arrayOf("_size"))
        assertNull(source.readGrantedUri(uri))
    }

    @Test
    fun anItemIsReadAloneAndAMissingOneIsNull() {
        backend.readItem = { rows(it) }
        assertEquals(MediaRow(5, 2048, 15, 8), source.item(photos, 5))
        for (cursor in listOf(rows(), rows(6))) {
            backend.readItem = { cursor }
            assertNull(source.item(photos, 5))
            assertTrue(cursor.isClosed)
        }
        backend.grants = MediaAccess(false, true, false, MediaAccessStatus.PARTIAL)
        assertThrows(MediaReadException.AccessChanged::class.java) { source.item(photos, 5) }
    }

    @Test
    fun signalsUseTheFolderOrThePathAndStayNullable() {
        val recent = MatrixCursor(arrayOf("_id", "relative_path", "_display_name", "owner_package_name"))
        recent.addRow(arrayOf(2L, "DCIM/Screenshots/", "a.png", "fixture.app"))
        recent.addRow(arrayOf(5L, null, null, null))
        backend.readSignals = { recent }
        assertEquals(
            listOf(2L to MediaSignals("DCIM/Screenshots/", "a.png", "fixture.app"), 5L to MediaSignals(null, null)),
            source.signals(photos, -1, 5),
        )
        assertTrue(recent.isClosed)

        val old = MatrixCursor(arrayOf("_id", "_data", "_display_name"))
        old.addRow(arrayOf(3L, "/storage/fixture/DCIM/Screenshots/a.png", "a.png"))
        backend.readSignals = { old }
        assertEquals(
            listOf(3L to MediaSignals("/storage/fixture/DCIM/Screenshots", "a.png")), source.signals(photos, -1, 5),
        )

        backend.readSignals = { backend.grants = MediaAccess(false, false, false, MediaAccessStatus.REVOKED); null }
        assertThrows(MediaReadException.AccessChanged::class.java) { source.signals(photos, -1, 5) }
    }

    private fun rows(vararg ids: Long): MatrixCursor =
        MatrixCursor(arrayOf("_id", "_size", "date_modified", "generation_modified")).apply {
            ids.forEach { id -> addRow(arrayOf(id, 2048L, 15L, 8L)) }
        }

    private class FixtureBackend : MediaStoreBackend {
        var mounted = setOf("external_primary")
        var grants = MediaAccess(true, true, false, MediaAccessStatus.GRANTED)
        var currentVersion = "v1"
        var readGeneration: () -> Long? = { 10L }
        var readPage: (MediaScope, Long, Int, Long?) -> MatrixCursor? =
            { _, _, _, _ -> error("Unexpected collection query") }
        var readItem: (Long) -> MatrixCursor? = { error("Unexpected item query") }
        var readSignals: () -> MatrixCursor? = { error("Unexpected signal query") }
        var uriAllowed = false
        var uriCursor: MatrixCursor? = null

        override fun volumes() = mounted
        override fun access() = grants
        override fun version(volume: String) = currentVersion
        override fun generation(volume: String) = readGeneration()
        override fun page(scope: MediaScope, afterId: Long, limit: Int, changedSince: Long?) =
            readPage(scope, afterId, limit, changedSince)
        override fun item(scope: MediaScope, id: Long) = readItem(id)
        override fun signals(scope: MediaScope, afterId: Long, limit: Int) = readSignals()
        override fun count(scope: MediaScope) = MatrixCursor(arrayOf("_id")).apply {
            for (id in listOf(1L, 4L, 7L)) addRow(arrayOf(id))
        }
        override fun hasUriGrant(uri: Uri) = uriAllowed
        override fun grantedUri(uri: Uri) = uriCursor
        override fun mimeType(uri: Uri) = "image/png"
    }
}
