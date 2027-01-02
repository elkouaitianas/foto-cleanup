package it.rekeep.app.similarity

import java.util.Random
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
        val codes = sheets.map { smooth(it, 192, 256) }
        assertEquals(emptyList<List<Int>>(), similarGroups(codes))
        var lost = 0
        for ((index, sheet) in sheets.take(15).withIndex()) {
            if (distance(codes[index], smooth(sheet, 160, 213, light = 0.9)) == Fingerprint.DIFFERENT) lost++
            if (distance(codes[index], smooth(sheet, 256, 341)) == Fingerprint.DIFFERENT) lost++
        }
        assertTrue("$lost of 30 copies", lost <= 1)
    }

    /** The same layout every time. What is written has the colour of an ink, or is light on a dark ground. */
    @Test
    fun onlyTheSameSheetOrScreenIsSimilar() {
        for ((kind, scenes) in WRITTEN) {
            val codes = scenes.map { smooth(it, 192, 256) }
            assertEquals(kind, emptyList<List<Int>>(), similarGroups(codes))
            for ((index, scene) in scenes.take(8).withIndex()) {
                assertNotEquals("$kind $index, smaller", Fingerprint.DIFFERENT, distance(codes[index], smooth(scene, 150, 200)))
                assertNotEquals("$kind $index, darker", Fingerprint.DIFFERENT, distance(codes[index], smooth(scene, 192, 256, light = 0.85)))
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
            distance(smooth(person(0.0), 192, 256), smooth(person(0.025), 192, 256)) == Fingerprint.DIFFERENT
        }
        assertTrue("$lost of 40", lost <= 14)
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
        fun code(points: List<Double>, marks: Int = 0, colour: Int = 0) = ByteArray(Fingerprint.SIZE).also { code ->
            for (index in 0 until 9) code[2 * index] = colour.toByte()
            for (tile in 0 until marks) code[18 + tile / 8] = (code[18 + tile / 8].toInt() or (1 shl tile % 8)).toByte()
            points.chunked(2).forEachIndexed { index, (a, b) ->
                fun four(value: Double) = value.roundToInt().coerceIn(-7, 7) and 0xF
                code[18 + 32 + index] = (four(a) shl 4 or four(b)).toByte()
            }
        }
        val first = code(one)
        assertEquals(0, distance(first, first.copyOf()))
        assertSimilar(first, code(turned(0.85)))
        assertDifferent(first, code(turned(0.78)))
        assertSimilar(first, code(one, colour = 12))
        assertDifferent(first, code(one, colour = 13))
        // With marks in either of them everything there counts: a difference in all of it, or a large one in a place.
        assertSimilar(first, code(turned(0.85), marks = 3))
        assertDifferent(first, code(turned(0.85), marks = 64))
        assertDifferent(code(turned(0.85), marks = 64), first)
        assertSimilar(first, code(turned(0.99), marks = 256))
        assertDifferent(first, code(turned(0.95), marks = 256))
        val even = List(one.size) { if ((it / 96 + it % 48 / 2) % 2 == 0) 3.0 else -3.0 }
        fun place(by: Int) = List(one.size) { even[it] + if (it / 48 in 12 until 18 && it % 48 in 12 until 18 && it % 2 == 0) by else 0 }
        assertSimilar(code(even, marks = 256), code(place(1), marks = 256))
        assertDifferent(code(even, marks = 256), code(place(2), marks = 256))
        assertSimilar(code(even), code(place(2)))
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
            "messages" to List(3_000) { code(messages(9_000 + it, dark = true), 96, 128) })) {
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

        /** As [code], but each pixel is the mean of nine, as when a decoder makes a photo smaller. */
        fun smooth(scene: Scene, width: Int, height: Int, light: Double = 1.0): ByteArray {
            val random = Random(7)
            return Fingerprint.of(IntArray(width * height) { index ->
                val parts = List(9) { scene((index % width + (it % 3 + 0.5) / 3) / width, (index / width + (it / 3 + 0.5) / 3) / height) }
                fun channel(shift: Int) = (parts.sumOf { it shr shift and 0xFF } / 9 * light + random.nextGaussian() * 3).toInt().coerceIn(0, 255)
                rgb(channel(16), channel(8), channel(0))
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
            return { x, y ->
                val line = (y - 0.3) / 0.1
                val isText = y in 0.1..0.16 && x in 0.08..title ||
                    line > 0 && line < points.size && line - floor(line) < 0.35 && points[line.toInt()].any { x in it }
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
