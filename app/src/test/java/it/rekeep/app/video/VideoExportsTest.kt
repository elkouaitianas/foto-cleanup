package it.rekeep.app.video

import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.index.MediaKind
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoExportsTest {
    private val video = IndexedMedia("card", 7, MediaKind.VIDEO, 130_000_000, 5, 1, "")
    private val info = VideoInfo(60_000, 1080, 1920, 130_000_000)
    private val request = ExportRequest(video, info, Trim(0, 30_000), Quality.HD)
    private var original: VideoReading = VideoReading.Found(info)
    private val tools = Tools()
    private var scans = 0
    private val exports = VideoExports(CoroutineScope(Dispatchers.Unconfined), { original }, tools) { scans++ }
    private val state get() = exports.state.value

    private val silent = request.copy(withSound = false)

    private fun assertFailed(problem: ExportProblem, offered: ExportRequest? = null) {
        assertEquals(ExportState.Failed(problem, offered), state)
        assertEquals(0, tools.published)
        assertEquals(0, scans)
        assertFalse("Unfinished file", tools.unfinished)
    }

    @Test
    fun savesANewVideoAndLooksAtTheGalleryAgain() {
        assertTrue(exports.start(request))
        assertEquals(ExportState.Done(11_000_000, request), state)
        assertEquals(1 to 1, tools.published to scans)
        assertFalse(tools.unfinished)
        exports.dismiss()
        assertEquals(ExportState.Idle, state)
    }

    @Test
    fun onlyTheUserCanGiveUpTheSound() {
        val good = tools.result!!
        // A new video that lost it, and one that could not be written with it.
        tools.result = good.copy(hasAudio = false)
        exports.start(request)
        assertFailed(ExportProblem.NO_SOUND, silent)
        tools.result = good
        tools.whileEncoding = { throw MuxingException(IOException()) }
        exports.start(request)
        assertFailed(ExportProblem.NO_SOUND, silent)
        // Without sound the reason is another one, and there is nothing else to give up.
        exports.start(silent)
        assertFailed(ExportProblem.NOT_SAVED)
        tools.whileEncoding = { throw UnsupportedVideoException(IOException()) }
        exports.start(silent)
        assertFailed(ExportProblem.UNSUPPORTED)
        tools.whileEncoding = {}
        tools.result = good.copy(hasAudio = false, width = 360, height = 640)
        exports.start(request)
        assertFailed(ExportProblem.WRONG_RESULT)
        tools.result = good.copy(hasAudio = false)
        exports.start(silent)
        assertEquals(1, tools.published)
    }

    @Test
    fun aVideoThatNeverHadSoundIsSaved() {
        tools.result = tools.result!!.copy(hasAudio = false)
        val mute = info.copy(hasAudio = false)
        original = VideoReading.Found(mute)
        exports.start(request.copy(info = mute))
        assertEquals(1, tools.published)
        // There is a sound, even if Android does not know it.
        val unknown = mute.copy(hasUnknownAudio = true)
        original = VideoReading.Found(unknown)
        exports.start(request.copy(info = unknown))
        assertEquals(ExportState.Failed(ExportProblem.NO_SOUND, silent.copy(info = unknown)), state)
        assertEquals(1, tools.published)
    }

    @Test
    fun givingUpTheSoundIsNotOfferedWhenTheReasonIsAnother() {
        tools.whileEncoding = { tools.free = 0; throw MuxingException(IOException()) }
        exports.start(request)
        assertFailed(ExportProblem.NO_SPACE)
        tools.free = Long.MAX_VALUE
        tools.whileEncoding = { original = VideoReading.Gone; throw MuxingException(IOException()) }
        exports.start(request)
        assertFailed(ExportProblem.SOURCE_CHANGED)
        original = VideoReading.Found(info)
        // The images cannot be decoded or encoded, or the encoder makes them smaller.
        tools.whileEncoding = { throw UnsupportedVideoException(IOException(), aboutImages = true) }
        exports.start(request)
        assertFailed(ExportProblem.UNSUPPORTED)
        tools.whileEncoding = {}
        val good = tools.result!!
        tools.result = good.copy(width = 360, height = 640)
        exports.start(request)
        assertFailed(ExportProblem.WRONG_RESULT)
        tools.whileEncoding = { original = VideoReading.Gone }
        tools.result = good.copy(hasAudio = false)
        exports.start(request)
        assertFailed(ExportProblem.SOURCE_CHANGED)
    }

    @Test
    fun showsTheProgressOfOneExportAtATime() {
        tools.wait = CompletableDeferred()
        exports.start(request)
        assertEquals(ExportState.Running(request), state)
        tools.progress(42)
        assertEquals(ExportState.Running(request, 42), state)
        assertFalse(exports.start(request.copy(quality = Quality.SD)))
        exports.dismiss()
        assertEquals(ExportState.Running(request, 42), state)
        tools.wait!!.complete(Unit)
        assertEquals(1, tools.published)
    }

    @Test
    fun cancellingLeavesNothing() {
        tools.wait = CompletableDeferred()
        exports.start(request)
        assertTrue(tools.unfinished)
        exports.cancel()
        assertEquals(ExportState.Idle, state)
        assertFalse(tools.unfinished)
        assertEquals(0 to 0, tools.published to scans)
        // Another one can start.
        tools.wait = null
        exports.start(request)
        assertEquals(1, tools.published)
    }

    @Test
    fun cancellingDuringTheLastCopyLeavesNothing() {
        tools.whilePublishing = exports::cancel
        exports.start(request)
        assertEquals(ExportState.Idle, state)
        assertEquals(0 to 0, tools.published to scans)
        assertFalse(tools.unfinished)
    }

    @Test
    fun aVisibleVideoIsToldAsSaved() {
        tools.afterPublishing = exports::cancel
        exports.start(request)
        assertEquals(ExportState.Done(11_000_000, request), state)
        assertEquals(1 to 1, tools.published to scans)
    }

    @Test
    fun androidCanStopIt() {
        tools.wait = CompletableDeferred()
        exports.start(request)
        exports.stop()
        assertFailed(ExportProblem.STOPPED)
    }

    @Test
    fun anOriginalThatChangesIsNotSaved() {
        original = VideoReading.Gone
        exports.start(request)
        assertFailed(ExportProblem.SOURCE_CHANGED)
        assertEquals(0, tools.encoded)

        // While it is read, whatever the encoder says.
        original = VideoReading.Found(info)
        tools.whileEncoding = { original = VideoReading.Gone }
        exports.start(request)
        assertFailed(ExportProblem.SOURCE_CHANGED)
        original = VideoReading.Found(info)
        tools.whileEncoding = { original = VideoReading.Gone; throw UnsupportedVideoException(IOException()) }
        exports.start(request)
        assertFailed(ExportProblem.SOURCE_CHANGED)
    }

    @Test
    fun theSpaceIsCheckedBeforeAndAfter() {
        // Twice about 11.7 MB, and something more.
        tools.free = 70_000_000
        exports.start(request)
        assertFailed(ExportProblem.NO_SPACE)
        assertEquals(0, tools.encoded)
        tools.free = 100_000_000
        tools.whileEncoding = { tools.free = 1_000; throw IOException() }
        exports.start(request)
        assertFailed(ExportProblem.NO_SPACE)
    }

    @Test
    fun aFailureIsTold() {
        tools.whileEncoding = { throw UnsupportedVideoException(IOException()) }
        exports.start(request)
        assertFailed(ExportProblem.UNSUPPORTED, silent)
        tools.whileEncoding = {}
        tools.whilePublishing = { throw IOException() }
        exports.start(request)
        assertFailed(ExportProblem.NOT_SAVED)
        tools.whilePublishing = {}
        val good = tools.result!!
        // Not a video, or not the one that was asked.
        for (wrong in listOf(null, good.copy(durationMs = 12_000))) {
            tools.result = wrong
            exports.start(request)
            assertFailed(ExportProblem.WRONG_RESULT, silent)
        }
    }

    @Test
    fun waitsForTheCleaningOfTheOneBefore() {
        val cleaning = CompletableDeferred<Unit>()
        tools.cleaning = cleaning
        exports.forgetUnfinished()
        assertTrue(exports.start(request))
        assertEquals(0, tools.encoded)
        cleaning.complete(Unit)
        assertEquals(1 to 1, tools.encoded to tools.published)
    }

    @Test
    fun theResultMustBeWhatWasAsked() {
        val good = tools.result!!
        assertTrue(request.isMetBy(good))
        assertTrue(request.isMetBy(good.copy(durationMs = 30_400, width = 718)))
        for (bad in listOf(
            good.copy(durationMs = 60_000), good.copy(durationMs = 12_000), good.copy(hasAudio = false),
            good.copy(width = 1280, height = 720), good.copy(width = 1080, height = 1920),
            // An encoder that does less than what the page says.
            good.copy(width = 360, height = 640), good.copy(width = 675, height = 1200),
        )) assertFalse("$bad", request.isMetBy(bad))
        // A small video is allowed less rounding.
        val small = request.copy(info = info.copy(width = 32, height = 32), quality = Quality.ORIGINAL)
        assertTrue(small.isMetBy(good.copy(width = 30, height = 30)))
        assertFalse(small.isMetBy(good.copy(width = 16, height = 16)))
        assertTrue(request.copy(withSound = false).isMetBy(good.copy(hasAudio = false)))
    }

    @Test
    fun theOriginalQualityStaysAsItIs() {
        // Only the end leaves: nothing is encoded again.
        assertNull(request.copy(quality = Quality.ORIGINAL).videoBitrate())
        // Unless a new file cannot have these images.
        assertEquals(
            17_205_333, request.copy(info = info.copy(copiesImages = false), quality = Quality.ORIGINAL).videoBitrate(),
        )
        // Or another app had hidden the beginning, which a copy would show again.
        val hidden = request.copy(info = info.copy(images = -600L..59_000L), quality = Quality.ORIGINAL)
        assertEquals(17_205_333, hidden.videoBitrate())
        assertNull(hidden.copy(info = info.copy(images = 0L..59_000L)).videoBitrate())
        // As much data as before: 130 MB in a minute, without the sound.
        assertEquals(17_205_333, request.copy(quality = Quality.ORIGINAL, trim = Trim(5_000, 30_000)).videoBitrate())
        assertEquals(3_000_000, request.videoBitrate())
        assertEquals(4_500_000, request.copy(info = info.copy(frameRate = 60f)).videoBitrate())
    }

    @Test
    fun aNewProcessCleansUpOnce() {
        tools.unfinished = true
        exports.forgetUnfinished()
        assertFalse(tools.unfinished)
        // Never while an export is running.
        tools.wait = CompletableDeferred()
        exports.start(request)
        exports.forgetUnfinished()
        assertTrue(tools.unfinished)
    }

    private inner class Tools : ExportTools {
        var unfinished = false
        var free = Long.MAX_VALUE
        var encoded = 0
        var published = 0
        var wait: CompletableDeferred<Unit>? = null
        var whileEncoding: () -> Unit = {}
        var whilePublishing: () -> Unit = {}
        var afterPublishing: () -> Unit = {}
        var progress: (Int) -> Unit = {}
        var cleaning: CompletableDeferred<Unit>? = null
        var result: VideoInfo? = VideoInfo(30_000, 720, 1280, 11_000_000)

        override suspend fun cleanUp() {
            // As the real one, which does nothing in a cancelled job.
            currentCoroutineContext().ensureActive()
            cleaning.also { cleaning = null }?.await()
            unfinished = false
        }

        override fun freeBytes() = free

        override suspend fun encode(request: ExportRequest, onProgress: (Int) -> Unit) {
            unfinished = true
            encoded++
            progress = onProgress
            whileEncoding()
            wait?.await()
        }

        override suspend fun result() = result

        override suspend fun publish(isWanted: () -> Boolean) {
            whilePublishing()
            if (!isWanted()) throw CancellationException()
            published++
            afterPublishing()
            currentCoroutineContext().ensureActive()
        }
    }
}
