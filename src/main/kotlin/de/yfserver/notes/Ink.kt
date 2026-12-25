package de.yfserver.notes

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import androidx.core.graphics.ColorUtils
import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * Draws paper and strokes in page coordinates. Shared by the page render nodes, the live stroke (WetInk) and the
 * thumbnails, so a stroke looks the same everywhere.
 *
 * Pen: each segment is a round-capped line whose width follows the pressure at its end, so the joints are seamless
 * and the line swells with pressure. Ballpoint: same with constant width. Highlighter: one translucent path with
 * flat ends, drawn before the ink of its page so it lies under the writing and overlaps inside one stroke don't
 * darken.
 * Not thread-safe (shared Paint objects): every thread that draws has its own instance.
 */
class Ink {

    private val seg = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val pencilSeg = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; shader = grainShader
    }
    private val pencilDot = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply { shader = grainShader }
    private val hl = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.BUTT; strokeJoin = Paint.Join.ROUND
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val penFill = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply { style = Paint.Style.FILL }
    private val paperPaint = Paint().apply { color = PAPER }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = LINE; strokeWidth = 1.2f }
    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = FRAME; strokeWidth = 2f; style = Paint.Style.STROKE }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = FRAME; textSize = 20f; isFakeBoldText = true }
    private val path = Path()
    private val segPath = Path()

    var antiAliasing = true
        set(v) {
            if (field == v) return
            field = v
            seg.isAntiAlias = v
            pencilSeg.isAntiAlias = v
            pencilDot.isAntiAlias = v
            hl.isAntiAlias = v
            dot.isAntiAlias = v
            penFill.isAntiAlias = v
        }

    var strokeSmoothing = true

    fun drawPaper(c: Canvas, paper: Paper, paperColor: PaperColor = PaperColor.CREAM) {
        paperPaint.color = paperColor.bg
        linePaint.color = paperColor.line
        framePaint.color = paperColor.frame
        labelPaint.color = paperColor.frame
        c.drawRect(0f, 0f, PAGE_W, PAGE_H, paperPaint)
        when (paper) {
            Paper.BLANK -> {}
            Paper.LINED -> c.drawLines(linedPts, linePaint)
            Paper.GRID -> c.drawLines(gridPts, linePaint)
            Paper.DOTS -> {
                linePaint.strokeWidth = 2.4f
                linePaint.strokeCap = Paint.Cap.ROUND
                c.drawPoints(dotPts, linePaint)
                linePaint.strokeWidth = 1.2f
                linePaint.strokeCap = Paint.Cap.BUTT
            }
            else -> drawTemplate(c, paper)
        }
    }

    /** A4 page templates (page units, 4 per mm). */
    private fun drawTemplate(c: Canvas, paper: Paper) {
        fun lines(l: Float, r: Float, from: Float, to: Float, step: Float = LINE_SPACING) {
            var y = from; while (y <= to) { c.drawLine(l, y, r, y, linePaint); y += step }
        }
        when (paper) {
            Paper.CORNELL -> { // cue column left, notes right, summary at the bottom
                val head = 120f; val cue = 250f; val sum = PAGE_H - 240f
                lines(40f, PAGE_W - 40f, head + LINE_SPACING, sum - 16f)
                lines(40f, PAGE_W - 40f, sum + LINE_SPACING, PAGE_H - 40f)
                c.drawLine(40f, head, PAGE_W - 40f, head, framePaint)
                c.drawLine(cue, head, cue, sum, framePaint)
                c.drawLine(40f, sum, PAGE_W - 40f, sum, framePaint)
                c.drawText("Zusammenfassung", 48f, sum + 26f, labelPaint)
            }
            Paper.TODO -> { // rows with a check box each
                val row = 48f
                c.drawLine(40f, 120f, PAGE_W - 40f, 120f, framePaint)
                var y = 120f + row
                while (y <= PAGE_H - 40f) {
                    c.drawLine(40f, y, PAGE_W - 40f, y, linePaint)
                    c.drawRoundRect(52f, y - 34f, 76f, y - 10f, 4f, 4f, framePaint)
                    y += row
                }
            }
            Paper.MUSIC -> { // staves of five lines, 2.5 mm apart
                val gap = 10f; val staff = 4 * gap; val step = staff + 56f
                var y = 120f
                while (y + staff <= PAGE_H - 40f) {
                    for (k in 0..4) c.drawLine(60f, y + k * gap, PAGE_W - 60f, y + k * gap, framePaint)
                    y += step
                }
            }
            Paper.WEEK -> { // 2 x 4 boxes: Monday to Sunday and notes
                val top = 96f; val l = 40f; val w = (PAGE_W - 80f) / 2; val h = (PAGE_H - 40f - top) / 4
                for (k in 0 until 8) {
                    val x = l + (k % 2) * w; val y = top + (k / 2) * h
                    lines(x + 12f, x + w - 12f, y + 64f, y + h - 12f)
                    c.drawRect(x, y, x + w, y + h, framePaint)
                    c.drawText(WEEK_DAYS[k], x + 14f, y + 30f, labelPaint)
                }
            }
            else -> {}
        }
    }

    /**
     * Endless canvas: the paper's lines over (l, t, r, b) on a grid anchored at 0, so neighbouring tiles line up.
     * No fill and no margins (the paper color is drawn once under all tiles).
     */
    fun drawPattern(c: Canvas, paper: Paper, l: Float, t: Float, r: Float, b: Float, paperColor: PaperColor = PaperColor.CREAM) {
        linePaint.color = paperColor.line
        val step = if (paper == Paper.LINED) LINE_SPACING else GRID_SPACING
        val x0 = ceil(l / step) * step
        val y0 = ceil(t / step) * step
        when (paper) {
            Paper.BLANK -> {}
            Paper.LINED -> { var y = y0; while (y <= b) { c.drawLine(l, y, r, y, linePaint); y += step } }
            Paper.GRID -> {
                var x = x0; while (x <= r) { c.drawLine(x, t, x, b, linePaint); x += step }
                var y = y0; while (y <= b) { c.drawLine(l, y, r, y, linePaint); y += step }
            }
            Paper.DOTS -> {
                linePaint.strokeWidth = 2.4f
                linePaint.strokeCap = Paint.Cap.ROUND
                var y = y0
                while (y <= b) { var x = x0; while (x <= r) { c.drawPoint(x, y, linePaint); x += step }; y += step }
                linePaint.strokeWidth = 1.2f
                linePaint.strokeCap = Paint.Cap.BUTT
            }
            else -> {} // page templates don't repeat; the canvas doesn't offer them
        }
    }

    /** Where pictures come from (set by the owner: a cache in the view, plain decoding in the store). */
    var images: (String) -> android.graphics.Bitmap? = { null }
    private val imagePaint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)

    /** Items, then the strokes over them. On dark paper, dark colors are shown lighter ([onDark]). */
    fun drawContent(c: Canvas, strokes: List<Stroke>, items: List<Item>, darkPaper: Boolean = false) {
        for (i in items) when (i) {
            is TextItem -> { c.save(); c.translate(i.x, i.y); (if (darkPaper) i.darkLayout else i.layout).draw(c); c.restore() }
            is ImageItem -> images(i.file)?.let { bmp ->
                val b = i.bounds
                if (i.rotation != 0f) {
                    c.save()
                    c.rotate(i.rotation, b.centerX(), b.centerY())
                    c.drawBitmap(bmp, null, b, imagePaint)
                    c.restore()
                } else c.drawBitmap(bmp, null, b, imagePaint)
            }
        }
        drawStrokes(c, strokes, darkPaper)
    }

    /** All strokes of a page: highlighters first (under the ink), then the rest in order. */
    fun drawStrokes(c: Canvas, strokes: List<Stroke>, darkPaper: Boolean = false) {
        for (s in strokes) if (s.tool == Tool.HIGHLIGHTER) draw(c, s, darkPaper)
        for (s in strokes) if (s.tool != Tool.HIGHLIGHTER) draw(c, s, darkPaper)
    }

    fun draw(c: Canvas, s: Stroke, darkPaper: Boolean = false): Unit {
        val col = if (darkPaper) onDark(s.color) else s.color
        drawRange(c, s.tool, col, s.width, s.pts, 0, s.count, s.tilts, darkPaper)
    }

    /**
     * Draws points [from, to) of a stroke given as raw values (the live stroke is not a [Stroke] yet). For ink the
     * segment ending at point i is drawn for every i in range, so drawing [a, b) and then [b, c) gives the same
     * pixels as [a, c): that is how WetInk adds to the front buffer without redrawing.
     */
    fun drawRange(c: Canvas, tool: Tool, color: Int, width: Float, pts: FloatArray, from: Int, to: Int, tilts: FloatArray? = null, darkPaper: Boolean = false) {
        if (to <= from) return
        if (tool == Tool.HIGHLIGHTER) {
            hl.color = color
            hl.alpha = HIGHLIGHTER_ALPHA
            hl.strokeWidth = width
            buildCenterPath(pts, from, to)
            c.drawPath(path, hl)
            return
        }
        // Ballpoint has constant width: one continuous Path avoids overlapping round-cap alpha buildup
        // so Skia's anti-aliasing stays silky smooth along the entire stroke.
        if (tool == Tool.BALLPOINT) {
            seg.color = color
            seg.strokeWidth = width
            if (to - from == 1) {
                dot.color = color
                c.drawCircle(pts[3 * from], pts[3 * from + 1], width * 0.5f, dot)
            } else {
                buildCenterPath(pts, from, to)
                c.drawPath(path, seg)
            }
            return
        }
        // Fountain pen has variable pressure width: render as one filled outline Path so anti-aliasing is
        // computed once on the outer boundary instead of stacking overlapping round caps.
        if (tool == Tool.PEN) {
            drawPenOutline(c, color, width, pts, from, to)
            return
        }
        val paint = pencilSeg
        val dotPaint = pencilDot
        paint.color = color
        for (i in from until to) {
            val tilt = if (tilts != null && i < tilts.size) tilts[i].coerceIn(0f, 1f) else 0f
            val w = pencilWidth(width, tilt)
            // Pencil: pressure sets graphite darkness, tilt widens the stroke and softens shading with paper grain.
            paint.color = pencilColor(color, pts[3 * i + 2], tilt, if (darkPaper) PaperColor.DARK.bg else PAPER)
            if (i == 0) {
                dotPaint.color = paint.color
                c.drawCircle(pts[0], pts[1], w / 2, dotPaint)
                continue
            }
            paint.strokeWidth = w
            if (!strokeSmoothing) {
                c.drawLine(pts[3 * i - 3], pts[3 * i - 2], pts[3 * i], pts[3 * i + 1], paint)
            } else if (i == 1) {
                val x0 = pts[0]; val y0 = pts[1]; val x1 = pts[3]; val y1 = pts[4]
                if (to == 2) c.drawLine(x0, y0, x1, y1, paint)
                else c.drawLine(x0, y0, (x0 + x1) * 0.5f, (y0 + y1) * 0.5f, paint)
            } else {
                val x0 = pts[3 * i - 6]; val y0 = pts[3 * i - 5]
                val x1 = pts[3 * i - 3]; val y1 = pts[3 * i - 2]
                val x2 = pts[3 * i]; val y2 = pts[3 * i + 1]
                val m0x = (x0 + x1) * 0.5f; val m0y = (y0 + y1) * 0.5f
                val m1x = (x1 + x2) * 0.5f; val m1y = (y1 + y2) * 0.5f
                segPath.rewind()
                segPath.moveTo(m0x, m0y)
                segPath.quadTo(x1, y1, m1x, m1y)
                c.drawPath(segPath, paint)
                if (i == to - 1) c.drawLine(m1x, m1y, x2, y2, paint)
            }
        }
    }

    private fun buildCenterPath(pts: FloatArray, from: Int, to: Int) {
        path.rewind()
        path.moveTo(pts[3 * from], pts[3 * from + 1])
        if (to - from == 1) {
            path.lineTo(pts[3 * from] + 0.1f, pts[3 * from + 1])
        } else if (strokeSmoothing && to - from >= 3) {
            for (i in from + 1 until to - 1) {
                val xi = pts[3 * i]; val yi = pts[3 * i + 1]
                val xn = pts[3 * i + 3]; val yn = pts[3 * i + 4]
                path.quadTo(xi, yi, (xi + xn) * 0.5f, (yi + yn) * 0.5f)
            }
            path.lineTo(pts[3 * (to - 1)], pts[3 * (to - 1) + 1])
        } else {
            for (i in from + 1 until to) path.lineTo(pts[3 * i], pts[3 * i + 1])
        }
    }

    private var sx = FloatArray(256)
    private var sy = FloatArray(256)
    private var sr = FloatArray(256)
    private var lx = FloatArray(256)
    private var ly = FloatArray(256)
    private var rx = FloatArray(256)
    private var ry = FloatArray(256)

    private fun ensureOutline(n: Int) {
        if (sx.size >= n) return
        val cap = maxOf(sx.size * 2, n)
        sx = FloatArray(cap); sy = FloatArray(cap); sr = FloatArray(cap)
        lx = FloatArray(cap); ly = FloatArray(cap); rx = FloatArray(cap); ry = FloatArray(cap)
    }

    private fun drawPenOutline(c: Canvas, color: Int, width: Float, pts: FloatArray, from: Int, to: Int) {
        penFill.color = color
        ensureOutline(to - from)
        var m = 0
        for (i in from until to) {
            val x = pts[3 * i]; val y = pts[3 * i + 1]
            val r = penWidth(width, pts[3 * i + 2]) * 0.5f
            if (m > 0) {
                val ddx = x - sx[m - 1]; val ddy = y - sy[m - 1]
                if (ddx * ddx + ddy * ddy < 1e-6f) {
                    if (r > sr[m - 1]) sr[m - 1] = r
                    continue
                }
            }
            sx[m] = x; sy[m] = y; sr[m] = r
            m++
        }
        if (m == 0) return
        if (m == 1) {
            c.drawCircle(sx[0], sy[0], sr[0], penFill)
            return
        }
        for (i in 0 until m) {
            var dx = 0f; var dy = 0f
            if (i > 0) {
                val ax = sx[i] - sx[i - 1]; val ay = sy[i] - sy[i - 1]
                val al = sqrt(ax * ax + ay * ay)
                if (al > 1e-4f) { dx += ax / al; dy += ay / al }
            }
            if (i + 1 < m) {
                val bx = sx[i + 1] - sx[i]; val by = sy[i + 1] - sy[i]
                val bl = sqrt(bx * bx + by * by)
                if (bl > 1e-4f) { dx += bx / bl; dy += by / bl }
            }
            var len = sqrt(dx * dx + dy * dy)
            if (len < 1e-4f) {
                // 180-degree hairpin: fall back to incoming segment direction
                dx = sx[i] - sx[maxOf(i - 1, 0)]; dy = sy[i] - sy[maxOf(i - 1, 0)]
                len = sqrt(dx * dx + dy * dy).coerceAtLeast(1e-4f)
            }
            val nx = -dy / len; val ny = dx / len
            val r = sr[i]
            lx[i] = sx[i] + nx * r; ly[i] = sy[i] + ny * r
            rx[i] = sx[i] - nx * r; ry[i] = sy[i] - ny * r
        }
        path.rewind()
        path.fillType = Path.FillType.WINDING
        path.moveTo(lx[0], ly[0])
        if (strokeSmoothing && m >= 3) {
            for (i in 1 until m - 1) path.quadTo(lx[i], ly[i], (lx[i] + lx[i + 1]) * 0.5f, (ly[i] + ly[i + 1]) * 0.5f)
            path.lineTo(lx[m - 1], ly[m - 1])
        } else {
            for (i in 1 until m) path.lineTo(lx[i], ly[i])
        }
        // Round end cap
        val ex = sx[m - 1] - sx[m - 2]; val ey = sy[m - 1] - sy[m - 2]
        val el = sqrt(ex * ex + ey * ey).coerceAtLeast(1e-4f)
        val er = sr[m - 1]
        val etx = (ex / el) * er * 1.33f; val ety = (ey / el) * er * 1.33f
        path.cubicTo(lx[m - 1] + etx, ly[m - 1] + ety, rx[m - 1] + etx, ry[m - 1] + ety, rx[m - 1], ry[m - 1])
        if (strokeSmoothing && m >= 3) {
            for (i in m - 2 downTo 1) path.quadTo(rx[i], ry[i], (rx[i] + rx[i - 1]) * 0.5f, (ry[i] + ry[i - 1]) * 0.5f)
            path.lineTo(rx[0], ry[0])
        } else {
            for (i in m - 2 downTo 0) path.lineTo(rx[i], ry[i])
        }
        // Round start cap
        val bx = sx[0] - sx[1]; val by = sy[0] - sy[1]
        val bl = sqrt(bx * bx + by * by).coerceAtLeast(1e-4f)
        val br = sr[0]
        val btx = (bx / bl) * br * 1.33f; val bty = (by / bl) * br * 1.33f
        path.cubicTo(rx[0] + btx, ry[0] + bty, lx[0] + btx, ly[0] + bty, lx[0], ly[0])
        path.close()
        c.drawPath(path, penFill)
    }

    companion object {
    const val PAPER = 0xFFFDFDFB.toInt()
    private const val DARK_INK = 0xFFECECEE.toInt()
    private const val DARK_CONTRAST = 4.0

    /** How an ink color is shown on dark paper: greys inverted, dark colors lightened (same hue) until readable. */
    fun onDark(color: Int): Int {
        if (color == COLORS[0]) return DARK_INK
        if (ColorUtils.calculateContrast(color, PaperColor.DARK.bg) >= DARK_CONTRAST) return color
        val hsl = FloatArray(3).also { ColorUtils.colorToHSL(color, it) }
        if (hsl[1] < 0.15f) hsl[2] = 1f - hsl[2]
        var out = ColorUtils.HSLToColor(hsl)
        while (hsl[2] < 1f && ColorUtils.calculateContrast(out, PaperColor.DARK.bg) < DARK_CONTRAST) {
            hsl[2] = minOf(1f, hsl[2] + 0.04f)
            out = ColorUtils.HSLToColor(hsl)
        }
        return out
    }
    private const val LINE = 0x33607D8B
    private const val FRAME = 0x77607D8B
    private val WEEK_DAYS = arrayOf("Montag", "Dienstag", "Mittwoch", "Donnerstag", "Freitag", "Samstag", "Sonntag", "Notizen")
    private const val LINE_SPACING = 32f // 8 mm
    private const val GRID_SPACING = 20f // 5 mm
    private const val MARGIN_TOP = 96f
    const val HIGHLIGHTER_ALPHA = 0x60

    // Precomputed geometry for A4 paper patterns: one batched Canvas draw call instead of hundreds/thousands of JNI calls.
    private val linedPts: FloatArray by lazy {
        val list = ArrayList<Float>()
        var y = MARGIN_TOP
        while (y < PAGE_H - 40f) { list.add(40f); list.add(y); list.add(PAGE_W - 40f); list.add(y); y += LINE_SPACING }
        list.toFloatArray()
    }
    private val gridPts: FloatArray by lazy {
        val list = ArrayList<Float>()
        var x = GRID_SPACING
        while (x < PAGE_W) { list.add(x); list.add(0f); list.add(x); list.add(PAGE_H); x += GRID_SPACING }
        var y = GRID_SPACING
        while (y < PAGE_H) { list.add(0f); list.add(y); list.add(PAGE_W); list.add(y); y += GRID_SPACING }
        list.toFloatArray()
    }
    private val dotPts: FloatArray by lazy {
        val list = ArrayList<Float>(5000)
        var y = GRID_SPACING
        while (y < PAGE_H) {
            var x = GRID_SPACING
            while (x < PAGE_W) { list.add(x); list.add(y); x += GRID_SPACING }
            y += GRID_SPACING
        }
        list.toFloatArray()
    }

    /** Tileable paper-grain alpha texture for the pencil tool (deterministic LCG, shared across Ink instances). */
    private val grainShader: BitmapShader by lazy {
        val sz = 64
        val bmp = Bitmap.createBitmap(sz, sz, Bitmap.Config.ALPHA_8)
        val pixels = ByteArray(sz * sz)
        var s = 0x51F3A9C7
        for (k in pixels.indices) {
            s = s * 1664525 + 1013904223
            val v = (s ushr 24) and 0xFF
            // Keep alpha in ~135..255 so thin strokes remain legible while showing subtle graphite grain.
            pixels[k] = (135 + (v * 120) / 255).toByte()
        }
        bmp.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(pixels))
        BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT).apply {
            setLocalMatrix(Matrix().apply { setScale(0.35f, 0.35f) })
        }
    }

    /** Pressure 0..1 to the width of a pen stroke. */
    fun penWidth(base: Float, p: Float) = base * (0.35f + 0.65f * p.coerceIn(0f, 1f))

    const val PENCIL_WIDTH = 0.75f
    /** Pencil width: upright is 0.75x base, tilting widens up to ~3x for shading. */
    fun pencilWidth(base: Float, tilt: Float = 0f) = base * (PENCIL_WIDTH + 2.25f * tilt.coerceIn(0f, 1f))
    /** Pencil color at pressure p and tilt: tilted shading is slightly lighter like the side of a graphite lead. */
    fun pencilColor(color: Int, p: Float, tilt: Float = 0f, paper: Int = PAPER): Int {
        val factor = (0.3f + 0.7f * p.coerceIn(0f, 1f)) * (1f - 0.35f * tilt.coerceIn(0f, 1f))
        return ColorUtils.blendARGB(paper, color, factor.coerceIn(0.18f, 1f))
    }

    /** Default colors: black, blue, red, green, yellow, orange. */
    val COLORS = intArrayOf(0xFF1C1C1F.toInt(), 0xFF1E5BD8.toInt(), 0xFFD32F2F.toInt(), 0xFF2E7D32.toInt(), 0xFFFFD600.toInt(), 0xFFFF6D00.toInt())
    val WIDTHS = floatArrayOf(2.5f, 4f, 7f) // page units: 0.6, 1, 1.75 mm
    const val HIGHLIGHTER_WIDTH = 28f
    fun isLight(color: Int) = Color.luminance(color) > 0.6f
    }
}
