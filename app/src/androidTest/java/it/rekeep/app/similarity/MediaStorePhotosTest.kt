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
import kotlin.math.roundToInt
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

    /** As a chat does with them. Android alone would skip some pixels, and every size would show other letters. */
    @Test
    fun aCopyOfAPageAtAnotherSizeIsSimilar() {
        val png = Bitmap.CompressFormat.PNG
        for ((name, format, page) in listOf(
            Triple("sheet", Bitmap.CompressFormat.JPEG) { seed: Long -> page(seed, 1_512, 2_016, Color.rgb(50, 60, 150), Color.rgb(238, 236, 230)) },
            Triple("screen", png) { seed: Long -> page(seed, 1_080, 2_340, Color.BLACK, Color.WHITE) },
            Triple("dark screen", png) { seed: Long -> page(seed, 1_080, 2_340, Color.LTGRAY, Color.rgb(18, 18, 18)) },
        )) {
            val codes = (1L..4L).map { seed ->
                val page = page(seed)
                save(page, format)
                val expected = code()
                for (part in listOf(1f, 0.9f, 1_600f / page.height, 0.67f, 0.5f, 0.35f)) {
                    val size = (page.width * part).roundToInt() to (page.height * part).roundToInt()
                    // Below a half this would skip pixels: the copy itself would have lost part of the letters.
                    val half = if (part < 0.5f) Bitmap.createScaledBitmap(page, page.width / 2, page.height / 2, true) else page
                    save(Bitmap.createScaledBitmap(half, size.first, size.second, true), quality = 75)
                    assertNotEquals("$name $seed $part", Fingerprint.DIFFERENT, distance(expected, code()))
                }
                expected
            }
            for (one in codes.indices) for (other in 0 until one) {
                assertEquals("$name $one $other", Fingerprint.DIFFERENT, distance(codes[one], codes[other]))
            }
        }
    }

    /** A small version is enough, whatever the size of the photo. */
    @Test
    fun aLargePhotoIsReadSmall() {
        save(scene(4, 4_000, 3_000))
        val start = System.nanoTime()
        val pixels = photos.read(Uri.fromFile(file))
        println("12 megapixels in ${(System.nanoTime() - start) / 1_000_000} ms: ${pixels.width} x ${pixels.height}")
        assertTrue("${pixels.width} x ${pixels.height}", minOf(pixels.width, pixels.height) in 300..640)
    }

    @Test
    fun aVeryLongPhotoIsReadSmallToo() {
        save(scene(5, 250, 12_000))
        val pixels = photos.read(Uri.fromFile(file))
        assertTrue("${pixels.width} x ${pixels.height}", pixels.width > 30 && pixels.width * pixels.height <= 1_000_000)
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

    private fun page(seed: Long, width: Int, height: Int, ink: Int, paper: Int): Bitmap {
        val random = Random(seed)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(paper)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ink; textSize = 40f }
        for (line in 3 until height / 60 - 2) {
            val text = (0 until 3 + random.nextInt(6)).joinToString(" ") {
                (0..2 + random.nextInt(8)).map { 'a' + random.nextInt(26) }.joinToString("")
            }
            canvas.drawText(text, 80f, line * 60f, paint)
        }
        return bitmap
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
