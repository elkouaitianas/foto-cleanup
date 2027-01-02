package it.rekeep.app.review

import android.graphics.Bitmap
import android.os.Build
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridItemSpanScope
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import it.rekeep.app.DetailText
import it.rekeep.app.InfoPanel
import it.rekeep.app.R
import it.rekeep.app.categories.Evidence
import it.rekeep.app.categories.MissingMedia
import it.rekeep.app.categories.VideoOrder
import it.rekeep.app.dashboard.Action
import it.rekeep.app.dashboard.SecondaryAction
import it.rekeep.app.dashboard.countText
import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.index.MediaKind as IndexKind
import it.rekeep.app.media.MediaKind
import it.rekeep.app.permissions.MediaAccess
import it.rekeep.app.permissions.MediaPermissions
import it.rekeep.app.trash.marked
import it.rekeep.app.work.ScanIssue
import it.rekeep.app.work.coverage
import it.rekeep.app.trash.KeepScreenOn
import it.rekeep.app.trash.LocationAccess
import it.rekeep.app.trash.LocationPanel
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

internal typealias LoadPreview = suspend (media: IndexedMedia, pixels: Int) -> Bitmap?

/** On the home screen, only with a finished scan. */
@Composable
internal fun ReviewPanel(access: MediaAccess, open: (ReviewCategory) -> Unit) {
    InfoPanel(stringResource(R.string.review_title)) {
        DetailText(stringResource(R.string.review_hint))
        for (category in ReviewCategory.entries) {
            if (category.kinds.any { access.coverage(it) != null }) {
                SecondaryAction(category.title()) { open(category) }
            }
        }
    }
}

@Composable
internal fun ReviewScreen(
    state: ReviewState,
    session: ReviewSession,
    preview: LoadPreview,
    openBin: () -> Unit,
    location: LocationAccess? = null,
    editVideo: (IndexedMedia) -> Unit,
) {
    val category = state.category ?: return
    val asking = location?.takeIf { category in COMPARED && !it.granted }
    // It outlives the grid, which leaves the screen while one item is shown or the results are checked.
    val grid = key(category, state.order) { rememberLazyGridState() }
    Box(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).safeDrawingPadding(),
        contentAlignment = Alignment.TopCenter,
    ) {
        when (val result = state.result) {
            is ReviewResult.Working -> Page(category, session) {
                Working(category, result)
                if (asking != null) LocationPanel(asking, R.string.location_left_out)
            }
            is ReviewResult.Failed -> Page(category, session) {
                Announced(stringResource(result.issue.text()))
                Action(R.string.review_retry, session::searchAgain)
                if (asking != null) LocationPanel(asking, R.string.location_left_out)
            }
            is ReviewResult.Ready -> when (val position = state.position) {
                null -> Column(Modifier.fillMaxSize()) {
                    ResultGrid(category, state, result, session, preview, grid, asking, Modifier.weight(1f))
                    Outcome(state, session, openBin)
                }
                result.items.size -> Page(category, session) { Summary(state, result, session, openBin) }
                else -> Page(category, session) { SingleItem(state, result, position, session, preview, editVideo) }
            }
        }
    }
}

@Composable
private fun Page(category: ReviewCategory, session: ReviewSession, content: @Composable () -> Unit) {
    Column(
        Modifier.widthIn(max = 560.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(PAGE_PADDING),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Header(category, session)
        content()
    }
}

@Composable
private fun Header(category: ReviewCategory, session: ReviewSession) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedButton({ session.back() }, Modifier.heightIn(min = 48.dp)) {
            Text(stringResource(R.string.review_back))
        }
        Heading(stringResource(category.title()))
    }
}

@Composable
internal fun Heading(text: String) {
    Text(
        text, Modifier.semantics { heading() }, MaterialTheme.colorScheme.onBackground,
        style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold,
    )
}

/** TalkBack reads it when it changes. */
@Composable
internal fun Announced(text: String) {
    Text(
        text, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold,
    )
}

