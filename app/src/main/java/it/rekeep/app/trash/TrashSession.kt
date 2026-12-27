package it.rekeep.app.trash

import it.rekeep.app.categories.Copies
import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.review.Choices
import it.rekeep.app.review.MediaKey
import it.rekeep.app.review.key
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Where MediaStore says that a file is. */
enum class Place {
    SHOWN,
    BIN,

    /** Deleted, or replaced by another file. */
    GONE,

    /** On a volume that is not mounted now, or perhaps only hidden by the current access. */
    AWAY,
}

/** Everything that the bin needs from the system. It only reads: the user moves the files, in the system dialog. */
internal interface TrashSource {
    /** Whether the system has a bin. Without it nothing is offered, because deleting would be permanent. */
    val supported: Boolean

    /** Whether the files are read with their location. */
    fun readsLocation(): Boolean

    suspend fun copiesOf(items: List<IndexedMedia>, onProgress: suspend (done: Int, total: Int) -> Unit): Copies
    suspend fun places(items: List<IndexedMedia>): Map<MediaKey, Place>

    /** Whether the file is as it was and can still be read. */
    suspend fun opens(media: IndexedMedia): Boolean
}

/** The part of the review that the bin uses. */
internal interface Marked {
    suspend fun choices(): Choices

    /** These files moved to the bin or came back. */
    suspend fun moved(files: Set<MediaKey>)
}

sealed interface TrashStep {
    data object Idle : TrashStep

    /** [total] is zero until it is known. */
    data class Checking(val done: Int = 0, val total: Int = 0) : TrashStep

    /** Something stays, or changed since the last check, so the user decides again. */
    data class Checked(val marks: CheckedMarks) : TrashStep

    /** The system has to ask the user. */
    data class Asking(val items: List<IndexedMedia>, val asked: Asked) : TrashStep

    data object Verifying : TrashStep

    data class Moved(
        val count: Int,
        /** Asked, but not in the bin. All of them when the user said no. */
        val notMoved: Int,
        /** In the bin, while the identical file that had to stay changed or cannot be opened. */
        val unsafe: List<TrashEntry>,
    ) : TrashStep

    data class Restored(val count: Int, val notRestored: Int) : TrashStep

    /** Nothing was asked to the system, unless [asked]: then only the bin of the system tells what moved. */
    data class Failed(val asked: Boolean) : TrashStep
}

data class TrashState(
    /** Whether its page is on screen. */
    val open: Boolean = false,
    val step: TrashStep = TrashStep.Idle,
    /** What ReKeep moved to the bin and is still there. */
    val inBin: List<TrashEntry> = emptyList(),
)

