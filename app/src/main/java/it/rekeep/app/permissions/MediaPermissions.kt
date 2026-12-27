package it.rekeep.app.permissions

import android.Manifest.permission
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

enum class MediaAccessStatus {
    GRANTED,
    PARTIAL,
    DENIED,
    REVOKED,
}

/** Full photo and video grants are independent. In selected mode MediaStore filters visible rows. */
data class MediaAccess(
    val photos: Boolean,
    val videos: Boolean,
    val selected: Boolean,
    val status: MediaAccessStatus,
)

object MediaPermissions {
    /**
     * Read current OS grants on resume, after the permission dialog and before querying media.
     * The only persisted value records whether access was ever observed, for the revoked state.
     */
    @SuppressLint("ApplySharedPref")
    fun read(context: Context): MediaAccess {
        val history = context.getSharedPreferences("media_permission_history", Context.MODE_PRIVATE)
        val hadAccess = history.getBoolean("had_access", false)
        val access = evaluate(Build.VERSION.SDK_INT, hadAccess) { name ->
            context.checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED
        }
        if (!hadAccess && (access.photos || access.videos || access.selected)) {
            // Revoking permission can kill the process before an asynchronous write runs.
            history.edit().putBoolean("had_access", true).commit()
        }
        return access
    }

    /** Pass to the system permission launcher only in response to an explicit user gesture. */
    fun requestPermissions(): Array<String> = requestPermissions(Build.VERSION.SDK_INT)

    /**
     * Whether files are read as they are. From Android 10 the system otherwise blanks the location inside them,
     * so two files that differ only there look identical.
     */
    fun readsLocation(context: Context): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
        context.checkSelfPermission(permission.ACCESS_MEDIA_LOCATION) == PackageManager.PERMISSION_GRANTED

    internal fun requestPermissions(sdk: Int): Array<String> = when {
        sdk >= 34 -> arrayOf(
            permission.READ_MEDIA_IMAGES,
            permission.READ_MEDIA_VIDEO,
            permission.READ_MEDIA_VISUAL_USER_SELECTED,
        )
        sdk >= 33 -> arrayOf(permission.READ_MEDIA_IMAGES, permission.READ_MEDIA_VIDEO)
        else -> arrayOf(permission.READ_EXTERNAL_STORAGE)
    }

    internal fun evaluate(
        sdk: Int,
        hadAccess: Boolean,
        isGranted: (String) -> Boolean,
    ): MediaAccess {
        val photos: Boolean
        val videos: Boolean
        if (sdk >= 33) {
            photos = isGranted(permission.READ_MEDIA_IMAGES)
            videos = isGranted(permission.READ_MEDIA_VIDEO)
        } else {
            photos = isGranted(permission.READ_EXTERNAL_STORAGE)
            videos = photos
        }
        val selected = sdk >= 34 && isGranted(permission.READ_MEDIA_VISUAL_USER_SELECTED)
        val status = when {
            photos && videos -> MediaAccessStatus.GRANTED
            photos || videos || selected -> MediaAccessStatus.PARTIAL
            hadAccess -> MediaAccessStatus.REVOKED
            else -> MediaAccessStatus.DENIED
        }
        return MediaAccess(photos, videos, selected, status)
    }
}
