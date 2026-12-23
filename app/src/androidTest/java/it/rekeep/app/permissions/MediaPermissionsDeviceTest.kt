package it.rekeep.app.permissions

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MediaPermissionsDeviceTest {
    @Test
    fun reflectsCurrentPlatformGrants() {
        val expected = InstrumentationRegistry.getArguments().getString("expectedMediaAccess")
        // The emulator workflow sets the grants before each invocation.
        assumeTrue(expected != null)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val access = MediaPermissions.read(context)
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
