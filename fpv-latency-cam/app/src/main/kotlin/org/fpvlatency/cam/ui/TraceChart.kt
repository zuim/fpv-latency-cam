package org.fpvlatency.cam.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import org.fpvlatency.core.Reading
import org.fpvlatency.core.Timing
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** Draws both brightness traces over frames [from]..[to], each as a share of its own range. */
class TracePainter(private val density: Float, scaled: Float) {
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2 * density
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val hair = Paint().apply { color = Ink.LINE; strokeWidth = maxOf(1f, density / 2) }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ink.MUTED; textSize = 11 * scaled }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 7 * density
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()

    fun draw(
        canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float,
        source: FloatArray, display: FloatArray, timing: Timing, readings: List<Reading>,
        from: Float, to: Float, selected: Int?, playhead: Int?, zeroAt: Int = 0,
    ) {
        val plotTop = top + 8 * density
        val plotBottom = bottom - text.textSize * 1.7f
        fun x(frame: Float) = left + (frame - from) / (to - from) * (right - left)
        val ranges = listOf(source, display).map { range(it) }
        fun y(v: Float, r: Pair<Float, Float>) = plotBottom - (v - r.first) / (r.second - r.first) * (plotBottom - plotTop)

        for (share in 0..2) {
            val g = plotBottom - share / 2f * (plotBottom - plotTop)
            canvas.drawLine(left, g, right, g, hair)
        }
        ticks(canvas, timing, from, to, zeroAt, left, right, bottom - text.textSize * 0.3f, ::x)

        canvas.save()
        canvas.clipRect(left, top, right, plotBottom + 6 * density)
        playhead?.let { hair.color = Ink.TEXT; canvas.drawLine(x(it.toFloat()), plotTop, x(it.toFloat()), plotBottom, hair); hair.color = Ink.LINE }
        listOf(source to Ink.SOURCE, display to Ink.DISPLAY).forEachIndexed { k, (trace, color) ->
            line.color = color
            trace(trace, from, to, right - left, ::x) { y(it, ranges[k]) }
            glow.color = color and 0x00FFFFFF or 0x30000000
            canvas.drawPath(path, glow)
            canvas.drawPath(path, line)
        }
        for (r in readings) {
            if (r.source > to + 1 || (r.display ?: r.source) < from - 1) continue
            val strong = r.key == selected
            fun dot(frame: Int, color: Int, trace: FloatArray, range: Pair<Float, Float>) {
                val cx = x(frame.toFloat())
                val cy = y(trace[frame.coerceIn(trace.indices)], range)
                fill.color = Ink.SURFACE
                canvas.drawCircle(cx, cy, (if (strong) 8 else 6) * density, fill)
                fill.color = if (r.excluded) Ink.MUTED else color
                canvas.drawCircle(cx, cy, (if (strong) 6 else 4) * density, fill)
            }
            dot(r.source, Ink.SOURCE, source, ranges[0])
            r.display?.let { dot(it, Ink.DISPLAY, display, ranges[1]) }
        }
        canvas.restore()
    }

    /** One point per frame, or the lowest and highest of each pixel column when there are more frames than that. */
    private fun trace(v: FloatArray, from: Float, to: Float, width: Float, x: (Float) -> Float, y: (Float) -> Float) {
        path.rewind()
        val a = floor(from).toInt().coerceIn(v.indices)
        val b = ceil(to).toInt().coerceIn(v.indices)
        val step = maxOf(1, ((b - a) / width * 2).toInt())
        var i = a
        var first = true
        fun add(frame: Int) {
            if (first) path.moveTo(x(frame.toFloat()), y(v[frame])) else path.lineTo(x(frame.toFloat()), y(v[frame]))
            first = false
        }
        while (i <= b) {
            if (step == 1) add(i) else {
                val end = minOf(i + step - 1, b)
                val lo = (i..end).minBy { v[it] }
                val hi = (i..end).maxBy { v[it] }
                add(minOf(lo, hi))
                if (lo != hi) add(maxOf(lo, hi))
            }
            i += step
        }
    }

    private fun ticks(c: Canvas, t: Timing, from: Float, to: Float, zeroAt: Int, left: Float, right: Float, y: Float, x: (Float) -> Float) {
        val spanMs = (to - from) * t.frameMs
        if (spanMs <= 0) return
        val step = STEPS.first { spanMs / it <= 5 || it == STEPS.last() }
        val zero = zeroAt * t.frameMs
        var k = ceil((from * t.frameMs - zero) / step).toInt()
        while (true) {
            val ms = k * step
            val at = x(((ms + zero) / t.frameMs).toFloat())
            if (at > right) break
            val s = if (step >= 1000) "${(ms / 1000).roundToInt()} s" else "${ms.roundToInt()} ms"
            val w = text.measureText(s)
            c.drawText(s, (at - w / 2).coerceIn(left, right - w), y, text)
            k++
        }
    }

    private fun range(v: FloatArray): Pair<Float, Float> {
        val lo = v.minOrNull() ?: 0f
        val hi = v.maxOrNull() ?: 1f
        return lo to maxOf(hi, lo + 1)
    }

    private companion object {
        val STEPS = listOf(5.0, 10.0, 20.0, 50.0, 100.0, 200.0, 500.0, 1000.0, 2000.0, 5000.0, 10000.0, 30000.0, 60000.0, 300000.0)
    }
}

