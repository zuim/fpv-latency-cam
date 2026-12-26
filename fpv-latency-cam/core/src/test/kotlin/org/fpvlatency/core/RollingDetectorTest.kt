package org.fpvlatency.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/** Simulated goggles with a black bar running down the screen, lit for [lit] of the time. */
@RunWith(Parameterized::class)
class RollingDetectorTest(private val hz: Double, private val lit: Double, private val color: Boolean, private val wide: Boolean, private val fps: Double) {
    @Test
    fun `reads the first new light`() {
        val clip = RollingBar(hz, lit, color, wide, seed = 7, fps = fps)
        val (flashes, rolling) = Method.AUTO.detect(clip.source, clip.display)
        assertTrue("taken for a steady screen", rolling)
        for (rising in if (color) listOf(true, false) else listOf(true)) {
            val (right, wrong, none) = clip.score(flashes, rising)
            assertEquals("wrong, missing", 0 to 0, wrong to none)
            assertTrue(right >= 10)
        }
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0} Hz, lit {1}, color {2}, whole screen {3}, {4} fps")
        // 481 fps is what a Poco F8 Ultra really runs at in its 480 fps mode.
        fun screens() = listOf(240.0, 481.07).flatMap { fps -> screens(fps) }

        private fun screens(fps: Double) = listOf(59.9, 90.2, 100.3, 120.1, 143.7).flatMapIndexed { i, hz ->
            listOf(0.25, 0.5, 0.8).map { lit -> arrayOf<Any>(hz, lit, true, i % 2 == 0, fps) } + listOf(arrayOf<Any>(hz, 0.5, false, i % 2 == 1, fps))
        }
    }
}
