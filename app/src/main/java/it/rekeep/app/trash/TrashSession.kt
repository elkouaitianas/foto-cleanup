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

    /** In the bin, but not with the size that it had. */
    BIN_CHANGED,

    /** Deleted for good. */
    GONE,

    /** On a volume that is not mounted now, or perhaps only hidden by the current access. */
    AWAY,
}

/** Everything that the bin needs from the system. It only reads: the user moves the files, in the system dialog. */
internal interface TrashSource {
    /** Whether the system has a bin. Without it nothing is offered, because deleting would be permanent. */
    val supported: Boolean

    /** Milliseconds that also count while the phone sleeps. */
    fun now(): Long

    /** Whether the files are read with their location. */
    fun readsLocation(): Boolean

    suspend fun copiesOf(items: List<IndexedMedia>, onProgress: suspend (done: Int, total: Int) -> Unit): Copies
    suspend fun places(items: List<IndexedMedia>): Map<MediaKey, Place>

    /** Which of these files changed or went away after they were read. */
    suspend fun changedSince(items: List<IndexedMedia>): Set<IndexedMedia>

    /** Which of these have an identical file in the bin of the system, whoever moved it, or one that cannot be read. */
    suspend fun withCopyInBin(items: List<IndexedMedia>): Set<MediaKey>

    /** A file of the gallery identical to this one, which is in the bin. */
    suspend fun copyOf(binned: IndexedMedia): IndexedMedia?

    /** Which of these are in the gallery as they were. Reads no content. */
    suspend fun intact(items: List<IndexedMedia>): Set<IndexedMedia>

    /** Whether the file is as it was and can still be read. */
    suspend fun opens(media: IndexedMedia): Boolean
}

/** The part of the review that the bin uses. */
internal interface Marked {
    suspend fun choices(): Choices

    /** These files moved to the bin, or came [back]. */
    suspend fun moved(files: Set<MediaKey>, back: Set<MediaKey>)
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
        /** Still in the gallery. All of them when the user said no. */
        val notMoved: Int = 0,
        /** Neither in the gallery nor in the bin, for example because their card was removed. */
        val unknown: Int = 0,
    ) : TrashStep

    data class Restored(val count: Int, val notRestored: Int = 0, val unknown: Int = 0) : TrashStep

    /** Nothing was asked to the system, unless [asked]: then only the bin of the system tells what moved. */
    data class Failed(val asked: Boolean) : TrashStep
}

