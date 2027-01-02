package it.rekeep.app.similarity

import java.util.Random
import java.util.stream.IntStream
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** On generated scenes, each given as a function of the place, so that a crop or another size is exact. */
class FingerprintTest {
    @Test
    fun anotherVersionOfAPhotoIsSimilar() {
        val versions = mapOf<String, (Scene) -> ByteArray>(
            "smaller" to { code(it, width = 97, height = 73) },
            "larger" to { code(it, width = 400, height = 300) },
            "darker" to { code(it, light = 0.75) },
            "lighter" to { code(it, light = 1.15) },
            "noisy" to { code(it, 320, 240, noise = 10) },
            "moved by 1%" to { code(it, left = 0.01, top = 0.01, part = 0.99) },
            "moved by 2%" to { code(it, left = 0.02, top = 0.02, part = 0.98) },
            "moved by 5%" to { code(it, left = 0.05, top = 0.0, part = 0.95) },
            "cropped by 3% on each side" to { code(it, left = 0.03, top = 0.03, part = 0.94) },
        )
        for ((name, version) in versions) for ((kind, scenes) in PHOTOS) {
            val lost = scenes.count { distance(code(it), version(it)) == Fingerprint.DIFFERENT }
            // Movements and crops lose a few.
            assertTrue("$name, $kind: $lost", lost <= if ("moved" in name || "cropped" in name) 3 else if (kind == "landscapes") 1 else 0)
        }
    }

    @Test
    fun differentPhotosAreNotSimilar() {
        for ((kind, scenes) in PHOTOS + PAGES) {
            val codes = scenes.map { code(it, 192, 256, noise = if (kind in PHOTOS) 0 else 2) }
            assertEquals(kind, emptyList<List<Int>>(), similarGroups(codes))
        }
    }

    /** In the shade and with the noise of a camera, on the same table: only what is written tells them apart. */
    @Test
    fun photographedSheetsAreNotSimilar() {
        val sheets = List(40) { sheet(4_000 + it) }
        // Sizes and samples as the app gets them: a real mean, where no line is skipped.
        val codes = sheets.map { smooth(it, 360, 480, samples = 6) }
        assertEquals(emptyList<List<Int>>(), similarGroups(codes))
        var lost = 0
        for ((index, sheet) in sheets.take(15).withIndex()) {
            if (distance(codes[index], smooth(sheet, 320, 427, light = 0.9, samples = 6)) == Fingerprint.DIFFERENT) lost++
            if (distance(codes[index], smooth(sheet, 480, 640, samples = 6)) == Fingerprint.DIFFERENT) lost++
        }
        assertTrue("$lost of 30 copies", lost <= 1)
    }

    /** The same layout every time. What is written has the colour of an ink, or is light on a dark ground. */
    @Test
    fun onlyTheSameSheetOrScreenIsSimilar() {
        for ((kind, scenes) in WRITTEN) {
            // As big as the app reads them, or more.
            val codes = scenes.map { smooth(it, 360, 480, samples = 4) }
            assertEquals(kind, emptyList<List<Int>>(), similarGroups(codes))
            for ((index, scene) in scenes.take(8).withIndex()) {
                assertNotEquals("$kind $index, smaller", Fingerprint.DIFFERENT, distance(codes[index], smooth(scene, 320, 427, samples = 4)))
                assertNotEquals("$kind $index, darker", Fingerprint.DIFFERENT, distance(codes[index], smooth(scene, 360, 480, light = 0.85, samples = 4)))
            }
        }
    }

    /** By half a point of the grid, where two codes of thin lines are the most different. */
    @Test
    fun aWrittenPageCanMoveByHalfAPoint() {
        for (kind in listOf("blue pen", "slides")) {
            val scenes = WRITTEN.getValue(kind).take(15)
            for ((down, right) in listOf(0.5 to 0.0, 0.0 to 0.5, 0.5 to 0.5)) {
                val lost = scenes.count { scene ->
                    val moved: Scene = { x, y -> scene(x + right / 48, y + down / 48) }
                    distance(smooth(scene, 360, 480), smooth(moved, 360, 480)) == Fingerprint.DIFFERENT
                }
                println("$kind moved by $down, $right points: $lost of 15 lost")
                assertTrue("$kind, $down, $right: $lost", lost <= 2)
            }
        }
    }

    /** A sign is written too. Its copies are found, but not always another photo of it. */
    @Test
    fun copiesOfAPhotoWithASignAreSimilar() {
        for ((index, photo) in PHOTOS.getValue("scenes").take(15).withIndex()) {
            val signs = words(Random(index.toLong()))
            val scene: Scene = { x, y ->
                when {
                    x !in 0.3..0.7 || y !in 0.3..0.5 -> photo(x, y)
                    abs((y - 0.3) / 0.2 * 3 % 1 - 0.5) < 0.25 && signs.any { (x - 0.3) / 0.4 in it } -> rgb(30, 30, 30)
                    else -> rgb(235, 235, 235)
                }
            }
            val code = smooth(scene, 256, 192)
            assertSimilar(code, smooth(scene, 213, 160))
            assertSimilar(code, smooth(scene, 256, 192, light = 0.85))
        }
    }

