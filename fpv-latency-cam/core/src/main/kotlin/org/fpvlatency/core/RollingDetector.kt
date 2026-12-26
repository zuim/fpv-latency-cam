package org.fpvlatency.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Which detector reads the display. */
enum class Method(val label: String) {
    AUTO("Automatic"), STEADY("Steady screen"), ROLLING("Black bar or flicker");

    /** The flashes, and whether the display was read as one with a rolling bar. */
    fun detect(source: RoiSeries, display: RoiSeries): Pair<List<Flash>, Boolean> {
        val rolling = this == ROLLING || this == AUTO && RollingDetector.flicker(source, display) > FLICKER
        return (if (rolling) RollingDetector.detect(source, display) else Detector.detect(source, display)) to rolling
    }

    private companion object {
        /** Steady screens measure up to 0.11, moving camera included; simulated bars start at 0.33. */
        const val FLICKER = 0.2
    }
}

/**
 * Finds the display's response on screens that are never lit as a whole: goggles with a black bar running down
 * the picture on every refresh, or a panel that strobes.
 *
 * There a cell goes dark and bright all the time with nothing happening, so comparing a frame with the ones just
 * before it says little. But a bar over an unchanged picture only repeats what it did before. So each frame is
 * compared, in colour, with the frames before the flash that look most like it, which are those with the bar in
 * the same place.
 *
 * The bar can only dim a cell towards black. A cell that takes on another hue, or gets clearly brighter than it ever was,
 * is new picture for certain. That is why a flash between two colours is the best test pattern for such screens.
 * Only when no cell does that, as when a white light goes out, does the picture as a whole decide, and that is
 * less exact.
 */
object RollingDetector {
    /** Frames before the flash that show the old picture: a third of a second at 480 fps, many bar positions. */
    private const val MEMORY = 160
    private const val MEMORY_MIN = 10

    /** How many flashes' old pictures are remembered together. */
    private const val NEIGHBOURS = 8

    /**
     * How bright a cell can get without being new, as a share of its brightest. More than 1, as some positions of the
     * bar are rare: when its rhythm nearly fits the camera's, it creeps, and the memory may never have seen a cell fully lit.
     */
    private const val BRIGHTER = 1.2

    /** The most similar frames whose range counts as explained; the bar falls between their positions. */
    private const val MATCHES = 4

    /** A cell counts towards finding similar frames by at most this, so that new picture does not steer the match. */
    private const val CAP = 25.0

    /** A cell is new when it leaves the explained range by this many times what it ever did before the flash... */
    private const val MARGIN = 1.35

    /** ...and by at least this many levels. */
    private const val FLOOR = 3.0

    private const val CELLS_NEW = 2
    private const val SHORT = 8

    /** New picture has to show again within this many frames; without a new hue, more often. */
    private const val AGAIN = 10
    private const val PATTERN_COUNT = 4

    fun detect(source: RoiSeries, display: RoiSeries): List<Flash> {
        val transitions = Detector.sourceTransitions(source)
        if (transitions.isEmpty()) return emptyList()
        val px = display.colors ?: display.cells
        val valid = valid(display)
        val windows = windows(transitions, valid)
        // The flashes next to this one started from the same picture and add bar positions.
        val memories = transitions.indices.map { k ->
            transitions.indices.filter { transitions[it].rising == transitions[k].rising }.sortedBy { abs(it - k) }.take(NEIGHBOURS)
                .flatMap { windows[it].asList() }.toIntArray()
        }

        val glare = listOf(true, false).associateWith { rising ->
            reflection(
                transitions.indices.filter { transitions[it].rising == rising && windows[it].size >= MEMORY_MIN && valid[transitions[it].first] }.map { k ->
                    val f = transitions[k].first
                    signedResidual(px, f, memories[k], null) to source.mean[f] - level(source, windows[k])
                },
                px[0].size,
            )
        }

        return transitions.mapIndexed { k, t ->
            val last = if (k + 1 < transitions.size) transitions[k + 1].first - 1 else display.size - 1
            val found = if (windows[k].size < MEMORY_MIN) null else respond(px, source, valid, t, last, windows[k], memories[k], glare[t.rising])
            Flash(t.rising, t.first, found, if (found == null) NoReading.NO_RESPONSE else null)
        }
    }

