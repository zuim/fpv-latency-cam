package org.fpvlatency.cam.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.view.View

/** What the app measures, as a moving picture: the source flashes, the display follows a moment later. */
class ScopeView(context: Context) : View(context) {
    private val d = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3 * d
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val grid = Paint().apply { color = Ink.LINE; strokeWidth = maxOf(1f, d / 2) }
    private val path = Path()
    private val start = System.nanoTime()

    init {
        contentDescription = "The source flashes, the display follows"
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val moving = animated()
        val t = if (moving) (System.nanoTime() - start) / 1e9f else 0.9f
        val period = w * 0.62f
        val shift = (t * w * 0.22f) % period
        val lag = w * 0.12f

        val step = h / 4
        for (i in 0..4) canvas.drawLine(0f, i * step, w, i * step, grid)
        var x = w - (t * w * 0.22f) % step
        while (x > 0) {
            canvas.drawLine(x, 0f, x, h, grid)
            x -= step
        }

        val top = h * 0.2f
        val bottom = h * 0.8f
        // The time between the two edges, which is what the app is about.
        var edge = -2 * period - shift
        while (edge < w) {
            fill.shader = LinearGradient(edge, 0f, edge + lag, 0f, 0x55338CED, 0x55E76624, Shader.TileMode.CLAMP)
            canvas.drawRect(edge, top, edge + lag, bottom, fill)
            edge += period / 2
        }
        wave(canvas, w, period, shift, 0f, top, bottom, Ink.SOURCE)
        wave(canvas, w, period, shift, lag, top, bottom, Ink.DISPLAY)
        if (moving && isShown) postInvalidateOnAnimation()
    }

    private fun wave(canvas: Canvas, w: Float, period: Float, shift: Float, lag: Float, top: Float, bottom: Float, color: Int) {
        path.rewind()
        var x = -2 * period - shift + lag
        path.moveTo(x, bottom)
        while (x < w + period) {
            path.lineTo(x, top)
            path.lineTo(x + period / 2, top)
            path.lineTo(x + period / 2, bottom)
            path.lineTo(x + period, bottom)
            x += period
        }
        line.color = color
        line.setShadowLayer(10 * d, 0f, 0f, color)
        canvas.drawPath(path, line)
    }
}