    /** Eyes and a mouth are thin, but they are not writing: in most photos who is there can move. */
    @Test
    fun theSamePersonInAnotherPoseIsSimilar() {
        for (by in listOf(0.01, 0.025)) {
            val lost = PHOTOS.getValue("scenes").count { place ->
                fun person(step: Double): Scene = { x, y ->
                    fun inside(a: Double, b: Double, wide: Double, high: Double) = ((x - a) / wide).let { it * it } + ((y - b) / high).let { it * it } < 1
                    when {
                        inside(0.45 + step, 0.27, 0.012, 0.009) || inside(0.55 + step, 0.27, 0.012, 0.009) || inside(0.5 + step, 0.36, 0.05, 0.008) -> rgb(40, 20, 20)
                        inside(0.5 + step, 0.3, 0.12, 0.13) -> rgb(215, 170, 145)
                        inside(0.5, 0.85, 0.24, 0.43) -> rgb(40, 70, 120)
                        else -> place(x, y)
                    }
                }
                distance(smooth(person(0.0), 360, 480), smooth(person(by), 360, 480)) == Fingerprint.DIFFERENT
            }
            println("another pose, $by: $lost of 40 lost")
            assertTrue("$by: $lost of 40", lost <= 1)
        }
    }

    /**
     * Windows, lights, bars and stripes are as thin as writing, so some of a burst are lost: it is told in the app.
     * These are the measures, and they must not get worse.
     */
    @Test
    fun thinThingsCanMove() {
        val most = mapOf("buildings" to 13, "buildings at night" to 1, "railings" to 2, "striped shirts" to 3)
        for ((kind, scenes) in THIN) {
            val codes = scenes.map { smooth(it, 360, 480) }
            assertEquals(kind, emptyList<List<Int>>(), similarGroups(codes))
            for (by in listOf(0.01, 0.02)) {
                val lost = scenes.indices.count { index ->
                    val moved: Scene = { x, y -> scenes[index](x + by, y + by) }
                    distance(codes[index], smooth(moved, 360, 480)) == Fingerprint.DIFFERENT
                }
                println("$kind moved by $by: $lost of ${scenes.size} lost")
                assertTrue("$kind, $by: $lost", lost <= most.getValue(kind))
            }
        }
    }

    /** Only the small squares tell two tickets apart, and there is no even ground among them. */
    @Test
    fun differentCodesOnTheSameTicketAreNotSimilar() {
        for (side in listOf(0.35, 0.5, 0.8)) {
            val tickets = List(25) { ticket(800 + it, side) }
            val codes = tickets.map { smooth(it, 360, 720) }
            assertEquals("$side", emptyList<List<Int>>(), similarGroups(codes))
            for (index in 0 until 8) assertSimilar(codes[index], smooth(tickets[index], 320, 640))
        }
    }

    /** Ink with the light of the paper: only its colour shows that something is written. */
    @Test
    fun writingIsFoundByItsColour() {
        for (ink in listOf(rgb(150, 150, 250), rgb(225, 130, 130))) {
            val light = (0.299 * (ink shr 16 and 0xFF) + 0.587 * (ink shr 8 and 0xFF) + 0.114 * (ink and 0xFF)).roundToInt()
            val page = PAGES.getValue("pages").first()
            val marks = Fingerprint.Photo(code({ x, y ->
                // A corner is darker, because a photo of one light has no fingerprint.
                if (x > 0.9 && y > 0.9) rgb(0, 0, 0) else if (page(x, y) == rgb(40, 40, 40)) ink else rgb(light, light, light)
            }, 240, 320)).marks
            assertTrue("$marks", marks > 40)
        }
    }

    /** Lines far from each other, so that the ground between them is not a line too. */
    @Test
    fun thinLinesAreFoundLighterAndDarkerThanTheGround() {
        for ((ground, ink) in listOf(40 to 220, 220 to 40)) {
            val lines: Scene = { x, y ->
                if (x in 0.1..0.9 && abs(y * 5 % 1 - 0.5) < 0.02 || y > 0.95) rgb(ink, ink, ink) else rgb(ground, ground, ground)
            }
            val marks = Fingerprint.Photo(smooth(lines, 360, 480)).marks
            assertTrue("$ink on $ground: $marks", marks >= 40)
        }
    }