    /**
     * How much the display goes dark and bright by itself, before the source switches: the usual swing of a cell
     * within [SHORT] frames as a share of its brightness. Near 0 for a steady picture, 1 for cells that go fully
     * dark. The stretch is short so that a moving camera does not count, and still holds two refreshes at 60 Hz.
     */
    fun flicker(source: RoiSeries, display: RoiSeries): Double {
        val valid = valid(display)
        val windows = windows(Detector.sourceTransitions(source), valid).filter { it.size >= MEMORY_MIN }
        if (windows.size < 3) return 0.0
        val shares = ArrayList<Double>()
        for (window in windows) for (at in window.size downTo SHORT step SHORT) for (i in 0 until CELLS) {
            var low = Double.MAX_VALUE
            var high = 0.0
            for (k in at - SHORT until at) {
                low = min(low, display.cells[window[k]][i])
                high = max(high, display.cells[window[k]][i])
            }
            if (high > 12) shares += (high - low) / high
        }
        return if (shares.isEmpty()) 0.0 else median(shares.toDoubleArray())
    }

    private fun valid(display: RoiSeries) = BooleanArray(display.size) { display.lost?.get(it) != true }

    /**
     * The old picture before each flash. The display's last answer is not known yet, so only the later half of the
     * time since the source's previous change is sure to show it.
     */
    private fun windows(transitions: List<Detector.Transition>, valid: BooleanArray) = transitions.mapIndexed { k, t ->
        val start = if (k == 0) 0 else (transitions[k - 1].first + t.first) / 2
        (max(start, t.first - MEMORY) until t.first).filter { valid[it] }.toIntArray()
    }

    private fun level(source: RoiSeries, frames: IntArray) = median(DoubleArray(frames.size) { source.mean[frames[it]] })

    private fun respond(
        px: Array<DoubleArray>, source: RoiSeries, valid: BooleanArray, t: Detector.Transition, last: Int,
        window: IntArray, mem: IntArray, glare: DoubleArray?,
    ): Int? {
        val depth = px[0].size / CELLS
        val shades = Array(CELLS) { Shade(px, mem, it, depth) }
        val base = level(source, window)
        fun shine(f: Int) = glare?.let { g -> DoubleArray(g.size) { g[it] * (source.mean[f] - base) } }

        // How far each cell strays when nothing is new, by both measures.
        val hueLimit = DoubleArray(CELLS) { i -> max(mem.maxOf { shades[i].distance(px[it], null) } * MARGIN, FLOOR) }
        val newHue = BooleanArray(last - t.first + 1)
        for (f in t.first + 1..last) if (valid[f]) {
            val light = shine(f)
            newHue[f - t.first] = (0 until CELLS).count { shades[it].distance(px[f], light) > hueLimit[it] } >= CELLS_NEW
        }
        val sure = firstLasting(newHue, 1)
        if (sure > 0) return t.first + sure

        // Hue and brightness say nothing, as for a light that goes out: the pattern alone has to decide.
        val limit = DoubleArray(CELLS)
        for (f in window) {
            val d = distance(signedResidual(px, f, mem, null), depth)
            for (i in 0 until CELLS) limit[i] = max(limit[i], d[i])
        }
        for (i in 0 until CELLS) limit[i] = max(limit[i] * MARGIN, FLOOR)
        fun newPattern(i: Int): Boolean {
            if (!valid[t.first + i]) return false
            val d = distance(signedResidual(px, t.first + i, mem, shine(t.first + i)), depth)
            return (0 until CELLS).count { d[it] > limit[it] } >= CELLS_NEW
        }
        val pattern = BooleanArray(newHue.size)
        for (i in 1 until pattern.size) pattern[i] = newPattern(i)
        val found = firstLasting(pattern, PATTERN_COUNT)
        return if (found > 0) t.first + found else null
    }

