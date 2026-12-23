package it.rekeep.app.permissions

import android.Manifest.permission
import android.content.pm.PackageManager
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import it.rekeep.app.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MediaPermissionsDeviceTest {
    @Test
    fun resumingTheActivityRefreshesItsObservableAccessState() {
        val full = MediaAccess(true, true, false, MediaAccessStatus.GRANTED)
        val revoked = MediaAccess(false, false, false, MediaAccessStatus.REVOKED)
        var current = full
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.readMediaPermissions = { current }
            }
            scenario.moveToState(Lifecycle.State.STARTED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            scenario.onActivity { activity -> assertEquals(full, activity.mediaAccess) }

            scenario.moveToState(Lifecycle.State.STARTED)
            scenario.onActivity { activity ->
                current = revoked
                assertEquals(full, activity.mediaAccess)
            }
            scenario.moveToState(Lifecycle.State.RESUMED)
            scenario.onActivity { activity -> assertEquals(revoked, activity.mediaAccess) }
        }
    }

    @Test
    fun reflectsCurrentPlatformGrants() {
        val expected = InstrumentationRegistry.getArguments().getString("expectedMediaAccess")
        // The emulator workflow sets the grants before each invocation.
        assumeTrue(expected != null)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val access = MediaPermissions.read(context)
        assertEquals(
            PackageManager.PERMISSION_DENIED,
            context.checkSelfPermission(permission.WRITE_EXTERNAL_STORAGE),
        )
        assertEquals(
            when (expected) {
                "denied" -> MediaAccess(false, false, false, MediaAccessStatus.DENIED)
                "granted" -> MediaAccess(true, true, false, MediaAccessStatus.GRANTED)
                "selected" -> MediaAccess(false, false, true, MediaAccessStatus.PARTIAL)
                "revoked" -> MediaAccess(false, false, false, MediaAccessStatus.REVOKED)
                else -> error("Unknown expectedMediaAccess: $expected")
            },
            access,
        )
    }
}
