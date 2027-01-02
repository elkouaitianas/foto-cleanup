package it.rekeep.app.video

import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.os.Build
import android.os.ParcelFileDescriptor
import android.text.format.DateUtils
import android.view.Surface
import android.view.TextureView
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import it.rekeep.app.DetailText
import it.rekeep.app.InfoPanel
import it.rekeep.app.R
import it.rekeep.app.dashboard.Action
import it.rekeep.app.dashboard.SecondaryAction
import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.permissions.MediaPermissions
import it.rekeep.app.review.Announced
import it.rekeep.app.review.Heading
import it.rekeep.app.review.PAGE_PADDING
import it.rekeep.app.review.sizeText
import it.rekeep.app.trash.KeepScreenOn
import java.io.IOException
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal typealias OpenVideo = (media: IndexedMedia) -> ParcelFileDescriptor

@Composable
internal fun VideoScreen(
    state: EditorState,
    session: VideoSession,
    open: OpenVideo,
    export: ExportState,
    actions: ExportActions,
) {
    Box(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).safeDrawingPadding(),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            Modifier.widthIn(max = 560.dp).fillMaxWidth().testTag(EDITOR_TAG)
                .verticalScroll(rememberScrollState()).padding(PAGE_PADDING),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedButton({ session.close() }, Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.review_back))
            }
            Heading(stringResource(R.string.video_title))
            // On this page the button would seem to be about the choices below, so it is there only when it is.
            val shown = (state.step as? EditorStep.Editing)?.let { ExportRequest(state.media, it.info, it.trim, it.quality, false) }
            if (export != ExportState.Idle) ExportPanel(export, actions) { it == shown }
            // The choices of a running export cannot change.
            if (export !is ExportState.Running) when (val step = state.step) {
                EditorStep.Reading -> {
                    Announced(stringResource(R.string.video_reading))
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                is EditorStep.Unavailable ->
                    Announced(stringResource(when (step.why) {
                        VideoReading.Gone -> R.string.video_gone
                        VideoReading.Stream -> R.string.video_stream
                        VideoReading.Hidden -> R.string.video_hidden
                        else -> R.string.video_unreadable
                    }))
                is EditorStep.Editing -> Editor(state.media, step, session, open, actions)
            }
        }
    }
}

@Composable
private fun Editor(media: IndexedMedia, step: EditorStep.Editing, session: VideoSession, open: OpenVideo, actions: ExportActions) {
    var closed by remember(media, step.info) { mutableStateOf(false) }
    val player = rememberPlayer(media, step.info, open) { closed = true }
    val clip = player?.state?.collectAsState(context = Dispatchers.Main.immediate)?.value ?: ClipState(failed = closed)
    if (clip.playing) KeepScreenOn()
    LaunchedEffect(player, step.trim) { player?.setTrim(step.trim) }
    Images(step.info, player, clip.failed)
    Column(
        room(clip),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // One button, so that TalkBack stays on it.
        Action(if (clip.playing) R.string.video_pause else R.string.video_play) {
            if (clip.playing) player?.pause() else if (clip.ready) player?.play()
        }
        if (clip.silenced) {
            Announced(stringResource(R.string.video_silenced))
            LaunchedEffect(player) {
                delay(SILENCED_MS)
                player?.forgetSilence()
            }
        }
        DetailText(stringResource(R.string.video_position, timeText(clip.positionMs)))
    }
    Trimming(step, clip, session)
    Qualities(step, session)
    if (!step.info.hasImages(step.trim)) {
        DetailText(stringResource(R.string.export_only_sounds))
    } else if (step.changesSomething()) {
        val request = ExportRequest(media, step.info, step.trim, step.quality)
        Action(R.string.export_start) { player?.pause(); actions.start(request) }
        DetailText(stringResource(request.whatStaysOfTheQuality()))
    } else {
        DetailText(stringResource(R.string.export_nothing))
    }
    DetailText(stringResource(R.string.video_original_stays))
    DetailText(stringResource(if (keepsLocation(LocalContext.current)) R.string.export_location else R.string.export_no_location))
    DetailText(stringResource(R.string.export_date))
}

