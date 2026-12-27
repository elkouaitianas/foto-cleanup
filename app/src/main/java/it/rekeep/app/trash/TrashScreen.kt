package it.rekeep.app.trash

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import it.rekeep.app.R
import it.rekeep.app.dashboard.Action
import it.rekeep.app.DetailText
import it.rekeep.app.InfoPanel
import it.rekeep.app.dashboard.SecondaryAction
import it.rekeep.app.dashboard.countText
import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.index.MediaKind
import it.rekeep.app.review.Announced
import it.rekeep.app.review.Heading
import it.rekeep.app.review.LoadPreview
import it.rekeep.app.review.PAGE_PADDING
import it.rekeep.app.review.Preview
import it.rekeep.app.review.sizeText

/** The access to the location inside the files, which the system asks for on its own. */
internal class LocationAccess(val granted: Boolean, val refused: Boolean, val ask: () -> Unit, val openSettings: () -> Unit)

/** On the home screen, when there is something to move or to restore. */
@Composable
internal fun TrashPanel(marked: List<IndexedMedia>, state: TrashState, open: () -> Unit) {
    if (marked.isEmpty() && state.inBin.isEmpty()) return
    InfoPanel(stringResource(R.string.bin_title)) {
        if (marked.isNotEmpty()) MarkedCount(marked)
        if (state.inBin.isNotEmpty()) DetailText(countText(R.plurals.bin_holds, state.inBin.size.toLong()))
        SecondaryAction(R.string.bin_open, open)
    }
}

@Composable
internal fun TrashScreen(
    state: TrashState,
    marked: List<IndexedMedia>,
    session: TrashSession,
    location: LocationAccess,
    preview: LoadPreview,
) {
    BackHandler { session.close() }
    Box(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).safeDrawingPadding(),
        contentAlignment = Alignment.TopCenter,
    ) {
        LazyColumn(
            Modifier.widthIn(max = 560.dp).fillMaxWidth().testTag(BIN_TAG),
            contentPadding = PAGE_PADDING,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton({ session.close() }, Modifier.heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.review_back))
                    }
                    Heading(stringResource(R.string.bin_title))
                    if (!session.supported) DetailText(stringResource(R.string.bin_unsupported)) else {
                        Step(state.step, session)
                        if (state.step.isAtRest()) Marks(marked, state.step, session, location)
                    }
                }
            }
            if (session.supported && state.step.isAtRest() && state.inBin.isNotEmpty()) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Heading(stringResource(R.string.bin_restore_title))
                        DetailText(stringResource(R.string.bin_restore_hint))
                        SecondaryAction(R.string.bin_restore_all) { session.restore(state.inBin) }
                    }
                }
                itemsIndexed(state.inBin, key = { _, it -> "${it.media.volume}/${it.media.id}" }) { index, entry ->
                    InBin(index, entry, session, preview)
                }
            }
        }
    }
}

private fun TrashStep.isAtRest() =
    this !is TrashStep.Checking && this !is TrashStep.Asking && this != TrashStep.Verifying

@Composable
private fun Step(step: TrashStep, session: TrashSession) {
    when (step) {
        TrashStep.Idle -> Unit
        is TrashStep.Checking -> {
            Announced(stringResource(R.string.bin_checking))
            if (step.total == 0) LinearProgressIndicator(Modifier.fillMaxWidth()) else {
                LinearProgressIndicator({ step.done.toFloat() / step.total }, Modifier.fillMaxWidth())
                DetailText(stringResource(R.string.review_comparing, step.done, step.total))
            }
        }
        is TrashStep.Checked -> Checked(step.marks)
        is TrashStep.Asking -> Announced(stringResource(R.string.bin_asking))
        TrashStep.Verifying -> Announced(stringResource(R.string.bin_verifying))
        is TrashStep.Moved -> {
            Announced(
                if (step.count == 0) stringResource(R.string.bin_refused)
                else countText(R.plurals.bin_moved, step.count.toLong()),
            )
            if (step.count > 0 && step.notMoved > 0) DetailText(countText(R.plurals.bin_not_moved, step.notMoved.toLong()))
            if (step.unsafe.isNotEmpty()) InfoPanel(stringResource(R.string.bin_unsafe_title)) {
                DetailText(countText(R.plurals.bin_unsafe, step.unsafe.size.toLong()))
                Action(R.string.bin_unsafe_restore) { session.restore(step.unsafe) }
            }
        }
        is TrashStep.Restored -> {
            Announced(
                if (step.count == 0) stringResource(R.string.bin_restore_refused)
                else countText(R.plurals.bin_restored, step.count.toLong()),
            )
            if (step.count > 0 && step.notRestored > 0) {
                DetailText(countText(R.plurals.bin_not_restored, step.notRestored.toLong()))
            }
        }
        is TrashStep.Failed ->
            Announced(stringResource(if (step.asked) R.string.bin_failed_after else R.string.bin_failed))
    }
}