/** What the user can still change. */
@Composable
internal fun Warning(text: String) {
    Text(text, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
}

/** A no-break space tells an outcome from an equal one before it. Otherwise TalkBack would not read it again. */
@Composable
private fun ReviewState.outcome(): String? =
    message?.let { stringResource(it.text()) + if (messages % 2 == 0) "\u00A0" else "" }

@Composable
private fun Working(category: ReviewCategory, result: ReviewResult.Working) {
    if (category == ReviewCategory.SIMILAR) KeepScreenOn()
    Announced(stringResource(R.string.review_working))
    if (result.total == 0) LinearProgressIndicator(Modifier.fillMaxWidth()) else {
        LinearProgressIndicator({ result.done.toFloat() / result.total }, Modifier.fillMaxWidth())
        DetailText(stringResource(R.string.review_comparing, result.done, result.total))
    }
    if (category == ReviewCategory.SIMILAR) DetailText(stringResource(R.string.similar_working))
}

@Composable
private fun ResultGrid(
    category: ReviewCategory,
    state: ReviewState,
    result: ReviewResult.Ready,
    session: ReviewSession,
    preview: LoadPreview,
    grid: LazyGridState,
    asking: LocationAccess?,
    modifier: Modifier,
) {
    // The text inside a cell needs more room when it is larger.
    val cell = 104.dp * LocalDensity.current.fontScale.coerceIn(1f, 2f)
    val whole: LazyGridItemSpanScope.() -> GridItemSpan = { GridItemSpan(maxLineSpan) }
    LazyVerticalGrid(
        columns = GridCells.Adaptive(cell),
        modifier = modifier.fillMaxWidth().testTag(GRID_TAG),
        state = grid,
        contentPadding = PAGE_PADDING,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(span = whole) { Header(category, session) }
        item(span = whole) { Missing(result) }
        item(span = whole) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (result.items.isEmpty()) Heading(stringResource(R.string.review_empty)) else {
                    Totals(state.choices, result)
                    Action(R.string.review_start, session::showNextToReview)
                }
                if (category == ReviewCategory.VIDEOS) Orders(state.order, session::sort)
            }
        }
        if (asking != null) item(span = whole) { LocationPanel(asking, R.string.location_left_out) }
        item(span = whole) { About(category, result, session) }
        if (result.groups.isEmpty()) {
            itemsIndexed(result.items, key = { _, item -> item.media.itemKey() }) { index, item ->
                Cell(category, item, index, result, state.choices, session, preview)
            }
        } else {
            var first = 0
            result.groups.forEachIndexed { number, group ->
                val start = first
                first += group.size
                item(key = "group-$number", span = whole) { GroupHeader(category, number, group, state.choices, session) }
                itemsIndexed(group, key = { _, media -> media.itemKey() }) { index, _ ->
                    Cell(category, result.items[start + index], start + index, result, state.choices, session, preview)
                }
            }
        }
    }
}

/** Below the grid, so that a refused choice is seen and read from any point of it. */
@Composable
private fun Outcome(state: ReviewState, session: ReviewSession, openBin: () -> Unit) {
    val marked = state.choices.marked().size
    if (state.message == null && !state.canUndo && marked == 0) return
    Column(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        state.outcome()?.let { Announced(it) }
        if (state.canUndo) SecondaryAction(R.string.choice_undo, session::undo)
        if (marked > 0) SecondaryAction(R.string.bin_open, openBin)
    }
}

@Composable
private fun Missing(result: ReviewResult.Ready) {
    val missing = missingTexts(result.missing)
    if (missing.isEmpty()) return
    InfoPanel(stringResource(R.string.review_incomplete)) { missing.forEach { DetailText(stringResource(it)) } }
}