private fun EditorStep.Editing.changesSomething() = trim != info.whole || quality != Quality.ORIGINAL

@StringRes
private fun ExportRequest.whatStaysOfTheQuality() = when {
    videoBitrate() == null -> R.string.export_same_images
    quality == Quality.ORIGINAL -> R.string.export_encoded_again
    else -> R.string.export_less_quality
}

private fun keepsLocation(context: Context) =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || MediaPermissions.readsLocation(context)

internal class ExportActions(val start: (ExportRequest) -> Unit, val cancel: () -> Unit, val dismiss: () -> Unit)

/** Also on the home screen, because an export goes on without its page. */
@Composable
internal fun ExportPanel(state: ExportState, actions: ExportActions, offers: (ExportRequest) -> Boolean = { true }) {
    if (state == ExportState.Idle) return
    InfoPanel(stringResource(R.string.export_title)) {
        when (state) {
            is ExportState.Running -> {
                // Not the percentage, which TalkBack would read each time.
                Announced(stringResource(R.string.export_running))
                val percent = state.percent
                if (percent == null) LinearProgressIndicator(Modifier.fillMaxWidth()) else {
                    LinearProgressIndicator({ percent / 100f }, Modifier.fillMaxWidth())
                    DetailText(stringResource(R.string.export_percent, percent))
                }
                DetailText(stringResource(R.string.export_background))
                SecondaryAction(R.string.export_cancel, actions.cancel)
            }
            is ExportState.Done -> {
                Announced(stringResource(R.string.export_done, sizeText(state.bytes), sizeText(state.request.media.size)))
                DetailText(state.request.whichPart())
                DetailText(stringResource(R.string.export_done_original))
                SecondaryAction(R.string.export_dismiss, actions.dismiss)
            }
            is ExportState.Failed -> {
                Announced(stringResource(state.problem.text()))
                DetailText(stringResource(R.string.export_failed))
                state.silent?.let { silent ->
                    DetailText(silent.whichPart())
                    if (offers(silent)) {
                        DetailText(stringResource(R.string.export_try_without_sound))
                        SecondaryAction(R.string.export_without_sound) { actions.start(silent) }
                    } else DetailText(stringResource(R.string.export_other_choices))
                }
                SecondaryAction(R.string.export_dismiss, actions.dismiss)
            }
            ExportState.Idle -> Unit
        }
    }
}

@Composable
private fun ExportRequest.whichPart(): String {
    val date = media.dateModified?.let {
        DateUtils.formatDateTime(LocalContext.current, it * 1_000, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR)
    }
    val video = listOfNotNull(date, sizeText(media.size)).joinToString(", ")
    return stringResource(R.string.export_which_part, video, timeText(trim.startMs), timeText(trim.endMs))
}

@StringRes
private fun ExportProblem.text(): Int = when (this) {
    ExportProblem.SOURCE_CHANGED -> R.string.export_source_changed
    ExportProblem.NO_SPACE -> R.string.export_no_space
    ExportProblem.UNSUPPORTED -> R.string.export_unsupported
    ExportProblem.WRONG_RESULT -> R.string.export_wrong
    ExportProblem.NOT_SAVED -> R.string.export_not_saved
    ExportProblem.NO_SOUND -> R.string.export_no_sound
    ExportProblem.STOPPED -> R.string.export_stopped
}

