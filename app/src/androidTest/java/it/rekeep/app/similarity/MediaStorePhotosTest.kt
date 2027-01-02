package it.rekeep.app.similarity

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** On files made here, in the formats and with the turns that a camera writes. */
@RunWith(AndroidJUnit4::class)
class MediaStorePhotosTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val photos = MediaStorePhotos(context)
    private val file = File(context.cacheDir, "synthetic-photo")

    @After
    fun delete() {
        file.delete()
    }

    @Test
    fun everyTurnGivesTheSamePhoto() {
        val upright = scene(1, 800, 600)
        save(upright)
        val expected = code()
        assertTrue(expected.isNotEmpty())
        // How the camera holds the pixels for each value, so that the turn gives the upright photo again.
        val turns = mapOf<Int, Matrix.() -> Unit>(
            ExifInterface.ORIENTATION_NORMAL to {},
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL to { postScale(-1f, 1f) },
            ExifInterface.ORIENTATION_ROTATE_180 to { postRotate(180f) },
            ExifInterface.ORIENTATION_FLIP_VERTICAL to { postScale(1f, -1f) },
            ExifInterface.ORIENTATION_TRANSPOSE to { postRotate(90f); postScale(-1f, 1f) },
            ExifInterface.ORIENTATION_ROTATE_90 to { postRotate(-90f) },
            ExifInterface.ORIENTATION_TRANSVERSE to { postRotate(-90f); postScale(-1f, 1f) },
            ExifInterface.ORIENTATION_ROTATE_270 to { postRotate(90f) },
        )
        for ((value, turn) in turns) {
            val held = Bitmap.createBitmap(upright, 0, 0, upright.width, upright.height, Matrix().apply(turn), true)
            save(held)
            ExifInterface(file.path).run {
                setAttribute(ExifInterface.TAG_ORIENTATION, "$value")
                saveAttributes()
            }
            val pixels = photos.read(Uri.fromFile(file))
            assertTrue("$value: ${pixels.width} x ${pixels.height}", pixels.width > pixels.height)
            assertNotEquals("$value", Fingerprint.DIFFERENT, distance(expected, code()))
        }
    }

    @Test
    fun formatsAndSizesOfTheSamePhotoAreSimilar() {
        val photo = scene(2, 1_600, 1_200)
        save(photo)
        val expected = code()
        @Suppress("DEPRECATION")
        for (format in listOf(Bitmap.CompressFormat.PNG, Bitmap.CompressFormat.WEBP)) {
            save(photo, format)
            assertNotEquals("$format", Fingerprint.DIFFERENT, distance(expected, code()))
        }
        save(Bitmap.createScaledBitmap(photo, 200, 150, true), quality = 40)
        assertNotEquals(Fingerprint.DIFFERENT, distance(expected, code()))
        save(scene(3, 1_600, 1_200))
        assertEquals(Fingerprint.DIFFERENT, distance(expected, code()))
    }

    /** A small version is enough, whatever the size of the photo. */
    @Test
    fun aLargePhotoIsReadSmall() {
        save(scene(4, 4_000, 3_000))
        val start = System.nanoTime()
        val pixels = photos.read(Uri.fromFile(file))
        println("12 megapixels in ${(System.nanoTime() - start) / 1_000_000} ms: ${pixels.width} x ${pixels.height}")
        assertTrue("${pixels.width} x ${pixels.height}", minOf(pixels.width, pixels.height) in 100..400)
    }

    @Test
    fun aVeryLongPhotoIsReadSmallToo() {
        save(scene(5, 250, 12_000))
        val pixels = photos.read(Uri.fromFile(file))
        assertTrue("${pixels.width} x ${pixels.height}", pixels.width > 30 && pixels.height <= 2_100)
        assertTrue(Fingerprint.of(pixels.argb, pixels.width, pixels.height).isNotEmpty())
    }

    @Test
    fun aFileThatIsNotAPhotoFails() {
        for (content in listOf(ByteArray(0), ByteArray(5_000) { it.toByte() })) {
            file.writeBytes(content)
            assertTrue(runCatching { photos.read(Uri.fromFile(file)) }.exceptionOrNull() is Exception)
        }
        file.delete()
        assertTrue(runCatching { photos.read(Uri.fromFile(file)) }.exceptionOrNull() is Exception)
    }

    private fun code() = photos.read(Uri.fromFile(file)).let { Fingerprint.of(it.argb, it.width, it.height) }

    private fun distance(first: ByteArray, second: ByteArray) = Fingerprint.distance(first, second)

    private fun save(photo: Bitmap, format: Bitmap.CompressFormat = Bitmap.CompressFormat.JPEG, quality: Int = 90) {
        file.delete()
        file.outputStream().use { photo.compress(format, quality, it) }
    }

    private fun scene(seed: Long, width: Int, height: Int): Bitmap {
        val random = Random(seed)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(90, 120, 150))
        repeat(40) {
            val paint = Paint().apply { color = Color.rgb(random.nextInt(256), random.nextInt(256), random.nextInt(256)) }
            canvas.drawCircle(
                random.nextFloat() * width, random.nextFloat() * height, (0.03f + 0.12f * random.nextFloat()) * width, paint,
            )
        }
        return bitmap
    }
}
