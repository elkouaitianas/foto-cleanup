package it.rekeep.app.review

import it.rekeep.app.categories.DuplicateReport
import it.rekeep.app.categories.Evidence
import it.rekeep.app.categories.MissingMedia
import it.rekeep.app.categories.ProvenanceReport
import it.rekeep.app.categories.VideoOrder
import it.rekeep.app.categories.VideoReport
import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.media.MediaKind
import it.rekeep.app.media.MediaReadException
import it.rekeep.app.similarity.SimilarReport
import it.rekeep.app.trash.marked
import it.rekeep.app.work.ScanIssue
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

/** [kinds] are those that the category can contain. */
enum class ReviewCategory(val kinds: Set<MediaKind>) {
    DUPLICATES(MediaKind.entries.toSet()),
    SIMILAR(setOf(MediaKind.IMAGE)),
    SCREENSHOTS(setOf(MediaKind.IMAGE)),
    WHATSAPP(MediaKind.entries.toSet()),
    VIDEOS(setOf(MediaKind.VIDEO)),
}

data class ReviewItem(
    val media: IndexedMedia,
    /** Only for a category that is a guess: [Evidence.PROBABLE] or [Evidence.UNCERTAIN]. */
    val evidence: Evidence? = null,
    /** Index in [ReviewResult.Ready.groups]. */
    val group: Int? = null,
)

/** What a result leaves out and why. Zero for what does not apply to the category. */
data class LeftOut(
    val changed: Int = 0,
    val unreadable: Int = 0,
    val alone: Int = 0,
    val unknownSize: Int = 0,
    val unknownOrigin: Int = 0,
    val plain: Int = 0,
)

sealed interface ReviewResult {
    /** [total] is zero until it is known. */
    data class Working(val done: Int = 0, val total: Int = 0) : ReviewResult

    data class Failed(val issue: ScanIssue) : ReviewResult

    /** [missing] holds only what concerns the kinds of the category. */
    data class Ready(
        val items: List<ReviewItem>,
        val groups: List<List<IndexedMedia>> = emptyList(),
        val missing: MissingMedia = MissingMedia(),
        val leftOut: LeftOut = LeftOut(),
    ) : ReviewResult
}

enum class ReviewMessage { KEPT, MARKED, MARKED_GROUP, CLEARED, UNDONE, REFUSED_KEPT, REFUSED_LAST_COPY, ITEM_GONE, RELEASED }

data class ReviewState(
    /** Null on the home screen. */
    val category: ReviewCategory? = null,
    val order: VideoOrder = VideoOrder.LARGEST,
    val result: ReviewResult = ReviewResult.Working(),
    /** The item shown alone, the number of items after the last one, or null for the grid. */
    val position: Int? = null,
    val choices: Choices = Choices(),
    /** The groups of the last search of similar photos, also after leaving it. Nothing protects one of each. */
    val similar: List<List<IndexedMedia>> = emptyList(),
    val canUndo: Boolean = false,
    val message: ReviewMessage? = null,
    /** How many messages there were, to tell two equal ones apart. */
    val messages: Int = 0,
) {
    /** Groups of similar photos of which the user has marked every one for the bin. */
    val wholeGroups: Int by lazy { similar.count { choices.marksAll(it) } }
}

/** Reads the current results. Every function can fail with a [MediaReadException]. */
internal interface ReviewSource {
    suspend fun duplicates(onProgress: suspend (done: Int, total: Int) -> Unit): DuplicateReport
    suspend fun recheck(report: DuplicateReport): DuplicateReport
    suspend fun provenance(): ProvenanceReport
    suspend fun videos(order: VideoOrder): VideoReport

    suspend fun similar(onProgress: suspend (done: Int, total: Int) -> Unit): SimilarReport

    /** Whether the files are read with their location. Results made without it are not valid with it. */
    fun readsLocation(): Boolean

    /** Changes when something leaves the index because the user withdrew the access to it. */
    fun epoch(): String
}

internal interface ReviewStore {
    /** The saved choices, if they belong to this epoch. Otherwise they are deleted. */
    suspend fun load(epoch: String): Choices

