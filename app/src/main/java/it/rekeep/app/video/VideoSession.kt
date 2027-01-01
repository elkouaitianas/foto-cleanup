package it.rekeep.app.video

import it.rekeep.app.index.IndexedMedia
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface VideoReading {
    data class Found(val info: VideoInfo) : VideoReading

    /** Hidden, removed or modified since the scan, or on a card that is not here. */
    data object Gone : VideoReading

    /** It is there, but nothing on this device can read it as a video. */
    data object Unreadable : VideoReading

    /** A transport stream, as television recordings are. A part copied from it can have no visible images. */
    data object Stream : VideoReading

    /** Another app hid a part of it. The preview and the new video could show that part again, or not the same one. */
    data object Hidden : VideoReading
}

internal fun interface VideoSource {
    suspend fun read(media: IndexedMedia): VideoReading
}

sealed interface EditorStep {
    data object Reading : EditorStep

    data class Unavailable(val why: VideoReading) : EditorStep

    data class Editing(val info: VideoInfo, val trim: Trim, val quality: Quality) : EditorStep
}

data class EditorState(val media: IndexedMedia, val step: EditorStep = EditorStep.Reading)

/** The choices about one video. Nothing here writes a file. Call it from one thread, the one of [scope]. */
internal class VideoSession(private val scope: CoroutineScope, private val source: VideoSource) {
    private val mutable = MutableStateFlow<EditorState?>(null)

    /** Null when the editor is closed. */
    val state: StateFlow<EditorState?> = mutable.asStateFlow()

    private var reading: Job? = null

    fun open(media: IndexedMedia) {
        mutable.value = EditorState(media)
        read(media)
    }

    /** Returns false when it is not open. */
    fun close(): Boolean {
        reading?.cancel()
        return mutable.value.also { mutable.value = null } != null
    }

    /** The video can change or leave while the app is not on screen, or come back. */
    fun resume() {
        mutable.value?.let { read(it.media) }
    }

    fun move(edge: Edge, toMs: Long) = edit { it.copy(trim = it.info.moved(it.trim, edge, toMs)) }

    fun useWhole() = edit { it.copy(trim = it.info.whole) }

    fun choose(quality: Quality) = edit { if (quality in it.info.qualities()) it.copy(quality = quality) else it }

    private fun edit(change: (EditorStep.Editing) -> EditorStep.Editing) {
        val now = mutable.value ?: return
        val step = now.step as? EditorStep.Editing ?: return
        mutable.value = now.copy(step = change(step))
    }

    private fun read(media: IndexedMedia) {
        reading?.cancel()
        reading = scope.launch {
            val found = source.read(media)
            val now = mutable.value ?: return@launch
            mutable.value = now.copy(step = when (found) {
                // The same video keeps the choices.
                is VideoReading.Found -> (now.step as? EditorStep.Editing)?.takeIf { it.info == found.info }
                    ?: EditorStep.Editing(found.info, found.info.whole, Quality.ORIGINAL)
                VideoReading.Gone, VideoReading.Unreadable, VideoReading.Stream, VideoReading.Hidden -> EditorStep.Unavailable(found)
            })
        }
    }
}
