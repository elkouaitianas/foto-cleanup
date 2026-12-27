package it.rekeep.app.video

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.ParcelFileDescriptor
import android.view.Surface
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class ClipState(
    val ready: Boolean = false,
    val playing: Boolean = false,
    val positionMs: Long = 0,
    /** This device cannot show the video. */
    val failed: Boolean = false,
)

/** Shows only the chosen part. Use it from the main thread, and call [tick] often while it plays. */
internal class ClipPlayer(context: Context, private val file: ParcelFileDescriptor) {
    private val mutable = MutableStateFlow(ClipState())
    val state: StateFlow<ClipState> = mutable.asStateFlow()

    private var trim: Trim? = null

    /** The player works on one position at a time. Of those asked meanwhile only the last one matters. */
    private var seeking = false
    private var next: Long? = null

    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build()
    private val audio = context.getSystemService(AudioManager::class.java)
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(attributes)
        .setOnAudioFocusChangeListener { change -> if (change < 0) pause() }
        .build()

    private val player = MediaPlayer().apply {
        setAudioAttributes(attributes)
        setOnErrorListener { _, _, _ -> fail(); true }
        setOnPreparedListener {
            mutable.value = ClipState(ready = true)
            show(trim?.startMs ?: 0)
        }
        setOnSeekCompleteListener {
            seeking = false
            next?.let { position -> next = null; show(position) }
        }
        setOnCompletionListener { stopAtTheEnd() }
    }

    init {
        try {
            player.setDataSource(file.fileDescriptor)
            player.prepareAsync()
        } catch (_: IOException) {
            fail()
        } catch (_: RuntimeException) {
            fail()
        }
    }

    fun setSurface(surface: Surface?) {
        if (state.value.failed) return
        player.setSurface(surface)
        // A new surface is empty until something is drawn.
        if (surface != null && state.value.ready && !state.value.playing) show(state.value.positionMs)
    }

    /** Shows the edge that moved. */
    fun setTrim(value: Trim) {
        val before = trim
        trim = value
        if (before == value) return
        pause()
        show(if (before?.startMs == value.startMs) value.endMs else value.startMs)
    }

    fun play() {
        val part = trim ?: return
        if (!state.value.ready || state.value.playing) return
        if (state.value.positionMs !in part.startMs until part.endMs - NEARLY_MS) show(part.startMs)
        // Without the focus something more important is being heard, for example a call.
        if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return
        player.start()
        mutable.value = state.value.copy(playing = true)
    }

    fun pause() {
        if (!state.value.playing) return
        player.pause()
        audio.abandonAudioFocusRequest(focus)
        mutable.value = state.value.copy(playing = false)
    }

    fun tick() {
        // During a change of position the player still tells the old one.
        if (!state.value.playing || seeking) return
        val position = player.currentPosition.toLong()
        if (position >= (trim ?: return).endMs) stopAtTheEnd() else mutable.value = state.value.copy(positionMs = position)
    }

    fun release() {
        pause()
        mutable.value = ClipState(failed = true)
        player.release()
        file.close()
    }

    private fun stopAtTheEnd() {
        pause()
        trim?.let { show(it.startMs) }
    }

    private fun show(position: Long) {
        if (!state.value.ready) return
        mutable.value = state.value.copy(positionMs = position)
        if (seeking) next = position else {
            seeking = true
            // The nearest frame, and not the nearest one that is easy to decode.
            player.seekTo(position, MediaPlayer.SEEK_CLOSEST)
        }
    }

    private fun fail() {
        audio.abandonAudioFocusRequest(focus)
        mutable.value = ClipState(failed = true)
    }

    private companion object {
        const val NEARLY_MS = 100
    }
}
