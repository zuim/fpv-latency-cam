package org.fpvlatency.cam.ui

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import org.fpvlatency.cam.R

/** The app's few colours. Source and display keep their colour everywhere; the signal runs from one to the other. */
object Ink {
    const val SURFACE = 0xFF0B0D13.toInt()
    const val CARD = 0xFF151922.toInt()
    const val RAISED = 0xFF222836.toInt()
    const val LINE = 0xFF2C3344.toInt()
    const val TEXT = 0xFFF2F4F8.toInt()
    const val MUTED = 0xFF9CA5B7.toInt()
    const val SOURCE = 0xFF338CED.toInt()
    const val DISPLAY = 0xFFE76624.toInt()
    const val WARNING = 0xFFF5B83D.toInt()
    const val RECORD = 0xFFF03A3E.toInt()

    /** From source to display, dark enough for white text. */
    val SIGNAL = intArrayOf(0xFF2272DC.toInt(), 0xFF8B45D8.toInt(), 0xFFD2501B.toInt())

    /** The same run for big numbers on the dark ground. */
    val GLOW = intArrayOf(0xFF6DB1FF.toInt(), 0xFFC48BFF.toInt(), 0xFFFF8A4C.toInt())
}

object Fonts {
    /** For names and numbers that should look fast. */
    lateinit var race: Typeface private set
    lateinit var bold: Typeface private set
    lateinit var medium: Typeface private set

    fun load(context: Context) {
        if (::race.isInitialized) return
        race = context.resources.getFont(R.font.barlow_condensed_semibolditalic)
        bold = context.resources.getFont(R.font.barlow_condensed_semibold)
        medium = context.resources.getFont(R.font.barlow_condensed_medium)
    }
}

fun Context.dp(v: Number) = (v.toFloat() * resources.displayMetrics.density).toInt()

fun Context.label(text: CharSequence = "", size: Float = 15f, color: Int = Ink.TEXT, face: Typeface? = null) = TextView(this).apply {
    this.text = text
    textSize = size
    setTextColor(color)
    if (face != null) {
        typeface = face
        includeFontPadding = false
    }
}

fun Context.column(vararg views: View, gap: Int = 0) = stack(LinearLayout.VERTICAL, views, gap)
fun Context.row(vararg views: View, gap: Int = 8) = stack(LinearLayout.HORIZONTAL, views, gap).apply { gravity = Gravity.CENTER_VERTICAL }

private fun Context.stack(direction: Int, views: Array<out View>, gap: Int) = LinearLayout(this).apply {
    orientation = direction
    showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
    dividerDrawable = GradientDrawable().apply { setSize(dp(gap), dp(gap)); setColor(Color.TRANSPARENT) }
    views.forEach { addView(it) }
}

const val FILL = ViewGroup.LayoutParams.MATCH_PARENT
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

fun <T : View> T.sized(w: Int, h: Int, weight: Float = 0f): T = apply { layoutParams = LinearLayout.LayoutParams(w, h, weight) }
fun <T : View> T.padded(h: Int, v: Int): T = apply { setPadding(context.dp(h), context.dp(v), context.dp(h), context.dp(v)) }

fun rounded(color: Int, radius: Float) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = radius
}

/** A raised surface with a hairline edge. */
fun Context.card(color: Int = Ink.CARD, radius: Int = 16) = rounded(color, dp(radius).toFloat()).apply { setStroke(maxOf(1, dp(1)), Ink.LINE) }

private fun Context.signal() = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, Ink.SIGNAL).apply { cornerRadius = dp(16).toFloat() }

private fun pressable(shape: Drawable) = RippleDrawable(ColorStateList.valueOf(0x40FFFFFF), shape, null)

/** A tappable label, 52 dp high unless [compact]. */
fun Context.button(text: CharSequence, compact: Boolean = false, onClick: (View) -> Unit) =
    label(text, if (compact) 16f else 19f, face = Fonts.bold).apply {
        gravity = Gravity.CENTER
        minHeight = dp(if (compact) 42 else 52)
        minWidth = dp(48)
        padded(if (compact) 12 else 18, 4)
        background = pressable(card(Ink.RAISED, if (compact) 12 else 16))
        setOnClickListener(onClick)
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = "android.widget.Button"
            }
        }
    }

/** The one thing to do next on a screen. */
fun TextView.primary(on: Boolean = true): TextView = apply {
    background = pressable(if (on) context.signal() else context.card(Ink.RAISED))
    setTextColor(if (on) Color.WHITE else Ink.TEXT)
}

/** A choice that is on or off, on top of a picture. */
fun TextView.chosen(on: Boolean) {
    background = pressable(if (on) rounded(Ink.TEXT, context.dp(12).toFloat()) else context.card(0xC0151922.toInt(), 12))
    setTextColor(if (on) Ink.SURFACE else Ink.TEXT)
}

/** Paints the text in the signal's colours. */
fun TextView.glow() = addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
    val width = paint.measureText(text.toString())
    paint.shader = if (width > 0) LinearGradient(0f, 0f, width, 0f, Ink.GLOW, null, Shader.TileMode.CLAMP) else null
    v.invalidate()
}

fun View.show(on: Boolean) {
    visibility = if (on) View.VISIBLE else View.GONE
}

/** False when the user turned animations off. */
fun animated() = ValueAnimator.areAnimatorsEnabled()

/** The dark ground with a faint light of the source's colour above and the display's below. */
class Ground : Drawable() {
    private val paint = Paint()
    private var glows: List<Shader> = emptyList()

    override fun onBoundsChange(b: android.graphics.Rect) {
        val r = maxOf(b.width(), b.height()) * 0.7f
        fun light(x: Float, y: Float, color: Int) = RadialGradient(x, y, maxOf(r, 1f), color, Color.TRANSPARENT, Shader.TileMode.CLAMP)
        glows = listOf(light(0f, 0f, 0x382272DC), light(b.width().toFloat(), b.height().toFloat(), 0x26D2501B))
    }

    override fun draw(canvas: Canvas) {
        canvas.drawColor(Ink.SURFACE)
        for (g in glows) {
            paint.shader = g
            canvas.drawRect(bounds, paint)
        }
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(filter: ColorFilter?) = Unit

    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.OPAQUE
}

/** Shows [root] clear of the system bars and the camera cut-out. */
@Suppress("DEPRECATION")
fun Activity.show(root: View) {
    root.background = Ground()
    root.setOnApplyWindowInsetsListener { v, i ->
        val cut = i.displayCutout
        v.setPadding(
            maxOf(i.systemWindowInsetLeft, cut?.safeInsetLeft ?: 0), maxOf(i.systemWindowInsetTop, cut?.safeInsetTop ?: 0),
            maxOf(i.systemWindowInsetRight, cut?.safeInsetRight ?: 0), maxOf(i.systemWindowInsetBottom, cut?.safeInsetBottom ?: 0),
        )
        i
    }
    setContentView(root)
}
