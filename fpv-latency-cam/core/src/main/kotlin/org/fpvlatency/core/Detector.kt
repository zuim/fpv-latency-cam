package org.fpvlatency.core

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/*
 * Kotlin port of detector "v1" from Joshua Bardwell's fpv-latency-tool (core/detect_v1.py, MIT,
 * https://github.com/joshuabardwell/fpv-latency-tool). Same rules, same constants: DetectorParityTest
 * checks that both report the same frames on his whole reference library. The reasoning behind each
 * constant is in the original file; change nothing here without re-running that test.
 *
 * In short: every transition of the source is found from its own trace, then the display is watched
 * until the source's next transition for the first frame that moved by more than its measured noise,
 * the source's reflection and its own ongoing movement explain. A change that is a band (part of the
 * region, as a display refresh sweep makes) wins over a faint overall lift before it.
 */

const val GRID = 8
const val CELLS = GRID * GRID

/**
 * One region over the analysed frames. [bgr] is the mean colour, [cells] the gray 8 x 8 thumbnail and [colors]
 * the same thumbnail in colour (blue, green, red of each cell in turn).
 */
class RoiSeries(
    val mean: DoubleArray,
    val bgr: Array<DoubleArray>,
    val cells: Array<DoubleArray>,
    val lost: BooleanArray? = null,
    val colors: Array<DoubleArray>? = null,
) {
    val size get() = mean.size

    companion object {
        /** Gray of one 8-bit colour, with the weights OpenCV uses. */
        fun gray(b: Double, g: Double, r: Double) = 0.114 * b + 0.587 * g + 0.299 * r
    }
}

enum class NoReading { NO_RESPONSE, AFTER_LOST_FRAME }

/** One source transition. [display] is null when there is no confident reading. */
data class Flash(
    val rising: Boolean, val source: Int, val display: Int?, val why: NoReading? = null,
    /** Where half of each change is reached, between two frames; see [ColorChange]. */
    val sourceHalf: Double? = null, val displayHalf: Double? = null,
)

object Detector {
    const val VERSION = "v1"

    private const val SOURCE_RISE_FRACTION = 0.5
    private const val SOURCE_FALL_FRACTION = 0.3
    private const val SOURCE_MIN_RANGE_SIGMAS = 10.0
    private const val SOURCE_ONSET_SIGMAS = 6.0
    private const val SOURCE_REFERENCE_FRAMES = 6
    private const val SOURCE_NOISE_WINDOW = 9
    private const val SOURCE_NOISE_GAP = 3
    private const val NOISE_CLIP_SIGMAS = 3.0
    private const val NOISE_CLIP_ROUNDS = 3
    private const val MEAN_NOISE_FLOOR = 0.05
    private const val CELL_NOISE_FLOOR = 0.5
    private const val REFERENCE_MIN_FRAMES = 3
    private const val REFERENCE_MAX_FRAMES = 6
    private const val MEAN_SIGMAS = 4.5
    private const val MEAN_STRONG_SIGMAS = 8.0
    private const val MEAN_FLOOR = 1.0
    private const val CELL_SIGMAS = 5.0
    private const val CELL_FRACTION = 0.25
    private const val ALREADY_MOVING_FACTOR = 2.0
    private const val BAND_CONTRAST = 0.5
    private const val CELL_MOVING_FACTOR = 2.0
    private const val BAND_CELLS = 2
    private const val BAND_OVER_LIFT = 1.0

    internal class Transition(val rising: Boolean, val first: Int, val settled: Int)

    fun detect(source: RoiSeries, display: RoiSeries): List<Flash> {
        val transitions = sourceTransitions(source)
        if (transitions.isEmpty()) return emptyList()
        val view = Display(display, transitions)
        return transitions.mapIndexed { k, t ->
            val last = if (k + 1 < transitions.size) transitions[k + 1].first - 1 else source.size - 1
            respond(view, t, last)
        }
    }

