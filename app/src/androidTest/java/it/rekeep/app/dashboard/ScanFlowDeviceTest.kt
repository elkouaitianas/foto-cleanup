package it.rekeep.app.dashboard

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import it.rekeep.app.MainActivity
import it.rekeep.app.R
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScanFlowDeviceTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    /** The emulator workflow adds synthetic media, grants access and passes the MediaStore counts. */
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun scansTheSyntheticGallery() {
        val arguments = InstrumentationRegistry.getArguments()
        val photos = arguments.getString("expectedPhotos")?.toInt()
        val videos = arguments.getString("expectedVideos")?.toInt()
        assumeTrue(photos != null && videos != null)
        val resources = compose.activity.resources

        val start = hasText(resources.getString(R.string.scan_start))
        compose.waitUntilExactlyOneExists(start, 10_000)
        compose.onNode(start).performScrollTo().performClick()
        compose.waitUntilExactlyOneExists(hasText(resources.getString(R.string.scan_complete)), 60_000)
        for ((plural, count) in listOf(R.plurals.photo_count to photos!!, R.plurals.video_count to videos!!)) {
            compose.onNodeWithText(resources.getQuantityString(plural, count, count.toLong())).assertExists()
        }
    }
}
