package org.fpvlatency.core

import kotlin.math.abs

/** What the camera reported, and how bright the preview was, while asked for one exposure. */
data class ProbeShot(val askedNs: Long, val reportedNs: Long?, val brightness: Double?)

enum class ManualSupport(val label: String) {
    CONFIRMED("Manual exposure works"),
    REPORTED("Manual exposure reported, not confirmed"),
    IGNORED("Camera overrides manual exposure"),
}

/**
 * Android lets a camera ignore manual exposure in high-speed mode, and some cameras echo the requested values
 * without using them. So the same scene is shot at a [long] and a [short] exposure: the reported times have to
 * follow, and the picture has to get darker.
 */
fun judgeManual(long: ProbeShot, short: ProbeShot): ManualSupport {
    fun follows(s: ProbeShot) = s.reportedNs != null && abs(s.reportedNs - s.askedNs) <= 0.15 * s.askedNs
    if (!follows(long) || !follows(short)) return ManualSupport.IGNORED
    val a = long.brightness
    val b = short.brightness
    // Too dark, or still blown out at the short exposure: the picture cannot tell.
    if (a == null || b == null || a < 12 || b > 235) return ManualSupport.REPORTED
    return if (b <= 0.8 * a) ManualSupport.CONFIRMED else ManualSupport.IGNORED
}

/** Exposure and ISO that keep the brightness of [exposureNs] x [iso] with the longest shutter a frame allows. */
fun longestShutter(exposureNs: Long, iso: Int, exposures: LongRange, isos: IntRange): Pair<Long, Int> {
    val light = exposureNs.toDouble() * iso
    val e = (light / isos.first).coerceIn(exposures.first.toDouble(), exposures.last.toDouble())
    return e.toLong() to (light / e).coerceIn(isos.first.toDouble(), isos.last.toDouble()).toInt()
}
