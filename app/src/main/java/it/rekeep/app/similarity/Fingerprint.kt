package it.rekeep.app.similarity

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * What a photo looks like, in [SIZE] bytes: no photo can be rebuilt from them, except for a rough grey version of
 * [GRID] x [GRID] points without its light.
 *
 * The photo is reduced to that grid whatever its proportions, and its light is made even, because every sky above a
 * ground would otherwise look the same. Two photos are similar when their grids are, after one is moved over the
 * other: so a small movement of the camera does not count.
 *
 * That is not enough for sheets, notes, receipts and screenshots, which share everything except what they say. So the
 * code also tells where there are thin marks on an even ground, whatever their colours, and whether the ground looks
 * like paper. There the two photos have to be almost equal, place by place. When in doubt a mark counts as written: a
 * missed photo is better than two different pages together.
 *
 * The limits come from synthetic images: see docs/reports/T-401.md. They are part of what the app does, so a change
 * needs new measures. A change of the numbers also needs a new [VERSION].
 */
internal object Fingerprint {
    const val VERSION = 3

    /** How much two grids agree, from -1 to 1. */
    const val LEAST_AGREEMENT = 0.80

    /** From here half a point of movement can hide that two photos are similar. */
    private const val NEAR_AGREEMENT = 0.70

    /**
     * How different two photos can be where at least one has marks. On paper almost nothing: two receipts on the same
     * table differ by a few thin lines. Elsewhere the marks can be windows, stripes or the outline of somebody.
     */
    private class Limits(
        /** Mean squared difference in a [PLACE], in steps of the grid. Zero is equal. */
        val place: Double,
        /** The same after one photo was moved over the other: its points fall between those of the other. */
        val movedPlace: Double,
        /** Difference in all the places together, as a part of the marks: zero is equal, two is unrelated. */
        val all: Double,
        val movedAll: Double,
        /** Part of the places that can be over their limit. */
        val changed: Double = 0.0,
    )

    private val PAPER_LIMITS = Limits(place = 0.8, movedPlace = 1.2, all = 0.03, movedAll = 0.03)
    private val LIMITS = Limits(place = 1.0, movedPlace = 3.0, all = 0.08, movedAll = 0.12)

    /** Probably somebody in front of a smooth background, who can move a little. */
    private val FEW_MARKS_LIMITS = Limits(place = 1.0, movedPlace = 3.0, all = 0.12, movedAll = 0.12, changed = 0.25)
    private const val FEW_MARKS = 20

    /** Over this, half a point of movement cannot be the reason: it makes up to 8.3. */
    private const val FAR_PLACE = 10.0

    /** Out of [TILES] x [TILES]. With fewer the marks are details of a scene. */
    private const val LEAST_MARKS = 10
    private const val LEAST_MARKS_ON_PAPER = 6

    /** Distance between the colours, out of 255, as if the photos had the same light. */
    const val COLOUR_LIMIT = 12

    /** Below this nothing in the photo tells it apart, for example a dark room or a wall. */
    private const val LEAST_LIGHT_CHANGE = 2.0

    private const val GRID = 48

    /** How far the light is made even around each point. */
    private const val AROUND = 6

    /** Differences of light below this are mostly noise, and stay weak. Less so where there is a lot written. */
    private const val FAINT = 6.0
    private const val FAINT_WRITTEN = 2.0
    private const val MUCH_WRITTEN = 40

    /** How far a photo is moved over the other, in points of the grid: 8% of the photo. */
    private const val MOVE = 4

    private const val TILES = 16
    private const val TILE = GRID / TILES

    /** Side of the places that are compared alone. Each one covers half of the next. */
    private const val PLACE = 6

    private const val COLOUR_AREAS = 3
    private const val MARKS = 2 * COLOUR_AREAS * COLOUR_AREAS
    private const val PAPER = MARKS + TILES * TILES / 8
    private const val IS_PAPER: Byte = 1
    private const val POINTS = PAPER + 1

    /** Two points in each byte, from -7 to 7. */
    const val SIZE = POINTS + GRID * GRID / 2

