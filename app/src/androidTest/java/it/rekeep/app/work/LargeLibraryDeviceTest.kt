package it.rekeep.app.work

import android.app.Instrumentation
import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import android.view.FrameMetrics
import android.view.Window
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import it.rekeep.app.MainActivity
import it.rekeep.app.index.ReKeepIndexDatabase
import it.rekeep.app.media.MediaKind
import it.rekeep.app.media.MediaScope
import it.rekeep.app.media.MediaStoreSource
import java.io.File
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Measures the real scan with the app open. scripts/large-library.sh prepares 30,000 synthetic items,
 * then runs one method per process and collects the "REKEEP" lines. Skipped without its arguments.
 */
@RunWith(AndroidJUnit4::class)
class LargeLibraryDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val arguments = InstrumentationRegistry.getArguments()
    private val context = instrumentation.targetContext
    private val coordinator = ScanCoordinator(context)
    private val diedAt = File(context.filesDir, "large-library-died-at")

    @Test
    fun scansTheLibrary() {
        val expected = expected()
        awaitQuietMediaStore()
        observed("scan") { result ->
            val work = if (arguments.getString("unrelatedChanges") == "true") {
                whileAddingFiles { result.measure { startScan() } }
            } else {
                result.measure { startScan() }
            }
            verify(work, expected)
            // On each return a selection as large as this library would be listed in this time.
            val source = MediaStoreSource(context)
            val started = SystemClock.elapsedRealtime()
            val listed = source.volumes().flatMap { volume -> MediaKind.entries.map { MediaScope(volume, it) } }
                .sumOf { source.visibleIds(it).size }
            result.put("listMs", SystemClock.elapsedRealtime() - started)
            assertEquals("Items listed", expected.items, listed.toLong())
            val processed = requireNotNull(arguments.getString("expectedProcessed")).toLong()
            result.assertUndisturbed(processed, work)
        }
    }

    @Test
    fun resumesWithoutReadingAgain() {
        val expected = expected()
        awaitQuietMediaStore()
        observed("resume") { result ->
            val interrupted = startScan()
            awaitProgress(interrupted, expected.items / 3)
            coordinator.pause()
            assertEquals(WorkInfo.State.CANCELLED, awaitEnd(interrupted).state)
            val saved = settledRows()
            assertTrue("Saved $saved of ${expected.items}", saved in 1 until expected.items)

            val work = result.measure { startScan() }
            result.put("savedBefore", saved)
            verify(work, expected)
            // Without MediaStore generations (before Android 11) a scan cannot trust the earlier position.
            result.assertUndisturbed(if (canResume) expected.items - saved else expected.items, work)
        }
    }

    /** Ends the process while the scan writes. The runner reports a crash, which the script expects. */
    @Test
    fun diesDuringTheScan() {
        val expected = expected()
        ActivityScenario.launch(MainActivity::class.java)
        val processed = awaitProgress(startScan(), expected.items / 3)
        diedAt.writeText(processed.toString())
        Process.killProcess(Process.myPid())
    }

    /** Holds the app open while the scan runs, until the script restarts the device or revokes the access. */
    @Test
    fun waitsForAnInterruption() {
        val expected = expected()
        ActivityScenario.launch(MainActivity::class.java)
        val processed = awaitProgress(startScan(), expected.items / 4)
        diedAt.writeText(processed.toString())
        instrumentation.sendStatus(
            0, Bundle().apply { putString(Instrumentation.REPORT_KEY_STREAMRESULT, "\nREKEEP-READY\n") },
        )
        Thread.sleep(120_000)
        throw AssertionError("Nothing interrupted the scan")
    }

    /** The scan that Android stopped by revoking the access must end without totals. */
    @Test
    fun failsAfterTheAccessWasRevoked() {
        assumeTrue(diedAt.exists())
        val work = awaitEnd(works().single().id)
        assertEquals(WorkInfo.State.FAILED, work.state)
        assertEquals(mapOf(ISSUE to ScanIssue.ACCESS_CHANGED.name), work.outputData.keyValueMap)
        // Opening the app without access removes what the scan had already saved.
        val stored = "SELECT (SELECT COUNT(*) FROM indexed_media) + (SELECT COUNT(*) FROM scan_checkpoint)"
        assertEquals("Rows and positions left", listOf("0"), indexRows(stored))
    }

    @Test
    fun scansAgainAfterTheAccessReturned() {
        val expected = expected()
        val saved = diedAt.readText().toLong()
        assertTrue("Stopped after $saved of ${expected.items}", saved in 1 until expected.items)
        observed("revoked") { result ->
            val work = result.measure { startScan() }
            result.put("savedBefore", saved)
            verify(work, expected)
            assertEquals("Items read", expected.items, work.processed())
        }
        diedAt.delete()
    }

    @Test
    fun recoversAfterTheProcessDied() {
        val expected = expected()
        val saved = diedAt.readText().toLong()
        assertTrue("Died after $saved of ${expected.items}", saved in 1 until expected.items)
        observed("recovery") { result ->
            // WorkManager starts the interrupted scan again by itself.
            val work = result.measure { works().single().id }
            result.put("sinceProcessStartMs", SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime())
            result.put("savedBefore", saved)
            verify(work, expected)
            assertTrue("The scan was not interrupted", work.runAttemptCount > 1)
            assertRead(work, saved, expected)
        }
        diedAt.delete()
    }

    private fun assertRead(work: WorkInfo, saved: Long, expected: Expected) {
        if (canResume) {
            assertTrue("Read ${work.processed()} after $saved", work.processed() in 1..expected.items - saved)
        } else {
            assertEquals("Items read", expected.items, work.processed())
        }
    }

    private class Expected(val photos: Long, val videos: Long, val photoBytes: Long, val videoBytes: Long) {
        val items = photos + videos
    }

    private fun expected(): Expected {
        val values = arguments.getString("expectedLibrary")?.split(",")?.map { it.toLong() }
        assumeTrue(values != null)
        val (photos, videos, photoBytes, videoBytes) = values!!
        return Expected(photos, videos, photoBytes, videoBytes)
    }

    private val canResume = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    /** Watches the main thread and the frames of the open app, then reports one line even after a failure. */
    private fun observed(name: String, block: (JSONObject) -> Unit) {
        val result = JSONObject()
            .put("scenario", arguments.getString("scenario") ?: name)
            .put("api", Build.VERSION.SDK_INT)
        val frames = Collections.synchronizedList(mutableListOf<Long>())
        val frameThread = HandlerThread("frames").apply { start() }
        val listener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
            frames += metrics.getMetric(FrameMetrics.TOTAL_DURATION) / 1_000_000
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.window.addOnFrameMetricsAvailableListener(listener, Handler(frameThread.looper)) }
            val main = MainThreadWatch()
            var delays = emptyList<Long>()
            try {
                block(result)
            } finally {
                delays = main.stop()
                scenario.onActivity { it.window.removeOnFrameMetricsAvailableListener(listener) }
                frameThread.quitSafely()
                val drawn = synchronized(frames) { frames.sorted() }
                result.put("mainThreadP95Ms", delays.percentile(95)).put("mainThreadMaxMs", delays.lastOrNull() ?: -1)
                result.put("frames", drawn.size).put("frameP95Ms", drawn.percentile(95))
                result.put("frameMaxMs", drawn.lastOrNull() ?: -1)
                instrumentation.sendStatus(
                    0, Bundle().apply { putString(Instrumentation.REPORT_KEY_STREAMRESULT, "\nREKEEP $result\n") },
                )
            }
            assertTrue("The main thread was never sampled", delays.isNotEmpty())
            assertTrue("Main thread blocked for ${delays.last()} ms", delays.last() < ANR_MS)
        }
    }

    private fun JSONObject.measure(begin: () -> UUID): WorkInfo {
        val generation = generation()
        val started = SystemClock.elapsedRealtime()
        val id = begin()
        var peakPss = 0L
        var peakHeap = 0L
        var samples = 0
        var waited = -1L
        var info = work(id)
        while (!info.state.isFinished) {
            assertTrue("Still ${info.state} ${info.progress}", SystemClock.elapsedRealtime() - started < TIMEOUT_MS)
            if (waited < 0 && info.state == WorkInfo.State.RUNNING) waited = SystemClock.elapsedRealtime() - started
            if (samples++ % 10 == 0) {
                peakPss = maxOf(peakPss, Debug.getPss())
                val runtime = Runtime.getRuntime()
                peakHeap = maxOf(peakHeap, (runtime.totalMemory() - runtime.freeMemory()) / 1024)
            }
            Thread.sleep(25)
            info = work(id)
        }
        put("durationMs", SystemClock.elapsedRealtime() - started)
        put("waitedMs", waited)
        put("processed", info.processed())
        put("attempts", info.runAttemptCount)
        put("mediaStoreChanges", generation() - generation)
        put("changedMedia", if (canResume) changedSince(generation) else 0)
        put("peakPssKb", peakPss).put("peakJavaHeapKb", peakHeap)
        return info
    }

    /**
     * Only a changed photo or video may cause another attempt or a repeated read. The totals must be exact even
     * then, but the script rejects the measurement because the number of items read is no longer predictable.
     */
    private fun JSONObject.assertUndisturbed(processed: Long, work: WorkInfo) {
        if (getInt("changedMedia") > 0) return
        assertEquals("Attempts", 1, work.runAttemptCount)
        assertEquals("Items read", processed, work.processed())
    }

    /** Adds and removes a file that is neither a photo nor a video, about ten times a second. */
    private fun <T> whileAddingFiles(block: () -> T): T {
        val active = AtomicBoolean(true)
        val before = generation()
        val failure = AtomicReference<Throwable>()
        val worker = thread(name = "unrelated-changes") {
            runCatching {
                while (active.get()) {
                    val uri = requireNotNull(context.contentResolver.insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        ContentValues().apply {
                            put(MediaStore.MediaColumns.DISPLAY_NAME, "synthetic-live-${UUID.randomUUID()}.txt")
                            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                            put(MediaStore.MediaColumns.IS_PENDING, 1)
                        },
                    ))
                    context.contentResolver.delete(uri, null, null)
                    Thread.sleep(100)
                }
            }.onFailure(failure::set)
        }
        try {
            return block()
        } finally {
            active.set(false)
            worker.join()
            failure.get()?.let { throw AssertionError("The unrelated changes stopped", it) }
            assertTrue("MediaStore did not change", generation() - before > 10)
        }
    }

    private fun generation() =
        if (canResume) MediaStore.getGeneration(context, MediaStore.VOLUME_EXTERNAL_PRIMARY) else 0L

    private fun awaitQuietMediaStore() {
        var last = generation()
        var quiet = 0
        repeat(300) {
            if (quiet == 10) return
            Thread.sleep(1_000)
            val now = generation()
            quiet = if (now == last) quiet + 1 else 0
            last = now
        }
        throw AssertionError("MediaStore never stops changing")
    }

    private fun changedSince(generation: Long): Int = listOf(
        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
    ).sumOf { uri ->
        requireNotNull(context.contentResolver.query(
            uri, arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.GENERATION_MODIFIED} > ?", arrayOf(generation.toString()), null,
        )).use { it.count }
    }

    private fun verify(work: WorkInfo, expected: Expected) {
        val output = work.outputData
        assertEquals("Output $output", WorkInfo.State.SUCCEEDED, work.state)
        assertEquals(1, works().size)
        assertEquals("Photos", expected.photos, output.getLong(PHOTO_COUNT, -1))
        assertEquals("Videos", expected.videos, output.getLong(VIDEO_COUNT, -1))
        assertEquals("Photo bytes", expected.photoBytes, output.getLong(PHOTO_BYTES, -1))
        assertEquals("Video bytes", expected.videoBytes, output.getLong(VIDEO_BYTES, -1))

        // Read the source again without the app's own reader, so that missing, extra and repeated rows all show up.
        val indexed = indexRows("SELECT kind || ':' || id || ':' || size FROM indexed_media")
        val visible = listOf(
            "IMAGE" to MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            "VIDEO" to MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
        ).flatMap { (kind, uri) -> mediaRows(kind, uri) }
        assertEquals("Rows in MediaStore", expected.items, visible.size.toLong())
        assertEquals("Rows in the index", expected.items, indexed.size.toLong())
        assertTrue("The index and MediaStore hold different rows", indexed.sorted() == visible.sorted())
        assertEquals("Unfinished positions", listOf("0"), indexRows("SELECT COUNT(*) FROM scan_checkpoint WHERE pending"))
    }

    private fun mediaRows(kind: String, uri: Uri): List<String> {
        val columns = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.SIZE)
        return requireNotNull(context.contentResolver.query(uri, columns, null, null, null)).use { cursor ->
            buildList { while (cursor.moveToNext()) add("$kind:${cursor.getLong(0)}:${cursor.getLong(1)}") }
        }
    }

    private fun indexRows(sql: String): List<String> {
        val database = ReKeepIndexDatabase.open(context)
        try {
            return database.openHelper.readableDatabase.query(sql).use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
            }
        } finally {
            database.close()
        }
    }

    /** The last page can still be committed after the work is reported as cancelled. */
    private fun settledRows(): Long {
        var rows = -1L
        repeat(60) {
            val now = indexRows("SELECT COUNT(*) FROM indexed_media").single().toLong()
            if (now == rows) return rows
            rows = now
            Thread.sleep(1_000)
        }
        throw AssertionError("The index still changes after the pause")
    }

    private fun startScan(): UUID {
        val earlier = works().map { it.id }
        coordinator.startOrResume()
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < deadline) {
            works().singleOrNull { it.id !in earlier }?.let { return it.id }
            Thread.sleep(5)
        }
        throw AssertionError("The scan was not queued")
    }

    private fun awaitProgress(id: UUID, items: Long): Long {
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            val info = work(id)
            assertTrue("Ended as ${info.state} before $items items", !info.state.isFinished)
            val processed = info.progress.getLong(PROCESSED, 0)
            if (processed >= items) return processed
            Thread.sleep(5)
        }
        throw AssertionError("Never reached $items items")
    }

    private fun awaitEnd(id: UUID): WorkInfo {
        val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MS
        while (!work(id).state.isFinished) {
            assertTrue("The scan did not end", SystemClock.elapsedRealtime() < deadline)
            Thread.sleep(25)
        }
        return work(id)
    }

    private fun works() = WorkManager.getInstance(context).getWorkInfosForUniqueWork(SCAN_WORK_NAME).get()
    private fun work(id: UUID) = requireNotNull(WorkManager.getInstance(context).getWorkInfoById(id).get())
    private fun WorkInfo.processed() = outputData.getLong(PROCESSED, -1)
    private fun List<Long>.percentile(value: Int) = if (isEmpty()) -1 else this[(size - 1) * value / 100]

    /** Time the main thread needs to answer a message, sampled about every 25 ms. */
    private class MainThreadWatch {
        private val handler = Handler(Looper.getMainLooper())
        private val delays = Collections.synchronizedList(mutableListOf<Long>())
        @Volatile private var active = true
        private val worker = thread(name = "main-thread-watch") {
            while (active) {
                val answered = CountDownLatch(1)
                val sent = SystemClock.uptimeMillis()
                handler.post { answered.countDown() }
                answered.await(30, TimeUnit.SECONDS)
                delays += SystemClock.uptimeMillis() - sent
                Thread.sleep(25)
            }
        }

        fun stop(): List<Long> {
            active = false
            worker.join()
            return synchronized(delays) { delays.sorted() }
        }
    }

    private companion object {
        const val TIMEOUT_MS = 300_000L
        const val ANR_MS = 5_000L
    }
}
