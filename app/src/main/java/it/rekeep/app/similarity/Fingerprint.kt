package it.rekeep.app.similarity

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * What a photo looks like, in [SIZE] bytes: no photo can be rebuilt from them, except for a rough version of
 * [GRID] x [GRID] points without its light and its real colours.
 *
 * The photo is reduced to that grid whatever its proportions, and its light is made even, because every sky above a
 * ground would otherwise look the same. Two photos are similar when their grids are, after one is moved over the
 * other: so a small movement of the camera does not count, but other lines of text do. The written parts, of a
 * screenshot or of a photographed sheet, are also compared alone and more strictly, because pages share everything
 * else. The colours and the slow changes of light (DCT) come first, as they are quick and leave few photos to compare.
 *
 * The limits come from synthetic images: see docs/reports/T-401.md. They are part of what the app does, so a change
 * needs new measures. A change of the numbers also needs a new [VERSION].
 */
internal object Fingerprint {
    const val VERSION = 1

    /** How much two grids agree, from -1 to 1. */
    const val LEAST_AGREEMENT = 0.80

    /** The same, only where something is written. */
    const val LEAST_WRITTEN_AGREEMENT = 0.93

    /** Distance between the colours, out of 255, as if the photos had the same light. */
    const val COLOUR_LIMIT = 12

    /** Squared distance between the slow changes of light. Zero is the same, two is unrelated. Only to save time. */
    const val SHAPE_LIMIT = 1.00

    /** Below this nothing in the photo tells it apart, for example a dark room or a wall. */
    private const val LEAST_SHAPE = 4.0

    private const val GRID = 48

    /** How far the light is made even around each point. */
    private const val AROUND = 6

    /** Differences of light below this are mostly noise, and stay weak. */
    private const val FAINT = 6.0

    /** How far a photo is moved over the other, in points of the grid: 8% of the photo. */
    private const val MOVE = 4

    /** The written parts are found on [TILES] x [TILES] squares. A photo without text can have a few by chance. */
    private const val TILES = 16
    private const val LEAST_TILES = 5
    private const val TILE = GRID / TILES

    private const val SHAPE_BANDS = 8
    private const val COLOUR_BANDS = 3
    private const val SCALE = 127.0

    private const val COLOUR = 0
    private const val SHAPE = COLOUR + 2 * COLOUR_BANDS * COLOUR_BANDS
    private const val WRITTEN = SHAPE + SHAPE_BANDS * SHAPE_BANDS - 1
    private const val POINTS = WRITTEN + TILES * TILES / 8

    /** Two points in each byte, from -7 to 7. */
    const val SIZE = POINTS + GRID * GRID / 2

    private val shapeLimit = (SHAPE_LIMIT * SCALE * SCALE).toInt()

    /** Slow changes first, because they tell most photos apart. */
    private val shape = (1 until SHAPE_BANDS * SHAPE_BANDS).sortedBy { weight(it) }

    private val waves = Array(SHAPE_BANDS) { band ->
        val scale = sqrt((if (band == 0) 1.0 else 2.0) / GRID)
        DoubleArray(GRID) { scale * cos(PI * (2 * it + 1) * band / (2 * GRID)) }
    }

    /** [pixels] are ARGB, by rows. Empty when the photo has too little to compare. */
    fun of(pixels: IntArray, width: Int, height: Int): ByteArray {
        require(width > 0 && height > 0 && pixels.size >= width * height)
        // Light, blue and red.
        val channels = Array(3) { FloatArray(width * height) }
        for (index in 0 until width * height) {
            val pixel = pixels[index]
            val alpha = (pixel ushr 24) / 255.0
            fun channel(shift: Int) = (pixel ushr shift and 0xFF) * alpha + 255 * (1 - alpha)
            val red = channel(16)
            val blue = channel(0)
            val light = 0.299 * red + 0.587 * channel(8) + 0.114 * blue
            channels[0][index] = light.toFloat()
            channels[1][index] = (0.564 * (blue - light)).toFloat()
            channels[2][index] = (0.713 * (red - light)).toFloat()
        }
        val grids = channels.map { reduce(it, width, height) }
        if (length(weighted(bands(grids[0]))) / GRID < LEAST_SHAPE) return ByteArray(0)
        val even = even(grids[0])
        val light = weighted(bands(even))
        val (blue, red) = grids.drop(1).map(::bands)

        val code = ByteArray(SIZE)
        // Almost no light says little about the colours.
        val exposure = 128 / (grids[0].average() + 16) / GRID
        var next = COLOUR
        for (row in 0 until COLOUR_BANDS) for (column in 0 until COLOUR_BANDS) {
            code[next++] = byte(blue[row * SHAPE_BANDS + column] * exposure)
            code[next++] = byte(red[row * SHAPE_BANDS + column] * exposure)
        }
        val shapeSize = length(light)
        for (index in shape) code[next++] = byte(light[index] / shapeSize * SCALE)
        for (tile in 0 until TILES * TILES) if (isWritten(channels, width, height, tile)) {
            val place = WRITTEN + tile / 8
            code[place] = (code[place].toInt() or (1 shl tile % 8)).toByte()
        }
        val soft = soften(even)
        for (index in 0 until GRID * GRID / 2) {
            fun point(at: Int) = (soft[at] * STEPS).roundToInt().coerceIn(-7, 7) and 0xF
            code[POINTS + index] = (point(2 * index) shl 4 or point(2 * index + 1)).toByte()
        }
        return code
    }

