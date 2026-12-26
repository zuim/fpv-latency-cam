package org.fpvlatency.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class MeasurementTest {
    private fun clock(n: Int, stepUs: Double = 1e6 / 240) = LongArray(n) { (it * stepUs).toLong() }

    @Test
    fun `a dropped frame does not shorten a latency`() {
        val times = clock(101).toMutableList().apply { removeAt(50) }.toLongArray()
        val t = Timing(times)
        assertEquals(240.0, t.fps, 0.1)
        assertEquals(1, t.droppedFrames)
        assertArrayEquals(intArrayOf(50), t.gaps)
        assertEquals(10, t.framesBetween(45, 54)) // stored nine apart, really ten
        assertEquals(41.67, t.msBetween(45, 54), 0.01)
        assertTrue(t.spansDrop(45, 54))
        assertFalse(t.spansDrop(50, 54))
    }

    @Test
    fun `a coarse container clock is not a drop`() {
        // 240 fps on a 600 Hz clock: 3.33 and 5 ms alternate.
        val t = Timing(LongArray(200) { (it * 2.5).toLong() * 1_000_000 / 600 })
        assertEquals(0, t.droppedFrames)
        assertEquals(240.0, t.fps, 1.0)
        assertEquals(20, t.framesBetween(30, 50))
    }

    @Test
    fun `slow motion files use the rate they were shot at`() {
        val t = Timing(clock(100, 1e6 / 30), captureFps = 960.0)
        assertEquals(30.0, t.fileFps, 0.01)
        assertEquals(10 / 0.96, t.msBetween(10, 20), 1e-9)
    }

    @Test
    fun `nearest frame`() {
        val t = Timing(longArrayOf(0, 100, 200, 300))
        assertEquals(listOf(0, 1, 2, 3), listOf(-5L, 140L, 151L, 999L).map(t::nearest))
    }

    @Test
    fun `edits, exclusions and directions reach the statistics`() {
        val flashes = listOf(
            Flash(true, 10, 20), Flash(false, 40, 45), Flash(true, 70, null, NoReading.NO_RESPONSE), Flash(true, 100, 108), Flash(true, 130, 190),
        )
        val edits = mapOf(100 to Edit(source = 101, display = 109), 130 to Edit(excluded = true))
        val m = Measurement(Timing(clock(200, 1000.0)), flashes, edits, Direction.RISING)
        assertEquals(4, m.readings.size)
        assertEquals(1, m.noReading)
        val s = m.stats!!
        assertEquals(2, s.n)
        assertEquals(9.0, s.median, 1e-9)
        assertEquals(1.414, s.stdDev, 1e-3)
        assertEquals(5, Measurement(m.timing, flashes, edits, Direction.BOTH).readings.size)
        val csv = Report.csv(m, ReportInfo("Air unit\n=1+1", listOf("Goggles" to "X")))
        assertEquals("# Air unit =1+1", csv.lines()[0])
        assertTrue(csv.contains("\n1,rising,10,20,10,10.000,N,,\n"))
        assertTrue(csv.contains("\n2,rising,70,,,,N,no-reading,\n"))
        assertTrue(csv.contains("\n3,rising,101,109,8,8.000,N,edited,\n"))
        assertTrue(csv.contains("\n4,rising,130,190,60,60.000,Y,,\n"))
        assertTrue(Report.text(m, ReportInfo("t", emptyList())).contains("median 9.0 ms"))
    }

    @Test
    fun `a flash that changes in a gap is left out`() {
        // 480 fps, and the camera skips the eight frames before stored frames 100, 208 and 305.
        val gone = (100..107) + (216..223) + (321..328)
        val t = Timing(clock(500, 1e6 / 481).filterIndexed { i, _ -> i !in gone }.toLongArray())
        assertArrayEquals(intArrayOf(100, 208, 305), t.gaps)
        assertEquals(listOf(0, 0, 8, 0), listOf(0, 99, 100, 101).map { t.doubt(it) })
        assertEquals(listOf(9, 10, 0), listOf(101, 102, 103).map { t.doubt(it, back = 2) })
        val flashes = listOf(
            Flash(true, 20, 40), Flash(true, 100, 120), // the source changed in the gap
            Flash(true, 190, 208), // the display did
            Flash(true, 290, 310), // spans one, both changes seen
            Flash(true, 305, null, NoReading.NO_RESPONSE), Flash(true, 400, 420),
        )
        val m = Measurement(t, flashes, emptyMap(), Direction.RISING)
        assertEquals(listOf(false, true, true, false, false, false), m.readings.map { it.excluded })
        assertEquals(listOf(false, true, true, false, false, false), m.readings.map { it.unsure })
        assertEquals(2, m.unsure)
        assertEquals(3, m.stats!!.n)
        assertEquals(28, m.readings[3].frames)
        assertTrue(m.warnings.any { "2 flashes" in it && "left out" in it })
        val info = ReportInfo("t", emptyList())
        assertTrue(Regex("\n2,rising,100,120,20,[0-9.]+,Y,change-in-gap,\n").containsMatchIn(Report.csv(m, info)))
        assertTrue(Regex("\n4,rising,290,310,28,[0-9.]+,N,dropped-frame,\n").containsMatchIn(Report.csv(m, info)))
        assertTrue("Left out: 2" in Report.text(m, info))

        // The user has the last word, and an edit that says nothing about counting does not change the rule.
        val edits = mapOf(100 to Edit(excluded = false), 190 to Edit(source = 191), 20 to Edit(excluded = true))
        assertEquals(listOf(true, false, true, false, false, false), Measurement(t, flashes, edits, Direction.RISING).readings.map { it.excluded })
        assertEquals(1, Measurement(t, flashes, edits, Direction.RISING).unsure)

        // Behind a black bar the new picture can show a little after the gap it came in; what the source did before is no doubt.
        val bar = Measurement(t, listOf(Flash(true, 190, 212), Flash(true, 306, 310), Flash(true, 190, 230)), emptyMap(), Direction.RISING, rolling = true)
        assertEquals(listOf(12, 0, 0), bar.readings.map { it.doubt })
    }

    /** A source and an LCD that starts [delay] frames after it and takes a while, with a small dip the wrong way first.
     * It mirrors 2 % of the source at once. */
    private fun slowScreen(delay: Int, lost: Set<Int> = emptySet()): Pair<RoiSeries, RoiSeries> {
        val n = 2600
        fun state(f: Int) = if (f >= 200 && ((f - 200) / 260) % 2 == 0) 1.0 else 0.0
        fun series(v: (Int) -> DoubleArray): RoiSeries {
            val kept = (0 until n).filter { it !in lost }
            val bgr = kept.map(v)
            val mean = DoubleArray(kept.size) { RoiSeries.gray(bgr[it][0], bgr[it][1], bgr[it][2]) }
            return RoiSeries(mean, bgr.toTypedArray(), Array(kept.size) { f -> DoubleArray(CELLS) { mean[f] } })
        }
        val level = DoubleArray(n)
        for (f in 1 until n) level[f] = level[f - 1] + ((if (f >= delay) state(f - delay) else 0.0) - level[f - 1]) * 0.2
        fun dip(f: Int) = if (f >= 203 && (f - 200) % 260 in 3 until delay) 5.0 else 0.0
        return series { f -> DoubleArray(3) { c -> if (c == 0) 230 - 200 * state(f) else 20 + 220 * state(f) } } to
            series { f -> (level[f] + 0.02 * state(f)).let { doubleArrayOf(230 - 190 * it, 105 + 60 * it - dip(f), 1 + 180 * it) } }
    }

    @Test
    fun `mirrored light and a dip before the answer do not count`() {
        val (s, d) = slowScreen(delay = 10)
        val (flashes, rolling) = Method.STEADY.detect(s, d)
        val m = Measurement(Timing(clock(2600, 1e6 / 480)), ColorChange.add(flashes, s, d), emptyMap(), Direction.BOTH, rolling)
        assertTrue(m.readings.size >= 9)
        // 0.8^n passes one half after 3.1 frames, the first of which is the frame the change starts in; the source jumps between two frames.
        for (r in m.readings) assertEquals(10 + 2.6, r.halfMs!! * 0.48, 0.2)
        assertTrue("the detector alone falls for them", flashes.count { it.display!! - it.source < 10 } > 4)
        assertEquals(List(m.readings.size) { 10 }, m.readings.map { it.frames })
        assertTrue("Half of the change: median" in Report.text(m, ReportInfo("t", emptyList())))

        // Frames missing on the way there are counted in, but not when they hide the moment itself.
        val lost = (463..466) + (733..736)
        val (s2, d2) = slowScreen(delay = 10, lost.toSet())
        val t2 = Timing(clock(2600, 1e6 / 480).filterIndexed { i, _ -> i !in lost }.toLongArray())
        val halves = Measurement(t2, ColorChange.add(Method.STEADY.detect(s2, d2).first, s2, d2), emptyMap(), Direction.BOTH).readings
        assertEquals(12.6, halves[1].halfMs!! * 0.48, 0.2)
        assertNull(halves[2].halfMs)
        assertNull(ColorChange.add(listOf(Flash(true, 200, null), Flash(true, 5, 9)), s, d).firstOrNull { it.displayHalf != null })
    }

    @Test
    fun `both directions get their own numbers`() {
        // Dark to light takes 10 frames, light to dark 20; the flash at 700 is left out by hand.
        val flashes = (0 until 8).map { k -> (100 + 100 * k).let { Flash(k % 2 == 0, it, it + if (k % 2 == 0) 10 else 20, null, it - 0.5, it + if (k % 2 == 0) 12.5 else 22.5) } }
        val timing = Timing(clock(1000, 1000.0))
        for (d in Direction.entries) {
            val m = Measurement(timing, flashes, mapOf(700 to Edit(excluded = true)), d)
            assertEquals(listOf(Direction.RISING, Direction.FALLING), m.sides.map { it.direction })
            assertEquals(listOf(10.0, 20.0), m.sides.map { it.stats.median })
            assertEquals(listOf(3, 4), m.sides.map { it.stats.n })
            assertEquals(listOf(13.0, 23.0), m.sides.map { it.half!!.median })
            assertEquals(if (d == Direction.BOTH) 7 else if (d == Direction.RISING) 3 else 4, m.stats!!.n)
            assertTrue("Dark → light: start 10.0 ms · half 13.0 ms (median of 3)" in Report.text(m, ReportInfo("t", emptyList())))
        }
        assertTrue(Measurement(timing, flashes.filter { it.rising }, emptyMap(), Direction.BOTH).sides.isEmpty())
    }

    @Test
    fun `swapped boxes are noticed`() {
        val (s, d) = slowScreen(delay = 10)
        val right = Method.STEADY.detect(s, d).first
        val wrong = Method.STEADY.detect(d, s).first
        assertFalse(looksSwapped(right, wrong))
        assertTrue(looksSwapped(wrong, right))
        assertFalse(looksSwapped(right, emptyList()))
        assertFalse(looksSwapped(emptyList(), right))
    }

    @Test
    fun `nothing to measure`() {
        val m = Measurement(Timing(LongArray(0)), emptyList(), emptyMap(), Direction.BOTH)
        assertNull(m.stats)
        assertTrue(Report.text(m, ReportInfo("t", emptyList())).contains("No readings"))
        val flat = RoiSeries(DoubleArray(50) { 5.0 }, Array(50) { DoubleArray(3) }, Array(50) { DoubleArray(CELLS) })
        assertTrue(Detector.detect(flat, flat).isEmpty())
    }

    @Test
    fun `regions survive the rotation tag`() {
        // A mark at the top left of the stored picture is at the top right once turned 90 degrees clockwise.
        assertRegion(Region(0.0, 0.0, 0.1, 0.2), Region(0.8, 0.0, 1.0, 0.1).toStored(90))
        assertRegion(Region(0.0, 0.0, 0.1, 0.2), Region(0.9, 0.8, 1.0, 1.0).toStored(180))
        assertRegion(Region(0.0, 0.0, 0.1, 0.2), Region(0.0, 0.9, 0.2, 1.0).toStored(270))
        assertArrayEquals(intArrayOf(92, 0, 100, 8), Region(0.99, 0.0, 1.0, 0.01).pixels(100, 100))
    }

    private fun assertRegion(e: Region, a: Region) {
        assertArrayEquals(doubleArrayOf(e.left, e.top, e.right, e.bottom), doubleArrayOf(a.left, a.top, a.right, a.bottom), 1e-9)
    }

    @Test
    fun `reads cells of NV12 and P010 frames`() {
        val w = 64
        val h = 48
        for (wide in listOf(1, 2)) {
            val stride = w * wide + 32
            val y = ByteBuffer.allocateDirect(stride * h)
            val uv = ByteBuffer.allocateDirect(stride * h / 2)
            // Limited-range white in the right half of the box, black elsewhere, neutral chroma.
            for (r in 0 until h) for (c in 0 until w) y.put(r * stride + c * wide + wide - 1, (if (c >= 32) 235 else 16).toByte())
            for (i in 0 until uv.capacity()) uv.put(i, 128.toByte())
            val reader = RegionReader(intArrayOf(16, 8, 48, 40), 2)
            val u = Plane(uv, stride, 2 * wide, wide - 1)
            // The V plane starts one sample later, as Android hands it out.
            uv.position(wide)
            val v = Plane(uv.slice(), stride, 2 * wide, wide - 1)
            reader.read(1, Plane(y, stride, wide, wide - 1), u, v, YuvColor(YuvMatrix.BT709, false))
            val s = reader.series()
            assertTrue(s.lost!![0])
            assertFalse(s.lost!![1])
            assertEquals(127.5, s.mean[1], 0.01)
            assertEquals(0.0, s.cells[1][3], 0.01)
            assertEquals(255.0, s.cells[1][4], 0.01)
        }
    }

    @Test
    fun `colour conversion`() {
        val out = DoubleArray(3)
        YuvColor(YuvMatrix.BT709, false).bgr(63.0, 102.0, 240.0, out) // pure red
        assertArrayEquals(doubleArrayOf(0.0, 0.0, 255.0), out, 2.0)
        YuvColor(YuvMatrix.BT601, true).bgr(29.0, 255.0, 107.0, out) // pure blue
        assertArrayEquals(doubleArrayOf(254.0, 0.0, 0.0), out, 2.0)
    }

    @Test
    fun `manual exposure is only trusted when the picture follows`() {
        val long = ProbeShot(4_000_000, 4_010_000, 100.0)
        assertEquals(ManualSupport.CONFIRMED, judgeManual(long, ProbeShot(500_000, 498_000, 40.0)))
        assertEquals(ManualSupport.IGNORED, judgeManual(long, ProbeShot(500_000, 498_000, 99.0)))
        assertEquals(ManualSupport.IGNORED, judgeManual(long, ProbeShot(500_000, 4_000_000, 40.0)))
        assertEquals(ManualSupport.IGNORED, judgeManual(long, ProbeShot(500_000, null, 40.0)))
        assertEquals(ManualSupport.REPORTED, judgeManual(long.copy(brightness = 5.0), ProbeShot(500_000, 498_000, 4.0)))
        assertEquals(ManualSupport.REPORTED, judgeManual(long.copy(brightness = 255.0), ProbeShot(500_000, 498_000, 250.0)))
    }

    @Test
    fun `metered light becomes the longest shutter`() {
        val frame = 1_000_000_000L / 240
        assertEquals(frame to 400, longestShutter(frame / 2, 800, 10_000L..frame, 50..6400))
        val bright = longestShutter(100_000, 100, 10_000L..frame, 50..6400)
        assertEquals(200_000L to 50, bright)
        assertEquals(frame to 6400, longestShutter(33_000_000, 6400, 10_000L..frame, 50..6400))
    }

    @Test
    fun `a display below the source reads short`() {
        // Source in the top row, display in the bottom row, 4 ms readout: a simultaneous flash shows up in the
        // display's rows of the same frame or one before, never later.
        assertEquals(4.0, rollingShutterMs(Region(0.0, 0.0, 1.0, 0.0), Region(0.0, 1.0, 1.0, 1.0), 4.0), 1e-9)
        assertEquals(0.0, rollingShutterMs(Region(0.0, 0.2, 0.1, 0.4), Region(0.5, 0.1, 0.9, 0.5), 4.0), 1e-9)
    }
}