/** Moves the marked files to the bin of the system, and back. Call it from one thread, the one of [scope]. */
internal class TrashSession(
    private val scope: CoroutineScope,
    private val source: TrashSource,
    private val log: TrashLog,
    private val marked: Marked,
    /** The index no longer matches the gallery. */
    private val onChange: () -> Unit,
) {
    val supported get() = source.supported

    private val mutable = MutableStateFlow(TrashState())
    val state: StateFlow<TrashState> = mutable.asStateFlow()

    private var checking: Job? = null

    /** Whether the system dialog was already opened for the current [TrashStep.Asking]. */
    private var launched = false

    /** One change of the log at a time. */
    private val turn = Mutex()

    fun open() = mutable.update { it.copy(open = true) }

    /** Returns false when the page is not open. */
    fun close(): Boolean {
        if (!state.value.open) return false
        // While the system asks or an outcome is read, only the page goes away.
        val busy = launched || state.value.step == TrashStep.Verifying
        if (!busy) checking?.cancel()
        mutable.update { it.copy(open = false, step = if (busy) it.step else TrashStep.Idle) }
        return true
    }

    /**
     * Reads all the marked files again and compares each with the identical one that stays. When every file can
     * go, or the user has already seen which ones stay, the system asks at once.
     */
    fun move() {
        if (!supported || isBusy()) return
        val seen = (state.value.step as? TrashStep.Checked)?.marks
        step(TrashStep.Checking())
        checking = scope.launch {
            failing {
                val location = source.readsLocation()
                val choices = marked.choices()
                val copies = source.copiesOf(choices.marked()) { done, total ->
                    mutable.update { now ->
                        if (now.step is TrashStep.Checking) now.copy(step = TrashStep.Checking(done, total)) else now
                    }
                }
                val marks = choices.checked(copies, location)
                if (marks.leaving.isEmpty() || (marks.staying.isNotEmpty() && marks != seen)) {
                    step(TrashStep.Checked(marks))
                } else {
                    ask(marks.leaving.take(MAX_ITEMS).map { TrashEntry(it.media, it.copy, Asked.TRASH) })
                }
            }
        }
    }

    fun restore(entries: List<TrashEntry>) {
        if (!supported || isBusy() || entries.isEmpty()) return
        step(TrashStep.Verifying)
        checking = scope.launch {
            failing { ask(entries.take(MAX_ITEMS).map { it.copy(asked = Asked.RESTORE) }) }
        }
    }

    /** Writes first what is about to be asked: the process can end while the system dialog is open. */
    private suspend fun ask(entries: List<TrashEntry>) = turn.withLock {
        val keys = entries.mapTo(mutableSetOf()) { it.media.key }
        val known = log.load()
        val places = source.places(known.map { it.media })
        val left = known.filter { it.media.key !in keys && places[it.media.key] in IN_BIN }
        log.save(left.map { it.copy(asked = null) } + entries)
        launched = false
        step(TrashStep.Asking(entries.map { it.media }, requireNotNull(entries.first().asked)))
    }

    /** Call it right before opening the system dialog. Returns false when it is already open. */
    fun launching(): Boolean {
        if (launched || state.value.step !is TrashStep.Asking) return false
        launched = true
        return true
    }

    /** The system dialog was closed. Its answer is not needed, because only the files tell what happened. */
    fun answered() {
        launched = false
        // The outcome can already be on screen, when the activity was created again meanwhile.
        if (state.value.step is TrashStep.Asking) step(TrashStep.Verifying)
        scope.launch { failing(asked = true) { settle(closed = true) } }
    }

    /** The system dialog could not be opened. */
    fun failed() {
        launched = false
        step(TrashStep.Failed(asked = false))
    }

    /** Files can move while the app is not on screen, also by an answer that a closed process did not receive. */
    fun resume() {
        val waiting = state.value.step as? TrashStep.Asking
        if (waiting != null && !launched) {
            // The app left the screen before the dialog, and the last check may be old.
            step(TrashStep.Idle)
            if (waiting.asked == Asked.TRASH) move()
        }
        if (!supported) return
        scope.launch {
            try {
                settle(closed = false)
            } catch (stop: CancellationException) {
                throw stop
            } catch (_: Exception) {
                // Nothing is lost: the list is read again on the next return.
            }
        }
    }

    private suspend fun settle(closed: Boolean) = turn.withLock {
        val entries = log.load()
        val places = source.places(entries.map { it.media })
        fun TrashEntry.place() = places[media.key]
        val moved = entries.filter { it.asked == Asked.TRASH && it.place() == Place.BIN }
        val restored = entries.filter { it.asked == Asked.RESTORE && it.place() == Place.SHOWN }
        // Until the dialog is closed, what did not move can still do it.
        val left = entries.mapNotNull { entry ->
            when {
                entry in moved -> entry.copy(asked = null)
                entry in restored || entry.place() == Place.GONE -> null
                !closed && entry.asked != null -> entry
                entry.place() == Place.SHOWN -> null
                else -> entry.copy(asked = null)
            }
        }
        val unsafe = moved.filter { it.copy != null && !source.opens(it.copy) }.map { it.copy(asked = null) }
        val files = (moved + restored).mapTo(mutableSetOf()) { it.media.key }
        if (files.isNotEmpty()) {
            marked.moved(files)
            onChange()
        }
        // Last, so that everything above is repeated if the process ends before.
        if (left != entries) log.save(left)
        mutable.update { it.copy(inBin = left.filter { entry -> entry.place() == Place.BIN }) }
        val asked = entries.count { it.asked != null }
        when {
            moved.isNotEmpty() || (closed && entries.any { it.asked == Asked.TRASH }) ->
                show(TrashStep.Moved(moved.size, asked - moved.size, unsafe))
            restored.isNotEmpty() || (closed && entries.any { it.asked == Asked.RESTORE }) ->
                show(TrashStep.Restored(restored.size, asked - restored.size))
            closed && state.value.step == TrashStep.Verifying -> step(TrashStep.Idle)
        }
    }

    /** An outcome is always worth the page, also when the answer reached a new process. */
    private fun show(step: TrashStep) {
        launched = false
        mutable.update { it.copy(open = true, step = step) }
    }

    private fun isBusy() = when (state.value.step) {
        is TrashStep.Checking, is TrashStep.Asking, TrashStep.Verifying -> true
        else -> false
    }

    private fun step(step: TrashStep) = mutable.update { it.copy(step = step) }

    private suspend fun failing(asked: Boolean = false, action: suspend () -> Unit) = try {
        action()
    } catch (stop: CancellationException) {
        throw stop
    } catch (_: Exception) {
        step(TrashStep.Failed(asked))
    }

    internal companion object {
        /** The system receives all the addresses in one message, of limited size. */
        const val MAX_ITEMS = 500
        val IN_BIN = setOf(Place.BIN, Place.AWAY)
    }
}
