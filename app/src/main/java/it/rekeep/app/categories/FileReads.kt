package it.rekeep.app.categories

import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.media.MediaReadException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Reads files on threads that can be left behind. A call to the provider cannot be interrupted, and on
 * Android 10 some never end. Not for more than one read at a time.
 */
internal class FileReads(private val limitMs: Long = 10_000) {
    private var inARow = 0
    private var buffers = newBuffers()

    /** What a read is doing now. */
    class Progress(val left: ByteArray, val right: ByteArray) {
        @Volatile var item: IndexedMedia? = null
            private set
        @Volatile var steps = 0
            private set
        @Volatile var isLeft = false
        @Volatile var isStuck = false

        /** Call it before each blocking call. Fails once nobody waits for this read. */
        fun next(item: IndexedMedia) {
            if (isLeft) throw LeftBehind()
            this.item = item
            // Only the thread that reads writes it.
            steps++
        }
    }

    /** One file did not answer in time. */
    class Stuck(val item: IndexedMedia) : Exception()

    private class LeftBehind : Exception()

    /**
     * Fails with [Stuck] after [limitMs] without a step, and with a [MediaReadException] when it is not one
     * file but the provider that does not answer. Cancelling it does not wait for the read.
     */
    suspend fun <T> read(block: (Progress) -> T): T {
        val progress = buffers.let { (left, right) -> Progress(left, right) }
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
                    inARow = 0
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
        // Each one also keeps a thread of the provider busy, and it has few for the whole phone.
        val item = progress.item
        if (item == null || ++inARow >= MOST_IN_A_ROW || running.count { it.isLeft } >= MOST_LEFT) {
            throw MediaReadException.ProviderFailed(IllegalStateException("The media provider does not answer"))
        }
        throw Stuck(item)
    }

    /** An earlier read of this file has not ended yet, so another one would only wait as well. */
    fun isStuck(item: IndexedMedia) = running.any { read ->
        read.isStuck && read.item?.let { it.id == item.id && it.kind == item.kind && it.volume == item.volume } == true
    }

    private fun newBuffers() = ByteArray(BLOCK_SIZE) to ByteArray(BLOCK_SIZE)

    companion object {
        const val BLOCK_SIZE = 64 * 1024
        private const val WAITS = 10
        private const val MOST_IN_A_ROW = 3
        private const val MOST_LEFT = 8

        // For the whole app, because what is left behind outlives a search.
        private val running: MutableSet<Progress> = ConcurrentHashMap.newKeySet()
        private val threads = Executors.newCachedThreadPool { Thread(it, "File read").apply { isDaemon = true } }
    }
}
