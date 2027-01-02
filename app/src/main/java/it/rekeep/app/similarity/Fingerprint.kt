package it.rekeep.app.similarity

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * What a photo looks like, in [SIZE] numbers: no photo can be rebuilt from them, except for its rough colours and
 * shapes. The photo is reduced to [GRID] x [GRID] points whatever its proportions. Its light is made even, because
 * every sky above a ground would otherwise look the same, and then described by frequencies (DCT).
 *
 * The limits come from synthetic images: see docs/reports/T-401.md. They are part of what the app does, so a change
 * needs new measures. A change of the numbers also needs a new [VERSION].
 */
internal object Fingerprint {
    const val VERSION = 1

    /** Squared distance between the shapes. Zero is the same, two is unrelated. */
    const val SHAPE_LIMIT = 0.30

    /** Distance between the colours, out of 255, as if the photos had the same light. */
    const val COLOUR_LIMIT = 12

    /** As [SHAPE_LIMIT] for the small details. Only for pages, which often share everything else. */
    const val DETAIL_LIMIT = 0.20

    /**
     * A page, or a screenshot, has at least this part of its points in one exact tone. A photo has not, for its noise, unless
     * so much of it is all black or all white. Then it is similar only to one where almost nothing moved.
     */
    private const val PAGE_TONE = 0.25

    /** Below this nothing in the photo tells it apart, for example a dark room or a wall. */
    private const val LEAST_SHAPE = 4.0

    private const val GRID = 64

    /** How far the light is made even around each point. */
    private const val AROUND = 10

    /** Differences of light below this are mostly noise, and stay weak. */
    private const val FAINT = 6.0

    private const val BANDS = 16
    private const val SHAPE_BANDS = 8
    private const val COLOUR_BANDS = 3
    private const val SCALE = 127.0

    private const val COLOUR = 1
    private const val SHAPE = COLOUR + 2 * COLOUR_BANDS * COLOUR_BANDS
    private const val DETAIL = SHAPE + SHAPE_BANDS * SHAPE_BANDS - 1
    const val SIZE = DETAIL + BANDS * BANDS - SHAPE_BANDS * SHAPE_BANDS

    private val shapeLimit = (SHAPE_LIMIT * SCALE * SCALE).toInt()
    private val detailLimit = (DETAIL_LIMIT * SCALE * SCALE).toInt()

    /** Slow changes first, because they tell most photos apart. */
    private val order = (0 until BANDS * BANDS).sortedBy { weight(it / BANDS, it % BANDS) }
    private val shape = order.filter { it != 0 && it / BANDS < SHAPE_BANDS && it % BANDS < SHAPE_BANDS }
    private val detail = order.filter { it / BANDS >= SHAPE_BANDS || it % BANDS >= SHAPE_BANDS }

    private val waves = Array(BANDS) { band ->
        val scale = sqrt((if (band == 0) 1.0 else 2.0) / GRID)
        DoubleArray(GRID) { scale * cos(PI * (2 * it + 1) * band / (2 * GRID)) }
    }

