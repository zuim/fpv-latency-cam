package org.fpvlatency.core

import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.sqrt

enum class Direction(val label: String) {
    RISING("Dark → light"), FALLING("Light → dark"), BOTH("Both");

    fun includes(rising: Boolean) = this == BOTH || rising == (this == RISING)
}

/**
 * A user's change to one flash, keyed by the source frame the detector reported. [excluded] is null while the
 * user has not said whether the flash counts; then [Reading.unsure] decides.
 */
data class Edit(val source: Int? = null, val display: Int? = null, val excluded: Boolean? = null) {
    val isEmpty get() = source == null && display == null && excluded == null
}

/** One flash as shown: the detector's reading with the user's edits applied. */
data class Reading(
    val key: Int, val rising: Boolean, val source: Int, val display: Int?,
    val frames: Int?, val ms: Double?, val excluded: Boolean, val edited: Boolean, val spansDrop: Boolean,
    /** By how many frames the reading can be off because the camera dropped some just when the source or display changed. */
    val doubt: Int,
    /** From half of the source's change to half of the display's; null where that is not known. */
    val halfMs: Double?,
) {
    /** A change fell into a gap, so when it happened is not known. Left out unless the user counts it. */
    val unsure get() = ms != null && doubt > 0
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

/** The readings of one direction alone. */
data class Side(val direction: Direction, val stats: Stats, val half: Stats?)

class Measurement(
    val timing: Timing, flashes: List<Flash>, edits: Map<Int, Edit>, direction: Direction, val rolling: Boolean = false,
) {
    /** Frames for which a black bar can hide a new picture: a screen refreshes at least about 60 times a second. */
    private val dark = if (rolling && timing.frameMs > 0) ceil(1000 / 60.0 / timing.frameMs).toInt() else 0

    private val all: List<Reading> = flashes.map { f ->
        val e = edits[f.source] ?: Edit()
        val source = e.source ?: f.source
        val display = (e.display ?: f.display)?.takeIf { it >= source }
        val doubt = if (display == null) 0 else
            max(timing.doubt(source), timing.doubt(display, dark.coerceAtMost(display - source - 1).coerceAtLeast(0)))
        Reading(
            key = f.source, rising = f.rising, source = source, display = display,
            frames = display?.let { timing.framesBetween(source, it) },
            ms = display?.let { timing.msBetween(source, it) },
            excluded = e.excluded ?: (doubt > 0), edited = e.source != null || e.display != null,
            spansDrop = display != null && timing.spansDrop(source, display),
            doubt = doubt,
            halfMs = f.displayHalf?.let { d ->
                f.sourceHalf?.takeIf { s -> timing.doubt(ceil(s).toInt()) == 0 && timing.doubt(ceil(d).toInt()) == 0 }?.let { timing.msBetween(it, d) }
            },
        )
    }
    val readings = all.filter { direction.includes(it.rising) }
    val stats = start(readings)
    /** The latency to half of the change, over the same flashes. */
    val half = half(readings)

    /** Both directions on their own, whichever is chosen; empty unless both have readings. */
    val sides = listOf(Direction.RISING, Direction.FALLING).mapNotNull { d ->
        val part = all.filter { d.includes(it.rising) }
        start(part)?.let { Side(d, it, half(part)) }
    }.takeIf { it.size == 2 }.orEmpty()

    private fun start(of: List<Reading>) = Stats.of(of.filter { it.counts }.map { it.ms!! })
    private fun half(of: List<Reading>) = Stats.of(of.filter { it.counts }.mapNotNull { it.halfMs })

    val noReading = readings.count { it.display == null }
    /** Flashes left out because a change fell into a gap. */
    val unsure = readings.count { it.unsure && it.excluded }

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
        if (timing.droppedFrames > 0) add(
            "The camera dropped ${timing.droppedFrames} frames. " + when (unsure) {
                0 -> "The readings allow for that."
                1 -> "1 flash changed in such a gap and is left out."
                else -> "$unsure flashes changed in such a gap and are left out."
            },
        )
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
        append("flash,direction,source_frame,display_frame,latency_frames,latency_ms,excluded,notes,half_change_ms\n")
        m.readings.forEachIndexed { i, r ->
            val notes = listOfNotNull(
                "no-reading".takeIf { r.display == null },
                "edited".takeIf { r.edited },
                "dropped-frame".takeIf { r.spansDrop },
                "change-in-gap".takeIf { r.unsure },
            )
            append(
                listOf(
                    i + 1, if (r.rising) "rising" else "falling", r.source, r.display ?: "", r.frames ?: "",
                    r.ms?.let { fmt(it, 3) } ?: "", if (r.excluded) "Y" else "N", notes.joinToString(";"), r.halfMs?.let { fmt(it, 3) } ?: "",
                ).joinToString(","),
            ).append('\n')
        }
    }

    fun text(m: Measurement, info: ReportInfo): String = buildString {
        append("FPV latency: ").append(info.title).append('\n')
        val s = m.stats
        if (s == null) append("No readings\n") else {
            append("Start of the change: median ${fmt(s.median)} ms · mean ${fmt(s.mean)} ms\n")
            append("Range ${fmt(s.min)} to ${fmt(s.max)} ms · std dev ${fmt(s.stdDev)} ms · ${s.n} flashes\n")
        }
        m.half?.let { append("Half of the change: median ${fmt(it.median)} ms · mean ${fmt(it.mean)} ms\n") }
        for (d in m.sides) {
            append("${d.direction.label}: start ${fmt(d.stats.median)} ms")
            d.half?.let { append(" · half ${fmt(it.median)} ms") }
            append(" (median of ${d.stats.n})\n")
        }
        if (m.unsure > 0) append("Left out: ${m.unsure} that changed while the camera dropped frames\n")
        append("Resolution: one frame = ${fmt(m.timing.frameMs)} ms (${fmt(m.timing.fps, 0)} fps)\n")
        for ((k, v) in info.setup) append(k).append(": ").append(v).append('\n')
    }

    private fun clean(s: String) = s.replace('\n', ' ').replace('\r', ' ')
}

fun fmt(v: Double, digits: Int = 1): String = String.format(Locale.US, "%.${digits}f", v)