/** Null until the file is open. It ends together with the page, and stops when the app leaves the screen. */
@Composable
private fun rememberPlayer(media: IndexedMedia, info: VideoInfo, open: OpenVideo, onFailure: () -> Unit): ClipPlayer? {
    val context = LocalContext.current
    var player by remember(media, info) { mutableStateOf<ClipPlayer?>(null) }
    LaunchedEffect(media, info) {
        // The player belongs to the main thread, also where Compose would go on from the one that opened the file.
        withContext(Dispatchers.Main.immediate) {
            var file: ParcelFileDescriptor? = null
            try {
                withContext(Dispatchers.IO) { file = open(media) }
                player = ClipPlayer(context.applicationContext, requireNotNull(file), info)
                file = null
                awaitCancellation()
            } catch (_: IOException) {
                // The next return to the app finds out what happened to the video.
                onFailure()
            } catch (_: RuntimeException) {
                // Also the access that was just taken away.
                onFailure()
            } finally {
                player?.release()
                // Left before the player took it.
                file?.let { left -> withContext(NonCancellable + Dispatchers.IO) { left.close() } }
            }
        }
    }
    val playing = player?.state?.collectAsState(context = Dispatchers.Main.immediate)?.value?.playing == true
    LaunchedEffect(player, playing) {
        while (playing) {
            player?.tick()
            delay(TICK_MS)
        }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(player, lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) player?.pause() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    return player
}

@Composable
private fun Images(info: VideoInfo, player: ClipPlayer?, failed: Boolean) {
    val description = stringResource(R.string.video_images)
    Box(Modifier.fillMaxWidth().heightIn(max = 360.dp), Alignment.Center) {
        val room = Modifier.aspectRatio(info.width.toFloat() / info.height, matchHeightConstraintsFirst = info.height > info.width)
        if (player == null || failed) Spacer(room) else key(player) { AndroidView(
            factory = { context ->
                TextureView(context).apply { surfaceTextureListener = SurfaceTo(player, this, info.rotation) }
            },
            modifier = room.semantics { contentDescription = description },
        ) }
        // With large text it can be taller than the images.
        Box(if (failed) Modifier else Modifier.unseen()) { Announced(stringResource(R.string.video_no_preview)) }
    }
}

private const val SILENCED_MS = 10_000L

private class SurfaceTo(
    private val player: ClipPlayer,
    private val view: TextureView,
    private val rotation: Int,
) : TextureView.SurfaceTextureListener {
    private var surface: Surface? = null

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        surface = Surface(texture).also(player::setSurface)
    }

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        player.setSurface(null)
        surface?.release()
        surface = null
        return true
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = checkRotation(texture)

    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = checkRotation(texture)

    /** Android 8.0 loses the rotation when it decodes without hardware. Android 8.1 does not. */
    private val forgets = Build.VERSION.SDK_INT == Build.VERSION_CODES.O && rotation != 0

    /** Not now, because the view is drawing, and again later, because this image can still be on its way. */
    private fun checkRotation(texture: SurfaceTexture) {
        if (forgets) for (delay in longArrayOf(0, SETTLE_MS)) {
            view.postDelayed({ if (view.surfaceTexture === texture) turnIfForgotten(texture) }, delay)
        }
    }

    private fun turnIfForgotten(texture: SurfaceTexture) {
        val matrix = FloatArray(16).also(texture::getTransformMatrix)
        // An image as it is in the file is only upside down. Before the first one nothing is.
        if (matrix[0] < 0.5f || matrix[5] > -0.5f) return
        val width = view.width.toFloat()
        val height = view.height.toFloat()
        val turn = Matrix().apply {
            setRotate(rotation.toFloat(), width / 2, height / 2)
            if (rotation % 180 != 0) postScale(width / height, height / width, width / 2, height / 2)
        }
        if (view.getTransform(null) == turn) return
        view.setTransform(turn)
        // The transform alone does not draw again the image that is already there.
        view.invalidate()
    }
}