    /** With a few words on a dark or coloured ground, an image is as strict as a sheet only if it is not a photo. */
    @Test
    fun theEvenGroundOfAScreenIsFound() {
        fun isPaper(scene: Scene) = Fingerprint.Photo(smooth(scene, 360, 480)).isPaper
        for (kind in listOf("slides", "messages, dark", "blue pen")) assertTrue(kind, WRITTEN.getValue(kind).take(10).all(::isPaper))
        for (kind in listOf("striped shirts", "railings", "buildings")) {
            val count = THIN.getValue(kind).count(::isPaper)
            assertTrue("$kind: $count", count <= 3)
        }
    }

    @Test
    fun theOrderDoesNotCount() {
        val codes = WRITTEN.values.flatMap { it.take(6) }.map { smooth(it, 96, 128) } +
            PHOTOS.values.first().take(4).flatMap { scene -> listOf(0.0, 0.01, 0.03, 0.05).map { code(scene, left = it, part = 0.9) } }
        for (a in codes) for (b in codes) assertEquals(distance(a, b), distance(b, a))
    }

    /** No pixel is skipped, whatever the sizes, and what is transparent is white. */
    @Test
    fun theMeanOfBlocksSeesEveryPixel() {
        for ((width, height, step) in listOf(Triple(40, 30, 4), Triple(41, 31, 4), Triple(7, 90, 9), Triple(5, 3, 1))) {
            val image = IntArray(width * height) { rgb(if (it % 2 == 0) 200 else 100, it / width, 7) }
            val rowsRead = mutableListOf<Int>()
            val small = meanOfBlocks(width, height, step) { into, row, rows ->
                for (index in 0 until rows * width) into[index] = image[row * width + index]
                rowsRead += row until row + rows
            }
            assertEquals((0 until height).toList(), rowsRead)
            assertEquals(maxOf(1, width / step) to maxOf(1, height / step), small.width to small.height)
            assertEquals(small.width * small.height, small.argb.size)
            if (step == 1) assertEquals(image.toList(), small.argb.toList())
            else for (pixel in small.argb) assertEquals(150.0, (pixel shr 16 and 0xFF).toDouble(), 6.0)
        }
        // One black pixel in a block of sixteen, half transparent in the other.
        val argb = IntArray(32) { rgb(255, 255, 255) }.also { it[0] = rgb(0, 0, 0); it[4] = 0x80 shl 24; it[5] = 0 }
        val small = meanOfBlocks(8, 4, 4) { into, row, rows -> argb.copyInto(into, 0, row * 8, (row + rows) * 8) }
        assertEquals(listOf(rgb(239, 239, 239), rgb(247, 247, 247)), small.argb.toList())
    }

    /** A grainy photo is not a written one. */
    @Test
    fun grainIsNotWriting() {
        fun marks(noise: Int, scene: Scene) = Fingerprint.Photo(code(scene, 240, 320, noise = noise)).marks
        for (noise in listOf(0, 8, 16)) {
            assertEquals(0, marks(noise) { x, y -> (90 + 60 * x + 40 * y).toInt().let { rgb(it, it, it) } })
        }
        for (noise in listOf(0, 8)) assertTrue(marks(noise, PAGES.getValue("pages").first()) > 40)
    }

