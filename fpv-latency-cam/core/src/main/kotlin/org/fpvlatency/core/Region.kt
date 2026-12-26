package org.fpvlatency.core

import kotlin.math.max
import kotlin.math.min

/** A rectangle in fractions of the picture, 0..1. */
data class Region(val left: Double, val top: Double, val right: Double, val bottom: Double) {
    val width get() = right - left
    val height get() = bottom - top
    val centerX get() = (left + right) / 2
    val centerY get() = (top + bottom) / 2

    fun contains(x: Double, y: Double) = x in left..right && y in top..bottom

    fun moved(dx: Double, dy: Double): Region {
        val x = dx.coerceIn(-left, 1 - right)
        val y = dy.coerceIn(-top, 1 - bottom)
        return Region(left + x, top + y, right + x, bottom + y)
    }

    /**
     * The same rectangle in the stored picture, when this one was drawn on the picture after turning it
     * [rotation] degrees clockwise (a video's rotation tag).
     */
    fun toStored(rotation: Int): Region = when (((rotation % 360) + 360) % 360) {
        90 -> Region(top, 1 - right, bottom, 1 - left)
        180 -> Region(1 - right, 1 - bottom, 1 - left, 1 - top)
        270 -> Region(1 - bottom, left, 1 - top, right)
        else -> this
    }

    /** Pixel box as left, top, right, bottom (exclusive), at least [GRID] pixels each way. */
    fun pixels(w: Int, h: Int): IntArray {
        fun span(a: Double, b: Double, size: Int): Pair<Int, Int> {
            val lo = (a * size).toInt().coerceIn(0, max(size - GRID, 0))
            return lo to min(max((b * size).toInt(), lo + GRID), size)
        }
        val (l, r) = span(left, right, w)
        val (t, b) = span(top, bottom, h)
        return intArrayOf(l, t, r, b)
    }

    fun store() = listOf(left, top, right, bottom).joinToString(",")

    companion object {
        /** What [store] made; null for anything else. */
        fun restore(text: String?): Region? {
            val v = text?.split(',')?.map { it.toDoubleOrNull() ?: return null } ?: return null
            return if (v.size == 4 && v.all { it in 0.0..1.0 } && v[0] < v[2] && v[1] < v[3]) Region(v[0], v[1], v[2], v[3]) else null
        }

        fun of(x1: Double, y1: Double, x2: Double, y2: Double) = Region(
            min(x1, x2).coerceIn(0.0, 1.0), min(y1, y2).coerceIn(0.0, 1.0),
            max(x1, x2).coerceIn(0.0, 1.0), max(y1, y2).coerceIn(0.0, 1.0),
        )
    }
}
