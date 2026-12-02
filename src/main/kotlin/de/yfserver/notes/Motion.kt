package de.yfserver.notes

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.StateListAnimator
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.view.View
import android.view.animation.PathInterpolator
import java.util.WeakHashMap
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

// Motion from YFPaint (Motion.kt there): a spring for what appears or moves, a short quick curve for what leaves.
// Everything runs on platform animators, so the system setting "remove animations" switches it all off.
// Dialog cards and notes use window animations (res/anim), which can't use Spring; they use decelerate_quint.
object Motion {
    const val ENTER_MS = 420L // the spring's settling time; most of the way is done in the first third
    const val EXIT_MS = 140L
    val EXIT = PathInterpolator(0.4f, 0f, 1f, 1f)
}

// A damped spring from 0 to 1 as an interpolator, settled (within 0.1 %) at t = 1, so the animator's duration is
// the settling time. damping 0.8 overshoots by 1.5 %: lively, but no visible bounce. Must be below 1.
class Spring(private val damping: Float = 0.8f) : TimeInterpolator {
    private val w = 6.9f / damping // e^(-damping * w) = 0.001
    private val wd = w * sqrt(1 - damping * damping)

    override fun getInterpolation(t: Float) =
        if (t >= 1f) 1f else 1 - exp(-damping * w * t) * (cos(wd * t) + damping * w / wd * sin(wd * t))
}

// Buttons give a little while pressed and spring back on release.
fun View.springy(scale: Float = 0.92f) {
    fun to(s: Float, ms: Long, i: TimeInterpolator) = ObjectAnimator.ofPropertyValuesHolder(
        this, PropertyValuesHolder.ofFloat(View.SCALE_X, s), PropertyValuesHolder.ofFloat(View.SCALE_Y, s),
    ).apply { duration = ms; interpolator = i }
    stateListAnimator = StateListAnimator().apply {
        addState(intArrayOf(android.R.attr.state_pressed), to(scale, 90, Motion.EXIT))
        addState(intArrayOf(), to(1f, Motion.ENTER_MS, Spring()))
    }
}

// Shows a floating view by fading and growing it in with a spring, or hides it by fading it out (then GONE).
// Asking for what it already shows or is on its way to does nothing.
private val revealTarget = WeakHashMap<View, Boolean>()

fun View.reveal(show: Boolean) {
    if (revealTarget.put(this, show) == show) return
    if (show) {
        if (visibility != View.VISIBLE) {
            visibility = View.VISIBLE
            alpha = 0f; scaleX = 0.9f; scaleY = 0.9f
        }
        animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(Motion.ENTER_MS).setInterpolator(Spring())
    } else if (visibility == View.VISIBLE) {
        animate().alpha(0f).scaleX(0.96f).scaleY(0.96f).setDuration(Motion.EXIT_MS).setInterpolator(Motion.EXIT)
            .withEndAction { visibility = View.GONE }
    }
}

// The accent behind the current tool of a row. It slides to the next one with a spring, grows in where nothing was
// selected and fades out when nothing is. On every layout of the row it snaps to the target unless it is moving.
class SlidingPill(color: Int, private val radius: Float) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; alpha = 0 }
    private val rect = RectF()
    private val from = RectF()
    private var target: View? = null
    private var row: View? = null
    private var anim: ValueAnimator? = null

    fun attach(row: View) {
        this.row = row
        row.background = LayerDrawable(arrayOf(row.background ?: ColorDrawable(0), this))
        row.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> if (anim?.isRunning != true) snap() }
    }

    fun moveTo(v: View?) {
        if (v == target) return
        val wasShown = target != null && paint.alpha > 0
        target = v
        anim?.cancel()
        if (row?.isLaidOut != true || v?.isLaidOut == false) return snap()
        from.set(rect)
        anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (v == null) Motion.EXIT_MS else Motion.ENTER_MS
            interpolator = if (v == null) Motion.EXIT else Spring()
            addUpdateListener {
                val f = it.animatedValue as Float
                when {
                    v == null -> paint.alpha = (255 * (1 - f)).toInt().coerceIn(0, 255)
                    wasShown -> rect.set(
                        from.left + (v.left - from.left) * f, from.top + (v.top - from.top) * f,
                        from.right + (v.right - from.right) * f, from.bottom + (v.bottom - from.bottom) * f,
                    )
                    else -> {
                        val s = 0.7f + 0.3f * f
                        val cx = (v.left + v.right) / 2f
                        val cy = (v.top + v.bottom) / 2f
                        rect.set(cx - v.width * s / 2, cy - v.height * s / 2, cx + v.width * s / 2, cy + v.height * s / 2)
                        paint.alpha = (255 * f * 2.5f).toInt().coerceIn(0, 255)
                    }
                }
                invalidateSelf()
            }
            start()
        }
    }

    private fun snap() {
        target?.let { rect.set(it.left.toFloat(), it.top.toFloat(), it.right.toFloat(), it.bottom.toFloat()) }
        paint.alpha = if (target != null) 255 else 0
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        if (paint.alpha > 0) canvas.drawRoundRect(rect, radius, radius, paint)
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
