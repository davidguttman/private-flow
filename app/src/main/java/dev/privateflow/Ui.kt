package dev.privateflow

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/** Dogear's "paper & ink" system, with the bubble's lavender as the accent instead of amber. */
object Palette {
    val paper = Color.rgb(0x12, 0x11, 0x10)   // bg
    val field = Color.rgb(0x18, 0x16, 0x14)   // bg2
    val card = Color.rgb(0x1E, 0x1B, 0x18)    // surface
    val well = Color.rgb(0x28, 0x24, 0x1F)    // surface2
    val sheet = Color.rgb(0x1D, 0x1A, 0x17)
    val line = Color.rgb(0x2F, 0x2A, 0x24)
    val ink = Color.rgb(0xEF, 0xE8, 0xDC)
    val muted = Color.rgb(0xB3, 0xAA, 0x9B)   // ink2
    val faint = Color.rgb(0x7B, 0x73, 0x66)   // ink3
    val onInk = Color.rgb(0x14, 0x12, 0x10)
    val lavender = Color.rgb(234, 205, 246)
    val onLavender = Color.rgb(28, 22, 31)
    val good = Color.rgb(0xA9, 0xD6, 0xA4)
    val goodDot = Color.rgb(0x8F, 0xC2, 0x8A)
    val warn = Color.rgb(0xF2, 0xA5, 0x96)
    val ghost = Color.argb(26, 255, 255, 255)
}

/** Bundled Literata (serif) and Inter (sans) variable fonts, cached per weight. */
object Fonts {
    private val cache = HashMap<String, Typeface>()
    fun get(c: Context, weight: Int, serif: Boolean, italic: Boolean = false): Typeface = synchronized(cache) {
        val file = if (serif) (if (italic) "literata_italic" else "literata") else "inter"
        cache.getOrPut("$file/$weight") {
            runCatching { Typeface.Builder(c.assets, "fonts/$file.ttf").setFontVariationSettings("'wght' $weight").setWeight(weight).setItalic(italic).build() }
                .getOrElse { Typeface.create(Typeface.create(if (serif) "serif" else "sans-serif", Typeface.NORMAL), weight, italic) }
        }
    }
}

class Ui(private val c: Context) {
    fun dp(v: Number) = (v.toFloat() * c.resources.displayMetrics.density).roundToInt()
    fun shape(color: Int, radius: Number, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat(); stroke?.let { setStroke(dp(1), it) }
    }
    fun ripple(content: Drawable, radius: Number) =
        RippleDrawable(ColorStateList.valueOf(Color.argb(20, 255, 255, 255)), content, shape(Color.BLACK, radius))
    fun face(weight: Int = 400, serif: Boolean = false, italic: Boolean = false): Typeface = Fonts.get(c, weight, serif, italic)

    fun text(s: CharSequence, size: Float = 15f, color: Int = Palette.ink, weight: Int = 400, serif: Boolean = false) =
        TextView(c).apply {
            text = s; textSize = size; setTextColor(color); typeface = face(weight, serif)
            setLineSpacing(0f, 1.18f); includeFontPadding = true
        }
    fun eyebrow(s: String) = text(s.uppercase(), 12f, Palette.faint, 600).apply { letterSpacing = .08f }
    fun heading(s: String) = text(s, 21f, Palette.ink, 600, serif = true)

    /** Pill button. Primary = ink fill; secondary = outlined; quiet = text only. */
    fun pill(label: String, style: String = "primary", action: () -> Unit) = Button(c).apply {
        text = label; isAllCaps = false; textSize = 16f; typeface = face(600); stateListAnimator = null; letterSpacing = 0f
        minHeight = dp(52); minimumHeight = dp(52); minWidth = 0; minimumWidth = 0
        setPadding(dp(24), 0, dp(24), 0); gravity = Gravity.CENTER
        when (style) {
            "primary" -> { setTextColor(Palette.onInk); background = ripple(shape(Palette.ink, 26), 26) }
            "secondary" -> { setTextColor(Palette.ink); background = ripple(shape(Palette.ghost, 26), 26) }
            "outline" -> { setTextColor(Palette.ink); background = ripple(shape(Color.TRANSPARENT, 26, Palette.line), 26) }
            else -> { setTextColor(Palette.muted); background = ripple(shape(Color.TRANSPARENT, 26), 26) }
        }
        setOnClickListener { action() }
    }
    fun card() = LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL; background = shape(Palette.card, 14)
        setPadding(dp(16), dp(16), dp(16), dp(16))
    }
    fun row() = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    fun column() = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
    fun divider() = View(c).apply { setBackgroundColor(Palette.line) }
    fun lp(w: Int = -1, h: Int = -2, weight: Float = 0f, top: Int = 0, bottom: Int = 0, start: Int = 0, end: Int = 0) =
        LinearLayout.LayoutParams(w, h, weight).apply { setMargins(dp(start), dp(top), dp(end), dp(bottom)) }
    fun ViewGroup.add(v: View, p: ViewGroup.LayoutParams = lp()): View { addView(v, p); return v }
}

/** Small round status marker: filled lavender check when done, numbered ring when pending. */
class StepMark(c: Context, private val number: Int, var done: Boolean) : View(c) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        val d = resources.displayMetrics.density; val r = width / 2f
        if (done) {
            paint.style = Paint.Style.FILL; paint.color = Palette.lavender; canvas.drawCircle(r, r, r, paint)
            paint.style = Paint.Style.STROKE; paint.color = Palette.onLavender; paint.strokeWidth = 2f * d; paint.strokeCap = Paint.Cap.ROUND; paint.strokeJoin = Paint.Join.ROUND
            canvas.drawLine(r - 5 * d, r, r - 1.5f * d, r + 3.5f * d, paint); canvas.drawLine(r - 1.5f * d, r + 3.5f * d, r + 5.5f * d, r - 4 * d, paint)
        } else {
            paint.style = Paint.Style.FILL; paint.color = Palette.well; canvas.drawCircle(r, r, r, paint)
            paint.style = Paint.Style.STROKE; paint.color = Palette.line; paint.strokeWidth = 1.5f * d
            canvas.drawCircle(r, r, r - d, paint)
            paint.style = Paint.Style.FILL; paint.color = Palette.ink; paint.textSize = 13f * resources.displayMetrics.scaledDensity
            paint.textAlign = Paint.Align.CENTER; paint.typeface = Fonts.get(context, 600, false)
            canvas.drawText(number.toString(), r, r - (paint.descent() + paint.ascent()) / 2, paint)
        }
    }
}

/** The bubble glyph. fill=true scales to the view; otherwise real overlay size times scale(). */
class BubbleGlyph(c: Context, private val fill: Boolean = true, private val scale: () -> Float = { 1f }, private val alpha: () -> Int = { 255 }) : View(c) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        val k = (if (fill) minOf(width, height) / 52f else resources.displayMetrics.density) * scale()
        canvas.save(); canvas.translate(width / 2f - 26 * k, height / 2f - 26 * k); canvas.scale(k, k)
        paint.style = Paint.Style.FILL; paint.color = Palette.lavender; paint.alpha = alpha()
        canvas.drawRoundRect(2f, 2f, 50f, 50f, 17f, 17f, paint)
        paint.color = Palette.onLavender; paint.alpha = alpha(); paint.strokeWidth = 2f; paint.strokeCap = Paint.Cap.ROUND
        floatArrayOf(9f, 17f, 12f, 7f, 20f).forEachIndexed { i, h -> canvas.drawLine(18f + i * 4, 26f - h / 2, 18f + i * 4, 26f + h / 2, paint) }
        canvas.restore()
    }
}
