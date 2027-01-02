package it.rekeep.app.similarity

import java.util.Random
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.roundToInt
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
            "noisy" to { code(it, noise = 10) },
            "moved by 1%" to { code(it, left = 0.01, top = 0.01, part = 0.99) },
            "moved by 2%" to { code(it, left = 0.02, top = 0.02, part = 0.98) },
            "moved by 5%" to { code(it, left = 0.05, top = 0.0, part = 0.95) },
            "cropped by 3% on each side" to { code(it, left = 0.03, top = 0.03, part = 0.94) },
        )
        for ((name, version) in versions) for ((kind, scenes) in PHOTOS) {
            val lost = scenes.count { distance(code(it), version(it)) == Fingerprint.DIFFERENT }
            assertEquals("$name, $kind", 0, lost)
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
        for ((index, sheet) in sheets.take(15).withIndex()) {
            assertSimilar(codes[index], smooth(sheet, 160, 213, light = 0.9))
            assertSimilar(codes[index], smooth(sheet, 256, 341))
        }
    }

    /** Each limit from both sides, on codes made by hand. */
    @Test
    fun theLimitsHold() {
        val random = Random(3)
        fun points() = List(48 * 48) { random.nextGaussian() * 2.2 }
        val (one, other) = points() to points()
        fun turned(agreement: Double) = List(one.size) { one[it] * agreement + other[it] * sqrt(1 - agreement * agreement) }
        fun code(points: List<Double>, written: Int = 0, colour: Int = 0, shape: Int = 0, other: Int = 0) = ByteArray(Fingerprint.SIZE).also { code ->
            code[0] = colour.toByte()
            code[18] = shape.toByte()
            code[19] = other.toByte()
            for (tile in 0 until written) code[18 + 63 + tile / 8] = (code[18 + 63 + tile / 8].toInt() or (1 shl tile % 8)).toByte()
            points.chunked(2).forEachIndexed { index, (a, b) ->
                fun four(value: Double) = value.roundToInt().coerceIn(-7, 7) and 0xF
                code[18 + 63 + 32 + index] = (four(a) shl 4 or four(b)).toByte()
            }
        }
        val first = code(one)
        assertEquals(0, distance(first, first.copyOf()))
        assertSimilar(first, code(turned(0.85)))
        assertDifferent(first, code(turned(0.78)))
        assertSimilar(first, code(one, colour = 12))
        assertDifferent(first, code(one, colour = 13))
        assertSimilar(first, code(one, shape = 126))
        assertDifferent(first, code(one, shape = -127, other = 20))
        // Something written in either of them, and only there.
        assertSimilar(first, code(turned(0.85), written = 4))
        assertDifferent(first, code(turned(0.85), written = 5 * 16))
        assertDifferent(code(turned(0.91), written = 256), code(one, written = 256))
        assertSimilar(code(turned(0.97), written = 256), code(one, written = 256))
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
            assertTrue(kind, distance(code(scene, 320, 480), code(scene, 400, 600)) != Fingerprint.DIFFERENT)
            assertTrue(kind, distance(code(scene, 320, 480), code(scene, 320, 480, noise = 2)) != Fingerprint.DIFFERENT)
        }
    }

    /** A smooth part has little to compare, and must not hide the rest. */
    @Test
    fun aPhotoWithAWallOrANightCanMove() {
        for (photo in PHOTOS.getValue("scenes")) {
            val wall: Scene = { x, y -> if (y < 0.5) (180 + 6 * x).toInt().let { rgb(it, it, it) } else photo(x, y) }
            val night: Scene = { x, y -> if (y < 0.4) rgb(0, 0, 0) else photo(x, y) }
            for (scene in listOf(wall, night)) {
                assertSimilar(code(scene, noise = 2), code(scene, left = 0.02, top = 0.02, part = 0.98, noise = 2))
            }
        }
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
            assertEquals(0, code({ _, _ -> rgb(light, light, light) }, noise = noise).size)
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
        fun noise() = ByteArray(Fingerprint.SIZE) { (random.nextGaussian() * 16).toInt().toByte() }
        val same = noise()
        for ((name, codes) in listOf("different" to List(10_000) { noise() }, "equal" to List(5_000) { same },
            "pages" to List(1_500) { code(page(5_000 + it), 96, 128) },
            "landscapes" to List(1_500) { code(landscape(7_000 + it), 80, 60) })) {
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
