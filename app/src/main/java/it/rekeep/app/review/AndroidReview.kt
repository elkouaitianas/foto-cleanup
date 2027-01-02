package it.rekeep.app.review

import android.app.Application
import android.content.Context
import android.util.AtomicFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import it.rekeep.app.categories.DuplicateFinder
import it.rekeep.app.categories.DuplicateReport
import it.rekeep.app.categories.MediaCategories
import it.rekeep.app.categories.MediaStoreContent
import it.rekeep.app.categories.VideoOrder
import it.rekeep.app.index.IndexDao
import it.rekeep.app.index.ReKeepIndexDatabase
import it.rekeep.app.media.MediaStoreSource
import it.rekeep.app.permissions.MediaPermissions
import it.rekeep.app.similarity.MediaStorePhotos
import it.rekeep.app.similarity.SimilarFinder
import it.rekeep.app.similarity.SimilarMemory
import it.rekeep.app.trash.AndroidTrashSource
import it.rekeep.app.trash.FileTrashLog
import it.rekeep.app.trash.Marked
import it.rekeep.app.trash.TrashSession
import it.rekeep.app.video.AndroidVideoSource
import it.rekeep.app.video.Exports
import it.rekeep.app.video.VideoSession
import it.rekeep.app.work.ScanAccess
import it.rekeep.app.work.ScanCoordinator
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Keeps the review while the screen is created again. */
class ReviewViewModel(app: Application) : AndroidViewModel(app) {
    internal val session = ReviewSession(viewModelScope, IndexReviewSource(app), FileReviewStore(app))
    internal val previews = Previews(app)
    internal val video = VideoSession(viewModelScope, AndroidVideoSource(app))
    internal val trash = TrashSession(viewModelScope, AndroidTrashSource(app), FileTrashLog(app), object : Marked {
        override suspend fun choices() = session.restored()
        override suspend fun moved(files: Set<MediaKey>, back: Set<MediaKey>) = session.moved(files, back)
    }, ScanCoordinator(app)::startOrResume)

    init {
        Exports.of(app).forgetUnfinished()
        // Not from the state of the scan, which can be the same before and after something leaves the index.
        viewModelScope.launch { ScanAccess.invalidations.collect { session.checkEpoch() } }
    }
}

/** Opens the index for one reading at a time, as the scan does. */
internal class IndexReviewSource(private val context: Context) : ReviewSource {
    private val media = MediaStoreSource(context)
    private val access = ScanAccess(context)
    private val similarMemory = SimilarMemory()

    override suspend fun duplicates(onProgress: suspend (done: Int, total: Int) -> Unit) =
        withIndex { finder(it).find(onProgress) }

    override suspend fun recheck(report: DuplicateReport) = withIndex { finder(it).recheck(report) }

    override suspend fun provenance() = withIndex { categories(it).provenance() }

    override suspend fun videos(order: VideoOrder) = withIndex { categories(it).videos(order) }

    override suspend fun similar(onProgress: suspend (done: Int, total: Int) -> Unit) =
        withIndex { SimilarFinder(media, MediaStorePhotos(context), it, access::grants, memory = similarMemory).find(onProgress) }

    override fun readsLocation() = MediaPermissions.readsLocation(context)

    override fun epoch() = access.indexEpoch()

    private fun finder(dao: IndexDao) = DuplicateFinder(media, MediaStoreContent(context), dao, access::grants)

    private fun categories(dao: IndexDao) = MediaCategories(media, media, dao, access::grants)

    private suspend fun <T> withIndex(read: suspend (IndexDao) -> T): T = withContext(Dispatchers.IO) {
        val database = ReKeepIndexDatabase.open(context)
        try {
            read(database.indexDao())
        } finally {
            database.close()
        }
    }
}

/** One small private file, outside the backups. */
internal class FileReviewStore(context: Context) : ReviewStore {
    private val file = AtomicFile(File(context.noBackupFilesDir, NAME))

    override suspend fun load(epoch: String): Choices = withContext(Dispatchers.IO) {
        turn.withLock {
            latest?.let { (saved, choices) -> return@withLock if (saved == epoch) choices else Choices() }
            val text = try {
                file.readFully().decodeToString()
            } catch (_: FileNotFoundException) {
                return@withLock Choices()
            } catch (_: IOException) {
                null
            }
            text?.let { decodeChoices(it, epoch) } ?: Choices().also { file.delete() }
        }
    }

    override fun save(epoch: String, choices: Choices) {
        latest = epoch to choices
        writes.launch {
            turn.withLock {
                // A later call may already have written everything.
                val now = latest ?: return@withLock
                if (now.second == Choices()) file.delete() else write(now.second.encode(now.first))
                if (latest === now) latest = null
            }
        }
    }

    private fun write(text: String) {
        val stream = try {
            file.startWrite()
        } catch (_: IOException) {
            return
        }
        try {
            stream.write(text.encodeToByteArray())
            file.finishWrite(stream)
        } catch (_: IOException) {
            // Without space the choices stay until the process ends.
            file.failWrite(stream)
        }
    }

    internal companion object {
        const val NAME = "review-choices"

        /** Longer than any screen, so that leaving the app does not lose the last choice. */
        private val writes = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val turn = Mutex()

        @Volatile
        private var latest: Pair<String, Choices>? = null
    }
}
