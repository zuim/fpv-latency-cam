package org.fpvlatency.core

import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.roundToInt

/** One plane of a decoded picture. [offset] is 1 for 10-bit planes, to read the high byte of each sample. */
class Plane(val data: ByteBuffer, val rowStride: Int, val pixelStride: Int, val offset: Int = 0)

enum class YuvMatrix(val kr: Double, val kb: Double) { BT601(0.299, 0.114), BT709(0.2126, 0.0722), BT2020(0.2627, 0.0593) }

/** How to turn YUV into RGB. */
class YuvColor(matrix: YuvMatrix, private val fullRange: Boolean) {
    private val rv = 2 * (1 - matrix.kr)
    private val bu = 2 * (1 - matrix.kb)
    private val gu = bu * matrix.kb / (1 - matrix.kr - matrix.kb)
    private val gv = rv * matrix.kr / (1 - matrix.kr - matrix.kb)

    /** Writes blue, green, red (0..255) of one colour, or of an average of colours, into [out]. */
    fun bgr(y: Double, u: Double, v: Double, out: DoubleArray) {
        val l = if (fullRange) y else (y - 16) * 255 / 219
        val s = if (fullRange) 1.0 else 255.0 / 224
        val cb = (u - 128) * s
        val cr = (v - 128) * s
        out[0] = (l + bu * cb).coerceIn(0.0, 255.0)
        out[1] = (l - gu * cb - gv * cr).coerceIn(0.0, 255.0)
        out[2] = (l + rv * cr).coerceIn(0.0, 255.0)
    }
}

/**
 * Reads one region of 4:2:0 frames into what the detector needs. Each of the 8 x 8 cells is averaged in YUV
 * and then converted, which is the same as averaging RGB except where single pixels clip, and far cheaper.
 *
 * Different frames may be read on different threads at the same time.
 */
class RegionReader(private val box: IntArray, frames: Int) {
    private val mean = DoubleArray(frames)
    private val bgr = Array(frames) { DoubleArray(3) }
    private val cells = Array(frames) { DoubleArray(CELLS) }
    private val colors = Array(frames) { DoubleArray(CELLS * 3) }
    private val lost = BooleanArray(frames) { true }
    private val w = box[2] - box[0]
    private val h = box[3] - box[1]
    /** Working memory of one thread. */
    private class Scratch {
        val rgb = DoubleArray(3)
        var row = ByteArray(0)
        val sums = IntArray(GRID)
    }
    private val scratch = object : ThreadLocal<Scratch>() {
        override fun initialValue() = Scratch()
    }

    fun read(frame: Int, y: Plane, u: Plane, v: Plane, color: YuvColor) {
        val own = scratch.get()!!
        val rgb = own.rgb
        val luma = cellMeans(own, y, box[0], box[1], w, h)
        val cw = max(w / 2, 1)
        val ch = max(h / 2, 1)
        val cb = cellMeans(own, u, box[0] / 2, box[1] / 2, cw, ch)
        val cr = cellMeans(own, v, box[0] / 2, box[1] / 2, cw, ch)
        val total = DoubleArray(3)
        var weight = 0.0
        for (i in 0 until CELLS) {
            color.bgr(luma[i], cb[i], cr[i], rgb)
            val area = (span(i % GRID, w) * span(i / GRID, h)).toDouble()
            for (c in 0 until 3) total[c] += rgb[c] * area
            weight += area
            // Whole numbers, as in the thumbnails the detector's constants were chosen on.
            val whole = colors[frame]
            for (c in 0 until 3) whole[i * 3 + c] = rgb[c].roundToInt().toDouble()
            cells[frame][i] = RoiSeries.gray(whole[i * 3], whole[i * 3 + 1], whole[i * 3 + 2])
        }
        for (c in 0 until 3) bgr[frame][c] = total[c] / weight
        mean[frame] = RoiSeries.gray(bgr[frame][0], bgr[frame][1], bgr[frame][2])
        lost[frame] = false
    }

    fun series() = RoiSeries(mean, bgr, cells, lost, colors)

    private fun span(i: Int, size: Int) = (i + 1) * size / GRID - i * size / GRID

    private fun cellMeans(own: Scratch, p: Plane, x0: Int, y0: Int, w: Int, h: Int): DoubleArray {
        val out = DoubleArray(CELLS)
        val step = p.pixelStride
        val bytes = (w - 1) * step + 1
        if (own.row.size < bytes) own.row = ByteArray(bytes)
        val row = own.row
        val sums = own.sums
        val buffer = p.data.duplicate()
        for (r in 0 until GRID) {
            val from = r * h / GRID
            val to = max((r + 1) * h / GRID, from + 1)
            sums.fill(0)
            for (y in from until to) {
                buffer.position((y0 + y) * p.rowStride + x0 * step + p.offset)
                buffer.get(row, 0, bytes)
                for (c in 0 until GRID) {
                    val left = c * w / GRID
                    val right = max((c + 1) * w / GRID, left + 1)
                    var sum = 0
                    if (step == 1) {
                        for (i in left until right) sum += row[i].toInt() and 255
                    } else {
                        var i = left * step
                        val end = right * step
                        while (i < end) {
                            sum += row[i].toInt() and 255
                            i += step
                        }
                    }
                    sums[c] += sum
                }
            }
            for (c in 0 until GRID) {
                val left = c * w / GRID
                out[r * GRID + c] = sums[c] / ((to - from) * (max((c + 1) * w / GRID, left + 1) - left)).toDouble()
            }
        }
        return out
    }
}