@Composable
private fun Checked(marks: CheckedMarks) {
    val leaving = marks.leaving
    Announced(
        if (leaving.isEmpty()) stringResource(R.string.bin_nothing)
        else pluralStringResource(R.plurals.bin_ready, leaving.size, leaving.size, sizeText(leaving.sumOf { it.media.size ?: 0 })),
    )
    if (marks.staying.isEmpty()) return
    val reasons = marks.staying.groupingBy { it.second }.eachCount().toSortedMap()
    InfoPanel(stringResource(R.string.bin_staying)) {
        reasons.forEach { (reason, count) -> DetailText(countText(reason.text(), count.toLong())) }
    }
}

@Composable
private fun Marks(marked: List<IndexedMedia>, step: TrashStep, session: TrashSession, location: LocationAccess) {
    if (marked.isEmpty()) {
        DetailText(stringResource(R.string.bin_no_marks))
        return
    }
    MarkedCount(marked)
    if (!location.granted) InfoPanel(stringResource(R.string.location_title)) {
        DetailText(stringResource(R.string.location_reason))
        DetailText(stringResource(R.string.location_without))
        SecondaryAction(R.string.location_ask, location.ask)
        if (location.refused) SecondaryAction(R.string.access_settings, location.openSettings)
    }
    DetailText(stringResource(R.string.bin_hint))
    if (marked.size > TrashSession.MAX_ITEMS) DetailText(stringResource(R.string.bin_batches, TrashSession.MAX_ITEMS))
    val ready = (step as? TrashStep.Checked)?.marks?.leaving?.isNotEmpty() == true
    Action(if (ready) R.string.bin_move_rest else R.string.bin_move, session::move)
}

@Composable
private fun MarkedCount(marked: List<IndexedMedia>) = DetailText(pluralStringResource(
    R.plurals.review_marked, marked.size, marked.size, sizeText(marked.sumOf { it.size ?: 0 }),
))

@Composable
private fun InBin(index: Int, entry: TrashEntry, session: TrashSession, preview: LoadPreview) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.size(96.dp)) { Preview(entry.media, THUMBNAIL_PIXELS, ContentScale.Crop, preview) }
        val kind = stringResource(if (entry.media.kind == MediaKind.VIDEO) R.string.kind_video else R.string.kind_photo)
        DetailText("${index + 1} · $kind · ${sizeText(entry.media.size)}")
        OutlinedButton({ session.restore(listOf(entry)) }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(stringResource(R.string.bin_restore_one, index + 1))
        }
    }
}

@StringRes
internal fun StayReason.text(): Int = when (this) {
    StayReason.CHANGED -> R.plurals.stay_changed
    StayReason.UNREADABLE -> R.plurals.stay_unreadable
    StayReason.LAST_COPY -> R.plurals.stay_last_copy
    StayReason.NO_COPY -> R.plurals.stay_no_copy
    StayReason.LOCATION -> R.plurals.stay_location
}

internal const val BIN_TAG = "bin"
private const val THUMBNAIL_PIXELS = 320
