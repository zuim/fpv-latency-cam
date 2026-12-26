package org.fpvlatency.cam.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.text.TextUtils
import android.text.TextPaint
import org.fpvlatency.cam.AnalyzeActivity
import org.fpvlatency.cam.video.Analysis
import org.fpvlatency.core.Measurement
import org.fpvlatency.core.ReportInfo
import org.fpvlatency.core.fmt
import kotlin.math.abs
import kotlin.math.ceil

/** The result as one picture to post. */
object ReportImage {
    private const val W = 1080
    private const val M = 72f

    fun draw(m: Measurement, a: Analysis, info: ReportInfo): Bitmap {
        val stats = m.stats ?: error("There is nothing to report yet")
        val h = 1130 + info.setup.size * 44
        val bitmap = Bitmap.createBitmap(W, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bitmap)
        Ground().apply { setBounds(0, 0, W, h) }.draw(c)
        val right = W - M

        c.drawText(TextUtils.ellipsize(info.title, ink(56f, face = Fonts.race), right - M, TextUtils.TruncateAt.END).toString(), M, 104f, ink(56f, face = Fonts.race))
        c.drawText("Glass-to-glass latency. ${AnalyzeActivity.flown(stats.median)}", M, 150f, ink(28f, Ink.MUTED))

        val hero = ink(188f, face = Fonts.race).apply { shader = LinearGradient(M, 0f, M + measureText(fmt(stats.median)), 0f, Ink.GLOW, null, Shader.TileMode.CLAMP) }
        val number = fmt(stats.median)
        c.drawText(number, M, 328f, hero)
        val beside = M + hero.measureText(number) + 24
        c.drawText("ms median", beside, 328f, ink(44f, Ink.MUTED))
        m.full?.let { c.drawText("full change ${fmt(it.median)} ms", beside, 268f, ink(44f, face = Fonts.race)) }

        val tiles = listOf(
            "Mean" to "${fmt(stats.mean)} ms", "Range" to "${fmt(stats.min)} to ${fmt(stats.max)} ms",
            "Std dev" to "${fmt(stats.stdDev)} ms", "Flashes" to "${stats.n}",
        )
        val offsets = floatArrayOf(0f, 220f, 580f, 800f)
        tiles.forEachIndexed { i, (name, value) ->
            c.drawText(name, M + offsets[i], 392f, ink(26f, Ink.MUTED))
            c.drawText(value, M + offsets[i], 434f, ink(34f, face = Fonts.bold))
        }

        dots(c, m, M, 500f, right, 660f)

        val counted = m.readings.filter { it.counts }
        val typical = counted.minBy { abs(it.ms!! - stats.median) }
        c.drawText("A typical flash, ${fmt(typical.ms!!)} ms", M, 738f, ink(28f, face = Fonts.bold))
        var x = M
        for ((name, color) in listOf("Source" to Ink.SOURCE, "Display" to Ink.DISPLAY)) {
            c.drawRoundRect(x, 768f, x + 32, 774f, 3f, 3f, ink(1f, color))
            c.drawText(name, x + 44, 780f, ink(24f, Ink.MUTED))
            x += 44 + ink(24f).measureText(name) + 36
        }
        val room = maxOf(8f, (typical.display!! - typical.source) * 0.8f)
        TracePainter(2f, 2f).draw(
            c, M, 800f, right, 1010f, a.source, a.display, m.timing, listOf(typical),
            maxOf(typical.source - room, 0f), minOf(typical.display!! + room, a.source.size - 1f), null, null, zeroAt = typical.source,
        )

        var y = 1064f
        for ((k, v) in info.setup) {
            c.drawText(k, M, y, ink(26f, Ink.MUTED))
            c.drawText(TextUtils.ellipsize(v, ink(26f), right - M - 240, TextUtils.TruncateAt.END).toString(), M + 240, y, ink(26f))
            y += 44
        }
        c.drawText("Measured with FPV Latency Cam", M, y + 16, ink(22f, Ink.MUTED))
        return bitmap
    }

    /** Every counted flash as a dot on a ms axis that starts at zero; equal readings stack. */
    private fun dots(c: Canvas, m: Measurement, left: Float, top: Float, right: Float, bottom: Float) {
        c.drawText("Every flash", left, top, ink(28f, face = Fonts.bold))
        val stats = m.stats!!
        val step = listOf(5, 10, 20, 50, 100, 200, 500, 1000).first { stats.max * 1.1 / it <= 8 || it == 1000 }
        val end = maxOf(ceil(stats.max * 1.05 / step) * step, step.toDouble())
        val axis = bottom - 40
        fun x(ms: Double) = left + (ms / end * (right - left)).toFloat()
        val hair = ink(1f, Ink.LINE).apply { strokeWidth = 2f }
        c.drawLine(left, axis, right, axis, hair)
        var t = 0
        while (t <= end) {
            val s = if (t == 0) "0 ms" else "$t"
            val p = ink(24f, Ink.MUTED)
            c.drawText(s, (x(t.toDouble()) - p.measureText(s) / 2).coerceIn(left, right - p.measureText(s)), bottom, p)
            t += step
        }
        val groups = m.readings.filter { it.counts }.groupBy { it.frames }
        val pitch = minOf(18f, (axis - top - 32) / groups.values.maxOf { it.size })
        for (g in groups.values) g.forEachIndexed { i, r ->
            c.drawCircle(x(r.ms!!), axis - 12 - i * pitch, minOf(8f, maxOf(pitch / 2 - 1, 3f)), ink(1f, Ink.DISPLAY))
        }
    }

    private fun ink(size: Float, color: Int = Ink.TEXT, face: Typeface = Fonts.medium) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = size
        this.color = color
        typeface = face
    }
}
