package it.rekeep.app.review

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import it.rekeep.app.MainActivity
import it.rekeep.app.R
import it.rekeep.app.categories.CategoryItem
import it.rekeep.app.categories.DuplicateGroup
import it.rekeep.app.categories.DuplicateReport
import it.rekeep.app.categories.Evidence
import it.rekeep.app.categories.MissingMedia
import it.rekeep.app.categories.ProvenanceReport
import it.rekeep.app.categories.VideoOrder
import it.rekeep.app.categories.VideoReport
import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.index.MediaKind as IndexKind
import it.rekeep.app.media.MediaKind
import it.rekeep.app.media.MediaReadException
import it.rekeep.app.media.MediaScope
import it.rekeep.app.work.ScanAccess
import it.rekeep.app.trash.LocationAccess
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import it.rekeep.app.similarity.SimilarReport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReviewScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val items = (1L..5L).map {
        IndexedMedia("card", it, if (it == 5L) IndexKind.VIDEO else IndexKind.IMAGE, 1_234_567, 1_000_000_000, 1, "t")
    }
    private val source = Source()
    private lateinit var session: ReviewSession
    private var fontScale by mutableStateOf(1f)
    private var location by mutableStateOf<LocationAccess?>(null)
    private val edited = mutableListOf<IndexedMedia>()
    private var narrow by mutableStateOf(false)

    @Before
    fun showSyntheticReview() {
        val store = object : ReviewStore {
            override suspend fun load(epoch: String) = Choices()
            override fun save(epoch: String, choices: Choices) = Unit
        }
        session = ReviewSession(CoroutineScope(Dispatchers.Main.immediate), source, store)
        compose.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                val state by session.state.collectAsState(context = Dispatchers.Main.immediate)
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                    MaterialTheme {
                        Box(if (narrow) Modifier.width(320.dp) else Modifier) {
                            val preview: LoadPreview = { media, _ ->
                                // The last one has no preview.
                                if (media.id == 5L) null else Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
                            }
                            ReviewScreen(state, session, preview, {}, location) { edited += it }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun onlyAVideoCanBeEdited() {
        show(0)
        compose.onNodeWithText(compose.activity.getString(R.string.video_edit)).assertDoesNotExist()
        show(4)
        compose.onNodeWithText(compose.activity.getString(R.string.video_edit)).performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(listOf(5L), edited.map { it.id })
    }

    @Test
    fun swipesKeepAndMark() {
        show(0)
        swipe(0.6f)
        assertEquals(Choice.KEEP to 1, choice(0) to position())
        swipe(-0.6f)
        assertEquals(Choice.BIN to 2, choice(1) to position())
        shows(R.string.message_marked)

        // Too short, or vertical.
        swipe(0.2f)
        swipe(-0.2f)
        compose.onNodeWithTag(CARD_TAG).performTouchInput {
            down(center)
            repeat(10) { moveBy(Offset(0f, -height * 0.04f)) }
            up()
        }
        compose.waitForIdle()
        assertEquals(null to 2, choice(2) to position())
    }

    @Test
    fun aRefusedSwipeChangesNothingAndComesBack() {
        open(ReviewCategory.DUPLICATES)
        on { session.choose(items[0], Choice.BIN); session.choose(items[1], Choice.BIN) }
        show(2)
        val before = compose.onNodeWithTag(CARD_TAG).performScrollTo().fetchSemanticsNode().boundsInRoot
        swipe(-0.6f)
        assertEquals(null to 2, choice(2) to position())
        shows(R.string.message_refused_last_copy)
        assertEquals(before, compose.onNodeWithTag(CARD_TAG).performScrollTo().fetchSemanticsNode().boundsInRoot)

        swipe(0.6f)
        show(2)
        swipe(-0.6f)
        assertEquals(Choice.KEEP, choice(2))
        shows(R.string.message_refused_kept)
    }

    @Test
    fun everyGestureHasAButton() {
        show(0)
        click(R.string.choice_keep)
        assertEquals(Choice.KEEP to 1, choice(0) to position())
        click(R.string.choice_bin)
        assertEquals(Choice.BIN to 2, choice(1) to position())
        click(R.string.choice_undo)
        assertEquals(null to 1, choice(1) to position())
        click(R.string.review_previous)
        click(R.string.choice_clear)
        assertEquals(null to 0, choice(0) to position())
        click(R.string.review_next)
        assertEquals(1, position())
        click(R.string.review_back)
        assertNull(position())
        compose.onNodeWithTag(GRID_TAG).assertIsDisplayed()
    }

    /** TalkBack offers them in its menu, for the card and in the grid. */
    @Test
    fun everyGestureIsAnAccessibilityAction() {
        show(0)
        act(compose.onNodeWithTag(CARD_TAG), R.string.choice_keep)
        assertEquals(Choice.KEEP to 1, choice(0) to position())
        act(compose.onNodeWithTag(CARD_TAG), R.string.choice_bin)
        assertEquals(Choice.BIN to 2, choice(1) to position())
        click(R.string.review_back)

        cell(0).assert(hasStateDescription(text(R.string.state_kept)))
        act(cell(0), R.string.choice_clear)
        cell(0).assert(hasStateDescription(text(R.string.state_open)))
        act(cell(0), R.string.choice_bin)
        assertEquals(Choice.BIN, choice(0))
        // The last copy.
        act(cell(2), R.string.choice_bin)
        assertNull(choice(2))
        shows(R.string.message_refused_last_copy)
        cell(2).performClick()
        assertEquals(2, position())
    }

    @Test
    fun outcomesAreAnnounced() {
        show(0)
        click(R.string.choice_keep)
        compose.onNode(hasText(text(R.string.message_kept), substring = true) and hasText(position(2), substring = true))
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))
        click(R.string.review_back)
        act(cell(1), R.string.choice_bin)
        compose.onNodeWithText(text(R.string.message_marked), substring = true).assertIsDisplayed()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))

        // The same outcome twice must be a new text, or TalkBack would stay silent.
        act(cell(2), R.string.choice_keep)
        val texts = List(2) {
            act(cell(2), R.string.choice_bin)
            compose.onNodeWithText(text(R.string.message_refused_kept), substring = true)
                .fetchSemanticsNode().config[SemanticsProperties.Text].single().text
        }
        assertNotEquals(texts[0], texts[1])
    }

    /** With the real view model. The state of the scan does not change here. */
    @Test
    fun aCleanedIndexForgetsTheReview() {
        val real = ViewModelProvider(compose.activity)[ReviewViewModel::class.java].session
        val file = File(compose.activity.noBackupFilesDir, FileReviewStore.NAME)
        compose.waitForIdle()
        on { real.protect(items.take(1), true) }
        compose.waitUntil(10_000) { file.exists() }
        ScanAccess(compose.activity).invalidateResults()
        compose.waitUntil(10_000) { real.state.value.choices == Choices() && !real.state.value.canUndo && !file.exists() }
    }

    @Test
    fun aProtectedGroupCannotBeMarked() {
        open(ReviewCategory.DUPLICATES)
        clickInGrid(compose.activity.getString(R.string.group_protect, 1))
        for (index in 0..2) {
            act(cell(index), R.string.choice_bin)
            assertEquals(Choice.KEEP, choice(index))
        }
        shows(R.string.message_refused_kept)
        clickInGrid(compose.activity.getString(R.string.group_release, 1))
        assertNull(choice(0))
    }

    /** Before the bin, wherever the user looks. */
    @Test
    fun aWholeGroupOfSimilarPhotosIsMarkedWithAWarning() {
        open(ReviewCategory.SIMILAR)
        val warning = compose.activity.resources.getQuantityString(R.plurals.similar_groups_marked, 1, 1)
        inGrid(text(R.string.about_similar))
        inGrid(text(R.string.about_similar_choice))
        inGrid(compose.activity.resources.getQuantityString(R.plurals.left_out_plain, 7, 7))
        cell(0).assert(hasContentDescription(compose.activity.getString(R.string.review_similar, 1, 3, 1), substring = true))
        for (index in 0..1) act(cell(index), R.string.choice_bin)
        compose.onNodeWithText(text(R.string.similar_all_marked)).assertDoesNotExist()
        act(cell(2), R.string.choice_bin)
        assertEquals(List(3) { Choice.BIN }, (0..2).map(::choice))
        shows(R.string.message_marked_group)
        inGrid(text(R.string.similar_all_marked))
        on { session.show(5) }
        compose.onNodeWithText(warning).performScrollTo().assertIsDisplayed()
        click(R.string.choice_undo)
        on { session.show(5) }
        compose.onNodeWithText(warning).assertDoesNotExist()
    }

    @Test
    fun uncertainItemsLookAndSoundDifferent() {
        open(ReviewCategory.SCREENSHOTS)
        cell(0).assert(hasContentDescription(text(R.string.evidence_probable), substring = true))
        cell(1).assert(hasContentDescription(text(R.string.evidence_uncertain), substring = true))
        compose.onAllNodes(hasText(text(R.string.evidence_uncertain)), useUnmergedTree = true).assertCountEquals(1)
        assertTrue("Nothing may be chosen in advance", session.state.value.choices.marks.isEmpty())
    }

    @Test
    fun anIncompleteResultSaysWhatIsMissing() {
        open(ReviewCategory.DUPLICATES)
        compose.onNodeWithText(text(R.string.review_incomplete)).assertDoesNotExist()
        inGrid(text(R.string.about_duplicates))
        source.missing = MissingMedia(
            outdated = setOf(MediaScope("card", MediaKind.IMAGE)), denied = setOf(MediaKind.VIDEO), detached = setOf("sd"),
        )
        on { session.resume() }
        for (id in listOf(R.string.review_incomplete, R.string.missing_outdated, R.string.missing_videos, R.string.missing_detached)) {
            inGrid(text(id))
        }
    }

    /** On Android 10, which has no bin that asks for it. */
    @Test
    fun theDuplicatesAskForTheLocation() {
        val asked = mutableListOf<String>()
        fun access(granted: Boolean, refused: Boolean) = LocationAccess(granted, refused, { asked += "ask" }, { asked += "settings" })
        open(ReviewCategory.DUPLICATES)
        compose.onNodeWithText(text(R.string.review_start)).assertExists()
        compose.onNodeWithText(text(R.string.location_ask)).assertDoesNotExist()
        on { location = access(granted = false, refused = false) }
        clickInGrid(text(R.string.location_ask))
        on { location = access(granted = false, refused = true) }
        clickInGrid(text(R.string.access_settings))
        assertEquals(listOf("ask", "settings"), asked)
        on { location = access(granted = true, refused = false) }
        compose.onNodeWithText(text(R.string.location_ask)).assertDoesNotExist()

        // It can be why the search failed.
        on { location = access(granted = false, refused = false) }
        source.failure = MediaReadException.VolumeUnavailable()
        on { session.searchAgain() }
        click(R.string.location_ask)
        assertEquals(3, asked.size)
        source.failure = null
        open(ReviewCategory.VIDEOS)
        compose.onNodeWithText(text(R.string.location_ask)).assertDoesNotExist()
    }

    @Test
    fun aFailureCanBeRetried() {
        source.failure = MediaReadException.VolumeUnavailable()
        open(ReviewCategory.DUPLICATES)
        shows(R.string.review_issue_volume)
        source.failure = null
        click(R.string.review_retry)
        compose.onNodeWithTag(GRID_TAG).assertIsDisplayed()
    }

    @Test
    fun noTextIsClippedAtDoubleSizeOnANarrowScreen() {
        fontScale = 2f
        narrow = true
        source.missing = MissingMedia(
            setOf(MediaScope("card", MediaKind.IMAGE)), setOf(MediaScope("card", MediaKind.VIDEO)),
            MediaKind.entries.toSet(), MediaKind.entries.toSet(), setOf("sd"),
        )
        for (category in ReviewCategory.entries) {
            open(category)
            for (index in 0 until 12) {
                if (runCatching { compose.onNodeWithTag(GRID_TAG).performScrollToIndex(index) }.isFailure) break
                noTextIsClipped("$category $index")
            }
        }
        for (position in 0..5) {
            open(ReviewCategory.DUPLICATES)
            show(position)
            noTextIsClipped("Item $position")
            if (position < 5) click(R.string.choice_keep)
            val buttons = compose.onAllNodes(hasClickAction())
            for (index in 0 until buttons.fetchSemanticsNodes().size) {
                buttons[index].performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp)
            }
        }
        source.failure = MediaReadException.AccessChanged()
        open(ReviewCategory.VIDEOS)
        noTextIsClipped("Failure")
    }

    /** Every line fits the width given to its text, and none is dropped. */
    private fun noTextIsClipped(where: String) {
        compose.waitForIdle()
        val texts = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true)
        val count = texts.fetchSemanticsNodes().size
        assertTrue(where, count > 0)
        for (index in 0 until count) {
            val layouts = mutableListOf<TextLayoutResult>()
            texts[index].performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val layout = layouts.single()
            val label = "$where: ${layout.layoutInput.text}"
            assertFalse(label, layout.multiParagraph.didExceedMaxLines)
            assertTrue(label, layout.multiParagraph.height <= layout.size.height + 1)
            for (line in 0 until layout.lineCount) {
                assertFalse(label, layout.isLineEllipsized(line))
                assertTrue(label, layout.getLineRight(line) - layout.getLineLeft(line) <= layout.size.width + 1)
            }
        }
    }

    private fun on(action: () -> Unit) {
        compose.runOnUiThread(action)
        compose.waitForIdle()
    }

    private fun open(category: ReviewCategory) = on { session.open(category) }

    private fun show(position: Int) = on {
        if (session.state.value.category == null) session.open(ReviewCategory.DUPLICATES)
        session.show(position)
    }

    private fun choice(index: Int) = session.state.value.choices.of(items[index])

    private fun position() = session.state.value.position

    private fun position(number: Int) = compose.activity.getString(R.string.review_position, number, items.size)

    /** Moves the card by a part of its width. */
    private fun swipe(part: Float) {
        compose.onNodeWithTag(CARD_TAG).performScrollTo().performTouchInput {
            down(center)
            repeat(20) { moveBy(Offset(width * part / 20, 0f)) }
            up()
        }
        compose.waitForIdle()
    }

    private fun text(@StringRes id: Int) = compose.activity.getString(id)

    private fun shows(@StringRes id: Int) {
        compose.onNode(hasText(text(id), substring = true)).assertExists()
    }

    private fun click(@StringRes id: Int) {
        compose.onNodeWithText(text(id)).performScrollTo().assertHasClickAction().performClick()
        compose.waitForIdle()
    }

    private fun inGrid(text: String) = compose.onNodeWithTag(GRID_TAG).performScrollToNode(hasText(text)).let {
        compose.onNodeWithText(text).assertIsDisplayed()
    }

    private fun clickInGrid(text: String) {
        inGrid(text).performClick()
        compose.waitForIdle()
    }

    private fun cell(index: Int): SemanticsNodeInteraction {
        val total = (session.state.value.result as ReviewResult.Ready).items.size
        val description = hasContentDescription(" " + compose.activity.getString(R.string.review_position, index + 1, total), substring = true)
        compose.onNodeWithTag(GRID_TAG).performScrollToNode(description)
        return compose.onNode(description and hasClickAction())
    }

    private fun act(node: SemanticsNodeInteraction, @StringRes label: Int) {
        val actions = node.fetchSemanticsNode().config[SemanticsActions.CustomActions]
        compose.runOnUiThread { assertTrue(actions.single { it.label == text(label) }.action()) }
        compose.waitForIdle()
    }

    private inner class Source : ReviewSource {
        var missing = MissingMedia()
        var failure: Exception? = null

        override suspend fun duplicates(onProgress: suspend (Int, Int) -> Unit): DuplicateReport {
            failure?.let { throw it }
            return DuplicateReport(
                listOf(DuplicateGroup(1_234_567, items.take(3)), DuplicateGroup(1_234_567, items.drop(3))), 5, 1, 2_000, 3, 4, missing,
            )
        }

        override suspend fun recheck(report: DuplicateReport) = duplicates { _, _ -> }

        override suspend fun similar(onProgress: suspend (Int, Int) -> Unit) =
            SimilarReport(listOf(items.take(3), items.drop(3)), 1, 2, 7, missing)

        override suspend fun provenance(): ProvenanceReport {
            val found = listOf(CategoryItem(items[0], Evidence.PROBABLE), CategoryItem(items[1], Evidence.UNCERTAIN))
            return ProvenanceReport(found, found, 3, 2, missing)
        }

        override suspend fun videos(order: VideoOrder): VideoReport {
            failure?.let { throw it }
            return VideoReport(listOf(items[4]), 0, missing)
        }

        override fun readsLocation() = true

        override fun epoch() = ""
    }
}
