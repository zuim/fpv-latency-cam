package org.fpvlatency.cam.video

import org.fpvlatency.core.Flash
import org.fpvlatency.core.Method
import org.fpvlatency.core.Region
import org.fpvlatency.core.RegionReader
import java.io.File

/** What one pass over a clip found: the flashes and the brightness of both regions, per frame. */
class Analysis(
    val flashes: List<Flash>, val source: FloatArray, val display: FloatArray,
    /** The display was read as one with a black bar running over it. */
    val rolling: Boolean = false,
) {
    companion object {
        /** Decodes the whole clip; slow, and stops when its thread is interrupted. [progress] runs on that thread. */
        fun run(file: File, source: Region, display: Region, method: Method, progress: (Int) -> Unit): Analysis = VideoFrames(file).use { video ->
            val n = video.timesUs.size
            var readers: Pair<RegionReader, RegionReader>? = null
            var shown = -1
            video.read(0, n - 1) { i, y, u, v, color ->
                val (s, d) = readers ?: run {
                    val stored = video.size
                    fun reader(r: Region) = RegionReader(r.toStored(video.rotation).pixels(stored.width, stored.height), n)
                    (reader(source) to reader(display)).also { readers = it }
                }
                s.read(i, y, u, v, color)
                d.read(i, y, u, v, color)
                val percent = i * 100 / n
                if (percent != shown) {
                    shown = percent
                    progress(percent)
                }
            }
            val (s, d) = readers ?: error("No frame of the video could be decoded")
            val a = s.series()
            val b = d.series()
            val (flashes, rolling) = method.detect(a, b)
            Analysis(flashes, floats(a.mean), floats(b.mean), rolling)
        }

        private fun floats(v: DoubleArray) = FloatArray(v.size) { v[it].toFloat() }
    }
}
