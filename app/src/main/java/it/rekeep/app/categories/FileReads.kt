package it.rekeep.app.categories

import it.rekeep.app.media.MediaReadException
import it.rekeep.app.media.MediaScope
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

internal data class FileId(val scope: MediaScope, val id: Long)

/**
 * Reads files on threads that can be left behind, because a call to the provider cannot be interrupted.
 * On Android 10, without ACCESS_MEDIA_LOCATION, opening a photo with a location sometimes never ends. From then
 * on the same happens to all the photos with a location, but not to the others. Not for more than one read at a time.
 */
internal class FileReads(private val limitMs: Long = LIMIT_MS, private val isWhole: () -> Boolean = { true }) {
    private var buffers = newBuffers()

    /** What a read is doing now. */
    class Progress(val left: ByteArray, val right: ByteArray, val isWhole: Boolean = true) {
        @Volatile var file: FileId? = null
            private set
        @Volatile var steps = 0
            private set
        @Volatile var isLeft = false
        @Volatile var isStuck = false

        /** Call it before each blocking call. Fails once nobody waits for this read. */
        fun next(file: FileId) {
            if (isLeft) throw LeftBehind()
            this.file = file
            // Only the thread that reads writes it.
            steps++
        }
    }

    /** One file did not answer in time. */
    class Stuck(val file: FileId) : Exception()

    private class LeftBehind : Exception()

    /**
     * Reads these [files]. Fails with [Stuck] after [limitMs] without a step, and with a [MediaReadException]
     * when too many do not answer. Cancelling it does not wait for the read.
     */
    suspend fun <T> read(vararg files: FileId, block: (Progress) -> T): T {
        files.forEach { awaitEarlier(it) }
        val progress = buffers.let { (left, right) -> Progress(left, right, isWhole()) }
        val result = CompletableDeferred<Result<T>>()
        running += progress
        threads.execute {
            val outcome = runCatching { block(progress) }
            running -= progress
            result.complete(outcome)
        }
        var ended = false
        try {
            // Short waits, because the system can suspend the app, and that time does not count.
            var quiet = 0
            var steps = progress.steps
            while (quiet < WAITS) {
                withTimeoutOrNull(limitMs / WAITS) { result.await() }?.let {
                    ended = true
                    return it.getOrThrow()
                }
                if (progress.steps == steps) quiet++ else quiet = 0
                steps = progress.steps
            }
        } finally {
            if (!ended) {
                progress.isLeft = true
                // The read can still write in the old ones.
                buffers = newBuffers()
            }
        }
        progress.isStuck = true
        giveUp(progress.file)
    }

    /**
     * A cancelled read of the same file that has not ended yet. Another one would only wait as well, and take
     * one more thread of the provider. With the permission given meanwhile the provider opens the file in another
     * way, which can work.
     */
    private suspend fun awaitEarlier(file: FileId) {
        val whole = isWhole()
        fun earlier() = running.filter { it.isLeft && it.file == file && it.isWhole == whole }
        if (earlier().any { it.isStuck }) throw Stuck(file)
        repeat(WAITS) {
            if (earlier().isEmpty()) return
            delay(limitMs / WAITS)
        }
        val left = earlier().ifEmpty { return }
        left.forEach { it.isStuck = true }
        giveUp(file)
    }

    private fun giveUp(file: FileId?): Nothing {
        // Each one also keeps a thread of the provider busy, and it has few for the whole phone.
        if (file == null || running.count { it.isLeft } >= MOST_LEFT) {
            throw MediaReadException.ProviderFailed(IllegalStateException("The media provider does not answer"))
        }
        throw Stuck(file)
    }

    private fun newBuffers() = ByteArray(BLOCK_SIZE) to ByteArray(BLOCK_SIZE)

    companion object {
        const val BLOCK_SIZE = 64 * 1024
        const val MOST_LEFT = 8
        const val LIMIT_MS = 10_000L
        private const val WAITS = 10

        // For the whole app, because what is left behind outlives a search.
        private val running: MutableSet<Progress> = ConcurrentHashMap.newKeySet()
        private val threads = Executors.newCachedThreadPool { Thread(it, "File read").apply { isDaemon = true } }
    }
}