    private const val STEPS = 3.5

    /** Zero for the same code, or more, or [DIFFERENT]. */
    fun distance(first: ByteArray, second: ByteArray): Int = Comparison().run {
        take(first)
        distance(second)
    }

    const val DIFFERENT = Int.MAX_VALUE

    /** Compares one photo after the other with the one that it [take]s. Keep it in one thread. */
    class Comparison {
        private lateinit var code: ByteArray
        private val one = Grid()
        private val other = Grid()

        fun take(code: ByteArray) {
            require(code.size == SIZE)
            this.code = code
            one.read(code)
        }

        fun distance(second: ByteArray): Int {
            if (apart(code, second, COLOUR, SHAPE, COLOUR_LIMIT * COLOUR_LIMIT)) return DIFFERENT
            if (apart(code, second, SHAPE, WRITTEN, shapeLimit)) return DIFFERENT
            if (code.contentEquals(second)) return 0
            other.read(second)
            // Two pages are the same one or not. Only a photographed one can be moved, and a little.
            val pages = one.tiles >= LEAST_TILES && other.tiles >= LEAST_TILES
            val move = if (pages) MOVE / 2 else MOVE
            // First on a smaller grid. Then only around the best place.
            var best = -1.0
            var down = 0
            var right = 0
            for (row in -move..move step 2) for (column in -move..move step 2) {
                val agreement = roughAgreement(row / 2, column / 2)
                if (agreement > best) {
                    best = agreement
                    down = row
                    right = column
                }
            }
            if (best < if (pages) LEAST_SMALL_PAGE_AGREEMENT else LEAST_SMALL_AGREEMENT) return DIFFERENT
            best = -1.0
            val rows = maxOf(-MOVE, down - 1)..min(MOVE, down + 1)
            val columns = maxOf(-MOVE, right - 1)..min(MOVE, right + 1)
            for (row in rows) for (column in columns) {
                val agreement = agreement(one.points, other.points, GRID, row, column)
                if (agreement > best) {
                    best = agreement
                    down = row
                    right = column
                }
            }
            if (best < LEAST_AGREEMENT) return DIFFERENT
            if (one.tiles >= LEAST_TILES || other.tiles >= LEAST_TILES) {
                if (writtenAgreement(down, right) < LEAST_WRITTEN_AGREEMENT) return DIFFERENT
            }
            return ((1 - best) * 10_000).roundToInt().coerceAtLeast(1)
        }

        /** Only the points that are in a written square of either photo. */
        private fun writtenAgreement(down: Int, right: Int): Double {
            one.findWritten()
            other.findWritten()
            var product = 0
            var first = 0
            var second = 0
            overlap(GRID, down, right) { a, b ->
                if (one.written[a] || other.written[b]) {
                    product += one.points[a] * other.points[b]
                    first += one.points[a] * one.points[a]
                    second += other.points[b] * other.points[b]
                }
            }
            return product / sqrt(first.toDouble() * second + 1)
        }

        /** On the smaller grid, as if what is outside the other photo were like what is inside. */
        private fun roughAgreement(down: Int, right: Int): Double {
            val size = GRID / 2
            val a = one.small
            val b = other.small
            var product = 0
            for (row in maxOf(0, down) until min(size, size + down)) {
                val start = row * size
                val there = (row - down) * size - right
                for (column in maxOf(0, right) until min(size, size + right)) product += a[start + column] * b[there + column]
            }
            val part = (size - abs(down)) * (size - abs(right)) / (size * size).toDouble()
            return product / (part * one.smallSize * other.smallSize)
        }

        private fun agreement(a: ByteArray, b: ByteArray, size: Int, down: Int, right: Int): Double {
            var product = 0
            var first = 0
            var second = 0
            overlap(size, down, right) { i, j ->
                val x = a[i].toInt()
                val y = b[j].toInt()
                product += x * y
                first += x * x
                second += y * y
            }
            return product / sqrt(first.toDouble() * second + 1)
        }

