package it.rekeep.app.video

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoPlanTest {
    /** One minute, upright, about 17 Mbit/s. */
    private val phone = VideoInfo(60_000, 1080, 1920, 130_000_000, frameRate = 30f)

    @Test
    fun theChosenPartIsAlwaysValid() {
        val trim = Trim(10_000, 20_000)
        assertEquals(Trim(12_000, 20_000), phone.moved(trim, Edge.START, 12_000))
        assertEquals(Trim(10_000, 31_000), phone.moved(trim, Edge.END, 31_000))
        // Outside the video, and beyond the other edge.
        assertEquals(Trim(0, 20_000), phone.moved(trim, Edge.START, -5))
        assertEquals(Trim(10_000, 60_000), phone.moved(trim, Edge.END, 99_000))
        assertEquals(Trim(19_000, 20_000), phone.moved(trim, Edge.START, 50_000))
        assertEquals(Trim(10_000, 11_000), phone.moved(trim, Edge.END, 0))
    }

    @Test
    fun aVeryShortVideoIsUsedWhole() {
        val short = phone.copy(durationMs = 400)
        for (edge in Edge.entries) for (to in listOf(-1L, 0L, 200L, 400L, 900L)) {
            assertEquals(Trim(0, 400), short.moved(short.whole, edge, to))
        }
    }

    @Test
    fun aVideoIsNeverEnlargedNorGivenMoreData() {
        assertEquals(Quality.entries, phone.qualities())
        assertEquals(listOf(Quality.ORIGINAL, Quality.HD, Quality.SD), phone.copy(width = 1280, height = 720).qualities())
        // Already compressed: 60 seconds in 10 MB.
        assertEquals(listOf(Quality.ORIGINAL, Quality.SD), phone.copy(bytes = 13_000_000).qualities())
        assertEquals(listOf(Quality.ORIGINAL), phone.copy(bytes = 1_000_000).qualities())
        assertEquals(listOf(Quality.ORIGINAL), phone.copy(width = 320, height = 240).qualities())
        assertEquals(Quality.entries, phone.copy(bytes = null).qualities())
    }

    @Test
    fun theProportionsStay() {
        assertEquals(1080 to 1920, phone.sides(Quality.ORIGINAL))
        assertEquals(720 to 1280, phone.sides(Quality.HD))
        assertEquals(1280 to 720, phone.copy(width = 1920, height = 1080).sides(Quality.HD))
        // Encoders refuse odd numbers.
        assertEquals(854 to 480, phone.copy(width = 1920, height = 1080).sides(Quality.SD))
        assertEquals(1080 to 2340, phone.copy(height = 2341).sides(Quality.FULL_HD))
    }

    @Test
    fun theEstimateFollowsLengthAndQuality() {
        assertEquals(130_000_000L, phone.estimate(phone.whole, Quality.ORIGINAL))
        assertEquals(65_000_000L, phone.estimate(Trim(0, 30_000), Quality.ORIGINAL))
        assertEquals(23_460_000L, phone.estimate(phone.whole, Quality.HD))
        assertEquals(22_500_000L, phone.copy(hasAudio = false).estimate(phone.whole, Quality.HD))
        assertTrue(phone.copy(frameRate = 60f).estimate(phone.whole, Quality.HD)!! > 23_460_000L)
        assertNull(phone.copy(bytes = null).estimate(phone.whole, Quality.ORIGINAL))
        // Hours at a high data rate do not overflow.
        val long = phone.copy(durationMs = 36_000_000, bytes = 500_000_000_000)
        assertEquals(250_000_000_000L, long.estimate(Trim(0, 18_000_000), Quality.ORIGINAL))
    }

    @Test
    fun timesAreReadable() {
        assertEquals("0:00,0", timeText(0, Locale.ITALY))
        assertEquals("0:59,9", timeText(59_999, Locale.ITALY))
        assertEquals("12:05,4", timeText(725_430, Locale.ITALY))
        assertEquals("1:00:01,0", timeText(3_601_000, Locale.ITALY))
    }

    @Test
    fun aPartCanHaveOnlyImagesOrOnlySounds() {
        val uneven = phone.copy(images = 3_000L..40_000L, sound = 5_000L..20_000L)
        assertTrue(uneven.hasImages(Trim(40_000, 60_000)))
        assertFalse(uneven.hasImages(Trim(40_001, 60_000)) || uneven.hasImages(Trim(0, 3_000)))
        assertTrue(uneven.hasSound(Trim(0, 60_000)) && uneven.hasSound(Trim(19_000, 30_000)))
        assertFalse(uneven.hasSound(Trim(19_950, 30_000)) || uneven.hasSound(Trim(0, 5_050)))
        assertFalse(phone.copy(hasAudio = false).hasSound(phone.whole))
        // Not known: as if they were everywhere.
        assertTrue(phone.hasImages(Trim(59_000, 60_000)) && phone.hasSound(Trim(59_000, 60_000)))
    }
}