    /** Returns at once. */
    fun save(epoch: String, choices: Choices)
}

/** The review as the user sees it. Call it from one thread, the one of [scope]. It never touches a file. */
internal class ReviewSession(
    private val scope: CoroutineScope,
    private val source: ReviewSource,
    private val store: ReviewStore,
) {
    private val mutable = MutableStateFlow(ReviewState())
    val state: StateFlow<ReviewState> = mutable.asStateFlow()

    private var loading: Job? = null

    /** Tells the last load from earlier ones, which can still answer after they are cancelled. */
    @Volatile
    private var turn = 0

    /** As found by the search. What a check leaves out can come back later, for example with its card. */
    private var duplicates: DuplicateReport? = null
    private var epoch: String? = null
    private var readLocation = false
    private var restored: String? = null
    private val restoring = Mutex()
    private val history = ArrayDeque<Map<MediaKey, Mark?>>()

    /** The item to return to after the results are checked again. */
    private var shown: MediaKey? = null

    fun open(category: ReviewCategory) {
        shown = null
        mutable.update { it.copy(category = category, position = null, message = null) }
        load()
    }

    /** Reads the files again, also when an earlier search is still valid. */
    fun searchAgain() {
        if (state.value.category == ReviewCategory.DUPLICATES) duplicates = null
        load()
    }

    fun sort(order: VideoOrder) {
        mutable.update { it.copy(order = order) }
        load()
    }

    /** Files can change while the app is not on screen, so nothing found earlier is shown before a new check. */
    fun resume() {
        if (state.value.category == null) return
        // With the access to the location the files are read in another way, so a search has to begin again.
        if (loading?.isActive != true || source.readsLocation() != readLocation) load()
    }

    /** Call it when the access may have changed. */
    fun checkEpoch() {
        if (epoch == null) {
            // Also deletes saved choices that are no longer valid.
            scope.launch { restore(followEpoch()) }
        } else if (source.epoch() != epoch) {
            followEpoch()
            if (state.value.category != null) load()
        }
    }

    /** Files moved to the bin or came back. Nothing found before is valid, so the review closes. */
    suspend fun moved(files: Set<MediaKey>) {
        restored()
        stopLoading()
        duplicates = null
        history.clear()
        shown = null
        mutable.update { it.copy(category = null, result = ReviewResult.Working(), position = null, message = null,
            similar = it.similar.map { group -> group.filter { media -> media.key !in files } }.filter { group -> group.size > 1 }) }
        update(state.value.choices.without(files))
    }

    /** Waits for the saved choices, when nothing was opened yet. */
    suspend fun restored(): Choices {
        restore(followEpoch())
        return state.value.choices
    }

    /** Forgets everything about an index from which something was removed. */
    private fun followEpoch(): String {
        val now = source.epoch()
        if (epoch != null && now != epoch) {
            duplicates = null
            history.clear()
            mutable.update { it.copy(choices = Choices(), similar = emptyList(), canUndo = false) }
            store.save(now, Choices())
            restored = now
        }
        epoch = now
        return now
    }

    /** Returns false when there is nothing to go back from. */
    fun back(): Boolean {
        val now = state.value
        if (now.category == null) return false
        if (now.position != null) {
            shown = null
            mutable.update { it.copy(position = null, message = null) }
        } else {
            stopLoading()
            mutable.update { it.copy(category = null, result = ReviewResult.Working(), message = null) }
        }
        return true
    }

    fun show(position: Int, message: ReviewMessage? = null) {
        val items = ready()?.items ?: return
        val valid = position.coerceIn(0, items.size)
        shown = items.getOrNull(valid)?.media?.key
        mutable.update { it.copy(position = valid) }
        say(message)
    }

    /** The first item without a choice, or the summary when there is none. */
    fun showNextToReview() {
        val items = ready()?.items ?: return
        val choices = state.value.choices
        show(items.indexOfFirst { choices.of(it.media) == null }.takeIf { it >= 0 } ?: items.size)
    }

    /** Null removes the choice. When the item is shown alone, a choice moves on to the next one. */
    fun choose(media: IndexedMedia, choice: Choice?) {
        val refusal = if (choice == Choice.BIN) state.value.choices.refusal(media) else null
        if (refusal != null) {
            say(if (refusal == Refusal.KEPT) ReviewMessage.REFUSED_KEPT else ReviewMessage.REFUSED_LAST_COPY)
            return
        }
        change(listOf(media), choice)
        val position = state.value.position
        val message = when (choice) {
            Choice.KEEP -> ReviewMessage.KEPT
            Choice.BIN -> {
                val now = state.value
                if (now.similar.any { media in it && now.choices.marksAll(it) }) ReviewMessage.MARKED_GROUP
                else ReviewMessage.MARKED
            }
            null -> ReviewMessage.CLEARED
        }
        if (position != null && choice != null) show(position + 1, message) else say(message)
    }

    /** Keeps every file of the group, or removes that protection. */
    fun protect(group: List<IndexedMedia>, protect: Boolean) {
        change(group, if (protect) Choice.KEEP else null)
        say(if (protect) ReviewMessage.KEPT else ReviewMessage.CLEARED)
    }

    /** Removes the marks for the bin of these files, in every category. */
    fun unmark(items: List<IndexedMedia>) {
        val keys = items.mapTo(mutableSetOf()) { it.key }
        val marked = state.value.choices.marked().filter { it.key in keys }
        if (marked.isNotEmpty()) change(marked, null)
    }

    fun undo() {
        val earlier = history.removeLastOrNull() ?: return
        update(state.value.choices.restored(earlier))
        val items = ready()?.items.orEmpty()
        val position = if (state.value.position == null) -1 else items.indexOfFirst { it.media.key in earlier }
        if (position >= 0) show(position, ReviewMessage.UNDONE) else say(ReviewMessage.UNDONE)
    }

    private fun ready() = state.value.result as? ReviewResult.Ready

    private fun say(message: ReviewMessage?) =
        mutable.update { it.copy(message = message, messages = it.messages + if (message == null) 0 else 1) }

    private fun stopLoading(): Int {
        loading?.cancel()
        return ++turn
    }

    private fun change(items: List<IndexedMedia>, choice: Choice?) {
        val choices = state.value.choices
        history.addLast(items.associate { it.key to choices.marks[it.key] })
        if (history.size > MAX_UNDO) history.removeFirst()
        update(choices.with(items, choice))
    }

    private fun update(choices: Choices) {
        mutable.update { it.copy(choices = choices, canUndo = history.isNotEmpty()) }
        epoch?.let { store.save(it, choices) }
    }

    /** Once for each epoch. Nothing can be chosen before it ends, because [load] waits for it. */
    private suspend fun restore(now: String) = restoring.withLock {
        if (restored == now) return@withLock
        val saved = store.load(now)
        if (epoch != now) return@withLock
        restored = now
        mutable.update { it.copy(choices = saved) }
    }

    private fun load() {
        val mine = stopLoading()
        if (source.readsLocation() != readLocation) duplicates = null
        readLocation = source.readsLocation()
        mutable.update { it.copy(result = ReviewResult.Working()) }
        loading = scope.launch {
            val category = state.value.category ?: return@launch
            try {
                val now = followEpoch()
                restore(now)
                val again = duplicates != null
                val result = read(category, mine)
                if (mine != turn) return@launch
                // The rows of this result can have left the index meanwhile.
                if (source.epoch() != now) throw MediaReadException.AccessChanged()
                publish(category, result, again)
            } catch (stop: CancellationException) {
                throw stop
            } catch (failure: Exception) {
                if (mine != turn) return@launch
                // An earlier result is not valid either.
                if (category == ReviewCategory.DUPLICATES) duplicates = null
                mutable.update { it.copy(result = ReviewResult.Failed(failure.issue()), position = null) }
            }
        }
    }

    private suspend fun read(category: ReviewCategory, mine: Int): ReviewResult.Ready = when (category) {
        ReviewCategory.DUPLICATES -> {
            val report = duplicates?.let { source.recheck(it) } ?: source.duplicates { done, total ->
                if (mine == turn) mutable.update { it.copy(result = ReviewResult.Working(done, total)) }
            }.also { if (mine == turn) duplicates = it }
            ReviewResult.Ready(
                items = report.groups.flatMapIndexed { index, group -> group.items.map { ReviewItem(it, group = index) } },
                groups = report.groups.map { it.items },
                missing = report.missing.only(category.kinds),
                leftOut = LeftOut(report.changed, report.unreadable, report.alone, report.unknownSize),
            )
        }
        ReviewCategory.SIMILAR -> {
            val report = source.similar { done, total ->
                if (mine == turn) mutable.update { it.copy(result = ReviewResult.Working(done, total)) }
            }
            ReviewResult.Ready(
                items = report.groups.flatMapIndexed { index, group -> group.map { ReviewItem(it, group = index) } },
                groups = report.groups,
                missing = report.missing.only(category.kinds),
                leftOut = LeftOut(report.changed, report.unreadable, plain = report.plain),
            )
        }
        ReviewCategory.SCREENSHOTS, ReviewCategory.WHATSAPP -> {
            val report = source.provenance()
            val items = if (category == ReviewCategory.SCREENSHOTS) report.screenshots else report.whatsApp
            ReviewResult.Ready(
                // The likely ones first, so that the two are not mixed.
                items = items.sortedBy { it.evidence }.map { ReviewItem(it.media, it.evidence) },
                missing = report.missing.only(category.kinds),
                leftOut = LeftOut(changed = report.changed, unknownOrigin = report.unknown),
            )
        }
        ReviewCategory.VIDEOS -> {
            val report = source.videos(state.value.order)
            ReviewResult.Ready(
                items = report.videos.map { ReviewItem(it) },
                missing = report.missing.only(category.kinds),
                leftOut = LeftOut(changed = report.changed),
            )
        }
    }

    /** [again] when known groups were only checked again. */
    private fun publish(category: ReviewCategory, result: ReviewResult.Ready, again: Boolean) {
        val before = state.value
        val choices = when {
            category != ReviewCategory.DUPLICATES -> before.choices.withCurrent(result.items.map { it.media })
            again -> before.choices.withConfirmed(result.groups)
            else -> before.choices.withGroups(result.groups)
        }
        val released = choices.marks.size < before.choices.marks.size
        // Undoing could mark again what may now be the only copy, or what changed.
        if (released || (category == ReviewCategory.DUPLICATES && before.choices.losesSomeOf(result.groups))) history.clear()
        if (choices != before.choices || state.value.canUndo != history.isNotEmpty()) update(choices)
        if (released) say(ReviewMessage.RELEASED)
        val position = when {
            before.position == null -> null
            shown == null -> result.items.size
            else -> result.items.indexOfFirst { it.media.key == shown }.takeIf { it >= 0 }
        }
        mutable.update {
            it.copy(
                result = result, position = position,
                similar = if (category == ReviewCategory.SIMILAR) result.groups else it.similar,
            )
        }
        if (before.position != null && position == null) say(ReviewMessage.ITEM_GONE)
    }

    private companion object {
        const val MAX_UNDO = 100
    }
}

/** Without what concerns other kinds. A detached volume can hold any kind. */
internal fun MissingMedia.only(kinds: Set<MediaKind>) = MissingMedia(
    unfinished = unfinished.filterTo(mutableSetOf()) { it.kind in kinds },
    outdated = outdated.filterTo(mutableSetOf()) { it.kind in kinds },
    denied = denied intersect kinds,
    selected = selected intersect kinds,
    detached = detached,
)

private fun Exception.issue(): ScanIssue = when (this) {
    is MediaReadException.AccessChanged -> ScanIssue.ACCESS_CHANGED
    is MediaReadException.VolumeUnavailable -> ScanIssue.VOLUME_CHANGED
    else -> ScanIssue.SOURCE_UNAVAILABLE
}
