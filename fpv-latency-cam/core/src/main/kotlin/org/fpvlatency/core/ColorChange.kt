package org.fpvlatency.core

import kotlin.math.max
import kotlin.math.min

/**
 * Follows each change of the display from its old to its new colour, both taken from the clip itself, so it works with
 * any two colours.
 *
 * The detectors report the first trace of anything. On real goggles that is too early: they mirror one or two percent of
 * the source's light at once, and a camera adjusting its exposure can shift the picture before the flash arrives. So the
 * display's answer only starts where [START] of the way is done and never undone. LCD goggles then take many more
 * milliseconds to get to the new colour, which is why the moment they are there ([FULL]) is kept as well.
 *
 * Not for a screen with a black bar, whose brightness never settles.
 */
object ColorChange {
    /** Frames before the flash that show the old picture. */
    private const val BEFORE = 8

    /** Share of the change that counts as its start: above any mirrored light, far below what one new video frame brings. */
    private const val START = 0.05

    /** Share that counts as the full change. The last few percent creep in slowly and drown in noise. */
    private const val FULL = 0.95

    /** Changes smaller than this many levels are too close to noise. */
    private const val MIN_CHANGE = 6.0

    fun add(flashes: List<Flash>, source: RoiSeries, display: RoiSeries): List<Flash> = flashes.mapIndexed { k, f ->
        if (f.display == null || f.source < BEFORE) return@mapIndexed f
        // Where the next change comes, or would come at the usual pace after the last one.
        val pace = if (k > 0) f.source - flashes[k - 1].source else source.size
        val next = min(flashes.getOrNull(k + 1)?.source ?: (f.source + pace), source.size)
        val s = crossing(source, f.source, max(f.source - 3, 1), next)
        val d = crossing(display, f.source, f.source, next)
        if (s == null || d == null || d.half < s.half) f else f.copy(display = d.start, full = d.full)
    }

    /** The first frame that shows the change, the first one more than half way, and the one from which it is complete. */
    private class Way(val start: Int, val half: Int, val full: Int?)

    /** The change that begins at [flash], looked for from [from] on. */
    private fun crossing(series: RoiSeries, flash: Int, from: Int, next: Int): Way? {
        fun mean(frames: IntRange): DoubleArray? {
            val good = frames.filter { series.lost?.get(it) != true }
            if (good.isEmpty()) return null
            return DoubleArray(3) { c -> good.sumOf { series.bgr[it][c] } / good.size }
        }
        val old = mean(flash - BEFORE..max(flash - 3, flash - BEFORE)) ?: return null
        val new = mean(flash + (next - flash) * 2 / 3 until next) ?: return null
        val way = DoubleArray(3) { new[it] - old[it] }
        val length = way.sumOf { it * it }
        if (length < MIN_CHANGE * MIN_CHANGE) return null
        val frames = (from - 1 until next).filter { series.lost?.get(it) != true }
        val share = DoubleArray(frames.size) { i -> (0 until 3).sumOf { (series.bgr[frames[i]][it] - old[it]) * way[it] } / length }
        for (i in 1 until share.size - 2) if (share[i - 1] < 0.5 && (i..i + 2).all { share[it] >= 0.5 }) {
            // Back from the middle of the change, so that nothing that came and went before it counts.
            var start = i
            while (start > 1 && share[start - 1] >= START) start--
            val full = (i until share.size - 2).firstOrNull { k -> (k..k + 2).all { share[it] >= FULL } }
            return Way(frames[start], frames[i], full?.let { frames[it] })
        }
        return null
    }
}

/**
 * Whether the boxes were put on the wrong screens. Then the "display" seems to answer just before the source's next
 * change, while reading the two the other way round ([other]) gives a much shorter latency.
 */
fun looksSwapped(found: List<Flash>, other: List<Flash>): Boolean {
    fun frames(flashes: List<Flash>) = flashes.mapNotNull { f -> f.display?.let { (it - f.source).toDouble() } }.toDoubleArray()
    val a = frames(found)
    val b = frames(other)
    return b.size >= 3 && b.size >= a.size / 2 && a.isNotEmpty() && median(b) * 3 < median(a)
}
