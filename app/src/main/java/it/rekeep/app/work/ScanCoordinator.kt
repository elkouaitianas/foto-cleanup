package it.rekeep.app.work

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import it.rekeep.app.media.MediaReadException
import it.rekeep.app.media.MediaStoreSource
import it.rekeep.app.permissions.MediaAccess
import it.rekeep.app.permissions.MediaPermissions
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update

enum class ScanStatus { IDLE, QUEUED, RUNNING, PAUSED, COMPLETE, FAILED }

enum class ScanIssue { ACCESS_CHANGED, VOLUME_CHANGED, SOURCE_UNAVAILABLE }

data class ScanTotals(
    val photoCount: Long,
    val videoCount: Long,
    val photoBytes: Long,
    val videoBytes: Long,
)

data class ScanState(
    val status: ScanStatus,
    val processed: Long = 0,
    val totals: ScanTotals? = null,
    val issue: ScanIssue? = null,
    /** When the totals were read, in milliseconds. Null for scans made before this value was saved. */
    val completedAt: Long? = null,
)

class ScanCoordinator(context: Context) {
    private val app = context.applicationContext
    private val manager = WorkManager.getInstance(app)
    private val access = ScanAccess(app)

    fun observe(): Flow<ScanState> =
        manager.getWorkInfosForUniqueWorkFlow(SCAN_WORK_NAME)
            .combine(refreshes) { infos, _ ->
                stateOf(infos.firstOrNull { !it.state.isFinished } ?: infos.firstOrNull())
            }
            .flowOn(Dispatchers.IO)

    fun startOrResume() {
        val key = access.currentKey()
        val request = OneTimeWorkRequestBuilder<IndexScanWorker>()
            .addTag(ACCESS_TAG + key)
            .setInputData(workDataOf(ACCESS_KEY to key))
            // The outcome lives only here. By default WorkManager deletes it after one day.
            .keepResultsForAtLeast(KEEP_DAYS, TimeUnit.DAYS)
            .build()
        manager.enqueueUniqueWork(SCAN_WORK_NAME, ExistingWorkPolicy.KEEP, request)
    }

    fun pause() {
        manager.cancelUniqueWork(SCAN_WORK_NAME)
    }

    fun retry() = startOrResume()

    /** Refresh on returning to the UI and after the system permission dialog. */
    fun refreshAccess() {
        if (access.rotateSelection()) pause()
        refreshes.update { it + 1 }
    }

    private fun stateOf(info: WorkInfo?): ScanState {
        if (info == null) return ScanState(ScanStatus.IDLE)
        if (!info.state.isFinished && ACCESS_TAG + access.currentKey() !in info.tags) {
            return ScanState(ScanStatus.FAILED, issue = ScanIssue.ACCESS_CHANGED)
        }
        return when (info.state) {
            WorkInfo.State.BLOCKED, WorkInfo.State.ENQUEUED -> ScanState(ScanStatus.QUEUED)
            WorkInfo.State.RUNNING -> ScanState(
                ScanStatus.RUNNING,
                processed = info.progress.getLong(PROCESSED, 0),
            )
            WorkInfo.State.CANCELLED -> ScanState(ScanStatus.PAUSED)
            WorkInfo.State.FAILED -> ScanState(
                ScanStatus.FAILED,
                issue = ScanIssue.entries.firstOrNull { it.name == info.outputData.getString(ISSUE) }
                    ?: ScanIssue.SOURCE_UNAVAILABLE,
            )
            WorkInfo.State.SUCCEEDED -> completed(info)
        }
    }

    private fun completed(info: WorkInfo): ScanState {
        val output = info.outputData
        if (output.getString(ACCESS_KEY) != access.currentKey()) {
            return ScanState(ScanStatus.FAILED, issue = ScanIssue.ACCESS_CHANGED)
        }
        val volumes = try {
            MediaStoreSource(app).volumes().signature()
        } catch (_: MediaReadException) {
            return ScanState(ScanStatus.FAILED, issue = ScanIssue.SOURCE_UNAVAILABLE)
        }
        if (volumes.isEmpty() || output.getString(VOLUMES) != volumes) {
            return ScanState(ScanStatus.FAILED, issue = ScanIssue.VOLUME_CHANGED)
        }
        return ScanState(
            ScanStatus.COMPLETE,
            processed = output.getLong(PROCESSED, 0),
            totals = ScanTotals(
                photoCount = output.getLong(PHOTO_COUNT, 0),
                videoCount = output.getLong(VIDEO_COUNT, 0),
                photoBytes = output.getLong(PHOTO_BYTES, 0),
                videoBytes = output.getLong(VIDEO_BYTES, 0),
            ),
            completedAt = output.getLong(COMPLETED_AT, 0).takeIf { it > 0 },
        )
    }

    private companion object {
        const val KEEP_DAYS = 36_500L
        val refreshes = MutableStateFlow(0L)
    }
}

internal class ScanAccess(private val context: Context) {
    private val preferences = context.getSharedPreferences("scan_access", Context.MODE_PRIVATE)

    fun grants(): MediaAccess = MediaPermissions.read(context)

    fun currentKey(grants: MediaAccess = grants()): String {
        val selection = if (grants.usesSelection()) preferences.getString("selection_epoch", "") else ""
        return "${grants.photos}|${grants.videos}|${grants.selected}|$selection"
    }

    fun rotateSelection(): Boolean {
        if (!grants().usesSelection()) return false
        preferences.edit().putString("selection_epoch", UUID.randomUUID().toString()).apply()
        return true
    }

    private fun MediaAccess.usesSelection(): Boolean = selected && (!photos || !videos)
}

internal fun Set<String>.signature(): String = sorted().joinToString("|")

internal const val SCAN_WORK_NAME = "media-index-scan"
private const val ACCESS_TAG = "scan-access:"
internal const val ACCESS_KEY = "access"
internal const val VOLUMES = "volumes"
internal const val PROCESSED = "processed"
internal const val ISSUE = "issue"
internal const val COMPLETED_AT = "completed_at"
internal const val PHOTO_COUNT = "photo_count"
internal const val VIDEO_COUNT = "video_count"
internal const val PHOTO_BYTES = "photo_bytes"
internal const val VIDEO_BYTES = "video_bytes"
