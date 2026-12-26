package org.fpvlatency.core

import java.util.Random
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * A goggle screen that is lit only in part at any moment: a black bar runs from top to bottom with every
 * refresh, and new pictures appear behind it. Filmed at [fps], with what the camera must see worked out from
 * the same model.
 */
class RollingBar(
    val hz: Double, private val duty: Double, private val color: Boolean, private val wide: Boolean = true,
    private val seed: Long = 1, private val noise: Double = 2.0, private val fps: Double = 240.0,
    /** Shortest and longest time between flips, in seconds. */
    private val phases: ClosedFloatingPointRange<Double> = 0.45..0.57,
) {
    val frames = (fps * 12.5).toInt()
    class Truth(val rising: Boolean, val source: Int, val display: IntRange)

    val truth = ArrayList<Truth>()
    val source: RoiSeries
    val display: RoiSeries

    init {
        val r = Random(seed)
        // Bright and dark phases of the source, in seconds.
        val flips = ArrayList<Double>()
        var t = 0.5
        while (t < frames / fps - 0.6) {
            flips += t
            t += phases.start + r.nextDouble() * (phases.endInclusive - phases.start)
        }
        val refresh = 1 / hz
        // When each flip reaches the goggles: some delay, then the next refresh of the panel.
        val shown = flips.map { f -> ceil((f + 0.012 + r.nextDouble() * 0.02) * hz) / hz }

        fun row(i: Int) = (i / GRID).toDouble() / GRID
        val part = BooleanArray(CELLS) { wide || (it % GRID in 2..4 && it / GRID in 2..5) }
        val scene = Array(CELLS) { doubleArrayOf(35.0 + r.nextInt(50), 40.0 + r.nextInt(50), 35.0 + r.nextInt(50)) }
        // Blue and yellow of a flashing screen, or a white light on and off.
        val off = if (color) doubleArrayOf(150.0, 40.0, 20.0) else doubleArrayOf(0.0, 0.0, 0.0)
        val on = if (color) doubleArrayOf(20.0, 140.0, 150.0) else doubleArrayOf(110.0, 110.0, 110.0)

        fun level(times: List<Double>, a: Double, b: Double): Double { // share of a..b in the "on" state
            var sum = 0.0
            val steps = 40
            for (s in 0 until steps) if (times.count { it <= a + (s + 0.5) * (b - a) / steps } % 2 == 1) sum++
            return sum / steps
        }
        val cells = Array(frames) { DoubleArray(CELLS) }
        val colors = Array(frames) { DoubleArray(CELLS * 3) }
        val bgr = Array(frames) { DoubleArray(3) }
        val mean = DoubleArray(frames)
        val fresh = Array(shown.size) { DoubleArray(frames) } // how much new light of flip k a frame holds
        for (f in 0 until frames) {
            val a = f / fps
            val steps = 24
            val px = Array(CELLS) { DoubleArray(3) }
            for (s in 0 until steps) {
                val now = a + (s + 0.5) / steps / fps
                for (line in 0 until GRID) {
                    val own = now - row(line * GRID) * refresh // this row's own clock
                    val phase = (own * hz) - floor(own * hz)
                    if (phase > duty) continue
                    val k = shown.count { it <= own + 1e-9 }
                    if (k > 0 && own - shown[k - 1] < 2 * refresh && (0 until GRID).any { part[line * GRID + it] }) fresh[k - 1][f] += 1.0 / steps / GRID
                    for (c in 0 until GRID) {
                        val i = line * GRID + c
                        val add = if (part[i]) (if (k % 2 == 1) on else off) else NONE
                        for (ch in 0 until 3) px[i][ch] += (scene[i][ch] + add[ch]) / steps
                    }
                }
            }
            val common = r.nextGaussian() * 0.4
            for (i in 0 until CELLS) {
                val v = DoubleArray(3) { floor((px[i][it] + 6 + common + r.nextGaussian() * noise).coerceIn(0.0, 255.0) + 0.5) }
                cells[f][i] = RoiSeries.gray(v[0], v[1], v[2])
                for (ch in 0 until 3) bgr[f][ch] += v[ch] / CELLS
                for (ch in 0 until 3) colors[f][i * 3 + ch] = v[ch]
            }
            mean[f] = RoiSeries.gray(bgr[f][0], bgr[f][1], bgr[f][2])
        }
        display = RoiSeries(mean, bgr, cells, null, colors)

        val low = if (color) 60.0 else 5.0
        val s = DoubleArray(frames) { low + 150 * level(flips, it / fps, (it + 1) / fps) + r.nextGaussian() * 0.15 }
        source = RoiSeries(s, Array(frames) { f -> DoubleArray(3) { s[f] } }, Array(frames) { f -> DoubleArray(CELLS) { s[f] } })
        for (k in flips.indices) {
            val src = floor(flips[k] * fps).toInt()
            val first = fresh[k].indexOfFirst { it > 0 }
            // The first new light may be a sliver of one row; the frame after it, or the first real strip, also counts.
            val clear = fresh[k].indexOfFirst { it > 0.04 }
            truth += Truth(k % 2 == 0, src, first..max(first + 1, clear))
        }
    }

    /** Right, wrong and missing readings of one direction. */
    fun score(found: List<Flash>, rising: Boolean): Triple<Int, Int, Int> {
        var right = 0
        var wrong = 0
        var none = 0
        for (t in truth.filter { it.rising == rising }) {
            val f = found.filter { it.rising == rising }.minByOrNull { abs(it.source - t.source) }?.takeIf { abs(it.source - t.source) <= 2 }
            when {
                f?.display == null -> none++
                f.display in t.display -> right++
                else -> wrong++
            }
        }
        return Triple(right, wrong, none)
    }

    private companion object { val NONE = DoubleArray(3) }
}
