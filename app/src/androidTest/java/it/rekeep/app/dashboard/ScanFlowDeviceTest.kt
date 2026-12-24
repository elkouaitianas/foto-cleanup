package it.rekeep.app.dashboard

import android.Manifest.permission
import android.media.MediaScannerConnection
import android.os.Environment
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
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import it.rekeep.app.MainActivity
import it.rekeep.app.R
import it.rekeep.app.work.IndexScanWorker
import it.rekeep.app.work.PROCESSED
import it.rekeep.app.work.SCAN_WORK_NAME
import it.rekeep.app.work.ScanCoordinator
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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

    private fun workInfos() = WorkManager.getInstance(compose.activity)
        .getWorkInfosForUniqueWork(SCAN_WORK_NAME).get()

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
    }
}
