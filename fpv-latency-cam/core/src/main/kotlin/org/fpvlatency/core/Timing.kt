package org.fpvlatency.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The frame clock of a clip, from its frame timestamps (microseconds, ascending).
 *
 * Each frame gets a slot: its number had no frame been dropped. A latency is a difference of slots times
 * the frame time, so a drop between the two frames does not shorten it.
 *
 * [captureFps] overrides the rate for slow-motion files, whose timestamps run at playback speed.
 */
class Timing(val timesUs: LongArray, val captureFps: Double? = null) {
    /** Rate the file plays at, from the spacing of its frames. */
    val fileFps: Double
    /** First frame index after each gap in which frames were dropped. */
    val gaps: IntArray
    val droppedFrames: Int
    private val slots = IntArray(timesUs.size)

    init {
        val steps = DoubleArray(max(timesUs.size - 1, 0)) { (timesUs[it + 1] - timesUs[it]).toDouble() }
        val usual = if (steps.isEmpty()) 0.0 else median(steps.copyOf())
        // The mean of the unbroken intervals: containers with a coarse clock alternate short and long ones.
        val whole = steps.filter { it <= DROPPED_GAP_RATIO * usual }
        val interval = if (whole.isEmpty()) 0.0 else whole.average()
        fileFps = if (interval > 0) 1e6 / interval else 0.0
        val found = ArrayList<Int>()
        var dropped = 0
        for (i in steps.indices) {
            var step = 1
            // The gap after frame 0 is long on many phones without anything being lost.
            if (i > 0 && interval > 0 && steps[i] > DROPPED_GAP_RATIO * usual) {
                step = max(2, (steps[i] / interval).roundToInt())
                found += i + 1
                dropped += step - 1
            }
            slots[i + 1] = slots[i] + step
        }
        gaps = found.toIntArray()
        droppedFrames = dropped
    }

    val fps get() = captureFps?.takeIf { it > 0 } ?: fileFps
    val frameMs get() = if (fps > 0) 1000 / fps else 0.0

    fun framesBetween(a: Int, b: Int) = slots[b] - slots[a]
    fun msBetween(a: Int, b: Int) = framesBetween(a, b) * frameMs

    /** The same for moments between frames. */
    fun msBetween(a: Double, b: Double): Double {
        fun slot(x: Double): Double {
            val i = x.toInt().coerceIn(slots.indices)
            return slots[i] + (x - i) * (slots[minOf(i + 1, slots.lastIndex)] - slots[i])
        }
        return (slot(b) - slot(a)) * frameMs
    }

    /**
     * How many frames earlier something first seen in frame [i] may have happened, because the camera dropped frames
     * right before it or up to [back] frames before that. 0 when none are missing there.
     */
    fun doubt(i: Int, back: Int = 0): Int {
        if (i !in slots.indices) return 0
        val gap = (i downTo max(i - back, 1)).firstOrNull { slots[it] - slots[it - 1] > 1 } ?: return 0
        return slots[i] - slots[gap - 1] - 1
    }

    fun spansDrop(a: Int, b: Int) = gaps.any { it > a && it <= b }

    /** Index of the frame closest to [us]. */
    fun nearest(us: Long): Int {
        val i = timesUs.binarySearch(us)
        if (i >= 0) return i
        val after = -i - 1
        if (after == 0) return 0
        if (after == timesUs.size) return after - 1
        return if (abs(timesUs[after] - us) < abs(us - timesUs[after - 1])) after else after - 1
    }

    companion object {
        const val DROPPED_GAP_RATIO = 1.75
    }
}

/**
 * What a rolling shutter adds to the true latency when both screens are not level: rows further down are
 * exposed later, so a display below the source reads short. [skewMs] is the time from the first to the last
 * row; the regions are in the stored picture. True latency = reading + this.
 */
fun rollingShutterMs(source: Region, display: Region, skewMs: Double) = (display.centerY - source.centerY) * skewMs