@Composable
private fun About(category: ReviewCategory, result: ReviewResult.Ready, session: ReviewSession) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SecondaryAction(R.string.review_again, session::searchAgain)
        val about = aboutTexts(category, MediaPermissions.readsLocation(LocalContext.current), HAS_BIN)
        val excluded = leftOutTexts(result.leftOut)
        if (about.isNotEmpty() || excluded.isNotEmpty()) {
            InfoPanel(stringResource(R.string.review_about)) {
                about.forEach { DetailText(stringResource(it)) }
                excluded.forEach { (text, count) -> DetailText(countText(text, count.toLong())) }
            }
        }
    }
}

@Composable
private fun Totals(choices: Choices, result: ReviewResult.Ready) {
    val byChoice = remember(choices, result) { result.items.groupBy({ choices.of(it.media) }, { it.media }) }
    val marked = byChoice[Choice.BIN].orEmpty()
    Column {
        DetailText(countText(R.plurals.review_open, byChoice[null].orEmpty().size.toLong()))
        DetailText(countText(R.plurals.review_kept, byChoice[Choice.KEEP].orEmpty().size.toLong()))
        DetailText(pluralStringResource(
            R.plurals.review_marked, marked.size, marked.size, sizeText(marked.sumOf { it.size ?: 0 }),
        ))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Orders(current: VideoOrder, sort: (VideoOrder) -> Unit) {
    Column {
        DetailText(stringResource(R.string.order_title))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (order in VideoOrder.entries) {
                FilterChip(
                    selected = order == current, onClick = { if (order != current) sort(order) },
                    label = { Text(stringResource(order.text())) }, modifier = Modifier.heightIn(min = 48.dp),
                )
            }
        }
    }
}

@Composable
private fun GroupHeader(category: ReviewCategory, number: Int, group: List<IndexedMedia>, choices: Choices, session: ReviewSession) {
    Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            if (category == ReviewCategory.SIMILAR) pluralStringResource(
                R.plurals.similar_title, group.size, group.size, number + 1, sizeText(group.sumOf { it.size ?: 0 }),
            ) else pluralStringResource(
                R.plurals.group_title, group.size, group.size, number + 1, sizeText(group.first().size),
            ),
            Modifier.semantics { heading() }, MaterialTheme.colorScheme.onBackground,
            style = MaterialTheme.typography.titleMedium,
        )
        if (category == ReviewCategory.SIMILAR && choices.marksAll(group)) Warning(stringResource(R.string.similar_all_marked))
        val protected = group.all { choices.of(it) == Choice.KEEP }
        OutlinedButton({ session.protect(group, !protected) }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(stringResource(if (protected) R.string.group_release else R.string.group_protect, number + 1))
        }
    }
}

@Composable
private fun Cell(
    category: ReviewCategory,
    item: ReviewItem,
    index: Int,
    result: ReviewResult.Ready,
    choices: Choices,
    session: ReviewSession,
    preview: LoadPreview,
) {
    val colors = MaterialTheme.colorScheme
    val choice = choices.of(item.media)
    val description = description(category, item, index, result)
    val state = stringResource(choice.text())
    val commands = commands(item.media, choice, session)
    Box(
        Modifier.aspectRatio(1f).clip(RoundedCornerShape(12.dp)).background(colors.surfaceVariant)
            .border(if (choice == null) 0.dp else 3.dp, choice.color(), RoundedCornerShape(12.dp))
            .clickable { session.show(index) }
            .semantics(mergeDescendants = true) {
                contentDescription = description
                stateDescription = state
                customActions = commands
            },
    ) {
        Preview(item.media, CELL_PIXELS, ContentScale.Crop, preview)
        // The description already says all this.
        Column(Modifier.align(Alignment.BottomStart).clearAndSetSemantics {}) {
            item.evidence?.takeIf { it == Evidence.UNCERTAIN }?.let { Badge(R.string.evidence_uncertain) }
            if (item.media.kind == IndexKind.VIDEO) Badge(R.string.kind_video)
            when (choice) {
                Choice.KEEP -> Badge(R.string.badge_kept)
                Choice.BIN -> Badge(R.string.badge_marked)
                null -> Unit
            }
        }
    }
}

