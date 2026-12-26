package org.fpvlatency.cam.video

import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.Size
import org.fpvlatency.core.Plane
import org.fpvlatency.core.YuvColor
import org.fpvlatency.core.YuvMatrix
import java.io.Closeable
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future

/** Exact, frame-numbered access to a video file. Not thread safe: use it from one thread. */
class VideoFrames(file: File) : Closeable {
    private val extractor = MediaExtractor()
    private val format: MediaFormat
    private var codec: MediaCodec? = null
    private var software = false

    /** Presentation time of every frame, ascending. */
    val timesUs: LongArray

    /** Clockwise turn that puts the stored picture upright. */
    val rotation: Int

    /** Size of the stored picture, before turning. */
    val size: Size

    /** Rate the camera shot at, when the file says so (slow-motion files). */
    val taggedCaptureFps: Double?

    /** Set while pictures are read on other threads; [busy] holds those being read, by their decoder buffers. */
    private var pool: ExecutorService? = null
    private val busy = ArrayDeque<Pair<Int, Future<*>>>()

    private var position = -1
    private var inputDone = false
    private var ended = false
    private var color = YuvColor(YuvMatrix.BT709, false)

    init {
        try {
            extractor.setDataSource(file.path)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: error("There is no video in this file")
            extractor.selectTrack(track)
            format = extractor.getTrackFormat(track)
            rotation = format.int(MediaFormat.KEY_ROTATION) ?: 0
            size = Size(format.getInteger(MediaFormat.KEY_WIDTH), format.getInteger(MediaFormat.KEY_HEIGHT))
            var times = LongArray(4096)
            var n = 0
            while (extractor.sampleTime >= 0) {
                if (n == times.size) times = times.copyOf(n * 2)
                times[n++] = extractor.sampleTime
                extractor.advance()
            }
            timesUs = times.copyOf(n).apply { sort() }
            check(n > 1) { "The video has no frames" }
        } catch (e: Exception) {
            extractor.release()
            throw e
        }
        taggedCaptureFps = runCatching {
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(file.path)
                r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toDoubleOrNull()
            } finally {
                r.release()
            }
        }.getOrNull()?.takeIf { it > 0 }
    }

    /** Decodes frames [first]..[last] in order. Frames the decoder skips are not delivered. */
    fun read(first: Int, last: Int, use: (index: Int, y: Plane, u: Plane, v: Plane, color: YuvColor) -> Unit) {
        decode(first, last) { i, image ->
            val (y, u, v) = planes(image)
            use(i, y, u, v, color)
        }
    }

    /**
     * Like [read], but calls [use] on the threads of [pool], for several frames at once and in any order. Decoding is much
     * faster than reading pixels, so this uses the cores that would otherwise wait. All calls are over when it returns.
     */
    fun readParallel(first: Int, last: Int, pool: ExecutorService, use: (index: Int, y: Plane, u: Plane, v: Plane, color: YuvColor) -> Unit) {
        this.pool = pool
        try {
            read(first, last, use)
            while (busy.isNotEmpty()) finishOldest()
        } finally {
            this.pool = null
            // The pictures belong to the decoder: nobody may still be reading them when it goes on or is closed.
            while (busy.isNotEmpty()) runCatching { finishOldest() }
        }
    }

    /** Waits for the oldest picture being read and gives it back to the decoder. Not to be interrupted, see above. */
    private fun finishOldest() {
        val (buffer, work) = busy.removeFirst()
        var interrupted = false
        try {
            while (true) try {
                work.get()
                break
            } catch (_: InterruptedException) {
                interrupted = true
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            }
        } finally {
            codec?.releaseOutputBuffer(buffer, false)
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    /** Frame [index] upright, at most [maxWidth] pixels wide before turning. */
    fun bitmap(index: Int, maxWidth: Int = 1280): Bitmap? {
        var out: Bitmap? = null
        decode(index, index) { _, image -> out = render(image, maxWidth) }
        return out
    }

    private fun decode(first: Int, last: Int, use: (Int, Image) -> Unit) {
        // Going on from here beats jumping back to a key frame when the target is just ahead.
        if (codec == null || ended || first <= position || first > position + 60) seek(first)
        while (position < last) {
            if (Thread.interrupted()) throw CancellationException()
            if (!step { i, image -> if (i in first..last) use(i, image) }) return
        }
    }

    private fun seek(index: Int) {
        // A decoder flushed right after its start would lose its setup data.
        codec?.flush() ?: run { codec = open() }
        extractor.seekTo(timesUs[index], MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        position = -1
        inputDone = false
        ended = false
    }

    /** Feeds the decoder and takes at most one picture; false at the end of the video. */
    private fun step(use: (Int, Image) -> Unit): Boolean {
        val c = codec!!
        while (busy.isNotEmpty() && (busy.size >= HELD || busy.first().second.isDone)) finishOldest()
        while (!inputDone) {
            val i = c.dequeueInputBuffer(0)
            if (i < 0) break
            val size = extractor.readSampleData(c.getInputBuffer(i)!!, 0)
            if (size < 0) {
                c.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                inputDone = true
            } else {
                c.queueInputBuffer(i, 0, size, extractor.sampleTime, 0)
                extractor.advance()
            }
        }
        val info = MediaCodec.BufferInfo()
        val o = c.dequeueOutputBuffer(info, 10_000)
        if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) color = color(c.outputFormat)
        if (o < 0) return true
        var retry = -1
        var handedOver = false
        try {
            if (info.size > 0) {
                val index = nearest(info.presentationTimeUs)
                val image = c.getOutputImage(o)
                if (image == null) {
                    check(!software) { "This phone cannot hand out decoded pictures" }
                    retry = index
                } else {
                    val p = pool
                    if (p == null) use(index, image) else {
                        busy += o to p.submit { use(index, image) }
                        handedOver = true
                    }
                    position = maxOf(position, index)
                }
            }
        } finally {
            if (!handedOver) c.releaseOutputBuffer(o, false)
        }
        if (retry >= 0) {
            // Some hardware decoders only output to a screen. Android's own decoder is slower but always readable.
            software = true
            while (busy.isNotEmpty()) finishOldest()
            c.release()
            codec = null
            seek(retry)
            return true
        }
        ended = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
        return !ended
    }

    private fun nearest(us: Long): Int {
        val i = timesUs.binarySearch(us)
        return if (i >= 0) i else (-i - 1).coerceAtMost(timesUs.size - 1)
    }

    private fun open(): MediaCodec {
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        // Ask for speed; not every decoder accepts it.
        for (rate in listOf(960, null)) {
            val c = if (software) MediaCodec.createByCodecName(softwareDecoder(mime)) else MediaCodec.createDecoderByType(mime)
            try {
                val f = MediaFormat.createVideoFormat(mime, size.width, size.height)
                for (key in listOf("csd-0", "csd-1", "csd-2")) format.getByteBuffer(key)?.let { f.setByteBuffer(key, it.duplicate()) }
                for (key in listOf(
                    MediaFormat.KEY_COLOR_FORMAT, MediaFormat.KEY_MAX_INPUT_SIZE, MediaFormat.KEY_PROFILE, MediaFormat.KEY_LEVEL,
                    MediaFormat.KEY_COLOR_STANDARD, MediaFormat.KEY_COLOR_RANGE, MediaFormat.KEY_COLOR_TRANSFER,
                )) format.int(key)?.let { f.setInteger(key, it) }
                if (rate != null) f.setInteger(MediaFormat.KEY_OPERATING_RATE, rate)
                c.configure(f, null, null, 0)
                c.start()
                return c
            } catch (e: Exception) {
                c.release()
                if (rate == null) throw IllegalStateException("This phone cannot decode the video ($mime)", e)
            }
        }
        error("unreachable")
    }

    private fun softwareDecoder(mime: String): String =
        MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.firstOrNull {
            !it.isEncoder && mime in it.supportedTypes.map(String::lowercase) &&
                if (Build.VERSION.SDK_INT >= 29) it.isSoftwareOnly else it.name.startsWith("OMX.google.") || it.name.startsWith("c2.android.")
        }?.name ?: error("This phone cannot hand out decoded pictures")

    private fun color(f: MediaFormat): YuvColor {
        val matrix = when (f.int(MediaFormat.KEY_COLOR_STANDARD)) {
            MediaFormat.COLOR_STANDARD_BT601_NTSC, MediaFormat.COLOR_STANDARD_BT601_PAL -> YuvMatrix.BT601
            MediaFormat.COLOR_STANDARD_BT2020 -> YuvMatrix.BT2020
            else -> YuvMatrix.BT709
        }
        return YuvColor(matrix, f.int(MediaFormat.KEY_COLOR_RANGE) == MediaFormat.COLOR_RANGE_FULL)
    }

    private fun planes(image: Image): List<Plane> {
        // 10-bit samples are two bytes, the high one second.
        val high = if (image.format == YCBCR_P010) 1 else 0
        val crop = image.cropRect
        return image.planes.mapIndexed { i, p ->
            val half = if (i == 0) 1 else 2
            Plane(p.buffer, p.rowStride, p.pixelStride, high + crop.top / half * p.rowStride + crop.left / half * p.pixelStride)
        }
    }

    private fun render(image: Image, maxWidth: Int): Bitmap {
        val w = image.cropRect.width()
        val h = image.cropRect.height()
        val outW = minOf(w, maxWidth)
        val outH = (outW.toLong() * h / w).toInt()
        val (yp, up, vp) = planes(image)
        val rowY = ByteArray((w - 1) * yp.pixelStride + 1)
        val rowU = ByteArray((w / 2 - 1) * up.pixelStride + 1)
        val rowV = ByteArray((w / 2 - 1) * vp.pixelStride + 1)
        val px = IntArray(outW * outH)
        // YUV to RGB is linear, so three probes of the converter give the whole matrix.
        val base = DoubleArray(3).also { color.bgr(128.0, 128.0, 128.0, it) }
        fun slope(y: Double, u: Double, v: Double) = DoubleArray(3).also { color.bgr(128 + y, 128 + u, 128 + v, it) }.let { p ->
            IntArray(3) { ((p[it] - base[it]) / 16 * 65536).toInt() }
        }
        val dy = slope(16.0, 0.0, 0.0)
        val du = slope(0.0, 16.0, 0.0)
        val dv = slope(0.0, 0.0, 16.0)
        fun row(p: Plane, r: Int, into: ByteArray) {
            val b = p.data.duplicate()
            b.position(r * p.rowStride + p.offset)
            b.get(into)
        }
        for (r in 0 until outH) {
            val sy = r * h / outH
            row(yp, sy, rowY)
            row(up, minOf(sy / 2, h / 2 - 1), rowU)
            row(vp, minOf(sy / 2, h / 2 - 1), rowV)
            for (x in 0 until outW) {
                val sx = x * w / outW
                val y = (rowY[sx * yp.pixelStride].toInt() and 255) - 128
                val cx = minOf(sx / 2, w / 2 - 1)
                val u = (rowU[cx * up.pixelStride].toInt() and 255) - 128
                val v = (rowV[cx * vp.pixelStride].toInt() and 255) - 128
                fun channel(c: Int) = (base[c].toInt() + ((dy[c] * y + du[c] * u + dv[c] * v) shr 16)).coerceIn(0, 255)
                px[r * outW + x] = -0x1000000 or (channel(2) shl 16) or (channel(1) shl 8) or channel(0)
            }
        }
        val flat = Bitmap.createBitmap(px, outW, outH, Bitmap.Config.ARGB_8888)
        if (rotation == 0) return flat
        return Bitmap.createBitmap(flat, 0, 0, outW, outH, Matrix().apply { postRotate(rotation.toFloat()) }, true)
    }

    override fun close() {
        runCatching { codec?.release() }
        extractor.release()
    }

    private fun MediaFormat.int(key: String) = if (containsKey(key)) getInteger(key) else null

    private companion object {
        /** Pictures taken from the decoder at a time. It has only a few to spare and stops when it runs out. */
        const val HELD = 4

        const val YCBCR_P010 = 54 // ImageFormat.YCBCR_P010, named from API 31 on
    }
}
