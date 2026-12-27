package it.rekeep.app.work

import android.annotation.SuppressLint
import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import it.rekeep.app.index.ReKeepIndexDatabase
import it.rekeep.app.media.MediaCoverage
import it.rekeep.app.media.MediaKind
import it.rekeep.app.media.MediaReadException
import it.rekeep.app.media.MediaStoreSource
import it.rekeep.app.permissions.MediaAccess
import it.rekeep.app.permissions.MediaPermissions
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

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
        if (access.becameSelective()) pause()
        refreshes.update { it + 1 }
        background.launch {
            if (forgetHiddenMedia()) refreshes.update { it + 1 }
        }
    }

    /** Returns whether an earlier result is no longer valid. A failure is repeated on the next return. */
    private suspend fun forgetHiddenMedia(): Boolean = IndexScanWorker.running.withLock {
        val grants = access.grants()
        if ((grants.photos && grants.videos) || !ReKeepIndexDatabase.exists(app)) return false
        val before = access.indexEpoch()
        try {
            val database = ReKeepIndexDatabase.open(app)
            try {
                IndexPruner(MediaStoreSource(app), database.indexDao(), access::grants, access::invalidateResults).prune()
            } finally {
                database.close()
            }
        } catch (stop: CancellationException) {
            throw stop
        } catch (_: Exception) {
            // The gallery cannot be read now or the index cannot be written. Nothing here may close the app.
        }
        access.indexEpoch() != before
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
        // Results saved before the epoch existed belong to an index that was never pruned.
        if (output.getString(INDEX_EPOCH).orEmpty() != access.indexEpoch()) {
            return ScanState(ScanStatus.FAILED, issue = ScanIssue.ACCESS_CHANGED)
        }
        try {
            val source = MediaStoreSource(app)
            val volumes = source.volumes()
            if (volumes.isEmpty() || output.getString(VOLUMES) != volumes.signature()) {
                return ScanState(ScanStatus.FAILED, issue = ScanIssue.VOLUME_CHANGED)
            }
            if (output.getString(SELECTION).orEmpty() != source.selectionDigest(volumes, access.grants())) {
                return ScanState(ScanStatus.FAILED, issue = ScanIssue.ACCESS_CHANGED)
            }
        } catch (_: MediaReadException.AccessChanged) {
            return ScanState(ScanStatus.FAILED, issue = ScanIssue.ACCESS_CHANGED)
        } catch (_: MediaReadException) {
            return ScanState(ScanStatus.FAILED, issue = ScanIssue.SOURCE_UNAVAILABLE)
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
        val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}

internal class ScanAccess(private val context: Context) {
    private val preferences = context.getSharedPreferences("scan_access", Context.MODE_PRIVATE)

    fun grants(): MediaAccess = MediaPermissions.read(context)

    // The last separator keeps the results that earlier versions saved with full access.
    fun currentKey(grants: MediaAccess = grants()): String = "${grants.photos}|${grants.videos}|${grants.selected}|"

    /** Whether the grants changed since the last call and now depend on a selection. */
    fun becameSelective(): Boolean {
        val grants = grants()
        val key = currentKey(grants)
        if (preferences.getString(LAST_KEY, null) == key) return false
        preferences.edit().putString(LAST_KEY, key).apply()
        return MediaKind.entries.any { grants.coverage(it) == MediaCoverage.SELECTED }
    }

    /** Changes when rows are removed from the index because the user withdrew the access to them. */
    fun indexEpoch(): String = preferences.getString(EPOCH, null).orEmpty()

    /** Written at once: the process can end before the rows are removed, but never the other way round. */
    @SuppressLint("ApplySharedPref")
    fun invalidateResults() {
        preferences.edit().putString(EPOCH, UUID.randomUUID().toString()).commit()
        invalidations.update { it + 1 }
    }

    companion object {
        private const val LAST_KEY = "last_key"
        private const val EPOCH = "index_epoch"

        /** Changes with [indexEpoch] while the process lives. */
        val invalidations = MutableStateFlow(0L)
    }
}

internal fun Set<String>.signature(): String = sorted().joinToString("|")

internal const val SCAN_WORK_NAME = "media-index-scan"
private const val ACCESS_TAG = "scan-access:"
internal const val ACCESS_KEY = "access"
internal const val VOLUMES = "volumes"
internal const val SELECTION = "selection"
internal const val INDEX_EPOCH = "index_epoch"
internal const val PROCESSED = "processed"
internal const val ISSUE = "issue"
internal const val COMPLETED_AT = "completed_at"
internal const val PHOTO_COUNT = "photo_count"
internal const val VIDEO_COUNT = "video_count"
internal const val PHOTO_BYTES = "photo_bytes"
internal const val VIDEO_BYTES = "video_bytes"
