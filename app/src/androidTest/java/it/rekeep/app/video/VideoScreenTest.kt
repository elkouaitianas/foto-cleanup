package it.rekeep.app.video

import android.graphics.Color
import android.graphics.Matrix
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.withKeyDown
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import it.rekeep.app.MainActivity
import it.rekeep.app.R
import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.index.MediaKind
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.CountDownLatch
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
    private val opened = mutableListOf<ParcelFileDescriptor>()
    private var gate = CountDownLatch(0)
    private var visible by mutableStateOf(true)
    private var fontScale by mutableStateOf(1f)
    private var export by mutableStateOf<ExportState>(ExportState.Idle)
    private val asked = mutableListOf<Any>()
    private val actions = ExportActions({ asked += it }, { asked += "cancel" }, { asked += "dismiss" })
    private val editing get() = session.state.value!!.step as EditorStep.Editing

    @Before
    fun prepareTheSyntheticVideo() = use("synthetic-turned.mp4")

    private fun use(name: String) {
        before = InstrumentationRegistry.getInstrumentation().context.assets.open(name).readBytes()
        file = File(compose.activity.cacheDir, "synthetic.mp4").apply { writeBytes(before) }
        info = requireNotNull(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use {
            InstrumentationRegistry.getInstrumentation().targetContext.videoInfo(it.fileDescriptor, video.size)
        })
    }

    @Test
    fun readsTheVideoAsItIsOnScreen() {
        assertEquals(240 to 320, info.width to info.height)
        assertTrue("$info", abs(info.durationMs - 4_000) < 150)
        assertTrue(info.hasAudio)
        assertEquals(90, info.rotation)
        assertEquals(3_900L, info.lastImageMs)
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
        var furthest = 0L
        compose.waitUntil(TIMEOUT) {
            furthest = maxOf(furthest, position())
            furthest > 1_500 && shows(R.string.video_play)
        }
        assertTrue("Played until $furthest", furthest in 1_501..2_700)
        awaitColour(Color.GREEN)
        assertEquals(Trim(1_000, 2_500), editing.trim)
        assertArrayEquals(before, file.readBytes())
    }

    /** There is no image at the very end. Without sound Android also tells that the video is over. */
    @Test
    fun theEndOfTheVideoShowsItsLastImage() {
        for (name in listOf("synthetic-turned.mp4", "synthetic-silent.mp4")) {
            use(name)
            show()
            // Even if the video is not ready yet.
            compose.runOnUiThread { session.move(Edge.END, 2_500) }
            awaitColour(Color.BLUE)
            tap(R.string.video_whole)
            awaitColour(Color.WHITE)
            assertTrue("$name ${position()}", position() > 3_800)
            // It stays there.
            SystemClock.sleep(500)
            awaitColour(Color.WHITE)
        }
    }

    @Test
    fun anotherSoundPausesTheVideo() {
        show()
        playForAWhile()
        val audio = compose.activity.getSystemService(AudioManager::class.java)
        val other = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT).setOnAudioFocusChangeListener {}.build()
        assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, audio.requestAudioFocus(other))
        try {
            assertPausedMidway()
        } finally {
            audio.abandonAudioFocusRequest(other)
        }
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
        playForAWhile()
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        assertPausedMidway()
        compose.runOnUiThread { session.move(Edge.START, 2_500) }
        awaitColour(Color.BLUE)
        // Out of the screen Android can take the surface away.
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        awaitColour(Color.BLUE)
        // A page that opens again begins with the chosen part.
        compose.runOnUiThread { visible = false }
        compose.waitForIdle()
        compose.runOnUiThread { visible = true }
        awaitColour(Color.BLUE)
        assertEquals("One file for each page", 2, opened.size)
        assertFalse(opened[0].fileDescriptor.valid())
        // The file is free after the page closes, and it is still the same.
        compose.runOnUiThread { session.close() }
        compose.waitUntil(TIMEOUT) { !opened[1].fileDescriptor.valid() }
        assertArrayEquals(before, file.readBytes())
    }

    @Test
    fun imagesThatCannotBeCopiedAreNotSaidToBeTheSame() {
        info = info.copy(copiesImages = false)
        show()
        tap(R.string.video_end_earlier)
        assertTrue(shows(R.string.export_encoded_again) && !shows(R.string.export_same_images))
    }

    /** Otherwise a touch would miss what it was about to reach. */
    @Test
    fun openingThePreviewDoesNotMoveThePage() {
        gate = CountDownLatch(1)
        show()
        assertFalse(shows(R.string.video_play))
        val button = compose.onNode(hasText(compose.activity.getString(R.string.video_end_earlier))).performScrollTo()
        val before = button.fetchSemanticsNode().positionInRoot
        gate.countDown()
        compose.waitUntil(TIMEOUT) { shows(R.string.video_play) }
        assertEquals(before, button.fetchSemanticsNode().positionInRoot)
        button.performClick()
        compose.waitForIdle()
        assertEquals(info.durationMs - 1_000, editing.trim.endMs)
    }

    /** They are where the page will show them, but there is no moment to take yet. */
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun whatNeedsThePreviewDoesNothingBefore() {
        val anchor = hasText(compose.activity.getString(R.string.video_end_earlier))
        show()
        compose.waitUntil(TIMEOUT) { shows(R.string.video_play) }
        compose.onNode(anchor).performScrollTo()
        val places = listOf(R.string.video_start_here, R.string.video_end_here).map {
            compose.onNode(hasText(compose.activity.getString(it))).fetchSemanticsNode().boundsInRoot.center
        }
        gate = CountDownLatch(1)
        try {
            compose.runOnUiThread { visible = false }
            compose.waitForIdle()
            compose.runOnUiThread { visible = true }
            compose.waitForIdle()
            assertFalse(shows(R.string.video_play))
            compose.onNode(anchor).performScrollTo()
            for (place in places) compose.onRoot().performTouchInput { click(place) }
            compose.waitForIdle()
            assertEquals(info.whole, editing.trim)
            // A keyboard does not stop on them either.
            InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_TAB)
            compose.onNode(hasText(compose.activity.getString(R.string.video_start_earlier))).requestFocus()
            repeat(4) {
                compose.onNode(isFocused()).performKeyInput { withKeyDown(Key.ShiftLeft) { pressKey(Key.Tab) } }
                compose.onNode(isFocused()).assertExists()
            }
        } finally {
            InstrumentationRegistry.getInstrumentation().setInTouchMode(true)
            gate.countDown()
        }
    }

    @Test
    fun aPartWithOnlySoundsCannotBeSaved() {
        info = info.copy(images = 0L..500L)
        show()
        tap(R.string.video_end_earlier)
        assertTrue(shows(R.string.export_start) && !shows(R.string.export_only_sounds))
        tap(R.string.video_start_later)
        assertTrue(shows(R.string.export_only_sounds) && !shows(R.string.export_start))
    }

    @Test
    fun onlyUsefulQualitiesAreOffered() {
        info = info.copy(width = 1080, height = 1920)
        show()
        tap(R.string.quality_hd)
        assertEquals(Quality.HD, editing.quality)
        assertTrue(shows(R.string.export_less_quality) && !shows(R.string.export_same_images))
        compose.runOnUiThread { reading = VideoReading.Found(info.copy(width = 320, height = 240)); session.resume() }
        compose.waitUntil(TIMEOUT) { shows(R.string.video_already_small) }
        assertEquals(Quality.ORIGINAL, editing.quality)
        assertFalse(shows(R.string.quality_hd))
    }

    @Test
    fun onlyAChangedVideoCanBeSaved() {
        show()
        assertFalse(shows(R.string.export_start))
        val told = listOf(R.string.export_same_images, R.string.export_encoded_again, R.string.export_less_quality)
        assertEquals(emptyList<Int>(), told.filter(::shows))
        tap(R.string.video_end_earlier)
        assertEquals(listOf(R.string.export_same_images), told.filter(::shows))
        tap(R.string.export_start)
        assertEquals(listOf(ExportRequest(video, info, editing.trim, Quality.ORIGINAL)), asked)
        // What stays of the quality follows the choice.
        tap(R.string.video_start_later)
        assertEquals(listOf(R.string.export_encoded_again), told.filter(::shows))

        // While it works the choices stay as they are.
        export = ExportState.Running(asked.single() as ExportRequest, 40)
        compose.waitForIdle()
        assertTrue(shows(R.string.export_running))
        assertFalse(shows(R.string.export_start) || shows(R.string.video_end_earlier))
        tap(R.string.export_cancel)
        for (problem in ExportProblem.entries) {
            export = ExportState.Failed(problem)
            compose.waitForIdle()
            assertTrue(shows(R.string.export_failed) && !shows(R.string.export_without_sound))
        }
        // The button is about what the page shows, and not about an earlier choice or another video.
        val before = (asked.first() as ExportRequest).copy(withSound = false)
        val silent = before.copy(trim = editing.trim)
        for (other in listOf(before, silent.copy(media = video.copy(id = 99)), silent.copy(quality = Quality.HD))) {
            export = ExportState.Failed(ExportProblem.NO_SOUND, other)
            compose.waitForIdle()
            assertTrue(shows(R.string.export_which_part) && shows(R.string.export_other_choices))
            assertFalse(shows(R.string.export_without_sound))
        }
        export = ExportState.Failed(ExportProblem.NO_SOUND, silent)
        compose.waitForIdle()
        assertTrue(shows(R.string.export_no_sound) && !shows(R.string.export_other_choices))
        tap(R.string.export_without_sound)
        export = ExportState.Done(1_000_000, silent.copy(media = video.copy(id = 99)))
        compose.waitForIdle()
        // Also on the page of another video it says which one it was.
        assertTrue(shows(R.string.export_done) && shows(R.string.export_which_part))
        tap(R.string.export_dismiss)
        assertEquals(listOf("cancel", silent, "dismiss"), asked.drop(1))
    }

    @Test
    fun theHomeScreenSaysWhichPartWouldBeSavedWithoutSound() {
        val silent = ExportRequest(video, info, Trim(1_000, 3_000), Quality.ORIGINAL, withSound = false)
        compose.activityRule.scenario.onActivity { activity ->
            activity.setContent { MaterialTheme { Column { ExportPanel(ExportState.Failed(ExportProblem.UNSUPPORTED, silent), actions) } } }
        }
        compose.waitForIdle()
        assertTrue(shows(R.string.export_unsupported) && shows(R.string.export_which_part))
        for (time in listOf(1_000L, 3_000L)) assertTrue(compose.onAllNodes(hasText(timeText(time), substring = true)).fetchSemanticsNodes().isNotEmpty())
        compose.onNode(hasText(compose.activity.getString(R.string.export_without_sound))).performClick()
        assertEquals(listOf<Any>(silent), asked)
    }

    @Test
    fun withoutAPreviewTheVideoCanStillBeCut() {
        file.writeBytes(ByteArray(5_000))
        val usual = info
        // With a very wide video and large text the message is taller than the images.
        for (wide in listOf(true, false)) {
            info = if (wide) usual.copy(width = 3840, height = 240) else usual
            fontScale = if (wide) 2f else 1f
            gate = CountDownLatch(1)
            visible = false
            show()
            compose.runOnUiThread { visible = true }
            val button = compose.onNode(hasText(compose.activity.getString(R.string.video_end_earlier))).performScrollTo()
            val before = button.fetchSemanticsNode().positionInRoot
            assertFalse(shows(R.string.video_no_preview))
            gate.countDown()
            compose.waitUntil(TIMEOUT) { shows(R.string.video_no_preview) }
            assertEquals(before, button.fetchSemanticsNode().positionInRoot)
        }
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
        compose.runOnUiThread { reading = VideoReading.Stream; session.resume() }
        compose.waitForIdle()
        assertTrue(shows(R.string.video_stream))
        compose.runOnUiThread { reading = VideoReading.Hidden; session.resume() }
        compose.waitForIdle()
        assertTrue(shows(R.string.video_hidden))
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
            gate.await()
            if (!file.exists()) throw FileNotFoundException()
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).also { opened += it }
        }
        compose.activityRule.scenario.onActivity { activity ->
            session.open(video)
            activity.setContent {
                val state by session.state.collectAsState(context = Dispatchers.Main.immediate)
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                    MaterialTheme { if (visible) state?.let { VideoScreen(it, session, open, export, actions) } }
                }
            }
        }
        compose.waitForIdle()
    }

    /** Far from the end, where the video would stop by itself. */
    private fun playForAWhile() {
        compose.waitUntil(TIMEOUT) { shows(R.string.video_play) }
        tap(R.string.video_play)
        compose.waitUntil(TIMEOUT) { position() > 300 }
    }

    /** A video that ends by itself goes back to the first moment. */
    private fun assertPausedMidway() {
        compose.waitUntil(1_500) { shows(R.string.video_play) }
        assertTrue("Paused at ${position()}", position() in 300..3_500)
    }

    /** In milliseconds, as the page tells it. */
    private fun position(): Long {
        val label = compose.activity.getString(R.string.video_position).substringBefore("%")
        val text = compose.onAllNodes(hasText(label, substring = true)).fetchSemanticsNodes().firstOrNull()
            ?.config?.get(SemanticsProperties.Text)?.first()?.text ?: return -1
        val (minutes, seconds, tenths) = text.removePrefix(label).split(':', ',', '.').map { it.toLong() }
        return ((minutes * 60 + seconds) * 10 + tenths) * 100
    }

    /** What is really on the screen: the two upper quarters have the colour of that second, the lower ones are black. */
    private fun awaitColour(colour: Int) {
        val images = compose.onNode(hasContentDescription(compose.activity.getString(R.string.video_images)))
        var seen = emptyList<Int>()
        try {
            compose.waitUntil(TIMEOUT) {
                val pixels = images.performScrollTo().captureToImage().toPixelMap()
                seen = listOf(1, 3).flatMap { y ->
                    listOf(1, 3).map { x -> pixels[pixels.width * x / 4, pixels.height * y / 4].toArgb() }
                }
                seen.take(2).all { near(it, colour) } && seen.drop(2).all { near(it, Color.BLACK) }
            }
        } catch (error: Throwable) {
            throw AssertionError("Expected %08x, seen ${hex(seen)}, ${surface()}".format(colour), error)
        }
    }

    /** Why an image is not as expected: what Android says of it, and what a rotation would change. */
    private fun surface(): String {
        fun find(view: View): TextureView? = when (view) {
            is TextureView -> view
            is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { find(view.getChildAt(it)) }
            else -> null
        }
        val view = find(compose.activity.window.decorView) ?: return "no surface"
        fun state() = compose.runOnUiThread {
            val matrix = FloatArray(16).also { view.surfaceTexture?.getTransformMatrix(it) }
            val bitmap = view.bitmap
            val colours = bitmap?.let { b ->
                listOf(1, 3).flatMap { y -> listOf(1, 3).map { x -> b.getPixel(b.width * x / 4, b.height * y / 4) } }
            }
            "image ${matrix.toList()} view ${view.getTransform(null)} ${view.width}x${view.height} bitmap ${hex(colours.orEmpty())}"
        }
        val before = state()
        compose.runOnUiThread {
            view.setTransform(Matrix().apply { setRotate(90f, view.width / 2f, view.height / 2f) })
            view.invalidate()
        }
        SystemClock.sleep(500)
        val images = compose.onNode(hasContentDescription(compose.activity.getString(R.string.video_images)))
        val pixels = images.captureToImage().toPixelMap()
        val after = listOf(1, 3).flatMap { y -> listOf(1, 3).map { x -> pixels[pixels.width * x / 4, pixels.height * y / 4].toArgb() } }
        return "$info $before turned ${hex(after)} ${state()}"
    }

    private fun hex(colours: List<Int>) = colours.map { "%08x".format(it) }

    private fun near(one: Int, other: Int) = listOf<(Int) -> Int>(Color::red, Color::green, Color::blue)
        .all { part -> abs(part(one) - part(other)) < 70 }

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
