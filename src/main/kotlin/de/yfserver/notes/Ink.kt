package de.yfserver.notes

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import androidx.core.graphics.ColorUtils
import kotlin.math.ceil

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

    private val seg = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val hl = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.BUTT; strokeJoin = Paint.Join.ROUND
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val paperPaint = Paint().apply { color = PAPER }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = LINE; strokeWidth = 1.2f }
    private val path = Path()

    fun drawPaper(c: Canvas, paper: Paper) {
        c.drawRect(0f, 0f, PAGE_W, PAGE_H, paperPaint)
        when (paper) {
            Paper.BLANK -> {}
            Paper.LINED -> {
                var y = MARGIN_TOP
                while (y < PAGE_H - 40f) { c.drawLine(40f, y, PAGE_W - 40f, y, linePaint); y += LINE_SPACING }
            }
            Paper.GRID -> {
                var x = GRID_SPACING
                while (x < PAGE_W) { c.drawLine(x, 0f, x, PAGE_H, linePaint); x += GRID_SPACING }
                var y = GRID_SPACING
                while (y < PAGE_H) { c.drawLine(0f, y, PAGE_W, y, linePaint); y += GRID_SPACING }
            }
            Paper.DOTS -> {
                linePaint.strokeWidth = 2.4f
                linePaint.strokeCap = Paint.Cap.ROUND
                var y = GRID_SPACING
                while (y < PAGE_H) {
                    var x = GRID_SPACING
                    while (x < PAGE_W) { c.drawPoint(x, y, linePaint); x += GRID_SPACING }
                    y += GRID_SPACING
                }
                linePaint.strokeWidth = 1.2f
                linePaint.strokeCap = Paint.Cap.BUTT
            }
        }
    }

    /**
     * Endless canvas: the paper's lines over (l, t, r, b) on a grid anchored at 0, so neighbouring tiles line up.
     * No fill and no margins (the paper color is drawn once under all tiles).
     */
    fun drawPattern(c: Canvas, paper: Paper, l: Float, t: Float, r: Float, b: Float) {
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
        }
    }

    /** Where pictures come from (set by the owner: a cache in the view, plain decoding in the store). */
    var images: (String) -> android.graphics.Bitmap? = { null }
    private val imagePaint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)

    /** Items, then the strokes over them. */
    fun drawContent(c: Canvas, strokes: List<Stroke>, items: List<Item>) {
        for (i in items) when (i) {
            is TextItem -> { c.save(); c.translate(i.x, i.y); i.layout.draw(c); c.restore() }
            is ImageItem -> images(i.file)?.let { c.drawBitmap(it, null, i.bounds, imagePaint) }
        }
        drawStrokes(c, strokes)
    }

    /** All strokes of a page: highlighters first (under the ink), then the rest in order. */
    fun drawStrokes(c: Canvas, strokes: List<Stroke>) {
        for (s in strokes) if (s.tool == Tool.HIGHLIGHTER) draw(c, s)
        for (s in strokes) if (s.tool != Tool.HIGHLIGHTER) draw(c, s)
    }

    fun draw(c: Canvas, s: Stroke) = drawRange(c, s.tool, s.color, s.width, s.pts, 0, s.count)

    /**
     * Draws points [from, to) of a stroke given as raw values (the live stroke is not a [Stroke] yet). For ink the
     * segment ending at point i is drawn for every i in range, so drawing [a, b) and then [b, c) gives the same
     * pixels as [a, c): that is how WetInk adds to the front buffer without redrawing.
     */
    fun drawRange(c: Canvas, tool: Tool, color: Int, width: Float, pts: FloatArray, from: Int, to: Int) {
        if (to <= from) return
        if (tool == Tool.HIGHLIGHTER) {
            hl.color = color
            hl.alpha = HIGHLIGHTER_ALPHA
            hl.strokeWidth = width
            path.rewind()
            path.moveTo(pts[3 * from], pts[3 * from + 1])
            if (to - from == 1) path.lineTo(pts[3 * from] + 0.1f, pts[3 * from + 1])
            for (i in from + 1 until to) path.lineTo(pts[3 * i], pts[3 * i + 1])
            c.drawPath(path, hl)
            return
        }
        seg.color = color
        for (i in from until to) {
            val w = when (tool) {
                Tool.PEN -> penWidth(width, pts[3 * i + 2])
                Tool.PENCIL -> width * PENCIL_WIDTH
                else -> width
            }
            // Pencil: pressure sets how dark the graphite is (opaque, so overlapping joints don't add up)
            if (tool == Tool.PENCIL) seg.color = pencilColor(color, pts[3 * i + 2])
            if (i == 0) {
                dot.color = seg.color
                c.drawCircle(pts[0], pts[1], w / 2, dot)
                continue
            }
            seg.strokeWidth = w
            c.drawLine(pts[3 * i - 3], pts[3 * i - 2], pts[3 * i], pts[3 * i + 1], seg)
        }
    }

    companion object {
    const val PAPER = 0xFFFDFDFB.toInt()
    private const val LINE = 0x33607D8B
    private const val LINE_SPACING = 32f // 8 mm
    private const val GRID_SPACING = 20f // 5 mm
    private const val MARGIN_TOP = 96f
    const val HIGHLIGHTER_ALPHA = 0x60

    /** Pressure 0..1 to the width of a pen stroke. */
    fun penWidth(base: Float, p: Float) = base * (0.35f + 0.65f * p.coerceIn(0f, 1f))

    const val PENCIL_WIDTH = 0.75f
    /** Pencil color at pressure p: from 70 % paper white (light touch) to the full color (hard press). */
    fun pencilColor(color: Int, p: Float) = ColorUtils.blendARGB(PAPER, color, 0.3f + 0.7f * p.coerceIn(0f, 1f))

    /** Default colors: black, blue, red, green, yellow, orange. */
    val COLORS = intArrayOf(0xFF1C1C1F.toInt(), 0xFF1E5BD8.toInt(), 0xFFD32F2F.toInt(), 0xFF2E7D32.toInt(), 0xFFFFD600.toInt(), 0xFFFF6D00.toInt())
    val WIDTHS = floatArrayOf(2.5f, 4f, 7f) // page units: 0.6, 1, 1.75 mm
    const val HIGHLIGHTER_WIDTH = 28f
    fun isLight(color: Int) = Color.luminance(color) > 0.6f
    }
}
