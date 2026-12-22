package it.rekeep.app

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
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
import org.junit.Assert.assertTrue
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
        compose.onNodeWithText(activity.getString(R.string.gallery_status))
            .performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(
            activity.getString(R.string.build_details, packageInfo.versionName, versionCode),
        ).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(activity.getString(R.string.privacy_status))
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
    fun installedPackageRequestsNoDangerousMediaLocationOrInternetPermissions() {
        val activity = compose.activity
        val manager = activity.packageManager
        val requested = manager.getPackageInfo(activity.packageName, PackageManager.GET_PERMISSIONS)
            .requestedPermissions.orEmpty()
        val forbidden = requested.filter { permission ->
            val androidPermission = permission.removePrefix("android.permission.")
            val explicitlyForbidden = androidPermission == "INTERNET" ||
                androidPermission.endsWith("_LOCATION") ||
                androidPermission.startsWith("READ_MEDIA_") ||
                androidPermission in setOf(
                    "MANAGE_MEDIA",
                    "MANAGE_EXTERNAL_STORAGE",
                    "READ_EXTERNAL_STORAGE",
                    "WRITE_EXTERNAL_STORAGE",
                )
            val protection = manager.getPermissionInfo(permission, 0).protectionLevel
            val dangerous = protection and PermissionInfo.PROTECTION_MASK_BASE ==
                PermissionInfo.PROTECTION_DANGEROUS
            explicitlyForbidden || dangerous
        }

        assertTrue("Unexpected permissions: ${forbidden.joinToString()}", forbidden.isEmpty())
    }
}