    internal fun sourceTransitions(source: RoiSeries): List<Transition> {
        val measured = (0 until source.size).filter { source.lost?.get(it) != true }.toIntArray()
        if (measured.size < 2 * SOURCE_REFERENCE_FRAMES) return emptyList()
        val x = DoubleArray(measured.size) { source.mean[measured[it]] }
        val smooth = DoubleArray(x.size) {
            median(doubleArrayOf(x[max(it - 1, 0)], x[it], x[min(it + 1, x.size - 1)]))
        }
        val dark = percentile(smooth, 1.0)
        val bright = percentile(smooth, 99.0)
        val span = bright - dark
        if (span < SOURCE_MIN_RANGE_SIGMAS * noise(DoubleArray(x.size - 1) { x[it + 1] - x[it] }, MEAN_NOISE_FLOOR)) {
            return emptyList()
        }

        val up = dark + SOURCE_RISE_FRACTION * span
        val down = dark + SOURCE_FALL_FRACTION * span
        var high = smooth[0] >= (up + down) / 2
        val crossings = ArrayList<Pair<Boolean, Int>>()
        for (i in x.indices) {
            if (!high && x[i] >= up) {
                high = true
                crossings += true to i
            } else if (high && x[i] <= down) {
                high = false
                crossings += false to i
            }
        }

        fun sigma(rising: Boolean): Double {
            val diffs = ArrayList<Double>()
            for ((r, i) in crossings) {
                if (r != rising) continue
                val from = max(0, i - SOURCE_NOISE_GAP - SOURCE_NOISE_WINDOW + 1)
                for (f in max(1, from + 1)..(i - SOURCE_NOISE_GAP)) diffs += x[f] - x[f - 1]
            }
            return noise(if (diffs.isEmpty()) DoubleArray(1) else diffs.toDoubleArray(), MEAN_NOISE_FLOOR)
        }
        val sigmaRising = sigma(true)
        val sigmaFalling = sigma(false)
        val step = SOURCE_ONSET_SIGMAS * max(sigmaRising, sigmaFalling)

        val out = ArrayList<Transition>()
        for ((rising, crossing) in crossings) {
            val sign = if (rising) 1.0 else -1.0
            val threshold = SOURCE_ONSET_SIGMAS * (if (rising) sigmaRising else sigmaFalling)
            var first = crossing
            while (first - 1 >= SOURCE_REFERENCE_FRAMES) {
                val before = median(x.copyOfRange(first - 1 - SOURCE_REFERENCE_FRAMES, first - 1))
                if (sign * (x[first - 1] - before) <= threshold) break
                first--
            }
            // A lost frame hides where the change began.
            if (first >= 1 && measured[first] - measured[first - 1] != 1) continue
            var settled = first
            while (settled + 1 < x.size && sign * (x[settled + 1] - x[settled]) > step) settled++
            out += Transition(rising, measured[first], measured[settled])
        }
        return out
    }

    private class Change(val sigmas: Double, val picture: Boolean, val band: Boolean, val size: Double)

    /** What one polarity of the source needs to know about the display: noise and reflection. */
    private class Levels(
        val sigmaMean: DoubleArray, val sigmaCell: DoubleArray,
        val glareMeanLow: DoubleArray, val glareMeanHigh: DoubleArray,
        val glareCellLow: DoubleArray, val glareCellHigh: DoubleArray,
    ) {
        val meanLimit = DoubleArray(sigmaMean.size) { max(MEAN_SIGMAS * sigmaMean[it], MEAN_FLOOR) }
    }

    private class Display(series: RoiSeries, transitions: List<Transition>) {
        val bgr = series.bgr
        val cells = series.cells
        val valid = BooleanArray(series.size) { series.lost?.get(it) != true }
        private val rising = levels(transitions, true)
        private val falling = levels(transitions, false)

        fun levels(isRising: Boolean) = if (isRising) rising else falling

