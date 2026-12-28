package cz.oxilog.app

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

/** Design tokens and small view builders, so screens are written in a few lines without XML. */
object Ui {
    val BG = Color.rgb(11, 13, 18)
    val CARD = Color.rgb(22, 26, 34)
    val CARD_HI = Color.rgb(31, 36, 47)
    val LINE = Color.rgb(44, 50, 63)
    val TEXT = Color.rgb(236, 239, 244)
    val TEXT2 = Color.rgb(150, 158, 173)
    val TEXT3 = Color.rgb(96, 104, 120)
    val SPO2 = Color.rgb(77, 196, 255)
    val PULSE = Color.rgb(255, 99, 132)
    val PI = Color.rgb(255, 190, 92)
    val GOOD = Color.rgb(52, 211, 153)
    val WARN = Color.rgb(251, 191, 36)
    val BAD = Color.rgb(248, 98, 98)
    val REC = Color.rgb(239, 68, 68)

    val light: Typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
    val regular: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    val medium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    fun withAlpha(c: Int, a: Int) = Color.argb(a, Color.red(c), Color.green(c), Color.blue(c))
}

fun Context.dp(v: Number) = (v.toFloat() * resources.displayMetrics.density)
fun Context.dpi(v: Number) = dp(v).toInt()

fun rounded(color: Int, radius: Float, stroke: Int = 0, strokeW: Int = 0) = GradientDrawable().apply {
    setColor(color); cornerRadius = radius
    if (strokeW > 0) setStroke(strokeW, stroke)
}

fun Context.card(padding: Int = 16): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    background = rounded(Ui.CARD, dp(22))
    setPadding(dpi(padding), dpi(padding), dpi(padding), dpi(padding))
}

fun Context.text(
    size: Float, color: Int = Ui.TEXT, face: Typeface = Ui.regular, s: CharSequence = "", gravity: Int = Gravity.START,
): TextView = TextView(this).apply {
    textSize = size; setTextColor(color); typeface = face; text = s; this.gravity = gravity
    fontFeatureSettings = "tnum" // digits keep their width, numbers do not jitter while updating
    includeFontPadding = false
}

/** Small uppercase section label. */
fun Context.label(s: String, color: Int = Ui.TEXT3): TextView =
    text(11.5f, color, Ui.medium, s.uppercase()).apply { letterSpacing = 0.12f }

fun Context.pill(textColor: Int, bg: Int): TextView = text(13f, textColor, Ui.medium).apply {
    background = rounded(bg, dp(100))
    setPadding(dpi(12), dpi(7), dpi(14), dpi(7))
    compoundDrawablePadding = dpi(8)
}

fun Context.button(s: String, fg: Int, bg: Int, onClick: () -> Unit): TextView = text(16f, fg, Ui.medium, s, Gravity.CENTER).apply {
    background = RippleDrawable(ColorStateList.valueOf(Ui.withAlpha(Color.WHITE, 40)), rounded(bg, dp(18)), null)
    setPadding(dpi(20), dpi(16), dpi(20), dpi(16))
    isClickable = true
    setOnClickListener { onClick() }
}

fun Context.dot(color: Int, size: Int = 9) = GradientDrawable().apply {
    shape = GradientDrawable.OVAL; setColor(color); setSize(dpi(size), dpi(size))
}

fun View.clickRipple() {
    val bg = background
    background = RippleDrawable(ColorStateList.valueOf(Ui.withAlpha(Color.WHITE, 30)), bg, bg)
    isClickable = true
}

fun lp(w: Int = -1, h: Int = -2, weight: Float = 0f, top: Int = 0, bottom: Int = 0, start: Int = 0, end: Int = 0) =
    LinearLayout.LayoutParams(w, h, weight).apply { topMargin = top; bottomMargin = bottom; marginStart = start; marginEnd = end }

/** Small horizontal battery with [level] of 3 segments filled. */
class BatteryIcon(ctx: Context, private val level: Int) : android.graphics.drawable.Drawable() {
    private val d = ctx.resources.displayMetrics.density
    private val outline = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE; strokeWidth = 1.5f * d; color = Ui.TEXT2
    }
    private val fill = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = if (level <= 1) Ui.WARN else Ui.GOOD
    }
    override fun getIntrinsicWidth() = (26 * d).toInt()
    override fun getIntrinsicHeight() = (13 * d).toInt()
    override fun draw(c: android.graphics.Canvas) {
        val b = bounds; val w = b.width().toFloat(); val h = b.height().toFloat()
        val l = b.left.toFloat(); val t = b.top.toFloat()
        c.drawRoundRect(android.graphics.RectF(l + d, t + d, l + w - 4 * d, t + h - d), 3 * d, 3 * d, outline)
        c.drawRoundRect(android.graphics.RectF(l + w - 3.5f * d, t + h * 0.32f, l + w - d, t + h * 0.68f), d, d, fill.apply { alpha = 150 })
        fill.alpha = 255
        val inner = w - 9 * d; val seg = (inner - 2 * d) / 3
        for (i in 0 until level) {
            val x = l + 3.5f * d + i * (seg + d)
            c.drawRoundRect(android.graphics.RectF(x, t + 3.5f * d, x + seg, t + h - 3.5f * d), 1.5f * d, 1.5f * d, fill)
        }
    }
    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(cf: android.graphics.ColorFilter?) {}
    @Deprecated("Deprecated in Java") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}
