package de.yfserver.notes

import android.animation.LayoutTransition
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.StateListAnimator
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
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
    const val FADE_MS = 200L
    val EXIT = PathInterpolator(0.4f, 0f, 1f, 1f)
    val EASE = PathInterpolator(0.2f, 0f, 0f, 1f)

    // Children of a container fade and grow in or shrink away, and siblings slide smoothly to their new places.
    fun smoothLayout() = LayoutTransition().apply {
        enableTransitionType(LayoutTransition.CHANGING)
        setDuration(300)
        for (t in listOf(
            LayoutTransition.APPEARING, LayoutTransition.DISAPPEARING, LayoutTransition.CHANGE_APPEARING,
            LayoutTransition.CHANGE_DISAPPEARING, LayoutTransition.CHANGING,
        )) {
            setStartDelay(t, 0)
            setInterpolator(t, EASE)
        }
        setStartDelay(LayoutTransition.APPEARING, 100)
        setStartDelay(LayoutTransition.CHANGE_DISAPPEARING, 80)
        setAnimator(LayoutTransition.APPEARING, ObjectAnimator.ofPropertyValuesHolder(
            null as Any?,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 0.5f, 1f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.5f, 1f),
            PropertyValuesHolder.ofFloat(View.ALPHA, 0f, 1f),
        ))
        setAnimator(LayoutTransition.DISAPPEARING, ObjectAnimator.ofPropertyValuesHolder(
            null as Any?,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 0.5f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 0.5f),
            PropertyValuesHolder.ofFloat(View.ALPHA, 1f, 0f),
        ))
    }
}

// A notebook thumbnail flying from its library card to page 0 in the editor (an overlay drawable, f = 0..1 and beyond
// for the spring), ported from YFPaint's Flyer.
class Flyer(private val bmp: Bitmap, private val card: RectF, private val radius: Float, private val target: RectF) : Drawable() {
    var f = 0f
        set(v) {
            field = v
            invalidateSelf()
        }
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val paperPaint = Paint().apply { color = Ink.PAPER }
    private val start = RectF()
    private val img = RectF()
    private val clip = RectF()
    private val path = Path()

    init {
        val s = maxOf(card.width() / bmp.width, card.height() / bmp.height)
        start.set(
            card.centerX() - bmp.width * s / 2, card.centerY() - bmp.height * s / 2,
            card.centerX() + bmp.width * s / 2, card.centerY() + bmp.height * s / 2,
        )
    }

    private fun blend(a: RectF, b: RectF, out: RectF) = out.set(
        a.left + (b.left - a.left) * f, a.top + (b.top - a.top) * f,
        a.right + (b.right - a.right) * f, a.bottom + (b.bottom - a.bottom) * f,
    )

    override fun draw(canvas: Canvas) {
        blend(start, target, img)
        blend(card, target, clip)
        val r = radius * (1 - f).coerceIn(0f, 1f)
        path.reset()
        path.addRoundRect(clip, r, r, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(path)
        canvas.drawRect(clip, paperPaint)
        canvas.drawBitmap(bmp, null, img, paint)
        canvas.restore()
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        paperPaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {}

    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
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
        addState(intArrayOf(android.R.attr.state_pressed), to(scale, 90, Motion.EASE))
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
