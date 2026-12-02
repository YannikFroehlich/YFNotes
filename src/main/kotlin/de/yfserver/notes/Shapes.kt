package de.yfserver.notes

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Hold-to-shape (logic from YFPaint's recognizeShape, on x/y/pressure triples in page units): a freehand stroke that
 * is nearly a straight line, an arrow, an ellipse, a rectangle or a triangle becomes that shape at the stroke's
 * average pressure. null = keep the freehand stroke. Thresholds are calibration knobs.
 */
object Shapes {
    private const val MIN_SIZE = 12f          // page units (3 mm)
    private const val LINE_TOLERANCE = 0.06f  // worst distance from the line, relative to its length
    private const val ELLIPSE_TOLERANCE = 0.12
    private const val RECT_TOLERANCE = 0.08
    private const val TRI_TOLERANCE = 0.08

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
            if (len >= MIN_SIZE) {
                var worst = 0f
                for (i in 0 until n) worst = maxOf(worst, abs((bx - ax) * (ay - pts[3 * i + 1]) - (ax - pts[3 * i]) * (by - ay)) / len)
                if (worst <= maxOf(6f, LINE_TOLERANCE * len)) return line(ax, ay, bx, by, p)
            }
            return recognizeArrow(pts, n, p)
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
        val (triErr, triVerts) = triangleFit(pts, n, cx, cy, (r - l) * (b - t), diag)
        val best = minOf(ellipseErr, rectErr, triErr)
        return when {
            best == ellipseErr && ellipseErr < ELLIPSE_TOLERANCE -> ellipse(cx, cy, rx, ry, p)
            best == rectErr && rectErr < RECT_TOLERANCE -> polyline(floatArrayOf(l, t, r, t, r, b, l, b, l, t), p)
            best == triErr && triErr < TRI_TOLERANCE && triVerts != null -> polyline(triVerts, p)
            else -> null
        }
    }

    /** Single-stroke arrow: straight shaft from start to tip, followed by a sharp reversal barb at the tip. */
    private fun recognizeArrow(pts: FloatArray, n: Int, p: Float): FloatArray? {
        if (n < 8) return null
        val ax = pts[0]; val ay = pts[1]
        var tipIdx = -1
        var shaftLen = 0f
        for (i in n / 3 until n - 2) {
            val d = hypot(pts[3 * i] - ax, pts[3 * i + 1] - ay)
            if (d > shaftLen) { shaftLen = d; tipIdx = i }
        }
        if (tipIdx < 3 || shaftLen < MIN_SIZE * 2) return null
        val tx = pts[3 * tipIdx]; val ty = pts[3 * tipIdx + 1]
        // Shaft must be straight
        var worstShaft = 0f
        for (i in 0..tipIdx) {
            val d = abs((tx - ax) * (ay - pts[3 * i + 1]) - (ax - pts[3 * i]) * (ty - ay)) / shaftLen
            if (d > worstShaft) worstShaft = d
        }
        if (worstShaft > maxOf(6f, LINE_TOLERANCE * shaftLen)) return null
        // Tail after tip must stay near the tip and bend backwards at an angle (barb)
        val ux = (tx - ax) / shaftLen; val uy = (ty - ay) / shaftLen
        var maxHead = 0f
        var hasBarb = false
        for (i in tipIdx + 1 until n) {
            val dx = pts[3 * i] - tx; val dy = pts[3 * i + 1] - ty
            val d = hypot(dx, dy)
            if (d > 0.45f * shaftLen) return null
            if (d > maxHead) maxHead = d
            val along = dx * ux + dy * uy
            val across = abs(dx * uy - dy * ux)
            if (d >= maxOf(8f, 0.12f * shaftLen) && along < -0.25f * d && across > 0.15f * d) hasBarb = true
        }
        if (!hasBarb || maxHead < maxOf(8f, 0.12f * shaftLen)) return null
        val head = (shaftLen * 0.22f).coerceIn(14f, 44f)
        val cosA = 0.8660254f // cos(30°)
        val sinA = 0.5f       // sin(30°)
        val lx = tx - head * (ux * cosA - uy * sinA)
        val ly = ty - head * (uy * cosA + ux * sinA)
        val rx = tx - head * (ux * cosA + uy * sinA)
        val ry = ty - head * (uy * cosA - ux * sinA)
        return polyline(floatArrayOf(ax, ay, tx, ty, lx, ly, tx, ty, rx, ry), p)
    }

    /** Fits a triangle to a closed stroke: returns (normalized error, closed vertex array) or (MAX_VALUE, null). */
    private fun triangleFit(pts: FloatArray, n: Int, cx: Float, cy: Float, boxArea: Float, diag: Float): Pair<Double, FloatArray?> {
        var i0 = 0; var d0 = -1f
        for (i in 0 until n) {
            val d = hypot(pts[3 * i] - cx, pts[3 * i + 1] - cy)
            if (d > d0) { d0 = d; i0 = i }
        }
        val x0 = pts[3 * i0]; val y0 = pts[3 * i0 + 1]
        var i1 = 0; var d1 = -1f
        for (i in 0 until n) {
            val d = hypot(pts[3 * i] - x0, pts[3 * i + 1] - y0)
            if (d > d1) { d1 = d; i1 = i }
        }
        val x1 = pts[3 * i1]; val y1 = pts[3 * i1 + 1]
        var i2 = 0; var bestArea = -1f
        for (i in 0 until n) {
            val a = abs((x1 - x0) * (pts[3 * i + 1] - y0) - (pts[3 * i] - x0) * (y1 - y0)) * 0.5f
            if (a > bestArea) { bestArea = a; i2 = i }
        }
        val x2 = pts[3 * i2]; val y2 = pts[3 * i2 + 1]
        if (bestArea < 0.15f * boxArea) return Double.MAX_VALUE to null
        if (hypot(x1 - x0, y1 - y0) < 0.25f * diag || hypot(x2 - x1, y2 - y1) < 0.25f * diag || hypot(x0 - x2, y0 - y2) < 0.25f * diag) {
            return Double.MAX_VALUE to null
        }
        val norm = maxOf(diag / 2f, 1f)
        var err = 0.0
        for (i in 0 until n) {
            val px = pts[3 * i]; val py = pts[3 * i + 1]
            val e = minOf(
                segDist(px, py, x0, y0, x1, y1),
                segDist(px, py, x1, y1, x2, y2),
                segDist(px, py, x2, y2, x0, y0),
            )
            err += e / norm
        }
        return (err / n) to floatArrayOf(x0, y0, x1, y1, x2, y2, x0, y0)
    }

    private fun segDist(px: Float, py: Float, ax: Float, ay: Float, bx: Float, by: Float): Float {
        val dx = bx - ax; val dy = by - ay
        val len2 = dx * dx + dy * dy
        val t = if (len2 == 0f) 0f else (((px - ax) * dx + (py - ay) * dy) / len2).coerceIn(0f, 1f)
        return hypot(px - (ax + t * dx), py - (ay + t * dy))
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
        val tri = polyline(floatArrayOf(100f, 50f, 180f, 190f, 20f, 190f, 100f, 50f), 0.5f)
        check(recognize(tri, tri.size / 3) != null)
        val arrow = polyline(floatArrayOf(40f, 100f, 200f, 100f, 175f, 80f, 200f, 100f, 175f, 120f), 0.5f)
        check(recognize(arrow, arrow.size / 3) != null)
        val zigzag = FloatArray(3 * 20) { j -> when (j % 3) { 0 -> j / 3 * 10f; 1 -> if (j / 3 % 2 == 0) 0f else 60f; else -> 0.5f } }
        check(recognize(zigzag, 20) == null)
        // Area eraser: rubbing the middle of a line leaves two pieces; a long segment through the circle is cut too
        val line = Stroke(Tool.PEN, 0, 2f, FloatArray(3 * 21) { j -> when (j % 3) { 0 -> j / 3 * 10f; 1 -> 0f; else -> 0.5f } })
        check(line.cut(100f, 0f, 15f).map { it.count } == listOf(9, 9))
        val long = Stroke(Tool.PEN, 0, 2f, floatArrayOf(0f, 0f, .5f, 100f, 0f, .5f, 200f, 0f, .5f))
        check(long.cut(50f, 0f, 5f).map { it.count } == listOf(2))
    }
}