        private fun levels(transitions: List<Transition>, isRising: Boolean): Levels {
            val pairs = ArrayList<Int>() // frames f whose difference to f - 1 is pooled
            val firsts = ArrayList<Int>()
            transitions.forEachIndexed { k, t ->
                if (t.rising == isRising) {
                    val from = if (k > 0) transitions[k - 1].first else 0
                    for (f in max(1, from + 1)..(t.first - 1)) if (valid[f] && valid[f - 1]) pairs += f
                    firsts += t.first
                }
            }
            val glareAt = firsts.mapNotNull { f ->
                val before = measuredBefore(f, REFERENCE_MIN_FRAMES)
                if (valid[f] && before.size == REFERENCE_MIN_FRAMES) f to before else null
            }
            fun sigma(s: Array<DoubleArray>, c: Int, floor: Double) =
                noise(if (pairs.isEmpty()) DoubleArray(1) else DoubleArray(pairs.size) { s[pairs[it]][c] - s[pairs[it] - 1][c] }, floor)

            fun glare(s: Array<DoubleArray>, width: Int): Pair<DoubleArray, DoubleArray> {
                val low = DoubleArray(width)
                val high = DoubleArray(width)
                if (glareAt.isNotEmpty()) for (c in 0 until width) {
                    val moved = DoubleArray(glareAt.size) {
                        val (f, before) = glareAt[it]
                        s[f][c] - medianAt(s, before, c)
                    }
                    low[c] = min(percentile(moved, 10.0), 0.0)
                    high[c] = max(percentile(moved, 90.0), 0.0)
                }
                return low to high
            }
            val (ml, mh) = glare(bgr, 3)
            val (cl, ch) = glare(cells, CELLS)
            return Levels(
                DoubleArray(3) { sigma(bgr, it, MEAN_NOISE_FLOOR) },
                DoubleArray(CELLS) { sigma(cells, it, CELL_NOISE_FLOOR) }, ml, mh, cl, ch,
            )
        }

        /** Up to [count] measured frames before [frame], newest first, none earlier than [stop]. */
        fun measuredBefore(frame: Int, count: Int, stop: Int = 0): IntArray {
            val found = IntArray(count)
            var n = 0
            var f = frame - 1
            while (f >= stop && n < count) {
                if (valid[f]) found[n++] = f
                f--
            }
            return found.copyOf(n)
        }

        /** The frames to compare [frame] with, and whether the source's reflection may differ between them. */
        fun reference(frame: Int, l: Levels, settled: Int): Pair<IntArray?, Boolean> {
            val since = measuredBefore(frame, REFERENCE_MAX_FRAMES, settled)
            val glare = since.size < REFERENCE_MIN_FRAMES
            val pool = if (glare) measuredBefore(frame, REFERENCE_MAX_FRAMES) else since
            if (pool.size < REFERENCE_MIN_FRAMES) return null to glare
            var n = REFERENCE_MIN_FRAMES
            while (n < pool.size) {
                val frames = pool.copyOf(n)
                if ((0 until 3).any { abs(bgr[pool[n]][it] - medianAt(bgr, frames, it)) > l.meanLimit[it] }) break
                n++
            }
            return pool.copyOf(n) to glare
        }

        /** How far the region's mean colour was already moving when the source switched. */
        fun alreadyMoving(first: Int, l: Levels): DoubleArray {
            val ending = measuredBefore(first + 1, REFERENCE_MIN_FRAMES)
            if (ending.size < REFERENCE_MIN_FRAMES) return DoubleArray(3)
            return DoubleArray(3) { c ->
                val spread = ending.maxOf { bgr[it][c] } - ending.minOf { bgr[it][c] }
                max(spread - (l.glareMeanHigh[c] - l.glareMeanLow[c]) - l.meanLimit[c], 0.0)
            }
        }

