package it.rekeep.app.video

import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.index.MediaKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoSessionTest {
    private val video = IndexedMedia("card", 7, MediaKind.VIDEO, 130_000_000, 5, 1, "")
    private val info = VideoInfo(60_000, 1080, 1920, 130_000_000)
    private var answer: suspend (IndexedMedia) -> VideoReading = { VideoReading.Found(info) }
    private val session = VideoSession(CoroutineScope(Dispatchers.Unconfined)) { answer(it) }
    private val step get() = session.state.value?.step
    private val editing get() = step as EditorStep.Editing

    @Test
    fun startsWithTheWholeOriginal() {
        assertNull(session.state.value)
        session.open(video)
        assertEquals(EditorState(video, EditorStep.Editing(info, Trim(0, 60_000), Quality.ORIGINAL)), session.state.value)
        assertTrue(session.close())
        assertNull(session.state.value)
        assertFalse(session.close())
    }

    @Test
    fun keepsOnlyValidChoices() {
        session.open(video)
        session.move(Edge.START, 5_000)
        session.move(Edge.END, 1_000)
        assertEquals(Trim(5_000, 6_000), editing.trim)
        session.choose(Quality.HD)
        assertEquals(Quality.HD, editing.quality)
        session.useWhole()
        assertEquals(info.whole to Quality.HD, editing.trim to editing.quality)

        answer = { VideoReading.Found(info.copy(width = 320, height = 240)) }
        session.open(video)
        session.choose(Quality.HD)
        assertEquals(Quality.ORIGINAL, editing.quality)
    }

    @Test
    fun aVideoThatCannotBeUsedIsTold() {
        answer = { VideoReading.Gone }
        session.open(video)
        assertEquals(EditorStep.Unavailable(VideoReading.Gone), step)
        // Nothing to edit.
        session.move(Edge.START, 5)
        session.choose(Quality.SD)
        assertEquals(EditorStep.Unavailable(VideoReading.Gone), step)
        answer = { VideoReading.Unreadable }
        session.resume()
        assertEquals(EditorStep.Unavailable(VideoReading.Unreadable), step)
        answer = { VideoReading.Stream }
        session.resume()
        assertEquals(EditorStep.Unavailable(VideoReading.Stream), step)
    }

    @Test
    fun returningKeepsTheChoicesOnlyForTheSameVideo() {
        session.open(video)
        session.move(Edge.START, 5_000)
        session.resume()
        assertEquals(5_000L, editing.trim.startMs)

        // Removed while another app was on screen.
        answer = { VideoReading.Gone }
        session.resume()
        assertEquals(EditorStep.Unavailable(VideoReading.Gone), step)

        answer = { VideoReading.Found(info) }
        session.resume()
        session.move(Edge.START, 5_000)
        answer = { VideoReading.Found(info.copy(durationMs = 3_000)) }
        session.resume()
        assertEquals(Trim(0, 3_000), editing.trim)
    }

    @Test
    fun aLateAnswerDoesNotReplaceANewerVideo() {
        val late = CompletableDeferred<VideoReading>()
        answer = { late.await() }
        session.open(video)
        assertEquals(EditorStep.Reading, step)
        answer = { VideoReading.Found(info) }
        session.open(video.copy(id = 8))
        late.complete(VideoReading.Gone)
        assertEquals(8L to info, session.state.value!!.media.id to editing.info)

        val closed = CompletableDeferred<VideoReading>()
        answer = { closed.await() }
        session.open(video)
        session.close()
        closed.complete(VideoReading.Found(info))
        assertNull(session.state.value)
    }

    @Test
    fun choicesMadeDuringTheReadingAreKept() {
        session.open(video)
        val again = CompletableDeferred<VideoReading>()
        answer = { again.await() }
        session.resume()
        session.move(Edge.END, 30_000)
        again.complete(VideoReading.Found(info))
        assertEquals(Trim(0, 30_000), editing.trim)
    }
}
