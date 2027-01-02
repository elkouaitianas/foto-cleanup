package it.rekeep.app.dashboard

import android.Manifest.permission
import android.content.ContentUris
import android.content.ContentValues
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.text.format.DateUtils
import androidx.annotation.StringRes
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import it.rekeep.app.MainActivity
import it.rekeep.app.R
import it.rekeep.app.categories.DuplicateFinder
import it.rekeep.app.categories.Evidence
import it.rekeep.app.categories.MediaCategories
import it.rekeep.app.categories.MediaStoreContent
import it.rekeep.app.categories.MissingMedia
import it.rekeep.app.categories.VideoOrder
import it.rekeep.app.index.ReKeepIndexDatabase
import it.rekeep.app.media.MediaStoreSource
import it.rekeep.app.permissions.MediaPermissions
import it.rekeep.app.review.Choice
import it.rekeep.app.review.FileReviewStore
import it.rekeep.app.review.GRID_TAG
import it.rekeep.app.review.Previews
import it.rekeep.app.review.ReviewResult
import it.rekeep.app.review.ReviewViewModel
import it.rekeep.app.similarity.MediaStorePhotos
import it.rekeep.app.similarity.SimilarFinder
import it.rekeep.app.similarity.SimilarReport
import it.rekeep.app.video.AndroidVideoSource
import it.rekeep.app.video.VideoInfo
import it.rekeep.app.video.VideoReading
import it.rekeep.app.work.COMPLETED_AT
import it.rekeep.app.work.IndexScanWorker
import it.rekeep.app.work.IndexScanner
import it.rekeep.app.work.PROCESSED
import it.rekeep.app.work.SCAN_WORK_NAME
import it.rekeep.app.work.ScanCoordinator
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
        val moved = InstrumentationRegistry.getArguments().getString("moved").orEmpty().split(",")
            .filter { it.isNotEmpty() }.associate { it.substringBefore(':') to it.substringAfter(':') }
        val paths = names!!.split(",").flatMap { group ->
            val (extension, first, count) = group.split(":")
            List(count.toInt()) { "synthetic-${(first.toInt() + it).toString().padStart(5, '0')}.$extension" }
                .map { name -> listOfNotNull(folder, moved[name], name).joinToString("/") }
        }
        val scanned = CountDownLatch(paths.size)
        MediaScannerConnection.scanFile(compose.activity, paths.toTypedArray(), null) { _, _ -> scanned.countDown() }
        assertTrue("${scanned.count} files left", scanned.await(900, TimeUnit.SECONDS))
    }

    @Test
    fun scansTheVisibleGallery() {
        val (photos, videos) = expected()
        val before = System.currentTimeMillis()
        startAnyScan()
        compose.waitUntil(TIMEOUT) { completedAt().let { it != null && it >= before } }
        awaitTotals(photos, videos)
    }

    @Test
    fun pausesAndResumesARealScan() {
        val (photos, videos) = expected()
        var saved = 0
        for (attempt in 1..5) {
            val earlier = workInfos().map { it.id }
            // The scan waits here until its pause button is ready.
            runBlocking { withTimeout(TIMEOUT) { IndexScanWorker.running.lock() } }
            try {
                compose.activity.deleteDatabase("rekeep-index.db")
                indexedMedia()
                startAnyScan()
                compose.waitUntil(TIMEOUT) { works() == listOf(WorkInfo.State.RUNNING) && exists(R.string.scan_pause) }
                compose.onNode(text(R.string.scan_pause)).performScrollTo()
            } finally {
                IndexScanWorker.running.unlock()
            }
            val work = workInfos().single { it.id !in earlier }.id
            fun state() = workInfos().single { it.id == work }.state
            holdAfterTheFirstPage(finished = { state().isFinished }) {
                compose.onNode(text(R.string.scan_pause)).performClick()
                compose.waitUntil(TIMEOUT) { state().isFinished }
            }
            compose.waitUntil(TIMEOUT) { state().isFinished }
            if (state() == WorkInfo.State.CANCELLED) {
                runBlocking { withTimeout(TIMEOUT) { IndexScanWorker.running.withLock { saved = indexedMedia().size } } }
                // The pause can also come after the last page was saved. That is not what is tested here.
                if (saved < photos + videos) break
            }
        }
        assertTrue("Paused with $saved items", saved in 1 until photos + videos)
        assertEquals(listOf(WorkInfo.State.CANCELLED), works())
        await(text(R.string.scan_paused))

        compose.onNode(text(R.string.scan_resume)).performScrollTo().performClick()
        awaitTotals(photos, videos)
    }

    /**
     * A fast device reads the synthetic gallery in less time than a tap takes. The scan cannot save its next
     * page during [block], which must end before SQLite stops waiting, after about two seconds.
     */
    private fun holdAfterTheFirstPage(finished: () -> Boolean, block: () -> Unit) {
        val flags = SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING
        val file = compose.activity.getDatabasePath("rekeep-index.db")
        SQLiteDatabase.openDatabase(file.path, null, flags).use { index ->
            while (!finished()) {
                index.beginTransactionNonExclusive()
                try {
                    if (DatabaseUtils.queryNumEntries(index, "indexed_media") > 0) return block()
                } finally {
                    index.endTransaction()
                }
                Thread.sleep(2)
            }
        }
    }

    /** Returning to the app must neither hide the result of an unchanged selection nor stop its scan. */
    @Test
    fun keepsAnUnchangedSelection() {
        val (photos, videos) = expected()
        awaitTotals(photos, videos)
        val finished = workInfos().single().id
        repeat(3) { returnToTheApp() }
        Thread.sleep(3_000)
        awaitTotals(photos, videos)
        assertEquals(finished, workInfos().single().id)

        runBlocking { withTimeout(TIMEOUT) { IndexScanWorker.running.lock() } }
        try {
            startAnyScan()
            compose.waitUntil(TIMEOUT) { works() == listOf(WorkInfo.State.RUNNING) }
            returnToTheApp()
            Thread.sleep(1_000)
            assertEquals(listOf(WorkInfo.State.RUNNING), works())
        } finally {
            IndexScanWorker.running.unlock()
        }
        awaitTotals(photos, videos)
    }

    /** Opening the app after the user withdrew an access must remove what it no longer shows. */
    @Test
    fun indexesOnlyWhatTheUserStillShows() {
        val (photos, videos) = expected()
        fun rows() = runBlocking { IndexScanWorker.running.withLock { indexedMedia() } }.sorted()
        val visible = if (photos + videos == 0) emptyList() else listOf(
            "IMAGE" to MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            "VIDEO" to MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
        ).flatMap { (kind, uri) ->
            requireNotNull(resolver.query(uri, arrayOf(MediaStore.MediaColumns._ID), null, null, null)).use {
                buildList { while (it.moveToNext()) add("$kind:${it.getLong(0)}") }
            }
        }.sorted()
        // Choices about items that left the index must not stay either.
        assertFalse(File(compose.activity.noBackupFilesDir, FileReviewStore.NAME).exists())
        val grants = MediaPermissions.read(compose.activity)
        assertEquals("Visible with $grants", photos + videos, visible.size)
        runCatching { compose.waitUntil(TIMEOUT) { rows() == visible } }
        val rows = rows()
        assertTrue("${rows.size} rows with $grants, visible $visible", rows == visible)
        assertFalse(exists(R.string.scan_complete))
    }

    /** Only the comparison before a scan can remove this row: nothing else reads a detached volume. */
    @Test
    fun aScanAlsoForgetsWhatIsNoLongerShown() {
        val (photos, videos) = expected()
        awaitTotals(photos, videos)
        // The comparison made on opening the app must not be the one that removes the row.
        Thread.sleep(3_000)
        runBlocking {
            IndexScanWorker.running.withLock {
                val database = ReKeepIndexDatabase.open(compose.activity)
                try {
                    database.openHelper.writableDatabase.execSQL(
                        "INSERT INTO indexed_media (volume, id, kind, reconciliationToken) " +
                            "VALUES ('detached-card', 1, 'IMAGE', 'earlier')",
                    )
                } finally {
                    database.close()
                }
                assertEquals(photos + videos + 1, indexedMedia().size)
            }
        }
        val earlier = workInfos().single().id
        startAnyScan()
        compose.waitUntil(TIMEOUT) { workInfos().all { it.id != earlier && it.state == WorkInfo.State.SUCCEEDED } }
        awaitTotals(photos, videos)
        assertEquals(photos + videos, runBlocking { IndexScanWorker.running.withLock { indexedMedia() } }.size)
    }

    private fun returnToTheApp() {
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
    }

    /** Call while no scan runs, because each scan opens and closes the index. */
    private fun indexedMedia(): List<String> {
        val database = ReKeepIndexDatabase.open(compose.activity)
        try {
            return database.openHelper.readableDatabase.query("SELECT kind || ':' || id FROM indexed_media").use {
                buildList { while (it.moveToNext()) add(it.getString(0)) }
            }
        } finally {
            database.close()
        }
    }

    /** Holds the turn of a stopped scan that has not closed the index yet. */
    @Test
    fun waitsForAStoppedScan() {
        val (photos, videos) = expected()
        runBlocking { withTimeout(TIMEOUT) { IndexScanWorker.running.lock() } }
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

    /** The workflow puts some fixtures in folders named as those of screenshots and WhatsApp. */
    @Test
    fun separatesRealCategories() {
        val moved = InstrumentationRegistry.getArguments().getString("moved")
        assumeTrue(moved != null)
        val folders = moved!!.split(",").groupingBy { it.substringAfter(':') }.eachCount()
        val source = MediaStoreSource(compose.activity)
        val database = Room.databaseBuilder(compose.activity, ReKeepIndexDatabase::class.java, "rekeep-index.db").build()
        try {
            val categories = MediaCategories(source, source, database.indexDao(), { MediaPermissions.read(compose.activity) })
            val report = runBlocking { categories.provenance() }
            assertEquals(List(folders.getValue("Screenshots")) { Evidence.PROBABLE }, report.screenshots.map { it.evidence })
            assertEquals(List(folders.getValue("WhatsApp")) { Evidence.PROBABLE }, report.whatsApp.map { it.evidence })
            assertEquals(0 to 0, report.unknown to report.changed)
            assertTrue("${report.missing}", report.missing.isEmpty())

            val largest = runBlocking { categories.videos(VideoOrder.LARGEST) }.videos
            assertTrue("${largest.size} videos", largest.size > 1)
            assertEquals(largest.sortedByDescending { it.size }, largest)
            // Items of the same size keep their order, so the list is not simply reversed.
            assertEquals(largest.sortedWith(compareBy({ it.size }, { it.id })), runBlocking { categories.videos(VideoOrder.SMALLEST) }.videos)

            // The editor reads the real files, and only those that are still as they were indexed.
            val editor = AndroidVideoSource(compose.activity)
            val before = files()
            for (video in largest) {
                assertEquals(
                    VideoReading.Found(VideoInfo(400, 32, 32, video.size, hasAudio = false, frameRate = 5f, format = "video/avc")),
                    runBlocking { editor.read(video) }.let { reading ->
                        // Not every Android version tells how many images there are in a second.
                        if (reading is VideoReading.Found) VideoReading.Found(reading.info.copy(frameRate = 5f, lastImageMs = null, images = null)) else reading
                    },
                )
                val changed = listOf(video.copy(size = video.size!! + 1), video.copy(dateModified = 1), video.copy(id = Long.MAX_VALUE))
                for (media in changed) assertEquals(VideoReading.Gone, runBlocking { editor.read(media) })
            }
            assertEquals(before, files())
        } finally {
            database.close()
        }
    }

    /** The workflow makes some fixtures copies of the first one. Many others share only their size. */
    @Test
    fun findsRealCopies() {
        val copies = InstrumentationRegistry.getArguments().getString("expectedCopies")
        assumeTrue(copies != null)
        val database = Room.databaseBuilder(compose.activity, ReKeepIndexDatabase::class.java, "rekeep-index.db").build()
        try {
            val report = runBlocking {
                DuplicateFinder(
                    MediaStoreSource(compose.activity),
                    MediaStoreContent(compose.activity),
                    database.indexDao(),
                    { MediaPermissions.read(compose.activity) },
                ).find()
            }
            assertEquals(listOf(copies!!.toInt()), report.groups.map { it.items.size })
            assertEquals(listOf(0, 0, 0, 0), listOf(report.unreadable, report.changed, report.alone, report.unknownSize))
            assertTrue("${report.missing}", report.missing.isEmpty())
            assertTrue("Only ${report.compared} files share their size", report.compared > 500)

            // Every photo is of one colour. The second search reads nothing, and no file changes.
            val before = files()
            val photos = MediaStorePhotos(compose.activity)
            val read = AtomicInteger()
            val finder = SimilarFinder(
                MediaStoreSource(compose.activity), { scope, id -> read.incrementAndGet(); photos.read(scope, id) },
                database.indexDao(), { MediaPermissions.read(compose.activity) },
            )
            val count = before.values.count { ".png " in it }
            repeat(2) {
                assertEquals(SimilarReport(emptyList(), 0, 0, count, MissingMedia()), runBlocking { finder.find() })
                assertEquals(count, read.get())
            }
            assertEquals(before, files())
        } finally {
            database.close()
        }
    }

    /** On the real copies: the whole review by its buttons, a new activity, a return to the app, and no changed file. */
    @Test
    fun reviewsRealCopies() {
        val copies = expectedCopies()
        val before = files()
        openCategory(R.string.category_duplicates)
        compose.onNodeWithTag(GRID_TAG).performScrollToNode(text(R.string.review_start))
        compose.onNode(text(R.string.review_start)).performClick()
        repeat(copies - 1) { tapReview(R.string.choice_bin) }
        compose.onNode(containsText(R.string.message_marked)).assertExists()
        tapReview(R.string.choice_bin)
        compose.onNode(containsText(R.string.message_refused_last_copy)).assertExists()
        assertMarked(copies - 1)

        compose.activityRule.scenario.recreate()
        awaitReview()
        returnToTheApp()
        awaitReview()
        assertEquals("The item shown", copies - 1, review().state.value.position)
        assertMarked(copies - 1)
        tapReview(R.string.choice_bin)
        compose.onNode(containsText(R.string.message_refused_last_copy)).assertExists()

        val items = (review().state.value.result as ReviewResult.Ready).items
        val previews = Previews(compose.activity)
        for (item in items) assertNotNull("No preview of $item", runBlocking { previews.load(item.media, 320) })
        assertEquals("Files", before, files())
    }

    /** Runs after [reviewsRealCopies] in a new process, and starts from another category. */
    @Test
    fun remembersTheReview() {
        val copies = expectedCopies()
        openCategory(R.string.category_videos)
        assertEquals(videoCount(), (review().state.value.result as ReviewResult.Ready).items.size)
        assertMarked(copies - 1)
        for (item in (review().state.value.result as ReviewResult.Ready).items) {
            // The synthetic videos may have no frame, but looking for one must not fail.
            runBlocking { Previews(compose.activity).load(item.media, 320) }
        }
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        openCategory(R.string.category_duplicates)
        assertMarked(copies - 1)
        compose.runOnUiThread { review().showNextToReview() }
        tapReview(R.string.choice_bin)
        compose.onNode(containsText(R.string.message_refused_last_copy)).assertExists()
    }

    /** Android 9 has one volume for the internal storage and the cards. See scripts/removed-card.sh. */
    @Test
    fun explainsARemovedCard() {
        val volume = InstrumentationRegistry.getArguments().getString("cardVolume")
        assumeTrue(volume != null)
        val paths = InstrumentationRegistry.getArguments().getString("cardFixtures")!!.split(",")
        val scanned = CountDownLatch(paths.size)
        MediaScannerConnection.scanFile(compose.activity, paths.toTypedArray(), null) { _, _ -> scanned.countDown() }
        assertTrue(scanned.await(60, TimeUnit.SECONDS))
        fun awaitFiles(count: Int) {
            runCatching { compose.waitUntil(TIMEOUT) { files().size == count } }
            assertEquals("${files()}", count, files().size)
        }
        fun ready() = review().state.value.result as ReviewResult.Ready
        fun sizes() = ready().groups.map { it.size }.sorted()
        awaitFiles(5)
        startAnyScan()
        awaitTotals(5, 0)
        openCategory(R.string.category_duplicates)
        assertEquals(listOf(2, 3), sizes())

        shell("sm unmount $volume")
        awaitFiles(3)
        returnToTheApp()
        awaitReview()
        assertEquals(listOf(2), sizes())
        assertEquals(2 to 1, ready().leftOut.changed to ready().leftOut.alone)
        val explained = compose.activity.resources.getQuantityString(R.plurals.left_out_changed, 2, 2)
        assertTrue(explained, "scheda tolta" in explained)
        compose.onNodeWithTag(GRID_TAG).performScrollToNode(hasText(explained))
        compose.onNode(hasText(explained)).assertExists()

        shell("sm mount $volume")
        awaitFiles(5)
        returnToTheApp()
        awaitReview()
        // Android 9 can give the files new identifiers. Then the result must not look complete.
        assertTrue("${sizes()} ${ready().missing}", sizes() == listOf(2, 3) || !ready().missing.isEmpty())
    }

    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes() }

    private fun expectedCopies(): Int {
        val copies = InstrumentationRegistry.getArguments().getString("expectedCopies")
        assumeTrue(copies != null)
        return copies!!.toInt()
    }

    private fun review() = ViewModelProvider(compose.activity)[ReviewViewModel::class.java].session

    private fun openCategory(@StringRes id: Int) {
        await(text(id))
        compose.onNode(text(id)).performScrollTo().performClick()
        awaitReview()
    }

    private fun awaitReview() {
        compose.waitUntil(TIMEOUT) { review().state.value.result !is ReviewResult.Working }
        assertTrue("${review().state.value.result}", review().state.value.result is ReviewResult.Ready)
        compose.waitForIdle()
    }

    private fun tapReview(@StringRes id: Int) {
        compose.onNode(text(id)).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun containsText(@StringRes id: Int) = hasText(compose.activity.getString(id), substring = true)

    private fun assertMarked(count: Int) =
        assertEquals(count, review().state.value.choices.marks.values.count { it.choice == Choice.BIN })

    private fun videoCount() =
        requireNotNull(resolver.query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, null, null, null, null)).use { it.count }

    /** Path, size, date and content of everything in the gallery. */
    private fun files(): Map<String, String> = listOf(
        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
    ).flatMap { uri ->
        @Suppress("DEPRECATION")
        val columns = arrayOf(
            MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED,
        )
        requireNotNull(resolver.query(uri, columns, null, null, null)).use { row ->
            buildList {
                while (row.moveToNext()) {
                    val item = ContentUris.withAppendedId(uri, row.getLong(0))
                    val content = requireNotNull(resolver.openInputStream(item)).use { it.readBytes().contentHashCode() }
                    add(item.toString() to "${row.getString(1)} ${row.getLong(2)} ${row.getLong(3)} $content")
                }
            }
        }
    }.toMap()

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
        val flags = DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_SHOW_TIME
        val date = DateUtils.formatDateTime(compose.activity, requireNotNull(completedAt()), flags)
        await(hasText(compose.activity.getString(R.string.scan_completed_at, date)))
    }

    /** When the finished scan read its totals, as its worker saved it. */
    private fun completedAt() = workInfos().singleOrNull()?.outputData?.getLong(COMPLETED_AT, 0)?.takeIf { it > 0 }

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