@Composable
private fun Badge(@StringRes text: Int) {
    Text(
        stringResource(text),
        Modifier.background(MaterialTheme.colorScheme.surface).padding(horizontal = 6.dp, vertical = 2.dp),
        MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.labelMedium,
    )
}

@Composable
private fun SingleItem(
    state: ReviewState,
    result: ReviewResult.Ready,
    position: Int,
    session: ReviewSession,
    preview: LoadPreview,
    editVideo: (IndexedMedia) -> Unit,
) {
    val item = result.items[position]
    val media = item.media
    val choice = state.choices.of(media)
    val description = description(requireNotNull(state.category), item, position, result)
    val stateText = stringResource(choice.text())
    val commands = commands(media, choice, session)
    key(media.key) {
        SwipeCard(
            onKeep = { session.choose(media, Choice.KEEP) },
            onBin = { session.choose(media, Choice.BIN) },
            modifier = Modifier.testTag(CARD_TAG).semantics(mergeDescendants = true) {
                contentDescription = description
                stateDescription = stateText
                customActions = commands
            },
        ) { Preview(media, CARD_PIXELS, ContentScale.Fit, preview) }
    }
    // One text, so that TalkBack reads the outcome of a choice together with the next item.
    Announced(listOfNotNull(state.outcome(), description, stateText).joinToString("\n"))
    if (choice != Choice.KEEP) Action(R.string.choice_keep) { session.choose(media, Choice.KEEP) }
    if (choice != Choice.BIN) SecondaryAction(R.string.choice_bin) { session.choose(media, Choice.BIN) }
    if (choice != null) SecondaryAction(R.string.choice_clear) { session.choose(media, null) }
    if (state.canUndo) SecondaryAction(R.string.choice_undo, session::undo)
    if (position > 0) SecondaryAction(R.string.review_previous) { session.show(position - 1) }
    SecondaryAction(R.string.review_next) { session.show(position + 1) }
    if (media.kind == IndexKind.VIDEO) SecondaryAction(R.string.video_edit) { editVideo(media) }
    DetailText(stringResource(R.string.review_swipe))
    aboutTexts(requireNotNull(state.category), MediaPermissions.readsLocation(LocalContext.current), HAS_BIN).forEach { DetailText(stringResource(it)) }
}

/** Follows the finger. A card that is not accepted comes back. The commands below do the same as the gesture. */
@Composable
private fun SwipeCard(
    onKeep: () -> Unit,
    onBin: () -> Unit,
    modifier: Modifier,
    content: @Composable () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val offset = remember { Animatable(0f) }
        val scope = rememberCoroutineScope()
        val limit = constraints.maxWidth / 3f
        Box(
            modifier.offset { IntOffset(offset.value.roundToInt(), 0) }
                .draggable(
                    rememberDraggableState { delta -> scope.launch { offset.snapTo(offset.value + delta) } },
                    Orientation.Horizontal,
                    onDragStopped = {
                        if (abs(offset.value) >= limit) (if (offset.value > 0) onKeep else onBin)()
                        offset.animateTo(0f)
                    },
                )
                .fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(20.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
        ) {
            content()
            val hint = when {
                offset.value >= limit -> R.string.choice_keep
                offset.value <= -limit -> R.string.choice_bin
                else -> null
            }
            if (hint != null) Box(Modifier.align(Alignment.TopCenter).padding(16.dp).clearAndSetSemantics {}) { Badge(hint) }
        }
    }
}

@Composable
private fun Summary(state: ReviewState, result: ReviewResult.Ready, session: ReviewSession, openBin: () -> Unit) {
    Announced(listOfNotNull(
        state.outcome(), stringResource(R.string.review_finished),
    ).joinToString("\n"))
    Totals(state.choices, result)
    WholeGroups(state.choices.wholeGroups)
    DetailText(stringResource(R.string.review_hint))
    if (state.choices.marked().isNotEmpty()) Action(R.string.bin_open, openBin)
    SecondaryAction(R.string.review_grid) { session.back() }
    if (state.canUndo) SecondaryAction(R.string.choice_undo, session::undo)
    if (result.items.isNotEmpty()) SecondaryAction(R.string.review_previous) { session.show(result.items.size - 1) }
}