data class TrashState(
    /** Whether its page is on screen. */
    val open: Boolean = false,
    val step: TrashStep = TrashStep.Idle,
    /** What ReKeep moved to the bin and is still there. */
    val inBin: List<TrashEntry> = emptyList(),
    /** Those [inBin] whose identical file, which had to stay, is now changed or cannot be opened. */
    val atRisk: List<TrashEntry> = emptyList(),
    /** What ReKeep moved and cannot be seen now, for example because its card is not here. */
    val away: List<TrashEntry> = emptyList(),
    /** The list was lost. Only the bin of the system still tells what is there. */
    val listLost: Boolean = false,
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

    /** What the last check read, for the request that it led to. */
    private var checked: Reading? = null

    /** The marked files that stayed after the last check. The next request begins with the others. */
    private var stayed = emptySet<MediaKey>()

    /** One change of the log at a time. */
    private val turn = Mutex()

    /** Whether the files are being looked at after a return, and whether another return came meanwhile. */
    private var returning = false
    private var returned = false

    private var opening: Job? = null

    /** The copies that were opened since the last request of their files, and those that did not open. */
    private val opened = mutableSetOf<MediaKey>()
    private val broken = mutableSetOf<MediaKey>()

    /** When another copy of these files in the bin was last searched. */
    private val searched = mutableMapOf<MediaKey, Long>()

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
     * Reads marked files again, as many as the system receives at once, and compares each with the identical one
     * that stays. When all of them can go, or the user has already seen which ones stay, the system asks at once.
     */
    fun move() {
        if (!supported || isBusy()) return
        val seen = (state.value.step as? TrashStep.Checked)?.marks
        step(TrashStep.Checking())
        checking = scope.launch {
            failing {
                val location = source.readsLocation()
                val choices = marked.choices()
                val marks = check(choices, location)
                if (marks.leaving.isEmpty() || (marks.needsAttention && marks != seen)) step(TrashStep.Checked(marks)) else {
                    stayed = marks.staying.mapTo(mutableSetOf()) { it.first.key }
                    checked = Reading(source.now(), location, marks.leaving.flatMap { listOfNotNull(it.media, it.copy) })
                    ask(marks.leaving.map { TrashEntry(it.media, it.copy, Asked.TRASH) })
                }
            }
        }
    }

    /** Goes on past the files that all stay, until something can go. */
    private suspend fun check(choices: Choices, location: Boolean): CheckedMarks {
        val order = choices.marked().sortedWith(compareBy({ it.key in stayed }, { -(it.size ?: 0) }))
        val read = mutableListOf<Pair<List<IndexedMedia>, Copies>>()
        val alone = mutableSetOf<MediaKey>()
        val binned = reliedOn(order).toMutableSet()
        for (some in order.chunked(MAX_ITEMS)) {
            val copies = source.copiesOf(some) { done, total ->
                mutable.update { now ->
                    if (now.step is TrashStep.Checking) now.copy(step = TrashStep.Checking(done, total)) else now
                }
            }
            read += some to copies
            val leaving = choices.checked(copies, location, binned, some).leaving
            val without = leaving.filter { it.copy == null }.map { it.media }
            val inBin = source.withCopyInBin(without)
            without.mapTo(alone) { it.key }
            binned += inBin
            if (leaving.any { it.media.key !in inBin }) break
        }
        // The first files can have been read minutes ago.
        val lost = source.changedSince(read.flatMap { (some, copies) -> some + copies.groups.flatten() })
        // Last, because the bin can have changed too. Taking the permission away ends the process.
        val relied = reliedOn(order, read.flatMapTo(mutableSetOf()) { (_, copies) -> copies.unreadable.map { it.key } }) + binned
        val reads = location && source.readsLocation()
        return read.map { (some, copies) -> choices.checked(copies.without(lost), reads, relied, some) }
            .fold(CheckedMarks(emptyList(), emptyList())) { all, some -> all + some }
            .stayingUnless(alone)
    }

    /** Forgets files that the user no longer expects to see again. The ones that stayed in their place are free. */
    fun forget(entries: List<TrashEntry>) {
        if (isBusy()) return
        val keys = entries.mapTo(mutableSetOf()) { it.media.key }
        scope.launch {
            failing {
                turn.withLock {
                    log.load()?.let { known -> log.save(known.filter { it.media.key !in keys }) }
                    mutable.update { now -> now.copy(away = now.away.filter { it.media.key !in keys }) }
                }
            }
        }
    }

    /** The marks are no longer those of the last check. */
    fun forgetCheck() {
        if (state.value.step is TrashStep.Checked) step(TrashStep.Idle)
    }

    fun restore(entries: List<TrashEntry>) {
        if (!supported || isBusy() || entries.isEmpty()) return
        step(TrashStep.Verifying)
        checking = scope.launch {
            failing { ask(entries.take(MAX_ITEMS).map { it.copy(asked = Asked.RESTORE) }) }
        }
    }

    /**
     * Which of the [items] stayed in place of others that are still in the bin, or can be identical to those.
     * The [unreadable] files take no place.
     */
    private suspend fun reliedOn(items: List<IndexedMedia>, unreadable: Set<MediaKey> = emptySet()): Set<MediaKey> {
        val entries = log.load().orEmpty()
        val places = source.places(entries.map { it.media })
        // After a change it is no longer the copy, and only its content tells.
        fun IndexedMedia.version() = Triple(key, size, dateModified)
        val stayed = entries.filter { places[it.media.key] in IN_BIN }.mapNotNullTo(mutableSetOf()) { it.copy?.version() }
        // What cannot be seen cannot be compared. While its copy is intact, no other one is needed.
        val away = entries.filter { places[it.media.key] == Place.AWAY }
        val intact = source.intact(away.mapNotNull { it.copy }.distinct()).filterNot { it.key in unreadable }.toSet()
        val sizes = away.filter { it.copy == null || it.copy !in intact }.mapTo(mutableSetOf()) { it.media.size }
        return items.filter { it.version() in stayed || it.size in sizes }.mapTo(mutableSetOf()) { it.key }
    }

    /** Writes first what is about to be asked: the process can end while the system dialog is open. */
    private suspend fun ask(entries: List<TrashEntry>) = turn.withLock {
        val keys = entries.mapTo(mutableSetOf()) { it.media.key }
        val known = log.load().orEmpty()
        val places = source.places(known.map { it.media })
        val left = known.filter { it.media.key !in keys && places[it.media.key] in IN_BIN }
        // An earlier outcome that was never seen stays to be verified together with this one.
        log.save(left + entries)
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
            // The app left the screen before the dialog.
            step(TrashStep.Idle)
            if (waiting.asked == Asked.TRASH) goOn(waiting)
        }
        if (!supported) return
        returned = true
        if (returning) return
        returning = true
        scope.launch {
            try {
                while (returned) {
                    returned = false
                    settle(closed = false)
                }
            } catch (stop: CancellationException) {
                throw stop
            } catch (_: Exception) {
                // Nothing is lost: the list is read again on the next return.
            } finally {
                returning = false
            }
        }
    }

    /** For a short time it is enough that nothing changed. Then the files are read again. */
    private fun goOn(waiting: TrashStep.Asking) {
        val last = checked
        if (last == null || source.now() - last.at > MAX_WAIT || last.location != source.readsLocation()) return move()
        step(TrashStep.Checking())
        checking = scope.launch {
            failing {
                val changed = source.changedSince(last.files).isNotEmpty()
                step(if (changed) TrashStep.Idle else waiting)
                if (changed) move()
            }
        }
    }

    private suspend fun settle(closed: Boolean) = turn.withLock {
        val saved = log.load()
        val entries = saved.orEmpty()
        val places = source.places(entries.map { it.media })
        fun TrashEntry.place() = places[media.key]
        fun List<TrashEntry>.asked(what: Asked, vararg at: Place) = filter { it.asked == what && it.place() in at }
        val moved = entries.asked(Asked.TRASH, Place.BIN, Place.BIN_CHANGED)
        val restored = entries.asked(Asked.RESTORE, Place.SHOWN)
        val left = entries.mapNotNull { entry ->
            when {
                entry in moved -> entry.copy(asked = null)
                entry in restored -> null
                // Until the dialog is closed, what did not move can still do it. A card can come back later.
                entry.asked != null && (!closed || entry.place() == Place.AWAY) -> entry
                entry.place() == Place.SHOWN || entry.place() == Place.GONE -> null
                else -> entry.copy(asked = null)
            }
        }.relyingOnWhatStays(moved)
        val files = (moved + restored).mapTo(mutableSetOf()) { it.media.key }
        if (files.isNotEmpty()) {
            marked.moved(files, restored.mapTo(mutableSetOf()) { it.media.key })
            onChange()
        }
        // After what it causes, so that everything above is repeated if the process ends before.
        if (left != entries) log.save(left)
        moved.forEach { entry -> entry.copy?.let { opened -= it.key } }
        val inBin = left.filter { it.place() == Place.BIN || it.place() == Place.BIN_CHANGED }
        val copies = inBin.mapNotNull { it.copy }.distinct()
        val intact = source.intact(copies)
        val replaced = inBin.filter { it.place() == Place.BIN_CHANGED }.mapTo(mutableSetOf()) { it.media.key }
        fun atRisk() = inBin.filter { entry ->
            entry.copy != null &&
                (entry.media.key in replaced || entry.copy !in intact || entry.copy.key in broken)
        }
        mutable.update {
            it.copy(
                inBin = inBin, atRisk = atRisk(), away = left.filter { entry -> entry.place() == Place.AWAY },
                listLost = it.listLost || saved == null,
            )
        }
        // The last request is at the end. Something of an earlier one can still wait, for example for its card.
        val answered = if (closed) entries.lastOrNull { it.asked != null }?.asked else null
        when {
            answered == Asked.TRASH || (answered == null && moved.isNotEmpty()) -> show(TrashStep.Moved(
                moved.size, entries.asked(Asked.TRASH, Place.SHOWN).size,
                entries.asked(Asked.TRASH, Place.AWAY, Place.GONE).size,
            ))
            answered == Asked.RESTORE || restored.isNotEmpty() -> show(TrashStep.Restored(
                restored.size, entries.asked(Asked.RESTORE, Place.BIN, Place.BIN_CHANGED).size,
                entries.asked(Asked.RESTORE, Place.AWAY, Place.GONE).size,
            ))
            closed && state.value.step == TrashStep.Verifying -> step(TrashStep.Idle)
        }
        opening?.cancel()
        opening = scope.launch {
            try {
                open(copies.filter { it in intact && (it.key !in opened || it.key in broken) })
                mutable.update { it.copy(atRisk = atRisk()) }
                if (source.readsLocation()) {
                    atRisk().filter { it.media.key !in replaced && isToSearch(it) }.chunked(SEARCHES).forEach { replace(it) }
                }
            } catch (stop: CancellationException) {
                throw stop
            } catch (_: Exception) {
                // The warning stays as it is until the next return.
            }
        }
    }

    /** Whoever asked does not wait for this. The outcome is already on screen. */
    private suspend fun open(copies: List<IndexedMedia>) = copies.forEach { copy ->
        if (source.opens(copy)) broken -= copy.key else broken += copy.key
        opened += copy.key
    }

    /** Without a result, the next returns do not repeat a long search at once. */
    private fun isToSearch(entry: TrashEntry) = searched[entry.media.key].let { it == null || source.now() - it > MAX_WAIT }

    /** Another identical file can take the place of the one that was lost. */
    private suspend fun replace(atRisk: List<TrashEntry>) {
        val found = atRisk.mapNotNull { entry -> source.copyOf(entry.media)?.let { entry.media.key to it } }.toMap()
        if (found.isNotEmpty()) turn.withLock {
            log.load()?.let { known -> log.save(known.map { it.copy(copy = found[it.media.key] ?: it.copy) }) }
        }
        // Not before, because a return can stop the search and lose what it found.
        atRisk.forEach { searched[it.media.key] = source.now() }
        mutable.update { now ->
            now.copy(
                inBin = now.inBin.map { it.copy(copy = found[it.media.key] ?: it.copy) },
                atRisk = now.atRisk.filter { it.media.key !in found },
            )
        }
    }

    /** When the file that stayed goes to the bin too, the one that stays now takes its place for both. */
    private fun List<TrashEntry>.relyingOnWhatStays(moved: List<TrashEntry>): List<TrashEntry> {
        val next = moved.filter { it.copy != null }.associateBy { it.media.key }
        return map { entry ->
            // Not when it changed after that, because then it was no longer identical to the first one.
            val later = next[entry.copy?.key]?.takeIf {
                it.media.size == entry.copy?.size && it.media.dateModified == entry.copy?.dateModified
            }
            if (later == null) entry else entry.copy(copy = later.copy)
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

    private class Reading(val at: Long, val location: Boolean, val files: List<IndexedMedia>)

    internal companion object {
        /** The system receives all the addresses in one message, of limited size. */
        const val MAX_ITEMS = 500

        /** How long a check is still good for a dialog that did not open yet, and a search without a result. */
        const val MAX_WAIT = 5 * 60_000L

        /** Lost copies to look for before writing what was found. */
        private const val SEARCHES = 20
        val IN_BIN = setOf(Place.BIN, Place.BIN_CHANGED, Place.AWAY)
    }
}