    /** Each limit from both sides, on codes made by hand. */
    @Test
    fun theLimitsHold() {
        val random = Random(3)
        fun points() = List(48 * 48) { random.nextGaussian() * 2.2 }
        val (one, other) = points() to points()
        fun turned(agreement: Double) = List(one.size) { one[it] * agreement + other[it] * sqrt(1 - agreement * agreement) }
        fun code(points: List<Double>, marks: Int = 0, colour: Int = 0, isPaper: Boolean = false) = ByteArray(Fingerprint.SIZE).also { code ->
            for (index in 0 until 9) code[2 * index] = colour.toByte()
            for (tile in 0 until marks) code[18 + tile / 8] = (code[18 + tile / 8].toInt() or (1 shl tile % 8)).toByte()
            if (isPaper) code[18 + 32] = 1
            points.chunked(2).forEachIndexed { index, (a, b) ->
                fun four(value: Double) = value.roundToInt().coerceIn(-7, 7) and 0xF
                code[18 + 32 + 1 + index] = (four(a) shl 4 or four(b)).toByte()
            }
        }
        val first = code(one)
        assertEquals(0, distance(first, first.copyOf()))
        assertSimilar(first, code(turned(0.85)))
        assertDifferent(first, code(turned(0.78)))
        assertSimilar(first, code(one, colour = 12))
        assertDifferent(first, code(one, colour = 13))
        // With marks in either of them everything there counts: a difference in all of it, or a large one in a place.
        assertSimilar(first, code(turned(0.85), marks = 9))
        assertDifferent(first, code(turned(0.85), marks = 10))
        assertDifferent(first, code(turned(0.85), marks = 64))
        assertDifferent(code(turned(0.85), marks = 64), first)
        assertSimilar(first, code(turned(0.99), marks = 256))
        assertDifferent(first, code(turned(0.95), marks = 256))
        val signs = List(24 * 24) { if (random.nextBoolean()) 3.0 else -3.0 }
        val even = List(one.size) { signs[it / 96 * 24 + it % 48 / 2] }
        fun place(by: Int) = List(one.size) { even[it] + if (it / 48 in 12 until 18 && it % 48 in 12 until 18 && it % 2 == 0) by else 0 }
        assertSimilar(code(even, marks = 256), code(place(1), marks = 256))
        assertDifferent(code(even, marks = 256), code(place(2), marks = 256))
        assertSimilar(code(even), code(place(2)))
        fun paper(points: List<Double>) = code(points, marks = 256, isPaper = true)
        assertSimilar(paper(even), paper(place(1)))
        assertDifferent(paper(even), paper(place(2)))
        // With few marks a part of the places can change a lot, because it is often somebody who moves.
        val moved = List(one.size) { even[it] + if (it / 48 < 6 && it % 48 in 12 until 15 && it % 2 == 0) 3 else 0 }
        assertSimilar(code(even, marks = 12), code(moved, marks = 12))
        assertDifferent(code(even, marks = 64), code(moved, marks = 64))
        // On paper less is enough, also if only one of the two looks like paper.
        assertSimilar(first, code(turned(0.85), marks = 5, isPaper = true))
        assertDifferent(first, code(turned(0.85), marks = 6, isPaper = true))
        assertSimilar(first, code(turned(0.98), marks = 256))
        assertDifferent(first, code(turned(0.98), marks = 256, isPaper = true))
        assertDifferent(code(turned(0.98), marks = 256, isPaper = true), first)
        assertSimilar(first, code(turned(0.998), marks = 256, isPaper = true))
        // A pencil: no place is far from the other, but all together they are another writing.
        val weak = even.map { it * 2 / 3 }
        val another = weak.mapIndexed { index, value -> if (index % 2 == 0) value + 1 else value }
        assertSimilar(code(weak), code(another))
        assertDifferent(code(weak, marks = 256), code(another, marks = 256))
    }

    /** What comes first is like both the others, which are not like each other. */
    @Test
    fun everyPhotoOfAGroupIsCompared() {
        val scene = PHOTOS.values.first().first()
        val codes = listOf(0.06, 0.0, 0.12).map { code(scene, left = it, top = 0.0, part = 0.8) }
        assertSimilar(codes[0], codes[1])
        assertSimilar(codes[0], codes[2])
        assertDifferent(codes[1], codes[2])
        assertEquals(1, similarGroups(codes).single().size - 1)
    }

    /** Pages share their colours and their layout. Only the lines tell them apart. */
    @Test
    fun theSamePageIsSimilar() {
        for ((kind, scenes) in PAGES) for (scene in scenes.take(15)) {
            val code = smooth(scene, 240, 360)
            assertNotEquals(kind, Fingerprint.DIFFERENT, distance(code, smooth(scene, 400, 600)))
            assertNotEquals(kind, Fingerprint.DIFFERENT, distance(code, smooth(scene, 240, 360, light = 0.9)))
        }
    }

    /** A smooth part has little to compare, and must not hide the rest. */
    @Test
    fun aPhotoWithAWallOrANightCanMove() {
        val lost = PHOTOS.getValue("scenes").sumOf { photo ->
            val wall: Scene = { x, y -> if (y < 0.5) (180 + 6 * x).toInt().let { rgb(it, it, it) } else photo(x, y) }
            val night: Scene = { x, y -> if (y < 0.4) rgb(0, 0, 0) else photo(x, y) }
            listOf(wall, night).count { scene ->
                distance(code(scene, noise = 2), code(scene, left = 0.02, top = 0.02, part = 0.98, noise = 2)) == Fingerprint.DIFFERENT
            }
        }
        assertTrue("$lost of 80", lost <= 2)
    }

    /** Known limits, told in the app. */
    @Test
    fun turnedAndWidelyCroppedPhotosAreMissed() {
        for (scene in PHOTOS.getValue("scenes")) {
            val code = code(scene)
            assertEquals(Fingerprint.DIFFERENT, distance(code, code({ x, y -> scene(y, 1 - x) })))
            assertEquals(Fingerprint.DIFFERENT, distance(code, code(scene, left = 0.25, top = 0.25, part = 0.5)))
        }
    }

    @Test
    fun almostUniformPhotosAreNotCompared() {
        for (light in listOf(0, 20, 128, 255)) for (noise in listOf(0, 3, 15)) {
            assertEquals(0, code({ _, _ -> rgb(light, light, light) }, 640, 480, noise = noise).size)
        }
        // A transparent picture is as on a white page.
        assertEquals(0, Fingerprint.of(IntArray(100) { it * 1_000 and 0xFFFFFF }, 10, 10).size)
    }

