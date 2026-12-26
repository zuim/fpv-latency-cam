package org.fpvlatency.cam.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import org.fpvlatency.core.Region
import kotlin.math.hypot

/** One video frame with the two regions on it. Drag a region or its corners; pinch to zoom. */
class FrameView(context: Context) : View(context) {
    var bitmap: Bitmap? = null
        set(v) {
            val shape = v?.width != field?.width || v?.height != field?.height
            field = v
            if (shape) requestLayout()
            invalidate()
        }
    var source = Framing.SOURCE
        set(v) { field = v; invalidate() }
    var display = Framing.DISPLAY
        set(v) { field = v; invalidate() }

    /** Called when a finger that changed a region is lifted. */
    var onRegions: () -> Unit = {}

    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f
    private val area = RectF()
    private val box = RectF()

    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = context.dp(2).toFloat() }
    private val solid = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ink.TEXT; textSize = 14 * resources.displayMetrics.scaledDensity; typeface = Fonts.race }
    private val picture = Paint(Paint.FILTER_BITMAP_FLAG)

    private enum class Grab { MOVE, TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT }
    private var grab: Grab? = null
    private var onSource = true
    private var lastX = 0f
    private var lastY = 0f
    private var changed = false

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            val next = (zoom * d.scaleFactor).coerceIn(1f, 8f)
            val f = next / zoom
            panX = d.focusX - (d.focusX - panX) * f
            panY = d.focusY - (d.focusY - panY) * f
            zoom = next
            clampPan()
            return true
        }
    })

    private fun clampPan() {
        panX = panX.coerceIn(width * (1 - zoom), 0f)
        panY = panY.coerceIn(height * (1 - zoom), 0f)
        invalidate()
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val w = MeasureSpec.getSize(widthSpec)
        val b = bitmap
        val ratio = if (b == null) 9f / 16 else b.height.toFloat() / b.width
        var h = (w * ratio).toInt()
        if (MeasureSpec.getMode(heightSpec) != MeasureSpec.UNSPECIFIED) h = minOf(h, MeasureSpec.getSize(heightSpec))
        setMeasuredDimension(w, minOf(h, resources.displayMetrics.heightPixels * 2 / 5)) // room for the results below
    }

    /** Where the picture is on screen. */
    private fun place() {
        val b = bitmap
        val ratio = if (b == null) 16f / 9 else b.width.toFloat() / b.height
        val w = minOf(width.toFloat(), height * ratio)
        val h = w / ratio
        val x = (width - w) / 2
        val y = (height - h) / 2
        area.set(panX + x * zoom, panY + y * zoom, panX + (x + w) * zoom, panY + (y + h) * zoom)
    }

    private fun place(r: Region) = box.apply {
        set(
            area.left + r.left.toFloat() * area.width(), area.top + r.top.toFloat() * area.height(),
            area.left + r.right.toFloat() * area.width(), area.top + r.bottom.toFloat() * area.height(),
        )
    }

    override fun onDraw(canvas: Canvas) {
        place()
        bitmap?.let { canvas.drawBitmap(it, null, area, picture) }
        draw(canvas, source, Ink.SOURCE, "Source")
        draw(canvas, display, Ink.DISPLAY, "Display")
    }

    private fun draw(canvas: Canvas, r: Region, color: Int, name: String) {
        place(r)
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

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        pinch.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                changed = false
                grab = find(e.x, e.y)
                // The page may scroll only when the finger took nothing here.
                parent.requestDisallowInterceptTouchEvent(grab != null || zoom > 1f)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                grab = null
                parent.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> if (e.pointerCount == 1 && !pinch.isInProgress) {
                val dx = e.x - lastX
                val dy = e.y - lastY
                if (grab != null) drag(dx / area.width(), dy / area.height()) else if (zoom > 1f) {
                    panX += dx
                    panY += dy
                    clampPan()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                grab = null
                if (changed) onRegions()
                changed = false
            }
        }
        // After a finger lifts, go on from the one that stays.
        val keep = if (e.actionMasked == MotionEvent.ACTION_POINTER_UP && e.actionIndex == 0) 1 else 0
        lastX = e.getX(keep)
        lastY = e.getY(keep)
        return true
    }

    private fun find(x: Float, y: Float): Grab? {
        place()
        val reach = context.dp(26).toFloat()
        var best = reach
        var found: Grab? = null
        for (isSource in listOf(true, false)) {
            place(if (isSource) source else display)
            val corners = listOf(
                Grab.TOP_LEFT to hypot(x - box.left, y - box.top), Grab.TOP_RIGHT to hypot(x - box.right, y - box.top),
                Grab.BOTTOM_LEFT to hypot(x - box.left, y - box.bottom), Grab.BOTTOM_RIGHT to hypot(x - box.right, y - box.bottom),
            )
            for ((g, d) in corners) if (d < best) {
                best = d
                found = g
                onSource = isSource
            }
        }
        if (found != null) return found
        for (isSource in listOf(true, false)) if (place(if (isSource) source else display).contains(x, y)) {
            onSource = isSource
            return Grab.MOVE
        }
        return null
    }

    private fun drag(dx: Float, dy: Float) {
        val r = if (onSource) source else display
        val x = dx.toDouble()
        val y = dy.toDouble()
        val min = 0.015
        val next = when (grab!!) {
            Grab.MOVE -> r.moved(x, y)
            Grab.TOP_LEFT -> r.copy(left = (r.left + x).coerceIn(0.0, r.right - min), top = (r.top + y).coerceIn(0.0, r.bottom - min))
            Grab.TOP_RIGHT -> r.copy(right = (r.right + x).coerceIn(r.left + min, 1.0), top = (r.top + y).coerceIn(0.0, r.bottom - min))
            Grab.BOTTOM_LEFT -> r.copy(left = (r.left + x).coerceIn(0.0, r.right - min), bottom = (r.bottom + y).coerceIn(r.top + min, 1.0))
            Grab.BOTTOM_RIGHT -> r.copy(right = (r.right + x).coerceIn(r.left + min, 1.0), bottom = (r.bottom + y).coerceIn(r.top + min, 1.0))
        }
        if (next == r) return
        if (onSource) source = next else display = next
        changed = true
    }
}
