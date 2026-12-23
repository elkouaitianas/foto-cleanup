package it.rekeep.app.dashboard

import androidx.activity.compose.setContent
import androidx.annotation.StringRes
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.semantics.ProgressBarRangeInfo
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
                        HomeScreen(lightTheme = false, onLightThemeChange = {}) {
                            ScanDashboard(access, scan, offerSettings, actions)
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