    @Test
    fun anySizeIsAccepted() {
        val scene = PHOTOS.values.first().first()
        for ((width, height) in listOf(1 to 1, 1 to 500, 500 to 1, 3 to 2, 2_000 to 30)) code(scene, width, height)
    }

    /** The first is like the second, and the second like the third, but not the first like the third. */
    @Test
    fun aChainIsNotAGroup() {
        val scene = PHOTOS.values.first().first()
        val codes = (0..40).map { code(scene, left = it * 0.005, top = 0.0, part = 0.8) }
        val third = (1..40).first { distance(codes[0], codes[it]) == Fingerprint.DIFFERENT }
        val second = third / 2
        assertTrue(distance(codes[0], codes[second]) != Fingerprint.DIFFERENT)
        assertTrue(distance(codes[second], codes[third]) != Fingerprint.DIFFERENT)
        assertEquals(listOf(listOf(0, 1)), similarGroups(listOf(codes[0], codes[second], codes[third])))
        // In the order of a walk: all of those in a group are similar, and none is in two.
        val groups = similarGroups(codes)
        assertTrue("$groups", groups.size > 1)
        assertEquals(groups.flatten().size, groups.flatten().toSet().size)
        for (group in groups) for (a in group) for (b in group) {
            assertTrue("$a $b", distance(codes[a], codes[b]) != Fingerprint.DIFFERENT)
        }
    }

    @Test
    fun theSameScenesAlwaysMakeTheSameGroups() {
        val scenes = PHOTOS.values.flatten().take(8)
        val codes = scenes.map { code(it) } + scenes.take(3).map { code(it, noise = 5) } + scenes.take(1).map { code(it, light = 0.9) }
        assertEquals(listOf(listOf(0, 8, 11), listOf(1, 9), listOf(2, 10)), similarGroups(codes))
    }

    /** Many photos of different scenes, and as many of the same one. */
    @Test
    fun aLargeGalleryIsGroupedInTime() {
        val random = Random(1)
        fun noise() = ByteArray(Fingerprint.SIZE) { if (it in 18 until 50) 0 else (random.nextGaussian() * 16).toInt().toByte() }
        val same = noise()
        for ((name, codes) in listOf("different" to List(10_000) { noise() }, "equal" to List(5_000) { same },
            "pages" to List(1_500) { code(page(5_000 + it), 96, 128) },
            "landscapes" to List(1_500) { code(landscape(7_000 + it), 80, 60) },
            "messages" to List(3_000) { code(messages(9_000 + it, dark = true), 96, 128) },
            "tickets" to List(500) { code(ticket(9_000 + it, 0.3), 96, 192) })) {
            val start = System.nanoTime()
            val groups = similarGroups(codes)
            val seconds = (System.nanoTime() - start) / 1e9
            println("$name: ${codes.size} photos in %.2f s".format(seconds))
            if (name == "different" || name == "equal") assertEquals(if (name == "equal") 1 else 0, groups.size)
            assertTrue("$name: $seconds s", seconds < 30)
        }
    }

    private fun assertSimilar(first: ByteArray, second: ByteArray) = assertNotEquals(Fingerprint.DIFFERENT, distance(first, second))

    private fun assertDifferent(first: ByteArray, second: ByteArray) = assertEquals(Fingerprint.DIFFERENT, distance(first, second))

    private fun distance(first: ByteArray, second: ByteArray) = Fingerprint.distance(first, second)

