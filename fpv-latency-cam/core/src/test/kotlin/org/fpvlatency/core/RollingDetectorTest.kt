package org.fpvlatency.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/** Simulated goggles with a black bar running down the screen, lit for [lit] of the time. */
@RunWith(Parameterized::class)
class RollingDetectorTest(
    private val hz: Double, private val lit: Double, private val color: Boolean, private val wide: Boolean, private val fps: Double, private val quick: Boolean,
) {
    private fun clip() = RollingBar(hz, lit, color, wide, seed = 7, fps = fps, phases = if (quick) 0.2..0.3 else 0.45..0.57)

    @Test
    fun `reads the first new light`() {
        val clip = clip()
        val (flashes, rolling) = Method.AUTO.detect(clip.source, clip.display)
        assertTrue("taken for a steady screen", rolling)
        for (rising in if (color) listOf(true, false) else listOf(true)) {
            val (right, wrong, none) = clip.score(flashes, rising)
            assertEquals("wrong, missing", 0 to 0, wrong to none)
            assertTrue(right >= 10)
        }
    }

    @Test
    fun `readings that count are right although the camera skips`() {
        val clip = clip()
        val batch = (fps / 60).toInt()
        // A skip at every flash, at another moment each time: before it, over the source, between, over the display, after it.
        val gone = clip.truth.flatMapIndexed { k, t -> (t.source - 12 + k * 5 % 47).let { it until it + batch } }.toSet()
        val kept = (0 until clip.frames).filter { it !in gone }
        fun cut(s: RoiSeries) = RoiSeries(
            kept.map { s.mean[it] }.toDoubleArray(), kept.map { s.bgr[it] }.toTypedArray(), kept.map { s.cells[it] }.toTypedArray(),
            null, s.colors?.let { c -> kept.map { c[it] }.toTypedArray() },
        )
        val timing = Timing(kept.map { (it * 1e6 / fps).toLong() }.toLongArray())
        val (flashes, rolling) = Method.AUTO.detect(cut(clip.source), cut(clip.display))
        val m = Measurement(timing, flashes, emptyMap(), if (color) Direction.BOTH else Direction.RISING, rolling)
        val wrong = m.readings.filter { it.counts }.mapNotNull { r ->
            val t = clip.truth.filter { it.rising == r.rising }.minBy { kotlin.math.abs(it.source - kept[r.source]) }
            "source ${t.source} read ${kept[r.source]}, display ${t.display} read ${kept[r.display!!]}, skips ${gone.filter { it in t.source - 12..t.display.last + 12 }}"
                .takeIf { kept[r.source] != t.source || kept[r.display!!] !in t.display }
        }
        assertEquals(emptyList<String>(), wrong)
        assertTrue("some skips hit", m.unsure > 0)
        assertTrue("others do not", m.stats!!.n >= 5)
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0} Hz, lit {1}, color {2}, whole screen {3}, {4} fps, short flashes {5}")
        // 481 fps is what a Poco F8 Ultra really runs at in its 480 fps mode.
        // The flashers flip every 0.2 to 0.3 s; other lights are slower.
        fun screens() = listOf(240.0, 481.07).flatMap { fps -> screens(fps) }.flatMap { listOf(it + false, it + true) }

        private fun screens(fps: Double) = listOf(59.9, 90.2, 100.3, 120.1, 143.7).flatMapIndexed { i, hz ->
            listOf(0.25, 0.5, 0.8).map { lit -> arrayOf<Any>(hz, lit, true, i % 2 == 0, fps) } + listOf(arrayOf<Any>(hz, 0.5, false, i % 2 == 1, fps))
        }
    }
}
