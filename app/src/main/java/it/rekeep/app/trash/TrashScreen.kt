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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalView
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
import it.rekeep.app.review.WholeGroups
import it.rekeep.app.review.missingTexts
import it.rekeep.app.review.sizeText

/** The access to the location inside the files, which the system asks for on its own. */
internal class LocationAccess(val granted: Boolean, val refused: Boolean, val ask: () -> Unit, val openSettings: () -> Unit)

@Composable
internal fun LocationPanel(location: LocationAccess, @StringRes without: Int) = InfoPanel(stringResource(R.string.location_title)) {
    DetailText(stringResource(R.string.location_reason))
    DetailText(stringResource(without))
    SecondaryAction(R.string.location_ask, location.ask)
    if (location.refused) SecondaryAction(R.string.access_settings, location.openSettings)
}

/** On the home screen, when there is something to move or to restore. */
@Composable
internal fun TrashPanel(marked: List<IndexedMedia>, state: TrashState, open: () -> Unit) {
    if (marked.isEmpty() && state.inBin.isEmpty() && !state.listLost) return
    InfoPanel(stringResource(R.string.bin_title)) {
        if (marked.isNotEmpty()) MarkedCount(marked)
        if (state.inBin.isNotEmpty()) DetailText(countText(R.plurals.bin_holds, state.inBin.size.toLong()))
        if (state.atRisk.isNotEmpty()) DetailText(countText(R.plurals.bin_unsafe, state.atRisk.size.toLong()))
        if (state.listLost) DetailText(stringResource(R.string.bin_list_lost))
        SecondaryAction(R.string.bin_open, open)
    }
}

@Composable
internal fun TrashScreen(
    state: TrashState,
    marked: List<IndexedMedia>,
    session: TrashSession,
    location: LocationAccess,
    unmark: (List<IndexedMedia>) -> Unit,
    preview: LoadPreview,
    wholeGroups: Int = 0,
) {
    BackHandler { session.close() }
    if (state.step is TrashStep.Checking) KeepScreenOn()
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
                        Step(state.step)
                        if (state.step.isAtRest()) {
                            AtRisk(state, session)
                            Away(state, session)
                            Marks(marked, wholeGroups, state.step, session, location, unmark)
                        }
                    }
                }
            }
            if (session.supported && state.step.isAtRest() && state.inBin.isNotEmpty()) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Heading(stringResource(R.string.bin_restore_title))
                        DetailText(stringResource(R.string.bin_restore_hint))
                        if (state.inBin.size > TrashSession.MAX_ITEMS) Batches()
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

/** Long videos take longer to read than the screen stays on, and the system asks only while ReKeep is visible. */
@Composable
internal fun KeepScreenOn() {
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
}

private fun TrashStep.isAtRest() =
    this !is TrashStep.Checking && this !is TrashStep.Asking && this != TrashStep.Verifying

@Composable
private fun Step(step: TrashStep) {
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
            Announced(outcome(
                if (step.count + step.unknown == 0) R.string.bin_refused else null,
                R.plurals.bin_moved to step.count, R.plurals.bin_not_moved to step.notMoved,
                R.plurals.bin_unknown to step.unknown,
            ))
        }
        is TrashStep.Restored -> {
            Announced(outcome(
                if (step.count + step.unknown == 0) R.string.bin_restore_refused else null,
                R.plurals.bin_restored to step.count, R.plurals.bin_not_restored to step.notRestored,
                R.plurals.bin_restore_unknown to step.unknown,
            ))
        }
        is TrashStep.Failed ->
            Announced(stringResource(if (step.asked) R.string.bin_failed_after else R.string.bin_failed))
    }
}

/** One text, so that TalkBack reads the whole outcome. */
@Composable
private fun outcome(@StringRes nothing: Int?, vararg counts: Pair<Int, Int>): String =
    if (nothing != null) stringResource(nothing)
    else counts.filter { (_, count) -> count > 0 }.map { (text, count) -> countText(text, count.toLong()) }.joinToString("\n")

/** Stays until the files are restored, or the other copy is back. */
@Composable
private fun AtRisk(state: TrashState, session: TrashSession) {
    if (state.listLost) DetailText(stringResource(R.string.bin_list_lost))
    if (state.atRisk.isNotEmpty()) InfoPanel(stringResource(R.string.bin_unsafe_title)) {
        DetailText(countText(R.plurals.bin_unsafe, state.atRisk.size.toLong()))
        Action(R.string.bin_unsafe_restore) { session.restore(state.atRisk) }
    }
}

/** Without this a lost card would hold the copy that stayed forever. */
@Composable
private fun Away(state: TrashState, session: TrashSession) {
    if (state.away.isNotEmpty()) InfoPanel(stringResource(R.string.bin_away_title)) {
        DetailText(countText(R.plurals.bin_away, state.away.size.toLong()))
        DetailText(stringResource(R.string.bin_forget_hint))
        SecondaryAction(R.string.bin_forget) { session.forget(state.away) }
    }
}

@Composable
private fun Checked(marks: CheckedMarks) {
    val leaving = marks.leaving
    Announced(
        if (leaving.isEmpty()) stringResource(R.string.bin_nothing)
        else pluralStringResource(R.plurals.bin_ready, leaving.size, leaving.size, sizeText(leaving.sumOf { it.media.size ?: 0 })) +
            "\n" + stringResource(R.string.bin_not_asked),
    )
    val missing = missingTexts(marks.missing)
    if (missing.isNotEmpty() || marks.unsure > 0) InfoPanel(stringResource(R.string.bin_incomplete_title)) {
        if (missing.isNotEmpty()) DetailText(stringResource(R.string.bin_incomplete))
        if (marks.unsure > 0) DetailText(countText(R.plurals.bin_unsure, marks.unsure.toLong()))
        missing.forEach { DetailText(stringResource(it)) }
    }
    if (marks.staying.isEmpty()) return
    val reasons = marks.staying.groupingBy { it.second }.eachCount().toSortedMap()
    InfoPanel(stringResource(R.string.bin_staying)) {
        reasons.forEach { (reason, count) -> DetailText(countText(reason.text(), count.toLong())) }
    }
}

@Composable
private fun Marks(
    marked: List<IndexedMedia>,
    wholeGroups: Int,
    step: TrashStep,
    session: TrashSession,
    location: LocationAccess,
    unmark: (List<IndexedMedia>) -> Unit,
) {
    if (marked.isEmpty()) {
        DetailText(stringResource(R.string.bin_no_marks))
        return
    }
    MarkedCount(marked)
    WholeGroups(wholeGroups)
    if (!location.granted) LocationPanel(location, R.string.location_without)
    DetailText(stringResource(R.string.bin_hint))
    if (marked.size > TrashSession.MAX_ITEMS) Batches()
    val ready = (step as? TrashStep.Checked)?.marks?.leaving?.isNotEmpty() == true
    Action(if (ready) R.string.bin_move_rest else R.string.bin_move, session::move)
    val staying = (step as? TrashStep.Checked)?.marks?.staying.orEmpty().map { it.first }
    if (staying.isNotEmpty()) SecondaryAction(R.string.bin_unmark_staying) {
        session.forgetCheck()
        unmark(staying)
    }
    SecondaryAction(R.string.bin_unmark) {
        session.forgetCheck()
        unmark(marked)
    }
}

@Composable
private fun Batches() = DetailText(stringResource(R.string.bin_batches, TrashSession.MAX_ITEMS))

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
    StayReason.COPY_IN_BIN -> R.plurals.stay_copy_in_bin
}

internal const val BIN_TAG = "bin"
private const val THUMBNAIL_PIXELS = 320