    private const val STEPS = 3.5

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
        val grid = blurred(channels[0], width, height)
        val mean = grid.average()
        if (sqrt(grid.sumOf { (it - mean) * (it - mean) } / grid.size) < LEAST_LIGHT_CHANGE) return ByteArray(0)

        val code = ByteArray(SIZE)
        // Almost no light says little about the colours.
        val exposure = 128 / (mean + 16)
        val colours = channels.drop(1).map { reduce(it, width, height, COLOUR_AREAS, COLOUR_AREAS) }
        for (area in 0 until COLOUR_AREAS * COLOUR_AREAS) for ((index, colour) in colours.withIndex()) {
            code[2 * area + index] = (colour[area] * exposure).roundToInt().coerceIn(-127, 127).toByte()
        }
        val found = Marks.find(channels, width, height, TILES)
        val marks = found.marks
        if (found.onPaper > 0 && 2 * found.onPaper >= marks.count { it }) code[PAPER] = IS_PAPER
        for ((tile, marked) in marks.withIndex()) if (marked) {
            val place = MARKS + tile / 8
            code[place] = (code[place].toInt() or (1 shl tile % 8)).toByte()
        }
        val light = even(grid, if (code[PAPER] == IS_PAPER) FAINT_WRITTEN else faint(marks.count { it }))
        for (index in 0 until GRID * GRID / 2) {
            fun point(at: Int) = (light[at] * STEPS).roundToInt().coerceIn(-7, 7) and 0xF
            code[POINTS + index] = (point(2 * index) shl 4 or point(2 * index + 1)).toByte()
        }
        return code
    }

    const val DIFFERENT = Int.MAX_VALUE

    /** Zero for the same code, or more, or [DIFFERENT]. */
    fun distance(first: ByteArray, second: ByteArray): Int = Comparison().distance(Photo(first), Photo(second))

    /** What is needed to compare a photo with many others quickly. */
    class Photo(val code: ByteArray) {
        /** Of each row of a grid with half the points: where it is light, and above where it is dark. */
        internal val rows = LongArray(HALF)
        internal val marks: Int

        /** Most of the marks are on something like paper. */
        internal val isPaper: Boolean
        private val strength: Int

        /** The same for the whole grid: where it is light, then where it is dark. */
        private val fine = LongArray(2 * GRID)
        private val fineStrength: Int

        init {
            require(code.size == SIZE)
            isPaper = code[PAPER] == IS_PAPER
            marks = (MARKS until PAPER).sumOf { Integer.bitCount(code[it].toInt() and 0xFF) }
            var count = 0
            for (row in 0 until HALF) {
                var bits = 0L
                for (column in 0 until HALF) {
                    val at = 2 * row * GRID + 2 * column
                    val sum = point(at) + point(at + 1) + point(at + GRID) + point(at + GRID + 1)
                    if (sum >= CLEAR) bits = bits or (1L shl column) else if (sum <= -CLEAR) bits = bits or (1L shl column + 32)
                }
                rows[row] = bits
                count += java.lang.Long.bitCount(bits)
            }
            strength = count
            count = 0
            for (row in 0 until GRID) for (column in 0 until GRID) {
                val value = point(row * GRID + column)
                if (abs(value) < CLEAR_POINT) continue
                val at = if (value > 0) row else GRID + row
                fine[at] = fine[at] or (1L shl column)
                count++
            }
            fineStrength = count
        }

        internal fun point(at: Int): Int {
            val two = code[POINTS + at / 2].toInt()
            return if (at % 2 == 0) two shr 4 else two shl 28 shr 28
        }

        internal fun isMarked(row: Int, column: Int): Boolean {
            val tile = row / TILE * TILES + column / TILE
            return code[MARKS + tile / 8].toInt() shr tile % 8 and 1 != 0
        }

        /** The same with all the points: almost as exact as the whole comparison, and much quicker. */
        internal fun fineAgreement(other: Photo, down: Int, right: Int): Double {
            var sum = 0
            for (row in maxOf(0, down) until min(GRID, GRID + down)) {
                fun moved(bits: Long) = if (right >= 0) bits shl right else bits ushr -right
                val light = moved(other.fine[row - down])
                val dark = moved(other.fine[GRID + row - down])
                sum += java.lang.Long.bitCount(fine[row] and light or (fine[GRID + row] and dark)) -
                    java.lang.Long.bitCount(fine[row] and dark or (fine[GRID + row] and light))
            }
            val part = (GRID - abs(down)) * (GRID - abs(right)) / (GRID * GRID).toDouble()
            return sum / (part * sqrt(fineStrength.toDouble() * other.fineStrength + 1))
        }

        /** As if what is outside the other photo were like what is inside. */
        internal fun roughAgreement(other: Photo, down: Int, right: Int): Double {
            var same = 0
            var opposite = 0
            for (row in maxOf(0, down) until min(HALF, HALF + down)) {
                val there = other.rows[row - down]
                val moved = (if (right >= 0) there shl right else there ushr -right) and ROW
                val mine = rows[row]
                same += java.lang.Long.bitCount(mine and moved)
                opposite += java.lang.Long.bitCount(mine and (moved shl 32 or (moved ushr 32)))
            }
            val part = (HALF - abs(down)) * (HALF - abs(right)) / (HALF * HALF).toDouble()
            return (same - opposite) / (part * sqrt(strength.toDouble() * other.strength + 1))
        }
    }

    private const val HALF = GRID / 2

    /** Sum of four points that is surely not noise. */
    private const val CLEAR = 3

    /** The same for one point. */
    private const val CLEAR_POINT = 2
    private const val ROW = ((1L shl HALF) - 1) or ((1L shl HALF) - 1 shl 32)

    /** Keep it in one thread. */
    class Comparison {
        private val one = Points()
        private val other = Points()

        /** Squared differences and the points themselves, all four times as large, summed from the corner. */
        private val sums = IntArray((GRID + 1) * (GRID + 1))
        private val strengths = IntArray((GRID + 1) * (GRID + 1))
        private val counts = IntArray((GRID + 1) * (GRID + 1))

        /** Whether these sums are of a place between the points. */
        private var isBetween = false

        /** The same in both orders. */
        fun distance(first: Photo, second: Photo): Int {
            if (first.code.contentEquals(second.code)) return 0
            var at = 0
            while (first.code[at] == second.code[at]) at++
            return if (first.code[at] < second.code[at]) ordered(first, second) else ordered(second, first)
        }

        private fun ordered(first: Photo, second: Photo): Int {
            if (haveOtherColours(first.code, second.code)) return DIFFERENT
            // First on a smaller grid. Then only around the best place, and with the exact values only if it is close.
            var best = -1.0
            var down = 0
            var right = 0
            for (row in -MOVE / 2..MOVE / 2) for (column in -MOVE / 2..MOVE / 2) {
                val agreement = first.roughAgreement(second, row, column)
                if (agreement > best) {
                    best = agreement
                    down = 2 * row
                    right = 2 * column
                }
            }
            if (best < LEAST_ROUGH_AGREEMENT) return DIFFERENT
            val areMuchWritten = min(first.marks, second.marks) >= MUCH_WRITTEN
            val least = if (areMuchWritten) LEAST_FINE_AGREEMENT_WRITTEN else LEAST_FINE_AGREEMENT
            best = -1.0
            val rows = maxOf(-MOVE, down - 1)..min(MOVE, down + 1)
            val columns = maxOf(-MOVE, right - 1)..min(MOVE, right + 1)
            for (row in rows) for (column in columns) {
                val agreement = first.fineAgreement(second, row, column)
                if (agreement > best) {
                    best = agreement
                    down = row
                    right = column
                }
            }
            if (best < least) return DIFFERENT
            one.read(first)
            other.read(second)
            isBetween = false
            best = agreement(down, right)
            if (best < NEAR_AGREEMENT) return DIFFERENT
            val marks = maxOf(first.marks, second.marks)
            val isPaper = first.isPaper || second.isPaper
            val hasMarks = marks >= if (isPaper) LEAST_MARKS_ON_PAPER else LEAST_MARKS
            val limits = if (isPaper) PAPER_LIMITS else if (marks < FEW_MARKS) FEW_MARKS_LIMITS else LIMITS
            if (hasMarks || best < LEAST_AGREEMENT) {
                val whole = add(down, right, 0, 0)
                // Far from equal: half a point cannot change that, and it takes long.
                if (hasMarks && differ(down, right, limits, isFar = true)) return DIFFERENT
                best = maxOf(best, betweenPoints(down, right, whole))
                if (best < LEAST_AGREEMENT || hasMarks && differ(down, right, limits)) return DIFFERENT
            }
            return ((1 - best) * 10_000).roundToInt().coerceAtLeast(1)
        }

        private fun agreement(down: Int, right: Int): Double {
            var product = 0
            var first = 0
            var second = 0
            for (row in maxOf(0, down) until min(GRID, GRID + down)) for (column in maxOf(0, right) until min(GRID, GRID + right)) {
                val a = one.values[row * GRID + column].toInt()
                val b = other.values[(row - down) * GRID + column - right].toInt()
                product += a * b
                first += a * a
                second += b * b
            }
            return product / sqrt(first.toDouble() * second + 1)
        }

        /** The best agreement up to half a point around, where [whole] is the sum without it. Leaves the sums of that place. */
        private fun betweenPoints(down: Int, right: Int, whole: Int): Double {
            var least = whole
            var halfDown = 0
            var halfRight = 0
            // First along one direction, then along the other.
            for (row in intArrayOf(-1, 1)) {
                val sum = total(down, right, row, 0)
                if (sum < least) {
                    least = sum
                    halfDown = row
                }
            }
            for (column in intArrayOf(-1, 1)) {
                val sum = total(down, right, halfDown, column)
                if (sum < least) {
                    least = sum
                    halfRight = column
                }
            }
            isBetween = halfDown != 0 || halfRight != 0
            if (isBetween) add(down, right, halfDown, halfRight)
            return 1 - sums.last() / (2.0 * strengths.last() + 1)
        }

        /** What [add] gives, without the sums. */
        private fun total(down: Int, right: Int, halfDown: Int, halfRight: Int): Int {
            val mine = one.scaled(halfDown != 0, halfRight != 0)
            val theirs = other.values
            var sum = 0
            for (row in inside(down)) {
                val own = row * GRID
                val shift = down * GRID + right
                for (at in own + maxOf(1, 1 + right) until own + min(GRID - 1, GRID - 1 + right)) {
                    val there = at - shift
                    val difference = mine[at] - theirs[there] - theirs[there - halfDown * GRID] - theirs[there - halfRight] -
                        theirs[there - halfDown * GRID - halfRight]
                    sum += difference * difference
                }
            }
            return sum
        }

        /** Without the edges, so that every sum has as many points. */
        private fun inside(shift: Int) = maxOf(1, 1 + shift) until min(GRID - 1, GRID - 1 + shift)

        /** The sums for a photo moved over the other. Between two points there is their mean. */
        private fun add(down: Int, right: Int, halfDown: Int, halfRight: Int): Int {
            sums.fill(0)
            strengths.fill(0)
            counts.fill(0)
            val side = GRID + 1
            val mine = one.scaled(halfDown != 0, halfRight != 0)
            val rows = inside(down)
            val columns = inside(right)
            for (row in 0 until GRID) {
                var sum = 0
                var strength = 0
                var count = 0
                for (column in 0 until GRID) {
                    if (row in rows && column in columns) {
                        val at = (row - down) * GRID + column - right
                        val there = other.values[at] + other.values[at - halfDown * GRID] +
                            other.values[at - halfRight] + other.values[at - halfDown * GRID - halfRight]
                        val here = mine[row * GRID + column]
                        sum += (here - there) * (here - there)
                        strength += (here * here + there * there) / 2
                        count++
                    }
                    sums[(row + 1) * side + column + 1] = sums[row * side + column + 1] + sum
                    strengths[(row + 1) * side + column + 1] = strengths[row * side + column + 1] + strength
                    counts[(row + 1) * side + column + 1] = counts[row * side + column + 1] + count
                }
            }
            return sums.last()
        }

        /** Only where at least one of the photos has marks. [isFar] is for a first look, with wider limits. */
        private fun differ(down: Int, right: Int, limits: Limits, isFar: Boolean = false): Boolean {
            val isMoved = isBetween || down != 0 || right != 0
            val limit = if (isFar) FAR_PLACE else if (isMoved) limits.movedPlace else limits.place
            var places = 0
            var changed = 0
            var allDifferences = 0L
            var allStrengths = 1L
            for (row in 0..GRID - PLACE step PLACE / 2) for (column in 0..GRID - PLACE step PLACE / 2) {
                val count = counts.within(row, column)
                if (count < PLACE * PLACE / 2) continue
                if (!one.hasMarks(row, column) && !other.hasMarks(row - down, column - right)) continue
                places++
                val difference = sums.within(row, column)
                if (difference > 16 * count * limit) {
                    if (limits.changed == 0.0) return true
                    changed++
                } else {
                    allDifferences += difference
                    allStrengths += strengths.within(row, column)
                }
            }
            return changed > limits.changed * places ||
                !isFar && allDifferences > (if (isMoved) limits.movedAll else limits.all) * allStrengths
        }

        private fun IntArray.within(row: Int, column: Int): Int {
            val side = GRID + 1
            val top = row * side + column
            val bottom = (row + PLACE) * side + column
            return this[bottom + PLACE] - this[top + PLACE] - this[bottom] + this[top]
        }
    }

    /** Below this on the smaller grid, the whole one cannot reach its limit. */
    private const val LEAST_ROUGH_AGREEMENT = 0.50

    /** Copies reach 0.97. Thousands of screenshots of the same app would otherwise take many minutes. */
    private const val LEAST_FINE_AGREEMENT = 0.60
    private const val LEAST_FINE_AGREEMENT_WRITTEN = 0.75

    private class Points {
        val values = ByteArray(GRID * GRID)
        private var photo: Photo? = null
        private val softened = arrayOfNulls<IntArray>(4)

        /** Points in the marked tiles, summed from the corner. */
        private val marked = IntArray((GRID + 1) * (GRID + 1))

        fun read(photo: Photo) {
            if (this.photo === photo) return
            this.photo = photo
            softened.fill(null)
            for (index in values.indices) values[index] = photo.point(index).toByte()
            for (row in 0 until GRID) {
                var sum = 0
                for (column in 0 until GRID) {
                    if (photo.isMarked(row, column)) sum++
                    marked[(row + 1) * (GRID + 1) + column + 1] = marked[row * (GRID + 1) + column + 1] + sum
                }
            }
        }

        /** At least a quarter of the place. */
        fun hasMarks(row: Int, column: Int): Boolean {
            val top = maxOf(0, row) * (GRID + 1)
            val bottom = min(GRID, row + PLACE) * (GRID + 1)
            val left = maxOf(0, column)
            val right = min(GRID, column + PLACE)
            return 4 * (marked[bottom + right] - marked[top + right] - marked[bottom + left] + marked[top + left]) >= PLACE * PLACE
        }

        /**
         * Four times each point but those at the edges, softened [down] or [right] as much as the mean of two points
         * is. Otherwise the same photo would look sharper here than in the other one.
         */
        fun scaled(down: Boolean, right: Boolean): IntArray {
            val kind = (if (down) 2 else 0) + if (right) 1 else 0
            return softened[kind] ?: IntArray(GRID * GRID).also { result ->
                softened[kind] = result
                // 64 times the point.
                fun along(at: Int) = if (right) values[at - 1] + 6 * values[at] + values[at + 1] else 8 * values[at]
                for (row in 1 until GRID - 1) for (column in 1 until GRID - 1) {
                    val at = row * GRID + column
                    val sum = if (down) along(at - GRID) + 6 * along(at) + along(at + GRID) else 8 * along(at)
                    result[at] = (sum / 16.0).roundToInt()
                }
            }
        }
    }

    private fun haveOtherColours(a: ByteArray, b: ByteArray): Boolean {
        var sum = 0
        for (index in 0 until MARKS) {
            val difference = a[index] - b[index]
            sum += difference * difference
        }
        // The mean of the areas.
        return sum > COLOUR_LIMIT * COLOUR_LIMIT * COLOUR_AREAS * COLOUR_AREAS
    }

    /** The mean of the area that each new point covers, also when it is less than a pixel. By rows. */
    fun reduce(values: FloatArray, width: Int, height: Int, columns: Int, rows: Int): DoubleArray {
        val narrow = DoubleArray(columns * height)
        for (point in 0 until columns) cover(point, width, columns) { column, part ->
            for (row in 0 until height) narrow[row * columns + point] += values[row * width + column] * part
        }
        val small = DoubleArray(columns * rows)
        for (point in 0 until rows) cover(point, height, rows) { row, part ->
            for (column in 0 until columns) small[point * columns + column] += narrow[row * columns + column] * part
        }
        return small
    }

    /** The parts add up to one. */
    private inline fun cover(point: Int, length: Int, points: Int, use: (index: Int, part: Double) -> Unit) {
        // In units of 1 / points of a pixel, so that the edges are exact.
        val start = point.toLong() * length
        val end = start + length
        for (index in (start / points).toInt()..((end - 1) / points).toInt()) {
            val covered = min(end, (index + 1L) * points) - maxOf(start, index.toLong() * points)
            use(index, covered.toDouble() / length)
        }
    }

    private fun faint(marks: Int): Double {
        val written = ((marks - LEAST_MARKS) / (MUCH_WRITTEN - LEAST_MARKS).toDouble()).coerceIn(0.0, 1.0)
        return FAINT + (FAINT_WRITTEN - FAINT) * written
    }

    /** Every part of the photo with the same strength, otherwise a skyline would hide what is above and below it. */
    private fun even(grid: DoubleArray, faint: Double): DoubleArray {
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
            (grid[index] - mean) / (sqrt(maxOf(0.0, squares - mean * mean)) + faint)
        }
    }

    /**
     * The grid is first [FINER] times as fine, then it is blurred by [BLUR] of its points. Otherwise lines and windows
     * would change completely when the camera moves by less than a point.
     */
    private const val FINER = 4
    private const val BLUR = 0.85
    private const val REACH = 2 * FINER + 2
    private val WEIGHTS = DoubleArray(2 * REACH + FINER) {
        val distance = (it - REACH - (FINER - 1) / 2.0) / (BLUR * FINER)
        exp(-distance * distance / 2)
    }.let { weights -> weights.sum().let { sum -> DoubleArray(weights.size) { weights[it] / sum } } }

    private fun blurred(light: FloatArray, width: Int, height: Int): DoubleArray {
        val fine = reduce(light, width, height, GRID * FINER, GRID * FINER)
        return blurRows(blurRows(fine, GRID * FINER), GRID)
    }

    /** Each row becomes a column of [GRID] points. */
    private fun blurRows(values: DoubleArray, rows: Int): DoubleArray {
        val side = GRID * FINER
        val result = DoubleArray(GRID * rows)
        for (row in 0 until rows) for (point in 0 until GRID) {
            var sum = 0.0
            for (index in WEIGHTS.indices) {
                sum += WEIGHTS[index] * values[row * side + (point * FINER - REACH + index).coerceIn(0, side - 1)]
            }
            result[point * rows + row] = sum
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
    val photos = codes.map(Fingerprint::Photo)
    val groups = mutableListOf<MutableList<Int>>()
    for (photo in codes.indices) {
        step()
        var closest: MutableList<Int>? = null
        var least = Fingerprint.DIFFERENT
        for (group in groups) {
            var farthest = 0
            for (other in group) {
                farthest = maxOf(farthest, comparison.distance(photos[photo], photos[other]))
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
