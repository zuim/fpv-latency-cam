package org.fpvlatency.cam.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import org.fpvlatency.core.Region

/** Where source and display best sit in the picture. New clips start with their boxes there. */
object Framing {
    val SOURCE = Region(0.10, 0.24, 0.40, 0.70)
    val DISPLAY = Region(0.60, 0.24, 0.90, 0.70)
}

/** The camera's frame marks: a place for the source, one for the display, and the level line between them. */
class HudView(context: Context) : View(context) {
    private val d = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2 * d
        strokeCap = Paint.Cap.ROUND
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 14 * resources.displayMetrics.scaledDensity
        typeface = Fonts.race
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val plate = RectF()
    private val box = RectF()

    var recording = false
        set(v) { field = v; invalidate() }

    override fun onDraw(canvas: Canvas) {
        corners(canvas, Framing.SOURCE, Ink.SOURCE, "SOURCE")
        corners(canvas, Framing.DISPLAY, Ink.DISPLAY, "DISPLAY")
        line.color = 0x60FFFFFF
        val y = height * Framing.SOURCE.centerY.toFloat()
        canvas.drawLine(width * 0.46f, y, width * 0.49f, y, line)
        canvas.drawLine(width * 0.51f, y, width * 0.54f, y, line)
        if (recording) {
            line.color = Ink.RECORD
            val m = d
            canvas.drawRect(m, m, width - m, height - m, line)
        }
    }

    private fun corners(canvas: Canvas, r: Region, color: Int, name: String) {
        box.set(width * r.left.toFloat(), height * r.top.toFloat(), width * r.right.toFloat(), height * r.bottom.toFloat())
        line.color = color
        val a = 18 * d
        for ((x, sx) in listOf(box.left to 1, box.right to -1)) for ((y, sy) in listOf(box.top to 1, box.bottom to -1)) {
            canvas.drawLine(x, y, x + sx * a, y, line)
            canvas.drawLine(x, y, x, y + sy * a, line)
        }
        val x = box.left
        val y = box.top - 8 * d
        plate.set(x, y - text.textSize * 1.15f, x + text.measureText(name) + 14 * d, y + text.textSize * 0.3f)
        fill.color = 0xB00B0D13.toInt()
        canvas.drawRoundRect(plate, 5 * d, 5 * d, fill)
        text.color = Ink.TEXT
        canvas.drawText(name, x + 7 * d, y - text.textSize * 0.08f, text)
    }
}

/** The shutter: a red dot that turns into a square, in a ring that fills while the recording runs. */
class ShutterView(context: Context, private val seconds: Int) : View(context) {
    private val d = resources.displayMetrics.density
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 5 * d; strokeCap = Paint.Cap.ROUND }
    private val core = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ink.RECORD }
    private val box = RectF()
    private var shape = 0f

    /** Start of the recording in elapsed nanoseconds, 0 when none runs. */
    private var since = 0L

    init {
        isClickable = true
        isFocusable = true
        contentDescription = "Record"
    }

    fun recording(on: Boolean) {
        if (on == (since != 0L)) return
        since = if (on) System.nanoTime() else 0
        contentDescription = if (on) "Stop recording" else "Record"
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val r = minOf(width, height) / 2f - 5 * d
        val x = width / 2f
        val y = height / 2f
        ring.color = 0x55FFFFFF
        canvas.drawCircle(x, y, r, ring)
        if (since != 0L) {
            ring.color = Ink.RECORD
            box.set(x - r, y - r, x + r, y + r)
            canvas.drawArc(box, -90f, ((System.nanoTime() - since) / 1e9f / seconds).coerceAtMost(1f) * 360, false, ring)
        }
        val goal = if (since != 0L) 1f else 0f
        shape = if (animated()) shape + (goal - shape) * 0.25f else goal
        val size = r * (0.78f - 0.34f * shape)
        box.set(x - size, y - size, x + size, y + size)
        val corner = size * (1 - 0.7f * shape)
        canvas.drawRoundRect(box, corner, corner, core)
        if (since != 0L || kotlin.math.abs(goal - shape) > 0.01f) postInvalidateOnAnimation()
    }
}
