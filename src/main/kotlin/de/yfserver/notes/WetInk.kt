package de.yfserver.notes

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RectF
import androidx.graphics.lowlatency.LowLatencyCanvasView

/**
 * The stroke in progress, drawn into a front-buffered layer over NoteView (as YFPaint's WetLayer). Front-buffered
 * pixels reach the display on the next refresh instead of waiting 2-3 frames in the normal render queue.
 *
 * When motion prediction is active, each frame wipes the small screen rect covering last frame's predicted tail,
 * the newly arrived real points, and the new predicted tail, then redraws the stroke + predicted tail clipped to
 * that rect. Without prediction, new ink is drawn additively without clearing.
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
    private var darkPaper = false
    private var pts = FloatArray(0)
    private var tilts: FloatArray? = null
    private var n = 0      // real points received
    private var drawn = 0  // real points already in the buffer
    private var predPts = FloatArray(0)
    private var predTilts: FloatArray? = null
    private var predN = 0
    private val predPage = RectF() // area of last frame's predicted tail in page units
    private val changed = RectF()  // area to redraw this frame in page units
    private val mapped = RectF()
    private val area = Rect()      // changed area rounded out to whole screen pixels
    private val toScreen = Matrix()
    private val clip = RectF() // page area in page coordinates
    private var active = false
    private var dirty = false
    private var wipe = false
    private var stale = false // UI thread: the last stroke is still in the (off screen) buffer

    init {
        view.setRenderCallback(object : LowLatencyCanvasView.Callback {
            override fun onRedrawRequested(canvas: Canvas, width: Int, height: Int) {
                canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                drawn = 0
                predPage.setEmpty()
                dirty = true
                draw(canvas)
            }

            override fun onDrawFrontBufferedLayer(canvas: Canvas, width: Int, height: Int) = draw(canvas)
        })
    }

    private fun reach() = if (tool == Tool.PENCIL) width * 3.2f else width * 1.1f

    private fun grow(r: RectF, values: FloatArray, from: Int, to: Int, pad: Float) {
        for (i in from until to) {
            val x = values[3 * i]; val y = values[3 * i + 1]
            r.union(x - pad, y - pad, x + pad, y + pad)
        }
    }

    /** Copies the current predicted tail right after the real points in [pts]/[tilts] for a seamless single-pass draw. */
    private fun stagePrediction(): Int {
        if (predN <= 0) return n
        val total = n + predN
        if (pts.size < total * 3) pts = pts.copyOf(maxOf(pts.size * 2, total * 3))
        System.arraycopy(predPts, 0, pts, n * 3, predN * 3)
        if (tool == Tool.PENCIL) {
            var dst = tilts ?: FloatArray(maxOf(256, total))
            if (dst.size < total) dst = dst.copyOf(maxOf(dst.size * 2, total))
            val pt = predTilts
            if (pt != null && pt.size >= predN) System.arraycopy(pt, 0, dst, n, predN)
            else dst.fill(if (n > 0) dst[n - 1] else 0f, n, total)
            tilts = dst
        }
        return total
    }

    private fun updatePredBounds(pad: Float) {
        predPage.setEmpty()
        if (predN > 0 && n > 0) {
            grow(predPage, pts, n - 1, n, pad)
            grow(predPage, predPts, 0, predN, pad)
        }
    }

    private fun draw(canvas: Canvas) {
        if (!active || !dirty || n == 0) return
        dirty = false
        val pad = reach()
        if (wipe) {
            wipe = false
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            drawn = 0
            predPage.setEmpty()
            val total = stagePrediction()
            canvas.save()
            canvas.concat(toScreen)
            canvas.clipRect(clip)
            ink.drawRange(canvas, tool, color, width, pts, 0, total, tilts, darkPaper)
            canvas.restore()
            updatePredBounds(pad)
            drawn = n
            return
        }
        if (predPage.isEmpty && predN == 0 && tool == Tool.PENCIL) {
            if (drawn >= n) return
            canvas.save()
            canvas.concat(toScreen)
            canvas.clipRect(clip)
            ink.drawRange(canvas, tool, color, width, pts, drawn, n, tilts, darkPaper)
            canvas.restore()
            drawn = n
            return
        }
        // Dirty rect covers last frame's predicted tail, newly arrived real points, and the new predicted tail.
        // Redrawing [0, total) inside the clipped rect keeps PEN/BALLPOINT/HIGHLIGHTER as one anti-aliased Path.
        changed.set(predPage)
        grow(changed, pts, maxOf(drawn - 2, 0), n, pad)
        if (predN > 0) {
            grow(changed, pts, n - 1, n, pad)
            grow(changed, predPts, 0, predN, pad)
        }
        if (changed.isEmpty) {
            drawn = n
            return
        }
        mapped.set(changed)
        toScreen.mapRect(mapped)
        mapped.roundOut(area)

        val total = stagePrediction()
        canvas.save()
        canvas.clipRect(area)
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        canvas.concat(toScreen)
        canvas.clipRect(clip)
        ink.drawRange(canvas, tool, color, width, pts, 0, total, tilts, darkPaper)
        canvas.restore()
        updatePredBounds(pad)
        drawn = n
    }

    /** UI thread: updates edge anti-aliasing and curve smoothing on the render thread's Ink instance. */
    fun setRendering(antiAliasing: Boolean, strokeSmoothing: Boolean) {
        view.execute {
            ink.antiAliasing = antiAliasing
            ink.strokeSmoothing = strokeSmoothing
        }
    }

    /** UI thread. [pageToScreen] maps the stroke's page to the view; [bounded]: clip to the A4 page (not on a canvas). */
    fun begin(tool: Tool, color: Int, width: Float, pageToScreen: Matrix, bounded: Boolean = true, darkPaper: Boolean = false) {
        val m = Matrix(pageToScreen)
        if (stale) {
            stale = false
            view.clear()
        }
        view.translationX = 0f
        view.translationY = 0f
        view.execute {
            this.tool = tool; this.color = color; this.width = width; this.darkPaper = darkPaper
            pts = FloatArray(3 * 256); tilts = if (tool == Tool.PENCIL) FloatArray(256) else null; n = 0; drawn = 0
            predN = 0; predPage.setEmpty(); dirty = false
            toScreen.set(m)
            if (bounded) clip.set(0f, 0f, PAGE_W, PAGE_H) else clip.set(-1e9f, -1e9f, 1e9f, 1e9f)
            active = true
        }
    }

    /** UI thread: new points as x, y, pressure triples starting at [offset] (one copy is made), plus optional tilt and predicted tail. */
    fun add(
        values: FloatArray,
        count: Int,
        tiltValues: FloatArray? = null,
        predicted: FloatArray? = null,
        predictedCount: Int = 0,
        predictedTilts: FloatArray? = null,
        offset: Int = 0,
    ) {
        val v = if (count > 0) values.copyOfRange(offset * 3, (offset + count) * 3) else null
        val t = if (count > 0) tiltValues?.copyOfRange(offset, offset + count) else null
        val pv = if (predicted != null && predictedCount > 0) predicted else null
        val pt = if (predictedTilts != null && predictedCount > 0) predictedTilts else null
        view.execute {
            if (v != null && count > 0) {
                if (pts.size < (n + count) * 3) pts = pts.copyOf(maxOf(pts.size * 2, (n + count) * 3))
                System.arraycopy(v, 0, pts, n * 3, count * 3)
                if (t != null) {
                    var dst = tilts ?: FloatArray(maxOf(256, n + count))
                    if (dst.size < n + count) dst = dst.copyOf(maxOf(dst.size * 2, n + count))
                    System.arraycopy(t, 0, dst, n, count)
                    tilts = dst
                }
                n += count
            }
            if (pv != null && predictedCount > 0) {
                predPts = pv
                predTilts = pt
                predN = predictedCount
            } else {
                predN = 0
                predTilts = null
            }
            dirty = true
        }
        view.renderFrontBufferedLayer()
    }

    /** UI thread: the whole stroke changed (hold-to-shape): wipe and draw the new points from the start. */
    fun replace(values: FloatArray, count: Int) {
        val v = values.copyOf(count * 3)
        view.execute {
            pts = v; tilts = null; n = count; drawn = 0
            predN = 0; predTilts = null; predPage.setEmpty()
            wipe = true; dirty = true
        }
        view.renderFrontBufferedLayer()
    }

    /** UI thread: the stroke is now drawn by NoteView (or dropped); hide the overlay in the same frame. */
    fun end() {
        view.execute {
            active = false; dirty = false
            predN = 0; predTilts = null; predPage.setEmpty()
        }
        view.translationX = view.width.toFloat()
        view.translationY = view.height.toFloat()
        stale = true
    }
}