/** The buttons do the same as the slider, one step at a time and with TalkBack. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Trimming(step: EditorStep.Editing, clip: ClipState, session: VideoSession) {
    val trim = step.trim
    InfoPanel(stringResource(R.string.video_trim)) {
        Announced(stringResource(
            R.string.video_part, timeText(trim.startMs), timeText(trim.endMs), timeText(trim.lengthMs),
        ))
        RangeSlider(
            value = trim.startMs.toFloat()..trim.endMs.toFloat(),
            onValueChange = { range ->
                // The slider also gives the edge that stays, not always with the exact same number.
                val start = range.start.roundToLong()
                val end = range.endInclusive.roundToLong()
                if (abs(start - trim.startMs) >= abs(end - trim.endMs)) session.move(Edge.START, start)
                else session.move(Edge.END, end)
            },
            valueRange = 0f..step.info.durationMs.toFloat(),
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Small(R.string.video_start_here, room(clip)) { if (clip.ready) session.move(Edge.START, clip.positionMs) }
            Small(R.string.video_end_here, room(clip)) { if (clip.ready) session.move(Edge.END, clip.positionMs) }
            Small(R.string.video_start_earlier) { session.move(Edge.START, trim.startMs - STEP_MS) }
            Small(R.string.video_start_later) { session.move(Edge.START, trim.startMs + STEP_MS) }
            Small(R.string.video_end_earlier) { session.move(Edge.END, trim.endMs - STEP_MS) }
            Small(R.string.video_end_later) { session.move(Edge.END, trim.endMs + STEP_MS) }
        }
        if (trim != step.info.whole) SecondaryAction(R.string.video_whole, session::useWhole)
    }
}

/** What needs the preview takes its room even without it, or what is below would move away from the finger. */
private fun room(clip: ClipState) = if (clip.ready) Modifier else Modifier.unseen()

private fun Modifier.unseen() = alpha(0f).focusProperties { canFocus = false }.clearAndSetSemantics {}

@Composable
private fun Small(@StringRes label: Int, modifier: Modifier = Modifier, onClick: () -> Unit) {
    OutlinedButton(onClick, modifier.heightIn(min = 48.dp)) { Text(stringResource(label)) }
}

@Composable
private fun Qualities(step: EditorStep.Editing, session: VideoSession) {
    val offered = remember(step.info) { step.info.qualities() }
    InfoPanel(stringResource(R.string.video_quality)) {
        Column(Modifier.selectableGroup()) {
            for (quality in offered) {
                val (width, height) = step.info.sides(quality)
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp)
                        .selectable(quality == step.quality, role = Role.RadioButton) { session.choose(quality) },
                    Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
                ) {
                    RadioButton(selected = quality == step.quality, onClick = null)
                    Column {
                        Text(stringResource(quality.text()), style = MaterialTheme.typography.bodyLarge)
                        DetailText(stringResource(
                            R.string.video_estimate, width, height, sizeText(step.info.estimate(step.trim, quality)),
                        ))
                    }
                }
            }
        }
        if (offered.size == 1) DetailText(stringResource(R.string.video_already_small))
        DetailText(stringResource(R.string.video_estimate_hint))
    }
}

@StringRes
private fun Quality.text(): Int = when (this) {
    Quality.ORIGINAL -> R.string.quality_original
    Quality.FULL_HD -> R.string.quality_full_hd
    Quality.HD -> R.string.quality_hd
    Quality.SD -> R.string.quality_sd
}

/** Minutes, seconds and tenths, with the hours only when needed. Rounded down, so that nothing seems longer. */
internal fun timeText(ms: Long, locale: Locale = Locale.getDefault()): String {
    val hours = ms / 3_600_000
    val minutes = ms / 60_000 % 60
    val seconds = ms / 1_000 % 60 + ms / 100 % 10 / 10.0
    return if (hours > 0) String.format(locale, "%d:%02d:%04.1f", hours, minutes, seconds)
    else String.format(locale, "%d:%04.1f", minutes, seconds)
}

private const val STEP_MS = 1_000L
private const val TICK_MS = 50L
private const val SETTLE_MS = 200L
internal const val EDITOR_TAG = "video-editor"
