package org.fpvlatency.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.DataInputStream
import java.util.zip.GZIPInputStream

/** The port against the original detector's output, and against the hand-checked labels (tools/make_fixtures.py). */
@RunWith(Parameterized::class)
class DetectorParityTest(private val name: String) {
    private class Label(val source: IntRange, val display: IntRange?)
    private class Clip(val source: RoiSeries, val display: RoiSeries, val flashes: List<Triple<Boolean, Int, Int?>>, val labels: List<Label>)

    private fun load(): Clip = DataInputStream(
        GZIPInputStream(javaClass.getResourceAsStream("/reference/$name")!!, 1 shl 16).buffered(1 shl 16),
    ).use { s ->
        val n = s.readInt()
        s.readUTF()
        s.readUTF()
        fun roi(): RoiSeries {
            val mean = DoubleArray(n) { s.readFloat().toDouble() }
            val bgr = Array(n) { DoubleArray(3) { s.readFloat().toDouble() } }
            val cells = Array(n) {
                DoubleArray(CELLS) {
                    val b = s.readUnsignedByte().toDouble()
                    val g = s.readUnsignedByte().toDouble()
                    RoiSeries.gray(b, g, s.readUnsignedByte().toDouble())
                }
            }
            return RoiSeries(mean, bgr, cells, BooleanArray(n) { s.readByte().toInt() != 0 })
        }
        val source = roi()
        val display = roi()
        val flashes = List(s.readInt()) { Triple(s.readByte().toInt() == 1, s.readInt(), s.readInt().takeIf { it >= 0 }) }
        val labels = List(s.readInt()) {
            val src = s.readInt()..s.readInt()
            val dsp = s.readInt()..s.readInt()
            Label(src, dsp.takeIf { it.first >= 0 })
        }
        Clip(source, display, flashes, labels)
    }

    @Test
    fun `reports the frames the original detector reports`() {
        val clip = load()
        val found = Detector.detect(clip.source, clip.display)
        assertEquals(clip.flashes, found.map { Triple(it.rising, it.source, it.display) })
        assertTrue(clip.labels.isNotEmpty())
        // Only the clip that strobes on purpose may be taken for a screen with a black bar.
        assertEquals(name.contains("strobing"), Method.AUTO.detect(clip.source, clip.display).second)
        val rising = found.filter { it.rising }
        assertEquals(clip.labels.size, rising.size)
        for (l in clip.labels) assertTrue(
            "no flash at ${l.source} -> ${l.display}",
            rising.any { it.source in l.source && if (l.display == null) it.display == null else it.display != null && it.display in l.display },
        )
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun clips(): List<String> = DetectorParityTest::class.java.getResource("/reference/index.txt")!!.readText().trim().lines()
    }
}