    /** First frame from 1 on that is true and is followed by enough others; 0 when there is none. */
    private fun firstLasting(fresh: BooleanArray, count: Int): Int {
        for (i in 1 until fresh.size) {
            if (fresh[i] && (i + 1..min(i + AGAIN, fresh.size - 1)).count { fresh[it] } >= count) return i
        }
        return 0
    }

    /** What the bar can do to one cell of the old picture: anything between black and a little more than its brightest colour. */
    private class Shade(px: Array<DoubleArray>, mem: IntArray, private val cell: Int, private val depth: Int) {
        private val dark = DoubleArray(depth)
        private val span = DoubleArray(depth)
        private val length: Double

        /** Where on the line from the darkest to the brightest colour black is; below 0 when the cell was never quite dark. */
        private val black: Double

        init {
            val order = mem.sortedBy { f -> (0 until depth).sumOf { px[f][cell * depth + it] } }
            val n = max(order.size / 20, 1)
            for (c in 0 until depth) {
                dark[c] = order.take(n).sumOf { px[it][cell * depth + c] } / n
                span[c] = order.takeLast(n).sumOf { px[it][cell * depth + c] } / n - dark[c]
            }
            length = span.sumOf { it * it }
            black = if (length < 1) 0.0 else min(-(0 until depth).sumOf { dark[it] * span[it] } / length, 0.0)
        }

        fun distance(frame: DoubleArray, shine: DoubleArray?): Double {
            var along = 0.0
            for (c in 0 until depth) along += (at(frame, shine, c) - dark[c]) * span[c]
            val share = if (length < 1) 0.5 else (along / length).coerceIn(black, BRIGHTER)
            var sum = 0.0
            for (c in 0 until depth) {
                val d = at(frame, shine, c) - dark[c] - share * span[c]
                sum += d * d
            }
            return sqrt(sum)
        }

        private fun at(frame: DoubleArray, shine: DoubleArray?, c: Int) = frame[cell * depth + c] - (shine?.get(cell * depth + c) ?: 0.0)
    }

    /** What the frames of [mem] most like [frame] leave unexplained, per cell and channel, with its sign. */
    private fun signedResidual(px: Array<DoubleArray>, frame: Int, mem: IntArray, shine: DoubleArray?): DoubleArray {
        val now = if (shine == null) px[frame] else DoubleArray(shine.size) { px[frame][it] - shine[it] }
        val best = IntArray(MATCHES) { -1 }
        val score = DoubleArray(MATCHES) { Double.MAX_VALUE }
        for (m in mem) {
            if (m == frame) continue
            val old = px[m]
            var sum = 0.0
            for (i in now.indices) {
                sum += min(abs(now[i] - old[i]), CAP)
                if (sum >= score[MATCHES - 1]) break
            }
            if (sum >= score[MATCHES - 1]) continue
            var at = MATCHES - 1
            while (at > 0 && score[at - 1] > sum) {
                score[at] = score[at - 1]
                best[at] = best[at - 1]
                at--
            }
            score[at] = sum
            best[at] = m
        }
        return DoubleArray(now.size) { i ->
            var lo = Double.MAX_VALUE
            var hi = -Double.MAX_VALUE
            for (m in best) if (m >= 0) {
                lo = min(lo, px[m][i])
                hi = max(hi, px[m][i])
            }
            if (now[i] > hi) now[i] - hi else if (now[i] < lo) now[i] - lo else 0.0
        }
    }

    private fun distance(residual: DoubleArray, depth: Int) = DoubleArray(CELLS) { i ->
        var sum = 0.0
        for (c in 0 until depth) sum += residual[i * depth + c] * residual[i * depth + c]
        sqrt(sum)
    }

    /**
     * How much of the source's light each cell mirrors, from the frames in which the source switches: the display
     * cannot have answered yet. Null when it is no more than noise.
     */
    private fun reflection(rows: List<Pair<DoubleArray, Double>>, width: Int): DoubleArray? {
        val power = rows.sumOf { it.second * it.second }
        if (rows.size < 3 || power <= 0) return null
        val share = DoubleArray(width) { i -> median(DoubleArray(rows.size) { rows[it].first[i] / rows[it].second }) }
        return share.takeIf { s -> s.any { it != 0.0 } }
    }
}
