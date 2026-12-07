package app.voicemorph

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import kotlin.math.min
import kotlin.math.roundToInt

object Theme {
    val BG = 0xFF0E1014.toInt()
    val SURFACE = 0xFF171A21.toInt()
    val SURFACE2 = 0xFF21252E.toInt()
    val SELECTED = 0xFF241E48.toInt()
    val ACCENT = 0xFF7C5CFF.toInt()
    val ACCENT2 = 0xFF2DE2E6.toInt()
    val TEXT = 0xFFF2F4F8.toInt()
    val MUTED = 0xFF8A93A6.toInt()
    val ERROR = 0xFFFF6B6B.toInt()
}

const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
fun Context.dpf(v: Float): Float = v * resources.displayMetrics.density

fun Context.rounded(fill: Int, radiusDp: Int, strokeColor: Int = 0, strokeDp: Int = 0) = GradientDrawable().apply {
    setColor(fill)
    cornerRadius = dpf(radiusDp.toFloat())
    if (strokeDp > 0) setStroke(dp(strokeDp), strokeColor)
}

fun Context.label(s: CharSequence, sp: Float, color: Int = Theme.TEXT, bold: Boolean = false) = TextView(this).apply {
    text = s
    textSize = sp
    setTextColor(color)
    if (bold) typeface = Typeface.DEFAULT_BOLD
}

fun Context.lp(w: Int = MATCH, h: Int = WRAP, top: Int = 0, weight: Float = 0f) =
    LinearLayout.LayoutParams(w, h).apply {
        topMargin = dp(top)
        this.weight = weight
    }

fun Context.section(title: String) = label(title.uppercase(), 11.5f, Theme.MUTED, true).apply { letterSpacing = 0.08f }

fun TextView.setIfChanged(s: String) {
    if (text.toString() != s) text = s
}

/** Equal-width pill selector. */
fun Context.chips(labels: List<String>, selected: Int, onPick: (Int) -> Unit): LinearLayout {
    val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
    val views = labels.map { l ->
        label(l, 13f, Theme.MUTED, true).apply {
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(6), dp(10), dp(6), dp(10))
        }
    }
    fun paint(sel: Int) = views.forEachIndexed { i, v ->
        v.background = rounded(if (i == sel) Theme.ACCENT else Theme.SURFACE2, 18)
        v.setTextColor(if (i == sel) Color.WHITE else Theme.MUTED)
    }
    views.forEachIndexed { i, v ->
        v.setOnClickListener {
            paint(i)
            onPick(i)
        }
        row.addView(v, LinearLayout.LayoutParams(0, WRAP, 1f).apply { if (i > 0) marginStart = dp(8) })
    }
    paint(selected)
    return row
}

fun Context.voiceCard(v: Voice, selected: Boolean, onClick: () -> Unit): View = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(dp(14), dp(12), dp(14), dp(12))
    background = rounded(if (selected) Theme.SELECTED else Theme.SURFACE, 16, if (selected) Theme.ACCENT else Theme.SURFACE, 2)
    addView(label(v.emoji, 26f))
    addView(label(v.name, 15f, bold = true).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setPadding(0, dp(6), 0, 0)
    })
    addView(label(v.tag, 11.5f, Theme.MUTED).apply { maxLines = 2 })
    isClickable = true
    setOnClickListener { onClick() }
}

fun Context.switchRow(title: String, sub: String, checked: Boolean, onChange: (Boolean) -> Unit): View =
    LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = rounded(Theme.SURFACE, 16)
        val texts = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(title, 14.5f, bold = true))
            addView(label(sub, 12f, Theme.MUTED))
        }
        addView(texts, LinearLayout.LayoutParams(0, WRAP, 1f))
        addView(Switch(context).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, b -> onChange(b) }
        })
    }

/** Label + value readout + seek bar. [fmt] turns the value into the text on the right. */
class SliderRow(
    ctx: Context,
    title: String,
    private val min: Float,
    max: Float,
    private val step: Float,
    initial: Float,
    private val fmt: (Float) -> String,
    private val onChange: (Float) -> Unit,
) : LinearLayout(ctx) {
    private val value = ctx.label("", 13f, Theme.MUTED)
    private val bar = SeekBar(ctx)

    init {
        orientation = VERTICAL
        setPadding(ctx.dp(14), ctx.dp(10), ctx.dp(14), ctx.dp(4))
        background = ctx.rounded(Theme.SURFACE, 16)
        val head = LinearLayout(ctx).apply {
            addView(ctx.label(title, 14.5f, bold = true), LinearLayout.LayoutParams(0, WRAP, 1f))
            addView(value)
        }
        addView(head)
        bar.max = ((max - min) / step).roundToInt()
        addView(bar, LinearLayout.LayoutParams(MATCH, WRAP))
        set(initial)
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                val v = min + p * step
                value.text = fmt(v)
                if (fromUser) onChange(v)
            }

            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })
    }

    fun set(v: Float) {
        bar.progress = ((v - min) / step).roundToInt()
        value.text = fmt(v)
    }
}

/** Big round power button with a ring that follows the microphone level. */
class PowerView(ctx: Context) : View(ctx) {
    var on = false
        set(v) {
            if (field != v) {
                field = v
                invalidate()
            }
        }
    var level = 0f
        set(v) {
            if (field != v) {
                field = v
                invalidate()
            }
        }

    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Theme.SURFACE2
    }
    private val arc = Paint(track)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val icon = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val oval = RectF()

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        val sweep = SweepGradient(w / 2f, h / 2f, intArrayOf(Theme.ACCENT, Theme.ACCENT2, Theme.ACCENT), null)
        sweep.setLocalMatrix(Matrix().apply { setRotate(-90f, w / 2f, h / 2f) })
        arc.shader = sweep
    }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val sw = context.dpf(10f)
        val r = min(cx, cy) - sw
        track.strokeWidth = sw
        arc.strokeWidth = sw
        icon.strokeWidth = context.dpf(5f)

        fill.color = if (on) Color.argb(60, 124, 92, 255) else Color.argb(18, 255, 255, 255)
        c.drawCircle(cx, cy, r - sw, fill)
        c.drawCircle(cx, cy, r, track)
        if (on && level > 0.01f) {
            oval.set(cx - r, cy - r, cx + r, cy + r)
            c.drawArc(oval, -90f, 360f * level, false, arc)
        }

        icon.color = if (on) Color.WHITE else Theme.MUTED
        val ir = r * 0.34f
        oval.set(cx - ir, cy - ir, cx + ir, cy + ir)
        c.drawArc(oval, -50f, 280f, false, icon)
        c.drawLine(cx, cy - ir * 1.15f, cx, cy - ir * 0.1f, icon)
    }
}
