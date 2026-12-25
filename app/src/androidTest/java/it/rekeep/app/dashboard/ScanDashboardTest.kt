package it.rekeep.app.dashboard

import androidx.activity.compose.setContent
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import it.rekeep.app.HomeScreen
import it.rekeep.app.MainActivity
import it.rekeep.app.R
import it.rekeep.app.permissions.MediaAccess
import it.rekeep.app.permissions.MediaAccessStatus
import it.rekeep.app.work.ScanIssue
import it.rekeep.app.work.ScanState
import it.rekeep.app.work.ScanStatus
import it.rekeep.app.work.ScanTotals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.Rule
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScanDashboardTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private val full = MediaAccess(true, true, false, MediaAccessStatus.GRANTED)
    private val totals = ScanTotals(photoCount = 1, videoCount = 30_000, photoBytes = 10, videoBytes = 20)
    private var access by mutableStateOf(full)
    private var scan by mutableStateOf<ScanState?>(null)
    private var offerSettings by mutableStateOf(false)
    private var fontScale by mutableStateOf(1f)
    private var narrow by mutableStateOf(false)
    private val calls = mutableListOf<String>()

    @Before
    fun showSyntheticState() {
        val actions = ScanActions(
            requestAccess = { calls += "access" },
            openSettings = { calls += "settings" },
            start = { calls += "start" },
            pause = { calls += "pause" },
            retry = { calls += "retry" },
        )
        compose.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                    MaterialTheme {
                        Box(if (narrow) Modifier.width(320.dp) else Modifier) {
                            HomeScreen(lightTheme = false, onLightThemeChange = {}) {
                                ScanDashboard(access, scan, offerSettings, actions)
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun missingAccessOffersOnlyTheRequestAndThenSettings() {
        access = MediaAccess(false, false, false, MediaAccessStatus.DENIED)
        scan = ScanState(ScanStatus.COMPLETE, totals = totals)
        shows(R.string.scope_denied)
        hides(R.string.scan_complete)
        hides(R.string.access_settings)
        click(R.string.access_allow)

        access = MediaAccess(false, false, false, MediaAccessStatus.REVOKED)
        offerSettings = true
        shows(R.string.scope_revoked)
        click(R.string.access_settings)
        assertEquals(listOf("access", "settings"), calls)
    }

    @Test
    fun partialAccessShowsItsScopeAndOmitsUnreadableKinds() {
        access = MediaAccess(true, false, false, MediaAccessStatus.PARTIAL)
        scan = ScanState(ScanStatus.COMPLETE, totals = totals)
        shows(R.string.scope_photos)
        count(R.plurals.photo_count, 1).performScrollTo().assertIsDisplayed()
        count(R.plurals.video_count, 30_000).assertDoesNotExist()
        click(R.string.access_change)

        access = MediaAccess(false, false, true, MediaAccessStatus.PARTIAL)
        shows(R.string.scope_selected)
        count(R.plurals.video_count, 30_000).performScrollTo().assertIsDisplayed()
        assertEquals(listOf("access"), calls)
    }

    @Test
    fun scanLifecycleOffersTheMatchingCommand() {
        scan = ScanState(ScanStatus.IDLE)
        shows(R.string.scan_idle)
        click(R.string.scan_start)

        scan = ScanState(ScanStatus.QUEUED)
        shows(R.string.scan_queued)
        click(R.string.scan_pause)

        scan = ScanState(ScanStatus.RUNNING, processed = 512)
        shows(R.string.scan_running)
        compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertExists()
        count(R.plurals.scan_processed, 512).performScrollTo().assertIsDisplayed()
        click(R.string.scan_pause)

        scan = ScanState(ScanStatus.PAUSED)
        shows(R.string.scan_paused)
        click(R.string.scan_resume)

        scan = ScanState(ScanStatus.COMPLETE, totals = totals)
        shows(R.string.scan_complete)
        count(R.plurals.photo_count, 1).performScrollTo().assertIsDisplayed()
        count(R.plurals.video_count, 30_000).performScrollTo().assertIsDisplayed()
        click(R.string.scan_update)
        assertEquals(listOf("start", "pause", "pause", "start", "start"), calls)
    }

    @Test
    fun everyFailureIsExplainedAndRecoverable() {
        val messages = mapOf(
            ScanIssue.ACCESS_CHANGED to R.string.issue_access,
            ScanIssue.VOLUME_CHANGED to R.string.issue_volume,
            ScanIssue.SOURCE_UNAVAILABLE to R.string.issue_source,
        )
        assertEquals(ScanIssue.entries.toSet(), messages.keys)
        for ((issue, message) in messages) {
            scan = ScanState(ScanStatus.FAILED, issue = issue)
            shows(message)
            click(R.string.scan_retry)
        }
        assertEquals(List(3) { "retry" }, calls)
    }

    @Test
    fun largeTextKeepsStateAnnouncedAndCommandsReachable() {
        fontScale = 2f
        scan = ScanState(ScanStatus.FAILED, issue = ScanIssue.ACCESS_CHANGED)
        compose.onNodeWithText(text(R.string.issue_access)).performScrollTo()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))
        compose.onNodeWithText(text(R.string.scan_retry)).performScrollTo()
            .assertIsDisplayed().assertHasClickAction().assertHeightIsAtLeast(48.dp)
        compose.onNodeWithText(text(R.string.light_theme)).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun emptyGalleryIsACompleteResult() {
        scan = ScanState(ScanStatus.COMPLETE, totals = ScanTotals(0, 0, 0, 0))
        shows(R.string.scan_complete)
        count(R.plurals.photo_count, 0).performScrollTo().assertIsDisplayed()
        count(R.plurals.video_count, 0).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun totalsSayWhenTheyWereRead() {
        val label = text(R.string.scan_completed_at).substringBefore("%")
        scan = ScanState(ScanStatus.COMPLETE, totals = totals)
        compose.onNode(hasText(label, substring = true)).assertDoesNotExist()

        scan = ScanState(ScanStatus.COMPLETE, totals = totals, completedAt = 1_000_000_000_000)
        compose.onNode(hasText(label, substring = true) and hasText("2001", substring = true))
            .performScrollTo().assertIsDisplayed()
    }

    @Test
    fun noTextIsClippedAtDoubleSizeOnANarrowScreen() {
        fontScale = 2f
        narrow = true
        offerSettings = true
        val large = ScanTotals(1_234_567, 1_234_567, 9_876_543_210_123, 9_876_543_210_123)
        val states = listOf(
            ScanState(ScanStatus.IDLE),
            ScanState(ScanStatus.QUEUED),
            ScanState(ScanStatus.RUNNING, processed = 1_234_567),
            ScanState(ScanStatus.PAUSED),
            ScanState(ScanStatus.COMPLETE, totals = large, completedAt = 1_000_000_000_000),
        ) + ScanIssue.entries.map { ScanState(ScanStatus.FAILED, issue = it) }
        val scopes = listOf(
            full,
            MediaAccess(false, false, true, MediaAccessStatus.PARTIAL),
            MediaAccess(false, false, false, MediaAccessStatus.REVOKED),
        )
        for (scope in scopes) for (state in states) {
            access = scope
            scan = state
            compose.waitForIdle()
            val texts = compose.onAllNodes(
                SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult),
                useUnmergedTree = true,
            )
            val count = texts.fetchSemanticsNodes().size
            assertTrue(count > 0)
            for (index in 0 until count) {
                texts[index].performScrollTo().assertIsDisplayed()
                val layouts = mutableListOf<TextLayoutResult>()
                texts[index].performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                val layout = layouts.single()
                val label = "$scope $state: ${layout.layoutInput.text}"
                // hasVisualOverflow compares with the available width here, even when the text is narrower.
                assertFalse(label, layout.multiParagraph.didExceedMaxLines)
                assertTrue(label, layout.multiParagraph.height <= layout.size.height + 1)
                for (line in 0 until layout.lineCount) {
                    assertFalse(label, layout.isLineEllipsized(line))
                    val width = layout.getLineRight(line) - layout.getLineLeft(line)
                    assertTrue("$label: $width > ${layout.size.width}", width <= layout.size.width + 1)
                }
                // The visible bounds are smaller than the node when a parent clips it.
                val node = texts[index].fetchSemanticsNode()
                assertEquals(label, node.size.width.toFloat(), node.boundsInRoot.width, 1f)
                assertEquals(label, node.size.height.toFloat(), node.boundsInRoot.height, 1f)
            }
            val buttons = compose.onAllNodes(hasClickAction())
            for (index in 0 until buttons.fetchSemanticsNodes().size) {
                buttons[index].performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp)
            }
        }
    }

    private fun text(@StringRes id: Int) = compose.activity.getString(id)

    private fun shows(@StringRes id: Int) {
        compose.onNodeWithText(text(id)).performScrollTo().assertIsDisplayed()
    }

    private fun hides(@StringRes id: Int) = compose.onNodeWithText(text(id)).assertDoesNotExist()

    private fun click(@StringRes id: Int) {
        compose.onNodeWithText(text(id)).performScrollTo().performClick()
        compose.waitForIdle()
    }

    private fun count(plural: Int, value: Long) =
        compose.onNode(hasText(compose.activity.resources.getQuantityString(plural, value.toInt(), value)))
}
