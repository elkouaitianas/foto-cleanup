package it.rekeep.app.similarity

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Finds thin marks on an even ground: writing and drawings on a sheet or a screen, whatever their colours, and also
 * light on dark. Some details of a scene are like that too, for example windows or branches in front of the sky.
 */
internal object Marks {
    /** The photo is looked at with its short side as long as this, so that the same one at another size has the same marks. */
    private const val SHORT_SIDE = 160
    private const val LONG_SIDE = 480

    /** What is less than this wide is thin. */
    private const val THIN = 7

    /** Difference from the ground, out of 255. In a grainy photo also this many times the [grain]. */
    private const val CLEAR = 18
    private const val CLEAR_IN_GRAIN = 20

    /** Part of a tile with marks. */
    private const val LEAST_MARKED = 0.05

    /** Tiles with marks one after the other. */
    private const val LEAST_LINE = 4

    /** Part of a tile with almost the same light. */
    private const val LEAST_GROUND = 0.5
    private const val SAME_LIGHT = 12

    /** For each of [tiles] x [tiles] parts, by rows. The first of the [channels] is the light. */
    fun find(channels: Array<FloatArray>, width: Int, height: Int, tiles: Int): BooleanArray {
        val scale = SHORT_SIDE / min(width, height).toDouble()
        val columns = (width * scale).roundToInt().coerceIn(SHORT_SIDE, LONG_SIDE)
        val rows = (height * scale).roundToInt().coerceIn(SHORT_SIDE, LONG_SIDE)
        val small = channels.map { channel ->
            val reduced = Fingerprint.reduce(channel, width, height, columns, rows)
            IntArray(reduced.size) { reduced[it].roundToInt() }
        }
        val marked = BooleanArray(columns * rows)
        for (values in small) {
            val light = reach(reach(values, columns, rows, ::min), columns, rows, ::max)
            val dark = reach(reach(values, columns, rows, ::max), columns, rows, ::min)
            val clear = max(CLEAR, CLEAR_IN_GRAIN * grain(values, columns, rows) / 4)
            for (index in values.indices) if (max(values[index] - light[index], dark[index] - values[index]) > clear) marked[index] = true
        }
        val found = BooleanArray(tiles * tiles) { tile ->
            val lights = IntArray(256)
            var count = 0
            var marks = 0
            for (row in rows * (tile / tiles) / tiles until rows * (tile / tiles + 1) / tiles) {
                for (column in columns * (tile % tiles) / tiles until columns * (tile % tiles + 1) / tiles) {
                    lights[small[0][row * columns + column].coerceIn(0, 255)]++
                    if (marked[row * columns + column]) marks++
                    count++
                }
            }
            marks > count * LEAST_MARKED && mostCommon(lights) > count * LEAST_GROUND
        }
        return BooleanArray(found.size) { tile ->
            found[tile] && (isInALine(found, tiles, tile, 1) || isInALine(found, tiles, tile, tiles))
        }
    }

    /** Writing goes on for some tiles, along a row or along a column. An eye, a button or a finger does not. */
    private fun isInALine(found: BooleanArray, tiles: Int, tile: Int, step: Int): Boolean {
        fun isNext(a: Int, b: Int) = b in found.indices && found[b] && (step > 1 || a / tiles == b / tiles)
        var first = tile
        while (isNext(first, first - step)) first -= step
        var last = tile
        while (isNext(last, last + step)) last += step
        return (last - first) / step + 1 >= LEAST_LINE
    }

    /** Four times the difference between a pixel and those around it, in the quietest quarter of the photo. */
    private fun grain(values: IntArray, columns: Int, rows: Int): Int {
        val counts = IntArray(4 * 256)
        for (row in 1 until rows - 1) for (column in 1 until columns - 1) {
            val at = row * columns + column
            val around = values[at - 1] + values[at + 1] + values[at - columns] + values[at + columns]
            counts[min(abs(4 * values[at] - around), counts.size - 1)]++
        }
        var left = (rows - 2) * (columns - 2) / 4
        return counts.indexOfFirst { left -= it; left < 0 }
    }

    /** How many have almost the same light as the most common one. */
    private fun mostCommon(lights: IntArray): Int {
        var sum = 0
        var most = 0
        for (light in lights.indices) {
            sum += lights[light]
            if (light > SAME_LIGHT) sum -= lights[light - SAME_LIGHT - 1]
            most = max(most, sum)
        }
        return most
    }

    /** The least or the greatest value in the square around each pixel. */
    private inline fun reach(values: IntArray, columns: Int, rows: Int, choose: (Int, Int) -> Int): IntArray {
        val along = IntArray(values.size)
        for (row in 0 until rows) for (column in 0 until columns) {
            var value = values[row * columns + column]
            for (near in max(0, column - THIN / 2)..min(columns - 1, column + THIN / 2)) value = choose(value, values[row * columns + near])
            along[row * columns + column] = value
        }
        val result = IntArray(values.size)
        for (row in 0 until rows) for (column in 0 until columns) {
            var value = along[row * columns + column]
            for (near in max(0, row - THIN / 2)..min(rows - 1, row + THIN / 2)) value = choose(value, along[near * columns + column])
            result[row * columns + column] = value
        }
        return result
    }
}
