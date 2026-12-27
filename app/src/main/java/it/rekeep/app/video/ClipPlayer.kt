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

    /** After a change of surface the same moment is shown again. */
    private var shownBefore = false

    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build()
    private val audio = context.getSystemService(AudioManager::class.java)
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(attributes)
        .setOnAudioFocusChangeListener { change -> if (change < 0) pause() }
        .build()

    /** Null without a surface to draw on. */
    private var player: MediaPlayer? = null
    private var ended = false

    /**
     * Each surface has its own player, prepared only when the surface is there. When a surface comes later,
     * the software decoders of Android 8 forget that the video has to be turned.
     */
    fun setSurface(surface: Surface?) {
        if (ended) return
        pause()
        player?.release()
        player = null
        seeking = false
        next = null
        if (state.value.failed) return
        mutable.value = state.value.copy(ready = false)
        if (surface == null) return
        val created = MediaPlayer()
        player = created
        // What an older player still had to say no longer matters.
        fun ifCurrent(action: () -> Unit) = if (player === created) action() else Unit
        created.setAudioAttributes(attributes)
        created.setOnErrorListener { _, _, _ -> ifCurrent(::fail); true }
        created.setOnPreparedListener {
            ifCurrent {
                val position = state.value.positionMs.takeIf { shownBefore } ?: trim?.startMs ?: 0
                shownBefore = true
                mutable.value = ClipState(ready = true)
                show(position)
            }
        }
        created.setOnSeekCompleteListener {
            ifCurrent {
                seeking = false
                next?.let { position -> next = null; show(position) }
            }
        }
        created.setOnCompletionListener { ifCurrent(::stopAtTheEnd) }
        try {
            created.setDataSource(file.fileDescriptor)
            created.setSurface(surface)
            created.prepareAsync()
        } catch (_: IOException) {
            fail()
        } catch (_: RuntimeException) {
            fail()
        }
    }

    /** Shows the edge that moved. */
    fun setTrim(value: Trim) {
        val before = trim
        trim = value
        if (before == value) return
        pause()
        val position = if (before?.startMs == value.startMs) value.endMs else value.startMs
        if (state.value.ready) show(position) else if (shownBefore) mutable.value = state.value.copy(positionMs = position)
    }

    fun play() {
        val part = trim ?: return
        if (!state.value.ready || state.value.playing) return
        if (state.value.positionMs !in part.startMs until part.endMs - NEARLY_MS) show(part.startMs)
        // Without the focus something more important is being heard, for example a call.
        if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return
        player?.start()
        mutable.value = state.value.copy(playing = true)
    }

    fun pause() {
        if (!state.value.playing) return
        player?.pause()
        audio.abandonAudioFocusRequest(focus)
        mutable.value = state.value.copy(playing = false)
    }

    fun tick() {
        // During a change of position the player still tells the old one.
        if (!state.value.playing || seeking) return
        val position = (player ?: return).currentPosition.toLong()
        if (position >= (trim ?: return).endMs) stopAtTheEnd() else mutable.value = state.value.copy(positionMs = position)
    }

    fun release() {
        ended = true
        pause()
        mutable.value = ClipState(failed = true)
        player?.release()
        player = null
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
            player?.seekTo(position, MediaPlayer.SEEK_CLOSEST)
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
