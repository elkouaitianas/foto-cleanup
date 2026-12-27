package it.rekeep.app.categories

import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.index.MediaKind
import it.rekeep.app.media.MediaSignals
import org.junit.Assert.assertEquals
import org.junit.Test

class ProvenanceTest {
    @Test
    fun recognizesScreenshotFoldersInSeveralLanguages() {
        for (folder in listOf(
            "DCIM/Screenshots/", "Pictures/Screenshots/", "/storage/emulated/0/Pictures/screenshots",
            "Pictures/Screen Shots/", "Pictures/Schermate/", "DCIM/Captures d'écran/", "DCIM/Captures d’écran/",
            "DCIM/Capturas de pantalla/", "Pictures/Снимки экрана/", "Pictures/スクリーンショット/",
            "Pictures/스크린샷/", "DCIM/截屏/", "DCIM/Screenshots/2026/",
        )) assertEquals(folder, Evidence.PROBABLE, MediaSignals(folder, "a.png").screenshot())
    }

    @Test
    fun aFileNameAloneIsUncertain() {
        for (name in listOf("Screenshot_20260102-101010.png", "Screenshot 2026-01-02.png", "Schermata del 2 gennaio.png",
            "Copia di Screenshot_2026.png", "Copy of Screenshot_2026.png")) {
            assertEquals(name, Evidence.UNCERTAIN, MediaSignals("Download/", name).screenshot())
            assertEquals(name, Evidence.UNCERTAIN, MediaSignals(null, name).screenshot())
        }
        for (name in listOf(
            "IMG-20260102-WA0003.jpg", "VID-20260102-WA0012.mp4", "img-20260102-wa0003.jpeg",
            "Copy of IMG-20260102-WA0003.jpg", "WhatsApp Image 2026-01-02 at 10.11.12.jpeg",
            "WhatsApp Video 2026-01-02 at 10.11.12 (1).mp4", "Immagine WhatsApp 2026-01-02 ore 10.11.12.jpeg",
        )) {
            assertEquals(name, Evidence.UNCERTAIN, MediaSignals("DCIM/Camera/", name).whatsApp())
        }
    }

    @Test
    fun recognizesWhatsAppByFolderOrOwner() {
        for (folder in listOf(
            "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images/", "/storage/emulated/0/WhatsApp/Media/WhatsApp Video",
            "Pictures/WhatsApp Images/", "Pictures/WhatsApp Immagini/", "Pictures/WhatsApp/",
            "Android/media/com.whatsapp.w4b/WhatsApp Business/Media/WhatsApp Business Images/Sent/",
        )) assertEquals(folder, Evidence.PROBABLE, MediaSignals(folder, "a.jpg").whatsApp())
        assertEquals(Evidence.PROBABLE, MediaSignals("Download/", "a.jpg", "com.whatsapp").whatsApp())
    }

    @Test
    fun similarNamesAreNoMatch() {
        for (signals in listOf(
            MediaSignals("DCIM/Camera/", "IMG_20260102_101010.jpg"),
            MediaSignals("Pictures/My screenshots of whatsapp/", "holiday.jpg"),
            MediaSignals("Pictures/WhatsAppening/", "IMG-20260102-WAVE.jpg", "com.whatsapp.fake"),
            MediaSignals("Download/", "my Screenshot.png"),
            MediaSignals("Download/", "WhatsApp logo.png"),
            MediaSignals("Download/", "WhatsAppening 2026-01-02.png"),
            MediaSignals("", ""),
        )) {
            assertEquals("$signals", Evidence.NONE, signals.screenshot())
            assertEquals("$signals", Evidence.NONE, signals.whatsApp())
        }
    }

    @Test
    fun missingSignalsStayUnknown() {
        assertEquals(Evidence.UNKNOWN, MediaSignals(null, null).screenshot())
        // The folder is the stronger signal, and a common name says nothing about it.
        assertEquals(Evidence.UNKNOWN, MediaSignals(null, "IMG_1.jpg").screenshot())
        assertEquals(Evidence.UNKNOWN, MediaSignals("Download/", null).whatsApp())
        assertEquals(Evidence.UNKNOWN, MediaSignals(null, null, "com.example").whatsApp())
        assertEquals(Evidence.PROBABLE, MediaSignals(null, null, "com.whatsapp").whatsApp())
    }

    @Test
    fun videoOrdersAreStableAndKeepUnknownValuesLast() {
        fun video(id: Long, size: Long?, date: Long?, volume: String = "a") =
            IndexedMedia(volume, id, MediaKind.VIDEO, size, date, null, "t")
        val videos = listOf(
            video(1, 10, 5), video(2, 30, null), video(3, 10, 9), video(4, null, 5), video(5, 20, 5),
            video(6, null, null), video(1, 10, 5, "b"),
        )
        fun ids(order: VideoOrder, items: List<IndexedMedia>) =
            items.sortedWith(order.comparator()).map { it.volume + it.id }
        val expected = mapOf(
            VideoOrder.LARGEST to listOf("a2", "a5", "a1", "a3", "b1", "a4", "a6"),
            VideoOrder.SMALLEST to listOf("a1", "a3", "b1", "a5", "a2", "a4", "a6"),
            VideoOrder.NEWEST to listOf("a3", "a1", "a4", "a5", "b1", "a2", "a6"),
            VideoOrder.OLDEST to listOf("a1", "a4", "a5", "b1", "a3", "a2", "a6"),
        )
        for (order in VideoOrder.entries) for (seed in 0..20) {
            assertEquals(expected[order], ids(order, videos.shuffled(kotlin.random.Random(seed))))
        }
    }
}
