package org.fpvlatency.core

import java.util.Locale
import kotlin.math.sqrt

enum class Direction(val label: String) {
    RISING("Dark → light"), FALLING("Light → dark"), BOTH("Both");

    fun includes(rising: Boolean) = this == BOTH || rising == (this == RISING)
}

/** A user's change to one flash, keyed by the source frame the detector reported. */
data class Edit(val source: Int? = null, val display: Int? = null, val excluded: Boolean = false) {
    val isEmpty get() = source == null && display == null && !excluded
}

/** One flash as shown: the detector's reading with the user's edits applied. */
data class Reading(
    val key: Int, val rising: Boolean, val source: Int, val display: Int?,
    val frames: Int?, val ms: Double?, val excluded: Boolean, val edited: Boolean, val spansDrop: Boolean,
) {
    val counts get() = ms != null && !excluded
}

data class Stats(val n: Int, val mean: Double, val median: Double, val min: Double, val max: Double, val stdDev: Double) {
    companion object {
        fun of(ms: List<Double>): Stats? {
            if (ms.isEmpty()) return null
            val mean = ms.average()
            val sd = if (ms.size < 2) 0.0 else sqrt(ms.sumOf { (it - mean) * (it - mean) } / (ms.size - 1))
            return Stats(ms.size, mean, median(ms.toDoubleArray()), ms.min(), ms.max(), sd)
        }
    }
}

class Measurement(
    val timing: Timing, flashes: List<Flash>, edits: Map<Int, Edit>, direction: Direction, val rolling: Boolean = false,
) {
    val readings: List<Reading> = flashes.filter { direction.includes(it.rising) }.map { f ->
        val e = edits[f.source] ?: Edit()
        val source = e.source ?: f.source
        val display = (e.display ?: f.display)?.takeIf { it >= source }
        Reading(
            key = f.source, rising = f.rising, source = source, display = display,
            frames = display?.let { timing.framesBetween(source, it) },
            ms = display?.let { timing.msBetween(source, it) },
            excluded = e.excluded, edited = e.source != null || e.display != null,
            spansDrop = display != null && timing.spansDrop(source, display),
        )
    }
    val stats = Stats.of(readings.filter { it.counts }.map { it.ms!! })
    val noReading = readings.count { it.display == null }

    /** Things that make the numbers doubtful, worst first. */
    val warnings: List<String> = buildList {
        if (timing.fps > 0 && timing.fps <= 30.5) {
            add("Frames are ${fmt(timing.frameMs)} ms apart. If this is a slow-motion file, set the rate it was shot at.")
        }
        if (readings.isNotEmpty() && noReading * 2 > readings.size) {
            add("Most flashes got no reading. Check the regions, or flash more slowly: each light and dark phase has to last longer than the latency.")
        }
        val n = stats?.n ?: 0
        if (n in 1..9) add("Only $n ${if (n == 1) "flash" else "flashes"} measured. Record 10 or more for a solid average.")
        if (timing.droppedFrames > 0) add("The camera dropped ${timing.droppedFrames} frames. Flashes that span a drop are marked.")
        if (direction != Direction.RISING) add(
            if (rolling) "Light → dark readings are unreliable on a screen with a black bar, unless the source flashes between two colors."
            else "Light → dark readings are less proven than dark → light ones.",
        )
    }
}

/** What goes with the numbers in a report. */
data class ReportInfo(val title: String, val setup: List<Pair<String, String>>)

object Report {
    fun csv(m: Measurement, info: ReportInfo): String = buildString {
        append("# ").append(clean(info.title)).append('\n')
        for ((k, v) in info.setup) append("# ").append(clean(k)).append(": ").append(clean(v)).append('\n')
        append("flash,direction,source_frame,display_frame,latency_frames,latency_ms,excluded,notes\n")
        m.readings.forEachIndexed { i, r ->
            val notes = listOfNotNull(
                "no-reading".takeIf { r.display == null },
                "edited".takeIf { r.edited },
                "dropped-frame".takeIf { r.spansDrop },
            )
            append(
                listOf(
                    i + 1, if (r.rising) "rising" else "falling", r.source, r.display ?: "", r.frames ?: "",
                    r.ms?.let { fmt(it, 3) } ?: "", if (r.excluded) "Y" else "N", notes.joinToString(";"),
                ).joinToString(","),
            ).append('\n')
        }
    }

    fun text(m: Measurement, info: ReportInfo): String = buildString {
        append("FPV latency: ").append(info.title).append('\n')
        val s = m.stats
        if (s == null) append("No readings\n") else {
            append("Median ${fmt(s.median)} ms · mean ${fmt(s.mean)} ms\n")
            append("Range ${fmt(s.min)} to ${fmt(s.max)} ms · std dev ${fmt(s.stdDev)} ms · ${s.n} flashes\n")
        }
        append("Resolution: one frame = ${fmt(m.timing.frameMs)} ms (${fmt(m.timing.fps, 0)} fps)\n")
        for ((k, v) in info.setup) append(k).append(": ").append(v).append('\n')
    }

    private fun clean(s: String) = s.replace('\n', ' ').replace('\r', ' ')
}

fun fmt(v: Double, digits: Int = 1): String = String.format(Locale.US, "%.${digits}f", v)