    /** [pixels] are ARGB, by rows. Empty when the photo has too little to compare. */
    fun of(pixels: IntArray, width: Int, height: Int): ByteArray {
        require(width > 0 && height > 0 && pixels.size >= width * height)
        val tones = IntArray(256)
        val channels = Array(3) { DoubleArray(pixels.size) }
        for (index in 0 until width * height) {
            val pixel = pixels[index]
            val alpha = (pixel ushr 24) / 255.0
            fun channel(shift: Int) = (pixel ushr shift and 0xFF) * alpha + 255 * (1 - alpha)
            val red = channel(16)
            val blue = channel(0)
            val light = 0.299 * red + 0.587 * channel(8) + 0.114 * blue
            channels[0][index] = light
            channels[1][index] = 0.564 * (blue - light)
            channels[2][index] = 0.713 * (red - light)
            tones[light.roundToInt().coerceIn(0, 255)]++
        }
        val grids = channels.map { reduce(it, width, height) }
        if (length(weighted(bands(grids[0])), shape) / GRID < LEAST_SHAPE) return ByteArray(0)
        val mean = grids[0].average()
        val light = weighted(bands(even(grids[0])))
        val (blue, red) = grids.drop(1).map(::bands)
        val shapeSize = length(light, shape)

        val code = ByteArray(SIZE)
        // The first band is the mean light. Almost no light says little about the colours.
        val exposure = 128 / (mean + 16) / GRID
        val page = tones.max() >= PAGE_TONE * width * height
        code[0] = if (page) 1 else 0
        var next = COLOUR
        for (row in 0 until COLOUR_BANDS) for (column in 0 until COLOUR_BANDS) {
            code[next++] = byte(blue[row * BANDS + column] * exposure)
            code[next++] = byte(red[row * BANDS + column] * exposure)
        }
        for (index in shape) code[next++] = byte(light[index] / shapeSize * SCALE)
        val detailSize = length(light, detail)
        if (detailSize > 0) for (index in detail) code[next++] = byte(light[index] / detailSize * SCALE)
        return code
    }

    /**
     * Zero or more, or [DIFFERENT]. [all] holds the codes one after the other, and [first] and [second] are the
     * places of two of them.
     */
    fun distance(all: ByteArray, first: Int, second: Int): Int {
        val a = first * SIZE
        val b = second * SIZE
        if (apart(all, a, b, COLOUR, SHAPE, COLOUR_LIMIT * COLOUR_LIMIT) == DIFFERENT) return DIFFERENT
        val distance = apart(all, a, b, SHAPE, DETAIL, shapeLimit)
        if (distance == DIFFERENT || all[a].toInt() == 0 || all[b].toInt() == 0) return distance
        return if (apart(all, a, b, DETAIL, SIZE, detailLimit) == DIFFERENT) DIFFERENT else distance
    }

    const val DIFFERENT = Int.MAX_VALUE

    private fun apart(all: ByteArray, a: Int, b: Int, from: Int, to: Int, limit: Int): Int {
        var sum = 0
        for (index in from until to) {
            val difference = all[a + index] - all[b + index]
            sum += difference * difference
            if (sum > limit) return DIFFERENT
        }
        return sum
    }

    private fun weight(row: Int, column: Int) = sqrt((row * row + column * column).toDouble())

    private fun weighted(bands: DoubleArray) = DoubleArray(bands.size) { bands[it] * weight(it / BANDS, it % BANDS) }

    private fun length(values: DoubleArray, of: List<Int>) = sqrt(of.sumOf { values[it] * values[it] })

    private fun byte(value: Double) = value.roundToInt().coerceIn(-127, 127).toByte()

    /** The mean of the area that each point of the grid covers, also when it is less than a pixel. */
    private fun reduce(values: DoubleArray, width: Int, height: Int): DoubleArray {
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

    private fun bands(grid: DoubleArray): DoubleArray {
        val rows = DoubleArray(GRID * BANDS)
        for (row in 0 until GRID) for (band in 0 until BANDS) {
            for (column in 0 until GRID) rows[row * BANDS + band] += grid[row * GRID + column] * waves[band][column]
        }
        val result = DoubleArray(BANDS * BANDS)
        for (band in 0 until BANDS) for (row in 0 until GRID) {
            for (column in 0 until BANDS) result[band * BANDS + column] += rows[row * BANDS + column] * waves[band][row]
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
    val all = ByteArray(codes.size * Fingerprint.SIZE)
    codes.forEachIndexed { index, code ->
        require(code.size == Fingerprint.SIZE)
        code.copyInto(all, index * Fingerprint.SIZE)
    }
    val groups = mutableListOf<MutableList<Int>>()
    for (photo in codes.indices) {
        step()
        var closest: MutableList<Int>? = null
        var least = Fingerprint.DIFFERENT
        for (group in groups) {
            var farthest = 0
            for (other in group) {
                farthest = maxOf(farthest, Fingerprint.distance(all, photo, other))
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
