package it.rekeep.app.permissions

import android.Manifest.permission
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class MediaPermissionsTest {
    @Test
    fun requestsOnlyTheReadPermissionsForThePlatform() {
        assertArrayEquals(
            arrayOf(permission.READ_EXTERNAL_STORAGE),
            MediaPermissions.requestPermissions(26),
        )
        assertArrayEquals(
            arrayOf(permission.READ_EXTERNAL_STORAGE),
            MediaPermissions.requestPermissions(32),
        )
        assertArrayEquals(
            arrayOf(permission.READ_MEDIA_IMAGES, permission.READ_MEDIA_VIDEO),
            MediaPermissions.requestPermissions(33),
        )
        for (sdk in 34..37) {
            assertArrayEquals(
                arrayOf(
                    permission.READ_MEDIA_IMAGES,
                    permission.READ_MEDIA_VIDEO,
                    permission.READ_MEDIA_VISUAL_USER_SELECTED,
                ),
                MediaPermissions.requestPermissions(sdk),
            )
        }
    }

    @Test
    fun legacyGrantCoversPhotosAndVideosAndCanBeRevoked() {
        assertEquals(
            MediaAccess(false, false, false, MediaAccessStatus.DENIED),
            access(26, false, emptySet()),
        )
        assertEquals(
            MediaAccess(true, true, false, MediaAccessStatus.GRANTED),
            access(26, false, setOf(permission.READ_EXTERNAL_STORAGE)),
        )
        assertEquals(
            MediaAccess(false, false, false, MediaAccessStatus.REVOKED),
            access(26, true, emptySet()),
        )
    }

    @Test
    fun granularRequestsDistinguishPhotoAndVideoGrants() {
        assertEquals(
            MediaAccess(true, false, false, MediaAccessStatus.PARTIAL),
            access(33, false, setOf(permission.READ_MEDIA_IMAGES)),
        )
        assertEquals(
            MediaAccess(false, true, false, MediaAccessStatus.PARTIAL),
            access(33, true, setOf(permission.READ_MEDIA_VIDEO)),
        )
        assertEquals(
            MediaAccess(true, true, false, MediaAccessStatus.GRANTED),
            access(34, true, setOf(permission.READ_MEDIA_IMAGES, permission.READ_MEDIA_VIDEO)),
        )
    }

    @Test
    fun selectedGrantIsEffectiveOnlyOnSupportedPlatforms() {
        val selection = setOf(permission.READ_MEDIA_VISUAL_USER_SELECTED)
        assertEquals(
            MediaAccess(false, false, false, MediaAccessStatus.DENIED),
            access(33, false, selection),
        )
        assertEquals(
            MediaAccess(false, false, true, MediaAccessStatus.PARTIAL),
            access(34, false, selection),
        )
        assertEquals(
            MediaAccess(true, false, true, MediaAccessStatus.PARTIAL),
            access(34, true, selection + permission.READ_MEDIA_IMAGES),
        )
        assertEquals(
            MediaAccess(false, false, false, MediaAccessStatus.REVOKED),
            access(34, true, emptySet()),
        )
    }

    private fun access(sdk: Int, hadAccess: Boolean, grants: Set<String>): MediaAccess =
        MediaPermissions.evaluate(sdk, hadAccess, grants::contains)
}
