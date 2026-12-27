package it.rekeep.app.dashboard

import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import it.rekeep.app.DetailText
import it.rekeep.app.InfoPanel
import it.rekeep.app.R
import it.rekeep.app.permissions.MediaAccess
import it.rekeep.app.permissions.MediaAccessStatus
import it.rekeep.app.work.ScanIssue
import it.rekeep.app.work.ScanState
import it.rekeep.app.work.ScanStatus
import it.rekeep.app.work.ScanTotals

internal class ScanActions(
    val requestAccess: () -> Unit,
    val openSettings: () -> Unit,
    val start: () -> Unit,
    val pause: () -> Unit,
    val retry: () -> Unit,
)

/** [scan] is null until WorkManager reports the persisted state. */
@Composable
internal fun ScanDashboard(
    access: MediaAccess,
    scan: ScanState?,
    offerSettings: Boolean,
    actions: ScanActions,
) {
    InfoPanel(stringResource(R.string.gallery_title)) {
        DetailText(stringResource(scopeText(access)))
        if (!access.canRead) {
            Action(R.string.access_allow, actions.requestAccess)
            if (offerSettings) {
                DetailText(stringResource(R.string.access_settings_hint))
                SecondaryAction(R.string.access_settings, actions.openSettings)
            }
            return@InfoPanel
        }
        if (scan != null) ScanStatusContent(access, scan, actions)
        if (access.status == MediaAccessStatus.PARTIAL) {
            SecondaryAction(R.string.access_change, actions.requestAccess)
        }
    }
}

@Composable
private fun ScanStatusContent(access: MediaAccess, scan: ScanState, actions: ScanActions) {
    // Only the state is announced. Announcing every page would keep TalkBack talking.
    Text(
        text = stringResource(statusText(scan)),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyLarge,
        fontWeight = FontWeight.SemiBold,
        color = if (scan.status == ScanStatus.FAILED) {
            MaterialTheme.colorScheme.error
        } else {
            MaterialTheme.colorScheme.primary
        },
    )
    when (scan.status) {
        ScanStatus.IDLE -> Action(R.string.scan_start, actions.start)
        ScanStatus.QUEUED -> SecondaryAction(R.string.scan_pause, actions.pause)
        ScanStatus.RUNNING -> {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            DetailText(countText(R.plurals.scan_processed, scan.processed))
            SecondaryAction(R.string.scan_pause, actions.pause)
        }
        ScanStatus.PAUSED -> Action(R.string.scan_resume, actions.start)
        ScanStatus.FAILED -> Action(R.string.scan_retry, actions.retry)
        ScanStatus.COMPLETE -> {
            scan.totals?.let { Totals(access, it) }
            scan.completedAt?.let { DetailText(stringResource(R.string.scan_completed_at, dateText(it))) }
            SecondaryAction(R.string.scan_update, actions.start)
        }
    }
}

/** Omits media kinds outside the current scope, because zero would read as an empty gallery. */
@Composable
private fun Totals(access: MediaAccess, totals: ScanTotals) {
    if (access.photos || access.selected) Total(R.plurals.photo_count, totals.photoCount, totals.photoBytes)
    if (access.videos || access.selected) Total(R.plurals.video_count, totals.videoCount, totals.videoBytes)
}

@Composable
private fun Total(count: Int, value: Long, bytes: Long) {
    Column(Modifier.semantics(mergeDescendants = true) {}) {
        Text(countText(count, value), style = MaterialTheme.typography.titleLarge)
        DetailText(Formatter.formatFileSize(LocalContext.current, bytes))
    }
}

@Composable
internal fun countText(plural: Int, value: Long): String =
    pluralStringResource(plural, value.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), value)

@Composable
private fun dateText(time: Long): String = DateUtils.formatDateTime(
    LocalContext.current,
    time,
    DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_SHOW_TIME,
)

@Composable
internal fun Action(@StringRes label: Int, onClick: () -> Unit) {
    Button(onClick, Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(stringResource(label)) }
}

@Composable
internal fun SecondaryAction(@StringRes label: Int, onClick: () -> Unit) {
    OutlinedButton(onClick, Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(stringResource(label)) }
}

internal val MediaAccess.canRead: Boolean get() = photos || videos || selected

@StringRes
internal fun scopeText(access: MediaAccess): Int = when {
    access.photos && access.videos -> R.string.scope_all
    access.photos && access.selected -> R.string.scope_photos_and_selected_videos
    access.videos && access.selected -> R.string.scope_videos_and_selected_photos
    access.photos -> R.string.scope_photos
    access.videos -> R.string.scope_videos
    access.selected -> R.string.scope_selected
    access.status == MediaAccessStatus.REVOKED -> R.string.scope_revoked
    else -> R.string.scope_denied
}

@StringRes
internal fun statusText(scan: ScanState): Int = when (scan.status) {
    ScanStatus.IDLE -> R.string.scan_idle
    ScanStatus.QUEUED -> R.string.scan_queued
    ScanStatus.RUNNING -> R.string.scan_running
    ScanStatus.PAUSED -> R.string.scan_paused
    ScanStatus.COMPLETE -> R.string.scan_complete
    ScanStatus.FAILED -> when (scan.issue) {
        ScanIssue.ACCESS_CHANGED -> R.string.issue_access
        ScanIssue.VOLUME_CHANGED -> R.string.issue_volume
        ScanIssue.SOURCE_UNAVAILABLE, null -> R.string.issue_source
    }
}
