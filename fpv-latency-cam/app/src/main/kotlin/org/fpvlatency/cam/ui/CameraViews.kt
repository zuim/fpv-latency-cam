package org.fpvlatency.cam.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import org.fpvlatency.core.Region

/** Where source and display best sit in the picture. The camera's boxes start there, and so do those of imported clips. */
object Framing {
    val SOURCE = Region(0.10, 0.24, 0.40, 0.70)
    val DISPLAY = Region(0.60, 0.24, 0.90, 0.70)
}

/**
 * The camera's frame marks: a box for the source, one for the display, and the level line between them. The boxes
 * can be dragged into place, small ones after a closer look: that enlarges [preview] on the screen and leaves the
 * recording alone.
 */
class HudView(context: Context, private val preview: View) : BoxView(context) {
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
    var recording = false
        set(v) {
            // The whole picture while recording, so that nothing slips out of it unseen.
            if (v && !field) zoomTo(null)
            field = v
            invalidate()
        }

    override val locked get() = recording
    override val closest get() = 8f

    override fun onLook() {
        preview.pivotX = 0f
        preview.pivotY = 0f
        preview.scaleX = zoom
        preview.scaleY = zoom
        preview.translationX = panX
        preview.translationY = panY
    }

    override fun onDraw(canvas: Canvas) {
        place()
        val area = boxes.area
        corners(canvas, source, Ink.SOURCE, "SOURCE")
        corners(canvas, display, Ink.DISPLAY, "DISPLAY")
        line.color = 0x60FFFFFF
        val y = area.top + area.height() * source.centerY.toFloat()
        val from = area.left + area.width() * minOf(source.right, display.right).toFloat() + 12 * d
        val to = area.left + area.width() * maxOf(source.left, display.left).toFloat() - 12 * d
        if (to > from) canvas.drawLine(from, y, to, y, line)
        if (zoom > 1f) {
            val note = "${"%.0f".format(zoom)}× closer · double-tap for all"
            tag(canvas, note, width - text.measureText(note) - 24 * d, 12 * d + text.textSize * 1.15f)
        }
        if (recording) {
            line.color = Ink.RECORD
            val m = d
            canvas.drawRect(m, m, width - m, height - m, line)
        }
    }

    private fun corners(canvas: Canvas, r: Region, color: Int, name: String) {
        val box = boxes.place(r)
        line.color = color
        val a = minOf(18 * d, box.width() / 3, box.height() / 3)
        for ((x, sx) in listOf(box.left to 1, box.right to -1)) for ((y, sy) in listOf(box.top to 1, box.bottom to -1)) {
            canvas.drawLine(x, y, x + sx * a, y, line)
            canvas.drawLine(x, y, x, y + sy * a, line)
        }
        tag(canvas, name, box.left, box.top - 8 * d)
    }

    private fun tag(canvas: Canvas, name: String, x: Float, y: Float) {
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