/** The brightness of both regions over the clip. Pinch and drag to look closer, tap a flash to pick it. */
class TraceChart(context: Context) : View(context) {
    private val painter = TracePainter(resources.displayMetrics.density, resources.displayMetrics.scaledDensity)
    private var source = FloatArray(0)
    private var display = FloatArray(0)
    private var timing: Timing? = null
    private var readings: List<Reading> = emptyList()
    private var from = 0f
    private var to = 1f
    var selected: Int? = null
        private set
    var playhead = 0
        set(v) { field = v; invalidate() }
    var onPick: (Reading) -> Unit = {}

    fun set(source: FloatArray, display: FloatArray, timing: Timing) {
        this.source = source
        this.display = display
        this.timing = timing
        showAll()
    }

    fun set(readings: List<Reading>, selected: Int?) {
        this.readings = readings
        this.selected = selected
        invalidate()
    }

    fun showAll() = window(0f, maxOf(source.size - 1, 1).toFloat())

    /** Shows one flash with room around it. */
    fun zoomTo(r: Reading) {
        val end = r.display ?: (r.source + 20)
        val room = maxOf(10f, (end - r.source) * 0.8f)
        window(r.source - room, end + room)
    }

    private fun window(a: Float, b: Float) {
        val max = maxOf(source.size - 1, 1).toFloat()
        val span = (b - a).coerceIn(minOf(12f, max), max)
        from = a.coerceIn(0f, max - span)
        to = from + span
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val t = timing ?: return
        if (source.isEmpty()) return
        painter.draw(canvas, 0f, 0f, width.toFloat(), height.toFloat(), source, display, t, readings, from, to, selected, playhead)
    }

    private fun frame(x: Float) = from + x / width * (to - from)

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            val at = frame(d.focusX)
            val f = 1 / d.scaleFactor
            window(at - (at - from) * f, at + (to - at) * f)
            return true
        }
    })
    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onScroll(a: MotionEvent?, b: MotionEvent, dx: Float, dy: Float): Boolean {
            if (abs(dx) > abs(dy)) parent.requestDisallowInterceptTouchEvent(true)
            val shift = dx / width * (to - from)
            window(from + shift, to + shift)
            return true
        }

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            val at = frame(e.x)
            readings.minByOrNull { abs((it.source + (it.display ?: it.source)) / 2f - at) }?.let(onPick)
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            showAll()
            return true
        }
    })

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.pointerCount > 1) parent.requestDisallowInterceptTouchEvent(true)
        pinch.onTouchEvent(e)
        if (!pinch.isInProgress) gestures.onTouchEvent(e)
        return true
    }
}
