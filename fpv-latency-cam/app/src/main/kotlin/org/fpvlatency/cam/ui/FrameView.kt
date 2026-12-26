package org.fpvlatency.cam.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import org.fpvlatency.core.Region

/** One video frame with the two boxes on it. */
class FrameView(context: Context) : BoxView(context) {
    var bitmap: Bitmap? = null
        set(v) {
            val resized = v?.width != field?.width || v?.height != field?.height
            field = v
            if (resized) requestLayout()
            invalidate()
        }
    /** What the clock at the bottom of the picture says. */
    var stamp = ""
        set(v) { field = v; invalidate() }

    override val closest get() = 12f
    override val shape get() = bitmap?.let { it.width.toFloat() / it.height } ?: (16f / 9)

    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = context.dp(2).toFloat() }
    private val solid = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ink.TEXT; textSize = 14 * resources.displayMetrics.scaledDensity; typeface = Fonts.race }
    private val picture = Paint(Paint.FILTER_BITMAP_FLAG)

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val w = MeasureSpec.getSize(widthSpec)
        val b = bitmap
        val ratio = if (b == null) 9f / 16 else b.height.toFloat() / b.width
        var h = (w * ratio).toInt()
        if (MeasureSpec.getMode(heightSpec) != MeasureSpec.UNSPECIFIED) h = minOf(h, MeasureSpec.getSize(heightSpec))
        setMeasuredDimension(w, minOf(h, resources.displayMetrics.heightPixels * 2 / 5)) // room for the results below
    }

    override fun onDraw(canvas: Canvas) {
        place()
        bitmap?.let { canvas.drawBitmap(it, null, boxes.area, picture) }
        draw(canvas, source, Ink.SOURCE, "Source")
        draw(canvas, display, Ink.DISPLAY, "Display")
        if (stamp.isEmpty()) return
        val h = text.textSize * 1.5f
        val w = text.measureText(stamp) + h / 2
        solid.color = 0xCC0B0D13.toInt()
        canvas.drawRoundRect(h / 4, height - h * 1.25f, h / 4 + w, height - h / 4, h / 4, h / 4, solid)
        canvas.drawText(stamp, h / 2, height - h * 0.55f, text)
    }

    private fun draw(canvas: Canvas, r: Region, color: Int, name: String) {
        val box = boxes.place(r)
        outline.color = color
        solid.color = color
        canvas.drawRect(box, outline)
        val dot = context.dp(5).toFloat()
        for (x in floatArrayOf(box.left, box.right)) for (y in floatArrayOf(box.top, box.bottom)) canvas.drawCircle(x, y, dot, solid)
        val h = text.textSize * 1.5f
        val w = text.measureText(name) + h / 2
        val x = box.left.coerceIn(0f, maxOf(width - w, 0f))
        val y = (if (box.top - h - dot > 0) box.top - h - dot else box.bottom + dot).coerceIn(0f, maxOf(height - h, 0f))
        solid.color = 0xCC0B0D13.toInt()
        canvas.drawRoundRect(x, y, x + w, y + h, h / 4, h / 4, solid)
        solid.color = color
        canvas.drawRect(x, y, x + h / 8, y + h, solid)
        canvas.drawText(name, x + h / 4, y + h * 0.7f, text)
    }
}
