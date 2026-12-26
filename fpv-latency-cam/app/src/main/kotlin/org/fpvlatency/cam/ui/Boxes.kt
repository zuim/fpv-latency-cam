package org.fpvlatency.cam.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.RectF
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import org.fpvlatency.core.Region
import kotlin.math.hypot

/** The boxes on source and display, and how a finger moves them. [area] is where the whole picture is on screen. */
class Boxes(context: Context) {
    var source = Framing.SOURCE
    var display = Framing.DISPLAY
    val area = RectF()

    private enum class Grab { MOVE, TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT }
    private var grab: Grab? = null
    private var onSource = true
    private val reach = context.dp(26).toFloat()
    private val box = RectF()

    fun place(r: Region): RectF = box.apply {
        set(
            area.left + r.left.toFloat() * area.width(), area.top + r.top.toFloat() * area.height(),
            area.left + r.right.toFloat() * area.width(), area.top + r.bottom.toFloat() * area.height(),
        )
    }

    /** Takes hold of a corner or of a whole box near the finger; false when there is none. */
    fun grab(x: Float, y: Float): Boolean {
        grab = null
        var best = reach
        for (isSource in listOf(true, false)) {
            place(if (isSource) source else display)
            // Inside a small box the corners leave room, so that it can always be moved by its middle.
            val limit = if (box.contains(x, y)) minOf(reach, minOf(box.width(), box.height()) / 3) else reach
            val corners = listOf(
                Grab.TOP_LEFT to hypot(x - box.left, y - box.top), Grab.TOP_RIGHT to hypot(x - box.right, y - box.top),
                Grab.BOTTOM_LEFT to hypot(x - box.left, y - box.bottom), Grab.BOTTOM_RIGHT to hypot(x - box.right, y - box.bottom),
            )
            for ((g, d) in corners) if (d < limit && d < best) {
                best = d
                grab = g
                onSource = isSource
            }
        }
        if (grab == null) for (isSource in listOf(true, false)) if (grab == null && place(if (isSource) source else display).contains(x, y)) {
            onSource = isSource
            grab = Grab.MOVE
        }
        return grab != null
    }

    fun release() {
        grab = null
    }

    /** Moves what is held by so many screen pixels; false when nothing changed. */
    fun drag(dx: Float, dy: Float): Boolean {
        val g = grab ?: return false
        val r = if (onSource) source else display
        val x = (dx / area.width()).toDouble()
        val y = (dy / area.height()).toDouble()
        val next = when (g) {
            Grab.MOVE -> r.moved(x, y)
            Grab.TOP_LEFT -> r.copy(left = (r.left + x).coerceIn(0.0, r.right - MIN), top = (r.top + y).coerceIn(0.0, r.bottom - MIN))
            Grab.TOP_RIGHT -> r.copy(right = (r.right + x).coerceIn(r.left + MIN, 1.0), top = (r.top + y).coerceIn(0.0, r.bottom - MIN))
            Grab.BOTTOM_LEFT -> r.copy(left = (r.left + x).coerceIn(0.0, r.right - MIN), bottom = (r.bottom + y).coerceIn(r.top + MIN, 1.0))
            Grab.BOTTOM_RIGHT -> r.copy(right = (r.right + x).coerceIn(r.left + MIN, 1.0), bottom = (r.bottom + y).coerceIn(r.top + MIN, 1.0))
        }
        if (next == r) return false
        if (onSource) source = next else display = next
        return true
    }

    private companion object { const val MIN = 0.015 }
}

/**
 * A picture with the two boxes on it. Drag a box or its corners; pinch or double-tap to look closer, and drag beside
 * the boxes to look elsewhere.
 */
abstract class BoxView(context: Context) : View(context) {
    protected val boxes = Boxes(context)
    var source
        get() = boxes.source
        set(v) { boxes.source = v; invalidate() }
    var display
        get() = boxes.display
        set(v) { boxes.display = v; invalidate() }

    /** Called when a finger that changed a box is lifted. */
    var onRegions: () -> Unit = {}

    protected var zoom = 1f
        private set
    protected var panX = 0f
        private set
    protected var panY = 0f
        private set

    /** The closest look. */
    protected abstract val closest: Float

    /** Whether fingers do nothing for now. */
    protected open val locked get() = false

    private var held = false
    private var lastX = 0f
    private var lastY = 0f
    private var changed = false

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        private var x = 0f
        private var y = 0f

        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            x = d.focusX
            y = d.focusY
            return true
        }

        override fun onScale(d: ScaleGestureDetector): Boolean {
            // What was between the fingers stays between them, also when both move.
            look((zoom * d.scaleFactor).coerceIn(1f, closest), x, y, d.focusX, d.focusY)
            x = d.focusX
            y = d.focusY
            return true
        }
    }).apply { isQuickScaleEnabled = false } // a double tap has its own meaning here

    private val taps = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (zoom > 1f) zoomTo(null) else look(minOf(DOUBLE_TAP, closest), e.x, e.y, width / 2f, height / 2f)
            return true
        }
    })

    /** Zooms to [next] so that what is at one point comes to lie at another. */
    private fun look(next: Float, fromX: Float, fromY: Float, toX: Float, toY: Float) {
        val f = next / zoom
        panX = toX - (fromX - panX) * f
        panY = toY - (fromY - panY) * f
        zoom = next
        clampPan()
    }

    /** Fills a good part of the view with [r]; null shows the whole picture. */
    fun zoomTo(r: Region?) {
        zoom = 1f
        panX = 0f
        panY = 0f
        if (r != null) {
            place()
            val at = boxes.place(r)
            zoom = minOf(0.45f * width / at.width(), 0.45f * height / at.height()).coerceIn(1f, closest)
            panX = width / 2f - at.centerX() * zoom
            panY = height / 2f - at.centerY() * zoom
        }
        clampPan()
    }

    private fun clampPan() {
        panX = panX.coerceIn(width * (1 - zoom), 0f)
        panY = panY.coerceIn(height * (1 - zoom), 0f)
        onLook()
        invalidate()
    }

    /** Called when zoom or pan changed. */
    protected open fun onLook() = Unit

    /** Width over height of the picture; it is centred in the view. */
    protected open val shape get() = width.toFloat() / maxOf(height, 1)

    /** Works out where the picture is on screen. */
    protected fun place() {
        val w = minOf(width.toFloat(), height * shape)
        val h = w / shape
        val x = (width - w) / 2
        val y = (height - h) / 2
        boxes.area.set(panX + x * zoom, panY + y * zoom, panX + (x + w) * zoom, panY + (y + h) * zoom)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (locked) {
            held = false
            boxes.release()
            return false
        }
        pinch.onTouchEvent(e)
        taps.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                changed = false
                place()
                held = boxes.grab(e.x, e.y)
                // The page may scroll only when the finger took nothing here.
                parent.requestDisallowInterceptTouchEvent(held || zoom > 1f)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                held = false
                boxes.release()
                parent.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> if (e.pointerCount == 1 && !pinch.isInProgress) {
                val dx = e.x - lastX
                val dy = e.y - lastY
                if (held) {
                    if (boxes.drag(dx, dy)) {
                        changed = true
                        invalidate()
                    }
                } else if (zoom > 1f) {
                    panX += dx
                    panY += dy
                    clampPan()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                held = false
                boxes.release()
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

    private companion object { const val DOUBLE_TAP = 4f }
}
