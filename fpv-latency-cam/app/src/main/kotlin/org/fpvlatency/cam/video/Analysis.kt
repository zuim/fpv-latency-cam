package org.fpvlatency.cam.video

import org.fpvlatency.core.Flash
import org.fpvlatency.core.ColorChange
import org.fpvlatency.core.Method
import org.fpvlatency.core.Region
import org.fpvlatency.core.RegionReader
import org.fpvlatency.core.looksSwapped
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** What one pass over a clip found: the flashes and the brightness of both regions, per frame. */
class Analysis(
    val flashes: List<Flash>, val source: FloatArray, val display: FloatArray,
    /** The display was read as one with a black bar running over it. */
    val rolling: Boolean = false,
    /** Source and display seem to be each other's; only known right after measuring. */
    val swapped: Boolean = false,
) {
    companion object {
        /** Decodes the whole clip; slow, and stops when its thread is interrupted. [progress] runs on any thread. */
        fun run(file: File, source: Region, display: Region, method: Method, progress: (Int) -> Unit): Analysis = VideoFrames(file).use { video ->
            val n = video.timesUs.size
            fun reader(r: Region) = RegionReader(r.toStored(video.rotation).pixels(video.size.width, video.size.height), n)
            val s = reader(source)
            val d = reader(display)
            val done = AtomicInteger()
            val pool = Executors.newFixedThreadPool((Runtime.getRuntime().availableProcessors() - 1).coerceIn(1, 4))
            try {
                video.readParallel(0, n - 1, pool) { i, y, u, v, color ->
                    s.read(i, y, u, v, color)
                    d.read(i, y, u, v, color)
                    val k = done.incrementAndGet()
                    if (k * 100L / n != (k - 1) * 100L / n) progress((k * 100L / n).toInt())
                }
            } finally {
                pool.shutdown()
            }
            check(done.get() > 0) { "No frame of the video could be decoded" }
            val a = s.series()
            val b = d.series()
            val (flashes, rolling) = method.detect(a, b)
            Analysis(
                if (rolling) flashes else ColorChange.add(flashes, a, b), floats(a.mean), floats(b.mean), rolling,
                swapped = looksSwapped(flashes, method.detect(b, a).first),
            )
        }

        private fun floats(v: DoubleArray) = FloatArray(v.size) { v[it].toFloat() }
    }
}
