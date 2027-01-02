package it.rekeep.app.video

import android.app.ActivityManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.index.MediaKind
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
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
    private val tools = AndroidExportTools(context, { Uri.fromFile(file) })
    private lateinit var before: ByteArray

    /** Of each second of the original. Empty when this device cannot show them. */
    private var colours = listOf(Color.RED, Color.GREEN, Color.BLUE, Color.WHITE)
    private lateinit var info: VideoInfo
    private lateinit var exports: VideoExports
    private lateinit var gallery: Set<Uri>

    @Before
    fun prepareTheSyntheticVideo() {
        val permissions = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(android.Manifest.permission.READ_MEDIA_VIDEO)
            else add(android.Manifest.permission.READ_EXTERNAL_STORAGE)
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) add(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        // UiAutomation has its own method only since Android 9. Reading the answer waits for the end of the command.
        for (permission in permissions) ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand("pm grant ${context.packageName} $permission"),
        ).use { it.readBytes() }
        permissions.forEach { assertEquals(it, PackageManager.PERMISSION_GRANTED, context.checkSelfPermission(it)) }
        // Left by a test that only publishes: it must not look like the file of a new export.
        unfinished.delete()
        use("synthetic-turned.mp4")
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
        unfinished.delete()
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

    /** Neither the preview nor the new video may show again what another app took away. */
    @Test
    fun aVideoWithAHiddenPartCannotBeChanged() {
        for (part in listOf("start", "start-long", "start-still", "start-hevc", "start-late", "middle", "cover-middle", "end", "late-end")) {
            before = instrumentation.context.assets.open("synthetic-hidden-$part.mp4").readBytes()
            val original = addToTheGallery()
            assertEquals(part, VideoReading.Hidden, runBlocking { AndroidVideoSource(context).read(indexed(original)) })
            assertArrayEquals(before, context.contentResolver.openInputStream(original)!!.use { it.readBytes() })
            context.contentResolver.delete(original, null, null)
        }
    }

    /** Also when the images or the sound begin late, or the images are not in order. */
    @Test
    fun anOrdinaryVideoHidesNothing() {
        val ordinary = instrumentation.context.assets.list("")!!.filter {
            it.startsWith("synthetic-") && !it.startsWith("synthetic-hidden-") && !it.endsWith(".ts")
        }
        assertTrue("$ordinary", ordinary.size >= 14)
        for (asset in ordinary) {
            file.writeBytes(instrumentation.context.assets.open(asset).readBytes())
            // Dolby Vision or another format can be unknown to a device.
            read(file)?.let { assertFalse("$asset $it", it.hidesImages) }
        }
        use("synthetic-b-frames.mp4")
        assertTrue("$info", info.copiesImages)
        colours = emptyList()
        export(Trim(0, 2_000), Quality.ORIGINAL)
    }

    /** As a recorder that receives the first image late. Android writes it in another way than the other programs. */
    @Test
    fun imagesThatBeginLateAreNotAHiddenPart() {
        val source = File(context.cacheDir, "synthetic-source.mp4")
        try {
            source.writeBytes(before)
            for (wait in listOf(400_000L, 700_000L, 1_500_000L)) {
                file.delete()
                copyWithLateImages(source, wait)
                before = file.readBytes()
                info = requireNotNull(read(file))
                assertFalse("$wait $info", info.hidesImages)
            }
            colours = emptyList()
            export(Trim(0, 4_000), Quality.ORIGINAL)
        } finally {
            source.delete()
        }
    }

    private fun copyWithLateImages(source: File, waitUs: Long) {
        val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(source.path)
            val formats = (0 until extractor.trackCount).map(extractor::getTrackFormat)
            val tracks = formats.map(muxer::addTrack)
            muxer.start()
            formats.indices.forEach(extractor::selectTrack)
            val buffer = ByteBuffer.allocate(1 shl 20)
            while (true) {
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                val track = extractor.sampleTrackIndex
                val late = if (formats[track].getString(MediaFormat.KEY_MIME)!!.startsWith("video/")) waitUs else 0
                val key = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                muxer.writeSampleData(tracks[track], buffer, MediaCodec.BufferInfo().apply { set(0, size, extractor.sampleTime + late, key) })
                extractor.advance()
            }
            muxer.stop()
        } finally {
            extractor.release()
            muxer.release()
        }
    }

    /** Emulators cannot decode these images, and giving up the sound would not help. */
    @Test
    fun theSoundIsNotBlamedForTheImages() {
        use("synthetic-mpeg2.mp4")
        colours = List(4) { Color.RED }
        assertTrue("$info", info.hasAudio)
        runOnMain { exports.start(ExportRequest(video, info, Trim(1_000, 3_000), Quality.ORIGINAL)) }
        val state = outcome()
        if (state !is ExportState.Done) assertEquals(ExportState.Failed(ExportProblem.UNSUPPORTED), state)
    }

    private fun use(asset: String) {
        before = instrumentation.context.assets.open(asset).readBytes()
        file.writeBytes(before)
        info = requireNotNull(read(file))
    }

    /** The encoder of this old format stops at 176 × 144. */
    @Test
    fun anOldFormatKeepsItsSize() {
        use("synthetic-mpeg4.mp4")
        assertTrue("$info", info.copiesImages)
        val new = export(Trim(1_000, 4_000), Quality.ORIGINAL)
        assertEquals("$new", 704 to 576, new.info.width to new.info.height)
        assertEquals(listOf(Color.GREEN, Color.WHITE), listOf(500L, 2_500L).map(new::colour))
    }

    /** A new file cannot have these images, so they are encoded again even when only the end leaves. */
    @Test
    fun aWebVideoKeepsItsSize() {
        use("synthetic-vp9.webm")
        assertFalse("$info", info.copiesImages)
        val new = export(Trim(0, 2_000), Quality.ORIGINAL)
        assertEquals("$new", 1280 to 720, new.info.width to new.info.height)
        assertEquals(MediaFormat.MIMETYPE_VIDEO_AVC, new.info.format)
        assertEquals(listOf(Color.RED, Color.GREEN), listOf(500L, 1_500L).map(new::colour))
    }

    @Test
    fun aPartAfterTheSoundIsSaved() {
        use("synthetic-short-sound.mp4")
        assertTrue("$info", info.hasAudio)
        val silent = exportWithoutSound(Trim(2_000, 4_000))
        assertFalse("$silent", silent.info.hasAudio)
        assertEquals(listOf(Color.BLUE, Color.WHITE), listOf(500L, 1_500L).map(silent::colour))
        context.contentResolver.delete(silent.uri, null, null)
        assertTrue(export(Trim(1_000, 3_000), Quality.ORIGINAL).info.hasAudio)
    }

    /** Android up to version 10 says that this sound begins at once. */
    @Test
    fun aSoundThatBeginsLateIsKept() {
        use("synthetic-late-sound.mp4")
        val new = export(Trim(2_500, 4_000), Quality.ORIGINAL)
        assertTrue("$new", new.info.hasAudio)
        context.contentResolver.delete(new.uri, null, null)
        assertFalse(exportWithoutSound(Trim(0, 1_500)).info.hasAudio)
    }

    /** Sound up to 1 s and from 2.2 to 2.9 s. */
    @Test
    fun aSoundWithAPauseIsKept() {
        use("synthetic-broken-sound.mkv")
        for ((part, sound) in listOf(Trim(0, 3_000) to true, Trim(1_100, 2_100) to false, Trim(2_000, 4_000) to true)) {
            val new = if (sound) export(part, Quality.ORIGINAL) else exportWithoutSound(part)
            assertEquals("$part $new", sound, new.info.hasAudio)
            context.contentResolver.delete(new.uri, null, null)
        }
    }

    /** Which sounds a device can read is up to its maker. The user has to know when one is lost, and can go on without. */
    @Test
    fun aSoundThatCannotBeReadIsNotLostInSilence() {
        for (asset in listOf("synthetic-ac3.mp4", "synthetic-ac3.mkv", "synthetic-pcm24.mov")) {
            use(asset)
            colours = List(4) { Color.RED }
            assertTrue("$asset $info", info.hasAudio || info.hasUnknownAudio)
            val request = ExportRequest(video, info, Trim(0, 2_000), Quality.ORIGINAL)
            runOnMain { exports.start(request) }
            val state = outcome()
            if (state is ExportState.Done) {
                val new = New((videos() - gallery).single())
                assertTrue(asset, new.info.hasAudio)
                assertImages(new, request.trim)
            } else {
                assertEquals("$asset $state", request.copy(withSound = false), (state as ExportState.Failed).silent)
                assertNothingNew()
                assertFalse(asset, export(state.silent!!).info.hasAudio)
            }
            (videos() - gallery).forEach { context.contentResolver.delete(it, null, null) }
        }
    }

    /** A copied part of it can have no visible images. The name does not matter. */
    @Test
    fun aTelevisionRecordingCannotBeChanged() {
        before = instrumentation.context.assets.open("synthetic-stream.ts").readBytes()
        for (name in listOf("synthetic-original.ts", "synthetic-original.mp4")) {
            val original = addToTheGallery(name)
            assertEquals(name, VideoReading.Stream, runBlocking { AndroidVideoSource(context).read(indexed(original)) })
            assertArrayEquals(before, context.contentResolver.openInputStream(original)!!.use { it.readBytes() })
            context.contentResolver.delete(original, null, null)
        }
    }

    /** These images are copied, not encoded, so this does not depend on the encoders of the device. */
    @Test
    fun dolbyVisionIsCopied() {
        use("synthetic-dolby-vision.mp4")
        assertTrue("$info", info.copiesImages)
        // Emulators do not decode 10-bit images, so the data are compared.
        colours = emptyList()
        val new = export(Trim(0, 2_000), Quality.ORIGINAL)
        val original = images { it.setDataSource(file.path) }
        val copied = images { it.setDataSource(context, new.uri, null) }
        assertArrayEquals("The decoder would not start", original.first(), copied.first())
        assertEquals(21, copied.size)
        for (index in copied.indices) assertArrayEquals("$index", original[index], copied[index])
        assertEquals("$new", MediaFormat.MIMETYPE_VIDEO_HEVC, new.info.format)
        assertEquals("$new", 320 to 240, new.info.width to new.info.height)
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
    fun cancellingRemovesWhatIsAlreadyWritten() {
        runOnMain { exports.start(ExportRequest(video, info, Trim(1_000, 4_000), Quality.ORIGINAL)) }
        val end = SystemClock.uptimeMillis() + TIMEOUT
        while (!unfinished.exists() && SystemClock.uptimeMillis() < end) SystemClock.sleep(2)
        assertTrue("Nothing written", unfinished.exists())
        runOnMain { exports.cancel() }
        assertEquals(ExportState.Idle, outcome())
        assertNothingNew()
    }

    /** Looks at the gallery while the real copy goes on, then gives up when all the data are written. */
    @Test
    fun theLastCopyIsHiddenAndCanBeCancelled() {
        unfinished.writeBytes(before)
        var asked = 0
        val failure = runCatching {
            runBlocking {
                tools.publish {
                    assertEquals("Visible before the end", gallery, visible())
                    asked++ == 0
                }
            }
        }.exceptionOrNull()
        assertTrue("$failure", failure is CancellationException)
        assertEquals(2, asked)
        runBlocking { tools.cleanUp() }
        assertNothingNew()

        // The same copy, when nobody cancels it.
        unfinished.writeBytes(before)
        runBlocking { tools.publish { true } }
        val new = (videos() - gallery).single()
        assertArrayEquals(before, context.contentResolver.openInputStream(new)!!.use { it.readBytes() })
    }

    @Test
    fun aNameThatIsTakenIsNotReplaced() {
        val sameName = AndroidExportTools(context, { Uri.fromFile(file) }, { "ReKeep_synthetic" })
        val taken = ByteArray(1_000) { it.toByte() }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            unfinished.writeBytes(before)
            runBlocking { sameName.publish { true } }
            val first = (videos() - gallery).single()
            unfinished.writeBytes(before + taken)
            runBlocking { sameName.publish { true } }
            val second = (videos() - gallery - first).single()
            assertArrayEquals(before, context.contentResolver.openInputStream(first)!!.use { it.readBytes() })
            assertArrayEquals(before + taken, context.contentResolver.openInputStream(second)!!.use { it.readBytes() })
            return
        }
        @Suppress("DEPRECATION")
        val folder = File(Environment.getExternalStorageDirectory(), AndroidExportTools.FOLDER).apply { mkdirs() }
        val others = listOf("ReKeep_synthetic.mp4", "ReKeep_synthetic (1).mp4").map { File(folder, it) }
        try {
            others.forEach { it.writeBytes(taken) }
            unfinished.writeBytes(before)
            runBlocking { sameName.publish { true } }
            others.forEach { assertArrayEquals("$it", taken, it.readBytes()) }
            assertArrayEquals(before, File(folder, "ReKeep_synthetic (2).mp4").readBytes())
            assertEquals(1, (videos() - gallery).size)
        } finally {
            others.forEach { it.delete() }
        }
    }

    @Test
    fun aFileThatIsNotAVideoFailsCleanly() {
        file.writeBytes(ByteArray(5_000))
        runOnMain { exports.start(ExportRequest(video, info, Trim(0, 2_000), Quality.ORIGINAL)) }
        assertEquals(ExportProblem.UNSUPPORTED, (outcome() as ExportState.Failed).problem)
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
        SystemClock.sleep(12_000)
        runOnMain { Exports.of(context).dismiss(); activity.finish() }
    }

    /** As the user does it: a video of the gallery, the service, and a new video next to the original. */
    @Test
    fun savesAVideoOfTheGallery() {
        val resolver = context.contentResolver
        val original = addToTheGallery()
        val media = indexed(original)
        val reading = runBlocking { AndroidVideoSource(context).read(media) }
        assertTrue("$reading", reading is VideoReading.Found)

        val activity = instrumentation.startActivitySync(
            Intent(context, it.rekeep.app.MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        val shared = Exports.of(context)
        var foreground = false
        runOnMain { Exports.start(activity, ExportRequest(media, (reading as VideoReading.Found).info, Trim(1_000, 4_000), Quality.ORIGINAL)) }
        val end = SystemClock.uptimeMillis() + TIMEOUT
        while (shared.state.value is ExportState.Running && SystemClock.uptimeMillis() < end) {
            @Suppress("DEPRECATION")
            val services = context.getSystemService(ActivityManager::class.java).getRunningServices(10)
            foreground = foreground || services.any { it.service.className == VideoExportService::class.java.name && it.foreground }
            SystemClock.sleep(20)
        }
        assertTrue("${shared.state.value}", shared.state.value is ExportState.Done)
        assertTrue("Never in the foreground", foreground)
        val new = New((videos() - gallery).single { ContentUris.parseId(it) != ContentUris.parseId(original) })
        assertTrue("$new", abs(new.info.durationMs - 3_000) < 300)
        assertImages(new, Trim(1_000, 4_000))
        assertArrayEquals(before, resolver.openInputStream(original)!!.use { it.readBytes() })
        runOnMain { shared.dismiss(); activity.finish() }
    }

    /** Until Android 9 the unfinished video is a file that the gallery does not show. */
    @Test
    fun anUnfinishedHiddenFileIsCleanedUp() {
        assumeTrue(Build.VERSION.SDK_INT <= Build.VERSION_CODES.P)
        val finished = export(Trim(0, 2_000), Quality.ORIGINAL).uri
        @Suppress("DEPRECATION")
        val left = File(Environment.getExternalStorageDirectory(), "${AndroidExportTools.FOLDER}/.rekeep-export.tmp")
        left.writeBytes(before)

        runBlocking { tools.cleanUp() }
        assertFalse(left.exists())
        assertTrue(finished in videos())
        requireNotNull(context.contentResolver.openInputStream(finished)).close()
    }

    /** A video of the gallery that is not one of ReKeep's results. */
    private fun addToTheGallery(name: String = "synthetic-original.mp4"): Uri {
        val type = if (name.endsWith(".ts")) "video/mp2ts" else "video/mp4"
        val resolver = context.contentResolver
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            @Suppress("DEPRECATION")
            val movie = File(Environment.getExternalStorageDirectory(), "Movies/$name")
            movie.writeBytes(before)
            val added = LinkedBlockingQueue<Uri>()
            MediaScannerConnection.scanFile(context, arrayOf(movie.path), arrayOf(type)) { _, uri -> added.put(uri) }
            val id = ContentUris.parseId(requireNotNull(added.poll(TIMEOUT, TimeUnit.MILLISECONDS)))
            return ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
        }
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val original = requireNotNull(resolver.insert(collection, ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, type)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }))
        resolver.openOutputStream(original)!!.use { it.write(before) }
        resolver.update(original, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
        return original
    }

    private fun indexed(video: Uri): IndexedMedia {
        val modified = context.contentResolver.query(video, arrayOf(MediaStore.Video.Media.DATE_MODIFIED), null, null, null)!!
            .use { it.moveToFirst(); it.getLong(0) }
        return IndexedMedia(VOLUME, ContentUris.parseId(video), MediaKind.VIDEO, before.size.toLong(), modified, 1, "")
    }

    /** First it has to say that there is no sound, and save nothing. */
    private fun exportWithoutSound(trim: Trim): New {
        val request = ExportRequest(video, info, trim, Quality.ORIGINAL)
        runOnMain { exports.start(request) }
        val silent = request.copy(withSound = false)
        assertEquals(ExportState.Failed(ExportProblem.NO_SOUND, silent), outcome())
        assertNothingNew()
        return export(silent)
    }

    private fun export(trim: Trim, quality: Quality) = export(ExportRequest(video, info, trim, quality))

    private fun export(request: ExportRequest): New {
        runOnMain { exports.start(request) }
        val state = outcome()
        assertTrue("$state", state is ExportState.Done)
        assertArrayEquals("The original changed", before, file.readBytes())
        assertFalse(unfinished.exists())
        return New((videos() - gallery).single()).also { assertImages(it, request.trim) }
    }

    /** What the decoder needs to start, and then each image as it is in the file. */
    private fun images(open: (MediaExtractor) -> Unit): List<ByteArray> {
        val extractor = MediaExtractor()
        try {
            open(extractor)
            val track = (0 until extractor.trackCount).first {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("video/")
            }
            extractor.selectTrack(track)
            val start = requireNotNull(extractor.getTrackFormat(track).getByteBuffer("csd-0"))
            val found = mutableListOf(ByteArray(start.remaining()).also(start::get))
            val buffer = ByteBuffer.allocate(1 shl 20)
            while (true) {
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) return found
                found += ByteArray(size).also { buffer.position(0); buffer.get(it) }
                extractor.advance()
            }
        } finally {
            extractor.release()
        }
    }

    /** In the middle of each second of the original. Right sizes and sounds do not tell that the images can be seen. */
    private fun assertImages(new: New, trim: Trim) {
        if (colours.isEmpty()) return
        val moments = (0..3).filter { it * 1_000L + 500 in trim.startMs + 100..trim.endMs - 100 }
        assertTrue("$trim", moments.isNotEmpty())
        assertEquals("$new", moments.map(colours::get), moments.map { new.colour(it * 1_000L + 500 - trim.startMs) })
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
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { context.videoInfo(it.fileDescriptor, file.length()) }

    /** ReKeep needs no permission to see its own files from Android 10. */
    private fun videos(): Set<Uri> {
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            val folder = File(Environment.getExternalStorageDirectory(), AndroidExportTools.FOLDER)
            assertNull(folder.list()?.firstOrNull { it.startsWith(".") })
        }
        return visible()
    }

    private fun visible(): Set<Uri> {
        val collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        return requireNotNull(
            context.contentResolver.query(collection, arrayOf(MediaStore.Video.Media._ID), null, null, null),
        ).use { rows -> buildSet { while (rows.moveToNext()) add(ContentUris.withAppendedId(collection, rows.getLong(0))) } }
    }

    private inner class New(val uri: Uri) {
        val info = requireNotNull(context.contentResolver.openFileDescriptor(uri, "r")!!.use {
            context.videoInfo(it.fileDescriptor, it.statSize)
        })

        /** Of the upper half, which would be elsewhere without the rotation. */
        fun colour(atMs: Long): Int {
            val seen = if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.O_MR1) decoded(atMs) else shown(atMs)
            return listOf(Color.RED, Color.GREEN, Color.BLUE, Color.WHITE, Color.BLACK).firstOrNull { near(it, seen) } ?: seen
        }

        private fun shown(atMs: Long): Int {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                val image = requireNotNull(retriever.getFrameAtTime(atMs * 1_000, MediaMetadataRetriever.OPTION_CLOSEST))
                return image.getPixel(image.width / 4, image.height / 4)
            } finally {
                retriever.release()
            }
        }

        /** Android 8 gives up on an image that is far from a key frame, so every image is decoded here. */
        private fun decoded(atMs: Long): Int {
            val extractor = MediaExtractor()
            var decoder: MediaCodec? = null
            try {
                extractor.setDataSource(context, uri, null)
                val track = (0 until extractor.trackCount).first {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("video/")
                }
                extractor.selectTrack(track)
                val format = extractor.getTrackFormat(track)
                format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!).also { decoder = it }
                codec.configure(format, null, null, 0)
                codec.start()
                var read = false
                val output = MediaCodec.BufferInfo()
                val end = SystemClock.uptimeMillis() + TIMEOUT
                while (SystemClock.uptimeMillis() < end) {
                    val input = if (read) -1 else codec.dequeueInputBuffer(10_000)
                    if (input >= 0) {
                        val size = extractor.readSampleData(codec.getInputBuffer(input)!!, 0)
                        read = size < 0
                        if (read) codec.queueInputBuffer(input, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        else codec.queueInputBuffer(input, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                    val done = codec.dequeueOutputBuffer(output, 10_000)
                    if (done < 0) continue
                    if (output.size > 0 && output.presentationTimeUs >= atMs * 1_000) return pixel(codec.getOutputImage(done)!!)
                    check(output.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM == 0) { "No image at $atMs ms in $this" }
                    codec.releaseOutputBuffer(done, false)
                }
                error("Too slow at $atMs ms in $this")
            } finally {
                decoder?.release()
                extractor.release()
            }
        }

        /** The same point as [shown]: the decoder does not turn the image. */
        private fun pixel(image: Image): Int {
            val (wide, high) = image.cropRect.width() to image.cropRect.height()
            val (x, y) = when (info.rotation) {
                0 -> wide / 4 to high / 4
                90 -> wide / 4 to high * 3 / 4
                270 -> wide * 3 / 4 to high / 4
                else -> wide * 3 / 4 to high * 3 / 4
            }
            val (light, blue, red) = image.planes.mapIndexed { index, plane ->
                val scale = if (index == 0) 1 else 2
                val at = (image.cropRect.top + y) / scale * plane.rowStride + (image.cropRect.left + x) / scale * plane.pixelStride
                plane.buffer.get(at).toInt() and 0xff
            }
            val base = 1.164 * (light - 16)
            fun part(value: Double) = value.toInt().coerceIn(0, 255)
            return Color.rgb(
                part(base + 1.596 * (red - 128)),
                part(base - 0.392 * (blue - 128) - 0.813 * (red - 128)),
                part(base + 2.017 * (blue - 128)),
            )
        }

        override fun toString() = "$uri $info"
    }

    private fun near(one: Int, other: Int) = listOf<(Int) -> Int>(Color::red, Color::green, Color::blue)
        .all { part -> abs(part(one) - part(other)) < 90 }

    private companion object {
        const val TIMEOUT = 90_000L

        /** As the index names it: before Android 10 there is only one. */
        val VOLUME = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) MediaStore.VOLUME_EXTERNAL_PRIMARY else "external"
    }
}
