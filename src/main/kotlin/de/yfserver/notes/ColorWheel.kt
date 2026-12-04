package de.yfserver.notes

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ComposeShader
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.SweepGradient
import android.view.MotionEvent
import android.view.View
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * HSV color wheel (same design as YFPaint): hue around the circle, saturation radially from center,
 * brightness (hsv[2]) controlled by an external slider.
 */
class ColorWheel(context: Context) : View(context) {
    val hsv = floatArrayOf(0f, 0f, 1f)
    var onPick: () -> Unit = {}

    private val wheel = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dark = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3 * resources.displayMetrics.density
    }
    private var cx = 0f
    private var cy = 0f
    private var r = 1f

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxPx = (220 * resources.displayMetrics.density).toInt()
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val s = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED || w == 0) maxPx else minOf(w, maxPx)
        setMeasuredDimension(s, s)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        cx = w / 2f
        cy = h / 2f
        r = maxOf(1f, minOf(cx, cy) - 8 * resources.displayMetrics.density)
        val hues = IntArray(7) { Color.HSVToColor(floatArrayOf(it * 60f, 1f, 1f)) }
        wheel.shader = ComposeShader(
            SweepGradient(cx, cy, hues, null),
            RadialGradient(cx, cy, r, Color.WHITE, 0x00FFFFFF, Shader.TileMode.CLAMP),
            PorterDuff.Mode.SRC_OVER,
        )
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawCircle(cx, cy, r, wheel)
        dark.color = Color.argb(((1f - hsv[2]) * 255).toInt().coerceIn(0, 255), 0, 0, 0)
        canvas.drawCircle(cx, cy, r, dark)
        val a = Math.toRadians(hsv[0].toDouble())
        val x = cx + (cos(a) * hsv[1] * r).toFloat()
        val y = cy + (sin(a) * hsv[1] * r).toFloat()
        val k = resources.displayMetrics.density
        ring.color = Color.WHITE
        canvas.drawCircle(x, y, 9 * k, ring)
        ring.color = Color.BLACK
        canvas.drawCircle(x, y, 6 * k, ring)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)
        // Picking on pure black would show no hue; jump to full brightness on initial tap.
        if (e.actionMasked == MotionEvent.ACTION_DOWN && hsv[2] < 0.05f) hsv[2] = 1f
        val dx = e.x - cx
        val dy = e.y - cy
        hsv[0] = ((Math.toDegrees(atan2(dy, dx).toDouble()).toFloat() + 360f) % 360f)
        hsv[1] = (hypot(dx, dy) / r).coerceIn(0f, 1f)
        invalidate()
        onPick()
        return true
    }
}

/**
 * Toolbar swatch for the custom color picker: rainbow ring around a center dot that shows the active custom color
 * (or a subtle surface dot when a standard preset color is selected).
 */
class ColorPickerSwatch(context: Context) : View(context) {
    var customColor: Int? = null
        set(v) { if (field != v) { field = v; invalidate() } }
    var active: Boolean = false
        set(v) { if (field != v) { field = v; invalidate() } }
    var accentColor: Int = 0xFF29B6F6.toInt()
    var innerFallback: Int = Color.TRANSPARENT

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val hues = IntArray(7) { Color.HSVToColor(floatArrayOf(it * 60f, 0.9f, 0.95f)) }
        ringPaint.shader = SweepGradient(w / 2f, h / 2f, hues, null)
    }

    override fun onDraw(canvas: Canvas) {
        val d = resources.displayMetrics.density
        val cx = width / 2f
        val cy = height / 2f
        val outer = minOf(cx, cy) - 1.5f * d
        val stroke = 3.2f * d
        ringPaint.strokeWidth = stroke
        canvas.drawCircle(cx, cy, outer - stroke / 2f, ringPaint)

        val inner = outer - stroke - 1.2f * d
        if (inner > 0f) {
            fillPaint.color = customColor ?: innerFallback
            canvas.drawCircle(cx, cy, inner, fillPaint)
        }
        if (active) {
            accentPaint.color = accentColor
            accentPaint.strokeWidth = 2.2f * d
            canvas.drawCircle(cx, cy, outer, accentPaint)
        }
    }
}
