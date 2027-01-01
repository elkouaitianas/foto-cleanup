package it.rekeep.app.trash

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ContentUris
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import android.view.accessibility.AccessibilityNodeInfo
import androidx.annotation.StringRes
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import it.rekeep.app.MainActivity
import it.rekeep.app.R
import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.index.MediaKind
import it.rekeep.app.index.ReKeepIndexDatabase
import it.rekeep.app.permissions.MediaPermissions
import it.rekeep.app.review.Choice
import it.rekeep.app.review.GRID_TAG
import it.rekeep.app.review.ReviewCategory
import it.rekeep.app.review.ReviewResult
import it.rekeep.app.review.ReviewViewModel
import it.rekeep.app.work.IndexScanWorker
import it.rekeep.app.work.ScanCoordinator
import it.rekeep.app.work.ScanStatus
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** scripts/system-bin.sh prepares the synthetic files and runs one method at a time, in this order. */
@RunWith(AndroidJUnit4::class)
class TrashDeviceTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val resolver get() = instrumentation.targetContext.contentResolver
    private val model get() = ViewModelProvider(compose.activity)[ReviewViewModel::class.java]
    private val trash get() = model.trash
    private val step get() = trash.state.value.step

    @Before
    fun onlyFromTheScript() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("systemBin") == "true")
        instrumentation.uiAutomation.apply {
            serviceInfo = serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
        }
    }

    @Test
    fun registersTheFixtures() {
        @Suppress("DEPRECATION")
        val folder = File(Environment.getExternalStorageDirectory(), "Pictures/ReKeepFixture")
        val paths = NAMES.map { File(folder, it).path }.toTypedArray()
        val scanned = CountDownLatch(paths.size)
        MediaScannerConnection.scanFile(compose.activity, paths, null) { _, _ -> scanned.countDown() }
        assertTrue(scanned.await(60, TimeUnit.SECONDS))
        // Without opening them, because on Android 10 that can never end.
        assertEquals(NAMES, named().values.toSet())
        scan()
    }

    /** Without the permission the three photos look identical, though one has another location. */
    @Test
    fun hiddenLocationsKeepEveryCopy() {
        assertFalse(MediaPermissions.readsLocation(compose.activity))
        val found = search()
        val unreadable = (model.session.state.value.result as ReviewResult.Ready).leftOut.unreadable
        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q && unreadable > 0) {
            // Sometimes Android 10 never finishes to hide a location. Only those photos are left out.
            // It can begin after some of them, and the others still look identical.
            assertTrue("$unreadable", unreadable <= LOCATED.size)
            val left = LOCATED.size - unreadable
            val others = found - setOf(PHOTOS, VIDEOS)
            assertTrue("$found", found.containsAll(setOf(PHOTOS, VIDEOS)) && LOCATED.containsAll(others.flatten()))
            assertEquals(if (left > 1) listOf(left) else emptyList(), others.map { it.size })
        } else {
            assertEquals(setOf(PHOTOS, VIDEOS, LOCATED), found)
        }
        mark("located-a1.jpg", "photo-1.png")
        if (!trash.supported) return unmark()
        // Not before, because on Android 10 reading those photos can never end.
        val before = files()
        openBin()
        tap(R.string.bin_move)
        await { step is TrashStep.Checked }
        val checked = (step as TrashStep.Checked).marks
        assertEquals(emptyList<Leaving>(), checked.leaving)
        assertEquals(listOf(StayReason.LOCATION, StayReason.LOCATION), checked.staying.map { it.second })
        assertEquals(before, files())
        unmark()
    }

    @Test
    fun asksForTheLocation() {
        mark("photo-1.png")
        if (trash.supported) {
            // The bin asks, not the duplicates.
            compose.onNodeWithTag(GRID_TAG).performScrollToNode(text(R.string.about_location))
            compose.onNode(text(R.string.location_ask)).assertDoesNotExist()
            openBin()
            tap(R.string.location_ask)
        } else {
            // Android 10 has no bin, so the duplicates ask.
            compose.waitForIdle()
            compose.onNodeWithTag(GRID_TAG).performScrollToNode(text(R.string.location_ask))
            compose.onNode(text(R.string.location_ask)).performClick()
        }
        await {
            // Android can also agree by itself, because the photos are already allowed.
            press("permission_allow_button")
            MediaPermissions.readsLocation(compose.activity)
        }
        if (!trash.supported) {
            // The search begins again by itself, and now every photo answers.
            await {
                val result = model.session.state.value.result as? ReviewResult.Ready
                result?.groups.orEmpty().any { it.size == 2 && it.first().kind == MediaKind.IMAGE }
            }
            assertEquals(0, (model.session.state.value.result as ReviewResult.Ready).leftOut.unreadable)
        }
        unmark()
    }

    @Test
    fun comparesTheLocation() {
        assertTrue(MediaPermissions.readsLocation(compose.activity))
        assertEquals(setOf(PHOTOS, VIDEOS, LOCATED - "located-b1.jpg"), search())
    }

    /** Android 10 has no bin, and deleting would be permanent. */
    @Test
    fun offersNothingWithoutASystemBin() {
        val before = files()
        mark("photo-1.png")
        openBin()
        find(R.string.bin_unsupported)
        compose.onNode(text(R.string.bin_move)).assertDoesNotExist()
        compose.runOnUiThread { trash.move() }
        assertEquals(TrashStep.Idle, step)
        assertEquals(before, files())
    }

    @Test
    fun refusingMovesNothing() {
        val before = files()
        mark("photo-1.png")
        openBin()
        tap(R.string.bin_move)
        answer(agree = false)
        await { step is TrashStep.Moved }
        assertEquals(TrashStep.Moved(0, 1), step)
        find(R.string.bin_refused)
        assertEquals(before, files())
        assertEquals(1, marked())
        unmark()
    }

    @Test
    fun movesVerifiedFilesAndRestoresThem() {
        val before = files()
        mark("photo-1.png", "photo-2.png", "video-1.mp4", "located-a1.jpg", "alone.png")
        openBin()
        tap(R.string.bin_move)
        answer(agree = true)
        await { step is TrashStep.Moved }
        assertEquals(TrashStep.Moved(5, 0), step)
        val left = setOf("photo-3.png", "video-2.mp4", "located-a2.jpg", "located-b1.jpg")
        assertEquals(before.filterKeys { it in left }, files())
        assertEquals(0, marked())
        assertEquals(5, trash.state.value.inBin.size)
        awaitIndex(left)

        // The bin opens again in a new activity, with the same list.
        compose.activityRule.scenario.recreate()
        await { trash.state.value.inBin.size == 5 }
        // A new search no longer sees that this photo is the copy of two in the bin.
        mark("photo-3.png")
        openBin()
        tap(R.string.bin_move)
        await { step is TrashStep.Checked }
        val checked = (step as TrashStep.Checked).marks
        assertEquals(emptyList<Leaving>(), checked.leaving)
        assertEquals(listOf(StayReason.COPY_IN_BIN), checked.staying.map { it.second })
        // Neither without the list, nor with one that cannot be read.
        val list = File(compose.activity.noBackupFilesDir, FileTrashLog.NAME)
        val written = list.readBytes()
        for (content in listOf(null, "damaged")) {
            if (content == null) assertTrue(list.delete()) else list.writeText(content)
            compose.runOnUiThread { trash.move() }
            await { step is TrashStep.Checked }
            assertEquals(checked, (step as TrashStep.Checked).marks)
        }
        list.writeBytes(written)
        tap(R.string.bin_unmark)
        assertEquals(0, marked())
        tap(R.string.bin_restore_all)
        answer(agree = true)
        await { step is TrashStep.Restored }
        assertEquals(TrashStep.Restored(5, 0), step)
        // The same bytes, also those of the location.
        assertEquals(before, files())
        assertEquals(emptyList<TrashEntry>(), trash.state.value.inBin)
        awaitIndex(NAMES)
        assertEquals(setOf(PHOTOS, VIDEOS, LOCATED - "located-b1.jpg"), search())
    }

    /** The script expects this process to end before Android answers. */
    @Test
    fun endsWhileAndroidMovesTheFile() {
        mark("photo-1.png")
        openBin()
        tap(R.string.bin_move)
        answer(agree = true)
        Process.killProcess(Process.myPid())
    }

    @Test
    fun findsWhatMovedInANewProcess() {
        await { step is TrashStep.Moved }
        assertEquals(TrashStep.Moved(1, 0), step)
        assertEquals(NAMES - "photo-1.png", files().keys)
        assertEquals(0, marked())
        tap(R.string.bin_restore_all)
        answer(agree = false)
        await { step is TrashStep.Restored }
        assertEquals(TrashStep.Restored(0, 1), step)
        assertEquals(1, trash.state.value.inBin.size)
        tap(R.string.bin_restore_all)
        answer(agree = true)
        await { step == TrashStep.Restored(1, 0) }
        assertEquals(NAMES, files().keys)
    }

    /** Another app changes the photo that stayed. A third identical one takes its place. */
    @Test
    fun anotherCopyTakesTheLostPlace() {
        // The scan that the last restore started. Until its end ReKeep would first tell that something is missing.
        awaitIndex(NAMES)
        mark("photo-1.png")
        openBin()
        tap(R.string.bin_move)
        answer(agree = true)
        await { step == TrashStep.Moved(1, 0) }
        awaitIndex(NAMES - "photo-1.png")
        val names = named()
        fun copy() = names[trash.state.value.inBin.single().copy?.id]
        val lost = requireNotNull(copy())
        @Suppress("DEPRECATION")
        val folder = File(Environment.getExternalStorageDirectory(), "Pictures/ReKeepFixture").path
        instrumentation.uiAutomation.executeShellCommand("cp $folder/alone.png $folder/$lost").use { result ->
            ParcelFileDescriptor.AutoCloseInputStream(result).use { it.readBytes() }
        }
        val scanned = CountDownLatch(1)
        MediaScannerConnection.scanFile(compose.activity, arrayOf("$folder/$lost"), null) { _, _ -> scanned.countDown() }
        assertTrue(scanned.await(60, TimeUnit.SECONDS))
        assertEquals(files()["alone.png"], files()[lost])
        compose.activityRule.scenario.recreate()
        await { copy() != lost && trash.state.value.atRisk.isEmpty() }
        assertEquals((PHOTOS - "photo-1.png" - lost).single(), copy())
        // Now this one is the last.
        mark((PHOTOS - "photo-1.png" - lost).single())
        openBin()
        tap(R.string.bin_move)
        await { step is TrashStep.Checked }
        assertEquals(listOf(StayReason.COPY_IN_BIN), (step as TrashStep.Checked).marks.staying.map { it.second })
        unmark()
    }

    private fun scan() {
        val scans = ScanCoordinator(compose.activity)
        scans.startOrResume()
        await { runBlocking { scans.observe().first() }.status == ScanStatus.COMPLETE }
    }

    /** The scan that ReKeep starts by itself after a move. */
    private fun awaitIndex(names: Set<String>) {
        val ids = named().filterValues { it in names }.keys
        await { index().mapTo(mutableSetOf()) { it.id } == ids }
        await { runBlocking { ScanCoordinator(compose.activity).observe().first() }.status == ScanStatus.COMPLETE }
    }

    private fun index(): List<IndexedMedia> = runBlocking {
        IndexScanWorker.running.withLock {
            val database = ReKeepIndexDatabase.open(compose.activity)
            try {
                MediaStore.getExternalVolumeNames(compose.activity).flatMap { volume ->
                    MediaKind.entries.flatMap { database.indexDao().collection(volume, it) }
                }
            } finally {
                database.close()
            }
        }
    }

    /** The groups of identical files, by name. */
    private fun search(): Set<Set<String>> {
        compose.runOnUiThread {
            trash.close()
            model.session.open(ReviewCategory.DUPLICATES)
            model.session.searchAgain()
        }
        await { model.session.state.value.result !is ReviewResult.Working }
        val names = named()
        return (model.session.state.value.result as ReviewResult.Ready).groups
            .mapTo(mutableSetOf()) { group -> group.mapTo(mutableSetOf()) { names.getValue(it.id) } }
    }

    private fun mark(vararg names: String) {
        search()
        val ids = named().filterValues { it in names }.keys
        val items = index().filter { it.id in ids }
        assertEquals(names.size, items.size)
        compose.runOnUiThread { items.forEach { model.session.choose(it, Choice.BIN) } }
        assertEquals(names.size, marked())
    }

    private fun unmark() = compose.runOnUiThread {
        model.session.state.value.choices.marked().forEach { model.session.choose(it, null) }
    }

    private fun marked() = model.session.state.value.choices.marked().size

    private fun openBin() {
        compose.runOnUiThread { trash.open() }
        compose.waitForIdle()
    }

    private fun text(@StringRes id: Int) = hasText(compose.activity.getString(id))

    private fun find(@StringRes id: Int) {
        compose.waitForIdle()
        compose.onNodeWithTag(BIN_TAG).performScrollToNode(text(id))
        compose.onNode(text(id)).performScrollTo().assertIsDisplayed()
    }

    private fun tap(@StringRes id: Int) {
        find(id)
        compose.onNode(text(id)).performClick()
    }

    /** Presses a button of the system dialog, which belongs to another app. */
    private fun answer(agree: Boolean) =
        await { press(if (agree) "android:id/button1" else "android:id/button2") }

    private fun press(id: String): Boolean {
        val windows = instrumentation.uiAutomation.windows.mapNotNull { it.root }
        val button = windows.filter { it.packageName != compose.activity.packageName }.firstNotNullOfOrNull { root ->
            if (':' in id) root.findAccessibilityNodeInfosByViewId(id).firstOrNull() else root.named(id)
        }
        return button?.isEnabled == true && button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    /** The package of the permission dialog changes with the version. */
    private fun AccessibilityNodeInfo.named(name: String): AccessibilityNodeInfo? =
        if (viewIdResourceName?.endsWith(":id/$name") == true) this
        else (0 until childCount).firstNotNullOfOrNull { getChild(it)?.named(name) }

    private fun await(condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + TIMEOUT
        while (!condition()) {
            if (SystemClock.elapsedRealtime() >= end) {
                throw AssertionError("Still ${trash.state.value} ${model.session.state.value.result}\n${working()}")
            }
            SystemClock.sleep(100)
        }
    }

    /** Where the app is waiting, to tell a slow device from a file that Android never finishes to read. */
    private fun working() = Thread.getAllStackTraces().entries
        .filter { (_, stack) -> stack.any { it.className.startsWith("it.rekeep.app") } }
        .joinToString("\n") { (thread, stack) -> "${thread.name} ${thread.state}\n  " + stack.take(25).joinToString("\n  ") }

    private fun named(): Map<Long, String> = listOf(
        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
    ).flatMap { uri ->
        val columns = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME)
        requireNotNull(resolver.query(uri, columns, null, null, null)).use { row ->
            buildList { while (row.moveToNext()) add(row.getLong(0) to row.getString(1)) }
        }
    }.toMap()

    /** What the gallery shows, with the whole content when the app can read it. */
    private fun files(): Map<String, Int> = named().map { (id, name) ->
        val collection = if (name.endsWith(".mp4")) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val item = ContentUris.withAppendedId(collection, id)
        val whole = MediaPermissions.readsLocation(compose.activity) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        val uri = if (whole) MediaStore.setRequireOriginal(item) else item
        name to requireNotNull(resolver.openInputStream(uri)).use { it.readBytes().contentHashCode() }
    }.toMap()

    private companion object {
        const val TIMEOUT = 60_000L
        val PHOTOS = setOf("photo-1.png", "photo-2.png", "photo-3.png")
        val VIDEOS = setOf("video-1.mp4", "video-2.mp4")
        val LOCATED = setOf("located-a1.jpg", "located-a2.jpg", "located-b1.jpg")
        val NAMES = PHOTOS + VIDEOS + LOCATED + "alone.png"
    }
}