@Composable
internal fun Preview(media: IndexedMedia, pixels: Int, scale: ContentScale, load: LoadPreview) {
    val loaded by produceState<Loaded?>(null, media, pixels) { value = Loaded(load(media, pixels)) }
    val bitmap = loaded?.bitmap
    if (bitmap != null) {
        Image(remember(bitmap) { bitmap.asImageBitmap() }, null, Modifier.fillMaxSize(), contentScale = scale)
    } else if (loaded != null) {
        Box(Modifier.fillMaxSize().padding(6.dp), Alignment.TopCenter) {
            Text(
                stringResource(R.string.no_preview), color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center,
            )
        }
    }
}

private class Loaded(val bitmap: Bitmap?)

/** Said before the bin, because nothing protects one photo of a similar group. */
@Composable
internal fun WholeGroups(count: Int) {
    if (count > 0) Warning(countText(R.plurals.similar_groups_marked, count.toLong()))
}

/** The same commands as the gestures, in the TalkBack menu. */
@Composable
private fun commands(media: IndexedMedia, choice: Choice?, session: ReviewSession): List<CustomAccessibilityAction> {
    @Composable
    fun command(@StringRes label: Int, next: Choice?) =
        CustomAccessibilityAction(stringResource(label)) { session.choose(media, next); true }
    return listOfNotNull(
        if (choice != Choice.KEEP) command(R.string.choice_keep, Choice.KEEP) else null,
        if (choice != Choice.BIN) command(R.string.choice_bin, Choice.BIN) else null,
        if (choice != null) command(R.string.choice_clear, null) else null,
    )
}

/** Position, kind, copy, date, size and evidence. Everything that the image and the badges show. */
@Composable
private fun description(category: ReviewCategory, item: ReviewItem, index: Int, result: ReviewResult.Ready): String {
    val media = item.media
    val group = item.group?.let { number ->
        val copies = result.groups[number]
        stringResource(if (category == ReviewCategory.SIMILAR) R.string.review_similar else R.string.review_copy, copies.indexOfFirst { it.key == media.key } + 1, copies.size, number + 1)
    }
    return listOfNotNull(
        stringResource(if (media.kind == IndexKind.VIDEO) R.string.kind_video else R.string.kind_photo) + " " +
            stringResource(R.string.review_position, index + 1, result.items.size),
        group,
        item.evidence?.let { stringResource(if (it == Evidence.PROBABLE) R.string.evidence_probable else R.string.evidence_uncertain) },
        media.dateModified?.let {
            DateUtils.formatDateTime(
                LocalContext.current, it * 1_000, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR,
            )
        } ?: stringResource(R.string.unknown_date),
        sizeText(media.size),
    ).joinToString(" · ")
}

@Composable
internal fun sizeText(size: Long?): String =
    size?.let { Formatter.formatFileSize(LocalContext.current, it) } ?: stringResource(R.string.unknown_size)

@Composable
private fun Choice?.color() = when (this) {
    Choice.KEEP -> MaterialTheme.colorScheme.primary
    Choice.BIN -> MaterialTheme.colorScheme.error
    null -> Color.Transparent
}

private fun IndexedMedia.itemKey() = "$volume/$id"

/** Nothing missing means that the result is complete. */
internal fun missingTexts(missing: MissingMedia): List<Int> = buildList {
    if (missing.unfinished.isNotEmpty()) add(R.string.missing_unfinished)
    if (missing.outdated.isNotEmpty()) add(R.string.missing_outdated)
    if (MediaKind.IMAGE in missing.denied) add(R.string.missing_photos)
    if (MediaKind.VIDEO in missing.denied) add(R.string.missing_videos)
    if (missing.selected.isNotEmpty()) add(R.string.missing_selected)
    if (missing.detached.isNotEmpty()) add(R.string.missing_detached)
}