        fun change(frame: Int, frames: IntArray, l: Levels, glare: Boolean, moving: DoubleArray): Change {
            var sigmas = 0.0
            for (c in 0 until 3) {
                var moved = bgr[frame][c] - medianAt(bgr, frames, c)
                if (glare) moved -= moved.coerceIn(l.glareMeanLow[c], l.glareMeanHigh[c])
                moved = abs(moved)
                if (moved >= max(MEAN_FLOOR, ALREADY_MOVING_FACTOR * moving[c])) sigmas = max(sigmas, moved / l.sigmaMean[c])
            }

            val before = DoubleArray(CELLS) { medianAt(cells, frames, it) }
            val delta = DoubleArray(CELLS) { cells[frame][it] - before[it] }
            val common = median(delta.copyOf())
            val recent = measuredBefore(frame, REFERENCE_MAX_FRAMES)
            var outside = 0
            var inBand = 0
            for (i in 0 until CELLS) {
                var apart = delta[i] - common
                val noise = CELL_SIGMAS * l.sigmaCell[i]

                var low = Double.POSITIVE_INFINITY
                var high = Double.NEGATIVE_INFINITY
                for (dr in -1..1) for (dc in -1..1) {
                    val v = before[(i / GRID + dr).coerceIn(0, GRID - 1) * GRID + (i % GRID + dc).coerceIn(0, GRID - 1)]
                    low = min(low, v)
                    high = max(high, v)
                }
                low -= before[i]
                high -= before[i]
                if (glare) {
                    low += l.glareCellLow[i]
                    high += l.glareCellHigh[i]
                }
                if (max(max(apart - high, low - apart), 0.0) > noise) outside++

                if (glare) apart -= apart.coerceIn(l.glareCellLow[i], l.glareCellHigh[i])
                val covered = recent.maxOf { cells[it][i] } - recent.minOf { cells[it][i] }
                if (abs(apart) - CELL_MOVING_FACTOR * covered > max(noise, BAND_CONTRAST * abs(common))) inBand++
            }
            val picture = outside >= CELL_FRACTION * CELLS && moving.none { it > 0.0 }
            return Change(sigmas, picture, inBand >= BAND_CELLS, abs(delta.sum() / CELLS))
        }
    }

    private fun respond(view: Display, t: Transition, last: Int): Flash {
        val l = view.levels(t.rising)
        val moving = view.alreadyMoving(t.first, l)
        var lift = -1
        var liftSize = 0.0
        for (frame in t.first + 1..last) {
            if (!view.valid[frame]) continue
            val (frames, glare) = view.reference(frame, l, t.settled)
            if (frames == null) continue
            val seen = view.change(frame, frames, l, glare, moving)
            if (seen.sigmas < MEAN_SIGMAS && !seen.picture) continue
            if (seen.sigmas < MEAN_STRONG_SIGMAS && !seen.picture) {
                // A faint change has to be there in the next frame as well.
                val following = (frame + 1..last).firstOrNull { view.valid[it] } ?: continue
                val after = view.change(following, frames, l, glare, moving)
                if (after.sigmas < MEAN_SIGMAS && !after.picture) continue
            }
            if (lift >= 0 && !(seen.band && seen.size > BAND_OVER_LIFT * liftSize)) continue
            if (!view.valid[frame - 1]) return Flash(t.rising, t.first, null, NoReading.AFTER_LOST_FRAME)
            if (seen.band) return Flash(t.rising, t.first, frame)
            lift = frame
            liftSize = seen.size
        }
        return if (lift >= 0) Flash(t.rising, t.first, lift) else Flash(t.rising, t.first, null, NoReading.NO_RESPONSE)
    }

    /** Noise of one frame from frame-to-frame differences: RMS after dropping outliers. */
    private fun noise(diffs: DoubleArray, floor: Double): Double {
        val scale = sqrt(2.0)
        var sigma = max(1.4826 * median(DoubleArray(diffs.size) { abs(diffs[it]) }) / scale, floor)
        repeat(NOISE_CLIP_ROUNDS) {
            val limit = NOISE_CLIP_SIGMAS * scale * sigma
            var sum = 0.0
            var n = 0
            for (d in diffs) if (abs(d) <= limit) {
                sum += d * d
                n++
            }
            sigma = max(sqrt(sum / max(n, 1)) / scale, floor)
        }
        return sigma
    }

    private fun medianAt(s: Array<DoubleArray>, frames: IntArray, c: Int) = median(DoubleArray(frames.size) { s[frames[it]][c] })
}

/** Median; sorts [v] in place. */
internal fun median(v: DoubleArray): Double {
    v.sort()
    val m = v.size / 2
    return if (v.size % 2 == 1) v[m] else (v[m - 1] + v[m]) / 2
}

/** Linear-interpolated percentile, as numpy computes it. */
internal fun percentile(v: DoubleArray, p: Double): Double {
    val s = v.sortedArray()
    val at = p / 100 * (s.size - 1)
    val i = floor(at).toInt().coerceIn(0, s.size - 1)
    val j = min(i + 1, s.size - 1)
    return s[i] + (s[j] - s[i]) * (at - i)
}
