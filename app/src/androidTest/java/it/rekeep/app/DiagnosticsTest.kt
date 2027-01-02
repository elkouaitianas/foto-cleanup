package it.rekeep.app

import android.Manifest.permission
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import it.rekeep.app.dashboard.scopeText
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DiagnosticsTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun launchShowsTheMilestoneAndInstalledBuild() {
        val activity = compose.activity
        val packageInfo = activity.packageManager.getPackageInfo(activity.packageName, 0)
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            packageInfo.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            packageInfo.versionCode.toLong()
        }

        compose.onNodeWithText(activity.getString(R.string.app_name)).assertIsDisplayed()
        compose.onNodeWithText(activity.getString(R.string.phase)).assertIsDisplayed()
        compose.onNodeWithText(activity.getString(R.string.gallery_title))
            .performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(activity.getString(scopeText(activity.mediaAccess)))
            .performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(
            activity.getString(R.string.build_details, packageInfo.versionName, versionCode),
        ).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(activity.getString(R.string.privacy_status))
            .performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(activity.getString(R.string.privacy_similar))
            .performScrollTo().assertIsDisplayed()
    }

    @Test
    fun themeSwitchPersistsAcrossActivityRecreation() {
        val activity = compose.activity
        val preferences = activity.getSharedPreferences("appearance", Context.MODE_PRIVATE)
        val originalTheme = preferences.getString("theme", null)
        val initiallyLight = originalTheme == "light"
        val themeSwitch = compose.onNode(
            hasText(activity.getString(R.string.light_theme)) and isToggleable(),
        )

        try {
            themeSwitch.performScrollTo().assertIsDisplayed()
            if (initiallyLight) themeSwitch.assertIsOn() else themeSwitch.assertIsOff()

            themeSwitch.performClick()
            if (initiallyLight) themeSwitch.assertIsOff() else themeSwitch.assertIsOn()

            compose.activityRule.scenario.recreate()
            themeSwitch.performScrollTo().assertIsDisplayed()
            if (initiallyLight) themeSwitch.assertIsOff() else themeSwitch.assertIsOn()
        } finally {
            // Restore the exact preference, including the default state on a fresh install.
            val editor = preferences.edit()
            if (originalTheme == null) editor.remove("theme") else editor.putString("theme", originalTheme)
            editor.commit()
        }
    }

    @Test
    fun installedPackageRequestsOnlyTheApprovedPermissions() {
        val activity = compose.activity
        val requested = activity.packageManager
            .getPackageInfo(activity.packageName, PackageManager.GET_PERMISSIONS)
            .requestedPermissions.orEmpty()
        val expected = buildSet {
            add("${activity.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
            add(permission.WAKE_LOCK)
            add(permission.RECEIVE_BOOT_COMPLETED)
            add(permission.READ_MEDIA_IMAGES)
            add(permission.READ_MEDIA_VIDEO)
            add(permission.READ_MEDIA_VISUAL_USER_SELECTED)
            add(permission.ACCESS_MEDIA_LOCATION)
            // Saving a new video, while another app is on screen.
            add(permission.FOREGROUND_SERVICE)
            add(permission.FOREGROUND_SERVICE_DATA_SYNC)
            add(permission.FOREGROUND_SERVICE_MEDIA_PROCESSING)
            add(permission.POST_NOTIFICATIONS)
            if (Build.VERSION.SDK_INT <= 28) add(permission.WRITE_EXTERNAL_STORAGE)
            if (Build.VERSION.SDK_INT <= 32) add(permission.READ_EXTERNAL_STORAGE)
        }

        assertEquals(expected, requested.toSet())
    }
}
