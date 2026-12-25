package it.rekeep.app.dashboard

import android.Manifest.permission
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.StringRes
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.Lifecycle
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import it.rekeep.app.MainActivity
import it.rekeep.app.R
import it.rekeep.app.index.ReKeepIndexDatabase
import it.rekeep.app.media.MediaStoreSource
import it.rekeep.app.permissions.MediaPermissions
import it.rekeep.app.work.IndexScanWorker
import it.rekeep.app.work.IndexScanner
import it.rekeep.app.work.PROCESSED
import it.rekeep.app.work.SCAN_WORK_NAME
import it.rekeep.app.work.ScanCoordinator
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The emulator workflow prepares synthetic media and grants, then runs one method at a time. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ScanFlowDeviceTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    /** Android 8 has no shell command that scans a folder. */
    @Test
    fun registersPushedFixtures() {
        val names = InstrumentationRegistry.getArguments().getString("fixtureNames")
        assumeTrue(names != null)
        @Suppress("DEPRECATION")
        val folder = File(Environment.getExternalStorageDirectory(), "Pictures/ReKeepFixture")
        val paths = names!!.split(",").flatMap { group ->
            val (extension, first, count) = group.split(":")
            List(count.toInt()) { "$folder/synthetic-${(first.toInt() + it).toString().padStart(5, '0')}.$extension" }
        }
        val scanned = CountDownLatch(paths.size)
        MediaScannerConnection.scanFile(compose.activity, paths.toTypedArray(), null) { _, _ -> scanned.countDown() }
        assertTrue("${scanned.count} files left", scanned.await(900, TimeUnit.SECONDS))
    }

    @Test
    fun scansTheVisibleGallery() {
        val (photos, videos) = expected()
        startAnyScan()
        awaitTotals(photos, videos)
    }

    @Test
    fun pausesAndResumesARealScan() {
        val (photos, videos) = expected()
        // A fast device can finish before the tap. Start again from an empty index in that case.
        var paused = false
        for (attempt in 1..5) {
            val earlier = workInfos().map { it.id }
            startAnyScan()
            // The screen can still show the earlier result, so follow the new work instead.
            fun current() = workInfos().singleOrNull { it.id !in earlier }
            compose.waitUntil(TIMEOUT) {
                current()?.let { it.state.isFinished || exists(R.string.scan_pause) } == true
            }
            if (exists(R.string.scan_pause)) {
                runCatching { compose.onNode(text(R.string.scan_pause)).performScrollTo().performClick() }
            }
            compose.waitUntil(TIMEOUT) { current()?.state?.isFinished == true }
            paused = current()?.state == WorkInfo.State.CANCELLED
            if (paused) break
            compose.activity.deleteDatabase("rekeep-index.db")
        }
        assertTrue("The scan always finished before the pause", paused)
        assertEquals(listOf(WorkInfo.State.CANCELLED), works())
        await(text(R.string.scan_paused))

        compose.onNode(text(R.string.scan_resume)).performScrollTo().performClick()
        awaitTotals(photos, videos)
    }

    /** Holds the turn of a stopped scan that has not closed the index yet. */
    @Test
    fun waitsForAStoppedScan() {
        val (photos, videos) = expected()
        assertTrue(IndexScanWorker.running.tryLock())
        try {
            startAnyScan()
            compose.waitUntil(TIMEOUT) { works() == listOf(WorkInfo.State.RUNNING) }
            Thread.sleep(5_000)
            assertEquals(listOf(WorkInfo.State.RUNNING), works())
            assertEquals(0L, workInfos().single().progress.getLong(PROCESSED, 0))
        } finally {
            IndexScanWorker.running.unlock()
        }
        awaitTotals(photos, videos)
    }

    @Test
    fun survivesRapidPauses() {
        val (photos, videos) = expected()
        val coordinator = ScanCoordinator(compose.activity)
        repeat(12) { round ->
            coordinator.startOrResume()
            Thread.sleep(40L + round * 25)
            coordinator.pause()
        }
        coordinator.startOrResume()
        awaitTotals(photos, videos)
        assertEquals("Attempts", listOf(1), workInfos().map { it.runAttemptCount })
    }

    /** Adds a file that is neither a photo nor a video after every page, as Android and other apps can do. */
    @Test
    fun ignoresUnrelatedMediaStoreChanges() {
        val (photos, videos) = expected()
        withScanner { scanner ->
            val before = MediaStore.getGeneration(compose.activity, MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val added = mutableListOf<Uri>()
            try {
                val result = scanner.scan {
                    added += insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, "text/plain", "txt", pending = true)
                }
                assertTrue(added.size > 1)
                assertTrue(MediaStore.getGeneration(compose.activity, MediaStore.VOLUME_EXTERNAL_PRIMARY) > before)
                assertEquals("Items read", (photos + videos).toLong(), result.processed)
                assertEquals(photos.toLong() to videos.toLong(), result.totals.photoCount to result.totals.videoCount)
            } finally {
                added.forEach { resolver.delete(it, null, null) }
            }
        }
    }

    /** Adds a synthetic photo to the real gallery during the scan, then removes it. */
    @Test
    fun findsAPhotoAddedDuringTheScan() {
        val (photos, _) = expected()
        withScanner { scanner ->
            var added: Uri? = null
            try {
                val result = scanner.scan {
                    if (added == null) {
                        added = insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image/png", "png", pending = false)
                    }
                }
                assertEquals(photos + 1L, result.totals.photoCount)
            } finally {
                added?.let { assertEquals(1, resolver.delete(it, null, null)) }
            }
            assertEquals(photos.toLong(), scanner.scan {}.totals.photoCount)
        }
    }

    /**
     * Makes the finished scan look 400 days old, together with a finished work that has no retention.
     * [keepsAnOldScan] must run next in a new process, because WorkManager cleans up when it opens its database.
     */
    @Test
    fun agesTheFinishedScan() {
        val (photos, videos) = expected()
        awaitTotals(photos, videos)
        val control = OneTimeWorkRequestBuilder<IndexScanWorker>().build()
        WorkManager.getInstance(compose.activity).enqueueUniqueWork(CONTROL_WORK, ExistingWorkPolicy.REPLACE, control)
        compose.waitUntil(TIMEOUT) { workInfos(CONTROL_WORK).singleOrNull()?.state == WorkInfo.State.FAILED }

        val file = File(compose.activity.noBackupFilesDir, "androidx.work.workdb")
        val flags = SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING
        SQLiteDatabase.openDatabase(file.path, null, flags).use { database ->
            database.compileStatement("UPDATE workspec SET last_enqueue_time = last_enqueue_time - 34560000000").use {
                assertEquals("Aged works", 2, it.executeUpdateDelete())
            }
        }
    }

    @Test
    fun keepsAnOldScan() {
        val (photos, videos) = expected()
        assertEquals("WorkManager did not clean up", emptyList<WorkInfo>(), workInfos(CONTROL_WORK))
        awaitTotals(photos, videos)
    }

    private val resolver get() = compose.activity.contentResolver

    private fun withScanner(block: suspend (IndexScanner) -> Unit) {
        val activity = compose.activity
        val database = Room.inMemoryDatabaseBuilder(activity, ReKeepIndexDatabase::class.java).build()
        try {
            val scanner = IndexScanner(MediaStoreSource(activity), database.indexDao(), { MediaPermissions.read(activity) })
            runBlocking(Dispatchers.IO) { block(scanner) }
        } finally {
            database.close()
        }
    }

    private fun insert(collection: Uri, type: String, extension: String, pending: Boolean): Uri {
        val uri = requireNotNull(resolver.insert(collection, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "synthetic-live-${UUID.randomUUID()}.$extension")
            put(MediaStore.MediaColumns.MIME_TYPE, type)
            if (pending) put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        if (!pending) {
            requireNotNull(resolver.openOutputStream(uri)).use {
                Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        }
        return uri
    }

    @Test
    fun retriesAfterAccessChangesEvenWhenTappedTwice() {
        val (photos, videos) = expected()
        startAnyScan()
        await(text(R.string.scan_complete))
        compose.onNode(count(R.plurals.photo_count, photos)).assertExists()
        compose.onNode(count(R.plurals.video_count, videos)).assertDoesNotExist()

        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        instrumentation.uiAutomation.grantRuntimePermission(
            instrumentation.targetContext.packageName, permission.READ_MEDIA_VIDEO,
        )
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        await(text(R.string.issue_access))
        compose.onNode(count(R.plurals.photo_count, photos)).assertDoesNotExist()

        compose.onNode(text(R.string.scan_retry)).performScrollTo().performTouchInput { doubleClick() }
        awaitTotals(photos, videos)
    }

    private fun expected(): Pair<Int, Int> {
        val arguments = InstrumentationRegistry.getArguments()
        val photos = arguments.getString("expectedPhotos")?.toInt()
        val videos = arguments.getString("expectedVideos")?.toInt()
        assumeTrue(photos != null && videos != null)
        return photos!! to videos!!
    }

    private fun startAnyScan() {
        val commands = listOf(R.string.scan_start, R.string.scan_update, R.string.scan_retry, R.string.scan_resume)
        compose.waitUntil(TIMEOUT) { commands.any(::exists) }
        compose.onNode(text(commands.first(::exists))).performScrollTo().performClick()
    }

    /** Waits for the exact totals, because an earlier complete state can stay visible for a moment. */
    private fun awaitTotals(photos: Int, videos: Int) {
        await(count(R.plurals.photo_count, photos))
        await(count(R.plurals.video_count, videos))
        await(text(R.string.scan_complete))
        assertEquals(listOf(WorkInfo.State.SUCCEEDED), works())
    }

    private fun works() = workInfos().map { it.state }

    private fun workInfos(name: String = SCAN_WORK_NAME) = WorkManager.getInstance(compose.activity)
        .getWorkInfosForUniqueWork(name).get()

    private fun await(matcher: SemanticsMatcher) = try {
        compose.waitUntilExactlyOneExists(matcher, TIMEOUT)
    } catch (e: ComposeTimeoutException) {
        val works = workInfos().map { "${it.state} attempt=${it.runAttemptCount} ${it.progress} ${it.outputData}" }
        val texts = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text))
            .fetchSemanticsNodes().map { it.config[SemanticsProperties.Text] }
        throw AssertionError("Works: $works. Screen: $texts", e)
    }

    private fun exists(@StringRes id: Int) = compose.onAllNodes(text(id)).fetchSemanticsNodes().isNotEmpty()

    private fun text(@StringRes id: Int) = hasText(compose.activity.getString(id))

    private fun count(plural: Int, value: Int) =
        hasText(compose.activity.resources.getQuantityString(plural, value, value.toLong()))

    private companion object {
        const val TIMEOUT = 60_000L
        const val CONTROL_WORK = "retention-control"
    }
}
