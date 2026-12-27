package it.rekeep.app.video

import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.index.MediaKind
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** The real encoder and the real gallery, on the synthetic video of [VideoScreenTest]. Deletes only what it creates. */
@RunWith(AndroidJUnit4::class)
class VideoExportDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val video = IndexedMedia("card", 7, MediaKind.VIDEO, 16_773, 5, 1, "")
    private val file = File(context.cacheDir, "synthetic-original.mp4")
    private val unfinished = File(context.cacheDir, "video-export.mp4")
    private val tools = AndroidExportTools(context) { Uri.fromFile(file) }
    private lateinit var before: ByteArray
    private lateinit var info: VideoInfo
    private lateinit var exports: VideoExports
    private lateinit var gallery: Set<Uri>

    @Before
    fun prepareTheSyntheticVideo() {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            instrumentation.uiAutomation.grantRuntimePermission(
                context.packageName, android.Manifest.permission.WRITE_EXTERNAL_STORAGE,
            )
        }
        before = instrumentation.context.assets.open("synthetic-turned.mp4").readBytes()
        file.writeBytes(before)
        info = requireNotNull(read(file))
        gallery = videos()
        instrumentation.runOnMainSync {
            exports = VideoExports(
                CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
                { if (file.exists()) VideoReading.Found(info) else VideoReading.Gone }, tools, {},
            )
        }
    }

    @After
    fun deleteOnlyTheNewVideos() {
        (videos() - gallery).forEach { context.contentResolver.delete(it, null, null) }
        file.delete()
    }

    @Test
    fun cutsBetweenTwoMoments() {
        val new = export(Trim(1_500, 3_500), Quality.ORIGINAL)
        assertTrue("$new", abs(new.info.durationMs - 2_000) < 300)
        assertEquals(240 to 320, new.info.width to new.info.height)
        assertTrue(new.info.hasAudio)
        // Green for half a second, then blue, then white.
        assertEquals(listOf(Color.GREEN, Color.BLUE, Color.WHITE), listOf(200L, 1_000L, 1_800L).map(new::colour))
    }

    @Test
    fun cuttingOnlyTheEndKeepsTheSameImages() {
        val new = export(Trim(0, 2_000), Quality.ORIGINAL)
        assertTrue("$new", abs(new.info.durationMs - 2_000) < 300)
        assertEquals(240 to 320, new.info.width to new.info.height)
        assertEquals(listOf(Color.RED, Color.GREEN), listOf(500L, 1_500L).map(new::colour))
    }

    /** The synthetic video is small, so the smaller size is asked as if it were another quality. */
    @Test
    fun aLowerQualityHasFewerPixels() {
        info = info.copy(width = 960, height = 1280)
        val request = ExportRequest(video, info, info.whole, Quality.SD)
        runOnMain { exports.start(request) }
        val state = outcome()
        assertTrue("$state", state is ExportState.Done)
        val new = New((videos() - gallery).single())
        assertEquals(480 to 640, new.info.width to new.info.height)
        assertEquals(listOf(Color.RED, Color.WHITE), listOf(500L, 3_500L).map(new::colour))
    }

    @Test
    fun cancellingLeavesNothing() {
        runOnMain { exports.start(ExportRequest(video, info, Trim(1_000, 4_000), Quality.ORIGINAL)) }
        runOnMain { exports.cancel() }
        assertEquals(ExportState.Idle, outcome())
        assertNothingNew()
        assertArrayEquals(before, file.readBytes())
    }

    @Test
    fun aFileThatIsNotAVideoFailsCleanly() {
        file.writeBytes(ByteArray(5_000))
        runOnMain { exports.start(ExportRequest(video, info, Trim(0, 2_000), Quality.ORIGINAL)) }
        assertEquals(ExportState.Failed(ExportProblem.UNSUPPORTED), outcome())
        assertNothingNew()
    }

    /** As if the process had ended during the last copy. Only the unfinished file of ReKeep leaves. */
    @Test
    fun onlyTheUnfinishedVideoIsCleanedUp() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        val finished = export(Trim(0, 2_000), Quality.ORIGINAL).uri
        val resolver = context.contentResolver
        val left = requireNotNull(resolver.insert(
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, "ReKeep_unfinished.mp4")
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, AndroidExportTools.FOLDER)
                put(MediaStore.Video.Media.IS_PENDING, 1)
            },
        ))
        resolver.openOutputStream(left)!!.use { it.write(before) }
        unfinished.writeBytes(before)
        assertFalse("An unfinished video is visible", left in videos())

        runBlocking { tools.cleanUp() }
        assertFalse(unfinished.exists())
        assertTrue(runCatching { resolver.openInputStream(left)!!.close() }.isFailure)
        assertTrue(finished in videos())
        requireNotNull(resolver.openInputStream(finished)).close()
    }

    /** The service, its permissions and its notification. The video does not exist, so the export ends at once. */
    @Test
    fun theServiceStartsAndStops() {
        val activity = instrumentation.startActivitySync(
            Intent(context, it.rekeep.app.MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        runOnMain { Exports.start(activity, ExportRequest(video, info, Trim(0, 2_000), Quality.ORIGINAL)) }
        val state = runBlocking {
            withTimeout(TIMEOUT) { Exports.of(context).state.first { it !is ExportState.Running } }
        }
        assertEquals(ExportState.Failed(ExportProblem.SOURCE_CHANGED), state)
        instrumentation.waitForIdleSync()
        // A service that does not come to the foreground in time ends the process.
        Thread.sleep(12_000)
        runOnMain { Exports.of(context).dismiss(); activity.finish() }
    }

    private fun export(trim: Trim, quality: Quality): New {
        runOnMain { exports.start(ExportRequest(video, info, trim, quality)) }
        val state = outcome()
        assertTrue("$state", state is ExportState.Done)
        assertArrayEquals("The original changed", before, file.readBytes())
        assertFalse(unfinished.exists())
        return New((videos() - gallery).single())
    }

    private fun assertNothingNew() {
        assertEquals(gallery, videos())
        assertFalse(unfinished.exists())
    }

    private fun outcome() = runBlocking {
        withTimeout(TIMEOUT) { exports.state.first { it !is ExportState.Running } }
    }

    private fun runOnMain(action: () -> Unit) = instrumentation.runOnMainSync(action)

    private fun read(file: File) =
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { videoInfo(it.fileDescriptor, file.length()) }

    /** ReKeep needs no permission to see its own files from Android 10. */
    private fun videos(): Set<Uri> {
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            val folder = File(Environment.getExternalStorageDirectory(), AndroidExportTools.FOLDER)
            assertNull(folder.list()?.firstOrNull { it.startsWith(".") })
        }
        val collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        return requireNotNull(
            context.contentResolver.query(collection, arrayOf(MediaStore.Video.Media._ID), null, null, null),
        ).use { rows -> buildSet { while (rows.moveToNext()) add(ContentUris.withAppendedId(collection, rows.getLong(0))) } }
    }

    private inner class New(val uri: Uri) {
        val info = requireNotNull(context.contentResolver.openFileDescriptor(uri, "r")!!.use {
            videoInfo(it.fileDescriptor, it.statSize)
        })

        /** Of the upper half, which would be elsewhere without the rotation. */
        fun colour(atMs: Long): Int {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                val image = requireNotNull(retriever.getFrameAtTime(atMs * 1_000, MediaMetadataRetriever.OPTION_CLOSEST))
                val seen = image.getPixel(image.width / 4, image.height / 4)
                return listOf(Color.RED, Color.GREEN, Color.BLUE, Color.WHITE, Color.BLACK)
                    .firstOrNull { near(it, seen) } ?: seen
            } finally {
                retriever.release()
            }
        }

        override fun toString() = "$uri $info"
    }

    private fun near(one: Int, other: Int) = listOf<(Int) -> Int>(Color::red, Color::green, Color::blue)
        .all { part -> abs(part(one) - part(other)) < 90 }

    private companion object {
        const val TIMEOUT = 90_000L
    }
}
