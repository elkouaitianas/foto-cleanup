package it.rekeep.app.video

import android.graphics.Color
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.Surface
import android.view.TextureView
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import it.rekeep.app.MainActivity
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** What the page cannot ask at the right moment. Only synthetic videos, and nobody looks at the images. */
@RunWith(AndroidJUnit4::class)
class ClipPlayerTest {
    @get:Rule val screen = ActivityScenarioRule(MainActivity::class.java)

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val file = File(instrumentation.targetContext.cacheDir, "synthetic-clip.mp4")
    private lateinit var surface: Surface
    private lateinit var texture: TextureView
    private lateinit var player: ClipPlayer
    private lateinit var info: VideoInfo

    /** A real view, because a surface that nobody reads stops the decoder. */
    @Before
    fun showTheVideo() {
        val view = AtomicReference<TextureView>()
        screen.scenario.onActivity { activity -> view.set(TextureView(activity).also(activity::setContentView)) }
        val until = SystemClock.uptimeMillis() + TIMEOUT
        while (!view.get().isAvailable) {
            assertTrue("No surface", SystemClock.uptimeMillis() < until)
            SystemClock.sleep(20)
        }
        texture = view.get()
        surface = Surface(texture.surfaceTexture)
    }

    private fun open(name: String, change: (VideoInfo) -> VideoInfo = { it }) {
        file.writeBytes(instrumentation.context.assets.open(name).readBytes())
        val opened = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        info = change(requireNotNull(InstrumentationRegistry.getInstrumentation().targetContext.videoInfo(opened.fileDescriptor, file.length())))
        onMain { player = ClipPlayer(instrumentation.targetContext, opened, info) }
    }

    @After
    fun release() {
        onMain { player.release() }
        surface.release()
        file.delete()
    }

    /** The images end at 3.9 seconds and the sound at 12. */
    @Test
    fun theSoundAfterTheLastImagePlaysFromTheChosenMoment() {
        open("synthetic-long-sound.mp4")
        assertEquals(3_900L, info.lastImageMs)
        onMain { player.setTrim(info.whole); player.setSurface(surface) }
        await { ready }
        onMain { player.setTrim(Trim(8_000, 11_000)) }
        SystemClock.sleep(500)
        onMain { player.play() }
        assertPlaysFrom(8_000)
        // Again from the middle, after another surface.
        onMain { player.setSurface(null); player.setSurface(surface) }
        await { ready }
        SystemClock.sleep(500)
        val middle = state().positionMs
        onMain { player.play() }
        assertPlaysFrom(middle)
    }

    private fun assertPlaysFrom(start: Long) {
        val seen = mutableListOf<Long>()
        val until = SystemClock.uptimeMillis() + TIMEOUT
        while (state().positionMs < start + 700 && SystemClock.uptimeMillis() < until) {
            onMain { player.tick() }
            seen += state().positionMs
            SystemClock.sleep(50)
        }
        assertTrue("$seen", seen.min() >= start - 100 && seen.last() >= start + 700)
    }

    /** Another app cut it without encoding it again. The part is chosen by looking at these images. */
    @Test
    fun whatAnotherAppHadHiddenIsNotInThePreview() {
        open("synthetic-hidden-start.mp4")
        onMain { player.setTrim(info.whole); player.setSurface(surface) }
        await { ready }
        val seen = (0..3).map { second ->
            onMain { player.setTrim(Trim(second * 1_000L + 500, info.durationMs)) }
            SystemClock.sleep(3_000)
            val colour = AtomicReference<Int>()
            onMain { texture.getBitmap(8, 8)!!.let { colour.set(it.getPixel(4, 4)) } }
            listOf(Color::red, Color::green, Color::blue).joinToString("") { part -> if (part(colour.get()) > 127) "1" else "0" }
        }
        assertEquals("$info", listOf("100", "010", "001", "111"), seen)
    }

    /** Paused, or moved, before it was really playing. */
    @Test
    fun playingWaitsForTheRightMoment() {
        open("synthetic-turned.mp4")
        onMain { player.setTrim(Trim(1_000, 2_500)); player.setSurface(surface) }
        await { ready }
        onMain { player.setTrim(info.whole); player.play(); player.pause(); player.play() }
        assertPlaysFrom(0)
        onMain { player.setTrim(Trim(1_000, 4_000)); player.play(); player.setTrim(Trim(2_000, 4_000)) }
        SystemClock.sleep(500)
        assertEquals(ClipState(ready = true, positionMs = 2_000), state())
    }

    @Test
    fun anEdgeThatMovesBeforeTheVideoIsReadyIsShown() {
        open("synthetic-turned.mp4")
        onMain {
            player.setTrim(info.whole)
            player.setTrim(Trim(0, 2_500))
            player.setSurface(surface)
        }
        await { ready }
        assertEquals(2_500L, state().positionMs)
    }

    /** Android tells the end of a video that is not playing when it is asked for a moment without an image. */
    @Test
    fun aStoppedVideoStaysAtItsEnd() {
        open("synthetic-silent.mp4") { it.copy(lastImageMs = it.durationMs) }
        onMain { player.setTrim(Trim(0, 2_500)); player.setSurface(surface) }
        await { ready }
        onMain { player.setTrim(info.whole) }
        // A slow device can tell it late.
        SystemClock.sleep(4_000)
        assertEquals(info.durationMs, state().positionMs)
        assertFalse(state().playing)
    }

    private fun state() = player.state.value

    private fun await(condition: ClipState.() -> Boolean) {
        val until = SystemClock.uptimeMillis() + TIMEOUT
        while (!state().condition()) {
            assertTrue("${state()}", SystemClock.uptimeMillis() < until)
            SystemClock.sleep(20)
        }
    }

    private fun onMain(action: () -> Unit) = instrumentation.runOnMainSync(action)

    private companion object {
        const val TIMEOUT = 20_000L
    }
}
