package de.yfserver.notes

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Hold-to-shape (logic from YFPaint's recognizeShape, on x/y/pressure triples in page units): a freehand stroke that
 * is nearly a straight line, an ellipse or a rectangle becomes that shape at the stroke's average pressure.
 * null = keep the freehand stroke. Thresholds are calibration knobs.
 */
object Shapes {
    private const val MIN_SIZE = 12f          // page units (3 mm)
    private const val LINE_TOLERANCE = 0.06f  // worst distance from the line, relative to its length
    private const val ELLIPSE_TOLERANCE = 0.12
    private const val RECT_TOLERANCE = 0.08

    fun recognize(pts: FloatArray, n: Int): FloatArray? {
        if (n < 5) return null
        var p = 0f
        var l = pts[0]; var t = pts[1]; var r = pts[0]; var b = pts[1]
        for (i in 0 until n) {
            val x = pts[3 * i]; val y = pts[3 * i + 1]
            p += pts[3 * i + 2]
            l = minOf(l, x); r = maxOf(r, x); t = minOf(t, y); b = maxOf(b, y)
        }
        p /= n
        val diag = hypot(r - l, b - t)
        if (diag < MIN_SIZE) return null
        val ax = pts[0]; val ay = pts[1]
        val bx = pts[3 * n - 3]; val by = pts[3 * n - 2]
        val closed = hypot(bx - ax, by - ay) < 0.25f * diag
        if (!closed) {
            val len = hypot(bx - ax, by - ay)
            if (len < MIN_SIZE) return null
            var worst = 0f
            for (i in 0 until n) worst = maxOf(worst, abs((bx - ax) * (ay - pts[3 * i + 1]) - (ax - pts[3 * i]) * (by - ay)) / len)
            return if (worst <= maxOf(6f, LINE_TOLERANCE * len)) line(ax, ay, bx, by, p) else null
        }
        val cx = (l + r) / 2; val cy = (t + b) / 2
        val rx = maxOf((r - l) / 2, 1f); val ry = maxOf((b - t) / 2, 1f)
        var ellipseErr = 0.0
        var rectErr = 0.0
        for (i in 0 until n) {
            val x = pts[3 * i]; val y = pts[3 * i + 1]
            val dx = (x - cx) / rx; val dy = (y - cy) / ry
            ellipseErr += abs(sqrt(dx * dx + dy * dy) - 1)
            rectErr += minOf(abs(x - l) / rx, abs(x - r) / rx, abs(y - t) / ry, abs(y - b) / ry)
        }
        ellipseErr /= n; rectErr /= n
        return when {
            ellipseErr <= rectErr && ellipseErr < ELLIPSE_TOLERANCE -> ellipse(cx, cy, rx, ry, p)
            rectErr < ellipseErr && rectErr < RECT_TOLERANCE -> polyline(floatArrayOf(l, t, r, t, r, b, l, b, l, t), p)
            else -> null
        }
    }

    private fun line(ax: Float, ay: Float, bx: Float, by: Float, p: Float) = polyline(floatArrayOf(ax, ay, bx, by), p)

    /** Corners with points every few units in between, so the pen width and the eraser behave as on drawn lines. */
    private fun polyline(xy: FloatArray, p: Float): FloatArray {
        val out = ArrayList<Float>()
        for (k in 0 until xy.size / 2 - 1) {
            val x0 = xy[2 * k]; val y0 = xy[2 * k + 1]; val x1 = xy[2 * k + 2]; val y1 = xy[2 * k + 3]
            val steps = maxOf(1, (hypot(x1 - x0, y1 - y0) / 6f).toInt())
            for (s in 0 until steps) {
                val f = s.toFloat() / steps
                out += x0 + (x1 - x0) * f; out += y0 + (y1 - y0) * f; out += p
            }
        }
        out += xy[xy.size - 2]; out += xy[xy.size - 1]; out += p
        return out.toFloatArray()
    }

    private fun ellipse(cx: Float, cy: Float, rx: Float, ry: Float, p: Float): FloatArray {
        val n = maxOf(24, ((rx + ry) * PI / 6).toInt())
        return FloatArray(3 * (n + 1)) { j ->
            val i = j / 3
            val a = 2 * PI * i / n
            when (j % 3) { 0 -> cx + rx * cos(a).toFloat(); 1 -> cy + ry * sin(a).toFloat(); else -> p }
        }
    }

    /** Self-check: python-free, run with assertions in a debug build via Shapes.selfTest(). */
    fun selfTest() {
        val straight = FloatArray(3 * 20) { j -> when (j % 3) { 0 -> j / 3 * 10f; 1 -> 100f + (j / 3 % 2); else -> 0.5f } }
        check(recognize(straight, 20)!!.let { it[1] == 100f && it[it.size - 3] == 190f })
        val circle = FloatArray(3 * 40) { j -> val a = 2 * PI * (j / 3) / 39; when (j % 3) { 0 -> 200 + 50 * cos(a).toFloat(); 1 -> 200 + 50 * sin(a).toFloat(); else -> 0.5f } }
        check(recognize(circle, 40) != null)
        val zigzag = FloatArray(3 * 20) { j -> when (j % 3) { 0 -> j / 3 * 10f; 1 -> if (j / 3 % 2 == 0) 0f else 60f; else -> 0.5f } }
        check(recognize(zigzag, 20) == null)
        // Area eraser: rubbing the middle of a line leaves two pieces; a long segment through the circle is cut too
        val line = Stroke(Tool.PEN, 0, 2f, FloatArray(3 * 21) { j -> when (j % 3) { 0 -> j / 3 * 10f; 1 -> 0f; else -> 0.5f } })
        check(line.cut(100f, 0f, 15f).map { it.count } == listOf(9, 9))
        val long = Stroke(Tool.PEN, 0, 2f, floatArrayOf(0f, 0f, .5f, 100f, 0f, .5f, 200f, 0f, .5f))
        check(long.cut(50f, 0f, 5f).map { it.count } == listOf(2))
    }
}
