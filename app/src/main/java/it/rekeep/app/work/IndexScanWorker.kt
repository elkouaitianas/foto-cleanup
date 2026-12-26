package it.rekeep.app.work

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import it.rekeep.app.index.ReKeepIndexDatabase
import it.rekeep.app.media.MediaReadException
import it.rekeep.app.media.MediaStoreSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class IndexScanWorker(context: Context, parameters: WorkerParameters) :
    CoroutineWorker(context, parameters) {

    // WorkManager can start the next scan while a stopped one is still closing the index. Pruning waits too.
    override suspend fun doWork(): Result = running.withLock { scan() }

    private suspend fun scan(): Result = withContext(Dispatchers.IO) {
        val access = ScanAccess(applicationContext)
        val requestedKey = inputData.getString(ACCESS_KEY)
        try {
            val database = ReKeepIndexDatabase.open(applicationContext)
            try {
                val source = MediaStoreSource(applicationContext)
                IndexPruner(source, database.indexDao(), access::grants, access::invalidateResults).prune()
                val scanner = IndexScanner(
                    source,
                    database.indexDao(),
                    access = {
                        val grants = access.grants()
                        if (access.currentKey(grants) != requestedKey) throw MediaReadException.AccessChanged()
                        grants
                    },
                )
                val report = scanner.scan { processed -> setProgress(workDataOf(PROCESSED to processed)) }
                if (access.currentKey() != requestedKey) throw MediaReadException.AccessChanged()
                Result.success(workDataOf(
                    ACCESS_KEY to requestedKey,
                    VOLUMES to report.volumes.signature(),
                    SELECTION to report.selection,
                    INDEX_EPOCH to access.indexEpoch(),
                    PROCESSED to report.processed,
                    COMPLETED_AT to System.currentTimeMillis(),
                    PHOTO_COUNT to report.totals.photoCount,
                    VIDEO_COUNT to report.totals.videoCount,
                    PHOTO_BYTES to report.totals.photoBytes,
                    VIDEO_BYTES to report.totals.videoBytes,
                ))
            } finally {
                database.close()
            }
        } catch (_: MediaReadException.AccessChanged) {
            failed(ScanIssue.ACCESS_CHANGED)
        } catch (_: MediaReadException.VolumeUnavailable) {
            retryOrFail(ScanIssue.VOLUME_CHANGED)
        } catch (_: MediaReadException) {
            retryOrFail(ScanIssue.SOURCE_UNAVAILABLE)
        }
    }

    private fun retryOrFail(issue: ScanIssue): Result =
        if (runAttemptCount < 2) Result.retry() else failed(issue)

    private fun failed(issue: ScanIssue): Result = Result.failure(workDataOf(ISSUE to issue.name))

    internal companion object {
        val running = Mutex()
    }
}