    private companion object {
        val PHOTOS = mapOf(
            "scenes" to List(40) { scene(it) },
            // The hard case: every one has a light sky above a dark ground.
            "landscapes" to List(40) { landscape(1_000 + it) },
        )
        val WRITTEN = mapOf(
            "blue pen" to List(25) { notes(100 + it, paper = 245, ink = intArrayOf(45, 65, 160)) },
            "red pen" to List(25) { notes(200 + it, paper = 245, ink = intArrayOf(190, 45, 50)) },
            "pencil" to List(25) { notes(300 + it, paper = 240, ink = intArrayOf(150, 150, 152)) },
            "messages, dark" to List(25) { messages(400 + it, dark = true) },
            "messages, light" to List(25) { messages(500 + it, dark = false) },
            "slides" to List(25) { slide(600 + it) },
        )
        val THIN = mapOf(
            "buildings" to List(25) { buildings(11_000 + it, night = false) },
            "buildings at night" to List(25) { buildings(12_000 + it, night = true) },
            "railings" to List(25) { railing(13_000 + it) },
            "striped shirts" to List(25) { striped(14_000 + it) },
        )
        val PAGES = mapOf("pages" to List(40) { page(2_000 + it) }, "chats" to List(40) { chat(3_000 + it) })

        fun code(
            scene: Scene, width: Int = 160, height: Int = 120, left: Double = 0.0, top: Double = 0.0, part: Double = 1.0,
            light: Double = 1.0, noise: Int = 0,
        ): ByteArray {
            val random = Random(7)
            val pixels = IntArray(width * height) { index ->
                val x = left + part * (index % width + 0.5) / width
                val y = top + part * (index / width + 0.5) / height
                val colour = scene(x, y)
                fun channel(shift: Int) = ((colour shr shift and 0xFF) * light + random.nextGaussian() * noise).toInt().coerceIn(0, 255)
                rgb(channel(16), channel(8), channel(0))
            }
            return Fingerprint.of(pixels, width, height)
        }

        /** As [code], but each pixel is the mean of [samples] x [samples], as when a photo is made smaller. */
        fun smooth(scene: Scene, width: Int, height: Int, light: Double = 1.0, samples: Int = 3): ByteArray {
            // By rows, because a real mean of many points takes time.
            val means = Array(height) { DoubleArray(width * 3) }
            IntStream.range(0, height).parallel().forEach { row ->
                for (column in 0 until width) for (part in 0 until samples * samples) {
                    val colour = scene((column + (part % samples + 0.5) / samples) / width, (row + (part / samples + 0.5) / samples) / height)
                    for (channel in 0 until 3) means[row][column * 3 + channel] += (colour shr 16 - 8 * channel and 0xFF).toDouble() / (samples * samples)
                }
            }
            val random = Random(7)
            return Fingerprint.of(IntArray(width * height) { index ->
                fun channel(at: Int) = (means[index / width][index % width * 3 + at] * light + random.nextGaussian() * 3).toInt().coerceIn(0, 255)
                rgb(channel(0), channel(1), channel(2))
            }, width, height)
        }

        fun rgb(red: Int, green: Int, blue: Int) = (0xFF shl 24) or (red shl 16) or (green shl 8) or blue

        fun mix(a: DoubleArray, b: DoubleArray, part: Double) = DoubleArray(3) { a[it] + (b[it] - a[it]) * part.coerceIn(0.0, 1.0) }

        fun Random.colour(from: Int = 30, to: Int = 225) = DoubleArray(3) { from + nextDouble() * (to - from) }

        /** Smooth noise, where a detail of half the size has half the strength, as in photos. */
        fun texture(seed: Int): (Double, Double) -> Double {
            val grids = (0..4).map { level -> Random(seed * 31L + level).let { random -> DoubleArray(33 * 33) { random.nextGaussian() } } }
            return { x, y ->
                grids.withIndex().sumOf { (level, grid) ->
                    val size = 2 shl level
                    val column = (x * size).coerceIn(0.0, size - 1e-6)
                    val row = (y * size).coerceIn(0.0, size - 1e-6)
                    val c = floor(column).toInt()
                    val r = floor(row).toInt()
                    fun smooth(part: Double) = part * part * (3 - 2 * part)
                    val u = smooth(column - c)
                    val v = smooth(row - r)
                    fun at(r: Int, c: Int) = grid[r * 33 + c]
                    ((at(r, c) * (1 - u) + at(r, c + 1) * u) * (1 - v) + (at(r + 1, c) * (1 - u) + at(r + 1, c + 1) * u) * v) / (1 shl level)
                }
            }
        }

        fun scene(seed: Int): Scene {
            val random = Random(seed.toLong())
            val dark = random.colour()
            // Otherwise a darker version can have too little to compare.
            val light = generateSequence { random.colour() }.first { light -> abs(light.sum() - dark.sum()) > 150 }
            val strength = if (light.sum() > dark.sum()) 15 else -15
            val texture = texture(seed)
            val things = List(1 + random.nextInt(5)) {
                DoubleArray(4) { random.nextDouble() } to random.colour()
            }
            return { x, y ->
                val grain = texture(x, y)
                var colour = mix(dark, light, 1 / (1 + exp(-2 * grain)))
                for ((place, own) in things) {
                    val a = (x - place[0]) / (0.05 + 0.2 * place[2])
                    val b = (y - place[1]) / (0.05 + 0.2 * place[3])
                    if (a * a + b * b < 1) colour = own
                }
                // No surface of a photo has one exact tone. The grain goes with the background, or one would cancel the other.
                fun channel(number: Int) = (colour[number] + strength * grain).toInt().coerceIn(0, 255)
                rgb(channel(0), channel(1), channel(2))
            }
        }

        fun landscape(seed: Int): Scene {
            val random = Random(seed.toLong())
            val scene = scene(seed)
            val sky = doubleArrayOf(150.0 + random.nextInt(40), 180.0 + random.nextInt(30), 220.0 + random.nextInt(30))
            val horizon = 0.35 + 0.3 * random.nextDouble()
            val line = texture(seed + 7)
            return { x, y ->
                val ground = scene(x, y)
                val colour = if (y < horizon + 0.06 * line(x, 0.5)) mix(sky, DoubleArray(3) { 255.0 }, y * 0.5)
                else doubleArrayOf((ground shr 16 and 0xFF) * 0.5, (ground shr 8 and 0xFF) * 0.55, (ground and 0xFF) * 0.4)
                rgb(colour[0].toInt(), colour[1].toInt(), colour[2].toInt())
            }
        }

        /** Lines of words, all at the same height. */
        fun page(seed: Int): Scene {
            val random = Random(seed.toLong())
            val lines = List(24) { words(random) }
            return { x, y ->
                val line = ((y - 0.04) / 0.92 * lines.size)
                val inLine = y > 0.04 && line < lines.size && line - floor(line) < 0.45
                if (inLine && lines[line.toInt()].any { x in it }) rgb(40, 40, 40) else rgb(250, 250, 250)
            }
        }

        /** Lines of joined letters, with an [ink]. */
        fun notes(seed: Int, paper: Int, ink: IntArray): Scene {
            val random = Random(seed.toLong())
            val lines = List(16) { words(random) to texture(seed * 20 + it) }
            return { x, y ->
                val line = (y - 0.06) / 0.88 * lines.size
                val at = line.toInt()
                val isInk = line > 0 && at < lines.size && lines[at].let { (words, height) ->
                    words.any { x in it } && abs(line - at - 0.5 - 0.3 * sin(150 * x + 4 * height(x, 0.5))) < 0.09
                }
                if (isInk) rgb(ink[0], ink[1], ink[2]) else rgb(paper, paper, paper - 5)
            }
        }

        /** A list of messages: a round picture, a name and a line of text in each row. */
        fun messages(seed: Int, dark: Boolean): Scene {
            val random = Random(seed.toLong())
            val rows = List(11) { Triple(random.colour(), 0.2 + 0.3 * random.nextDouble(), words(random)) }
            val (ground, name, text) = if (dark) listOf(18, 235, 150) else listOf(252, 30, 110)
            return { x, y ->
                val row = (y - 0.08) / 0.92 * rows.size
                val (colour, end, words) = rows[row.toInt().coerceIn(0, rows.size - 1)]
                val inRow = row - floor(row)
                val (a, b) = (x - 0.1) / 0.055 to (inRow - 0.5) * 0.92 / rows.size / 0.041
                when {
                    y < 0.08 -> if (y in 0.035..0.055 && x in 0.05..0.3) rgb(name, name, name) else rgb(ground, ground, ground)
                    a * a + b * b < 1 -> rgb(colour[0].toInt(), colour[1].toInt(), colour[2].toInt())
                    inRow in 0.25..0.4 && x in 0.2..0.2 + end -> rgb(name, name, name)
                    inRow in 0.58..0.72 && x > 0.2 && words.any { (x - 0.2) / 0.8 in it } -> rgb(text, text, text)
                    else -> rgb(ground, ground, ground)
                }
            }
        }

        /** White on blue: a title and some points. */
        fun slide(seed: Int): Scene {
            val random = Random(seed.toLong())
            val title = 0.3 + 0.5 * random.nextDouble()
            val points = List(4 + random.nextInt(3)) { words(random) }
            // Letters are strokes, as thick as the spaces between them.
            fun isStroke(x: Double, size: Double) = x / size % 1 < 0.5
            return { x, y ->
                val line = (y - 0.3) / 0.1
                val isText = y in 0.1..0.16 && x in 0.08..title && isStroke(x - 0.08, 0.03) ||
                    line > 0 && line < points.size && line - floor(line) < 0.35 &&
                    points[line.toInt()].any { x in it && isStroke(x - it.start, 0.018) }
                if (isText) rgb(245, 245, 245) else rgb(25, 60, 130)
            }
        }

        /** A page on a table, where the light is not the same everywhere. */
        fun sheet(seed: Int): Scene {
            val random = Random(seed.toLong())
            val table = scene(1)
            val page = page(seed)
            val left = 0.12 + 0.04 * random.nextDouble()
            val top = 0.10 + 0.04 * random.nextDouble()
            val shade = 0.3 * random.nextDouble()
            return { x, y ->
                val colour = if (x - left in 0.0..0.72 && y - top in 0.0..0.76) page((x - left) / 0.72, (y - top) / 0.76) else table(x, y)
                fun channel(shift: Int) = ((colour shr shift and 0xFF) * (0.95 - shade * x)).toInt()
                rgb(channel(16), channel(8), channel(0))
            }
        }

        fun buildings(seed: Int, night: Boolean): Scene {
            val random = Random(seed.toLong())
            val ends = generateSequence(0.15) { it + 0.17 + 0.2 * random.nextDouble() }.takeWhile { it < 1.5 }.toList()
            val walls = ends.map { Triple(random.colour(90, 210), 0.1 + 0.4 * random.nextDouble(), 0.035 + 0.03 * random.nextDouble()) }
            val lit = BooleanArray(64 * 64) { random.nextDouble() < 0.45 }
            return { x, y ->
                val at = ends.indexOfFirst { x < it }.coerceAtLeast(0)
                val (wall, top, step) = walls[at]
                val column = (x + 1) / step
                val row = (y - top) / step
                val isWindow = y > top && column % 1 < 0.5 && row % 1 in 0.3..0.8
                val isLit = lit[(column.toInt() * 7 + row.toInt() * 64).mod(lit.size)]
                when {
                    y < top -> if (night) rgb(18, 20, 38) else rgb(160, 190, 225)
                    isWindow && night -> if (isLit) rgb(250, 215, 140) else rgb(25, 25, 35)
                    else -> (if (night) 0.18 else if (isWindow) 0.5 else 1.0)
                        .let { rgb((wall[0] * it).toInt(), (wall[1] * it).toInt(), (wall[2] * it).toInt()) }
                }
            }
        }

        fun railing(seed: Int): Scene {
            val random = Random(seed.toLong())
            val behind = landscape(seed)
            val top = 0.4 + 0.2 * random.nextDouble()
            val step = 0.035 + 0.02 * random.nextDouble()
            return { x, y ->
                val isBar = y > top && ((x + 1) / step % 1 < 0.25 || y < top + 0.015 || y in top + 0.06..top + 0.075)
                if (isBar) rgb(45, 50, 55) else behind(x, y)
            }
        }

        fun striped(seed: Int): Scene {
            val random = Random(seed.toLong())
            val place = scene(seed)
            val (one, other) = random.colour() to random.colour()
            return { x, y ->
                val head = ((x - 0.5) / 0.1).let { it * it } + ((y - 0.28) / 0.1).let { it * it }
                val colour = if (y / 0.035 % 1 < 0.5) one else other
                if (head < 1) rgb(215, 170, 145)
                else if (y > 0.4 && x in 0.3..0.7) rgb(colour[0].toInt(), colour[1].toInt(), colour[2].toInt()) else place(x, y)
            }
        }

        /** On a white screen, with a code of 29 x 29 squares. */
        fun ticket(seed: Int, side: Double): Scene {
            val random = Random(seed.toLong())
            val squares = BooleanArray(29 * 29) { random.nextBoolean() }
            return { x, y ->
                val column = floor((x - 0.5 + side / 2) / side * 29).toInt()
                // The screen is twice as high as it is wide.
                val row = floor((y - 0.5 + side / 4) / side * 2 * 29).toInt()
                when {
                    y < 0.1 -> rgb(30, 70, 150)
                    y in 0.13..0.15 && x in 0.06..0.5 -> rgb(40, 40, 40)
                    column in 0..28 && row in 0..28 && squares[row * 29 + column] -> rgb(10, 10, 10)
                    else -> rgb(250, 250, 252)
                }
            }
        }

        fun words(random: Random): List<ClosedFloatingPointRange<Double>> = buildList {
            val end = 0.5 + 0.45 * random.nextDouble()
            var x = 0.05
            while (x < end) {
                val word = 0.03 + 0.1 * random.nextDouble()
                add(x..minOf(x + word, 0.95))
                x += word + 0.02
            }
        }

        fun chat(seed: Int): Scene {
            val random = Random(seed.toLong())
            class Bubble(val top: Double, val end: Double, val left: Double, val right: Double, val mine: Boolean, val lines: List<Double>)
            val bubbles = mutableListOf<Bubble>()
            var y = 0.1
            while (y < 0.88) {
                val lines = List(1 + random.nextInt(5)) { 0.3 + 0.7 * random.nextDouble() }
                val width = 0.3 + 0.45 * random.nextDouble()
                val mine = random.nextBoolean()
                val left = if (mine) 0.97 - width else 0.03
                bubbles += Bubble(y, y + 0.02 + lines.size * 0.02, left, left + width, mine, lines)
                y += 0.035 + lines.size * 0.02
            }
            return { x, yy ->
                val bubble = bubbles.firstOrNull { yy in it.top..it.end && x in it.left..it.right }
                when {
                    yy < 0.08 -> rgb(0, 128, 105)
                    yy > 0.93 -> rgb(250, 250, 250)
                    bubble == null -> rgb(236, 229, 221)
                    else -> {
                        val line = (yy - bubble.top - 0.01) / 0.02
                        val at = (x - bubble.left) / (bubble.right - bubble.left)
                        val text = line > 0 && line < bubble.lines.size && abs(line - floor(line) - 0.5) < 0.22 &&
                            at > 0.04 && at < bubble.lines[line.toInt()] - 0.04
                        if (text) rgb(60, 60, 60) else if (bubble.mine) rgb(217, 253, 211) else rgb(255, 255, 255)
                    }
                }
            }
        }
    }
}

private typealias Scene = (x: Double, y: Double) -> Int
