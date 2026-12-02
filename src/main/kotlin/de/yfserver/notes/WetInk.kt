package de.yfserver.notes

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.PorterDuff
import android.graphics.RectF
import androidx.graphics.lowlatency.LowLatencyCanvasView

/**
 * The stroke in progress, drawn into a front-buffered layer over NoteView (as YFPaint's WetLayer). Front-buffered
 * pixels reach the display on the next refresh instead of waiting 2-3 frames in the normal render queue.
 *
 * Ink segments only ever get added, so each frame draws just the new points (Ink.drawRange is additive).
 * On pen up NoteView adds the stroke to its page and the overlay moves off screen in that same frame; the buffer is
 * wiped at the next begin(). Clearing at once would show before the page has the stroke, so it would blink.
 * All state below is touched only on the render thread; the UI thread hands data over with view.execute { }.
 */
class WetInk(context: Context) {
    val view = LowLatencyCanvasView(context)

    private val ink = Ink()
    private var tool = Tool.PEN
    private var color = Color.BLACK
    private var width = 1f
    private var pts = FloatArray(0)
    private var n = 0      // points received
    private var drawn = 0  // points already in the buffer
    private val toScreen = Matrix()
    private val clip = RectF() // page area in page coordinates
    private var active = false
    private var wipe = false
    private var stale = false // UI thread: the last stroke is still in the (off screen) buffer

    init {
        view.setRenderCallback(object : LowLatencyCanvasView.Callback {
            override fun onRedrawRequested(canvas: Canvas, width: Int, height: Int) {
                canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                drawn = 0
                draw(canvas)
            }

            override fun onDrawFrontBufferedLayer(canvas: Canvas, width: Int, height: Int) = draw(canvas)
        })
    }

    private fun draw(canvas: Canvas) {
        if (!active || drawn >= n) return
        if (wipe) { wipe = false; canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR) }
        canvas.save()
        canvas.concat(toScreen)
        canvas.clipRect(clip)
        // The highlighter path starts one point back so it connects to what is already drawn.
        val from = if (tool == Tool.HIGHLIGHTER) maxOf(drawn - 1, 0) else drawn
        ink.drawRange(canvas, tool, color, width, pts, from, n)
        canvas.restore()
        drawn = n
    }

    /** UI thread. [pageToScreen] maps the stroke's page to the view; [bounded]: clip to the A4 page (not on a canvas). */
    fun begin(tool: Tool, color: Int, width: Float, pageToScreen: Matrix, bounded: Boolean = true) {
        val m = Matrix(pageToScreen)
        if (stale) {
            stale = false
            view.clear()
        }
        view.translationX = 0f
        view.translationY = 0f
        view.execute {
            this.tool = tool; this.color = color; this.width = width
            pts = FloatArray(3 * 256); n = 0; drawn = 0
            toScreen.set(m)
            if (bounded) clip.set(0f, 0f, PAGE_W, PAGE_H) else clip.set(-1e9f, -1e9f, 1e9f, 1e9f)
            active = true
        }
    }

    /** UI thread: new points as x, y, pressure triples (a copy is made). */
    fun add(values: FloatArray, count: Int) {
        val v = values.copyOf(count * 3)
        view.execute {
            if (pts.size < (n + count) * 3) pts = pts.copyOf(maxOf(pts.size * 2, (n + count) * 3))
            System.arraycopy(v, 0, pts, n * 3, count * 3)
            n += count
        }
        view.renderFrontBufferedLayer()
    }

    /** UI thread: the whole stroke changed (hold-to-shape): wipe and draw the new points from the start. */
    fun replace(values: FloatArray, count: Int) {
        val v = values.copyOf(count * 3)
        view.execute {
            pts = v; n = count; drawn = 0
            wipe = true
        }
        view.renderFrontBufferedLayer()
    }

    /** UI thread: the stroke is now drawn by NoteView (or dropped); hide the overlay in the same frame. */
    fun end() {
        view.execute { active = false }
        view.translationX = view.width.toFloat()
        view.translationY = view.height.toFloat()
        stale = true
    }
}