internal fun leftOutTexts(leftOut: LeftOut): List<Pair<Int, Int>> = listOf(
    R.plurals.left_out_changed to leftOut.changed,
    R.plurals.left_out_unreadable to leftOut.unreadable,
    R.plurals.left_out_alone to leftOut.alone,
    R.plurals.left_out_unknown_size to leftOut.unknownSize,
    R.plurals.left_out_unknown_origin to leftOut.unknownOrigin,
    R.plurals.left_out_plain to leftOut.plain,
).filter { (_, count) -> count > 0 }

internal fun aboutTexts(category: ReviewCategory, readsLocation: Boolean, hasBin: Boolean): List<Int> = when (category) {
    ReviewCategory.DUPLICATES -> listOfNotNull(
        R.string.about_duplicates,
        R.string.about_location.takeIf { !readsLocation },
        R.string.about_location_bin.takeIf { !readsLocation && hasBin },
        R.string.about_last_copy,
    )
    ReviewCategory.SIMILAR -> listOf(R.string.about_similar, R.string.about_similar_choice, R.string.about_similar_limits)
    ReviewCategory.SCREENSHOTS, ReviewCategory.WHATSAPP -> listOf(R.string.about_origin)
    ReviewCategory.VIDEOS -> emptyList()
}

@StringRes
internal fun ReviewCategory.title(): Int = when (this) {
    ReviewCategory.DUPLICATES -> R.string.category_duplicates
    ReviewCategory.SIMILAR -> R.string.category_similar
    ReviewCategory.SCREENSHOTS -> R.string.category_screenshots
    ReviewCategory.WHATSAPP -> R.string.category_whatsapp
    ReviewCategory.VIDEOS -> R.string.category_videos
}

@StringRes
internal fun ScanIssue.text(): Int = when (this) {
    ScanIssue.ACCESS_CHANGED -> R.string.review_issue_access
    ScanIssue.VOLUME_CHANGED -> R.string.review_issue_volume
    ScanIssue.SOURCE_UNAVAILABLE -> R.string.review_issue_source
}

@StringRes
internal fun ReviewMessage.text(): Int = when (this) {
    ReviewMessage.KEPT -> R.string.message_kept
    ReviewMessage.MARKED -> R.string.message_marked
    ReviewMessage.MARKED_GROUP -> R.string.message_marked_group
    ReviewMessage.CLEARED -> R.string.message_cleared
    ReviewMessage.UNDONE -> R.string.message_undone
    ReviewMessage.REFUSED_KEPT -> R.string.message_refused_kept
    ReviewMessage.REFUSED_LAST_COPY -> R.string.message_refused_last_copy
    ReviewMessage.ITEM_GONE -> R.string.message_item_gone
    ReviewMessage.RELEASED -> R.string.message_released
}

@StringRes
private fun Choice?.text(): Int = when (this) {
    Choice.KEEP -> R.string.state_kept
    Choice.BIN -> R.string.state_marked
    null -> R.string.state_open
}

@StringRes
internal fun VideoOrder.text(): Int = when (this) {
    VideoOrder.LARGEST -> R.string.order_largest
    VideoOrder.SMALLEST -> R.string.order_smallest
    VideoOrder.NEWEST -> R.string.order_newest
    VideoOrder.OLDEST -> R.string.order_oldest
}

internal val PAGE_PADDING = PaddingValues(horizontal = 20.dp, vertical = 20.dp)
private const val CELL_PIXELS = 320
private const val CARD_PIXELS = 1_080

/** Categories for which the files are opened. */
private val COMPARED = setOf(ReviewCategory.DUPLICATES, ReviewCategory.SIMILAR)
private val HAS_BIN = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
internal const val GRID_TAG = "review-grid"
internal const val CARD_TAG = "review-card"
