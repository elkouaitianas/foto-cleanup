package it.rekeep.app.video

import android.graphics.Color
import android.os.ParcelFileDescriptor
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import androidx.activity.compose.setContent
import androidx.annotation.StringRes
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import it.rekeep.app.MainActivity
import it.rekeep.app.R
import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.index.MediaKind
import java.io.File
import java.io.FileNotFoundException
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The synthetic video lasts four seconds: red, green, blue and white. The colour is only in the upper half,
 * which is on the left in the file, because the file says to turn it.
 */
@RunWith(AndroidJUnit4::class)
class VideoScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val video = IndexedMedia("card", 7, MediaKind.VIDEO, 130_000_000, 5, 1, "")
    private lateinit var file: File
    private lateinit var before: ByteArray
    private lateinit var info: VideoInfo
    private lateinit var session: VideoSession
    private var reading: VideoReading? = null
    private val editing get() = session.state.value!!.step as EditorStep.Editing

    @Before
    fun prepareTheSyntheticVideo() {
        before = InstrumentationRegistry.getInstrumentation().context.assets.open("synthetic-turned.mp4").readBytes()
        file = File(compose.activity.cacheDir, "synthetic.mp4").apply { writeBytes(before) }
        info = requireNotNull(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use {
            videoInfo(it.fileDescriptor, video.size)
        })
    }

    @Test
    fun readsTheVideoAsItIsOnScreen() {
        assertEquals(240 to 320, info.width to info.height)
        assertTrue("$info", abs(info.durationMs - 4_000) < 150)
        assertTrue(info.hasAudio)
        assertEquals(video.size, info.bytes)
    }

    @Test
    fun thePreviewFollowsTheChosenPart() {
        show()
        awaitColour(Color.RED)
        tap(R.string.video_start_later)
        awaitColour(Color.GREEN)
        assertEquals(1_000L, editing.trim.startMs)
        // It plays from the first chosen moment to the last one, and then shows the first one again.
        compose.runOnUiThread { session.move(Edge.END, 2_500) }
        awaitColour(Color.BLUE)
        tap(R.string.video_play)
        compose.waitUntil(TIMEOUT) { shows(R.string.video_pause) }
        compose.waitUntil(TIMEOUT) { shows(R.string.video_play) }
        awaitColour(Color.GREEN)
        assertEquals(Trim(1_000, 2_500), editing.trim)
        assertArrayEquals(before, file.readBytes())
    }

    @Test
    fun theSliderMovesOneEdge() {
        show()
        val edges = SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress)
        compose.onAllNodes(edges).assertCountEquals(2)
        compose.onAllNodes(edges)[1].performScrollTo().performSemanticsAction(SemanticsActions.SetProgress) { it(3_000f) }
        compose.waitForIdle()
        assertEquals(Trim(0, 3_000), editing.trim)
        compose.onAllNodes(edges)[0].performSemanticsAction(SemanticsActions.SetProgress) { it(1_234f) }
        compose.waitForIdle()
        assertEquals(Trim(1_234, 3_000), editing.trim)
        tap(R.string.video_whole)
        assertEquals(info.whole, editing.trim)
        assertFalse(shows(R.string.video_whole))
    }

    @Test
    fun leavingTheAppStopsTheSound() {
        show()
        awaitColour(Color.RED)
        tap(R.string.video_play)
        compose.waitUntil(TIMEOUT) { shows(R.string.video_pause) }
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitUntil(TIMEOUT) { shows(R.string.video_play) }
        // The file is free after the page closes, and it is still the same.
        compose.runOnUiThread { session.close() }
        compose.waitForIdle()
        assertArrayEquals(before, file.readBytes())
    }

    @Test
    fun onlyUsefulQualitiesAreOffered() {
        info = info.copy(width = 1080, height = 1920)
        show()
        tap(R.string.quality_hd)
        assertEquals(Quality.HD, editing.quality)
        compose.runOnUiThread { reading = VideoReading.Found(info.copy(width = 320, height = 240)); session.resume() }
        compose.waitUntil(TIMEOUT) { shows(R.string.video_already_small) }
        assertEquals(Quality.ORIGINAL, editing.quality)
        assertFalse(shows(R.string.quality_hd))
    }

    @Test
    fun withoutAPreviewTheVideoCanStillBeCut() {
        file.writeBytes(ByteArray(5_000))
        show()
        compose.waitUntil(TIMEOUT) { shows(R.string.video_no_preview) }
        assertFalse(shows(R.string.video_play))
        tap(R.string.video_end_earlier)
        assertEquals(info.durationMs - 1_000, editing.trim.endMs)
    }

    @Test
    fun aVideoThatCannotBeUsedIsTold() {
        reading = VideoReading.Gone
        show()
        assertTrue(shows(R.string.video_gone))
        compose.runOnUiThread { reading = VideoReading.Unreadable; session.resume() }
        compose.waitForIdle()
        assertTrue(shows(R.string.video_unreadable))
        tap(R.string.review_back)
        assertEquals(null, session.state.value)
    }

    @Test
    fun aFileThatDisappearsBeforeThePreviewDoesNotStopTheApp() {
        file.delete()
        show()
        compose.waitUntil(TIMEOUT) { shows(R.string.video_no_preview) }
        assertFalse(shows(R.string.video_position))
        tap(R.string.review_back)
        assertEquals(null, session.state.value)
    }

    private fun show() {
        session = VideoSession(CoroutineScope(Dispatchers.Main.immediate)) { reading ?: VideoReading.Found(info) }
        val open: OpenVideo = {
            if (!file.exists()) throw FileNotFoundException()
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        compose.activityRule.scenario.onActivity { activity ->
            session.open(video)
            activity.setContent {
                val state by session.state.collectAsState(context = Dispatchers.Main.immediate)
                MaterialTheme { state?.let { VideoScreen(it, session, open) } }
            }
        }
        compose.waitForIdle()
    }

    /** The upper half has the colour of that second. The lower one is always black. */
    private fun awaitColour(colour: Int) {
        var seen = ""
        try {
            compose.waitUntil(TIMEOUT) {
                val (top, bottom) = compose.runOnUiThread { pixels() } ?: return@waitUntil false
                seen = "%08x %08x".format(top, bottom)
                near(top, colour) && near(bottom, Color.BLACK)
            }
        } catch (error: Throwable) {
            throw AssertionError("Expected %08x, seen $seen".format(colour), error)
        }
    }

    private fun near(one: Int, other: Int) = listOf<(Int) -> Int>(Color::red, Color::green, Color::blue)
        .all { part -> abs(part(one) - part(other)) < 70 }

    private fun pixels(): Pair<Int, Int>? {
        val bitmap = texture(compose.activity.window.decorView)?.takeIf { it.isAvailable }?.bitmap ?: return null
        return bitmap.getPixel(bitmap.width / 2, bitmap.height / 5) to bitmap.getPixel(bitmap.width / 2, bitmap.height * 4 / 5)
    }

    private fun texture(view: View): TextureView? = when (view) {
        is TextureView -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { texture(view.getChildAt(it)) }
        else -> null
    }

    private fun shows(@StringRes id: Int): Boolean {
        val label = compose.activity.getString(id).substringBefore("%")
        return compose.onAllNodes(hasText(label, substring = true)).fetchSemanticsNodes().isNotEmpty()
    }

    private fun tap(@StringRes id: Int) {
        compose.onNode(hasText(compose.activity.getString(id))).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private companion object {
        const val TIMEOUT = 20_000L
    }
}