        private inline fun overlap(size: Int, down: Int, right: Int, use: (Int, Int) -> Unit) {
            for (row in maxOf(0, down) until min(size, size + down)) {
                for (column in maxOf(0, right) until min(size, size + right)) {
                    use(row * size + column, (row - down) * size + column - right)
                }
            }
        }
    }

    /** Below this on the smaller grid, the whole one cannot reach its limit. */
    private const val LEAST_SMALL_AGREEMENT = 0.60
    private const val LEAST_SMALL_PAGE_AGREEMENT = 0.75

    private class Grid {
        val points = ByteArray(GRID * GRID)
        val small = ByteArray(GRID * GRID / 4)
        val written = BooleanArray(GRID * GRID)
        private var code = ByteArray(0)
        var smallSize = 0.0
        var tiles = 0

        fun read(code: ByteArray) {
            for (index in 0 until GRID * GRID / 2) {
                val two = code[POINTS + index].toInt()
                points[2 * index] = (two shr 4).toByte()
                points[2 * index + 1] = (two shl 28 shr 28).toByte()
            }
            var at = 0
            for (index in small.indices) {
                small[index] = (points[at] + points[at + 1] + points[at + GRID] + points[at + GRID + 1]).toByte()
                at += if (index % (GRID / 2) == GRID / 2 - 1) GRID + 2 else 2
            }
            var squares = 0
            for (value in small) squares += value * value
            smallSize = sqrt(squares + 1.0)
            tiles = (WRITTEN until POINTS).sumOf { Integer.bitCount(code[it].toInt() and 0xFF) }
            this.code = code
        }

        /** Takes time, and few photos need it. */
        fun findWritten() {
            for (index in written.indices) {
                val tile = index / GRID / TILE * TILES + index % GRID / TILE
                written[index] = code[WRITTEN + tile / 8].toInt() shr tile % 8 and 1 != 0
            }
        }
    }

    private fun apart(a: ByteArray, b: ByteArray, from: Int, to: Int, limit: Int): Boolean {
        var sum = 0
        for (index in from until to) {
            val difference = a[index] - b[index]
            sum += difference * difference
            if (sum > limit) return true
        }
        return false
    }

    /** Dark marks on a lighter and even ground, of the same hue: ink on paper, also if it is in the shade. */
    private fun isWritten(channels: Array<FloatArray>, width: Int, height: Int, tile: Int): Boolean {
        val rows = height * (tile / TILES) / TILES until height * (tile / TILES + 1) / TILES
        val columns = width * (tile % TILES) / TILES until width * (tile % TILES + 1) / TILES
        val count = rows.count() * columns.count()
        if (count < LEAST_TILE_PIXELS) return false
        val (light, blue, red) = channels
        val sorted = FloatArray(count)
        var next = 0
        for (row in rows) for (column in columns) sorted[next++] = light[row * width + column]
        sorted.sort()
        val top = sorted[(count - 1) * 95 / 100]
        if (top < LEAST_PAPER) return false
        val paper = Marks()
        val ink = Marks()
        for (row in rows) for (column in columns) {
            val index = row * width + column
            val marks = if (light[index] > top * 0.88f) paper else if (light[index] < top * 0.78f) ink else continue
            marks.add(light[index], blue[index], red[index])
        }
        // Grain in the shade and a soft shadow have no clear step between the two.
        val between = count - paper.count - ink.count
        return paper.count >= count * 0.25 && ink.count >= count * 0.06 && between < 1.5 * ink.count &&
            ink.light / ink.count < 0.72 * paper.light / paper.count &&
            abs(paper.blue / paper.light - ink.blue / ink.light) + abs(paper.red / paper.light - ink.red / ink.light) < 0.06
    }

    private const val LEAST_TILE_PIXELS = 24
    private const val LEAST_PAPER = 70

    private class Marks {
        var count = 0
        var light = 0.0
        var blue = 0.0
        var red = 0.0

        fun add(light: Float, blue: Float, red: Float) {
            count++
            this.light += light
            this.blue += blue
            this.red += red
        }
    }

    private fun weight(index: Int) =
        (index / SHAPE_BANDS).let { row -> (index % SHAPE_BANDS).let { column -> sqrt((row * row + column * column).toDouble()) } }

    private fun weighted(bands: DoubleArray) = DoubleArray(bands.size) { bands[it] * weight(it) }

    private fun length(values: DoubleArray) = sqrt(values.sumOf { it * it })

    private fun byte(value: Double) = value.roundToInt().coerceIn(-127, 127).toByte()

