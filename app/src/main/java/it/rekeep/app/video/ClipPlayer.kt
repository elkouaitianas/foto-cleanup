package it.rekeep.app.video

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.ParcelFileDescriptor
import android.view.Surface
import androidx.core.content.ContextCompat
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
    /** Another app needs the sound now, for example for a call. */
    val silenced: Boolean = false,
)

/** Shows only the chosen part. Use it from the main thread, and call [tick] often while it plays. */
internal class ClipPlayer(
    private val context: Context,
    private val file: ParcelFileDescriptor,
    private val info: VideoInfo,
) {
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

    private val unplugged = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = pause()
    }

    /** Null without a surface to draw on. */
    private var player: MediaPlayer? = null
    private var ended = false

    /** False while playing means that the player is still going to the right moment. */
    private var started = false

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
                // Also what was asked before, and after a change of surface the same moment again.
                val position = state.value.positionMs
                mutable.value = ClipState(ready = true)
                show(position)
            }
        }
        created.setOnSeekCompleteListener {
            ifCurrent {
                seeking = false
                val position = next
                next = null
                if (position != null) show(position) else if (state.value.playing && !started) start(created)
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
        if (state.value.ready) show(position) else mutable.value = state.value.copy(positionMs = position)
    }

    fun play() {
        val part = trim ?: return
        if (!state.value.ready || state.value.playing) return
        // Without the focus something more important is being heard, for example a call.
        if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            mutable.value = state.value.copy(silenced = true)
            return
        }
        // Without the headphones the sound would go on from the loudspeaker.
        ContextCompat.registerReceiver(
            context, unplugged, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        mutable.value = state.value.copy(playing = true, silenced = false)
        val position = state.value.positionMs
        if (position !in part.startMs until part.endMs - NEARLY_MS) show(part.startMs)
        // The image on the screen can be older than the moment to hear.
        else if (position > last) show(position)
        // Otherwise it would first be heard from where it was, which can be the end.
        if (!seeking) player?.let(::start)
    }

    /** Nobody tells when the sound is free again. */
    fun forgetSilence() {
        mutable.value = state.value.copy(silenced = false)
    }

    fun pause() {
        if (!state.value.playing) return
        // Android refuses to pause what never started.
        if (started) player?.pause()
        started = false
        leaveAudio()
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
        // Android also tells the end when a video that is not playing is shown at its last moment.
        if (!state.value.playing) return
        pause()
        trim?.let { show(it.startMs) }
    }

    private fun show(position: Long) {
        if (!state.value.ready) return
        mutable.value = state.value.copy(positionMs = position)
        if (seeking) next = position else {
            seeking = true
            // The sound can go on after the last image, but then there is nothing to show.
            val moment = if (state.value.playing) position else minOf(position, last)
            // The nearest frame, and not the nearest one that is easy to decode.
            player?.seekTo(moment, MediaPlayer.SEEK_CLOSEST)
        }
    }

    private fun start(player: MediaPlayer) {
        player.start()
        started = true
    }

    private fun leaveAudio() {
        audio.abandonAudioFocusRequest(focus)
        context.unregisterReceiver(unplugged)
    }

    private fun fail() {
        if (state.value.playing) leaveAudio()
        started = false
        mutable.value = ClipState(failed = true)
    }

    /** After the last image Android has nothing to show, and leaves the one before. */
    private val last = info.lastImageMs ?: (info.durationMs - NEARLY_MS).coerceAtLeast(0)

    private companion object {
        const val NEARLY_MS = 100
    }
}
