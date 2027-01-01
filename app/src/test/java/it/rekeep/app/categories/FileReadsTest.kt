package it.rekeep.app.categories

import it.rekeep.app.media.MediaKind
import it.rekeep.app.media.MediaReadException
import it.rekeep.app.media.MediaScope
import it.rekeep.app.trash.FileContents
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class FileReadsTest {
    private val answer = CountDownLatch(1)
    private val calls = AtomicInteger()
    private val waiting = AtomicInteger()
    private val reads = FileReads(LIMIT_MS)

    /** What is left behind counts for the whole app, so the next test has to find nothing. */
    @After
    fun answerAll() = runBlocking {
        answer.countDown()
        withTimeout(5_000) { while (waiting.get() > 0) delay(5) }
        delay(50)
    }

    private fun neverAnswers() {
        waiting.incrementAndGet()
        try {
            calls.incrementAndGet()
            answer.await()
        } finally {
            waiting.decrementAndGet()
        }
    }

    private suspend fun FileReads.stuck(id: Long) = read(file(id)) { it.next(file(id)); neverAnswers() }

    private suspend fun assertStuck(id: Long, reads: FileReads = this.reads) = try {
        reads.stuck(id)
        fail("Expected $id to be stuck")
    } catch (failure: FileReads.Stuck) {
        assertEquals(file(id), failure.file)
    }

    private suspend fun assertProviderFails(read: suspend () -> Unit) = try {
        read()
        fail("Expected to stop")
    } catch (_: MediaReadException.ProviderFailed) {
    }

    @Test
    fun whatIsLeftBehindKeepsItsMemory() = runBlocking {
        var old: ByteArray? = null
        try {
            reads.read(file(1)) { it.next(file(1)); old = it.left; neverAnswers() }
            fail("Expected to be stuck")
        } catch (_: FileReads.Stuck) {
        }
        val next = reads.read(file(2)) { it.left to it.right }
        assertNotSame(old, next.first)
        assertNotSame(old, next.second)
        // Otherwise it is used again.
        assertSame(next.first, reads.read(file(2)) { it.left })
    }

    @Test
    fun someFilesInARowDoNotStopTheOthers() = runBlocking {
        // The copies of one photo have the same size, so they are read one after the other.
        for (id in 1L..5L) assertStuck(id)
        assertEquals(7, reads.read(file(6)) { it.next(file(6)); 7 })
    }

    @Test
    fun theWholeAppLeavesFewReadsBehind() = runBlocking {
        for (id in 1L until FileReads.MOST_LEFT) assertStuck(id, FileReads(LIMIT_MS))
        assertProviderFails { FileReads(LIMIT_MS).stuck(100) }
        // What answers can still be read.
        assertEquals(7, FileReads(LIMIT_MS).read(file(200)) { 7 })
    }

    @Test
    fun aCancelledReadIsNotRepeatedWhileItWaits() = runBlocking {
        repeat(5) {
            val job = launch(Dispatchers.IO) { FileReads(60_000).stuck(1) }
            withTimeout(5_000) { while (calls.get() == 0) delay(5) }
            delay(20)
            withTimeout(5_000) { job.cancelAndJoin() }
        }
        assertEquals(1, calls.get())
        assertStuck(1)
        assertStuck(1)
        assertEquals(1, calls.get())
    }

    @Test
    fun aCancelledReadThatEndsIsWaitedFor() = runBlocking {
        val job = launch(Dispatchers.IO) { FileReads(60_000).stuck(1) }
        withTimeout(5_000) { while (calls.get() == 0) delay(5) }
        job.cancelAndJoin()
        launch(Dispatchers.IO) { delay(LIMIT_MS / 4); answer.countDown() }
        assertEquals(7, reads.read(file(1)) { 7 })
    }

    /** Android 10 opens a file in another way after the user lets ReKeep read the location. */
    @Test
    fun aStuckFileIsTriedAgainWithTheLocation() = runBlocking {
        var whole = false
        val reads = FileReads(LIMIT_MS) { whole }
        assertStuck(1, reads)
        assertStuck(1, reads)
        assertEquals(1, calls.get())
        whole = true
        assertEquals(7, reads.read(file(1)) { it.next(file(1)); 7 })
    }

    /** They keep a thread of the provider busy however they were opened. */
    @Test
    fun theReadsLeftBehindCountTogetherWithAndWithoutTheLocation() = runBlocking {
        var whole = false
        val reads = FileReads(LIMIT_MS) { whole }
        for (id in 1L until FileReads.MOST_LEFT) {
            whole = !whole
            assertStuck(id, reads)
        }
        assertProviderFails { reads.stuck(100) }
    }

    @Test
    fun theComparisonWithTheBinTriesAgainWithTheLocation() = runBlocking {
        var whole = false
        val contents = FileContents(object : MediaContent {
            override val isWhole get() = whole
            override fun open(scope: MediaScope, id: Long): InputStream {
                if (!whole) neverAnswers()
                return byteArrayOf(1).inputStream()
            }
        }, LIMIT_MS)
        assertEquals(false, contents.opens(file(1)))
        whole = true
        assertTrue(contents.opens(file(1)))
    }

    @Test
    fun theComparisonWithTheBinDoesNotWaitForever() = runBlocking {
        val bytes = ByteArray(200_000) { it.toByte() }
        var stuck: Long? = null
        val contents = FileContents({ _, id ->
            if (id == stuck) neverAnswers()
            if (id == 3L) throw IOException()
            bytes.inputStream()
        }, LIMIT_MS)
        assertEquals(true, contents.same(file(1), file(2)))
        assertNull(contents.same(file(1), file(3)))
        assertTrue(contents.opens(file(1)))
        assertEquals(false, contents.opens(file(3)))
        // Nobody knows, so the caller treats it as a possible copy.
        stuck = 2
        assertNull(contents.same(file(1), file(2)))
        assertEquals(false, contents.opens(file(2)))
        assertEquals(1, calls.get())
        // Leaving the page does not wait for the file.
        val opened = CompletableDeferred<Unit>()
        val slow = FileContents({ _, _ -> opened.complete(Unit); neverAnswers(); bytes.inputStream() }, 60_000)
        val job = launch(Dispatchers.IO) { slow.same(file(8), file(9)) }
        opened.await()
        withTimeout(5_000) { job.cancelAndJoin() }
    }

    private companion object {
        const val LIMIT_MS = 200L

        fun file(id: Long) = FileId(MediaScope("synthetic", MediaKind.IMAGE), id)
    }
}