    /** The mean of the area that each point of the grid covers, also when it is less than a pixel. */
    private fun reduce(values: FloatArray, width: Int, height: Int): DoubleArray {
        val rows = DoubleArray(GRID * height)
        for (point in 0 until GRID) cover(point, width) { column, part ->
            for (row in 0 until height) rows[row * GRID + point] += values[row * width + column] * part
        }
        val grid = DoubleArray(GRID * GRID)
        for (point in 0 until GRID) cover(point, height) { row, part ->
            for (column in 0 until GRID) grid[point * GRID + column] += rows[row * GRID + column] * part
        }
        return grid
    }

    /** The parts add up to one. */
    private inline fun cover(point: Int, length: Int, use: (index: Int, part: Double) -> Unit) {
        // In units of 1 / GRID of a pixel, so that the edges are exact.
        val start = point.toLong() * length
        val end = start + length
        for (index in (start / GRID).toInt()..((end - 1) / GRID).toInt()) {
            val covered = min(end, (index + 1L) * GRID) - maxOf(start, index.toLong() * GRID)
            use(index, covered.toDouble() / length)
        }
    }

    /** Every part of the photo with the same strength, otherwise a skyline would hide what is above and below it. */
    private fun even(grid: DoubleArray): DoubleArray {
        // Sums of everything above and to the left, for the values and their squares.
        val side = GRID + 1
        val sums = Array(2) { DoubleArray(side * side) }
        for (row in 0 until GRID) for (column in 0 until GRID) {
            val value = grid[row * GRID + column]
            for ((sum, own) in listOf(sums[0] to value, sums[1] to value * value)) {
                sum[(row + 1) * side + column + 1] =
                    own + sum[row * side + column + 1] + sum[(row + 1) * side + column] - sum[row * side + column]
            }
        }
        return DoubleArray(GRID * GRID) { index ->
            val top = maxOf(0, index / GRID - AROUND)
            val bottom = min(GRID, index / GRID + AROUND + 1)
            val left = maxOf(0, index % GRID - AROUND)
            val right = min(GRID, index % GRID + AROUND + 1)
            val count = (bottom - top) * (right - left)
            val (mean, squares) = sums.map { sum ->
                (sum[bottom * side + right] - sum[top * side + right] - sum[bottom * side + left] + sum[top * side + left]) / count
            }
            (grid[index] - mean) / (sqrt(maxOf(0.0, squares - mean * mean)) + FAINT)
        }
    }

    /** A mean with the points around, so that a movement of half a point does not count. */
    private fun soften(grid: DoubleArray): DoubleArray {
        fun along(values: DoubleArray, step: Int, place: (Int) -> Int) = DoubleArray(values.size) { index ->
            val before = if (place(index) > 0) index - step else index
            val after = if (place(index) < GRID - 1) index + step else index
            (values[before] + 2 * values[index] + values[after]) / 4
        }
        return along(along(grid, 1) { it % GRID }, GRID) { it / GRID }
    }

    private fun bands(grid: DoubleArray): DoubleArray {
        val rows = DoubleArray(GRID * SHAPE_BANDS)
        for (row in 0 until GRID) for (band in 0 until SHAPE_BANDS) {
            for (column in 0 until GRID) rows[row * SHAPE_BANDS + band] += grid[row * GRID + column] * waves[band][column]
        }
        val result = DoubleArray(SHAPE_BANDS * SHAPE_BANDS)
        for (band in 0 until SHAPE_BANDS) for (row in 0 until GRID) {
            for (column in 0 until SHAPE_BANDS) result[band * SHAPE_BANDS + column] += rows[row * SHAPE_BANDS + column] * waves[band][row]
        }
        return result
    }
}

/**
 * Puts together photos that are all similar to each other, two by two: if A is like B and B is like C, but A is not
 * like C, they are not one group. Every photo, in the given order, joins the closest group where it is like all the
 * others. Returns places in [codes], only for groups of two or more.
 */
internal inline fun similarGroups(codes: List<ByteArray>, step: () -> Unit = {}): List<List<Int>> {
    val comparison = Fingerprint.Comparison()
    val groups = mutableListOf<MutableList<Int>>()
    for (photo in codes.indices) {
        step()
        comparison.take(codes[photo])
        var closest: MutableList<Int>? = null
        var least = Fingerprint.DIFFERENT
        for (group in groups) {
            var farthest = 0
            for (other in group) {
                farthest = maxOf(farthest, comparison.distance(codes[other]))
                if (farthest >= least) break
            }
            if (farthest < least) {
                least = farthest
                closest = group
            }
        }
        closest?.add(photo) ?: groups.add(mutableListOf(photo))
    }
    return groups.filter { it.size > 1 }
}
